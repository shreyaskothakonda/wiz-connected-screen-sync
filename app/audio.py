"""Music mode: turns live audio into a colour frame, so the normal sync pipeline (zones, smoothing,
brightness) drives the bulbs from sound instead of the screen.

Bass drives red, mids green, treble blue; loudness drives brightness, with automatic gain so quiet
and loud tracks both use the whole range. Input is any audio input device; to follow the Mac's own
output, route it through a loopback driver such as BlackHole.
"""
import threading

import numpy as np

RATE = 44100
BLOCK = 2048  # ~46 ms of audio per analysis
BANDS = ((20, 250), (250, 2000), (2000, 8000))  # bass, mids, treble -> r, g, b
FRAME = (9, 16)  # same small frame the screen capturers produce


class Analyzer:
    """Pure analysis state: samples in, colour out. Kept apart from the device so it can be tested."""

    def __init__(self, rate: int = RATE):
        self.rate = rate
        self.peak = 1e-3      # running loudness peak for automatic gain
        self.band_peak = np.full(3, 1e-6)

    def colour(self, samples: np.ndarray) -> tuple[int, int, int]:
        x = np.asarray(samples, dtype=np.float32)
        if x.ndim > 1:
            x = x.mean(axis=1)
        if x.size == 0:
            return (0, 0, 0)
        rms = float(np.sqrt(np.mean(x * x)))
        self.peak = max(rms, self.peak * 0.995, 1e-3)  # decays slowly so the gain recovers after a loud part
        level = min(1.0, rms / self.peak)
        if level < 0.05:
            return (0, 0, 0)
        spec = np.abs(np.fft.rfft(x * np.hanning(x.size)))
        freqs = np.fft.rfftfreq(x.size, 1 / self.rate)
        energy = np.array([spec[(freqs >= lo) & (freqs < hi)].sum() for lo, hi in BANDS])
        # each band is judged against its own recent peak, or bass would drown everything else
        self.band_peak = np.maximum(energy, self.band_peak * 0.99)
        mix = energy / self.band_peak
        if mix.max() <= 0:
            return (0, 0, 0)
        mix = mix / mix.max()
        return tuple(int(round(c * 255 * level)) for c in mix)


class AudioSource:
    """Listens on one input device in the background; frame() returns the current colour as an image."""

    def __init__(self, device: str | None = None):
        import sounddevice as sd  # imported lazily: only needed in music mode
        self._analyzer = Analyzer()
        self._lock = threading.Lock()
        self._block = np.zeros(BLOCK, dtype=np.float32)
        self._stream = sd.InputStream(device=device or None, channels=1, samplerate=RATE, blocksize=BLOCK,
                                      callback=self._on_audio)
        self._stream.start()

    def _on_audio(self, indata, frames, time_info, status):
        with self._lock:
            self._block = indata[:, 0].copy()

    def frame(self) -> np.ndarray:
        with self._lock:
            block = self._block
        return np.full((*FRAME, 3), self._analyzer.colour(block), dtype=np.uint8)

    def close(self):
        self._stream.stop()
        self._stream.close()


def devices() -> list[dict]:
    import sounddevice as sd
    return [{"name": d["name"]} for d in sd.query_devices() if d["max_input_channels"] > 0]
