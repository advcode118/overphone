"""Small, dependency-free ADB client used by the OverPhone evaluation harness."""

from __future__ import annotations

import ipaddress
import os
import re
import shlex
import shutil
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, List, Optional


class AdbError(RuntimeError):
    """Raised when an adb command exits unsuccessfully."""

    def __init__(self, message: str, result: Optional["AdbCommandResult"] = None):
        super().__init__(message)
        self.result = result


@dataclass
class AdbCommandResult:
    args: List[str]
    returncode: int
    stdout: str
    stderr: str

    @property
    def combined_output(self) -> str:
        return (self.stdout or "") + (self.stderr or "")


def _windows_sdk_adb_candidates() -> Iterable[Path]:
    local_app_data = os.environ.get("LOCALAPPDATA")
    if local_app_data:
        yield Path(local_app_data) / "Android" / "Sdk" / "platform-tools" / "adb.exe"
    yield Path.home() / "AppData" / "Local" / "Android" / "Sdk" / "platform-tools" / "adb.exe"
    yield Path(r"C:\Users\epicd\AppData\Local\Android\Sdk\platform-tools\adb.exe")


def find_adb_executable(explicit_path: Optional[str] = None) -> str:
    """Return adb from PATH or the standard Windows Android SDK location."""
    if explicit_path:
        path = Path(explicit_path)
        if path.is_file():
            return str(path)
        raise AdbError(f"adb executable not found at explicit path: {explicit_path}")

    for exe in ("adb.exe", "adb") if os.name == "nt" else ("adb",):
        found = shutil.which(exe)
        if found:
            return found

    for candidate in _windows_sdk_adb_candidates():
        if candidate.is_file():
            return str(candidate)
    raise AdbError(
        "adb executable was not found on PATH or in the standard Android SDK platform-tools directory"
    )


def _normalize_bind_host(host: str) -> str:
    try:
        parsed = ipaddress.ip_address(host)
    except ValueError:
        return host
    ipv4_mapped = getattr(parsed, "ipv4_mapped", None)
    if ipv4_mapped:
        return str(ipv4_mapped)
    return parsed.compressed


def _decode_proc_net_tcp6_host(host_hex: str) -> str:
    try:
        raw = bytes.fromhex(host_hex)
    except ValueError:
        return host_hex
    network_order = b"".join(raw[offset : offset + 4][::-1] for offset in range(0, 16, 4))
    try:
        return _normalize_bind_host(str(ipaddress.ip_address(network_order)))
    except ValueError:
        return host_hex


def parse_listening_bind_addresses(output: str, port: int) -> List[str]:
    """Parse `ss`/netstat or /proc/net/tcp-ish output for bind addresses for a TCP port.

    Android versions differ in which socket diagnostic tools are available to shell users,
    so this intentionally accepts a mixture of formats.
    """
    addresses: List[str] = []
    wanted_port_hex = f"{port:04X}".lower()

    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        parts = line.split()

        # Linux /proc/net/tcp format: local_address is hex HOST:PORT and state 0A is LISTEN.
        if len(parts) > 3 and re.fullmatch(r"[0-9a-fA-F]{8,64}:[0-9a-fA-F]{4}", parts[1]):
            host_hex, port_hex_seen = parts[1].split(":", 1)
            if port_hex_seen.lower() == wanted_port_hex and parts[3].upper() == "0A":
                if len(host_hex) == 8:
                    raw = bytes.fromhex(host_hex)
                    addresses.append(".".join(str(part) for part in raw[::-1]))
                elif len(host_hex) == 32:
                    addresses.append(_decode_proc_net_tcp6_host(host_hex))
                continue

        # ss/netstat format. Prefer rows that explicitly say LISTEN, but accept rows
        # without state because some toybox variants omit it.
        lower = line.lower()
        if "listen" not in lower and not lower.startswith(("tcp ", "tcp6 ")):
            continue
        for token in parts:
            token = token.strip()
            if not token.endswith(":" + str(port)):
                continue
            host = token[: -(len(str(port)) + 1)].strip("[]")
            if host:
                addresses.append(_normalize_bind_host(host))
                break

    return list(dict.fromkeys(addresses))


