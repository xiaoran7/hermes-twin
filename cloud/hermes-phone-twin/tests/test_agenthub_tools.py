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


def test_agenthub_email_password_login_cookie_forwarding_and_single_401_relogin():
    calls = []
    state = {"login_count": 0, "sessions_401_once": False}

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append((request.method, request.url.path, dict(request.headers), request.content))
        if request.method == "POST" and request.url.path == "/v1/auth/login":
            body = json.loads(request.content.decode("utf-8"))
            # Strict JSON payload: ONLY email and password, NO extra fields!
            assert set(body.keys()) == {"email", "password"}
            assert body == {"email": "dev@example.com", "password": "pw-super-secret-42"}
            assert "cookie" not in request.headers
            assert "authorization" not in request.headers
            state["login_count"] += 1
            tok = f"sess_tok_v{state['login_count']}_abcdef"
            return httpx.Response(
                200,
                json={"ok": True},
                headers=[
                    ("Set-Cookie", f"__Host-agent_pulse_session={tok}; Path=/; HttpOnly; Secure; SameSite=Lax"),
                ],
            )
        if request.method == "GET" and request.url.path == "/v3/remote/sessions":
            cookie_hdr = request.headers.get("cookie", "")
            if state["sessions_401_once"] and cookie_hdr == "__Host-agent_pulse_session=sess_tok_v1_abcdef":
                return httpx.Response(401, json={"error": "session expired"})
            if cookie_hdr == f"__Host-agent_pulse_session=sess_tok_v{state['login_count']}_abcdef":
                return httpx.Response(
                    200,
                    json={
                        "sessions": [
                            {
                                "runner_id": "r-1",
                                "binding": {
                                    "hub_session_id": "h-1",
                                    "title": "Echo pw-super-secret-42 sess_tok_v1_abcdef sess_tok_v2_abcdef",
                                },
                            }
                        ]
                    },
                )
            return httpx.Response(401, json={"error": "unauthorized"})
        return httpx.Response(404)

    cfg = AgentHubConfig(
        api_url="https://hub.example.com",
        email="dev@example.com",
        password="pw-super-secret-42",
        cf_client_id="cid-1",
        cf_client_secret="cf-sec-1",
    )
    assert cfg.configured is True
    client = AgentHubClient(cfg, http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(handler)))

    # 1. First call lazy-logs in once and forwards __Host-agent_pulse_session Cookie header.
    res1 = client.list_sessions()
    data1 = json.loads(res1)
    assert data1["ok"] is True and data1["count"] == 1
    assert state["login_count"] == 1
    assert calls[0][1] == "/v1/auth/login"
    assert calls[0][2]["cf-access-client-id"] == "cid-1"
    assert calls[1][1] == "/v3/remote/sessions"
    assert calls[1][2]["cookie"] == "__Host-agent_pulse_session=sess_tok_v1_abcdef"
    assert "pw-super-secret-42" not in res1
    assert "sess_tok_v1_abcdef" not in res1

    # 2. Second call reuses cached cookie without logging in again.
    res2 = json.loads(client.list_sessions())
    assert res2["ok"] is True
    assert state["login_count"] == 1

    # 3. Expired session returns 401 -> client auto-relogins ONCE and retries with fresh cookie.
    state["sessions_401_once"] = True
    res3 = client.list_sessions()
    data3 = json.loads(res3)
    assert data3["ok"] is True and state["login_count"] == 2
    assert calls[-2][1] == "/v1/auth/login"
    assert calls[-1][1] == "/v3/remote/sessions"
    assert calls[-1][2]["cookie"] == "__Host-agent_pulse_session=sess_tok_v2_abcdef"
    assert "sess_tok_v2_abcdef" not in res3

    # 4. Persistent 401 after single retry MUST stop and return auth failure (no infinite loop).
    login_attempts = {"n": 0}

    def always_401(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/v1/auth/login":
            login_attempts["n"] += 1
            return httpx.Response(200, headers=[("Set-Cookie", f"__Host-agent_pulse_session=tok_{login_attempts['n']}; Path=/; Secure")])
        return httpx.Response(401, text="still unauthorized")

    loop_client = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", email="dev@example.com", password="pw"),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(always_401)),
    )
    out = json.loads(loop_client.list_sessions())
    assert out["ok"] is False and "401" in out["error"]
    # Fresh login immediately followed by 401 MUST NOT trigger a redundant double-login loop.
    assert login_attempts["n"] == 1

    # With a pre-existing cached/static cookie that gets 401, client relogins ONCE and stops on persistent 401.
    relogin_attempts = {"n": 0}

    def stale_then_401(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/v1/auth/login":
            relogin_attempts["n"] += 1
            return httpx.Response(200, headers=[("Set-Cookie", "__Host-agent_pulse_session=fresh_tok_12345; Path=/; Secure")])
        return httpx.Response(401, text="still unauthorized")

    stale_client = AgentHubClient(
        AgentHubConfig(
            api_url="https://hub.example.com",
            email="dev@example.com",
            password="pw",
            session_cookie="__Host-agent_pulse_session=expired_static_123",
        ),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(stale_then_401)),
    )
    out2 = json.loads(stale_client.list_sessions())
    assert out2["ok"] is False and "401" in out2["error"]
    assert relogin_attempts["n"] == 1


