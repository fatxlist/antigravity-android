"""
Task executor module for Antigravity v2 daemon.
Handles process execution (bash/python/rish), real ConnectRPC AI prompt dispatch,
notification dispatch, logging, and workspace UI waking.
"""

import os
import re
import sys
import ssl
import copy
import time
import json
import fcntl
import shlex
import zlib
import pathlib
import threading
import subprocess
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

PREFIX = os.environ.get("PREFIX") or os.path.dirname(os.path.dirname(os.path.dirname(os.path.realpath(__file__))))
HOME = os.environ.get("HOME") or os.path.dirname(PREFIX)


def application_id_from_prefix(prefix=None):
    target_prefix = prefix or PREFIX
    files_dir = os.path.dirname(os.path.normpath(target_prefix))
    if os.path.basename(files_dir) != "files":
        return ""
    return os.path.basename(os.path.dirname(files_dir))


AGY_APPLICATION_ID = (os.environ.get("AGY_APPLICATION_ID")
                      or os.environ.get("RISH_APPLICATION_ID")
                      or application_id_from_prefix())
RISH_BIN = os.path.join(PREFIX, "bin", "rish")
BASH_BIN = os.path.join(PREFIX, "bin", "bash")
CONFIG_DIR = os.path.join(HOME, ".gemini", "antigravity-app", "daemon")
TASKS_FILE = os.path.join(CONFIG_DIR, "tasks.json")
LOG_FILE = os.path.join(CONFIG_DIR, "daemon.log")
PID_FILE = os.path.join(CONFIG_DIR, "daemon.pid")
LOCK_FILE = os.path.join(CONFIG_DIR, "daemon.lock")
STOP_EVENT = threading.Event()

# ConnectRPC service constants matching bundled Antigravity v2.34.0+ language_server
LANGUAGE_SERVER_SERVICE = "exa.language_server_pb.LanguageServerService"
CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT = 1
DEFAULT_MODEL_ENV = "AGY_DAEMON_MODEL"
LOOPBACK_HOSTS = frozenset(("127.0.0.1", "localhost", "::1"))

# Global pool for executing tasks without blocking the main scheduler
TASK_EXECUTOR = ThreadPoolExecutor(max_workers=4, thread_name_prefix="agy_worker")
RUNNING_JOBS = set()
RUNNING_LOCK = threading.Lock()
_LOG_LOCK = threading.RLock()
_DAEMONIZED = False


def set_daemonized(value=True):
    """Mark whether this process has redirected stdout/stderr to LOG_FILE."""
    global _DAEMONIZED
    _DAEMONIZED = bool(value)


def _stdout_is_log_file():
    """Return True if sys.stdout already points to LOG_FILE (e.g., daemonized dup2)."""
    try:
        stdout = sys.stdout
        if stdout is None:
            return False
        stdout_fd = stdout.fileno()
        return os.path.samestat(os.fstat(stdout_fd), os.stat(LOG_FILE))
    except Exception:
        return False


def get_core_state_path():
    return os.path.join(HOME, "logs", "core.state.json")


def _notify_bin():
    candidate = os.path.join(PREFIX, "bin", "agy-notify")
    if os.path.isfile(candidate):
        return candidate
    return "agy-notify"


_SECRET_PATTERNS = (
    (re.compile(r"(?i)(Authorization\s*:\s*(?:token|bearer)\s+)([^\s,;\"']+)"), r"\1[REDACTED]"),
    (re.compile(r"(?i)(X-AGY-Token\s*:\s*)([^\s,;\"']+)"), r"\1[REDACTED]"),
    (re.compile(r"(?i)(X-Agy-Gateway-Token\s*:\s*)([^\s,;\"']+)"), r"\1[REDACTED]"),
    (re.compile(r"(?i)(x-codeium-csrf-token\s*:\s*)([^\s,;\"']+)"), r"\1[REDACTED]"),
    (re.compile(r"\b(?:ghp|github_pat)_[A-Za-z0-9_]+\b"), "[REDACTED]"),
)


def _ensure_private_dir(path):
    os.makedirs(path, mode=0o700, exist_ok=True)
    os.chmod(path, 0o700)


