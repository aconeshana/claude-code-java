#!/usr/bin/env python3
"""Render a pyte.Screen (or raw ANSI capture) to a crisp PNG screenshot.

Used by ``tui_drive.py`` for ``{"screenshot": "name.png"}`` steps, and also
callable directly from the CLI to render a raw ANSI capture or stack two
before/after screenshots into a single comparison image::

    python3 .claude/skills/verify-poco/helpers/tui_screenshot.py \\
      --ansi capture.ansi --out shot.png --cols 120 --rows 40 --title "TUI"

    python3 .claude/skills/verify-poco/helpers/tui_screenshot.py \\
      --compare before.png after.png --out diff.png --labels "Before" "After"
"""

from __future__ import annotations

import argparse
import os
from pathlib import Path
import sys
import unicodedata

DEFAULT_PYDEPS = Path(os.environ.get("CCJ_PERF_PYDEPS", "/tmp/ccj-perf/pydeps"))
if DEFAULT_PYDEPS.is_dir() and str(DEFAULT_PYDEPS) not in sys.path:
    sys.path.insert(0, str(DEFAULT_PYDEPS))

from PIL import Image, ImageDraw, ImageFont  # noqa: E402


THEMES = {
    "dark": {
        "bg": (18, 19, 22),
        "fg": (228, 230, 235),
        "cursor": (228, 230, 235),
        "header_bg": (32, 35, 42),
        "header_fg": (235, 238, 244),
        "header_accent": (215, 119, 87),
    },
    "light": {
        "bg": (250, 250, 252),
        "fg": (28, 30, 36),
        "cursor": (28, 30, 36),
        "header_bg": (234, 236, 242),
        "header_fg": (28, 30, 36),
        "header_accent": (215, 119, 87),
    },
}

ANSI_NAMED = {
    "black": (24, 26, 30),
    "red": (205, 76, 76),
    "green": (78, 186, 101),
    "brown": (215, 165, 62),
    "yellow": (215, 165, 62),
    "blue": (92, 148, 226),
    "magenta": (188, 118, 224),
    "cyan": (68, 188, 196),
    "white": (210, 214, 220),
    "brightblack": (105, 110, 120),
    "brightred": (255, 107, 128),
    "brightgreen": (110, 224, 132),
    "brightbrown": (255, 210, 80),
    "brightyellow": (255, 210, 80),
    "brightblue": (135, 180, 255),
    "brightmagenta": (220, 150, 255),
    "brightcyan": (110, 230, 235),
    "brightwhite": (255, 255, 255),
}

MONO_REGULAR_CANDIDATES = [
    ("/System/Library/Fonts/Menlo.ttc", 0),
    ("/System/Library/Fonts/Monaco.ttf", 0),
    ("/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf", 0),
    ("/usr/share/fonts/truetype/liberation/LiberationMono-Regular.ttf", 0),
    ("/usr/share/fonts/opentype/noto/NotoSansMono-Regular.ttf", 0),
]

MONO_BOLD_CANDIDATES = [
    ("/System/Library/Fonts/Menlo.ttc", 1),
    ("/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf", 0),
    ("/usr/share/fonts/truetype/liberation/LiberationMono-Bold.ttf", 0),
    ("/usr/share/fonts/opentype/noto/NotoSansMono-Bold.ttf", 0),
]

CJK_REGULAR_CANDIDATES = [
    ("/System/Library/Fonts/PingFang.ttc", 0),
    ("/System/Library/Fonts/Hiragino Sans GB.ttc", 0),
    ("/System/Library/Fonts/STHeiti Light.ttc", 0),
    ("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc", 0),
    ("/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc", 0),
]

CJK_BOLD_CANDIDATES = [
    ("/System/Library/Fonts/PingFang.ttc", 2),
    ("/System/Library/Fonts/Hiragino Sans GB.ttc", 1),
    ("/System/Library/Fonts/STHeiti Medium.ttc", 0),
    ("/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc", 0),
]

SYMBOL_CANDIDATES = [
    ("/System/Library/Fonts/Apple Symbols.ttf", 0),
    ("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf", 0),
    ("/usr/share/fonts/truetype/noto/NotoSansSymbols2-Regular.ttf", 0),
]

