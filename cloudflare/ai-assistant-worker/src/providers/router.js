// Multi-provider router with automatic failover on 429/5xx/timeout,
// in-memory circuit breaker, total deadline budget, and KV-backed paid cap.
import { callGemini, ProviderError } from "./gemini.js";
import {
  callOpenAiCompat,
  isOpenAiCompatConfigured,
  isOpenRouterConfigured,
} from "./openai_compat.js";
import { canUsePaidQuota, tryConsumePaidQuota } from "../security.js";

const TOTAL_DEADLINE_MS = 38_000;
const MIN_ATTEMPT_BUDGET_MS = 4_000;
const COOLDOWN_429_MS = 60_000;
const COOLDOWN_ERROR_MS = 30_000;

const inMemoryCooldowns = new Map();

export function resetProviderCooldowns() {
  inMemoryCooldowns.clear();
}

function trimOrEmpty(val) {
  return typeof val === "string" ? val.trim() : "";
}

function isGeminiConfigured(env) {
  return Boolean(trimOrEmpty(env?.GEMINI_API_KEY));
}

function isProviderConfigured(name, env) {
  if (name === "gemini") return isGeminiConfigured(env);
  if (name === "openai_compat") return isOpenAiCompatConfigured(env);
  return false;
}

function isLegacyMode(env) {
  return !isOpenRouterConfigured(env) && !trimOrEmpty(env?.GEMINI_PRIMARY_MODEL);
}

export function resolveProviderChain(env) {
  if (isLegacyMode(env)) {
    const primary = trimOrEmpty(env?.PRIMARY_PROVIDER) || "gemini";
    const fallback = trimOrEmpty(env?.FALLBACK_PROVIDER) || "openai_compat";
    const legacySlots = [];

    const buildLegacySlot = (name) => {
      if (name === "gemini") {
        return {
          id: "gemini",
          driver: "gemini",
          model: trimOrEmpty(env?.GEMINI_MODEL) || "gemini-2.5-flash",
          tier: "free",
          timeoutMs: 25_000,
          legacy: true,
        };
      }
      if (name === "openai_compat") {
        return {
          id: "openai_compat",
          driver: "openai_compat",
          isOpenRouter: false,
          promptCache: false,
          apiKey: trimOrEmpty(env?.OPENAI_COMPAT_API_KEY),
          baseUrl: trimOrEmpty(env?.OPENAI_COMPAT_BASE_URL).replace(/\/+$/, ""),
          model: trimOrEmpty(env?.OPENAI_COMPAT_MODEL) || "gpt-4o-mini",
          tier: "free",
          timeoutMs: 25_000,
          legacy: true,
        };
      }
      return {
        id: name,
        driver: name,
        model: "unknown",
        tier: "free",
        timeoutMs: 25_000,
        legacy: true,
      };
    };

    legacySlots.push(buildLegacySlot(primary));
    if (fallback && fallback !== primary && isProviderConfigured(fallback, env)) {
      legacySlots.push(buildLegacySlot(fallback));
    }
    return legacySlots;
  }

  const chain = [];
  const hasGemini = isGeminiConfigured(env);
  const primaryModel =
    trimOrEmpty(env?.GEMINI_PRIMARY_MODEL) ||
    trimOrEmpty(env?.GEMINI_MODEL) ||
    "gemini-3.1-flash-lite";
  const backupModel = trimOrEmpty(env?.GEMINI_BACKUP_MODEL) || "gemini-2.5-flash";

  if (hasGemini) {
    chain.push({
      id: "gemini_primary",
      driver: "gemini",
      model: primaryModel,
      tier: "free",
      timeoutMs: 12_000,
    });
    if (backupModel && backupModel !== primaryModel) {
      chain.push({
        id: "gemini_backup",
        driver: "gemini",
        model: backupModel,
        tier: "free",
        timeoutMs: 12_000,
      });
    }
  }

  const hasOpenRouter = isOpenRouterConfigured(env);
  const openRouterBaseUrl =
    (trimOrEmpty(env?.OPENROUTER_BASE_URL) || "https://openrouter.ai/api/v1").replace(/\/+$/, "");
  const openRouterFreeModel = trimOrEmpty(env?.OPENROUTER_FREE_MODEL) || "openrouter/free";
  const openRouterPaidModel = trimOrEmpty(env?.OPENROUTER_PAID_MODEL) || "meta/muse-ember";

  if (hasOpenRouter) {
    chain.push({
      id: "openrouter_free",
      driver: "openai_compat",
      isOpenRouter: true,
      promptCache: false,
      apiKey: trimOrEmpty(env?.OPENROUTER_API_KEY),
      baseUrl: openRouterBaseUrl,
      model: openRouterFreeModel,
      tier: "free",
      timeoutMs: 12_000,
    });
  }

  if (isOpenAiCompatConfigured(env)) {
    const compatApiKey = trimOrEmpty(env?.OPENAI_COMPAT_API_KEY);
    const compatBaseUrl = trimOrEmpty(env?.OPENAI_COMPAT_BASE_URL).replace(/\/+$/, "");
    const compatModel = trimOrEmpty(env?.OPENAI_COMPAT_MODEL) || "gpt-4o-mini";
    const isDuplicateOfOpenRouterFree =
      hasOpenRouter &&
      compatBaseUrl === openRouterBaseUrl &&
      compatModel === openRouterFreeModel &&
      compatApiKey === trimOrEmpty(env?.OPENROUTER_API_KEY);

    if (!isDuplicateOfOpenRouterFree) {
      chain.push({
        id: "openai_compat",
        driver: "openai_compat",
        isOpenRouter: compatBaseUrl.includes("openrouter.ai"),
        promptCache: false,
        apiKey: compatApiKey,
        baseUrl: compatBaseUrl,
        model: compatModel,
        tier: "free",
        timeoutMs: 12_000,
      });
    }
  }

  if (hasOpenRouter) {
    chain.push({
      id: "openrouter_paid",
      driver: "openai_compat",
      isOpenRouter: true,
      promptCache: true,
      apiKey: trimOrEmpty(env?.OPENROUTER_API_KEY),
      baseUrl: openRouterBaseUrl,
      model: openRouterPaidModel,
      tier: "paid",
      timeoutMs: 15_000,
    });
  }

  return chain;
}

