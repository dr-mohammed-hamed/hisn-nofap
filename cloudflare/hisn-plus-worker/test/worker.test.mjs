import { test, describe, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync } from "node:crypto";

import worker, { HisnPlusStoreDO, resetIpBurstStateForTests } from "../src/index.js";
import {
  base64Decode,
  base64UrlDecode,
  signEntitlementToken,
  verifyEd25519Bytes,
  verifyEntitlementToken,
} from "../src/crypto.js";
import { migrateConfigToV4, normalizeKofiUrl } from "../src/defaults.js";
import { createMockSql } from "./mock_sql.mjs";

function createTestEnv() {
  const { privateKey, publicKey } = generateKeyPairSync("ed25519");
  const pkcs8B64 = privateKey.export({ format: "der", type: "pkcs8" }).toString("base64");
  const spkiDer = publicKey.export({ format: "der", type: "spki" });
  const rawPubB64 = spkiDer.subarray(spkiDer.length - 32).toString("base64");
  const spkiPubB64 = spkiDer.toString("base64");

  const sql = createMockSql();
  const env = {
    HISN_CLIENT_KEY: "test-client-key-123",
    HISN_PLUS_PRIVATE_KEY_PKCS8: pkcs8B64,
    HISN_PLUS_PUBLIC_KEY_B64: rawPubB64,
    TELEGRAM_BOT_TOKEN: "123456:TEST_TOKEN",
    TELEGRAM_ADMIN_CHAT_ID: "999888777",
    TELEGRAM_WEBHOOK_SECRET: "tg-secret-xyz",
    GIFT_VAULT_ENABLED: "true",
    GIFT_VAULT_MIN_DO_AGE_DAYS: "7",
    REQUESTS_MAX_PER_24H: "3",
    REQUESTS_MAX_PER_IP_PER_HOUR: "5",
  };
  const doInstance = new HisnPlusStoreDO(
    { storage: { sql, transactionSync: (fn) => sql.transactionSync(fn) } },
    env
  );
  env.PLUS_STORE_DO = {
    idFromName: (name) => name,
    get: () => ({
      fetch: (input, init) => doInstance.fetch(input instanceof Request ? input : new Request(input, init)),
    }),
  };
  return { env, sql, rawPubB64, spkiPubB64 };
}

const auth = (env, extra = {}) => ({ "X-Hisn-Client-Key": env.HISN_CLIENT_KEY, ...extra });
const postJson = (env, path, body, ip = "1.1.1.1") =>
  worker.fetch(
    new Request(`https://plus.test${path}`, {
      method: "POST",
      headers: auth(env, { "Content-Type": "application/json", "CF-Connecting-IP": ip }),
      body: JSON.stringify(body),
    }),
    env
  );
const postTg = (env, payload, secret = env.TELEGRAM_WEBHOOK_SECRET) =>
  worker.fetch(
    new Request("https://plus.test/v1/telegram/webhook", {
      method: "POST",
      headers: { "X-Telegram-Bot-Api-Secret-Token": secret },
      body: JSON.stringify(payload),
    }),
    env
  );
const approveCb = (env, reqId, days, id = "cq") =>
  postTg(env, {
    callback_query: {
      id,
      from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
      data: `apr:${reqId}:${days}`,
      message: { message_id: 10, chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "req" },
    },
  });
const makePngBytes = () =>
  new Uint8Array([
    0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
    0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52,
    0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
  ]);

