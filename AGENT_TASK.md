# Lumen Phase 2 — Android Vulkan lifecycle and Kotlin implementation

Work autonomously as an Android graphics engineer in /root/lumen-presets on lumen-presets. The original native baseline is 205eb46cd629cd827cde376c444cd5a8e31b794f. Later checkpoint commits are expected. Never reset to this hash.

## 0. Mandatory recovery protocol

Checkpoint 0 establishes five documents before source edits. Read this assignment, AGENT_RESUME.md, ARCHITECTURE_DECISIONS.md, VALIDATION_LOG.md and ANDROID_IMPLEMENTATION_PROGRESS.md. Preserve them. On every start check pwd, branch, recent Git history, status, staged and unstaged diffs and untracked files. Reconcile the documents against actual files. Recover partial edits and resume the first unfinished operation. Do not redo completed inspection or overwrite unrelated work.

Before each significant task write its purpose, target files and next operation into AGENT_RESUME.md. Immediately after each meaningful change record what succeeded, partial changes, blockers and exact continuation. Keep the checklist, decision rationale and validation evidence current. Record the latest implementation hash after committing, in the next update. Save before context compaction, termination or low quota whenever possible. Assume interruption without notice. No essential information may live only in chat.

## 1. Initial inspection

Read NATIVE_INTEGRATION_HANDOFF.md, NATIVE_IMPLEMENTATION_PROGRESS.md, src/cpp/VulkanPresetRenderer.h, relevant JNI and render methods in VulkanPresetRenderer.cpp, AudioDspProcessor.h, both files under src/kotlin/com/lumen/viz/ui and VULKAN_README.md. Resolve conflicts using current source and latest handoff. Read app code only for compatibility. Proceed from inspection to implementation.

History starts with APK baseline 4546a71, server-3 import 5244e92 and flattening 2eac8c1. Qwen commits 73ed26d and dc410a3 were corrected by a038e45, ad2e4de and 205eb46. Preserve these changes.

## 2. Architecture

Keep Nebula Tunnel, Liquid Ferrofluid, Synthwave Horizon and Particle Ocean independent of existing engines and MilkDrop. Preserve dedicated Vulkan rendering, native library, surface, lifecycle, shaders, assets, audio analysis and resource ownership. Only capture, navigation, selection, permissions, lifecycle notifications and applicable settings will be shared at final integration.

## 3. Surface and Compose

Repair or replace VulkanVisualizerView.kt using SurfaceView, SurfaceHolder.Callback and Compose AndroidView. Remove invalid APIs, placeholder code, arbitrary delays and unsafe coroutine use. Support deterministic create, resize, destruction, replacement, rotation, activity recreation, pause/resume, screen off/on and Compose disposal. Keep a stable view during recomposition. Separate view, surface and rendering responsibilities. Avoid retained activity references and duplicate loops.

## 4. Rendering

Use one dedicated rendering thread for ordered create, resize, render and destroy. Pace with Choreographer or equivalent using monotonic nanoseconds and display refresh. Bound queued work. Avoid busy loops, sleep pacing and repeated allocation. Cancel stale callbacks and prevent submissions after teardown. Drain active surface work before destruction returns without cyclic waits or deadlocks. Stop callbacks while paused, invisible or without a valid nonzero surface. Shut down threads cleanly. Respect native single-frame synchronization.

## 5. JNI

Verify com.lumen.viz.ui.VulkanNative, lumen_vulkan and create/resize/render/destroy against native exports. Check types, order, nullability, arrays, timestamps and sample rate. Retain AssetManager. Handle load failure and zero handles, avoid duplicate initialization, destroy once and invalidate handles. Document shrinking rules. Preserve ABI. Record native defects for Codex.

## 6. PCM bridge

Expose a standalone input API for normalized mono floats and real sample rate. Use bounded thread-safe ownership, explicit overflow and underflow policies and minimal copying. Handle variable lengths, invalid values, rate changes, pause/resume and silence. Never replay blocks or allow concurrent mutation. Deliver consumed samples once. Distinguish temporary starvation from reset. Empty PCM resets native DSP. Use correctly timed silence as needed. Pass empty external bands and spectrum arrays to retain internal analysis. Clamp intensity to [0,1]. Do not connect app capture or duplicate DSP.

## 7. Selection

Provide type-safe selection of all four presets using verified native IDs. Avoid recreation on unchanged selection. Serialize switch teardown and creation. Handle failed replacement and rapid changes without leaking resources. Do not register presets in the app menu.

## 8. Failures and performance

