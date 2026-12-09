// Security, authentication, kill-switch, and rate-limiting helpers.
// ZERO-LOG POLICY: Never log user messages, deviceContext, or secrets.

const inMemoryCounters = new Map();

export function resetInMemoryRateLimits() {
  inMemoryCounters.clear();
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
    dailyLimit: parsePositiveInt(env?.DAILY_LIMIT_PER_DEVICE, 50),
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
  return readKvBooleanFlag(env, "PAID_FALLBACK_ENABLED", env?.PAID_FALLBACK_ENABLED, false);
}

export function getPaidDailyCap(env) {
  return parsePositiveInt(env?.PAID_DAILY_CAP, 25);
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
