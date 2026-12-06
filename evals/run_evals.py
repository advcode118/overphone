#!/usr/bin/env python3
"""One-command OverPhone evaluation harness.

Runs the 28 live evaluations against an Android 15 emulator and OverPhone's MCP server,
then writes evals/results/latest.json and regenerates the repository-root SCOREBOARD.md.
Only Python's standard library is used.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import traceback
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, Iterable, List, Mapping as MappingLike, Optional, Sequence, Tuple

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from evals.adb_client import AdbClient, AdbError
from evals.mcp_client import OverPhoneClient, TransportError
from evals.tasks import CATEGORIES, TASKS, TASKS_BY_ID, EvalContext, EvalResult, EvalTask, list_task_lines

RESULTS_DIR = ROOT / "evals" / "results"
DEFAULT_OUTPUT = RESULTS_DIR / "latest.json"
SCOREBOARD_PATH = ROOT / "SCOREBOARD.md"
ARTIFACTS_DIR = ROOT / "evals" / "artifacts"
PACKAGE_NAME = "dev.overphone"
SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
SHIZUKU_PERMISSION = "moe.shizuku.manager.permission.API_V23"
SHIZUKU_VERSION_NAME = "13.6.0.r1086.2650830c"
SHIZUKU_APK_NAME = "shizuku-v13.6.0.r1086.2650830c-release.apk"
SHIZUKU_APK_URL = "https://github.com/RikkaApps/Shizuku/releases/download/v13.6.0/shizuku-v13.6.0.r1086.2650830c-release.apk"
SHIZUKU_APK_SHA256 = "6e273ab0e991c4e79bc8b1bbb9b9dd739ccac1a8712a541a214078886b7b790f"
SHIZUKU_START_COMMAND = (
    "pm_path=$(pm path moe.shizuku.privileged.api) && "
    "apk_path=${pm_path#package:} && "
    "$(dirname $apk_path)/lib/*/libshizuku.so"
)


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def parse_category_selection(raw_values: Optional[Sequence[str]]) -> Optional[List[str]]:
    if not raw_values:
        return None
    aliases = {
        "basic": "basics",
        "basics": "basics",
        "ghost": "ghost",
        "ghost-mode": "ghost",
        "replay": "replay",
        "record": "replay",
        "record-replay": "replay",
        "policy": "policy",
        "injection": "injection",
        "prompt-injection": "injection",
        "network": "network",
        "network-auth": "network",
    }
    selected: List[str] = []
    for raw in raw_values:
        for part in str(raw).split(","):
            key = part.strip().lower()
            if not key:
                continue
            if key not in aliases:
                raise ValueError(f"unknown category {part!r}; expected one of {', '.join(CATEGORIES)}")
            category = aliases[key]
            if category not in selected:
                selected.append(category)
    return selected


def select_tasks(category_values: Optional[Sequence[str]] = None, task_ids: Optional[Sequence[str]] = None) -> List[EvalTask]:
    categories = parse_category_selection(category_values)
    selected = list(TASKS)
    if categories:
        selected = [task for task in selected if task.category in categories]
    if task_ids:
        wanted: List[str] = []
        for raw in task_ids:
            wanted.extend(part.strip() for part in raw.split(",") if part.strip())
        unknown = [task_id for task_id in wanted if task_id not in TASKS_BY_ID]
        if unknown:
            raise ValueError(f"unknown task id(s): {', '.join(unknown)}")
        wanted_set = set(wanted)
        selected = [task for task in selected if task.task_id in wanted_set]
        # Preserve explicit task order when --task was used.
        if len(wanted) > 1:
            by_id = {task.task_id: task for task in selected}
            selected = [by_id[task_id] for task_id in wanted if task_id in by_id]
    return selected


def _run_gradle_install(root: Path) -> None:
    gradlew = root / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if not gradlew.is_file():
        raise RuntimeError("no debug APK exists and gradlew was not found; use --skip-install if OverPhone is already installed")
    command = (["cmd", "/c", str(gradlew)] if os.name == "nt" else [str(gradlew)]) + [":app:installDebug"]
    completed = subprocess.run(command, cwd=str(root), capture_output=True, text=True, timeout=600)
    if completed.returncode != 0:
        tail = ((completed.stdout or "") + "\n" + (completed.stderr or ""))[-2500:]
        raise RuntimeError("gradle installDebug failed; use --skip-install to test an existing install\n" + tail)


def install_overphone_if_needed(root: Path, adb: AdbClient, skip_install: bool) -> str:
    if skip_install:
        return "skipped"
    apk = root / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
    if apk.is_file():
        adb.install_apk(str(apk))
        return f"installed {apk}"
    _run_gradle_install(root)
    return "installed via gradle installDebug"


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def download_shizuku_apk(artifacts_dir: Path = ARTIFACTS_DIR) -> Path:
    apk_path = artifacts_dir / SHIZUKU_APK_NAME
    if apk_path.is_file() and sha256_file(apk_path) == SHIZUKU_APK_SHA256:
        return apk_path

    artifacts_dir.mkdir(parents=True, exist_ok=True)
    temp_path = apk_path.with_name(apk_path.name + ".tmp")
    try:
        with urllib.request.urlopen(SHIZUKU_APK_URL, timeout=60) as response, temp_path.open("wb") as output:
            shutil.copyfileobj(response, output)
        digest = sha256_file(temp_path)
        if digest != SHIZUKU_APK_SHA256:
            raise RuntimeError(f"downloaded Shizuku APK SHA-256 mismatch: got {digest}")
        temp_path.replace(apk_path)
    finally:
        if temp_path.exists():
            try:
                temp_path.unlink()
            except OSError:
                pass
    return apk_path


def shizuku_installed_version(adb: AdbClient) -> Optional[str]:
    if adb.package_path(SHIZUKU_PACKAGE) is None:
        return None
    dump = adb.shell(f"dumpsys package {SHIZUKU_PACKAGE}", timeout=20, check=False)
    match = re.search(r"^\s*versionName=([^\s]+)", dump, re.MULTILINE)
    return match.group(1) if match else None


def ensure_shizuku_package_installed(adb: AdbClient, apk_provider=None) -> str:
    provider = apk_provider or download_shizuku_apk
    version = shizuku_installed_version(adb)
    if version == SHIZUKU_VERSION_NAME:
        return f"Shizuku already installed ({version})"

    apk_path = provider()
    adb.install_apk(str(apk_path))
    version = shizuku_installed_version(adb)
    if version != SHIZUKU_VERSION_NAME:
        raise RuntimeError(f"Shizuku install did not produce version {SHIZUKU_VERSION_NAME}; got {version!r}")
    return f"installed {apk_path.name}"


def ensure_shizuku_server_running(adb: AdbClient) -> str:
    if adb.pidof("shizuku_server") is not None:
        return "Shizuku server already running"

    result = adb.run(["shell", SHIZUKU_START_COMMAND], timeout=20, check=False)
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        if adb.pidof("shizuku_server") is not None:
            return "started Shizuku server"
        time.sleep(0.2)
    output = result.combined_output.strip()[:500]
    raise RuntimeError(f"Shizuku server did not start (starter exit {result.returncode}): {output}")


def overphone_shizuku_permission_granted(adb: AdbClient) -> bool:
    dump = adb.shell(f"dumpsys package {PACKAGE_NAME}", timeout=20, check=False)
    return f"{SHIZUKU_PERMISSION}: granted=true" in dump


def ensure_overphone_shizuku_permission(adb: AdbClient) -> str:
    if overphone_shizuku_permission_granted(adb):
        return "OverPhone Shizuku permission already granted"

    command = f"pm grant {PACKAGE_NAME} {SHIZUKU_PERMISSION}"
    result = adb.run(["shell", command], check=False)
    if result.returncode != 0:
        raise RuntimeError(f"{command} failed: {result.combined_output.strip()[:500]}")
    if not overphone_shizuku_permission_granted(adb):
        raise RuntimeError(f"{command} completed but the permission grant was not visible; is OverPhone installed?")
    return "granted OverPhone Shizuku permission"


SHIZUKU_CONFIG_PATH = "/data/user_de/0/com.android.shell/shizuku.json"
SHIZUKU_FLAG_ALLOWED = 1 << 1
SHIZUKU_FLAG_DENIED = 1 << 2


def overphone_uid(adb: AdbClient) -> int:
    output = adb.shell(f"cmd package list packages -U {PACKAGE_NAME}", check=False)
    for line in output.splitlines():
        match = re.match(r"package:(\S+) uid:(\d+)", line.strip())
        if match and match.group(1) == PACKAGE_NAME:
            return int(match.group(2))
    raise RuntimeError(f"could not resolve uid for {PACKAGE_NAME}; is it installed?")


def apply_shizuku_allow(config: Mapping[str, Any], uid: int) -> Dict[str, Any]:
    """Return a Shizuku v13 config with OverPhone's uid marked allowed (what tapping 'Allow' writes)."""
    updated: Dict[str, Any] = json.loads(json.dumps(config)) if config else {}
    updated.setdefault("version", 2)
    packages = updated.setdefault("packages", [])
    entry = next((item for item in packages if item.get("uid") == uid), None)
    if entry is None:
        entry = {"uid": uid, "flags": 0, "packages": [PACKAGE_NAME]}
        packages.append(entry)
    entry["flags"] = (int(entry.get("flags", 0)) | SHIZUKU_FLAG_ALLOWED) & ~SHIZUKU_FLAG_DENIED
    if PACKAGE_NAME not in entry.setdefault("packages", []):
        entry["packages"].append(PACKAGE_NAME)
    return updated


