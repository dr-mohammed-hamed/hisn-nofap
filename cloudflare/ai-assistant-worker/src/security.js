// Security, authentication, kill-switch, rate-limiting, and zero-log aggregate metrics.
// ZERO-LOG POLICY: Never store or log user messages, summaries, notes, deviceContext, installId, sessionId, or IP in metrics.

const METRICS_TTL_SECONDS = 14 * 24 * 60 * 60; // 14 days
const inMemoryCounters = new Map();
const inMemoryMetrics = new Map();

export function resetInMemoryRateLimits() {
  inMemoryCounters.clear();
  inMemoryMetrics.clear();
}

export function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const enc = new TextEncoder();
  const bufA = enc.encode(a);
  const bufB = enc.encode(b);
  const maxLen = Math.max(bufA.length, bufB.length);
  let diff = bufA.length ^ bufB.length;
  for (let i = 0; i < maxLen; i++) {
    const x = i < bufA.length ? bufA[i] : 0;
    const y = i < bufB.length ? bufB[i] : 0;
    diff |= x ^ y;
  }
  return diff === 0;
}

export function isAuthorizedClient(request, env) {
  const expectedKey = typeof env?.HISN_CLIENT_KEY === "string" ? env.HISN_CLIENT_KEY : "";
  const providedKey = request.headers.get("X-Hisn-Client-Key") || "";
  if (!expectedKey || !providedKey) return false;
  return constantTimeEqual(providedKey, expectedKey);
}

export function hasAdminKeyConfigured(env) {
  return typeof env?.HISN_ADMIN_KEY === "string" && env.HISN_ADMIN_KEY.trim().length > 0;
}

export function isAuthorizedAdmin(request, env) {
  const expectedKey = typeof env?.HISN_ADMIN_KEY === "string" ? env.HISN_ADMIN_KEY.trim() : "";
  const providedKey = (request.headers.get("X-Hisn-Admin-Key") || "").trim();
  if (!expectedKey || !providedKey) return false;
  return constantTimeEqual(providedKey, expectedKey);
}

export async function hashSessionId(rawSessionId) {
  if (typeof rawSessionId !== "string") return null;
  const trimmed = rawSessionId.trim();
  if (!trimmed) return null;
  try {
    const data = new TextEncoder().encode(`hisn-sticky:${trimmed}`);
    const digest = await crypto.subtle.digest("SHA-256", data);
    const bytes = new Uint8Array(digest);
    let hex = "";
    for (let i = 0; i < 16; i++) {
      hex += bytes[i].toString(16).padStart(2, "0");
    }
    return hex;
  } catch {
    return null;
  }
}

export function sanitizeInstallId(raw) {
  const cleaned = String(raw || "anon")
    .replace(/[^a-zA-Z0-9._-]/g, "_")
    .slice(0, 64);
  return cleaned || "anon";
}

function parsePositiveInt(val, fallback) {
  const n = Number.parseInt(String(val ?? ""), 10);
  return Number.isFinite(n) && n > 0 ? n : fallback;
}

export function getRateLimitConfig(env) {
  return {
    dailyLimit: parsePositiveInt(env?.DAILY_LIMIT_PER_DEVICE, 20),
    minuteLimit: parsePositiveInt(env?.MINUTE_LIMIT_PER_DEVICE, 6),
    globalDailyCap: parsePositiveInt(env?.GLOBAL_DAILY_REQUEST_CAP, 10000),
  };
}

async function readKvBooleanFlag(env, kvKey, envValue, defaultBoolean) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    try {
      const kvFlag = await env.RATE_LIMIT_KV.get(kvKey);
      if (kvFlag !== null && kvFlag !== undefined) {
        const normalized = String(kvFlag).trim().toLowerCase();
        if (normalized === "false" || normalized === "0" || normalized === "off") {
          return false;
        }
        if (normalized === "true" || normalized === "1" || normalized === "on") {
          return true;
        }
      }
    } catch {
      // Fall back to env var if KV read fails transiently
    }
  }
  const fallbackRaw = envValue ?? (defaultBoolean ? "true" : "false");
  const envFlag = String(fallbackRaw).trim().toLowerCase();
  return envFlag === "true" || envFlag === "1" || envFlag === "on";
}

