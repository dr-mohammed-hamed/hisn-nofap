// Security, authentication, kill-switch, Free-plan KV-optimized rate limiting (<= 2 KV writes/req),
// and zero-log aggregate daily metrics.
// ZERO-LOG POLICY: Never store or log user messages, images, base64, summaries, notes, deviceContext,
// installId, sessionId, or IP in metrics.

const METRICS_TTL_SECONDS = 14 * 24 * 60 * 60; // 14 days
const DEVICE_DAILY_TTL_SECONDS = 172_800; // 48 hours
const MINUTE_BUCKET_TTL_SECONDS = 120;
const PRUNE_INTERVAL_MS = 60_000;
const MIN_SIZE_PRUNE_INTERVAL_MS = 5_000;
const PRUNE_SIZE_THRESHOLD = 512;
const MAX_IN_MEMORY_ENTRIES = 2048;
const MAX_SECRET_HEADER_LENGTH = 512;
const FORBIDDEN_METRIC_KEYS = new Set(["__proto__", "constructor", "prototype"]);

const inMemoryMinuteCounters = new Map();
const inMemoryIpDailyCounters = new Map();
const inMemoryCounters = new Map(); // Fallback only when env.RATE_LIMIT_KV is unbound
const inMemoryMetrics = new Map();
const dailyKeyLocks = new Map();
const lastKnownKvFlags = new Map();
let inFlightGlobal = 0;
let lastPruneMs = 0;

export function resetInMemoryRateLimits() {
  inMemoryMinuteCounters.clear();
  inMemoryIpDailyCounters.clear();
  inMemoryCounters.clear();
  inMemoryMetrics.clear();
  dailyKeyLocks.clear();
  lastKnownKvFlags.clear();
  inFlightGlobal = 0;
  lastPruneMs = 0;
}

function pruneExpiredMapEntries(map, nowMs) {
  for (const [key, entry] of map) {
    if (!entry || entry.expiresAt <= nowMs) {
      map.delete(key);
    }
  }
}

function enforceMaxMapSize(map, maxEntries) {
  while (map.size > maxEntries) {
    const oldestKey = map.keys().next().value;
    if (oldestKey === undefined) break;
    map.delete(oldestKey);
  }
}

function maybePruneInMemoryMaps(nowMs) {
  const elapsed = nowMs - lastPruneMs;
  const needsTimePrune = elapsed >= PRUNE_INTERVAL_MS;
  const needsSizePrune =
    elapsed >= MIN_SIZE_PRUNE_INTERVAL_MS &&
    (inMemoryMinuteCounters.size >= PRUNE_SIZE_THRESHOLD ||
      inMemoryIpDailyCounters.size >= PRUNE_SIZE_THRESHOLD);
  if (!needsTimePrune && !needsSizePrune) return;
  lastPruneMs = nowMs;
  pruneExpiredMapEntries(inMemoryMinuteCounters, nowMs);
  pruneExpiredMapEntries(inMemoryIpDailyCounters, nowMs);
  enforceMaxMapSize(inMemoryMinuteCounters, MAX_IN_MEMORY_ENTRIES);
  enforceMaxMapSize(inMemoryIpDailyCounters, MAX_IN_MEMORY_ENTRIES);
}

function readInMemoryCounter(map, key, nowMs) {
  const entry = map.get(key);
  if (!entry) return 0;
  if (entry.expiresAt <= nowMs) {
    map.delete(key);
    return 0;
  }
  return entry.count;
}

function incrementInMemoryCounter(map, key, ttlSeconds, nowMs) {
  const current = readInMemoryCounter(map, key, nowMs);
  if (!map.has(key) && map.size >= MAX_IN_MEMORY_ENTRIES) {
    const oldestKey = map.keys().next().value;
    if (oldestKey !== undefined) {
      map.delete(oldestKey);
    }
  }
  const next = current + 1;
  map.set(key, {
    count: next,
    expiresAt: nowMs + ttlSeconds * 1000,
  });
  return next;
}

function decrementInMemoryCounter(map, key, nowMs) {
  const entry = map.get(key);
  if (!entry) return;
  if (entry.expiresAt <= nowMs) {
    map.delete(key);
    return;
  }
  if (entry.count <= 1) {
    map.delete(key);
  } else {
    entry.count -= 1;
  }
}

async function withDailyKeyLock(key, fn) {
  const prev = dailyKeyLocks.get(key) || Promise.resolve();
  let release;
  const next = new Promise((resolve) => {
    release = resolve;
  });
  const tail = prev.then(() => next, () => next);
  dailyKeyLocks.set(key, tail);
  try {
    await prev;
    return await fn();
  } finally {
    release();
    if (dailyKeyLocks.get(key) === tail) {
      dailyKeyLocks.delete(key);
    }
  }
}

function hasFiniteNonNegNumber(value) {
  return typeof value === "number" && Number.isFinite(value) && value >= 0;
}

function toNonNegInt(value) {
  if (typeof value === "number") {
    return Number.isFinite(value) && value > 0 ? Math.trunc(value) : 0;
  }
  if (typeof value === "string") {
    const trimmed = value.trim();
    if (!/^\d+$/.test(trimmed)) return 0;
    const n = Number(trimmed);
    return Number.isSafeInteger(n) && n > 0 ? n : 0;
  }
  return 0;
}

export async function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const enc = new TextEncoder();
  const [hashA, hashB] = await Promise.all([
    crypto.subtle.digest("SHA-256", enc.encode(a)),
    crypto.subtle.digest("SHA-256", enc.encode(b)),
  ]);
  const viewA = new Uint8Array(hashA);
  const viewB = new Uint8Array(hashB);
  if (typeof crypto.subtle.timingSafeEqual === "function") {
    return crypto.subtle.timingSafeEqual(viewA, viewB);
  }
  // Fixed 32-byte digest comparison fallback for runtimes without crypto.subtle.timingSafeEqual (e.g., Node.js)
  let diff = 0;
  for (let i = 0; i < 32; i++) {
    diff |= viewA[i] ^ viewB[i];
  }
  return diff === 0;
}