describe("Hisn Plus Worker", () => {
  let originalFetch;
  let tgCalls;

  beforeEach(() => {
    resetIpBurstStateForTests();
    tgCalls = [];
    originalFetch = globalThis.fetch;
    globalThis.fetch = async (url, init = {}) => {
      const u = String(url);
      if (u.startsWith("https://api.telegram.org/")) {
        tgCalls.push({ url: u, method: init.method, body: init.body });
        return new Response(JSON.stringify({ ok: true, result: { message_id: 42 } }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      return originalFetch(url, init);
    };
  });

  afterEach(() => {
    globalThis.fetch = originalFetch;
  });

  test("Ed25519 signing/verification handles raw & SPKI keys, signs exact base64url bytes, and rejects tampering/expiry", async () => {
    const { env, rawPubB64, spkiPubB64 } = createTestEnv();
    const token = await signEntitlementToken(
      { v: 1, tier: "plus", sub: "dev_1", lid: "lic_1", exp: Date.now() + 60_000 },
      env.HISN_PLUS_PRIVATE_KEY_PKCS8
    );

    const [payloadB64Url, sigB64Url] = token.split(".");
    const sigBytes = base64UrlDecode(sigB64Url);
    assert.equal(sigBytes.length, 64);
    // Must verify over exact UTF-8 bytes of <base64url(payload_json)>
    assert.equal(await verifyEd25519Bytes(payloadB64Url, sigBytes, rawPubB64), true);
    // Must NOT verify over decoded raw JSON bytes
    assert.equal(await verifyEd25519Bytes(base64UrlDecode(payloadB64Url), sigBytes, rawPubB64), false);

    assert.equal((await verifyEntitlementToken(token, rawPubB64)).valid, true);
    assert.equal((await verifyEntitlementToken(token, spkiPubB64)).valid, true);
    const flippedChar = sigB64Url[10] === "A" ? "B" : "A";
    const tamperedSig = `${sigB64Url.slice(0, 10)}${flippedChar}${sigB64Url.slice(11)}`;
    assert.equal((await verifyEntitlementToken(`${payloadB64Url}.${tamperedSig}`, rawPubB64)).valid, false);
    assert.throws(() => base64UrlDecode("AB"), /Non-canonical/);
    assert.equal((await verifyEntitlementToken(`${payloadB64Url}.AB`, rawPubB64)).reason, "invalid_encoding");
    const expired = await verifyEntitlementToken(token, rawPubB64, Date.now() + 120_000);
    assert.equal(expired.valid, false);
    assert.equal(expired.reason, "expired");
  });

  test("GET /v1/config enforces client key auth and returns Ed25519 signed payload", async () => {
    const { env, rawPubB64 } = createTestEnv();
    assert.equal((await worker.fetch(new Request("https://plus.test/v1/config"), env)).status, 401);

    const res = await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env);
    assert.equal(res.status, 200);
    const sigB64 = res.headers.get("X-Plus-Signature");
    const bodyText = await res.text();
    assert.equal(await verifyEd25519Bytes(bodyText, base64Decode(sigB64), rawPubB64), true);

    const cfg = JSON.parse(bodyText);
    assert.equal(cfg.schemaVersion, 4);
    assert.equal(cfg.plans[0].id, "quarterly_150");
    assert.ok(!cfg.plans[0].subtitleAr.includes("وفّر 30"));
    assert.equal(cfg.plans[1].id, "monthly_60");
    assert.equal(cfg.plans[1].priceEgp, 60);
    assert.ok(cfg.plans.some((p) => p.id === "partner_500" && p.priceEgp === 500 && p.durationDays === 365));
    assert.ok(cfg.plans.some((p) => p.id === "partner_1000" && p.priceEgp === 1000 && p.durationDays === 365));
    assert.ok(cfg.plans.some((p) => p.id === "partner_custom" && p.enabled === false && p.allowCustomAmount === false));
    assert.equal(cfg.supportTelegramUrl, "https://t.me/hisn_org");
    assert.equal(cfg.channels[0].id, "instapay_eg");
    assert.equal(cfg.channels[0].displayValue, "mh22887565@instapay");
    assert.ok(cfg.channels.some((c) => c.id === "kofi_intl" && c.enabled === true));
  });

  test("POST /v1/requests handles JSON, duplicate rejection, multipart receipt, and bad magic bytes", async () => {
    const { env } = createTestEnv();
    const r1 = await postJson(env, "/v1/requests", {
      installId: "dev_alpha_00000001", planId: "quarterly_150", channelId: "instapay_eg", senderRef: "ahmed@instapay",
    });
    assert.equal(r1.status, 201);
    assert.equal((await r1.json()).adminNotified, true);
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage")));

    const rDup = await postJson(env, "/v1/requests", {
      installId: "dev_alpha_00000001", planId: "quarterly_150", channelId: "instapay_eg", senderRef: "ahmed2@instapay",
    });
    assert.equal(rDup.status, 409);

    const form = new FormData();
    form.append("installId", "dev_image_00000002");
    form.append("planId", "monthly_60");
    form.append("channelId", "instapay_eg");
    form.append("senderRef", "mona");
    form.append("receipt", new Blob([makePngBytes()], { type: "image/png" }), "r.png");
    const rImg = await worker.fetch(
      new Request("https://plus.test/v1/requests", { method: "POST", headers: auth(env, { "CF-Connecting-IP": "2.2.2.2" }), body: form }),
      env
    );
    assert.equal(rImg.status, 201);
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendPhoto")));

    const badForm = new FormData();
    badForm.append("installId", "dev_badimg_0000003");
    badForm.append("planId", "monthly_60");
    badForm.append("channelId", "instapay_eg");
    badForm.append("senderRef", "bad");
    badForm.append("receipt", new Blob([new Uint8Array([1, 2, 3, 4])], { type: "image/png" }), "bad.png");
    const rBad = await worker.fetch(
      new Request("https://plus.test/v1/requests", { method: "POST", headers: auth(env, { "CF-Connecting-IP": "3.3.3.3" }), body: badForm }),
      env
    );
    assert.equal(rBad.status, 400);
  });

  test("Telegram webhook rejects wrong secret and ignores non-admin updates", async () => {
    const { env } = createTestEnv();
    assert.equal((await postTg(env, {}, "wrong")).status, 403);
    const nonAdmin = await postTg(env, { message: { chat: { id: 12345 }, from: { id: 12345 }, text: "/stats" } });
    assert.equal(nonAdmin.status, 200);
    assert.equal(tgCalls.length, 0);
  });

  test("Full flow: SELF approve, DIRECT_CODE redeem, VAULT eligibility & claim, and admin config commands", async () => {
    const { env, sql, rawPubB64 } = createTestEnv();

    // 1. SELF approve
    const selfId = (await (await postJson(env, "/v1/requests", {
      installId: "dev_self_000000001", planId: "quarterly_150", channelId: "instapay_eg", senderRef: "s", giftMode: "SELF",
    }, "4.4.4.1")).json()).request.requestId;
    await approveCb(env, selfId, 90, "cq1");
    const selfStatus = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status", {
        headers: auth(env, { "X-Hisn-Install-Id": "dev_self_000000001" }),
      }), env
    )).json();
    assert.equal(selfStatus.active, true);
    assert.equal(selfStatus.planId, "quarterly_150");
    assert.equal(typeof selfStatus.expiresAtMs, "number");
    assert.equal(selfStatus.pendingRequest, null);
    assert.equal((await verifyEntitlementToken(selfStatus.token, rawPubB64)).valid, true);

    // 2. DIRECT_CODE approve & redeem once
    const giftId = (await (await postJson(env, "/v1/requests", {
      installId: "dev_donor_00000002", planId: "monthly_60", channelId: "instapay_eg", senderRef: "d", giftMode: "DIRECT_CODE",
    }, "4.4.4.2")).json()).request.requestId;
    await approveCb(env, giftId, 30, "cq2");
    const giftCode = (await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_donor_00000002", { headers: auth(env) }), env
    )).json()).latestRequest.giftCode;
    assert.match(giftCode, /^GIFT-[A-Z0-9]{4}-[A-Z0-9]{4}$/);

    const r1 = await postJson(env, "/v1/gifts/redeem", { installId: "dev_friend_0000001", code: giftCode });
    assert.equal(r1.status, 200);
    assert.equal((await verifyEntitlementToken((await r1.json()).token, rawPubB64)).valid, true);
    assert.equal((await postJson(env, "/v1/gifts/redeem", { installId: "dev_friend_0000002", code: giftCode })).status, 409);

    // 3. VAULT approve & server-side device_first_seen >= 7 days gate (client doAgeDays ignored)
    const vaultId = (await (await postJson(env, "/v1/requests", {
      installId: "dev_sadaqa_0000003", planId: "monthly_60", channelId: "instapay_eg", senderRef: "v", giftMode: "VAULT",
    }, "4.4.4.3")).json()).request.requestId;
    await approveCb(env, vaultId, 30, "cq3");

    const spoofed = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_fresh_00000004&doAgeDays=9999", { headers: auth(env) }), env
    )).json();
    assert.equal(spoofed.giftVaultAvailable, false);
    const spoofedClaim = await postJson(env, "/v1/gifts/vault/claim", { installId: "dev_fresh_00000004", doAgeDays: 9999 });
    assert.equal(spoofedClaim.status, 403);
    assert.equal((await spoofedClaim.json()).error, "do_age_ineligible");

    // Backdate server-side first_seen_at_ms for dev_aged_000000005 to 10 days ago
    sql.exec(
      "INSERT INTO device_first_seen (install_id, first_seen_at_ms) VALUES (?, ?)",
      "dev_aged_000000005",
      Date.now() - 10 * 86_400_000
    );
    const aged = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_aged_000000005", { headers: auth(env) }), env
    )).json();
    assert.equal(aged.giftVaultAvailable, true);
    const claim = await postJson(env, "/v1/gifts/vault/claim", { installId: "dev_aged_000000005" });
    assert.equal(claim.status, 200);
    assert.equal((await verifyEntitlementToken((await claim.json()).token, rawPubB64)).valid, true);
    assert.equal((await postJson(env, "/v1/gifts/vault/claim", { installId: "dev_aged_000000005" })).status, 409);

    // 4. Admin commands reflected in signed /v1/config
    for (const text of ["/meter 68 12", "/setchannel wallet_eg 01012345678"]) {
      await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text } });
    }
    const cfgRes = await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env);
    const cfgText = await cfgRes.text();
    assert.equal(await verifyEd25519Bytes(cfgText, base64Decode(cfgRes.headers.get("X-Plus-Signature")), rawPubB64), true);
    const cfg = JSON.parse(cfgText);
    assert.equal(cfg.transparencyMeter.coveragePercent, 68);
    assert.equal(cfg.transparencyMeter.activeSupportersCount, 12);
    const wallet = cfg.channels.find((c) => c.id === "wallet_eg");
    assert.equal(wallet.enabled, true);
    assert.equal(wallet.displayValue, "01012345678");
  });

  test("Regression: oversized JSON returns 413, photo callback uses editMessageCaption, webhook fails closed", async () => {
    const { env } = createTestEnv();

    // 1. Oversized JSON body without Content-Length rejected with 413
    const huge = JSON.stringify({ pad: "x".repeat(20_000) });
    const hugeRes = await worker.fetch(
      new Request("https://plus.test/v1/requests", {
        method: "POST",
        headers: auth(env, { "Content-Type": "application/json", "CF-Connecting-IP": "9.9.9.9" }),
        body: huge,
      }),
      env
    );
    assert.equal(hugeRes.status, 413);

    // 2. Callback on photo message uses editMessageCaption (not editMessageText)
    const reqId = (await (await postJson(env, "/v1/requests", {
      installId: "dev_photo_cb_00001", planId: "monthly_60", channelId: "instapay_eg", senderRef: "<b>Alice</b>",
    }, "9.9.9.8")).json()).request.requestId;
    tgCalls.length = 0;
    await postTg(env, {
      callback_query: {
        id: "cq_photo",
        from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
        data: `apr:${reqId}:30`,
        message: {
          message_id: 55,
          chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
          photo: [{ file_id: "abc" }],
          caption: "req",
        },
      },
    });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/editMessageCaption")));
    assert.ok(!tgCalls.some((c) => c.url.endsWith("/editMessageText")));

    // 3. Spoofed from.id in callback_query is ignored even if chat.id matches admin
    tgCalls.length = 0;
    await postTg(env, {
      callback_query: {
        id: "cq_spoof",
        from: { id: 111111 },
        data: `rej:${reqId}`,
        message: { message_id: 56, chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "req" },
      },
    });
    assert.equal(tgCalls.length, 0);

    // 4. Empty TELEGRAM_WEBHOOK_SECRET fails closed with 403
    const noSecretEnv = { ...env, TELEGRAM_WEBHOOK_SECRET: "" };
    assert.equal((await postTg(noSecretEnv, {}, "")).status, 403);
  });

  test("Regression: signing key preflight, plan/channel validation, duration cap, rate limits, 64KB TG cap, 8-byte PNG", async () => {
    const { env, sql } = createTestEnv();

    // 1. Missing signing key fails BEFORE mutating DO state
    const reqGift = await postJson(env, "/v1/requests", {
      installId: "dev_donor2_0000001", planId: "monthly_60", channelId: "instapay_eg", senderRef: "d2", giftMode: "DIRECT_CODE",
    }, "10.0.0.1");
    const giftReqId = (await reqGift.json()).request.requestId;
    await approveCb(env, giftReqId, 30, "cq_key");
    const code = (await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_donor2_0000001", { headers: auth(env) }), env
    )).json()).latestRequest.giftCode;

    const noKeyEnv = { ...env, HISN_PLUS_PRIVATE_KEY_PKCS8: "" };
    const rStatusNoKey = await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_x_000000000001", { headers: auth(noKeyEnv) }), noKeyEnv
    );
    assert.equal(rStatusNoKey.status, 500);
    assert.equal((await rStatusNoKey.json()).error, "signing_key_missing");

    const rRedeemNoKey = await postJson(noKeyEnv, "/v1/gifts/redeem", { installId: "dev_x_000000000001", code }, "10.0.0.2");
    assert.equal(rRedeemNoKey.status, 500);
    assert.equal((await rRedeemNoKey.json()).error, "signing_key_missing");

    const rVaultNoKey = await postJson(noKeyEnv, "/v1/gifts/vault/claim", { installId: "dev_x_000000000001" }, "10.0.0.3");
    assert.equal(rVaultNoKey.status, 500);
    assert.equal((await rVaultNoKey.json()).error, "signing_key_missing");

    // Gift code must still be unredeemed after failed preflight
    assert.equal((await postJson(env, "/v1/gifts/redeem", { installId: "dev_ok_00000000001", code }, "10.0.0.4")).status, 200);

    // 2. Invalid/disabled planId or channelId rejected; amountEgp comes from server plan
    const badPlan = await postJson(env, "/v1/requests", {
      installId: "dev_p_000000000001", planId: "fake_plan", channelId: "instapay_eg", senderRef: "p",
    }, "10.0.0.5");
    assert.equal(badPlan.status, 400);
    assert.equal((await badPlan.json()).error, "invalid_plan");

    const badChannel = await postJson(env, "/v1/requests", {
      installId: "dev_c_000000000001", planId: "monthly_60", channelId: "wallet_eg", senderRef: "c",
    }, "10.0.0.6");
    assert.equal(badChannel.status, 400);
    assert.equal((await badChannel.json()).error, "invalid_channel");

    const spoofPrice = await postJson(env, "/v1/requests", {
      installId: "dev_price_00000001", planId: "quarterly_150", channelId: "instapay_eg", senderRef: "p", amountEgp: 1,
    }, "10.0.0.7");
    assert.equal(spoofPrice.status, 201);
    assert.equal((await spoofPrice.json()).request.amountEgp, 150);

    // 3. durationDays capped at 3660 in /admin/grant and /requests/approve
    const grantRes = await env.PLUS_STORE_DO.get("global").fetch("https://plus-store/admin/grant", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ durationDays: 999999 }),
    });
    assert.equal((await grantRes.json()).durationDays, 3660);

    // 4. Rate limiting on /v1/gifts/redeem, /v1/gifts/vault/claim, /v1/entitlement/status
    const limitedEnv = {
      ...env,
      REDEEM_MAX_PER_IP_PER_HOUR: "2",
      VAULT_CLAIM_MAX_PER_IP_PER_HOUR: "2",
      STATUS_MAX_PER_IP_PER_HOUR: "2",
    };
    resetIpBurstStateForTests();
    for (let i = 0; i < 2; i++) {
      await postJson(limitedEnv, "/v1/gifts/redeem", { installId: "dev_rl_00000000001", code: "GIFT-0000-0000" }, "10.1.1.1");
    }
    const rlRedeem = await postJson(limitedEnv, "/v1/gifts/redeem", { installId: "dev_rl_00000000001", code: "GIFT-0000-0000" }, "10.1.1.1");
    assert.equal(rlRedeem.status, 429);
    assert.equal((await rlRedeem.json()).error, "rate_limited");

    // 5. Telegram webhook > 64 KB returns 413
    const hugeTg = JSON.stringify({ pad: "a".repeat(70_000) });
    const tg413 = await worker.fetch(
      new Request("https://plus.test/v1/telegram/webhook", {
        method: "POST",
        headers: { "X-Telegram-Bot-Api-Secret-Token": env.TELEGRAM_WEBHOOK_SECRET },
        body: hugeTg,
      }),
      env
    );
    assert.equal(tg413.status, 413);

    // 6. Full 8-byte PNG signature rejects truncated 4-byte match
    const halfPng = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x00, 0x00, 0x00, 0x00]);
    const form = new FormData();
    form.append("installId", "dev_half_png_00001");
    form.append("planId", "monthly_60");
    form.append("channelId", "instapay_eg");
    form.append("senderRef", "hp");
    form.append("receipt", new Blob([halfPng], { type: "image/png" }), "bad.png");
    const rHalf = await worker.fetch(
      new Request("https://plus.test/v1/requests", {
        method: "POST",
        headers: auth(env, { "CF-Connecting-IP": "10.2.2.2" }),
        body: form,
      }),
      env
    );
    assert.equal(rHalf.status, 400);
    assert.equal((await rHalf.json()).error, "invalid_receipt_magic");

    // 7. Reject "anon", short installId, unknown giftMode, and unsafe channel actionUrl
    const anonRes = await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=anon", { headers: auth(env) }),
      env
    );
    assert.equal(anonRes.status, 400);
    assert.equal((await anonRes.json()).error, "invalid_install_id");

    const badMode = await postJson(env, "/v1/requests", {
      installId: "dev_mode_000000001", planId: "monthly_60", channelId: "instapay_eg", senderRef: "m", giftMode: "BAD_MODE",
    }, "10.3.3.3");
    assert.equal(badMode.status, 400);
    assert.equal((await badMode.json()).error, "invalid_gift_mode");

    const badUrl = await env.PLUS_STORE_DO.get("global").fetch("https://plus-store/config/channel", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id: "instapay_eg", actionUrl: "javascript:alert(1)" }),
    });
    assert.equal(badUrl.status, 400);
    assert.equal((await badUrl.json()).error, "invalid_action_url");

    // 8. Admin /active lists active licenses and /revoke handles req_, lic_, installId safely
    const revReqId = (await (await postJson(env, "/v1/requests", {
      installId: "dev_revoke_0000001", planId: "monthly_60", channelId: "instapay_eg", senderRef: "rev", giftMode: "SELF",
    }, "10.4.4.4")).json()).request.requestId;
    await approveCb(env, revReqId, 30, "cq_rev");

    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/active" } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("dev_revoke_0000001")));

    // Gift request by same active device MUST NOT revoke donor's personal license
    const donorGiftReqId = (await (await postJson(env, "/v1/requests", {
      installId: "dev_revoke_0000001", planId: "monthly_60", channelId: "instapay_eg", senderRef: "gift", giftMode: "DIRECT_CODE",
    }, "10.4.4.5")).json()).request.requestId;
    await approveCb(env, donorGiftReqId, 30, "cq_rev_gift");

    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: `/revoke ${donorGiftReqId}` } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("قسيمة إهداء")));

    const stillActiveAfterGift = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_revoke_0000001", { headers: auth(env) }), env
    )).json();
    assert.equal(stillActiveAfterGift.active, true);

    // Revoke by SELF requestId succeeds
    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: `/revoke ${revReqId}` } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("تم إلغاء الاشتراك")));

    const afterRevoke = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_revoke_0000001", { headers: auth(env) }), env
    )).json();
    assert.equal(afterRevoke.active, false);
    assert.equal(afterRevoke.token, null);
    assert.equal(afterRevoke.giftVaultAvailable, false);

    // Re-running /revoke on old SELF request must NOT revoke a newer license on the same device
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/grant 30 dev_revoke_0000001" } });
    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: `/revoke ${revReqId}` } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("لم يتم العثور على اشتراك نشط")));

    // Revoke by licenseId (lic_...)
    const grantStatus = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_revoke_0000001", { headers: auth(env) }), env
    )).json();
    const newLicId = grantStatus.license.licenseId;
    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: `/revoke ${newLicId}` } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("تم إلغاء الاشتراك")));

    // Revoke by installId
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/grant 30 dev_revoke_install_2" } });
    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/revoke dev_revoke_install_2" } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("تم إلغاء الاشتراك")));

    // Revoke rejects invalid installId format and empty target
    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/revoke bad" } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("غير صالحة")));

    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/revoke" } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("الاستخدام")));

    // Revoked device cannot claim Gift Vault
    const vaultClaimAttempt = await postJson(env, "/v1/gifts/vault/claim", { installId: "dev_revoke_0000001" }, "10.4.4.9");
    assert.ok(vaultClaimAttempt.status === 403);
  });

  test("Regression: /admin/active returns totalCount, handles empty state, and /active surfaces DO errors", async () => {
    const { env, sql } = createTestEnv();
    // Empty /active
    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/active" } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("لا توجد اشتراكات نشطة")));

    // DO error on /active must NOT reply "لا توجد اشتراكات نشطة"
    const failingEnv = {
      ...env,
      PLUS_STORE_DO: {
        idFromName: () => "global",
        get: () => ({ fetch: async () => new Response(JSON.stringify({ ok: false, error: "boom" }), { status: 500 }) }),
      },
    };
    tgCalls.length = 0;
    await postTg(failingEnv, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/active" } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("تعذر جلب الاشتراكات")));

    // Expired license should NOT appear in /admin/active and should NOT be revocable by /revoke lic_
    const now = Date.now();
    sql.exec(
      "INSERT INTO licenses (license_id, install_id, plan_id, tier, issued_at_ms, expires_at_ms, epoch, status) VALUES (?, ?, ?, 'plus', ?, ?, 1, 'ACTIVE')",
      "lic_expired_001",
      "dev_expired_0000001",
      "monthly_50",
      now - 40 * 86_400_000,
      now - 10 * 86_400_000
    );
    const storeRes = await env.PLUS_STORE_DO.get(env.PLUS_STORE_DO.idFromName("global")).fetch("https://plus-store/admin/active");
    const body = await storeRes.json();
    assert.equal(body.totalCount, 0);
    assert.equal(body.active.length, 0);

    tgCalls.length = 0;
    await postTg(env, { message: { chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "/revoke lic_expired_001" } });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("لم يتم العثور على اشتراك نشط")));
  });

  test("Arabic interactive admin bot buttons: menu, active revoke confirmation, gift code, channels toggle/edit, and meter", async () => {
    const { env } = createTestEnv();
    const adminChat = Number(env.TELEGRAM_ADMIN_CHAT_ID);
    const clickBtn = (data, id = "cq_btn", messageId = 77) =>
      postTg(env, {
        callback_query: {
          id,
          from: { id: adminChat },
          message: { chat: { id: adminChat }, message_id: messageId },
          data,
        },
      });
    const sendAdminText = (text) =>
      postTg(env, { message: { chat: { id: adminChat }, from: { id: adminChat }, text } });

    // 1. /start opens Arabic button menu (no English CLI syntax)
    tgCalls.length = 0;
    await sendAdminText("/start");
    const startCall = tgCalls.find((c) => c.url.endsWith("/sendMessage"));
    assert.ok(startCall);
    const startPayload = JSON.parse(startCall.body);
    assert.ok(startPayload.text.includes("لوحة إدارة حصن بلس"));
    assert.ok(!startPayload.text.includes("<installId"));
    assert.ok(JSON.stringify(startPayload.reply_markup).includes("menu:active:0"));

    // 2. Grant a subscription, open active list via button, confirm revoke via buttons
    await sendAdminText("/grant 30 dev_btn_revoke_0001");
    const statusBefore = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_btn_revoke_0001", { headers: auth(env) }), env
    )).json();
    assert.equal(statusBefore.active, true);
    const licId = statusBefore.license.licenseId;

    tgCalls.length = 0;
    await clickBtn("menu:active:0", "cq_act");
    const activeEdit = tgCalls.find((c) => c.url.endsWith("/editMessageText"));
    assert.ok(activeEdit);
    assert.ok(activeEdit.body.includes(`rev_ask:${licId}`));

    tgCalls.length = 0;
    await clickBtn(`rev_ask:${licId}`, "cq_ask");
    const askEdit = tgCalls.find((c) => c.url.endsWith("/editMessageText"));
    assert.ok(askEdit);
    assert.ok(askEdit.body.includes("تأكيد إلغاء الاشتراك"));
    assert.ok(askEdit.body.includes(`rev_yes:${licId}`));

    tgCalls.length = 0;
    await clickBtn(`rev_yes:${licId}`, "cq_yes");
    const yesEdit = tgCalls.find((c) => c.url.endsWith("/editMessageText"));
    assert.ok(yesEdit);
    assert.ok(yesEdit.body.includes("تم إلغاء الاشتراك بنجاح"));

    const statusAfter = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_btn_revoke_0001", { headers: auth(env) }), env
    )).json();
    assert.equal(statusAfter.active, false);

    // 3. Issue a 30-day gift code via button
    tgCalls.length = 0;
    await clickBtn("gift_new:30", "cq_gift");
    const giftEdit = tgCalls.find((c) => c.url.endsWith("/editMessageText"));
    assert.ok(giftEdit && giftEdit.body.includes("GIFT-"));

    // 4. Toggle payment channel & edit channel displayValue via plain-text reply
    tgCalls.length = 0;
    await clickBtn("ch_tog:wallet_eg:1", "cq_chtog");
    let cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.channels.find((c) => c.id === "wallet_eg").enabled, true);

    tgCalls.length = 0;
    await clickBtn("ch_edit:wallet_eg", "cq_chedit");
    await sendAdminText("01012345678");
    cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.channels.find((c) => c.id === "wallet_eg").displayValue, "01012345678");

    // 5. Update transparency meter via preset button and custom plain-text reply
    await clickBtn("mtr_pct:75", "cq_mtr75");
    cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.transparencyMeter.coveragePercent, 75);

    await clickBtn("mtr_edit", "cq_mtredit");
    await sendAdminText("80 55");
    cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.transparencyMeter.coveragePercent, 80);
    assert.equal(cfg.transparencyMeter.activeSupportersCount, 55);

    // 6. Random plain-text message with no active prompt opens the main menu
    tgCalls.length = 0;
    await sendAdminText("مرحبا");
    const fallbackCall = tgCalls.find((c) => c.url.endsWith("/sendMessage"));
    assert.ok(fallbackCall && fallbackCall.body.includes("لوحة إدارة حصن بلس"));
  });

  test("V2 migration: upgrades v1 config preserving admin channels & transparencyMeter", async () => {
    const { env, sql } = createTestEnv();
    // Bootstrap tables via an initial request
    await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env);

    const legacyV1Config = {
      schemaVersion: 1,
      updatedAtMs: 123456,
      plans: [
        {
          id: "quarterly_150",
          durationDays: 90,
          priceEgp: 150,
          monthlyEquivalentEgp: 50,
          isDefault: true,
          enabled: true,
          titleAr: "باقة 3 شهور (الأساسية)",
          titleEn: "3-Month Plan (Primary)",
          subtitleAr: "150 ج.م كل 3 شهور • تعادل 50 ج.م/شهرياً",
          subtitleEn: "150 EGP every 3 months • 50 EGP/month",
          badgeAr: "الاختيار الأساسي",
          badgeEn: "Primary Choice",
        },
        {
          id: "monthly_50",
          durationDays: 30,
          priceEgp: 50,
          monthlyEquivalentEgp: 50,
          isDefault: false,
          enabled: false,
          titleAr: "تجربة شهر واحد",
          titleEn: "1-Month Trial",
          subtitleAr: "50 ج.م لمدة 30 يوماً",
          subtitleEn: "50 EGP for 30 days",
          badgeAr: null,
          badgeEn: null,
        },
      ],
      transparencyMeter: {
        enabled: true,
        monthLabelAr: "ديسمبر",
        monthLabelEn: "December",
        coveragePercent: 72,
        activeSupportersCount: 33,
        noteAr: "ملاحظة مخصصة",
        noteEn: "Custom note",
      },
      channels: [
        {
          id: "instapay_eg",
          type: "INSTAPAY",
          enabled: true,
          titleAr: "إنستاباي",
          titleEn: "InstaPay",
          displayValue: "custom_handle",
          actionUrl: "https://ipn.eg/S/custom_handle",
        },
        {
          id: "wallet_eg",
          type: "MOBILE_WALLET",
          enabled: true,
          titleAr: "محفظة",
          titleEn: "Wallet",
          displayValue: "01099887766",
          actionUrl: null,
        },
      ],
      giftVaultEnabled: false,
      supportTelegramUrl: null,
    };

    sql.exec(
      "INSERT INTO config_state (key, value_json, updated_at_ms) VALUES (?, ?, ?) ON CONFLICT(key) DO UPDATE SET value_json = ?, updated_at_ms = ?",
      "plus_config_v1",
      JSON.stringify(legacyV1Config),
      123456,
      JSON.stringify(legacyV1Config),
      123456
    );

    const cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.schemaVersion, 4);
    assert.equal(cfg.supportTelegramUrl, "https://t.me/hisn_org");
    assert.equal(cfg.giftVaultEnabled, false);

    // Preserved admin meter & channels (instapay handle gets @instapay tag)
    assert.equal(cfg.transparencyMeter.coveragePercent, 72);
    assert.equal(cfg.transparencyMeter.activeSupportersCount, 33);
    assert.equal(cfg.channels.find((c) => c.id === "instapay_eg").displayValue, "custom_handle@instapay");
    assert.equal(cfg.channels.find((c) => c.id === "wallet_eg").displayValue, "01099887766");
    assert.ok(cfg.channels.some((c) => c.id === "kofi_intl" && c.enabled === true));

    // Migrated plans
    const quarterly = cfg.plans.find((p) => p.id === "quarterly_150");
    assert.equal(quarterly.badgeAr, "أقل من 2 جنيه في اليوم");
    assert.equal(quarterly.badgeEn, "Less than 2 EGP/day");
    assert.ok(!quarterly.subtitleAr.includes("وفّر 30"));
    assert.ok(!quarterly.subtitleEn.includes("Save 30"));

    assert.equal(cfg.plans.find((p) => p.id === "monthly_50"), undefined);
    const monthly = cfg.plans.find((p) => p.id === "monthly_60");
    assert.ok(monthly);
    assert.equal(monthly.priceEgp, 60);
    assert.equal(monthly.monthlyEquivalentEgp, 60);
    assert.equal(monthly.enabled, false); // preserved disabled state

    // Persisted in DO storage as schemaVersion 4
    const persisted = JSON.parse(
      sql.exec("SELECT value_json FROM config_state WHERE key = ?", "plus_config_v1").toArray()[0].value_json
    );
    assert.equal(persisted.schemaVersion, 4);
  });

  test("V2 compatibility: legacy APK monthly_50 aliases to monthly_60 (60 EGP)", async () => {
    const { env } = createTestEnv();
    const res = await postJson(env, "/v1/requests", {
      installId: "dev_legacy_00000001",
      planId: "monthly_50",
      channelId: "instapay_eg",
      senderRef: "legacy_user",
    }, "11.1.1.1");
    assert.equal(res.status, 201);
    const body = await res.json();
    assert.equal(body.request.planId, "monthly_60");
    assert.equal(body.request.amountEgp, 60);
  });

  test("V2 env DEFAULT_WALLET_NUMBER auto-enables wallet_eg", async () => {
    const { env } = createTestEnv();
    env.DEFAULT_WALLET_NUMBER = " 01011223344 ";
    const cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    const wallet = cfg.channels.find((c) => c.id === "wallet_eg");
    assert.ok(wallet);
    assert.equal(wallet.enabled, true);
    assert.equal(wallet.displayValue, "01011223344");
    assert.ok(wallet.instructionsAr.includes("فودافون كاش"));
  });

  test("V2 supportTelegramUrl default, /config/support update, and /setsupport bot command", async () => {
    const { env } = createTestEnv();
    let cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.supportTelegramUrl, "https://t.me/hisn_org");

    // Reject non-https URL
    const badRes = await env.PLUS_STORE_DO.get("global").fetch("https://plus-store/config/support", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ supportTelegramUrl: "http://t.me/insecure" }),
    });
    assert.equal(badRes.status, 400);

    // Update via Telegram bot /setsupport command
    tgCalls.length = 0;
    await postTg(env, {
      message: {
        chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
        from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
        text: "/setsupport https://t.me/hisn_support_v2",
      },
    });
    assert.ok(tgCalls.some((c) => c.url.endsWith("/sendMessage") && String(c.body).includes("https://t.me/hisn_support_v2")));

    cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.supportTelegramUrl, "https://t.me/hisn_support_v2");

    // Reset via null
    const resetRes = await env.PLUS_STORE_DO.get("global").fetch("https://plus-store/config/support", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ supportTelegramUrl: null }),
    });
    assert.equal(resetRes.status, 200);
    assert.equal((await resetRes.json()).supportTelegramUrl, "https://t.me/hisn_org");
  });

  test("Regression: wallet_eg activation replaces coming-soon instructions and instapay edit preserves actionUrl", async () => {
    const { env } = createTestEnv();
    const store = env.PLUS_STORE_DO.get("global");

    // Enabling wallet_eg via /config/channel replaces stale "قريباً" / "Coming soon" instructions
    const walletRes = await store.fetch("https://plus-store/config/channel", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id: "wallet_eg", displayValue: "01099887766", enabled: true }),
    });
    assert.equal(walletRes.status, 200);
    const wallet = (await walletRes.json()).channel;
    assert.ok(wallet.instructionsAr.includes("فودافون كاش"));
    assert.ok(!wallet.instructionsAr.includes("قريباً"));
    assert.ok(wallet.instructionsEn.includes("Vodafone Cash"));
    assert.ok(!wallet.instructionsEn.includes("Coming soon"));

    // Telegram edit_channel for instapay_eg without actionUrl keeps existing URL
    const beforeCfg = await (await store.fetch("https://plus-store/config")).json();
    const origUrl = beforeCfg.channels.find((c) => c.id === "instapay_eg").actionUrl;
    assert.ok(origUrl);

    await store.fetch("https://plus-store/admin/prompt", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ prompt: { action: "edit_channel", channelId: "instapay_eg" } }),
    });
    await postTg(env, {
      message: {
        chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
        from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
        text: "newhandle@instapay",
      },
    });
    const afterCfg = await (await store.fetch("https://plus-store/config")).json();
    const instaAfter = afterCfg.channels.find((c) => c.id === "instapay_eg");
    assert.equal(instaAfter.displayValue, "newhandle@instapay");
    assert.equal(instaAfter.actionUrl, origUrl);
  });

  test("Regression: v2 config does not re-enable cleared wallet_eg or overwrite custom quarterly_150 copy", async () => {
    const { env, sql } = createTestEnv();
    env.DEFAULT_WALLET_NUMBER = "01011223344";
    const v2Custom = {
      schemaVersion: 2,
      updatedAtMs: 1234,
      plans: [
        {
          id: "quarterly_150",
          durationDays: 90,
          priceEgp: 180,
          monthlyEquivalentEgp: 60,
          isDefault: true,
          enabled: true,
          titleAr: "باقة مخصصة",
          titleEn: "Custom Plan",
          subtitleAr: "سعر مخصص 180",
          subtitleEn: "Custom 180",
          badgeAr: "عرض",
          badgeEn: "Offer",
        },
        {
          id: "monthly_60",
          durationDays: 30,
          priceEgp: 60,
          monthlyEquivalentEgp: 60,
          isDefault: false,
          enabled: true,
          titleAr: "شهر",
          titleEn: "Month",
          subtitleAr: "60",
          subtitleEn: "60",
        },
      ],
      channels: [
        {
          id: "wallet_eg",
          type: "MOBILE_WALLET",
          enabled: false,
          titleAr: "محفظة",
          titleEn: "Wallet",
          displayValue: "",
          instructionsAr: "معطلة",
          instructionsEn: "Disabled",
        },
      ],
      supportTelegramUrl: "https://t.me/hisn_org",
    };
    sql.exec(
      "INSERT INTO config_state (key, value_json, updated_at_ms) VALUES (?, ?, ?)",
      "plus_config_v1",
      JSON.stringify(v2Custom),
      1234
    );

    const cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.channels.find((c) => c.id === "wallet_eg").enabled, false);
    assert.equal(cfg.channels.find((c) => c.id === "wallet_eg").displayValue, "");
    assert.equal(cfg.plans.find((p) => p.id === "quarterly_150").subtitleAr, "سعر مخصص 180");
    assert.equal(cfg.schemaVersion, 4);
  });

  test("Regression: support URL rejects userinfo/non-telegram hosts/long URLs and prompt consume is atomic", async () => {
    const { env } = createTestEnv();
    const store = env.PLUS_STORE_DO.get("global");

    for (const bad of [
      "https://t.me@evil.example/hisn",
      "https://evil.example/hisn_org",
      `https://t.me/${"a".repeat(310)}`,
    ]) {
      const res = await store.fetch("https://plus-store/config/support", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ supportTelegramUrl: bad }),
      });
      assert.equal(res.status, 400, `expected 400 for ${bad}`);
    }

    await store.fetch("https://plus-store/admin/prompt", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ prompt: { action: "grant_direct" } }),
    });
    const first = await (await store.fetch("https://plus-store/admin/prompt/consume", { method: "POST" })).json();
    const second = await (await store.fetch("https://plus-store/admin/prompt/consume", { method: "POST" })).json();
    assert.equal(first.prompt?.action, "grant_direct");
    assert.equal(second.prompt, null);
  });

  test("Regression: migrateConfigToV2 deduplicates monthly_50 when monthly_60 already exists", async () => {
    const { env, sql } = createTestEnv();
    const legacy = {
      schemaVersion: 1,
      plans: [
        { id: "monthly_50", durationDays: 30, priceEgp: 50, enabled: true },
        { id: "monthly_60", durationDays: 30, priceEgp: 60, enabled: true },
      ],
      channels: [],
    };
    sql.exec(
      "INSERT INTO config_state (key, value_json, updated_at_ms) VALUES (?, ?, ?)",
      "plus_config_v1",
      JSON.stringify(legacy),
      100
    );
    const cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.plans.filter((p) => p.id === "monthly_60").length, 1);
    assert.equal(cfg.plans.filter((p) => p.id === "monthly_50").length, 0);
  });

  test("V3 migration: fixes stale wallet coming-soon copy, appends @instapay, removes save-30, adds partner plans", async () => {
    const { env, sql } = createTestEnv();
    const staleV2 = {
      schemaVersion: 2,
      updatedAtMs: 5000,
      plans: [
        {
          id: "quarterly_150",
          durationDays: 90,
          priceEgp: 150,
          monthlyEquivalentEgp: 50,
          isDefault: true,
          enabled: true,
          titleAr: "باقة 3 شهور (الأساسية)",
          titleEn: "3-Month Plan (Primary)",
          subtitleAr: "150 ج.م كل 3 شهور • أقل من 2 جنيه في اليوم (وفّر 30 ج.م)",
          subtitleEn: "150 EGP every 3 months • Less than 2 EGP/day (Save 30 EGP)",
          badgeAr: "أقل من 2 جنيه في اليوم",
          badgeEn: "Less than 2 EGP/day",
        },
      ],
      channels: [
        {
          id: "instapay_eg",
          type: "INSTAPAY",
          enabled: true,
          displayValue: "mh22887565",
        },
        {
          id: "wallet_eg",
          type: "MOBILE_WALLET",
          enabled: true,
          displayValue: "01022887565",
          instructionsAr: "قريباً — يمكنك الدفع عبر إنستاباي حالياً.",
          instructionsEn: "Coming soon — use InstaPay for now.",
        },
      ],
    };
    sql.exec(
      "INSERT INTO config_state (key, value_json, updated_at_ms) VALUES (?, ?, ?)",
      "plus_config_v1",
      JSON.stringify(staleV2),
      5000
    );
    const cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.schemaVersion, 4);
    assert.equal(cfg.channels.find((c) => c.id === "instapay_eg").displayValue, "mh22887565@instapay");
    const wallet = cfg.channels.find((c) => c.id === "wallet_eg");
    assert.ok(!wallet.instructionsAr.includes("قريباً"));
    assert.ok(wallet.instructionsAr.includes("فودافون كاش"));
    assert.ok(!wallet.instructionsEn.includes("Coming soon"));
    const quarterly = cfg.plans.find((p) => p.id === "quarterly_150");
    assert.ok(!quarterly.subtitleAr.includes("وفّر 30"));
    assert.ok(cfg.plans.some((p) => p.id === "partner_500" && p.durationDays === 365));
    assert.ok(cfg.plans.some((p) => p.id === "partner_1000" && p.durationDays === 365));
    assert.ok(cfg.plans.some((p) => p.id === "partner_custom" && p.enabled === false && p.allowCustomAmount === false));
    assert.ok(cfg.channels.some((c) => c.id === "kofi_intl" && c.enabled === true));
  });

  test("V4 rejects disabled partner_custom plan with 400 invalid_plan", async () => {
    const { env } = createTestEnv();
    const res = await postJson(env, "/v1/requests", {
      installId: "dev_partner_0000001",
      planId: "partner_custom",
      channelId: "instapay_eg",
      amountEgp: 250,
      senderRef: "partner@instapay",
    }, "12.0.0.1");
    assert.equal(res.status, 400);
    const body = await res.json();
    assert.equal(body.error, "invalid_plan");
  });

  test("V4 migration: disables partner_custom, upgrades partner_500/1000 to 365d, adds kofi_intl while preserving existing channels", async () => {
    const { env, sql } = createTestEnv();
    const v3Config = {
      schemaVersion: 3,
      updatedAtMs: 9999,
      plans: [
        {
          id: "quarterly_150",
          durationDays: 90,
          priceEgp: 150,
          monthlyEquivalentEgp: 50,
          isDefault: true,
          enabled: true,
          titleAr: "مخصص",
          titleEn: "Custom",
          subtitleAr: "وفّر 30 مخصصة",
          subtitleEn: "Save 30 custom",
        },
        {
          id: "partner_500",
          durationDays: 90,
          priceEgp: 500,
          monthlyEquivalentEgp: 167,
          enabled: true,
          allowCustomAmount: false,
        },
        {
          id: "partner_1000",
          durationDays: 90,
          priceEgp: 1000,
          monthlyEquivalentEgp: 334,
          enabled: true,
          allowCustomAmount: false,
        },
        {
          id: "partner_custom",
          durationDays: 90,
          priceEgp: 500,
          monthlyEquivalentEgp: 167,
          enabled: true,
          allowCustomAmount: true,
        },
      ],
      channels: [
        {
          id: "instapay_eg",
          type: "INSTAPAY",
          enabled: true,
          displayValue: "01022887565",
        },
        {
          id: "wallet_eg",
          type: "MOBILE_WALLET",
          enabled: true,
          displayValue: "01099887766",
        },
      ],
    };
    sql.exec(
      "INSERT INTO config_state (key, value_json, updated_at_ms) VALUES (?, ?, ?)",
      "plus_config_v1",
      JSON.stringify(v3Config),
      9999
    );
    const cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.schemaVersion, 4);
    assert.equal(cfg.channels.find((c) => c.id === "instapay_eg").displayValue, "01022887565");
    assert.equal(cfg.channels.find((c) => c.id === "wallet_eg").displayValue, "01099887766");
    assert.ok(cfg.channels.some((c) => c.id === "kofi_intl" && c.enabled === true));
    assert.equal(cfg.plans.find((p) => p.id === "quarterly_150").subtitleAr, "وفّر 30 مخصصة");
    assert.equal(cfg.plans.find((p) => p.id === "partner_500").durationDays, 365);
    assert.equal(cfg.plans.find((p) => p.id === "partner_1000").durationDays, 365);
    assert.equal(cfg.plans.find((p) => p.id === "partner_custom").enabled, false);
    assert.equal(cfg.plans.find((p) => p.id === "partner_custom").allowCustomAmount, false);
  });

  test("V4 migration skips already-v4 configs", async () => {
    const { env, sql } = createTestEnv();
    const alreadyV4 = {
      schemaVersion: 4,
      updatedAtMs: 9999,
      plans: [
        {
          id: "quarterly_150",
          durationDays: 90,
          priceEgp: 150,
          monthlyEquivalentEgp: 50,
          isDefault: true,
          enabled: true,
          titleAr: "مخصص",
          titleEn: "Custom",
          subtitleAr: "وفّر 30 مخصصة",
          subtitleEn: "Save 30 custom",
        },
      ],
      channels: [
        {
          id: "instapay_eg",
          type: "INSTAPAY",
          enabled: true,
          displayValue: "01022887565",
        },
      ],
    };
    sql.exec(
      "INSERT INTO config_state (key, value_json, updated_at_ms) VALUES (?, ?, ?)",
      "plus_config_v1",
      JSON.stringify(alreadyV4),
      9999
    );
    const cfg = await (await worker.fetch(new Request("https://plus.test/v1/config", { headers: auth(env) }), env)).json();
    assert.equal(cfg.schemaVersion, 4);
    assert.equal(cfg.updatedAtMs, 9999);
    assert.equal(cfg.channels.find((c) => c.id === "instapay_eg").displayValue, "01022887565");
    assert.equal(cfg.plans.find((p) => p.id === "quarterly_150").subtitleAr, "وفّر 30 مخصصة");
  });

  test("V4 partner_1000 SELF approval grants 365-day license AND generates bonus 365-day gift code", async () => {
    const { env, rawPubB64 } = createTestEnv();
    const createRes = await postJson(env, "/v1/requests", {
      installId: "dev_patron_0000001",
      planId: "partner_1000",
      channelId: "instapay_eg",
      senderRef: "patron@instapay",
      giftMode: "SELF",
    }, "12.5.5.1");
    assert.equal(createRes.status, 201);
    const reqId = (await createRes.json()).request.requestId;

    tgCalls.length = 0;
    const beforeMs = Date.now();
    await approveCb(env, reqId, 365, "cq_patron_365");

    const editCall = tgCalls.find((c) => c.url.endsWith("/editMessageText"));
    assert.ok(editCall && editCall.body.includes("حزمة الراعي"));
    assert.ok(editCall.body.includes("GIFT-"));

    const status = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_patron_0000001", { headers: auth(env) }),
      env
    )).json();
    assert.equal(status.active, true);
    assert.equal(status.planId, "partner_1000");
    const deltaDays = (status.license.expiresAtMs - beforeMs) / 86_400_000;
    assert.ok(deltaDays >= 364.9 && deltaDays <= 365.2, `expected ~365d, got ${deltaDays}`);

    const giftCode = status.latestRequest.giftCode;
    assert.match(giftCode, /^GIFT-[A-Z0-9]{4}-[A-Z0-9]{4}$/);

    const friendBeforeMs = Date.now();
    const redeemRes = await postJson(env, "/v1/gifts/redeem", {
      installId: "dev_patron_friend1",
      code: giftCode,
    }, "12.5.5.2");
    assert.equal(redeemRes.status, 200);
    const redeemBody = await redeemRes.json();
    assert.equal((await verifyEntitlementToken(redeemBody.token, rawPubB64)).valid, true);
    assert.equal(redeemBody.license.expiresAtMs - friendBeforeMs >= 364.9 * 86_400_000, true);
    assert.equal(redeemBody.license.expiresAtMs - friendBeforeMs >= 364.9 * 86_400_000, true);
    const friendDays = (redeemBody.license.expiresAtMs - friendBeforeMs) / 86_400_000;
    assert.ok(friendDays >= 364.9 && friendDays <= 365.2, `expected ~365d for friend, got ${friendDays}`);
  });

  test("V4 partner_1000 DIRECT_CODE and VAULT grant buyer license plus gift/vault", async () => {
    const { env } = createTestEnv();
    const directRes = await postJson(env, "/v1/requests", {
      installId: "dev_patron_dir_001",
      planId: "partner_1000",
      channelId: "kofi_intl",
      senderRef: "patron@kofi",
      giftMode: "DIRECT_CODE",
    }, "12.5.6.1");
    assert.equal(directRes.status, 201);
    const directReqId = (await directRes.json()).request.requestId;
    tgCalls.length = 0;
    await approveCb(env, directReqId, 365, "cq_patron_dir");
    const directStatus = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_patron_dir_001", { headers: auth(env) }),
      env
    )).json();
    assert.equal(directStatus.active, true);
    assert.match(directStatus.latestRequest.giftCode, /^GIFT-[A-Z0-9]{4}-[A-Z0-9]{4}$/);

    const vaultRes = await postJson(env, "/v1/requests", {
      installId: "dev_patron_vlt_001",
      planId: "partner_1000",
      channelId: "instapay_eg",
      senderRef: "patron-vlt@instapay",
      giftMode: "VAULT",
    }, "12.5.6.2");
    assert.equal(vaultRes.status, 201);
    const vaultReqId = (await vaultRes.json()).request.requestId;
    tgCalls.length = 0;
    await approveCb(env, vaultReqId, 365, "cq_patron_vlt");
    const vaultEdit = tgCalls.find((c) => c.url.endsWith("/editMessageText"));
    assert.ok(vaultEdit && vaultEdit.body.includes("بنك القسائم"));
    const vaultStatus = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_patron_vlt_001", { headers: auth(env) }),
      env
    )).json();
    assert.equal(vaultStatus.active, true);
  });

  test("V4 partner_1000 30-day approval reports actual days and /admin/revoke invalidates unredeemed bonus gift", async () => {
    const { env } = createTestEnv();
    const createRes = await postJson(env, "/v1/requests", {
      installId: "dev_patron_rev_001",
      planId: "partner_1000",
      channelId: "instapay_eg",
      senderRef: "rev@instapay",
      giftMode: "SELF",
    }, "12.5.7.1");
    assert.equal(createRes.status, 201);
    const reqId = (await createRes.json()).request.requestId;

    tgCalls.length = 0;
    await approveCb(env, reqId, 30, "cq_patron_30");
    const editCall = tgCalls.find((c) => c.url.endsWith("/editMessageText"));
    assert.ok(editCall && editCall.body.includes("30 يوم"));
    assert.ok(!editCall.body.includes("(سنة)"));

    const status = await (await worker.fetch(
      new Request("https://plus.test/v1/entitlement/status?installId=dev_patron_rev_001", { headers: auth(env) }),
      env
    )).json();
    const bonusCode = status.latestRequest.giftCode;
    assert.match(bonusCode, /^GIFT-/);

    const revokeRes = await worker.fetch(
      new Request("https://plus.test/v1/admin/revoke", {
        method: "POST",
        headers: auth(env, { "Content-Type": "application/json", "X-Hisn-Admin-Key": "unused" }),
        body: JSON.stringify({ target: reqId }),
      }),
      env
    );
    // Use store directly via telegram webhook revoke command or store path
    const revokeDo = await env.PLUS_STORE_DO.get("global").fetch(
      new Request("https://do/admin/revoke", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ target: reqId }),
      })
    );
    assert.ok(revokeRes.status >= 400);
    assert.equal(revokeDo.status, 200);
    const revokeBody = await revokeDo.json();
    assert.equal(revokeBody.bonusGiftRevoked, true);
    assert.equal(revokeBody.bonusGiftCode, bonusCode);

    const redeemAfter = await postJson(env, "/v1/gifts/redeem", {
      installId: "dev_patron_friend2",
      code: bonusCode,
    }, "12.5.7.2");
    assert.equal(redeemAfter.status, 409);
    assert.equal((await redeemAfter.json()).error, "gift_code_revoked");
  });

  test("V4 migration preserves admin partner overrides, avoids V2 downgrade, and validates Ko-fi URLs", () => {
    assert.equal(normalizeKofiUrl("https://ko-fi.com/dr_mohammed_hamed"), "https://ko-fi.com/dr_mohammed_hamed");
    assert.equal(normalizeKofiUrl("javascript:alert(1)"), null);
    assert.equal(normalizeKofiUrl("http://ko-fi.com/test"), null);
    assert.equal(normalizeKofiUrl("https://user:pass@ko-fi.com/test"), null);
    assert.equal(normalizeKofiUrl("https://evil.example/dr_mohammed_hamed"), null);

    const v3AdminCustomized = {
      schemaVersion: 3,
      supportTelegramUrl: "https://t.me/hisn_org",
      plans: [
        { id: "partner_500", durationDays: 90, priceEgp: 550, enabled: false },
        { id: "partner_1000", durationDays: 90, priceEgp: 1000, enabled: true },
        { id: "partner_custom", durationDays: 90, priceEgp: 500, enabled: true, allowCustomAmount: true },
      ],
      channels: [{ id: "instapay_eg", type: "INSTAPAY", enabled: true, displayValue: "a@instapay" }],
    };
    const migrated = migrateConfigToV4(v3AdminCustomized);
    assert.equal(migrated.migrated, true);
    assert.equal(migrated.config.schemaVersion, 4);
    assert.equal(migrated.config.plans.find((p) => p.id === "partner_500").enabled, false);
    assert.equal(migrated.config.plans.find((p) => p.id === "partner_500").priceEgp, 550);
    assert.equal(migrated.config.plans.find((p) => p.id === "partner_500").durationDays, 365);

    const v4MissingSupport = {
      schemaVersion: 4,
      supportTelegramUrl: "",
      plans: [{ id: "partner_500", durationDays: 365, priceEgp: 777, enabled: true }],
      channels: [{ id: "kofi_intl", type: "OTHER", enabled: true, displayValue: "ko-fi.com/custom" }],
    };
    const repaired = migrateConfigToV4(v4MissingSupport);
    assert.equal(repaired.config.schemaVersion, 4);
    assert.equal(repaired.config.supportTelegramUrl, "https://t.me/hisn_org");
    assert.equal(repaired.config.plans.find((p) => p.id === "partner_500").priceEgp, 777);
  });

  test("Telegram copy_text buttons, HTML tap-to-copy escaping, licenseId display, and bidi-safe lines", async () => {
    const { env } = createTestEnv();
    const adminChat = Number(env.TELEGRAM_ADMIN_CHAT_ID);
    const clickBtn = (data, id = "cq_copy", messageId = 90, extraMessage = {}) =>
      postTg(env, {
        callback_query: {
          id,
          from: { id: adminChat },
          message: { chat: { id: adminChat }, message_id: messageId, ...extraMessage },
          data,
        },
      });
    const sendAdminText = (text) =>
      postTg(env, { message: { chat: { id: adminChat }, from: { id: adminChat }, text } });

    // 1. New request escapes HTML in senderRef, uses parse_mode HTML, and adds copy_text button for installId
    tgCalls.length = 0;
    const reqRes = await postJson(env, "/v1/requests", {
      installId: "dev_html_copy_00001",
      planId: "monthly_60",
      channelId: "instapay_eg",
      senderRef: "<b>Alice</b>",
      giftMode: "SELF",
    }, "14.0.0.1");
    assert.equal(reqRes.status, 201);
    const selfReqId = (await reqRes.json()).request.requestId;
    const reqSend = JSON.parse(tgCalls.find((c) => c.url.endsWith("/sendMessage")).body);
    assert.equal(reqSend.parse_mode, "HTML");
    assert.ok(reqSend.text.includes("<code>&lt;b&gt;Alice&lt;/b&gt;</code>"));
    assert.ok(reqSend.text.includes(`<code>${selfReqId}</code>`));
    assert.ok(reqSend.text.includes("<code>dev_html_copy_00001</code>"));
    const flatReqBtns = reqSend.reply_markup.inline_keyboard.flat();
    assert.ok(flatReqBtns.some((b) => b.copy_text?.text === "dev_html_copy_00001"));

    // 2. SELF approval displays licenseId in its own line with <code>
    tgCalls.length = 0;
    await clickBtn(`apr:${selfReqId}:30`, "cq_self_apr");
    const selfEdit = JSON.parse(tgCalls.find((c) => c.url.endsWith("/editMessageText")).body);
    assert.equal(selfEdit.parse_mode, "HTML");
    assert.match(selfEdit.text, /• كود الاشتراك: <code>lic_[A-Za-z0-9]+<\/code>/);
    assert.ok(selfEdit.text.includes(`• الطلب: <code>${selfReqId}</code>`));
    assert.deepEqual(selfEdit.reply_markup.inline_keyboard, []);

    // 3. gift_new:30 and /grant 30 return HTML code + copy_text button for exact gift code
    tgCalls.length = 0;
    await clickBtn("gift_new:30", "cq_gift_copy");
    const giftBtnEdit = JSON.parse(tgCalls.find((c) => c.url.endsWith("/editMessageText")).body);
    assert.equal(giftBtnEdit.parse_mode, "HTML");
    const giftBtnCode = giftBtnEdit.reply_markup.inline_keyboard.flat().find((b) => b.copy_text)?.copy_text?.text;
    assert.match(giftBtnCode, /^GIFT-[A-Z0-9]{4}-[A-Z0-9]{4}$/);
    assert.ok(giftBtnEdit.text.includes(`<code>${giftBtnCode}</code>`));

    tgCalls.length = 0;
    await sendAdminText("/grant 30");
    const grantCodeMsg = JSON.parse(tgCalls.find((c) => c.url.endsWith("/sendMessage")).body);
    assert.equal(grantCodeMsg.parse_mode, "HTML");
    const grantGiftCode = grantCodeMsg.reply_markup.inline_keyboard.flat().find((b) => b.copy_text)?.copy_text?.text;
    assert.match(grantGiftCode, /^GIFT-[A-Z0-9]{4}-[A-Z0-9]{4}$/);
    assert.ok(grantCodeMsg.text.includes(`<code>${grantGiftCode}</code>`));

    // Direct /grant includes licenseId
    tgCalls.length = 0;
    await sendAdminText("/grant 30 dev_grant_lic_00001");
    const grantDirectMsg = JSON.parse(tgCalls.find((c) => c.url.endsWith("/sendMessage")).body);
    assert.equal(grantDirectMsg.parse_mode, "HTML");
    assert.ok(grantDirectMsg.text.includes("<code>dev_grant_lic_00001</code>"));
    assert.match(grantDirectMsg.text, /• كود الاشتراك: <code>lic_[A-Za-z0-9]+<\/code>/);

    // 4. DIRECT_CODE photo approval keeps copy_text button on editMessageCaption
    const dirRes = await postJson(env, "/v1/requests", {
      installId: "dev_dir_photo_00001",
      planId: "monthly_60",
      channelId: "instapay_eg",
      senderRef: "donor@instapay",
      giftMode: "DIRECT_CODE",
    }, "14.0.0.2");
    const dirReqId = (await dirRes.json()).request.requestId;
    tgCalls.length = 0;
    await clickBtn(`apr:${dirReqId}:30`, "cq_dir_cap", 95, { photo: [{ file_id: "x" }], caption: "req" });
    const dirCapEdit = JSON.parse(tgCalls.find((c) => c.url.endsWith("/editMessageCaption")).body);
    assert.equal(dirCapEdit.parse_mode, "HTML");
    const dirCode = dirCapEdit.reply_markup.inline_keyboard.flat().find((b) => b.copy_text)?.copy_text?.text;
    assert.match(dirCode, /^GIFT-[A-Z0-9]{4}-[A-Z0-9]{4}$/);
    assert.ok(dirCapEdit.caption.includes(`<code>${dirCode}</code>`));
    assert.ok(dirCapEdit.caption.includes(`\n• الطلب: <code>${dirReqId}</code>`));

    // 5. partner_1000 SELF approval shows BOTH licenseId and bonus gift copy_text button
    const patRes = await postJson(env, "/v1/requests", {
      installId: "dev_pat_copy_000001",
      planId: "partner_1000",
      channelId: "instapay_eg",
      senderRef: "patron@instapay",
      giftMode: "SELF",
    }, "14.0.0.3");
    const patReqId = (await patRes.json()).request.requestId;
    tgCalls.length = 0;
    await clickBtn(`apr:${patReqId}:365`, "cq_pat_apr");
    const patEdit = JSON.parse(tgCalls.find((c) => c.url.endsWith("/editMessageText")).body);
    assert.equal(patEdit.parse_mode, "HTML");
    assert.match(patEdit.text, /• كود الاشتراك: <code>lic_[A-Za-z0-9]+<\/code>/);
    const patCode = patEdit.reply_markup.inline_keyboard.flat().find((b) => b.copy_text)?.copy_text?.text;
    assert.match(patCode, /^GIFT-[A-Z0-9]{4}-[A-Z0-9]{4}$/);

    // 6. VAULT approval separates req_ and vlt_ onto dedicated lines (bidi-safe)
    const vltRes = await postJson(env, "/v1/requests", {
      installId: "dev_vlt_bidi_000001",
      planId: "partner_500",
      channelId: "instapay_eg",
      senderRef: "sadaqa@instapay",
      giftMode: "VAULT",
    }, "14.0.0.4");
    const vltReqId = (await vltRes.json()).request.requestId;
    tgCalls.length = 0;
    await clickBtn(`apr:${vltReqId}:365`, "cq_vlt_apr");
    const vltEdit = JSON.parse(tgCalls.find((c) => c.url.endsWith("/editMessageText")).body);
    assert.equal(vltEdit.parse_mode, "HTML");
    assert.match(vltEdit.text, new RegExp(`\\n• الطلب: <code>${vltReqId}</code>\\n🤝 المعرف: <code>vlt_[A-Za-z0-9]+</code>`));

    // 7. menu:active:0 and menu:channels use HTML <code> without adding copy_text buttons
    tgCalls.length = 0;
    await clickBtn("menu:active:0", "cq_act_html");
    const activeViewEdit = JSON.parse(tgCalls.find((c) => c.url.endsWith("/editMessageText")).body);
    assert.equal(activeViewEdit.parse_mode, "HTML");
    assert.match(activeViewEdit.text, /الكود: <code>lic_[A-Za-z0-9]+<\/code>/);
    assert.match(activeViewEdit.text, /الجهاز: <code>dev_html_copy_00001<\/code>/);
    assert.ok(!activeViewEdit.reply_markup.inline_keyboard.flat().some((b) => b.copy_text));

    tgCalls.length = 0;
    await clickBtn("menu:channels", "cq_ch_html");
    const chViewEdit = JSON.parse(tgCalls.find((c) => c.url.endsWith("/editMessageText")).body);
    assert.equal(chViewEdit.parse_mode, "HTML");
    assert.ok(chViewEdit.text.includes("البيانات: <code>mh22887565@instapay</code>"));
    assert.ok(!chViewEdit.reply_markup.inline_keyboard.flat().some((b) => b.copy_text));

    // 8. sendPhoto with very long note full of '<' stays <= 1024 chars with balanced HTML tags
    tgCalls.length = 0;
    const form = new FormData();
    form.append("installId", "dev_long_note_00001");
    form.append("planId", "monthly_60");
    form.append("channelId", "instapay_eg");
    form.append("senderRef", "<".repeat(140));
    form.append("note", "<".repeat(240));
    form.append("receipt", new Blob([makePngBytes()], { type: "image/png" }), "r.png");
    const longRes = await worker.fetch(
      new Request("https://plus.test/v1/requests", {
        method: "POST",
        headers: auth(env, { "CF-Connecting-IP": "14.0.0.5" }),
        body: form,
      }),
      env
    );
    assert.equal(longRes.status, 201);
    const photoCall = tgCalls.find((c) => c.url.endsWith("/sendPhoto"));
    assert.ok(photoCall && photoCall.body instanceof FormData);
    assert.equal(photoCall.body.get("parse_mode"), "HTML");
    const caption = String(photoCall.body.get("caption"));
    assert.ok(caption.length <= 1024, `caption too long: ${caption.length}`);
    assert.equal((caption.match(/<code>/g) || []).length, (caption.match(/<\/code>/g) || []).length);

    // 9. Emoji surrogate pairs in senderRef/note are never split on truncation
    tgCalls.length = 0;
    const emojiRes = await postJson(env, "/v1/requests", {
      installId: "dev_emoji_note_0001",
      planId: "monthly_60",
      channelId: "instapay_eg",
      senderRef: "🎉".repeat(80),
      note: "💪".repeat(130),
      giftMode: "SELF",
    }, "14.0.0.6");
    assert.equal(emojiRes.status, 201);
    const emojiSend = JSON.parse(tgCalls.find((c) => c.url.endsWith("/sendMessage")).body);
    assert.equal(emojiSend.parse_mode, "HTML");
    assert.ok(!/[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/.test(emojiSend.text));

    // 10. edit_channel stays valid HTML with escaped error text when /config fails
    tgCalls.length = 0;
    await clickBtn("ch_edit:wallet_eg", "cq_ch_err_edit");
    const origDoGet = env.PLUS_STORE_DO.get;
    const failingEnv = {
      ...env,
      PLUS_STORE_DO: {
        idFromName: (name) => env.PLUS_STORE_DO.idFromName(name),
        get: (id) => {
          const stub = origDoGet.call(env.PLUS_STORE_DO, id);
          return {
            fetch: async (url, init) => {
              if (String(url).endsWith("/config")) {
                return new Response(JSON.stringify({ ok: false, error: "<bad_cfg>" }), {
                  status: 500,
                  headers: { "Content-Type": "application/json" },
                });
              }
              return await stub.fetch(url, init);
            },
          };
        },
      },
    };
    tgCalls.length = 0;
    await postTg(failingEnv, {
      message: { chat: { id: adminChat }, from: { id: adminChat }, text: "01012345678" },
    });
    const chErrReply = JSON.parse(tgCalls.find((c) => c.url.endsWith("/sendMessage")).body);
    assert.equal(chErrReply.parse_mode, "HTML");
    assert.ok(chErrReply.text.includes("<code>01012345678</code>"));
    assert.ok(chErrReply.text.includes("&lt;bad_cfg&gt;"));
    assert.ok(!chErrReply.text.includes("<bad_cfg>"));

    // 11. sendPaymentRequestToAdmin enforces <= 1024 HTML caption even with oversized channelId
    const { sendPaymentRequestToAdmin } = await import("../src/telegram_admin.js");
    tgCalls.length = 0;
    await sendPaymentRequestToAdmin(
      env,
      {
        requestId: "req_cap_overflow_01",
        giftMode: "SELF",
        planId: "partner_1000",
        amountEgp: 1000,
        channelId: "<x>".repeat(400),
        senderRef: "alice@instapay",
        installId: "dev_cap_overflow_01",
        note: "note " + "🎉".repeat(120),
      },
      { bytes: makePngBytes(), mimeType: "image/png" }
    );
    const overflowPhoto = tgCalls.find((c) => c.url.endsWith("/sendPhoto"));
    const overflowCaption = String(overflowPhoto.body.get("caption"));
    assert.ok(overflowCaption.length <= 1024, `overflow caption too long: ${overflowCaption.length}`);
    assert.equal((overflowCaption.match(/<code>/g) || []).length, (overflowCaption.match(/<\/code>/g) || []).length);
    assert.ok(!/[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/.test(overflowCaption));
    assert.ok(!/&(?:[a-z]+)?$/i.test(overflowCaption.replace(/<\/code>$/, "")));
  });

  test("trial_start_grants_48h_signed_token_once_and_flips_trialEligible_false", async () => {
    const { env, rawPubB64 } = createTestEnv();
    const installId = "dev_trial_ok_0000001";

    const beforeStatus = await (await worker.fetch(
      new Request(`https://plus.test/v1/entitlement/status?installId=${installId}`, { headers: auth(env) }),
      env
    )).json();
    assert.equal(beforeStatus.trialEligible, true);

    const beforeStart = Date.now();
    const res = await postJson(env, "/v1/trial/start", { installId }, "20.0.0.1");
    assert.equal(res.status, 201);
    const body = await res.json();
    assert.equal(body.ok, true);
    assert.equal(body.trialEligible, false);
    assert.equal(body.license.planId, "trial_48h");
    const duration = body.license.expiresAtMs - body.license.issuedAtMs;
    assert.equal(duration, 48 * 3_600_000);
    assert.ok(body.license.issuedAtMs >= beforeStart - 1000);
    assert.equal((await verifyEntitlementToken(body.token, rawPubB64)).valid, true);

    const afterStatus = await (await worker.fetch(
      new Request(`https://plus.test/v1/entitlement/status?installId=${installId}`, { headers: auth(env) }),
      env
    )).json();
    assert.equal(afterStatus.active, true);
    assert.equal(afterStatus.planId, "trial_48h");
    assert.equal(afterStatus.trialEligible, false);
  });

  test("trial_start_rejects_second_attempt_with_409_trial_already_used", async () => {
    const { env, sql } = createTestEnv();
    const installId = "dev_trial_dup_000001";

    const first = await postJson(env, "/v1/trial/start", { installId }, "20.0.0.2");
    assert.equal(first.status, 201);

    // Expire the trial license so the user is no longer active
    sql.exec("UPDATE licenses SET expires_at_ms = ? WHERE install_id = ?", Date.now() - 1000, installId);

    const second = await postJson(env, "/v1/trial/start", { installId }, "20.0.0.2");
    assert.equal(second.status, 409);
    assert.equal((await second.json()).error, "trial_already_used");

    const status = await (await worker.fetch(
      new Request(`https://plus.test/v1/entitlement/status?installId=${installId}`, { headers: auth(env) }),
      env
    )).json();
    assert.equal(status.active, false);
    assert.equal(status.trialEligible, false);
  });

  test("trial_start_rejects_users_with_prior_paid_license", async () => {
    const { env, sql } = createTestEnv();
    const installId = "dev_trial_paid_00001";
    const now = Date.now();
    sql.exec(
      "INSERT INTO licenses (license_id, install_id, plan_id, tier, issued_at_ms, expires_at_ms, epoch, status) VALUES (?, ?, ?, 'plus', ?, ?, 1, 'ACTIVE')",
      "lic_prior_paid_1",
      installId,
      "monthly_60",
      now - 40 * 86_400_000,
      now - 10 * 86_400_000
    );

    const status = await (await worker.fetch(
      new Request(`https://plus.test/v1/entitlement/status?installId=${installId}`, { headers: auth(env) }),
      env
    )).json();
    assert.equal(status.trialEligible, false);

    const res = await postJson(env, "/v1/trial/start", { installId }, "20.0.0.3");
    assert.equal(res.status, 409);
    assert.equal((await res.json()).error, "trial_ineligible");
  });

  test("request_create_grants_12h_provisional_token_on_first_self_request", async () => {
    const { env, rawPubB64 } = createTestEnv();
    const installId = "dev_instant_00000001";
    const res = await postJson(env, "/v1/requests", {
      installId,
      planId: "monthly_60",
      channelId: "instapay_eg",
      senderRef: "1234",
      giftMode: "SELF",
    }, "21.0.0.1");
    assert.equal(res.status, 201);
    const body = await res.json();
    assert.equal(body.instantActivationGranted, true);
    assert.ok(body.provisionalLicense);
    assert.equal(body.provisionalLicense.planId, "pending_12h");
    assert.equal(body.provisionalLicense.expiresAtMs - body.provisionalLicense.issuedAtMs, 12 * 3_600_000);
    assert.ok(body.provisionalToken);
    assert.equal((await verifyEntitlementToken(body.provisionalToken, rawPubB64)).valid, true);

    // Excluded from /admin/active paid subscribers list
    const adminActive = await (await env.PLUS_STORE_DO.get(env.PLUS_STORE_DO.idFromName("global")).fetch("https://plus-store/admin/active")).json();
    assert.equal(adminActive.totalCount, 0);
  });

  test("request_create_enforces_7_day_cooldown_for_instant_activation", async () => {
    const { env } = createTestEnv();
    const installId = "dev_cooldown_0000001";
    const r1 = await (await postJson(env, "/v1/requests", {
      installId,
      planId: "monthly_60",
      channelId: "instapay_eg",
      senderRef: "1111",
      giftMode: "SELF",
    }, "21.0.0.2")).json();
    assert.equal(r1.instantActivationGranted, true);

    // Reject first request so user can submit a second one inside 7 days
    await postTg(env, {
      callback_query: {
        id: "cq_rej_cool",
        from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
        data: `rej:${r1.request.requestId}`,
        message: { message_id: 11, chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "req" },
      },
    });

    const r2 = await (await postJson(env, "/v1/requests", {
      installId,
      planId: "monthly_60",
      channelId: "instapay_eg",
      senderRef: "2222",
      giftMode: "SELF",
    }, "21.0.0.2")).json();
    assert.equal(r2.instantActivationGranted, false);
    assert.equal(r2.provisionalLicense, null);
    assert.equal(r2.provisionalToken, null);
  });

  test("request_reject_immediately_revokes_12h_provisional_license", async () => {
    const { env } = createTestEnv();
    const installId = "dev_reject_prv_00001";
    const created = await (await postJson(env, "/v1/requests", {
      installId,
      planId: "quarterly_150",
      channelId: "instapay_eg",
      senderRef: "3333",
      giftMode: "SELF",
    }, "21.0.0.3")).json();
    assert.equal(created.instantActivationGranted, true);

    const statusBefore = await (await worker.fetch(
      new Request(`https://plus.test/v1/entitlement/status?installId=${installId}`, { headers: auth(env) }),
      env
    )).json();
    assert.equal(statusBefore.active, true);
    assert.equal(statusBefore.planId, "pending_12h");

    await postTg(env, {
      callback_query: {
        id: "cq_rej_prv",
        from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
        data: `rej:${created.request.requestId}`,
        message: { message_id: 12, chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "req" },
      },
    });

    const statusAfter = await (await worker.fetch(
      new Request(`https://plus.test/v1/entitlement/status?installId=${installId}`, { headers: auth(env) }),
      env
    )).json();
    assert.equal(statusAfter.active, false);
    assert.equal(statusAfter.token, null);
  });

  test("request_approve_replaces_12h_provisional_license_with_full_plan_duration", async () => {
    const { env } = createTestEnv();
    const installId = "dev_approve_prv_0001";
    const beforeMs = Date.now();
    const created = await (await postJson(env, "/v1/requests", {
      installId,
      planId: "quarterly_150",
      channelId: "instapay_eg",
      senderRef: "4444",
      giftMode: "SELF",
    }, "21.0.0.4")).json();
    assert.equal(created.instantActivationGranted, true);

    await approveCb(env, created.request.requestId, 90, "cq_apr_prv");

    const status = await (await worker.fetch(
      new Request(`https://plus.test/v1/entitlement/status?installId=${installId}`, { headers: auth(env) }),
      env
    )).json();
    assert.equal(status.active, true);
    assert.equal(status.planId, "quarterly_150");
    const expectedMinMs = beforeMs + 90 * 86_400_000 - 5000;
    const expectedMaxMs = Date.now() + 90 * 86_400_000 + 5000;
    assert.ok(status.expiresAtMs >= expectedMinMs && status.expiresAtMs <= expectedMaxMs,
      `expected ~90d without stacking 12h provisional, got diff=${(status.expiresAtMs - beforeMs) / 3_600_000}h`);
  });

  test("Regression: rejected pending_12h uses CANCELLED and does not ban Gift Vault; /v1/requests fails fast on missing signing key", async () => {
    const { env, sql } = createTestEnv();
    const installId = "dev_vault_after_rej1";

    // Missing signing key fails fast before creating any request
    const noKeyEnv = { ...env, HISN_PLUS_PRIVATE_KEY_PKCS8: "" };
    const noKeyRes = await postJson(noKeyEnv, "/v1/requests", {
      installId,
      planId: "monthly_60",
      channelId: "instapay_eg",
      senderRef: "9999",
      giftMode: "SELF",
    }, "21.0.0.9");
    assert.equal(noKeyRes.status, 500);
    assert.equal((await noKeyRes.json()).error, "signing_key_missing");

    // Backdate device first seen and seed an unclaimed gift vault slot
    sql.exec("INSERT INTO device_first_seen (install_id, first_seen_at_ms) VALUES (?, ?)", installId, Date.now() - 10 * 86_400_000);
    sql.exec(
      "INSERT INTO gift_vault (vault_id, plan_id, duration_days, source_request_id, created_at_ms) VALUES (?, ?, ?, ?, ?)",
      "vlt_test_1",
      "monthly_60",
      30,
      "req_donor_1",
      Date.now() - 86_400_000
    );

    const created = await (await postJson(env, "/v1/requests", {
      installId,
      planId: "monthly_60",
      channelId: "instapay_eg",
      senderRef: "8888",
      giftMode: "SELF",
    }, "21.0.0.9")).json();
    assert.equal(created.instantActivationGranted, true);

    await postTg(env, {
      callback_query: {
        id: "cq_rej_vault",
        from: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) },
        data: `rej:${created.request.requestId}`,
        message: { message_id: 19, chat: { id: Number(env.TELEGRAM_ADMIN_CHAT_ID) }, text: "req" },
      },
    });

    const status = await (await worker.fetch(
      new Request(`https://plus.test/v1/entitlement/status?installId=${installId}`, { headers: auth(env) }),
      env
    )).json();
    assert.equal(status.active, false);
    assert.equal(status.giftVaultAvailable, true);
  });

  test("Regression: trial_48h 409 returns localized message and /admin/stats excludes trial/pending_12h", async () => {
    const { env } = createTestEnv();
    const installId = "dev_trial_stats_0001";
    const t1 = await postJson(env, "/v1/trial/start", { installId }, "21.0.0.10");
    assert.equal(t1.status, 201);
    const t2 = await postJson(env, "/v1/trial/start", { installId }, "21.0.0.10");
    assert.equal(t2.status, 409);
    const t2Body = await t2.json();
    assert.ok(t2Body.messageAr && t2Body.messageEn);

    const stats = await (await env.PLUS_STORE_DO.get(env.PLUS_STORE_DO.idFromName("global")).fetch("https://plus-store/admin/stats")).json();
    assert.equal(stats.activeLicenses, 0);
  });
});
