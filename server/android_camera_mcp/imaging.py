"""Pure JPEG grid and labelled-cell coordinate helpers."""

from __future__ import annotations

import io
import math
import re

from PIL import Image, ImageDraw, ImageFont


def parse_grid(spec: str | bool, aspect: float | None = None) -> tuple[int, int]:
    """Return grid columns and rows, using image aspect for an automatic grid."""
    if spec is True or (isinstance(spec, str) and spec.strip().lower() == "auto"):
        if aspect is None:
            return 8, 6
        if not math.isfinite(aspect) or aspect <= 0:
            raise ValueError("grid aspect must be a positive finite number")
        return 8, max(1, round(8 / aspect))
    if not isinstance(spec, str):
        raise ValueError("grid must be 'auto' or COLSxROWS")
    match = re.fullmatch(r"([0-9]+)[xX]([0-9]+)", spec.strip())
    if not match:
        raise ValueError("grid must be 'auto' or COLSxROWS")
    cols, rows = map(int, match.groups())
    if not (2 <= cols <= 26 and 2 <= rows <= 40):
        raise ValueError("grid columns must be 2..26 and rows must be 2..40")
    return cols, rows


def cell_to_crop(
    cell: str, cols: int, rows: int,
    base: tuple[float, float, float, float] | None = None,
) -> tuple[float, float, float, float]:
    """Map a labelled cell or inclusive cell range into normalized crop bounds."""
    if not isinstance(cell, str) or cols <= 0 or rows <= 0:
        raise ValueError("crop_cell must be a cell such as C4 or C4:E6")
    match = re.fullmatch(r"([A-Za-z])([0-9]+)(?::([A-Za-z])([0-9]+))?", "".join(cell.split()))
    if not match:
        raise ValueError("crop_cell must be a cell such as C4 or C4:E6")
    c1, r1, c2, r2 = match.groups()
    first_col, first_row = ord(c1.upper()) - ord("A") + 1, int(r1)
    last_col = ord(c2.upper()) - ord("A") + 1 if c2 else first_col
    last_row = int(r2) if r2 else first_row
    if not all(1 <= col <= cols for col in (first_col, last_col)) or not all(
        1 <= row <= rows for row in (first_row, last_row)
    ):
        raise ValueError(f"crop_cell {cell!r} is outside the {cols}x{rows} grid")
    left, right = sorted((first_col, last_col))
    top, bottom = sorted((first_row, last_row))
    x, y = (left - 1) / cols, (top - 1) / rows
    w, h = (right - left + 1) / cols, (bottom - top + 1) / rows
    if base is not None:
        bx, by, bw, bh = base
        x, y, w, h = bx + x * bw, by + y * bh, w * bw, h * bh
    return x, y, w, h


def grid_caption(cols: int, rows: int) -> str:
    """Describe a grid using its exact dimensions and label extents."""
    return f"grid={cols}x{rows} (columns A-{chr(ord('A') + cols - 1)}, rows 1-{rows})"


def overlay_grid(jpeg: bytes, cols: int, rows: int, quality: int = 85) -> bytes:
    """Draw a visible labelled grid over a JPEG without changing its size."""
    if not (1 <= cols <= 26 and rows >= 1):
        raise ValueError("grid columns must be 1..26 and rows must be positive")
    with Image.open(io.BytesIO(jpeg)) as source:
        image = source.convert("RGBA")
    width, height = image.size
    layer = Image.new("RGBA", image.size, (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)
    cell_size = min(width / cols, height / rows)
    line_width = max(1, round(cell_size / 80))
    font_size = max(8, round(cell_size * 0.22))
    try:
        font = ImageFont.load_default(size=font_size)
    except (TypeError, ValueError, OSError):
        font = ImageFont.load_default()
    for col in range(cols + 1):
        x = min(width - 1, round(col * width / cols))
        draw.line((x, 0, x, height - 1), fill=(0, 0, 0, 190), width=line_width + 2)
        draw.line((x, 0, x, height - 1), fill=(255, 255, 255, 190), width=line_width)
    for row in range(rows + 1):
        y = min(height - 1, round(row * height / rows))
        draw.line((0, y, width - 1, y), fill=(0, 0, 0, 190), width=line_width + 2)
        draw.line((0, y, width - 1, y), fill=(255, 255, 255, 190), width=line_width)
    padding = max(2, round(font_size * 0.2))
    for row in range(rows):
        for col in range(cols):
            label = f"{chr(ord('A') + col)}{row + 1}"
            x = round(col * width / cols) + padding
            y = round(row * height / rows) + padding
            box = draw.textbbox((x, y), label, font=font)
            draw.rectangle(
                (x - padding, y - padding, box[2] + padding, box[3] + padding),
                fill=(0, 0, 0, 175),
            )
            draw.text((x, y), label, font=font, fill=(255, 255, 255, 255))
    output = io.BytesIO()
    Image.alpha_composite(image, layer).convert("RGB").save(output, format="JPEG", quality=quality)
    return output.getvalue()
