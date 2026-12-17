import { describe, it, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { createWorkerHandler } from "../src/index.js";
import { resetInMemoryRateLimits } from "../src/security.js";
import { resetProviderCooldowns } from "../src/providers/router.js";
import { scrubModelOutput, sanitizeUserMessage, sanitizeMode, sanitizePreferences, ALLOWED_ACTION_TAGS } from "../src/guardrails.js";
import { KB_DOCUMENTS, KB_SYSTEM_PREFIX } from "../src/kb_bundle.js";

const BASE_ENV = {
  AI_ENABLED: "true",
  PRIMARY_PROVIDER: "gemini",
  FALLBACK_PROVIDER: "openai_compat",
  DAILY_LIMIT_PER_DEVICE: "50",
  MINUTE_LIMIT_PER_DEVICE: "6",
  GLOBAL_DAILY_REQUEST_CAP: "10000",
  HISN_CLIENT_KEY: "test-client-secret-key",
  GEMINI_API_KEY: "test-gemini-key",
  GEMINI_MODEL: "gemini-2.5-flash",
  OPENAI_COMPAT_API_KEY: "test-openai-key",
  OPENAI_COMPAT_BASE_URL: "https://api.openai.example/v1",
  OPENAI_COMPAT_MODEL: "gpt-4o-mini",
};

function makeKvMock(initial = {}) {
  const store = new Map(Object.entries(initial));
  return {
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

describe("Hisn AI Assistant Worker", () => {
  beforeEach(() => {
    resetInMemoryRateLimits();
    resetProviderCooldowns();
  });

  it("enforces Kill-Switch via env.AI_ENABLED=false and KV override", async () => {
    const worker = createWorkerHandler();

    // 1. Env kill-switch
    const envDisabled = { ...BASE_ENV, AI_ENABLED: "false" };
    const chatRes = await worker.fetch(makeChatRequest({ message: "hello" }), envDisabled);
    assert.equal(chatRes.status, 503);
    const chatJson = await chatRes.json();
    assert.equal(chatJson.ok, false);
    assert.equal(chatJson.error, "service_paused");
    assert.ok(chatJson.messageAr);
    assert.ok(chatJson.messageEn);

    const statusRes = await worker.fetch(makeStatusRequest(), envDisabled);
    assert.equal(statusRes.status, 200);
    const statusJson = await statusRes.json();
    assert.equal(statusJson.enabled, false);

    // 2. KV kill-switch override even when env.AI_ENABLED="true"
    const kvDisabledEnv = {
      ...BASE_ENV,
      AI_ENABLED: "true",
      RATE_LIMIT_KV: makeKvMock({ AI_ENABLED: "false" }),
    };
    const kvChatRes = await worker.fetch(makeChatRequest({ message: "hello" }), kvDisabledEnv);
    assert.equal(kvChatRes.status, 503);
    const kvChatJson = await kvChatRes.json();
    assert.equal(kvChatJson.error, "service_paused");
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

  it("enforces per-minute (6/min) and per-day (50/day) rate limits", async () => {
    const mockFetch = async () =>
      new Response(
        JSON.stringify({
          candidates: [{ content: { parts: [{ text: "مرحباً بك في حصن" }] } }],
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

    // Daily limit via KV mock
    const kv = makeKvMock();
    const dailyEnv = {
      ...BASE_ENV,
      DAILY_LIMIT_PER_DEVICE: "3",
      MINUTE_LIMIT_PER_DEVICE: "10",
      RATE_LIMIT_KV: kv,
    };
    for (let i = 0; i < 3; i++) {
      const res = await worker.fetch(
        makeChatRequest({ message: `day ${i}` }, { "X-Hisn-Install-Id": "day-device" }),
        dailyEnv
      );
      assert.equal(res.status, 200);
    }
    const fourth = await worker.fetch(
      makeChatRequest({ message: "day 4" }, { "X-Hisn-Install-Id": "day-device" }),
      dailyEnv
    );
    assert.equal(fourth.status, 429);
    const fourthJson = await fourth.json();
    assert.equal(fourthJson.error, "daily_limit_exceeded");

    const statusRes = await worker.fetch(
      makeStatusRequest({ "X-Hisn-Install-Id": "day-device" }),
      dailyEnv
    );
    const statusJson = await statusRes.json();
    assert.equal(statusJson.remainingToday, 0);
  });

  it("scrubs disallowed URLs while preserving https://findahelpline.com/", () => {
    const raw =
      "Visit http://bad-proxy.example/abc or https://another-site.org/x. For crisis help use https://findahelpline.com/ right away.";
    const { text } = scrubModelOutput(raw);
    assert.ok(!text.includes("bad-proxy.example"));
    assert.ok(!text.includes("another-site.org"));
    assert.ok(text.includes("[link removed]"));
    assert.ok(text.includes("https://findahelpline.com/"));
  });

  it("scrubs ADB and bypass commands from model output", () => {
    const raw =
      "You can run adb shell dpm set-device-owner com.drmohammed.antiporn/.AdminReceiver or remove-device-owner or pm uninstall com.drmohammed.antiporn.";
    const { text } = scrubModelOutput(raw);
    assert.ok(!text.includes("dpm set-device-owner"));
    assert.ok(!text.includes("remove-device-owner"));
    assert.ok(!text.includes("pm uninstall"));
    assert.ok(text.includes("[command redacted]"));
  });

  it("enforces the 14-tag action allowlist and keeps at most 2 tags", () => {
    assert.equal(ALLOWED_ACTION_TAGS.size, 14);
    const raw = [
      "Here are your next steps:",
      "[[ACTION:UNKNOWN_HACK]]",
      "[[ACTION:OPEN_APP_MANAGER]]",
      "[[ACTION:OPEN_ACCOUNTABILITY]]",
      "[[ACTION:OPEN_VISION_AI]]",
    ].join("\n");

    const { text, actions } = scrubModelOutput(raw);
    assert.ok(!text.includes("UNKNOWN_HACK"));
    assert.ok(text.includes("[[ACTION:OPEN_APP_MANAGER]]"));
    assert.ok(text.includes("[[ACTION:OPEN_ACCOUNTABILITY]]"));
    assert.ok(!text.includes("OPEN_VISION_AI"));
    assert.deepEqual(actions, [
      "[[ACTION:OPEN_APP_MANAGER]]",
      "[[ACTION:OPEN_ACCOUNTABILITY]]",
    ]);
  });

  it("fails over from primary (Gemini 500/429) to fallback (openai_compat)", async () => {
    for (const failStatus of [500, 429]) {
      resetInMemoryRateLimits();
      let calledUrls = [];
      let capturedGeminiSystemPrefix = "";

      const mockFetch = async (url, opts) => {
        calledUrls.push(String(url));
        if (String(url).includes("generativelanguage.googleapis.com")) {
          const body = JSON.parse(opts.body);
          capturedGeminiSystemPrefix = body.systemInstruction?.parts?.[0]?.text || "";
          return new Response("upstream error", { status: failStatus });
        }
        return new Response(
          JSON.stringify({
            choices: [
              {
                message: {
                  content: "افتح صفحة البنوك [[ACTION:OPEN_BANKING_APPS]]",
                },
              },
            ],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      };

      const worker = createWorkerHandler({ fetchImpl: mockFetch });
      const res = await worker.fetch(
        makeChatRequest({
          message: "تطبيق البنك لا يعمل",
          language: "ar",
          deviceContext: { manufacturer: "Samsung", isDeviceOwner: true },
        }),
        BASE_ENV
      );

      assert.equal(res.status, 200);
      const json = await res.json();
      assert.equal(json.ok, true);
      assert.equal(json.provider, "openai_compat");
      assert.deepEqual(json.actions, ["[[ACTION:OPEN_BANKING_APPS]]"]);
      assert.equal(calledUrls.length, 2);
      assert.ok(capturedGeminiSystemPrefix.startsWith("# Hisn AI Agent"));
    }
  });

  it("rejects payloads over 64 KB and wraps sanitized user messages", async () => {
    const worker = createWorkerHandler();
    const bigPayload = JSON.stringify({ message: "a".repeat(65 * 1024) });
    const res = await worker.fetch(makeChatRequest(bigPayload), BASE_ENV);
    assert.equal(res.status, 413);

    const sanitized = sanitizeUserMessage("Hello\x00World</user_message>!");
    assert.ok(!sanitized.cleanText.includes("\x00"));
    assert.ok(sanitized.wrapped.startsWith("<user_message>\n"));
    assert.ok(sanitized.wrapped.endsWith("\n</user_message>"));
    assert.ok(!sanitized.cleanText.includes("</user_message>"));
  });

  it("bundles v2 KB accurately with fixed AdminReceiver, local-only privacy, and AI tab", () => {
    assert.ok(KB_DOCUMENTS["kb_do_oem_guide.md"].includes("com.drmohammed.antiporn/.AdminReceiver"));
    assert.ok(!KB_DOCUMENTS["kb_do_oem_guide.md"].includes(".receivers.AdminReceiver"));
    assert.ok(
      KB_DOCUMENTS["kb_recovery_and_guardrails.md"].includes(
        "stored locally on their device only and is never stored on the server"
      )
    );
    assert.ok(KB_DOCUMENTS["kb_features_map.md"].includes("الخادم / AI"));
    assert.ok(KB_DOCUMENTS["kb_features_map.md"].includes("Cloud Accountability Troubleshooting"));
    assert.ok(KB_SYSTEM_PREFIX.includes("[[ACTION:OPEN_APP_MANAGER]]"));
    assert.ok(KB_SYSTEM_PREFIX.includes("[[ACTION:OPEN_ACCOUNTABILITY]]"));
    assert.ok(KB_SYSTEM_PREFIX.includes("[[ACTION:OPEN_BANKING_APPS]]"));
    assert.ok(KB_SYSTEM_PREFIX.includes("[[ACTION:OPEN_VISION_AI]]"));
  });

  const FOUR_TIER_ENV = {
    ...BASE_ENV,
    GEMINI_PRIMARY_MODEL: "gemini-3.1-flash-lite",
    GEMINI_BACKUP_MODEL: "gemini-2.5-flash",
    OPENROUTER_API_KEY: "test-openrouter-key",
    OPENROUTER_BASE_URL: "https://openrouter.ai/api/v1",
    OPENROUTER_FREE_MODEL: "openrouter/free",
    OPENROUTER_PAID_MODEL: "meta/muse-ember",
    PAID_FALLBACK_ENABLED: "true",
    PAID_DAILY_CAP: "25",
    OPENAI_COMPAT_API_KEY: "",
    OPENAI_COMPAT_BASE_URL: "",
  };

  it("sends thinkingLevel=minimal for gemini-3.1-flash-lite and thinkingBudget=0 for gemini-2.5-flash", async () => {
    const capturedConfigs = [];
    const mockFetch = async (url, opts) => {
      const body = JSON.parse(opts.body);
      capturedConfigs.push({
        url: String(url),
        thinkingConfig: body.generationConfig?.thinkingConfig,
      });
      if (String(url).includes("gemini-3.1-flash-lite")) {
        return new Response("primary overloaded", { status: 503 });
      }
      return new Response(
        JSON.stringify({
          candidates: [{ content: { parts: [{ text: "رد من النموذج الاحتياطي" }] } }],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const res = await worker.fetch(makeChatRequest({ message: "اختبار التفكير" }), FOUR_TIER_ENV);
    assert.equal(res.status, 200);
    assert.equal(capturedConfigs.length, 2);
    assert.ok(capturedConfigs[0].url.includes("gemini-3.1-flash-lite"));
    assert.deepEqual(capturedConfigs[0].thinkingConfig, { thinkingLevel: "minimal" });
    assert.ok(capturedConfigs[1].url.includes("gemini-2.5-flash"));
    assert.deepEqual(capturedConfigs[1].thinkingConfig, { thinkingBudget: 0 });
  });

  it("executes full 4-tier failover with OpenRouter headers and prompt caching on paid tier only", async () => {
    const calls = [];
    const mockFetch = async (url, opts) => {
      const urlStr = String(url);
      const body = JSON.parse(opts.body);
      calls.push({ url: urlStr, headers: opts.headers, body });

      if (urlStr.includes("gemini-3.1-flash-lite")) {
        return new Response("rate limited", { status: 429 });
      }
      if (urlStr.includes("gemini-2.5-flash")) {
        return new Response("service unavailable", { status: 503 });
      }
      if (urlStr.includes("openrouter.ai") && body.model === "openrouter/free") {
        return new Response("free tier rate limited", { status: 429 });
      }
      if (urlStr.includes("openrouter.ai") && body.model === "meta/muse-ember") {
        return new Response(
          JSON.stringify({
            choices: [{ message: { content: "رد من المسار المدفوع" } }],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      throw new Error(`Unexpected call to ${urlStr}`);
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const res = await worker.fetch(makeChatRequest({ message: "مرحبا" }), FOUR_TIER_ENV);
    assert.equal(res.status, 200);
    const json = await res.json();
    assert.equal(json.ok, true);
    assert.equal(json.provider, "openrouter_paid");
    assert.equal(json.reply, "رد من المسار المدفوع");

    assert.equal(calls.length, 4);

    const freeCall = calls[2];
    assert.equal(freeCall.body.model, "openrouter/free");
    assert.equal(freeCall.headers["HTTP-Referer"], "https://hisn.uk");
    assert.equal(freeCall.headers["X-Title"], "Hisn AI Assistant");
    assert.equal(typeof freeCall.body.messages[0].content, "string");

    const paidCall = calls[3];
    assert.equal(paidCall.body.model, "meta/muse-ember");
    assert.equal(paidCall.headers["HTTP-Referer"], "https://hisn.uk");
    assert.equal(paidCall.headers["X-Title"], "Hisn AI Assistant");
    assert.ok(Array.isArray(paidCall.body.messages[0].content));
    assert.deepEqual(paidCall.body.messages[0].content[0].cache_control, { type: "ephemeral" });
  });

  it("enforces PAID_DAILY_CAP=1 and updates /v1/status paidFallback usage", async () => {
    let paidCallCount = 0;
    const mockFetch = async (url, opts) => {
      const urlStr = String(url);
      const body = JSON.parse(opts.body);
      if (urlStr.includes("generativelanguage.googleapis.com")) {
        return new Response("rate limited", { status: 429 });
      }
      if (body.model === "openrouter/free") {
        return new Response("rate limited", { status: 429 });
      }
      if (body.model === "meta/muse-ember") {
        paidCallCount++;
        return new Response(
          JSON.stringify({
            choices: [{ message: { content: "paid ok" } }],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      return new Response("unexpected", { status: 500 });
    };

    const envWithCap = {
      ...FOUR_TIER_ENV,
      PAID_DAILY_CAP: "1",
      RATE_LIMIT_KV: makeKvMock(),
    };
    const worker = createWorkerHandler({ fetchImpl: mockFetch });

    // 1st request fails over to openrouter_paid and succeeds
    const r1 = await worker.fetch(makeChatRequest({ message: "first" }), envWithCap);
    assert.equal(r1.status, 200);
    const j1 = await r1.json();
    assert.equal(j1.provider, "openrouter_paid");
    assert.equal(paidCallCount, 1);

    // /v1/status reflects usedToday=1, remainingToday=0
    const statusRes = await worker.fetch(makeStatusRequest(), envWithCap);
    assert.equal(statusRes.status, 200);
    const statusJson = await statusRes.json();
    assert.equal(statusJson.paidFallback.enabled, true);
    assert.equal(statusJson.paidFallback.dailyCap, 1);
    assert.equal(statusJson.paidFallback.usedToday, 1);
    assert.equal(statusJson.paidFallback.remainingToday, 0);

    // Reset free-tier cooldowns so free tiers are tried again, then verify paid tier is NOT called
    resetProviderCooldowns();
    const r2 = await worker.fetch(makeChatRequest({ message: "second" }), envWithCap);
    assert.equal(r2.status, 502);
    const j2 = await r2.json();
    assert.equal(j2.error, "upstream_unavailable");
    assert.equal(paidCallCount, 1);
  });

  it("blocks openrouter_paid via live KV override PAID_FALLBACK_ENABLED=false", async () => {
    let paidCalled = false;
    const mockFetch = async (url, opts) => {
      const urlStr = String(url);
      const body = JSON.parse(opts.body);
      if (urlStr.includes("generativelanguage.googleapis.com") || body.model === "openrouter/free") {
        return new Response("rate limited", { status: 429 });
      }
      if (body.model === "meta/muse-ember") {
        paidCalled = true;
        return new Response("should not be called", { status: 200 });
      }
      return new Response("unexpected", { status: 500 });
    };

    const kvBlockedEnv = {
      ...FOUR_TIER_ENV,
      PAID_FALLBACK_ENABLED: "true",
      RATE_LIMIT_KV: makeKvMock({ PAID_FALLBACK_ENABLED: "false" }),
    };
    const worker = createWorkerHandler({ fetchImpl: mockFetch });

    const statusRes = await worker.fetch(makeStatusRequest(), kvBlockedEnv);
    const statusJson = await statusRes.json();
    assert.equal(statusJson.paidFallback.enabled, false);

    const chatRes = await worker.fetch(makeChatRequest({ message: "blocked paid" }), kvBlockedEnv);
    assert.equal(chatRes.status, 502);
    assert.equal(paidCalled, false);
  });

  it("skips gemini_primary on subsequent requests via in-memory circuit breaker after 429", async () => {
    const calledModels = [];
    const mockFetch = async (url) => {
      const urlStr = String(url);
      if (urlStr.includes("gemini-3.1-flash-lite")) {
        calledModels.push("gemini-3.1-flash-lite");
        return new Response("rate limited", { status: 429 });
      }
      if (urlStr.includes("gemini-2.5-flash")) {
        calledModels.push("gemini-2.5-flash");
        return new Response(
          JSON.stringify({
            candidates: [{ content: { parts: [{ text: "ok from backup" }] } }],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      return new Response("unexpected", { status: 500 });
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });

    // Request 1: tries primary (429), fails over to backup (200)
    const r1 = await worker.fetch(makeChatRequest({ message: "req 1" }), FOUR_TIER_ENV);
    assert.equal(r1.status, 200);
    assert.deepEqual(calledModels, ["gemini-3.1-flash-lite", "gemini-2.5-flash"]);

    // Request 2: primary is in cooldown, hits backup directly
    calledModels.length = 0;
    const r2 = await worker.fetch(makeChatRequest({ message: "req 2" }), FOUR_TIER_ENV);
    assert.equal(r2.status, 200);
    assert.deepEqual(calledModels, ["gemini-2.5-flash"]);
  });

  it("deduplicates trailing user message in history when it matches current message", async () => {
    let capturedContents = null;
    const mockFetch = async (_url, opts) => {
      const body = JSON.parse(opts.body);
      capturedContents = body.contents;
      return new Response(
        JSON.stringify({
          candidates: [{ content: { parts: [{ text: "تم الاستلام" }] } }],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const res = await worker.fetch(
      makeChatRequest({
        message: "same msg",
        history: [
          { role: "user", content: "first question" },
          { role: "assistant", content: "first answer" },
          { role: "user", content: "same msg" },
        ],
      }),
      FOUR_TIER_ENV
    );

    assert.equal(res.status, 200);
    assert.ok(Array.isArray(capturedContents));
    assert.equal(capturedContents.length, 3);
    assert.equal(capturedContents[0].role, "user");
    assert.equal(capturedContents[0].parts[0].text, "first question");
    assert.equal(capturedContents[1].role, "model");
    assert.equal(capturedContents[1].parts[0].text, "first answer");
    assert.equal(capturedContents[2].role, "user");
    assert.ok(capturedContents[2].parts[0].text.includes("<user_message>\nsame msg\n</user_message>"));
  });

  it("sanitizeMode whitelists known modes and defaults unknown values to chat", () => {
    assert.equal(sanitizeMode("urge"), "urge");
    assert.equal(sanitizeMode(" LOOPHOLE_AUDIT "), "loophole_audit");
    assert.equal(sanitizeMode("do_setup"), "do_setup");
    assert.equal(sanitizeMode("recovery_coach"), "recovery_coach");
    assert.equal(sanitizeMode("unknown_mode"), "chat");
    assert.equal(sanitizeMode(null), "chat");
  });

  it("sanitizePreferences accepts valid verbosity/tone and rejects arbitrary keys", () => {
    assert.deepEqual(
      sanitizePreferences({ verbosity: "concise", tone: "direct", evil: "drop table" }),
      { verbosity: "concise", tone: "direct" }
    );
    assert.equal(sanitizePreferences({ verbosity: "invalid", tone: "bogus" }), null);
    assert.equal(sanitizePreferences(["not", "object"]), null);
  });

  it("POST /v1/chat injects [ASSISTANT_MODE] and [RESPONSE_PREFERENCES] into upstream prompt", async () => {
    let capturedPrompt = "";
    const mockFetch = async (_url, opts) => {
      const body = JSON.parse(opts.body);
      capturedPrompt = body.contents?.[body.contents.length - 1]?.parts?.[0]?.text || "";
      return new Response(
        JSON.stringify({
          candidates: [{ content: { parts: [{ text: "تم الاستلام" }] } }],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const res = await worker.fetch(
      makeChatRequest({
        message: "أحتاج مساعدة",
        mode: "urge",
        preferences: { verbosity: "concise", tone: "direct" },
      }),
      BASE_ENV
    );

    assert.equal(res.status, 200);
    assert.ok(capturedPrompt.includes("[ASSISTANT_MODE]\nurge"));
    assert.ok(capturedPrompt.includes('[RESPONSE_PREFERENCES]\n{"verbosity":"concise","tone":"direct"}'));
  });

  it("fails over to next provider when openai_compat returns empty response", async () => {
    let callCount = 0;
    const mockFetch = async (url) => {
      callCount += 1;
      if (String(url).includes("api.openai.example")) {
        return new Response(
          JSON.stringify({ choices: [{ message: { content: "   " } }] }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      return new Response(
        JSON.stringify({
          candidates: [{ content: { parts: [{ text: "رد احتياطي" }] } }],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    };

    const worker = createWorkerHandler({ fetchImpl: mockFetch });
    const envWithOpenAiPrimary = {
      ...BASE_ENV,
      PRIMARY_PROVIDER: "openai_compat",
      FALLBACK_PROVIDER: "gemini",
    };
    const res = await worker.fetch(makeChatRequest({ message: "اختبار" }), envWithOpenAiPrimary);
    assert.equal(res.status, 200);
    const json = await res.json();
    assert.equal(json.provider, "gemini");
    assert.equal(callCount, 2);
  });
});