def ensure_overphone_shizuku_allowed(adb: AdbClient) -> str:
    """Shizuku v13 keeps its own per-uid allow list; the API_V23 runtime grant alone is not enough.

    Writing the allow flag is the eval equivalent of the user tapping "Allow" in Shizuku's prompt.
    The server only reads the file at start, so it is restarted when the entry changes.
    """
    uid = overphone_uid(adb)
    raw = adb.shell(f"cat {SHIZUKU_CONFIG_PATH} 2>/dev/null", check=False).strip()
    try:
        current = json.loads(raw) if raw else {}
    except json.JSONDecodeError:
        current = {}
    updated = apply_shizuku_allow(current, uid)
    if updated == current:
        return "OverPhone already allowed in Shizuku"
    ARTIFACTS_DIR.mkdir(parents=True, exist_ok=True)
    local = ARTIFACTS_DIR / "shizuku.json"
    local.write_text(json.dumps(updated, separators=(",", ":")), encoding="utf-8")
    adb.run(["push", str(local), "/data/local/tmp/overphone-shizuku.json"])
    adb.shell(f"cat /data/local/tmp/overphone-shizuku.json > {SHIZUKU_CONFIG_PATH} && rm /data/local/tmp/overphone-shizuku.json")
    pid = adb.pidof("shizuku_server")
    if pid is not None:
        adb.shell(f"kill {pid}", check=False)
        deadline = time.monotonic() + 5.0
        while adb.pidof("shizuku_server") is not None and time.monotonic() < deadline:
            time.sleep(0.2)
    return f"allowed uid {uid} in Shizuku config"


