import { KB_VERSION } from "./kb_bundle.js";
import {
  isAuthorizedClient,
  hasAdminKeyConfigured,
  isAuthorizedAdmin,
  isAiEnabled,
  isImageEnabled,
  getDeviceQuotaStatus,
  getPaidUsageStatus,
  checkAndIncrementRateLimits,
  refundDeviceDailyQuota,
  getMetricsSummary,
  sanitizeInstallId,
} from "./security.js";
import { verifyPlusTokenHeader } from "./plus_token.js";
import { getImageConfig, validateAndNormalizeImages } from "./images.js";
import { getConfiguredProvidersSummary } from "./providers/router.js";
import { sanitizeMode, sanitizeDeviceContext, sanitizeUserMessage } from "./guardrails.js";
import { runAssistantTurn, shouldUseWebSearch } from "./assistant_core.js";
import { PaidQuotaCoordinator } from "./paid_quota_do.js";

export { runAssistantTurn, PaidQuotaCoordinator };

const MAX_TEXT_BODY_BYTES = 64 * 1024; // 64 KB
const MAX_IMAGE_REQUEST_BYTES = 6 * 1024 * 1024; // 6 MiB
const MAX_PAYLOAD_HISTORY_ITEMS = 50;
const MAX_PAYLOAD_MESSAGE_CHARS = 8000;
const MAX_PAYLOAD_SUMMARY_CHARS = 8000;
const MAX_PAYLOAD_MEMORY_NOTES_ITEMS = 100;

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

function logAnonymousMetric({
  route,
  status,
  latencyMs,
  provider = null,
  hasImages = false,
  imageCount = 0,
  errorCode = null,
  errorName = null,
}) {
  // ZERO-LOG POLICY: Never log user messages, images, base64, history, memoryNotes, deviceContext, or AI replies.
  const entry = {
    route,
    status,
    latencyMs,
    provider,
    hasImages,
    imageCount,
    errorCode,
  };
  if (errorName) {
    entry.errorName = errorName;
  }
  console.log(JSON.stringify(entry));
}

async function readBoundedBody(request, maxBytes) {
  const contentLength = Number(request.headers.get("Content-Length") || "0");
  if (Number.isFinite(contentLength) && contentLength > maxBytes) {
    return { ok: false, error: "payload_too_large" };
  }

  if (!request.body || typeof request.body.getReader !== "function") {
    return { ok: false, error: "empty_body" };
  }

  const reader = request.body.getReader();
  const chunks = [];
  let totalBytes = 0;

  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value || value.byteLength === 0) continue;
      totalBytes += value.byteLength;
      if (totalBytes > maxBytes) {
        await reader.cancel().catch(() => {});
        return { ok: false, error: "payload_too_large" };
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock?.();
  }

  if (totalBytes === 0) {
    return { ok: false, error: "empty_body" };
  }

  let merged;
  if (chunks.length === 1) {
    merged = chunks[0];
  } else {
    merged = new Uint8Array(totalBytes);
    let offset = 0;
    for (const chunk of chunks) {
      merged.set(chunk, offset);
      offset += chunk.byteLength;
    }
  }

  let text;
  try {
    text = new TextDecoder("utf-8", { fatal: true }).decode(merged);
  } catch (err) {
    if (err instanceof TypeError) {
      return { ok: false, error: "invalid_encoding" };
    }
    throw err;
  }
  return { ok: true, text, byteSize: totalBytes };
}

