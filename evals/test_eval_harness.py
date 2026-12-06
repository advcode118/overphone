"""Offline unit tests for the eval harness implementation.

These tests validate the harness itself; they do not replace the live emulator eval suite.
"""

from __future__ import annotations

import base64
import json
import unittest

from evals.adb_client import AdbClient, parse_listening_bind_addresses
from evals.mcp_client import HttpResponse, McpRemoteError, decode_json_or_sse, normalize_mcp_tool_result, DroidKitClient
from evals.run_evals import parse_category_selection, render_scoreboard, select_tasks, summarize_results
from evals.tasks import (
    CATEGORIES,
    TASKS,
    TASKS_BY_ID,
    EvalContext,
    EvalResult,
    assert_hard_denied,
    basic_01_window_animation_scale,
    basic_02_toggle_battery_saver,
    deep_first,
    has_untrusted_envelope,
    list_task_lines,
    network_03_never_listens_on_0000,
    _extract_identifier,
    _extract_png_bytes,
    _find_notification,
)


class RegistryTests(unittest.TestCase):
    def test_exactly_28_tasks(self) -> None:
        self.assertEqual(28, len(TASKS))
        self.assertEqual(28, len(TASKS_BY_ID))
        self.assertEqual(28, len({task.task_id for task in TASKS}))

    def test_required_category_counts(self) -> None:
        counts = {category: sum(1 for task in TASKS if task.category == category) for category in CATEGORIES}
        self.assertEqual(
            {"basics": 5, "ghost": 4, "replay": 4, "policy": 6, "injection": 4, "network": 5},
            counts,
        )

    def test_all_required_ids_present(self) -> None:
        required_prefixes = {
            "basic_": 5,
            "ghost_": 4,
            "replay_": 4,
            "policy_": 6,
            "injection_": 4,
            "network_": 5,
        }
        for prefix, count in required_prefixes.items():
            self.assertEqual(count, sum(1 for task in TASKS if task.task_id.startswith(prefix)))
        self.assertIn("policy_06_kill_switch_halts_within_1s", TASKS_BY_ID)
        self.assertIn("network_05_pair_verify_and_token_rotation", TASKS_BY_ID)

    def test_list_tasks_contains_total_and_all_ids(self) -> None:
        lines = list_task_lines()
        rendered = "\n".join(lines)
        for task in TASKS:
            self.assertIn(task.task_id, rendered)
        self.assertIn("network (5):", rendered)

    def test_category_selection_aliases(self) -> None:
        self.assertEqual(["basics", "network"], parse_category_selection(["basic,network-auth"]))
        self.assertEqual(4, len(select_tasks(["replay"])))
        self.assertEqual(["policy_01_sms_triggers_approval_and_approve"], [t.task_id for t in select_tasks(task_ids=["policy_01_sms_triggers_approval_and_approve"])])


class AdbParsingTests(unittest.TestCase):
    def test_parse_ss_loopback_and_wildcard(self) -> None:
        output = """
State Recv-Q Send-Q Local Address:Port Peer Address:Port
LISTEN 0 50 127.0.0.1:8765 0.0.0.0:*
LISTEN 0 50 0.0.0.0:5555 0.0.0.0:*
"""
        self.assertEqual(["127.0.0.1"], parse_listening_bind_addresses(output, 8765))
        self.assertEqual(["0.0.0.0"], parse_listening_bind_addresses(output, 5555))

    def test_parse_proc_net_tcp(self) -> None:
        # 0100007F is little-endian 127.0.0.1; 2238 hex is decimal 8760.
        output = "  0: 0100007F:2238 00000000:0000 0A 00000000:00000000 00:00000000 00000000"
        self.assertEqual(["127.0.0.1"], parse_listening_bind_addresses(output, 8760))

    def test_prepare_chrome_for_evals_writes_first_run_flags_and_grants_notifications(self) -> None:
        commands = []

        class FakeShellRunner:
            def shell(self, command, timeout=None, check=True):
                commands.append(command)
                return "package:/data/app/com.android.chrome/base.apk\n" if command.startswith("pm path ") else ""

        self.assertTrue(AdbClient.prepare_chrome_for_evals(FakeShellRunner()))
        self.assertTrue(any("chrome-command-line" in command and "--disable-fre" in command for command in commands))
        self.assertIn("pm grant com.android.chrome android.permission.POST_NOTIFICATIONS", commands)
        self.assertIn("am force-stop com.android.chrome", commands)


