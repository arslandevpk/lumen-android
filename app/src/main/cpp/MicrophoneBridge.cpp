#include <jni.h>
#include <cstring>
#include <oboe/Oboe.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <memory>

namespace {
constexpr uint32_t kCapacity = 16384;
constexpr int kReadValues = 1024;

class Microphone final : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    ~Microphone() {
        if (stream) {
            stream->requestStop();
            stream->close();
        }
    }

    bool open(int deviceId, int wantedChannels) {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Input);
        builder.setAudioApi(oboe::AudioApi::AAudio);
        builder.setInputPreset(oboe::InputPreset::Unprocessed);
        builder.setFormat(oboe::AudioFormat::Float);
        builder.setChannelCount(wantedChannels);
        builder.setPerformanceMode(oboe::PerformanceMode::LowLatency);
        builder.setSampleRateConversionQuality(oboe::SampleRateConversionQuality::None);
        builder.setDeviceId(deviceId);
        builder.setDataCallback(this);
        builder.setErrorCallback(this);
        for (auto sharing : {oboe::SharingMode::Exclusive, oboe::SharingMode::Shared}) {
            builder.setSharingMode(sharing);
            if (builder.openStream(stream) != oboe::Result::OK) continue;
            channels = stream->getChannelCount();
            if (channels == wantedChannels && stream->getFormat() == oboe::AudioFormat::Float) {
                stream->setBufferSizeInFrames(stream->getFramesPerBurst() * 2);
                if (stream->requestStart() == oboe::Result::OK) return true;
            }
            stream->close();
            stream.reset();
        }
        return false;
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream*, void* data, int32_t frames) override {
        const auto* samples = static_cast<const float*>(data);
        const uint32_t write = written.load(std::memory_order_relaxed);
        const uint32_t read = consumed.load(std::memory_order_acquire);
        const uint32_t count = static_cast<uint32_t>(frames * channels);
        if (count > kCapacity - (write - read)) {
            droppedFrames.fetch_add(frames, std::memory_order_relaxed);
            return oboe::DataCallbackResult::Continue;
        }
        for (uint32_t i = 0; i < count; ++i) ring[(write + i) % kCapacity] = samples[i];
        written.store(write + count, std::memory_order_release);
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream*, oboe::Result error) override {
        failure.store(static_cast<int>(error), std::memory_order_release);
    }

    int read(float* output, int maxValues) {
        const int error = failure.load(std::memory_order_acquire);
        if (error != 0) return error;
        const uint32_t read = consumed.load(std::memory_order_relaxed);
        const uint32_t write = written.load(std::memory_order_acquire);
        const uint32_t count = std::min(write - read, static_cast<uint32_t>(maxValues / channels * channels));
        for (uint32_t i = 0; i < count; ++i) output[i] = ring[(read + i) % kCapacity];
        consumed.store(read + count, std::memory_order_release);
        return static_cast<int>(count);
    }

    std::shared_ptr<oboe::AudioStream> stream;
    int channels = 0;
    std::atomic<uint32_t> droppedFrames{0};

private:
    std::array<float, kCapacity> ring{};
    std::atomic<uint32_t> written{0}, consumed{0};
    std::atomic<int> failure{0};
};

Microphone* mic(jlong handle) { return reinterpret_cast<Microphone*>(handle); }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_lumen_viz_audio_OboeMicrophone_open(JNIEnv*, jobject, jint device, jint channels) {
    auto input = std::make_unique<Microphone>();
    if (!input->open(device, channels)) return 0;
    return reinterpret_cast<jlong>(input.release());
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_lumen_viz_audio_OboeMicrophone_info(JNIEnv* env, jobject, jlong handle) {
    auto& stream = *mic(handle)->stream;
    const jint values[] = {stream.getSampleRate(), stream.getChannelCount(), stream.getDeviceId(),
                           stream.getFramesPerBurst(), stream.getBufferSizeInFrames(),
                           static_cast<jint>(stream.getSharingMode())};
    auto result = env->NewIntArray(6);
    if (result) env->SetIntArrayRegion(result, 0, 6, values);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_lumen_viz_audio_OboeMicrophone_read(JNIEnv* env, jobject, jlong handle, jfloatArray output) {
    float values[kReadValues];
    const int count = mic(handle)->read(values, std::min<int>(kReadValues, env->GetArrayLength(output)));
    if (count > 0) env->SetFloatArrayRegion(output, 0, count, values);
    return count;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_lumen_viz_audio_OboeMicrophone_takeDroppedFrames(JNIEnv*, jobject, jlong handle) {
    return mic(handle)->droppedFrames.exchange(0, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_lumen_viz_audio_OboeMicrophone_close(JNIEnv*, jobject, jlong handle) {
    delete mic(handle);
}
