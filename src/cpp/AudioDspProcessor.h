#pragma once
#include <cstddef>
#include <cstdint>

/**
 * AudioDSPProcessor computes smoothed bands, transient beatPulse,
 * normalization, and spectrum analysis for Vulkan rendering.
 */
class AudioDSPProcessor {
public:
    AudioDSPProcessor();
    ~AudioDSPProcessor();

    void process(const float* pcm, size_t pcmCount, int32_t sampleRate);
    void reset();

    // Getters for processed audio parameters
    float getBass() const { return m_bass; }
    float getMid() const { return m_mid; }
    float getTreble() const { return m_treble; }
    float getBeatPulse() const { return m_beatPulse; }
    float getIntensity() const { return m_intensity; }
    float getGain() const { return m_gain; }

    const float* getSpectrum() const { return m_spectrum; }
    size_t getSpectrumSize() const { return 128; }
    const float* getBands() const { return m_bands; }
    size_t getBandsSize() const { return 48; }

    // New interface for JNI/VulkanPresetRenderer
    void processFrame(const float* pcm, size_t pcmCount, int32_t sampleRate);
    float getBeatFrac() const { return m_beatPulse; }
    float getGain() const { return m_gain; }
    const float* getOutputSpectrum() const { return m_spectrum; }
    size_t getOutputSpectrumSize() const { return 128; }
    void setExternalSpectrum(const float* data, size_t count);

private:
    // Analysis state
    float m_bands[48];      // Bass, mid, treble bands
    float m_spectrum[128];  // Full spectrum analysis
    float m_bass = 0.0f;
    float m_mid = 0.0f;
    float m_treble = 0.0f;
    float m_beatPulse = 0.0f;
    float m_intensity = 0.0f;
    float m_gain = 1.0f;

    // Transient detection with rolling average
    float m_transientRMS = 0.0f;
    float m_transientThreshold = 0.15f;

    // Envelope smoothing (fast attack, slow decay)
    float m_bassEnvelope = 0.0f;
    float m_midEnvelope = 0.0f;
    float m_trebleEnvelope = 0.0f;
    float m_transientEnvelope = 0.0f;

    // differential gain control
    float m_averageRMS = 0.0f;
    float m_peakRMS = 0.0f;

    void computeAverages(const float* pcm, size_t count);
    void computeBands(const float* spectrum, size_t count);
    void computeTransient(const float* rms, int32_t sampleRate, int64_t frameTime);
    void applyGainNormalizer();
    void applyEnvelopeSmoothing();
};
