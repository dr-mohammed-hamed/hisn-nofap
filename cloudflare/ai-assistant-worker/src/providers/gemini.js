// Primary provider: Google Gemini REST API (with static systemInstruction for Implicit Caching).

export class ProviderError extends Error {
  constructor(message, { status = 500, retryable = true, provider = "gemini", code = "provider_error" } = {}) {
    super(message);
    this.name = "ProviderError";
    this.status = status;
    this.retryable = retryable;
    this.provider = provider;
    this.code = code;
  }
}

export function buildThinkingConfig(modelName) {
  if (typeof modelName !== "string") return undefined;
  if (modelName.startsWith("gemini-3")) {
    return { thinkingLevel: "minimal" };
  }
  if (modelName.startsWith("gemini-2.5")) {
    return { thinkingBudget: 0 };
  }
  return undefined;
}

export async function callGemini({
  env,
  model,
  systemPrefix,
  history,
  userPrompt,
  fetchImpl = globalThis.fetch,
  timeoutMs = 25000,
}) {
  const apiKey = typeof env?.GEMINI_API_KEY === "string" ? env.GEMINI_API_KEY.trim() : "";
  if (!apiKey) {
    throw new ProviderError("Gemini API key not configured", {
      status: 500,
      retryable: true,
      provider: "gemini",
      code: "missing_api_key",
    });
  }

  const resolvedModel =
    (typeof model === "string" && model.trim()) ||
    (typeof env?.GEMINI_MODEL === "string" && env.GEMINI_MODEL.trim()) ||
    (typeof env?.GEMINI_PRIMARY_MODEL === "string" && env.GEMINI_PRIMARY_MODEL.trim()) ||
    "gemini-3.1-flash-lite";
  const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(resolvedModel)}:generateContent`;

  const contents = [];
  for (const item of history || []) {
    contents.push({
      role: item.role === "assistant" ? "model" : "user",
      parts: [{ text: item.content }],
    });
  }
  contents.push({
    role: "user",
    parts: [{ text: userPrompt }],
  });

  const generationConfig = {
    temperature: 0.35,
    maxOutputTokens: 1200,
  };
  const thinkingConfig = buildThinkingConfig(resolvedModel);
  if (thinkingConfig !== undefined) {
    generationConfig.thinkingConfig = thinkingConfig;
  }

  const payload = {
    systemInstruction: {
      parts: [{ text: systemPrefix }],
    },
    contents,
    generationConfig,
  };

  let response;
  try {
    response = await fetchImpl(endpoint, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-goog-api-key": apiKey,
      },
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch (err) {
    throw new ProviderError(`Gemini network/timeout error: ${err?.name || "Error"}`, {
      status: 504,
      retryable: true,
      provider: "gemini",
      code: err?.name === "TimeoutError" || err?.name === "AbortError" ? "timeout" : "network_error",
    });
  }

  if (!response.ok) {
    const retryable = response.status === 429 || response.status >= 500;
    throw new ProviderError(`Gemini HTTP ${response.status}`, {
      status: response.status,
      retryable,
      provider: "gemini",
      code: `http_${response.status}`,
    });
  }

  let data;
  try {
    data = await response.json();
  } catch {
    throw new ProviderError("Gemini returned invalid JSON", {
      status: 502,
      retryable: true,
      provider: "gemini",
      code: "invalid_json",
    });
  }
  const parts = data?.candidates?.[0]?.content?.parts;
  const text = Array.isArray(parts)
    ? parts.map((p) => (typeof p?.text === "string" ? p.text : "")).join("").trim()
    : "";

  if (!text) {
    throw new ProviderError("Gemini returned empty response", {
      status: 502,
      retryable: true,
      provider: "gemini",
      code: "empty_response",
    });
  }

  return { text, provider: "gemini", model: resolvedModel };
}
