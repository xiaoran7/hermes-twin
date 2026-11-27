import test from "node:test";
import assert from "node:assert/strict";

import { createHermesApiClient, HermesApiClient, HermesApiError, stripSessionPrefix } from "../hermes_api.mjs";
import { startMockHermesGateway } from "./mock_hermes_gateway.mjs";

test("stripSessionPrefix strips leading hermes: and hermes_ only", () => {
  assert.equal(stripSessionPrefix("hermes:sess_42"), "sess_42");
  assert.equal(stripSessionPrefix("hermes_sess_42"), "sess_42");
  assert.equal(stripSessionPrefix("hermes:telegram:12345"), "telegram:12345");
  assert.equal(stripSessionPrefix("hermes_telegram_12345"), "telegram_12345");
  assert.equal(stripSessionPrefix("  hermes:abc_1  "), "abc_1");
  assert.equal(stripSessionPrefix("plain_session"), "plain_session");
  assert.equal(stripSessionPrefix("codex:other"), "codex:other");
  assert.equal(stripSessionPrefix(null), "");
});

test("HermesApiClient rejects invalid schemes and embedded URL credentials", () => {
  assert.throws(() => new HermesApiClient({ gatewayUrl: "file:///etc/passwd" }), HermesApiError);
  assert.throws(() => new HermesApiClient({ gatewayUrl: "ftp://127.0.0.1:8642" }), HermesApiError);
  assert.throws(() => new HermesApiClient({ gatewayUrl: "http://user:pass@127.0.0.1:8642" }), HermesApiError);
  assert.throws(() => new HermesApiClient({ dashboardUrl: "javascript:alert(1)" }), HermesApiError);
});

test("HermesApiClient preserves baseUrl subpaths when joining API paths", async () => {
  const gw = await startMockHermesGateway({ basePath: "/hermes" });
  try {
    const client = new HermesApiClient({ gatewayUrl: gw.baseUrl });
    const health = await client.checkHealth();
    assert.equal(health.ok, true);
    const sessions = await client.listSessions();
    assert.equal(sessions.length, 2);
    const rows = await client.getSessionMessages("hermes_sess_42");
    assert.equal(rows.length, 4);

    assert.ok(gw.state.requests.some((r) => r.pathname === "/hermes/health"));
    assert.ok(gw.state.requests.some((r) => r.pathname === "/hermes/api/sessions"));
    assert.ok(gw.state.requests.some((r) => r.pathname === "/hermes/api/sessions/sess_42/messages"));
  } finally {
    await gw.close();
  }
});

test("HermesApiClient handles auth, health, sessions, latest messages ordering, and /api/model/options", async () => {
  const manyMessages = Array.from({ length: 600 }, (_, i) => ({
    id: i + 1,
    role: i % 2 === 0 ? "user" : "assistant",
    content: `msg-${i + 1}`,
    timestamp: 1764140000 + i,
  }));
  const gw = await startMockHermesGateway({
    apiKey: "secret-test-key",
    messagesBySession: {
      sess_42: [
        { id: 1, role: "user", content: "first", timestamp: 1764148300 },
        { id: 2, role: "assistant", content: "second", timestamp: 1764148310 },
        { id: 3, role: "user", content: "third", timestamp: 1764148312 },
        { id: 4, role: "assistant", content: "fourth", timestamp: 1764148315 },
      ],
      sess_long: manyMessages,
    },
  });
  try {
    const client = new HermesApiClient({
      gatewayUrl: gw.baseUrl,
      apiKey: "secret-test-key",
      defaultCwd: "/fallback/cwd",
    });

    const health = await client.checkHealth();
    assert.equal(health.ok, true);
    assert.equal(health.version, "0.10.2");

    const sessions = await client.listSessions();
    assert.equal(sessions.length, 2);
    assert.equal(sessions[0].id, "sess_42");
    assert.equal(sessions[0].title, "Investigate deploy pipeline");
    assert.equal(sessions[0].cwd, "/srv/workspace/app");
    assert.deepEqual(sessions[0].status, { type: "idle" });
    assert.equal(sessions[0].resumable, true);
    assert.equal(sessions[0].model, "anthropic:claude-sonnet-4");

    assert.equal(sessions[1].id, "sess_running");
    assert.equal(sessions[1].title, "Running tests in CI");
    assert.equal(sessions[1].cwd, "/srv/workspace/ci");
    assert.deepEqual(sessions[1].status, { type: "running" });

    const models = await client.listModels();
    assert.equal(models.length, 3);
    assert.deepEqual(models[0], {
      id: "anthropic:claude-sonnet-4",
      name: "claude-sonnet-4",
      display_name: "Anthropic · claude-sonnet-4",
      provider: "anthropic",
    });
    assert.deepEqual(models[2], {
      id: "openai:gpt-5.2",
      name: "gpt-5.2",
      display_name: "GPT-5.2",
      provider: "openai",
    });

    // Long session > 500 messages: Gateway returns order=latest slice in ascending chronological order (101..600)
    // and client passes include_compacted=1 without reversing ascending rows!
    const recentRows = await client.getSessionMessages("hermes:sess_long");
    assert.equal(recentRows.length, 500);
    assert.equal(recentRows[0].id, 101);
    assert.equal(recentRows[499].id, 600);

    const msgReq = gw.state.requests.find((r) => r.pathname === "/api/sessions/sess_long/messages");
    assert.ok(msgReq, "expected request with stripped hermes: prefix");
    assert.match(msgReq.search, /order=latest/);
    assert.match(msgReq.search, /include_compacted=1/);
    assert.equal(msgReq.headers.authorization, "Bearer secret-test-key");
  } finally {
    await gw.close();
  }
});