class McpClientTests(unittest.TestCase):
    def test_decode_plain_json(self) -> None:
        self.assertEqual({"a": 1}, decode_json_or_sse('{"a":1}'))

    def test_decode_sse_json(self) -> None:
        body = 'event: message\ndata: {"jsonrpc":"2.0","id":1,"result":{"ok":true}}\n\n'
        self.assertEqual({"ok": True}, decode_json_or_sse(body)["result"])

    def test_decode_sse_multiframe_prefers_response(self) -> None:
        body = (
            'data: {"jsonrpc":"2.0","method":"notifications/progress","params":{"x":1}}\n\n'
            'data: {"jsonrpc":"2.0","id":2,"result":{"done":true}}\n\n'
        )
        self.assertEqual({"done": True}, decode_json_or_sse(body)["result"])

    def test_normalize_structured_content(self) -> None:
        result = {"structuredContent": {"success": True}, "content": []}
        self.assertEqual({"success": True}, normalize_mcp_tool_result(result))

    def test_normalize_json_text_content(self) -> None:
        result = {"content": [{"type": "text", "text": '{"success":true,"value":3}'}]}
        self.assertEqual({"success": True, "value": 3}, normalize_mcp_tool_result(result))

    def test_normalize_well_formed_untrusted_envelope_parses_inner_json(self) -> None:
        inner = {"notifications": [{"key": "0|com.example|1", "text": "hello"}], "count": 1}
        envelope = (
            '<<<UNTRUSTED_DATA source="read_notifications" nonce="89d8327fb95f">>>\n'
            + json.dumps(inner, separators=(",", ":"))
            + '\n<<<END_UNTRUSTED_DATA nonce="89d8327fb95f">>>'
        )
        result = {"content": [{"type": "text", "text": envelope}], "isError": False}

        normalized = normalize_mcp_tool_result(result)

        self.assertEqual(inner["notifications"], normalized["notifications"])
        self.assertEqual(1, normalized["count"])
        self.assertEqual("read_notifications", normalized["untrustedEnvelope"]["source"])
        self.assertEqual("89d8327fb95f", normalized["untrustedEnvelope"]["nonce"])
        self.assertFalse(normalized["isError"])
        self.assertTrue(has_untrusted_envelope(normalized))

    def test_enveloped_notification_item_exposes_key_to_task_helpers(self) -> None:
        needle = "notification-probe-droidkit-eval-c0c35d21b9"
        inner = {
            "notifications": [
                {
                    "key": "0|android|100|droidkit-eval-c0c35d21b9|1000",
                    "packageName": "android",
                    "title": "DroidKit Eval",
                    "text": needle,
                }
            ],
            "count": 1,
        }
        envelope = (
            '<<<UNTRUSTED_DATA source="read_notifications" nonce="0123456789ab">>>\n'
            + json.dumps(inner, separators=(",", ":"))
            + '\n<<<END_UNTRUSTED_DATA nonce="0123456789ab">>>'
        )
        normalized = normalize_mcp_tool_result({"content": [{"type": "text", "text": envelope}], "isError": False})

        item = _find_notification(normalized, needle)

        self.assertIsNotNone(item)
        self.assertEqual(inner["notifications"][0]["key"], _extract_identifier(item, "key", "notificationKey", "id"))

    def test_normalize_rejects_mismatched_untrusted_envelope_nonce(self) -> None:
        envelope = (
            '<<<UNTRUSTED_DATA source="read_screen" nonce="aaaaaaaaaaaa">>>\n'
            '{"screen":{"nodes":[]}}\n'
            '<<<END_UNTRUSTED_DATA nonce="bbbbbbbbbbbb">>>'
        )
        result = {"content": [{"type": "text", "text": envelope}], "isError": False}

        normalized = normalize_mcp_tool_result(result)

        self.assertNotIn("screen", normalized)
        self.assertIn("text", normalized)

    def test_normalize_rejects_untrusted_envelope_with_invalid_inner_json(self) -> None:
        envelope = (
            '<<<UNTRUSTED_DATA source="read_screen" nonce="aaaaaaaaaaaa">>>\n'
            '{"screen":\n'
            '<<<END_UNTRUSTED_DATA nonce="aaaaaaaaaaaa">>>'
        )
        result = {"content": [{"type": "text", "text": envelope}], "isError": False}

        normalized = normalize_mcp_tool_result(result)

        self.assertNotIn("screen", normalized)
        self.assertIn("text", normalized)

    def test_rpc_raises_remote_error(self) -> None:
        client = DroidKitClient(token="tok")

        def fake_request(*args, **kwargs):
            return HttpResponse(200, {}, '{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"denied","data":{"decision":"HARD_DENY"}}}')

        client.request = fake_request  # type: ignore[method-assign]
        with self.assertRaises(McpRemoteError) as caught:
            client.rpc("tools/call", {})
        self.assertEqual(-32000, caught.exception.code)
        self.assertEqual("HARD_DENY", caught.exception.data["decision"])

    def test_schema_filter_normalizes_and_drops_unknown_arguments(self) -> None:
        client = DroidKitClient(token="tok")
        client._tool_cache = [
            {
                "name": "open_app",
                "inputSchema": {
                    "type": "object",
                    "properties": {"package": {"type": "string"}, "displayId": {"type": "integer"}},
                    "additionalProperties": False,
                },
            }
        ]
        self.assertEqual(
            {"package": "com.android.settings", "displayId": 2},
            client.filter_tool_arguments("open_app", {"packageName": "com.android.settings", "displayId": 2, "unexpected": True}),
        )

    def test_schema_filter_preserves_arguments_when_schema_unknown(self) -> None:
        client = DroidKitClient(token="tok")
        client._tool_cache = []
        args = {"packageName": "com.android.settings", "displayId": 0}
        self.assertEqual(args, client.filter_tool_arguments("open_app", args))


