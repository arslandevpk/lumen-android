#include <jni.h>
#include <projectM-4/projectM.h>
#include <GLES3/gl3.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <android/log.h>

namespace {
projectm_handle renderer(jlong handle) {
    return reinterpret_cast<projectm_handle>(static_cast<std::intptr_t>(handle));
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_lumen_viz_ui_MilkdropNative_create(JNIEnv* env, jobject, jstring presetPath, jbyteArray error) {
    const char* path = env->GetStringUTFChars(presetPath, nullptr);
    if (!path) return 0;
    auto instance = projectm_create();
    if (instance) {
        projectm_set_mesh_size(instance, 24, 52);
        projectm_set_fps(instance, 120);
        char failure[512] = {};
        projectm_set_preset_switch_failed_event_callback(instance,
            [](const char*, const char* message, void* data) {
                std::snprintf(static_cast<char*>(data), 512, "%s",
                              message && *message ? message : "Preset load failed");
                __android_log_print(ANDROID_LOG_ERROR, "LumenMilkdrop", "%s",
                                    message ? message : "Preset load failed");
            }, failure);
        projectm_load_preset_file(instance, path, false);
        projectm_set_preset_switch_failed_event_callback(instance, nullptr, nullptr);
        if (failure[0]) {
            if (error) {
                const auto length = static_cast<jsize>(std::strlen(failure));
                const auto capacity = env->GetArrayLength(error);
                env->SetByteArrayRegion(error, 0, length < capacity ? length : capacity,
                                        reinterpret_cast<const jbyte*>(failure));
            }
            projectm_destroy(instance);
            instance = nullptr;
        }
    }
    env->ReleaseStringUTFChars(presetPath, path);
    return static_cast<jlong>(reinterpret_cast<std::intptr_t>(instance));
}

extern "C" JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_MilkdropNative_resize(JNIEnv*, jobject, jlong handle, jint width, jint height) {
    glViewport(0, 0, width, height);
    projectm_set_window_size(renderer(handle), width, height);
}

extern "C" JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_MilkdropNative_render(JNIEnv* env, jobject, jlong handle,
                                           jfloatArray pcm, jint channels) {
    auto instance = renderer(handle);
    if (pcm && (channels == 1 || channels == 2)) {
        auto* samples = env->GetFloatArrayElements(pcm, nullptr);
        if (samples) {
            const auto frames = env->GetArrayLength(pcm) / channels;
            projectm_pcm_add_float(instance, samples, frames,
                                   channels == 2 ? PROJECTM_STEREO : PROJECTM_MONO);
            env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
        }
    }
    projectm_opengl_render_frame(instance);
}

extern "C" JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_MilkdropNative_destroy(JNIEnv*, jobject, jlong handle) {
    projectm_destroy(renderer(handle));
}
