"""Measure the test pattern in the screenshots of a run.

Usage: python3 verify_pixels.py <api> <emulator|guest>, reading evidence/<source>-<step>.png.
"emulator" is the display the emulator shows, captured from the host; "guest" is the guest's own
screencap.
The platform shows a simulated display as an overlay window on the main display: half size,
alpha 0.8, at the top left for one display and additionally at the bottom right for two. A
simulated display that shows nothing mirrors the main display, so with two of them the window
that was not chosen holds copies of the pattern at half the marker size and smaller.
The smoke test always selects the first overlay, including its two-display session. Require
its four corner markers and centre cross at the expected scale and position. Window-manager
evidence is needed separately to tie that position to a display ID.
It says nothing about a real cluster, window order, or coexistence with OEM or CarPlay content.
"""
from collections import Counter
import hashlib
import re
import struct
import sys
import zlib
from pathlib import Path

COLORS = ("red", "green", "blue", "yellow")
NAMES = ("baseline", "render", "stopped", "background", "explicit")
SOURCES = ("emulator", "guest")
MIN = 600   # the 30x30 markers have black lettering; 828-856 pixels on the original emulators
MARKER_W = 60 / 800  # marker size relative to the pattern: 60 of 800 pixels wide
MARKER_H = 60 / 480
BLOCK = 22  # pixels wide and high that a marker must measure to be one of the pattern: 30 in a
            # half-size window, 15 in a mirrored copy of it


