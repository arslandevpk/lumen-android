#include "AudioDspProcessor.h"
#include <algorithm>
#include <cmath>
#include <complex>
AudioDSPProcessor::AudioDSPProcessor() : m_bands{}, m_spectrum{} {}
AudioDSPProcessor::~AudioDSPProcessor() = default;
void AudioDSPProcessor::reset() { *this = AudioDSPProcessor{}; }
static float clean(float x) {
  return std::isfinite(x) ? std::clamp(x, -1.f, 1.f) : 0.f;
}
void AudioDSPProcessor::processFrame(const float *p, size_t n, int32_t hz) {
  process(p, n, hz);
}
void AudioDSPProcessor::process(const float *p, size_t n, int32_t hz) {
  if (!p || !n || hz < 8000 || hz > 384000) {
    reset();
    return;
  }
  if (rate != hz) {
    reset();
    rate = hz;
  }
  for (size_t i = 0; i < n; i++) {
    ring[pos] = clean(p[i]);
    pos = (pos + 1) % N;
    if (++pending == N / 2) {
      pending = 0;
      analyze();
    }
  }
}
void AudioDSPProcessor::setExternalSpectrum(const float *p, size_t n) {
  for (unsigned i = 0; i < 128; i++)
    m_spectrum[i] = p && i < n ? std::abs(clean(p[i])) : 0;
}
void AudioDSPProcessor::analyze() {
  using C = std::complex<float>;
  constexpr float tau = 6.28318530718f;
  C x[N];
  float energy = 0;
  for (unsigned i = 0; i < N; i++) {
    float v = ring[(pos + i) % N];
    energy += v * v;
    x[i] = v * (.5f - .5f * std::cos(tau * i / N));
  }
  // Iterative radix-2 transform with bit-reversed input.
  for (unsigned i = 1, j = 0; i < N; i++) {
    unsigned b = N / 2;
    while (j & b) {
      j ^= b;
      b >>= 1;
    }
    j ^= b;
    if (i < j)
      std::swap(x[i], x[j]);
  }
  for (unsigned len = 2; len <= N; len *= 2) {
    C step = std::polar(1.f, -tau / len);
    for (unsigned i = 0; i < N; i += len) {
      C w = 1;
      for (unsigned j = i; j < i + len / 2; j++, w *= step) {
        C t = w * x[j + len / 2];
        x[j + len / 2] = x[j] - t;
        x[j] += t;
      }
    }
  }
  float rms = std::sqrt(energy / N), dt = float(N / 2) / rate;
  // Compare attacks to recent signal level, with a quiet-room floor and
  // a refractory period so sustained notes do not retrigger every hop.
  cooldown = std::max(0.f, cooldown - dt);
  if (cooldown <= 0 && rms > std::max(.0008f, 1.35f * average) &&
      rms > previousRms * 1.08f) {
    m_beatPulse = 1.f;
    cooldown = .17f;
  } else {
    m_beatPulse *= std::exp(-dt / .12f);
  }
  previousRms = rms;
  average += (rms - average) * (1 - std::exp(-dt / .28f));
  m_gain = std::clamp(.40f / (average + .0005f), .5f, 128.f);
  const float target = std::clamp((rms - .00035f) * m_gain, 0.f, 1.f);
  m_intensity += (target - m_intensity) *
      (1 - std::exp(-dt / (target > m_intensity ? .018f : .085f)));
  float bins[128]{};
  float levels[48]{}, groups[3]{};

  for (unsigned k = 1; k <= N / 2; k++) {
    float a = std::min(1.f, 4 * std::abs(x[k]) / N);
    float hz = float(k) * rate / N;
    int band = std::clamp(
        int(48 * std::log(std::max(1.f, hz / 20)) / std::log(rate / 40.f)), 0,
        47);
    levels[band] = std::max(levels[band], a);
    auto &g = groups[hz < 250 ? 0 : hz < 4000 ? 1 : 2];
    g = std::max(g, a);
    auto &s = bins[(k - 1) / 4];
    s = std::max(s, a);
  }
  auto smooth = [dt](float &v, float a) {
    v += (a - v) * (1 - std::exp(-dt / (a > v ? .015f : .12f)));
  };
  const float decay = std::exp(-dt / .8f);
  for (unsigned i = 0; i < 128; ++i) {
    // Limit per-bin boost relative to broadband energy to avoid lifting hiss.
    binPeak[i] = std::max(bins[i], binPeak[i] * decay);
    float reference = std::max({.0006f, average * .38f, binPeak[i]});
    float level = std::clamp((bins[i] - .00008f) / reference, 0.f, 1.f);
    smooth(m_spectrum[i], level);
  }
  for (int i = 0; i < 48; i++)
    smooth(m_bands[i], levels[i]);
  smooth(m_bass, groups[0]);
  smooth(m_mid, groups[1]);
  smooth(m_treble, groups[2]);
}