function validateChatPayload(parsed) {
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return { ok: false, error: "invalid_json_body" };
  }
  if (parsed.images !== undefined && parsed.images !== null && !Array.isArray(parsed.images)) {
    return { ok: false, error: "invalid_images" };
  }
  const hasNonEmptyImages = Array.isArray(parsed.images) && parsed.images.length > 0;

  if (hasNonEmptyImages) {
    if (parsed.message !== undefined && parsed.message !== null && typeof parsed.message !== "string") {
      return { ok: false, error: "invalid_message" };
    }
  } else if (typeof parsed.message !== "string" || !parsed.message.trim()) {
    return { ok: false, error: "missing_message" };
  }
  if (typeof parsed.message === "string" && parsed.message.length > MAX_PAYLOAD_MESSAGE_CHARS) {
    return { ok: false, error: "invalid_message" };
  }

  if (parsed.sessionId !== undefined && typeof parsed.sessionId !== "string") {
    return { ok: false, error: "invalid_session_id" };
  }
  if (parsed.history !== undefined) {
    if (!Array.isArray(parsed.history) || parsed.history.length > MAX_PAYLOAD_HISTORY_ITEMS) {
      return { ok: false, error: "invalid_history" };
    }
  }
  if (parsed.memoryNotes !== undefined) {
    if (typeof parsed.memoryNotes !== "string" && !Array.isArray(parsed.memoryNotes)) {
      return { ok: false, error: "invalid_memory_notes" };
    }
    if (Array.isArray(parsed.memoryNotes) && parsed.memoryNotes.length > MAX_PAYLOAD_MEMORY_NOTES_ITEMS) {
      return { ok: false, error: "invalid_memory_notes" };
    }
  }
  if (parsed.rollingSummary !== undefined) {
    if (
      typeof parsed.rollingSummary !== "string" ||
      parsed.rollingSummary.length > MAX_PAYLOAD_SUMMARY_CHARS
    ) {
      return { ok: false, error: "invalid_rolling_summary" };
    }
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
  if (hasNonEmptyImages) {
    const { images: _ignoredImages, ...nonImageFields } = parsed;
    const nonImageBytes = new TextEncoder().encode(JSON.stringify(nonImageFields)).byteLength;
    if (nonImageBytes > MAX_TEXT_BODY_BYTES) {
      return { ok: false, error: "payload_too_large" };
    }
  }
  return { ok: true, hasNonEmptyImages };
}

