<img src="assets/icon.svg" width="64" height="64" alt="">

# OverPhone

OverPhone turns an Android phone into a policy-enforced control plane for AI agents: agents connect over authenticated MCP, read compact accessibility trees and screenshots, act through a Shizuku-backed device bridge, work in separate ghost-mode virtual displays, replay learned skills deterministically, and remain bounded by on-device approvals, session budgets, app allowlists, a tamper-evident audit log, and a one-tap kill switch.

> Renamed from DroidKit to OverPhone to avoid trademark conflicts (iMobie DroidKit, Lucasfilm "Droid").

## What is in the box

- **MCP Streamable HTTP server** on the phone, normally at `http://127.0.0.1:8765/mcp`, plus an authenticated JSON control API.
- **Device control** through Shizuku when available, with a limited shell fallback path for some operations.
- **Screen understanding** from an accessibility service: UI trees, compact diffs, waiting conditions, and screenshots.
- **Ghost mode** virtual displays on Android 14+ so agents can work in the background while the main display stays yours.
- **Trust and policy enforcement** before every tool call, including hard denies, one-tap approvals, injection taint handling, budgets, allowlists, and a kill switch.
- **Record and replay skills** that compile successful tool trajectories into parameterized, selector-based replays with no LLM in the replay path.
- **Multi-client support** for Claude Code, Codex, and OpenCode through the `overphone` laptop CLI.
- **On-device audit and replay UI**, approval inbox, skills browser, settings, and an experimental built-in chat/voice agent.

## Requirements

- Android device or emulator running Android 11 (API 30) or newer.
  - Ghost-mode virtual displays require Android 14 (API 34) or newer. Older or unsupported devices fall back to the main display.
- Shizuku installed and started. Shizuku is the privileged bridge used for reliable input, app launch, screenshot, package, and settings operations.
- ADB platform-tools on the computer used for installation or USB forwarding.
- JDK 17 and an Android SDK installation compatible with the configured compile SDK 37 minor API level 2.
- Node.js 18.17 or newer for the laptop CLI.
- Python 3 for the eval harness. The harness uses only the Python standard library.

## Install and phone setup

### 1. Build and install the APK

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows, use `gradlew.bat assembleDebug` if `./gradlew` is not executable in your shell.

For a single connected device, this is enough. If multiple devices are connected, use `adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk`.

### 2. Start Shizuku

Install Shizuku, start it using the method appropriate for the device (wireless debugging or root), then open OverPhone. Open **Settings**, tap **Grant Shizuku**, and approve OverPhone in Shizuku's authorization prompt. OverPhone binds only after Shizuku reports the grant through its permission-result callback; the dashboard should then report **Shizuku ready** and the control backend as `shizuku`.

Without Shizuku, OverPhone reports `shell_fallback`. That fallback is not equivalent to the privileged bridge; expect input, screenshot, and settings operations to be limited or fail on production devices.

### 3. Grant Android access

Open OverPhone and use **Settings → System bridges**:

1. Enable **OverPhone Screen Reader** in Android Accessibility settings.
2. Enable **OverPhone Notification Bridge** in Android notification listener settings.
3. Allow Android notification permission when prompted or from system app settings. OverPhone uses notifications for the persistent server control and approval actions.
4. Grant microphone permission only if you intend to use the built-in voice agent.

Open OverPhone again and confirm the dashboard shows the MCP server running. The app attempts to start the server automatically when it launches; the dashboard also has Start/Stop controls.

## Pairing and network exposure

OverPhone uses a bearer pairing token for both `/mcp` and `/api/*`.

- The token uses 32 bytes of secure randomness encoded as a `dk_...` URL-safe token and is persisted in app-private storage so paired clients survive app restarts.
- Copy it from the dashboard chip or from **Settings → Network & pairing security**. The settings screen masks it by default.
- Rotate it with **Rotate token** in settings. Over HTTP, `POST /api/token/rotate` requires the owner credential (below); the pairing token cannot rotate itself.
- Rotation writes the replacement atomically before the in-memory token changes. If the write fails, rotation fails and the current token remains authoritative. Rotation invalidates the previous token, so rerun `overphone connect` after rotating because client config files contain the token.
- `/health` is unauthenticated liveness metadata; `/mcp` and `/api/*` require `Authorization: Bearer <token>`. Authorization is attached to the matched routes and is deny-by-default, so encoded or unusual path spellings cannot reach a protected handler without credentials.

