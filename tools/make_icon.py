#!/usr/bin/env python3
"""LocalLens 图标重绘（参考用户图风格，PIL 矢量感绘制，非抠图）：
深蓝渐变圆角方块白色 E 在前、浅蓝圆角方块蓝色「文」在后错位叠放。
产出 mipmap 各密度 ic_launcher.png + adaptive 前景图。"""
import os
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.join(os.path.dirname(__file__), "..")
CJK_BOLD = "/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc"
SANS_BOLD = "/usr/share/fonts/truetype/noto/NotoSans-Bold.ttf"
if not os.path.exists(SANS_BOLD):
    SANS_BOLD = CJK_BOLD


def gradient(size, top, bottom):
    img = Image.new("RGB", (1, size))
    for y in range(size):
        t = y / max(1, size - 1)
        img.putpixel((0, y), tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3)))
    return img.resize((size, size))


def draw_icon(canvas, content_scale=1.0):
    """在 canvas(1024 超采样) 上绘制，content_scale<1 时留 adaptive 安全边距。"""
    S = canvas
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    m = S * (1 - content_scale) / 2  # 边距
    u = S * content_scale / 1024.0  # 单位

    def R(x, y, w, h, r, fill):
        d.rounded_rectangle([m + x * u, m + y * u, m + (x + w) * u, m + (y + h) * u],
                            radius=r * u, fill=fill)

    # 后层：浅蓝圆角方块（右下错位）
    R(430, 250, 540, 540, 110, (186, 220, 252, 255))
    # 后层「文」（蓝色粗体，左部将被前层遮住）
    font_wen = ImageFont.truetype(CJK_BOLD, int(330 * u))
    d.text((m + 545 * u, m + 365 * u), "文", font=font_wen, fill=(37, 99, 235, 255))
    # 前层：深蓝渐变圆角方块（左上）
    front = gradient(int(620 * u), (37, 99, 235), (59, 130, 246)).convert("RGBA")
    mask = Image.new("L", front.size, 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, front.size[0], front.size[1]],
                                           radius=int(130 * u), fill=255)
    img.paste(front, (int(m + 60 * u), int(m + 130 * u)), mask)
    d = ImageDraw.Draw(img)
    # 前层白色 E（深蓝描边）
    font_e = ImageFont.truetype(SANS_BOLD, int(470 * u))
    d.text((m + 190 * u, m + 210 * u), "E", font=font_e, fill=(255, 255, 255, 255),
           stroke_width=max(2, int(14 * u)), stroke_fill=(30, 64, 175, 255))
    return img


def save(img, path, size):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    img.resize((size, size), Image.LANCZOS).save(path)
    print(path, size)


def main():
    master = draw_icon(1024, 0.96)
    for density, size in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96),
                          ("xxhdpi", 144), ("xxxhdpi", 192)]:
        save(master, os.path.join(ROOT, f"app/res/mipmap-{density}/ic_launcher.png"), size)
    # adaptive 前景：内容缩到安全区内（108dp 中心约 66% 可见）
    fg = draw_icon(1024, 0.68)
    for density, size in [("mdpi", 108), ("hdpi", 162), ("xhdpi", 216),
                          ("xxhdpi", 324), ("xxxhdpi", 432)]:
        save(fg, os.path.join(ROOT, f"app/res/mipmap-{density}/ic_launcher_foreground.png"), size)
    save(master, os.path.join(ROOT, "docs/screenshots/icon-1.0.1.png"), 512)


if __name__ == "__main__":
    main()
