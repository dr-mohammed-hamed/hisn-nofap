// Fallback provider: OpenAI-compatible Chat Completions API.
import { ProviderError } from "./gemini.js";

export function isOpenAiCompatConfigured(env) {
  const apiKey = typeof env?.OPENAI_COMPAT_API_KEY === "string" ? env.OPENAI_COMPAT_API_KEY.trim() : "";
  const baseUrl = typeof env?.OPENAI_COMPAT_BASE_URL === "string" ? env.OPENAI_COMPAT_BASE_URL.trim() : "";
  return Boolean(apiKey && baseUrl);
}

export function isOpenRouterConfigured(env) {
  const apiKey = typeof env?.OPENROUTER_API_KEY === "string" ? env.OPENROUTER_API_KEY.trim() : "";
  return Boolean(apiKey);
}

export async function callOpenAiCompat({
  env,
  apiKey,
  baseUrl,
  model,
  providerId = "openai_compat",
  promptCache = false,
  isOpenRouter = false,
  systemPrefix,
  history,
  userPrompt,
  fetchImpl = globalThis.fetch,
  timeoutMs = 25000,
}) {
  const resolvedApiKey =
    (typeof apiKey === "string" && apiKey.trim()) ||
    (typeof env?.OPENAI_COMPAT_API_KEY === "string" ? env.OPENAI_COMPAT_API_KEY.trim() : "");
  const resolvedBaseUrl = (
    (typeof baseUrl === "string" && baseUrl.trim()) ||
    (typeof env?.OPENAI_COMPAT_BASE_URL === "string" ? env.OPENAI_COMPAT_BASE_URL.trim() : "")
  ).replace(/\/+$/, "");

  if (!resolvedApiKey || !resolvedBaseUrl) {
    throw new ProviderError("OpenAI-compatible fallback not configured", {
      status: 500,
      retryable: false,
      provider: providerId,
      code: "not_configured",
    });
  }

  const resolvedModel =
    (typeof model === "string" && model.trim()) ||
    (typeof env?.OPENAI_COMPAT_MODEL === "string" && env.OPENAI_COMPAT_MODEL.trim()) ||
    "gpt-4o-mini";
  const endpoint = `${resolvedBaseUrl}/chat/completions`;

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
  messages.push({ role: "user", content: userPrompt });

  const headers = {
    "Content-Type": "application/json",
    Authorization: `Bearer ${resolvedApiKey}`,
  };
  if (isOpenRouter || resolvedBaseUrl.includes("openrouter.ai")) {
    headers["HTTP-Referer"] = "https://hisn.uk";
    headers["X-Title"] = "Hisn AI Assistant";
  }

  let response;
  try {
    response = await fetchImpl(endpoint, {
      method: "POST",
      headers,
      body: JSON.stringify({
        model: resolvedModel,
        messages,
        temperature: 0.35,
        max_tokens: 1200,
      }),
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch (err) {
    throw new ProviderError(`OpenAI-compat network/timeout error: ${err?.name || "Error"}`, {
      status: 504,
      retryable: true,
      provider: providerId,
      code: err?.name === "TimeoutError" || err?.name === "AbortError" ? "timeout" : "network_error",
    });
  }

  if (!response.ok) {
    await response.body?.cancel?.().catch(() => {});
    const retryable = response.status === 429 || response.status >= 500;
    throw new ProviderError(`OpenAI-compat HTTP ${response.status}`, {
      status: response.status,
      retryable,
      provider: providerId,
      code: `http_${response.status}`,
    });
  }

  let data;
  try {
    data = await response.json();
  } catch {
    throw new ProviderError("OpenAI-compat returned invalid JSON", {
      status: 502,
      retryable: true,
      provider: providerId,
      code: "invalid_json",
    });
  }
  const content = data?.choices?.[0]?.message?.content;
  const text = typeof content === "string" ? content.trim() : "";

  if (!text) {
    throw new ProviderError("OpenAI-compat returned empty response", {
      status: 502,
      retryable: true,
      provider: providerId,
      code: "empty_response",
    });
  }

  return { text, provider: providerId, model: resolvedModel };
}
