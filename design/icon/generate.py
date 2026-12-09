# Writes Ovenlight's app icon as an Icon Composer document: an oven door with the light on,
# and three apps standing on a shelf inside. The apps and shelf are Liquid Glass. The window's
# light and its hot spot are plain SVG gradients, and the glow onto the door is a plain PNG
# layer with its blur baked in, because actool drops any SVG shape carrying a filter from the
# flattened renders (TestFlight, App Store, pre-iOS 26), though ictool shows it. Layers carry
# no painted highlights or shadows; the system supplies them, and Xcode renders every
# appearance and the pre-iOS 26 images from this document. It also writes the website's
# icon.svg and icon-180.png, and Android's adaptive icon (a gradient background, the flat
# light, shelf and apps in front, and a monochrome layer for themed icons) with the Play
# Store's 512 px icon, which the Claude Code plugin uses too, and the README's lockups.
#   uv run --with pillow --with numpy python3 generate.py   # rewrites ../../Ovenlight/Resources/AppIcon.icon, the site's and Android's icons
# Preview any rendition with ictool (Icon Composer.app/Contents/Executables):
#   ictool AppIcon.icon --export-image --output-file icon.png --platform iOS \
#     --rendition Default --width 1024 --height 1024 --scale 1   (Dark, TintedDark, ClearLight...)
import io
import json
import os
import re
import shutil
import subprocess
import tempfile

import numpy as np
from PIL import Image, ImageCms, ImageDraw, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "../../Ovenlight/Resources/AppIcon.icon")
SITE = os.path.join(HERE, "../../site")
ANDROID = os.path.join(HERE, "../../android/app/src/main/res")
N = 1024
# The door: a warm brown, light enough to hold its edge on a dark home screen.
FILL = ("#5a2c17", "#1a0b05")
DARK_FILL = ("#2e170c", "#0f0603")

# The oven window, landscape like an oven door's, and the parts inside it.
# Coordinates are on the 1024 canvas.
WINDOW, WINDOW_RADIUS = (133, 180.5, 891, 843.5), 177.6
# A solid cream shelf, inset from the window's sides.
RACK_Y, RACK_H, RACK_INSET, RACK_COLORS = 715.5, 28, 36, ("#fff1d6", "#fff1d6")
# Three dark apps standing on the shelf, close enough to read as one load, never as an ellipsis.
APP, APP_GAP, APP_RADIUS, APP_LIFT = 163, 26, 0.23, 11
APP_COLORS = [("#2a1309", "#2a1309")] * 3

# The window is lit evenly, top to bottom from near-white to a deep orange, with a hot spot
# just under its top edge, stretched wider than it falls. Both are clipped to the window.
HEIGHT = WINDOW[3] - WINDOW[1]
LIGHT = [(0, "#fffaf0"), (0.3, "#ffd99a"), (0.75, "#f7923e"), (1, "#d9621f")]
HOT_X, HOT_Y, HOT_RX, HOT_RY = 512, WINDOW[1] + 10, 380, 250
HOT = [(0, "#ffffff", 1), (0.4, "#fff3dc", 0.85), (1, "#ffe0a8", 0)]   # offset, color, opacity
SPILL = ("#ffa040", 0.70, 70)   # the glow through the glass onto the door: color, opacity, blur

def svg(defs, body):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="{N}" height="{N}" viewBox="0 0 {N} {N}">'
            f'<defs>{defs}</defs>{body}</svg>\n')

def linear(id, top, bottom):
    return (f'<linearGradient id="{id}" x1="0" y1="0" x2="0" y2="1">'
            f'<stop offset="0" stop-color="{top}"/><stop offset="1" stop-color="{bottom}"/></linearGradient>')

def rgb(h):
    return [int(h[i:i + 2], 16) for i in (1, 3, 5)]

def rounded(box, radius, scale=4):
    """A rounded box's mask, antialiased: drawn at 4x, covering what the SVG rect covers, then averaged down."""
    mask = Image.new("L", (N * scale, N * scale))
    x1, y1, x2, y2 = (round(v * scale) for v in box)
    ImageDraw.Draw(mask).rounded_rectangle((x1, y1, x2 - 1, y2 - 1), radius=radius * scale, fill=255)
    return mask.reduce(scale)

# Each part is its gradient and its shapes, drawn alone as a layer and together on the site.
x0 = 512 - (3 * APP + 2 * APP_GAP) / 2
apps = ("".join(linear(f"a{i}", *colors) for i, colors in enumerate(APP_COLORS)), "".join(
    f'<rect x="{x0 + i * (APP + APP_GAP)}" y="{RACK_Y - APP_LIFT - APP}" width="{APP}" height="{APP}" rx="{APP * APP_RADIUS:g}" fill="url(#a{i})"/>'
    for i in range(3)))

