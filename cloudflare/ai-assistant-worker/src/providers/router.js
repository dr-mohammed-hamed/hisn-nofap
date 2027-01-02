// Paid-first multi-provider router with automatic failover to emergency free Gemini,
// per-model capability profiles, account-wide OpenRouter cooldown on 402/401/403,
// total 40s deadline budget (leaving 5s margin inside Android's 45s read timeout),
// and KV-backed PAID_DAILY_CAP enforcement (recorded in daily metrics blob to keep KV writes <= 2/req).
import { callGemini, ProviderError } from "./gemini.js";
import { callOpenAiCompat, isOpenRouterConfigured } from "./openai_compat.js";
import { reservePaidQuota, refundPaidQuota } from "../security.js";

const DETERMINISTIC_NON_BILLED_STATUSES = new Set([400, 401, 402, 403, 404, 429]);

function isDeterministicNonBilledError(err) {
  if (!err) return false;
  // CRITICAL: NEVER refund on upstream timeout (AbortError / TimeoutError / timeout)
  // because OpenRouter may have already processed and billed the request.
  if (err.code === "timeout" || err.name === "AbortError" || err.name === "TimeoutError") {
    return false;
  }
  if (
    err.code === "network_error" ||
    err.code === "not_configured" ||
    err.code === "invalid_base_url"
  ) {
    return true;
  }
  if (typeof err.status === "number" && DETERMINISTIC_NON_BILLED_STATUSES.has(err.status)) {
    return true;
  }
  return false;
}

export const TOTAL_DEADLINE_MS = 40_000;
export const MIN_ATTEMPT_BUDGET_MS = 4_000;
const SLOT_TIMEOUT_NONE_MS = 10_000;
const SLOT_TIMEOUT_REASONING_MS = 15_000;
const COOLDOWN_429_MS = 60_000;
const COOLDOWN_ERROR_MS = 30_000;
const COOLDOWN_CONFIG_MS = 300_000; // 5 min for 404/no ZDR endpoint
const COOLDOWN_ACCOUNT_MS = 300_000; // 5 min for OpenRouter 402/401/403
const OPENROUTER_ACCOUNT_KEY = "__openrouter_account__";

const inMemoryCooldowns = new Map();
let inFlightPaidRequests = 0;
let inFlightPaidPlusRequests = 0;

export function resetProviderCooldowns() {
  inMemoryCooldowns.clear();
  inFlightPaidRequests = 0;
  inFlightPaidPlusRequests = 0;
}

function trimOrEmpty(val) {
  return typeof val === "string" ? val.trim() : "";
}

function parseBooleanFlag(val, fallback = false) {
  if (val === undefined || val === null || val === "") return fallback;
  const normalized = String(val).trim().toLowerCase();
  if (normalized === "true" || normalized === "1" || normalized === "on") return true;
  if (normalized === "false" || normalized === "0" || normalized === "off") return false;
  return fallback;
}

function isGeminiConfigured(env) {
  return Boolean(trimOrEmpty(env?.GEMINI_API_KEY));
}

const TEXT_ONLY_MODEL_PATTERNS = [
  /deepseek-r1\b/,
  /deepseek-chat\b/,
  /deepseek-v3\b/,
  /llama-3\.[0-9]+-8b/,
  /llama-3\.1-/,
  /qwen.*-coder/,
];

function modelSupportsVision(modelName) {
  const normalized = trimOrEmpty(modelName).toLowerCase();
  if (!normalized) return false;
  if (
    normalized === "meta/muse-ember-1.1" ||
    normalized === "deepseek/deepseek-v4.1-flash" ||
    normalized === "anthropic/claude-haiku-5.5" ||
    normalized.startsWith("gemini-2.5") ||
    normalized.startsWith("gemini-3") ||
    normalized.startsWith("anthropic/claude-") ||
    normalized.startsWith("openai/gpt-4o") ||
    normalized.startsWith("openai/gpt-5")
  ) {
    return true;
  }
  if (TEXT_ONLY_MODEL_PATTERNS.some((re) => re.test(normalized))) {
    return false;
  }
  return true;
}

function normalizeReasoningLevel(rawLevel) {
  if (rawLevel === "none" || rawLevel === "low" || rawLevel === "medium") {
    return rawLevel;
  }
  return "low";
}

