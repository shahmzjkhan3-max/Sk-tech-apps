#!/usr/bin/env python3
# Generate clean Android launcher icons (adaptive + legacy) for the SK apps.
import os, sys, math
from PIL import Image, ImageDraw, ImageFont, ImageFilter

TYPE = sys.argv[1]      # downloader | call | find | vpn
OUT  = sys.argv[2]      # res dir (…/src/main/res)

PAL = {
    "downloader": ("#FDBA74", "#EA580C", "#7C2D12"),   # orange
    "call":       ("#60A5FA", "#2563EB", "#1E3A8A"),   # blue
    "find":       ("#374151", "#111827", "#D4AF37"),   # dark + gold accent
    "vpn":        ("#6EE7B7", "#059669", "#064E3B"),   # green (secure shield)
}
top, bot, accent = PAL[TYPE]

def hex2(c): return tuple(int(c[i:i+2],16) for i in (1,3,5))

def font(sz):
    for p in ["/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
              "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf"]:
        if os.path.exists(p):
            return ImageFont.truetype(p, sz)
    return ImageFont.load_default()

def grad(size):
    a, b = hex2(top), hex2(bot)
    img = Image.new("RGB", (size, size))
    px = img.load()
    for y in range(size):
        for x in range(size):
            t = (x + y) / (2.0 * size)
            px[x, y] = tuple(int(a[i] + (b[i]-a[i])*t) for i in range(3))
    return img

def rounded_mask(size, rad):
    m = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(m)
    d.rounded_rectangle([0, 0, size-1, size-1], radius=rad, fill=255)
    return m

def circle_mask(size):
    m = Image.new("L", (size, size), 0)
    ImageDraw.Draw(m).ellipse([0, 0, size-1, size-1], fill=255)
    return m

def draw_motif(d, size, cx, cy, scale):
    """A small glyph under the SK, hinting at the app."""
    col = (255, 255, 255, 235)
    if TYPE == "downloader":
        w = int(size*0.22*scale); h = int(size*0.20*scale)
        ax = cx; ay = cy
        d.line([(ax, ay-h), (ax, ay+int(h*0.3))], fill=col, width=max(2,int(size*0.035)))
        d.polygon([(ax-w//2, ay-int(h*0.05)), (ax+w//2, ay-int(h*0.05)), (ax, ay+int(h*0.55))], fill=col)
        d.line([(ax-w, ay+int(h*0.9)), (ax+w, ay+int(h*0.9))], fill=col, width=max(2,int(size*0.035)))
    elif TYPE == "call":
        for i, r in enumerate((0.10, 0.17, 0.24)):
            rr = int(size*r*scale)
            bb = [cx-rr, cy-rr, cx+rr, cy+rr]
            d.arc(bb, start=300, end=360, fill=col, width=max(2,int(size*0.03)))
    elif TYPE == "find":
        r = int(size*0.20*scale)
        d.ellipse([cx-r, cy-r, cx+r, cy+r], outline=hex2(accent)+(255,), width=max(2,int(size*0.03)))
        d.polygon([(cx, cy-int(r*0.75)), (cx-int(r*0.28), cy), (cx, cy+int(r*0.75)), (cx+int(r*0.28), cy)], fill=hex2(accent)+(255,))
    elif TYPE == "vpn":
        w = int(size*0.19*scale); h = int(size*0.24*scale)
        pts = [(cx, cy-h), (cx+w, cy-int(h*0.55)), (cx+w, cy+int(h*0.18)),
               (cx, cy+h), (cx-w, cy+int(h*0.18)), (cx-w, cy-int(h*0.55))]
        d.polygon(pts, outline=col, width=max(2,int(size*0.03)))
        d.line([(cx-int(w*0.45), cy), (cx-int(w*0.05), cy+int(h*0.38)), (cx+int(w*0.55), cy-int(h*0.32))],
               fill=col, width=max(2,int(size*0.04)))

def compose_full(size):
    """Legacy launcher icon: rounded gradient tile + SK + motif."""
    base = grad(size).convert("RGBA")
    out = Image.new("RGBA", (size, size), (0,0,0,0))
    out.paste(base, (0,0), rounded_mask(size, int(size*0.22)))
    draw_sk(out, size, 1.0, ymotif=True)
    return out

def draw_sk(img, size, scale, ymotif):
    d = ImageDraw.Draw(img)
    f = font(int(size*0.5*scale))
    txt = "SK"
    bbox = d.textbbox((0,0), txt, font=f)
    tw, th = bbox[2]-bbox[0], bbox[3]-bbox[1]
    tx = (size-tw)//2 - bbox[0]
    ty = int(size*0.20*scale) if ymotif else (size-th)//2 - bbox[1]
    # soft shadow
    sh = Image.new("RGBA", (size, size), (0,0,0,0))
    ImageDraw.Draw(sh).text((tx+int(size*0.01), ty+int(size*0.01)), txt, font=f, fill=(0,0,0,90))
    img.alpha_composite(sh.filter(ImageFilter.GaussianBlur(int(size*0.01)+1)))
    d.text((tx, ty), txt, font=f, fill=(255,255,255,255))
    if ymotif:
        draw_motif(d, size, size//2, int(size*0.74*scale), scale)

def fg_only(size):
    """Adaptive foreground: transparent, SK+motif sized to the safe zone (~62%)."""
    img = Image.new("RGBA", (size, size), (0,0,0,0))
    draw_sk(img, size, 0.70, ymotif=True)
    return img

def bg_only(size):
    return grad(size).convert("RGBA")

DENS = {"mdpi":(48,108), "hdpi":(72,162), "xhdpi":(96,216), "xxhdpi":(144,324), "xxxhdpi":(192,432)}

for d,(leg,adp) in DENS.items():
    md = os.path.join(OUT, f"mipmap-{d}")
    os.makedirs(md, exist_ok=True)
    full = compose_full(leg)
    full.save(os.path.join(md, "ic_launcher.png"))
    rnd = Image.new("RGBA",(leg,leg),(0,0,0,0))
    base = grad(leg).convert("RGBA"); rnd.paste(base,(0,0),circle_mask(leg)); draw_sk(rnd,leg,1.0,True)
    rnd.save(os.path.join(md, "ic_launcher_round.png"))
    fg_only(adp).save(os.path.join(md, "ic_launcher_foreground.png"))
    bg_only(adp).save(os.path.join(md, "ic_launcher_background.png"))

# 512 store icon
compose_full(512).save(os.path.join(OUT, "ic_launcher_store.png"))
print("icons written to", OUT, "type", TYPE)
