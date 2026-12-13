"""Color extraction and smoothing. Images are HxWx3 uint8 RGB numpy arrays."""
import colorsys

import numpy as np


def average_color(img: np.ndarray) -> tuple[float, float, float]:
    r, g, b = img.reshape(-1, 3).mean(axis=0)
    return float(r), float(g), float(b)


def dominant_color(img: np.ndarray) -> tuple[float, float, float]:
    """Most populated colour bucket, weighted toward saturated pixels; ignores near-black."""
    px = img.reshape(-1, 3).astype(np.int32)
    px = px[px.max(axis=1) > 24]
    if len(px) == 0:
        return 0.0, 0.0, 0.0
    sat = (px.max(axis=1) - px.min(axis=1)) / np.maximum(px.max(axis=1), 1)
    weight = 0.05 + sat ** 2
    q = px // 32
    key = q[:, 0] * 64 + q[:, 1] * 8 + q[:, 2]
    scores = np.bincount(key, weights=weight, minlength=512)
    best = int(scores.argmax())
    members = px[key == best]
    r, g, b = members.mean(axis=0)
    return float(r), float(g), float(b)


def _top_mean(px: np.ndarray, score: np.ndarray, frac: float = 0.05):
    k = max(1, int(len(px) * frac))
    idx = np.argpartition(score, -k)[-k:]
    r, g, b = px[idx].mean(axis=0)
    return float(r), float(g), float(b)


def brightest_color(img: np.ndarray) -> tuple[float, float, float]:
    """Mean of the brightest 5% of pixels (by perceived luminance); robust to single hot pixels."""
    px = img.reshape(-1, 3).astype(np.float32)
    lum = px @ np.array([0.2126, 0.7152, 0.0722], dtype=np.float32)
    return _top_mean(px, lum)


def most_saturated_color(img: np.ndarray) -> tuple[float, float, float]:
    """Mean of the 5% most saturated pixels, ignoring dark ones whose saturation is just noise."""
    px = img.reshape(-1, 3).astype(np.float32)
    mx, mn = px.max(axis=1), px.min(axis=1)
    px, mx, mn = px[mx > 40], mx[mx > 40], mn[mx > 40]
    if len(px) == 0:
        return 0.0, 0.0, 0.0
    sat = (mx - mn) / mx
    return _top_mean(px, sat * (0.5 + mx / 510))  # mild preference for brighter pixels


EXTRACTORS = {
    "average": average_color,
    "dominant": dominant_color,
    "brightest": brightest_color,
    "saturated": most_saturated_color,
}


def crop_black_bars(img: np.ndarray, threshold: float = 14.0, min_keep: float = 0.2) -> np.ndarray:
    """Trim letterbox/pillarbox bars (edge rows/columns whose mean brightness is ~black).

    Falls back to the full frame if almost everything is dark, so a genuinely black scene isn't zoomed into noise.
    """
    rows = np.where(img.mean(axis=(1, 2)) > threshold)[0]
    cols = np.where(img.mean(axis=(0, 2)) > threshold)[0]
    if len(rows) == 0 or len(cols) == 0:
        return img
    out = img[rows[0]:rows[-1] + 1, cols[0]:cols[-1] + 1]
    if out.shape[0] < img.shape[0] * min_keep or out.shape[1] < img.shape[1] * min_keep:
        return img
    return out


ZONES = ("full", "left", "right", "top", "bottom", "center", "top_left", "top_right", "bottom_left", "bottom_right")
# named zones as screen fractions (x0, y0, x1, y1); any other part of the screen is stored as "rect:x0,y0,x1,y1"
ZONE_RECTS = {
    "full": (0, 0, 1, 1), "left": (0, 0, .5, 1), "right": (.5, 0, 1, 1), "top": (0, 0, 1, .5), "bottom": (0, .5, 1, 1),
    "center": (.25, .25, .75, .75), "top_left": (0, 0, .5, .5), "top_right": (.5, 0, 1, .5),
    "bottom_left": (0, .5, .5, 1), "bottom_right": (.5, .5, 1, 1),
}


