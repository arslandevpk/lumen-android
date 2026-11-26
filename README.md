# Lumen (native Android)

Kotlin + Jetpack Compose port of the Lumen audio visualizer.
Targets Android 12 (minSdk 31) to Android 15 (targetSdk 35).

Build: push to the repo connected to Codemagic, then run the `android-debug` workflow.
Includes custom GLES scenes for Audio Web, Starscape, Slipstream, and Odyssey,
alongside the MilkDrop renderer and Compose-based visualizer modes.
