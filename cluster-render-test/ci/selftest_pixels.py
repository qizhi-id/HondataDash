"""Check of cluster-render-test/ci/verify_pixels.py with synthetic emulator screenshots.

Usage: python selftest_pixels.py <path to verify_pixels.py>
Needs numpy and Pillow. Prints one PASS/FAIL line per case and ALL_PASS or SOME_FAILED.
Nothing here is evidence about a device; it only exercises the PNG decoder and the thresholds.
"""
import importlib.util
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

VERIFIER = str(Path(sys.argv[1]).resolve())  # subprocesses run from temporary evidence directories
SPEC = importlib.util.spec_from_file_location("vp", VERIFIER)
vp = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(vp)


def pattern():
    """The pattern TestPatternView draws at 800x480; text is approximated."""
    img = Image.new("RGB", (800, 480), (0, 0, 0))
    d = ImageDraw.Draw(img)
    for c in range(1, 8):
        d.line([(800 * c / 8, 0), (800 * c / 8, 480)], fill=(64, 64, 64))
    for r in range(1, 5):
        d.line([(0, 480 * r / 5), (800, 480 * r / 5)], fill=(64, 64, 64))
    for size, xy in ((56, (280, 30)), (24, (300, 95))):
        d.rectangle([xy[0], xy[1], xy[0] + size * 4, xy[1] + size], fill=(255, 255, 255))
    for x0, y0, color in ((0, 0, (255, 0, 0)), (740, 0, (0, 255, 0)),
                          (0, 420, (0, 0, 255)), (740, 420, (255, 255, 0))):
        d.rectangle([x0, y0, x0 + 59, y0 + 59], fill=color)
        d.rectangle([x0 + 20, y0 + 18, x0 + 40, y0 + 40], fill=(0, 0, 0))
    d.line([(340, 240), (460, 240)], fill=(255, 255, 255), width=2)
    d.line([(400, 180), (400, 300)], fill=(255, 255, 255), width=2)
    d.ellipse([340, 180, 460, 300], outline=(255, 255, 255), width=2)
    return img


def console(w, h):
    img = Image.new("RGB", (w, h), (0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rectangle([0, 0, w, 24], fill=(30, 30, 30))
    for i in range(12):
        d.rectangle([12, 30 + i * 36, 300, 46 + i * 36], fill=(60, 60, 60))
        d.text((320, 34 + i * 36), "status text line", fill=(200, 200, 200))
    return img


def overlay(base, rect, content):
    x, y, w, h = rect
    frame = base.copy()
    small = content.resize((w, h), Image.BILINEAR) if content is not None else Image.new("RGB", (w, h))
    region = frame.crop((x, y, x + w, y + h)).convert("RGB")
    frame.paste(Image.blend(region, small, 0.8), (x, y))
    ImageDraw.Draw(frame).text((x + w // 2 - 120, y + 3), "Overlay Display #1 (800 x 480, 160 dpi)",
                               fill=(200, 200, 200))
    return frame


def write_png(path, arr, color_type, filt):
    """Writer with one fixed filter per row, to exercise each decoder branch."""
    h, w, c = arr.shape
    raw = bytearray()
    prev = np.zeros(w * c, dtype=np.int64)
    for y in range(h):
        line = arr[y].reshape(-1).astype(np.int64)
        left = np.concatenate(([0] * c, line[:-c]))
        if filt == 0:
            pred = np.zeros_like(line)
        elif filt == 1:
            pred = left
        elif filt == 2:
            pred = prev
        elif filt == 3:
            pred = (left + prev) // 2
        else:
            corner = np.concatenate(([0] * c, prev[:-c]))
            p = left + prev - corner
            pa, pb, pc = np.abs(p - left), np.abs(p - prev), np.abs(p - corner)
            pred = np.where((pa <= pb) & (pa <= pc), left, np.where(pb <= pc, prev, corner))
        raw.append(filt)
        raw.extend(((line - pred) & 255).astype(np.uint8).tobytes())
        prev = line

    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))

    data = b"\x89PNG\r\n\x1a\n"
    data += chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, color_type, 0, 0, 0))
    data += chunk(b"IDAT", zlib.compress(bytes(raw), 9))
    data += chunk(b"IEND", b"")
    Path(path).write_bytes(data)