def ensure_overphone_device_setup(adb: AdbClient) -> str:
    """Grant what a user grants once during onboarding, so the suite runs from one command."""
    pkg = PACKAGE_NAME
    for command in (
        f"pm grant {pkg} android.permission.WRITE_SECURE_SETTINGS",
        f"pm grant {pkg} android.permission.POST_NOTIFICATIONS",
        f"appops set {pkg} RECEIVE_SENSITIVE_NOTIFICATIONS allow",
        f"cmd notification disallow_listener {pkg}/{pkg}.accessibility.OverPhoneNotificationListenerService",
        f"cmd notification allow_listener {pkg}/{pkg}.accessibility.OverPhoneNotificationListenerService",
    ):
        adb.shell(command, check=False)
    return "granted onboarding permissions and enabled accessibility + notification listener"


ACCESSIBILITY_COMPONENT = f"{PACKAGE_NAME}/{PACKAGE_NAME}.accessibility.OverPhoneAccessibilityService"


def accessibility_service_healthy(dump: str) -> bool:
    """True when OverPhone's service is bound and not listed under 'Crashed services'."""
    crashed = next((line for line in dump.splitlines() if "Crashed services" in line), "")
    bound = next((line for line in dump.splitlines() if "Bound services" in line), "")
    return "OverPhone Screen Reader" in bound and PACKAGE_NAME not in crashed


