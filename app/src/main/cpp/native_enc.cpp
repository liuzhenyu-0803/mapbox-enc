// 在 Mapbox 当前 EGL 目标上叠加透明 ENC，并使用同一帧相机拾取 S-57 要素。
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <cpl_conv.h>
#include <dlfcn.h>
#include <jni.h>
#include <ogr_srs_api.h>

#include <enc/gl/chart_quilt_layer.h>
#include <enc/gl/map_camera.h>
#include "android_glyphs.h"
#include "enc_catalog.h"
#include "enc_messages.h"
#include "enc_surface.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <deque>
#include <filesystem>
#include <memory>
#include <mutex>
#include <optional>
#include <stdexcept>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>

namespace {
using enc::gl::ChartBaseView;
using enc::gl::ChartQuiltFrame;
using enc::gl::ChartQuiltLayer;
using enc::gl::HazardSymbols;
using Viewport = std::array<int, 4>;
using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;

constexpr double Pi = 3.14159265358979323846;
constexpr double MercatorLatitude = 85.0511287798066;
constexpr char LogTag[] = "MapboxEnc";
constexpr std::array<enc::GeoPoint, 3> ControlPoints{{
    {-76.5779364, 39.2159234},
    {-76.5810, 39.2170},
    {-76.5748, 39.2138},
}};

// 某些设备的核心 GLES 入口通过系统库导出。egl 入口优先，保持 Mapbox 当前上下文。
enc::gl::Proc resolveGl(const char* symbol) {
    if (const auto proc = eglGetProcAddress(symbol)) {
        return reinterpret_cast<enc::gl::Proc>(proc);
    }
    static void* const gles = dlopen("libGLESv3.so", RTLD_NOW | RTLD_LOCAL);
    return gles ? reinterpret_cast<enc::gl::Proc>(dlsym(gles, symbol)) : nullptr;
}

// 将给定经纬度转换为当前视口左上角起算的物理像素，支持横向世界副本。
std::optional<std::array<double, 2>> screenPoint(const ChartBaseView& view, enc::GeoPoint point) {
    if (!std::isfinite(point.lon) || !(std::abs(point.lat) <= MercatorLatitude)) {
        return std::nullopt;
    }
    const double x = .5 + point.lon / 360.;
    const double y = .5 - std::asinh(std::tan(point.lat * Pi / 180.)) / (2. * Pi);
    return std::array<double, 2>{
        view.width * .5 + std::remainder(x - view.centerX, 1.) * view.worldPixels,
        view.height * .5 + (y - view.centerY) * view.worldPixels
    };
}

// 物理像素矩形拆为两个三角形。控制点本身使用不透明绿色。
void appendCrossBar(std::vector<enc::gl::Vertex>& vertices,
                    float left, float top, float right, float bottom) {
    const auto vertex = [](float x, float y) {
        return enc::gl::Vertex{x, y, 0.f, 0.f, .30f, 1.f, .08f, 1.f};
    };
    vertices.insert(vertices.end(), {
        vertex(left, top), vertex(right, top), vertex(right, bottom),
        vertex(left, top), vertex(right, bottom), vertex(left, bottom)
    });
}

// 读取一段 JNI 字符串。应用使用自己的文件目录，配置中的路径按 UTF-8 传给 SDK。
std::string jniString(JNIEnv* env, jstring input) {
    const char* chars = input ? env->GetStringUTFChars(input, nullptr) : nullptr;
    if (!chars) {
        throw std::runtime_error("缺少海图资源路径");
    }
    std::string result;
    try {
        result = chars;
    } catch (...) {
        env->ReleaseStringUTFChars(input, chars);
        throw;
    }
    env->ReleaseStringUTFChars(input, chars);
    return result;
}

// 海图数据、规则和图集由工作线程持有，变更配色时复用已解码的单元。
struct Resources {
    std::unique_ptr<ChartQuiltLayer> quilt;
    std::shared_ptr<const HazardSymbols> symbols;