export async function isAuthorizedClient(request, env) {
  const expectedKey = typeof env?.HISN_CLIENT_KEY === "string" ? env.HISN_CLIENT_KEY : "";
  const providedKey = request.headers.get("X-Hisn-Client-Key") || "";
  if (
    !expectedKey ||
    !providedKey ||
    expectedKey.length > MAX_SECRET_HEADER_LENGTH ||
    providedKey.length > MAX_SECRET_HEADER_LENGTH
  ) {
    return false;
  }
  return constantTimeEqual(providedKey, expectedKey);
}

export function hasAdminKeyConfigured(env) {
  return typeof env?.HISN_ADMIN_KEY === "string" && env.HISN_ADMIN_KEY.trim().length > 0;
}

export async function isAuthorizedAdmin(request, env) {
  const expectedKey = typeof env?.HISN_ADMIN_KEY === "string" ? env.HISN_ADMIN_KEY.trim() : "";
  const providedKey = (request.headers.get("X-Hisn-Admin-Key") || "").trim();
  if (
    !expectedKey ||
    !providedKey ||
    expectedKey.length > MAX_SECRET_HEADER_LENGTH ||
    providedKey.length > MAX_SECRET_HEADER_LENGTH
  ) {
    return false;
  }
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
  } catch (err) {
    console.warn(JSON.stringify({ event: "hash_session_failed", errorName: err?.name || "Error" }));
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
  if (typeof val === "number") {
    return Number.isInteger(val) && val > 0 ? val : fallback;
  }
  if (typeof val === "string") {
    const trimmed = val.trim();
    if (!/^\d+$/.test(trimmed)) return fallback;
    const n = Number(trimmed);
    return Number.isSafeInteger(n) && n > 0 ? n : fallback;
  }
  return fallback;
}

export function getRateLimitConfig(env) {
  return {
    dailyLimit: parsePositiveInt(env?.DAILY_LIMIT_PER_DEVICE, 20),
    minuteLimit: parsePositiveInt(env?.MINUTE_LIMIT_PER_DEVICE, 6),
    globalDailyCap: parsePositiveInt(env?.GLOBAL_DAILY_REQUEST_CAP, 10000),
  };
}

export function getImageDailyLimit(env) {
  return parsePositiveInt(env?.IMAGE_DAILY_LIMIT_PER_DEVICE, 5);
}

export function getPlusLimits(env) {
  return {
    plusDailyLimit: parsePositiveInt(env?.PLUS_DAILY_LIMIT_PER_DEVICE, 60),
    plusImageDailyLimit: parsePositiveInt(env?.PLUS_IMAGE_DAILY_LIMIT_PER_DEVICE, 15),
    plusPaidDailyCap: parsePositiveInt(env?.PLUS_PAID_DAILY_CAP, 2000),
  };
}

export function getActivationCoachLimits(env) {
  return {
    coachDailyLimit: parsePositiveInt(env?.ACTIVATION_COACH_DAILY_LIMIT, 15),
    coachWebSearchLimit: parsePositiveInt(env?.ACTIVATION_COACH_WEB_SEARCH_LIMIT, 2),
  };
}

export function getChatWebSearchLimit(env, { isPlus = false } = {}) {
  return isPlus
    ? parsePositiveInt(env?.PLUS_CHAT_WEB_SEARCH_DAILY_LIMIT, 8)
    : parsePositiveInt(env?.CHAT_WEB_SEARCH_DAILY_LIMIT, 3);
}

async function readKvBooleanFlag(
  env,
  kvKey,
  envValue,
  defaultBoolean,
  { failClosedOnKvError = false } = {}
) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    try {
      const kvFlag = await env.RATE_LIMIT_KV.get(kvKey);
      if (kvFlag !== null && kvFlag !== undefined) {
        const normalized = String(kvFlag).trim().toLowerCase();
        if (normalized === "false" || normalized === "0" || normalized === "off") {
          lastKnownKvFlags.set(kvKey, false);
          return false;
        }
        if (normalized === "true" || normalized === "1" || normalized === "on") {
          lastKnownKvFlags.set(kvKey, true);
          return true;
        }
      } else {
        lastKnownKvFlags.delete(kvKey);
      }
    } catch (err) {
      console.warn(
        JSON.stringify({
          event: "kv_flag_read_failed",
          key: kvKey,
          errorName: err?.name || "Error",
        })
      );
      if (lastKnownKvFlags.has(kvKey)) {
        return lastKnownKvFlags.get(kvKey);
      }
      if (failClosedOnKvError) {
        return false;
      }
    }
  }
  const fallbackRaw = envValue ?? (defaultBoolean ? "true" : "false");
  const envFlag = String(fallbackRaw).trim().toLowerCase();
  return envFlag === "true" || envFlag === "1" || envFlag === "on";
}

export async function isAiEnabled(env) {
  return readKvBooleanFlag(env, "AI_ENABLED", env?.AI_ENABLED, true, {
    failClosedOnKvError: false,
  });
}

export async function isImageEnabled(env) {
  return readKvBooleanFlag(env, "IMAGE_ENABLED", env?.IMAGE_ENABLED, true, {
    failClosedOnKvError: true,
  });
}

export async function isPaidFallbackEnabled(env) {
  return readKvBooleanFlag(env, "PAID_FALLBACK_ENABLED", env?.PAID_FALLBACK_ENABLED, true, {
    failClosedOnKvError: true,
  });
}

