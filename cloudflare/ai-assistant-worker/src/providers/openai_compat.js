// Fallback provider: OpenAI-compatible Chat Completions API.
import { ProviderError } from "./gemini.js";

export function isOpenAiCompatConfigured(env) {
  const apiKey = typeof env?.OPENAI_COMPAT_API_KEY === "string" ? env.OPENAI_COMPAT_API_KEY.trim() : "";
  const baseUrl = typeof env?.OPENAI_COMPAT_BASE_URL === "string" ? env.OPENAI_COMPAT_BASE_URL.trim() : "";
  return Boolean(apiKey && baseUrl);
}

export async function callOpenAiCompat({
  env,
  systemPrefix,
  history,
  userPrompt,
  fetchImpl = globalThis.fetch,
  timeoutMs = 25000,
}) {
  const apiKey = typeof env?.OPENAI_COMPAT_API_KEY === "string" ? env.OPENAI_COMPAT_API_KEY.trim() : "";
  const baseUrl = typeof env?.OPENAI_COMPAT_BASE_URL === "string" ? env.OPENAI_COMPAT_BASE_URL.trim().replace(/\/+$/, "") : "";
  if (!apiKey || !baseUrl) {
    throw new ProviderError("OpenAI-compatible fallback not configured", {
      status: 500,
      retryable: false,
      provider: "openai_compat",
      code: "not_configured",
    });
  }

  const model = (typeof env?.OPENAI_COMPAT_MODEL === "string" && env.OPENAI_COMPAT_MODEL.trim()) || "gpt-4o-mini";
  const endpoint = `${baseUrl}/chat/completions`;

  const messages = [{ role: "system", content: systemPrefix }];
  for (const item of history || []) {
    messages.push({
      role: item.role === "assistant" ? "assistant" : "user",
      content: item.content,
    });
  }
  messages.push({ role: "user", content: userPrompt });

  let response;
  try {
    response = await fetchImpl(endpoint, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${apiKey}`,
      },
      body: JSON.stringify({
        model,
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
      provider: "openai_compat",
      code: err?.name === "TimeoutError" || err?.name === "AbortError" ? "timeout" : "network_error",
    });
  }

  if (!response.ok) {
    const retryable = response.status === 429 || response.status >= 500;
    throw new ProviderError(`OpenAI-compat HTTP ${response.status}`, {
      status: response.status,
      retryable,
      provider: "openai_compat",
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
      provider: "openai_compat",
      code: "invalid_json",
    });
  }
  const content = data?.choices?.[0]?.message?.content;
  const text = typeof content === "string" ? content.trim() : "";

  if (!text) {
    throw new ProviderError("OpenAI-compat returned empty response", {
      status: 502,
      retryable: false,
      provider: "openai_compat",
      code: "empty_response",
    });
  }

  return { text, provider: "openai_compat", model };
}
