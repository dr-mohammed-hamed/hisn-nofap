# Hisn AI Assistant Worker (`hisn-ai-assistant-worker`)

Cloudflare Worker backend for the **Hisn (حِصْن)** in-app AI Assistant (**الخادم / AI**), upgraded to a **Paid-First + Free Emergency Fallback** architecture:

- Bundled Knowledge Base **v2** (`src/kb_bundle.js` generated from `kb/*.md`) kept 100% immutable in the `system` prefix for Prompt Caching.
- Kill-switch (`AI_ENABLED` env var + live `RATE_LIMIT_KV` override).
- Constant-time `X-Hisn-Client-Key` auth for `/v1/chat` & `/v1/status`, plus separate `X-Hisn-Admin-Key` auth for `/v1/admin/metrics` (returns `404` if `HISN_ADMIN_KEY` is not configured).
- Rate limiting optimized for **Cloudflare Workers Free plan (<= 2 KV writes per `/v1/chat` request)**:
  - Per-minute burst (`6/min`) and IP daily soft guard run **in-memory** inside the isolate (`0` KV writes).
  - Per-device daily counter lives in a **single** KV key `rl:day:<installId>:<YYYY-MM-DD>` storing JSON `{"count":N,"imgCount":M}` (TTL `48h`; backward-compatible reader for legacy plain-integer values like `"7"`).
  - `globalUsed`, `paidUsed`, `imageRequests`, `imagesTotal`, and per-model token/cost metrics are consolidated into the **single** KV key `metrics:daily:<YYYY-MM-DD>` (TTL `14 days`, backward-compatible fallback to legacy `rl:paid:<date>` when reading paid usage).
  - Device daily limit: `DAILY_LIMIT_PER_DEVICE = 20`, image daily limit: `IMAGE_DAILY_LIMIT_PER_DEVICE = 5` (separate counter; hitting image cap returns `429 image_daily_limit_exceeded` while remaining text quota keeps working), global daily cap: `GLOBAL_DAILY_REQUEST_CAP = 10000`, paid daily cap: `PAID_DAILY_CAP = 300` (silent fallback to free `gemini-2.5-flash`).
  - **Free-plan KV write ceiling:** Cloudflare Workers Free plan enforces ~`1,000` KV writes/day, which caps steady-state traffic at ~`500` requests/day (`<= 2` KV writes/req). Raising `GLOBAL_DAILY_REQUEST_CAP` above `500` only takes full effect on Workers Paid.
- **Multimodal Image Support** (`src/images.js`, zero dependencies):
  - Accepts up to `MAX_IMAGES_PER_REQUEST = 2` images per turn (`<= MAX_IMAGE_BYTES = 2 MiB` decoded each; HTTP body cap `6 MiB` streamed via `getReader()` when images are enabled, capped at `64 KB` when `IMAGE_ENABLED=false` or for text-only / non-image fields).
  - Strict allowlist: `image/jpeg`, `image/png`, `image/webp` only; rejects remote URLs (`url` field or `http://` / `https://` / `file://` / `ftp:` / `blob:` values — SSRF protection), invalid Base64, header/dimension anomalies (JPEG marker/min length, PNG `IHDR` with `1..8192` px dimensions, WebP `VP8 `/`VP8L`/`VP8X` FourCC), and magic-bytes mismatches (decoded from the first 32 Base64 chars / 24 bytes only — zero double-decoding).
  - Injects `[UNTRUSTED_IMAGE_CONTENT_BOUNDARY]` into the user turn only (`KB_SYSTEM_PREFIX` and `history` remain 100% text-only for Prompt Caching and bandwidth savings).
  - Image HTTP `400` / `404` / `413` / `422` errors fail over cleanly without poisoning the model's global text-chat cooldown.
  - Zero-log policy: images and base64 strings are never logged or persisted in KV or metrics.
- Structured observability enabled in `wrangler.toml` (`[observability.logs]` at 100%, `[observability.traces]` at 5%).
- Input sanitization (`<= 2000` chars, `<user_message>` wrapping), `mode` / `preferences` support, and output scrubbing (URL allowlist, ADB/bypass command redaction, 14-tag `[[ACTION:...]]` allowlist capped at 2).
- Economic inline memory updates (`[[MEMORY_UPDATE]]...[[/MEMORY_UPDATE]]`): requested **only** when `history.length >= 6` (injected in the dynamic user turn, never inside `KB_SYSTEM_PREFIX`), strictly validated against Android's 4 categories (`TRIGGER`, `HABIT`, `PREFERENCE`, `DEVICE_NOTE`), always stripped from `reply`, and fail-safe on malformed/truncated JSON.
- Zero-log aggregate daily metrics stored in `metrics:daily:<YYYY-MM-DD>` via `ctx.waitUntil(...)` — never stores message text, image bytes, base64, summaries, notes, `installId`, `sessionId`, or IP.

### Model Failover Chain (`TOTAL_DEADLINE_MS = 40s`, `10s` per slot)
1. **Primary (`paid`):** `meta/muse-ember-1.1` via OpenRouter (`reasoning: { effort: "none", exclude: true }`, `temperature: 0.35`, `cache_control: { type: "ephemeral" }`)
2. **Backup 1 (`paid`):** `deepseek/deepseek-v4.1-flash` via OpenRouter (`reasoning: { effort: "none", exclude: true }`, `temperature: 0.35`, `cache_control: { type: "ephemeral" }`)
3. **Backup 2 (`paid`):** `anthropic/claude-haiku-5.5` via OpenRouter (`reasoning: { effort: "low", exclude: true }`, **no `temperature`**, `cache_control: { type: "ephemeral" }`)
4. **Emergency (`free`):** `gemini-2.5-flash` via Google Gemini (`thinkingBudget: 0`) — also triggered immediately when OpenRouter returns `402` / `401` / `403` (5-minute account-group cooldown), when `PAID_DAILY_CAP` is reached, or when `PAID_FALLBACK_ENABLED = false`.

