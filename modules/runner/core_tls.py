"""Check the prerequisite for Android's loopback TLS pin (static PEM or per-boot CN=localhost pin)."""
import mmap
from pathlib import Path


def _supports_per_boot_pin(root):
    probe = Path(root) / "app/src/main/java/com/agy/core/CoreReadyProbe.java"
    if not probe.is_file():
        return False
    text = probe.read_text(encoding="utf-8", errors="ignore")
    return (
        "sessionCertDigest" in text
        and "probeAndCaptureSessionCert" in text
        and "cn=localhost" in text
        and "HTTP/1." in text
    )


def require_bundled_cert(binary, root):
    # A missing/invalid PEM is always a build error, never a reason to relax Android trust.
    resource = Path(root) / "app/src/main/res/raw/agy_core_cert.pem"
    pem = resource.read_bytes().replace(b"\r\n", b"\n").strip()
    if not pem.startswith(b"-----BEGIN CERTIFICATE-----\n") or not pem.endswith(b"-----END CERTIFICATE-----"):
        raise ValueError(f"Invalid certificate resource: {resource}")
    with open(binary, "rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as data:
        if data.find(pem) >= 0:
            return
    # Core 2.42.0+ generates an ephemeral self-signed CN=localhost cert per boot.
    # Allow it only when CoreReadyProbe implements verified per-boot session pinning.
    if _supports_per_boot_pin(root):
        return
    raise RuntimeError(
        "Core does not embed the Android loopback TLS certificate. "
        "Check for certificate rotation or ephemeral HTTPS before updating."
    )
