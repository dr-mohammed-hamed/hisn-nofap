# Hisn Plus Worker (`hisn-plus-worker`)

Zero-dependency Cloudflare Worker backing **Hisn Plus** (Egypt cloud payment config, in-app payment confirmation with zero-storage receipt forwarding to Telegram, Ed25519-signed entitlements, Gift Codes, Gift Vault, and Telegram Admin Bot).

## Quick Setup / الإعداد السريع

1. Generate Ed25519 key pair:
   ```bash
   node scripts/generate_keys.mjs
   ```
2. Set Worker secrets via Wrangler:
   ```bash
   npx wrangler secret put HISN_CLIENT_KEY
   npx wrangler secret put HISN_PLUS_PRIVATE_KEY_PKCS8
   npx wrangler secret put HISN_PLUS_PUBLIC_KEY_B64
   npx wrangler secret put TELEGRAM_BOT_TOKEN
   npx wrangler secret put TELEGRAM_ADMIN_CHAT_ID
   npx wrangler secret put TELEGRAM_WEBHOOK_SECRET
   ```
3. Run tests locally:
   ```bash
   node --test
   ```
4. Deploy:
   ```bash
   npx wrangler deploy
   ```
5. Register Telegram webhook (replace placeholders):
   ```bash
   curl -X POST "https://api.telegram.org/bot<TELEGRAM_BOT_TOKEN>/setWebhook" \
     -d "url=https://<YOUR_WORKER_URL>/v1/telegram/webhook" \
     -d "secret_token=<TELEGRAM_WEBHOOK_SECRET>"
   ```

## API Endpoints

- `GET /health` — health check (public).
- `GET /v1/config` — signed `plus_config.json` (`X-Plus-Signature: <base64>`).
- `GET /v1/entitlement/status?installId=...&doAgeDays=...` — active license + signed Ed25519 `token`, latest request, and `giftVaultAvailable`.
- `POST /v1/requests` — submit payment confirmation (`application/json` <= 16 KB or `multipart/form-data` <= 2.5 MB with optional `receipt` JPEG/PNG/WebP forwarded directly to Telegram without storage).
- `POST /v1/gifts/redeem` — redeem a `GIFT-XXXX-XXXX` code.
- `POST /v1/gifts/vault/claim` — claim an unclaimed Gift Vault seat (`doAgeDays >= 7`, non-Plus, one-time).
- `POST /v1/telegram/webhook` — Telegram Admin Bot webhook (verified via `X-Telegram-Bot-Api-Secret-Token` and strict admin `chat_id`/`from_id`).

## Telegram Admin Commands / أوامر الإدارة

| Command | Description |
| --- | --- |
| `/pending` | عرض الطلبات المعلقة |
| `/stats` | عرض الإحصائيات السريعة |
| `/meter <percent> [supporters]` | تحديث عداد الشفافية الشهري |
| `/channels` | عرض قنوات الدفع وحالتها |
| `/setchannel <id> <displayValue> [actionUrl]` | تحديث أو إضافة قناة دفع وتفعيلها |
| `/togglechannel <id> <on\|off>` | تفعيل أو إيقاف قناة دفع |
| `/grant <days> [installId]` | تفعيل جهاز مباشرةً أو إصدار كود هدية عند حذف `installId` |
| `/active` | عرض أحدث الاشتراكات النشطة حالياً (حتى 25 اشتراكاً مع الإجمالي) |
| `/revoke <installId\|requestId\|licenseId>` | إلغاء اشتراك مباشر نشط (يسري على الجهاز عند أول مزامنة تالية) |