### Credentials: pairing, owner, and session tokens

| Credential | Who holds it | What it can do |
|---|---|---|
| Pairing token (`dk_...`) | Paired agents and the CLI | Call tools in a **server-assigned** session under owner-set default limits, trigger the kill switch, read its own sessions' approvals and audit entries (redacted). It cannot pick or widen allowlists/budgets, name another session, resolve approvals, reset the kill switch, rotate tokens, or import/heal skills. |
| Owner token (`dk_owner_...`) | The phone owner. Generated on first launch in app-private storage (`files/owner_token.txt`); never shown in the UI or sent to clients. On-device controls (Approve/Deny, kill reset, settings) act with owner authority. Debuggable builds can read it with `adb shell run-as dev.overphone cat files/owner_token.txt` (the eval harness does this as a physical-access stand-in). | Create restricted sessions (`POST /api/sessions`), resolve approvals, reset the kill switch, rotate the pairing token, import/heal skills, set default session budgets (`/api/security/session-defaults`), clear credential-level taint (`POST /api/security/pairing/clear-restrictions`), and read the device-wide audit log. |
| Session token | Returned by owner `POST /api/sessions` | Pinned to exactly one session with the owner-chosen allowlist/budgets; requests naming any other session are rejected with 403. |

Prompt-injection taint and budget exhaustion carry over to the credential: opening a new MCP session with the same pairing token does not escape them until the owner clears them.

### Default: loopback only

The server binds to `127.0.0.1:8765` by default. With USB or an emulator, ADB forwarding makes that loopback server available to the laptop:

```bash
adb forward tcp:8765 tcp:8765
```

The `overphone connect` command performs this forwarding automatically in ADB mode.

Wildcard binding is deliberately rejected in code. Do not bind to `0.0.0.0`, `::`, or `*`.

### Optional: Tailscale

If the phone is on Tailscale, enable **Tailscale access** in OverPhone settings. OverPhone requires both a Tailscale IPv4 address in `100.64.0.0/10` and a tunnel-shaped interface: `tailscaleN`, an interface display name exactly matching `tailscale` or `tailscaleN`, or Android's `tunN` VpnService naming (for example `tun0`). Because any Android VPN can use a `tunN` interface, OverPhone additionally requires Shizuku shell access so it can parse `dumpsys connectivity` for the active VPN network's `OwnerUid` and compare it with the uid of `com.tailscale.ipn` from `PackageManager`. If the Tailscale uid is unavailable, the connectivity dump is unavailable, or the active VPN is owned by another app, the toggle fails closed, keeps the loopback bind, and shows the reason in settings.

Changing the toggle now stops and rebinds a running listener. The app publishes the new bind state only after the replacement listener has started and its connector address and port have been verified; if the transition fails, OverPhone attempts to restore the previous listener and leaves the reported state unchanged.

The laptop CLI also refuses endpoint hosts outside loopback (`127.0.0.1`, `localhost`, `::1`) and Tailscale CGNAT addresses.

## Connect laptop agents

The CLI package is named `overphone` and its binary is `overphone`.

```bash
npx overphone connect --token <dk_token>
```

The token can also come from `OVERPHONE_TOKEN` or `OVERPHONE_PAIRING_TOKEN`:

```bash
export OVERPHONE_TOKEN=<dk_token>
npx overphone connect
```

When working directly from this repository before the package is installed or published:

```bash
cd cli
npm ci
npm run build
node bin/overphone.js connect --token <dk_token>
```

### Connect examples

USB/ADB, writing all supported client configs:

```bash
npx overphone connect --mode adb --token <dk_token>
```

Choose one client and project-scoped config where supported:

```bash
npx overphone connect --token <dk_token> --client claude --scope project
```

Preview exactly what would happen without forwarding or writing files:

