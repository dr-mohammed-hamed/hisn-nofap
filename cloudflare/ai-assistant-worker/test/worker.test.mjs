import { describe, it, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { createWorkerHandler } from "../src/index.js";
import { resetInMemoryRateLimits } from "../src/security.js";
import { scrubModelOutput, sanitizeUserMessage, ALLOWED_ACTION_TAGS } from "../src/guardrails.js";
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
});
