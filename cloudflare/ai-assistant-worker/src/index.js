import { KB_SYSTEM_PREFIX, KB_VERSION } from "./kb_bundle.js";
import {
  isAuthorizedClient,
  isAiEnabled,
  getRateLimitConfig,
  getRemainingToday,
  getPaidUsageStatus,
  checkAndIncrementRateLimits,
} from "./security.js";
import {
  sanitizeUserMessage,
  sanitizeHistory,
  sanitizeMemoryNotes,
  sanitizeRollingSummary,
  sanitizeDeviceContext,
  sanitizeMode,
  sanitizePreferences,
  scrubModelOutput,
} from "./guardrails.js";
import { routeChatCompletion, getConfiguredProvidersSummary } from "./providers/router.js";

const MAX_BODY_BYTES = 64 * 1024; // 64 KB

function jsonResponse(body, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...extraHeaders,
    },
  });
}

function logAnonymousMetric({ route, status, latencyMs, provider = null, errorCode = null }) {
  // ZERO-LOG POLICY: Never log user messages, history, memoryNotes, deviceContext, or AI replies.
  console.log(
    JSON.stringify({
      route,
      status,
      latencyMs,
      provider,
      errorCode,
    })
  );
}

function deduplicateTrailingUserMessage(history, cleanUserMessage) {
  if (!Array.isArray(history) || history.length === 0) return history;
  const last = history[history.length - 1];
  if (
    last?.role === "user" &&
    String(last.content || "").trim() === String(cleanUserMessage || "").trim()
  ) {
    return history.slice(0, -1);
  }
  return history;
}

function buildUserTurnPrompt({ rollingSummary, memoryNotes, deviceContext, language, mode, preferences, wrappedMessage }) {
  const sections = [];

  if (language === "en" || language === "ar") {
    sections.push(`[PREFERRED_LANGUAGE]\n${language}`);
  }

  if (mode && mode !== "chat") {
    sections.push(`[ASSISTANT_MODE]\n${mode}`);
  }

  if (preferences) {
    sections.push(`[RESPONSE_PREFERENCES]\n${JSON.stringify(preferences)}`);
  }

  if (rollingSummary) {
    sections.push(`[ROLLING_SUMMARY]\n${rollingSummary}`);
  }

  if (memoryNotes.length > 0) {
    sections.push(`[MEMORY_NOTES]\n${memoryNotes.map((n) => `- ${n}`).join("\n")}`);
  }

  if (deviceContext) {
    sections.push(`[DEVICE_CONTEXT_JSON]\n${JSON.stringify(deviceContext)}`);
  }

  sections.push(wrappedMessage);
  return sections.join("\n\n");
}

function validateChatPayload(parsed) {
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return { ok: false, error: "invalid_json_body" };
  }
  if (typeof parsed.message !== "string" || !parsed.message.trim()) {
    return { ok: false, error: "missing_message" };
  }
  if (parsed.history !== undefined && !Array.isArray(parsed.history)) {
    return { ok: false, error: "invalid_history" };
  }
  if (
    parsed.memoryNotes !== undefined &&
    typeof parsed.memoryNotes !== "string" &&
    !Array.isArray(parsed.memoryNotes)
  ) {
    return { ok: false, error: "invalid_memory_notes" };
  }
  if (parsed.rollingSummary !== undefined && typeof parsed.rollingSummary !== "string") {
    return { ok: false, error: "invalid_rolling_summary" };
  }
  if (
    parsed.deviceContext !== undefined &&
    parsed.deviceContext !== null &&
    (typeof parsed.deviceContext !== "object" || Array.isArray(parsed.deviceContext))
  ) {
    return { ok: false, error: "invalid_device_context" };
  }
  if (parsed.language !== undefined && typeof parsed.language !== "string") {
    return { ok: false, error: "invalid_language" };
  }
  if (parsed.mode !== undefined && typeof parsed.mode !== "string") {
    return { ok: false, error: "invalid_mode" };
  }
  if (
    parsed.preferences !== undefined &&
    parsed.preferences !== null &&
    (typeof parsed.preferences !== "object" || Array.isArray(parsed.preferences))
  ) {
    return { ok: false, error: "invalid_preferences" };
  }
  return { ok: true };
}

