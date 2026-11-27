import test from "node:test";
import assert from "node:assert/strict";

import {
  boundText,
  DEFAULT_MAX_HISTORY_ITEMS,
  extractTextContent,
  mapTranscriptToItems,
} from "../history_mapper.mjs";

test("mapTranscriptToItems maps user, thinking, assistant, and matched tool calls", () => {
  const rows = [
    { role: "system", content: "You are Hermes." },
    { role: "user", content: "List files in /tmp", timestamp: 1764148300 },
    {
      role: "assistant",
      reasoning_content: "Let me inspect /tmp using terminal.",
      content: "Checking `/tmp` now.",
      tool_calls: [
        {
          id: "call_1",
          type: "function",
          function: { name: "terminal", arguments: JSON.stringify({ command: "ls -la /tmp" }) },
        },
        {
          id: "call_2",
          type: "function",
          function: { name: "read_file", arguments: JSON.stringify({ path: "/tmp/a.txt" }) },
        },
      ],
      timestamp: 1764148305,
    },
    {
      role: "tool",
      tool_call_id: "call_1",
      tool_name: "terminal",
      content: "a.txt\nb.txt",
    },
    {
      role: "tool",
      tool_call_id: "call_2",
      tool_name: "read_file",
      content: JSON.stringify({ error: "Permission denied" }),
    },
    {
      role: "assistant",
      display_kind: "hidden",
      content: "Compaction scaffolding that must be hidden",
    },
    {
      role: "assistant",
      reasoning: "Fallback reasoning key works too.",
      content: "Found `a.txt` and `b.txt`, though `a.txt` was unreadable.",
    },
  ];

  const items = mapTranscriptToItems(rows);
  assert.equal(items.length, 7);

  assert.equal(items[0].type, "userMessage");
  assert.equal(items[0].text, "List files in /tmp");
  assert.ok(items[0].timestamp.endsWith("Z"));

  assert.equal(items[1].type, "thinking");
  assert.equal(items[1].text, "Let me inspect /tmp using terminal.");

  assert.equal(items[2].type, "agentMessage");
  assert.equal(items[2].text, "Checking `/tmp` now.");

  assert.equal(items[3].type, "commandExecution");
  assert.equal(items[3].command, "ls -la /tmp");
  assert.equal(items[3].output, "a.txt\nb.txt");
  assert.equal(items[3].status, "completed");
  assert.equal(items[3].text, "ls -la /tmp\na.txt\nb.txt");

  assert.equal(items[4].type, "commandExecution");
  assert.equal(items[4].toolName, "read_file");
  assert.match(items[4].command, /^read_file\(path="\/tmp\/a\.txt"\)$/);
  assert.equal(items[4].status, "failed");

  assert.equal(items[5].type, "thinking");
  assert.equal(items[5].text, "Fallback reasoning key works too.");

  assert.equal(items[6].type, "agentMessage");
  assert.equal(items[6].text, "Found `a.txt` and `b.txt`, though `a.txt` was unreadable.");
});

test("mapTranscriptToItems supports Anthropic {type:'thinking', thinking:'...'} content blocks", () => {
  const rows = [
    {
      role: "assistant",
      content: [
        { type: "thinking", thinking: "Step 1: analyze requirements." },
        { type: "text", text: "Here is the final answer." },
      ],
      timestamp: 1764148400,
    },
  ];

  const items = mapTranscriptToItems(rows);
  assert.equal(items.length, 2);
  assert.equal(items[0].type, "thinking");
  assert.equal(items[0].text, "Step 1: analyze requirements.");
  assert.equal(items[1].type, "agentMessage");
  assert.equal(items[1].text, "Here is the final answer.");
});

test("mapTranscriptToItems caps output items to 500 keeping the most recent turns", () => {
  const rows = Array.from({ length: 650 }, (_, i) => ({
    role: "user",
    content: `turn-${i + 1}`,
  }));
  const items = mapTranscriptToItems(rows);
  assert.equal(items.length, DEFAULT_MAX_HISTORY_ITEMS);
  assert.equal(items[0].text, "turn-151");
  assert.equal(items[items.length - 1].text, "turn-650");
});

