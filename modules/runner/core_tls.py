"""Check the upstream contract used to bootstrap the per-launch TLS pin."""
import mmap


def require_ephemeral_tls(binary):
    # CoreProcessSupervisor waits for this exact message from its own child.
    markers = (
        b"ephemeral self-signed cert",
        b"Language server listening on fixed port at %d for HTTPS (gRPC)",
    )
    with open(binary, "rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as data:
        if any(data.find(marker) < 0 for marker in markers):
            raise RuntimeError("Unknown loopback TLS startup protocol. Check CoreProcessSupervisor before updating.")
