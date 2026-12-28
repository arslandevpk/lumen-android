#include "VulkanPresetRenderer.h"
#include "AudioDspProcessor.h"
#include <stdexcept>
#include <cstring>
#include <cstdio>

// Vulkan entry point
extern "C" {

JNIEXPORT jlong JNICALL
Java_com_lumen_viz_ui_VulkanNative_create(JNIEnv* env, jobject thiz,
                                          jobject surfaceObject,
                                          jobject assetsObject,
                                          jstring presetId) {
    ANativeWindow* window = ANativeWindow_fromSurface(env, surfaceObject);
    AAssetManager* assets = AAssetManager_fromJava(env, assetsObject);
    const char* preset = env->GetStringUTFChars(presetId, nullptr);

    VulkanPresetRenderer* renderer = nullptr;
    try {
        renderer = new VulkanPresetRenderer();
        if (!renderer->initialize(window, assets, preset)) {
            delete renderer;
            renderer = nullptr;
        }
    } catch (...) {
        delete renderer;
        renderer = nullptr;
    }

    env->ReleaseStringUTFChars(presetId, preset);
    ANativeWindow_release(window);
    return reinterpret_cast<jlong>(renderer);
}

JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_VulkanNative_resize(JNIEnv* env, jobject thiz,
                                          jlong handle,
                                          jint width,
                                          jint height) {
    auto* renderer = reinterpret_cast<VulkanPresetRenderer*>(handle);
    if (renderer) {
        renderer->resize(static_cast<uint32_t>(width), static_cast<uint32_t>(height));
    }
}

JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_VulkanNative_render(JNIEnv* env, jobject thiz,
                                          jlong handle,
                                          jfloatArray monoPcm,
                                          jfloatArray bands,
                                          jfloatArray spectrum,
                                          jfloat intensity,
                                          jint sampleRateHz,
                                          jlong frameTimeNanos) {
    auto* renderer = reinterpret_cast<VulkanPresetRenderer*>(handle);
    if (!renderer) return;

    jsize pcmLen = env->GetArrayLength(monoPcm);
    jfloat* pcmData = env->GetFloatArrayElements(monoPcm, nullptr);

    jsize bandLen = env->GetArrayLength(bands);
    jfloat* bandData = env->GetFloatArrayElements(bands, nullptr);

    jsize spectrumLen = env->GetArrayLength(spectrum);
    jfloat* spectrumData = env->GetFloatArrayElements(spectrum, nullptr);

    renderer->render(pcmData, pcmLen, bandData, bandLen,
                     spectrumData, spectrumLen, intensity,
                     static_cast<int32_t>(sampleRateHz), static_cast<int64_t>(frameTimeNanos));

    env->ReleaseFloatArrayElements(monoPcm, pcmData, JNI_ABORT);
    env->ReleaseFloatArrayElements(bands, bandData, JNI_ABORT);
    env->ReleaseFloatArrayElements(spectrum, spectrumData, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_VulkanNative_destroy(JNIEnv* env, jobject thiz, jlong handle) {
    auto* renderer = reinterpret_cast<VulkanPresetRenderer*>(handle);
    if (renderer) {
        renderer->release();
        delete renderer;
    }
}

} // extern "C"
