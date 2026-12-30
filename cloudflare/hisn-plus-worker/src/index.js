// Hisn Plus Cloudflare Worker router.
// Zero external dependencies. SQLite Durable Object state. Ed25519 signed config & tokens.
// ZERO-STORAGE: Receipt images are validated in memory and forwarded straight to Telegram.

import {
  base64Encode,
  constantTimeEqual,
  signEd25519Bytes,
  signEntitlementToken,
} from "./crypto.js";
import { MAX_RECEIPT_BYTES, validateReceiptImageBytes } from "./defaults.js";
import { HisnPlusStoreDO } from "./store_do.js";
import { handleTelegramWebhook, sendPaymentRequestToAdmin } from "./telegram_admin.js";

export { HisnPlusStoreDO };

const MAX_JSON_BYTES = 16 * 1024;
const MAX_MULTIPART_BYTES = 2.5 * 1024 * 1024;
const MAX_SECRET_HEADER_LENGTH = 512;
const IP_WINDOW_MS = 3_600_000;
const MAX_IP_HITS_ENTRIES = 500;
const ipHits = new Map();

async function hashClientIp(ip) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(`hisn-vault-ip:${ip}`));
  return Array.from(new Uint8Array(digest))
    .slice(0, 16)
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

async function readBodyWithLimit(request, maxBytes) {
  const cl = Number(request.headers.get("Content-Length") || 0);
  if (Number.isFinite(cl) && cl > maxBytes) {
    return { ok: false, status: 413, error: "payload_too_large" };
  }
  if (!request.body || typeof request.body.getReader !== "function") {
    const ab = await request.arrayBuffer();
    if (ab.byteLength > maxBytes) {
      return { ok: false, status: 413, error: "payload_too_large" };
    }
    return { ok: true, bytes: new Uint8Array(ab) };
  }
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > maxBytes) {
      await reader.cancel().catch(() => {});
      return { ok: false, status: 413, error: "payload_too_large" };
    }
    chunks.push(value);
  }
  const out = new Uint8Array(total);
  let offset = 0;
  for (const c of chunks) {
    out.set(c, offset);
    offset += c.byteLength;
  }
  return { ok: true, bytes: out };
}

async function readJsonWithLimit(request, maxBytes = MAX_JSON_BYTES) {
  const raw = await readBodyWithLimit(request, maxBytes);
  if (!raw.ok) return raw;
  try {
    return { ok: true, data: JSON.parse(new TextDecoder().decode(raw.bytes)) };
  } catch {
    return { ok: false, status: 400, error: "invalid_json" };
  }
}

function jsonResponse(body, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...extraHeaders,
    },
  });
}

function getStoreStub(env) {
  const ns = env?.PLUS_STORE_DO;
  if (!ns || typeof ns.idFromName !== "function") {
    throw new Error("PLUS_STORE_DO binding is missing");
  }
  return ns.get(ns.idFromName("global"));
}

function checkIpBurst(request, env, bucket = "requests", maxOverride = null) {
  const maxPerHour =
    maxOverride != null
      ? Number(maxOverride)
      : Number(env?.REQUESTS_MAX_PER_IP_PER_HOUR || 5);
  const ip = request.headers.get("CF-Connecting-IP") || "unknown";
  const key = `${bucket}:${ip}`;
  const now = Date.now();
  const cutoff = now - IP_WINDOW_MS;
  const list = (ipHits.get(key) || []).filter((t) => t > cutoff);
  if (list.length >= maxPerHour) {
    ipHits.set(key, list);
    return false;
  }
  if (!ipHits.has(key) && ipHits.size >= MAX_IP_HITS_ENTRIES) {
    for (const [k, v] of ipHits) {
      if (v.every((t) => t <= cutoff)) ipHits.delete(k);
    }
    while (ipHits.size >= MAX_IP_HITS_ENTRIES) {
      const oldestKey = ipHits.keys().next().value;
      if (oldestKey === undefined) break;
      ipHits.delete(oldestKey);
    }
  }
  list.push(now);
  ipHits.set(key, list);
  return true;
}