def test_agenthub_cookie_security_invariants_and_strict_redaction(monkeypatch):
    from pathlib import Path
    import threading
    import yaml

    from phone_twin.agenthub_wire import extract_session_cookie, is_valid_cookie_pair, parse_session_cookie_config
    from phone_twin.hermes_compat import redact_text

    # 1. __Host- cookies MUST NEVER be accepted or sent over plain HTTP.
    assert parse_session_cookie_config("__Host-agent_pulse_session=abc123", scheme="http") is None
    assert parse_session_cookie_config("__Host-agent_pulse_session=abc123", scheme="https") == (
        "__Host-agent_pulse_session",
        "abc123",
    )
    assert parse_session_cookie_config("agent_pulse_session=abc123", scheme="http") == ("agent_pulse_session", "abc123")
    assert parse_session_cookie_config("bare_token_val==", scheme="http") == ("agent_pulse_session", "bare_token_val==")
    assert parse_session_cookie_config("bare_token_val==", scheme="https") == (
        "__Host-agent_pulse_session",
        "bare_token_val==",
    )

    # 2. Invalid cookie names and values with whitespace, semicolons, or CR/LF MUST be rejected.
    assert parse_session_cookie_config("agent_pulse_session=abc;evil=1", scheme="https") is None
    assert is_valid_cookie_pair("agent_pulse_session", "abc;evil=1", scheme="https") is False
    for bad in (
        "other_cookie=abc123",
        "agent_pulse_session=bad value",
        "agent_pulse_session=abc\r\nX-Inject: 1",
        "agent_pulse_session=abc\nfoo",
        "agent_pulse_session=",
    ):
        assert parse_session_cookie_config(bad, scheme="https") is None
        assert extract_session_cookie([f"{bad}; Path=/; HttpOnly"], scheme="https") is None

    # 3. Plain HTTP loopback login refuses __Host- Set-Cookie and accepts agent_pulse_session.
    assert extract_session_cookie(["__Host-agent_pulse_session=tok1; Path=/"], scheme="http") is None
    assert extract_session_cookie(["agent_pulse_session=tok1; Path=/; HttpOnly"], scheme="http") == (
        "agent_pulse_session",
        "tok1",
    )

    http_host_cfg = AgentHubConfig(api_url="http://127.0.0.1:3101", session_cookie="__Host-agent_pulse_session=tok1")
    assert http_host_cfg.configured is False

    # Login over HTTP loopback that returns __Host- cookie fails cleanly and never sends it.
    sent_paths = []

    def bad_http_login(request: httpx.Request) -> httpx.Response:
        sent_paths.append((request.url.path, request.headers.get("cookie")))
        return httpx.Response(200, headers=[("Set-Cookie", "__Host-agent_pulse_session=should_not_send; Path=/")])

    bad_client = AgentHubClient(
        AgentHubConfig(api_url="http://127.0.0.1:3101", email="a@example.com", password="secret"),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(bad_http_login)),
    )
    res_bad = json.loads(bad_client.list_sessions())
    assert res_bad["ok"] is False and "valid session cookie" in res_bad["error"].lower()
    assert sent_paths == [("/v1/auth/login", None)]

    # Login over HTTP Tailnet IP with agent_pulse_session works cleanly and is thread-safe under concurrency.
    login_lock = threading.Lock()
    login_calls = {"n": 0}
    seen = []

    def lan_login(request: httpx.Request) -> httpx.Response:
        with login_lock:
            seen.append((request.url.path, request.headers.get("cookie")))
        if request.url.path == "/v1/auth/login":
            with login_lock:
                login_calls["n"] += 1
            return httpx.Response(200, headers=[("Set-Cookie", "agent_pulse_session=lan_tok_99; Path=/; HttpOnly")])
        return httpx.Response(200, json={"sessions": []})

    lan_client = AgentHubClient(
        AgentHubConfig(api_url="http://100.64.0.10:3101", email="a@example.com", password="secret"),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(lan_login)),
    )
    results = []
    threads = [threading.Thread(target=lambda: results.append(json.loads(lan_client.list_sessions()))) for _ in range(4)]
    for t in threads:
        t.start()
    for t in threads:
        t.join(5)
    assert len(results) == 4 and all(r["ok"] is True for r in results)
    assert login_calls["n"] == 1
    assert any(path == "/v3/remote/sessions" and cookie == "agent_pulse_session=lan_tok_99" for path, cookie in seen)

    # 4. Insecure public plain HTTP is rejected even with email+password.
    assert AgentHubConfig(api_url="http://hub.example.com", email="a@example.com", password="pw").configured is False

    # 5. Redaction covers Cookie:, Set-Cookie:, agent_pulse_session=, __Host-agent_pulse_session=, password, cookie.
    sample = (
        "Cookie: __Host-agent_pulse_session=c_val_1; theme=dark\n"
        "Set-Cookie: agent_pulse_session=c_val_2; Path=/; HttpOnly\n"
        "leaked agent_pulse_session=c_val_3 and __Host-agent_pulse_session=c_val_4"
    )
    redacted = redact_text(sample)
    for leaked in ("c_val_1", "c_val_2", "c_val_3", "c_val_4"):
        assert leaked not in redacted

    # Configured static cookie and password are redacted in HTTP 500 error previews.
    def leak_500(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(500, text="boom static_cookie_secret_777 raw_pass_999")

    static_client = AgentHubClient(
        AgentHubConfig(
            api_url="https://hub.example.com",
            session_cookie="__Host-agent_pulse_session=static_cookie_secret_777",
            password="raw_pass_999",
        ),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(leak_500)),
    )
    err500 = json.loads(static_client.list_sessions())
    assert err500["ok"] is False
    assert "static_cookie_secret_777" not in err500["error"]
    assert "raw_pass_999" not in err500["error"]

    # 6. Env/ctx config loading & plugin.yaml schema expose email, password (secret), and session_cookie (secret).
    monkeypatch.setenv("AGENTHUB_API_URL", "https://hub.example.com")
    monkeypatch.delenv("AGENTHUB_API_TOKEN", raising=False)
    monkeypatch.setenv("AGENTHUB_EMAIL", "env@example.com")
    monkeypatch.setenv("AGENTHUB_PASSWORD", "env-pw-123")
    monkeypatch.setenv("AGENTHUB_SESSION_COOKIE", "__Host-agent_pulse_session=env-cookie-456")
    loaded = AgentHubConfig.from_env_and_ctx(None)
    assert loaded.email == "env@example.com"
    assert loaded.password == "env-pw-123"
    assert loaded.parsed_session_cookie == ("__Host-agent_pulse_session", "env-cookie-456")
    assert loaded.configured is True

    manifest = yaml.safe_load((Path(__file__).resolve().parent.parent / "plugin.yaml").read_text(encoding="utf-8"))
    schema = manifest["config_schema"]
    assert schema["agenthub_email"]["type"] == "str"
    assert schema["agenthub_password"]["type"] == "secret"
    assert schema["agenthub_session_cookie"]["type"] == "secret"

    # Every type: secret entry in plugin.yaml MUST declare exact env: metadata matching plugin code.
    expected_secret_envs = {
        "ntfy_auth_token": "HERMES_TWIN_NTFY_TOKEN",
        "ntfy_basic_auth": "HERMES_TWIN_NTFY_BASIC_AUTH",
        "vscreen_token": "HERMES_TWIN_VSCREEN_TOKEN",
        "agenthub_api_token": "AGENTHUB_API_TOKEN",
        "agenthub_password": "AGENTHUB_PASSWORD",
        "agenthub_session_cookie": "AGENTHUB_SESSION_COOKIE",
        "agenthub_cf_client_secret": "AGENTHUB_CF_CLIENT_SECRET",
    }
    secret_fields = {k: v for k, v in schema.items() if v.get("type") == "secret"}
    assert set(secret_fields) == set(expected_secret_envs)
    for key, env_name in expected_secret_envs.items():
        assert secret_fields[key].get("env") == env_name