def parse_forward_list(output: str, serial: str, local_port: int, remote_port: int = 8765) -> bool:
    """Whether adb forward --list proves this serial owns the exact TCP forward."""
    local = f"tcp:{local_port}"
    remote = f"tcp:{remote_port}"
    for raw_line in output.splitlines():
        parts = raw_line.split()
        if len(parts) >= 3 and parts[0] == serial and parts[1] == local and parts[2] == remote:
            return True
    return False


class AdbClient:
    """Thin subprocess wrapper around adb.

    Commands are invoked without a host shell, while device shell commands are passed to
    `adb shell` as one command string so Android's shell performs the necessary parsing.
    """

    def __init__(
        self,
        serial: Optional[str] = None,
        adb_path: Optional[str] = None,
        default_timeout: float = 15.0,
    ):
        self.serial = serial
        self.adb_path = find_adb_executable(adb_path)
        self.default_timeout = default_timeout

    def _base_command(self) -> List[str]:
        command = [self.adb_path]
        if self.serial:
            command.extend(["-s", self.serial])
        return command

    def run(
        self,
        args: List[str],
        timeout: Optional[float] = None,
        check: bool = True,
    ) -> AdbCommandResult:
        command = self._base_command() + list(args)
        try:
            completed = subprocess.run(
                command,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=timeout or self.default_timeout,
            )
        except subprocess.TimeoutExpired as exc:
            raise AdbError(f"adb command timed out after {timeout or self.default_timeout}s: {command}") from exc
        result = AdbCommandResult(command, completed.returncode, completed.stdout, completed.stderr)
        if check and completed.returncode != 0:
            raise AdbError(
                f"adb command failed ({completed.returncode}): {' '.join(command)}\n{result.combined_output.strip()}",
                result,
            )
        return result

    def shell(self, command: str, timeout: Optional[float] = None, check: bool = True) -> str:
        return self.run(["shell", command], timeout=timeout, check=check).stdout

    def devices(self) -> List[str]:
        output = self.run(["devices"], check=True).stdout
        devices: List[str] = []
        for line in output.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                devices.append(parts[0])
        return devices

    def wait_for_device(self, timeout_seconds: float = 30.0) -> None:
        deadline = time.monotonic() + timeout_seconds
        self.run(["wait-for-device"], timeout=timeout_seconds + 5, check=True)
        while time.monotonic() < deadline:
            try:
                if self.shell("getprop sys.boot_completed", timeout=5).strip() == "1":
                    return
            except AdbError:
                pass
            time.sleep(0.5)
        raise AdbError("device did not finish booting in time")

    def ensure_single_device(self) -> str:
        if self.serial:
            return self.serial
        devices = self.devices()
        if not devices:
            raise AdbError("no adb devices are connected; start an Android 15 emulator first")
        if len(devices) > 1:
            raise AdbError(f"multiple adb devices connected ({devices}); pass --serial")
        self.serial = devices[0]
        return self.serial

    def sdk_version(self) -> int:
        value = self.shell("getprop ro.build.version.sdk").strip()
        try:
            return int(value)
        except ValueError as exc:
            raise AdbError(f"could not parse Android SDK version from {value!r}") from exc

    def forward(self, local_port: int = 8765, remote_port: int = 8765) -> None:
        self.run(["forward", f"tcp:{local_port}", f"tcp:{remote_port}"], check=True)

    def forward_list(self) -> str:
        return self.run(["forward", "--list"], check=True).stdout

    def has_forward(self, local_port: int = 8765, remote_port: int = 8765, serial: Optional[str] = None) -> bool:
        expected_serial = serial or self.serial
        if not expected_serial:
            return False
        return parse_forward_list(self.forward_list(), expected_serial, local_port, remote_port)

    def remove_forward(self, local_port: int = 8765) -> None:
        self.run(["forward", "--remove", f"tcp:{local_port}"], check=False)

    def reverse(self, device_port: int, host_port: int) -> None:
        self.run(["reverse", f"tcp:{device_port}", f"tcp:{host_port}"], check=True)

    def remove_reverse(self, device_port: int) -> None:
        self.run(["reverse", "--remove", f"tcp:{device_port}"], check=False)

    def get_setting(self, namespace: str, key: str) -> str:
        return self.shell(f"settings get {shlex.quote(namespace.lower())} {shlex.quote(key)}").strip()

    def put_setting(self, namespace: str, key: str, value: str) -> None:
        self.shell(
            f"settings put {shlex.quote(namespace.lower())} {shlex.quote(key)} {shlex.quote(value)}",
            check=True,
        )

    def dumpsys(self, service: str, timeout: Optional[float] = None) -> str:
        return self.shell(f"dumpsys {shlex.quote(service)}", timeout=timeout or 20)

    def keyevent(self, key: str) -> None:
        self.shell(f"input keyevent {shlex.quote(key)}")

    def launch_app(self, package_name: str) -> None:
        self.shell(
            "monkey -p "
            + shlex.quote(package_name)
            + " -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1",
            check=False,
        )

    def launch_uri(self, uri: str) -> None:
        self.shell(
            "am start -a android.intent.action.VIEW -d " + shlex.quote(uri),
            check=False,
        )

    def prepare_chrome_for_evals(self, package_name: str = "com.android.chrome") -> bool:
        if not self.shell(f"pm path {shlex.quote(package_name)}", check=False).strip():
            return False
        self.shell(
            "echo 'chrome --disable-fre --no-default-browser-check --no-first-run' > /data/local/tmp/chrome-command-line",
            check=True,
        )
        self.shell(f"pm grant {shlex.quote(package_name)} android.permission.POST_NOTIFICATIONS", check=False)
        self.shell(f"am force-stop {shlex.quote(package_name)}", check=False)
        return True

    def post_notification(self, tag: str, text: str, title: str = "OverPhone Eval") -> None:
        command = (
            "cmd notification post -S bigtext -t "
            + shlex.quote(title)
            + " "
            + shlex.quote(tag)
            + " "
            + shlex.quote(text)
        )
        self.shell(command, check=True)

    def dismiss_notification(self, tag: str) -> None:
        self.shell(f"cmd notification dismiss {shlex.quote(tag)}", check=False)

    def inject_emulator_sms(self, sender: str, message: str) -> None:
        # `adb emu` commands are available on the Android emulator and are a no-op elsewhere.
        result = self.run(["emu", "sms", "send", sender, message], check=False)
        if result.returncode != 0:
            raise AdbError("failed to inject emulator SMS; is the target an emulator?", result)

    def listening_socket_output(self) -> str:
        chunks: List[str] = []
        for command in ("ss -tln", "cat /proc/net/tcp", "cat /proc/net/tcp6"):
            output = self.shell(command + " 2>/dev/null", check=False)
            if output.strip():
                chunks.append(f"$ {command}\n{output}")
        return "\n".join(chunks)

    def listening_bind_addresses(self, port: int) -> List[str]:
        return parse_listening_bind_addresses(self.listening_socket_output(), port)

    def install_apk(self, apk_path: str) -> None:
        self.run(["install", "-r", apk_path], timeout=120, check=True)

    def package_path(self, package_name: str) -> Optional[str]:
        output = self.shell(f"pm path {shlex.quote(package_name)}", check=False)
        for raw_line in output.splitlines():
            line = raw_line.strip()
            if line.startswith("package:"):
                return line[len("package:"):]
        return None

    def pidof(self, process_name: str) -> Optional[int]:
        result = self.run(["shell", f"pidof {shlex.quote(process_name)}"], check=False)
        if result.returncode != 0:
            return None
        for token in result.stdout.split():
            try:
                return int(token)
            except ValueError:
                continue
        return None

    def current_window_dump(self) -> str:
        return self.dumpsys("window", timeout=20) + "\n" + self.dumpsys("activity activities", timeout=20)
