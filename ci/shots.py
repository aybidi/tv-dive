"""Prints the emulator screenshots into the build log as small JPEGs (base64), so they can be read back from the log."""
import base64
import glob
import io
import os
import sys

from PIL import Image

folder = sys.argv[1] if len(sys.argv) > 1 else "smoke-out"
paths = glob.glob(os.path.join(folder, "*.png")) + glob.glob(os.path.join(folder, "*.jpg"))
for path in sorted(paths, key=os.path.basename):
    name = os.path.splitext(os.path.basename(path))[0]
    try:
        image = Image.open(path).convert("RGB")
    except Exception as error:  # an empty or broken screenshot
        print(f"SHOT-SKIP {name}: {error}")
        continue
    image.thumbnail((960, 540))
    buffer = io.BytesIO()
    image.save(buffer, "JPEG", quality=68)
    encoded = base64.b64encode(buffer.getvalue()).decode()
    print(f"SHOT-BEGIN {name}")
    for start in range(0, len(encoded), 2000):
        print("SHOT-DATA " + encoded[start:start + 2000])
    print(f"SHOT-END {name}")
