import json
import uuid

import httpx
import pytest

from phone_twin import agenthub_tools
from phone_twin.agenthub_tools import (
    MAX_RESPONSE_BYTES,
    MAX_RESPONSE_CHARS,
    AgentHubClient,
    AgentHubConfig,
    register_agenthub_tools,
    validate_agenthub_url,
)


class FakeCtx:
    def __init__(self):
        self.tools = {}

    def register_tool(self, name, toolset, schema, handler, check_fn=None, emoji=""):
        assert toolset == agenthub_tools.TOOLSET and schema["name"] == name
        self.tools[name] = (schema, handler, check_fn)


def test_agenthub_fails_closed_when_unconfigured():
    called = []

    def should_not_run(req: httpx.Request) -> httpx.Response:
        called.append(req)
        return httpx.Response(200, json={})

    client = AgentHubClient(
        AgentHubConfig(api_url="http://127.0.0.1:3101", api_token=""),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(should_not_run)),
    )
    ctx = FakeCtx()
    register_agenthub_tools(ctx, client)
    assert set(ctx.tools) == {
        "agenthub_list_sessions",
        "agenthub_read_session",
        "agenthub_send_prompt",
        "agenthub_approve",
    }
    for _schema, _handler, check_fn in ctx.tools.values():
        assert check_fn is not None and check_fn() is False

    for tool_name, args in [
        ("agenthub_list_sessions", {}),
        ("agenthub_read_session", {"runner_id": "r1", "hub_session_id": "sess-1"}),
        ("agenthub_send_prompt", {"runner_id": "r1", "hub_session_id": "sess-1", "prompt": "status?"}),
        ("agenthub_approve", {"runner_id": "r1", "hub_session_id": "sess-1", "approval_id": "ap-1", "decision": "approve"}),
    ]:
        out = json.loads(ctx.tools[tool_name][1](args))
        assert out["ok"] is False and "not configured" in out["error"].lower()
    assert called == []


