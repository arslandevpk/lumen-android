# Diagnostics session export

The in-app **Record diagnostics** toggle creates one private session directory and one 7z archive when stopped. Schema version 2 labels unavailable measurements. The separate **Include captured audio** option is off by default; when enabled, it exports AudioRecord PCM as WAV.

The archive uses LZMA2 preset 7 with an 8 MiB dictionary for logs and WAV. MP4 and JPEG are stored directly.

## Files

- `manifest.json`: schema/build/device identity, session interval, monotonic-to-wall-clock anchor, status, gaps, captured-audio limits, file sizes, and SHA-256 hashes for every other file in the session. Clock uncertainty is explicitly marked as not empirically measured.
- `events.jsonl`: versioned event records with wall-clock and `System.nanoTime()` timestamps and session elapsed time. Timestamp uncertainty is `null` with `not_empirically_measured`; no precision is claimed. Settings requests, app/source changes, projection lifecycle, audio segment/gap mappings, and each instrumented renderer input are recorded here. Renderer inputs distinguish PCM sample arrays from FFT-derived values and report processed waveform/envelope features, channels, conversion, sensitivity, fallback, and stale reuse.
- Device telemetry events sample thermal status, battery current/voltage/temperature, power-saver state, media volume index, and visible output device types every two seconds where supported.
- `audio-metrics.csv`: one row per accepted `AudioRecord` read while a session is active. The measurement point is the captured PCM buffer before the engine's mix/downstream FFT. Bounded PCM copies are processed on the diagnostics writer thread and zeroed after deriving independent channel RMS/peak, correlation when stereo, clipping/silence flags, read size/result, stream ID, and sample-range IDs. Mono capture leaves right-channel metrics empty.
- `stereo-tone-metrics.csv`: per-read timestamped 400 Hz/800 Hz dBFS levels for left and right channels, channel leakage and isolation in dB, channel correlation, both-channel activity, and mono/swapped/insufficient-signal flags. The known fixture attribution is 400 Hz left and 800 Hz right; these are measured signal levels, not a claim that the fixture ran.
- `captured-audio/segment-*.wav`: present only when **Include captured audio** is on and AudioRecord PCM is available. WAV contains original interleaved PCM16 samples before downmix, sensitivity/gain, or FFT, with the original sample rate, channel count, and channel order. Segments split on source, stream restart, or format changes. `events.jsonl` maps each WAV to monotonic timestamps, sample IDs/ranges, channel mask, format, and explicit gaps. Captured WAV data is capped at 256 MiB with a 16 MiB free-storage reserve; the export reports when either limit truncates a segment. With the option off, raw PCM is not written to disk or exported.
- `frame-timings.csv`: per-draw CPU callback duration, renderer/preset, analysis frame ID, surface dimensions, intensity, and render callback count. It measures Compose drawing or the GL render call on the CPU, not GPU completion or display presentation. Renderer input-consumption events are recorded at each instrumented draw until the 128 MiB log cap.
- `visual-metrics.csv`: per-frame luminance, mean absolute luminance change, and a fingerprint per tile in a 3×3 grid of decoded screen pixels. Sampling uses MP4 presentation timestamps with a minimum 100 ms interval and a 3,600-frame cap. Visible toolbars and overlays can contribute to the measurements.
- `recording.mp4`: full-display MediaProjection video at a requested 30 FPS, scaled to a maximum 1280-pixel dimension. The recording is video-only; Android may capture other visible apps if Lumen is backgrounded. The 7z archive notes that scope and does not claim measured encoder cadence, first-frame PTS, or audio/video synchronization.
- `screenshots/`: JPEGs near each preset switch at approximately −200 ms, 0 ms, and +200 ms. Filenames identify the switch and MP4 sample timestamp. A missing sample leaves the corresponding JPEG absent.
- `audio-visible-correlation.csv`: Pearson correlation between captured PCM RMS and measured screen motion per preset interval, capture stream, source, and screen tile. A coefficient requires ten matched samples and variance in both signals.
- `summary.json` and `summary.txt`: partial/complete status, queue drops/gaps, observed renderer callback counts and CPU-duration percentiles, video presence, and measurement limitations.

The top-level export `status` remains `partial` because schema version 2 does not implement every requested probe. `captureStatus` is `complete` only when video started and no recorded gaps or dropped log entries occurred; it describes continuity of supported capture, not completeness of all requested measurements.

## Measurement limits

`AudioRecord` metrics are direct measurements of buffers read by the app. FILE-source records describe Android `Visualizer` waveform samples, not raw player PCM. INTERNAL playback capture is filtered to MEDIA, GAME, and UNKNOWN usages; platform volume, output-route volume, and system audio outside that capture path are not asserted. Velo and projectM events identify analysis frames and audio features at their renderer consumption point. Display callback rates are estimates, not presentation timestamps.

GPU duration, presentation/vsync timestamps, first encoded-frame arrival, calibrated encoder PTS mapping, perceptual A/V matching, full setting-generation propagation, and process-death recovery are not implemented in schema version 2. A denied/revoked screen-capture permission, encoder error, queue overflow, captured-audio size/storage limit, or log cap is retained as a partial export/gap where the process remains alive. Full-display screen capture is disclosed in the in-app control and may include other apps when Lumen is backgrounded. Stereo metrics require AudioRecord stereo PCM; no on-device tone-fixture run is claimed.

The analysis anchors the first video PTS to the return of MediaRecorder.start(). Audio and switch alignment are approximate because first-frame delay and drift are unmeasured. The correlation measures same-time association and does not measure response latency. See the visualEvidence section of summary.json for coverage and failures.

## Checking microphone channels

Use the existing microphone toggle and record a session. The microphone uses the default Android input route and requests stereo first. If the route rejects stereo, the app opens mono. The session's `microphone_input_observed` events report the built-in and total physical microphone counts Android lists, the opened stream's channel count, sample rate, route ID, mode, and buffer size. The inventory count is device-wide. The Oboe stream does not map its channels to physical microphones.

Check that `configuredChannels` is 2 and that both channels contain signal in `audio-metrics.csv`. To distinguish two informative channels from a duplicated mono stream, test with a sound close to each mic position in turn and compare left/right RMS and correlation. Two samples that are consistently identical provide no evidence of independent capture.

The renderer receives float PCM from Oboe. For microphone metrics and WAV export, diagnostics quantize those samples to PCM16 before analysis or gain. Playback-capture WAV still preserves the PCM16 values returned by Android's AudioRecord.

## Checking HDR output

The HDR label sits beside **FFT size**. HDR is off by default and the setting is saved locally. On supported displays, enabling it requests Android HDR window mode and peak brightness. Velo-based OpenGL presets request Velo’s EGL format order (FP16, 10-bit, then 8-bit). Their window surface uses the driver’s default color space. The selectable glow levels are Off, Subtle, Standard, and Intense, with Off as the default. Exynos devices require an explicit confirmation before enabling HDR. The selected buffer format alone does not establish HDR presentation. Compose Canvas and projectM still use their existing output surfaces.

The session summary and `hdr_output_observed` events report the requested state, the selected EGL format, and glow for each observed Velo renderer preset. Canvas and projectM report their default paths with EGL format unmeasured. The summary distinguishes wide-buffer selection from verified HDR presentation. An HDR-capable phone is needed to verify actual presentation because a session recording can have different display characteristics.
