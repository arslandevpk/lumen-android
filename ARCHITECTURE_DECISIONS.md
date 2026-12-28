# Lumen Phase 2 decisions

Inherited requirements, pending Kotlin implementation

- Dedicated SurfaceView inside AndroidView keeps Vulkan surface ownership independent from existing renderers.
- One serialized renderer thread protects non-thread-safe native handles. No callbacks may outlive their surface generation.
- Retain AssetManager across the native lifetime. Destroy each nonzero handle once on its owning thread.
- Native DSP owns persistent Hann-windowed 1024-point FFT, 512-sample hop, 128 spectrum bins and 48 bands. Duplicate analysis would waste CPU and change behavior.
- Empty external arrays preserve internal FFT. Empty PCM resets analysis, so temporary starvation needs a separate policy.
- Native selection recognizes lowercase ferrofluid, synthwave and particle substrings and defaults to Nebula. Explicitly map all four IDs to avoid accidental fallback.

## Phase 2 Decisions Implemented
- **Buffer & overflow policy (`VulkanAudioBridge.kt`)**: Default 16,384-sample bounded ring buffer (~341 ms at 48 kHz) with drop-oldest overflow to minimize visualization latency. Max drain per frame is 2,048 samples. Non-finite samples coerce to `0f` and clamp to `[-1f, 1f]`. Sample-rate changes clear stale samples so mixed rates are never fed to native DSP.
- **Underflow vs explicit reset (`VulkanAudioBridge.kt`)**: Temporary starvation emits a reusable 512-sample zero-filled silence slice (1 native FFT hop) so native DSP decays smoothly. `requestReset()` schedules a single empty PCM frame to trigger intentional native DSP reset.
- **Render thread & pacing (`VulkanRenderController.kt`)**: Dedicated `HandlerThread("LumenVulkanRender", Process.THREAD_PRIORITY_DISPLAY)` acquires `Choreographer.getInstance()` directly on the render thread so `doFrame` is naturally serialized with `create`/`resize`/`render`/`destroy`. Single `frameCallbackScheduled` boolean prevents duplicate callbacks; `surfaceGeneration` drops stale callbacks.
- **Teardown coordination (`VulkanRenderController.kt`)**: `onSurfaceDestroyed()` and `release()` wait synchronously via `CountDownLatch` (2,000 ms timeout) so native handles are destroyed before Android releases the `Surface`.
- **AssetManager & Context lifetime (`VulkanRenderController.kt`)**: Captures `context.applicationContext.assets` and retains it in `retainedAssets` across the lifetime of every nonzero native handle, avoiding Activity leaks and dangling `AAssetManager*`.
- **Observable error API (`VulkanPreset.kt`)**: Exposes `VulkanRenderState` (`Idle`, `Initializing`, `Rendering`, `Paused`, `Failed`) and `VulkanErrorCode`. Never silently falls back to another visualization engine.
- **Rejected approach**: Retained `SurfaceView` + `SurfaceHolder.Callback` instead of `GLSurfaceView`/`SurfaceTexture` or `kotlinx.coroutines.delay`. Kept `VulkanLifecycleStateMachine` and `VulkanAudioBridge` Android-free for JVM unit testing.