def zone_rect(zone: str):
    """(x0, y0, x1, y1) in screen fractions for a zone id, or None if it is not a valid zone."""
    if zone in ZONE_RECTS:
        return ZONE_RECTS[zone]
    if isinstance(zone, str) and zone.startswith("rect:"):
        try:
            x0, y0, x1, y1 = (min(1.0, max(0.0, float(v))) for v in zone[5:].split(","))
        except ValueError:
            return None
        if x1 - x0 >= 0.05 and y1 - y0 >= 0.05:
            return (x0, y0, x1, y1)
    return None


def valid_zone(zone) -> bool:
    return zone_rect(zone) is not None


def zone_crop(img: np.ndarray, zone: str) -> np.ndarray:
    h, w = img.shape[:2]
    r = zone_rect(zone)
    if r is None or r == (0, 0, 1, 1):
        return img
    if zone in ("left", "right", "top", "bottom", "top_left", "top_right", "bottom_left", "bottom_right"):
        # halves split odd sizes the same way the old crops did: the far half takes the extra pixel
        x0 = 0 if r[0] == 0 else w - w // 2
        x1 = w // 2 if r[2] == .5 else w
        y0 = 0 if r[1] == 0 else h - h // 2
        y1 = h // 2 if r[3] == .5 else h
        return img[y0:y1, x0:x1]
    if zone == "center":
        return img[h // 4: h - h // 4, w // 4: w - w // 4]
    x0, x1 = round(r[0] * w), round(r[2] * w)
    y0, y1 = round(r[1] * h), round(r[3] * h)
    if x1 <= x0 or y1 <= y0:
        return img
    return img[y0:y1, x0:x1]


def boost_saturation(rgb, amount: float):
    """amount 1.0 = unchanged."""
    h, s, v = colorsys.rgb_to_hsv(*(c / 255 for c in rgb))
    s = min(1.0, s * amount)
    return tuple(c * 255 for c in colorsys.hsv_to_rgb(h, s, v))


def smooth(prev, new, factor: float):
    """factor 0 = no smoothing, closer to 1 = slower."""
    if prev is None:
        return new
    return tuple(p * factor + n * (1 - factor) for p, n in zip(prev, new))


def brightness_of(rgb) -> float:
    """0..1 peak channel."""
    return max(rgb) / 255


def distance(a, b) -> float:
    return max(abs(x - y) for x, y in zip(a, b))


# -- whites and greys
# Bulbs make "white" from their RGB LEDs as a cold, purple-tinted mix, so near-neutral colours are sent as real
# white light (the bulb's white LEDs at a colour temperature) instead. Thresholds are on the colour *before* the
# saturation boost, with a gap between entering and leaving white so a borderline scene doesn't flicker.
WHITE_ENTER_SAT, WHITE_EXIT_SAT = 0.12, 0.18          # (max - min) / max
WHITE_ENTER_CHROMA, WHITE_EXIT_CHROMA = 14.0, 20.0     # max - min, catches dim tinted greys
NEUTRAL_KELVIN, MIN_KELVIN, MAX_KELVIN = 4000, 2700, 6500
BLACK_DIMMING = 1  # whites dim down to this on black: as close to off as the bulbs go while staying on


def is_whiteish(rgb, boost: float = 1.0, was_white: bool = False) -> bool:
    """True for whites, greys and blacks. [boost] is the saturation boost already applied to [rgb]."""
    mx, mn = max(rgb), min(rgb)
    chroma = (mx - mn) / max(boost, 1e-6)
    sat = chroma / mx if mx > 0 else 0.0
    if was_white:
        return sat <= WHITE_EXIT_SAT or chroma <= WHITE_EXIT_CHROMA
    return sat < WHITE_ENTER_SAT or chroma < WHITE_ENTER_CHROMA


def white_kelvin(rgb) -> int:
    """Colour temperature for a near-neutral colour: neutral greys get 4000 K, bluish ones cooler, reddish ones warmer."""
    mx = max(rgb)
    if mx <= 0:
        return NEUTRAL_KELVIN
    tint = (rgb[2] - rgb[0]) / mx  # roughly -0.2..0.2 for colours that pass is_whiteish
    return int(round(max(MIN_KELVIN, min(MAX_KELVIN, NEUTRAL_KELVIN + tint * 8000)) / 50) * 50)
