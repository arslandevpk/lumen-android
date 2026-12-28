#include "AudioDspProcessor.h"

AudioDSPProcessor::AudioDSPProcessor() {
    reset();
}

AudioDSPProcessor::~AudioDSPProcessor() = default;

void AudioDSPProcessor::reset() {
    for (int i = 0; i < 48; ++i) m_bands[i] = 0.0f;
    for (int i = 0; i < 128; ++i) m_spectrum[i] = 0.0f;

    m_bass = 0.0f;
    m_mid = 0.0f;
    m_treble = 0.0f;
    m_beatPulse = 0.0f;
    m_intensity = 0.0f;
    m_gain = 1.0f;
    m_transientRMS = 0.0f;
    m_bassEnvelope = 0.0f;
    m_midEnvelope = 0.0f;
    m_trebleEnvelope = 0.0f;
    m_transientEnvelope = 0.0f;
    m_averageRMS = 0.0f;
    m_peakRMS = 0.0f;
}

void AudioDSPProcessor::computeAverages(const float* pcm, size_t count) {
    float sumRMS = 0.0f;
    float peakRMS = 0.0f;

    for (size_t i = 0; i < count; ++i) {
        float sample = pcm[i];
        float absSample = fabsf(sample);

        // Running peak for normalization
        if (absSample > m_peakRMS) {
            m_peakRMS = absSample;
        }

        // RMS - windowed over last 256 samples
        m_peakRMS += absSample * absSample;
    }

    m_peakRMS = sqrtf(m_peakRMS / count);

    // Update running average (smoother response)
    static constexpr float smoothing = 0.1f;
    m_averageRMS = m_averageRMS * (1.0f - smoothing) + m_peakRMS * smoothing;

    // Gain normalization target
    const float normalizerTarget = 0.7f;  // Keep output between 0.7-0.9 for good visual impact
    m_gain = normalizerTarget / (m_averageRMS + 1e-6f);
    m_gain = std::clamp(m_gain, 0.5f, 3.0f);
}

void AudioDSPProcessor::computeBands(const float* spectrum, size_t count) {
    // 0-11: Bass, 12-47: Mid, 48-127: Treble
    float bassSum = 0.0f;
    float midSum = 0.0f;
    float trebleSum = 0.0f;

    for (size_t i = 0; i < count; ++i) {
        if (i < 12) {
            bassSum += spectrum[i];
        } else if (i < 48) {
            midSum += spectrum[i];
        } else {
            trebleSum += spectrum[i];
        }
    }

    m_bass = bassSum / 12.0f;
    m_mid = midSum / 36.0f;
    m_treble = trebleSum / 80.0f;
}

void AudioDSPProcessor::computeTransient(const float* rms, int32_t sampleRate, int64_t frameTime) {
    if (m_averageRMS > m_transientThreshold) {
        // Transient spike detected
        float spike = (m_averageRMS - m_transientRMS) / (m_transientRMS + 1e-6f);
        m_transientRMS = m_averageRMS;

        // Beat pulse with fast attack, slow decay (0.9s release)
        float attackFactor = spike * 1.5f;
        m_beatPulse += attackFactor * 0.8f;
    }

    // Envelope decay
    const float attackSpeed = 0.9f;  // Fast attack
    const float decaySpeed = 0.004f;  // Slow decay ~0.25s to 0.5s

    if (m_averageRMS > m_transientRMS) {
        // Attack
        m_transientEnvelope += (m_averageRMS - m_transientRMS) * attackSpeed;
        m_transientRMS = m_averageRMS;
    } else {
        // Decay
        float decayAmount = (m_transientRMS - m_averageRMS) * decaySpeed;
        m_transientRMS -= decayAmount;
        if (m_transientRMS < m_transientThreshold) m_transientRMS = m_transientThreshold;
    }

    m_beatPulse = m_transientEnvelope;
    m_beatPulse = std::clamp(m_beatPulse, 0.0f, 1.0f);

    // Composite intensity from all three bands
    m_intensity = (m_bass * 0.5f + m_mid * 0.3f + m_treble * 0.2f);
    m_intensity = std::clamp(m_intensity, 0.0f, 1.0f);
}

void AudioDSPProcessor::applyGainNormalizer() {
    // Soft limiter to prevent harsh clipping
    if (m_gain > 1.0f) {
        if (m_gain > 3.0f) m_gain = 3.0f;
    } else {
        // Gentle boost for quiet audio
        if (m_gain < 0.5f) m_gain = 0.5f;
    }
}

void AudioDSPProcessor::applyEnvelopeSmoothing() {
    // Smooth bass/mid/treble transitions
    const float attack = 0.2f;
    const float decay = 0.002f;

    m_bass = m_bass * (1.0f - attack) + m_bass * attack;
    m_mid = m_mid * (1.0f - attack) + m_mid * attack;
    m_treble = m_treble * (1.0f - attack) + m_treble * attack;
}

void AudioDSPProcessor::process(const float* pcm, size_t pcmCount, int32_t sampleRate) {
    // Compute spectrum via FFT-like binning (since we have FloatArray, can do simple windowed average)
    // For simplicity in this demo, we'll do a simple frequency binning

    float spectrum[128];
    for (int i = 0; i < 128; ++i) {
        int startIdx = (i * pcmCount) / 256; // Rough estimate
        int endIdx = ((i + 1) * pcmCount) / 256;
        if (endIdx > pcmCount) endIdx = pcmCount;

        float sum = 0.0f;
        for (int j = startIdx; j < endIdx; ++j) {
            sum += fabsf(pcm[j]);
        }
        spectrum[i] = sum / (endIdx - startIdx);
    }

    computeAverages(pcm, pcmCount);
    computeBands(spectrum, 128);
    computeTransient(&m_averageRMS, sampleRate, 0);
    applyGainNormalizer();
    applyEnvelopeSmoothing();

    // Copy to output
    for (int i = 0; i < 128; ++i) {
        m_spectrum[i] = spectrum[i];
    }

    for (int i = 0; i < 48; ++i) {
        m_bands[i] = (i < 12) ? m_bass : ((i < 48) ? m_mid : m_treble);
    }
}