test("mapTranscriptToItems bounds huge tool outputs while preserving head and tail", () => {
  const hugeOutput = "HEAD_MARKER\n" + "A".repeat(20_000) + "\nTAIL_MARKER_EXIT_0";
  const items = mapTranscriptToItems(
    [
      {
        role: "assistant",
        tool_calls: [
          { id: "c1", function: { name: "terminal", arguments: '{"command":"cat huge.log"}' } },
        ],
      },
      {
        role: "tool",
        tool_call_id: "c1",
        tool_name: "terminal",
        content: hugeOutput,
      },
    ],
    { maxToolOutputChars: 512 },
  );

  assert.equal(items.length, 1);
  assert.equal(items[0].type, "commandExecution");
  assert.equal(items[0].truncated, true);
  assert.ok(items[0].output.length <= 512, `expected <= 512 chars, got ${items[0].output.length}`);
  assert.ok(items[0].output.includes("HEAD_MARKER"));
  assert.ok(items[0].output.includes("TAIL_MARKER_EXIT_0"));
  assert.match(items[0].output, /truncated \d+ chars/);
});

test("extractTextContent handles multimodal content arrays and display_content", () => {
  const text = extractTextContent([
    { type: "text", text: "Look at this screenshot:" },
    { type: "image_url", image_url: { url: "data:image/png;base64,AAAA" } },
  ]);
  assert.equal(text, "Look at this screenshot:\n[image]");

  const items = mapTranscriptToItems([
    { role: "user", content: "[Steer wrapper]", display_content: "Actual user steer text" },
    { role: "tool", tool_call_id: "orphan_1", tool_name: "search", content: "orphan output" },
  ]);
  assert.equal(items[0].type, "userMessage");
  assert.equal(items[0].text, "Actual user steer text");
  assert.equal(items[1].type, "commandExecution");
  assert.equal(items[1].command, "search");
  assert.equal(items[1].output, "orphan output");
});

test("boundText never splits UTF-16 surrogate pairs in head or head+tail truncation", () => {
  const emojis = "🚀".repeat(200);
  for (const limit of [5, 11, 51, 129, 131, 201]) {
    const headOnly = boundText(emojis, limit, { preserveTail: false });
    assert.equal(headOnly.truncated, true);
    assert.ok(headOnly.text.length <= limit);
    assert.equal(headOnly.text.isWellFormed(), true, `lone surrogate in headOnly limit=${limit}`);

    const headTail = boundText(emojis, limit, { preserveTail: true });
    assert.equal(headTail.truncated, true);
    assert.ok(headTail.text.length <= limit);
    assert.equal(headTail.text.isWellFormed(), true, `lone surrogate in headTail limit=${limit}`);
  }
});

test("boundText strictly enforces small limits without throwing", () => {
  const small = boundText("abcdefghijklmnopqrstuvwxyz", 10);
  assert.equal(small.truncated, true);
  assert.ok(small.text.length <= 10);
});

test("mapTranscriptToItems preserves chronological order across compacted rows with identical timestamps", () => {
  const sameTs = 1764149000;
  const rows = [
    { role: "user", content: "Compacted question", compacted: 1, timestamp: sameTs },
    {
      role: "assistant",
      content: "Running check",
      compacted: 1,
      timestamp: sameTs,
      tool_calls: [{ id: "tc_eq", function: { name: "bash", arguments: '{"command":"uname -a"}' } }],
    },
    { role: "tool", tool_call_id: "tc_eq", tool_name: "bash", content: "Linux host", compacted: 1, timestamp: sameTs },
    { role: "assistant", content: "Final answer after compaction", timestamp: sameTs },
  ];
  const items = mapTranscriptToItems(rows);
  assert.deepEqual(
    items.map((i) => i.type),
    ["userMessage", "agentMessage", "commandExecution", "agentMessage"],
  );
  assert.equal(items[2].status, "completed");
  assert.equal(items[2].output, "Linux host");
  assert.equal(items[3].text, "Final answer after compaction");
});
