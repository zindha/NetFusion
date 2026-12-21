"""Generates every launcher icon and the splash icon from appicon.png.

Run from the repository root:

    python tools/generate_app_icon.py

The source art (appicon.png, 1254x1254, rounded square with transparent
corners) is the single source of truth.  Outputs:

* mipmap-*/ic_launcher.png             legacy square icon (48dp)
* mipmap-*/ic_launcher_round.png       legacy round icon (48dp)
* mipmap-*/ic_launcher_foreground.png  adaptive icon foreground layer (108dp)
* drawable-*/ic_splash_logo.png        Android 12 splash icon (288dp canvas,
                                       artwork inside the visible 192dp circle)
* drawable-*/ic_brand_mark.png         in-app wordmark icon in the top bar (32dp)
"""

from pathlib import Path

from PIL import Image, ImageChops, ImageDraw

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "appicon.png"
RES = ROOT / "app" / "src" / "main" / "res"

DENSITIES = {
    "mdpi": 1.0,
    "hdpi": 1.5,
    "xhdpi": 2.0,
    "xxhdpi": 3.0,
    "xxxhdpi": 4.0,
}

# Adaptive icons show the inner 72dp of their 108dp layer, and launchers may
# mask that to a circle.  The artwork's glyph reaches ~39.2dp from the centre,
# so 0.88 keeps it inside the 36dp visible radius with a little air.
ADAPTIVE_ART_SCALE = 0.88

# Splash icon: 288dp layer, the only visible part is the central 192dp circle.
# Draw the round artwork slightly larger than that so the mask trims it cleanly.
SPLASH_ART_DP = 196

# In-app wordmark icon; rendered at ~20dp next to "NETFUSION".
BRAND_MARK_DP = 32


def resize(im: Image.Image, size: int) -> Image.Image:
    return im.resize((size, size), Image.Resampling.LANCZOS)


def circular(im: Image.Image) -> Image.Image:
    """Applies an antialiased circular alpha mask that fills the square."""
    n = im.width
    ss = 4  # supersampling for a smooth edge
    mask = Image.new("L", (n * ss, n * ss), 0)
    ImageDraw.Draw(mask).ellipse((0, 0, n * ss - 1, n * ss - 1), fill=255)
    mask = mask.resize((n, n), Image.Resampling.LANCZOS)
    out = im.copy()
    out.putalpha(ImageChops.multiply(im.getchannel("A"), mask))
    return out


def save(im: Image.Image, folder: str, name: str) -> None:
    path = RES / folder
    path.mkdir(parents=True, exist_ok=True)
    im.save(path / name, "PNG", optimize=True)
    print(f"{path / name} ({im.width}x{im.height})")


def main() -> None:
    art = Image.open(SOURCE).convert("RGBA")

    for density, factor in DENSITIES.items():
        # Legacy launcher icons (pre-adaptive fallback, notification/share art).
        size = round(48 * factor)
        save(resize(art, size), f"mipmap-{density}", "ic_launcher.png")
        save(circular(resize(art, size)), f"mipmap-{density}", "ic_launcher_round.png")

        # Adaptive icon foreground: transparent 108dp layer holding the artwork.
        layer = round(108 * factor)
        inner = round(layer * ADAPTIVE_ART_SCALE)
        canvas = Image.new("RGBA", (layer, layer), (0, 0, 0, 0))
        offset = (layer - inner) // 2
        canvas.alpha_composite(resize(art, inner), (offset, offset))
        save(canvas, f"mipmap-{density}", "ic_launcher_foreground.png")

        # Splash icon: transparent 288dp canvas with the round artwork centred.
        splash = round(288 * factor)
        art_size = round(SPLASH_ART_DP * factor)
        canvas = Image.new("RGBA", (splash, splash), (0, 0, 0, 0))
        offset = (splash - art_size) // 2
        canvas.alpha_composite(circular(resize(art, art_size)), (offset, offset))
        save(canvas, f"drawable-{density}", "ic_splash_logo.png")

        # Brand mark: the same round artwork without any splash-screen padding.
        mark = round(BRAND_MARK_DP * factor)
        save(circular(resize(art, mark)), f"drawable-{density}", "ic_brand_mark.png")


if __name__ == "__main__":
    main()
