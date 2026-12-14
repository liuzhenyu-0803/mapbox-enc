// 将 Android 字体度量和离屏绘制接入海图 SDK。
#pragma once

#include <jni.h>
#include <memory>

namespace enc::gl {
class ChartQuiltLayer;
class HazardSymbols;
}

// 在应用发起的 JNI 调用中解析字体类，供原生工作线程复用。
void initAndroidGlyphs(JNIEnv* env);

// 图层创建和配色变化时绑定本次绘制所使用的显示库色表。
void installAndroidGlyphs(enc::gl::ChartQuiltLayer& quilt,
                          const std::shared_ptr<const enc::gl::HazardSymbols>& atlas);