rack = (linear("r", *RACK_COLORS),
        f'<rect x="{WINDOW[0] + RACK_INSET}" y="{RACK_Y}" width="{WINDOW[2] - WINDOW[0] - 2 * RACK_INSET}" height="{RACK_H}" rx="{RACK_H / 2}" fill="url(#r)"/>')

window = f'x="{WINDOW[0]}" y="{WINDOW[1]}" width="{WINDOW[2] - WINDOW[0]}" height="{HEIGHT}" rx="{WINDOW_RADIUS}"'
pane = (f'<linearGradient id="w" gradientUnits="userSpaceOnUse" x1="0" y1="{WINDOW[1]}" x2="0" y2="{WINDOW[3]}">'
        + "".join(f'<stop offset="{at}" stop-color="{color}"/>' for at, color in LIGHT) + "</linearGradient>",
        f'<rect {window} fill="url(#w)"/>')

hot = (f'<radialGradient id="h" gradientUnits="userSpaceOnUse" cx="{HOT_X}" cy="{HOT_Y:g}" r="{HOT_RY}" '
       f'gradientTransform="translate({HOT_X} {HOT_Y:g}) scale({HOT_RX / HOT_RY:g} 1) translate({-HOT_X} {-HOT_Y:g})">'
       + "".join(f'<stop offset="{at}" stop-color="{color}" stop-opacity="{opacity}"/>' for at, color, opacity in HOT)
       + "</radialGradient>", f'<rect {window} fill="url(#h)"/>')

def ramp(t, stops):
    """A gradient's color at t, premultiplied by its opacity as browsers and Core Graphics blend stops,
    and that opacity."""
    at = [stop[0] for stop in stops]
    opacity = np.array([stop[2] if len(stop) > 2 else 1 for stop in stops], np.float32)
    colors = np.array([rgb(stop[1]) for stop in stops], np.float32) * opacity[:, None]
    return (np.stack([np.interp(t, at, colors[:, c]) for c in range(3)], -1), np.interp(t, at, opacity)[..., None])

def light():
    """Android's flat light: the window's light with the hot spot laid over it, as pane and hot
    draw them, with a crisp antialiased edge."""
    yy, xx = np.mgrid[0:N, 0:N].astype(np.float32)
    color, _ = ramp(np.clip((yy - WINDOW[1]) / HEIGHT, 0, 1), LIGHT)
    hot, opacity = ramp(np.clip(np.sqrt(((xx - HOT_X) / HOT_RX) ** 2 + ((yy - HOT_Y) / HOT_RY) ** 2), 0, 1), HOT)
    color = hot + color * (1 - opacity)
    edge = np.asarray(rounded(WINDOW, WINDOW_RADIUS), np.float32) / 255
    return Image.fromarray(np.dstack([color, edge * 255]).round().astype(np.uint8), "RGBA")

def spill():
    color, opacity, blur = SPILL
    image = Image.new("RGBA", (N, N), (*rgb(color), 0))
    image.putalpha(rounded(WINDOW, WINDOW_RADIUS).filter(ImageFilter.GaussianBlur(blur)).point(lambda v: int(v * opacity)))
    return image

# Pilot Light's status bar icon: a one-colour door ring, a gap, the lit window and the three apps cut
# out of the light, on a 24 grid so every edge lands on a whole pixel.
MARK_24 = {"grid": 24, "door": (0, 0, 24, 24), "radius": 6, "ring": (2, 2, 22, 22), "ring_radius": 4,
           "window": (4, 4, 20, 20), "window_radius": 2, "app": 4, "app_gap": 1, "app_foot": 18, "app_radius": 0.5}

def box_path(box, radius, at=lambda v: v):
    x1, y1, x2, y2 = (at(v) for v in box)
    r = at(radius) - at(0)
    return (f"M{x1 + r:.2f},{y1:.2f}H{x2 - r:.2f}A{r:.2f},{r:.2f} 0,0 1 {x2:.2f},{y1 + r:.2f}"
            f"V{y2 - r:.2f}A{r:.2f},{r:.2f} 0,0 1 {x2 - r:.2f},{y2:.2f}H{x1 + r:.2f}"
            f"A{r:.2f},{r:.2f} 0,0 1 {x1:.2f},{y2 - r:.2f}V{y1 + r:.2f}A{r:.2f},{r:.2f} 0,0 1 {x1 + r:.2f},{y1:.2f}Z")