function resolveSlotTimeoutMs(reasoningLevel) {
  return reasoningLevel === "none" ? SLOT_TIMEOUT_NONE_MS : SLOT_TIMEOUT_REASONING_MS;
}

export function buildModelProfile(
  modelName,
  { includeMemoryUpdate = false, reasoningLevel = "low" } = {}
) {
  const normalized = trimOrEmpty(modelName).toLowerCase();
  const requestedLevel = normalizeReasoningLevel(reasoningLevel);
  const baseMaxTokens =
    requestedLevel === "none" ? 950 : requestedLevel === "medium" ? 1850 : 1400;
  const maxTokens = baseMaxTokens + (includeMemoryUpdate ? 450 : 0);

  // Anthropic Claude 5.5 models require adaptive thinking (never send effort:"none")
  // and reject non-default sampling params (temperature/top_p/top_k).
  if (normalized.startsWith("anthropic/claude-haiku-5.5") || normalized.includes("haiku-5.5")) {
    const claudeEffort = requestedLevel === "none" ? "low" : requestedLevel;
    const claudeBaseMaxTokens = claudeEffort === "medium" ? 1850 : 1400;
    return {
      omitTemperature: true,
      reasoning: { effort: claudeEffort, exclude: true },
      maxTokens: claudeBaseMaxTokens + (includeMemoryUpdate ? 450 : 0),
      timeoutMs: resolveSlotTimeoutMs(claudeEffort),
    };
  }
  return {
    omitTemperature: false,
    reasoning: { effort: requestedLevel, exclude: true },
    maxTokens,
    timeoutMs: resolveSlotTimeoutMs(requestedLevel),
  };
}

export function resolveProviderChain(
  env,
  { includeMemoryUpdate = false, reasoningLevel = "low" } = {}
) {
  const normalizedReasoning = normalizeReasoningLevel(reasoningLevel);
  const chain = [];
  const hasOpenRouter = isOpenRouterConfigured(env);
  const openRouterBaseUrl = (
    trimOrEmpty(env?.OPENROUTER_BASE_URL) || "https://openrouter.ai/api/v1"
  ).replace(/\/+$/, "");
  const openRouterApiKey = trimOrEmpty(env?.OPENROUTER_API_KEY);
  const zdrEnabled = parseBooleanFlag(env?.OPENROUTER_ZDR_ENABLED, false);

  if (hasOpenRouter) {
    const paidSlots = [
      {
        id: "openrouter_paid_primary",
        model: trimOrEmpty(env?.OPENROUTER_PAID_PRIMARY_MODEL) || "meta/muse-ember-1.1",
      },
      {
        id: "openrouter_paid_secondary",
        model: trimOrEmpty(env?.OPENROUTER_PAID_SECONDARY_MODEL) || "deepseek/deepseek-v4.1-flash",
      },
      {
        id: "openrouter_paid_tertiary",
        model: trimOrEmpty(env?.OPENROUTER_PAID_TERTIARY_MODEL) || "anthropic/claude-haiku-5.5",
      },
    ];

    const seenModels = new Set();
    for (const candidate of paidSlots) {
      if (!candidate.model || seenModels.has(candidate.model)) continue;
      seenModels.add(candidate.model);
      const profile = buildModelProfile(candidate.model, {
        includeMemoryUpdate,
        reasoningLevel: normalizedReasoning,
      });
      chain.push({
        id: candidate.id,
        driver: "openai_compat",
        accountGroup: OPENROUTER_ACCOUNT_KEY,
        isOpenRouter: true,
        promptCache: true,
        zdrEnabled,
        apiKey: openRouterApiKey,
        baseUrl: openRouterBaseUrl,
        model: candidate.model,
        tier: "paid",
        supportsVision: modelSupportsVision(candidate.model),
        timeoutMs: profile.timeoutMs,
        omitTemperature: profile.omitTemperature,
        reasoning: profile.reasoning,
        maxTokens: profile.maxTokens,
      });
    }
  }

  if (isGeminiConfigured(env)) {
    const emergencyModel = trimOrEmpty(env?.GEMINI_EMERGENCY_MODEL) || "gemini-2.5-flash";
    const baseMaxTokens =
      normalizedReasoning === "none" ? 950 : normalizedReasoning === "medium" ? 1850 : 1400;
    chain.push({
      id: "gemini_emergency",
      driver: "gemini",
      accountGroup: null,
      model: emergencyModel,
      tier: "free",
      supportsVision: modelSupportsVision(emergencyModel),
      timeoutMs: resolveSlotTimeoutMs(normalizedReasoning),
      reasoningLevel: normalizedReasoning,
      maxTokens: baseMaxTokens + (includeMemoryUpdate ? 450 : 0),
    });
  }

  return chain;
}

