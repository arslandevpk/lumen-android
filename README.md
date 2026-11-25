# Lumen (native Android)

Kotlin + Jetpack Compose port of the Lumen audio visualizer.
Targets Android 12 (minSdk 31) to Android 15 (targetSdk 35).

Build: push to the repo connected to Codemagic, then run the `android-debug` workflow.
Porting status: themes, synth, and log-average are ported. Renderer, audio engine
(mic / file / internal), FFT, and presets (Room) are still to do.