export function getPaidDailyCap(env) {
  return parsePositiveInt(env?.PAID_DAILY_CAP, 300);
}

async function readLegacyCounter(env, key, nowMs) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    const raw = await env.RATE_LIMIT_KV.get(key);
    return toNonNegInt(raw);
  }
  return readInMemoryCounter(inMemoryCounters, key, nowMs);
}

function parseDeviceDailyValue(raw) {
  const empty = {
    count: 0,
    imgCount: 0,
    coachUsed: 0,
    coachWebSearchUsed: 0,
    chatWebSearchUsed: 0,
  };
  if (raw === null || raw === undefined) {
    return empty;
  }
  const trimmed = String(raw).trim();
  if (!trimmed) {
    return empty;
  }
  // Backward compatibility with legacy plain-integer KV values (e.g. "7")
  if (/^\d+$/.test(trimmed)) {
    return { ...empty, count: toNonNegInt(trimmed) };
  }
  try {
    const parsed = JSON.parse(trimmed);
    if (typeof parsed === "number") {
      return { ...empty, count: toNonNegInt(parsed) };
    }
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return {
        count: toNonNegInt(parsed.count),
        imgCount: toNonNegInt(parsed.imgCount),
        coachUsed: toNonNegInt(parsed.coachUsed),
        coachWebSearchUsed: toNonNegInt(parsed.coachWebSearchUsed),
        chatWebSearchUsed: toNonNegInt(parsed.chatWebSearchUsed),
      };
    }
  } catch (err) {
    console.warn(JSON.stringify({ event: "parse_device_daily_failed", errorName: err?.name || "Error" }));
    return empty;
  }
  return empty;
}

async function readDeviceDailyState(env, key, nowMs) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    const raw = await env.RATE_LIMIT_KV.get(key);
    return parseDeviceDailyValue(raw);
  }
  const entry = inMemoryCounters.get(key);
  if (!entry) {
    return { count: 0, imgCount: 0, coachUsed: 0, coachWebSearchUsed: 0, chatWebSearchUsed: 0 };
  }
  if (entry.expiresAt <= nowMs) {
    inMemoryCounters.delete(key);
    return { count: 0, imgCount: 0, coachUsed: 0, coachWebSearchUsed: 0, chatWebSearchUsed: 0 };
  }
  return parseDeviceDailyValue(entry.value);
}

async function writeDeviceDailyState(env, key, state, nowMs) {
  const payload = {
    count: toNonNegInt(state?.count),
    imgCount: toNonNegInt(state?.imgCount),
  };
  const coachUsed = toNonNegInt(state?.coachUsed);
  const coachWebSearchUsed = toNonNegInt(state?.coachWebSearchUsed);
  const chatWebSearchUsed = toNonNegInt(state?.chatWebSearchUsed);
  if (coachUsed > 0) payload.coachUsed = coachUsed;
  if (coachWebSearchUsed > 0) payload.coachWebSearchUsed = coachWebSearchUsed;
  if (chatWebSearchUsed > 0) payload.chatWebSearchUsed = chatWebSearchUsed;
  const serialized = JSON.stringify(payload);
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.put === "function") {
    await env.RATE_LIMIT_KV.put(key, serialized, { expirationTtl: DEVICE_DAILY_TTL_SECONDS });
    return;
  }
  inMemoryCounters.set(key, {
    value: serialized,
    expiresAt: nowMs + DEVICE_DAILY_TTL_SECONDS * 1000,
  });
}

function getIsoDate(nowMs) {
  return new Date(nowMs).toISOString().slice(0, 10);
}

function getDailyMetricsKey(isoDate) {
  return `metrics:daily:${isoDate}`;
}

function getDeviceDailyKey(safeId, isoDate) {
  return `rl:day:${safeId}:${isoDate}`;
}

function getPaidQuotaStub(env) {
  if (
    !env?.PAID_QUOTA_DO ||
    typeof env.PAID_QUOTA_DO.idFromName !== "function" ||
    typeof env.PAID_QUOTA_DO.get !== "function"
  ) {
    return null;
  }
  const id = env.PAID_QUOTA_DO.idFromName("global-paid-quota");
  return env.PAID_QUOTA_DO.get(id);
}

async function readPaidUsedFromDo(env, isoDate, bucket = "free") {
  const stub = getPaidQuotaStub(env);
  if (!stub) return null;
  const normalizedBucket = bucket === "plus" ? "plus" : "free";
  const res = await stub.fetch(
    `https://paid-quota.internal/status?dateKey=${encodeURIComponent(isoDate)}&bucket=${normalizedBucket}`,
    { method: "GET" }
  );
  if (!res.ok) {
    throw new Error(`PaidQuotaCoordinator status HTTP ${res.status}`);
  }
  const data = await res.json();
  return toNonNegInt(data?.used);
}

async function readPaidUsedToday(env, isoDate, nowMs, { preloadedMetrics, metricsLoaded = false } = {}) {
  let blob = null;
  if (metricsLoaded) {
    blob = preloadedMetrics;
  } else {
    const state = await readDailyMetricsState(env, getDailyMetricsKey(isoDate), nowMs);
    blob = state.data;
  }
  if (blob && hasFiniteNonNegNumber(blob.paidUsed)) {
    return Math.trunc(blob.paidUsed);
  }
  // Backward-compatible fallback for legacy rl:paid:<date> key
  return readLegacyCounter(env, `rl:paid:${isoDate}`, nowMs);
}

async function readPlusPaidUsedToday(env, isoDate, nowMs, { preloadedMetrics, metricsLoaded = false } = {}) {
  let blob = null;
  if (metricsLoaded) {
    blob = preloadedMetrics;
  } else {
    const state = await readDailyMetricsState(env, getDailyMetricsKey(isoDate), nowMs);
    blob = state.data;
  }
  if (blob && hasFiniteNonNegNumber(blob.plusPaidUsed)) {
    return Math.trunc(blob.plusPaidUsed);
  }
  return 0;
}

