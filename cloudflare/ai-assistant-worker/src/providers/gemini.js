// Emergency free fallback provider: Google Gemini REST API
// (static systemInstruction for Gemini Implicit Caching + thinkingBudget: 0).

export class ProviderError extends Error {
  constructor(
    message,
    {
      status = 500,
      retryable = true,
      provider = "gemini",
      model = null,
      code = "provider_error",
      accountWide = false,
      usage = null,
    } = {}
  ) {
    super(message);
    this.name = "ProviderError";
    this.status = status;
    this.retryable = retryable;
    this.provider = provider;
    this.model = model;
    this.code = code;
    this.accountWide = accountWide;
    this.usage = usage;
  }
}

export function buildThinkingConfig(modelName) {
  if (typeof modelName !== "string") return undefined;
  if (modelName.startsWith("gemini-2.5")) {
    return { thinkingBudget: 0 };
  }
  if (modelName.startsWith("gemini-3")) {
    return { thinkingLevel: "minimal" };
  }
  return undefined;
}

function extractGeminiUsage(data) {
  const meta = data?.usageMetadata;
  if (!meta || typeof meta !== "object") {
    return {
      promptTokens: 0,
      cachedTokens: 0,
      cacheWriteTokens: 0,
      completionTokens: 0,
      reasoningTokens: 0,
      costUsd: 0,
    };
  }
  const toNonNegInt = (v) => (typeof v === "number" && Number.isFinite(v) && v > 0 ? Math.trunc(v) : 0);
  return {
    promptTokens: toNonNegInt(meta.promptTokenCount),
    cachedTokens: toNonNegInt(meta.cachedContentTokenCount),
    cacheWriteTokens: 0,
    completionTokens: toNonNegInt(meta.candidatesTokenCount),
    reasoningTokens: toNonNegInt(meta.thoughtsTokenCount),
    costUsd: 0,
  };
}

export async function callGemini({
  env,
  model,
  providerId = "gemini_emergency",
  systemPrefix,
  history,
  userPrompt,
  maxOutputTokens = 950,
  temperature = 0.35,
  fetchImpl = globalThis.fetch,
  timeoutMs = 10_000,
}) {
  const apiKey = typeof env?.GEMINI_API_KEY === "string" ? env.GEMINI_API_KEY.trim() : "";
  const resolvedModel =
    (typeof model === "string" && model.trim()) ||
    (typeof env?.GEMINI_EMERGENCY_MODEL === "string" && env.GEMINI_EMERGENCY_MODEL.trim()) ||
    "gemini-2.5-flash";

  if (!apiKey) {
    throw new ProviderError("Gemini API key not configured", {
      status: 500,
      retryable: true,
      provider: providerId,
      model: resolvedModel,
      code: "missing_api_key",
    });
  }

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
    temperature,
    maxOutputTokens,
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
      provider: providerId,
      model: resolvedModel,
      code: err?.name === "TimeoutError" || err?.name === "AbortError" ? "timeout" : "network_error",
    });
  }

  if (!response.ok) {
    await response.body?.cancel?.().catch(() => {});
    const retryable = response.status === 429 || response.status >= 500;
    throw new ProviderError(`Gemini HTTP ${response.status}`, {
      status: response.status,
      retryable,
      provider: providerId,
      model: resolvedModel,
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
      provider: providerId,
      model: resolvedModel,
      code: "invalid_json",
    });
  }

  const parts = data?.candidates?.[0]?.content?.parts;
  const text = Array.isArray(parts)
    ? parts.map((p) => (typeof p?.text === "string" ? p.text : "")).join("").trim()
    : "";
  const usage = extractGeminiUsage(data);

  if (!text) {
    throw new ProviderError("Gemini returned empty response", {
      status: 502,
      retryable: true,
      provider: providerId,
      model: resolvedModel,
      code: "empty_response",
      usage,
    });
  }

  return {
    text,
    provider: providerId,
    model: resolvedModel,
    tier: "free",
    usage,
  };
}