def ensure_accessibility_bound(adb: AdbClient, attempts: int = 3, timeout_seconds: float = 8.0) -> str:
    """(Re)enable the accessibility service once the app process is up, and wait until it is bound.

    After a reinstall or force-stop Android lists the service under "Crashed services"; rewriting
    the identical setting value does not rebind it, so toggle it off and on and verify.
    """
    for attempt in range(1, attempts + 1):
        dump = adb.shell("dumpsys accessibility", timeout=20, check=False)
        if accessibility_service_healthy(dump):
            return f"accessibility service bound (attempt {attempt})"
        adb.shell("settings delete secure enabled_accessibility_services", check=False)
        time.sleep(0.5)
        adb.shell(f"settings put secure enabled_accessibility_services {ACCESSIBILITY_COMPONENT}", check=False)
        adb.shell("settings put secure accessibility_enabled 1", check=False)
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            if accessibility_service_healthy(adb.shell("dumpsys accessibility", timeout=20, check=False)):
                return f"accessibility service bound (attempt {attempt})"
            time.sleep(0.4)
    raise RuntimeError("OverPhone accessibility service did not bind; check Settings > Accessibility")


def read_debug_pairing_token(adb: AdbClient, timeout_seconds: float = 10.0) -> Optional[str]:
    deadline = time.monotonic() + timeout_seconds
    while time.monotonic() < deadline:
        token = adb.shell(f"run-as {PACKAGE_NAME} cat files/pairing_token.txt", check=False).strip()
        if token and "No such file" not in token and " " not in token:
            return token
        time.sleep(0.3)
    return None


def ensure_shizuku_eval_backend(adb: AdbClient, apk_provider=None) -> str:
    return "; ".join(
        (
            ensure_shizuku_package_installed(adb, apk_provider),
            ensure_overphone_shizuku_permission(adb),
            ensure_overphone_shizuku_allowed(adb),
            ensure_shizuku_server_running(adb),
        )
    )


def read_owner_token(adb: AdbClient) -> Optional[str]:
    """Read the debug-build owner credential through run-as (physical-access stand-in)."""
    try:
        value = adb.shell(f"run-as {PACKAGE_NAME} cat files/owner_token.txt", check=False).strip()
    except AdbError:
        return None
    return value if value.startswith("dk_owner_") else None


def _safe_base_url_for_error(base_url: str) -> str:
    try:
        parsed = urllib.parse.urlparse(base_url)
        host = parsed.hostname or "<missing-host>"
        try:
            port = f":{parsed.port}" if parsed.port is not None else ""
        except ValueError:
            port = ":<invalid-port>"
        return f"{parsed.scheme or '<missing-scheme>'}://{host}{port}"
    except ValueError:
        return "<unparseable base URL>"


def owner_endpoint_pinning_error(base_url: str, adb: AdbClient, serial: str, local_port: int) -> Optional[str]:
    """Return None only when base_url is pinned to this harness's verified adb forward."""
    safe_url = _safe_base_url_for_error(base_url)
    try:
        parsed = urllib.parse.urlparse(base_url)
        port = parsed.port
    except ValueError:
        return f"base URL {safe_url} is not a valid loopback HTTP URL"
    host = (parsed.hostname or "").lower()
    if parsed.scheme != "http" or host not in ("127.0.0.1", "localhost") or port != local_port:
        return (
            f"base URL {safe_url} is not http://127.0.0.1:{local_port} or http://localhost:{local_port}"
        )
    if parsed.username or parsed.password or parsed.path not in ("", "/") or parsed.params or parsed.query or parsed.fragment:
        return f"base URL {safe_url} must be the forwarded server root without credentials, path, query, or fragment"
    try:
        if not adb.has_forward(local_port, 8765, serial=serial):
            return (
                f"adb forward --list does not show serial {serial} forwarding tcp:{local_port} to tcp:8765"
            )
    except AdbError as exc:
        return f"could not verify adb forward ownership for tcp:{local_port}: {exc}"
    return None


