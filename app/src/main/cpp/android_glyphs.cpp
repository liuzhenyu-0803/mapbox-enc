// 在海图工作线程度量注记，避让通过后再把 Android 字形转换为 SDK 的直通道纹理。
#include "android_glyphs.h"

#include <enc/gl/chart_quilt_layer.h>
#include <enc/portrayal_text.h>
#include <android/bitmap.h>
#include <GLES3/gl3.h>
#include <algorithm>
#include <cmath>
#include <list>
#include <map>
#include <mutex>
#include <stdexcept>
#include <tuple>

namespace {
using enc::gl::ChartTextRequest;
using enc::gl::SoundingFont;
using enc::gl::SymbolAtlas;
using enc::gl::WreckLabelImage;
using enc::portrayal::TextMetrics;
using Rgb = std::array<std::uint8_t, 3>;

// 仅缓存进程级的类引用和方法编号。JNIEnv 只能由取得它的线程使用。
JavaVM* vm = nullptr;
jclass glyphs = nullptr;
jmethodID measureMethod = nullptr, rasterMethod = nullptr;

// 把 Java 调用异常交由现有原生图层的失败处理路径报告。
void checkJni(JNIEnv* env, bool success, const char* detail) {
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        throw std::runtime_error(detail);
    }
    if (!success) throw std::runtime_error(detail);
}

// 工作线程只在第一次需要字体时附加到虚拟机，线程结束时对称解除。
struct FontThread {
    JNIEnv* env = nullptr;
    bool attached = false;

    // 已由虚拟机创建的线程保留原有附加状态。
    FontThread() {
        void* current = nullptr;
        if (vm->GetEnv(&current, JNI_VERSION_1_6) == JNI_OK) {
            env = static_cast<JNIEnv*>(current);
        } else {
            if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK)
                throw std::runtime_error("无法连接 Android 字体线程");
            attached = true;
        }
    }

    // 仅释放当前原生线程自己创建的连接。
    ~FontThread() {
        if (attached) vm->DetachCurrentThread();
    }
};

// 原生线程没有自动回收局部引用的 Java 调用栈，每次字体操作显式划定生命周期。
struct GlyphCall {
    JNIEnv* env;

    // 预留输入串和返回数组或位图的引用。
    GlyphCall() {
        static thread_local FontThread thread;
        env = thread.env;
        checkJni(env, env->PushLocalFrame(4) == JNI_OK, "无法分配 Android 字体局部引用");
    }

    // 即使度量或栅格化异常，也不把局部引用累积到下一帧。
    ~GlyphCall() { env->PopLocalFrame(nullptr); }

    // 保留 S-57 的标准 UTF-8 字节，交给 Kotlin 正确解码非基本平面字符。
    jbyteArray encode(const std::string& text) const {
        const auto size = static_cast<jsize>(text.size());
        const auto bytes = env->NewByteArray(size);
        checkJni(env, bytes, "无法分配海图文字");
        env->SetByteArrayRegion(bytes, 0, size, reinterpret_cast<const jbyte*>(text.data()));
        checkJni(env, true, "无法传递海图文字");
        return bytes;
    }
};

// 规格 X 用指令给出的字号，实际字形用经过 SDK 调整的字号。
TextMetrics measure(const std::string& text, int pixels, int weight, int specPixels, int& specWidth) {
    GlyphCall call;
    auto* env = call.env;
    const auto values = static_cast<jintArray>(env->CallStaticObjectMethod(
        glyphs, measureMethod, call.encode(text), pixels, weight, specPixels));
    checkJni(env, values, "Android 字体度量失败");
    jint result[4];
    env->GetIntArrayRegion(values, 0, 4, result);
    checkJni(env, true, "Android 字体度量不完整");
    specWidth = result[3];
    return {result[0], result[1], result[2]};
}

