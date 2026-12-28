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

  void process(const float *pcm, size_t pcmCount, int32_t sampleRate);
  void reset();

  // Last 512 mono samples, oldest first. Render thread only.
  float recent(unsigned i) const { return ring[(pos + 512 + i) % N]; }

  // Getters for processed audio parameters
  float getBass() const { return m_bass; }
  float getMid() const { return m_mid; }
  float getTreble() const { return m_treble; }
  float getBeatPulse() const { return m_beatPulse; }
  float getIntensity() const { return m_intensity; }
  float getGain() const { return m_gain; }

  const float *getSpectrum() const { return m_spectrum; }
  size_t getSpectrumSize() const { return 128; }
  const float *getBands() const { return m_bands; }
  size_t getBandsSize() const { return 48; }

  // New interface for JNI/VulkanPresetRenderer
  void processFrame(const float *pcm, size_t pcmCount, int32_t sampleRate);
  float getBeatFrac() const { return m_beatPulse; }
  const float *getOutputSpectrum() const { return m_spectrum; }
  size_t getOutputSpectrumSize() const { return 128; }
  void setExternalSpectrum(const float *data, size_t count);

private:
  // Analysis state
  float m_bands[48];     // Bass, mid, treble bands
  float m_spectrum[128]; // Full spectrum analysis
  float m_bass = 0.0f;
  float m_mid = 0.0f;
  float m_treble = 0.0f;
  float m_beatPulse = 0.0f;
  float m_intensity = 0.0f;
  float m_gain = 1.0f;

  static constexpr unsigned N = 1024;
  float ring[N]{}, average = 0;
  unsigned pos = 0, pending = 0;
  float cooldown = 0, previousRms = 0, binPeak[128]{};
  int rate = 0;
  void analyze();
};