    // 位图、矢量笔色与文字颜色必须同时切换到同一套 S-52 色表。
    void setScheme(const std::filesystem::path& directory, enc::ColorScheme scheme) {
        if (symbols && symbols->scheme() == scheme) return;
        auto atlas = std::make_shared<const HazardSymbols>(HazardSymbols::load(directory, scheme));
        installAndroidGlyphs(*quilt, atlas);
        symbols = std::move(atlas);
    }
};

// 索引校验在导入线程完成，成功后才允许宿主切换海图目录。
enc::Catalog readCatalog(const std::string& directory, const std::string& dictionaries,
                         const std::string& cache) {
    static std::once_flag config;
    std::call_once(config, [&] {
        CPLSetConfigOption("GDAL_DATA", dictionaries.c_str());
        CPLSetConfigOption("S57_CSV", dictionaries.c_str());
        const auto proj = std::filesystem::path(dictionaries).parent_path() / "proj";
        if (std::filesystem::is_regular_file(proj / "proj.db")) {
            const char* searchPaths[]{proj.c_str(), nullptr};
            OSRSetPROJSearchPaths(searchPaths);
        }
    });
    auto catalog = enc::readIndexedCatalog(directory, cache);
    if (catalog.cells.empty()) {
        throw std::runtime_error(catalog.errors.empty() ? "目录内没有可用的 S-57 海图" : catalog.errors.front());
    }
    return catalog;
}

// 参考图幅、安全线和错误与纹理一起交付，界面只显示已经采用的拼图结果。
struct PublishedImage {
    EncImage image;
    std::string message, error;
};

// 后台使用的相机请求。序号在等待、取消和发布时遵守同一套规则。
struct Request {
    ChartBaseView view;
    double dpi;
    std::uint64_t serial;
    android_enc::Display display;
};

// 点选关联到真实合成的帧和界面请求，避免把过期结果返回给另一次点击。
struct PickRequest {
    std::uint64_t frame;
    jlong id;
    std::array<double, 2> pixel;
    double pixelRatio;
};

// 点选结果只交还给同一张纹理上的同一次点击。
struct PickResult {
    std::uint64_t frame;
    jlong id;
    std::string message;
};

// 单个 Mapbox 自定义层拥有后台准备队列和当前上下文的 GPU 状态。
class NativeLayer final {
public:
    // 目录已校验，SDK 绘制层及图集仍等首个有效视口确定设备密度后创建。
    NativeLayer(enc::Catalog catalog, std::string symbolPath)
        : catalogJson_(android_enc::describeCatalog(catalog)), catalog_(std::move(catalog)),
          symbolsDirectory_(std::move(symbolPath)),
          worker_([this] { workLoop(); }) {}

    // 返回和当前会话对应的只读目录清单。
    const std::string& catalogJson() const { return catalogJson_; }

    // 目录选择只读取不可变的单元摘要，不与海图绘制共用 GDAL 对象。
    std::string coverage(const std::string& cellId) const {
        const auto cell = std::find_if(catalog_.cells.begin(), catalog_.cells.end(),
                                      [&](const auto& item) { return item.id == cellId; });
        return cell == catalog_.cells.end() ? std::string{} : android_enc::coverageJson(*cell);
    }

    // 取消旧参数的请求。已发布的旧纹理必须留给下一次持有 EGL 上下文的回调清理。
    void setDisplay(android_enc::Display display) {
        std::lock_guard renderLock(renderMutex_);
        if (display_.scheme == display.scheme && display_.settings == display.settings) return;
        display_ = std::move(display);
        std::lock_guard workLock(workMutex_);
        firstDisplaySerial_ = nextSerial_ + 1;
        requested_.reset();
        failedView_.reset();
        pickRequest_.reset();
        pickResult_.reset();
    }

    // 已进入 JNI 的调用持有本实例，销毁时取消准备并等待后台退出。
    ~NativeLayer() {
        {
            std::lock_guard lock(workMutex_);
            stop_.store(true);
        }
        changed_.notify_one();
        worker_.join();
        discardGl(false);
    }

