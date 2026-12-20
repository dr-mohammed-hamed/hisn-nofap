// Shared HTTP utilities and ProviderError for AI provider drivers.

export const DEFAULT_MAX_PROVIDER_RESPONSE_BYTES = 512 * 1024; // 512 KiB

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

export async function readBoundedJson(
  response,
  {
    maxBytes = DEFAULT_MAX_PROVIDER_RESPONSE_BYTES,
    provider = null,
    model = null,
    label = "Provider",
  } = {}
) {
  const rawContentLength = response?.headers?.get?.("Content-Length");
  if (rawContentLength !== null && rawContentLength !== undefined && rawContentLength !== "") {
    const contentLength = Number(rawContentLength);
    if (Number.isFinite(contentLength) && contentLength > maxBytes) {
      await response.body?.cancel?.().catch(() => {});
      throw new ProviderError(`${label} response exceeded size limit`, {
        status: 502,
        retryable: true,
        provider,
        model,
        code: "response_too_large",
      });
    }
  }

  let text;
  if (response?.body && typeof response.body.getReader === "function") {
    const reader = response.body.getReader();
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
          throw new ProviderError(`${label} response exceeded size limit`, {
            status: 502,
            retryable: true,
            provider,
            model,
            code: "response_too_large",
          });
        }
        chunks.push(value);
      }
    } finally {
      reader.releaseLock?.();
    }

    let merged;
    if (chunks.length === 0) {
      merged = new Uint8Array(0);
    } else if (chunks.length === 1) {
      merged = chunks[0];
    } else {
      merged = new Uint8Array(totalBytes);
      let offset = 0;
      for (const chunk of chunks) {
        merged.set(chunk, offset);
        offset += chunk.byteLength;
      }
    }

    try {
      text = new TextDecoder("utf-8", { fatal: true }).decode(merged);
    } catch {
      throw new ProviderError(`${label} returned invalid UTF-8`, {
        status: 502,
        retryable: true,
        provider,
        model,
        code: "invalid_json",
      });
    }
  } else if (typeof response?.text === "function") {
    try {
      text = await response.text();
    } catch {
      throw new ProviderError(`${label} returned unreadable response`, {
        status: 502,
        retryable: true,
        provider,
        model,
        code: "invalid_json",
      });
    }
    if (new TextEncoder().encode(text).byteLength > maxBytes) {
      throw new ProviderError(`${label} response exceeded size limit`, {
        status: 502,
        retryable: true,
        provider,
        model,
        code: "response_too_large",
      });
    }
  } else if (typeof response?.json === "function") {
    try {
      return await response.json();
    } catch {
      throw new ProviderError(`${label} returned invalid JSON`, {
        status: 502,
        retryable: true,
        provider,
        model,
        code: "invalid_json",
      });
    }
  } else {
    throw new ProviderError(`${label} returned invalid JSON`, {
      status: 502,
      retryable: true,
      provider,
      model,
      code: "invalid_json",
    });
  }

  try {
    return JSON.parse(text);
  } catch {
    throw new ProviderError(`${label} returned invalid JSON`, {
      status: 502,
      retryable: true,
      provider,
      model,
      code: "invalid_json",
    });
  }
}
