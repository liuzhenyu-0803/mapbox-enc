// 海图工作线程拥有离屏 EGL 和 FBO，Mapbox 只采样已就绪的透明纹理。
#include "enc_surface.h"

#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace {
using enc::gl::ChartBaseView;

constexpr char VertexShader[] = R"(#version 300 es
uniform vec4 placement;
out vec2 uv;
void main() {
    uv = vec2(gl_VertexID & 1, gl_VertexID >> 1);
    gl_Position = vec4((2.0 * uv - 1.0) * placement.xy + placement.zw, 1.0, 1.0);
})";

constexpr char FragmentShader[] = R"(#version 300 es
precision highp float;
uniform sampler2D image;
in vec2 uv;
out vec4 color;
void main() {
    color = texture(image, uv);
})";

// 编译离屏纹理合成用的 ES 3 着色器，失败时交回宿主错误提示。
GLuint compile(GLenum type, const char* source) {
    const GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint ready = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ready);
    if (ready) return shader;
    glDeleteShader(shader);
    throw std::runtime_error("不能编译海图纹理合成着色器");
}
}

// 工作上下文仅需要一块 1×1 pbuffer。海图像素始终画到私有 FBO。
EncWorkerContext::EncWorkerContext(EGLDisplay display, EGLContext shared) : display_(display) {
    constexpr EGLint configAttributes[]{EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_NONE};
    EGLConfig config{};
    EGLint count = 0;
    if (!eglChooseConfig(display_, configAttributes, &config, 1, &count) || count == 0) {
        throw std::runtime_error("没有可用于海图后台绘制的 EGL 配置");
    }
    constexpr EGLint surfaceAttributes[]{EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    surface_ = eglCreatePbufferSurface(display_, config, surfaceAttributes);
    if (surface_ == EGL_NO_SURFACE) {
        throw std::runtime_error("不能创建海图后台 EGL 表面");
    }
    constexpr EGLint contextAttributes[]{EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    const auto previousApi = eglQueryAPI();
    if (eglBindAPI(EGL_OPENGL_ES_API)) {
        context_ = eglCreateContext(display_, config, shared, contextAttributes);
        eglBindAPI(previousApi);
    }
    if (context_ == EGL_NO_CONTEXT) {
        eglDestroySurface(display_, surface_);
        throw std::runtime_error("不能创建与 Mapbox 共享纹理的 EGL 上下文");
    }
}

// 工作线程退出上下文后，其最后一个引用才能释放 EGL 对象。
EncWorkerContext::~EncWorkerContext() {
    eglDestroyContext(display_, context_);
    eglDestroySurface(display_, surface_);
}

void EncWorkerContext::bind() const {
    if (!eglBindAPI(EGL_OPENGL_ES_API) || !eglMakeCurrent(display_, surface_, surface_, context_)) {
        throw std::runtime_error("不能绑定海图后台 EGL 上下文");
    }
}

void EncWorkerContext::unbind() const {
    eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
}

ChartBaseView EncSurface::bufferedView(ChartBaseView view, int maxTextureSize) {
    // 每侧留四分之一屏，保持像素奇偶性以便停稳后逐像素对齐。
    const auto expand = [maxTextureSize](double size) {
        const auto pixels = static_cast<int>(size);
        const int padding = std::max(0, std::min(pixels / 4, (maxTextureSize - pixels) / 2));
        return pixels + 2 * padding;
    };
    view.width = expand(view.width);
    view.height = expand(view.height);
    return view;
}

bool EncImage::covers(const ChartBaseView& current) const {
    return std::abs(std::remainder(current.centerX - view.centerX, 1.)) + current.width / (2. * current.worldPixels)
               <= view.width / (2. * view.worldPixels) &&
           std::abs(current.centerY - view.centerY) + current.height / (2. * current.worldPixels)
               <= view.height / (2. * view.worldPixels);
}

bool EncImage::overlaps(const ChartBaseView& current) const {
    return std::abs(std::remainder(current.centerX - view.centerX, 1.)) <
               current.width / (2. * current.worldPixels) + view.width / (2. * view.worldPixels) &&
           std::abs(current.centerY - view.centerY) <
               current.height / (2. * current.worldPixels) + view.height / (2. * view.worldPixels);
}

void EncImage::release() {
    if (fence) glDeleteSync(fence);
    if (texture) glDeleteTextures(1, &texture);
    *this = {};
}

void EncSurface::initialize() {
    const auto vertex = compile(GL_VERTEX_SHADER, VertexShader);
    GLuint fragment = 0;
    try {
        fragment = compile(GL_FRAGMENT_SHADER, FragmentShader);
    } catch (...) {
        glDeleteShader(vertex);
        throw;
    }
    const auto program = glCreateProgram();
    glAttachShader(program, vertex);
    glAttachShader(program, fragment);
    glLinkProgram(program);
    glDeleteShader(vertex);
    glDeleteShader(fragment);
    GLint ready = GL_FALSE;
    glGetProgramiv(program, GL_LINK_STATUS, &ready);
    if (!ready) {
        glDeleteProgram(program);
        throw std::runtime_error("不能创建海图纹理合成程序");
    }
    program_ = program;
    placement_ = glGetUniformLocation(program_, "placement");
    glGenVertexArrays(1, &vao_);
}

EncImage EncRenderTarget::paint(const ChartBaseView& view, std::uint64_t serial, const std::function<void()>& draw) {
    if (!target_) glGenFramebuffers(1, &target_);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target_);
    const auto width = static_cast<GLsizei>(view.width);
    const auto height = static_cast<GLsizei>(view.height);
    EncImage image{view, serial};
    glGenTextures(1, &image.texture);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, image.texture);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, width, height);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(GL_TEXTURE_2D, 0);
    glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, image.texture, 0);
    try {
        if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            throw std::runtime_error("不能创建海图颜色附件");
        }
        glViewport(0, 0, width, height);
        constexpr GLfloat transparent[]{0.f, 0.f, 0.f, 0.f};
        glClearBufferfv(GL_COLOR, 0, transparent);
        draw();
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
        image.fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (!image.fence) throw std::runtime_error("不能同步海图纹理");
        glFlush();
    } catch (...) {
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
        image.release();
        throw;
    }
    return image;
}