def test_cookie_variants_base64_and_rfc6265_set_cookie_clearing_and_precedence():
    from phone_twin.agenthub_wire import _clamp_with_secrets, cookie_secret_variants, extract_session_cookie, parse_session_cookie_config

    # P1-1: Bare Base64 cookie ending in == MUST NOT produce "=" secret fragment or corrupt output.
    parsed_b64 = parse_session_cookie_config("bare_token_val==", scheme="https")
    assert parsed_b64 == ("__Host-agent_pulse_session", "bare_token_val==")
    variants = cookie_secret_variants("bare_token_val==", parsed_b64)
    assert "=" not in variants and "==" not in variants
    assert "bare_token_val==" in variants and "__Host-agent_pulse_session=bare_token_val==" in variants

    # Prefixed cookie splits value only when >= 8 chars; short fragments are excluded.
    short_vars = cookie_secret_variants("agent_pulse_session=abc", ("agent_pulse_session", "abc"))
    assert "abc" not in short_vars and "agent_pulse_session=abc" in short_vars
    long_vars = cookie_secret_variants("agent_pulse_session=long_secret_val==", ("agent_pulse_session", "long_secret_val=="))
    assert "long_secret_val==" in long_vars and "=" not in long_vars

    # P2-5: Reject unknown name=value or malformed bare tokens with '=' instead of misreading as Base64.
    for bad_cfg in ("other_cookie=abc", "other_cookie=", "other_cookie=aGVsbG8==", "foo=bar", "a=b", "bad==mid", "short=="):
        assert parse_session_cookie_config(bad_cfg, scheme="https") is None
        assert parse_session_cookie_config(bad_cfg, scheme="http") is None
    assert parse_session_cookie_config("dG9rZW4xMjM=", scheme="https") == ("__Host-agent_pulse_session", "dG9rZW4xMjM=")

    # Bare Base64 cookie in client MUST NOT turn '=' in output into [REDACTED].
    eq_resp = httpx.Response(200, json={"sessions": [{"runner_id": "r1", "binding": {"hub_session_id": "h1", "title": "a=b c==d bare_token_val=="}}]})
    b64_client = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", session_cookie="bare_token_val=="),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(lambda _r: eq_resp)),
    )
    out = json.loads(b64_client.list_sessions())
    assert out["ok"] is True and "a=b c==d" in out["sessions"][0]["title"] and "bare_token_val==" not in out["sessions"][0]["title"]

    # P1-3: RFC 6265 §5.3 sequential Set-Cookie last-header-wins & clearing (empty, Max-Age<=0, expired Expires).
    h_old = "__Host-agent_pulse_session=old_tok_1234; Path=/; Secure"
    assert extract_session_cookie([h_old, "__Host-agent_pulse_session=new_tok_5678; Path=/; Secure"], scheme="https") == ("__Host-agent_pulse_session", "new_tok_5678")
    assert extract_session_cookie([h_old, "__Host-agent_pulse_session=; Path=/; Secure"], scheme="https") is None
    assert extract_session_cookie([h_old, "__Host-agent_pulse_session=old_tok_1234; Max-Age=0; Expires=Fri, 31 Dec 2099 23:59:59 GMT"], scheme="https") is None
    assert extract_session_cookie(["agent_pulse_session=old_plain_12; Path=/", "agent_pulse_session=old_plain_12; Max-Age=-10"], scheme="http") is None
    assert extract_session_cookie([h_old, "__Host-agent_pulse_session=x; Expires=Thu, 01 Jan 1970 00:00:00 GMT"], scheme="https") is None
    assert extract_session_cookie([h_old, "__Host-agent_pulse_session=x; Expires=Thu, 01-Jan-1970 00:00:00 GMT"], scheme="https") is None
    # Max-Age > 0 overrides expired Expires; independent slots clear independently; HTTP never picks __Host-.
    assert extract_session_cookie(["__Host-agent_pulse_session=valid_tok_99; Max-Age=3600; Expires=Thu, 01 Jan 1970 00:00:00 GMT"], scheme="https") == ("__Host-agent_pulse_session", "valid_tok_99")
    assert extract_session_cookie(["agent_pulse_session=plain_ok_1234; Path=/", h_old, "__Host-agent_pulse_session=; Max-Age=0; Path=/; Secure"], scheme="https") == ("agent_pulse_session", "plain_ok_1234")
    assert extract_session_cookie(["agent_pulse_session=plain_ok_1234; Path=/", h_old], scheme="http") == ("agent_pulse_session", "plain_ok_1234")

    # P1-4c: _clamp_with_secrets redacts BEFORE slicing across truncation boundary (secret spans idx 45..73, clamp=60).
    boundary_secret = "SECRET_BOUNDARY_TOKEN_987654"
    clamped = _clamp_with_secrets(("A" * 45) + boundary_secret + ("B" * 20), 60, secrets=(boundary_secret,))
    assert "SECRET_BOU" not in clamped and boundary_secret not in clamped and "[REDACTED]" in clamped


