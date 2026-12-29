import { describe, it } from "node:test";
import assert from "node:assert/strict";
import worker, { constantTimeEqual, TelemetryRateLimiter } from "../src/index.js";
import {
  USER_NOTE_START,
  USER_NOTE_END,
  extractUserNote,
  truncateCaption,
  notifyTelegram,
} from "../src/telegram_notifier.js";

function makeRateLimiterDoBinding(doEnv = {}) {
  const rows = new Map();
  const mockSql = {
    exec(query, ...params) {
      const q = String(query).replace(/\s+/g, " ").trim().toUpperCase();
      if (q.startsWith("CREATE TABLE")) {
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM RATE_LIMITS WHERE EXPIRES_AT <= ?")) {
        const nowMs = Number(params[0]);
        for (const [k, v] of rows.entries()) {
          if (v.expires_at <= nowMs) rows.delete(k);
        }
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT COUNT, EXPIRES_AT FROM RATE_LIMITS WHERE BUCKET_KEY = ?")) {
        const key = params[0];
        const row = rows.get(key);
        return { toArray: () => (row ? [row] : []) };
      }
      if (q.startsWith("INSERT INTO RATE_LIMITS")) {
        const [bucketKey, count, expiresAt] = params;
        rows.set(bucketKey, { count: Number(count), expires_at: Number(expiresAt) });
        return { toArray: () => [] };
      }
      throw new Error(`Unexpected SQL in mock: ${query}`);
    },
  };
  const instance = new TelemetryRateLimiter({ storage: { sql: mockSql } }, doEnv);
  return {
    rows,
    instance,
    idFromName(name) {
      return name;
    },
    get() {
      return {
        fetch(urlOrReq, init) {
          const req = urlOrReq instanceof Request ? urlOrReq : new Request(urlOrReq, init);
          return instance.fetch(req);
        },
      };
    },
  };
}

function makeR2Mock() {
  const uploads = [];
  return {
    uploads,
    async put(key, body, options) {
      uploads.push({ key, body, options });
    },
  };
}

function makeLogRequest(body = "# Diagnostic log\nok", headers = {}) {
  return new Request("https://telemetry.example/v1/logs", {
    method: "POST",
    headers: {
      "Content-Type": "text/markdown",
      "X-Hisn-Client-Key": "telemetry-secret-key",
      "X-Hisn-Install-Id": "install-001",
      "X-Hisn-Channel": "stable",
      "X-Hisn-Trigger": "manual",
      "X-Hisn-Version-Code": "50",
      "X-Hisn-Device-Model": "Pixel_8",
      "CF-Connecting-IP": "198.51.100.10",
      ...headers,
    },
    body,
  });
}

