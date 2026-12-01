"""Loop the exact input fixture into the host PulseAudio sink."""
import os
import sys
import wave

with wave.open(sys.argv[1], "rb") as source:
    if source.getsampwidth() != 2 or source.getnframes() == 0 or source.getnchannels() not in (1, 2):
        raise SystemExit("Expected a nonempty 16-bit mono or stereo PCM WAV")
    if sys.argv[2:] == ["--format"]:
        duration = (source.getnframes() + source.getframerate() - 1) // source.getframerate()
        print(source.getframerate(), source.getnchannels(), duration)
    else:
        pcm = source.readframes(source.getnframes())
        try:
            while True:
                sys.stdout.buffer.write(pcm)
                sys.stdout.buffer.flush()
        except BrokenPipeError:
            with open(os.devnull, "wb") as sink:
                os.dup2(sink.fileno(), sys.stdout.fileno())