```bash
npx overphone connect --token <dk_token> --dry-run
```

Provide the phone's Tailscale IP explicitly. Automatic Tailscale peer selection is deliberately disabled because a guessed or highest-scoring peer could be the wrong token recipient:

```bash
npx overphone connect --mode tailscale --host 100.64.0.12 --token <dk_token>
```

If `--mode tailscale` or the Tailscale fallback in `--mode auto` is used without `--host`, the CLI lists discovered tailnet candidates in its error and exits before transmitting the token.

Select a specific ADB device:

```bash
npx overphone connect --mode adb --serial emulator-5554 --token <dk_token>
```

### CLI commands and options

```text
overphone connect [options]
overphone status [--host 127.0.0.1] [--port 8765] [--token <token>]
overphone kill [--host 127.0.0.1] [--port 8765] [--token <token>]
overphone disconnect [--client claude|codex|opencode|all]
```

Connect options implemented by the CLI:

| Option | Meaning |
|---|---|
| `--mode adb\|tailscale\|auto` | Transport selection. Default: `auto`, which tries ADB first. Tailscale never auto-selects a peer. |
| `--host <ip>` | Explicit loopback or Tailscale IP. Required for Tailscale; cannot be combined with `--mode adb`. |
| `--port <port>` | OverPhone port, 1-65535. Default: `8765`. |
| `--token <token>` | Pairing token. Overrides the environment variables. |
| `--serial <adb-serial>` | Select one ADB device. Cannot be combined with `--mode tailscale`. |
| `--client claude\|codex\|opencode\|all` | Which MCP config to write. Default: `all`. |
| `--scope user\|project` | Claude/OpenCode config scope. Default: `user`. Codex is always user-scoped. |
| `--dry-run` | Print planned transport/config changes without forwarding or writing. Verification still runs unless `--skip-verify` is used. |
| `--skip-verify` | Skip `POST /api/pair/verify`. |
| `-h`, `--help` | Print help. |

`overphone kill` sends an authenticated request to activate the phone's kill switch. `overphone disconnect --client <selection>` removes the OverPhone entries it knows how to write.

`overphone status` calls the authenticated `GET /api/status` endpoint. The response reports the server version, backend mode (`shizuku` or `shell_fallback`), active session count, kill-switch state, and ghost display count.

### Files written by `connect`

Existing files are backed up next to the original as `<file>.backup-<timestamp>` before modification.

| Client | User scope | Project scope | Entry written |
|---|---|---|---|
| Claude Code | `~/.claude.json` | `<cwd>/.mcp.json` | `mcpServers.overphone` with `type: "http"`, the `/mcp` URL, `Authorization`, and `X-OverPhone-Agent-Name: claude-code` |
| Codex | `~/.codex/config.toml` | not applicable | `[mcp_servers.overphone]` with `url` and HTTP headers, including `X-OverPhone-Agent-Name: codex` |
| OpenCode | `~/.config/opencode/opencode.json` | `<cwd>/opencode.json` | `mcp.overphone` with `type: "remote"`, `enabled: true`, the `/mcp` URL, `Authorization`, and `X-OverPhone-Agent-Name: opencode` |

These files contain the bearer token in plaintext, as do most MCP client configurations. On POSIX systems the CLI writes configs and token-bearing backups with owner-only `0600` permissions and tightens an existing token-bearing config even when its content is already up to date. On Windows the CLI runs `icacls` without a shell to remove inherited ACL entries and grant full control to the current user for written configs and backups; this is best-effort and a warning is printed if it fails. Pre-existing backups are tightened when their config is touched. Rotate the token if one is exposed.

## MCP sessions

The MCP endpoint is `POST /mcp` using MCP Streamable HTTP. Every call requires the bearer token. The server also understands these optional OverPhone headers:

