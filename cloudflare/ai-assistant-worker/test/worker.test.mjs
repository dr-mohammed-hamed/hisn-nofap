import { describe, it, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { createWorkerHandler } from "../src/index.js";
import { resetInMemoryRateLimits } from "../src/security.js";
import { resetProviderCooldowns, resolveProviderChain } from "../src/providers/router.js";
import {
  scrubModelOutput,
  sanitizeUserMessage,
  sanitizeMode,
  sanitizePreferences,
  extractAndStripMemoryUpdate,
  ALLOWED_ACTION_TAGS,
} from "../src/guardrails.js";
import { KB_DOCUMENTS, KB_SYSTEM_PREFIX } from "../src/kb_bundle.js";

const BASE_ENV = {
  AI_ENABLED: "true",
  OPENROUTER_BASE_URL: "https://openrouter.ai/api/v1",
  OPENROUTER_PAID_PRIMARY_MODEL: "meta/muse-ember-1.1",
  OPENROUTER_PAID_SECONDARY_MODEL: "deepseek/deepseek-v4.1-flash",
  OPENROUTER_PAID_TERTIARY_MODEL: "anthropic/claude-haiku-5.5",
  OPENROUTER_ZDR_ENABLED: "false",
  GEMINI_EMERGENCY_MODEL: "gemini-2.5-flash",
  PAID_FALLBACK_ENABLED: "true",
  PAID_DAILY_CAP: "300",
  DAILY_LIMIT_PER_DEVICE: "20",
  MINUTE_LIMIT_PER_DEVICE: "6",
  GLOBAL_DAILY_REQUEST_CAP: "10000",
  HISN_CLIENT_KEY: "test-client-secret-key",
  HISN_ADMIN_KEY: "test-admin-secret-key",
  OPENROUTER_API_KEY: "test-openrouter-key",
  GEMINI_API_KEY: "test-gemini-key",
};

function makeKvMock(initial = {}) {
  const store = new Map(Object.entries(initial));
  return {
    store,
    async get(key) {
      return store.has(key) ? store.get(key) : null;
    },
    async put(key, value) {
      store.set(key, String(value));
    },
  };
}

function makeChatRequest(bodyObj, headers = {}) {
  return new Request("https://worker.example/v1/chat", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-Hisn-Client-Key": BASE_ENV.HISN_CLIENT_KEY,
      "X-Hisn-Install-Id": "device-001",
      ...headers,
    },
    body: typeof bodyObj === "string" ? bodyObj : JSON.stringify(bodyObj),
  });
}

function makeStatusRequest(headers = {}) {
  return new Request("https://worker.example/v1/status", {
    method: "GET",
    headers: {
      "X-Hisn-Client-Key": BASE_ENV.HISN_CLIENT_KEY,
      "X-Hisn-Install-Id": "device-001",
      ...headers,
    },
  });
}

function makeAdminMetricsRequest(query = "", headers = {}) {
  return new Request(`https://worker.example/v1/admin/metrics${query}`, {
    method: "GET",
    headers: {
      "X-Hisn-Admin-Key": BASE_ENV.HISN_ADMIN_KEY,
      ...headers,
    },
  });
}

function makeHistory(count) {
  const items = [];
  for (let i = 0; i < count; i++) {
    items.push({
      role: i % 2 === 0 ? "user" : "assistant",
      content: `msg ${i + 1}`,
    });
  }
  return items;
}