export function createWorkerHandler({ fetchImpl = globalThis.fetch } = {}) {
  return {
    async fetch(request, env) {
      const startMs = Date.now();
      const url = new URL(request.url);

      if (request.method === "GET" && url.pathname === "/v1/status") {
        if (!isAuthorizedClient(request, env)) {
          logAnonymousMetric({ route: "/v1/status", status: 401, latencyMs: Date.now() - startMs, errorCode: "unauthorized" });
          return jsonResponse({ ok: false, error: "unauthorized" }, 401);
        }

        const enabled = await isAiEnabled(env);
        const { dailyLimit } = getRateLimitConfig(env);
        const installId = request.headers.get("X-Hisn-Install-Id") || "anon";
        const remainingToday = await getRemainingToday(env, installId);
        const paidFallback = await getPaidUsageStatus(env);
        const providers = getConfiguredProvidersSummary(env);

        logAnonymousMetric({ route: "/v1/status", status: 200, latencyMs: Date.now() - startMs });
        return jsonResponse({
          ok: true,
          enabled,
          kbVersion: KB_VERSION,
          dailyLimit,
          remainingToday,
          paidFallback,
          providers,
        });
      }

      if (request.method === "POST" && url.pathname === "/v1/chat") {
        // 1. Kill-switch check
        const enabled = await isAiEnabled(env);
        if (!enabled) {
          logAnonymousMetric({ route: "/v1/chat", status: 503, latencyMs: Date.now() - startMs, errorCode: "service_paused" });
          return jsonResponse(
            {
              ok: false,
              error: "service_paused",
              messageAr: "خدمة المساعد الذكي متوقفة مؤقتاً للصيانة. يمكنك استخدام دليل التطبيق أو الإعدادات المحلية.",
              messageEn: "The AI Assistant is temporarily paused for maintenance. You can still use the in-app guide and local settings.",
            },
            503
          );
        }

        // 2. Client key auth (constant-time)
        if (!isAuthorizedClient(request, env)) {
          logAnonymousMetric({ route: "/v1/chat", status: 401, latencyMs: Date.now() - startMs, errorCode: "unauthorized" });
          return jsonResponse({ ok: false, error: "unauthorized" }, 401);
        }

        // 3. Payload size cap (max 64 KB) + JSON schema validation
        const contentLength = Number(request.headers.get("Content-Length") || "0");
        if (Number.isFinite(contentLength) && contentLength > MAX_BODY_BYTES) {
          logAnonymousMetric({ route: "/v1/chat", status: 413, latencyMs: Date.now() - startMs, errorCode: "payload_too_large" });
          return jsonResponse({ ok: false, error: "payload_too_large" }, 413);
        }

        const bodyText = await request.text();
        const byteSize = new TextEncoder().encode(bodyText).length;
        if (byteSize === 0) {
          logAnonymousMetric({ route: "/v1/chat", status: 400, latencyMs: Date.now() - startMs, errorCode: "empty_body" });
          return jsonResponse({ ok: false, error: "empty_body" }, 400);
        }
        if (byteSize > MAX_BODY_BYTES) {
          logAnonymousMetric({ route: "/v1/chat", status: 413, latencyMs: Date.now() - startMs, errorCode: "payload_too_large" });
          return jsonResponse({ ok: false, error: "payload_too_large" }, 413);
        }

        let parsed;
        try {
          parsed = JSON.parse(bodyText);
        } catch {
          logAnonymousMetric({ route: "/v1/chat", status: 400, latencyMs: Date.now() - startMs, errorCode: "invalid_json" });
          return jsonResponse({ ok: false, error: "invalid_json" }, 400);
        }

        const schemaCheck = validateChatPayload(parsed);
        if (!schemaCheck.ok) {
          logAnonymousMetric({ route: "/v1/chat", status: 400, latencyMs: Date.now() - startMs, errorCode: schemaCheck.error });
          return jsonResponse({ ok: false, error: schemaCheck.error }, 400);
        }

        // 4. Rate limits
        const installId = request.headers.get("X-Hisn-Install-Id") || "anon";
        const clientIp = request.headers.get("CF-Connecting-IP") || null;
        let rateResult;
        try {
          rateResult = await checkAndIncrementRateLimits(env, installId, Date.now(), clientIp);
        } catch {
          logAnonymousMetric({ route: "/v1/chat", status: 503, latencyMs: Date.now() - startMs, errorCode: "rate_limiter_unavailable" });
          return jsonResponse(
            {
              ok: false,
              error: "rate_limiter_unavailable",
              messageAr: "خدمة المساعد الذكي مشغولة مؤقتاً. يرجى المحاولة بعد قليل.",
              messageEn: "The AI Assistant is temporarily busy. Please try again shortly.",
            },
            503
          );
        }
        if (!rateResult.allowed) {
          logAnonymousMetric({ route: "/v1/chat", status: 429, latencyMs: Date.now() - startMs, errorCode: rateResult.reason });
          return jsonResponse(
            {
              ok: false,
              error: rateResult.reason,
              remainingToday: rateResult.remainingToday,
              messageAr: "تم تجاوز الحد المسموح من الرسائل مؤقتاً. يرجى المحاولة بعد قليل.",
              messageEn: "Rate limit exceeded. Please wait a moment before sending another message.",
            },
            429,
            { "Retry-After": String(rateResult.retryAfterSeconds) }
          );
        }

        // 5. Input sanitization
        const { cleanText: cleanUserMessage, wrapped: wrappedMessage } = sanitizeUserMessage(parsed.message);
        const history = deduplicateTrailingUserMessage(sanitizeHistory(parsed.history), cleanUserMessage);
        const memoryNotes = sanitizeMemoryNotes(parsed.memoryNotes);
        const rollingSummary = sanitizeRollingSummary(parsed.rollingSummary);
        const deviceContext = sanitizeDeviceContext(parsed.deviceContext);
        const language = typeof parsed.language === "string" ? parsed.language.trim().toLowerCase().slice(0, 5) : "ar";
        const mode = sanitizeMode(parsed.mode);
        const preferences = sanitizePreferences(parsed.preferences);

        // 6. Assemble prompt (static KB_SYSTEM_PREFIX first for Gemini Implicit Caching)
        const userPrompt = buildUserTurnPrompt({
          rollingSummary,
          memoryNotes,
          deviceContext,
          language,
          mode,
          preferences,
          wrappedMessage,
        });

        // 7. Route through multi-provider router
        let completion;
        try {
          completion = await routeChatCompletion({
            env,
            systemPrefix: KB_SYSTEM_PREFIX,
            history,
            userPrompt,
            fetchImpl,
          });
        } catch (err) {
          const errCode = err?.code || "provider_unavailable";
          logAnonymousMetric({
            route: "/v1/chat",
            status: 502,
            latencyMs: Date.now() - startMs,
            provider: err?.provider || null,
            errorCode: errCode,
          });
          return jsonResponse(
            {
              ok: false,
              error: "upstream_unavailable",
              messageAr: "تعذر الاتصال بخدمة الذكاء الاصطناعي حالياً. حاول مرة أخرى بعد قليل.",
              messageEn: "AI service is temporarily unavailable. Please try again shortly.",
            },
            502
          );
        }

        // 8. Output scrubber
        const scrubbed = scrubModelOutput(completion.text);

        // 9. Anonymous metric log only
        logAnonymousMetric({
          route: "/v1/chat",
          status: 200,
          latencyMs: Date.now() - startMs,
          provider: completion.provider,
        });

        return jsonResponse({
          ok: true,
          reply: scrubbed.text,
          actions: scrubbed.actions,
          provider: completion.provider,
          remainingToday: rateResult.remainingToday,
        });
      }

      return jsonResponse({ ok: false, error: "not_found" }, 404);
    },
  };
}

export default createWorkerHandler();
