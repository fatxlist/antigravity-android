#!/usr/bin/env bash
# Collects an instrumented PGO profile for native/agy on-device (Pixel 10 / aarch64-linux-android).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
MANIFEST="$REPO_ROOT/native/agy/Cargo.toml"
RAW_DIR="$SCRIPT_DIR/raw"
OUT_PROF="$REPO_ROOT/native/agy/pgo.profdata"
TARGET="aarch64-linux-android"
PGO_TARGET_DIR="$REPO_ROOT/native/agy/target-pgo"

command -v cargo >/dev/null 2>&1 || { echo "cargo not found" >&2; exit 1; }
command -v llvm-profdata >/dev/null 2>&1 || { echo "llvm-profdata not found" >&2; exit 1; }

rm -rf "$RAW_DIR"
mkdir -p "$RAW_DIR"

HOST_TRIPLE="$(rustc -vV | sed -n 's/^host: //p' | head -n 1 || true)"
if [ "$HOST_TRIPLE" != "$TARGET" ]; then
    echo "build_pgo.sh must run on an aarch64-linux-android host to execute instrumented workloads." >&2
    exit 1
fi

CC_BIN="${CC:-$(command -v clang)}"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_BIN"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C target-cpu=cortex-a725 -C profile-generate=$RAW_DIR"
export LLVM_PROFILE_FILE="$RAW_DIR/agy-%p-%m.profraw"

cargo build --release --manifest-path "$MANIFEST" --target "$TARGET" --target-dir "$PGO_TARGET_DIR"
BIN="$PGO_TARGET_DIR/$TARGET/release/agy"

"$BIN" --help >/dev/null 2>&1 || true
"$BIN" cpu-tune "$$" all 0 >/dev/null 2>&1 || true
"$BIN" mem-reclaim "$$" --mode cold --anon-only >/dev/null 2>&1 || true
"$BIN" daemon status >/dev/null 2>&1 || true
printf '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}\n{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}\n' \
    | "$BIN" mcp-android >/dev/null 2>&1 || true

python3 -B - "$BIN" <<'PY' || true
import http.server, json, socket, subprocess, sys, tempfile, threading, time, urllib.request, os

bin_path = sys.argv[1]
def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]

class MockUpstream(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args): pass
    def do_POST(self):
        n = int(self.headers.get("Content-Length", "0"))
        _ = self.rfile.read(n)
        if b"stream" in self.path.encode() or "stream" in self.path:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            for i in range(8):
                chunk = {"id": f"c{i}", "choices": [{"index": 0, "delta": {"content": "hello world " * 4}}]}
                self.wfile.write(("data: " + json.dumps(chunk) + "\n\n").encode())
                self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
        else:
            body = json.dumps({"id": "m1", "choices": [{"index": 0, "message": {"role": "assistant", "content": "ok"}}]}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

up_port = free_port()
px_port = free_port()
srv = http.server.ThreadingHTTPServer(("127.0.0.1", up_port), MockUpstream)
threading.Thread(target=srv.serve_forever, daemon=True).start()

with tempfile.TemporaryDirectory() as td:
    cfg = os.path.join(td, "cfg.json")
    slots = os.path.join(td, "slots.json")
    with open(cfg, "w") as f:
        json.dump({"connections": [{"id": "c1", "protocol": "openai", "baseUrl": f"http://127.0.0.1:{up_port}", "apiKey": "k", "models": [{"id": "m1"}]}]}, f)
    with open(slots, "w") as f:
        json.dump({"orchestrator": "m1"}, f)
    proc = subprocess.Popen([bin_path, "cloud-proxy", "--port", str(px_port), "--config", cfg, "--slots", slots], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(40):
            try:
                urllib.request.urlopen(f"http://127.0.0.1:{px_port}/healthz", timeout=1).read()
                break
            except Exception:
                time.sleep(0.05)
        for path in ("/v1internal:fetchAvailableModels", "/v1internal:generateContent", "/v1internal:streamGenerateContent"):
            req = urllib.request.Request(
                f"http://127.0.0.1:{px_port}{path}",
                data=json.dumps({"model": "m1", "request": {"contents": [{"role": "user", "parts": [{"text": "hi"}]}]}}).encode(),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            try:
                urllib.request.urlopen(req, timeout=2).read()
            except Exception:
                pass
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=2)
        except Exception:
            proc.kill()
srv.shutdown()
PY

llvm-profdata merge -o "$OUT_PROF" "$RAW_DIR"/*.profraw
rm -rf "$RAW_DIR" "$PGO_TARGET_DIR"
echo "[OK] Merged PGO profile -> $OUT_PROF"