describe("Hisn Telemetry Worker (Constant-Time Auth + SQLite DO Rate Limiter)", () => {
  it("constantTimeEqual verifies equal, unequal, different-length, and non-string inputs", () => {
    assert.equal(constantTimeEqual("secret-key-123", "secret-key-123"), true);
    assert.equal(constantTimeEqual("secret-key-123", "secret-key-124"), false);
    assert.equal(constantTimeEqual("short", "much-longer-key"), false);
    assert.equal(constantTimeEqual("", ""), true);
    assert.equal(constantTimeEqual("abc", null), false);
    assert.equal(constantTimeEqual(undefined, "abc"), false);
    assert.equal(constantTimeEqual("مرحبا", "مرحبا"), true);
    assert.equal(constantTimeEqual("مرحبا", "مرحباً"), false);
  });

  it("rejects missing/wrong client key with 401 and wrong routes with 404", async () => {
    const r2 = makeR2Mock();
    const env = { HISN_CLIENT_KEY: "telemetry-secret-key", LOGS_BUCKET: r2 };

    const badRoute = await worker.fetch(new Request("https://telemetry.example/v1/other", { method: "GET" }), env);
    assert.equal(badRoute.status, 404);

    const missingKey = await worker.fetch(makeLogRequest("log", { "X-Hisn-Client-Key": "" }), env);
    assert.equal(missingKey.status, 401);
    assert.equal((await missingKey.json()).error, "unauthorized");

    const wrongKey = await worker.fetch(makeLogRequest("log", { "X-Hisn-Client-Key": "wrong-key" }), env);
    assert.equal(wrongKey.status, 401);
    assert.equal(r2.uploads.length, 0);
  });

  it("enforces per-IP minute (10/min) and per-installId daily (20/day) limits via TelemetryRateLimiter DO", async () => {
    const r2 = makeR2Mock();
    const rateDo = makeRateLimiterDoBinding();
    const env = {
      HISN_CLIENT_KEY: "telemetry-secret-key",
      LOGS_BUCKET: r2,
      TELEMETRY_RATE_LIMITER: rateDo,
    };

    // 10 requests from same IP succeed, 11th returns 429 with Retry-After and does not write to R2
    for (let i = 0; i < 10; i++) {
      const res = await worker.fetch(
        makeLogRequest(`log ${i}`, { "CF-Connecting-IP": "203.0.113.1", "X-Hisn-Install-Id": "dev-a" }),
        env
      );
      assert.equal(res.status, 200);
    }
    const eleventh = await worker.fetch(
      makeLogRequest("log 11", { "CF-Connecting-IP": "203.0.113.1", "X-Hisn-Install-Id": "dev-a" }),
      env
    );
    assert.equal(eleventh.status, 429);
    assert.equal(eleventh.headers.get("Retry-After"), "60");
    assert.equal((await eleventh.json()).error, "ip_minute_limit_exceeded");
    assert.equal(r2.uploads.length, 10);

    // Same installId rotating across different IPs hits 20/day installId cap
    for (let i = 0; i < 10; i++) {
      const res = await worker.fetch(
        makeLogRequest(`log rot ${i}`, {
          "CF-Connecting-IP": `203.0.113.${50 + i}`,
          "X-Hisn-Install-Id": "dev-a",
        }),
        env
      );
      assert.equal(res.status, 200);
    }
    const twentyFirst = await worker.fetch(
      makeLogRequest("log rot 21", {
        "CF-Connecting-IP": "203.0.113.99",
        "X-Hisn-Install-Id": "dev-a",
      }),
      env
    );
    assert.equal(twentyFirst.status, 429);
    assert.equal(twentyFirst.headers.get("Retry-After"), "3600");
    assert.equal((await twentyFirst.json()).error, "install_daily_limit_exceeded");
    assert.equal(r2.uploads.length, 20);
  });

  it("uploads valid telemetry log to R2 with expected key and metadata", async () => {
    const r2 = makeR2Mock();
    const rateDo = makeRateLimiterDoBinding();
    const env = {
      HISN_CLIENT_KEY: "telemetry-secret-key",
      LOGS_BUCKET: r2,
      TELEMETRY_RATE_LIMITER: rateDo,
    };

    const res = await worker.fetch(makeLogRequest("# Report\nEverything works"), env);
    assert.equal(res.status, 200);
    const json = await res.json();
    assert.equal(json.ok, true);
    assert.match(json.referenceCode, /^HSN-[A-Z]{2}\d{4}$/);

    assert.equal(r2.uploads.length, 1);
    const upload = r2.uploads[0];
    assert.ok(upload.key.startsWith("logs/stable/v50/"));
    assert.ok(upload.key.includes(json.referenceCode));
    assert.equal(upload.body, "# Report\nEverything works");
    assert.equal(upload.options.customMetadata.referenceCode, json.referenceCode);
    assert.equal(upload.options.customMetadata.channel, "stable");
  });
});

