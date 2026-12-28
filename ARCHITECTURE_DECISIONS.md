# Lumen Phase 2 decisions

Inherited requirements, pending Kotlin implementation

- Dedicated SurfaceView inside AndroidView keeps Vulkan surface ownership independent from existing renderers.
- One serialized renderer thread protects non-thread-safe native handles. No callbacks may outlive their surface generation.
- Retain AssetManager across the native lifetime. Destroy each nonzero handle once on its owning thread.
- Native DSP owns persistent Hann-windowed 1024-point FFT, 512-sample hop, 128 spectrum bins and 48 bands. Duplicate analysis would waste CPU and change behavior.
- Empty external arrays preserve internal FFT. Empty PCM resets analysis, so temporary starvation needs a separate policy.
- Native selection recognizes lowercase ferrofluid, synthwave and particle substrings and defaults to Nebula. Explicitly map all four IDs to avoid accidental fallback.

Record each additional decision with rationale, tradeoffs, alternatives and affected files. Pending choices include buffer capacity, overflow policy, teardown coordination, pacing and public error API.
