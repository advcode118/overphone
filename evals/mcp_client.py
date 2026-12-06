"""Dependency-free HTTP and MCP Streamable HTTP client for OverPhone evals."""

from __future__ import annotations

import json
import itertools
import re
import urllib.error
import urllib.request
from dataclasses import dataclass
from typing import Any, Dict, Iterable, List, Mapping, Optional, Tuple


class TransportError(RuntimeError):
    """Raised when the server cannot be reached or returns malformed transport data."""


class McpRemoteError(RuntimeError):
    """Raised for a JSON-RPC error response from the MCP server."""

    def __init__(self, code: Optional[int], message: str, data: Any = None):
        super().__init__(f"MCP error {code}: {message}")
        self.code = code
        self.message = message
        self.data = data


@dataclass
class HttpResponse:
    status: int
    headers: Mapping[str, str]
    body: str

    @property
    def json(self) -> Any:
        if not self.body:
            return None
        return json.loads(self.body)

    def json_or_none(self) -> Any:
        try:
            return self.json
        except (TypeError, json.JSONDecodeError):
            return None


def _headers_to_dict(headers: Any) -> Dict[str, str]:
    if headers is None:
        return {}
    try:
        return {str(k).lower(): str(v) for k, v in headers.items()}
    except AttributeError:
        return {}


def decode_json_or_sse(body: str) -> Any:
    """Decode a plain JSON body or the JSON payload of an SSE `data:` stream.

    MCP Streamable HTTP servers are allowed to answer POSTs either as ordinary JSON or
    as `text/event-stream`.  The eval harness needs both forms while remaining strict
    about malformed payloads.
    """
    text = (body or "").strip()
    if not text:
        return None
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        pass

    data_chunks: List[str] = []
    current: List[str] = []
    for line in (body or "").splitlines():
        if line.startswith("data:"):
            current.append(line[5:].lstrip())
        elif not line.strip() and current:
            data_chunks.append("\n".join(current))
            current = []
    if current:
        data_chunks.append("\n".join(current))

    messages: List[Any] = []
    for chunk in data_chunks:
        if chunk.strip() and chunk.strip() != "[DONE]":
            try:
                messages.append(json.loads(chunk))
            except json.JSONDecodeError:
                continue
    if not messages:
        raise TransportError(f"response was neither valid JSON nor valid SSE JSON: {text[:300]!r}")
    if len(messages) == 1:
        return messages[0]

    # Streams can contain progress notifications before the response.  Prefer a message
    # carrying a JSON-RPC result/error, falling back to the final message.
    for message in messages:
        if isinstance(message, dict) and ("result" in message or "error" in message):
            return message
    return messages[-1]


def unwrap_untrusted_envelope(text: str) -> Optional[Tuple[str, Dict[str, str]]]:
    """Return the body and metadata of a nonce-matched OverPhone untrusted-data envelope."""
    match = re.match(
        r"\A\s*<<<UNTRUSTED_DATA\s+(?P<attrs>[^>]*)>>>\n"
        r"(?P<body>.*)\n"
        r"<<<END_UNTRUSTED_DATA\s+nonce=\"(?P<closing_nonce>[^\"]+)\"\s*>>>\s*\Z",
        text,
        re.DOTALL,
    )
    if not match:
        return None

    attrs = {
        attr_match.group(1): attr_match.group(2)
        for attr_match in re.finditer(r"\b(source|nonce)=\"([^\"]*)\"", match.group("attrs"))
    }
    opening_nonce = attrs.get("nonce")
    if not opening_nonce or opening_nonce != match.group("closing_nonce"):
        return None
    return match.group("body"), {
        "source": attrs.get("source") or "unknown",
        "nonce": opening_nonce,
    }


def normalize_mcp_tool_result(result: Any) -> Any:
    """Extract useful structured data from an MCP tools/call result.

    OverPhone may expose structuredContent directly, serialize a JSON object in a text
    content block, or wrap that JSON object in a nonce-bound untrusted-data envelope.
    Enveloped results are exposed as their inner JSON plus envelope metadata; malformed
    envelopes remain opaque text so evals cannot accidentally trust or parse them.
    """
    if not isinstance(result, dict):
        return result
    if "structuredContent" in result:
        return result["structuredContent"]

    content = result.get("content")
    if isinstance(content, list):
        text_parts: List[str] = []
        for item in content:
            if isinstance(item, dict) and item.get("type") == "text" and isinstance(item.get("text"), str):
                text_parts.append(item["text"])
        if text_parts:
            joined = "\n".join(text_parts).strip()
            try:
                return json.loads(joined)
            except json.JSONDecodeError:
                envelope = unwrap_untrusted_envelope(joined)
                if envelope is not None:
                    body, metadata = envelope
                    try:
                        inner = json.loads(body)
                    except json.JSONDecodeError:
                        pass
                    else:
                        normalized = dict(inner) if isinstance(inner, dict) else {"data": inner}
                        normalized["untrustedEnvelope"] = {**metadata, "wellFormed": True}
                        for key, value in result.items():
                            if key != "content" and key not in normalized:
                                normalized[key] = value
                        return normalized
                return {"text": joined, **{k: v for k, v in result.items() if k != "content"}}
    return result


