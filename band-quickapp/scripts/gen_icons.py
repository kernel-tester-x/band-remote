#!/usr/bin/env python3
"""Zero-dependency pure-Python SDF anti-aliased RGBA PNG icon generator for Band Remote v2.1."""
import math
import os
import struct
import zlib

OUT_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "src", "common", "icons")


def write_png(path, w, h, pixels):
    raw = bytearray()
    for y in range(h):
        raw.append(0)
        row_start = y * w * 4
        raw.extend(pixels[row_start : row_start + w * 4])

    def chunk(tag, data):
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(png)


def clamp(v, lo=0.0, hi=1.0):
    return lo if v < lo else (hi if v > hi else v)


def sd_segment(px, py, ax, ay, bx, by):
    pax, pay = px - ax, py - ay
    bax, bay = bx - ax, by - ay
    denom = bax * bax + bay * bay
    h = clamp((pax * bax + pay * bay) / denom) if denom > 1e-9 else 0.0
    dx, dy = pax - bax * h, pay - bay * h
    return math.hypot(dx, dy)


def sd_round_box(px, py, cx, cy, hw, hh, r):
    qx = abs(px - cx) - hw + r
    qy = abs(py - cy) - hh + r
    return math.hypot(max(qx, 0.0), max(qy, 0.0)) + min(max(qx, qy), 0.0) - r


def sd_circle(px, py, cx, cy, r):
    return math.hypot(px - cx, py - cy) - r


def sd_triangle_filled(px, py, ax, ay, bx, by, cx, cy):
    # Signed distance to triangle (negative inside)
    e0x, e0y = bx - ax, by - ay
    e1x, e1y = cx - bx, cy - by
    e2x, e2y = ax - cx, ay - cy
    v0x, v0y = px - ax, py - ay
    v1x, v1y = px - bx, py - by
    v2x, v2y = px - cx, py - cy
    d0 = sd_segment(px, py, ax, ay, bx, by)
    d1 = sd_segment(px, py, bx, by, cx, cy)
    d2 = sd_segment(px, py, cx, cy, ax, ay)
    d = min(d0, d1, d2)
    s = 1.0 if (e0x * e2y - e0y * e2x) < 0 else -1.0
    c0 = s * (v0x * e0y - v0y * e0x)
    c1 = s * (v1x * e1y - v1y * e1x)
    c2 = s * (v2x * e2y - v2y * e2x)
    if c0 >= 0 and c1 >= 0 and c2 >= 0:
        return -d
    return d


def render_icon(name, size, draw_fn):
    buf = bytearray(size * size * 4)
    for y in range(size):
        ny = (y + 0.5) / size * 24.0
        for x in range(size):
            nx = (x + 0.5) / size * 24.0
            r, g, b, a = draw_fn(nx, ny)
            idx = (y * size + x) * 4
            buf[idx] = int(clamp(r) * 255)
            buf[idx + 1] = int(clamp(g) * 255)
            buf[idx + 2] = int(clamp(b) * 255)
            buf[idx + 3] = int(clamp(a) * 255)
    os.makedirs(OUT_DIR, exist_ok=True)
    write_png(os.path.join(OUT_DIR, name), size, size, buf)


def aa_stroke(dist, half_w=1.05):
    return clamp(0.5 - (dist - half_w) / 0.85)


def aa_fill(dist):
    return clamp(0.5 - dist / 0.85)


def mono(rgb, alpha_fn):
    r, g, b = rgb
    def fn(x, y):
        return (r, g, b, alpha_fn(x, y))
    return fn


WHITE = (0.95, 0.97, 1.0)
DARK = (0.09, 0.13, 0.20)
SKY = (0.58, 0.78, 1.0)
ROSE = (0.99, 0.65, 0.69)
MINT = (0.43, 0.91, 0.82)
AMBER = (0.99, 0.73, 0.45)


def icon_kb(x, y):
    d = abs(sd_round_box(x, y, 12, 12, 9.5, 6.5, 2.5))
    dots = min(
        sd_circle(x, y, 7, 9.5, 0.9),
        sd_circle(x, y, 10.3, 9.5, 0.9),
        sd_circle(x, y, 13.7, 9.5, 0.9),
        sd_circle(x, y, 17, 9.5, 0.9),
        sd_circle(x, y, 8.5, 12.6, 0.9),
        sd_circle(x, y, 12, 12.6, 0.9),
        sd_circle(x, y, 15.5, 12.6, 0.9),
        sd_segment(x, y, 8, 15.5, 16, 15.5) - 0.1,
    )
    return max(aa_stroke(d, 0.95), aa_fill(dots))


def icon_apps(x, y):
    d = min(
        abs(sd_round_box(x, y, 7.2, 7.2, 3.3, 3.3, 1.4)),
        abs(sd_round_box(x, y, 16.8, 7.2, 3.3, 3.3, 1.4)),
        abs(sd_round_box(x, y, 7.2, 16.8, 3.3, 3.3, 1.4)),
        abs(sd_round_box(x, y, 16.8, 16.8, 3.3, 3.3, 1.4)),
    )
    return aa_stroke(d, 0.95)


def icon_yt(x, y):
    # Optically nudged +1px right play triangle
    d = sd_triangle_filled(x, y, 8.5, 6.0, 18.5, 12.0, 8.5, 18.0)
    return aa_fill(d)


def icon_cam(x, y):
    body = abs(sd_round_box(x, y, 12, 13.2, 8.8, 6.0, 2.2))
    top = sd_segment(x, y, 8.5, 7.2, 10.0, 5.2)
    top2 = sd_segment(x, y, 10.0, 5.2, 14.0, 5.2)
    top3 = sd_segment(x, y, 14.0, 5.2, 15.5, 7.2)
    lens = abs(sd_circle(x, y, 12, 13.2, 3.2))
    return aa_stroke(min(body, top, top2, top3, lens), 0.95)