def mark_paths(m, at=lambda v: v):
    """The door ring, then the lit window with the apps cut out, each drawn even-odd."""
    ring = box_path(m["door"], m["radius"], at) + box_path(m["ring"], m["ring_radius"], at)
    light = box_path(m["window"], m["window_radius"], at)
    size, gap, foot = m["app"], m["app_gap"], m["app_foot"]
    left = m["grid"] / 2 - (3 * size + 2 * gap) / 2
    light += "".join(box_path((left + i * (size + gap), foot - size, left + i * (size + gap) + size, foot),
                              m["app_radius"], at) for i in range(3))
    return ring, light

def site_icon():
    """The website's icon as SVG defs and body, on the 1024 canvas."""
    color, opacity, blur = SPILL
    soften = f'<filter id="s" x="-30%" y="-30%" width="160%" height="160%"><feGaussianBlur stdDeviation="{blur}"/></filter>'
    return (linear("bg", *FILL) + pane[0] + hot[0] + soften + rack[0] + apps[0],
            f'<rect width="{N}" height="{N}" rx="230" fill="url(#bg)"/>'
            f'<rect {window} fill="{color}" opacity="{opacity}" filter="url(#s)"/>'
            + pane[1] + hot[1] + rack[1] + apps[1])

def site_svg():
    return svg(*site_icon())

def lockup(ink):
    """The README's lockup: the website's icon beside the name's display outlines, spaced as the
    site's header spaces them (style.css .brand): the icon is 28/19 em, 0.45 em from the O, with
    its center 0.083 em above the outlines' center. Units are the outlines' (1000 to the em)."""
    with open(os.path.join(HERE, "wordmark-display.svg")) as f:
        outlines = f.read()
    left, top, width, height = (float(v) for v in re.search(r'viewBox="([^"]+)"', outlines)[1].split())
    name = re.search(r' d="([^"]+)"', outlines)[1]
    size, gap = 28 / 19 * 1000, 0.45 * 1000
    y = top + height / 2 - 83 - size / 2
    y0, y1 = min(y, top), max(y + size, top + height)
    w, h = size + gap + width, y1 - y0
    defs, body = site_icon()
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 {y0:.1f} {w:.1f} {h:.1f}" '
            f'width="{w / 10:.1f}" height="{h / 10:.1f}"><title>Ovenlight</title>'
            f'<svg y="{y:.1f}" width="{size:.1f}" height="{size:.1f}" viewBox="0 0 {N} {N}"><defs>{defs}</defs>{body}</svg>'
            f'<path fill="{ink}" transform="translate({size + gap - left:.1f} 0)" d="{name}"/></svg>\n')

def touch_icon(size=180):
    """ictool's render on the door's color, so iOS can round the corners itself."""
    developer = subprocess.run(["xcode-select", "-p"], check=True, capture_output=True, text=True).stdout.strip()
    ictool = os.path.join(developer, "../Applications/Icon Composer.app/Contents/Executables/ictool")
    with tempfile.TemporaryDirectory() as tmp:
        png = os.path.join(tmp, "icon.png")
        subprocess.run([ictool, OUT, "--export-image", "--output-file", png, "--platform", "iOS", "--rendition", "Default",
                        "--width", str(size), "--height", str(size), "--scale", "1"], check=True, stdout=subprocess.DEVNULL)
        render = Image.open(png)
        # ictool writes Display P3; the site's PNG carries no profile, so browsers read it as sRGB.
        p3 = ImageCms.ImageCmsProfile(io.BytesIO(render.info["icc_profile"]))
        render = ImageCms.profileToProfile(render.convert("RGBA"), p3, ImageCms.createProfile("sRGB"), outputMode="RGBA")
        top, bottom = np.array(rgb(FILL[0])), np.array(rgb(FILL[1]))
        door = (top + (bottom - top) * np.linspace(0, 1, size)[:, None, None]).repeat(size, 1)
        image = Image.fromarray(door.astype(np.uint8)).convert("RGBA")
        image.alpha_composite(render)
        return image.convert("RGB")

def gradient(top, bottom):
    return {"linear-gradient": [top, bottom],
            "orientation": {"start": {"x": 0.5, "y": 0}, "stop": {"x": 0.5, "y": 1}}}

def srgb(h, alpha=1):
    r, g, b = (int(h[i:i + 2], 16) / 255 for i in (1, 3, 5))
    return f"srgb:{r:.5f},{g:.5f},{b:.5f},{alpha:.5f}"

def tinted(image, color, alpha=1):
    """A layer painted solid in the tinted and clear looks, which icon.json calls one
    appearance, "tinted"."""
    return image, {"fill-specializations": [{"appearance": "tinted", "value": {"solid": srgb(color, alpha)}}]}