// 读取系统画布的 ALPHA_8 覆盖率。透明边缘也保留原色，避免线性采样时出现黑边。
std::shared_ptr<const SymbolAtlas> rasterize(const std::string& text, int pixels, int weight,
                                            int width, int height, Rgb rgb, int digitStride = 0) {
    GlyphCall call;
    auto* env = call.env;
    const auto bitmap = env->CallStaticObjectMethod(glyphs, rasterMethod, call.encode(text),
                                                     pixels, weight, width, height, digitStride);
    checkJni(env, bitmap, "Android 字形绘制失败");
    AndroidBitmapInfo info{};
    checkJni(env, AndroidBitmap_getInfo(env, bitmap, &info) == ANDROID_BITMAP_RESULT_SUCCESS &&
             info.format == ANDROID_BITMAP_FORMAT_A_8 && info.width >= unsigned(width) &&
             info.height >= unsigned(height), "Android 字形位图格式错误");
    auto atlas = std::make_shared<SymbolAtlas>();
    atlas->width = width;
    atlas->height = height;
    atlas->repeat = true;
    atlas->rgba.resize(std::size_t(width) * height * 4);
    auto* dst = atlas->rgba.data();
    const auto [r, g, b] = rgb;
    void* data = nullptr;
    checkJni(env, AndroidBitmap_lockPixels(env, bitmap, &data) == ANDROID_BITMAP_RESULT_SUCCESS,
             "无法读取 Android 字形像素");
    for (int y = 0; y < height; ++y) {
        const auto* row = static_cast<const std::uint8_t*>(data) + std::size_t(y) * info.stride;
        for (int x = 0; x < width; ++x, dst += 4) {
            dst[0] = r;
            dst[1] = g;
            dst[2] = b;
            dst[3] = row[x];
        }
    }
    checkJni(env, AndroidBitmap_unlockPixels(env, bitmap) == ANDROID_BITMAP_RESULT_SUCCESS,
             "无法释放 Android 字形像素");
    return atlas;
}

// 与桌面版一样按物理 DPI 换算字体，并为重复采样留出二次幂纹理。
int fontPixels(int points, double dpi) {
    return std::max(1, int(std::round(points * dpi / 72.)));
}

// 过长的单条注记不能令整幅海图因 GL 纹理尺寸超限而消失。
int textureSize(int extent) {
    if (extent <= 0 || extent > 16384) return 0;
    int side = 1;
    while (side < extent) side *= 2;
    if (side > 2048) {
        GLint limit = 0;
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, &limit);
        if (side > limit) return 0;
    }
    return side;
}

using LabelKey = std::tuple<std::string, Rgb, int, int, int, int, int, int, double>;

// 度量与位图分别按字节回收，密集港区拖动时保留最近使用的条目。
template<class T>
class LabelCache {
    // 字节数包括键、节点和字形的独立存储。
    struct Entry {
        std::shared_ptr<const T> value;
        std::size_t bytes;
        std::list<LabelKey>::iterator position;
    };
    std::map<LabelKey, Entry> entries_;
    std::list<LabelKey> recent_;
    const std::size_t limit_;
    std::size_t bytes_ = 0;

public:
    // 各工作线程独享预算，退出时随线程销毁。
    explicit LabelCache(std::size_t limit) : limit_(limit) {}

    // 命中时复用原纹理实例，SDK 可以继续使用已有的 GL 纹理。
    std::shared_ptr<const T> find(const LabelKey& key) {
        const auto entry = entries_.find(key);
        if (entry == entries_.end()) return {};
        recent_.splice(recent_.begin(), recent_, entry->second.position);
        return entry->second.value;
    }

    // 只在未命中时插入。活动帧仍引用的字形由该帧持有到下一次替换。
    void retain(const LabelKey& key, const std::shared_ptr<const T>& value, std::size_t payload) {
        const auto bytes = 2 * (sizeof(LabelKey) + std::get<0>(key).size()) +
                           sizeof(Entry) + 5 * sizeof(void*) + sizeof(T) + payload;
        if (bytes > limit_) return;
        recent_.push_front(key);
        try {
            entries_.emplace(key, Entry{value, bytes, recent_.begin()});
        } catch (...) {
            recent_.pop_front();
            throw;
        }
        bytes_ += bytes;
        while (bytes_ > limit_) {
            const auto oldest = entries_.find(recent_.back());
            bytes_ -= oldest->second.bytes;
            entries_.erase(oldest);
            recent_.pop_back();
        }
    }
};

