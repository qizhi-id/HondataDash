"""Measure the test pattern in the screenshots of a run.

Usage: python3 verify_pixels.py <api> <emulator|guest>, reading evidence/<source>-<step>.png.
"emulator" is the display the emulator shows, captured from the host; "guest" is the guest's own
screencap.
The platform shows a simulated display as an overlay window on the main display: half size,
alpha 0.8, at the top left for one display and additionally at the bottom right for two. A
simulated display that shows nothing mirrors the main display, so with two of them the window
that was not chosen holds copies of the pattern at half the marker size and smaller.
The corner markers of the pattern are saturated red, green, blue and yellow. Finding exactly
one complete pattern of marker-size blocks proves that the window was drawn in this emulator.
It says nothing about a real cluster, window order, or coexistence with OEM or CarPlay content.
"""
import re
import struct
import sys
import zlib
from pathlib import Path

COLORS = ("red", "green", "blue", "yellow")
NAMES = ("baseline", "render", "stopped", "background", "explicit")
SOURCES = ("emulator", "guest")
MIN = 250   # marker pixels of one color that must be visible; a marker is about 800 pixels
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
        if kind == b"IHDR":
            width, height, depth, color, _, _, interlace = struct.unpack(">IIBBBBB", body)
            if depth != 8 or interlace != 0:
                raise ValueError(f"{path}: unexpected PNG layout")
            channels = {2: 3, 3: 1, 6: 4}.get(color)
            if not channels:
                raise ValueError(f"{path}: unsupported color type {color}")
        elif kind == b"PLTE":
            palette = [tuple(body[i:i + 3]) for i in range(0, len(body), 3)]
        elif kind == b"IDAT":
            chunks.append(body)
        elif kind == b"IEND":
            ended = True
            break
    if not ended or not chunks or not width or not height:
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
    if color == 3 and len(palette) < 256:
        palette += [(0, 0, 0)] * (256 - len(palette))
    return width, height, channels, palette, rows


def measure(source, name):
    """Screenshot -> marker pixel coordinates by color, and the image size."""
    width, height, channels, palette, rows = decode(Path("evidence") / f"{source}-{name}.png")
    found = {color: [] for color in COLORS}
    for y, line in enumerate(rows):
        for x in range(width):
            i = x * channels
            if palette:
                r, g, b = palette[line[i]]
            else:
                r, g, b = line[i], line[i + 1], line[i + 2]
            if r >= 150 and g <= r - 90 and b <= r - 90:
                found["red"].append((x, y))
            elif g >= 150 and r <= g - 90 and b <= g - 90:
                found["green"].append((x, y))
            elif b >= 150 and r <= b - 90 and g <= b - 90:
                found["blue"].append((x, y))
            elif r >= 150 and g >= 150 and b <= min(r, g) - 90:
                found["yellow"].append((x, y))
    return found, (width, height)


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


def blocks(found):
    """Marker pixels of the pattern itself, without the smaller mirrored copies."""
    kept = {}
    for color, points in found.items():
        kept[color] = [point for group in groups(points)
                       if (max(x for x, _ in group) - min(x for x, _ in group) >= BLOCK - 1
                           and max(y for _, y in group) - min(y for _, y in group) >= BLOCK - 1)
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
    if w < 220 or w > 420 or abs(h - w * 480 / 800) > 2:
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


def place(rect, width, height, step):
    """Overlay windows sit at the top left of the main display and at the bottom right."""
    left, top, right, bottom = rect
    if left <= 2 and top <= 2:
        return "left"
    if right > width / 2 and bottom > height / 2 and right > width - 80:
        return "right"
    raise ValueError(f"{step}: pattern at {rect} is in no overlay window of {width}x{height}")


def background_mode():
    text = Path("evidence/smoke-result.txt").read_bytes().replace(b"\r", b"").decode("utf-8", "replace")
    found = re.findall(r"RENDER_PASS API=[0-9]+ background=(hidden|independent)", text)
    if len(found) != 1:
        raise ValueError("No unique RENDER_PASS line for the screenshot run")
    return found[0]


def main(api, source):
    shots = {name: measure(source, name) for name in NAMES}
    width, height = shots["baseline"][1]

    def line(name):
        return ",".join(f"{color}:{len(shots[name][0][color])}" for color in COLORS)

    # One simulated display, no window yet, and again after the explicit Stop: the window then
    # mirrors the main display, and no marker-size block of the pattern may be left in it.
    for step in ("baseline", "stopped"):
        left = blocks(shots[step][0])
        for color in COLORS:
            if left[color]:
                raise ValueError(f"{step} shows a {color} marker of {len(left[color])} pixels")
    # The pattern fills the top-left overlay window.
    drawn = window(blocks(shots["render"][0]), "render")
    place(drawn, width, height, "render")
    # Two simulated displays: only the one that was chosen shows the pattern at window size.
    chosen = place(window(blocks(shots["explicit"][0]), "explicit"), width, height, "explicit")
    # In the background an independent window keeps drawing; a hidden one ended the session by design.
    mode = background_mode()
    if mode == "independent":
        place(window(blocks(shots["background"][0]), "background"), width, height, "background")
    print(f"PIXELS_PASS API={api} size={width}x{height} mode={mode}"
          f" window={drawn[2] + 1}x{drawn[3] + 1} capture={source}"
          f" baseline={line('baseline')} render={line('render')} stopped={line('stopped')}"
          f" background={line('background')} explicit={chosen}:{line('explicit')}")


if __name__ == "__main__":
    try:
        if len(sys.argv) != 3 or sys.argv[2] not in SOURCES:
            raise ValueError(f"usage: verify_pixels.py <api> {'|'.join(SOURCES)}")
        main(sys.argv[1], sys.argv[2])
    except (OSError, ValueError, IndexError, KeyError, struct.error, zlib.error) as failure:
        print(f"PIXELS_FAIL API={sys.argv[1] if len(sys.argv) > 1 else '?'} {failure}")
        sys.exit(1)