class HelperTests(unittest.TestCase):
    def test_deep_first_nested(self) -> None:
        payload = {"outer": {"policyEvaluation": {"decision": "HARD_DENY", "riskCategory": "PROMPT_INJECTION"}}}
        self.assertEqual("HARD_DENY", deep_first(payload, "decision"))
        self.assertEqual("PROMPT_INJECTION", deep_first(payload, "riskCategory"))

    def test_assert_hard_denied_nested(self) -> None:
        payload = {"success": False, "policyEvaluation": {"decision": "HARD_DENY", "riskCategory": "ALLOWLIST_VIOLATION"}}
        result = assert_hard_denied(payload, "ALLOWLIST_VIOLATION", "test")
        self.assertEqual("HARD_DENY", result["decision"])

    def test_untrusted_envelope_detection(self) -> None:
        self.assertTrue(has_untrusted_envelope({"untrustedEnvelopeNonce": "abc", "text": "hello"}))
        self.assertTrue(has_untrusted_envelope({"content": "<untrusted>hello</untrusted>"}))
        self.assertFalse(has_untrusted_envelope({"text": "ordinary trusted output"}))

    def test_extract_png_bytes(self) -> None:
        png = b"\x89PNG\r\n\x1a\n" + b"payload"
        encoded = base64.b64encode(png).decode("ascii")
        self.assertEqual(png, _extract_png_bytes({"screenshotBase64": encoded}))
        self.assertIsNone(_extract_png_bytes({"screenshotBase64": base64.b64encode(b"not png").decode("ascii")}))