export async function isAiEnabled(env) {
  return readKvBooleanFlag(env, "AI_ENABLED", env?.AI_ENABLED, true);
}

export async function isPaidFallbackEnabled(env) {
  return readKvBooleanFlag(env, "PAID_FALLBACK_ENABLED", env?.PAID_FALLBACK_ENABLED, true);
}

export function getPaidDailyCap(env) {
  return parsePositiveInt(env?.PAID_DAILY_CAP, 300);
}

export async function getPaidUsageStatus(env, nowMs = Date.now()) {
  const enabled = await isPaidFallbackEnabled(env);
  const dailyCap = getPaidDailyCap(env);
  const isoDate = new Date(nowMs).toISOString().slice(0, 10);
  const key = `rl:paid:${isoDate}`;
  let usedToday = 0;
  try {
    usedToday = await readCounter(env, key, nowMs);
  } catch (err) {
    console.warn("Failed to read paid usage counter:", err?.message || err);
    usedToday = null;
  }
  return {
    enabled,
    dailyCap,
    usedToday,
    remainingToday: usedToday === null ? null : Math.max(0, dailyCap - usedToday),
  };
}

export async function canUsePaidQuota(env, nowMs = Date.now()) {
  const enabled = await isPaidFallbackEnabled(env);
  if (!enabled) {
    return { allowed: false, reason: "paid_disabled" };
  }
  const dailyCap = getPaidDailyCap(env);
  const isoDate = new Date(nowMs).toISOString().slice(0, 10);
  const key = `rl:paid:${isoDate}`;
  const used = await readCounter(env, key, nowMs);
  if (used >= dailyCap) {
    return { allowed: false, reason: "paid_daily_cap_exceeded" };
  }
  return {
    allowed: true,
    usedToday: used,
    remainingToday: Math.max(0, dailyCap - used),
  };
}

export async function tryConsumePaidQuota(env, nowMs = Date.now()) {
  const enabled = await isPaidFallbackEnabled(env);
  if (!enabled) {
    return { allowed: false, reason: "paid_disabled" };
  }
  const dailyCap = getPaidDailyCap(env);
  const isoDate = new Date(nowMs).toISOString().slice(0, 10);
  const key = `rl:paid:${isoDate}`;
  const used = await readCounter(env, key, nowMs);
  if (used >= dailyCap) {
    return { allowed: false, reason: "paid_daily_cap_exceeded" };
  }
  const nextUsed = used + 1;
  await writeCounter(env, key, nextUsed, 172800, nowMs);
  return {
    allowed: true,
    usedToday: nextUsed,
    remainingToday: Math.max(0, dailyCap - nextUsed),
  };
}

async function readCounter(env, key, nowMs) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    const raw = await env.RATE_LIMIT_KV.get(key);
    const parsed = Number.parseInt(raw || "0", 10);
    return Number.isFinite(parsed) && parsed >= 0 ? parsed : 0;
  }
  const entry = inMemoryCounters.get(key);
  if (!entry) return 0;
  if (entry.expiresAt <= nowMs) {
    inMemoryCounters.delete(key);
    return 0;
  }
  return entry.count;
}

async function writeCounter(env, key, value, ttlSeconds, nowMs) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.put === "function") {
    await env.RATE_LIMIT_KV.put(key, String(value), { expirationTtl: ttlSeconds });
    return;
  }
  inMemoryCounters.set(key, {
    count: value,
    expiresAt: nowMs + ttlSeconds * 1000,
  });
}

function getBucketKeys(installId, nowMs) {
  const isoDate = new Date(nowMs).toISOString().slice(0, 10);
  const minuteBucket = Math.floor(nowMs / 60000);
  return {
    minuteKey: `rl:min:${installId}:${minuteBucket}`,
    dailyKey: `rl:day:${installId}:${isoDate}`,
    globalKey: `rl:global:${isoDate}`,
  };
}