    // Mapbox 在有效 GLES 上下文中调用。数据尚未加载时先记录宿主上下文。
    void initialize() {
        std::lock_guard lock(renderMutex_);
        const auto context = eglGetCurrentContext();
        if (context == EGL_NO_CONTEXT) {
            throw std::runtime_error("Mapbox 未提供当前 EGL 上下文");
        }
        if (context_ == context) return;
        discardGl(false);
        GLint majorVersion = 0;
        glGetIntegerv(GL_MAJOR_VERSION, &majorVersion);
        if (majorVersion < 3) {
            throw std::runtime_error("海图图层需要 OpenGL ES 3");
        }
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTextureSize_);
        context_ = context;
        try {
            auto shared = std::make_shared<EncWorkerContext>(eglGetCurrentDisplay(), context);
            std::lock_guard lock(workMutex_);
            session_ = std::move(shared);
        } catch (const std::exception& error) {
            std::lock_guard lock(workMutex_);
            sessionFailure_ = error.what();
        }
        changed_.notify_one();
    }

    // 只合成已就绪的纹理。返回复查间隔毫秒数，0 表示当前相机已经更新。
    int render(double latitude, double longitude, double zoom, double pixelRatio, double dpi,
               double displayWidthMm, double bearing, double pitch, bool markers,
               jlong pickId, double pickX, double pickY) {
        std::lock_guard lock(renderMutex_);
        if (context_ == EGL_NO_CONTEXT || eglGetCurrentContext() != context_) {
            throw std::runtime_error("海图绘制时 EGL 上下文已切换");
        }

        Viewport viewport{};
        glGetIntegerv(GL_VIEWPORT, viewport.data());
        const auto view = enc::gl::northUpMercatorView(
            {longitude, latitude}, {viewport[2] * .5, viewport[3] * .5}, viewport[2], viewport[3],
            zoom, pixelRatio, dpi, bearing, pitch);
        if (!view) {
            if (viewport[2] > 0 && viewport[3] > 0) {
                throw std::runtime_error("海图需要正北向上、无倾斜的 Mercator 视口");
            }
            return 0;
        }

        const auto now = Clock::now();
        if (!lastView_ || !(*lastView_ == *view)) lastMove_ = now;
        lastView_ = *view;
        const auto buffered = EncSurface::bufferedView(*view, maxTextureSize_);
        consumeImage(*view, buffered, now);
        if (front_) surface_.composite(*view, *front_);
        if (markers) {
            drawMarkers(*view, viewport, pixelRatio);
        }

        const bool currentDisplay = front_ && front_->serial >= firstDisplaySerial_;
        const bool exact = currentDisplay && front_->view == buffered;
        const bool wantsPick = pickId != 0 && pickX >= 0. && pickX < view->width &&
                               pickY >= 0. && pickY < view->height;
        const bool canPick = exact && front_->serial == drawnSerial_.load();
        const double widthMm = displayWidthMm > 0. && std::isfinite(displayWidthMm)
            ? displayWidthMm : viewport[2] * 25.4 / dpi;
        // 缓存外可提前补画。正在合成的旧纹理在新结果就绪前一直保留。
        const bool refresh = !currentDisplay || (!exact &&
            (now - lastMove_ >= 140ms || (!front_->covers(*view) && now - lastPaint_ >= 750ms)));
        if (refresh || (exact && wantsPick && !canPick)) requestFrame(buffered, dpi, widthMm);
        // 精确合成时离屏纹理只多了对称留边。按 GL 像素中心采样，排除坐标往返的浮点误差。
        const auto texel = [](double value, double extent, double padded) {
            return (padded - extent) * .5 + std::min(std::floor(value + 1.e-3), extent - 1.) + .5;
        };
        const bool pickPending = wantsPick && (!canPick || requestPick(
            {front_->serial, pickId, {texel(pickX, view->width, buffered.width),
                                      texel(pickY, view->height, buffered.height)}, pixelRatio}));
        return exact && !pickPending && !incoming_ ? 0 : 32;
    }