describe("Telegram Notifier", () => {
  it("extractUserNote handles Arabic/multiline/special chars, absent markers, and empty notes", () => {
    const note = "مرحبا! التطبيق توقف <script>&*_\nالسطر الثاني";
    const report = `# Report\n${USER_NOTE_START}\n  ${note}  \n${USER_NOTE_END}\n## Logs`;
    assert.equal(extractUserNote(report), note);

    assert.equal(extractUserNote("# Report without markers"), "");
    assert.equal(extractUserNote(`${USER_NOTE_START}\nonly start`), "");
    assert.equal(extractUserNote(`${USER_NOTE_END}\n${USER_NOTE_START}`), "");
    assert.equal(extractUserNote(`${USER_NOTE_START}   \n\t  ${USER_NOTE_END}`), "");
    assert.equal(extractUserNote(null), "");
  });

  it("truncateCaption preserves text under limit and truncates Arabic/emoji by code points", () => {
    assert.equal(truncateCaption("قصير 🚀", 10), "قصير 🚀");

    const sample = "أ".repeat(600) + "🚀".repeat(500);
    const truncated = truncateCaption(sample, 1000);
    assert.equal(Array.from(truncated).length, 1000);
    assert.ok(truncated.endsWith("…"));
    assert.ok(!truncated.includes("\uFFFD"));
  });

  it("notifyTelegram returns not_configured when secrets are missing", async () => {
    let called = false;
    const mockFetch = async () => {
      called = true;
      return new Response("{}", { status: 200 });
    };

    const resMissingBoth = await notifyTelegram(
      {},
      {
        referenceCode: "HSN-AB1234",
        channel: "stable",
        trigger: "manual",
        versionCode: "50",
        deviceModel: "Pixel_8",
        bodyText: "# Log",
        fileName: "HSN-AB1234_manual.md",
        fetchImpl: mockFetch,
      }
    );
    assert.deepEqual(resMissingBoth, { sent: false, reason: "not_configured" });

    const resMissingChat = await notifyTelegram(
      { TELEGRAM_BOT_TOKEN: "123:abc" },
      {
        referenceCode: "HSN-AB1234",
        channel: "stable",
        trigger: "manual",
        versionCode: "50",
        deviceModel: "Pixel_8",
        bodyText: "# Log",
        fileName: "HSN-AB1234_manual.md",
        fetchImpl: mockFetch,
      }
    );
    assert.deepEqual(resMissingChat, { sent: false, reason: "not_configured" });
    assert.equal(called, false);
  });

  it("notifyTelegram sends multipart FormData without parse_mode with caption and .md document", async () => {
    const calls = [];
    const mockFetch = async (url, init) => {
      calls.push({ url, init });
      return new Response(JSON.stringify({ ok: true }), { status: 200 });
    };

    const reportBody = `# Report\n${USER_NOTE_START}\nرسالة *المستخدم* <test>\n${USER_NOTE_END}\nLog details`;
    const result = await notifyTelegram(
      { TELEGRAM_BOT_TOKEN: "bot-token-test", TELEGRAM_ADMIN_CHAT_ID: "987654321" },
      {
        referenceCode: "HSN-CD5678",
        channel: "beta",
        trigger: "crash",
        versionCode: "77",
        deviceModel: "SM-S928B",
        bodyText: reportBody,
        fileName: "HSN-CD5678_crash.md",
        fetchImpl: mockFetch,
      }
    );

    assert.deepEqual(result, { sent: true });
    assert.equal(calls.length, 1);
    assert.equal(calls[0].url, "https://api.telegram.org/botbot-token-test/sendDocument");
    assert.equal(calls[0].init.method, "POST");
    assert.ok(calls[0].init.signal instanceof AbortSignal);

    const formData = calls[0].init.body;
    assert.ok(formData instanceof FormData);
    assert.equal(formData.get("chat_id"), "987654321");
    assert.equal(formData.has("parse_mode"), false);

    const caption = formData.get("caption");
    assert.ok(caption.includes("HSN-CD5678"));
    assert.ok(caption.includes("crash"));
    assert.ok(caption.includes("beta"));
    assert.ok(caption.includes("77"));
    assert.ok(caption.includes("SM-S928B"));
    assert.ok(caption.includes("رسالة *المستخدم* <test>"));

    const doc = formData.get("document");
    assert.ok(doc instanceof Blob);
    assert.equal(doc.name, "HSN-CD5678_crash.md");
    assert.equal(await doc.text(), reportBody);
  });

  it("worker returns HTTP 200 ok even when Telegram fetch returns 500 or throws", async () => {
    const originalFetch = globalThis.fetch;
    try {
      const r2 = makeR2Mock();
      const rateDo = makeRateLimiterDoBinding();
      const env = {
        HISN_CLIENT_KEY: "telemetry-secret-key",
        LOGS_BUCKET: r2,
        TELEMETRY_RATE_LIMITER: rateDo,
        TELEGRAM_BOT_TOKEN: "dummy-token",
        TELEGRAM_ADMIN_CHAT_ID: "12345",
      };

      globalThis.fetch = async () => new Response("telegram down", { status: 500 });
      const res500 = await worker.fetch(makeLogRequest("# Report 500"), env);
      assert.equal(res500.status, 200);
      const json500 = await res500.json();
      assert.equal(json500.ok, true);
      assert.match(json500.referenceCode, /^HSN-[A-Z]{2}\d{4}$/);

      globalThis.fetch = async () => {
        throw new Error("network boom");
      };
      const resThrow = await worker.fetch(makeLogRequest("# Report throw"), env);
      assert.equal(resThrow.status, 200);
      const jsonThrow = await resThrow.json();
      assert.equal(jsonThrow.ok, true);
      assert.match(jsonThrow.referenceCode, /^HSN-[A-Z]{2}\d{4}$/);

      assert.equal(r2.uploads.length, 2);
    } finally {
      globalThis.fetch = originalFetch;
    }
  });
});
