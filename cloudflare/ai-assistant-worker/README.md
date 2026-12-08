# Hisn AI Assistant Worker (`hisn-ai-assistant-worker`)

Cloudflare Worker backend for the **Hisn (حِصْن)** in-app AI Assistant (**الخادم / AI**), featuring:
- Bundled Knowledge Base **v2** (`src/kb_bundle.js` generated from `kb/*.md`) as a static deterministic prefix for Gemini Implicit Context Caching.
- Kill-switch (`AI_ENABLED` env var + live `RATE_LIMIT_KV` override).
- Constant-time `X-Hisn-Client-Key` authentication & zero-log privacy policy (user messages, `deviceContext`, and AI replies are never logged).
- Per-device (`6/min`, `50/day`) and global (`10000/day`) rate limiting via Cloudflare KV (`RATE_LIMIT_KV`) with automatic in-memory fallback in local dev/tests.
- Input sanitization (`<= 2000` chars, `<user_message>` delimiter wrapping) & output scrubbing (URL allowlist, ADB/bypass command redaction, 14-tag `[[ACTION:...]]` allowlist capped at 2).
- Multi-provider routing: **Gemini** primary (`gemini-2.5-flash`) with automatic failover to **OpenAI-compatible** fallback on `429` / `5xx` / timeout.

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

# Optional: Override default Gemini model (defaults to gemini-2.5-flash)
npx wrangler secret put GEMINI_MODEL

# Optional: Automatic failover provider (OpenAI-compatible endpoint)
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

### Live Kill-Switch Toggle (No Redeploy Needed)

If `RATE_LIMIT_KV` is bound, pause or resume the AI service immediately:

```bash
# Pause
npx wrangler kv key put --binding=RATE_LIMIT_KV "AI_ENABLED" "false"

# Resume
npx wrangler kv key put --binding=RATE_LIMIT_KV "AI_ENABLED" "true"
```