export async function getPaidUsageStatus(env, nowMs = Date.now()) {
  const enabled = await isPaidFallbackEnabled(env);
  const dailyCap = getPaidDailyCap(env);
  const plusDailyCap = getPlusLimits(env).plusPaidDailyCap;
  const isoDate = getIsoDate(nowMs);
  let usedToday = 0;
  let plusUsedToday = 0;
  try {
    const [doUsed, doPlusUsed] = await Promise.all([
      readPaidUsedFromDo(env, isoDate, "free"),
      readPaidUsedFromDo(env, isoDate, "plus"),
    ]);
    usedToday = doUsed !== null ? doUsed : await readPaidUsedToday(env, isoDate, nowMs);
    plusUsedToday = doPlusUsed !== null ? doPlusUsed : await readPlusPaidUsedToday(env, isoDate, nowMs);
  } catch (err) {
    console.warn(JSON.stringify({ event: "paid_usage_read_failed", errorName: err?.name || "Error" }));
    usedToday = null;
    plusUsedToday = null;
  }
  return {
    enabled,
    dailyCap,
    usedToday,
    remainingToday: usedToday === null ? null : Math.max(0, dailyCap - usedToday),
    plusDailyCap,
    plusUsedToday,
    plusRemainingToday: plusUsedToday === null ? null : Math.max(0, plusDailyCap - plusUsedToday),
  };
}

export async function canUsePaidQuota(
  env,
  nowMs = Date.now(),
  { preloadedMetrics, metricsLoaded = false, inFlightPaid = 0, isPlus = false } = {}
) {
  const enabled = await isPaidFallbackEnabled(env);
  if (!enabled) {
    return { allowed: false, reason: "paid_disabled", usedToday: 0, dailyCap: 0, remainingToday: 0 };
  }
  const dailyCap = isPlus ? getPlusLimits(env).plusPaidDailyCap : getPaidDailyCap(env);
  const isoDate = getIsoDate(nowMs);
  const used = isPlus
    ? await readPlusPaidUsedToday(env, isoDate, nowMs, { preloadedMetrics, metricsLoaded })
    : await readPaidUsedToday(env, isoDate, nowMs, { preloadedMetrics, metricsLoaded });
  const effectiveUsed = used + toNonNegInt(inFlightPaid);
  if (effectiveUsed >= dailyCap) {
    return {
      allowed: false,
      reason: "paid_daily_cap_exceeded",
      usedToday: used,
      dailyCap,
      remainingToday: 0,
    };
  }
  return {
    allowed: true,
    usedToday: used,
    dailyCap,
    remainingToday: Math.max(0, dailyCap - effectiveUsed),
  };
}

export async function reservePaidQuota(
  env,
  nowMs = Date.now(),
  { preloadedMetrics, metricsLoaded = false, inFlightPaid = 0, isPlus = false } = {}
) {
  const enabled = await isPaidFallbackEnabled(env);
  if (!enabled) {
    return {
      allowed: false,
      reason: "paid_disabled",
      usedToday: 0,
      dailyCap: 0,
      remainingToday: 0,
      reservedInDo: false,
    };
  }

  const dailyCap = isPlus ? getPlusLimits(env).plusPaidDailyCap : getPaidDailyCap(env);
  const bucket = isPlus ? "plus" : "free";
  const isoDate = getIsoDate(nowMs);
  const stub = getPaidQuotaStub(env);

  if (stub) {
    const res = await stub.fetch("https://paid-quota.internal/reserve", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ dateKey: isoDate, bucket, cap: dailyCap }),
    });
    if (!res.ok) {
      throw new Error(`PaidQuotaCoordinator reserve HTTP ${res.status}`);
    }
    const data = await res.json();
    const usedToday = toNonNegInt(data?.used);
    if (!data?.allowed) {
      return {
        allowed: false,
        reason: "paid_daily_cap_exceeded",
        usedToday,
        dailyCap,
        remainingToday: 0,
        reservedInDo: false,
      };
    }
    return {
      allowed: true,
      reason: null,
      usedToday,
      dailyCap,
      remainingToday: Math.max(0, dailyCap - usedToday),
      reservedInDo: true,
    };
  }

  // Graceful fallback when PAID_QUOTA_DO is unbound (e.g. legacy unit tests)
  const fallback = await canUsePaidQuota(env, nowMs, {
    preloadedMetrics,
    metricsLoaded,
    inFlightPaid,
    isPlus,
  });
  return {
    ...fallback,
    reservedInDo: false,
  };
}

export async function refundPaidQuota(env, nowMs = Date.now(), { isPlus = false } = {}) {
  const stub = getPaidQuotaStub(env);
  if (!stub) return { ok: false, refunded: false };
  const isoDate = getIsoDate(nowMs);
  const bucket = isPlus ? "plus" : "free";
  try {
    const res = await stub.fetch("https://paid-quota.internal/refund", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ dateKey: isoDate, bucket }),
    });
    if (!res.ok) {
      console.warn(
        JSON.stringify({ event: "refund_paid_quota_failed", status: res.status })
      );
      return { ok: false, refunded: false };
    }
    const data = await res.json();
    return { ok: true, refunded: true, usedToday: toNonNegInt(data?.used) };
  } catch (err) {
    console.warn(
      JSON.stringify({ event: "refund_paid_quota_failed", errorName: err?.name || "Error" })
    );
    return { ok: false, refunded: false };
  }
}