export function getConfiguredProvidersSummary(env) {
  return resolveProviderChain(env).map((slot) => ({
    id: slot.id,
    tier: slot.tier,
    model: slot.model,
    supportsVision: Boolean(slot.supportsVision),
  }));
}

async function invokeSlot(slot, args, timeoutMs, { enableGoogleSearch = false } = {}) {
  const slotReasoningLevel =
    slot.driver === "gemini"
      ? slot.reasoningLevel || "low"
      : slot.reasoning?.effort || "low";
  const reasoningHeadroom =
    slotReasoningLevel === "medium" ? 1024 : slotReasoningLevel === "low" ? 512 : 0;
  const effectiveMaxTokens =
    Number.isInteger(args.maxTokensOverride) && args.maxTokensOverride > 0
      ? args.maxTokensOverride + reasoningHeadroom
      : slot.maxTokens;
  if (slot.driver === "gemini") {
    return callGemini({
      env: args.env,
      model: slot.model,
      providerId: slot.id,
      systemPrefix: args.systemPrefix,
      history: args.history,
      userPrompt: args.userPrompt,
      images: args.images || [],
      maxOutputTokens: effectiveMaxTokens,
      temperature: 0.35,
      reasoningLevel: slot.reasoningLevel || "low",
      enableGoogleSearch,
      fetchImpl: args.fetchImpl,
      timeoutMs,
    });
  }
  if (slot.driver === "openai_compat") {
    return callOpenAiCompat({
      apiKey: slot.apiKey,
      baseUrl: slot.baseUrl,
      model: slot.model,
      providerId: slot.id,
      tier: slot.tier,
      promptCache: slot.promptCache,
      isOpenRouter: slot.isOpenRouter,
      zdrEnabled: slot.zdrEnabled,
      reasoning: slot.reasoning,
      omitTemperature: slot.omitTemperature,
      temperature: 0.35,
      maxTokens: effectiveMaxTokens,
      hashedSessionId: args.hashedSessionId,
      systemPrefix: args.systemPrefix,
      history: args.history,
      userPrompt: args.userPrompt,
      images: args.images || [],
      fetchImpl: args.fetchImpl,
      timeoutMs,
    });
  }
  throw new ProviderError(`Unknown provider: ${slot.driver}`, {
    status: 500,
    retryable: false,
    provider: slot.id,
    model: slot.model,
    code: "unknown_provider",
  });
}

function getSlotCooldownMs(err) {
  if (err?.status === 429) return COOLDOWN_429_MS;
  if (err?.status === 404) return COOLDOWN_CONFIG_MS;
  if (err?.status === 400) return COOLDOWN_429_MS;
  return COOLDOWN_ERROR_MS;
}