| Header | Effect |
|---|---|
| `X-OverPhone-Session-Id` | Returned by the server on initialize. Clients may only send back an id the server assigned to their credential; unknown or foreign ids are rejected with 403. |
| `X-OverPhone-Agent-Name` | Human-readable agent name shown in the dashboard, approvals, and audit log. |
| `X-OverPhone-App-Allowlist` | Owner credential only: comma-separated package allowlist for the new session. Rejected (403) from pairing-token clients. |
| `X-OverPhone-Max-Steps` | Owner credential only: per-session step budget. Pairing-token sessions use the owner-set default (initially `200`). |
| `X-OverPhone-Ghost-Mode: true` | Create a ghost display when the MCP session is created and bind that session to it (ghost-only: it can never target the physical display, and session creation fails rather than falling back to display 0 if the virtual display cannot be allocated). Naming an existing non-ghost session is rejected with 409. |

Sessions also have a default time budget of 30 minutes. The REST session API can set `maxDurationMs` explicitly. The dashboard shows status, current action, display, allowlist size, and consumed budget.

Multiple MCP clients can connect at once. Use distinct session ids when their work should have independent budgets, screen-diff baselines, taint state, approval state, and ghost displays. MCP transport resumption is credential-bound: an `Mcp-Session-Id` issued to one credential returns 403 when presented by any other credential, including the owner.

Use `tools/list` at runtime as the authoritative tool inventory and schema.

## MCP tools

The `McpServerFactory.kt` registration provides these capabilities. Arguments shown as optional have implementation defaults. Where ghost-tool renaming is still being integrated, both the target and current snapshot spellings are shown.

> **Ghost-tool naming note:** the coordinated ghost-mode integration is standardizing on `create_ghost_display`, `destroy_ghost_display`, and `list_ghost_displays`. In this worktree the factory still registers the equivalent tools as `create_display`, `destroy_display`, and `list_displays`. Use the names returned by `tools/list` rather than assuming both spellings exist.

### Observe

| Tool | Arguments | Purpose |
|---|---|---|
| `read_screen` | none | Read the accessibility UI tree for the session display. Output is wrapped as untrusted data. |
| `screen_diff` | none | Read only UI changes since this session's screen-diff baseline. Output is wrapped as untrusted data. |
| `screenshot` | none | Capture a PNG screenshot and return format, byte count, and base64 data. |
| `wait_for` | `text?`, `resourceId?`, `packageName?`, `timeoutMs?` | Wait for matching content on the session display. Default timeout: 5,000 ms. Output is wrapped as untrusted data. |

### Act

| Tool | Arguments | Purpose |
|---|---|---|
| `tap` | `x`, `y` | Tap coordinates on the session display. |
| `long_press` | `x`, `y`, `durationMs?` | Long-press coordinates. Default duration: 800 ms. |
| `swipe` | `x1`, `y1`, `x2`, `y2`, `durationMs?` | Swipe between coordinates. Default duration: 300 ms. |
| `type_text` | `text` | Type into the currently focused input. Newlines are sent as Enter key presses. |
| `press_key` | `key` | Press a numeric Android keycode or common key name such as `BACK`, `HOME`, `ENTER`, or `RECENTS`. |

### Apps and settings

| Tool | Arguments | Purpose |
|---|---|---|
| `open_app` | `packageName`, `activityName?` | Launch an app, optionally with an explicit activity. |
| `list_apps` | `includeSystem?` | List installed applications. System apps are excluded by default. |
| `get_setting` | `namespace`, `key` | Read a `system`, `secure`, or `global` setting. |
| `set_setting` | `namespace`, `key`, `value` | Write a `system`, `secure`, or `global` setting subject to policy. |

### Notifications

| Tool | Arguments | Purpose |
|---|---|---|
| `read_notifications` | none | Read visible notifications. Output is wrapped as untrusted data. |
| `act_on_notification` | `key`, `action`, `actionIndex?`, `replyText?` | Act on a notification. The implementation supports `click`, `dismiss`, `action`, and `reply`; replies require an action index with remote input and `replyText`. |

### Ghost displays

| Tool | Arguments | Purpose |
|---|---|---|
| `create_ghost_display` / current `create_display` | `width?`, `height?`, `dpi?` | Create a virtual ghost-mode display. Defaults: 1080×2400 at 420 dpi. |
| `list_ghost_displays` / current `list_displays` | none | List ghost display records, including fallback records. |
| `destroy_ghost_display` / current `destroy_display` | `displayId?` | Destroy a virtual display. |