export async function getDeviceQuotaStatus(env, installId, nowMs = Date.now(), { isPlus = false } = {}) {
  const { dailyLimit: freeDailyLimit } = getRateLimitConfig(env);
  const freeImageDailyLimit = getImageDailyLimit(env);
  const { plusDailyLimit, plusImageDailyLimit } = getPlusLimits(env);
  const dailyLimit = isPlus ? plusDailyLimit : freeDailyLimit;
  const imageDailyLimit = isPlus ? plusImageDailyLimit : freeImageDailyLimit;
  const { coachDailyLimit, coachWebSearchLimit } = getActivationCoachLimits(env);
  const chatWebSearchLimit = getChatWebSearchLimit(env, { isPlus });
  const safeId = sanitizeInstallId(installId);
  const dailyKey = getDeviceDailyKey(safeId, getIsoDate(nowMs));
  try {
    const dev = await readDeviceDailyState(env, dailyKey, nowMs);
    return {
      dailyLimit,
      remainingToday: Math.max(0, dailyLimit - dev.count),
      imageDailyLimit,
      imageRemainingToday: Math.max(0, imageDailyLimit - dev.imgCount),
      coachDailyLimit,
      coachRemainingToday: Math.max(0, coachDailyLimit - dev.coachUsed),
      coachWebSearchLimit,
      coachWebSearchRemainingToday: Math.max(0, coachWebSearchLimit - dev.coachWebSearchUsed),
      chatWebSearchLimit,
      chatWebSearchRemainingToday: Math.max(0, chatWebSearchLimit - dev.chatWebSearchUsed),
    };
  } catch (err) {
    console.warn(JSON.stringify({ event: "device_quota_read_failed", errorName: err?.name || "Error" }));
    return {
      dailyLimit,
      remainingToday: null,
      imageDailyLimit,
      imageRemainingToday: null,
      coachDailyLimit,
      coachRemainingToday: null,
      coachWebSearchLimit,
      coachWebSearchRemainingToday: null,
      chatWebSearchLimit,
      chatWebSearchRemainingToday: null,
    };
  }
}

export async function refundDeviceDailyQuota(
  env,
  installId,
  nowMs = Date.now(),
  {
    hasImages = false,
    isActivationCoach = false,
    isDeviceOwner = false,
    requestWebSearch = false,
    webSearchOnly = false,
  } = {}
) {
  const safeId = sanitizeInstallId(installId);
  const dailyKey = getDeviceDailyKey(safeId, getIsoDate(nowMs));
  const useCoachQuota = Boolean(isActivationCoach && !isDeviceOwner);
  try {
    await withDailyKeyLock(dailyKey, async () => {
      const dev = await readDeviceDailyState(env, dailyKey, nowMs);
      const nextCount = webSearchOnly || useCoachQuota ? dev.count : Math.max(0, dev.count - 1);
      const nextImgCount =
        webSearchOnly || useCoachQuota ? dev.imgCount : Math.max(0, dev.imgCount - (hasImages ? 1 : 0));
      const nextCoachUsed =
        webSearchOnly || !useCoachQuota ? dev.coachUsed : Math.max(0, dev.coachUsed - 1);
      const nextCoachWebSearchUsed =
        useCoachQuota && requestWebSearch
          ? Math.max(0, dev.coachWebSearchUsed - 1)
          : dev.coachWebSearchUsed;
      const nextChatWebSearchUsed =
        !useCoachQuota && requestWebSearch
          ? Math.max(0, dev.chatWebSearchUsed - 1)
          : dev.chatWebSearchUsed;
      if (
        nextCount === dev.count &&
        nextImgCount === dev.imgCount &&
        nextCoachUsed === dev.coachUsed &&
        nextCoachWebSearchUsed === dev.coachWebSearchUsed &&
        nextChatWebSearchUsed === dev.chatWebSearchUsed
      ) {
        return;
      }
      await writeDeviceDailyState(
        env,
        dailyKey,
        {
          count: nextCount,
          imgCount: nextImgCount,
          coachUsed: nextCoachUsed,
          coachWebSearchUsed: nextCoachWebSearchUsed,
          chatWebSearchUsed: nextChatWebSearchUsed,
        },
        nowMs
      );
    });
  } catch (err) {
    console.warn(JSON.stringify({ event: "refund_device_quota_failed", errorName: err?.name || "Error" }));
  }
}

export async function getRemainingToday(env, installId, nowMs = Date.now()) {
  const status = await getDeviceQuotaStatus(env, installId, nowMs);
  return status.remainingToday;
}

export async function getImageRemainingToday(env, installId, nowMs = Date.now()) {
  const status = await getDeviceQuotaStatus(env, installId, nowMs);
  return status.imageRemainingToday;
}