def test_agenthub_real_remote_v3_parity_binding_cursor_and_runner_commands():
    recorded = []

    def handler(request: httpx.Request) -> httpx.Response:
        recorded.append((request.method, request.url.path, dict(request.url.params), dict(request.headers), request.content))
        if request.method == "GET" and request.url.path == "/v3/remote/sessions":
            return httpx.Response(
                200,
                json={
                    "cursor": 99,
                    "runners": [
                        {
                            "runner_id": "workstation-01",
                            "online": True,
                            "hello": {
                                "device_name": "Dev Workstation",
                                "host_generation": "gen-42",
                                "pending_approvals": [
                                    {
                                        "approval_id": "approval-" + "a" * 64,
                                        "hub_session_id": "hub-alpha",
                                        "tool_name": "bash",
                                        "command_preview": "pytest -q",
                                        "can_approve": True,
                                        "can_decline": True,
                                    },
                                    {
                                        "approval_id": "approval-" + "b" * 64,
                                        "hub_session_id": "hub-other",
                                        "tool_name": "bash",
                                    },
                                ],
                                "pending_questions": [
                                    {
                                        "question_id": "q-7",
                                        "hub_session_id": "hub-alpha",
                                        "prompt": "Deploy to staging?",
                                        "options": [{"label": "Yes", "description": "Proceed"}],
                                    }
                                ],
                                "models": ["m"] * 5000,
                                "discovery": {"big": ["x"] * 5000},
                            },
                        }
                    ],
                    "sessions": [
                        {
                            "runner_id": "workstation-01",
                            "provider": "codex",
                            "binding": {
                                "hub_session_id": "hub-alpha",
                                "host_generation": "gen-42",
                                "execution_state": "awaiting_permission",
                                "workspace_path": "ws-repo-0123456789abcdef",
                                "title": "Fix API Bearer super_secret_token_99999 hub-tok-custom-888",
                            },
                            "discovery": {"models": ["m"] * 5000},
                        }
                    ],
                },
            )
        if request.method == "GET" and request.url.path == "/v3/remote/sessions/workstation-01/hub-alpha":
            return httpx.Response(
                200,
                json={"binding": {"hub_session_id": "hub-alpha", "host_generation": "gen-42", "execution_state": "running"}},
            )
        if request.method == "GET" and request.url.path == "/v3/remote/events":
            return httpx.Response(
                200,
                json={
                    "events": [
                        {
                            "cursor": 100 + i,
                            "runner_id": "workstation-01",
                            "payload": {
                                "type": "event",
                                "event": {
                                    "kind": "assistant_message",
                                    "raw": {
                                        "method": "item/completed",
                                        "params": {
                                            "text": f"event-{i} sk-liveSecretKey1234567890 hub-tok-custom-888 " + ("Z" * 300),
                                            "turn_id": f"turn-{i}",
                                        },
                                    },
                                },
                            },
                        }
                        for i in range(15)
                    ]
                },
            )
        if request.method == "POST" and request.url.path == "/v3/remote/runners/workstation-01/commands":
            body = json.loads(request.content.decode("utf-8"))
            return httpx.Response(202, json={"ok": True, "echo_action": body["command"]["action"]})
        return httpx.Response(404)

    cfg = AgentHubConfig(api_url="http://127.0.0.1:3101", api_token="hub-tok-custom-888")
    client = AgentHubClient(cfg, http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(handler)))
    ctx = FakeCtx()
    register_agenthub_tools(ctx, client)
    assert ctx.tools["agenthub_list_sessions"][2]() is True

    # 1. List sessions unwraps binding + runner hello approvals/questions and redacts api_token
    listed = json.loads(ctx.tools["agenthub_list_sessions"][1]({"status": "awaiting_permission"}))
    assert listed["ok"] is True and listed["count"] == 1
    sess = listed["sessions"][0]
    assert sess["runner_id"] == "workstation-01"
    assert sess["hub_session_id"] == "hub-alpha"
    assert sess["host_generation"] == "gen-42"
    assert sess["provider"] == "codex"
    assert sess["workspace_path"] == "ws-repo-0123456789abcdef"
    assert sess["status"] == "awaiting_permission"
    assert sess["device_name"] == "Dev Workstation"
    assert len(sess["pending_approvals"]) == 1
    assert sess["pending_approvals"][0]["approval_id"] == "approval-" + "a" * 64
    assert len(sess["pending_questions"]) == 1
    assert sess["pending_questions"][0]["question_id"] == "q-7"
    assert "super_secret_token_99999" not in sess["title"]
    assert "hub-tok-custom-888" not in sess["title"]
    assert "discovery" not in sess

    # 2. Read session uses ?runner=&hub=&after=&limit=, extracts cursor + payload.event, sets truncated when slicing
    raw_read = ctx.tools["agenthub_read_session"][1]({"runner_id": "workstation-01", "hub_session_id": "hub-alpha", "after": 10, "limit": 5})
    assert len(raw_read) <= MAX_RESPONSE_CHARS
    assert "sk-liveSecretKey1234567890" not in raw_read
    assert "hub-tok-custom-888" not in raw_read
    read_data = json.loads(raw_read)
    assert read_data["ok"] is True
    assert read_data["truncated"] is True
    assert read_data["next_cursor"] == 114
    assert read_data["events"][0]["kind"] == "assistant_message"
    assert read_data["events"][0]["cursor"] == 110
    assert recorded[-1][2] == {"runner": "workstation-01", "hub": "hub-alpha", "after": "10", "limit": "5"}

    # 3. send_prompt resolves host_generation via GET /v3/remote/sessions/{r}/{h} and POSTs to /v3/remote/runners/{r}/commands
    sent = json.loads(
        ctx.tools["agenthub_send_prompt"][1]({"runner_id": "workstation-01", "hub_session_id": "hub-alpha", "prompt": "Run tests"})
    )
    assert sent["ok"] is True and sent["host_generation"] == "gen-42"
    assert recorded[-2][0] == "GET" and recorded[-2][1] == "/v3/remote/sessions/workstation-01/hub-alpha"
    assert recorded[-1][0] == "POST" and recorded[-1][1] == "/v3/remote/runners/workstation-01/commands"
    sent_body = json.loads(recorded[-1][4].decode("utf-8"))
    uuid.UUID(sent_body["client_cmd_id"])
    assert sent_body["hub_session_id"] == "hub-alpha"
    assert sent_body["host_generation"] == "gen-42"
    assert sent_body["command"] == {"action": "send_prompt", "text": "Run tests"}

    # 4. send_prompt with interrupt=True dispatches interrupt then send_prompt
    interrupted = json.loads(
        ctx.tools["agenthub_send_prompt"][1](
            {"runner_id": "workstation-01", "hub_session_id": "hub-alpha", "prompt": "", "host_generation": "gen-42", "interrupt": True}
        )
    )
    assert interrupted["ok"] is True and interrupted["action"] == "interrupt"
    assert json.loads(recorded[-1][4].decode("utf-8"))["command"] == {"action": "interrupt"}

    # 5. approve dispatches resolve_approval with approved=True/False and answer_question when is_question=True
    approved = json.loads(
        ctx.tools["agenthub_approve"][1](
            {
                "runner_id": "workstation-01",
                "hub_session_id": "hub-alpha",
                "approval_id": "approval-1",
                "decision": "approve",
                "host_generation": "gen-42",
            }
        )
    )
    assert approved["ok"] is True and approved["action"] == "resolve_approval"
    assert json.loads(recorded[-1][4].decode("utf-8"))["command"] == {
        "action": "resolve_approval",
        "approval_id": "approval-1",
        "approved": True,
    }

    answered = json.loads(
        ctx.tools["agenthub_approve"][1](
            {
                "runner_id": "workstation-01",
                "hub_session_id": "hub-alpha",
                "approval_id": "q-7",
                "is_question": True,
                "answer": "Yes",
                "host_generation": "gen-42",
            }
        )
    )
    assert answered["ok"] is True and answered["action"] == "answer_question"
    assert json.loads(recorded[-1][4].decode("utf-8"))["command"] == {
        "action": "answer_question",
        "question_id": "q-7",
        "answer": "Yes",
    }

    # 6. Reject invalid IDs (., .., path traversal), invalid decision, and bool-as-int
    assert json.loads(ctx.tools["agenthub_approve"][1]({"runner_id": "workstation-01", "hub_session_id": "hub-alpha", "approval_id": "ap-1", "decision": "maybe"}))["ok"] is False
    assert json.loads(ctx.tools["agenthub_read_session"][1]({"runner_id": "..", "hub_session_id": "hub-alpha"}))["ok"] is False
    assert json.loads(ctx.tools["agenthub_read_session"][1]({"runner_id": "workstation-01", "hub_session_id": "."}))["ok"] is False
    assert json.loads(ctx.tools["agenthub_read_session"][1]({"runner_id": "workstation-01", "hub_session_id": "hub-alpha", "limit": True}))["ok"] is False
    assert json.loads(ctx.tools["agenthub_list_sessions"][1]({"limit": False}))["ok"] is False