// 共用桌面的 9 磅默认字号、规格偏移和避让规则，用当前色表解析文字色名。
std::shared_ptr<const WreckLabelImage> chartText(const ChartTextRequest& r, Rgb color, double dpi) {
    if (r.text.empty() || !std::isfinite(dpi) || dpi <= 0) return {};
    static thread_local LabelCache<WreckLabelImage> layouts(2u * 1024u * 1024u);
    const LabelKey key{r.text, color, r.bodyPoints, r.weight, r.horizontal, r.vertical,
                       r.xOffset, r.yOffset, dpi};
    if (auto known = layouts.find(key)) return known;

    const int pixels = fontPixels(enc::portrayal::chartTextPoints(9, r.bodyPoints), dpi);
    int specWidth = 0;
    const auto metrics = measure(r.text, pixels, r.weight, fontPixels(r.bodyPoints, dpi), specWidth);
    const int width = textureSize(metrics.width), height = textureSize(metrics.height);
    if (!width || !height) return {};
    const auto origin = enc::portrayal::placeText(metrics, specWidth, 1., r.horizontal, r.vertical,
                                                   r.xOffset, r.yOffset);
    auto layout = std::make_shared<WreckLabelImage>();
    layout->left = origin.x;
    layout->top = origin.y;
    layout->collisionWidth = metrics.width;
    layout->collisionHeight = metrics.height;
    layout->image.width = width;
    layout->image.height = height;
    // 屏外和被避让的注记无需位图。弱引用允许复用已退出缓存但仍由活动帧持有的纹理。
    std::weak_ptr<const SymbolAtlas> active;
    layout->texture = [key, pixels, width, height, active]() mutable {
        static thread_local LabelCache<SymbolAtlas> textures(16u * 1024u * 1024u);
        if (auto cached = textures.find(key)) return cached;
        auto texture = active.lock();
        if (!texture) {
            texture = rasterize(std::get<0>(key), pixels, std::get<3>(key), width, height, std::get<1>(key));
            active = texture;
        }
        textures.retain(key, texture, texture->rgba.capacity());
        return texture;
    };
    layouts.retain(key, layout, sizeof(LabelKey) + r.text.size());
    return layout;
}

// 普通 SOUNDG 复用一张数字图集。与桌面版相同，从 6 磅起逐级测到基线上方至少 3 毫米。
std::shared_ptr<const SoundingFont> soundingFont(double dpi, double pixelsPerMm) {
    if (!std::isfinite(dpi) || dpi <= 0 || !std::isfinite(pixelsPerMm)) return {};
    if (pixelsPerMm <= 0) pixelsPerMm = dpi / 25.4;
    static thread_local std::pair<double, double> last;
    static thread_local std::shared_ptr<const SoundingFont> cached;
    const auto key = std::make_pair(dpi, pixelsPerMm);
    if (cached && last == key) return cached;

    const std::string digits = "0123456789";
    int pixels = 0, unused = 0;
    std::array<TextMetrics, 10> metrics{};
    for (int size = 6; size <= 32; ++size) {
        pixels = fontPixels(size, dpi);
        metrics[0] = measure("0", pixels, 5, pixels, unused);
        if (metrics[0].height - metrics[0].descent >= 3. * pixelsPerMm) break;
    }
    int stride = 0, height = 0;
    for (int i = 0; i < 10; ++i) {
        if (i) metrics[i] = measure(digits.substr(i, 1), pixels, 5, pixels, unused);
        stride = std::max(stride, 2 * metrics[i].width);
        height = std::max(height, metrics[i].height);
    }
    const int atlasWidth = textureSize(10 * stride), atlasHeight = textureSize(height);
    if (!atlasWidth || !atlasHeight) return {};
    auto result = std::make_shared<SoundingFont>();
    for (int i = 0; i < 10; ++i) {
        result->digits[i] = {i * stride, 0, metrics[i].width + metrics[1].width / 10, metrics[i].height};
    }
    result->atlas = rasterize(digits, pixels, 5, atlasWidth, atlasHeight, {255, 255, 255}, stride);
    last = key;
    cached = result;
    return result;
}
} // namespace

// 利用应用的类加载器解析 Kotlin 静态入口，避免原生工作线程只能看到系统类。
void initAndroidGlyphs(JNIEnv* env) {
    static std::once_flag once;
    std::call_once(once, [env] {
        checkJni(env, env->GetJavaVM(&vm) == JNI_OK, "无法取得 Android 虚拟机");
        const auto local = env->FindClass("com/mapboxenc/demo/ChartGlyphs");
        checkJni(env, local, "无法找到海图字体服务");
        measureMethod = env->GetStaticMethodID(local, "measure", "([BIII)[I");
        checkJni(env, measureMethod, "无法找到海图字体度量方法");
        rasterMethod = env->GetStaticMethodID(local, "rasterize", "([BIIIII)Landroid/graphics/Bitmap;");
        checkJni(env, rasterMethod, "无法找到海图字形绘制方法");
        glyphs = static_cast<jclass>(env->NewGlobalRef(local));
        checkJni(env, glyphs, "无法保留海图字体服务");
    });
}

// 普通注记、灯质文字和沉船 Wk 走同一入口，测深数字由 SDK 在独立通路着色。
void installAndroidGlyphs(enc::gl::ChartQuiltLayer& quilt,
                          const std::shared_ptr<const enc::gl::HazardSymbols>& atlas) {
    quilt.setTextRasterizer([atlas](const ChartTextRequest& request, enc::ColorScheme, double dpi) {
        return chartText(request, atlas->areas().instructionColor(request.colorName), dpi);
    });
    quilt.setSoundingFontProvider(soundingFont);
}
