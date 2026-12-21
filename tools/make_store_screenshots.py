"""Builds the Play Store phone screenshots (1080x1920) from the app captures.

Captures live in screenshots/play-store/source/srcN.jpg (691x1536). Each one is
cropped to the app surface (OS status bar and gesture bar removed), then placed
on an off-white "instrument" frame that mirrors the app's own visual language:
IBM Plex, hairline rules, tick marks and the two link colours.

Run from the repository root:

    python tools/make_store_screenshots.py
"""

from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "screenshots" / "play-store" / "source"
OUT = ROOT / "screenshots" / "play-store" / "phone"
FONT = ROOT / "app" / "src" / "main" / "res" / "font"

W, H = 1080, 1920
MARGIN = 72
BG = (243, 243, 240)
INK = (22, 22, 26)
MUTED = (78, 78, 87)
FAINT = (158, 158, 150)
HAIRLINE = (216, 216, 209)
TEAL = (11, 122, 112)
BLUE = (61, 91, 217)

# Capture crop: drop the Android status bar (ends by y=52) and the gesture bar
# (starts at y=1518). The window clears the status bar with room to spare, which
# also keeps the browser capture's brand row, sitting 18px higher than the rest,
# fully inside the frame.
CROP_TOP = 56
CROP_BOTTOM = 1500

PHONE_W = 588
PHONE_TOP = 608


def font(name: str, size: int) -> ImageFont.FreeTypeFont:
    return ImageFont.truetype(str(FONT / name), size)


SANS_SEMIBOLD = font("ibm_plex_sans_semibold.ttf", 80)
SANS_REGULAR = font("ibm_plex_sans_regular.ttf", 30)
SANS_WORDMARK = font("ibm_plex_sans_semibold.ttf", 27)
MONO = font("ibm_plex_mono_medium.ttf", 21)
MONO_SMALL = font("ibm_plex_mono_medium.ttf", 16)
MONO_INDEX = font("ibm_plex_mono_medium.ttf", 20)


def text_width(text: str, f: ImageFont.FreeTypeFont, tracking: float) -> float:
    if not text:
        return 0.0
    return sum(f.getlength(ch) for ch in text) + tracking * (len(text) - 1)


def draw_tracked(
    draw: ImageDraw.ImageDraw,
    xy: tuple[float, float],
    text: str,
    f: ImageFont.FreeTypeFont,
    fill: tuple[int, int, int],
    tracking: float = 0.0,
    anchor_right: bool = False,
) -> None:
    """Draws text with letter-spacing (Pillow has no tracking support)."""
    width = text_width(text, f, tracking)
    x = xy[0] - width if anchor_right else xy[0]
    baseline = xy[1]
    for ch in text:
        draw.text((x, baseline), ch, font=f, fill=fill, anchor="ls")
        x += f.getlength(ch) + tracking


def wrap(text: str, f: ImageFont.FreeTypeFont, max_width: float) -> list[str]:
    lines: list[str] = []
    current = ""
    for word in text.split():
        candidate = f"{current} {word}".strip()
        if f.getlength(candidate) <= max_width:
            current = candidate
        else:
            if current:
                lines.append(current)
            current = word
    if current:
        lines.append(current)
    return lines


def rounded_mask(size: tuple[int, int], radius: int, ss: int = 4) -> Image.Image:
    w, h = size
    mask = Image.new("L", (w * ss, h * ss), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        (0, 0, w * ss - 1, h * ss - 1), radius=radius * ss, fill=255
    )
    return mask.resize((w, h), Image.LANCZOS)


def link_divider(draw: ImageDraw.ImageDraw, y: int) -> None:
    """Hairline with the two link colours on its ends, plus tiny labels."""
    left, right = MARGIN, W - MARGIN
    draw.line((left, y, right, y), fill=HAIRLINE, width=1)
    draw.line((left, y, left + 46, y), fill=TEAL, width=2)
    draw.line((right - 46, y, right, y), fill=BLUE, width=2)

    draw.rectangle((left, y - 34, left + 8, y - 26), fill=TEAL)
    draw_tracked(draw, (left + 18, y - 22), "WI-FI", MONO_SMALL, FAINT, 2.2)

    draw_tracked(
        draw, (right - 16, y - 22), "MOBILE", MONO_SMALL, FAINT, 2.2, anchor_right=True
    )
    draw.rectangle((right - 8, y - 34, right, y - 26), fill=BLUE)