    // 样式移除时释放 GPU 资源，保留 CPU 数据以便重新登记图层。
    void deinitialize() {
        std::lock_guard lock(renderMutex_);
        discardGl(context_ != EGL_NO_CONTEXT && eglGetCurrentContext() == context_);
    }

    // 上下文已失效时只丢弃句柄，避免在另一个上下文中删除资源。
    void contextLost() {
        std::lock_guard lock(renderMutex_);
        discardGl(false);
    }

    // 一次回调可能同时交付选图、点选及错误，宿主按顺序读到队列为空。
    std::string takeMessage() {
        std::lock_guard lock(messageMutex_);
        if (messages_.empty()) return {};
        auto result = std::move(messages_.front());
        messages_.pop_front();
        return result;
    }

    // 仅针对连续重复的错误去重。每张新帧和每次点选都有独立的回执。
    void announce(std::string message, bool repeat = false) {
        if (message.empty()) return;
        std::lock_guard lock(messageMutex_);
        if (!repeat && message == latestError_) return;
        if (repeat) latestError_.clear();
        else latestError_ = message;
        messages_.push_back(std::move(message));
    }

private:
    // 一次只提交一张新纹理。旧画面被替换或新结果被丢弃后才接收下一项请求。
    void requestFrame(const ChartBaseView& view, double dpi, double widthMm) {
        std::lock_guard lock(workMutex_);
        if (!loadFailure_.empty()) throw std::runtime_error(loadFailure_);
        if (!sessionFailure_.empty()) throw std::runtime_error(sessionFailure_);
        if (failedView_ && *failedView_ == view) throw std::runtime_error(frameFailure_);
        if (requested_) return;
        failedView_.reset();
        requested_ = Request{view, dpi, ++nextSerial_, display_};
        requested_->display.settings.displayPixelsPerMm = dpi / 25.4;
        requested_->display.settings.displayWidthMm = widthMm;
        changed_.notify_one();
    }

    // 只零超时检查生产者栅栏。尚未就绪时在本帧继续画旧纹理。
    void consumeImage(const ChartBaseView& current, const ChartBaseView& desired, Clock::time_point now) {
        if (!incoming_) {
            std::lock_guard lock(workMutex_);
            incoming_ = std::exchange(ready_, std::nullopt);
        }
        if (!incoming_) return;
        auto& image = incoming_->image;
        // 改设置时已取消这份请求，跳过旧纹理的等待和发布，也不清除后续请求。
        if (image.serial < firstDisplaySerial_) {
            image.release();
            incoming_.reset();
            return;
        }
        const GLenum status = glClientWaitSync(image.fence, 0, 0);
        if (status == GL_TIMEOUT_EXPIRED) return;
        {
            std::lock_guard lock(workMutex_);
            requested_.reset();
        }
        if (status == GL_WAIT_FAILED) {
            image.release();
            incoming_.reset();
            throw std::runtime_error("不能读取后台海图纹理");
        }
        glDeleteSync(image.fence);
        image.fence = nullptr;
        if (!front_ || image.view == desired || (!(front_->view == desired) && image.overlaps(current))) {
            if (front_) front_->release();
            front_ = std::exchange(image, EncImage{});
            lastPaint_ = now;
            announce(std::move(incoming_->message), true);
            announce(std::move(incoming_->error));
        } else {
            image.release();
        }
        incoming_.reset();
    }

    // 画面对应的要素索引在工作线程，合成回调只投递点击或收取结果。
    bool requestPick(const PickRequest& work) {
        std::string message;
        {
            std::lock_guard lock(workMutex_);
            if (!pickResult_ || pickResult_->id != work.id || pickResult_->frame != work.frame) {
                pickRequest_ = work;
                changed_.notify_one();
                return true;
            }
            message = std::move(pickResult_->message);
            pickResult_.reset();
            if (pickRequest_ && pickRequest_->id == work.id) pickRequest_.reset();
        }
        if (!message.empty()) announce(std::move(message), true);
        return false;
    }

