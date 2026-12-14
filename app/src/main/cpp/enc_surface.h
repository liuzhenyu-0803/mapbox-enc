// 后台绘制透明海图纹理，在 Mapbox 当前相机下合成。
#pragma once

#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <enc/gl/map_camera.h>

#include <cstdint>
#include <functional>

// 在 Mapbox 上下文有效时创建，在海图工作线程绑定。显示连接由宿主管理。
class EncWorkerContext {
public:
    EncWorkerContext(EGLDisplay display, EGLContext shared);
    ~EncWorkerContext();
    EncWorkerContext(const EncWorkerContext&) = delete;
    EncWorkerContext& operator=(const EncWorkerContext&) = delete;

    // 工作线程进入或离开自己的离屏上下文。
    void bind() const;
    void unbind() const;

private:
    EGLDisplay display_;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
};

// 工作线程发布后不再写入纹理。只有持有这一结果的一方可以释放它。
struct EncImage {
    enc::gl::ChartBaseView view{};
    std::uint64_t serial = 0;
    GLuint texture = 0;
    GLsync fence = nullptr;

    // 判断缓存地理范围与当前视口的关系。
    bool covers(const enc::gl::ChartBaseView&) const;
    bool overlaps(const enc::gl::ChartBaseView&) const;

    // 在共享上下文中删除纹理和栅栏。上下文失效时由 EGL 回收共享组。
    void release();
};

// 海图工作线程私有的 FBO。每次绘制输出一张独立、不可变的纹理。
class EncRenderTarget {
public:
    // 绘制面、线和符号后提交生产者栅栏，返回可跨上下文读取的纹理。
    EncImage paint(const enc::gl::ChartBaseView&, std::uint64_t serial, const std::function<void()>& draw);
    void release();

private:
    GLuint target_ = 0;
};

// Mapbox 渲染线程只合成已经就绪的共享纹理。
class EncSurface {
public:
    // 为拖动保留一圈图幅画面，尺寸受当前 GLES 设备限制。
    static enc::gl::ChartBaseView bufferedView(enc::gl::ChartBaseView view, int maxTextureSize);

    // 将缓存依照当前 Web Mercator 相机投影到宿主颜色附件。
    void composite(const enc::gl::ChartBaseView& view, const EncImage& image);

    // 上下文有效时删除对象，否则仅撤销本地句柄。
    void discard(bool contextAlive);

private:
    // 首次绘制时创建着色器和顶点数组。
    void initialize();

    GLuint program_ = 0, vao_ = 0;
    GLint placement_ = -1;
};