def redact_secrets(text, extra_secrets=()):
    s = str(text)
    for secret in extra_secrets:
        if secret:
            sec = str(secret)
            if sec:
                s = s.replace(sec, "[REDACTED]")
    for pattern, repl in _SECRET_PATTERNS:
        s = pattern.sub(repl, s)
    return s


MAX_LOG_BYTES = 512 * 1024


def _rotate_log_if_needed():
    try:
        if os.path.isfile(LOG_FILE) and os.path.getsize(LOG_FILE) >= MAX_LOG_BYTES:
            old_log = LOG_FILE + ".old"
            if os.path.isfile(old_log):
                os.remove(old_log)
            os.replace(LOG_FILE, old_log)
    except OSError:
        pass


def log(msg):
    ts = time.strftime("%Y-%m-%d %H:%M:%S")
    safe_msg = redact_secrets(msg)
    formatted = f"[{ts}] {safe_msg}"
    with _LOG_LOCK:
        write_stdout = (not _DAEMONIZED) and (not _stdout_is_log_file())
        if write_stdout:
            try:
                print(formatted, flush=True)
            except Exception:
                pass
        try:
            _ensure_private_dir(CONFIG_DIR)
            _rotate_log_if_needed()
            fd = os.open(LOG_FILE, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "a", encoding="utf-8") as f:
                f.write(formatted + "\n")
            os.chmod(LOG_FILE, 0o600)
        except Exception:
            if not write_stdout:
                try:
                    print(formatted, flush=True)
                except Exception:
                    pass


def _resolve_gateway_config():
    token = (os.environ.get("AGY_GATEWAY_TOKEN") or "").strip()
    if not token:
        # Match get_core_state_path(): read gateway.token under HOME unless overridden for host HOME.
        token_file = os.path.join(HOME, "logs", "gateway.token")
        if not os.path.isfile(token_file) and HOME == os.environ.get("HOME"):
            token_file = (os.environ.get("AGY_GATEWAY_TOKEN_FILE") or "").strip() or token_file
        try:
            with open(token_file, "r", encoding="utf-8") as f:
                token = f.read().strip()
        except OSError:
            token = ""
    if not token:
        return None, None

    port_file = os.path.join(HOME, "logs", "gateway.port")
    try:
        with open(port_file, "r", encoding="utf-8") as f:
            raw = f.read().strip()
        if raw.isdigit():
            return int(raw), token
    except OSError:
        pass

    try:
        with open(get_core_state_path(), "r", encoding="utf-8") as f:
            state = json.load(f)
        gp = state.get("gateway_port")
        if isinstance(gp, int) and gp > 0:
            return gp, token
        if isinstance(gp, str) and gp.isdigit():
            return int(gp), token
    except Exception:
        pass

    env_port = (os.environ.get("AGY_GATEWAY_PORT") or "").strip()
    if env_port.isdigit():
        return int(env_port), token

    app_id = AGY_APPLICATION_ID or application_id_from_prefix(PREFIX)
    return (45161 if app_id.endswith(".dev") else 45160), token


def _post_gateway_notification_direct(title, message, tag=None, channel=None, cascade_id=None):
    port, token = _resolve_gateway_config()
    if not port or not token:
        return False

    resolved_tag = str(tag or "agy_task")
    stable_id = (zlib.crc32(resolved_tag.encode("utf-8")) & 0x7FFFFFFF) or 1
    payload = {
        "action": "post",
        "tag": resolved_tag,
        "id": stable_id,
        "title": str(title),
        "message": str(message),
    }
    if channel:
        payload["channel"] = str(channel)
    if cascade_id:
        payload["cascade_id"] = str(cascade_id)

    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/gateway",
        data=json.dumps({"command": "notify", "payload": payload}).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "X-Agy-Gateway-Token": token,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=3) as resp:
            if getattr(resp, "status", 200) != 200:
                return False
            data = json.loads(resp.read().decode("utf-8", "replace") or "{}")
            return bool(data.get("ok"))
    except Exception:
        return False


def notify(title, message, tag=None, channel=None, cascade_id=None):
    log(f"Notification: {title} - {message}")
    if _post_gateway_notification_direct(title, message, tag=tag, channel=channel, cascade_id=cascade_id):
        return True
    cmd = [_notify_bin(), "post", "-t", str(title), "-m", str(message)]
    if tag:
        cmd.extend(["--tag", str(tag)])
    if channel:
        cmd.extend(["--channel", str(channel)])
    if cascade_id:
        cmd.extend(["--cascade-id", str(cascade_id)])
    try:
        subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15)
        return True
    except Exception as e:
        log(f"Notification failed: {e}")
        return False