    // 在工作线程生成可共享的海图纹理，SDK 图元和点选始终由同一线程访问。
    void workLoop() {
        Resources assets;
        std::shared_ptr<EncWorkerContext> active;
        EncRenderTarget target;
        bool bound = false;
        bool initialized = false;
        std::uint64_t consumed = 0;
        const auto release = [&] {
            if (initialized) assets.quilt->release();
            if (bound) {
                target.release();
                active->unbind();
            }
            bound = false;
            initialized = false;
            drawnSerial_.store(0);
        };
        for (;;) {
            std::shared_ptr<EncWorkerContext> nextSession;
            std::optional<Request> work;
            std::optional<PickRequest> picked;
            {
                std::unique_lock lock(workMutex_);
                changed_.wait(lock, [&] {
                    return stop_.load() || session_ != active || (active &&
                        ((requested_ && requested_->serial != consumed) || pickRequest_));
                });
                if (stop_.load()) break;
                nextSession = session_;
                if (nextSession == active) {
                    picked = std::exchange(pickRequest_, std::nullopt);
                    if (!picked) {
                        work = requested_;
                        consumed = work->serial;
                    }
                }
            }
            if (nextSession != active) {
                release();
                active = std::move(nextSession);
                continue;
            }
            if (picked) {
                if (picked->frame == drawnSerial_.load()) {
                    std::string message;
                    try {
                        message = pick(*assets.quilt, *picked);
                    } catch (const std::exception& error) {
                        message = error.what();
                    }
                    std::lock_guard lock(workMutex_);
                    if (session_ == active && picked->frame >= firstDisplaySerial_) {
                        pickResult_ = PickResult{picked->frame, picked->id, std::move(message)};
                    }
                }
                continue;
            }
            // 在 workMutex_ 下核对会话与请求序号，避免旧设置的成功或失败覆盖新请求。
            const auto isCurrent = [&] {
                return !stop_.load() && session_ == active && requested_ && requested_->serial == work->serial;
            };
            try {
                if (!assets.quilt) {
                    assets.quilt = std::make_unique<ChartQuiltLayer>(catalog_, 64u * 1024u * 1024u,
                        enc::SencBuildSettings{work->dpi / 25.4, 2});
                }
                if (!bound) {
                    active->bind();
                    bound = true;
                }
                if (!initialized) {
                    assets.quilt->initialize(resolveGl, true);
                    initialized = true;
                }
                const auto cancelled = [&] {
                    std::lock_guard lock(workMutex_);
                    return !isCurrent();
                };
                auto frame = assets.quilt->prepare(work->view, cancelled);
                if (!frame) continue;
                drawnSerial_.store(0);
                assets.setScheme(symbolsDirectory_, work->display.scheme);
                if (cancelled()) continue;
                auto message = android_enc::frameMessage(*frame, work->display.settings, work->view.scaleDenominator);
                auto error = frame->errors().empty() ? std::string{} : frame->errors().front();
                auto image = paint(target, assets, *work, frame);
                {
                    std::lock_guard lock(workMutex_);
                    if (isCurrent()) {
                        ready_ = PublishedImage{std::exchange(image, EncImage{}), std::move(message), std::move(error)};
                        drawnSerial_.store(work->serial);
                        continue;
                    }
                }
                image.release();
            } catch (const std::exception& failure) {
                std::lock_guard lock(workMutex_);
                if (!assets.quilt) {
                    loadFailure_ = failure.what();
                    break;
                }
                if (isCurrent()) {
                    failedView_ = work->view;
                    frameFailure_ = failure.what();
                    requested_.reset();
                }
            }
        }
        release();
    }

    // 用和宿主相同的显示设置绘制带边缘缓冲的透明海图。
    EncImage paint(EncRenderTarget& target, const Resources& assets, const Request& work,
                   const std::shared_ptr<const ChartQuiltFrame>& frame) const {
        const Viewport viewport{0, 0, static_cast<int>(work.view.width), static_cast<int>(work.view.height)};
        return target.paint(work.view, work.serial, [&] {
            std::string error;
            if (!assets.quilt->drawGraphics(frame, viewport, work.display.settings, work.display.scheme,
                                            work.dpi, assets.symbols, nullptr, error)) {
                throw std::runtime_error(error);
            }
            assets.quilt->drawText(viewport);
        });
    }

