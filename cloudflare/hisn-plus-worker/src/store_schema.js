// SQLite schema initialization and row-mapping helpers for HisnPlusStoreDO.

export const DAY_MS = 86_400_000;
export const HOUR_MS = 3_600_000;
export const TRIAL_DURATION_MS = 48 * HOUR_MS;
export const TRIAL_PLAN_ID = "trial_48h";
export const INSTANT_ACTIVATION_DURATION_MS = 12 * HOUR_MS;
export const INSTANT_ACTIVATION_COOLDOWN_MS = 7 * DAY_MS;
export const PENDING_INSTANT_PLAN_ID = "pending_12h";
export const CONFIG_KEY = "plus_config_v1";
export const VALID_GIFT_MODES = new Set(["SELF", "DIRECT_CODE", "VAULT"]);
const GIFT_CHARSET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

export function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
}

export function parsePositiveInt(val, fallback) {
  const n = Number(val);
  return Number.isSafeInteger(n) && n > 0 ? n : fallback;
}

export function generateId(prefix) {
  const rand = crypto.randomUUID().replace(/-/g, "").slice(0, 12);
  return `${prefix}_${rand}`;
}

export function generateGiftCode() {
  const bytes = new Uint8Array(8);
  crypto.getRandomValues(bytes);
  let raw = "";
  for (let i = 0; i < 8; i++) {
    raw += GIFT_CHARSET[bytes[i] % GIFT_CHARSET.length];
  }
  return `GIFT-${raw.slice(0, 4)}-${raw.slice(4, 8)}`;
}

export function mapRequestRow(row) {
  if (!row) return null;
  return {
    requestId: row.request_id,
    installId: row.install_id,
    planId: row.plan_id,
    channelId: row.channel_id,
    amountEgp: Number(row.amount_egp),
    senderRef: row.sender_ref,
    note: row.note || null,
    giftMode: row.gift_mode,
    status: row.status,
    createdAtMs: Number(row.created_at_ms),
    decidedAtMs: row.decided_at_ms != null ? Number(row.decided_at_ms) : null,
    rejectionReason: row.rejection_reason || null,
    giftCode: row.gift_code || null,
    licenseId: row.license_id || null,
  };
}

export function mapLicenseRow(row) {
  if (!row) return null;
  return {
    licenseId: row.license_id,
    installId: row.install_id,
    planId: row.plan_id,
    tier: row.tier,
    issuedAtMs: Number(row.issued_at_ms),
    expiresAtMs: Number(row.expires_at_ms),
    epoch: Number(row.epoch),
    status: row.status,
  };
}

export function ensureStoreTables(sql) {
  sql.exec(`
    CREATE TABLE IF NOT EXISTS config_state (
      key TEXT PRIMARY KEY,
      value_json TEXT NOT NULL,
      updated_at_ms INTEGER NOT NULL
    )
  `);
  sql.exec(`
    CREATE TABLE IF NOT EXISTS payment_requests (
      request_id TEXT PRIMARY KEY,
      install_id TEXT NOT NULL,
      plan_id TEXT NOT NULL,
      channel_id TEXT NOT NULL,
      amount_egp INTEGER NOT NULL,
      sender_ref TEXT NOT NULL,
      note TEXT,
      gift_mode TEXT NOT NULL,
      status TEXT NOT NULL,
      created_at_ms INTEGER NOT NULL,
      decided_at_ms INTEGER,
      rejection_reason TEXT,
      gift_code TEXT,
      license_id TEXT
    )
  `);
  sql.exec(`
    CREATE TABLE IF NOT EXISTS licenses (
      license_id TEXT PRIMARY KEY,
      install_id TEXT NOT NULL,
      plan_id TEXT NOT NULL,
      tier TEXT NOT NULL,
      issued_at_ms INTEGER NOT NULL,
      expires_at_ms INTEGER NOT NULL,
      epoch INTEGER NOT NULL DEFAULT 1,
      status TEXT NOT NULL
    )
  `);
  sql.exec(`
    CREATE TABLE IF NOT EXISTS gift_codes (
      code TEXT PRIMARY KEY,
      plan_id TEXT NOT NULL,
      duration_days INTEGER NOT NULL,
      created_by_request_id TEXT,
      created_at_ms INTEGER NOT NULL,
      redeemed_by_install_id TEXT,
      redeemed_at_ms INTEGER,
      status TEXT NOT NULL DEFAULT 'ACTIVE'
    )
  `);
  const giftCols = sql.exec("PRAGMA table_info(gift_codes)").toArray();
  if (Array.isArray(giftCols) && giftCols.length > 0 && !giftCols.some((c) => c?.name === "status")) {
    sql.exec("ALTER TABLE gift_codes ADD COLUMN status TEXT NOT NULL DEFAULT 'ACTIVE'");
  }
  sql.exec(`
    CREATE TABLE IF NOT EXISTS gift_vault (
      vault_id TEXT PRIMARY KEY,
      plan_id TEXT NOT NULL,
      duration_days INTEGER NOT NULL,
      source_request_id TEXT,
      created_at_ms INTEGER NOT NULL,
      claimed_by_install_id TEXT,
      claimed_at_ms INTEGER
    )
  `);
  sql.exec(`
    CREATE TABLE IF NOT EXISTS device_first_seen (
      install_id TEXT PRIMARY KEY,
      first_seen_at_ms INTEGER NOT NULL
    )
  `);
  sql.exec(`
    CREATE TABLE IF NOT EXISTS vault_claim_rate (
      ip_hash TEXT NOT NULL,
      claimed_at_ms INTEGER NOT NULL
    )
  `);
  sql.exec(`
    CREATE TABLE IF NOT EXISTS trial_claims (
      install_id TEXT PRIMARY KEY,
      claimed_at_ms INTEGER NOT NULL,
      license_id TEXT NOT NULL
    )
  `);
  sql.exec(`
    CREATE TABLE IF NOT EXISTS instant_activation_grants (
      install_id TEXT NOT NULL,
      request_id TEXT NOT NULL,
      license_id TEXT NOT NULL,
      granted_at_ms INTEGER NOT NULL,
      PRIMARY KEY (install_id, request_id)
    )
  `);
  sql.exec(`
    CREATE INDEX IF NOT EXISTS idx_instant_grants_req
    ON instant_activation_grants(request_id)
  `);
}