_TASKS_CACHE_LOCK = threading.Lock()
_TASKS_CACHE = {"key": None, "tasks": []}


def load_tasks():
    try:
        st = os.stat(TASKS_FILE)
    except OSError:
        return []
    key = (TASKS_FILE, getattr(st, "st_mtime_ns", int(st.st_mtime * 1e9)), st.st_size)
    with _TASKS_CACHE_LOCK:
        if _TASKS_CACHE["key"] == key:
            return copy.deepcopy(_TASKS_CACHE["tasks"])
    try:
        with open(TASKS_FILE, "r", encoding="utf-8") as f:
            tasks = json.load(f)
        if not isinstance(tasks, list):
            tasks = []
        with _TASKS_CACHE_LOCK:
            _TASKS_CACHE["key"] = key
            _TASKS_CACHE["tasks"] = copy.deepcopy(tasks)
        return tasks
    except Exception as e:
        log(f"Error loading tasks: {e}")
        return []


def save_tasks(tasks):
    _ensure_private_dir(CONFIG_DIR)
    lock_path = TASKS_FILE + ".lock"
    lfd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.flock(lfd, fcntl.LOCK_EX)
        tmp_path = f"{TASKS_FILE}.tmp.{os.getpid()}.{threading.get_ident()}"
        fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(tasks, f, indent=2, ensure_ascii=False)
        os.replace(tmp_path, TASKS_FILE)
        os.chmod(TASKS_FILE, 0o600)
    finally:
        try:
            fcntl.flock(lfd, fcntl.LOCK_UN)
        finally:
            os.close(lfd)
    with _TASKS_CACHE_LOCK:
        _TASKS_CACHE["key"] = None
        _TASKS_CACHE["tasks"] = []


def update_tasks(mutator):
    """Atomically reads, mutates, and persists tasks.json under an exclusive flock."""
    _ensure_private_dir(CONFIG_DIR)
    lock_path = TASKS_FILE + ".lock"
    lfd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.flock(lfd, fcntl.LOCK_EX)
        try:
            with open(TASKS_FILE, "r", encoding="utf-8") as f:
                tasks = json.load(f)
            if not isinstance(tasks, list):
                tasks = []
        except Exception:
            tasks = []
        result = mutator(tasks)
        tmp_path = f"{TASKS_FILE}.tmp.{os.getpid()}.{threading.get_ident()}"
        fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(tasks, f, indent=2, ensure_ascii=False)
        os.replace(tmp_path, TASKS_FILE)
        os.chmod(TASKS_FILE, 0o600)
    finally:
        try:
            fcntl.flock(lfd, fcntl.LOCK_UN)
        finally:
            os.close(lfd)
    with _TASKS_CACHE_LOCK:
        _TASKS_CACHE["key"] = None
        _TASKS_CACHE["tasks"] = []
    return result


def wake_antigravity_app():
    app_id = AGY_APPLICATION_ID or application_id_from_prefix(PREFIX)
    if not app_id:
        log("Cannot wake app: application id was not supplied or derived from PREFIX")
        return
    log("Waking Antigravity activity to foreground...")
    command = [
        "am", "start", "-a", "android.intent.action.MAIN",
        "-c", "android.intent.category.LAUNCHER", "-p", app_id
    ]
    try:
        if os.path.isfile(RISH_BIN):
            subprocess.run(
                [RISH_BIN, "-c", " ".join(shlex.quote(part) for part in command)],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15
            )
        else:
            subprocess.run(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15)
    except Exception as e:
        log(f"Cannot wake app: {e}")


