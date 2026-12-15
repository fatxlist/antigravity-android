#!/usr/bin/env python3
"""
optimize_css.py - Lightweight PowerVR TBDR CSS optimizer & conservative purger
for compiled_tailwind.css.

Strips comments/redundant whitespace, optionally purges unused class rules
against source files, and clamps heavy box-shadow blur radii (>=20px) to
reduce offscreen tile-buffer pressure on Imagination PowerVR GPUs.
"""
import argparse
import os
import re
import sys

_COMMENT_RE = re.compile(r"/\*.*?\*/", re.DOTALL)
_WS_RE = re.compile(r"\s+")
_STR_SPLIT_RE = re.compile(r'("(?:[^"\\]|\\.)*"|\'(?:[^\'\\]|\\.)*\')')
_SEMI_RE = re.compile(r";(?=})")
_COMMA_RE = re.compile(r",\s+")
_COMB_RE = re.compile(r"\s*([>~])\s*")
_LPAREN_RE = re.compile(r"\(\s+")
_RPAREN_RE = re.compile(r"\s+\)")
_SHADOW_BLUR_RE = re.compile(
    r"(box-shadow\s*:\s*[^;{}]*?\b\d+(?:\.\d+)?px\s+\d+(?:\.\d+)?px\s+)(\d+(?:\.\d+)?)(px\b)"
)
_ATTR_BRACKET_RE = re.compile(r"\[[^\]]*\]")
_CLASS_TOKEN_RE = re.compile(r"\.((?:\\[0-9a-fA-F]{1,6}\s?|\\.|[A-Za-z0-9_-])+)")
_HEX_ESCAPE_RE = re.compile(r"\\([0-9a-fA-F]{1,6})\s?")
_SIMPLE_ESCAPE_RE = re.compile(r"\\(.)")

_NESTED_AT_RULES = ("@media", "@supports", "@layer", "@container", "@document")
_KEEP_AT_RULES = (
    "@keyframes",
    "@-webkit-keyframes",
    "@font-face",
    "@property",
    "@font-feature-values",
    "@counter-style",
)
_ALWAYS_KEEP_PREFIXES = ("ag-", "agy-", "shadcn-")
_ALWAYS_KEEP_CLASSES = frozenset({"dark", "light", "hidden", "flex", "block", "inline-flex"})


def _clamp_blur(match):
    prefix, val_str, unit = match.group(1), match.group(2), match.group(3)
    try:
        val = float(val_str)
    except ValueError:
        return match.group(0)
    if val >= 20.0:
        return f"{prefix}12{unit}"
    return match.group(0)


def _minify_outside_strings(css_text: str) -> str:
    parts = _STR_SPLIT_RE.split(css_text)
    for i in range(0, len(parts), 2):
        seg = _WS_RE.sub(" ", parts[i])
        seg = seg.replace(" {", "{").replace("{ ", "{").replace(" }", "}").replace("; ", ";").replace(": ", ":")
        seg = _SEMI_RE.sub("", seg)
        seg = _COMMA_RE.sub(",", seg)
        seg = _COMB_RE.sub(r"\1", seg)
        seg = _LPAREN_RE.sub("(", seg)
        parts[i] = _RPAREN_RE.sub(")", seg)
    return "".join(parts)


def _decode_css_ident(token: str) -> str:
    def _hex_sub(m):
        try:
            return chr(int(m.group(1), 16))
        except ValueError:
            return m.group(0)

    decoded = _HEX_ESCAPE_RE.sub(_hex_sub, token)
    return _SIMPLE_ESCAPE_RE.sub(r"\1", decoded)


def _extract_class_tokens(selector: str):
    cleaned = _STR_SPLIT_RE.sub("", selector)
    cleaned = _ATTR_BRACKET_RE.sub("", cleaned)
    return [_decode_css_ident(m.group(1)) for m in _CLASS_TOKEN_RE.finditer(cleaned)]


def _should_keep_selector(selector: str, blob: str) -> bool:
    tokens = _extract_class_tokens(selector)
    if not tokens:
        return True
    for tok in tokens:
        if tok in _ALWAYS_KEEP_CLASSES or tok.startswith(_ALWAYS_KEEP_PREFIXES):
            return True
        if tok in blob:
            return True
    return False