def decode(path):
    """8-bit RGB, RGBA or palette PNG, not interlaced -> (width, height, channels, palette, rows)."""
    data = path.read_bytes()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError(f"{path} is not a PNG")
    width = height = channels = 0
    color = None
    palette, chunks, ended = [], [], False
    pos = 8
    while pos < len(data):
        length, kind = struct.unpack(">I4s", data[pos:pos + 8])
        body = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if pos > len(data) or zlib.crc32(kind + body) != struct.unpack(">I", data[pos - 4:pos])[0]:
            raise ValueError(f"{path}: invalid PNG chunk")
        if kind == b"IHDR":
            width, height, depth, color, _, _, interlace = struct.unpack(">IIBBBBB", body)
            if (width, height) not in ((800, 480), (480, 800)):
                raise ValueError(f"{path}: unexpected panel size {width}x{height}")
            if depth != 8 or interlace != 0:
                raise ValueError(f"{path}: unexpected PNG layout")
            channels = {2: 3, 3: 1, 6: 4}.get(color)
            if not channels:
                raise ValueError(f"{path}: unsupported color type {color}")
        elif kind == b"PLTE" and color == 3:
            palette = [tuple(body[i:i + 3]) for i in range(0, len(body), 3)]
        elif kind == b"tRNS":
            raise ValueError(f"{path}: transparent screenshot")
        elif kind == b"IDAT":
            chunks.append(body)
        elif kind == b"IEND":
            ended = True
            break
    if not ended or pos != len(data) or not chunks or not width or not height:
        raise ValueError(f"{path}: incomplete PNG")
    stride = width * channels
    raw = zlib.decompress(b"".join(chunks))
    if len(raw) != (stride + 1) * height:
        raise ValueError(f"{path}: pixel data does not match the header")
    rows, previous = [], bytearray(stride)
    for y in range(height):
        offset = y * (stride + 1)
        kind = raw[offset]
        line = bytearray(raw[offset + 1:offset + 1 + stride])
        if kind == 1:    # Sub
            for i in range(channels, stride):
                line[i] = (line[i] + line[i - channels]) & 255
        elif kind == 2:  # Up
            for i in range(stride):
                line[i] = (line[i] + previous[i]) & 255
        elif kind == 3:  # Average
            for i in range(stride):
                left = line[i - channels] if i >= channels else 0
                line[i] = (line[i] + (left + previous[i]) // 2) & 255
        elif kind == 4:  # Paeth
            for i in range(stride):
                a = line[i - channels] if i >= channels else 0
                b = previous[i]
                c = previous[i - channels] if i >= channels else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                line[i] = (line[i] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        elif kind != 0:
            raise ValueError(f"{path}: unknown PNG filter {kind}")
        rows.append(line)
        previous = line
    if color == 3 and not palette:
        raise ValueError(f"{path}: missing palette")
    return width, height, channels, palette, rows


def measure(source, name, expect_pattern):
    """Screenshot -> marker coordinates, image size and decoded RGB fingerprint."""
    width, height, channels, palette, rows = decode(Path("evidence") / f"{source}-{name}.png")
    found = {color: [] for color in COLORS}
    # A blank capture cannot substantiate a successful clear. Sample the overlay itself,
    # since a broken black overlay may leave most of the main console visible.
    samples = Counter()
    horizontal = vertical = 0
    fingerprint = hashlib.sha256()
    for y, line in enumerate(rows):
        if channels == 4 and line[3::4].count(255) != width:
            raise ValueError(f"{name}: non-opaque screenshot")
        if palette:
            line = bytearray(c for index in line for c in palette[index])
        elif channels == 4:
            del line[3::4]
        fingerprint.update(line)
        for x in range(width):
            i = x * 3
            r, g, b = line[i], line[i + 1], line[i + 2]
            if y < 240 and x < 400 and y % 4 == 0 and x % 4 == 0:
                samples[r >> 4, g >> 4, b >> 4] += 1
            if 170 <= x < 230 and 90 <= y < 150 and min(r, g, b) >= 100:
                horizontal += 118 <= y < 122
                vertical += 198 <= x < 202
            if r >= 150 and g <= r - 90 and b <= r - 90:
                found["red"].append((x, y))
            elif g >= 150 and r <= g - 90 and b <= g - 90:
                found["green"].append((x, y))
            elif b >= 150 and r <= b - 90 and g <= b - 90:
                found["blue"].append((x, y))
            elif r >= 150 and g >= 150 and b <= min(r, g) - 90:
                found["yellow"].append((x, y))
    if samples.most_common(1)[0][1] > 0.98 * sum(samples.values()):
        raise ValueError(f"{name}: blank overlay or capture")
    if expect_pattern and min(horizontal, vertical) < 36:
        raise ValueError(f"{name}: no central cross in the first overlay")
    return found, (width, height), fingerprint.digest()


def groups(points):
    """8-connected groups of pixels. The group grows while it is iterated."""
    todo = set(points)
    while todo:
        group = [todo.pop()]
        for x, y in group:
            for dx in (-1, 0, 1):
                for dy in (-1, 0, 1):
                    neighbour = (x + dx, y + dy)
                    if neighbour in todo:
                        todo.remove(neighbour)
                        group.append(neighbour)
        yield group


def blocks(found, minimum=BLOCK):
    """Marker pixels of the pattern itself, without the smaller mirrored copies."""
    kept = {}
    for color, points in found.items():
        kept[color] = [point for group in groups(points)
                       if (max(x for x, _ in group) - min(x for x, _ in group) >= minimum - 1
                           and max(y for _, y in group) - min(y for _, y in group) >= minimum - 1)
                       for point in group]
    return kept


def window(found, step):
    """Rectangle of the one complete pattern in a screenshot: (left, top, right, bottom).

    The four markers must each have the size of one unscaled marker and sit in a common
    rectangle with the proportions of the pattern. A second pattern, a cropped window or
    any stray marker pixel breaks that rectangle.
    """
    boxes = {}
    for color in COLORS:
        if len(found[color]) < MIN:
            raise ValueError(f"{step}: only {len(found[color])} {color} marker pixels")
        xs = [x for x, _ in found[color]]
        ys = [y for _, y in found[color]]
        boxes[color] = (min(xs), min(ys), max(xs), max(ys))
    red, green, blue, yellow = (boxes[color] for color in COLORS)
    rect = (red[0], red[1], green[2], yellow[3])
    left, top, right, bottom = rect
    w, h = right - left + 1, bottom - top + 1
    if left > 2 or top > 2 or abs(w - 400) > 2 or abs(h - 240) > 2 or abs(h - w * 480 / 800) > 2:
        raise ValueError(f"{step}: markers span {w}x{h}, not one pattern of overlay size: {boxes}")
    for color, (x0, y0, x1, y1) in boxes.items():
        if abs(x1 - x0 + 1 - w * MARKER_W) > 4 or abs(y1 - y0 + 1 - h * MARKER_H) > 4:
            raise ValueError(f"{step}: {color} marker is {x1 - x0 + 1}x{y1 - y0 + 1} in a {w}x{h} frame: {boxes}")
    near = lambda a, b: abs(a - b) <= 4
    if not (near(red[0], blue[0]) and near(red[2], blue[2]) and near(red[1], green[1])
            and near(red[3], green[3]) and near(green[0], yellow[0]) and near(green[2], yellow[2])
            and near(blue[1], yellow[1]) and near(blue[3], yellow[3])):
        raise ValueError(f"{step}: markers are not in the corners of one window: {boxes}")
    return rect


def background_mode(api):
    text = Path("evidence/smoke-result.txt").read_bytes().replace(b"\r", b"").decode("utf-8", "replace")
    found = re.findall(r"^(?:INSTRUMENTATION_RESULT: stream=)?RENDER_PASS API=(17|25) "
                       r"background=(hidden|independent) ", text, re.M)
    if len(found) != 1 or found[0][0] != api:
        raise ValueError("No unique RENDER_PASS line for the screenshot run")
    return found[0][1]


def main(api, source):
    mode = background_mode(api)
    visible = {"render", "explicit"}
    if mode == "independent":
        visible.add("background")
    shots = {name: measure(source, name, name in visible) for name in NAMES}
    width, height = shots["baseline"][1]
    if any(size != (width, height) for _, size, _ in shots.values()):
        raise ValueError("Screenshot size changed during the run")

    def line(name):
        return ",".join(f"{color}:{len(shots[name][0][color])}" for color in COLORS)

    # One simulated display, no window yet, and again after the explicit Stop: the window then
    # mirrors the main display, and no marker-size block of the pattern may be left in it.
    for step in ("baseline", "stopped"):
        # There is no second display to mirror the pattern in either of these steps.
        left = blocks(shots[step][0], 14)
        for color in COLORS:
            if left[color]:
                raise ValueError(f"{step} shows a {color} marker of {len(left[color])} pixels")
    # The pattern fills the top-left overlay window.
    drawn = window(blocks(shots["render"][0]), "render")
    # Both sessions select overlay #1. The second capture has a different clock and display ID.
    window(blocks(shots["explicit"][0]), "explicit")
    if shots["explicit"][2] == shots["render"][2]:
        raise ValueError("Explicit display evidence repeats the single-display capture")
    # API 25's launcher shows a yellow mail icon. One icon is not a retained pattern.
    background = shots["background"][0]
    if mode == "independent":
        window(blocks(background), "background")
    elif all(blocks(background, 14).values()):
        raise ValueError("Hidden background still shows all four marker colors")
    print(f"PIXELS_PASS API={api} size={width}x{height} mode={mode}"
          f" window={drawn[2] - drawn[0] + 1}x{drawn[3] - drawn[1] + 1} capture={source}"
          f" baseline={line('baseline')} render={line('render')} stopped={line('stopped')}"
          f" background={line('background')} explicit=left:{line('explicit')}")


if __name__ == "__main__":
    try:
        if len(sys.argv) != 3 or sys.argv[2] not in SOURCES:
            raise ValueError(f"usage: verify_pixels.py <api> {'|'.join(SOURCES)}")
        main(sys.argv[1], sys.argv[2])
    except (OSError, ValueError, IndexError, KeyError, struct.error, zlib.error) as failure:
        print(f"PIXELS_FAIL API={sys.argv[1] if len(sys.argv) > 1 else '?'} {failure}")
        sys.exit(1)