def load_core_state(state_path=None):
    """Read core.state.json written by CoreProcessSupervisor.

    Returns (base_url, csrf_token, raw_state) or (None, "", None) if unavailable.
    """
    path = state_path or get_core_state_path()
    if not os.path.isfile(path):
        return None, "", None
    try:
        with open(path, "r", encoding="utf-8") as f:
            state = json.load(f)
    except Exception as e:
        log(f"Failed reading core state {path}: {e}")
        return None, "", None

    if not isinstance(state, dict):
        return None, "", None
    if state.get("ready") is False:
        return None, "", state

    base_url = str(state.get("base_url") or "").strip().rstrip("/")
    https_port = state.get("https_port")
    if not base_url and https_port:
        base_url = f"https://127.0.0.1:{int(https_port)}"
    csrf_token = str(state.get("csrf_token") or "")

    if not base_url:
        return None, "", state
    return base_url, csrf_token, state


def _build_ssl_context(url):
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme.lower() != "https":
        return None

    host = (parsed.hostname or "").lower()
    cafile = os.environ.get("SSL_CERT_FILE")
    if cafile and not os.path.isfile(cafile):
        cafile = None

    if host in LOOPBACK_HOSTS:
        # Bundled language_server uses an ephemeral self-signed certificate on 127.0.0.1.
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        if cafile:
            try:
                ctx.load_verify_locations(cafile=cafile)
            except Exception:
                pass
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        return ctx

    return ssl.create_default_context(cafile=cafile)


def _connect_rpc_call(base_url, method, payload, csrf_token="", timeout=30):
    url = f"{base_url.rstrip('/')}/{LANGUAGE_SERVER_SERVICE}/{method}"
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {
        "Content-Type": "application/json",
        "Connect-Protocol-Version": "1",
    }
    if csrf_token:
        headers["x-codeium-csrf-token"] = csrf_token

    req = urllib.request.Request(url, data=body, headers=headers, method="POST")
    ssl_ctx = _build_ssl_context(url)
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ssl_ctx) as resp:
            raw = resp.read().decode("utf-8", errors="replace").strip()
            return json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        detail = ""
        try:
            detail = e.read().decode("utf-8", errors="replace").strip()[:300]
        except Exception:
            pass
        finally:
            try:
                e.close()
            except Exception:
                pass
        raise RuntimeError(f"ConnectRPC {method} HTTP {e.code}: {detail or e.reason}") from e
    except urllib.error.URLError as e:
        raise RuntimeError(f"ConnectRPC {method} connection error: {e.reason}") from e


def _project_to_uri(project):
    if not project:
        return ""
    if project.startswith("file://"):
        return project
    try:
        return pathlib.Path(os.path.abspath(project)).as_uri()
    except Exception:
        return f"file://{project}"


def _extract_model_pair(model_or_alias):
    """Extract (plan_model, model_or_alias_dict) from a proto3 JSON ModelOrAlias dict."""
    if not isinstance(model_or_alias, dict):
        return None, None
    model_id = str(model_or_alias.get("model") or "").strip()
    if model_id:
        return model_id, {"model": model_id}
    alias_id = str(model_or_alias.get("alias") or "").strip()
    if alias_id:
        return "", {"alias": alias_id}
    return None, None


def _config_has_quota(cfg):
    """Return False only when quotaInfo explicitly reports 0 remaining fraction."""
    if not isinstance(cfg, dict):
        return True
    quota = cfg.get("quotaInfo")
    if not isinstance(quota, dict) or "remainingFraction" not in quota:
        return True
    try:
        return float(quota["remainingFraction"]) > 0.0
    except (TypeError, ValueError):
        return True


