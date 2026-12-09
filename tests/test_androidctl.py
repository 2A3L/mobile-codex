import json
from pathlib import Path
import socket
import stat
import subprocess
import sys
import tempfile
import unittest
import uuid


CLIENT = Path(__file__).parents[1] / "app/src/main/assets/androidctl/androidctl.py"
SESSION = "0fccade3-2293-495b-8ba2-f54ea6b10f20"


def tool_reply(text, success=True, *extra_items):
    return {"result": {"success": success, "contentItems": [{"type": "inputText", "text": text}, *extra_items]}}


@unittest.skipUnless(sys.platform.startswith("linux"), "Abstract UNIX sockets require Linux")
class AndroidControlClientTests(unittest.TestCase):
    def invoke(self, command, arguments, reply, *options):
        requests, code, output, error = self.invoke_sequence(command, arguments, [reply], *options)
        return requests[0], code, output, error

    def invoke_sequence(self, command, arguments, replies, *options):
        name = "androidctl-test-" + uuid.uuid4().hex
        invocation = [sys.executable, str(CLIENT), "--socket", name, "--session", SESSION, command]
        if arguments is not None:
            invocation.append(arguments)
        invocation.extend(options)
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind("\0" + name)
            listener.listen(1)
            listener.settimeout(5)
            with subprocess.Popen(invocation, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as client:
                requests = []
                try:
                    for reply in replies:
                        connection, _ = listener.accept()
                        with connection, connection.makefile("rb") as stream:
                            connection.settimeout(5)
                            request = stream.readline()
                            self.assertTrue(request.endswith(b"\n"))
                            requests.append(json.loads(request))
                            response = (json.dumps(reply) + "\n").encode() if isinstance(reply, dict) else reply
                            try:
                                connection.sendall(response)
                            except BrokenPipeError:
                                pass  # The client can reject an oversized response before the final write.
                    output, error = client.communicate(timeout=5)
                finally:
                    if client.poll() is None:
                        client.kill()
            self.assertNotIn(SESSION, output + error)
            return requests, client.returncode, output, error

    def test_screen_uses_tree_by_default_and_keeps_explicit_image(self):
        screen = {"snapshotId": "snapshot", "nodes": [{"text": "Opciones de navegación"}]}
        request, rc, output, error = self.invoke("screen", None, tool_reply(json.dumps(screen)))
        self.assertEqual(request, {"session": SESSION, "command": "screen", "arguments": {"screenshot": False}})
        self.assertEqual((rc, json.loads(output), error), (0, screen, ""))

        image = {"type": "inputImage", "imageUrl": "data:image/jpeg;base64,/9j/2Q=="}
        request, rc, output, error = self.invoke("screen", '{"screenshot":true}', tool_reply(json.dumps(screen), True, image))
        self.assertTrue(request["arguments"]["screenshot"])
        self.assertEqual((rc, json.loads(output), error), (0, {**screen, "imageUrl": image["imageUrl"]}, ""))

    def test_screen_saves_private_jpeg_and_keeps_the_matching_snapshot(self):
        screen = {"snapshotId": "snap-from-jpeg", "nodes": [{"text": "Opciones"}]}
        image = {"type": "inputImage", "imageUrl": "data:image/jpeg;base64,/9j/2Q=="}
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / "mi pantalla.jpg"
            request, rc, output, error = self.invoke("screen", None, tool_reply(json.dumps(screen), True, image),
                                                    "--screenshot-file", str(target))
            self.assertEqual(request["arguments"], {"screenshot": True})
            self.assertEqual((rc, json.loads(output), error), (0, {**screen, "screenshotFile": str(target)}, ""))
            self.assertEqual(target.read_bytes(), b"\xff\xd8\xff\xd9")
            self.assertEqual(stat.S_IMODE(target.stat().st_mode), 0o600)
            self.assertEqual(list(Path(directory).iterdir()), [target])

    def test_screenshot_never_replaces_existing_paths_or_publishes_invalid_data(self):
        image = {"type": "inputImage", "imageUrl": "data:image/jpeg;base64,/9j/2Q=="}
        screen = {"snapshotId": "snap", "nodes": []}
        good = tool_reply(json.dumps(screen), True, image)
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / "target.jpg"
            original = Path(directory) / "original.jpg"
            original.write_bytes(b"keep this")
            target.symlink_to(original)
            for occupied in (target, original):
                with self.subTest(occupied=occupied):
                    _, rc, output, error = self.invoke("screen", None, good, "--screenshot-file", str(occupied))
                    self.assertEqual((rc, output), (1, ""))
                    self.assertEqual(json.loads(error)["error"], "Screenshot destination already exists.")
            self.assertTrue(target.is_symlink())
            self.assertEqual(original.read_bytes(), b"keep this")
            target.unlink()
            for reply, reason in (
                (tool_reply(json.dumps({**screen, "screenshotUnavailable": "Protected Android screen"})),
                 "Protected Android screen"),
                (tool_reply(json.dumps(screen), True, {**image, "imageUrl": "data:image/jpeg;base64,***"}),
                 "Invalid Android JPEG screenshot."),
                (tool_reply(json.dumps({**screen, "imageUrl": image["imageUrl"]})),
                 "Invalid response from Android control."),
            ):
                with self.subTest(reason=reason):
                    _, rc, output, error = self.invoke("screen", None, reply, "--screenshot-file", str(target))
                    self.assertEqual((rc, output), (1, ""))
                    self.assertIn(reason, error)
                    self.assertEqual(list(Path(directory).iterdir()), [original])

    def test_screenshot_file_rejects_conflicting_flags_before_connecting(self):
        for command, args, reason in (
            ("status", "{}", "--screenshot-file requires screen"),
            ("screen", '{"screenshot":false}', "--screenshot-file requires screenshot to be true"),
            ("screen", '{"screenshot":1}', "--screenshot-file requires screenshot to be true"),
        ):
            invocation = [sys.executable, str(CLIENT), "--socket", "no-server", "--session", SESSION, command,
                          "--screenshot-file", "new.jpg", args]
            result = subprocess.run(invocation, capture_output=True, text=True, timeout=5)
            self.assertEqual((result.returncode, result.stdout), (2, ""))
            self.assertIn(reason, result.stderr)
            self.assertNotIn(SESSION, result.stderr)

    def test_failed_dispatch_is_nonzero_and_preserves_action_result(self):
        action = {"action": "set_text", "snapshotId": "snapshot", "nodeId": "node", "text": "Pingüino\n山"}
        outcome = {"accepted": False, "reason": "Android rejected the action"}
        request, rc, output, error = self.invoke("action", json.dumps(action, ensure_ascii=False), tool_reply(json.dumps(outcome)))
        self.assertEqual(request["arguments"], action)
        self.assertEqual((rc, json.loads(output), error), (1, outcome, ""))

    def test_now_playing_keeps_the_requested_package_and_session_status(self):
        package = {"package": "test.requested"}
        outcome = {"status": "session_unavailable", **package}
        request, rc, output, error = self.invoke("now-playing", json.dumps(package), tool_reply(json.dumps(outcome)))
        self.assertEqual(request, {"session": SESSION, "command": "now-playing", "arguments": package})
        self.assertEqual((rc, json.loads(output), error), (0, outcome, ""))

    def test_editor_action_passes_the_observed_action_and_snapshot(self):
        arguments = {"action": "editor_action", "editorAction": "enter", "snapshotId": "fresh-screen"}
        outcome = {"accepted": True, "status": "dispatched", "action": "editor_action"}
        request, rc, output, error = self.invoke("action", json.dumps(arguments), tool_reply(json.dumps(outcome)))
        self.assertEqual(request, {"session": SESSION, "command": "action", "arguments": arguments})
        self.assertEqual((rc, json.loads(output), error), (0, outcome, ""))

    def test_wait_screen_sends_all_filters_and_returns_the_first_fresh_snapshot(self):
        target = {"package": "test.requested"}
        selectors = {"viewId": "test.requested:id/output", "text": "Canción 山", "description": "Reproducción",
                     "stateDescription": "En pausa", "enabled": False}
        probe = {**target, **selectors}
        ready = {**target, "snapshotId": "fresh", "nodes": [{"id": "n14", **selectors}]}
        replies = [tool_reply(json.dumps(value)) for value in ({"status": "waiting"}, {"status": "waiting"}, ready)]
        requests, rc, output, error = self.invoke_sequence("wait-screen", json.dumps({**probe, "timeoutMs": 2000}), replies)
        self.assertEqual(requests, [{"session": SESSION, "command": "wait-screen", "arguments": probe}] * 3)
        self.assertEqual((rc, json.loads(output), error), (0, ready, ""))

    def test_wait_screen_validates_enabled_before_connecting(self):
        for options in ({"enabled": True}, {"enabled": "true", "text": "Wait"}):
            with self.subTest(options=options):
                command = [sys.executable, str(CLIENT), "--socket", "no-server", "--session", SESSION,
                           "wait-screen", json.dumps({"package": "test.requested", **options})]
                result = subprocess.run(command, capture_output=True, text=True, timeout=5)
                self.assertEqual((result.returncode, result.stdout), (1, ""))
                self.assertIn("enabled filter requires a selector and a boolean", result.stderr)

    def test_wait_screen_rejects_invalid_accessibility_selectors_before_connecting(self):
        for options in ({"description": ""}, {"stateDescription": False}, {"stateDescription": None}):
            with self.subTest(options=options):
                command = [sys.executable, str(CLIENT), "--socket", "no-server", "--session", SESSION,
                           "wait-screen", json.dumps({"package": "test.requested", **options})]
                result = subprocess.run(command, capture_output=True, text=True, timeout=5)
                self.assertEqual((result.returncode, result.stdout), (1, ""))
                self.assertIn("nonempty node selectors", result.stderr)

    def test_wait_screen_times_out_and_does_not_return_an_old_tree(self):
        waiting = {"status": "waiting"}
        _, rc, output, error = self.invoke("wait-screen", '{"package":"test.requested","timeoutMs":100}',
                                           tool_reply(json.dumps(waiting)))
        self.assertEqual((rc, output, json.loads(error)),
                         (1, "", {"error": "Waiting for the requested Android screen timed out."}))

    def test_wait_screen_stops_on_revocation_without_exposing_the_session(self):
        waiting = tool_reply('{"status":"waiting"}')
        requests, rc, output, error = self.invoke_sequence("wait-screen", '{"package":"test.requested"}',
                                                          [waiting, {"error": "Control revoked for " + SESSION}])
        self.assertEqual(len(requests), 2)
        self.assertEqual((rc, output, json.loads(error)), (1, "", {"error": "Control revoked for [redacted]"}))

    def test_errors_are_nonzero_and_do_not_leak_the_session(self):
        for response in ({"error": "Denied " + SESSION}, tool_reply("Denied " + SESSION, False)):
            with self.subTest(response=response):
                request, rc, output, error = self.invoke("status", None, response)
                self.assertEqual(request["arguments"], {})
                self.assertEqual((rc, output, json.loads(error)), (1, "", {"error": "Denied [redacted]"}))

    def test_rejects_malformed_or_oversized_responses(self):
        for response in (b"{}", b"\xff\n", b"invalid\n", b"x" * (8 * 1024 * 1024 + 1)):
            with self.subTest(size=len(response)):
                _, rc, output, error = self.invoke("status", None, response)
                self.assertEqual((rc, output), (1, ""))
                self.assertTrue(error)

    def test_rejects_invalid_or_oversized_requests_before_connecting(self):
        for arg in ("[]", '{"x":NaN}', '{"text":"' + "á" * 22500 + '"}'):
            with self.subTest(size=len(arg)):
                command = [sys.executable, str(CLIENT), "--socket", "no-server", "--session", SESSION, "action", arg]
                result = subprocess.run(command, capture_output=True, text=True, timeout=5)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("JSON object" if len(arg) < 100 else "size limit", result.stderr)
                self.assertNotIn(SESSION, result.stderr)


if __name__ == "__main__":
    unittest.main()