export function createWorkerHandler({ fetchImpl = globalThis.fetch } = {}) {
  return {
    async fetch(request, env, ctx) {
      const startMs = Date.now();
      let safePath = "/";
      try {
        const url = new URL(request.url);
        safePath = url.pathname;

        if (request.method === "GET" && url.pathname === "/v1/admin/metrics") {
          if (!hasAdminKeyConfigured(env)) {
            logAnonymousMetric({ route: "/v1/admin/metrics", status: 404, latencyMs: Date.now() - startMs, errorCode: "not_configured" });
            return jsonResponse({ ok: false, error: "not_found" }, 404);
          }
          if (!(await isAuthorizedAdmin(request, env))) {
            logAnonymousMetric({ route: "/v1/admin/metrics", status: 401, latencyMs: Date.now() - startMs, errorCode: "unauthorized" });
            return jsonResponse({ ok: false, error: "unauthorized" }, 401);
          }
          const daysParam = url.searchParams.get("days") || "7";
          const [summary, paidFallback] = await Promise.all([
            getMetricsSummary(env, daysParam),
            getPaidUsageStatus(env),
          ]);
          logAnonymousMetric({ route: "/v1/admin/metrics", status: 200, latencyMs: Date.now() - startMs });
          return jsonResponse({
            ok: true,
            paidFallback,
            ...summary,
          });
        }

        if (request.method === "GET" && url.pathname === "/v1/status") {
          if (!(await isAuthorizedClient(request, env))) {
            logAnonymousMetric({ route: "/v1/status", status: 401, latencyMs: Date.now() - startMs, errorCode: "unauthorized" });
            return jsonResponse({ ok: false, error: "unauthorized" }, 401);
          }

          const rawInstallHeader = (request.headers.get("X-Hisn-Install-Id") || "").trim();
          const installId = rawInstallHeader || "anon";
          const safeInstallId = rawInstallHeader ? sanitizeInstallId(rawInstallHeader) : "";
          const plusCheck = safeInstallId && safeInstallId !== "anon"
            ? await verifyPlusTokenHeader(
                request.headers.get("X-Hisn-Plus-Token"),
                env?.HISN_PLUS_PUBLIC_KEY_B64,
                safeInstallId
              )
            : { isPlus: false, planId: null, expiresAtMs: null, reason: "missing_install_id" };
          const isPlus = Boolean(plusCheck.isPlus && plusCheck.planId !== "pending_12h");
          const [enabled, imagesEnabled, quotaStatus, paidFallback] = await Promise.all([
            isAiEnabled(env),
            isImageEnabled(env),
            getDeviceQuotaStatus(env, installId, Date.now(), { isPlus }),
            getPaidUsageStatus(env),
          ]);
          const { maxImages } = getImageConfig(env);
          const providers = getConfiguredProvidersSummary(env);

          logAnonymousMetric({ route: "/v1/status", status: 200, latencyMs: Date.now() - startMs });
          return jsonResponse({
            ok: true,
            enabled,
            imagesEnabled,
            isPlus,
            kbVersion: KB_VERSION,
            dailyLimit: quotaStatus.dailyLimit,
            remainingToday: quotaStatus.remainingToday,
            imageDailyLimit: quotaStatus.imageDailyLimit,
            imageRemainingToday: quotaStatus.imageRemainingToday,
            maxImagesPerRequest: maxImages,
            paidFallback,
            providers,
          });
        }

        if (request.method === "POST" && url.pathname === "/v1/chat") {
          // 1. Client key auth FIRST (zero KV reads for unauthorized callers)
          if (!(await isAuthorizedClient(request, env))) {
            logAnonymousMetric({ route: "/v1/chat", status: 401, latencyMs: Date.now() - startMs, errorCode: "unauthorized" });
            return jsonResponse({ ok: false, error: "unauthorized" }, 401);
          }

          // 2. Kill-switch & image toggle checks (BEFORE reading body)
          const [enabled, imagesEnabled] = await Promise.all([
            isAiEnabled(env),
            isImageEnabled(env),
          ]);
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

          // 3. Streaming bounded body read (64 KB when images disabled, 6 MiB when enabled) + JSON schema validation
          const maxBodyBytes = imagesEnabled ? MAX_IMAGE_REQUEST_BYTES : MAX_TEXT_BODY_BYTES;
          const bodyResult = await readBoundedBody(request, maxBodyBytes);
          if (!bodyResult.ok) {
            const status = bodyResult.error === "payload_too_large" ? 413 : 400;
            logAnonymousMetric({ route: "/v1/chat", status, latencyMs: Date.now() - startMs, errorCode: bodyResult.error });
            return jsonResponse({ ok: false, error: bodyResult.error }, status);
          }

          let parsed;
          try {
            parsed = JSON.parse(bodyResult.text);
          } catch {
            bodyResult.text = "";
            logAnonymousMetric({ route: "/v1/chat", status: 400, latencyMs: Date.now() - startMs, errorCode: "invalid_json" });
            return jsonResponse({ ok: false, error: "invalid_json" }, 400);
          }
          bodyResult.text = "";

          const hasRawImages = Array.isArray(parsed?.images) && parsed.images.length > 0;
          // Preserve strict 64 KB cap for text-only payloads before per-field validation.
          if (!hasRawImages && bodyResult.byteSize > MAX_TEXT_BODY_BYTES) {
            logAnonymousMetric({ route: "/v1/chat", status: 413, latencyMs: Date.now() - startMs, errorCode: "payload_too_large" });
            return jsonResponse({ ok: false, error: "payload_too_large" }, 413);
          }

          const schemaCheck = validateChatPayload(parsed);
          if (!schemaCheck.ok) {
            const status = schemaCheck.error === "payload_too_large" ? 413 : 400;
            logAnonymousMetric({ route: "/v1/chat", status, latencyMs: Date.now() - startMs, errorCode: schemaCheck.error });
            const errorBody = { ok: false, error: schemaCheck.error };
            if (schemaCheck.error === "invalid_images") {
              errorBody.messageAr = "صيغة الصور المرفقة غير صالحة.";
              errorBody.messageEn = "The attached images payload is invalid.";
            } else if (schemaCheck.error === "invalid_message") {
              errorBody.messageAr = "صيغة الرسالة غير صالحة أو تتجاوز الحد المسموح.";
              errorBody.messageEn = "The message format is invalid or exceeds the allowed length.";
            }
            return jsonResponse(errorBody, status);
          }

          const hasImages = schemaCheck.hasNonEmptyImages;

          // 4. Image feature toggle + validation (before consuming rate-limit quota)
          let normalizedImages = [];
          if (hasImages) {
            if (!imagesEnabled) {
              const rawImageCount = parsed.images.length;
              parsed.images = null;
              logAnonymousMetric({
                route: "/v1/chat",
                status: 503,
                latencyMs: Date.now() - startMs,
                hasImages: true,
                imageCount: rawImageCount,
                errorCode: "images_disabled",
              });
              return jsonResponse(
                {
                  ok: false,
                  error: "images_disabled",
                  messageAr: "ميزة إرفاق الصور متوقفة مؤقتاً حالياً. يمكنك الاستمرار في المحادثة بالنص.",
                  messageEn: "Image attachments are temporarily paused. You can continue chatting with text.",
                },
                503
              );
            }

            const imgCheck = validateAndNormalizeImages(parsed.images, getImageConfig(env));
            if (!imgCheck.ok) {
              const rawImageCount = parsed.images.length;
              parsed.images = null;
              logAnonymousMetric({
                route: "/v1/chat",
                status: imgCheck.status,
                latencyMs: Date.now() - startMs,
                hasImages: true,
                imageCount: rawImageCount,
                errorCode: imgCheck.error,
              });
              return jsonResponse(
                {
                  ok: false,
                  error: imgCheck.error,
                  messageAr: imgCheck.messageAr,
                  messageEn: imgCheck.messageEn,
                },
                imgCheck.status
              );
            }
            normalizedImages = imgCheck.images;
            parsed.images = null;
          }

          // 5. Rate limits (1 KV write for device daily JSON + 0 KV writes for minute/IP buckets)
          const rawInstallHeader = (request.headers.get("X-Hisn-Install-Id") || "").trim();
          const installId = rawInstallHeader || "anon";
          const safeInstallId = rawInstallHeader ? sanitizeInstallId(rawInstallHeader) : "";
          const clientIp = request.headers.get("CF-Connecting-IP") || null;
          const sanitizedMode = sanitizeMode(parsed.mode);
          const sanitizedDeviceContext = sanitizeDeviceContext(parsed.deviceContext);
          const isActivationCoach = sanitizedMode === "activation_coach";
          const isDeviceOwner = sanitizedDeviceContext?.isDeviceOwner === true;
          const cleanMessageForSearch =
            typeof parsed.message === "string" ? sanitizeUserMessage(parsed.message).cleanText : "";
          const wantWebSearch = shouldUseWebSearch(
            sanitizedMode,
            sanitizedDeviceContext,
            cleanMessageForSearch
          );
          const rateLimitNowMs = Date.now();
          const plusCheck = safeInstallId && safeInstallId !== "anon"
            ? await verifyPlusTokenHeader(
                request.headers.get("X-Hisn-Plus-Token"),
                env?.HISN_PLUS_PUBLIC_KEY_B64,
                safeInstallId,
                rateLimitNowMs
              )
            : { isPlus: false, planId: null, expiresAtMs: null, reason: "missing_install_id" };
          const isPlus = Boolean(plusCheck.isPlus && plusCheck.planId !== "pending_12h");
          let rateResult;
          try {
            rateResult = await checkAndIncrementRateLimits(env, installId, rateLimitNowMs, clientIp, {
              hasImages,
              isActivationCoach,
              isDeviceOwner,
              requestWebSearch: wantWebSearch,
              isPlus,
            });
          } catch (err) {
            logAnonymousMetric({
              route: "/v1/chat",
              status: 503,
              latencyMs: Date.now() - startMs,
              hasImages,
              imageCount: normalizedImages.length,
              errorCode: "rate_limiter_unavailable",
              errorName: err?.name || "Error",
            });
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
            const isImageCap =
              rateResult.reason === "image_daily_limit_exceeded" ||
              rateResult.reason === "plus_image_fair_use_reached";
            const isCoachCap = rateResult.reason === "coach_daily_limit_exceeded";
            const isPlusFairUse = rateResult.reason === "plus_fair_use_reached";
            const isPlusImageFairUse = rateResult.reason === "plus_image_fair_use_reached";
            logAnonymousMetric({
              route: "/v1/chat",
              status: 429,
              latencyMs: Date.now() - startMs,
              hasImages,
              imageCount: normalizedImages.length,
              errorCode: rateResult.reason,
            });
            const limitBody = {
              ok: false,
              error: rateResult.reason,
              isPlus,
              remainingToday: rateResult.remainingToday,
              imageRemainingToday: isImageCap ? 0 : rateResult.imageRemainingToday,
              messageAr: isCoachCap
                ? "وصلت إلى الحد اليومي لإرشادات التفعيل. يمكنك استخدام الدليل المصوّر أو المحاولة غداً."
                : isPlusImageFairUse
                  ? "وصلت إلى حد الاستخدام العادل اليومي للصور في باقة حصن بلس. يمكنك الاستمرار في الرسائل النصية أو المحاولة غداً."
                  : isImageCap
                    ? "لقد وصلت إلى الحد اليومي لإرفاق الصور. يمكنك الاستمرار في إرسال الرسائل النصية كالمعتاد."
                    : isPlusFairUse
                      ? "وصلت إلى حد الاستخدام العادل اليومي لباقة حصن بلس. تتجدد الحصة غداً."
                      : "تم تجاوز الحد المسموح من الرسائل مؤقتاً. يرجى المحاولة بعد قليل.",
              messageEn: isCoachCap
                ? "You have reached your daily activation coach limit. Use the built-in visual guide or try again tomorrow."
                : isPlusImageFairUse
                  ? "You have reached your Hisn Plus daily fair-use image limit. You can continue chatting with text or try again tomorrow."
                  : isImageCap
                    ? "You have reached your daily image limit. You can continue sending text messages as usual."
                    : isPlusFairUse
                      ? "You have reached your Hisn Plus daily fair-use message limit. Your quota resets tomorrow."
                      : "Rate limit exceeded. Please wait a moment before sending another message.",
            };
            if (isCoachCap) {
              limitBody.coachRemainingToday = 0;
              limitBody.coachDailyLimit = rateResult.coachDailyLimit;
            }
            return jsonResponse(limitBody, 429, { "Retry-After": String(rateResult.retryAfterSeconds) });
          }

          // 6. Execute decoupled assistant turn pipeline (1 KV write for daily metrics/globalUsed/paidUsed)
          let turn;
          try {
            turn = await runAssistantTurn({
              channel: "app",
              route: "/v1/chat",
              message: typeof parsed.message === "string" ? parsed.message : "",
              images: normalizedImages,
              imagesAlreadyValidated: true,
              history: parsed.history,
              memoryNotes: parsed.memoryNotes,
              rollingSummary: parsed.rollingSummary,
              deviceContext: parsed.deviceContext,
              language: parsed.language,
              mode: parsed.mode,
              preferences: parsed.preferences,
              sessionId: parsed.sessionId,
              allowWebSearch: Boolean(rateResult.webSearchAllowed),
              preloadedMetrics: rateResult.metrics,
              metricsLoaded: Boolean(rateResult.metricsLoaded),
              metricsCorrupt: Boolean(rateResult.metricsCorrupt),
              isPlus,
              env,
              ctx,
              fetchImpl,
            });
          } catch (err) {
            await refundDeviceDailyQuota(env, installId, rateLimitNowMs, {
              hasImages,
              isActivationCoach,
              isDeviceOwner,
              requestWebSearch: Boolean(rateResult.webSearchAllowed),
            });
            console.warn(
              JSON.stringify({
                event: "upstream_turn_failed",
                route: "/v1/chat",
                errorCode: err?.code || "upstream_unavailable",
                errorName: err?.name || "Error",
              })
            );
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

          // Refund web-search slot if Gemini search was skipped, failed, or returned ungrounded output.
          if (rateResult.webSearchAllowed && !turn.usedWebSearch) {
            await refundDeviceDailyQuota(env, installId, rateLimitNowMs, {
              hasImages,
              isActivationCoach,
              isDeviceOwner,
              requestWebSearch: true,
              webSearchOnly: true,
            });
          }

          const responsePayload = {
            ok: true,
            reply: turn.reply,
            actions: turn.actions,
            provider: turn.provider,
            usedWebSearch: Boolean(turn.usedWebSearch),
            isPlus,
            remainingToday: rateResult.remainingToday,
            imageRemainingToday: rateResult.imageRemainingToday,
            dailyLimit: rateResult.dailyLimit,
            imageDailyLimit: rateResult.imageDailyLimit,
          };
          if (isActivationCoach) {
            responsePayload.coachRemainingToday = rateResult.coachRemainingToday;
            responsePayload.coachDailyLimit = rateResult.coachDailyLimit;
          }
          if (turn.updatedSummary) {
            responsePayload.updatedSummary = turn.updatedSummary;
          }
          if (turn.suggestedMemoryNotes.length > 0) {
            responsePayload.suggestedMemoryNotes = turn.suggestedMemoryNotes;
          }

          return jsonResponse(responsePayload);
        }

        return jsonResponse({ ok: false, error: "not_found" }, 404);
      } catch (err) {
        console.error(
          JSON.stringify({
            route: safePath,
            status: 500,
            errorCode: "internal_error",
            errorName: err?.name || "Error",
          })
        );
        return jsonResponse({ ok: false, error: "internal_error" }, 500);
      }
    },
  };
}

export default createWorkerHandler();