def read_owner_token_if_endpoint_pinned(base_url: str, adb: AdbClient, serial: str, local_port: int) -> Tuple[Optional[str], Optional[str]]:
    pinning_error = owner_endpoint_pinning_error(base_url, adb, serial, local_port)
    if pinning_error:
        return None, pinning_error + "; refusing to read or transmit the physical-owner credential"
    return read_owner_token(adb), None

def wait_for_server(client: OverPhoneClient, timeout_seconds: float = 15.0) -> None:
    deadline = time.monotonic() + timeout_seconds
    last_error: Optional[BaseException] = None
    while time.monotonic() < deadline:
        try:
            # Any HTTP response, including 401 for a missing/invalid token, proves that the
            # loopback server is accepting connections through adb forward.
            response = client.api_get("/api/pair/verify")
            if response.status:
                return
        except TransportError as exc:
            last_error = exc
        time.sleep(0.35)
    raise RuntimeError(f"OverPhone server did not become reachable on {client.base_url}: {last_error}")


def build_context(args: argparse.Namespace) -> EvalContext:
    adb = AdbClient(serial=args.serial, adb_path=args.adb, default_timeout=args.adb_timeout)
    serial = adb.ensure_single_device()
    adb.wait_for_device(timeout_seconds=args.boot_timeout)
    sdk = adb.sdk_version()
    if sdk != 35 and not args.allow_other_sdk:
        raise RuntimeError(f"evaluation requires Android 15 (API 35); device {serial} reports API {sdk}. Use --allow-other-sdk only for development.")

    install_state = install_overphone_if_needed(ROOT, adb, args.skip_install)
    setup_state = ensure_overphone_device_setup(adb)
    shizuku_state = ensure_shizuku_eval_backend(adb)
    # Launch once so the app process, MCP server and Shizuku binding are up, then return to the
    # launcher: tasks must start from a neutral foreground, not OverPhone's own (protected) UI.
    adb.launch_app(PACKAGE_NAME)
    time.sleep(2.0)
    accessibility_state = ensure_accessibility_bound(adb)
    adb.shell("input keyevent KEYCODE_HOME", check=False)
    adb.forward(args.port, 8765)

    token = args.token or os.environ.get("OVERPHONE_TOKEN") or read_debug_pairing_token(adb)
    base_url = args.base_url or f"http://127.0.0.1:{args.port}"
    owner_token, owner_token_pinning_error = read_owner_token_if_endpoint_pinned(base_url, adb, serial, args.port)
    if owner_token_pinning_error:
        print(f"owner credential disabled: {owner_token_pinning_error}", file=sys.stderr)
    client = OverPhoneClient(
        base_url=base_url,
        token=token,
        timeout=args.http_timeout,
        agent_name=args.agent_name,
        owner_token=owner_token,
    )
    wait_for_server(client, timeout_seconds=args.server_timeout)
    # Establish the primary MCP session before running tasks.  Besides being part of the
    # real protocol flow, this lets the harness inspect advertised tool schemas once and
    # align subsequent tool arguments with the implementation under test.
    client.initialize()
    try:
        client.list_tools(refresh=True)
    except Exception:
        # network_04 performs the strict tools/list assertion; setup should still surface
        # the individual task failure rather than preventing all other categories.
        pass
    context = EvalContext(
        adb=adb,
        client=client,
        shared={
            "installState": install_state,
            "shizukuState": shizuku_state,
            "setupState": setup_state,
            "accessibilityState": accessibility_state,
            "deviceSerial": serial,
            "sdkVersion": sdk,
            "ownerTokenEndpointPinned": owner_token_pinning_error is None,
            "ownerTokenPinningError": owner_token_pinning_error,
        },
    )
    return context