    // 复用 enc 的 GLES 状态管理，在同一个视口叠加校准用十字。
    void drawMarkers(const ChartBaseView& view, const Viewport& viewport, double pixelRatio) {
        std::string error;
        if (!markersInitialized_) {
            if (!markers_.initialize(resolveGl, true, error)) {
                throw std::runtime_error(error);
            }
            markersInitialized_ = true;
        }
        std::vector<enc::gl::Vertex> vertices;
        vertices.reserve(ControlPoints.size() * 12);
        const float length = static_cast<float>(8. * pixelRatio);
        const float width = static_cast<float>(1.25 * pixelRatio);
        for (const auto point : ControlPoints) {
            const auto pixel = screenPoint(view, point);
            if (!pixel || (*pixel)[0] < -length || (*pixel)[0] > view.width + length ||
                (*pixel)[1] < -length || (*pixel)[1] > view.height + length) {
                continue;
            }
            const auto x = static_cast<float>((*pixel)[0] - view.width * .5);
            const auto y = static_cast<float>((*pixel)[1] - view.height * .5);
            appendCrossBar(vertices, x - length, y - width, x + length, y + width);
            appendCrossBar(vertices, x - width, y - length, x + width, y + length);
        }
        if (!markers_.upload(vertices, error)) {
            throw std::runtime_error(error);
        }
        enc::gl::Frame frame{};
        frame.localToClip[0] = static_cast<float>(2. / view.width);
        frame.localToClip[5] = static_cast<float>(-2. / view.height);
        frame.localToClip[10] = 1.f;
        frame.localToClip[14] = 1.f;
        frame.localToClip[15] = 1.f;
        frame.scissor = viewport;
        markers_.draw(frame);
    }

    // 优先报告点选位置真实画出的对象。沉船等小符号允许少量触摸偏移。
    std::string pick(const ChartQuiltLayer& quilt, const PickRequest& request) const {
        const auto [x, y] = request.pixel;
        auto hits = quilt.featuresAt(x, y);
        if (hits.empty() || hits.front().feature.objectClass == "DEPARE") {
            const std::array<std::array<int, 2>, 8> directions{{
                {{-1, 0}}, {{1, 0}}, {{0, -1}}, {{0, 1}},
                {{-1, -1}}, {{1, -1}}, {{-1, 1}}, {{1, 1}},
            }};
            for (const double radius : {2., 4., 6.}) {
                for (const auto direction : directions) {
                    const auto nearby = quilt.featuresAt(x + direction[0] * radius * request.pixelRatio,
                                                         y + direction[1] * radius * request.pixelRatio);
                    const auto small = std::find_if(nearby.begin(), nearby.end(), [](const auto& item) {
                        return item.feature.objectClass == "WRECKS" ||
                               item.feature.objectClass == "OBSTRN" ||
                               item.feature.objectClass == "UWTROC";
                    });
                    if (small != nearby.end()) {
                        // 仅把纠偏命中的小目标提到首项，保留点击处其余命中，不重复列出同一条记录。
                        const auto existing = std::find_if(hits.begin(), hits.end(), [&](const auto& item) {
                            return item.cellId == small->cellId && item.feature.recordId == small->feature.recordId &&
                                   item.feature.objectClass == small->feature.objectClass;
                        });
                        if (existing == hits.end()) hits.insert(hits.begin(), *small);
                        else std::rotate(hits.begin(), existing, existing + 1);
                        return android_enc::pickMessage(request.id, hits);
                    }
                }
            }
        }
        return android_enc::pickMessage(request.id, hits);
    }

