#include "../AudioDspProcessor.h"
#include <algorithm>
#include <cassert>
#include <cmath>
int main() {
  AudioDSPProcessor d;
  float p[1024]{NAN, INFINITY};
  d.process(p, 1024, 48000);
  assert(d.getIntensity() == 0);
  for (int k : {4, 32, 192}) {
    d.reset();
    for (int i = 0; i < 1024; i++)
      p[i] = std::sin(6.283185307 * i * k / 1024);
    d.process(p, 37, 48000);
    d.process(p + 37, 987, 48000);
    auto s = d.getSpectrum();
    assert(std::max_element(s, s + 128) - s == (k - 1) / 4);
    assert((k == 4 ? d.getBass() : k == 32 ? d.getMid() : d.getTreble()) > .4);
    assert(d.getBeatPulse() > 0);
  }
  d.process(nullptr, 0, 0);
  assert(!d.getBeatPulse());
}
