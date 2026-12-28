# Android implementation progress

[ ] Pending, [~] active, [x] verified, [!] blocked or failed, [?] implemented awaiting verification.

- [x] Verify original branch, native baseline and clean source tree
- [x] Establish five recovery documents
- [x] Reconcile live state and inspect native handoff and Kotlin files
- [?] Verify JNI contract, load errors, handle ownership and shrinking needs
- [?] Repair SurfaceView callbacks and Compose interoperability
- [?] Handle surface replacement, zero dimensions, rotation and disposal
- [?] Handle pause, screen off, visibility, resume and recreation
- [?] Serialize native calls and enforce safe teardown
- [?] Pace frames, cancel stale callbacks and bound queued work
- [?] Implement bounded PCM ownership, consumption and rate handling
- [?] Cover invalid inputs, silence, starvation, overflow and resets
- [ ] Map all four presets and test switching and failed initialization
- [ ] Expose error state and review allocations, leaks and idle CPU use
- [ ] Run available compilation and static checks
- [ ] Test PCM, mapping, lifecycle and scheduling
- [ ] Record Android runtime and Vulkan hardware verification gaps
- [ ] Review scope and produce ANDROID_INTEGRATION_HANDOFF.md
- [ ] Reconcile recovery files, commits and final working tree for Codex audit
