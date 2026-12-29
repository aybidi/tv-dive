"""Draws the made-up "Who's watching?" screens used by LiveNetworkTest.claudeCanPickAProfileFromAPicture.

They are checked in under app/src/test/resources/screens, so this only needs running when the test changes.
usage: python3 ci/make_test_screens.py
"""
import os

from PIL import Image, ImageDraw, ImageFont

OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "screens")
NAMES = ["Ammi", "Abbu", "Abdullah", "Bhai"]
COLORS = [(200, 80, 110), (70, 130, 200), (90, 170, 110), (210, 150, 60)]
BOLD = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
PLAIN = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"


def font(path, size):
    return ImageFont.truetype(path, size)


def picker(highlight):
    image = Image.new("RGB", (1280, 720), (15, 15, 15))
    draw = ImageDraw.Draw(image)
    title = "Who's watching?"
    width = draw.textlength(title, font=font(BOLD, 52))
    draw.text(((1280 - width) / 2, 110), title, font=font(BOLD, 52), fill=(255, 255, 255))
    for i, name in enumerate(NAMES):
        cx = 220 + i * 280
        cy = 370
        radius = 105 if i == highlight else 85
        if i == highlight:
            draw.ellipse((cx - radius - 12, cy - radius - 12, cx + radius + 12, cy + radius + 12), outline=(255, 255, 255), width=7)
        draw.ellipse((cx - radius, cy - radius, cx + radius, cy + radius), fill=COLORS[i])
        letter = name[0]
        lw = draw.textlength(letter, font=font(BOLD, 80))
        draw.text((cx - lw / 2, cy - 50), letter, font=font(BOLD, 80), fill=(255, 255, 255))
        label_font = font(BOLD if i == highlight else PLAIN, 34)
        nw = draw.textlength(name, font=label_font)
        draw.text((cx - nw / 2, cy + 140), name, font=label_font, fill=(255, 255, 255) if i == highlight else (170, 170, 170))
    draw.text((500, 640), "Add account      Watch as guest", font=font(PLAIN, 22), fill=(120, 120, 120))
    return image


def home():
    image = Image.new("RGB", (1280, 720), (15, 15, 15))
    draw = ImageDraw.Draw(image)
    draw.text((60, 40), "YouTube", font=font(BOLD, 44), fill=(255, 255, 255))
    draw.text((60, 120), "Home", font=font(BOLD, 30), fill=(255, 255, 255))
    draw.text((60, 170), "Recommended", font=font(PLAIN, 26), fill=(200, 200, 200))
    for row in range(2):
        for col in range(4):
            x = 60 + col * 300
            y = 220 + row * 230
            draw.rectangle((x, y, x + 270, y + 150), fill=(40 + col * 20, 50 + row * 30, 70))
            draw.text((x, y + 160), f"Video {row * 4 + col + 1}", font=font(PLAIN, 22), fill=(200, 200, 200))
    draw.rectangle((54, 214, 336, 376), outline=(255, 255, 255), width=5)
    return image


os.makedirs(OUT, exist_ok=True)
for index in range(len(NAMES)):
    picker(index).save(os.path.join(OUT, f"picker_{index}.jpg"), "JPEG", quality=70)
home().save(os.path.join(OUT, "home.jpg"), "JPEG", quality=70)
print("wrote", sorted(os.listdir(OUT)))
