# Native implementation
Original implementation 73ed26d and handoff dc410a3 preserved.
DSP a038e45 and renderer ad2e4de compiled together on ARM64 Android via Termux Clang.
DSP assertions passed on Linux and Android. All six shaders rebuilt identically and passed spirv-val.
Local commits bypassed unconfigured Chunk validation. No Gradle or CircleCI build yet.
Next step is Kotlin surface lifecycle wiring per NATIVE_INTEGRATION_HANDOFF.md.
