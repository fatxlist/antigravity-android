# env/bootstrap

## Overview
Holds the base Termux ARM64 bootstrap archive (`bootstrap-aarch64.zip`), which `env/build.sh bootstrap` repacks into `bootstrap.tar.gz` via `env/scripts/pack_bootstrap.py`.

## Verification
- Run: `python3 -B -m unittest discover -s env/tests -v`
- Run: `bash env/build.sh assets && bash env/tests/invariant`
