"""Frame sources: the local screen (mss), a camera / HDMI capture dongle (OpenCV), or a demo scene."""
import io
import os
import time

import numpy as np
from PIL import Image

SAMPLE_SIZE = (96, 54)


class Capturer:
    """mss handles are thread-bound on some platforms, so create one per use thread."""

    def __init__(self):
        import mss  # imported lazily: needs a display, which a headless Pi in camera mode has none of
        self._sct = mss.mss()

    def monitors(self) -> list[dict]:
        # index 0 is the virtual "all monitors" screen; real ones start at 1
        return [
            {"index": i, "width": m["width"], "height": m["height"], "left": m["left"], "top": m["top"]}
            for i, m in enumerate(self._sct.monitors) if i > 0
        ]

    def grab(self, index: int) -> np.ndarray:
        mons = self._sct.monitors
        if not 1 <= index < len(mons):
            raise ValueError(f"Monitor {index} not found")
        shot = self._sct.grab(mons[index])
        img = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")
        return np.asarray(img.resize(SAMPLE_SIZE, Image.BILINEAR))

    def preview_jpeg(self, index: int, width: int = 480) -> bytes:
        mons = self._sct.monitors
        if not 1 <= index < len(mons):
            raise ValueError(f"Monitor {index} not found")
        shot = self._sct.grab(mons[index])
        img = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")
        img.thumbnail((width, width))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=70)
        return buf.getvalue()

    def close(self):
        self._sct.close()


class CameraCapturer:
    """Reads frames from a V4L2 / AVFoundation camera (WIZSYNC_SOURCE=camera).

    Same interface as Capturer, with each working camera listed as a "monitor". The camera can be a
    webcam pointed at the TV or, for the Raspberry Pi sync box, an HDMI-to-USB capture dongle fed by
    an HDMI splitter: either way it only ever sees pixels, so protected streaming apps work too.

    Tuning (environment):
      WIZSYNC_CAMERA_SIZE    "WxH" requested from the device (default 640x480; plenty for colour)
      WIZSYNC_CAMERA_FOURCC  pixel format, default MJPG (the only format cheap dongles stream at
                             30 fps over USB 2); set to YUYV to skip JPEG decoding on a webcam
      WIZSYNC_CAMERA_PROBE   how many /dev/videoN nodes to try (default 8)
    """

    def __init__(self):
        import cv2  # imported lazily: only needed in camera mode
        self._cv2 = cv2
        self._caps: dict[int, "cv2.VideoCapture"] = {}
        self._found: list[dict] | None = None
        w, _, h = os.environ.get("WIZSYNC_CAMERA_SIZE", "640x480").lower().partition("x")
        self._size = (int(w or 640), int(h or 480))
        self._fourcc = os.environ.get("WIZSYNC_CAMERA_FOURCC", "MJPG").upper()[:4]
        self._probe = int(os.environ.get("WIZSYNC_CAMERA_PROBE", "8"))

    def _open(self, device: int):
        cap = self._caps.get(device)
        if cap is None:
            cap = self._cv2.VideoCapture(device)
            if cap.isOpened():
                # order matters on V4L2: pixel format first, then size, or the driver keeps its default
                cap.set(self._cv2.CAP_PROP_FOURCC, self._cv2.VideoWriter_fourcc(*self._fourcc))
                cap.set(self._cv2.CAP_PROP_FRAME_WIDTH, self._size[0])
                cap.set(self._cv2.CAP_PROP_FRAME_HEIGHT, self._size[1])
                cap.set(self._cv2.CAP_PROP_BUFFERSIZE, 1)  # always the newest frame, keeps latency down
            self._caps[device] = cap
        return cap

    def _drop(self, device: int):
        cap = self._caps.pop(device, None)
        if cap is not None:
            cap.release()

    def monitors(self) -> list[dict]:
        if self._found is None:
            self._found = []
            for dev in range(self._probe):
                cap = self._open(dev)
                # capture dongles expose a second, metadata-only node that opens fine but never
                # yields a frame, so a node only counts once it has actually delivered one
                ok = cap.isOpened() and cap.read()[0]
                if ok:
                    self._found.append({"index": dev + 1, "width": int(cap.get(self._cv2.CAP_PROP_FRAME_WIDTH)),
                                        "height": int(cap.get(self._cv2.CAP_PROP_FRAME_HEIGHT)), "left": 0, "top": 0})
                else:
                    self._drop(dev)
        return self._found

    def _frame(self, index: int) -> np.ndarray:
        # only devices that monitors() found may be opened; the index comes from the HTTP request
        if not any(m["index"] == index for m in self.monitors()):
            raise ValueError(f"Camera {index} not found")
        cap = self._open(index - 1)
        if not cap.isOpened():
            self._drop(index - 1)
            raise ValueError(f"Camera {index} not found")
        ok, bgr = cap.read()
        if not ok:
            self._drop(index - 1)  # unplugged or stalled: reopen on the next grab instead of staying wedged
            raise ValueError(f"Camera {index} returned no frame")
        return self._cv2.cvtColor(bgr, self._cv2.COLOR_BGR2RGB)

    def grab(self, index: int) -> np.ndarray:
        return np.asarray(Image.fromarray(self._frame(index)).resize(SAMPLE_SIZE, Image.BILINEAR))

    def preview_jpeg(self, index: int, width: int = 480) -> bytes:
        img = Image.fromarray(self._frame(index))
        img.thumbnail((width, width))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=70)
        return buf.getvalue()

    def close(self):
        for cap in self._caps.values():
            cap.release()
        self._caps.clear()
        self._found = None


