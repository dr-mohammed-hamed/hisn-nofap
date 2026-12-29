import { TelemetryRateLimiter } from "./rate_limit_do.js";
import { notifyTelegram } from "./telegram_notifier.js";

export { TelemetryRateLimiter };

const MAX_BODY_BYTES = 256 * 1024; // 256 KB
const MAX_SECRET_HEADER_LENGTH = 512;

export function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const enc = new TextEncoder();
  const bytesA = enc.encode(a);
  const bytesB = enc.encode(b);
  const maxLen = Math.max(bytesA.length, bytesB.length);
  let diff = bytesA.length ^ bytesB.length;
  for (let i = 0; i < maxLen; i++) {
    diff |= (bytesA[i] ?? 0) ^ (bytesB[i] ?? 0);
  }
  return diff === 0;
}

function sanitizeSegment(raw, fallback) {
  const cleaned = String(raw || fallback)
    .replace(/[^a-zA-Z0-9._-]/g, "_")
    .slice(0, 48);
  return cleaned || fallback;
}

function generateReferenceCode() {
  const num = Math.floor(1000 + Math.random() * 9000);
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZ";
  const c1 = chars[Math.floor(Math.random() * chars.length)];
  const c2 = chars[Math.floor(Math.random() * chars.length)];
  return `HSN-${c1}${c2}${num}`;
}

async function checkTelemetryRateLimit(env, { ip, installId }) {
  if (
    !env?.TELEMETRY_RATE_LIMITER ||
    typeof env.TELEMETRY_RATE_LIMITER.idFromName !== "function" ||
    typeof env.TELEMETRY_RATE_LIMITER.get !== "function"
  ) {
    return { allowed: true, reason: null, retryAfterSeconds: 0 };
  }
  const id = env.TELEMETRY_RATE_LIMITER.idFromName("global-telemetry-rate-limiter");
  const stub = env.TELEMETRY_RATE_LIMITER.get(id);
  const res = await stub.fetch("https://telemetry-rate-limiter.internal/check", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ip, installId, nowMs: Date.now() }),
  });
  if (!res.ok) {
    throw new Error(`TelemetryRateLimiter HTTP ${res.status}`);
  }
  return res.json();
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/logs") {
      return new Response(JSON.stringify({ ok: false, error: "not_found" }), {
        status: 404,
        headers: { "Content-Type": "application/json" },
      });
    }

    const expectedKey = typeof env?.HISN_CLIENT_KEY === "string" ? env.HISN_CLIENT_KEY : "";
    const providedKey = request.headers.get("X-Hisn-Client-Key") || "";
    if (
      !expectedKey ||
      !providedKey ||
      expectedKey.length > MAX_SECRET_HEADER_LENGTH ||
      providedKey.length > MAX_SECRET_HEADER_LENGTH ||
      !constantTimeEqual(providedKey, expectedKey)
    ) {
      return new Response(JSON.stringify({ ok: false, error: "unauthorized" }), {
        status: 401,
        headers: { "Content-Type": "application/json" },
      });
    }

    const contentLength = Number(request.headers.get("Content-Length") || "0");
    if (contentLength > MAX_BODY_BYTES) {
      return new Response(JSON.stringify({ ok: false, error: "payload_too_large" }), {
        status: 413,
        headers: { "Content-Type": "application/json" },
      });
    }

    const installId = sanitizeSegment(request.headers.get("X-Hisn-Install-Id"), "anon");
    const clientIp = request.headers.get("CF-Connecting-IP") || "";

    let rateResult;
    try {
      rateResult = await checkTelemetryRateLimit(env, { ip: clientIp, installId });
    } catch (err) {
      console.warn(
        JSON.stringify({ event: "telemetry_rate_limit_failed", errorName: err?.name || "Error" })
      );
      return new Response(JSON.stringify({ ok: false, error: "rate_limiter_unavailable" }), {
        status: 503,
        headers: { "Content-Type": "application/json" },
      });
    }

    if (!rateResult.allowed) {
      const retryAfter = String(rateResult.retryAfterSeconds || 60);
      return new Response(
        JSON.stringify({ ok: false, error: rateResult.reason || "rate_limit_exceeded" }),
        {
          status: 429,
          headers: {
            "Content-Type": "application/json",
            "Retry-After": retryAfter,
          },
        }
      );
    }

    const bodyText = await request.text();
    const byteSize = new TextEncoder().encode(bodyText).length;
    if (byteSize === 0 || byteSize > MAX_BODY_BYTES) {
      return new Response(JSON.stringify({ ok: false, error: "invalid_payload_size" }), {
        status: 400,
        headers: { "Content-Type": "application/json" },
      });
    }

    const channel = sanitizeSegment(request.headers.get("X-Hisn-Channel"), "stable");
    const trigger = sanitizeSegment(request.headers.get("X-Hisn-Trigger"), "manual");
    const versionCode = sanitizeSegment(request.headers.get("X-Hisn-Version-Code"), "0");
    const deviceModel = sanitizeSegment(request.headers.get("X-Hisn-Device-Model"), "unknown");

    const dateDir = new Date().toISOString().slice(0, 10);
    const referenceCode = generateReferenceCode();
    const objectKey = `logs/${channel}/v${versionCode}/${dateDir}/${referenceCode}_${trigger}_${deviceModel}_${installId.slice(0, 8)}.md`;

    await env.LOGS_BUCKET.put(objectKey, bodyText, {
      httpMetadata: { contentType: "text/markdown; charset=utf-8" },
      customMetadata: {
        referenceCode,
        channel,
        trigger,
        versionCode,
        deviceModel,
        uploadedAt: new Date().toISOString(),
      },
    });

    const notifyPromise = notifyTelegram(env, {
      referenceCode,
      channel,
      trigger,
      versionCode,
      deviceModel,
      bodyText,
      fileName: `${referenceCode}_${trigger}.md`,
    });
    if (typeof ctx?.waitUntil === "function") {
      ctx.waitUntil(notifyPromise);
    } else {
      await notifyPromise;
    }

    return new Response(JSON.stringify({ ok: true, referenceCode }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  },
};