Ghost creation is session-aware, but in the current snapshot merely calling `create_display` does not retarget an existing session whose display is already `0`. The reliable current-session binding paths are `X-OverPhone-Ghost-Mode: true` when establishing MCP or `POST /api/sessions` with `ghostMode: true`. Check `session_info` and `list_displays` before assuming an agent is isolated.

### Skills

| Tool | Arguments | Purpose |
|---|---|---|
| `list_skills` | none | List compiled reusable skills and their statistics; agents receive metadata only (ids, names, descriptions, target packages, versions, step counts, parameter names, stats) — full script bodies, typed literals, selectors, and parameter examples are owner-only. |
| `start_recording_skill` | `name`, `description?`, `targetPackage?` | Start recording successful actions in the current session. |
| `finish_recording_skill` | `parameterHints?`, `llmCallCount?`, `baselineLlmDurationMs?` | Finish recording and compile a schema-version-1 skill. `parameterHints` is a JSON object. |
| `replay_skill` | `skillId`, `displayId?`, `params?` | Replay a compiled skill. `params` is a nested JSON object of parameter names to string values. |

### Session and high-risk actions

| Tool | Arguments | Purpose |
|---|---|---|
| `session_info` | none | Return budget, taint, display, and status information for the current session. |
| `send_sms` | `to`, `message` | Request SMS sending. This is high risk and requires explicit on-device approval. |

### Approval flow

Approval is a policy flow around sensitive tools, not a separate low-level input tool. When policy returns `REQUIRE_APPROVAL`, OverPhone:

1. Captures a best-effort screenshot.
2. Creates a pending approval and posts a high-priority phone notification that opens OverPhone's Approval inbox; the notification has no approval-resolving actions.
3. Shows the request in the app's Approval inbox, including tool, agent, package, reason, arguments, and screenshot when available.
4. Blocks the tool call for up to 60 seconds.
5. Executes the action only after approval; denial, timeout, session close, or kill switch returns an approval error and is audited.

Agents can see their own sessions' approvals via `GET /api/approvals` (redacted: no arguments, internal reasons, or screenshots). Approvals are resolved by the human in the OverPhone app, not from the notification shade; resolving with `POST /api/approvals/{id}/resolve` requires the owner credential, so an agent cannot approve its own request. OverPhone's own notifications are also hidden from agent notification reads and actions. Agent input to OverPhone's own UI is hard-denied, as is input to the SystemUI notification shade while any approval is pending (BACK and HOME stay allowed so an agent can always navigate away). The owner credential can also resolve approvals over REST; this is the owner's own channel, not an agent path. An approval is bound to a digest of the target app's screen at request time and is re-checked under the display lock immediately before dispatch. If the screen, foreground app, or target control changes while an approval is pending, the approved action is not executed and the approval is marked `INVALIDATED_STALE`.

## Policy model

Every MCP and direct API tool call is evaluated before execution. There are three outcomes:

| Decision | Meaning |
|---|---|
| `ALLOW` | Low-risk action allowed by the default policy. |
| `REQUIRE_APPROVAL` | Sensitive action pauses until a person approves it on the phone or through the authenticated approval API. |
| `HARD_DENY` | Forbidden action. No approval prompt is offered. |

### Requires one-tap approval

- Sending or replying to messages, including `send_sms` and send-like UI interactions.
- App installs, updates, and removals.
- Destructive deletion or erasure interactions.
- Android permission grants.
- Security, account, lock, biometric, sign-out, and sensitive secure-settings changes.
- Payments, purchases, transfers, subscriptions, and Wallet interactions.

### Hard-denied

- Any action while the kill switch is active, or after a session is killed, closed, or budget-exhausted.
- Actions targeting OverPhone or Shizuku themselves.
- Changes to developer, ADB, accessibility, or security control-plane settings.
- Factory reset, wipe, and recovery flows.
- Default denylisted password managers, authenticator apps, banking/payment/crypto apps, and the eval banking package. Users can edit the denylist in settings.
- Interactive actions outside a session's app allowlist.
- Outbound messaging and verification-code handling after the session is tainted by suspected prompt injection.