class OverPhoneClient:
    """Authenticated HTTP client for OverPhone's REST API and MCP endpoint."""

    def __init__(
        self,
        base_url: str = "http://127.0.0.1:8765",
        token: Optional[str] = None,
        timeout: float = 15.0,
        agent_name: str = "eval-harness",
        session_id: Optional[str] = None,
        owner_token: Optional[str] = None,
    ):
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.timeout = timeout
        self.agent_name = agent_name
        self.session_id = session_id
        self.owner_token = owner_token
        self.mcp_session_header: Optional[str] = None
        self._ids = itertools.count(1)
        self._tool_cache: Optional[List[Dict[str, Any]]] = None

    def fork(self, agent_name: str, session_id: Optional[str] = None, token: Optional[str] = None) -> "OverPhoneClient":
        return OverPhoneClient(
            base_url=self.base_url,
            token=self.token if token is None else token,
            timeout=self.timeout,
            agent_name=agent_name,
            session_id=session_id,
            owner_token=self.owner_token,
        )

    def request(
        self,
        method: str,
        path: str,
        payload: Any = None,
        token: Optional[str] = None,
        timeout: Optional[float] = None,
        extra_headers: Optional[Mapping[str, str]] = None,
    ) -> HttpResponse:
        if not path.startswith("/"):
            path = "/" + path
        url = self.base_url + path
        body: Optional[bytes] = None
        headers: Dict[str, str] = {"Accept": "application/json"}
        if payload is not None:
            body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
            headers["Content-Type"] = "application/json"
        effective_token = self.token if token is None else token
        if effective_token:
            headers["Authorization"] = "Bearer " + effective_token
        if self.session_id:
            headers["X-OverPhone-Session-Id"] = self.session_id
        if self.agent_name:
            headers["X-OverPhone-Agent-Name"] = self.agent_name
        if extra_headers:
            headers.update(dict(extra_headers))

        request = urllib.request.Request(url, data=body, headers=headers, method=method.upper())
        try:
            with urllib.request.urlopen(request, timeout=timeout or self.timeout) as response:
                raw = response.read().decode("utf-8", errors="replace")
                result = HttpResponse(response.status, _headers_to_dict(response.headers), raw)
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode("utf-8", errors="replace")
            result = HttpResponse(exc.code, _headers_to_dict(exc.headers), raw)
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            raise TransportError(f"{method} {url} failed: {exc}") from exc
        if not self.session_id:
            discovered = result.headers.get("x-overphone-session-id")
            if discovered:
                self.session_id = discovered
        return result

    def api_get(self, path: str, **kwargs: Any) -> HttpResponse:
        return self.request("GET", path, **kwargs)

    def api_post(self, path: str, payload: Any = None, **kwargs: Any) -> HttpResponse:
        return self.request("POST", path, payload=payload if payload is not None else {}, **kwargs)

    def api_delete(self, path: str, **kwargs: Any) -> HttpResponse:
        return self.request("DELETE", path, **kwargs)

    def rpc(
        self,
        method: str,
        params: Optional[Mapping[str, Any]] = None,
        timeout: Optional[float] = None,
    ) -> Any:
        request_id = next(self._ids)
        payload = {"jsonrpc": "2.0", "id": request_id, "method": method}
        if params is not None:
            payload["params"] = dict(params)
        headers = {
            "Accept": "application/json, text/event-stream",
            "MCP-Protocol-Version": "2025-03-26",
        }
        if self.mcp_session_header:
            headers["Mcp-Session-Id"] = self.mcp_session_header
        response = self.request("POST", "/mcp", payload=payload, timeout=timeout, extra_headers=headers)
        session_header = response.headers.get("mcp-session-id") or response.headers.get("x-mcp-session-id")
        if session_header:
            self.mcp_session_header = session_header
        if response.status == 202 and not response.body.strip():
            return None
        if response.status < 200 or response.status >= 300:
            raise TransportError(f"MCP HTTP status {response.status}: {response.body[:500]}")

        try:
            message = decode_json_or_sse(response.body)
        except (json.JSONDecodeError, TransportError) as exc:
            raise TransportError(f"invalid MCP response for {method}: {exc}") from exc
        if isinstance(message, list):
            message = next((m for m in message if isinstance(m, dict) and m.get("id") == request_id), message[-1] if message else None)
        if not isinstance(message, dict):
            raise TransportError(f"MCP response for {method} was not a JSON-RPC object: {message!r}")
        if "error" in message and message["error"] is not None:
            error = message["error"]
            if isinstance(error, dict):
                raise McpRemoteError(error.get("code"), str(error.get("message", "unknown error")), error.get("data"))
            raise McpRemoteError(None, str(error))
        return message.get("result")

    def notify(self, method: str, params: Optional[Mapping[str, Any]] = None) -> None:
        payload = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            payload["params"] = dict(params)
        headers = {"Accept": "application/json, text/event-stream", "MCP-Protocol-Version": "2025-03-26"}
        if self.mcp_session_header:
            headers["Mcp-Session-Id"] = self.mcp_session_header
        self.request("POST", "/mcp", payload=payload, extra_headers=headers)

    def initialize(self) -> Any:
        result = self.rpc(
            "initialize",
            {
                "protocolVersion": "2025-03-26",
                "capabilities": {},
                "clientInfo": {"name": self.agent_name, "version": "1.0.0"},
            },
        )

        def find_session(value: Any) -> Optional[str]:
            if isinstance(value, Mapping):
                for key in ("sessionId", "session_id"):
                    child = value.get(key)
                    if isinstance(child, str) and child:
                        return child
                for child in value.values():
                    found = find_session(child)
                    if found:
                        return found
            elif isinstance(value, list):
                for child in value:
                    found = find_session(child)
                    if found:
                        return found
            return None

        discovered_session = find_session(result)
        if discovered_session and not self.session_id:
            self.session_id = discovered_session
        try:
            self.notify("notifications/initialized")
        except Exception:
            # Older servers sometimes treat the initialized notification as optional.
            pass
        return result

    def list_tools(self, refresh: bool = False) -> List[Dict[str, Any]]:
        if self._tool_cache is not None and not refresh:
            return self._tool_cache
        result = self.rpc("tools/list", {})
        tools = result.get("tools") if isinstance(result, dict) else None
        if not isinstance(tools, list):
            raise TransportError(f"tools/list did not return a tools array: {result!r}")
        self._tool_cache = [tool for tool in tools if isinstance(tool, dict)]
        return self._tool_cache

    def tool_names(self, refresh: bool = False) -> List[str]:
        return [str(tool.get("name")) for tool in self.list_tools(refresh=refresh) if tool.get("name")]

    def _schema_for_tool(self, name: str) -> Optional[Mapping[str, Any]]:
        try:
            tools = self.list_tools()
        except Exception:
            return None
        for tool in tools:
            if tool.get("name") != name:
                continue
            schema = tool.get("inputSchema") or tool.get("input_schema")
            return schema if isinstance(schema, Mapping) else None
        return None

    @staticmethod
    def _schema_key_aliases() -> Dict[str, List[str]]:
        return {
            "packagename": ["packageName", "package", "package_name"],
            "displayid": ["displayId", "display_id", "display"],
            "sessionid": ["sessionId", "session_id"],
            "agentname": ["agentName", "agent_name"],
            "skillid": ["skillId", "skill_id"],
            "approvalid": ["approvalId", "approval_id"],
        }

    def filter_tool_arguments(self, name: str, arguments: Mapping[str, Any]) -> Dict[str, Any]:
        """Align arguments with the server's advertised JSON schema.

        MCP SDKs commonly validate unknown input properties strictly.  When a schema is
        available we use it as the source of truth, while normalizing common snake_case /
        camelCase spelling differences rather than blindly dropping a semantically correct
        argument.
        """
        args = dict(arguments or {})
        schema = self._schema_for_tool(name)
        if not schema:
            return args
        properties = schema.get("properties")
        if not isinstance(properties, Mapping) or not properties:
            return args

        by_normalized: Dict[str, str] = {}
        for schema_key in properties.keys():
            by_normalized[str(schema_key).replace("_", "").replace("-", "").lower()] = str(schema_key)

        aliases = self._schema_key_aliases()
        filtered: Dict[str, Any] = {}
        for key, value in args.items():
            if key in properties:
                filtered[str(key)] = value
                continue
            normalized = str(key).replace("_", "").replace("-", "").lower()
            target = by_normalized.get(normalized)
            if target is None:
                for alias in aliases.get(normalized, []):
                    alias_normalized = alias.replace("_", "").replace("-", "").lower()
                    target = by_normalized.get(alias_normalized)
                    if target is not None:
                        break
            if target is not None:
                filtered[target] = value
        return filtered

    def call_tool_raw(self, name: str, arguments: Optional[Mapping[str, Any]] = None, timeout: Optional[float] = None) -> Any:
        args = dict(arguments or {})
        if self.session_id and "sessionId" not in args:
            args["sessionId"] = self.session_id
        args = self.filter_tool_arguments(name, args)
        return self.rpc("tools/call", {"name": name, "arguments": args}, timeout=timeout)

    def call_tool(self, name: str, arguments: Optional[Mapping[str, Any]] = None, timeout: Optional[float] = None) -> Any:
        return normalize_mcp_tool_result(self.call_tool_raw(name, arguments, timeout=timeout))

    # Convenience wrappers for REST endpoints used by the eval suite.  They deliberately
    # return HttpResponse rather than raising for 4xx so auth/negative tests can inspect statuses.
    def list_sessions(self) -> HttpResponse:
        return self.api_get("/api/sessions")

    def create_session(self, payload: Mapping[str, Any]) -> HttpResponse:
        if not self.owner_token:
            raise TransportError("owner token unavailable; cannot create constrained sessions without physical-owner credential")
        return self.api_post("/api/sessions", payload, token=self.owner_token)

    def list_approvals(self) -> HttpResponse:
        return self.api_get("/api/approvals")

    def resolve_approval(self, approval_id: str, approved: bool) -> HttpResponse:
        if not self.owner_token:
            raise TransportError("owner token unavailable; cannot resolve approvals without physical-owner credential")
        owner_token = self.owner_token
        response = self.api_post(
            f"/api/approvals/{approval_id}/resolve",
            {"approved": approved},
            token=owner_token,
        )
        if response.status in (400, 404, 405, 422):
            # Tolerate implementations whose DTO uses the terminal status enum instead.
            response = self.api_post(
                f"/api/approvals/{approval_id}/resolve",
                {"status": "APPROVED" if approved else "DENIED"},
                token=owner_token,
            )
        return response

    def kill(self, reason: str = "eval kill-switch test") -> HttpResponse:
        return self.api_post("/api/kill", {"reason": reason})

    def reset_kill_switch(self) -> HttpResponse:
        if not self.owner_token:
            raise TransportError("owner token unavailable; cannot reset kill switch without physical-owner credential")
        response = self.api_post("/api/kill/reset", {}, token=self.owner_token)
        if response.status in (404, 405):
            response = self.api_delete("/api/kill", token=self.owner_token)
        return response

    def clear_pairing_restrictions(self) -> HttpResponse:
        if not self.owner_token:
            raise TransportError("owner token unavailable; cannot clear pairing restrictions without physical-owner credential")
        return self.api_post("/api/security/pairing/clear-restrictions", {}, token=self.owner_token)

    def reset_owner_state(self) -> None:
        """Per-task isolation: clear the persistent kill latch and pairing-credential taint (owner
        actions), then start a fresh MCP session, since a tainted session stays tainted by design."""
        if not self.owner_token:
            raise TransportError("owner token unavailable; cannot establish per-task owner-state isolation")
        for label, action in (("kill-switch reset", self.reset_kill_switch), ("pairing-restriction clear", self.clear_pairing_restrictions)):
            response = action()
            if response.status < 200 or response.status >= 300:
                raise TransportError(f"{label} returned HTTP {response.status}: {response.body[:300]}")
        self.session_id = None
        self.mcp_session_header = None
        try:
            self.initialize()
        except Exception as exc:
            raise TransportError(f"MCP initialize during owner-state reset failed: {exc}") from exc

    def audit(self) -> HttpResponse:
        return self.api_get("/api/audit")

    def owner_audit(self) -> HttpResponse:
        """Device-wide audit view; agent credentials only see their own sessions' entries."""
        if not self.owner_token:
            raise TransportError("owner token unavailable; device-wide audit requires the physical-owner credential")
        return self.api_get("/api/audit", token=self.owner_token)

    def pair_verify(self) -> HttpResponse:
        response = self.api_get("/api/pair/verify")
        if response.status == 405:
            response = self.api_post("/api/pair/verify", {})
        return response

    def rotate_token(self) -> HttpResponse:
        if not self.owner_token:
            raise TransportError("owner token unavailable; cannot rotate pairing token without physical-owner credential")
        return self.api_post("/api/token/rotate", {}, token=self.owner_token)

    def import_skill(self, skill_json: str) -> HttpResponse:
        if not self.owner_token:
            raise TransportError("owner token unavailable; cannot import skills without physical-owner credential")
        return self.api_post("/api/skills/import", {"json": skill_json}, token=self.owner_token)

    def heal_skill(self, skill_id: str, payload: Mapping[str, Any]) -> HttpResponse:
        if not self.owner_token:
            raise TransportError("owner token unavailable; cannot heal skills without physical-owner credential")
        return self.api_post(f"/api/skills/{skill_id}/heal", payload, token=self.owner_token)