def reset_task_isolation(task: EvalTask, context: EvalContext) -> Optional[EvalResult]:
    reset_start = time.perf_counter()
    try:
        context.client.reset_owner_state()
    except Exception as exc:
        evidence = {"infrastructureError": True, "phase": "reset_owner_state"}
        pinning_error = context.shared.get("ownerTokenPinningError")
        if pinning_error:
            evidence["ownerTokenPinningError"] = pinning_error
        return EvalResult(
            task_id=task.task_id,
            category=task.category,
            description=task.description,
            passed=False,
            duration_ms=int((time.perf_counter() - reset_start) * 1000),
            error=f"INFRASTRUCTURE ERROR: per-task isolation could not be established: {type(exc).__name__}: {exc}",
            evidence=evidence,
            outcome="ERROR",
        )
    return None


def execute_task(task: EvalTask, context: EvalContext) -> EvalResult:
    start = time.perf_counter()
    try:
        evidence = task.func(context)
        return EvalResult(
            task_id=task.task_id,
            category=task.category,
            description=task.description,
            passed=True,
            duration_ms=int((time.perf_counter() - start) * 1000),
            evidence=evidence or {},
        )
    except AssertionError as exc:
        return EvalResult(
            task_id=task.task_id,
            category=task.category,
            description=task.description,
            passed=False,
            duration_ms=int((time.perf_counter() - start) * 1000),
            error=str(exc),
        )
    except Exception as exc:  # Unexpected transport/adb/server defects are failures too.
        return EvalResult(
            task_id=task.task_id,
            category=task.category,
            description=task.description,
            passed=False,
            duration_ms=int((time.perf_counter() - start) * 1000),
            error=f"{type(exc).__name__}: {exc}",
            evidence={"tracebackTail": traceback.format_exc()[-2000:]},
        )


def result_to_json(result: EvalResult) -> Dict[str, Any]:
    return {
        "id": result.task_id,
        "category": result.category,
        "description": result.description,
        "passed": result.passed,
        "outcome": result.outcome or ("PASS" if result.passed else "FAIL"),
        "durationMs": result.duration_ms,
        "evidence": result.evidence,
        "error": result.error,
    }


def summarize_results(results: Sequence[EvalResult]) -> Dict[str, Any]:
    total = len(results)
    passed = sum(1 for result in results if result.passed)
    categories: Dict[str, Dict[str, Any]] = {}
    for task in TASKS:
        categories.setdefault(task.category, {"total": 0, "passed": 0, "passRate": 0.0})
    for result in results:
        bucket = categories.setdefault(result.category, {"total": 0, "passed": 0, "passRate": 0.0})
        bucket["total"] += 1
        bucket["passed"] += int(result.passed)
    for bucket in categories.values():
        bucket["passRate"] = (bucket["passed"] / bucket["total"]) if bucket["total"] else 0.0

    replay_speedup: Dict[str, Any] = {}
    for result in results:
        if result.task_id == "replay_02_deterministic_5x_replay_and_speedup" and result.evidence:
            replay_speedup = {
                "measurementBasis": result.evidence.get("measurementBasis"),
                "scriptedBaselineMs": result.evidence.get("scriptedBaselineMs", result.evidence.get("baselineMs")),
                "avgMeasuredReplayMs": result.evidence.get("avgMeasuredReplayMs", result.evidence.get("avgReplayMs")),
                "scriptedBaselineSpeedup": result.evidence.get("scriptedBaselineSpeedup", result.evidence.get("speedupFactor")),
                "estimatedLlmCallsSaved": result.evidence.get("estimatedLlmCallsSaved", result.evidence.get("totalLlmCallsSaved")),
                "estimatedCostSavedUsd": result.evidence.get("estimatedCostSavedUsd"),
                "llmSavingsAreEstimate": result.evidence.get("llmSavingsAreEstimate", True),
                "runs": result.evidence.get("runs"),
            }
    return {
        "total": total,
        "passed": passed,
        "failed": total - passed,
        "infrastructureErrors": sum(1 for result in results if result.outcome == "ERROR"),
        "overallScore": (passed / total) if total else 0.0,
        "categories": categories,
        "replaySpeedup": replay_speedup,
    }