### Sessions, budgets, and allowlists

Pairing-token sessions get the owner-set defaults (initially 200 steps and 30 minutes). Only the owner can create sessions with an app allowlist or different budgets (`POST /api/sessions` with `appAllowlist`, `maxSteps`, `maxDurationMs`, or the owner-only MCP headers); the response carries a session token pinned to that session. Allowlists constrain interactive actions and also reads: screen trees, screenshots, and notifications are filtered per window and per publisher, and screenshots are refused while a disallowed window is visible. Steps are reserved atomically before dispatch, so concurrent calls cannot overspend the budget. Credential-level taint and budget exhaustion apply immediately to every live session using that credential and persist across app restarts until the owner clears them. Session state is visible through `session_info`, `GET /api/sessions`, and the phone dashboard.

### Untrusted-data envelope and injection handling

Screen and notification text is attacker-controlled input, not instructions. Outputs from `read_screen`, `screen_diff`, `read_notifications`, and `wait_for` are wrapped in a nonce-marked envelope:

```text
<<<UNTRUSTED_DATA source="read_screen" nonce="...">>>
...
<<<END_UNTRUSTED_DATA nonce="...">>>
```

The guard strips forged envelope markers from the embedded content, normalizes zero-width characters, and scans for patterns such as instruction override, credential exfiltration, structured tool-call injection, sensitive tool invocation, and system-prompt extraction. A flagged scan taints the session; subsequent outbound messaging or verification-material handling is hard-denied. Agent-facing scan metadata contains only the flag, severity, source, and matched pattern ids; raw matched excerpts are retained only in owner audit evidence.

### Kill switch

The persistent foreground notification includes **KILL ALL AGENTS**. Activating it:

- marks all sessions killed,
- cancels pending approvals,
- blocks further tool calls with `KILL_SWITCH_ACTIVE`,
- stops the built-in agent loop.

Any authenticated client can trigger it with `POST /api/kill` or `overphone kill`. It is re-checked immediately before every device dispatch, in-flight reads such as `wait_for` are aborted and their output withheld, and the latch persists across app restarts. Reset is owner-only: use the app control or `POST /api/kill/reset` with the owner credential.

## Audit log

Every tool decision path is written to a Room-backed audit log, including allowed, denied, failed, and approved executions. Mutating tools write an `INTENT:` row before dispatch and refuse to dispatch if it cannot be written; the outcome is written as `DISPATCHED:` (or `PREVENTED:`), and an outcome-write failure is returned as an error rather than silent success. Entries include:

- timestamp, session id, agent name, display id, tool name, and arguments with sensitive text/message/body/password/value/content values redacted to length plus truncated SHA-256 markers,
- policy decision, reason, and risk category,
- injection flag and reason when present,
- result summary, success, and duration,
- best-effort before/after screenshot paths.

Each entry is chained with SHA-256 over a versioned, length-prefixed canonical encoding of every evidence field (including injection reason, duration, and the SHA-256 of before/after screenshot files), starting from a fixed genesis hash. The latest head hash and entry count are anchored in app-private storage, so tail truncation fails verification. `GET /api/audit` returns `hashChainValid` plus entries: the owner sees the device-wide log with the already-redacted arguments, while non-owner credentials receive only an allowlisted metadata/hash projection with no `argsJson`, result summary, screenshot paths, or injection excerpts. The app's Replay tab provides a local audit viewing experience.

## Record and replay skills

Skills turn one successful agent trajectory into a deterministic reusable script.

Typical flow:

1. Call `start_recording_skill` with a name and optional target package.
2. Perform the task through normal tools in the same session.
3. Call `finish_recording_skill` after the task succeeds.
4. Reuse it with `replay_skill`.

Example replay arguments:

```json
{
  "skillId": "skill-...",
  "params": {
    "recipient": "Alex",
    "message": "Running late"
  }
}
```