BOX_CHARS = set("┌┐└┘├┤┬┴┼─│╭╮╰╯━┃⎿")
BLOCK_SHADES = {"█": 1.0, "▓": 0.72, "▒": 0.48, "░": 0.25}


def _load_font(candidates: list[tuple[str, int]], size: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    for path, index in candidates:
        if Path(path).is_file():
            try:
                return ImageFont.truetype(path, size, index=index)
            except OSError:
                continue
    return ImageFont.load_default()


def _resolve_color(value: object, default_rgb: tuple[int, int, int]) -> tuple[int, int, int]:
    if not value or value == "default":
        return default_rgb
    name = str(value).strip().lower()
    if name in ANSI_NAMED:
        return ANSI_NAMED[name]
    if name.startswith("#"):
        name = name[1:]
    if len(name) == 6:
        try:
            return (int(name[0:2], 16), int(name[2:4], 16), int(name[4:6], 16))
        except ValueError:
            pass
    return default_rgb


def _is_wide(ch: str) -> bool:
    if not ch:
        return False
    ea = unicodedata.east_asian_width(ch[0])
    return ea in ("W", "F")


def _blend(fg: tuple[int, int, int], bg: tuple[int, int, int], alpha: float) -> tuple[int, int, int]:
    return (
        int(bg[0] + (fg[0] - bg[0]) * alpha),
        int(bg[1] + (fg[1] - bg[1]) * alpha),
        int(bg[2] + (fg[2] - bg[2]) * alpha),
    )


def _draw_box_char(draw: ImageDraw.ImageDraw, ch: str, x: int, y: int,
                   cell_w: int, cell_h: int, fg: tuple[int, int, int]) -> None:
    mx = x + cell_w // 2
    my = y + cell_h // 2
    x0, x1 = x, x + cell_w - 1
    y0, y1 = y, y + cell_h - 1
    w = 2 if ch in ("━", "┃") else 1
    if ch in ("─", "━"):
        draw.line([(x0, my), (x1, my)], fill=fg, width=w)
    elif ch in ("│", "┃"):
        draw.line([(mx, y0), (mx, y1)], fill=fg, width=w)
    elif ch in ("┌", "╭"):
        draw.line([(mx, my), (x1, my)], fill=fg, width=1)
        draw.line([(mx, my), (mx, y1)], fill=fg, width=1)
    elif ch in ("┐", "╮"):
        draw.line([(x0, my), (mx, my)], fill=fg, width=1)
        draw.line([(mx, my), (mx, y1)], fill=fg, width=1)
    elif ch in ("└", "╰", "⎿"):
        draw.line([(mx, y0), (mx, my)], fill=fg, width=1)
        draw.line([(mx, my), (x1, my)], fill=fg, width=1)
    elif ch in ("┘", "╯"):
        draw.line([(mx, y0), (mx, my)], fill=fg, width=1)
        draw.line([(x0, my), (mx, my)], fill=fg, width=1)
    elif ch == "├":
        draw.line([(mx, y0), (mx, y1)], fill=fg, width=1)
        draw.line([(mx, my), (x1, my)], fill=fg, width=1)
    elif ch == "┤":
        draw.line([(mx, y0), (mx, y1)], fill=fg, width=1)
        draw.line([(x0, my), (mx, my)], fill=fg, width=1)
    elif ch == "┬":
        draw.line([(x0, my), (x1, my)], fill=fg, width=1)
        draw.line([(mx, my), (mx, y1)], fill=fg, width=1)
    elif ch == "┴":
        draw.line([(mx, y0), (mx, my)], fill=fg, width=1)
        draw.line([(x0, my), (x1, my)], fill=fg, width=1)
    elif ch == "┼":
        draw.line([(x0, my), (x1, my)], fill=fg, width=1)
        draw.line([(mx, y0), (mx, y1)], fill=fg, width=1)


def render_pyte_screen(
    screen,
    out_path: Path | str,
    *,
    title: str | None = None,
    show_cursor: bool = True,
    theme: str = "dark",
    font_size: int = 14,
) -> Path:
    """Render a pyte.Screen buffer (colors, styles, CJK, box borders) to a PNG file."""
    palette = THEMES.get(theme, THEMES["dark"])
    default_bg = palette["bg"]
    default_fg = palette["fg"]

    cell_w = max(8, int(round(font_size * 0.6)))
    cell_h = max(16, int(round(font_size * 1.38)))
    pad_x = 14
    pad_y = 10
    header_h = 30 if title else 0

    cols = int(screen.columns)
    rows = int(screen.lines)
    width = pad_x * 2 + cols * cell_w
    height = header_h + pad_y * 2 + rows * cell_h

    mono = _load_font(MONO_REGULAR_CANDIDATES, font_size)
    mono_bold = _load_font(MONO_BOLD_CANDIDATES, font_size)
    cjk = _load_font(CJK_REGULAR_CANDIDATES, font_size)
    cjk_bold = _load_font(CJK_BOLD_CANDIDATES, font_size)
    sym = _load_font(SYMBOL_CANDIDATES, font_size)
    title_font = _load_font(CJK_BOLD_CANDIDATES + MONO_BOLD_CANDIDATES, 13)

    img = Image.new("RGB", (width, height), default_bg)
    draw = ImageDraw.Draw(img)

    if title:
        draw.rectangle([(0, 0), (width, header_h)], fill=palette["header_bg"])
        draw.rectangle([(0, 0), (5, header_h)], fill=palette["header_accent"])
        draw.text((14, 6), title, font=title_font, fill=palette["header_fg"])

    cursor = getattr(screen, "cursor", None)
    cursor_visible = (
        show_cursor
        and cursor is not None
        and not getattr(cursor, "hidden", False)
    )
    cursor_x = int(cursor.x) if cursor_visible else -1
    cursor_y = int(cursor.y) if cursor_visible else -1

    y0 = header_h + pad_y
    default_char = screen.default_char
    for r in range(rows):
        row_buf = screen.buffer[r]
        y = y0 + r * cell_h
        c = 0
        while c < cols:
            cell = row_buf[c] if c in row_buf else default_char
            ch = cell.data
            if ch == "":
                # Trailing padding slot of a double-width character already painted at c - 1.
                c += 1
                continue
            wide = _is_wide(ch)
            span = 2 if (wide and c + 1 < cols) else 1

            fg = _resolve_color(cell.fg, default_fg)
            bg = _resolve_color(cell.bg, default_bg)
            if cell.reverse:
                fg, bg = bg, fg
            if cursor_visible and r == cursor_y and c == cursor_x:
                bg = palette["cursor"]
                fg = default_bg

            x = pad_x + c * cell_w
            cell_px_w = span * cell_w
            if bg != default_bg:
                draw.rectangle([(x, y), (x + cell_px_w - 1, y + cell_h - 1)], fill=bg)

            if ch in BOX_CHARS:
                _draw_box_char(draw, ch, x, y, cell_w, cell_h, fg)
            elif ch == "⏺":
                cx = x + cell_w // 2
                cy = y + cell_h // 2
                rad = max(2, cell_w // 3)
                draw.ellipse([(cx - rad, cy - rad), (cx + rad, cy + rad)], fill=fg)
            elif ch == "⏵":
                px0 = x + 1
                px1 = x + cell_w - 2
                py0 = y + cell_h // 4
                py1 = y + cell_h - cell_h // 4
                draw.polygon([(px0, py0), (px1, y + cell_h // 2), (px0, py1)], fill=fg)
            elif ch == "▎":
                draw.rectangle([(x, y), (x + max(1, cell_w // 4), y + cell_h - 1)], fill=fg)
            elif ch in BLOCK_SHADES:
                shade = _blend(fg, bg, BLOCK_SHADES[ch])
                draw.rectangle([(x, y), (x + cell_px_w - 1, y + cell_h - 1)], fill=shade)
            elif ch == "▀":
                draw.rectangle([(x, y), (x + cell_px_w - 1, y + cell_h // 2 - 1)], fill=fg)
            elif ch == "▄":
                draw.rectangle([(x, y + cell_h // 2), (x + cell_px_w - 1, y + cell_h - 1)], fill=fg)
            elif ch != " ":
                cp = ord(ch[0])
                if wide or cp > 0x2E80:
                    font = cjk_bold if cell.bold else cjk
                    draw.text((x + 1, y + 1), ch, font=font, fill=fg)
                elif 0x2300 <= cp <= 0x27BF and cp not in (0x25CF, 0x25CB, 0x276F):
                    draw.text((x, y + 1), ch, font=sym, fill=fg)
                else:
                    font = mono_bold if cell.bold else mono
                    draw.text((x, y + 1), ch, font=font, fill=fg)

            if cell.underscore:
                draw.line([(x, y + cell_h - 2), (x + cell_px_w - 1, y + cell_h - 2)], fill=fg, width=1)
            if cell.strikethrough:
                mid_y = y + cell_h // 2
                draw.line([(x, mid_y), (x + cell_px_w - 1, mid_y)], fill=fg, width=1)

            c += span

    target = Path(out_path)
    target.parent.mkdir(parents=True, exist_ok=True)
    img.save(target, format="PNG")
    return target


def render_ansi_file(
    ansi_path: Path,
    out_path: Path,
    *,
    cols: int = 120,
    rows: int = 40,
    title: str | None = None,
    theme: str = "dark",
) -> Path:
    """Feed a raw ANSI capture through pyte and render the resulting screen to PNG."""
    import pyte  # type: ignore

    screen = pyte.Screen(cols, rows)
    stream = pyte.Stream(screen)
    raw = ansi_path.read_text(encoding="utf-8", errors="replace")
    # Convert bare LF to CRLF for captured line-oriented dumps (e.g. tmux capture-pane -e -p)
    # when no explicit cursor positioning is present.
    if "\x1b[" not in raw or ("H" not in raw and "\r" not in raw):
        raw = raw.replace("\n", "\r\n")
    stream.feed(raw)
    return render_pyte_screen(screen, out_path, title=title, show_cursor=False, theme=theme)


def stack_compare(before_path: Path, after_path: Path, out_path: Path,
                  labels: tuple[str, str] = ("Before", "After")) -> Path:
    """Stack two PNG screenshots vertically with clear banner headers."""
    before = Image.open(before_path).convert("RGB")
    after = Image.open(after_path).convert("RGB")
    font = _load_font(CJK_BOLD_CANDIDATES + MONO_BOLD_CANDIDATES, 14)

    header_h = 30
    gap = 10
    width = max(before.width, after.width)
    height = header_h + before.height + gap + header_h + after.height
    canvas = Image.new("RGB", (width, height), (28, 30, 36))
    draw = ImageDraw.Draw(canvas)

    draw.rectangle([(0, 0), (width, header_h)], fill=(52, 24, 26))
    draw.rectangle([(0, 0), (5, header_h)], fill=(255, 86, 86))
    draw.text((14, 6), labels[0], font=font, fill=(242, 244, 248))
    canvas.paste(before, (0, header_h))

    y2 = header_h + before.height + gap
    draw.rectangle([(0, y2), (width, y2 + header_h)], fill=(20, 48, 30))
    draw.rectangle([(0, y2), (5, y2 + header_h)], fill=(72, 210, 115))
    draw.text((14, y2 + 6), labels[1], font=font, fill=(242, 244, 248))
    canvas.paste(after, (0, y2 + header_h))

    out_path.parent.mkdir(parents=True, exist_ok=True)
    canvas.save(out_path, format="PNG")
    return out_path


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ansi", type=Path, help="raw ANSI file to render to PNG")
    parser.add_argument("--compare", nargs=2, type=Path, metavar=("BEFORE", "AFTER"),
                        help="stack two PNGs vertically for before/after comparison")
    parser.add_argument("--labels", nargs=2, default=["Before", "After"],
                        metavar=("BEFORE_LABEL", "AFTER_LABEL"))
    parser.add_argument("--out", required=True, type=Path, help="output PNG path")
    parser.add_argument("--cols", type=int, default=120)
    parser.add_argument("--rows", type=int, default=40)
    parser.add_argument("--title", default=None)
    parser.add_argument("--theme", choices=sorted(THEMES), default="dark")
    args = parser.parse_args()

    if args.compare:
        written = stack_compare(args.compare[0], args.compare[1], args.out,
                                labels=(args.labels[0], args.labels[1]))
        print(f"wrote {written}", flush=True)
        return 0
    if args.ansi:
        written = render_ansi_file(args.ansi, args.out, cols=args.cols, rows=args.rows,
                                   title=args.title, theme=args.theme)
        print(f"wrote {written}", flush=True)
        return 0
    parser.error("pass either --ansi <file> or --compare <before.png> <after.png>")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
