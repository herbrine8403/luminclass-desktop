"""生成 LuminClass 图标：渐变 squircle + 白色 L 标记。"""
from PIL import Image, ImageDraw, ImageFont

S = 1024
SS = 4  # 超采样倍数，边缘更干净
N = S * SS


def lerp(a, b, t):
    return tuple(round(a[i] + (b[i] - a[i]) * t) for i in range(3))


TOP = (67, 56, 202)      # indigo-700
BOTTOM = (124, 58, 237)  # violet-600


def gradient(size):
    img = Image.new("RGB", (1, size))
    d = ImageDraw.Draw(img)
    for y in range(size):
        d.point((0, y), lerp(TOP, BOTTOM, y / max(size - 1, 1)))
    return img.resize((size, size), Image.BILINEAR)


canvas = gradient(N).convert("RGBA")

# --- squircle 蒙版（圆角 22%，接近 iOS 超椭圆观感）
mask = Image.new("L", (N, N), 0)
md = ImageDraw.Draw(mask)
r = int(N * 0.225)
md.rounded_rectangle([0, 0, N - 1, N - 1], radius=r, fill=255)
canvas.putalpha(mask)

# --- 顶部柔光，避免纯平
glow = Image.new("L", (N, N), 0)
gd = ImageDraw.Draw(glow)
gd.ellipse([int(-N * 0.35), int(-N * 0.55), int(N * 1.35), int(N * 0.45)], fill=70)
glow = glow.filter(__import__("PIL.ImageFilter", fromlist=["x"]).GaussianBlur(N // 12))
white = Image.new("RGBA", (N, N), (255, 255, 255, 0))
white.putalpha(glow)
canvas = Image.alpha_composite(canvas, white)

# --- 白色 L 标记
d = ImageDraw.Draw(canvas)
font = ImageFont.truetype(
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", int(N * 0.545)
)
text = "L"
bbox = d.textbbox((0, 0), text, font=font)
tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
tx = (N - tw) / 2 - bbox[0]
ty = (N - th) / 2 - bbox[1] - int(N * 0.055)
d.text((tx, ty), text, font=font, fill=(255, 255, 255, 255))

# --- 底部一条弧线：像黑板上的一句话，小尺寸下退化为一点亮色，不影响识别
d.arc(
    [int(N * 0.315), int(N * 0.635), int(N * 0.685), int(N * 0.885)],
    start=20, end=160, fill=(255, 255, 255, 190), width=int(N * 0.042),
)

master = canvas.resize((S, S), Image.LANCZOS)

import os
os.makedirs("launcher", exist_ok=True)
os.makedirs("app/src/main/resources", exist_ok=True)

master.save("launcher/luminclass.ico",
            sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
master.save("app/src/main/resources/icon.png")
master.resize((256, 256), Image.LANCZOS).save("/tmp/icon-preview-256.png")
master.resize((32, 32), Image.LANCZOS).resize((128, 128), Image.NEAREST).save("/tmp/icon-32x4.png")

for f in ("launcher/luminclass.ico", "app/src/main/resources/icon.png"):
    print(f, os.path.getsize(f), "字节")
