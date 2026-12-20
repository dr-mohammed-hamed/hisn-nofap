// Cloudflare Workers Free-Plan SQLite Durable Object for atomic daily paid quota enforcement.
// Uses plain class + fetch(request) without importing "cloudflare:workers" so Node.js unit tests
// can import src/index.js directly without runtime shims.

const RETENTION_DAYS = 14;

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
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

function normalizeDateKey(raw) {
  if (typeof raw !== "string") return "";
  const trimmed = raw.trim();
  return /^\d{4}-\d{2}-\d{2}$/.test(trimmed) ? trimmed : "";
}

function computeCutoffDateKey(isoDate) {
  const parsed = Date.parse(`${isoDate}T00:00:00.000Z`);
  if (!Number.isFinite(parsed)) return "";
  return new Date(parsed - RETENTION_DAYS * 86_400_000).toISOString().slice(0, 10);
}

export class PaidQuotaCoordinator {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.sql = ctx?.storage?.sql;
    this.initialized = false;
    this.lastPrunedDateKey = "";
  }

  ensureTable() {
    if (this.initialized) return;
    if (!this.sql || typeof this.sql.exec !== "function") {
      throw new Error("SQLite storage is not available on PaidQuotaCoordinator");
    }
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS daily_paid_quota (
        date_key TEXT PRIMARY KEY,
        used INTEGER NOT NULL
      )
    `);
    this.initialized = true;
  }

  readUsed(dateKey) {
    const rows = this.sql
      .exec("SELECT used FROM daily_paid_quota WHERE date_key = ?", dateKey)
      .toArray();
    return rows.length > 0 ? toNonNegInt(rows[0]?.used) : 0;
  }

  pruneOldDates(dateKey) {
    if (dateKey === this.lastPrunedDateKey) return;
    const cutoff = computeCutoffDateKey(dateKey);
    if (!cutoff) return;
    this.lastPrunedDateKey = dateKey;
    this.sql.exec("DELETE FROM daily_paid_quota WHERE date_key < ?", cutoff);
  }

  async fetch(request) {
    try {
      const url = new URL(request.url);
      this.ensureTable();

      if (request.method === "POST" && url.pathname === "/reserve") {
        let body;
        try {
          body = await request.json();
        } catch {
          return jsonResponse({ ok: false, error: "invalid_json" }, 400);
        }
        const dateKey = normalizeDateKey(body?.dateKey);
        const cap = toNonNegInt(body?.cap);
        if (!dateKey) {
          return jsonResponse({ ok: false, error: "invalid_date_key" }, 400);
        }

        const current = this.readUsed(dateKey);
        if (cap <= 0 || current >= cap) {
          return jsonResponse({
            ok: true,
            allowed: false,
            dateKey,
            used: current,
            cap,
            remaining: 0,
          });
        }

        const next = current + 1;
        this.sql.exec(
          "INSERT INTO daily_paid_quota (date_key, used) VALUES (?, ?) ON CONFLICT(date_key) DO UPDATE SET used = ?",
          dateKey,
          next,
          next
        );
        this.pruneOldDates(dateKey);

        return jsonResponse({
          ok: true,
          allowed: true,
          dateKey,
          used: next,
          cap,
          remaining: Math.max(0, cap - next),
        });
      }

      if (request.method === "POST" && url.pathname === "/refund") {
        let body;
        try {
          body = await request.json();
        } catch {
          return jsonResponse({ ok: false, error: "invalid_json" }, 400);
        }
        const dateKey = normalizeDateKey(body?.dateKey);
        if (!dateKey) {
          return jsonResponse({ ok: false, error: "invalid_date_key" }, 400);
        }

        this.sql.exec(
          "UPDATE daily_paid_quota SET used = MAX(0, used - 1) WHERE date_key = ?",
          dateKey
        );
        const used = this.readUsed(dateKey);
        return jsonResponse({ ok: true, dateKey, used });
      }

      if ((request.method === "GET" || request.method === "POST") && url.pathname === "/status") {
        let dateKey = normalizeDateKey(url.searchParams.get("dateKey"));
        if (!dateKey && request.method === "POST") {
          try {
            const body = await request.json();
            dateKey = normalizeDateKey(body?.dateKey);
          } catch {
            return jsonResponse({ ok: false, error: "invalid_json" }, 400);
          }
        }
        if (!dateKey) {
          return jsonResponse({ ok: false, error: "invalid_date_key" }, 400);
        }
        const used = this.readUsed(dateKey);
        return jsonResponse({ ok: true, dateKey, used });
      }

      return jsonResponse({ ok: false, error: "not_found" }, 404);
    } catch (err) {
      console.error(
        JSON.stringify({
          event: "paid_quota_do_error",
          errorName: err?.name || "Error",
        })
      );
      return jsonResponse({ ok: false, error: "internal_error" }, 500);
    }
  }
}
