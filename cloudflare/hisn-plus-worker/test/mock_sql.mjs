// Minimal deterministic in-memory SQLite mock matching ctx.storage.sql.exec(...).toArray()
// for HisnPlusStoreDO unit tests.

export function createMockSql() {
  const tables = {
    config_state: new Map(),
    payment_requests: new Map(),
    licenses: new Map(),
    gift_codes: new Map(),
    gift_vault: new Map(),
    device_first_seen: new Map(),
    vault_claim_rate: [],
  };
  const toArr = (rows, rowsWritten = 0) => ({ toArray: () => rows, rowsWritten });

  const snapshotTables = () => ({
    config_state: new Map([...tables.config_state.entries()].map(([k, v]) => [k, { ...v }])),
    payment_requests: new Map([...tables.payment_requests.entries()].map(([k, v]) => [k, { ...v }])),
    licenses: new Map([...tables.licenses.entries()].map(([k, v]) => [k, { ...v }])),
    gift_codes: new Map([...tables.gift_codes.entries()].map(([k, v]) => [k, { ...v }])),
    gift_vault: new Map([...tables.gift_vault.entries()].map(([k, v]) => [k, { ...v }])),
    device_first_seen: new Map([...tables.device_first_seen.entries()].map(([k, v]) => [k, { ...v }])),
    vault_claim_rate: tables.vault_claim_rate.map((r) => ({ ...r })),
  });
  const restoreTables = (snap) => {
    tables.config_state = snap.config_state;
    tables.payment_requests = snap.payment_requests;
    tables.licenses = snap.licenses;
    tables.gift_codes = snap.gift_codes;
    tables.gift_vault = snap.gift_vault;
    tables.device_first_seen = snap.device_first_seen;
    tables.vault_claim_rate = snap.vault_claim_rate;
  };

  return {
    transactionSync(fn) {
      const snap = snapshotTables();
      try {
        return fn();
      } catch (err) {
        restoreTables(snap);
        throw err;
      }
    },
    exec(rawSql, ...params) {
      const sql = rawSql.replace(/\s+/g, " ").trim();
      if (sql.startsWith("CREATE TABLE IF NOT EXISTS")) return toArr([]);
      if (sql.startsWith("PRAGMA table_info(gift_codes)")) {
        return toArr([{ name: "code" }, { name: "status" }]);
      }
      if (sql.startsWith("ALTER TABLE gift_codes ADD COLUMN status")) return toArr([]);

      if (sql.startsWith("SELECT value_json FROM config_state WHERE key = ?")) {
        const row = tables.config_state.get(params[0]);
        return toArr(row ? [{ value_json: row.value_json }] : []);
      }
      if (sql.startsWith("INSERT INTO config_state")) {
        tables.config_state.set(params[0], { key: params[0], value_json: params[1], updated_at_ms: params[2] });
        return toArr([]);
      }
      if (sql.startsWith("DELETE FROM config_state WHERE key = ?")) {
        const existed = tables.config_state.delete(params[0]);
        return toArr([], existed ? 1 : 0);
      }

      if (sql.startsWith("SELECT request_id FROM payment_requests WHERE install_id = ? AND status = 'PENDING'")) {
        const hit = [...tables.payment_requests.values()].find((r) => r.install_id === params[0] && r.status === "PENDING");
        return toArr(hit ? [{ request_id: hit.request_id }] : []);
      }
      if (sql.startsWith("SELECT COUNT(*) AS cnt FROM payment_requests WHERE install_id = ? AND created_at_ms >= ?")) {
        const cnt = [...tables.payment_requests.values()].filter((r) => r.install_id === params[0] && r.created_at_ms >= params[1]).length;
        return toArr([{ cnt }]);
      }
      if (sql.startsWith("SELECT COUNT(*) AS cnt FROM payment_requests WHERE status = 'PENDING'")) {
        return toArr([{ cnt: [...tables.payment_requests.values()].filter((r) => r.status === "PENDING").length }]);
      }
      if (sql.startsWith("INSERT INTO payment_requests")) {
        const [request_id, install_id, plan_id, channel_id, amount_egp, sender_ref, note, gift_mode, created_at_ms] = params;
        tables.payment_requests.set(request_id, {
          request_id, install_id, plan_id, channel_id, amount_egp, sender_ref, note,
          gift_mode, status: "PENDING", created_at_ms, decided_at_ms: null,
          rejection_reason: null, gift_code: null, license_id: null,
        });
        return toArr([]);
      }
      if (sql.startsWith("SELECT * FROM payment_requests WHERE request_id = ?")) {
        const row = tables.payment_requests.get(params[0]);
        return toArr(row ? [{ ...row }] : []);
      }
      if (sql.startsWith("SELECT status FROM payment_requests WHERE request_id = ?")) {
        const row = tables.payment_requests.get(params[0]);
        return toArr(row ? [{ status: row.status }] : []);
      }
      if (sql.startsWith("SELECT * FROM payment_requests WHERE install_id = ? ORDER BY created_at_ms DESC")) {
        const rows = [...tables.payment_requests.values()].filter((r) => r.install_id === params[0]).sort((a, b) => b.created_at_ms - a.created_at_ms).slice(0, 1);
        return toArr(rows.map((r) => ({ ...r })));
      }
      if (sql.startsWith("SELECT * FROM payment_requests WHERE status = 'PENDING' ORDER BY created_at_ms ASC")) {
        const rows = [...tables.payment_requests.values()].filter((r) => r.status === "PENDING").sort((a, b) => a.created_at_ms - b.created_at_ms).slice(0, 20);
        return toArr(rows.map((r) => ({ ...r })));
      }
      if (sql.startsWith("INSERT OR IGNORE INTO device_first_seen")) {
        if (!tables.device_first_seen.has(params[0])) {
          tables.device_first_seen.set(params[0], { install_id: params[0], first_seen_at_ms: params[1] });
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("INSERT INTO device_first_seen")) {
        tables.device_first_seen.set(params[0], { install_id: params[0], first_seen_at_ms: params[1] });
        return toArr([], 1);
      }
      if (sql.startsWith("SELECT first_seen_at_ms FROM device_first_seen WHERE install_id = ?")) {
        const row = tables.device_first_seen.get(params[0]);
        return toArr(row ? [{ first_seen_at_ms: row.first_seen_at_ms }] : []);
      }
      if (sql.startsWith("UPDATE payment_requests SET gift_code = ? WHERE request_id = ?")) {
        const row = tables.payment_requests.get(params[1]);
        if (row) {
          row.gift_code = params[0];
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("UPDATE payment_requests SET license_id = ? WHERE request_id = ?")) {
        const row = tables.payment_requests.get(params[1]);
        if (row) {
          row.license_id = params[0];
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("UPDATE payment_requests SET status = 'APPROVED', decided_at_ms = ? WHERE request_id = ? AND status = 'PENDING'")) {
        const row = tables.payment_requests.get(params[1]);
        if (row && row.status === "PENDING") {
          Object.assign(row, { status: "APPROVED", decided_at_ms: params[0] });
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("SELECT COUNT(*) AS cnt FROM gift_vault WHERE claimed_by_install_id IS NOT NULL AND claimed_at_ms >= ?")) {
        const cnt = [...tables.gift_vault.values()].filter((v) => v.claimed_by_install_id !== null && v.claimed_at_ms >= params[0]).length;
        return toArr([{ cnt }]);
      }
      if (sql.startsWith("SELECT COUNT(*) AS cnt FROM vault_claim_rate WHERE ip_hash = ? AND claimed_at_ms >= ?")) {
        const cnt = tables.vault_claim_rate.filter((r) => r.ip_hash === params[0] && r.claimed_at_ms >= params[1]).length;
        return toArr([{ cnt }]);
      }
      if (sql.startsWith("INSERT INTO vault_claim_rate")) {
        tables.vault_claim_rate.push({ ip_hash: params[0], claimed_at_ms: params[1] });
        return toArr([], 1);
      }
      if (sql.startsWith("DELETE FROM vault_claim_rate WHERE claimed_at_ms < ?")) {
        const before = tables.vault_claim_rate.length;
        tables.vault_claim_rate = tables.vault_claim_rate.filter((r) => r.claimed_at_ms >= params[0]);
        return toArr([], before - tables.vault_claim_rate.length);
      }

      if (sql.startsWith("UPDATE payment_requests SET status = 'APPROVED', decided_at_ms = ?, gift_code = ?")) {
        const row = tables.payment_requests.get(params[2]);
        if (row && row.status === "PENDING") {
          Object.assign(row, { status: "APPROVED", decided_at_ms: params[0], gift_code: params[1] });
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("UPDATE payment_requests SET status = 'APPROVED', decided_at_ms = ?, license_id = ?")) {
        const row = tables.payment_requests.get(params[2]);
        if (row && row.status === "PENDING") {
          Object.assign(row, { status: "APPROVED", decided_at_ms: params[0], license_id: params[1] });
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("UPDATE payment_requests SET status = 'APPROVED', decided_at_ms = ? WHERE request_id = ?")) {
        const row = tables.payment_requests.get(params[1]);
        if (row && row.status === "PENDING") {
          Object.assign(row, { status: "APPROVED", decided_at_ms: params[0] });
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("UPDATE payment_requests SET status = 'REJECTED'")) {
        const row = tables.payment_requests.get(params[2]);
        if (row && row.status === "PENDING") {
          Object.assign(row, { status: "REJECTED", decided_at_ms: params[0], rejection_reason: params[1] });
          return toArr([], 1);
        }
        return toArr([], 0);
      }

      if (sql.startsWith("SELECT * FROM licenses WHERE install_id = ? AND status = 'ACTIVE' AND expires_at_ms > ? ORDER BY expires_at_ms DESC LIMIT 1")) {
        const rows = [...tables.licenses.values()].filter((l) => l.install_id === params[0] && l.status === "ACTIVE" && l.expires_at_ms > params[1]).sort((a, b) => b.expires_at_ms - a.expires_at_ms).slice(0, 1);
        return toArr(rows.map((l) => ({ ...l })));
      }
      if (sql.startsWith("SELECT license_id FROM licenses WHERE install_id = ? AND status = 'REVOKED' LIMIT 1")) {
        const hit = [...tables.licenses.values()].find((l) => l.install_id === params[0] && l.status === "REVOKED");
        return toArr(hit ? [{ license_id: hit.license_id }] : []);
      }
      if (sql.startsWith("SELECT * FROM licenses WHERE status = 'ACTIVE' AND expires_at_ms > ? ORDER BY expires_at_ms DESC LIMIT 25")) {
        const rows = [...tables.licenses.values()].filter((l) => l.status === "ACTIVE" && l.expires_at_ms > params[0]).sort((a, b) => b.expires_at_ms - a.expires_at_ms).slice(0, 25);
        return toArr(rows.map((l) => ({ ...l })));
      }
      if (sql.startsWith("SELECT * FROM licenses WHERE license_id = ? AND status = 'ACTIVE' AND expires_at_ms > ?")) {
        const row = tables.licenses.get(params[0]);
        return toArr(row && row.status === "ACTIVE" && row.expires_at_ms > params[1] ? [{ ...row }] : []);
      }
      if (sql.startsWith("UPDATE licenses SET status = 'REVOKED' WHERE license_id = ? AND status = 'ACTIVE' AND expires_at_ms > ?")) {
        const row = tables.licenses.get(params[0]);
        if (row && row.status === "ACTIVE" && row.expires_at_ms > params[1]) {
          row.status = "REVOKED";
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("UPDATE licenses SET status = 'REVOKED' WHERE install_id = ? AND status = 'ACTIVE' AND expires_at_ms > ?")) {
        let written = 0;
        for (const l of tables.licenses.values()) {
          if (l.install_id === params[0] && l.status === "ACTIVE" && l.expires_at_ms > params[1]) {
            l.status = "REVOKED";
            written++;
          }
        }
        return toArr([], written);
      }
      if (sql.startsWith("SELECT COUNT(*) AS cnt FROM licenses WHERE status = 'ACTIVE' AND expires_at_ms > ?")) {
        return toArr([{ cnt: [...tables.licenses.values()].filter((l) => l.status === "ACTIVE" && l.expires_at_ms > params[0]).length }]);
      }
      if (sql.startsWith("INSERT INTO licenses")) {
        const [license_id, install_id, plan_id, issued_at_ms, expires_at_ms] = params;
        tables.licenses.set(license_id, { license_id, install_id, plan_id, tier: "plus", issued_at_ms, expires_at_ms, epoch: 1, status: "ACTIVE" });
        return toArr([]);
      }
      if (sql.startsWith("UPDATE licenses SET plan_id = ?, expires_at_ms = ?, issued_at_ms = ?, epoch = epoch + 1")) {
        const row = tables.licenses.get(params[3]);
        if (row) Object.assign(row, { plan_id: params[0], expires_at_ms: params[1], issued_at_ms: params[2], epoch: row.epoch + 1 });
        return toArr([]);
      }

      if (sql.startsWith("SELECT code FROM gift_codes WHERE code = ?")) {
        const row = tables.gift_codes.get(params[0]);
        return toArr(row ? [{ code: row.code }] : []);
      }
      if (sql.startsWith("SELECT * FROM gift_codes WHERE code = ?")) {
        const row = tables.gift_codes.get(params[0]);
        return toArr(row ? [{ ...row }] : []);
      }
      if (sql.startsWith("INSERT INTO gift_codes")) {
        const [code, plan_id, duration_days, created_by_request_id, created_at_ms] = params;
        tables.gift_codes.set(code, { code, plan_id, duration_days, created_by_request_id, created_at_ms, redeemed_by_install_id: null, redeemed_at_ms: null, status: "ACTIVE" });
        return toArr([]);
      }
      if (sql.startsWith("UPDATE gift_codes SET status = 'REVOKED' WHERE code = ? AND redeemed_by_install_id IS NULL")) {
        const row = tables.gift_codes.get(params[0]);
        if (row && !row.redeemed_by_install_id) {
          row.status = "REVOKED";
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("UPDATE gift_codes SET redeemed_by_install_id = ?")) {
        const row = tables.gift_codes.get(params[2]);
        if (row && !row.redeemed_by_install_id && (!row.status || row.status === "ACTIVE")) {
          Object.assign(row, { redeemed_by_install_id: params[0], redeemed_at_ms: params[1] });
          return toArr([], 1);
        }
        return toArr([], 0);
      }
      if (sql.startsWith("SELECT COUNT(*) AS cnt FROM gift_codes WHERE redeemed_by_install_id IS NOT NULL")) {
        return toArr([{ cnt: [...tables.gift_codes.values()].filter((g) => g.redeemed_by_install_id !== null).length }]);
      }

      if (sql.startsWith("INSERT INTO gift_vault")) {
        const [vault_id, plan_id, duration_days, source_request_id, created_at_ms] = params;
        tables.gift_vault.set(vault_id, { vault_id, plan_id, duration_days, source_request_id, created_at_ms, claimed_by_install_id: null, claimed_at_ms: null });
        return toArr([]);
      }
      if (sql.startsWith("SELECT COUNT(*) AS cnt FROM gift_vault WHERE claimed_by_install_id IS NULL")) {
        return toArr([{ cnt: [...tables.gift_vault.values()].filter((v) => v.claimed_by_install_id === null).length }]);
      }
      if (sql.startsWith("SELECT vault_id FROM gift_vault WHERE claimed_by_install_id = ?")) {
        const hit = [...tables.gift_vault.values()].find((v) => v.claimed_by_install_id === params[0]);
        return toArr(hit ? [{ vault_id: hit.vault_id }] : []);
      }
      if (sql.startsWith("SELECT * FROM gift_vault WHERE claimed_by_install_id IS NULL ORDER BY created_at_ms ASC")) {
        const rows = [...tables.gift_vault.values()].filter((v) => v.claimed_by_install_id === null).sort((a, b) => a.created_at_ms - b.created_at_ms).slice(0, 1);
        return toArr(rows.map((v) => ({ ...v })));
      }
      if (sql.startsWith("UPDATE gift_vault SET claimed_by_install_id = ?")) {
        const row = tables.gift_vault.get(params[2]);
        if (row && !row.claimed_by_install_id) {
          Object.assign(row, { claimed_by_install_id: params[0], claimed_at_ms: params[1] });
          return toArr([], 1);
        }
        return toArr([], 0);
      }

      throw new Error(`Unhandled SQL in mock: ${sql}`);
    },
  };
}