def icon_gemini(x, y):
    # Smooth 4-point Gemini sparkle star using astroid-like superellipse |dx|^p + |dy|^p <= R^p
    dx = abs(x - 12.0) / 9.2
    dy = abs(y - 12.0) / 9.2
    p = 0.56
    val = (dx ** p + dy ** p) ** (1.0 / p) if (dx > 0 or dy > 0) else 0.0
    dist = (val - 1.0) * 5.2
    a = aa_fill(dist)
    # Subtle Gemini blue -> lavender -> pink gradient
    t = clamp((x + y - 8.0) / 28.0)
    r = 0.55 + 0.35 * t
    g = 0.78 - 0.22 * t
    b = 1.00 - 0.05 * t
    return (r, g, b, a)


def icon_wa(x, y):
    ring = abs(sd_circle(x, y, 12.3, 11.7, 7.6))
    tail1 = sd_segment(x, y, 6.5, 16.5, 4.5, 19.5)
    tail2 = sd_segment(x, y, 4.5, 19.5, 8.8, 18.4)
    phone = sd_segment(x, y, 9.6, 9.5, 14.6, 14.2)
    return aa_stroke(min(ring, tail1, tail2, phone), 0.95)


def icon_chrome(x, y):
    outer = abs(sd_circle(x, y, 12, 12, 8.4))
    inner = abs(sd_circle(x, y, 12, 12, 3.2))
    s1 = sd_segment(x, y, 12.0, 8.8, 19.8, 8.8)
    s2 = sd_segment(x, y, 9.2, 13.6, 5.2, 6.8)
    s3 = sd_segment(x, y, 14.8, 13.6, 11.0, 20.2)
    return aa_stroke(min(outer, inner, s1, s2, s3), 0.95)


def icon_maps(x, y):
    head = abs(sd_circle(x, y, 12, 9.8, 6.0))
    pin_l = sd_segment(x, y, 6.8, 12.8, 12.0, 20.6)
    pin_r = sd_segment(x, y, 17.2, 12.8, 12.0, 20.6)
    dot = abs(sd_circle(x, y, 12, 9.8, 2.2))
    return aa_stroke(min(head, pin_l, pin_r, dot), 0.95)


def icon_back(x, y):
    d = min(sd_segment(x, y, 15, 6.5, 9, 12), sd_segment(x, y, 9, 12, 15, 17.5))
    return aa_stroke(d, 1.15)


def icon_home(x, y):
    d = abs(sd_circle(x, y, 12, 12, 6.2))
    return aa_stroke(d, 1.15)


def icon_recents(x, y):
    d = abs(sd_round_box(x, y, 12, 12, 5.8, 5.8, 2.0))
    return aa_stroke(d, 1.15)


def icon_lock(x, y):
    box = abs(sd_round_box(x, y, 12, 15.2, 6.2, 4.4, 1.6))
    arch_l = sd_segment(x, y, 8.6, 10.8, 8.6, 8.2)
    arch_r = sd_segment(x, y, 15.4, 10.8, 15.4, 8.2)
    arch_t = abs(sd_circle(x, y, 12, 8.2, 3.4)) if y <= 8.2 else 99.0
    return aa_stroke(min(box, arch_l, arch_r, arch_t), 1.0)


def icon_pad(x, y):
    c = abs(sd_circle(x, y, 12, 12, 3.0))
    d = min(
        c,
        sd_segment(x, y, 12, 3.5, 12, 6.8),
        sd_segment(x, y, 12, 17.2, 12, 20.5),
        sd_segment(x, y, 3.5, 12, 6.8, 12),
        sd_segment(x, y, 17.2, 12, 20.5, 12),
    )
    return aa_stroke(d, 1.05)


def icon_mouse(x, y):
    d = min(
        sd_segment(x, y, 6.0, 4.5, 10.5, 19.5),
        sd_segment(x, y, 6.0, 4.5, 18.8, 11.5),
        sd_segment(x, y, 18.8, 11.5, 13.0, 13.4),
        sd_segment(x, y, 13.0, 13.4, 10.5, 19.5),
    )
    return aa_stroke(d, 1.05)


def main():
    specs = [
        ("ic_kb.png", 36, mono(WHITE, icon_kb)),
        ("ic_apps.png", 36, mono(WHITE, icon_apps)),
        ("ic_yt.png", 36, mono(ROSE, icon_yt)),
        ("ic_cam.png", 36, mono(WHITE, icon_cam)),
        ("ic_gemini.png", 36, icon_gemini),
        ("ic_wa.png", 36, mono(MINT, icon_wa)),
        ("ic_chrome.png", 36, mono(SKY, icon_chrome)),
        ("ic_maps.png", 36, mono(AMBER, icon_maps)),
        ("ic_back.png", 28, mono(WHITE, icon_back)),
        ("ic_home.png", 28, mono(DARK, icon_home)),
        ("ic_recents.png", 28, mono(WHITE, icon_recents)),
        ("ic_lock.png", 28, mono(ROSE, icon_lock)),
        ("ic_pad.png", 44, mono(SKY, icon_pad)),
        ("ic_mouse.png", 44, mono(SKY, icon_mouse)),
    ]
    for name, sz, fn in specs:
        render_icon(name, sz, fn)
    print(f"Generated {len(specs)} PNG icons in {OUT_DIR}")


if __name__ == "__main__":
    main()
