#!/usr/bin/env python3
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))

from optimize_css import optimize_css, purge_css  # noqa: E402


def main():
    raw_css = """
    /* comment */
    :root { --x: 1; }
    .used-class { color: red; box-shadow: 0px 4px 24px rgba(0, 0, 0, 0.5); }
    .unused-class { display: none; }
    .hover\\:bg-red-500:hover { background: red; }
    .before\\:content-\\[\\'x\\'\\] { content: "x"; }
    .ag-custom-badge { opacity: 1; }
    @media (min-width: 768px) {
      .used-class { padding: 4px; }
      .unused-media-only { margin: 8px; }
    }
    @media (min-width: 1280px) {
      .unused-empty-media { margin: 16px; }
    }
    @keyframes spin-slow { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }
    """
    source_blob = '<div class="used-class hover:bg-red-500">ok</div>'

    purged = purge_css(raw_css, source_blob)
    assert ".used-class" in purged
    assert ":root" in purged
    assert ".hover\\:bg-red-500:hover" in purged
    assert ".ag-custom-badge" in purged
    assert "@keyframes spin-slow" in purged
    assert ".unused-class" not in purged
    assert ".before\\:content-" not in purged
    assert ".unused-media-only" not in purged
    assert "min-width: 1280px" not in purged

    opt = optimize_css(raw_css, purge_blob=source_blob)
    assert "/* comment */" not in opt
    assert "0px 4px 12px" in opt
    assert ".unused-class" not in opt
    assert ".used-class{" in opt

    print("test_optimize_css: OK")


if __name__ == "__main__":
    main()