export function resetIpBurstStateForTests() {
  ipHits.clear();
}

async function isAuthorizedClient(request, env) {
  const expected = env?.HISN_CLIENT_KEY || "";
  const supplied = request.headers.get("X-Hisn-Client-Key") || "";
  if (
    !expected ||
    !supplied ||
    expected.length > MAX_SECRET_HEADER_LENGTH ||
    supplied.length > MAX_SECRET_HEADER_LENGTH
  ) {
    return false;
  }
  return await constantTimeEqual(supplied, expected);
}

async function buildSignedToken(license, env) {
  if (!license || !env?.HISN_PLUS_PRIVATE_KEY_PKCS8) return null;
  const payload = {
    v: 1,
    tier: "plus",
    sub: license.installId,
    lid: license.licenseId,
    plan: license.planId,
    iat: license.issuedAtMs,
    exp: license.expiresAtMs,
    epoch: license.epoch,
  };
  return await signEntitlementToken(payload, env.HISN_PLUS_PRIVATE_KEY_PKCS8);
}

async function parsePaymentRequestPayload(request, env) {
  const contentType = (request.headers.get("Content-Type") || "").toLowerCase();
  const maxReceipt = Number(env?.MAX_RECEIPT_BYTES || MAX_RECEIPT_BYTES);
  const headerInstallId = (request.headers.get("X-Hisn-Install-Id") || "").trim();

  if (contentType.includes("multipart/form-data")) {
    const raw = await readBodyWithLimit(request, MAX_MULTIPART_BYTES);
    if (!raw.ok) return raw;
    let form;
    try {
      form = await new Response(raw.bytes, {
        headers: { "Content-Type": request.headers.get("Content-Type") || "" },
      }).formData();
    } catch {
      return { ok: false, status: 400, error: "invalid_multipart" };
    }
    let receiptImage = null;
    const file = form.get("receipt");
    if (file && typeof file.arrayBuffer === "function" && file.size > 0) {
      const bytes = new Uint8Array(await file.arrayBuffer());
      const mimeType = file.type || "";
      const validation = validateReceiptImageBytes(bytes, mimeType, maxReceipt);
      if (!validation.ok) {
        return {
          ok: false,
          status: validation.status,
          error: validation.error,
          messageAr: validation.messageAr,
          messageEn: validation.messageEn,
        };
      }
      receiptImage = { bytes, mimeType: validation.mimeType };
    }
    return {
      ok: true,
      data: {
        installId: String(form.get("installId") || "").trim() || headerInstallId,
        planId: String(form.get("planId") || "").trim(),
        channelId: String(form.get("channelId") || "").trim(),
        senderRef: String(form.get("senderRef") || "").trim(),
        note: form.get("note") ? String(form.get("note")).trim() : null,
        giftMode: String(form.get("giftMode") || "SELF").trim(),
        amountEgp: parseOptionalStrictInt(form.get("amountEgp")),
      },
      receiptImage,
    };
  }

  const parsedJson = await readJsonWithLimit(request, MAX_JSON_BYTES);
  if (!parsedJson.ok) return parsedJson;
  const body = parsedJson.data;
  return {
    ok: true,
    data: {
      installId: String(body?.installId || "").trim() || headerInstallId,
      planId: String(body?.planId || "").trim(),
      channelId: String(body?.channelId || "").trim(),
      senderRef: String(body?.senderRef || "").trim(),
      note: body?.note ? String(body.note).trim() : null,
      giftMode: String(body?.giftMode || "SELF").trim(),
      amountEgp: parseOptionalStrictInt(body?.amountEgp),
    },
    receiptImage: null,
  };
}

