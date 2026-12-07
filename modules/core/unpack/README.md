# Core Unpack (`modules/core/unpack`)

## Overview
Provides standalone Python utilities and CLIs to detect core archive/ELF formats, extract or copy a target core binary (`language_server`) to a destination path, and apply additive POSIX read/execute permissions.

## Interface
- `[archive_detector.py:detect_type]`: `detect_type(file_path: str) -> str` inspects magic bytes and returns `"not_found"`, `"tar_gz"`, `"elf"`, or `"unknown"`.
- `[archive_detector.py:main]` / `[archive_detector.py:-h/--help]`: CLI entrypoint `archive_detector.py <file_path>` printing the detected type and exiting `0` for `"tar_gz"`/`"elf"` or `1` otherwise (including `-h`/`--help`).
- `[extractor.py:extract_core]`: `extract_core(src_path: str, dest_path: str, binary_name: str = "language_server") -> bool` extracts the matching basename member from a gzip tar archive or copies a raw ELF file to `dest_path`, returning whether `dest_path` is a non-empty file.
- `[extractor.py:main]` / `[extractor.py:-h/--help]`: CLI entrypoint `extractor.py <source_path> <dest_binary_path> [binary_name]` defaulting `binary_name` to `"language_server"`.

## Invariants
- `[archive_detector.py:detect_type]`: Returns `"not_found"` if `os.path.isfile(file_path)` is false; classifies solely from the first 4 bytes (`b"\x1f\x8b"` -> `"tar_gz"`, `b"\x7fELF"` -> `"elf"`, else `"unknown"`).
- `[extractor.py:extract_core]`: Raises `FileNotFoundError` if `src_path` does not exist and `ValueError` for magic headers other than `b"\x1f\x8b"` or `b"\x7fELF"`; selects the first archive member with `os.path.basename(m.name) == binary_name` (raising `ValueError` if missing) and returns `True` iff `dest_path` is an existing file with size `> 0`.
- `[archive_detector.py:main]` / `[extractor.py:main]`: Passing `-h`/`--help` as `sys.argv[1]` or omitting required positional arguments prints usage and exits with status `1`.

## Side Effects
- `[archive_detector.py:detect_type]`: Reads up to 4 bytes from `file_path` in binary mode.
- `[extractor.py:extract_core]`: Creates missing parent directories for `os.path.abspath(dest_path)` via `os.makedirs(..., exist_ok=True)`, reads `src_path`, and creates or overwrites `dest_path`.
- `[archive_detector.py:main]` / `[extractor.py:main]`: Writes status/usage to `stdout`, errors to `stderr`, and terminates via `sys.exit`.

## Verification
- Run: `bash modules/core/tests/run_all.sh`
