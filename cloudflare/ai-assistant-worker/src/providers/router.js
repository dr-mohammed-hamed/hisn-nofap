// Multi-provider router with automatic failover on 429/5xx/timeout.
import { callGemini, ProviderError } from "./gemini.js";
import { callOpenAiCompat, isOpenAiCompatConfigured } from "./openai_compat.js";

function isProviderConfigured(name, env) {
  if (name === "gemini") {
    return Boolean(typeof env?.GEMINI_API_KEY === "string" && env.GEMINI_API_KEY.trim());
  }
  if (name === "openai_compat") {
    return isOpenAiCompatConfigured(env);
  }
  return false;
}

async function invokeProvider(name, args) {
  if (name === "gemini") return callGemini(args);
  if (name === "openai_compat") return callOpenAiCompat(args);
  throw new ProviderError(`Unknown provider: ${name}`, {
    status: 500,
    retryable: false,
    provider: name,
    code: "unknown_provider",
  });
}

export async function routeChatCompletion(args) {
  const { env } = args;
  const primary = (typeof env?.PRIMARY_PROVIDER === "string" && env.PRIMARY_PROVIDER.trim()) || "gemini";
  const fallback = (typeof env?.FALLBACK_PROVIDER === "string" && env.FALLBACK_PROVIDER.trim()) || "openai_compat";

  try {
    return await invokeProvider(primary, args);
  } catch (primaryErr) {
    const canFailover =
      fallback &&
      fallback !== primary &&
      isProviderConfigured(fallback, env) &&
      (primaryErr instanceof ProviderError ? primaryErr.retryable : true);

    if (!canFailover) {
      throw primaryErr;
    }

    const fallbackResult = await invokeProvider(fallback, args);
    return {
      ...fallbackResult,
      failoverFrom: primary,
    };
  }
}
