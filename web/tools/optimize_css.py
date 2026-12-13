#!/usr/bin/env python3
"""
optimize_css.py - Lightweight PowerVR TBDR CSS optimizer for compiled_tailwind.css.

Strips comments/redundant whitespace and clamps heavy box-shadow blur radii (>=20px)
to reduce offscreen tile-buffer pressure on Imagination PowerVR GPUs.
"""
import os
import re
import sys

_COMMENT_RE = re.compile(r"/\*.*?\*/", re.DOTALL)
_WS_RE = re.compile(r"\s+")
_SHADOW_BLUR_RE = re.compile(
    r"(box-shadow\s*:\s*[^;{}]*?\b\d+(?:\.\d+)?px\s+\d+(?:\.\d+)?px\s+)(\d+(?:\.\d+)?)(px\b)"
)


def _clamp_blur(match):
    prefix, val_str, unit = match.group(1), match.group(2), match.group(3)
    try:
        val = float(val_str)
    except ValueError:
        return match.group(0)
    if val >= 20.0:
        return f"{prefix}12{unit}"
    return match.group(0)


def optimize_css(css_text: str) -> str:
    out = _COMMENT_RE.sub("", css_text)
    out = _SHADOW_BLUR_RE.sub(_clamp_blur, out)
    out = _WS_RE.sub(" ", out)
    out = out.replace(" {", "{").replace("{ ", "{").replace(" }", "}").replace("; ", ";").replace(": ", ":")
    return out.strip() + "\n"


def main():
    if len(sys.argv) != 3:
        sys.stderr.write("Usage: optimize_css.py <in.css> <out.css>\n")
        sys.exit(2)
    in_path, out_path = sys.argv[1], sys.argv[2]
    with open(in_path, "r", encoding="utf-8") as f:
        raw = f.read()
    opt = optimize_css(raw)
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "w", encoding="utf-8", newline="\n") as f:
        f.write(opt)
    print(f"css: {os.path.basename(in_path)} {len(raw)} -> {len(opt)} bytes")


if __name__ == "__main__":
    main()