def resolve_model_config(base_url, csrf_token="", model="", timeout=15):
    """Resolve (plan_model, model_or_alias) for SendUserCascadeMessage."""
    requested = str(model or os.environ.get(DEFAULT_MODEL_ENV) or "").strip()

    if requested.startswith("MODEL_") and not requested.startswith("MODEL_ALIAS_"):
        return requested, {"model": requested}

    try:
        data = _connect_rpc_call(
            base_url,
            "GetCascadeModelConfigData",
            {},
            csrf_token=csrf_token,
            timeout=max(3, min(int(timeout or 15), 30)),
        )
    except Exception:
        if requested.startswith("MODEL_ALIAS_"):
            return "", {"alias": requested}
        return None, None

    if not isinstance(data, dict):
        return (("", {"alias": requested}) if requested.startswith("MODEL_ALIAS_") else (None, None))

    configs = data.get("clientModelConfigs") or []
    if not isinstance(configs, list):
        configs = []

    quota_by_model = {}
    for cfg in configs:
        pm, _ = _extract_model_pair((cfg or {}).get("modelOrAlias"))
        if pm:
            quota_by_model[pm] = _config_has_quota(cfg)

    if requested:
        req_low = requested.lower()
        for cfg in configs:
            if not isinstance(cfg, dict):
                continue
            label = str(cfg.get("label") or "").strip().lower()
            pm, moa = _extract_model_pair(cfg.get("modelOrAlias"))
            if not moa:
                continue
            moa_val = str(moa.get("model") or moa.get("alias") or "").lower()
            if req_low in (label, moa_val):
                return pm, moa

        sub_matches = []
        for cfg in configs:
            if not isinstance(cfg, dict):
                continue
            label = str(cfg.get("label") or "").strip().lower()
            pm, moa = _extract_model_pair(cfg.get("modelOrAlias"))
            if moa and req_low in label:
                sub_matches.append((_config_has_quota(cfg), bool(pm), pm, moa))
        if sub_matches:
            sub_matches.sort(key=lambda item: (item[0], item[1]), reverse=True)
            return sub_matches[0][2], sub_matches[0][3]

        if requested.startswith("MODEL_ALIAS_"):
            return "", {"alias": requested}

    default_override = data.get("defaultOverrideModelConfig") or {}
    def_pm, def_moa = _extract_model_pair(default_override.get("modelOrAlias"))
    if def_pm and quota_by_model.get(def_pm, True):
        return def_pm, def_moa
    if def_moa and not def_pm:
        return def_pm, def_moa

    candidates = []
    for cfg in configs:
        if not isinstance(cfg, dict):
            continue
        pm, moa = _extract_model_pair(cfg.get("modelOrAlias"))
        if moa:
            candidates.append((_config_has_quota(cfg), bool(pm), pm, moa))
    if candidates:
        candidates.sort(key=lambda item: (item[0], item[1]), reverse=True)
        return candidates[0][2], candidates[0][3]

    return def_pm, def_moa


def execute_ai_prompt(prompt, project="", conversation_id="", timeout_sec=60, state_path=None, model=""):
    """Dispatch an AI prompt directly to language_server via ConnectRPC.

    Uses StartCascade (when no conversation_id is supplied) followed by
    SendUserCascadeMessage on exa.language_server_pb.LanguageServerService,
    automatically resolving a valid planModel via GetCascadeModelConfigData.
    """
    base_url, csrf_token, _ = load_core_state(state_path=state_path)
    if not base_url:
        raise RuntimeError(f"core server unavailable (missing or not ready: {state_path or get_core_state_path()})")

    rpc_timeout = max(5, min(int(timeout_sec or 60), 120))
    cascade_id = str(conversation_id or "").strip()
    plan_model, model_or_alias = resolve_model_config(
        base_url,
        csrf_token=csrf_token,
        model=model,
        timeout=min(rpc_timeout, 15),
    )

    if not cascade_id:
        start_payload = {
            "source": CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT,
        }
        if project:
            start_payload["workspaceUris"] = [_project_to_uri(project)]
        if plan_model:
            start_payload["requestedModel"] = plan_model
        start_resp = _connect_rpc_call(
            base_url,
            "StartCascade",
            start_payload,
            csrf_token=csrf_token,
            timeout=rpc_timeout,
        )
        cascade_id = str(start_resp.get("cascadeId") or start_resp.get("cascade_id") or "").strip()
        if not cascade_id:
            raise RuntimeError(f"StartCascade did not return cascadeId: {start_resp}")

    send_payload = {
        "cascadeId": cascade_id,
        "items": [{"text": str(prompt)}],
    }
    planner_config = {}
    if plan_model:
        planner_config["planModel"] = plan_model
    if model_or_alias:
        planner_config["requestedModel"] = model_or_alias
    if planner_config:
        send_payload["cascadeConfig"] = {
            "plannerConfig": planner_config,
        }
    _connect_rpc_call(
        base_url,
        "SendUserCascadeMessage",
        send_payload,
        csrf_token=csrf_token,
        timeout=rpc_timeout,
    )
    return cascade_id