    // 撤销旧会话，工作线程自行退绑定。样式重建时不等待在途重绘。
    void discardGl(bool contextAlive) {
        std::optional<PublishedImage> ready;
        std::shared_ptr<EncWorkerContext> retired;
        {
            std::lock_guard lock(workMutex_);
            retired = std::move(session_);
            ready = std::exchange(ready_, std::nullopt);
            requested_.reset();
            failedView_.reset();
            sessionFailure_.clear();
            pickRequest_.reset();
            pickResult_.reset();
        }
        changed_.notify_one();
        if (contextAlive) {
            if (ready) ready->image.release();
            if (incoming_) incoming_->image.release();
            if (front_) front_->release();
        }
        incoming_.reset();
        front_.reset();
        surface_.discard(contextAlive);
        lastView_.reset();
        if (contextAlive) {
            markers_.release();
        } else {
            markers_.contextLost();
        }
        markersInitialized_ = false;
        context_ = EGL_NO_CONTEXT;
    }

    const std::string catalogJson_;
    const enc::Catalog catalog_;
    const std::filesystem::path symbolsDirectory_;
    std::mutex workMutex_, renderMutex_, messageMutex_;
    std::condition_variable changed_;
    std::atomic<bool> stop_{false};
    std::atomic<std::uint64_t> drawnSerial_{0};
    std::shared_ptr<EncWorkerContext> session_;
    std::optional<Request> requested_;
    std::optional<PickRequest> pickRequest_;
    std::optional<PickResult> pickResult_;
    std::optional<PublishedImage> ready_;
    std::optional<ChartBaseView> failedView_;
    std::string loadFailure_, sessionFailure_, frameFailure_, latestError_;
    std::deque<std::string> messages_;
    android_enc::Display display_;
    std::uint64_t nextSerial_ = 0, firstDisplaySerial_ = 1;
    EGLContext context_ = EGL_NO_CONTEXT;
    GLint maxTextureSize_ = 0;
    EncSurface surface_;
    std::optional<PublishedImage> incoming_;
    std::optional<EncImage> front_;
    std::optional<ChartBaseView> lastView_;
    Clock::time_point lastMove_{}, lastPaint_{};
    enc::gl::OverlayRenderer markers_;
    bool markersInitialized_ = false;
    std::thread worker_;
};

std::mutex layersMutex;
std::unordered_map<jlong, std::shared_ptr<NativeLayer>> layers;
jlong nextHandle = 1;

// JNI 接口使用稳定编号。销毁后迟来的回调不会访问已经释放的对象。
std::shared_ptr<NativeLayer> nativeLayer(jlong handle) {
    std::lock_guard lock(layersMutex);
    const auto found = layers.find(handle);
    return found == layers.end() ? nullptr : found->second;
}

// 在 JNI 边界转译 C++ 错误，不向 VM 传播跨语言异常。
void reportFailure(const std::shared_ptr<NativeLayer>& layer, const char* detail) {
    if (layer) {
        layer->announce(detail);
    } else {
        __android_log_write(ANDROID_LOG_ERROR, LogTag, detail);
    }
}
} // namespace

// Kotlin 提供四个实际文件系统路径并接收原生图层编号。
extern "C" JNIEXPORT jlong JNICALL Java_com_mapboxenc_demo_NativeEnc_create(
    JNIEnv* env, jclass, jstring enc, jstring symbols, jstring dictionaries, jstring cache) {
    try {
        initAndroidGlyphs(env);
        auto catalog = readCatalog(jniString(env, enc), jniString(env, dictionaries), jniString(env, cache));
        auto layer = std::make_shared<NativeLayer>(std::move(catalog), jniString(env, symbols));
        std::lock_guard lock(layersMutex);
        const jlong handle = nextHandle++;
        layers.emplace(handle, std::move(layer));
        return handle;
    } catch (const std::exception& error) {
        const auto exception = env->FindClass("java/lang/IllegalStateException");
        if (exception) env->ThrowNew(exception, error.what());
        return 0;
    }
}

// 返回会话验证后的图幅目录，供 Android 清单和定位按钮使用。
extern "C" JNIEXPORT jstring JNICALL Java_com_mapboxenc_demo_NativeEnc_catalog(
    JNIEnv* env, jclass, jlong handle) {
    const auto layer = nativeLayer(handle);
    return layer ? env->NewStringUTF(layer->catalogJson().c_str()) : nullptr;
}