export async function routeChatCompletion(args) {
  const {
    env,
    includeMemoryUpdate = false,
    images = [],
    preloadedMetrics = undefined,
    metricsLoaded = false,
    maxTokensOverride = null,
    preferGeminiWebSearch = false,
    reasoningLevel = "low",
    isPlus = false,
  } = args;
  const normalizedArgs =
    Number.isInteger(maxTokensOverride) && maxTokensOverride > 0
      ? args
      : { ...args, maxTokensOverride: null };
  const hasImages = Array.isArray(images) && images.length > 0;
  const chain = resolveProviderChain(env, { includeMemoryUpdate, reasoningLevel });
  if (chain.length === 0) {
    throw new ProviderError("No AI providers configured", {
      status: 500,
      retryable: false,
      provider: null,
      code: "no_providers_configured",
    });
  }

  const deadlineAt = Date.now() + TOTAL_DEADLINE_MS;
  let firstTriedId = null;
  let lastError = null;
  let paidQuotaBlocked = false;
  let paidSkipReason = null;
  const attempts = [];

  let earliestCooldownSlot = null;
  let earliestCooldownUntil = Infinity;

  const isInCooldown = (slot, now) => {
    const accountUntil = slot.accountGroup ? inMemoryCooldowns.get(slot.accountGroup) || 0 : 0;
    const slotUntil = inMemoryCooldowns.get(slot.id) || 0;
    return Math.max(accountUntil, slotUntil) > now;
  };

  const getCooldownUntil = (slot) => {
    const accountUntil = slot.accountGroup ? inMemoryCooldowns.get(slot.accountGroup) || 0 : 0;
    const slotUntil = inMemoryCooldowns.get(slot.id) || 0;
    return Math.max(accountUntil, slotUntil);
  };

  const trySlot = async (slot, remainingBudgetMs) => {
    const isPaidSlot = slot.tier === "paid";
    let reservedInDo = false;
    let reservationNowMs = 0;

    if (isPaidSlot) {
      if (paidQuotaBlocked) {
        return { skip: true };
      }
      reservationNowMs = Date.now();
      let quota;
      try {
        quota = await reservePaidQuota(env, reservationNowMs, {
          preloadedMetrics,
          metricsLoaded,
          inFlightPaid: isPlus ? inFlightPaidPlusRequests : inFlightPaidRequests,
          isPlus,
        });
      } catch (err) {
        console.warn(
          JSON.stringify({ event: "paid_quota_reserve_failed", errorName: err?.name || "Error" })
        );
        paidQuotaBlocked = true;
        paidSkipReason = "paid_quota_check_failed";
        return { skip: true };
      }

      if (!quota.allowed) {
        paidQuotaBlocked = true;
        paidSkipReason = quota.reason || "paid_daily_cap_exceeded";
        return { skip: true };
      }
      reservedInDo = Boolean(quota.reservedInDo);
      if (isPlus) {
        inFlightPaidPlusRequests += 1;
      } else {
        inFlightPaidRequests += 1;
      }
    }

    if (!firstTriedId) {
      firstTriedId = slot.id;
    }

    const attemptTimeoutMs = Math.min(slot.timeoutMs, remainingBudgetMs);
    try {
      const result = await invokeSlot(slot, normalizedArgs, attemptTimeoutMs);
      inMemoryCooldowns.delete(slot.id);
      if (slot.accountGroup) {
        inMemoryCooldowns.delete(slot.accountGroup);
      }

      attempts.push({
        id: slot.id,
        model: result.model || slot.model,
        tier: slot.tier,
        ok: true,
        usage: result.usage || null,
        errorCode: null,
      });

      return {
        response: {
          ...result,
          usedWebSearch: Boolean(result.usedWebSearch),
          usedPaid: isPaidSlot,
          failoverFrom: firstTriedId && firstTriedId !== slot.id ? firstTriedId : null,
          attempts,
        },
      };
    } catch (err) {
      if (isPaidSlot && reservedInDo && isDeterministicNonBilledError(err)) {
        await refundPaidQuota(env, reservationNowMs, { isPlus });
      }

      lastError = err;
      attempts.push({
        id: slot.id,
        model: err?.model || slot.model,
        tier: slot.tier,
        ok: false,
        usage: err?.usage || null,
        errorCode: err?.code || "provider_error",
      });

      const isRetryable = err instanceof ProviderError ? err.retryable : true;
      if (err?.accountWide && slot.accountGroup) {
        inMemoryCooldowns.set(slot.accountGroup, Date.now() + COOLDOWN_ACCOUNT_MS);
        return { skip: true };
      }
      if (!isRetryable) {
        return { stop: true };
      }
      // Do not poison a slot's global cooldown when a multimodal request triggers image/client 4xx errors.
      const isImageClientRejection =
        hasImages &&
        (err?.status === 400 || err?.status === 404 || err?.status === 413 || err?.status === 422);
      if (!isImageClientRejection) {
        inMemoryCooldowns.set(slot.id, Date.now() + getSlotCooldownMs(err));
      }
      return { skip: true };
    } finally {
      if (isPaidSlot) {
        if (isPlus) {
          inFlightPaidPlusRequests = Math.max(0, inFlightPaidPlusRequests - 1);
        } else {
          inFlightPaidRequests = Math.max(0, inFlightPaidRequests - 1);
        }
      }
    }
  };

  // Rare OEM / repeated retry in activation_coach: attempt Gemini with Google Search grounding first,
  // then fall back cleanly to the standard chain if it fails.
  let skippedGeminiSlotId = null;
  if (preferGeminiWebSearch) {
    const geminiSlot = chain.find((s) => s.driver === "gemini" && (!hasImages || s.supportsVision));
    const remainingBudgetMs = deadlineAt - Date.now();
    if (geminiSlot && remainingBudgetMs >= MIN_ATTEMPT_BUDGET_MS && !isInCooldown(geminiSlot, Date.now())) {
      firstTriedId = geminiSlot.id;
      const attemptTimeoutMs = Math.min(geminiSlot.timeoutMs, 10_000, remainingBudgetMs);
      try {
        const result = await invokeSlot(geminiSlot, normalizedArgs, attemptTimeoutMs, {
          enableGoogleSearch: true,
        });
        inMemoryCooldowns.delete(geminiSlot.id);
        attempts.push({
          id: geminiSlot.id,
          model: result.model || geminiSlot.model,
          tier: geminiSlot.tier,
          ok: true,
          usage: result.usage || null,
          errorCode: null,
        });
        return {
          ...result,
          usedWebSearch: Boolean(result.usedWebSearch),
          usedPaid: false,
          failoverFrom: null,
          attempts,
        };
      } catch (err) {
        lastError = err;
        attempts.push({
          id: geminiSlot.id,
          model: err?.model || geminiSlot.model,
          tier: geminiSlot.tier,
          ok: false,
          usage: err?.usage || null,
          errorCode: err?.code || "web_search_error",
        });
        const isToolOrImage400 = err?.status === 400 || err?.status === 422;
        if (!isToolOrImage400) {
          inMemoryCooldowns.set(geminiSlot.id, Date.now() + getSlotCooldownMs(err));
          skippedGeminiSlotId = geminiSlot.id;
        }
      }
    }
  }

  for (const slot of chain) {
    if (slot.id === skippedGeminiSlotId) {
      continue;
    }
    const now = Date.now();
    const remainingBudgetMs = deadlineAt - now;
    if (remainingBudgetMs < MIN_ATTEMPT_BUDGET_MS) {
      break;
    }

    if (hasImages && !slot.supportsVision) {
      continue;
    }

    if (slot.tier === "paid" && paidQuotaBlocked) {
      continue;
    }

    if (isInCooldown(slot, now)) {
      const until = getCooldownUntil(slot);
      if (until < earliestCooldownUntil) {
        earliestCooldownUntil = until;
        earliestCooldownSlot = slot;
      }
      continue;
    }

    const outcome = await trySlot(slot, remainingBudgetMs);
    if (outcome.stop) {
      break;
    }
    if (outcome.response) {
      return outcome.response;
    }
  }

  // Half-open probe: if all eligible slots were in cooldown and none was tried yet,
  // probe the earliest-expiring slot (never probing paid slots if paid quota is blocked).
  if (attempts.length === 0 && earliestCooldownSlot) {
    const remainingBudgetMs = deadlineAt - Date.now();
    const paidOk = earliestCooldownSlot.tier !== "paid" || !paidQuotaBlocked;
    if (paidOk && remainingBudgetMs >= MIN_ATTEMPT_BUDGET_MS) {
      const probeOutcome = await trySlot(earliestCooldownSlot, remainingBudgetMs);
      if (probeOutcome.response) {
        return probeOutcome.response;
      }
    }
  }

  if (lastError) {
    lastError.attempts = attempts;
    throw lastError;
  }

  const finalErr = new ProviderError(
    paidSkipReason ? `No available AI providers (${paidSkipReason})` : "No available AI providers",
    {
      status: 503,
      retryable: true,
      provider: null,
      code: paidSkipReason || "no_providers_available",
    }
  );
  finalErr.attempts = attempts;
  throw finalErr;
}
