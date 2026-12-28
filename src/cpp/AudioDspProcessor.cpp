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
    float rmsSum = 0.0f;
    float peak = 0.0f;

    for (size_t i = 0; i < count; ++i) {
        float sample = pcm[i];
        float absSample = fabsf(sample);

        // Track true peak
        if (absSample > peak) {
            peak = absSample;
        }

        // Accumulate sum of squares for RMS
        rmsSum += sample * sample;
    }

    float currentRMS = sqrtf(rmsSum / (count + 1e-9f));

    // Smooth running RMS
    m_peakRMS = m_peakRMS * 0.9f + currentRMS * 0.1f;

    // Running average
    static constexpr float smoothing = 0.1f;
    m_averageRMS = m_averageRMS * (1.0f - smoothing) + currentRMS * smoothing;

    // Gain normalization
    const float normalizerTarget = 0.7f;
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
    // Soft limiter
    m_gain = std::clamp(m_gain, 0.5f, 3.0f);
}

// ── External spectrum injection (from JNI FFT data) ────────────

void AudioDSPProcessor::setExternalSpectrum(const float* data, size_t count) {
    size_t copyLen = count < 128 ? count : 128;
    for (size_t i = 0; i < 128; ++i)
        m_spectrum[i] = (i < copyLen) ? data[i] : 0.0f;
}

// ── processFrame() — entry point for Vulkan renderer ───────────

void AudioDSPProcessor::processFrame(const float* pcm, size_t pcmCount, int32_t sampleRate) {
    if (!pcm || pcmCount == 0) return;
    process(pcm, pcmCount, sampleRate);
}

// ── process() — internal analysis pipeline ─────────────────────

void AudioDSPProcessor::applyEnvelopeSmoothing() {
    // Smooth bass/mid/treble transitions against envelope state
    const float attack = 0.3f;
    const float decay  = 0.02f;

    // Fast attack / slow decay on each band envelope
    if (m_bass > m_bassEnvelope) {
        m_bassEnvelope += (m_bass - m_bassEnvelope) * attack;
    } else {
        m_bassEnvelope -= (m_bassEnvelope - m_bass) * decay;
    }
    if (m_mid > m_midEnvelope) {
        m_midEnvelope += (m_mid - m_midEnvelope) * attack;
    } else {
        m_midEnvelope -= (m_midEnvelope - m_mid) * decay;
    }
    if (m_treble > m_trebleEnvelope) {
        m_trebleEnvelope += (m_treble - m_trebleEnvelope) * attack;
    } else {
        m_trebleEnvelope -= (m_trebleEnvelope - m_treble) * decay;
    }

    // Apply smoothed values back
    m_bass   = m_bassEnvelope;
    m_mid    = m_midEnvelope;
    m_treble = m_trebleEnvelope;
}

void AudioDSPProcessor::process(const float* pcm, size_t pcmCount, int32_t sampleRate) {
    // Build a simple magnitude spectrum from PCM by time-domain windowing.
    // This is a fallback when no FFT is available from the caller.
    // For proper frequency analysis, the caller should provide FFT data
    // via setExternalSpectrum() before calling processFrame().

    float spectrum[128];
    for (int i = 0; i < 128; ++i) spectrum[i] = 0.0f;

    if (pcmCount > 0) {
        size_t binsPerSegment = std::max(pcmCount / 128, size_t(1));
        for (size_t i = 0; i < 128 && i * binsPerSegment < pcmCount; ++i) {
            size_t start = i * binsPerSegment;
            size_t end   = std::min(start + binsPerSegment, pcmCount);
            float sum = 0.0f;
            for (size_t j = start; j < end; ++j)
                sum += fabsf(pcm[j]);
            spectrum[i] = sum / (end - start);
        }
    }

    computeAverages(pcm, pcmCount);
    computeBands(spectrum, 128);
    computeTransient(&m_averageRMS, sampleRate, 0);
    applyGainNormalizer();
    applyEnvelopeSmoothing();

    // Copy to output
    for (int i = 0; i < 128; ++i)
        m_spectrum[i] = spectrum[i];

    // Band distribution
    for (int i = 0; i < 48; ++i)
        m_bands[i] = (i < 12) ? m_bass : m_mid;
}