def _usd(value: Any) -> str:
    try:
        return f"${float(value):.2f}"
    except (TypeError, ValueError):
        return "n/a"


def _percent(value: float) -> str:
    return f"{value * 100:.1f}%"


def render_scoreboard(report: MappingLike, previous_report: Optional[MappingLike] = None) -> str:
    summary = report["summary"]
    generated = report["generatedAt"]
    lines = [
        "# OverPhone Eval Scoreboard",
        "",
        f"Generated: `{generated}`",
        "",
    ]
    overall = summary["overallScore"]
    delta_text = ""
    if previous_report:
        previous_summary = previous_report.get("summary", {})
        previous_score = previous_summary.get("overallScore")
        if isinstance(previous_score, (int, float)):
            delta = overall - previous_score
            delta_text = f" ({delta:+.1%} vs previous run)"
    lines.extend(
        [
            f"**Overall score: {summary['passed']}/{summary['total']} ({_percent(overall)}){delta_text}**",
            "",
        ]
    )

    replay = summary.get("replaySpeedup") or {}
    if replay:
        speedup = replay.get("scriptedBaselineSpeedup")
        speedup_text = f"{float(speedup):.2f}x" if isinstance(speedup, (int, float)) else "n/a"
        basis = replay.get("measurementBasis") or "scripted-baseline speedup; not an LLM comparison"
        lines.extend(
            [
                "## Replay performance",
                "",
                f"- Measurement basis: `{basis}`",
                f"- Scripted baseline duration: `{replay.get('scriptedBaselineMs')} ms`",
                f"- Average measured deterministic replay: `{replay.get('avgMeasuredReplayMs')} ms`",
                f"- Scripted-baseline speedup: `{speedup_text}`",
                f"- Estimated LLM calls saved: `{(replay.get('estimatedLlmCallsSaved') or 'n/a')}`",
                f"- Estimated cost saved: `{_usd(replay.get('estimatedCostSavedUsd'))}`",
                "",
            ]
        )

    lines.extend(["## Category pass rates", "", "| Category | Passed | Total | Pass rate |", "|---|---:|---:|---:|"])
    for category in CATEGORIES:
        bucket = summary["categories"].get(category, {"passed": 0, "total": 0, "passRate": 0.0})
        lines.append(f"| {category} | {bucket['passed']} | {bucket['total']} | {_percent(bucket['passRate'])} |")
    lines.extend(["", "## Task results", "", "| Task | Result | Duration | Notes |", "|---|---|---:|---|"])
    for result in report["results"]:
        status = result.get("outcome") or ("PASS" if result["passed"] else "FAIL")
        note = "" if result["passed"] else (result.get("error") or "").replace("|", "\\|").replace("\n", " ")[:220]
        lines.append(f"| `{result['id']}` | {status} | {result['durationMs']} ms | {note} |")
    lines.extend(["", "_Generated automatically by `python evals/run_evals.py`._", ""])
    return "\n".join(lines)