@pytest.mark.parametrize("good_url,expected", [
    ("http://127.0.0.1:3101", "http://127.0.0.1:3101"),
    ("http://[::1]:3101/", "http://[::1]:3101"),
    ("http://100.64.0.10:3101", "http://100.64.0.10:3101"),
    ("http://192.168.1.10:3101", "http://192.168.1.10:3101"),
    ("http://my-host.ts.net:3101", "http://my-host.ts.net:3101"),
    ("https://hub.example.com/", "https://hub.example.com"),
    ("https://[2606:4700::1]:8443", "https://[2606:4700::1]:8443"),
])
def test_agenthub_url_validation_accepts_safe_origins(good_url, expected):
    assert validate_agenthub_url(good_url) == expected


@pytest.mark.parametrize("bad_url", [
    "http://hub.example.com",
    "http://8.8.8.8:3101",
    "http://169.254.169.254",
    "https://hub.example.com:70000",
    "https://hub.example.com:0",
    "https://user:pass@hub.example.com",
    "https://hub.example.com/subpath",
    "ftp://127.0.0.1:3101",
])
def test_agenthub_url_validation_rejects_insecure_or_malformed(bad_url):
    assert validate_agenthub_url(bad_url) == ""


def test_agenthub_cf_access_https_only_redirects_byte_cap_and_bounded_json():
    seen_headers = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen_headers.append(dict(request.headers))
        if request.url.path == "/v3/remote/sessions":
            if request.url.params.get("status") == "redir":
                return httpx.Response(302, headers={"Location": "https://tanner.cloudflareaccess.com/cdn-cgi/access/login"})
            if request.url.params.get("status") == "huge":
                return httpx.Response(200, content=b"x" * (MAX_RESPONSE_BYTES + 1024))
            return httpx.Response(200, json={"sessions": []})
        return httpx.Response(500, text="boom secret=cf-sec-999 token=api-tok-777")

    # Plain HTTP loopback MUST NOT send CF-Access headers
    http_client = AgentHubClient(
        AgentHubConfig(api_url="http://127.0.0.1:3101", api_token="api-tok-777", cf_client_id="cid", cf_client_secret="cf-sec-999"),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(handler)),
    )
    assert json.loads(http_client.list_sessions())["ok"] is True
    assert "cf-access-client-id" not in seen_headers[-1]

    # HTTPS sends CF-Access headers, handles 3xx redirect, enforces 4 MiB cap, and redacts secrets on 500
    https_client = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", api_token="api-tok-777", cf_client_id="cid", cf_client_secret="cf-sec-999"),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(handler)),
    )
    assert json.loads(https_client.list_sessions())["ok"] is True
    assert seen_headers[-1]["cf-access-client-id"] == "cid"
    assert seen_headers[-1]["cf-access-client-secret"] == "cf-sec-999"

    redir = json.loads(https_client.list_sessions(status="redir"))
    assert redir["ok"] is False and "cloudflare access" in redir["error"].lower()

    huge = json.loads(https_client.list_sessions(status="huge"))
    assert huge["ok"] is False and "4 mib" in huge["error"].lower()

    err500 = json.loads(https_client.read_session("r1", "h1"))
    assert err500["ok"] is False
    assert "cf-sec-999" not in err500["error"] and "api-tok-777" not in err500["error"]

    # _bounded_json fallback with quote-heavy payload MUST still stay <= MAX_RESPONSE_CHARS
    quote_bomb = {"ok": True, "blob": {f"k{i}": '"' * 1100 for i in range(50)}}
    bounded = agenthub_tools._bounded_json(quote_bomb)
    assert len(bounded) <= MAX_RESPONSE_CHARS
    assert json.loads(bounded)["truncated"] is True


def test_agenthub_refused_on_messaging_platform(monkeypatch):
    monkeypatch.setattr(agenthub_tools, "on_messaging_platform", lambda: True)
    ctx = FakeCtx()
    register_agenthub_tools(ctx, AgentHubClient(AgentHubConfig(api_url="http://127.0.0.1:3101", api_token="tok")))
    assert ctx.tools["agenthub_list_sessions"][2]() is False
    out = json.loads(ctx.tools["agenthub_list_sessions"][1]({}))
    assert out["ok"] is False and "messaging" in out["error"].lower()