void EncRenderTarget::release() {
    glDeleteFramebuffers(1, &target_);
    target_ = 0;
}

void EncSurface::composite(const ChartBaseView& view, const EncImage& image) {
    const auto& cached = image.view;
    const double scale = view.worldPixels / cached.worldPixels;
    const double sx = scale * cached.width / view.width, sy = scale * cached.height / view.height;
    const double x = 2. * std::remainder(cached.centerX - view.centerX, 1.) * view.worldPixels / view.width;
    const double y = -2. * (cached.centerY - view.centerY) * view.worldPixels / view.height;
    if (std::abs(x) >= 1. + sx || std::abs(y) >= 1. + sy) return;
    if (!program_) initialize();
    // 自定义图层按 Mapbox 回调契约设置自己的绘制状态，保留宿主目标、视口和剪裁。
    glEnable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glDisable(GL_CULL_FACE);
    glDisable(GL_SAMPLE_ALPHA_TO_COVERAGE);
    glDisable(GL_SAMPLE_COVERAGE);
    glDisable(GL_RASTERIZER_DISCARD);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    // 离屏像素已预乘 alpha，过滤透明边缘时仍保持底图可见。
    glBlendEquation(GL_FUNC_ADD);
    glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    glUseProgram(program_);
    glBindVertexArray(vao_);
    glActiveTexture(GL_TEXTURE0);
    glBindSampler(0, 0);
    glBindTexture(GL_TEXTURE_2D, image.texture);
    glUniform4f(placement_, static_cast<float>(sx), static_cast<float>(sy),
                 static_cast<float>(x), static_cast<float>(y));
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

void EncSurface::discard(bool contextAlive) {
    if (contextAlive) {
        glDeleteVertexArrays(1, &vao_);
        glDeleteProgram(program_);
    }
    *this = EncSurface{};
}