// 只在选中目录项时计算该单元的有效覆盖边界，失效的会话返回空值。
extern "C" JNIEXPORT jstring JNICALL Java_com_mapboxenc_demo_NativeEnc_coverage(
    JNIEnv* env, jclass, jlong handle, jstring cellId) {
    if (const auto layer = nativeLayer(handle)) {
        try {
            const auto lines = layer->coverage(jniString(env, cellId));
            return lines.empty() ? nullptr : env->NewStringUTF(lines.c_str());
        } catch (const std::exception& error) {
            reportFailure(layer, error.what());
        }
    }
    return nullptr;
}

// 界面一次提交当前所有选项，只有实际变化才使当前视口的离屏图像过期。
extern "C" JNIEXPORT void JNICALL Java_com_mapboxenc_demo_NativeEnc_setDisplay(
    JNIEnv* env, jclass, jlong handle, jstring json) {
    if (const auto layer = nativeLayer(handle)) {
        try {
            layer->setDisplay(android_enc::parseDisplay(jniString(env, json)));
        } catch (const std::exception& error) {
            reportFailure(layer, error.what());
        }
    }
}

// Mapbox 在渲染线程首次登记图层时绑定其 EGL 上下文。
extern "C" JNIEXPORT void JNICALL Java_com_mapboxenc_demo_NativeEnc_initialize(
    JNIEnv*, jclass, jlong handle) {
    if (const auto layer = nativeLayer(handle)) {
        try {
            layer->initialize();
        } catch (const std::exception& error) {
            reportFailure(layer, error.what());
        }
    }
}

// 按本帧相机合成，同时转交界面发起的视图像素查询。
extern "C" JNIEXPORT jint JNICALL Java_com_mapboxenc_demo_NativeEnc_render(
    JNIEnv*, jclass, jlong handle, jdouble latitude, jdouble longitude, jdouble zoom,
    jdouble pixelRatio, jdouble dpi, jdouble displayWidthMm, jdouble bearing, jdouble pitch,
    jboolean markers, jlong pickId, jdouble pickX, jdouble pickY) {
    if (const auto layer = nativeLayer(handle)) {
        try {
            return layer->render(latitude, longitude, zoom, pixelRatio, dpi, displayWidthMm,
                                 bearing, pitch, markers == JNI_TRUE, pickId, pickX, pickY);
        } catch (const std::exception& error) {
            reportFailure(layer, error.what());
        }
    }
    return -1;
}

// 从队首取出一条帧状态、点选或错误消息。
extern "C" JNIEXPORT jstring JNICALL Java_com_mapboxenc_demo_NativeEnc_takeMessage(
    JNIEnv* env, jclass, jlong handle) {
    const auto layer = nativeLayer(handle);
    const auto message = layer ? layer->takeMessage() : std::string{};
    return message.empty() ? nullptr : env->NewStringUTF(message.c_str());
}

// Style 移除时回收当前上下文中的 GL 对象。
extern "C" JNIEXPORT void JNICALL Java_com_mapboxenc_demo_NativeEnc_deinitialize(
    JNIEnv*, jclass, jlong handle) {
    if (const auto layer = nativeLayer(handle)) {
        layer->deinitialize();
    }
}

// 上下文丢失后只清理对它的引用。
extern "C" JNIEXPORT void JNICALL Java_com_mapboxenc_demo_NativeEnc_contextLost(
    JNIEnv*, jclass, jlong handle) {
    if (const auto layer = nativeLayer(handle)) {
        layer->contextLost();
    }
}

// 从登记表中注销。正在绘制的调用结束后才等候准备线程退出。
extern "C" JNIEXPORT void JNICALL Java_com_mapboxenc_demo_NativeEnc_destroy(
    JNIEnv*, jclass, jlong handle) {
    std::shared_ptr<NativeLayer> layer;
    {
        std::lock_guard lock(layersMutex);
        if (const auto found = layers.find(handle); found != layers.end()) {
            layer = std::move(found->second);
            layers.erase(found);
        }
    }
}