export async function checkAndIncrementRateLimits(
  env,
  installId,
  nowMs = Date.now(),
  clientIp = null,
  {
    hasImages = false,
    isActivationCoach = false,
    isDeviceOwner = false,
    requestWebSearch = false,
    isPlus = false,
  } = {}
) {
  const { dailyLimit: freeDailyLimit, minuteLimit, globalDailyCap } = getRateLimitConfig(env);
  const freeImageDailyLimit = getImageDailyLimit(env);
  const { plusDailyLimit, plusImageDailyLimit } = getPlusLimits(env);
  const dailyLimit = isPlus ? plusDailyLimit : freeDailyLimit;
  const imageDailyLimit = isPlus ? plusImageDailyLimit : freeImageDailyLimit;
  const { coachDailyLimit, coachWebSearchLimit } = getActivationCoachLimits(env);
  const useCoachQuota = Boolean(isActivationCoach && !isDeviceOwner);
  const safeId = sanitizeInstallId(installId);
  const safeIp = clientIp ? sanitizeInstallId(clientIp) : null;
  const isoDate = getIsoDate(nowMs);
  const minuteBucket = Math.floor(nowMs / 60_000);

  maybePruneInMemoryMaps(nowMs);

  const dailyKey = getDeviceDailyKey(safeId, isoDate);
  const metricsKey = getDailyMetricsKey(isoDate);
  const minuteKey = `rl:min:dev:${safeId}:${minuteBucket}`;
  const ipMinuteKey = safeIp ? `rl:min:ip:${safeIp}:${minuteBucket}` : null;
  const ipDailyKey = safeIp ? `rl:day:ip:${safeIp}:${isoDate}` : null;

  // Synchronous in-memory pre-check before any await to prevent TOCTOU races.
  const minuteCount = readInMemoryCounter(inMemoryMinuteCounters, minuteKey, nowMs);
  const ipMinuteCount = ipMinuteKey
    ? readInMemoryCounter(inMemoryMinuteCounters, ipMinuteKey, nowMs)
    : 0;
  const ipDailyCount = ipDailyKey
    ? readInMemoryCounter(inMemoryIpDailyCounters, ipDailyKey, nowMs)
    : 0;

  if (minuteCount >= minuteLimit || (ipMinuteKey && ipMinuteCount >= minuteLimit * 2)) {
    const quota = await getDeviceQuotaStatus(env, safeId, nowMs, { isPlus });
    return {
      allowed: false,
      reason: "minute_limit_exceeded",
      retryAfterSeconds: 60,
      remainingToday: quota.remainingToday,
      imageRemainingToday: quota.imageRemainingToday,
    };
  }

  if (ipDailyKey && ipDailyCount >= dailyLimit * 3) {
    const quota = await getDeviceQuotaStatus(env, safeId, nowMs, { isPlus });
    return {
      allowed: false,
      reason: isPlus ? "plus_fair_use_reached" : "daily_limit_exceeded",
      scope: "ip_daily",
      retryAfterSeconds: 3600,
      remainingToday: 0,
      imageRemainingToday: quota.imageRemainingToday,
    };
  }

  // Synchronously reserve in-memory minute/IP counters before awaiting KV/limiter bindings.
  incrementInMemoryCounter(inMemoryMinuteCounters, minuteKey, MINUTE_BUCKET_TTL_SECONDS, nowMs);
  if (ipMinuteKey) {
    incrementInMemoryCounter(inMemoryMinuteCounters, ipMinuteKey, MINUTE_BUCKET_TTL_SECONDS, nowMs);
  }
  if (ipDailyKey) {
    incrementInMemoryCounter(inMemoryIpDailyCounters, ipDailyKey, DEVICE_DAILY_TTL_SECONDS, nowMs);
  }

  let committed = false;
  const rollbackMemoryReservations = () => {
    decrementInMemoryCounter(inMemoryMinuteCounters, minuteKey, nowMs);
    if (ipMinuteKey) {
      decrementInMemoryCounter(inMemoryMinuteCounters, ipMinuteKey, nowMs);
    }
    if (ipDailyKey) {
      decrementInMemoryCounter(inMemoryIpDailyCounters, ipDailyKey, nowMs);
    }
  };

  try {
    // Optional native Cloudflare [[ratelimits]] binding
    if (env?.RATE_LIMITER && typeof env.RATE_LIMITER.limit === "function") {
      const limiterKey = safeIp ? `${safeId}:${safeIp}` : safeId;
      const { success } = await env.RATE_LIMITER.limit({ key: limiterKey });
      if (!success) {
        const quota = await getDeviceQuotaStatus(env, safeId, nowMs, { isPlus });
        return {
          allowed: false,
          reason: "minute_limit_exceeded",
          retryAfterSeconds: 60,
          remainingToday: quota.remainingToday,
          imageRemainingToday: quota.imageRemainingToday,
        };
      }
    }

    // Serialize same-isolate read-check-write per device daily key to eliminate TOCTOU races.
    return await withDailyKeyLock(dailyKey, async () => {
      const priorGlobalInFlight = inFlightGlobal++;
      try {
        // Read device daily JSON and daily metrics blob in parallel (0 KV reads for minute/IP buckets).
        const [dev, metricsState] = await Promise.all([
          readDeviceDailyState(env, dailyKey, nowMs),
          readDailyMetricsState(env, metricsKey, nowMs),
        ]);

        const metrics = metricsState.data;
        const globalCount = metrics ? toNonNegInt(metrics.globalUsed ?? metrics.requestsTotal) : 0;

        if (globalCount + priorGlobalInFlight >= globalDailyCap) {
          return {
            allowed: false,
            reason: "global_daily_cap_exceeded",
            retryAfterSeconds: 3600,
            remainingToday: Math.max(0, dailyLimit - dev.count),
            imageRemainingToday: Math.max(0, imageDailyLimit - dev.imgCount),
            coachDailyLimit,
            coachRemainingToday: Math.max(0, coachDailyLimit - dev.coachUsed),
            coachWebSearchLimit,
            coachWebSearchUsed: dev.coachWebSearchUsed,
            coachWebSearchAllowed: false,
            webSearchAllowed: false,
          };
        }

        if (useCoachQuota) {
          if (dev.coachUsed >= coachDailyLimit) {
            return {
              allowed: false,
              reason: "coach_daily_limit_exceeded",
              retryAfterSeconds: 3600,
              remainingToday: Math.max(0, dailyLimit - dev.count),
              imageRemainingToday: Math.max(0, imageDailyLimit - dev.imgCount),
              dailyLimit,
              imageDailyLimit,
              coachDailyLimit,
              coachRemainingToday: 0,
              coachWebSearchLimit,
              coachWebSearchUsed: dev.coachWebSearchUsed,
              coachWebSearchAllowed: false,
              webSearchAllowed: false,
            };
          }

          const webSearchAllowed = Boolean(requestWebSearch && dev.coachWebSearchUsed < coachWebSearchLimit);
          const nextCoachUsed = dev.coachUsed + 1;
          const nextCoachWebSearchUsed = dev.coachWebSearchUsed + (webSearchAllowed ? 1 : 0);
          // Single KV write: independent coach counter leaves regular chat/image counters untouched.
          await writeDeviceDailyState(
            env,
            dailyKey,
            {
              count: dev.count,
              imgCount: dev.imgCount,
              coachUsed: nextCoachUsed,
              coachWebSearchUsed: nextCoachWebSearchUsed,
              chatWebSearchUsed: dev.chatWebSearchUsed,
            },
            nowMs
          );
          committed = true;

          return {
            allowed: true,
            reason: null,
            retryAfterSeconds: 0,
            remainingToday: Math.max(0, dailyLimit - dev.count),
            imageRemainingToday: Math.max(0, imageDailyLimit - dev.imgCount),
            dailyLimit,
            imageDailyLimit,
            coachDailyLimit,
            coachRemainingToday: Math.max(0, coachDailyLimit - nextCoachUsed),
            coachWebSearchLimit,
            coachWebSearchUsed: nextCoachWebSearchUsed,
            coachWebSearchAllowed: webSearchAllowed,
            webSearchAllowed,
            metricsLoaded: true,
            metrics,
            metricsCorrupt: metricsState.corrupt,
          };
        }

        if (dev.count >= dailyLimit) {
          return {
            allowed: false,
            reason: isPlus ? "plus_fair_use_reached" : "daily_limit_exceeded",
            retryAfterSeconds: 3600,
            remainingToday: 0,
            imageRemainingToday: 0,
          };
        }

        if (hasImages && dev.imgCount >= imageDailyLimit) {
          return {
            allowed: false,
            reason: isPlus ? "plus_image_fair_use_reached" : "image_daily_limit_exceeded",
            retryAfterSeconds: 3600,
            remainingToday: Math.max(0, dailyLimit - dev.count),
            imageRemainingToday: 0,
          };
        }

        // Single KV write for device daily text + image + optional chat web-search counters.
        const chatWebSearchLimit = getChatWebSearchLimit(env, { isPlus });
        const chatWebSearchAllowed = Boolean(
          requestWebSearch && dev.chatWebSearchUsed < chatWebSearchLimit
        );
        const nextCount = dev.count + 1;
        const nextImgCount = dev.imgCount + (hasImages ? 1 : 0);
        const nextChatWebSearchUsed = dev.chatWebSearchUsed + (chatWebSearchAllowed ? 1 : 0);
        await writeDeviceDailyState(
          env,
          dailyKey,
          {
            count: nextCount,
            imgCount: nextImgCount,
            coachUsed: dev.coachUsed,
            coachWebSearchUsed: dev.coachWebSearchUsed,
            chatWebSearchUsed: nextChatWebSearchUsed,
          },
          nowMs
        );
        committed = true;

        return {
          allowed: true,
          reason: null,
          retryAfterSeconds: 0,
          remainingToday: Math.max(0, dailyLimit - nextCount),
          imageRemainingToday: Math.max(0, imageDailyLimit - nextImgCount),
          dailyLimit,
          imageDailyLimit,
          coachDailyLimit,
          coachRemainingToday: Math.max(0, coachDailyLimit - dev.coachUsed),
          coachWebSearchUsed: dev.coachWebSearchUsed,
          coachWebSearchAllowed: false,
          chatWebSearchLimit,
          chatWebSearchUsed: nextChatWebSearchUsed,
          webSearchAllowed: chatWebSearchAllowed,
          metricsLoaded: true,
          metrics,
          metricsCorrupt: metricsState.corrupt,
        };
      } finally {
        inFlightGlobal = Math.max(0, inFlightGlobal - 1);
      }
    });
  } finally {
    if (!committed) {
      rollbackMemoryReservations();
    }
  }
}

