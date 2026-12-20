// Cloudflare Workers Free-Plan SQLite Durable Object for telemetry upload rate limiting.
// Enforces per-IP (minute + daily) and per-installId (daily) caps with automatic bucket pruning.
// Plain class + fetch(request) without "cloudflare:workers" import so Node.js tests work cleanly.

const DEFAULT_IP_MINUTE_LIMIT = 10;
const DEFAULT_IP_DAILY_LIMIT = 60;
const DEFAULT_INSTALL_DAILY_LIMIT = 20;
const MINUTE_TTL_MS = 120_000;
const DAILY_TTL_MS = 172_800_000; // 48 hours
const PRUNE_INTERVAL_MS = 60_000;

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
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

function sanitizeKeySegment(raw) {
  if (typeof raw !== "string") return "";
  return raw
    .trim()
    .replace(/[^a-zA-Z0-9._:-]/g, "_")
    .slice(0, 64);
}

export class TelemetryRateLimiter {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.sql = ctx?.storage?.sql;
    this.initialized = false;
    this.lastPruneMs = 0;
  }

  ensureTable() {
    if (this.initialized) return;
    if (!this.sql || typeof this.sql.exec !== "function") {
      throw new Error("SQLite storage is not available on TelemetryRateLimiter");
    }
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS rate_limits (
        bucket_key TEXT PRIMARY KEY,
        count INTEGER NOT NULL,
        expires_at INTEGER NOT NULL
      )
    `);
    this.initialized = true;
  }

  maybePrune(nowMs) {
    if (nowMs - this.lastPruneMs < PRUNE_INTERVAL_MS) return;
    this.lastPruneMs = nowMs;
    this.sql.exec("DELETE FROM rate_limits WHERE expires_at <= ?", nowMs);
  }

  readActiveCount(bucketKey, nowMs) {
    const rows = this.sql
      .exec("SELECT count, expires_at FROM rate_limits WHERE bucket_key = ?", bucketKey)
      .toArray();
    if (rows.length === 0) return 0;
    const row = rows[0];
    if (Number(row.expires_at) <= nowMs) return 0;
    return Number(row.count) || 0;
  }

  writeCount(bucketKey, count, expiresAt) {
    this.sql.exec(
      "INSERT INTO rate_limits (bucket_key, count, expires_at) VALUES (?, ?, ?) ON CONFLICT(bucket_key) DO UPDATE SET count = ?, expires_at = ?",
      bucketKey,
      count,
      expiresAt,
      count,
      expiresAt
    );
  }

  async fetch(request) {
    try {
      const url = new URL(request.url);
      this.ensureTable();

      if (request.method === "POST" && url.pathname === "/check") {
        let body;
        try {
          body = await request.json();
        } catch {
          return jsonResponse({ ok: false, error: "invalid_json" }, 400);
        }

        const nowMs =
          typeof body?.nowMs === "number" && Number.isFinite(body.nowMs) && body.nowMs > 0
            ? Math.trunc(body.nowMs)
            : Date.now();
        const ip = sanitizeKeySegment(body?.ip || "");
        const installId = sanitizeKeySegment(body?.installId || "");

        const ipMinuteLimit = parsePositiveInt(this.env?.IP_MINUTE_LIMIT, DEFAULT_IP_MINUTE_LIMIT);
        const ipDailyLimit = parsePositiveInt(this.env?.IP_DAILY_LIMIT, DEFAULT_IP_DAILY_LIMIT);
        const installDailyLimit = parsePositiveInt(
          this.env?.INSTALL_DAILY_LIMIT,
          DEFAULT_INSTALL_DAILY_LIMIT
        );

        this.maybePrune(nowMs);

        const minuteBucket = Math.floor(nowMs / 60_000);
        const isoDate = new Date(nowMs).toISOString().slice(0, 10);

        const ipMinKey = ip ? `ip:min:${ip}:${minuteBucket}` : null;
        const ipDayKey = ip ? `ip:day:${ip}:${isoDate}` : null;
        const installDayKey = installId ? `inst:day:${installId}:${isoDate}` : null;

        const ipMinCount = ipMinKey ? this.readActiveCount(ipMinKey, nowMs) : 0;
        if (ipMinKey && ipMinCount >= ipMinuteLimit) {
          return jsonResponse({
            ok: true,
            allowed: false,
            reason: "ip_minute_limit_exceeded",
            retryAfterSeconds: 60,
          });
        }

        const ipDayCount = ipDayKey ? this.readActiveCount(ipDayKey, nowMs) : 0;
        if (ipDayKey && ipDayCount >= ipDailyLimit) {
          return jsonResponse({
            ok: true,
            allowed: false,
            reason: "ip_daily_limit_exceeded",
            retryAfterSeconds: 3600,
          });
        }

        const installDayCount = installDayKey ? this.readActiveCount(installDayKey, nowMs) : 0;
        if (installDayKey && installDayCount >= installDailyLimit) {
          return jsonResponse({
            ok: true,
            allowed: false,
            reason: "install_daily_limit_exceeded",
            retryAfterSeconds: 3600,
          });
        }

        if (ipMinKey) {
          this.writeCount(ipMinKey, ipMinCount + 1, nowMs + MINUTE_TTL_MS);
        }
        if (ipDayKey) {
          this.writeCount(ipDayKey, ipDayCount + 1, nowMs + DAILY_TTL_MS);
        }
        if (installDayKey) {
          this.writeCount(installDayKey, installDayCount + 1, nowMs + DAILY_TTL_MS);
        }

        return jsonResponse({
          ok: true,
          allowed: true,
          reason: null,
          retryAfterSeconds: 0,
        });
      }

      return jsonResponse({ ok: false, error: "not_found" }, 404);
    } catch (err) {
      console.error(
        JSON.stringify({
          event: "telemetry_rate_limiter_error",
          errorName: err?.name || "Error",
        })
      );
      return jsonResponse({ ok: false, error: "internal_error" }, 500);
    }
  }
}
