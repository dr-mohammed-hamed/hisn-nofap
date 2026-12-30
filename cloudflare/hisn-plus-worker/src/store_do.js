// Cloudflare Workers Free-Plan SQLite Durable Object for Hisn Plus state.
// Plain class + fetch(request) without importing "cloudflare:workers" so Node.js unit tests
// can import src/index.js directly without runtime shims.

import {
  WALLET_ENABLED_INSTRUCTIONS_AR,
  WALLET_ENABLED_INSTRUCTIONS_EN,
  mergeConfigWithDefaults,
  migrateConfigToV4,
  normalizeSupportTelegramUrl,
} from "./defaults.js";
import {
  CONFIG_KEY,
  DAY_MS,
  HOUR_MS,
  INSTANT_ACTIVATION_COOLDOWN_MS,
  INSTANT_ACTIVATION_DURATION_MS,
  PENDING_INSTANT_PLAN_ID,
  TRIAL_DURATION_MS,
  TRIAL_PLAN_ID,
  VALID_GIFT_MODES,
  ensureStoreTables,
  generateGiftCode,
  generateId,
  jsonResponse,
  mapLicenseRow,
  mapRequestRow,
  parsePositiveInt,
} from "./store_schema.js";

const MAX_DURATION_DAYS = 3660;
const ADMIN_PROMPT_KEY = "admin_prompt_v1";
const ADMIN_PROMPT_TTL_MS = 10 * 60 * 1000;
const INSTALL_ID_RE = /^[A-Za-z0-9_-]{16,64}$/;
const USSD_ACTION_RE = /^\*[0-9*#]+#$/;

function isValidInstallId(id) {
  return typeof id === "string" && id !== "anon" && INSTALL_ID_RE.test(id);
}

function isValidActionUrl(url) {
  if (!url) return true;
  if (USSD_ACTION_RE.test(url)) return true;
  if (typeof url !== "string" || url.includes("\\")) return false;
  try {
    const parsed = new URL(url);
    if (parsed.username || parsed.password) return false;
    return parsed.protocol === "https:";
  } catch {
    return false;
  }
}

function didWriteOneRow(cursor) {
  return typeof cursor?.rowsWritten === "number" && cursor.rowsWritten > 0;
}

export class HisnPlusStoreDO {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env || {};
    this.sql = ctx?.storage?.sql;
    this.initialized = false;
  }

  ensureTables() {
    if (this.initialized) return;
    if (!this.sql || typeof this.sql.exec !== "function") {
      throw new Error("SQLite storage unavailable on HisnPlusStoreDO");
    }
    ensureStoreTables(this.sql);
    this.initialized = true;
  }

  runInTransaction(fn) {
    if (typeof this.ctx?.storage?.transactionSync !== "function") {
      throw new Error("Durable Object SQLite transactionSync unavailable");
    }
    return this.ctx.storage.transactionSync(fn);
  }

  readConfig() {
    const rows = this.sql
      .exec("SELECT value_json FROM config_state WHERE key = ?", CONFIG_KEY)
      .toArray();
    if (rows.length === 0) return mergeConfigWithDefaults(null, this.env);
    let parsed;
    try {
      parsed = JSON.parse(rows[0].value_json);
    } catch (err) {
      console.error(JSON.stringify({ event: "config_json_parse_failed", errorName: err?.name || "Error" }));
      return mergeConfigWithDefaults(null, this.env);
    }
    const merged = mergeConfigWithDefaults(parsed, this.env);
    const { config, migrated } = migrateConfigToV4(merged, this.env);
    if (migrated) {
      try {
        return this.writeConfig(config, Date.now());
      } catch (err) {
        console.error(JSON.stringify({ event: "config_v4_migration_write_failed", errorName: err?.name || "Error" }));
        return config;
      }
    }
    return config;
  }

  writeConfig(config, nowMs = Date.now()) {
    const next = { ...config, schemaVersion: Math.max(4, Number(config?.schemaVersion) || 4), updatedAtMs: nowMs };
    const serialized = JSON.stringify(next);
    this.sql.exec(
      "INSERT INTO config_state (key, value_json, updated_at_ms) VALUES (?, ?, ?) ON CONFLICT(key) DO UPDATE SET value_json = ?, updated_at_ms = ?",
      CONFIG_KEY,
      serialized,
      nowMs,
      serialized,
      nowMs
    );
    return next;
  }

  recordAndGetServerAgeDays(installId, nowMs) {
    if (!installId) return 0;
    this.sql.exec(
      "INSERT OR IGNORE INTO device_first_seen (install_id, first_seen_at_ms) VALUES (?, ?)",
      installId,
      nowMs
    );
    const rows = this.sql
      .exec("SELECT first_seen_at_ms FROM device_first_seen WHERE install_id = ?", installId)
      .toArray();
    if (rows.length === 0) return 0;
    const firstSeenAtMs = Number(rows[0].first_seen_at_ms);
    if (!Number.isFinite(firstSeenAtMs) || firstSeenAtMs > nowMs) return 0;
    return Math.floor((nowMs - firstSeenAtMs) / DAY_MS);
  }

  getActiveLicense(installId, nowMs) {
    const rows = this.sql
      .exec(
        "SELECT * FROM licenses WHERE install_id = ? AND status = 'ACTIVE' AND expires_at_ms > ? ORDER BY expires_at_ms DESC LIMIT 1",
        installId,
        nowMs
      )
      .toArray();
    return rows.length > 0 ? mapLicenseRow(rows[0]) : null;
  }

  isTrialEligible(installId, nowMs) {
    if (!isValidInstallId(installId)) return false;
    if (this.getActiveLicense(installId, nowMs)) return false;
    const priorTrial = this.sql
      .exec("SELECT install_id FROM trial_claims WHERE install_id = ? LIMIT 1", installId)
      .toArray();
    if (priorTrial.length > 0) return false;
    const priorAnyLicense = this.sql
      .exec("SELECT license_id FROM licenses WHERE install_id = ? LIMIT 1", installId)
      .toArray();
    return priorAnyLicense.length === 0;
  }

  createOrExtendLicense(installId, planId, durationDays, nowMs) {
    const existing = this.getActiveLicense(installId, nowMs);
    const isReplacingProvisional =
      existing && (existing.planId === TRIAL_PLAN_ID || existing.planId === PENDING_INSTANT_PLAN_ID);
    const baseMs = existing && !isReplacingProvisional ? Math.max(existing.expiresAtMs, nowMs) : nowMs;
    const expiresAtMs = baseMs + durationDays * DAY_MS;

    if (existing && !isReplacingProvisional) {
      this.sql.exec(
        "UPDATE licenses SET plan_id = ?, expires_at_ms = ?, issued_at_ms = ?, epoch = epoch + 1 WHERE license_id = ?",
        planId,
        expiresAtMs,
        nowMs,
        existing.licenseId
      );
      return { ...existing, planId, issuedAtMs: nowMs, expiresAtMs, epoch: existing.epoch + 1 };
    }

    const nextEpoch = existing ? existing.epoch + 1 : 1;
    if (existing && isReplacingProvisional) {
      this.sql.exec(
        "UPDATE licenses SET status = 'REPLACED' WHERE install_id = ? AND status = 'ACTIVE' AND plan_id IN (?, ?)",
        installId,
        TRIAL_PLAN_ID,
        PENDING_INSTANT_PLAN_ID
      );
    }

    const licenseId = generateId("lic");
    this.sql.exec(
      "INSERT INTO licenses (license_id, install_id, plan_id, tier, issued_at_ms, expires_at_ms, epoch, status) VALUES (?, ?, ?, 'plus', ?, ?, ?, 'ACTIVE')",
      licenseId, installId, planId, nowMs, expiresAtMs, nextEpoch
    );
    return {
      licenseId, installId, planId, tier: "plus",
      issuedAtMs: nowMs, expiresAtMs, epoch: nextEpoch, status: "ACTIVE",
    };
  }

  insertUniqueGiftCode(planId, durationDays, sourceReqId, nowMs) {
    for (let attempt = 0; attempt < 5; attempt++) {
      const code = generateGiftCode();
      const exists = this.sql.exec("SELECT code FROM gift_codes WHERE code = ?", code).toArray();
      if (exists.length === 0) {
        this.sql.exec(
          "INSERT INTO gift_codes (code, plan_id, duration_days, created_by_request_id, created_at_ms) VALUES (?, ?, ?, ?, ?)",
          code, planId, durationDays, sourceReqId || null, nowMs
        );
        return code;
      }
    }
    throw new Error("Failed to generate unique gift code");
  }

  async fetch(request) {
    try {
      this.ensureTables();
      const url = new URL(request.url);
      const path = url.pathname;
      const nowMs = Date.now();

      if (request.method === "GET" && path === "/config") {
        return jsonResponse(this.readConfig());
      }

      if (request.method === "POST" && path === "/config/meter") {
        const body = await request.json();
        const rawPct = body?.coveragePercent;
        if (rawPct === null || rawPct === undefined || rawPct === "" || !Number.isFinite(Number(rawPct))) {
          return jsonResponse({ ok: false, error: "invalid_percent" }, 400);
        }
        const percent = Math.max(0, Math.min(100, Math.round(Number(rawPct))));
        const cfg = this.readConfig();
        cfg.transparencyMeter.coveragePercent = percent;
        if (body?.activeSupportersCount != null && Number.isFinite(Number(body.activeSupportersCount))) {
          cfg.transparencyMeter.activeSupportersCount = Math.max(0, Math.round(Number(body.activeSupportersCount)));
        }
        if (typeof body?.monthLabelAr === "string" && body.monthLabelAr.trim()) {
          cfg.transparencyMeter.monthLabelAr = body.monthLabelAr.trim().slice(0, 40);
        }
        return jsonResponse({ ok: true, config: this.writeConfig(cfg, nowMs) });
      }

      if (request.method === "POST" && path === "/config/channel") {
        const body = await request.json();
        const id = String(body?.id || "").trim();
        if (!id) return jsonResponse({ ok: false, error: "missing_channel_id" }, 400);
        const cfg = this.readConfig();
        const idx = cfg.channels.findIndex((c) => c.id === id);
        const updated = { ...(idx >= 0 ? cfg.channels[idx] : { id, type: "CUSTOM", enabled: true }) };
        if (typeof body.displayValue === "string") updated.displayValue = body.displayValue.trim().slice(0, 120);
        if (body.actionUrl !== undefined) {
          const nextUrl = body.actionUrl ? String(body.actionUrl).trim().slice(0, 300) : null;
          if (!isValidActionUrl(nextUrl)) {
            return jsonResponse({ ok: false, error: "invalid_action_url" }, 400);
          }
          updated.actionUrl = nextUrl;
        }
        if (typeof body.enabled === "boolean") updated.enabled = body.enabled;
        if (typeof body.titleAr === "string" && body.titleAr.trim()) updated.titleAr = body.titleAr.trim().slice(0, 80);
        if (typeof body.instructionsAr === "string") updated.instructionsAr = body.instructionsAr.trim().slice(0, 240);
        if (typeof body.instructionsEn === "string") updated.instructionsEn = body.instructionsEn.trim().slice(0, 240);
        if (
          id === "wallet_eg" &&
          updated.enabled === true &&
          String(updated.displayValue || "").trim().length > 0 &&
          body.instructionsAr === undefined &&
          (!updated.instructionsAr || updated.instructionsAr.includes("قريباً"))
        ) {
          updated.instructionsAr = WALLET_ENABLED_INSTRUCTIONS_AR;
        }
        if (
          id === "wallet_eg" &&
          updated.enabled === true &&
          String(updated.displayValue || "").trim().length > 0 &&
          body.instructionsEn === undefined &&
          (!updated.instructionsEn || updated.instructionsEn.includes("Coming soon"))
        ) {
          updated.instructionsEn = WALLET_ENABLED_INSTRUCTIONS_EN;
        }
        if (idx >= 0) cfg.channels[idx] = updated;
        else cfg.channels.push(updated);
        return jsonResponse({ ok: true, channel: updated, config: this.writeConfig(cfg, nowMs) });
      }

      if (request.method === "POST" && path === "/config/plan") {
        const body = await request.json();
        const id = String(body?.id || "").trim();
        if (!id) return jsonResponse({ ok: false, error: "missing_plan_id" }, 400);
        const cfg = this.readConfig();
        const plan = cfg.plans.find((p) => p.id === id);
        if (!plan) return jsonResponse({ ok: false, error: "plan_not_found" }, 404);
        if (body.priceEgp != null && Number.isFinite(Number(body.priceEgp)) && Number(body.priceEgp) > 0) {
          plan.priceEgp = Math.round(Number(body.priceEgp));
        }
        if (typeof body.enabled === "boolean") plan.enabled = body.enabled;
        return jsonResponse({ ok: true, plan, config: this.writeConfig(cfg, nowMs) });
      }

      if (request.method === "POST" && path === "/config/support") {
        const body = await request.json();
        const rawUrl = body?.supportTelegramUrl;
        let nextUrl = null;
        if (rawUrl !== null && rawUrl !== undefined && String(rawUrl).trim() !== "") {
          nextUrl = normalizeSupportTelegramUrl(String(rawUrl));
          if (!nextUrl) {
            return jsonResponse({ ok: false, error: "invalid_support_url" }, 400);
          }
        }
        const cfg = this.readConfig();
        cfg.supportTelegramUrl =
          nextUrl ?? (normalizeSupportTelegramUrl(this.env?.DEFAULT_SUPPORT_TELEGRAM_URL) || "https://t.me/hisn_org");
        const saved = this.writeConfig(cfg, nowMs);
        return jsonResponse({ ok: true, supportTelegramUrl: saved.supportTelegramUrl, config: saved });
      }

      if (request.method === "POST" && path === "/requests/create") {
        const body = await request.json();
        const installId = String(body?.installId || "").trim();
        const rawPlanId = String(body?.planId || "").trim();
        const channelId = String(body?.channelId || "").trim();
        const senderRef = String(body?.senderRef || "").trim().slice(0, 120);
        const note = body?.note ? String(body.note).trim().slice(0, 240) : null;
        const rawGiftMode =
          body?.giftMode == null || body.giftMode === "" ? "SELF" : String(body.giftMode).trim();
        if (!VALID_GIFT_MODES.has(rawGiftMode)) {
          return jsonResponse({ ok: false, error: "invalid_gift_mode" }, 400);
        }
        const giftMode = rawGiftMode;
        if (!installId || !rawPlanId || !channelId || !senderRef) {
          return jsonResponse({ ok: false, error: "missing_fields" }, 400);
        }
        if (!isValidInstallId(installId)) {
          return jsonResponse({ ok: false, error: "invalid_install_id" }, 400);
        }
        this.recordAndGetServerAgeDays(installId, nowMs);
        const cfg = this.readConfig();
        let plan = cfg.plans.find((p) => p.id === rawPlanId && p.enabled === true);
        // Backward-compatible alias for legacy APKs sending monthly_50
        let aliasedFromPlan = null;
        if (!plan && rawPlanId === "monthly_50") {
          plan = cfg.plans.find((p) => p.id === "monthly_60" && p.enabled === true);
          if (plan) aliasedFromPlan = "monthly_50";
        }
        if (!plan) {
          return jsonResponse({ ok: false, error: "invalid_plan" }, 400);
        }
        const planId = plan.id;
        const channel = cfg.channels.find((c) => c.id === channelId && c.enabled === true);
        if (!channel) {
          return jsonResponse({ ok: false, error: "invalid_channel" }, 400);
        }
        const pendingRows = this.sql
          .exec("SELECT request_id FROM payment_requests WHERE install_id = ? AND status = 'PENDING' LIMIT 1", installId)
          .toArray();
        if (pendingRows.length > 0) {
          return jsonResponse({ ok: false, error: "pending_request_exists", requestId: pendingRows[0].request_id }, 409);
        }
        const maxPer24h = parsePositiveInt(this.env?.REQUESTS_MAX_PER_24H, 3);
        const countRows = this.sql
          .exec("SELECT COUNT(*) AS cnt FROM payment_requests WHERE install_id = ? AND created_at_ms >= ?", installId, nowMs - DAY_MS)
          .toArray();
        if (Number(countRows[0]?.cnt || 0) >= maxPer24h) {
          return jsonResponse({ ok: false, error: "daily_request_limit" }, 429);
        }
        let amountEgp = plan.priceEgp;
        if (plan.allowCustomAmount === true) {
          const rawCustom = Number(body?.amountEgp);
          if (!Number.isFinite(rawCustom) || !Number.isInteger(rawCustom) || rawCustom < 10 || rawCustom > 100000) {
            return jsonResponse({
              ok: false,
              error: "invalid_custom_amount",
              messageAr: "أدخل مبلغاً صحيحاً بين 10 و100000 ج.م",
              messageEn: "Enter a valid amount between 10 and 100,000 EGP",
            }, 400);
          }
          amountEgp = rawCustom;
        }
        const requestId = generateId("req");
        const txResult = this.runInTransaction(() => {
          this.sql.exec(
            "INSERT INTO payment_requests (request_id, install_id, plan_id, channel_id, amount_egp, sender_ref, note, gift_mode, status, created_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)",
            requestId, installId, planId, channelId, amountEgp, senderRef, note, giftMode, nowMs
          );

          let provisionalLicense = null;
          let instantActivationGranted = false;
          if (giftMode === "SELF") {
            const existingLic = this.getActiveLicense(installId, nowMs);
            const hasPaidOrLongActive = Boolean(
              existingLic &&
                ((existingLic.planId !== TRIAL_PLAN_ID && existingLic.planId !== PENDING_INSTANT_PLAN_ID) ||
                  existingLic.expiresAtMs - nowMs > INSTANT_ACTIVATION_DURATION_MS)
            );
            const recentInstant = this.sql
              .exec(
                "SELECT request_id FROM instant_activation_grants WHERE install_id = ? AND granted_at_ms >= ? LIMIT 1",
                installId,
                nowMs - INSTANT_ACTIVATION_COOLDOWN_MS
              )
              .toArray();
            const priorRevokedPaid = this.sql
              .exec(
                "SELECT license_id FROM licenses WHERE install_id = ? AND status = 'REVOKED' AND plan_id != ? LIMIT 1",
                installId,
                PENDING_INSTANT_PLAN_ID
              )
              .toArray();
            const priorRejectedInstant = Number(
              this.sql
                .exec(
                  "SELECT COUNT(*) AS cnt FROM licenses WHERE install_id = ? AND plan_id = ? AND status IN ('REVOKED', 'CANCELLED')",
                  installId,
                  PENDING_INSTANT_PLAN_ID
                )
                .toArray()[0]?.cnt || 0
            );
            if (
              !hasPaidOrLongActive &&
              recentInstant.length === 0 &&
              priorRevokedPaid.length === 0 &&
              priorRejectedInstant < 2
            ) {
              const nextEpoch = existingLic ? existingLic.epoch + 1 : 1;
              if (existingLic) {
                this.sql.exec(
                  "UPDATE licenses SET status = 'REPLACED' WHERE install_id = ? AND status = 'ACTIVE' AND plan_id IN (?, ?)",
                  installId,
                  TRIAL_PLAN_ID,
                  PENDING_INSTANT_PLAN_ID
                );
              }
              const prvId = generateId("prv");
              const prvExpiresMs = nowMs + INSTANT_ACTIVATION_DURATION_MS;
              this.sql.exec(
                "INSERT INTO licenses (license_id, install_id, plan_id, tier, issued_at_ms, expires_at_ms, epoch, status) VALUES (?, ?, ?, 'plus', ?, ?, ?, 'ACTIVE')",
                prvId, installId, PENDING_INSTANT_PLAN_ID, nowMs, prvExpiresMs, nextEpoch
              );
              this.sql.exec(
                "INSERT INTO instant_activation_grants (install_id, request_id, license_id, granted_at_ms) VALUES (?, ?, ?, ?)",
                installId, requestId, prvId, nowMs
              );
              provisionalLicense = {
                licenseId: prvId,
                installId,
                planId: PENDING_INSTANT_PLAN_ID,
                tier: "plus",
                issuedAtMs: nowMs,
                expiresAtMs: prvExpiresMs,
                epoch: nextEpoch,
                status: "ACTIVE",
              };
              instantActivationGranted = true;
            }
          }

          const row = this.sql.exec("SELECT * FROM payment_requests WHERE request_id = ?", requestId).toArray()[0];
          const reqOut = mapRequestRow(row);
          if (aliasedFromPlan) reqOut.aliasedFromPlan = aliasedFromPlan;
          return { reqOut, provisionalLicense, instantActivationGranted };
        });
        return jsonResponse(
          {
            ok: true,
            request: txResult.reqOut,
            provisionalLicense: txResult.provisionalLicense,
            instantActivationGranted: txResult.instantActivationGranted,
          },
          201
        );
      }

      if (request.method === "POST" && path === "/requests/approve") {
        const body = await request.json();
        const requestId = String(body?.requestId || "").trim();
        const durationDays = Math.min(MAX_DURATION_DAYS, parsePositiveInt(body?.durationDays, 90));
        const rows = this.sql.exec("SELECT * FROM payment_requests WHERE request_id = ?", requestId).toArray();
        if (rows.length === 0) return jsonResponse({ ok: false, error: "request_not_found" }, 404);
        const reqRow = rows[0];
        if (reqRow.status !== "PENDING") return jsonResponse({ ok: false, error: "already_decided", status: reqRow.status }, 409);

        const txResult = this.runInTransaction(() => {
          const approveCursor = this.sql.exec(
            "UPDATE payment_requests SET status = 'APPROVED', decided_at_ms = ? WHERE request_id = ? AND status = 'PENDING'",
            nowMs,
            requestId
          );
          if (!didWriteOneRow(approveCursor)) {
            return { conflict: true };
          }

          let license = null, giftCode = null, vaultId = null;
          let giftDurationDays = null;
          const isPatron = reqRow.plan_id === "partner_1000";
          if (reqRow.gift_mode === "DIRECT_CODE") {
            const codePlanId = isPatron ? "partner_500" : reqRow.plan_id;
            giftCode = this.insertUniqueGiftCode(codePlanId, durationDays, requestId, nowMs);
            giftDurationDays = durationDays;
            this.sql.exec("UPDATE payment_requests SET gift_code = ? WHERE request_id = ?", giftCode, requestId);
            if (isPatron) {
              license = this.createOrExtendLicense(reqRow.install_id, "partner_500", durationDays, nowMs);
              this.sql.exec("UPDATE payment_requests SET license_id = ? WHERE request_id = ?", license.licenseId, requestId);
            }
          } else if (reqRow.gift_mode === "VAULT") {
            vaultId = generateId("vlt");
            const vaultPlanId = isPatron ? "partner_500" : reqRow.plan_id;
            this.sql.exec("INSERT INTO gift_vault (vault_id, plan_id, duration_days, source_request_id, created_at_ms) VALUES (?, ?, ?, ?, ?)", vaultId, vaultPlanId, durationDays, requestId, nowMs);
            if (isPatron) {
              license = this.createOrExtendLicense(reqRow.install_id, "partner_500", durationDays, nowMs);
              this.sql.exec("UPDATE payment_requests SET license_id = ? WHERE request_id = ?", license.licenseId, requestId);
            }
          } else {
            license = this.createOrExtendLicense(reqRow.install_id, reqRow.plan_id, durationDays, nowMs);
            this.sql.exec("UPDATE payment_requests SET license_id = ? WHERE request_id = ?", license.licenseId, requestId);
            if (isPatron) {
              giftCode = this.insertUniqueGiftCode("partner_500", durationDays, requestId, nowMs);
              giftDurationDays = durationDays;
              this.sql.exec("UPDATE payment_requests SET gift_code = ? WHERE request_id = ?", giftCode, requestId);
            }
          }
          const updated = this.sql.exec("SELECT * FROM payment_requests WHERE request_id = ?", requestId).toArray()[0];
          return { conflict: false, updated, license, giftCode, giftDurationDays, vaultId };
        });
        if (txResult.conflict) {
          return jsonResponse({ ok: false, error: "already_decided" }, 409);
        }
        return jsonResponse({
          ok: true,
          request: mapRequestRow(txResult.updated),
          license: txResult.license,
          giftCode: txResult.giftCode,
          giftDurationDays: txResult.giftDurationDays,
          vaultId: txResult.vaultId,
        });
      }

      if (request.method === "POST" && path === "/requests/reject") {
        const body = await request.json();
        const requestId = String(body?.requestId || "").trim();
        const reason = body?.reason ? String(body.reason).trim().slice(0, 200) : null;
        const rows = this.sql.exec("SELECT status FROM payment_requests WHERE request_id = ?", requestId).toArray();
        if (rows.length === 0) return jsonResponse({ ok: false, error: "request_not_found" }, 404);
        if (rows[0].status !== "PENDING") return jsonResponse({ ok: false, error: "already_decided", status: rows[0].status }, 409);
        const txResult = this.runInTransaction(() => {
          const rejectCursor = this.sql.exec(
            "UPDATE payment_requests SET status = 'REJECTED', decided_at_ms = ?, rejection_reason = ? WHERE request_id = ? AND status = 'PENDING'",
            nowMs,
            reason,
            requestId
          );
          if (!didWriteOneRow(rejectCursor)) {
            return { conflict: true };
          }
          const grants = this.sql
            .exec("SELECT license_id FROM instant_activation_grants WHERE request_id = ?", requestId)
            .toArray();
          for (const g of grants) {
            this.sql.exec(
              "UPDATE licenses SET status = 'CANCELLED' WHERE license_id = ? AND plan_id = ? AND status = 'ACTIVE'",
              g.license_id,
              PENDING_INSTANT_PLAN_ID
            );
          }
          const updated = this.sql.exec("SELECT * FROM payment_requests WHERE request_id = ?", requestId).toArray()[0];
          return { conflict: false, updated };
        });
        if (txResult.conflict) {
          return jsonResponse({ ok: false, error: "already_decided" }, 409);
        }
        return jsonResponse({ ok: true, request: mapRequestRow(txResult.updated) });
      }

      if (request.method === "GET" && path === "/entitlement/status") {
        const installId = String(url.searchParams.get("installId") || "").trim();
        if (!installId) return jsonResponse({ ok: false, error: "missing_install_id" }, 400);
        if (!isValidInstallId(installId)) return jsonResponse({ ok: false, error: "invalid_install_id" }, 400);
        const serverAgeDays = this.recordAndGetServerAgeDays(installId, nowMs);
        const license = this.getActiveLicense(installId, nowMs);
        const latestRows = this.sql.exec("SELECT * FROM payment_requests WHERE install_id = ? ORDER BY created_at_ms DESC LIMIT 1", installId).toArray();
        const latestRequest = latestRows.length > 0 ? mapRequestRow(latestRows[0]) : null;
        const cfg = this.readConfig();
        const minAge = parsePositiveInt(this.env?.GIFT_VAULT_MIN_DO_AGE_DAYS, 7);
        const vaultCount = Number(this.sql.exec("SELECT COUNT(*) AS cnt FROM gift_vault WHERE claimed_by_install_id IS NULL").toArray()[0]?.cnt || 0);
        const priorClaim = this.sql.exec("SELECT vault_id FROM gift_vault WHERE claimed_by_install_id = ? LIMIT 1", installId).toArray();
        const priorRevoked = this.sql
          .exec(
            "SELECT license_id FROM licenses WHERE install_id = ? AND status = 'REVOKED' AND plan_id != ? LIMIT 1",
            installId,
            PENDING_INSTANT_PLAN_ID
          )
          .toArray();
        const giftVaultAvailable = Boolean(cfg.giftVaultEnabled) && vaultCount > 0 && serverAgeDays >= minAge && !license && priorClaim.length === 0 && priorRevoked.length === 0;
        const pendingRequest = latestRequest && latestRequest.status === "PENDING" ? latestRequest : null;
        const trialEligible = this.isTrialEligible(installId, nowMs);
        return jsonResponse({
          ok: true,
          active: Boolean(license),
          expiresAtMs: license ? license.expiresAtMs : null,
          planId: license ? license.planId : null,
          license,
          pendingRequest,
          latestRequest,
          giftVaultAvailable,
          trialEligible,
        });
      }

      if (request.method === "POST" && path === "/trial/start") {
        const body = await request.json();
        const installId = String(body?.installId || "").trim();
        if (!installId) return jsonResponse({ ok: false, error: "missing_install_id" }, 400);
        if (!isValidInstallId(installId)) return jsonResponse({ ok: false, error: "invalid_install_id" }, 400);
        this.recordAndGetServerAgeDays(installId, nowMs);

        const txResult = this.runInTransaction(() => {
          if (this.getActiveLicense(installId, nowMs)) {
            return { status: 409, error: "already_plus" };
          }
          const priorTrial = this.sql
            .exec("SELECT install_id FROM trial_claims WHERE install_id = ? LIMIT 1", installId)
            .toArray();
          if (priorTrial.length > 0) {
            return { status: 409, error: "trial_already_used" };
          }
          const priorLicense = this.sql
            .exec("SELECT license_id FROM licenses WHERE install_id = ? LIMIT 1", installId)
            .toArray();
          if (priorLicense.length > 0) {
            return { status: 409, error: "trial_ineligible" };
          }
          const licenseId = generateId("trl");
          const expiresAtMs = nowMs + TRIAL_DURATION_MS;
          this.sql.exec(
            "INSERT INTO licenses (license_id, install_id, plan_id, tier, issued_at_ms, expires_at_ms, epoch, status) VALUES (?, ?, ?, 'plus', ?, ?, 1, 'ACTIVE')",
            licenseId, installId, TRIAL_PLAN_ID, nowMs, expiresAtMs
          );
          this.sql.exec(
            "INSERT INTO trial_claims (install_id, claimed_at_ms, license_id) VALUES (?, ?, ?)",
            installId, nowMs, licenseId
          );
          return {
            status: 201,
            license: {
              licenseId,
              installId,
              planId: TRIAL_PLAN_ID,
              tier: "plus",
              issuedAtMs: nowMs,
              expiresAtMs,
              epoch: 1,
              status: "ACTIVE",
            },
          };
        });

        if (txResult.error) {
          const messages = {
            already_plus: {
              messageAr: "لديك اشتراك حِصْن بلس مفعّل بالفعل على هذا الجهاز.",
              messageEn: "Hisn Plus is already active on this device.",
            },
            trial_already_used: {
              messageAr: "تم استخدام التجربة المجانية مسبقاً على هذا الجهاز.",
              messageEn: "The free trial has already been used on this device.",
            },
            trial_ineligible: {
              messageAr: "هذا الجهاز غير مؤهل للتجربة المجانية.",
              messageEn: "This device is not eligible for the free trial.",
            },
          };
          const localized = messages[txResult.error] || {};
          return jsonResponse({ ok: false, error: txResult.error, ...localized }, txResult.status);
        }
        return jsonResponse({ ok: true, license: txResult.license, trialEligible: false }, 201);
      }

      if (request.method === "POST" && path === "/gifts/redeem") {
        const body = await request.json();
        const installId = String(body?.installId || "").trim();
        const code = String(body?.code || "").trim().toUpperCase();
        if (!installId || !code) return jsonResponse({ ok: false, error: "missing_fields" }, 400);
        if (!isValidInstallId(installId)) return jsonResponse({ ok: false, error: "invalid_install_id" }, 400);
        this.recordAndGetServerAgeDays(installId, nowMs);
        const rows = this.sql.exec("SELECT * FROM gift_codes WHERE code = ?", code).toArray();
        if (rows.length === 0) return jsonResponse({ ok: false, error: "invalid_code" }, 404);
        if (rows[0].status === "REVOKED") return jsonResponse({ ok: false, error: "gift_code_revoked" }, 409);
        if (rows[0].redeemed_by_install_id) return jsonResponse({ ok: false, error: "already_redeemed" }, 409);
        const txResult = this.runInTransaction(() => {
          const redeemCursor = this.sql.exec(
            "UPDATE gift_codes SET redeemed_by_install_id = ?, redeemed_at_ms = ? WHERE code = ? AND redeemed_by_install_id IS NULL AND (status IS NULL OR status = 'ACTIVE')",
            installId,
            nowMs,
            code
          );
          if (!didWriteOneRow(redeemCursor)) {
            return { conflict: true };
          }
          const license = this.createOrExtendLicense(installId, rows[0].plan_id, Number(rows[0].duration_days), nowMs);
          return { conflict: false, license };
        });
        if (txResult.conflict) {
          return jsonResponse({ ok: false, error: "already_redeemed" }, 409);
        }
        return jsonResponse({ ok: true, license: txResult.license });
      }

      if (request.method === "POST" && path === "/gifts/vault/claim") {
        const body = await request.json();
        const installId = String(body?.installId || "").trim();
        const clientIpHash = String(body?.clientIpHash || "").trim().slice(0, 64);
        if (!installId) return jsonResponse({ ok: false, error: "missing_install_id" }, 400);
        if (!isValidInstallId(installId)) return jsonResponse({ ok: false, error: "invalid_install_id" }, 400);
        this.sql.exec("DELETE FROM vault_claim_rate WHERE claimed_at_ms < ?", nowMs - DAY_MS);
        const serverAgeDays = this.recordAndGetServerAgeDays(installId, nowMs);
        if (!this.readConfig().giftVaultEnabled) return jsonResponse({ ok: false, error: "vault_disabled" }, 403);
        const minAge = parsePositiveInt(this.env?.GIFT_VAULT_MIN_DO_AGE_DAYS, 7);
        if (serverAgeDays < minAge) return jsonResponse({ ok: false, error: "do_age_ineligible" }, 403);
        if (this.getActiveLicense(installId, nowMs)) return jsonResponse({ ok: false, error: "already_plus" }, 409);
        if (
          this.sql
            .exec(
              "SELECT license_id FROM licenses WHERE install_id = ? AND status = 'REVOKED' AND plan_id != ? LIMIT 1",
              installId,
              PENDING_INSTANT_PLAN_ID
            )
            .toArray().length > 0
        ) {
          return jsonResponse({ ok: false, error: "revoked_ineligible" }, 403);
        }
        if (this.sql.exec("SELECT vault_id FROM gift_vault WHERE claimed_by_install_id = ? LIMIT 1", installId).toArray().length > 0) {
          return jsonResponse({ ok: false, error: "already_claimed" }, 409);
        }
        const globalDailyCap = parsePositiveInt(this.env?.GIFT_VAULT_MAX_CLAIMS_PER_DAY, 20);
        const globalClaims = Number(
          this.sql
            .exec("SELECT COUNT(*) AS cnt FROM gift_vault WHERE claimed_by_install_id IS NOT NULL AND claimed_at_ms >= ?", nowMs - DAY_MS)
            .toArray()[0]?.cnt || 0
        );
        if (globalClaims >= globalDailyCap) {
          return jsonResponse({ ok: false, error: "vault_daily_limit" }, 429);
        }
        if (clientIpHash) {
          const perIpDailyCap = parsePositiveInt(this.env?.GIFT_VAULT_MAX_CLAIMS_PER_IP_PER_DAY, 2);
          const ipClaims = Number(
            this.sql
              .exec("SELECT COUNT(*) AS cnt FROM vault_claim_rate WHERE ip_hash = ? AND claimed_at_ms >= ?", clientIpHash, nowMs - DAY_MS)
              .toArray()[0]?.cnt || 0
          );
          if (ipClaims >= perIpDailyCap) {
            return jsonResponse({ ok: false, error: "rate_limited" }, 429);
          }
        }
        const avail = this.sql.exec("SELECT * FROM gift_vault WHERE claimed_by_install_id IS NULL ORDER BY created_at_ms ASC LIMIT 1").toArray();
        if (avail.length === 0) return jsonResponse({ ok: false, error: "vault_empty" }, 404);
        const txResult = this.runInTransaction(() => {
          const claimCursor = this.sql.exec(
            "UPDATE gift_vault SET claimed_by_install_id = ?, claimed_at_ms = ? WHERE vault_id = ? AND claimed_by_install_id IS NULL",
            installId,
            nowMs,
            avail[0].vault_id
          );
          if (!didWriteOneRow(claimCursor)) {
            return { conflict: true };
          }
          if (clientIpHash) {
            this.sql.exec(
              "INSERT INTO vault_claim_rate (ip_hash, claimed_at_ms) VALUES (?, ?)",
              clientIpHash,
              nowMs
            );
          }
          const license = this.createOrExtendLicense(installId, avail[0].plan_id, Number(avail[0].duration_days), nowMs);
          return { conflict: false, license };
        });
        if (txResult.conflict) {
          return jsonResponse({ ok: false, error: "vault_claim_conflict" }, 409);
        }
        return jsonResponse({ ok: true, license: txResult.license, vaultId: avail[0].vault_id });
      }

      if (request.method === "POST" && path === "/admin/grant") {
        const body = await request.json();
        const durationDays = Math.min(MAX_DURATION_DAYS, parsePositiveInt(body?.durationDays, 30));
        const installId = body?.installId ? String(body.installId).trim() : "";
        const planId = durationDays >= 365 ? "partner_500" : durationDays >= 90 ? "quarterly_150" : "monthly_60";
        if (installId) {
          if (!isValidInstallId(installId)) return jsonResponse({ ok: false, error: "invalid_install_id" }, 400);
          return jsonResponse({ ok: true, mode: "DIRECT", durationDays, license: this.createOrExtendLicense(installId, planId, durationDays, nowMs) });
        }
        return jsonResponse({ ok: true, mode: "GIFT_CODE", giftCode: this.insertUniqueGiftCode(planId, durationDays, "admin_grant", nowMs), durationDays });
      }

      if (request.method === "GET" && path === "/admin/pending") {
        const rows = this.sql.exec("SELECT * FROM payment_requests WHERE status = 'PENDING' ORDER BY created_at_ms ASC LIMIT 20").toArray();
        return jsonResponse({ ok: true, pending: rows.map(mapRequestRow) });
      }

      if (request.method === "GET" && path === "/admin/active") {
        const rows = this.sql
          .exec(
            "SELECT * FROM licenses WHERE status = 'ACTIVE' AND expires_at_ms > ? AND plan_id NOT IN (?, ?) ORDER BY expires_at_ms DESC LIMIT 25",
            nowMs,
            TRIAL_PLAN_ID,
            PENDING_INSTANT_PLAN_ID
          )
          .toArray();
        const totalCount = Number(
          this.sql
            .exec(
              "SELECT COUNT(*) AS cnt FROM licenses WHERE status = 'ACTIVE' AND expires_at_ms > ? AND plan_id NOT IN (?, ?)",
              nowMs,
              TRIAL_PLAN_ID,
              PENDING_INSTANT_PLAN_ID
            )
            .toArray()[0]?.cnt || 0
        );
        const active = rows.map((row) => {
          const lic = mapLicenseRow(row);
          const daysRemaining = Math.max(0, Math.ceil((lic.expiresAtMs - nowMs) / DAY_MS));
          return { ...lic, daysRemaining };
        });
        return jsonResponse({ ok: true, active, totalCount });
      }

      if (request.method === "POST" && path === "/admin/revoke") {
        const body = await request.json();
        const target = String(body?.target || "").trim();
        if (!target) {
          return jsonResponse({ ok: false, error: "missing_target" }, 400);
        }
        if (target.length > 120) {
          return jsonResponse({ ok: false, error: "invalid_target" }, 400);
        }
        const txResult = this.runInTransaction(() => {
          let resolvedInstallId = null;
          let revokedCount = 0;
          let bonusGiftCode = null;
          let bonusGiftRevoked = false;
          let bonusGiftRedeemedBy = null;

          if (target.startsWith("req_")) {
            const reqRows = this.sql
              .exec("SELECT * FROM payment_requests WHERE request_id = ?", target)
              .toArray();
            if (reqRows.length === 0) return { notFound: true };
            const reqRow = reqRows[0];
            if (!reqRow.license_id && reqRow.gift_mode !== "SELF") {
              return { status: 409, error: "request_has_no_direct_license" };
            }
            if (reqRow.status !== "APPROVED" || !reqRow.license_id) {
              return { notFound: true };
            }
            resolvedInstallId = reqRow.install_id;
            const byLic = this.sql.exec(
              "UPDATE licenses SET status = 'REVOKED' WHERE license_id = ? AND status = 'ACTIVE' AND expires_at_ms > ?",
              reqRow.license_id,
              nowMs
            );
            revokedCount = Number(byLic?.rowsWritten || 0);
            if (reqRow.gift_code) {
              bonusGiftCode = reqRow.gift_code;
              const giftRows = this.sql
                .exec("SELECT * FROM gift_codes WHERE code = ?", reqRow.gift_code)
                .toArray();
              if (giftRows.length > 0) {
                if (giftRows[0].redeemed_by_install_id) {
                  bonusGiftRedeemedBy = giftRows[0].redeemed_by_install_id;
                } else {
                  const revokeGift = this.sql.exec(
                    "UPDATE gift_codes SET status = 'REVOKED' WHERE code = ? AND redeemed_by_install_id IS NULL",
                    reqRow.gift_code
                  );
                  bonusGiftRevoked = didWriteOneRow(revokeGift);
                }
              }
            }
          } else if (target.startsWith("lic_")) {
            const licRows = this.sql
              .exec("SELECT * FROM licenses WHERE license_id = ? AND status = 'ACTIVE' AND expires_at_ms > ?", target, nowMs)
              .toArray();
            if (licRows.length === 0) return { notFound: true };
            resolvedInstallId = licRows[0].install_id;
            const cur = this.sql.exec(
              "UPDATE licenses SET status = 'REVOKED' WHERE license_id = ? AND status = 'ACTIVE' AND expires_at_ms > ?",
              target,
              nowMs
            );
            revokedCount = Number(cur?.rowsWritten || 0);
          } else {
            if (!isValidInstallId(target)) {
              return { status: 400, error: "invalid_target" };
            }
            const licRows = this.sql
              .exec("SELECT * FROM licenses WHERE install_id = ? AND status = 'ACTIVE' AND expires_at_ms > ? ORDER BY expires_at_ms DESC LIMIT 1", target, nowMs)
              .toArray();
            if (licRows.length === 0) return { notFound: true };
            resolvedInstallId = target;
            const cur = this.sql.exec(
              "UPDATE licenses SET status = 'REVOKED' WHERE install_id = ? AND status = 'ACTIVE' AND expires_at_ms > ?",
              target,
              nowMs
            );
            revokedCount = Number(cur?.rowsWritten || 0);
          }

          if (revokedCount <= 0) return { notFound: true };
          return {
            notFound: false,
            revokedCount,
            installId: resolvedInstallId,
            bonusGiftCode,
            bonusGiftRevoked,
            bonusGiftRedeemedBy,
          };
        });
        if (txResult.error) {
          return jsonResponse({ ok: false, error: txResult.error }, txResult.status || 400);
        }
        if (txResult.notFound) {
          return jsonResponse({ ok: false, error: "active_license_not_found" }, 404);
        }
        return jsonResponse({
          ok: true,
          revokedCount: txResult.revokedCount,
          installId: txResult.installId,
          ...(txResult.bonusGiftCode ? { bonusGiftCode: txResult.bonusGiftCode } : {}),
          ...(txResult.bonusGiftRevoked ? { bonusGiftRevoked: true } : {}),
          ...(txResult.bonusGiftRedeemedBy ? { bonusGiftRedeemedBy: txResult.bonusGiftRedeemedBy } : {}),
        });
      }

      if (request.method === "GET" && path === "/admin/stats") {
        const activeLicenses = Number(
          this.sql
            .exec(
              "SELECT COUNT(*) AS cnt FROM licenses WHERE status = 'ACTIVE' AND expires_at_ms > ? AND plan_id NOT IN (?, ?)",
              nowMs,
              TRIAL_PLAN_ID,
              PENDING_INSTANT_PLAN_ID
            )
            .toArray()[0]?.cnt || 0
        );
        const pendingRequests = Number(this.sql.exec("SELECT COUNT(*) AS cnt FROM payment_requests WHERE status = 'PENDING'").toArray()[0]?.cnt || 0);
        const vaultAvailable = Number(this.sql.exec("SELECT COUNT(*) AS cnt FROM gift_vault WHERE claimed_by_install_id IS NULL").toArray()[0]?.cnt || 0);
        const redeemedGifts = Number(this.sql.exec("SELECT COUNT(*) AS cnt FROM gift_codes WHERE redeemed_by_install_id IS NOT NULL").toArray()[0]?.cnt || 0);
        return jsonResponse({ ok: true, activeLicenses, pendingRequests, vaultAvailable, redeemedGifts });
      }

      if (request.method === "GET" && path === "/admin/prompt") {
        const rows = this.sql
          .exec("SELECT value_json FROM config_state WHERE key = ?", ADMIN_PROMPT_KEY)
          .toArray();
        if (rows.length === 0) return jsonResponse({ ok: true, prompt: null });
        try {
          const parsed = JSON.parse(rows[0].value_json);
          if (!parsed || typeof parsed !== "object" || Number(parsed.expiresAtMs || 0) <= nowMs) {
            return jsonResponse({ ok: true, prompt: null });
          }
          return jsonResponse({ ok: true, prompt: parsed.prompt || null });
        } catch {
          return jsonResponse({ ok: true, prompt: null });
        }
      }

      if (request.method === "POST" && path === "/admin/prompt/consume") {
        const prompt = this.runInTransaction(() => {
          const rows = this.sql
            .exec("SELECT value_json FROM config_state WHERE key = ?", ADMIN_PROMPT_KEY)
            .toArray();
          if (rows.length === 0) return null;
          this.sql.exec("DELETE FROM config_state WHERE key = ?", ADMIN_PROMPT_KEY);
          try {
            const parsed = JSON.parse(rows[0].value_json);
            if (!parsed || typeof parsed !== "object" || Number(parsed.expiresAtMs || 0) <= nowMs) {
              return null;
            }
            return parsed.prompt || null;
          } catch {
            return null;
          }
        });
        return jsonResponse({ ok: true, prompt });
      }

      if (request.method === "POST" && path === "/admin/prompt") {
        const body = await request.json();
        const prompt = body?.prompt && typeof body.prompt === "object" ? body.prompt : null;
        const payload = prompt ? { prompt, expiresAtMs: nowMs + ADMIN_PROMPT_TTL_MS } : null;
        const serialized = JSON.stringify(payload);
        this.sql.exec(
          "INSERT INTO config_state (key, value_json, updated_at_ms) VALUES (?, ?, ?) ON CONFLICT(key) DO UPDATE SET value_json = ?, updated_at_ms = ?",
          ADMIN_PROMPT_KEY,
          serialized,
          nowMs,
          serialized,
          nowMs
        );
        return jsonResponse({ ok: true, prompt });
      }

      return jsonResponse({ ok: false, error: "not_found" }, 404);
    } catch (err) {
      console.error(JSON.stringify({ event: "plus_store_do_error", errorName: err?.name || "Error" }));
      return jsonResponse({ ok: false, error: "internal_error" }, 500);
    }
  }
}
