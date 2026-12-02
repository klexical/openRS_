#!/usr/bin/env python3
"""Make the Mode stage's car art (rs_stage_car.png) from the splash art (rs_splash_car.png).

The splash art is the car on its own near-black backdrop: an opaque rectangle with a soft frame. Drawn over the Mode
stage's scene, that backdrop showed as a dark box around the car. This keeps the car's body as it is (inside the same
outline the stage draws, ModeStageScene's SIL) and turns everything outside it into light only: the backdrop's black
level is taken off and the rest (the rim glow) becomes see-through light that fades out well before the art's edges.
Outside the body the result never darkens what is behind it, so there is no box (ModeStageCarArtTest).

Run from the repository root: python3 android/scripts/gen_stage_car.py
"""
from pathlib import Path

from PIL import Image, ImageDraw

RES = Path(__file__).resolve().parent.parent / "app/src/main/res/drawable-nodpi"
SRC = RES / "rs_splash_car.png"
OUT = RES / "rs_stage_car.png"

# Right half of the body outline in the art's own pixels; the same list as ModeStageScene.kt's SIL
SIL = [(150, 12), (206, 12), (214, 34), (224, 62), (240, 104), (251, 134), (285, 138), (286, 160),
       (262, 166), (272, 214), (275, 272), (268, 332), (238, 344), (150, 346)]
FLOOR = (3, 9, 14)   # the backdrop's black level (premultiplied), taken off outside the body
FADE_IN, FADE_OUT = 6, 46  # the light outside the body is gone within FADE_IN px of the edge, whole after FADE_OUT
SS = 4  # supersampling for the body mask's edge


def body_mask(w: int, h: int) -> list:
    pts = SIL + [(300 - x, y) for (x, y) in reversed(SIL)]
    big = Image.new("L", (w * SS, h * SS), 0)
    ImageDraw.Draw(big).polygon([((x + .5) * SS, (y + .5) * SS) for x, y in pts], fill=255)
    return list(big.resize((w, h), Image.BOX).getdata())


def smooth(e0: float, e1: float, x: float) -> float:
    t = min(1.0, max(0.0, (x - e0) / (e1 - e0)))
    return t * t * (3 - 2 * t)


def main() -> None:
    src = Image.open(SRC).convert("RGBA")
    w, h = src.size
    mask = body_mask(w, h)
    out = Image.new("RGBA", (w, h))
    sp, op = src.load(), out.load()
    for y in range(h):
        for x in range(w):
            r, g, b, a = sp[x, y]
            pre = (r * a / 255, g * a / 255, b * a / 255)
            # Outside the body: light only, black level off, faded out towards the art's edges
            fade = smooth(FADE_IN, FADE_OUT, min(x, y, w - 1 - x, h - 1 - y))
            light = [max(0.0, c - f) * fade for c, f in zip(pre, FLOOR)]
            la = max(light) / 255
            # Inside the body: the art as it was, opaque (what the stage showed over its dark body)
            m = mask[y * w + x] / 255
            pa = m + (1 - m) * la                      # premultiplied blend of body and light
            pc = [m * p + (1 - m) * l for p, l in zip(pre, light)]
            if pa <= 0:
                op[x, y] = (0, 0, 0, 0)
            else:
                op[x, y] = tuple(min(255, round(c / pa)) for c in pc) + (round(pa * 255),)
    out.save(OUT, optimize=True)
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