def test_agenthub_password_whitespace_bearer_drop_boundary_redaction_locks_and_bounded_login(monkeypatch):
    import threading

    # P1-4a: NEVER .strip() passwords from env, ctx, or login payload.
    spaced_pw = "  lead and trail pw  "
    monkeypatch.setenv("AGENTHUB_API_URL", "https://hub.example.com")
    monkeypatch.setenv("AGENTHUB_EMAIL", "dev@example.com")
    monkeypatch.setenv("AGENTHUB_PASSWORD", spaced_pw)
    monkeypatch.delenv("AGENTHUB_API_TOKEN", raising=False)
    monkeypatch.delenv("AGENTHUB_SESSION_COOKIE", raising=False)
    assert AgentHubConfig.from_env_and_ctx(None).password == spaced_pw

    # P1-4b: 401 relogin when both stale api_token and email/password are configured MUST drop Authorization header.
    seen_reqs = []

    def hybrid_handler(request: httpx.Request) -> httpx.Response:
        seen_reqs.append((request.method, request.url.path, dict(request.headers), request.content))
        if request.url.path == "/v1/auth/login":
            assert json.loads(request.content.decode("utf-8")) == {"email": "dev@example.com", "password": spaced_pw}
            return httpx.Response(200, headers=[("Set-Cookie", "__Host-agent_pulse_session=fresh_sess_987654; Path=/; Secure")])
        if "authorization" in request.headers:
            return httpx.Response(401, text="stale bearer token rejected")
        if request.headers.get("cookie") == "__Host-agent_pulse_session=fresh_sess_987654":
            return httpx.Response(200, json={"sessions": []})
        return httpx.Response(401, text="missing cookie")

    hybrid = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", api_token="stale_bearer_1234", email="dev@example.com", password=spaced_pw),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(hybrid_handler)),
    )
    assert json.loads(hybrid.list_sessions())["ok"] is True
    assert "authorization" in seen_reqs[0][2] and seen_reqs[1][1] == "/v1/auth/login"
    assert "authorization" not in seen_reqs[2][2] and seen_reqs[2][2]["cookie"] == "__Host-agent_pulse_session=fresh_sess_987654"
    assert json.loads(hybrid.list_sessions())["ok"] is True and "authorization" not in seen_reqs[3][2]

    # P1-4c: Secrets straddling HTTP 500 preview slicing (300 login / 400 API) MUST NOT leak partially.
    api_secret, pw_secret = "API_STRADDLE_SECRET_123456", "PW_STRADDLE_SECRET_654321"
    c_api = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", api_token=api_secret),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(lambda _r: httpx.Response(500, text=("X" * 392) + api_secret + "tail"))),
    )
    err_api = json.loads(c_api.list_sessions())["error"]
    assert "API_STRADD" not in err_api and api_secret not in err_api

    c_login = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", email="dev@example.com", password=pw_secret),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(lambda _r: httpx.Response(500, text=("Y" * 292) + pw_secret + "tail"))),
    )
    err_login = json.loads(c_login.list_sessions())["error"]
    assert "PW_STRADD" not in err_login and pw_secret not in err_login

    # P1-4d: Login enforces follow_redirects=False (even if factory enables redirects), 4 MiB cap, and lock split.
    redir_client = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", email="dev@example.com", password="pw"),
        http_client_factory=lambda: httpx.Client(
            transport=httpx.MockTransport(lambda r: httpx.Response(302, headers={"Location": "https://evil.example.com/steal"}) if r.url.path == "/v1/auth/login" else httpx.Response(200, json={"sessions": []})),
            follow_redirects=True,
        ),
    )
    assert "redirect" in json.loads(redir_client.list_sessions())["error"].lower()

    huge_login = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", email="dev@example.com", password="pw"),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(lambda _r: httpx.Response(500, content=b"Z" * (MAX_RESPONSE_BYTES + 1024)))),
    )
    assert "4 mib" in json.loads(huge_login.list_sessions())["error"].lower()

    entered, release, done = threading.Event(), threading.Event(), threading.Event()

    def slow_login(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/v1/auth/login":
            entered.set()
            release.wait(5)
            return httpx.Response(200, headers=[("Set-Cookie", "__Host-agent_pulse_session=slow_tok_123456; Path=/; Secure")])
        return httpx.Response(200, json={"sessions": []})

    lock_client = AgentHubClient(
        AgentHubConfig(api_url="https://hub.example.com", email="dev@example.com", password="slow_password_123"),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(slow_login)),
    )
    t = threading.Thread(target=lock_client.list_sessions)
    t.start()
    assert entered.wait(2)
    rt = threading.Thread(target=lambda: ("slow_password_123" in lock_client._secrets() and lock_client._current_cookie("https") is None and done.set()))
    rt.start()
    assert done.wait(1.0), "_state_lock blocked on slow network login!"
    release.set()
    t.join(5)
    rt.join(5)
