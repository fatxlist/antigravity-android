"""Check the prerequisite for Android's static loopback TLS pin."""
import mmap
from pathlib import Path


def require_bundled_cert(binary, root):
    # Core 2.42 switched to a fresh self-signed cert on every launch.
    # A missing PEM is a build error, never a reason to relax Android trust.
    resource = Path(root) / "app/src/main/res/raw/agy_core_cert.pem"
    pem = resource.read_bytes().replace(b"\r\n", b"\n").strip()
    if not pem.startswith(b"-----BEGIN CERTIFICATE-----\n") or not pem.endswith(b"-----END CERTIFICATE-----"):
        raise ValueError(f"Invalid certificate resource: {resource}")
    with open(binary, "rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as data:
        if data.find(pem) < 0:
            raise RuntimeError(
                "Core does not embed the Android loopback TLS certificate. "
                "Check for certificate rotation or ephemeral HTTPS before updating."
            )
