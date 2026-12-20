// OpenRouter / OpenAI-compatible Chat Completions provider
// with prompt caching, reasoning suppression/control, privacy routing, and usage extraction.
import { ProviderError, readBoundedJson } from "./http_utils.js";

export function isOpenRouterConfigured(env) {
  const apiKey = typeof env?.OPENROUTER_API_KEY === "string" ? env.OPENROUTER_API_KEY.trim() : "";
  return Boolean(apiKey);
}

function toNonNegInt(value) {
  return typeof value === "number" && Number.isFinite(value) && value > 0 ? Math.trunc(value) : 0;
}

function toNonNegFloat(value) {
  return typeof value === "number" && Number.isFinite(value) && value > 0 ? value : 0;
}

export function extractOpenAiCompatUsage(data) {
  const usage = data?.usage;
  if (!usage || typeof usage !== "object") {
    return {
      promptTokens: 0,
      cachedTokens: 0,
      cacheWriteTokens: 0,
      completionTokens: 0,
      reasoningTokens: 0,
      costUsd: 0,
    };
  }
  const promptDetails = usage.prompt_tokens_details || usage.input_tokens_details || {};
  const completionDetails = usage.completion_tokens_details || usage.output_tokens_details || {};
  return {
    promptTokens: toNonNegInt(usage.prompt_tokens ?? usage.input_tokens),
    cachedTokens: toNonNegInt(promptDetails.cached_tokens),
    cacheWriteTokens: toNonNegInt(promptDetails.cache_write_tokens),
    completionTokens: toNonNegInt(usage.completion_tokens ?? usage.output_tokens),
    reasoningTokens: toNonNegInt(completionDetails.reasoning_tokens),
    costUsd: toNonNegFloat(usage.cost),
  };
}

export async function callOpenAiCompat({
  apiKey,
  baseUrl,
  model,
  providerId = "openrouter",
  tier = "paid",
  promptCache = true,
  isOpenRouter = true,
  zdrEnabled = false,
  reasoning = undefined,
  omitTemperature = false,
  temperature = 0.35,
  maxTokens = 950,
  hashedSessionId = null,
  systemPrefix,
  history,
  userPrompt,
  images = [],
  fetchImpl = globalThis.fetch,
  timeoutMs = 10_000,
}) {
  const resolvedApiKey = typeof apiKey === "string" ? apiKey.trim() : "";
  const resolvedBaseUrl = (typeof baseUrl === "string" ? baseUrl.trim() : "").replace(/\/+$/, "");

  if (!resolvedApiKey || !resolvedBaseUrl) {
    throw new ProviderError("OpenRouter provider not configured", {
      status: 500,
      retryable: true,
      provider: providerId,
      model,
      code: "not_configured",
      accountWide: true,
    });
  }

  const endpoint = `${resolvedBaseUrl}/chat/completions`;
  let parsedEndpointUrl;
  try {
    parsedEndpointUrl = new URL(endpoint);
  } catch {
    throw new ProviderError("OpenRouter base URL is invalid", {
      status: 500,
      retryable: false,
      provider: providerId,
      model,
      code: "invalid_base_url",
    });
  }
  if (parsedEndpointUrl.protocol !== "https:") {
    throw new ProviderError("OpenRouter base URL must use HTTPS", {
      status: 500,
      retryable: false,
      provider: providerId,
      model,
      code: "invalid_base_url",
    });
  }

  const systemMessage = promptCache
    ? {
        role: "system",
        content: [
          {
            type: "text",
            text: systemPrefix,
            cache_control: { type: "ephemeral" },
          },
        ],
      }
    : { role: "system", content: systemPrefix };

  const messages = [systemMessage];
  for (const item of history || []) {
    messages.push({
      role: item.role === "assistant" ? "assistant" : "user",
      content: item.content,
    });
  }
  const hasImages = Array.isArray(images) && images.length > 0;
  const userContent = hasImages
    ? [
        { type: "text", text: userPrompt },
        ...images.map((img) => ({
          type: "image_url",
          image_url: {
            url: `data:${img.mimeType};base64,${img.dataBase64}`,
          },
        })),
      ]
    : userPrompt;
  messages.push({ role: "user", content: userContent });

  const body = {
    model,
    messages,
    max_tokens: maxTokens,
  };

  if (!omitTemperature) {
    body.temperature = temperature;
  }

  if (reasoning && typeof reasoning === "object") {
    body.reasoning = reasoning;
  }

  const openRouterMode =
    isOpenRouter ||
    parsedEndpointUrl.hostname === "openrouter.ai" ||
    parsedEndpointUrl.hostname.endsWith(".openrouter.ai");
  const headers = {
    "Content-Type": "application/json",
    Authorization: `Bearer ${resolvedApiKey}`,
  };

  if (openRouterMode) {
    headers["HTTP-Referer"] = "https://hisn.uk";
    headers["X-Title"] = "Hisn AI Assistant";

    const providerPolicy = { data_collection: "deny" };
    if (zdrEnabled) {
      providerPolicy.zdr = true;
    }
    body.provider = providerPolicy;

    if (typeof hashedSessionId === "string" && hashedSessionId.trim()) {
      body.session_id = hashedSessionId.trim().slice(0, 64);
    }
  }

  let response;
  try {
    response = await fetchImpl(endpoint, {
      method: "POST",
      headers,
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch (err) {
    throw new ProviderError(`OpenRouter network/timeout error: ${err?.name || "Error"}`, {
      status: 504,
      retryable: true,
      provider: providerId,
      model,
      code: err?.name === "TimeoutError" || err?.name === "AbortError" ? "timeout" : "network_error",
    });
  }

  if (!response.ok) {
    await response.body?.cancel?.().catch(() => {});
    const status = response.status;
    // Account-level failures on OpenRouter (out of credits or invalid/forbidden key)
    // should cool down the whole OpenRouter account group and jump straight to Gemini.
    const accountWide = openRouterMode && (status === 402 || status === 401 || status === 403);
    // Allow failover on 400 (model-specific parameter rejection), 401/402/403, 404 (no ZDR/slug), 413/422 (payload/schema rejection), 429, 5xx.
    const retryable =
      accountWide ||
      status === 400 ||
      status === 404 ||
      status === 413 ||
      status === 422 ||
      status === 429 ||
      status >= 500;
    throw new ProviderError(`OpenRouter HTTP ${status}`, {
      status,
      retryable,
      provider: providerId,
      model,
      code: `http_${status}`,
      accountWide,
    });
  }

  const data = await readBoundedJson(response, {
    provider: providerId,
    model,
    label: "OpenRouter",
  });

  const content = data?.choices?.[0]?.message?.content;
  const text = typeof content === "string" ? content.trim() : "";
  const usage = extractOpenAiCompatUsage(data);

  if (!text) {
    throw new ProviderError("OpenRouter returned empty response", {
      status: 502,
      retryable: true,
      provider: providerId,
      model,
      code: "empty_response",
      usage,
    });
  }

  return {
    text,
    provider: providerId,
    model,
    tier,
    usage,
  };
}