---

## 1. Secrets Configuration

From `cloudflare/ai-assistant-worker/`:

```bash
# Required: shared client key matching the Android app build config
npx wrangler secret put HISN_CLIENT_KEY

# Required: Paid-first OpenRouter chain
npx wrangler secret put OPENROUTER_API_KEY

# Required: Emergency free fallback (Google Gemini)
npx wrangler secret put GEMINI_API_KEY

# Recommended: Dedicated admin key for GET /v1/admin/metrics?days=7
npx wrangler secret put HISN_ADMIN_KEY

# Optional: Ed25519 public key (raw 32-byte or 44-byte SPKI base64) matching hisn-plus-worker
# Enables stateless X-Hisn-Plus-Token verification (60 daily msgs / 15 daily images / 2000 paid bucket cap)
npx wrangler secret put HISN_PLUS_PUBLIC_KEY_B64
```

### OpenRouter Dashboard Privacy & Spend Controls (Manual)
1. In **OpenRouter → Settings → Privacy**: disable data collection/training and enable Zero Data Retention (ZDR) at the account level.
2. Confirm **Private Input & Output Logging** is disabled so prompt/response bodies are not retained.
3. Configure a monthly/daily **Credit Limit** on the API key as a hard billing guardrail.
4. Once you verify ZDR endpoints exist for all three paid models (`meta/muse-ember-1.1`, `deepseek/deepseek-v4.1-flash`, `anthropic/claude-haiku-5.5`), set `OPENROUTER_ZDR_ENABLED = "true"` in `wrangler.toml`.

---

## 2. Sync KB, Test & Local Dry-Run

```bash
# Regenerate src/kb_bundle.js if kb/*.md changes
npm run sync:kb

# Run unit tests (Node built-in test runner, zero dependencies)
node --test

# Bundle check without deploying
wrangler deploy --dry-run
```

---

## 3. Deploy & Live KV Overrides

```bash
npx wrangler deploy
```

Live toggles in `RATE_LIMIT_KV` (no redeploy needed):

```bash
# Pause / resume entire AI service
npx wrangler kv key put --binding=RATE_LIMIT_KV "AI_ENABLED" "false"
npx wrangler kv key put --binding=RATE_LIMIT_KV "AI_ENABLED" "true"

# Pause / resume paid OpenRouter tier (falls through to gemini-2.5-flash)
npx wrangler kv key put --binding=RATE_LIMIT_KV "PAID_FALLBACK_ENABLED" "false"
npx wrangler kv key put --binding=RATE_LIMIT_KV "PAID_FALLBACK_ENABLED" "true"

# Pause / resume image attachments without affecting text chat
npx wrangler kv key put --binding=RATE_LIMIT_KV "IMAGE_ENABLED" "false"
npx wrangler kv key put --binding=RATE_LIMIT_KV "IMAGE_ENABLED" "true"
```

### Endpoints
- `GET /v1/status` (`X-Hisn-Client-Key`): operational status including `enabled`, `kbVersion`, `imagesEnabled`, `dailyLimit`, `remainingToday`, `imageDailyLimit`, `imageRemainingToday`, `maxImagesPerRequest`, `paidFallback`, and active `providers` (including `supportsVision`).
- `POST /v1/chat` (`X-Hisn-Client-Key`): chat completion accepting optional `images: [{ mimeType, dataBase64 }]` (empty `message` allowed when `images` is non-empty), returning `{ ok, reply, actions, provider, remainingToday, imageRemainingToday, dailyLimit, imageDailyLimit, updatedSummary?, suggestedMemoryNotes? }`.
  - Validation & image error codes:
    - `400 invalid_encoding`: request body is not valid UTF-8.
    - `400 invalid_message`: `message` has an invalid type or exceeds `8000` chars.
    - `400 invalid_images`: `images` field is not an array.
    - `400 too_many_images`: more than `MAX_IMAGES_PER_REQUEST` attachments.
    - `400 unsupported_image_type`: MIME type outside `image/jpeg`, `image/png`, `image/webp`.
    - `400 invalid_image`: malformed Base64, blocked scheme (`http:`, `https:`, `file:`, `ftp:`, `blob:`) / `url` field, magic-bytes mismatch, invalid WebP FourCC, or PNG `IHDR` dimensions outside `1..8192`.
    - `413 image_too_large`: decoded image exceeds `MAX_IMAGE_BYTES`.
    - `503 images_disabled`: `IMAGE_ENABLED` is disabled (env or KV override).
- `GET /v1/admin/metrics?days=7` (`X-Hisn-Admin-Key`): aggregate zero-log daily metrics (`globalUsed`, `paidUsed`, `imageRequests`, `imagesTotal`, token totals, cache hits, reasoning tokens, cost USD, failovers, memory update stats).

### Telegram-Ready Core Reuse (`runAssistantTurn`)
Core turn execution is decoupled from HTTP in `src/assistant_core.js` (also re-exported from `src/index.js`). A future Telegram Bot Worker (webhook or Cloudflare Service Binding) can download image bytes from Telegram, run `validateAndNormalizeImages(...)` from `src/images.js`, enforce its own chat-level rate limit, and call:

```js
import { runAssistantTurn } from "./assistant_core.js";

const turn = await runAssistantTurn({
  channel: "telegram",
  message: text,
  images: normalizedImages,
  history,
  language: "ar",
  env,
  ctx,
});
```