test("HermesApiClient defaultCwd defaults to '.' unless HERMES_DEFAULT_CWD is set, and getSessionMessages handles equal timestamps vs descending payloads", async () => {
  const equalTsMessages = [
    { role: "user", content: "step 1", timestamp: 1764148300 },
    { role: "assistant", content: "step 2", timestamp: 1764148300 },
    { role: "user", content: "step 3", timestamp: 1764148300 },
  ];
  const gw = await startMockHermesGateway({
    sessions: [{ id: "sess_no_cwd", title: "No CWD" }],
    messagesBySession: { sess_eq: equalTsMessages },
  });
  const descGw = await startMockHermesGateway({
    messagesDescending: true,
    messagesOrderOverride: "desc",
    messagesBySession: {
      sess_desc: [
        { id: 1, role: "user", content: "older", timestamp: 1764148300 },
        { id: 2, role: "assistant", content: "newer", timestamp: 1764148305 },
      ],
    },
  });

  try {
    const defaultClient = createHermesApiClient({ HERMES_GATEWAY_URL: gw.baseUrl });
    assert.equal(defaultClient.defaultCwd, ".");
    const sessions = await defaultClient.listSessions();
    assert.equal(sessions[0].cwd, ".");

    const envCwdClient = createHermesApiClient({
      HERMES_GATEWAY_URL: gw.baseUrl,
      HERMES_DEFAULT_CWD: "/custom/workspace",
    });
    assert.equal(envCwdClient.defaultCwd, "/custom/workspace");

    // Equal timestamps with pagination.order === "latest" MUST NOT be reversed!
    const eqRows = await defaultClient.getSessionMessages("sess_eq");
    assert.deepEqual(
      eqRows.map((r) => r.content),
      ["step 1", "step 2", "step 3"],
    );

    // Explicitly descending payload IS reversed to chronological ascending!
    const descClient = new HermesApiClient({ gatewayUrl: descGw.baseUrl });
    const descRows = await descClient.getSessionMessages("sess_desc");
    assert.deepEqual(
      descRows.map((r) => r.id),
      [1, 2],
    );
  } finally {
    await gw.close();
    await descGw.close();
  }
});

test("HermesApiClient rejects redirects and caps response size", async () => {
  const redirectGw = await startMockHermesGateway({ redirectTo: "http://127.0.0.1:9999/steal" });
  try {
    const client = new HermesApiClient({ gatewayUrl: redirectGw.baseUrl });
    await assert.rejects(() => client.listSessions(), HermesApiError);
  } finally {
    await redirectGw.close();
  }

  const hugeGw = await startMockHermesGateway({
    sessions: Array.from({ length: 10 }, (_, i) => ({ id: `s-${i}`, title: "X".repeat(1000) })),
  });
  try {
    const cappedClient = new HermesApiClient({ gatewayUrl: hugeGw.baseUrl, maxResponseBytes: 2048 });
    await assert.rejects(() => cappedClient.listSessions(), /exceeded .* byte limit/i);
  } finally {
    await hugeGw.close();
  }
});