class DemoCapturer:
    """Synthetic 'screens' for trying the UI without hardware (WIZSYNC_DEMO=1) and for README screenshots."""

    SIZES = {1: (2560, 1440), 2: (1920, 1080)}

    def monitors(self) -> list[dict]:
        return [{"index": i, "width": w, "height": h, "left": 0, "top": 0} for i, (w, h) in self.SIZES.items()]

    @staticmethod
    def _scene(index: int, w: int, h: int, t: float) -> np.ndarray:
        y = np.linspace(0, 1, h, dtype=np.float32)[:, None]
        x = np.linspace(0, 1, w, dtype=np.float32)[None, :]
        shift = 0.5 + 0.5 * np.sin(t * 0.4)
        if index == 1:   # sunset: violet sky fading to orange, sun, dark hills
            top = np.array([70, 40, 140])
            mid = np.array([200, 50, 130]) + (np.array([255, 120 + 60 * shift, 50]) - np.array([200, 50, 130])) * x[..., None]
            img = top + (mid - top) * np.clip(y * 1.4, 0, 1)[..., None]
            sun = np.exp(-(((x - 0.62) ** 2) * 60 + ((y - 0.55) ** 2) * 90))[..., None]
            img = img + sun * np.array([255, 200, 120])
            hills = (y > 0.72 + 0.05 * np.sin(x * 9 + t * 0.2))[..., None]
            img = np.where(hills, np.array([18, 14, 30]), img)
        else:            # teal forest, letterboxed like a film
            g = np.array([10, 90 + 50 * shift, 110]) + (np.array([200, 230, 120]) - np.array([10, 90, 110])) * (x ** 2)[..., None]
            img = g * np.ones((h, 1, 1), dtype=np.float32) * (0.4 + 0.6 * (1 - y))[..., None]
            bar = int(h * 0.12)
            img[:bar] = 0
            img[h - bar:] = 0
        return np.clip(img, 0, 255).astype(np.uint8)

    def grab(self, index: int) -> np.ndarray:
        return self._scene(index, *SAMPLE_SIZE, time.time())

    def preview_jpeg(self, index: int, width: int = 480) -> bytes:
        arr = self._scene(index, width, int(width * 9 / 16), time.time())
        buf = io.BytesIO()
        Image.fromarray(arr).save(buf, "JPEG", quality=80)
        return buf.getvalue()

    def close(self):
        pass