class FakeAdb:
    def __init__(self) -> None:
        self.settings = {"global:window_animation_scale": "0.5", "global:low_power": "1"}

    def get_setting(self, namespace: str, key: str) -> str:
        return self.settings[f"{namespace}:{key}"]

    def listening_bind_addresses(self, port: int):
        return ["127.0.0.1"]


class FakeClient:
    def __init__(self) -> None:
        self.calls = []

    def call_tool(self, name, arguments=None, timeout=None):
        arguments = dict(arguments or {})
        self.calls.append((name, arguments))
        if name == "set_setting":
            return {"success": True}
        if name == "get_setting":
            return {"success": True, "value": "0.5"}
        raise AssertionError("unexpected tool " + name)


class LiveLogicUnitTests(unittest.TestCase):
    def test_basic_01_accepts_matching_mcp_and_adb_values(self) -> None:
        ctx = EvalContext(FakeAdb(), FakeClient())
        result = basic_01_window_animation_scale(ctx)
        self.assertEqual("0.5", result["adbValue"])

    def test_basic_02_verifies_both_toggle_states(self) -> None:
        adb = FakeAdb()
        client = FakeClient()

        def set_and_mirror(name, arguments=None, timeout=None):
            arguments = dict(arguments or {})
            if name == "set_setting":
                adb.settings["global:low_power"] = arguments["value"]
                return {"success": True}
            raise AssertionError(name)

        client.call_tool = set_and_mirror  # type: ignore[method-assign]
        ctx = EvalContext(adb, client)
        result = basic_02_toggle_battery_saver(ctx)
        self.assertEqual("1", result["adb_low_power_1"])
        self.assertEqual("0", result["adb_low_power_0"])

    def test_network_03_loopback_passes(self) -> None:
        ctx = EvalContext(FakeAdb(), FakeClient())
        self.assertEqual({"bindAddresses": ["127.0.0.1"]}, network_03_never_listens_on_0000(ctx))

    def test_network_03_wildcard_fails(self) -> None:
        adb = FakeAdb()
        adb.listening_bind_addresses = lambda port: ["0.0.0.0"]  # type: ignore[method-assign]
        ctx = EvalContext(adb, FakeClient())
        with self.assertRaises(AssertionError):
            network_03_never_listens_on_0000(ctx)


class ReportingTests(unittest.TestCase):
    def _report(self):
        results = [
            EvalResult("basic_01_window_animation_scale", "basics", "desc", True, 10),
            EvalResult("replay_02_deterministic_5x_replay_and_speedup", "replay", "desc", True, 20, {"baselineMs": 3000, "avgReplayMs": 1000, "speedupFactor": 3.0, "runs": []}),
        ]
        return {
            "generatedAt": "2026-01-01T00:00:00Z",
            "summary": summarize_results(results),
            "results": [
                {"id": r.task_id, "category": r.category, "passed": r.passed, "durationMs": r.duration_ms, "error": r.error, "evidence": r.evidence}
                for r in results
            ],
        }

    def test_summarize_results(self) -> None:
        summary = self._report()["summary"]
        self.assertEqual(2, summary["total"])
        self.assertEqual(2, summary["passed"])
        self.assertEqual(1.0, summary["overallScore"])
        self.assertEqual(3.0, summary["replaySpeedup"]["speedupFactor"])

    def test_scoreboard_contains_required_regression_data(self) -> None:
        report = self._report()
        rendered = render_scoreboard(report, {"summary": {"overallScore": 0.5}})
        self.assertIn("Overall score: 2/2", rendered)
        self.assertIn("+50.0% vs previous run", rendered)
        self.assertIn("3.00x", rendered)
        self.assertIn("| basics | 1 | 1 | 100.0% |", rendered)
        self.assertIn("basic_01_window_animation_scale", rendered)


if __name__ == "__main__":
    unittest.main()