export async function getRemainingToday(env, installId, nowMs = Date.now()) {
  const { dailyLimit } = getRateLimitConfig(env);
  const safeId = sanitizeInstallId(installId);
  const { dailyKey } = getBucketKeys(safeId, nowMs);
  try {
    const used = await readCounter(env, dailyKey, nowMs);
    return Math.max(0, dailyLimit - used);
  } catch {
    return null;
  }
}

export async function checkAndIncrementRateLimits(env, installId, nowMs = Date.now(), clientIp = null) {
  const { dailyLimit, minuteLimit, globalDailyCap } = getRateLimitConfig(env);
  const safeId = sanitizeInstallId(installId);
  const safeIp = clientIp ? sanitizeInstallId(clientIp) : null;

  // Optional native Cloudflare [[ratelimits]] binding
  if (env?.RATE_LIMITER && typeof env.RATE_LIMITER.limit === "function") {
    const limiterKey = safeIp ? `${safeId}:${safeIp}` : safeId;
    const { success } = await env.RATE_LIMITER.limit({ key: limiterKey });
    if (!success) {
      return {
        allowed: false,
        reason: "minute_limit_exceeded",
        retryAfterSeconds: 60,
        remainingToday: await getRemainingToday(env, safeId, nowMs),
      };
    }
  }

  const { minuteKey, dailyKey, globalKey } = getBucketKeys(safeId, nowMs);
  const ipBuckets = safeIp ? getBucketKeys(`ip_${safeIp}`, nowMs) : null;

  const [minuteCount, dailyCount, globalCount, ipMinuteCount, ipDailyCount] = await Promise.all([
    readCounter(env, minuteKey, nowMs),
    readCounter(env, dailyKey, nowMs),
    readCounter(env, globalKey, nowMs),
    ipBuckets ? readCounter(env, ipBuckets.minuteKey, nowMs) : Promise.resolve(0),
    ipBuckets ? readCounter(env, ipBuckets.dailyKey, nowMs) : Promise.resolve(0),
  ]);

  if (globalCount >= globalDailyCap) {
    return {
      allowed: false,
      reason: "global_daily_cap_exceeded",
      retryAfterSeconds: 3600,
      remainingToday: Math.max(0, dailyLimit - dailyCount),
    };
  }

  if (minuteCount >= minuteLimit || (ipBuckets && ipMinuteCount >= minuteLimit * 2)) {
    return {
      allowed: false,
      reason: "minute_limit_exceeded",
      retryAfterSeconds: 60,
      remainingToday: Math.max(0, dailyLimit - dailyCount),
    };
  }

  if (dailyCount >= dailyLimit || (ipBuckets && ipDailyCount >= dailyLimit * 3)) {
    return {
      allowed: false,
      reason: "daily_limit_exceeded",
      retryAfterSeconds: 3600,
      remainingToday: 0,
    };
  }

  const nextDaily = dailyCount + 1;
  const writes = [
    writeCounter(env, minuteKey, minuteCount + 1, 120, nowMs),
    writeCounter(env, dailyKey, nextDaily, 172800, nowMs),
    writeCounter(env, globalKey, globalCount + 1, 172800, nowMs),
  ];
  if (ipBuckets) {
    writes.push(
      writeCounter(env, ipBuckets.minuteKey, ipMinuteCount + 1, 120, nowMs),
      writeCounter(env, ipBuckets.dailyKey, ipDailyCount + 1, 172800, nowMs)
    );
  }
  await Promise.all(writes);

  return {
    allowed: true,
    reason: null,
    retryAfterSeconds: 0,
    remainingToday: Math.max(0, dailyLimit - nextDaily),
  };
}

function emptyDailyMetrics(isoDate) {
  return {
    date: isoDate,
    requestsTotal: 0,
    requestsSucceeded: 0,
    requestsFailed: 0,
    failovers: 0,
    memoryUpdatesExtracted: 0,
    memoryUpdatesInvalid: 0,
    byModel: {},
  };
}

function safeMetricKey(raw) {
  return String(raw || "unknown")
    .replace(/[^a-zA-Z0-9._:/-]/g, "_")
    .slice(0, 64);
}