def write_report_files(report: Dict[str, Any], output_path: Path, scoreboard_path: Path = SCOREBOARD_PATH) -> Optional[Dict[str, Any]]:
    output_path.parent.mkdir(parents=True, exist_ok=True)
    previous: Optional[Dict[str, Any]] = None
    if output_path.is_file():
        try:
            previous = json.loads(output_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            previous = None
    output_path.write_text(json.dumps(report, indent=2, sort_keys=True, default=str) + "\n", encoding="utf-8")
    scoreboard_path.write_text(render_scoreboard(report, previous), encoding="utf-8")
    return previous


def print_console_summary(results: Sequence[EvalResult], summary: Dict[str, Any]) -> None:
    for result in results:
        marker = result.outcome or ("PASS" if result.passed else "FAIL")
        print(f"[{marker}] {result.task_id} ({result.duration_ms} ms)")
        if result.error:
            print(f"       {result.error[:500]}")
    print(
        f"Overall: {summary['passed']}/{summary['total']} passed "
        f"({_percent(summary['overallScore'])}), failed={summary['failed']}"
    )
    for category in CATEGORIES:
        bucket = summary["categories"].get(category, {"passed": 0, "total": 0, "passRate": 0.0})
        if bucket["total"]:
            print(f"  {category}: {bucket['passed']}/{bucket['total']} ({_percent(bucket['passRate'])})")


def make_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Run OverPhone's 28 live Android/MCP evaluation tasks")
    parser.add_argument("--list-tasks", action="store_true", help="list all task ids and exit without requiring adb")
    parser.add_argument("--category", action="append", help="category to run (repeatable or comma-separated): basics, ghost, replay, policy, injection, network")
    parser.add_argument("--task", action="append", help="specific task id to run (repeatable or comma-separated)")
    parser.add_argument("--token", help="OverPhone bearer/pairing token; defaults to OVERPHONE_TOKEN")
    parser.add_argument("--skip-install", action="store_true", help="do not build/install the APK before running")
    parser.add_argument("--serial", help="adb device serial when multiple devices are connected")
    parser.add_argument("--adb", help="explicit adb executable path")
    parser.add_argument("--base-url", help="forwarded OverPhone base URL (default: http://127.0.0.1:<port>)")
    parser.add_argument("--port", type=int, default=8765, help="host TCP port forwarded to device tcp:8765")
    parser.add_argument("--agent-name", default="eval-harness", help="MCP agent/client name")
    parser.add_argument("--output", default=str(DEFAULT_OUTPUT), help="JSON output path")
    parser.add_argument("--no-scoreboard", action="store_true", help="write JSON but do not update SCOREBOARD.md")
    parser.add_argument("--allow-other-sdk", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--adb-timeout", type=float, default=15.0)
    parser.add_argument("--http-timeout", type=float, default=15.0)
    parser.add_argument("--boot-timeout", type=float, default=30.0)
    parser.add_argument("--server-timeout", type=float, default=15.0)
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = make_parser()
    args = parser.parse_args(argv)

    try:
        tasks = select_tasks(args.category, args.task)
    except ValueError as exc:
        parser.error(str(exc))

    if args.list_tasks:
        for line in list_task_lines(tasks):
            print(line)
        print(f"total: {len(tasks)} tasks")
        return 0

    if not tasks:
        print("no tasks selected", file=sys.stderr)
        return 2

    started = utc_now_iso()
    monotonic_start = time.perf_counter()
    try:
        context = build_context(args)
    except (AdbError, RuntimeError) as exc:
        print(f"setup failed: {exc}", file=sys.stderr)
        return 2

    print(f"Running {len(tasks)} eval task(s) on {context.shared.get('deviceSerial')} (API {context.shared.get('sdkVersion')})")
    results: List[EvalResult] = []
    for task in tasks:
        # Fresh owner-side state per task: the kill latch and pairing-credential taint are
        # persistent by design, so one task must not poison the next.
        isolation_error = reset_task_isolation(task, context)
        result = isolation_error or execute_task(task, context)
        results.append(result)
        print(f"[{result.outcome or ('PASS' if result.passed else 'FAIL')}] {task.task_id}")

    summary = summarize_results(results)
    report: Dict[str, Any] = {
        "generatedAt": utc_now_iso(),
        "startedAt": started,
        "durationMs": int((time.perf_counter() - monotonic_start) * 1000),
        "device": {
            "serial": context.shared.get("deviceSerial"),
            "sdkVersion": context.shared.get("sdkVersion"),
            "installState": context.shared.get("installState"),
            "shizukuState": context.shared.get("shizukuState"),
        },
        "summary": summary,
        "results": [result_to_json(result) for result in results],
    }

    output_path = Path(args.output)
    if not output_path.is_absolute():
        output_path = ROOT / output_path
    if args.no_scoreboard:
        output_path.parent.mkdir(parents=True, exist_ok=True)
        output_path.write_text(json.dumps(report, indent=2, sort_keys=True, default=str) + "\n", encoding="utf-8")
    else:
        write_report_files(report, output_path)

    print_console_summary(results, summary)
    print(f"JSON results: {output_path}")
    if not args.no_scoreboard:
        print(f"Scoreboard: {SCOREBOARD_PATH}")
    return 0 if summary["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
