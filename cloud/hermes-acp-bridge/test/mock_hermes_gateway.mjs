import http from "node:http";

/**
 * Local ephemeral-port HTTP server mocking Hermes Gateway (`api_server.py`)
 * and optionally Hermes Dashboard (`web_routers/sessions.py`).
 */
export async function startMockHermesGateway(config = {}) {
  const basePath = (config.basePath ?? "").replace(/\/+$/, "");
  const state = {
    mode: config.mode ?? "gateway", // "gateway" | "dashboard"
    basePath,
    apiKey: config.apiKey ?? null,
    version: config.version ?? "0.10.2",
    healthStatus: config.healthStatus ?? 200,
    sessionsStatus: config.sessionsStatus ?? 200,
    modelOptionsStatus: config.modelOptionsStatus ?? 200,
    redirectTo: config.redirectTo ?? null,
    messagesDescending: config.messagesDescending ?? false,
    messagesOrderOverride: config.messagesOrderOverride ?? null,
    modelOptionsPayload: config.modelOptionsPayload ?? {
      model: "claude-sonnet-4",
      provider: "anthropic",
      providers: [
        {
          slug: "anthropic",
          name: "Anthropic",
          authenticated: true,
          is_current: true,
          models: ["claude-sonnet-4", "claude-opus-4"],
        },
        {
          slug: "openai",
          name: "OpenAI",
          authenticated: true,
          is_current: false,
          models: [{ id: "gpt-5.2", display_name: "GPT-5.2" }],
        },
        {
          slug: "unconfigured-provider",
          name: "Unconfigured",
          authenticated: false,
          models: ["should-not-appear"],
        },
      ],
    },
    v1ModelsPayload: config.v1ModelsPayload ?? {
      object: "list",
      data: [
        { id: "hermes-agent", object: "model", owned_by: "hermes", root: "hermes-agent", parent: null },
        { id: "fast", object: "model", owned_by: "hermes", root: "gpt-5-mini", parent: "hermes-agent" },
      ],
    },
    sessions: config.sessions ?? [
      {
        id: "sess_42",
        title: "Investigate deploy pipeline",
        cwd: "/srv/workspace/app",
        model: "anthropic:claude-sonnet-4",
        last_active: 1764148354,
        ended_at: null,
        archived: false,
        hidden: false,
        is_internal_child: false,
      },
      {
        id: "sess_running",
        preview: "Running tests in CI",
        model: "openai:gpt-5.2",
        model_config: { cwd: "/srv/workspace/ci" },
        started_at: "2026-11-26T01:00:00Z",
        is_running: true,
      },
      {
        id: "sess_hidden_child",
        title: "Internal delegate",
        is_internal_child: true,
      },
    ],
    messagesBySession: config.messagesBySession ?? {
      sess_42: [
        {
          id: 1,
          role: "user",
          content: "Check disk usage and summarize.",
          timestamp: 1764148300,
        },
        {
          id: 2,
          role: "assistant",
          reasoning_content: "I should run df -h to inspect disk partitions.",
          content: "Running a quick disk check now.",
          tool_calls: [
            {
              id: "call_df_1",
              type: "function",
              function: {
                name: "terminal",
                arguments: JSON.stringify({ command: "df -h /" }),
              },
            },
          ],
          timestamp: 1764148310,
        },
        {
          id: 3,
          role: "tool",
          tool_call_id: "call_df_1",
          tool_name: "terminal",
          content: "Filesystem Size Used Avail Use%\n/dev/sda1 80G 20G 60G 25%\n" + "X".repeat(6000),
          timestamp: 1764148312,
        },
        {
          id: 4,
          role: "assistant",
          content: "Root volume is at 25% utilization (60G free).",
          timestamp: 1764148315,
        },
      ],
    },
    delayMs: config.delayMs ?? 0,
    requests: [],
  };

  const server = http.createServer(async (req, res) => {
    const parsedUrl = new URL(req.url, "http://127.0.0.1");
    state.requests.push({
      method: req.method,
      pathname: parsedUrl.pathname,
      search: parsedUrl.search,
      headers: { ...req.headers },
    });

    if (state.delayMs > 0) {
      await new Promise((r) => setTimeout(r, state.delayMs));
    }

    if (state.redirectTo) {
      res.writeHead(302, { Location: state.redirectTo });
      res.end();
      return;
    }

    const sendJson = (status, body) => {
      res.writeHead(status, { "Content-Type": "application/json" });
      res.end(JSON.stringify(body));
    };

    let routePath = parsedUrl.pathname;
    if (state.basePath) {
      if (!routePath.startsWith(`${state.basePath}/`) && routePath !== state.basePath) {
        return sendJson(404, { error: { message: `Outside basePath: ${routePath}` } });
      }
      routePath = routePath.slice(state.basePath.length) || "/";
    }

    if (state.mode === "dashboard" && routePath === "/api/health") {
      if (state.healthStatus !== 200) {
        return sendJson(state.healthStatus, { error: "unhealthy" });
      }
      return sendJson(200, {
        status: "ok",
        platform: "hermes-dashboard",
        version: state.version,
      });
    }

    if (state.mode !== "dashboard" && routePath === "/health") {
      if (state.healthStatus !== 200) {
        return sendJson(state.healthStatus, { error: "unhealthy" });
      }
      return sendJson(200, {
        status: "ok",
        platform: "hermes-agent",
        version: state.version,
      });
    }

    if (state.apiKey) {
      const auth = req.headers.authorization;
      if (auth !== `Bearer ${state.apiKey}`) {
        return sendJson(401, { error: { message: "Unauthorized", type: "auth_error" } });
      }
    }

    if (routePath === "/api/sessions") {
      if (state.sessionsStatus !== 200) {
        return sendJson(state.sessionsStatus, { error: { message: "Sessions error" } });
      }
      if (state.mode === "dashboard") {
        return sendJson(200, { sessions: state.sessions, total: state.sessions.length });
      }
      return sendJson(200, {
        object: "list",
        data: state.sessions,
        limit: 50,
        offset: 0,
        has_more: false,
      });
    }

    const msgMatch = routePath.match(/^\/api\/sessions\/([^/]+)\/messages$/);
    if (msgMatch) {
      const sid = decodeURIComponent(msgMatch[1]);
      if (!Object.prototype.hasOwnProperty.call(state.messagesBySession, sid)) {
        return sendJson(404, { error: { message: `Session not found: ${sid}` } });
      }
      const rows = state.messagesBySession[sid];
      const limit = Number(parsedUrl.searchParams.get("limit") ?? 500) || 500;
      const offset = Number(parsedUrl.searchParams.get("offset") ?? 0) || 0;
      const order = parsedUrl.searchParams.get("order") === "latest" ? "latest" : "oldest";

      if (state.mode === "dashboard") {
        return sendJson(200, { session_id: sid, messages: rows });
      }
      let sliced;
      if (state.messagesDescending) {
        sliced = rows.slice().reverse().slice(offset, offset + limit);
      } else if (order === "latest") {
        const end = Math.max(0, rows.length - offset);
        const start = Math.max(0, end - limit);
        sliced = rows.slice(start, end);
      } else {
        sliced = rows.slice(offset, offset + limit);
      }
      const reportedOrder = state.messagesOrderOverride ?? order;
      return sendJson(200, {
        object: "list",
        session_id: sid,
        data: sliced,
        pagination: { limit, offset, order: reportedOrder, returned: sliced.length },
      });
    }

    if (routePath === "/api/model/options") {
      if (state.modelOptionsStatus !== 200) {
        return sendJson(state.modelOptionsStatus, { error: { message: "Model options failed" } });
      }
      return sendJson(200, state.modelOptionsPayload);
    }

    if (routePath === "/v1/models") {
      return sendJson(200, state.v1ModelsPayload);
    }

    return sendJson(404, { error: { message: `Not found: ${routePath}` } });
  });

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  const baseUrl = `http://127.0.0.1:${address.port}${basePath}`;

  return {
    baseUrl,
    state,
    close: () =>
      new Promise((resolve) => {
        server.closeAllConnections?.();
        server.close(() => resolve());
      }),
  };
}
