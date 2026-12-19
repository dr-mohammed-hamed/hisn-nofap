// Paid-first multi-provider router with automatic failover to emergency free Gemini,
// per-model capability profiles, account-wide OpenRouter cooldown on 402/401/403,
// total 40s deadline budget (leaving 5s margin inside Android's 45s read timeout),
// and KV-backed PAID_DAILY_CAP enforcement.
import { callGemini, ProviderError } from "./gemini.js";
import { callOpenAiCompat, isOpenRouterConfigured } from "./openai_compat.js";
import { canUsePaidQuota, tryConsumePaidQuota } from "../security.js";

export const TOTAL_DEADLINE_MS = 40_000;
export const MIN_ATTEMPT_BUDGET_MS = 4_000;
const SLOT_TIMEOUT_MS = 10_000;
const COOLDOWN_429_MS = 60_000;
const COOLDOWN_ERROR_MS = 30_000;
const COOLDOWN_CONFIG_MS = 300_000; // 5 min for 404/no ZDR endpoint
const COOLDOWN_ACCOUNT_MS = 300_000; // 5 min for OpenRouter 402/401/403
const OPENROUTER_ACCOUNT_KEY = "__openrouter_account__";

const inMemoryCooldowns = new Map();

export function resetProviderCooldowns() {
  inMemoryCooldowns.clear();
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

function buildModelProfile(modelName, { includeMemoryUpdate = false } = {}) {
  const normalized = trimOrEmpty(modelName).toLowerCase();
  // Anthropic Claude 5.5 models require adaptive thinking (reject enabled:false/effort:"none")
  // and reject non-default sampling params (temperature/top_p/top_k).
  if (normalized.startsWith("anthropic/claude-haiku-5.5") || normalized.includes("haiku-5.5")) {
    return {
      omitTemperature: true,
      reasoning: { effort: "low", exclude: true },
      maxTokens: includeMemoryUpdate ? 1800 : 1300,
    };
  }
  return {
    omitTemperature: false,
    reasoning: { effort: "none", exclude: true },
    maxTokens: includeMemoryUpdate ? 1400 : 950,
  };
}

export function resolveProviderChain(env, { includeMemoryUpdate = false } = {}) {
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
      const profile = buildModelProfile(candidate.model, { includeMemoryUpdate });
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
        timeoutMs: SLOT_TIMEOUT_MS,
        omitTemperature: profile.omitTemperature,
        reasoning: profile.reasoning,
        maxTokens: profile.maxTokens,
      });
    }
  }

  if (isGeminiConfigured(env)) {
    const emergencyModel = trimOrEmpty(env?.GEMINI_EMERGENCY_MODEL) || "gemini-2.5-flash";
    chain.push({
      id: "gemini_emergency",
      driver: "gemini",
      accountGroup: null,
      model: emergencyModel,
      tier: "free",
      timeoutMs: SLOT_TIMEOUT_MS,
      maxTokens: includeMemoryUpdate ? 1400 : 950,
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
      env: args.env,
      model: slot.model,
      providerId: slot.id,
      systemPrefix: args.systemPrefix,
      history: args.history,
      userPrompt: args.userPrompt,
      maxOutputTokens: slot.maxTokens,
      temperature: 0.35,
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
      maxTokens: slot.maxTokens,
      hashedSessionId: args.hashedSessionId,
      systemPrefix: args.systemPrefix,
      history: args.history,
      userPrompt: args.userPrompt,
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
  const { env, includeMemoryUpdate = false } = args;
  const chain = resolveProviderChain(env, { includeMemoryUpdate });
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
  let paidQuotaChecked = false;
  let paidQuotaAllowed = false;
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

  const checkPaidQuotaOnce = async (now) => {
    if (paidQuotaChecked) return paidQuotaAllowed;
    paidQuotaChecked = true;
    try {
      const quota = await canUsePaidQuota(env, now);
      paidQuotaAllowed = Boolean(quota.allowed);
      paidSkipReason = quota.reason || null;
    } catch {
      paidQuotaAllowed = false;
      paidSkipReason = "paid_quota_check_failed";
    }
    return paidQuotaAllowed;
  };

  const trySlot = async (slot, remainingBudgetMs) => {
    if (!firstTriedId) {
      firstTriedId = slot.id;
    }

    const attemptTimeoutMs = Math.min(slot.timeoutMs, remainingBudgetMs);
    try {
      const result = await invokeSlot(slot, args, attemptTimeoutMs);
      inMemoryCooldowns.delete(slot.id);
      if (slot.accountGroup) {
        inMemoryCooldowns.delete(slot.accountGroup);
      }

      if (slot.tier === "paid") {
        // KV is eventually consistent; use a Durable Object if strict atomic enforcement is needed.
        try {
          await tryConsumePaidQuota(env, Date.now());
        } catch (err) {
          console.warn("Paid quota record failed:", err?.message || err);
        }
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
          failoverFrom: firstTriedId && firstTriedId !== slot.id ? firstTriedId : null,
          attempts,
        },
      };
    } catch (err) {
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
      inMemoryCooldowns.set(slot.id, Date.now() + getSlotCooldownMs(err));
      return { skip: true };
    }
  };

  for (const slot of chain) {
    const now = Date.now();
    const remainingBudgetMs = deadlineAt - now;
    if (remainingBudgetMs < MIN_ATTEMPT_BUDGET_MS) {
      break;
    }

    if (slot.tier === "paid") {
      const allowed = await checkPaidQuotaOnce(now);
      if (!allowed) {
        continue;
      }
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
    const paidOk = earliestCooldownSlot.tier !== "paid" || paidQuotaAllowed;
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