def _build_task_env(convo_id=None, project=None):
    env = os.environ.copy()
    prefix_bin = os.path.join(PREFIX, "bin")
    existing_path = env.get("PATH", "")
    env["PATH"] = f"{prefix_bin}{os.pathsep}{existing_path}" if existing_path else prefix_bin
    env["PREFIX"] = PREFIX
    env["HOME"] = HOME
    if convo_id:
        env["AGY_CONVERSATION_ID"] = str(convo_id)
    if project:
        env["AGY_PROJECT_DIR"] = str(project)
    return env


def _resolve_task_cwd(project=None):
    if project and os.path.isdir(project):
        return project
    if os.path.isdir(HOME):
        return HOME
    return None


def _run_task_worker(task):
    task_id = task.get("id", "unknown")
    name = task.get("name", task_id)
    command = task.get("command", "")
    prompt = task.get("prompt", "")
    project = task.get("project")
    convo_id = task.get("conversation_id")
    wake_app = task.get("wake_app", False)
    quiet = bool(task.get("quiet", False))

    with RUNNING_LOCK:
        RUNNING_JOBS.add(task_id)

    log(f"Worker started for task [{name}] (ID: {task_id})")

    start_t = time.time()
    success = False
    output = ""
    dispatched_cascade_id = ""
    env = _build_task_env(convo_id=convo_id, project=project)
    cwd = _resolve_task_cwd(project=project)

    if not command and prompt:
        # Execute real ConnectRPC AI prompt without any shell interpolation.
        try:
            dispatched_cascade_id = execute_ai_prompt(
                prompt=prompt,
                project=project or "",
                conversation_id=convo_id or "",
                timeout_sec=task.get("timeout_sec", 60),
                model=task.get("model", ""),
            )
            success = True
            output = f"Dispatched AI prompt to cascade {dispatched_cascade_id}"
            log(f"Task [{name}] {output}")
        except Exception as e:
            reason = str(e)
            log(f"Task [{name}] ConnectRPC AI execution failed ({reason}); posting fallback notification.")
            # Safe argv-list notification (never interpolated through a shell).
            notify(
                "AI Task Trigger",
                f"{name}: {str(prompt)[:140]}",
                tag=f"task_prompt_{task_id}",
            )
            success = False
            output = f"ConnectRPC unavailable ({reason}); posted fallback notification."
    elif command:
        shell_exec = BASH_BIN if os.path.isfile(BASH_BIN) else ("/system/bin/sh" if os.path.isfile("/system/bin/sh") else None)
        try:
            res = subprocess.run(
                command,
                shell=True,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                timeout=task.get("timeout_sec", 600),
                env=env,
                cwd=cwd,
                executable=shell_exec,
            )
            success = (res.returncode == 0)
            output = (res.stdout or "").strip()
        except subprocess.TimeoutExpired:
            output = "Task timed out."
            log(f"Task [{name}] timed out.")
        except Exception as e:
            output = f"Execution error: {e}"
            log(f"Task [{name}] failed: {e}")
    else:
        output = "Task has neither command nor prompt."
        log(f"Task [{name}] skipped: {output}")

    duration = int(time.time() - start_t)
    status_str = "Completed successfully" if success else "Failed"
    log(f"Task [{name}] {status_str} in {duration}s. Output summary: {output[:200]}")

    if (not quiet and not dispatched_cascade_id) or not success:
        notify(
            f"Task {status_str}: {name}",
            f"Finished in {duration}s. {output[:120]}",
            tag=f"task_done_{task_id}"
        )

    if wake_app:
        wake_antigravity_app()

    # Update execution metadata in task record
    try:
        all_tasks = load_tasks()
        for t in all_tasks:
            if t.get("id") == task_id:
                t["last_run_status"] = "success" if success else "failed"
                t["last_run_duration"] = duration
                t["last_run_ts"] = time.time()
                t["last_output"] = output[:1000]
                if dispatched_cascade_id:
                    t["last_cascade_id"] = dispatched_cascade_id
                break
        save_tasks(all_tasks)
    except Exception as e:
        log(f"Error saving task completion status: {e}")

    with RUNNING_LOCK:
        RUNNING_JOBS.discard(task_id)


def execute_action_async(task):
    task_id = task.get("id", "unknown")
    with RUNNING_LOCK:
        if task_id in RUNNING_JOBS:
            log(f"Task [{task_id}] already running. Skipping overlap.")
            return
    TASK_EXECUTOR.submit(_run_task_worker, task)