async function readDailyMetricsBlob(env, key, nowMs) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    const raw = await env.RATE_LIMIT_KV.get(key);
    if (!raw) return null;
    try {
      const parsed = JSON.parse(raw);
      return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : null;
    } catch {
      return null;
    }
  }
  const entry = inMemoryMetrics.get(key);
  if (!entry) return null;
  if (entry.expiresAt <= nowMs) {
    inMemoryMetrics.delete(key);
    return null;
  }
  return structuredClone(entry.data);
}

async function writeDailyMetricsBlob(env, key, blob, nowMs) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.put === "function") {
    await env.RATE_LIMIT_KV.put(key, JSON.stringify(blob), { expirationTtl: METRICS_TTL_SECONDS });
    return;
  }
  inMemoryMetrics.set(key, {
    data: structuredClone(blob),
    expiresAt: nowMs + METRICS_TTL_SECONDS * 1000,
  });
}

/**
 * Records a single zero-log aggregate daily metrics object per UTC date.
 * Note: KV is eventually consistent; under high concurrency a rare increment can be lost.
 * OpenRouter dashboard remains the billing source of truth.
 */
export async function recordDailyMetrics(
  env,
  {
    ok = false,
    failover = false,
    memoryExtracted = false,
    memoryInvalid = false,
    attempts = [],
  } = {},
  nowMs = Date.now()
) {
  const isoDate = new Date(nowMs).toISOString().slice(0, 10);
  const key = `metrics:daily:${isoDate}`;
  try {
    const existing = await readDailyMetricsBlob(env, key, nowMs);
    const blob = existing ? { ...emptyDailyMetrics(isoDate), ...existing } : emptyDailyMetrics(isoDate);
    if (!blob.byModel || typeof blob.byModel !== "object" || Array.isArray(blob.byModel)) {
      blob.byModel = {};
    }

    blob.requestsTotal += 1;
    if (ok) {
      blob.requestsSucceeded += 1;
    } else {
      blob.requestsFailed += 1;
    }
    if (failover) {
      blob.failovers += 1;
    }
    if (memoryExtracted) {
      blob.memoryUpdatesExtracted += 1;
    }
    if (memoryInvalid) {
      blob.memoryUpdatesInvalid += 1;
    }

    if (Array.isArray(attempts)) {
      for (const att of attempts) {
        if (!att || typeof att !== "object") continue;
        const modelKey = safeMetricKey(att.model || att.id);
        if (!blob.byModel[modelKey]) {
          blob.byModel[modelKey] = {
            ok: 0,
            fail: 0,
            promptTokens: 0,
            cachedTokens: 0,
            cacheWriteTokens: 0,
            completionTokens: 0,
            reasoningTokens: 0,
            costUsd: 0,
          };
        }
        const entry = blob.byModel[modelKey];
        if (att.ok) {
          entry.ok += 1;
        } else {
          entry.fail += 1;
        }
        const u = att.usage;
        if (u && typeof u === "object") {
          entry.promptTokens += Number(u.promptTokens) || 0;
          entry.cachedTokens += Number(u.cachedTokens) || 0;
          entry.cacheWriteTokens += Number(u.cacheWriteTokens) || 0;
          entry.completionTokens += Number(u.completionTokens) || 0;
          entry.reasoningTokens += Number(u.reasoningTokens) || 0;
          const cost = Number(u.costUsd) || 0;
          if (cost > 0) {
            entry.costUsd = Number((entry.costUsd + cost).toFixed(6));
          }
        }
      }
    }

    await writeDailyMetricsBlob(env, key, blob, nowMs);
  } catch (err) {
    console.warn("Failed to record aggregate metrics:", err?.message || err);
  }
}

export async function getMetricsSummary(env, days = 7, nowMs = Date.now()) {
  const safeDays = Math.min(14, Math.max(1, parsePositiveInt(days, 7)));
  const daily = [];
  for (let i = 0; i < safeDays; i++) {
    const dayMs = nowMs - i * 86_400_000;
    const isoDate = new Date(dayMs).toISOString().slice(0, 10);
    const key = `metrics:daily:${isoDate}`;
    const blob = await readDailyMetricsBlob(env, key, nowMs);
    if (blob) {
      daily.push(blob);
    }
  }
  return {
    daysRequested: safeDays,
    retentionDays: 14,
    daily,
  };
}
