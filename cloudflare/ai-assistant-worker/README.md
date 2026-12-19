# Hisn AI Assistant Worker (`hisn-ai-assistant-worker`)

Cloudflare Worker backend for the **Hisn (حِصْن)** in-app AI Assistant (**الخادم / AI**), upgraded to a **Paid-First + Free Emergency Fallback** architecture:

- Bundled Knowledge Base **v2** (`src/kb_bundle.js` generated from `kb/*.md`) kept 100% immutable in the `system` prefix for Prompt Caching.
- Kill-switch (`AI_ENABLED` env var + live `RATE_LIMIT_KV` override).
- Constant-time `X-Hisn-Client-Key` auth for `/v1/chat` & `/v1/status`, plus separate `X-Hisn-Admin-Key` auth for `/v1/admin/metrics` (returns `404` if `HISN_ADMIN_KEY` is not configured).
- Rate limiting via Cloudflare KV (`RATE_LIMIT_KV`): `6/min`, `20/day` per device, `10000/day` global, plus `PAID_DAILY_CAP = 300` (with automatic silent fallback to free `gemini-2.5-flash` when the paid cap is reached or `PAID_FALLBACK_ENABLED = false`).
- Input sanitization (`<= 2000` chars, `<user_message>` wrapping), `mode` / `preferences` support, and output scrubbing (URL allowlist, ADB/bypass command redaction, 14-tag `[[ACTION:...]]` allowlist capped at 2).
- Economic inline memory updates (`[[MEMORY_UPDATE]]...[[/MEMORY_UPDATE]]`): requested **only** when `history.length >= 6` (injected in the dynamic user turn, never inside `KB_SYSTEM_PREFIX`), strictly validated against Android's 4 categories (`TRIGGER`, `HABIT`, `PREFERENCE`, `DEVICE_NOTE`), always stripped from `reply`, and fail-safe on malformed/truncated JSON.
- Zero-log aggregate daily metrics stored in a single KV key per UTC day (`metrics:daily:<YYYY-MM-DD>`, TTL `14 days`) via `ctx.waitUntil(...)` — never stores message text, summaries, notes, `installId`, `sessionId`, or IP.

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
```

### Endpoints
- `GET /v1/status` (`X-Hisn-Client-Key`): operational status, `dailyLimit`, `remainingToday`, `paidFallback`, and active `providers`.
- `POST /v1/chat` (`X-Hisn-Client-Key`): chat completion returning `{ ok, reply, actions, provider, remainingToday, updatedSummary?, suggestedMemoryNotes? }`.
- `GET /v1/admin/metrics?days=7` (`X-Hisn-Admin-Key`): aggregate zero-log daily metrics (token totals, cache hits, reasoning tokens, cost USD, failovers, memory update stats).