const MAX_COACH_HOTSPOTS_PER_DAY = 40;

function sanitizeCoachHotspotKey(raw) {
  if (typeof raw !== "string") return "";
  const cleaned = raw
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9_:-]/g, "_")
    .replace(/_+/g, "_")
    .slice(0, 64);
  if (!cleaned || FORBIDDEN_METRIC_KEYS.has(cleaned)) return "";
  return cleaned;
}

function emptyDailyMetrics(isoDate) {
  return {
    date: isoDate,
    requestsTotal: 0,
    requestsSucceeded: 0,
    requestsFailed: 0,
    globalUsed: 0,
    paidUsed: 0,
    plusPaidUsed: 0,
    imageRequests: 0,
    imagesTotal: 0,
    failovers: 0,
    memoryUpdatesExtracted: 0,
    memoryUpdatesInvalid: 0,
    byModel: {},
    coachHotspots: {},
  };
}

function safeMetricKey(raw) {
  return String(raw || "unknown")
    .replace(/[^a-zA-Z0-9._:/-]/g, "_")
    .slice(0, 64);
}

async function readDailyMetricsState(env, key, nowMs) {
  if (env?.RATE_LIMIT_KV && typeof env.RATE_LIMIT_KV.get === "function") {
    const raw = await env.RATE_LIMIT_KV.get(key);
    if (!raw) return { data: null, corrupt: false };
    try {
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        return { data: parsed, corrupt: false };
      }
      console.warn(JSON.stringify({ event: "parse_daily_metrics_failed", errorName: "InvalidShape" }));
      return { data: null, corrupt: true };
    } catch (err) {
      console.warn(
        JSON.stringify({ event: "parse_daily_metrics_failed", errorName: err?.name || "Error" })
      );
      return { data: null, corrupt: true };
    }
  }
  const entry = inMemoryMetrics.get(key);
  if (!entry) return { data: null, corrupt: false };
  if (entry.expiresAt <= nowMs) {
    inMemoryMetrics.delete(key);
    return { data: null, corrupt: false };
  }
  return { data: structuredClone(entry.data), corrupt: false };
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
 * Records a single zero-log aggregate daily metrics object per UTC date (1 KV write).
 * Consolidates globalUsed, paidUsed, imageRequests, imagesTotal, and per-model token/cost stats.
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
    usedPaid = false,
    hasImages = false,
    imageCount = 0,
    coachHotspot = null,
    preloadedMetrics = undefined,
    metricsLoaded = false,
    metricsCorrupt = false,
    isPlus = false,
  } = {},
  nowMs = Date.now()
) {
  const isoDate = getIsoDate(nowMs);
  const key = getDailyMetricsKey(isoDate);
  try {
    if (metricsCorrupt) {
      console.warn(JSON.stringify({ event: "skip_corrupt_daily_metrics_write" }));
      return;
    }
    await withDailyKeyLock(key, async () => {
    let existing = null;
    const safeHotspot = sanitizeCoachHotspotKey(coachHotspot);
    if (metricsLoaded && !safeHotspot) {
      existing = preloadedMetrics ?? null;
    } else {
      const metricsState = await readDailyMetricsState(env, key, nowMs);
      if (metricsState.corrupt) {
        console.warn(JSON.stringify({ event: "skip_corrupt_daily_metrics_write" }));
        return;
      }
      existing = metricsState.data;
    }

    const blob = existing ? { ...emptyDailyMetrics(isoDate), ...existing } : emptyDailyMetrics(isoDate);
    if (hasFiniteNonNegNumber(existing?.globalUsed)) {
      blob.globalUsed = Math.trunc(existing.globalUsed);
    } else {
      const legacyGlobal = await readLegacyCounter(env, `rl:global:${isoDate}`, nowMs);
      blob.globalUsed = Math.max(toNonNegInt(existing?.requestsTotal), legacyGlobal);
    }
    if (hasFiniteNonNegNumber(existing?.paidUsed)) {
      blob.paidUsed = Math.trunc(existing.paidUsed);
    } else {
      blob.paidUsed = await readLegacyCounter(env, `rl:paid:${isoDate}`, nowMs);
    }
    blob.imageRequests = toNonNegInt(blob.imageRequests);
    blob.imagesTotal = toNonNegInt(blob.imagesTotal);
    if (!blob.byModel || typeof blob.byModel !== "object" || Array.isArray(blob.byModel)) {
      blob.byModel = {};
    }
    if (!blob.coachHotspots || typeof blob.coachHotspots !== "object" || Array.isArray(blob.coachHotspots)) {
      blob.coachHotspots = {};
    }

    if (safeHotspot) {
      if (
        Object.hasOwn(blob.coachHotspots, safeHotspot) ||
        Object.keys(blob.coachHotspots).length < MAX_COACH_HOTSPOTS_PER_DAY
      ) {
        blob.coachHotspots[safeHotspot] = toNonNegInt(blob.coachHotspots[safeHotspot]) + 1;
      }
    }

    blob.requestsTotal += 1;
    blob.plusPaidUsed = toNonNegInt(blob.plusPaidUsed);
    if (usedPaid) {
      if (isPlus) {
        blob.plusPaidUsed += 1;
      } else {
        blob.paidUsed += 1;
      }
    }
    // Avoid clobbering paidUsed / plusPaidUsed downwards when PaidQuotaCoordinator DO is authoritative.
    if (getPaidQuotaStub(env)) {
      try {
        const [doUsed, doPlusUsed] = await Promise.all([
          readPaidUsedFromDo(env, isoDate, "free"),
          readPaidUsedFromDo(env, isoDate, "plus"),
        ]);
        if (doUsed !== null) {
          blob.paidUsed = Math.max(blob.paidUsed, doUsed);
        }
        if (doPlusUsed !== null) {
          blob.plusPaidUsed = Math.max(blob.plusPaidUsed, doPlusUsed);
        }
      } catch (err) {
        console.warn(
          JSON.stringify({ event: "paid_quota_do_status_failed", errorName: err?.name || "Error" })
        );
      }
    }
    if (hasImages) {
      blob.imageRequests += 1;
    }
    const safeImageCount = toNonNegInt(imageCount);
    if (safeImageCount > 0) {
      blob.imagesTotal += safeImageCount;
    }
    if (ok) {
      blob.requestsSucceeded += 1;
      blob.globalUsed += 1;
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
        if (FORBIDDEN_METRIC_KEYS.has(modelKey)) continue;
        if (!Object.hasOwn(blob.byModel, modelKey)) {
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
    });
  } catch (err) {
    console.warn(
      JSON.stringify({ event: "record_daily_metrics_failed", errorName: err?.name || "Error" })
    );
  }
}

export async function getMetricsSummary(env, days = 7, nowMs = Date.now()) {
  const safeDays = Math.min(14, Math.max(1, parsePositiveInt(days, 7)));
  const daily = [];
  for (let i = 0; i < safeDays; i++) {
    const dayMs = nowMs - i * 86_400_000;
    const isoDate = getIsoDate(dayMs);
    const key = getDailyMetricsKey(isoDate);
    const { data } = await readDailyMetricsState(env, key, nowMs);
    if (data) {
      const safeHotspots =
        data.coachHotspots && typeof data.coachHotspots === "object" && !Array.isArray(data.coachHotspots)
          ? data.coachHotspots
          : {};
      daily.push({ ...data, coachHotspots: safeHotspots });
    }
  }
  return {
    daysRequested: safeDays,
    retentionDays: 14,
    daily,
  };
}