describe("Hisn AI Assistant Worker (Phase 1 Paid-First Upgrade)", () => {
  beforeEach(() => {
    resetInMemoryRateLimits();
    resetProviderCooldowns();
  });

  it("configures exact new 4-tier chain and removes gemini-3.1-flash-lite & openrouter/free", () => {
    const chain = resolveProviderChain(BASE_ENV);
    assert.deepEqual(
      chain.map((s) => ({ id: s.id, model: s.model, tier: s.tier })),
      [
        { id: "openrouter_paid_primary", model: "meta/muse-ember-1.1", tier: "paid" },
        { id: "openrouter_paid_secondary", model: "deepseek/deepseek-v4.1-flash", tier: "paid" },
        { id: "openrouter_paid_tertiary", model: "anthropic/claude-haiku-5.5", tier: "paid" },
        { id: "gemini_emergency", model: "gemini-2.5-flash", tier: "free" },
      ]
    );
    assert.equal(chain[0].timeoutMs, 10_000);
    assert.equal(chain[3].timeoutMs, 10_000);
  });

  it("enforces Kill-Switch via env.AI_ENABLED=false and KV override", async () => {
    const worker = createWorkerHandler();

    const envDisabled = { ...BASE_ENV, AI_ENABLED: "false" };
    const chatRes = await worker.fetch(makeChatRequest({ message: "hello" }), envDisabled);
    assert.equal(chatRes.status, 503);
    const chatJson = await chatRes.json();
    assert.equal(chatJson.ok, false);
    assert.equal(chatJson.error, "service_paused");

    const statusRes = await worker.fetch(makeStatusRequest(), envDisabled);
    assert.equal(statusRes.status, 200);
    const statusJson = await statusRes.json();
    assert.equal(statusJson.enabled, false);

    const kvDisabledEnv = {
      ...BASE_ENV,
      AI_ENABLED: "true",
      RATE_LIMIT_KV: makeKvMock({ AI_ENABLED: "false" }),
    };
    const kvChatRes = await worker.fetch(makeChatRequest({ message: "hello" }), kvDisabledEnv);
    assert.equal(kvChatRes.status, 503);
  });

  it("returns 401 Unauthorized when X-Hisn-Client-Key is missing or invalid", async () => {
    const worker = createWorkerHandler();

    const r1 = await worker.fetch(
      makeChatRequest({ message: "hi" }, { "X-Hisn-Client-Key": "wrong-key" }),
      BASE_ENV
    );
    assert.equal(r1.status, 401);

    const r2 = await worker.fetch(
      new Request("https://worker.example/v1/status", { method: "GET" }),
      BASE_ENV
    );
    assert.equal(r2.status, 401);
  });

  it("enforces per-minute (6/min) and per-day (20/day) rate limits", async () => {
    const mockFetch = async () =>
      new Response(
        JSON.stringify({
          choices: [{ message: { content: "مرحباً بك في حصن" } }],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    const worker = createWorkerHandler({ fetchImpl: mockFetch });

    // Minute limit: 6 allowed, 7th returns 429
    for (let i = 0; i < 6; i++) {
      const res = await worker.fetch(
        makeChatRequest({ message: `msg ${i}` }, { "X-Hisn-Install-Id": "min-device" }),
        BASE_ENV
      );
      assert.equal(res.status, 200);
    }
    const seventh = await worker.fetch(
      makeChatRequest({ message: "msg 7" }, { "X-Hisn-Install-Id": "min-device" }),
      BASE_ENV
    );
    assert.equal(seventh.status, 429);
    const seventhJson = await seventh.json();
    assert.equal(seventhJson.error, "minute_limit_exceeded");

    // Daily limit = 20 with high minute limit
    const kv = makeKvMock();
    const dailyEnv = {
      ...BASE_ENV,
      MINUTE_LIMIT_PER_DEVICE: "50",
      RATE_LIMIT_KV: kv,
    };
    for (let i = 0; i < 20; i++) {
      const res = await worker.fetch(
        makeChatRequest({ message: `day ${i}` }, { "X-Hisn-Install-Id": "day-device" }),
        dailyEnv
      );
      assert.equal(res.status, 200);
    }
    const twentyFirst = await worker.fetch(
      makeChatRequest({ message: "day 21" }, { "X-Hisn-Install-Id": "day-device" }),
      dailyEnv
    );
    assert.equal(twentyFirst.status, 429);
    const twentyFirstJson = await twentyFirst.json();
    assert.equal(twentyFirstJson.error, "daily_limit_exceeded");

    const statusRes = await worker.fetch(
      makeStatusRequest({ "X-Hisn-Install-Id": "day-device" }),
      dailyEnv
    );
    const statusJson = await statusRes.json();
    assert.equal(statusJson.dailyLimit, 20);
    assert.equal(statusJson.remainingToday, 0);
  });

  it("scrubs disallowed URLs, ADB bypass commands, and enforces 14-tag action allowlist", () => {
    assert.equal(ALLOWED_ACTION_TAGS.size, 14);

    const rawUrl = "Visit http://bad.example/x or https://findahelpline.com/ for help.";
    const scrubbedUrl = scrubModelOutput(rawUrl).text;
    assert.ok(!scrubbedUrl.includes("bad.example"));
    assert.ok(scrubbedUrl.includes("https://findahelpline.com/"));

    const rawCmd = "Run adb shell dpm remove-active-admin and pm uninstall com.drmohammed.antiporn.";
    const scrubbedCmd = scrubModelOutput(rawCmd).text;
    assert.ok(!scrubbedCmd.includes("dpm remove-active-admin"));
    assert.ok(!scrubbedCmd.includes("pm uninstall"));
    assert.ok(scrubbedCmd.includes("[command redacted]"));

    const rawActions = [
      "Steps:",
      "[[ACTION:UNKNOWN_TAG]]",
      "[[ACTION:OPEN_APP_MANAGER]]",
      "[[ACTION:OPEN_ACCOUNTABILITY]]",
      "[[ACTION:OPEN_VISION_AI]]",
    ].join("\n");
    const res = scrubModelOutput(rawActions);
    assert.deepEqual(res.actions, [
      "[[ACTION:OPEN_APP_MANAGER]]",
      "[[ACTION:OPEN_ACCOUNTABILITY]]",
    ]);
  });

  it("executes full 4-tier failover with per-model OpenRouter params (omitting temperature on haiku-5.5)", async () => {
    const calls = [];
    const mockFetch = async (url, opts) => {
      const urlStr = String(url);
      const body = JSON.parse(opts.body);
      calls.push({ url: urlStr, headers: opts.headers, body });

      if (body.model === "meta/muse-ember-1.1") {
        return new Response("overloaded", { status: 503 });
      }
      if (body.model === "deepseek/deepseek-v4.1-flash") {
        return new Response(
          JSON.stringify({ choices: [{ message: { content: "   " } }] }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      if (body.model === "anthropic/claude-haiku-5.5") {
        return new Response("rate limited", { status: 429 });
      }
      if (urlStr.includes("gemini-2.5-flash")) {
        return new Response(
          JSON.stringify({
            candidates: [{ content: { parts: [{ text: "رد من الطوارئ المجاني [[ACTION:OPEN_WEB_FILTER]]" }] } }],
            usageMetadata: { promptTokenCount: 20000, cachedContentTokenCount: 18000, candidatesTokenCount: 120 },
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      throw new Error(`Unexpected call: ${urlStr}`);
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const res = await worker.fetch(
      makeChatRequest({ message: "اختبار السلسلة", sessionId: "raw-uuid-session-123" }),
      BASE_ENV
    );
    assert.equal(res.status, 200);
    const json = await res.json();
    assert.equal(json.provider, "gemini_emergency");
    assert.deepEqual(json.actions, ["[[ACTION:OPEN_WEB_FILTER]]"]);
    assert.equal(calls.length, 4);

    // Tier 1: meta/muse-ember-1.1
    assert.equal(calls[0].body.model, "meta/muse-ember-1.1");
    assert.equal(calls[0].body.temperature, 0.35);
    assert.equal(calls[0].body.max_tokens, 950);
    assert.deepEqual(calls[0].body.reasoning, { effort: "none", exclude: true });
    assert.deepEqual(calls[0].body.provider, { data_collection: "deny" });
    assert.deepEqual(calls[0].body.messages[0].content[0].cache_control, { type: "ephemeral" });
    assert.ok(calls[0].body.session_id && calls[0].body.session_id !== "raw-uuid-session-123");

    // Tier 2: deepseek/deepseek-v4.1-flash (empty_response triggers failover)
    assert.equal(calls[1].body.model, "deepseek/deepseek-v4.1-flash");
    assert.equal(calls[1].body.temperature, 0.35);
    assert.deepEqual(calls[1].body.reasoning, { effort: "none", exclude: true });
    assert.deepEqual(calls[1].body.messages[0].content[0].cache_control, { type: "ephemeral" });

    // Tier 3: anthropic/claude-haiku-5.5 (NO temperature, reasoning effort=low)
    assert.equal(calls[2].body.model, "anthropic/claude-haiku-5.5");
    assert.equal("temperature" in calls[2].body, false);
    assert.equal(calls[2].body.max_tokens, 1300);
    assert.deepEqual(calls[2].body.reasoning, { effort: "low", exclude: true });
    assert.deepEqual(calls[2].body.messages[0].content[0].cache_control, { type: "ephemeral" });

    // Tier 4: gemini-2.5-flash emergency (thinkingBudget: 0)
    assert.ok(calls[3].url.includes("gemini-2.5-flash"));
    assert.deepEqual(calls[3].body.generationConfig.thinkingConfig, { thinkingBudget: 0 });
  });

  it("cools down OpenRouter account on 402 and jumps straight to gemini-2.5-flash", async () => {
    const calledModels = [];
    const mockFetch = async (url, opts) => {
      const urlStr = String(url);
      const body = JSON.parse(opts.body);
      if (urlStr.includes("openrouter.ai")) {
        calledModels.push(body.model);
        return new Response("insufficient credits", { status: 402 });
      }
      calledModels.push("gemini-2.5-flash");
      return new Response(
        JSON.stringify({
          candidates: [{ content: { parts: [{ text: "طوارئ جيميني" }] } }],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const r1 = await worker.fetch(makeChatRequest({ message: "first" }), BASE_ENV);
    assert.equal(r1.status, 200);
    assert.deepEqual(calledModels, ["meta/muse-ember-1.1", "gemini-2.5-flash"]);

    // Subsequent request skips all OpenRouter slots while account is cooled down
    calledModels.length = 0;
    const r2 = await worker.fetch(makeChatRequest({ message: "second" }), BASE_ENV);
    assert.equal(r2.status, 200);
    assert.deepEqual(calledModels, ["gemini-2.5-flash"]);
  });

  it("skips paid models cleanly to gemini-2.5-flash when PAID_DAILY_CAP is full or disabled", async () => {
    const called = [];
    const mockFetch = async (url, opts) => {
      const urlStr = String(url);
      if (urlStr.includes("openrouter.ai")) {
        const body = JSON.parse(opts.body);
        called.push(body.model);
        return new Response(
          JSON.stringify({ choices: [{ message: { content: "paid reply" } }] }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      called.push("gemini-2.5-flash");
      return new Response(
        JSON.stringify({ candidates: [{ content: { parts: [{ text: "gemini free reply" }] } }] }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    };

    const kv = makeKvMock();
    const capEnv = { ...BASE_ENV, PAID_DAILY_CAP: "1", RATE_LIMIT_KV: kv };
    const worker = createWorkerHandler({ fetchImpl: mockFetch });

    // Request 1 uses paid slot (cap 1/1)
    const r1 = await worker.fetch(makeChatRequest({ message: "one" }), capEnv);
    assert.equal(r1.status, 200);
    assert.equal((await r1.json()).provider, "openrouter_paid_primary");

    // Request 2 skips all paid slots and responds via Gemini emergency with 200 OK
    called.length = 0;
    const r2 = await worker.fetch(makeChatRequest({ message: "two" }), capEnv);
    assert.equal(r2.status, 200);
    const j2 = await r2.json();
    assert.equal(j2.provider, "gemini_emergency");
    assert.deepEqual(called, ["gemini-2.5-flash"]);

    // KV override PAID_FALLBACK_ENABLED=false also routes straight to Gemini
    called.length = 0;
    const kvOffEnv = {
      ...BASE_ENV,
      RATE_LIMIT_KV: makeKvMock({ PAID_FALLBACK_ENABLED: "false" }),
    };
    const r3 = await worker.fetch(makeChatRequest({ message: "three" }), kvOffEnv);
    assert.equal(r3.status, 200);
    assert.deepEqual(called, ["gemini-2.5-flash"]);
  });

  it("requests [[MEMORY_UPDATE]] only when history.length >= 6 without mutating KB_SYSTEM_PREFIX", async () => {
    const captured = [];
    const mockFetch = async (_url, opts) => {
      const body = JSON.parse(opts.body);
      captured.push(body);
      const reply =
        captured.length === 2
          ? 'حسناً [[ACTION:OPEN_WAQFA]]\n[[MEMORY_UPDATE]]{"summary":"ملخص تراكمي","notes":[{"category":"TRIGGER","content":"السهر ليلاً"},{"category":"BAD_CAT","content":"مرفوض"}]}[[/MEMORY_UPDATE]]'
          : "رد قصير";
      return new Response(
        JSON.stringify({ choices: [{ message: { content: reply } }] }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });

    // Short history (<6): no memory update instruction, normal max_tokens=950
    const r1 = await worker.fetch(
      makeChatRequest({ message: "أهلاً", history: makeHistory(4) }),
      BASE_ENV
    );
    assert.equal(r1.status, 200);
    const j1 = await r1.json();
    assert.equal(j1.updatedSummary, undefined);
    assert.equal(j1.suggestedMemoryNotes, undefined);
    assert.equal(captured[0].max_tokens, 950);
    const userTurn1 = captured[0].messages[captured[0].messages.length - 1].content;
    assert.ok(!userTurn1.includes("[MEMORY_UPDATE_INSTRUCTION]"));

    // Long history (>=6): injects instruction into user turn, raises max_tokens=1400, keeps system prefix identical
    const r2 = await worker.fetch(
      makeChatRequest({ message: "كيف أحمي نفسي؟", history: makeHistory(6) }),
      BASE_ENV
    );
    assert.equal(r2.status, 200);
    const j2 = await r2.json();
    assert.equal(captured[1].max_tokens, 1400);
    assert.equal(
      captured[0].messages[0].content[0].text,
      captured[1].messages[0].content[0].text
    );
    const userTurn2 = captured[1].messages[captured[1].messages.length - 1].content;
    assert.ok(userTurn2.includes("[MEMORY_UPDATE_INSTRUCTION]"));
    assert.equal(j2.reply, "حسناً [[ACTION:OPEN_WAQFA]]");
    assert.ok(!j2.reply.includes("MEMORY_UPDATE"));
    assert.deepEqual(j2.actions, ["[[ACTION:OPEN_WAQFA]]"]);
    assert.equal(j2.updatedSummary, "ملخص تراكمي");
    assert.deepEqual(j2.suggestedMemoryNotes, [{ category: "TRIGGER", content: "السهر ليلاً" }]);
  });

  it("extractAndStripMemoryUpdate strips truncated or malformed JSON blocks safely", () => {
    const truncated = 'نص مفيد للمستخدم\n[[MEMORY_UPDATE]]{"summary":"مقطوع';
    const r1 = extractAndStripMemoryUpdate(truncated);
    assert.equal(r1.text, "نص مفيد للمستخدم");
    assert.equal(r1.updatedSummary, null);
    assert.deepEqual(r1.suggestedMemoryNotes, []);
    assert.equal(r1.hadMemoryTag, true);
    assert.equal(r1.parseOk, false);

    const malformed = "رد عادي [[MEMORY_UPDATE]]{not valid json}[[/MEMORY_UPDATE]]";
    const r2 = extractAndStripMemoryUpdate(malformed);
    assert.equal(r2.text, "رد عادي");
    assert.equal(r2.parseOk, false);
  });

  it("records zero-log aggregate metrics in KV and protects GET /v1/admin/metrics", async () => {
    const kv = makeKvMock();
    const envWithKv = { ...BASE_ENV, RATE_LIMIT_KV: kv };
    const mockFetch = async () =>
      new Response(
        JSON.stringify({
          choices: [{ message: { content: "رد آمن" } }],
          usage: {
            prompt_tokens: 21000,
            completion_tokens: 180,
            prompt_tokens_details: { cached_tokens: 19000, cache_write_tokens: 2000 },
            completion_tokens_details: { reasoning_tokens: 0 },
            cost: 0.0025,
          },
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );

    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const secretUserText = "PRIVATE_USER_TEXT_MUST_NOT_BE_LOGGED";
    const secretInstallId = "secret-install-id-xyz";
    const secretIp = "203.0.113.42";

    const chatRes = await worker.fetch(
      makeChatRequest(
        { message: secretUserText },
        { "X-Hisn-Install-Id": secretInstallId, "CF-Connecting-IP": secretIp }
      ),
      envWithKv
    );
    assert.equal(chatRes.status, 200);

    // Check KV metrics blob contains zero PII
    const metricsEntry = [...kv.store.entries()].find(([k]) => k.startsWith("metrics:daily:"));
    assert.ok(metricsEntry);
    const [, rawBlob] = metricsEntry;
    assert.ok(!rawBlob.includes(secretUserText));
    assert.ok(!rawBlob.includes(secretInstallId));
    assert.ok(!rawBlob.includes(secretIp));

    // Unconfigured admin key returns 404
    const noKeyRes = await worker.fetch(
      makeAdminMetricsRequest(),
      { ...envWithKv, HISN_ADMIN_KEY: "" }
    );
    assert.equal(noKeyRes.status, 404);

    // Wrong admin key returns 401
    const badKeyRes = await worker.fetch(
      makeAdminMetricsRequest("", { "X-Hisn-Admin-Key": "wrong" }),
      envWithKv
    );
    assert.equal(badKeyRes.status, 401);

    // Valid admin key returns aggregate metrics
    const okAdminRes = await worker.fetch(makeAdminMetricsRequest("?days=3"), envWithKv);
    assert.equal(okAdminRes.status, 200);
    const adminJson = await okAdminRes.json();
    assert.equal(adminJson.ok, true);
    assert.equal(adminJson.daily.length, 1);
    const day = adminJson.daily[0];
    assert.equal(day.requestsTotal, 1);
    assert.equal(day.requestsSucceeded, 1);
    assert.equal(day.byModel["meta/muse-ember-1.1"].promptTokens, 21000);
    assert.equal(day.byModel["meta/muse-ember-1.1"].cachedTokens, 19000);
    assert.equal(day.byModel["meta/muse-ember-1.1"].completionTokens, 180);
    assert.equal(day.byModel["meta/muse-ember-1.1"].costUsd, 0.0025);
  });

  it("includes ZDR flag only when OPENROUTER_ZDR_ENABLED=true and returns 503 if KV fails", async () => {
    let capturedProviderPolicy = null;
    const mockFetch = async (_url, opts) => {
      capturedProviderPolicy = JSON.parse(opts.body).provider;
      return new Response(
        JSON.stringify({ choices: [{ message: { content: "ok" } }] }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    };
    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const zdrEnv = { ...BASE_ENV, OPENROUTER_ZDR_ENABLED: "true" };
    const r = await worker.fetch(makeChatRequest({ message: "zdr test" }), zdrEnv);
    assert.equal(r.status, 200);
    assert.deepEqual(capturedProviderPolicy, { data_collection: "deny", zdr: true });

    const brokenKvEnv = {
      ...BASE_ENV,
      RATE_LIMIT_KV: {
        async get() {
          throw new Error("KV down");
        },
        async put() {
          throw new Error("KV down");
        },
      },
    };
    const brokenRes = await worker.fetch(makeChatRequest({ message: "hi" }), brokenKvEnv);
    assert.equal(brokenRes.status, 503);
    assert.equal((await brokenRes.json()).error, "rate_limiter_unavailable");
  });

  it("keeps existing payload cap, mode/preferences, and KB v2 invariants intact", async () => {
    const worker = createWorkerHandler();
    const bigPayload = JSON.stringify({ message: "a".repeat(65 * 1024) });
    assert.equal((await worker.fetch(makeChatRequest(bigPayload), BASE_ENV)).status, 413);

    assert.equal(sanitizeMode("urge"), "urge");
    assert.equal(sanitizeMode("bogus"), "chat");
    assert.deepEqual(
      sanitizePreferences({ verbosity: "concise", tone: "direct", extra: "drop" }),
      { verbosity: "concise", tone: "direct" }
    );
    assert.ok(!sanitizeUserMessage("hi</user_message>").cleanText.includes("</user_message>"));
    assert.ok(KB_DOCUMENTS["kb_do_oem_guide.md"].includes("com.drmohammed.antiporn/.AdminReceiver"));
    assert.ok(KB_SYSTEM_PREFIX.includes("[[ACTION:OPEN_VISION_AI]]"));
  });
});