test("HermesApiClient falls back to /v1/models when /api/model/options fails", async () => {
  const gw = await startMockHermesGateway({ modelOptionsStatus: 500 });
  try {
    const client = new HermesApiClient({ gatewayUrl: gw.baseUrl });
    const models = await client.listModels();
    assert.equal(models.length, 2);
    assert.equal(models[0].id, "hermes-agent");
    assert.equal(models[1].id, "fast");
    assert.equal(models[1].name, "gpt-5-mini");
    assert.equal(models[1].display_name, "fast (gpt-5-mini)");
    assert.equal(models[1].provider, "hermes");
  } finally {
    await gw.close();
  }
});

test("HermesApiClient falls back to dashboardUrl on network/5xx and probes /api/health, but NOT on 4xx", async () => {
  const dashboard = await startMockHermesGateway({ mode: "dashboard", version: "0.10.2-dash" });
  const authGw = await startMockHermesGateway({ apiKey: "real-secret" });
  try {
    // Unreachable gateway -> dashboard fallback + /api/health probe
    const fallbackClient = new HermesApiClient({
      gatewayUrl: "http://127.0.0.1:1",
      dashboardUrl: dashboard.baseUrl,
      timeoutMs: 1000,
    });

    const health = await fallbackClient.checkHealth();
    assert.equal(health.ok, true);
    assert.equal(health.version, "0.10.2-dash");
    assert.ok(dashboard.state.requests.some((r) => r.pathname === "/api/health"));

    const sessions = await fallbackClient.listSessions();
    assert.equal(sessions.length, 2);
    assert.equal(sessions[0].id, "sess_42");

    // Chronological dashboard messages stay oldest-to-newest
    const rows = await fallbackClient.getSessionMessages("hermes:sess_42");
    assert.equal(rows.length, 4);
    assert.equal(rows[0].id, 1);
    assert.equal(rows[3].id, 4);

    // 401 from primary gateway must NOT fall back to dashboard
    const beforeDashCount = dashboard.state.requests.length;
    const wrongAuthClient = new HermesApiClient({
      gatewayUrl: authGw.baseUrl,
      dashboardUrl: dashboard.baseUrl,
      apiKey: "wrong-token",
    });
    await assert.rejects(() => wrongAuthClient.listSessions(), (err) => err instanceof HermesApiError && err.status === 401);
    assert.equal(dashboard.state.requests.length, beforeDashCount, "4xx must not trigger dashboard fallback");
  } finally {
    await dashboard.close();
    await authGw.close();
  }
});

test("HermesApiClient skips non-primitive object IDs without [object Object] coercion", async () => {
  const gw = await startMockHermesGateway({
    sessions: [
      { id: { nested: 1 }, title: "Bogus object id" },
      { id: ["arr"], title: "Bogus array id" },
      { id: 12345, title: "Valid numeric id" },
    ],
    modelOptionsPayload: {
      providers: [
        {
          slug: { bad: true },
          name: "Bad",
          authenticated: true,
          models: [{ id: { obj: 1 } }, "good-model"],
        },
      ],
    },
  });
  try {
    const client = new HermesApiClient({ gatewayUrl: gw.baseUrl });
    const sessions = await client.listSessions();
    assert.equal(sessions.length, 1);
    assert.equal(sessions[0].id, "12345");

    const models = await client.listModels();
    assert.equal(models.length, 1);
    assert.equal(models[0].id, "good-model");
    assert.equal(models[0].provider, undefined);
  } finally {
    await gw.close();
  }
});

test("HermesApiClient enforces request timeout", async () => {
  const slowGw = await startMockHermesGateway({ delayMs: 400 });
  try {
    const client = new HermesApiClient({ gatewayUrl: slowGw.baseUrl, timeoutMs: 80 });
    await assert.rejects(() => client.listSessions(), /timed out/i);
  } finally {
    await slowGw.close();
  }
});