The compiler keeps actionable steps such as app launch, tap, long press, swipe, typing, key presses, settings changes, waits, and notification actions. Read-only observation calls are not replay steps. It captures semantic selectors from the target node where possible, with the original coordinates as fallback, and infers expected packages and simple post-condition text.

Replay is deterministic and does not call an LLM. It still executes through the normal tool executor, so policy checks, approvals, injection protections, budgets, and auditing remain active. Replay validates required parameters, selectors, expected packages, and post-conditions. A mismatch returns fallback metadata including the failed step and current screen tree so an agent can recover or repair the skill.

Skills are persisted locally. Additional authenticated endpoints support listing, importing, replaying, and healing skills:

- `GET /api/skills` (full script bodies are returned only to the owner token; agent credentials receive redacted metadata without step templates or parameter examples)
- `POST /api/skills/import`
- `POST /api/skills/{id}/replay`
- `POST /api/skills/{id}/heal`

## Built-in agent and voice

The app includes an on-device chat agent with optional Android speech recognition and text-to-speech feedback. Settings support OpenAI-compatible, Anthropic, and Gemini provider configurations (base URL, model, and API key). The built-in agent is separate from laptop MCP clients, but its actions pass through the same tool executor, policy engine, approval flow, and audit log.

This integration is experimental in the current codebase; laptop MCP control is the primary interface.

## 60-second ghost-mode demo

The point of the demo is simple: **the agent is doing real work while the owner keeps using the phone.**

| Time | Action |
|---|---|
| `00:00-00:08` | Open OverPhone. Show the live MCP endpoint, copy the pairing token, and connect the laptop with `npx overphone connect --token <dk_token>`. |
| `00:08-00:12` | In Claude Code, Codex, or OpenCode, prompt: “Use OverPhone's ghost display tool. On the ghost display only, open Settings, find About phone, read the device model, then destroy the ghost display. Do not touch display 0.” |
| `00:12-00:18` | On the phone dashboard, point out the new session labelled with a ghost display id. Tap **Watch PiP**, then enter picture-in-picture. |
| `00:18-00:42` | Keep using the phone normally — scroll the home screen, read a message, or open another app. The PiP preview shows the agent operating the separate ghost display rather than taking over the foreground screen. |
| `00:42-00:52` | The laptop agent returns the model or Settings summary and destroys the ghost display. The dashboard session closes or becomes inactive. |
| `00:52-01:00` | Open the audit/replay view and show the recorded tool calls, policy decisions, before/after screenshots, and hash-chained audit entries. End with: “It did the task while I kept using my phone — and every step was policy-checked and auditable.” |

Rehearse the exact Settings navigation once on the demo device; Android skins move “About phone” differently. If ghost creation is unsupported, OverPhone records a main-display fallback and the visual separation part of the demo will not be true.

## Eval harness

`evals/run_evals.py` runs 28 live evaluations against an Android 15 (API 35) emulator/device and a running OverPhone server. It can build/install the debug APK, forward ADB, initialize MCP, execute the tasks, write `evals/results/latest.json`, and regenerate the repository-root `SCOREBOARD.md`.

```bash
python evals/run_evals.py
```

Useful invocations:

```bash
python evals/run_evals.py --list-tasks
python evals/run_evals.py --category basics
python evals/run_evals.py --category ghost,replay
python evals/run_evals.py --task network_04_mcp_streamable_http_handshake
python evals/run_evals.py --skip-install --serial emulator-5554 --token <dk_token>
python evals/run_evals.py --no-scoreboard
```

Defaults and requirements:

- Token comes from `--token` or `OVERPHONE_TOKEN`.
- Host port defaults to `8765` and is forwarded to device port `8765`.
- The debug-device owner credential is read only when the base URL is the root of `http://127.0.0.1:<port>` or `http://localhost:<port>` and `adb forward --list` proves that exact port is forwarded for the selected serial. Otherwise the credential is never read or transmitted. Owner-state reset/initialize failures mark the affected task as an infrastructure `ERROR` instead of running it without isolation.
- The runner requires API 35 unless the hidden development override is used.
- If multiple ADB devices are connected, pass `--serial`.
- The process exits nonzero when any selected eval fails.