function parseOptionalStrictInt(raw) {
  if (raw == null) return undefined;
  if (typeof raw === "number") return Number.isSafeInteger(raw) ? raw : NaN;
  if (typeof raw === "string" && /^\d+$/.test(raw.trim())) {
    const n = Number(raw.trim());
    return Number.isSafeInteger(n) ? n : NaN;
  }
  return NaN;
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (request.method === "GET" && path === "/health") {
      return jsonResponse({ ok: true, service: "hisn-plus-worker" });
    }

    let storeStub;
    try {
      storeStub = getStoreStub(env);
    } catch {
      return jsonResponse({ ok: false, error: "store_unavailable" }, 500);
    }

    if (request.method === "POST" && path === "/v1/telegram/webhook") {
      return await handleTelegramWebhook(request, env, ctx, storeStub);
    }

    if (!path.startsWith("/v1/")) {
      return jsonResponse({ ok: false, error: "not_found" }, 404);
    }

    if (!(await isAuthorizedClient(request, env))) {
      return jsonResponse({ ok: false, error: "unauthorized" }, 401);
    }

    try {
      if (request.method === "GET" && path === "/v1/config") {
        if (!env?.HISN_PLUS_PRIVATE_KEY_PKCS8) {
          return jsonResponse({ ok: false, error: "signing_key_missing" }, 500);
        }
        const doRes = await storeStub.fetch("https://plus-store/config");
        const bodyText = await doRes.text();
        const sigBytes = await signEd25519Bytes(bodyText, env.HISN_PLUS_PRIVATE_KEY_PKCS8);
        return new Response(bodyText, {
          status: 200,
          headers: {
            "Content-Type": "application/json; charset=utf-8",
            "Cache-Control": "no-store",
            "X-Plus-Signature": base64Encode(sigBytes),
          },
        });
      }

      if (request.method === "GET" && path === "/v1/entitlement/status") {
        if (!checkIpBurst(request, env, "status", env?.STATUS_MAX_PER_IP_PER_HOUR || 120)) {
          return jsonResponse({ ok: false, error: "rate_limited" }, 429);
        }
        if (!env?.HISN_PLUS_PRIVATE_KEY_PKCS8) {
          return jsonResponse({ ok: false, error: "signing_key_missing" }, 500);
        }
        const installId =
          url.searchParams.get("installId") ||
          (request.headers.get("X-Hisn-Install-Id") || "").trim();
        const doRes = await storeStub.fetch(
          `https://plus-store/entitlement/status?installId=${encodeURIComponent(installId)}`
        );
        const data = await doRes.json();
        if (!doRes.ok) return jsonResponse(data, doRes.status);
        const token = data.license ? await buildSignedToken(data.license, env) : null;
        return jsonResponse({ ...data, token });
      }

      if (request.method === "POST" && path === "/v1/requests") {
        if (!checkIpBurst(request, env, "requests", env?.REQUESTS_MAX_PER_IP_PER_HOUR || 5)) {
          return jsonResponse({ ok: false, error: "rate_limited" }, 429);
        }
        if (!env?.HISN_PLUS_PRIVATE_KEY_PKCS8) {
          return jsonResponse({ ok: false, error: "signing_key_missing" }, 500);
        }
        const parsed = await parsePaymentRequestPayload(request, env);
        if (!parsed.ok) {
          return jsonResponse(
            {
              ok: false,
              error: parsed.error,
              messageAr: parsed.messageAr,
              messageEn: parsed.messageEn,
            },
            parsed.status
          );
        }
        const doRes = await storeStub.fetch("https://plus-store/requests/create", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(parsed.data),
        });
        const created = await doRes.json();
        if (!doRes.ok) return jsonResponse(created, doRes.status);

        // Sign provisional token before awaiting Telegram I/O so a concurrent admin
        // rejection cannot race with token signing and return a fresh 12h token.
        const provisionalToken = created.provisionalLicense
          ? await buildSignedToken(created.provisionalLicense, env)
          : null;

        let adminNotified = false;
        if (env?.TELEGRAM_BOT_TOKEN && env?.TELEGRAM_ADMIN_CHAT_ID) {
          try {
            const tgResult = await sendPaymentRequestToAdmin(env, created.request, parsed.receiptImage);
            adminNotified = tgResult?.ok === true;
            if (!adminNotified) {
              console.error(JSON.stringify({ event: "tg_notify_rejected", errorCode: tgResult?.error_code || null }));
            }
          } catch (err) {
            console.error(JSON.stringify({ event: "tg_notify_error", errorName: err?.name || "Error" }));
          }
        }
        return jsonResponse(
          {
            ...created,
            provisionalToken,
            adminNotified,
          },
          201
        );
      }

      if (request.method === "POST" && path === "/v1/gifts/redeem") {
        if (!checkIpBurst(request, env, "redeem", env?.REDEEM_MAX_PER_IP_PER_HOUR || 15)) {
          return jsonResponse({ ok: false, error: "rate_limited" }, 429);
        }
        if (!env?.HISN_PLUS_PRIVATE_KEY_PKCS8) {
          return jsonResponse({ ok: false, error: "signing_key_missing" }, 500);
        }
        const parsed = await readJsonWithLimit(request, MAX_JSON_BYTES);
        if (!parsed.ok) return jsonResponse({ ok: false, error: parsed.error }, parsed.status);
        const headerInstallId = (request.headers.get("X-Hisn-Install-Id") || "").trim();
        const payload = {
          ...parsed.data,
          installId: String(parsed.data?.installId || "").trim() || headerInstallId,
        };
        const doRes = await storeStub.fetch("https://plus-store/gifts/redeem", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(payload),
        });
        const data = await doRes.json();
        if (!doRes.ok) return jsonResponse(data, doRes.status);
        const token = await buildSignedToken(data.license, env);
        return jsonResponse({ ...data, token });
      }

      if (request.method === "POST" && path === "/v1/gifts/vault/claim") {
        if (!checkIpBurst(request, env, "vault_claim", env?.VAULT_CLAIM_MAX_PER_IP_PER_HOUR || 5)) {
          return jsonResponse({ ok: false, error: "rate_limited" }, 429);
        }
        if (!env?.HISN_PLUS_PRIVATE_KEY_PKCS8) {
          return jsonResponse({ ok: false, error: "signing_key_missing" }, 500);
        }
        const parsed = await readJsonWithLimit(request, MAX_JSON_BYTES);
        if (!parsed.ok) return jsonResponse({ ok: false, error: parsed.error }, parsed.status);
        const headerInstallId = (request.headers.get("X-Hisn-Install-Id") || "").trim();
        const rawIp = request.headers.get("CF-Connecting-IP") || "unknown";
        const clientIpHash = await hashClientIp(rawIp);
        const payload = {
          installId: String(parsed.data?.installId || "").trim() || headerInstallId,
          clientIpHash,
        };
        const doRes = await storeStub.fetch("https://plus-store/gifts/vault/claim", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(payload),
        });
        const data = await doRes.json();
        if (!doRes.ok) return jsonResponse(data, doRes.status);
        const token = await buildSignedToken(data.license, env);
        return jsonResponse({ ...data, token });
      }

      if (request.method === "POST" && path === "/v1/trial/start") {
        if (!checkIpBurst(request, env, "trial_start", env?.TRIAL_MAX_PER_IP_PER_HOUR || 5)) {
          return jsonResponse({ ok: false, error: "rate_limited" }, 429);
        }
        if (!env?.HISN_PLUS_PRIVATE_KEY_PKCS8) {
          return jsonResponse({ ok: false, error: "signing_key_missing" }, 500);
        }
        const parsed = await readJsonWithLimit(request, MAX_JSON_BYTES);
        if (!parsed.ok) return jsonResponse({ ok: false, error: parsed.error }, parsed.status);
        const headerInstallId = (request.headers.get("X-Hisn-Install-Id") || "").trim();
        const installId = String(parsed.data?.installId || "").trim() || headerInstallId;
        const doRes = await storeStub.fetch("https://plus-store/trial/start", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ installId }),
        });
        const data = await doRes.json();
        if (!doRes.ok) return jsonResponse(data, doRes.status);
        const token = await buildSignedToken(data.license, env);
        return jsonResponse({ ...data, token }, 201);
      }

      return jsonResponse({ ok: false, error: "not_found" }, 404);
    } catch (err) {
      console.error(JSON.stringify({ event: "plus_worker_error", errorName: err?.name || "Error" }));
      return jsonResponse({ ok: false, error: "internal_error" }, 500);
    }
  },
};