def cross_check(tmp, img):
    """decode() must equal Pillow for every filter, RGB and RGBA."""
    for color_type, mode in ((2, "RGB"), (6, "RGBA")):
        arr = np.array(img.convert(mode))
        for filt in range(5):
            path = tmp / f"x-{color_type}-{filt}.png"
            write_png(path, arr, color_type, filt)
            w, h, channels, palette, rows = vp.decode(path)
            mine = np.array(rows, dtype=np.uint8).reshape(h, w, channels)
            assert (mine == arr).all(), (path, np.abs(mine.astype(int) - arr).max())
    # More than 16 colours, or Pillow would write a 4-bit palette file.
    rich = np.array(pattern())
    rich[:, 500:800, 0] = (np.arange(300) * 255 // 299)[None, :]
    rich[:, 500:800, 1] = (np.arange(480)[:, None] * 255 // 479)
    pal = Image.fromarray(rich).convert("P", palette=Image.ADAPTIVE, colors=256)
    pal.save(tmp / "pal.png")
    w, h, channels, palette, rows = vp.decode(tmp / "pal.png")
    mine = np.stack([np.array(row, dtype=np.uint8) for row in rows]).reshape(h, w)
    assert (np.array(palette, dtype=np.uint8)[mine] == np.array(pal.convert("RGB"))).all(), "palette"


def mirrored(frame, rect, depth=4):
    """An empty simulated display mirrors the main display, itself included, half size each time."""
    for _ in range(depth):
        frame = overlay(frame, rect, frame)
    return frame


STEPS = ("baseline", "render", "stopped", "background", "explicit")


def build(tmp, w, h, mode, shown="left"):
    scale = min(0.5, w / 800, h / 480)
    ow, oh = int(800 * scale), int(480 * scale)
    # With a navigation bar the logical area is shorter and the second window sits higher.
    bar = 48 if shown == "navbar" else 0
    left, right = (0, 0, ow, oh), (w - ow, h - bar - oh, ow, oh)
    con = console(w, h)
    home = console(w, h)
    images = {
        "baseline": mirrored(con, left),
        "render": overlay(con, left, pattern()),
        "stopped": mirrored(con, left),
        "background": overlay(home, left, pattern()) if mode == "independent" else mirrored(home, left),
    }
    # ClusterRenderSmoke selects overlay #1 even when the second is present. Keep the
    # right-hand pattern fixtures (with and without navigation bar) as negative cases.
    chosen, other = left, right
    images["explicit"] = mirrored(overlay(con, chosen, pattern()), other, 1 if shown == "shallow" else 4)
    folder = tmp / "evidence"
    keep = folder.parent / "keep"
    folder.mkdir(exist_ok=True)
    keep.mkdir(exist_ok=True)
    mirrored(overlay(con, right, pattern()), left).save(keep / "wrong-side.png")
    for index, (name, img) in enumerate(images.items()):
        if index % 2:
            write_png(folder / f"emulator-{name}.png", np.array(img.convert("RGBA")), 6, 4)
        else:
            img.save(folder / f"emulator-{name}.png")
        shutil.copy(folder / f"emulator-{name}.png", keep / f"{name}.png")
    # A cropped window loses the outer columns of its left markers.
    x, y, ow, oh = chosen
    cropped = images["explicit"].copy()
    ImageDraw.Draw(cropped).rectangle([x, y, x + 14, y + oh], fill=(0, 0, 0))
    cropped.save(keep / "cropped.png")
    # A pattern drawn at half the window size is no more proof than a mirrored copy.
    small = con.copy()
    small.paste(pattern().resize((ow // 2, oh // 2), Image.BILINEAR), (x, y))
    mirrored(small, other).save(keep / "small.png")
    (folder / "smoke-result.txt").write_text(
        "\nINSTRUMENTATION_RESULT: stream=\nRENDER_PASS API=17 background=" + mode
        + " window=ACTIVITY checks=x outcomes=TIMEOUT:1 sha256=" + "0" * 64
        + " bytes=1 path=/sdcard/Download/ClusterRender-R01-report-1.zip\n\nINSTRUMENTATION_CODE: -1\n",
        encoding="utf-8")
    run = verify(tmp, "17", "emulator")
    return run, keep, folder


def verify(tmp, api, source):
    """One run of the verifier on the evidence folder, with only the source named."""
    return subprocess.run([sys.executable, VERIFIER, api, source], cwd=tmp, capture_output=True,
                          text=True, encoding="utf-8")


def extra_cases(tmp, keep, folder):
    """Negative controls for evidence that passed the original four-colour check."""
    blank = Image.new("RGB", (800, 480))
    render = Image.open(keep / "render.png").convert("RGB")
    right = overlay(console(800, 480), (400, 240, 400, 240), pattern())
    transparent = render.convert("RGBA")
    transparent.putalpha(0)
    corners = render.copy()
    ImageDraw.Draw(corners).rectangle((150, 80, 250, 160), fill="black")
    smaller = overlay(console(800, 480), (0, 0, 300, 180), pattern())
    residual = overlay(console(800, 480), (0, 0, 280, 168), pattern())
    image = Image.open(keep / "background.png").convert("RGB")
    ImageDraw.Draw(image).rectangle((185, 304, 220, 339), fill="yellow")
    cases = [
        ("hidden with launcher icon", "background", image, True),
        ("hidden with retained frame", "background", render, False),
        ("blank background", "background", blank, False),
        ("blank baseline", "baseline", blank, False),
        ("blank after Stop", "stopped", blank, False),
        ("21px markers after Stop", "stopped", residual, False),
        ("size change", "stopped", image.transpose(Image.Transpose.ROTATE_90), False),
        ("wrong dimensions", "stopped", image.resize((640, 480)), False),
        ("wrong single display", "render", right, False),
        ("transparent", "render", transparent, False),
        ("no centre cross", "render", corners, False),
        ("wrong scale", "render", smaller, False),
        ("replayed render converted to RGB", "explicit", render, False),
    ]
    ok = True
    for name, step, replacement, accept in cases:
        dest = folder / f"emulator-{step}.png"
        replacement.save(dest)
        result = verify(tmp, "17", "emulator")
        passed = ((result.returncode == 0 and result.stdout.startswith("PIXELS_PASS")) if accept else
                  (result.returncode != 0 and result.stdout.startswith("PIXELS_FAIL")))
        ok &= passed
        print(("PASS" if passed else "FAIL"), name, result.stdout.strip())
        shutil.copy(keep / f"{step}.png", dest)
    result = verify(tmp, "25", "emulator")
    passed = result.returncode != 0 and result.stdout.startswith("PIXELS_FAIL")
    print(("PASS" if passed else "FAIL"), "mismatched API", result.stdout.strip())
    return ok and passed


def main():
    ok = True
    for w, h in ((800, 480), (480, 800)):
        scale = min(0.5, w / 800, h / 480)
        ow, oh = int(800 * scale), int(480 * scale)
        left, right = (0, 0, ow, oh), (w - ow, h - oh, ow, oh)
        for mode, shown in (("hidden", "left"), ("hidden", "shallow"), ("hidden", "navbar"),
                            ("independent", "left")):
            tmp = Path(tempfile.mkdtemp(prefix="pixels-"))
            try:
                cross_check(tmp, pattern())
                run, keep, folder = build(tmp, w, h, mode, shown)
                good = run.returncode == 0 and run.stdout.startswith("PIXELS_PASS API=17 size=") \
                    and " window=400x240 capture=emulator " in run.stdout
                ok &= good
                print(("PASS" if good else "FAIL"), f"{w}x{h}", mode, shown, run.stdout.strip() or run.stderr.strip())
                # The same frames from the guest's own screencap are read under the other name.
                for name in STEPS:
                    shutil.copy(keep / f"{name}.png", folder / f"guest-{name}.png")
                guest = verify(tmp, "17", "guest")
                good = guest.returncode == 0 and guest.stdout.startswith("PIXELS_PASS API=17 size=") \
                    and " window=400x240 capture=guest " in guest.stdout
                ok &= good
                print(("PASS" if good else "FAIL"), f"{w}x{h}", mode, shown, "guest capture", guest.stdout.strip())
                # A missing or unknown source is refused, and so is the other source once it is gone.
                for args in (("17",), ("17", "bogus")):
                    refused = subprocess.run([sys.executable, VERIFIER, *args], cwd=tmp, capture_output=True,
                                             text=True, encoding="utf-8")
                    passed = refused.returncode != 0 and "usage" in refused.stdout
                    ok &= passed
                    print(("PASS" if passed else "FAIL"), f"{w}x{h}", "rejected:", "source", args,
                          refused.stdout.strip())
                for name in STEPS:
                    (folder / f"guest-{name}.png").unlink()
                missing = verify(tmp, "17", "guest")
                passed = missing.returncode != 0 and missing.stdout.startswith("PIXELS_FAIL")
                ok &= passed
                print(("PASS" if passed else "FAIL"), f"{w}x{h}", "rejected:", "no guest capture",
                      missing.stdout.strip())
                # Broken evidence must fail: pattern missing in render, left behind after Stop,
                # a second window left on, a cropped window, a pattern of half the window size,
                # or the pattern gone from an independent background window.
                for name, victim, source in (("no pattern", "render", "baseline"),
                                             ("not cleared", "stopped", "render"),
                                             ("second window", "explicit", "render"),
                                             ("wrong chosen display", "explicit", "wrong-side"),
                                             ("cropped window", "explicit", "cropped"),
                                             ("half-size pattern", "explicit", "small"),
                                             ("background lost", "background", "baseline")):
                    if name == "second window":
                        both = overlay(overlay(console(w, h), left, pattern()), right, pattern())
                        both.save(folder / "emulator-explicit.png")
                    else:
                        shutil.copy(keep / f"{source}.png", folder / f"emulator-{victim}.png")
                    broken = verify(tmp, "17", "emulator")
                    passed = broken.returncode != 0 and broken.stdout.startswith("PIXELS_FAIL")
                    if name == "background lost" and mode != "independent":
                        passed = broken.returncode == 0   # a hidden window leaves nothing to lose
                    ok &= passed
                    print(("PASS" if passed else "FAIL"), f"{w}x{h}", "rejected:", name, broken.stdout.strip())
                    shutil.copy(keep / f"{victim}.png", folder / f"emulator-{victim}.png")
                if w == 800 and mode == "hidden" and shown == "left":
                    ok &= extra_cases(tmp, keep, folder)
            finally:
                shutil.rmtree(tmp, ignore_errors=True)
    print("ALL_PASS" if ok else "SOME_FAILED")
    sys.exit(0 if ok else 1)


main()