export function getConfiguredProvidersSummary(env) {
  return resolveProviderChain(env).map((slot) => ({
    id: slot.id,
    tier: slot.tier,
    model: slot.model,
  }));
}

async function invokeSlot(slot, args, timeoutMs) {
  if (slot.driver === "gemini") {
    return callGemini({
      ...args,
      model: slot.model,
      timeoutMs,
    });
  }
  if (slot.driver === "openai_compat") {
    return callOpenAiCompat({
      ...args,
      apiKey: slot.apiKey,
      baseUrl: slot.baseUrl,
      model: slot.model,
      providerId: slot.id,
      promptCache: Boolean(slot.promptCache),
      isOpenRouter: Boolean(slot.isOpenRouter),
      timeoutMs,
    });
  }
  throw new ProviderError(`Unknown provider: ${slot.driver}`, {
    status: 500,
    retryable: false,
    provider: slot.id,
    code: "unknown_provider",
  });
}

export async function routeChatCompletion(args) {
  const { env } = args;
  const chain = resolveProviderChain(env);
  if (chain.length === 0) {
    throw new ProviderError("No AI providers configured", {
      status: 500,
      retryable: false,
      provider: null,
      code: "no_providers_configured",
    });
  }

  const legacy = Boolean(chain[0]?.legacy);
  const deadlineAt = Date.now() + TOTAL_DEADLINE_MS;
  let firstTriedId = null;
  let lastError = null;
  let earliestCooldownNonPaidSlot = null;
  let earliestCooldownUntil = Infinity;

  const trySlot = async (slot, remainingBudgetMs) => {
    const now = Date.now();
    if (slot.tier === "paid") {
      if (lastError instanceof ProviderError && !lastError.retryable) {
        return { stop: true };
      }
      let quotaAllowed = false;
      try {
        const quota = await canUsePaidQuota(env, now);
        quotaAllowed = Boolean(quota.allowed);
      } catch (err) {
        console.warn("Paid quota check failed:", err?.message || err);
        quotaAllowed = false;
      }
      if (!quotaAllowed) {
        return { skip: true };
      }
    }

    if (!firstTriedId) {
      firstTriedId = slot.id;
    }

    const attemptTimeoutMs = legacy
      ? slot.timeoutMs
      : Math.min(slot.timeoutMs, remainingBudgetMs);

    try {
      const result = await invokeSlot(slot, args, attemptTimeoutMs);
      if (!legacy) {
        inMemoryCooldowns.delete(slot.id);
      }
      if (slot.tier === "paid") {
        // Note: Cloudflare KV is eventually consistent; use a Durable Object if strict atomic cross-isolate enforcement is required.
        try {
          await tryConsumePaidQuota(env, Date.now());
        } catch (err) {
          console.warn("Paid quota record failed:", err?.message || err);
        }
      }
      if (firstTriedId && firstTriedId !== slot.id) {
        return {
          response: {
            ...result,
            failoverFrom: firstTriedId,
          },
        };
      }
      return { response: result };
    } catch (err) {
      lastError = err;
      const isRetryable = err instanceof ProviderError ? err.retryable : true;
      if (!isRetryable) {
        throw err;
      }
      if (!legacy) {
        const cooldownMs = err?.status === 429 ? COOLDOWN_429_MS : COOLDOWN_ERROR_MS;
        inMemoryCooldowns.set(slot.id, Date.now() + cooldownMs);
      }
      return { skip: true };
    }
  };

  for (const slot of chain) {
    const now = Date.now();
    const remainingBudgetMs = deadlineAt - now;
    if (!legacy && remainingBudgetMs < MIN_ATTEMPT_BUDGET_MS) {
      break;
    }

    if (!legacy) {
      const cooldownUntil = inMemoryCooldowns.get(slot.id) || 0;
      if (cooldownUntil > now) {
        if (slot.tier !== "paid" && cooldownUntil < earliestCooldownUntil) {
          earliestCooldownUntil = cooldownUntil;
          earliestCooldownNonPaidSlot = slot;
        }
        continue;
      }
    }

    const outcome = await trySlot(slot, remainingBudgetMs);
    if (outcome.stop) {
      break;
    }
    if (outcome.response) {
      return outcome.response;
    }
  }

  // Half-open probe: if all non-paid slots were in cooldown and none were tried yet, probe the earliest-expiring one.
  if (!legacy && !lastError && earliestCooldownNonPaidSlot) {
    const remainingBudgetMs = deadlineAt - Date.now();
    if (remainingBudgetMs >= MIN_ATTEMPT_BUDGET_MS) {
      const probeOutcome = await trySlot(earliestCooldownNonPaidSlot, remainingBudgetMs);
      if (probeOutcome.response) {
        return probeOutcome.response;
      }
    }
  }

  if (lastError) {
    throw lastError;
  }

  throw new ProviderError("No available AI providers", {
    status: 503,
    retryable: true,
    provider: null,
    code: "no_providers_available",
  });
}
