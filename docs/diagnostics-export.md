# Diagnostics session export

The in-app **Record diagnostics** toggle creates one private session directory and one ZIP when stopped. Schema version 1 is intentionally observational: no microphone/raw PCM samples are exported, and unavailable measurements are identified explicitly.

## Files

- `manifest.json`: schema/build/device identity, session interval, monotonic-to-wall-clock anchor, status, gaps, file sizes, and SHA-256 hashes for every other file in the session. Clock uncertainty is explicitly marked as not empirically measured.
- `events.jsonl`: versioned event records with wall-clock and `System.nanoTime()` timestamps and session elapsed time. Timestamp uncertainty is `null` with `not_empirically_measured`; no precision is claimed. Settings requests, app/source changes, projection lifecycle, and sampled analysis/renderer inputs are recorded here.
- `audio-metrics.csv`: one row per accepted `AudioRecord` read while a session is active. The measurement point is the captured PCM buffer before the engine's mix/downstream FFT. Bounded PCM copies are processed on the diagnostics writer thread and zeroed after deriving independent channel RMS/peak, correlation when stereo, clipping/silence flags, read size/result, stream ID, and sample-range IDs; raw PCM is not written to the export. Mono capture leaves right-channel metrics empty.
- `frame-timings.csv`: per-draw CPU callback duration, renderer/preset, analysis frame ID, surface dimensions, intensity, and render callback count. It measures Compose drawing or the GL render call on the CPU, not GPU completion or display presentation. Analysis and detailed GL-input events are sampled at most 10 Hz; draw rows are recorded for every renderer callback until the 128 MiB log cap.
- `visual-metrics.csv`: header plus an explicit unavailable row. Independent captured-pixel region analysis is not implemented.
- `recording.mp4`: full-display MediaProjection video at a requested 30 FPS, scaled to a maximum 1280-pixel dimension. The recording is video-only; Android may capture other visible apps if Lumen is backgrounded. The ZIP notes that scope and does not claim measured encoder cadence, first-frame PTS, or audio/video synchronization.
- `screenshots/README.txt`: documents that transition screenshots are not currently captured.
- `summary.json` and `summary.txt`: partial/complete status, queue drops/gaps, observed renderer callback counts and CPU-duration percentiles, video presence, and measurement limitations.

The top-level export `status` remains `partial` because schema version 1 does not implement every requested probe. `captureStatus` is `complete` only when video started and no recorded gaps or dropped log entries occurred; it describes continuity of supported capture, not completeness of all requested measurements.

## Measurement limits

`AudioRecord` metrics are direct measurements of buffers read by the app. FILE-source records describe Android `Visualizer` waveform samples, not raw player PCM. INTERNAL playback capture is filtered to MEDIA, GAME, and UNKNOWN usages; platform volume, output-route volume, and system audio outside that capture path are not asserted. Velo and projectM events identify analysis frames and audio features at their renderer consumption point. Display callback rates are estimates, not presentation timestamps.

GPU duration, presentation/vsync timestamps, first encoded-frame arrival, visual-region luminance/fingerprints, transition screenshots, encoder PTS mapping, perceptual A/V matching, thermal/power/volume sampling, full setting-generation propagation, and process-death recovery are not implemented in schema version 1. A denied/revoked screen-capture permission, encoder error, queue overflow, or log cap is retained as a partial export/gap where the process remains alive. Full-display screen capture is disclosed in the in-app control and may include other apps when Lumen is backgrounded.
