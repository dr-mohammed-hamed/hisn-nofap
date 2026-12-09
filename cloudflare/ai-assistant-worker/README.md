# Hisn AI Assistant Worker (`hisn-ai-assistant-worker`)

Cloudflare Worker backend for the **Hisn (حِصْن)** in-app AI Assistant (**الخادم / AI**), featuring:
- Bundled Knowledge Base **v2** (`src/kb_bundle.js` generated from `kb/*.md`) as a static deterministic prefix for Gemini Implicit Context Caching.
- Kill-switch (`AI_ENABLED` env var + live `RATE_LIMIT_KV` override).
- Constant-time `X-Hisn-Client-Key` authentication & zero-log privacy policy (user messages, `deviceContext`, and AI replies are never logged).
- Per-device (`6/min`, `50/day`) and global (`10000/day`) rate limiting via Cloudflare KV (`RATE_LIMIT_KV`) with automatic in-memory fallback in local dev/tests.
- Input sanitization (`<= 2000` chars, `<user_message>` delimiter wrapping) & output scrubbing (URL allowlist, ADB/bypass command redaction, 14-tag `[[ACTION:...]]` allowlist capped at 2).
- Multi-provider routing with automatic failover on `429` / `5xx` / timeout and an in-memory circuit breaker:
  1. **Tier 1 (Primary Free):** `gemini-3.1-flash-lite` (`thinkingLevel: "minimal"`)
  2. **Tier 2 (Backup Free):** `gemini-2.5-flash` (`thinkingBudget: 0`)
  3. **Tier 3 (OpenRouter Free):** `openrouter/free`
  4. **Tier 4 (OpenRouter Paid Fallback):** `meta/muse-ember` with Prompt Caching (`cache_control: { type: "ephemeral" }`) & `PAID_DAILY_CAP = 25` (KV-backed daily cap + live `PAID_FALLBACK_ENABLED` toggle)

---

## 1. Prerequisites & KV Setup

From `cloudflare/ai-assistant-worker/`:

```bash
# 1. Create the KV namespace for persistent rate limiting & live kill-switch
npx wrangler kv namespace create RATE_LIMIT_KV
```

Copy the returned `id` into `wrangler.toml` under `[[kv_namespaces]]` and uncomment the block.

---

## 2. Configure Secrets

Set all required secrets with `wrangler secret put`:

```bash
# Required: shared client key matching the Android app build config
npx wrangler secret put HISN_CLIENT_KEY

# Required: Primary provider (Google Gemini)
npx wrangler secret put GEMINI_API_KEY

# Optional: OpenRouter failover (Tier 3 free `openrouter/free` + Tier 4 paid `meta/muse-ember`)
npx wrangler secret put OPENROUTER_API_KEY

# Optional: Override default Gemini model (legacy single-tier fallback)
npx wrangler secret put GEMINI_MODEL

# Optional: Additional OpenAI-compatible fallback endpoint
npx wrangler secret put OPENAI_COMPAT_API_KEY
npx wrangler secret put OPENAI_COMPAT_BASE_URL
npx wrangler secret put OPENAI_COMPAT_MODEL
```

---

## 3. Sync KB & Run Tests

Whenever `kb/*.md` files are updated, regenerate `src/kb_bundle.js`:

```bash
npm run sync:kb
```

Run the unit test suite (uses Node's built-in `node:test`, zero external dependencies):

```bash
node --test
```

---

## 4. Deploy

```bash
npx wrangler deploy
```

### Live Kill-Switch & Paid Fallback Toggles (No Redeploy Needed)

If `RATE_LIMIT_KV` is bound, pause or resume the AI service or the paid fallback tier immediately:

```bash
# Pause AI service
npx wrangler kv key put --binding=RATE_LIMIT_KV "AI_ENABLED" "false"

# Resume AI service
npx wrangler kv key put --binding=RATE_LIMIT_KV "AI_ENABLED" "true"

# Disable paid OpenRouter fallback (meta/muse-ember)
npx wrangler kv key put --binding=RATE_LIMIT_KV "PAID_FALLBACK_ENABLED" "false"

# Enable paid OpenRouter fallback (meta/muse-ember)
npx wrangler kv key put --binding=RATE_LIMIT_KV "PAID_FALLBACK_ENABLED" "true"
```