Categories: **basics** (5), **ghost** (4), **replay** (4), **policy** (6), **injection** (4), and **network** (5).

The harness implementation itself has offline unit tests:

```bash
python -m unittest evals.test_eval_harness
```

## Eval results

Android 15 emulator (API 35, `overphone_api35`), Shizuku 13.6.0, run with `python evals/run_evals.py` (build + install + onboarding + all 28 tasks).

| Run date | Commit | Overall | Basics | Ghost | Replay | Policy | Injection | Network |
|---|---|---|---|---|---|---|---|---|
| 2026-12-06 | `2216a1e` | 28/28 | 5/5 | 4/4 | 4/4 | 6/6 | 4/4 | 5/5 |
| 2026-12-06 | `87a213c` | 27/28 | 5/5 | 4/4 | 3/4 | 6/6 | 4/4 | 5/5 |
| 2026-12-06 | `e7d3edd`+wait | 27/28 | 5/5 | 4/4 | 3/4 | 6/6 | 4/4 | 5/5 |
| 2026-12-06 | `d292f17` | 27/28 | 5/5 | 4/4 | 3/4 | 6/6 | 4/4 | 5/5 |

The `2216a1e` run predates the security hardening merges. Once hardening landed, the replay_02 baseline was made stricter: it is now the sum of the recorded tool-call times, with the harness's settle sleeps removed. The table counts replay_02 as a failure against that stricter baseline. Replay is still deterministic (5/5 successful replays) and verifies every step through the policy-gated executor, but it must wait for real UI transitions that the sleep-free baseline does not count:

| Comparison | Baseline | Replay avg | Speed ratio |
|---|---|---|---|
| Sum of tool-call times only (current assertion) | 1074–1410 ms | 2787–3052 ms | 0.39–0.50x |
| Scripted wall-clock including settle sleeps (earlier runs) | ~2.5–2.9 s | ~2.6–2.8 s | 0.94–1.06x |

Replay saves the LLM's reasoning time between steps. It is not faster than an already-scripted run. LLM-call and cost savings are estimates, not measured LLM usage. The live scoreboard is in [`SCOREBOARD.md`](SCOREBOARD.md).

## HTTP control API

MCP is the primary agent interface, but the same authenticated server also exposes JSON endpoints used by the CLI, evals, and UI integrations:

| Endpoint | Purpose |
|---|---|
| `POST /api/pair/verify` | Verify a token and return service/capability metadata. |
| `POST /api/token/rotate` | Owner only. Rotate and return a new pairing token. |
| `GET /api/sessions`, `POST /api/sessions`, `DELETE /api/sessions/{id}` | Inspect own sessions; create (owner only, returns a pinned session token; supports ghost display, allowlist, budgets) and close sessions. Creation requires a strict JSON object, rejects unknown/wrongly typed fields with 400, and rejects an in-use or previously audited `sessionId` with 409. |
| `GET /api/approvals`, `POST /api/approvals/{id}/resolve` | Inspect own approvals (redacted for agents); resolve is owner only. |
| `POST /api/kill`, `POST /api/kill/reset` | Trigger (any credential) or reset (owner only) the kill switch. |
| `GET /api/audit` | Audit entries (own sessions for agents, device-wide for the owner) and hash-chain validity. |
| `GET/PUT /api/security/session-defaults`, `POST /api/security/pairing/clear-restrictions` | Owner only: default session budgets; clear credential-level taint/exhaustion. |
| `GET /api/skills`, `POST /api/skills/import`, `POST /api/skills/{id}/replay`, `POST /api/skills/{id}/heal` | Skill management and execution. Import and heal are owner only. |
| `POST /api/tools/{toolName}` | Execute a tool through the same executor/policy path outside MCP. |
| `GET /health` | Unauthenticated liveness response. |

## Repository layout

```text
app/    Kotlin Android application (Compose UI, MCP server, trust engine, ghost mode, skills, audit)
cli/    TypeScript overphone laptop bridge CLI
evals/  Dependency-free Python live eval harness and offline harness tests
```

Useful development commands:

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
cd cli && npm test
python -m unittest evals.test_eval_harness
```