def build_slide(
    source: Path,
    kicker: str,
    headline: tuple[str, str],
    sub: str,
    index: int,
    total: int,
) -> Image.Image:
    canvas = Image.new("RGBA", (W, H), BG + (255,))
    draw = ImageDraw.Draw(canvas)

    # Brand row: round mark + wordmark + index, with a ruled baseline.
    mark = Image.open(ROOT / "app/src/main/res/drawable-xxxhdpi/ic_brand_mark.png")
    mark = mark.convert("RGBA").resize((42, 42), Image.LANCZOS)
    canvas.alpha_composite(mark, (MARGIN, 60))
    draw_tracked(draw, (MARGIN + 56, 90), "NETFUSION", SANS_WORDMARK, INK, 4.4)
    draw_tracked(
        draw,
        (W - MARGIN, 90),
        f"{index:02d} / {total:02d}",
        MONO_INDEX,
        FAINT,
        2.0,
        anchor_right=True,
    )
    rule_y = 136
    draw.line((MARGIN, rule_y, W - MARGIN, rule_y), fill=HAIRLINE, width=1)
    x = MARGIN
    tick = 0
    while x <= W - MARGIN:
        length = 9 if tick % 5 == 0 else 5
        draw.line((x, rule_y, x, rule_y + length), fill=HAIRLINE, width=1)
        x += 36
        tick += 1

    # Kicker + headline + supporting line.
    draw_tracked(draw, (MARGIN, 206), kicker, MONO, TEAL, 4.2)

    headline_y = 296
    line_height = 84
    for i, line in enumerate(headline):
        draw_tracked(
            draw,
            (MARGIN, headline_y + i * line_height),
            line,
            SANS_SEMIBOLD,
            INK,
            -1.6,
        )

    sub_lines = wrap(sub, SANS_REGULAR, W - 2 * MARGIN - 24)
    sub_y = 452
    for i, line in enumerate(sub_lines):
        draw.text((MARGIN, sub_y + i * 43), line, font=SANS_REGULAR, fill=MUTED)

    link_divider(draw, 578)

    # Screen: crop the OS chrome, then fit inside a rounded device outline.
    shot = Image.open(source).convert("RGB").crop(
        (0, CROP_TOP, 691, CROP_BOTTOM)
    )
    phone_h = round(PHONE_W * shot.height / shot.width)
    shot = shot.resize((PHONE_W, phone_h), Image.LANCZOS)
    px = (W - PHONE_W) // 2
    py = PHONE_TOP

    shadow = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    ImageDraw.Draw(shadow).rounded_rectangle(
        (px, py + 22, px + PHONE_W, py + phone_h + 22),
        radius=36,
        fill=(22, 22, 26, 46),
    )
    shadow = shadow.filter(ImageFilter.GaussianBlur(30))
    canvas = Image.alpha_composite(canvas, shadow)

    screen = shot.convert("RGBA")
    screen.putalpha(rounded_mask((PHONE_W, phone_h), 30))
    canvas.alpha_composite(screen, (px, py))

    draw = ImageDraw.Draw(canvas)
    draw.rounded_rectangle(
        (px, py, px + PHONE_W - 1, py + phone_h - 1),
        radius=30,
        outline=(46, 46, 53),
        width=2,
    )
    return canvas.convert("RGB")


SLIDES = [
    dict(
        source="src5.jpg",
        file="01-downloads.png",
        kicker="01 / XFER",
        headline=("One file.", "Two radios."),
        sub="Pulls every range in parallel, over Wi-Fi and mobile data at once.",
    ),
    dict(
        source="src4.jpg",
        file="02-links.png",
        kicker="02 / LINKS",
        headline=("Both radios.", "One transfer."),
        sub="Links open only during a transfer. No server sits in the path.",
    ),
    dict(
        source="src1.jpg",
        file="03-add-a-link.png",
        kicker="03 / NEW TRANSFER",
        headline=("Paste a link.", "It splits itself."),
        sub="Direct links split into parallel range requests over both radios.",
    ),
    dict(
        source="src2.jpg",
        file="04-browser.png",
        kicker="04 / BROWSER",
        headline=("Browse. Catch", "the download."),
        sub="Open a file link and NetFusion offers to catch the transfer.",
    ),
    dict(
        source="src3.jpg",
        file="05-settings.png",
        kicker="05 / SETTINGS",
        headline=("No account.", "No relay."),
        sub="Limits and counters stay on the device. The URL goes to the host.",
    ),
]


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    images = []
    for i, slide in enumerate(SLIDES, 1):
        image = build_slide(
            SRC / slide["source"],
            slide["kicker"],
            slide["headline"],
            slide["sub"],
            i,
            len(SLIDES),
        )
        path = OUT / slide["file"]
        image.save(path, "PNG", optimize=True)
        images.append(image)
        print(f"{path} ({image.width}x{image.height})")

    # Contact sheet for a quick look at the set.
    gap = 24
    sheet = Image.new("RGB", (len(images) * 270 + (len(images) + 1) * gap, 480 + gap * 2), BG)
    for i, image in enumerate(images):
        thumb = image.resize((270, 480), Image.LANCZOS)
        sheet.paste(thumb, (gap + i * (270 + gap), gap))
    sheet.save(OUT.parent / "contact-sheet.png", "PNG", optimize=True)
    print(OUT.parent / "contact-sheet.png")


if __name__ == "__main__":
    main()