def group(name, *images, glass=True, shadow=None):
    """Each image is a file name, or a file name and its paint from tinted()."""
    images = [(image, {}) if isinstance(image, str) else image for image in images]
    return {"name": name,
            "layers": [{"name": image.split(".")[0].title(), "glass": glass, "image-name": image, **paint} for image, paint in images],
            "shadow": shadow or {"kind": "neutral", "opacity": 0.5},
            "translucency": {"enabled": False, "value": 0.5}}

# Groups, like the layers in each, are listed front to back.
icon = {
    "fill-specializations": [
        {"value": gradient(srgb(FILL[0]), srgb(FILL[1]))},
        {"appearance": "dark", "value": gradient(srgb(DARK_FILL[0]), srgb(DARK_FILL[1]))},
    ],
    "groups": [
        # Tinted and clear frost the dark apps and the shelf to a smeared grey. Painted solid
        # there, they stay crisp: the apps black and the shelf white, so the looks keep the
        # default's dark apps and light shelf on the lit window. The window keeps its own light
        # in those looks, and the glow, which would draw a grey ring there, is left out.
        group("Apps", tinted("apps.svg", "#000000")),
        group("Rack", tinted("rack.svg", "#ffffff")),
        group("Light", "hot.svg", "window.svg", tinted("spill.png", "#ffffff", 0), glass=False, shadow={"kind": "none", "opacity": 0}),
    ],
    "supported-platforms": {"squares": "shared"},
}

shutil.rmtree(os.path.join(OUT, "Assets"), ignore_errors=True)
os.makedirs(os.path.join(OUT, "Assets"))
for name, part in {"apps.svg": apps, "rack.svg": rack, "window.svg": pane, "hot.svg": hot}.items():
    with open(os.path.join(OUT, "Assets", name), "w") as f:
        f.write(svg(*part))
spill().save(os.path.join(OUT, "Assets", "spill.png"), optimize=True)
with open(os.path.join(OUT, "icon.json"), "w") as f:
    json.dump(icon, f, indent=2)
    f.write("\n")
with open(os.path.join(SITE, "icon.svg"), "w") as f:
    f.write(site_svg())
touch_icon().save(os.path.join(SITE, "icon-180.png"), optimize=True)
for look, ink in (("light", "#2A160A"), ("dark", "#F0E2CF")):
    with open(os.path.join(HERE, f"lockup-{look}.svg"), "w") as f:
        f.write(lockup(ink))

# Android: the same door, flat. The whole canvas sits at 92 percent of the 72 dp viewport,
# centered on the 108 dp layer, which keeps the window inside the 66 dp safe zone no
# launcher's mask clips.
LAYER, ART = 108, 0.92 * 72
DENSITIES = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}

def tile(box, radius, top, bottom):
    """A rounded box filled with a vertical gradient over its own height, on the canvas."""
    height = box[3] - box[1]
    ramp = np.array(rgb(top)) + (np.array(rgb(bottom)) - np.array(rgb(top))) * np.clip((np.arange(N) - box[1]) / height, 0, 1)[:, None]
    image = Image.fromarray(np.repeat(ramp[:, None, :], N, 1).astype(np.uint8)).convert("RGBA")
    image.putalpha(rounded(box, radius))
    return image

def app_boxes():
    return [(x0 + i * (APP + APP_GAP), RACK_Y - APP_LIFT - APP, x0 + i * (APP + APP_GAP) + APP, RACK_Y - APP_LIFT) for i in range(3)]

def rack_box():
    return (WINDOW[0] + RACK_INSET, RACK_Y, WINDOW[2] - RACK_INSET, RACK_Y + RACK_H)

def flat_front():
    """The glow, the light, the shelf and the apps, as one image on a clear canvas."""
    front = Image.new("RGBA", (N, N))
    for part in (spill(), light(), tile(rack_box(), RACK_H / 2, *RACK_COLORS),
                 *(tile(box, APP * APP_RADIUS, *colors) for box, colors in zip(app_boxes(), APP_COLORS))):
        front.alpha_composite(part)
    return front

def door(size):
    top, bottom = np.array(rgb(FILL[0])), np.array(rgb(FILL[1]))
    return Image.fromarray((top + (bottom - top) * np.linspace(0, 1, size)[:, None, None]).repeat(size, 1).astype(np.uint8)).convert("RGBA")

def dp(v):
    """A canvas coordinate on the 108 dp layer."""
    return (LAYER - ART) / 2 + v * ART / N