Expose meaningful state and errors for unsupported Vulkan, missing library, invalid surfaces, failed initialization, malformed audio and thread termination. Handle unexpected lifecycle ordering. Avoid per-frame logs, unnecessary CPU work and silent fallback to other engines.

## 9. Boundaries

Modify only imported src/kotlin/ components, directly related standalone tests and Phase 2 documentation. No app/src, app UI, existing engines, C++, native build files, shaders, binaries, Gradle or CI edits. No APK, final integration, Modal calls or large installs. No changes outside the repo except ordinary tool caches and temporary compiler outputs. Leave frozen Circle Copilot alone. Never switch branches, reset, discard work, merge, rebase or push.

## 10. Checkpoints

Commit coherent local milestones separately for JNI, lifecycle, frame pacing, PCM, selection and final tests/handoff. Review status and diffs, stage only intended files and run relevant checks first. If and only if Chunk refuses because no validation commands are configured, log the failure and manually validate before using --no-verify for that commit. Never bypass real failures or permanently change hooks.

Use targeted reads, small edits and concise updates. Limit diagnostics to about 20 seconds, allowing longer for builds. Avoid unrestricted searches, repeated failed commands and toolchain installation detours. Continue independent work when tests are unavailable. Do not wait for routine confirmations.

## 11. Acceptance and testing

Run available Kotlin compilation, static checks and standalone tests. Cover PCM bounds, consumption, overflow, starvation, rate changes, mapping, lifecycle transitions and scheduling. Check JNI compatibility, callback cancellation, single-thread ownership, repeated create/release and scope. Record actual commands, tool versions, exit codes, failures, warnings and unavailable coverage. Separate source inspection, implementation, compilation, automated tests, Android runtime and Vulkan hardware checks. Never treat code presence or mocks as proof of production functionality.

## 12. Handoff

Produce ANDROID_INTEGRATION_HANDOFF.md listing file responsibilities, Kotlin APIs and Compose example, PCM contract, ownership and sample rates, exact preset IDs, native library and JNI requirements, lifecycle/thread rules, failure behavior, dependencies, shrinker rules, asset and native packaging, tests, limitations, defects, commit hashes and ordered integration steps. Update all five recovery files. Finish clean with an accurate milestone and readiness report.

Codex audits and handles native defects. After audit Copilot owns application wiring, audio capture, registration, Gradle, packaging, CircleCI and APK generation. Work until complete or genuinely blocked.

## Phase 2B — Android Corrective Engineering and Regression Hardening

Starting HEAD: `2e03d97` (branch `lumen-presets`).
Codex audited Phase 2, compiled the standalone Kotlin components, and executed all 17 JUnit tests.
Corrective scope (preserving Phase 2 work and native ABI/C++ untouched):

1. **CRITICAL — Surface teardown synchronization (`VulkanRenderController.kt`)**: prevent new frame submissions immediately on teardown, cancel pending callbacks, handle rejected `Handler.post()` and interrupted waits without falsely reporting teardown success, document any native blocking limitations for Codex.
2. **CRITICAL — Compose `LifecycleOwner` replacement (`VulkanVisualizerView.kt`)**: ensure a permanently released controller is never reused when `lifecycleOwner` or `audioBridge` changes.
3. **HIGH — Activity and window visibility conflict (`VulkanVisualizerView.kt`, `VulkanRenderController.kt`, `VulkanLifecycleStateMachine.kt`)**: track activity resumed state and window visibility independently so neither overrides the other.
4. **MEDIUM — Native library loading race (`VulkanNative.kt`)**: publish initialization state atomically after `System.loadLibrary()` completes; isolate testable loader logic.
5. **MEDIUM — Frame-duration-aware PCM underflow (`VulkanAudioBridge.kt`, `VulkanRenderController.kt`)**: advance underflow silence using monotonic frame timestamps and sample rate with fractional sample remainder tracking.
6. **MEDIUM — Redundant native resize (`VulkanRenderController.kt`)**: single authoritative resize path tracking applied dimensions per native handle.
7. **Targeted robustness review**: listener thread safety / exception isolation, stale generation handling, duplicate observer prevention, latest-value coalescing for resize/preset requests, clean invalid-surface recovery.
8. **Reserved for Codex**: do NOT modify `src/cpp/` or native ABI (native error propagation in `VulkanPresetRenderer::render()` remains Codex's task).
9. **Regression testing**: preserve all 17 existing JUnit tests and expand coverage across lifecycle/visibility, scheduling, audio timing, native loading concurrency, and resource ownership. Validate with temporary Kotlin 2.0.21 + JUnit 4.13.2 if reachable.
