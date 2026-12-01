import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

DAEMON_LIB = Path(__file__).resolve().parents[1] / "overlay" / "lib"
sys.path.insert(0, str(DAEMON_LIB))

from daemon import scheduler  # noqa: E402


class SchedulerTurnNotifyTest(unittest.TestCase):
    def _write_rec(self, path: Path, step_index, step_type="PLANNER_RESPONSE", status="DONE", content="done"):
        rec = {"step_index": step_index, "type": step_type, "status": status, "content": content}
        path.write_text(json.dumps(rec) + "\n", encoding="utf-8")
        st = path.stat()
        os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000))

    def test_restart_on_same_path_resets_notified_step_without_duplicate(self):
        with tempfile.TemporaryDirectory() as tmp:
            conv_dir = Path(tmp) / "11111111-1111-1111-1111-111111111111" / ".system_generated" / "logs"
            conv_dir.mkdir(parents=True)
            tpath = conv_dir / "transcript.jsonl"
            glob_pat = str(Path(tmp) / "*" / ".system_generated" / "logs" / "transcript.jsonl")

            self._write_rec(tpath, 0, step_type="USER_INPUT", status="")
            state = {"transcript_initialized": False}
            calls = []

            with mock.patch.object(scheduler, "_is_user_conversation", return_value=True), \
                 mock.patch.object(scheduler, "_post_gateway_notification", side_effect=lambda *a, **kw: calls.append((a, kw))):
                scheduler._check_conversation_turns(state, brain_glob=glob_pat)
                self.assertEqual(len(calls), 0)

                self._write_rec(tpath, 10, content="first reply")
                scheduler._check_conversation_turns(state, brain_glob=glob_pat)
                self.assertEqual(len(calls), 1)

                # Re-reading same step_idx=10 (even if file mtime changes) must not re-notify
                self._write_rec(tpath, 10, content="first reply")
                scheduler._check_conversation_turns(state, brain_glob=glob_pat)
                self.assertEqual(len(calls), 1)

                # Missing step_index (-1) must not reset notified_steps
                self._write_rec(tpath, -1, status="", step_type="GENERIC", content="meta")
                scheduler._check_conversation_turns(state, brain_glob=glob_pat)
                self.assertEqual(state["notified_steps"].get(str(tpath)), 10)

                # Transcript restarts at step_index=2 with DONE (USER_INPUT missed between ticks)
                self._write_rec(tpath, 2, content="restarted reply")
                scheduler._check_conversation_turns(state, brain_glob=glob_pat)
                self.assertEqual(len(calls), 2)

                # Re-reading step_idx=2 must not duplicate
                self._write_rec(tpath, 2, content="restarted reply")
                scheduler._check_conversation_turns(state, brain_glob=glob_pat)
                self.assertEqual(len(calls), 2)


if __name__ == "__main__":
    unittest.main()