def rounded_path(box, radius):
    x1, y1, x2, y2 = (dp(v) for v in box)
    rr = radius * ART / N
    return (f"M{x1 + rr:.2f},{y1:.2f}H{x2 - rr:.2f}A{rr:.2f},{rr:.2f} 0,0 1 {x2:.2f},{y1 + rr:.2f}"
            f"V{y2 - rr:.2f}A{rr:.2f},{rr:.2f} 0,0 1 {x2 - rr:.2f},{y2:.2f}H{x1 + rr:.2f}"
            f"A{rr:.2f},{rr:.2f} 0,0 1 {x1:.2f},{y2 - rr:.2f}V{y1 + rr:.2f}A{rr:.2f},{rr:.2f} 0,0 1 {x1 + rr:.2f},{y1:.2f}Z")

def vector(paths):
    return ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<!-- Written by design/icon/generate.py. -->\n'
            '<vector xmlns:android="http://schemas.android.com/apk/res/android" xmlns:aapt="http://schemas.android.com/aapt"\n'
            f'    android:width="{LAYER}dp" android:height="{LAYER}dp" android:viewportWidth="{LAYER}" android:viewportHeight="{LAYER}">\n'
            f'{paths}</vector>\n')

def android_icons():
    for name in ("drawable", "mipmap-anydpi"):
        os.makedirs(os.path.join(ANDROID, name), exist_ok=True)
    # The door's gradient, over the whole layer.
    with open(os.path.join(ANDROID, "drawable", "ic_launcher_background.xml"), "w") as f:
        f.write(vector(
            f'    <path android:pathData="M0,0h{LAYER}v{LAYER}h-{LAYER}z">\n'
            '        <aapt:attr name="android:fillColor">\n'
            f'            <gradient android:type="linear" android:startX="0" android:startY="0" android:endX="0" android:endY="{LAYER}"\n'
            f'                android:startColor="{FILL[0]}" android:endColor="{FILL[1]}" />\n'
            '        </aapt:attr>\n'
            '    </path>\n'))
    # Themed icons: the colour icon's own window, shelf and apps, at the foreground's size and
    # place. The launcher's tint fills the door, so there is no ring, and the shelf and apps are
    # cut out of the light, as the tinted iPhone look draws them.
    themed = rounded_path(WINDOW, WINDOW_RADIUS) + rounded_path(rack_box(), RACK_H / 2) + "".join(
        rounded_path(box, APP * APP_RADIUS) for box in app_boxes())
    with open(os.path.join(ANDROID, "drawable", "ic_launcher_monochrome.xml"), "w") as f:
        f.write(vector(f'    <path android:fillType="evenOdd" android:fillColor="#FFFFFFFF"\n'
                       f'        android:pathData="{themed}" />\n'))
    # Pilot Light's status bar icon: the 24 px drawing, filling a 24 dp vector.
    with open(os.path.join(ANDROID, "drawable", "ic_notification.xml"), "w") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                '<!-- Written by design/icon/generate.py. -->\n'
                '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
                '    android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">\n'
                + "".join(f'    <path android:fillType="evenOdd" android:fillColor="#FFFFFFFF"\n'
                          f'        android:pathData="{d}" />\n' for d in mark_paths(MARK_24))
                + '</vector>\n')
    front = flat_front()
    for density, size in DENSITIES.items():
        folder = os.path.join(ANDROID, f"mipmap-{density}")
        os.makedirs(folder, exist_ok=True)
        art = round(size * ART / LAYER)
        layer = Image.new("RGBA", (size, size))
        layer.alpha_composite(front.resize((art, art), Image.LANCZOS), ((size - art) // 2, (size - art) // 2))
        layer.save(os.path.join(folder, "ic_launcher_foreground.png"), optimize=True)
    with open(os.path.join(ANDROID, "mipmap-anydpi", "ic_launcher.xml"), "w") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                '<!-- Written by design/icon/generate.py. -->\n'
                '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <background android:drawable="@drawable/ic_launcher_background" />\n'
                '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n'
                '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
                '</adaptive-icon>\n')
    # Google Play's icon: full bleed and square, since Play rounds and shadows it itself.
    play = door(N)
    play.alpha_composite(front)
    play = play.resize((512, 512), Image.LANCZOS).convert("RGBA")
    play.save(os.path.join(HERE, "play-icon-512.png"), optimize=True)
    # The Claude Code plugin's listing icon is the same square, in the full plugin and in
    # the copy for Claude's plugin directory.
    for folder in ("ovenlight", "ovenlight-directory"):
        play.save(os.path.join(HERE, "../../plugins", folder, ".claude-plugin/icon.png"), optimize=True)

android_icons()