def _split_top_level_blocks(css_text: str):
    items = []
    n = len(css_text)
    i = 0
    start = 0
    while i < n:
        ch = css_text[i]
        if ch == "\\":
            i += 2
            continue
        if ch in ('"', "'"):
            quote = ch
            i += 1
            while i < n:
                if css_text[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if css_text[i] == quote:
                    i += 1
                    break
                i += 1
            continue
        if ch == ";":
            items.append(("stmt", css_text[start : i + 1], ""))
            i += 1
            start = i
            continue
        if ch == "{":
            header = css_text[start:i]
            depth = 1
            i += 1
            body_start = i
            while i < n and depth > 0:
                c = css_text[i]
                if c == "\\":
                    i += 2
                    continue
                if c in ('"', "'"):
                    quote = c
                    i += 1
                    while i < n:
                        if css_text[i] == "\\" and i + 1 < n:
                            i += 2
                            continue
                        if css_text[i] == quote:
                            i += 1
                            break
                        i += 1
                    continue
                if c == "{":
                    depth += 1
                elif c == "}":
                    depth -= 1
                    if depth == 0:
                        body = css_text[body_start:i]
                        items.append(("block", header, body))
                        i += 1
                        start = i
                        break
                i += 1
            continue
        i += 1
    if start < n:
        tail = css_text[start:].strip()
        if tail:
            items.append(("stmt", tail, ""))
    return items


def purge_css(css_text: str, blob: str) -> str:
    stripped = _COMMENT_RE.sub("", css_text)
    out = []
    for kind, header, body in _split_top_level_blocks(stripped):
        if kind == "stmt":
            s = header.strip()
            if s:
                out.append(s)
            continue
        hdr_clean = header.strip()
        hdr_lower = hdr_clean.lower()
        if hdr_lower.startswith(_KEEP_AT_RULES):
            out.append(f"{hdr_clean}{{{body}}}")
        elif hdr_lower.startswith(_NESTED_AT_RULES):
            inner = purge_css(body, blob)
            if inner.strip():
                out.append(f"{hdr_clean}{{{inner}}}")
        elif hdr_lower.startswith("@"):
            out.append(f"{hdr_clean}{{{body}}}")
        else:
            if _should_keep_selector(hdr_clean, blob):
                out.append(f"{hdr_clean}{{{body}}}")
    return "".join(out)


def split_css(css_text: str, max_base_bytes: int = 100_000):
    base_parts = []
    deferred_parts = []
    base_size = 0
    in_deferred = False
    for kind, header, body in _split_top_level_blocks(css_text):
        chunk = header if kind == "stmt" else f"{header}{{{body}}}"
        chunk_len = len(chunk.encode("utf-8"))
        if not in_deferred and (not base_parts or base_size + chunk_len <= max_base_bytes):
            base_parts.append(chunk)
            base_size += chunk_len
        elif (
            not in_deferred
            and kind == "block"
            and header.strip().lower().startswith("@layer")
            and max_base_bytes - base_size > 4096
        ):
            inner_base, inner_def = split_css(body, max_base_bytes=max_base_bytes - base_size - len(header) - 2)
            if inner_base:
                wrapped = f"{header}{{{inner_base.strip()}}}"
                base_parts.append(wrapped)
                base_size += len(wrapped.encode("utf-8"))
            if inner_def:
                deferred_parts.append(f"{header}{{{inner_def.strip()}}}")
            in_deferred = True
        else:
            in_deferred = True
            deferred_parts.append(chunk)
    base_css = "".join(base_parts).strip()
    deferred_css = "".join(deferred_parts).strip()
    return (base_css + "\n" if base_css else ""), (deferred_css + "\n" if deferred_css else "")


def optimize_css(css_text: str, purge_blob: str = None) -> str:
    out = _COMMENT_RE.sub("", css_text)
    if purge_blob is not None:
        out = purge_css(out, purge_blob)
    out = _SHADOW_BLUR_RE.sub(_clamp_blur, out)
    out = _minify_outside_strings(out)
    return out.strip() + "\n"


def _load_purge_blob(paths) -> str:
    chunks = []
    for p in paths:
        if not p or not os.path.isfile(p):
            continue
        try:
            with open(p, "r", encoding="utf-8", errors="ignore") as f:
                chunks.append(f.read())
        except OSError:
            pass
    return "\n".join(chunks)


def main():
    parser = argparse.ArgumentParser(description="Optimize and optionally purge compiled Tailwind CSS.")
    parser.add_argument("in_css", help="Input CSS file")
    parser.add_argument("out_css", help="Output CSS file")
    parser.add_argument("--purge-files", nargs="*", default=None, help="Source files to scan for used class names")
    parser.add_argument("--split-dir", default=None, help="Optional directory to emit base.css and deferred.css chunks")
    parser.add_argument("--max-base-bytes", type=int, default=100_000, help="Target max size for base.css chunk")
    args = parser.parse_args()

    with open(args.in_css, "r", encoding="utf-8") as f:
        raw = f.read()

    base_opt = optimize_css(raw)
    opt = base_opt
    if args.purge_files:
        blob = _load_purge_blob(args.purge_files)
        if blob:
            purged_opt = optimize_css(raw, purge_blob=blob)
            removed_ratio = 1.0 - (len(purged_opt) / float(max(1, len(base_opt))))
            if removed_ratio > 0.70:
                sys.stderr.write(
                    f"css: purge removed {removed_ratio:.1%} (>70%) of {os.path.basename(args.in_css)}; "
                    "reverting to unpurged optimized CSS\n"
                )
            else:
                sys.stderr.write(
                    f"css purge: {len(base_opt)} -> {len(purged_opt)} bytes (-{removed_ratio:.1%})\n"
                )
                opt = purged_opt

    os.makedirs(os.path.dirname(os.path.abspath(args.out_css)), exist_ok=True)
    with open(args.out_css, "w", encoding="utf-8", newline="\n") as f:
        f.write(opt)
    if args.split_dir:
        os.makedirs(args.split_dir, exist_ok=True)
        base_css, deferred_css = split_css(opt, max_base_bytes=args.max_base_bytes)
        with open(os.path.join(args.split_dir, "base.css"), "w", encoding="utf-8", newline="\n") as bf:
            bf.write(base_css)
        with open(os.path.join(args.split_dir, "deferred.css"), "w", encoding="utf-8", newline="\n") as df:
            df.write(deferred_css)
        print(f"css split: base={len(base_css)} bytes, deferred={len(deferred_css)} bytes")
    print(f"css: {os.path.basename(args.in_css)} {len(raw)} -> {len(opt)} bytes")


if __name__ == "__main__":
    main()
