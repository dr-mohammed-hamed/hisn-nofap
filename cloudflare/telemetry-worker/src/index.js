const MAX_BODY_BYTES = 256 * 1024; // 256 KB

function sanitizeSegment(raw, fallback) {
  const cleaned = String(raw || fallback)
    .replace(/[^a-zA-Z0-9._-]/g, "_")
    .slice(0, 48);
  return cleaned || fallback;
}

function generateReferenceCode() {
  const num = Math.floor(1000 + Math.random() * 9000);
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZ";
  const c1 = chars[Math.floor(Math.random() * chars.length)];
  const c2 = chars[Math.floor(Math.random() * chars.length)];
  return `HSN-${c1}${c2}${num}`;
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/logs") {
      return new Response(JSON.stringify({ ok: false, error: "not_found" }), {
        status: 404,
        headers: { "Content-Type": "application/json" },
      });
    }

    const expectedKey = env.HISN_CLIENT_KEY || "";
    const providedKey = request.headers.get("X-Hisn-Client-Key") || "";
    if (!expectedKey || providedKey !== expectedKey) {
      return new Response(JSON.stringify({ ok: false, error: "unauthorized" }), {
        status: 401,
        headers: { "Content-Type": "application/json" },
      });
    }

    const contentLength = Number(request.headers.get("Content-Length") || "0");
    if (contentLength > MAX_BODY_BYTES) {
      return new Response(JSON.stringify({ ok: false, error: "payload_too_large" }), {
        status: 413,
        headers: { "Content-Type": "application/json" },
      });
    }

    const bodyText = await request.text();
    const byteSize = new TextEncoder().encode(bodyText).length;
    if (byteSize === 0 || byteSize > MAX_BODY_BYTES) {
      return new Response(JSON.stringify({ ok: false, error: "invalid_payload_size" }), {
        status: 400,
        headers: { "Content-Type": "application/json" },
      });
    }

    const channel = sanitizeSegment(request.headers.get("X-Hisn-Channel"), "stable");
    const trigger = sanitizeSegment(request.headers.get("X-Hisn-Trigger"), "manual");
    const versionCode = sanitizeSegment(request.headers.get("X-Hisn-Version-Code"), "0");
    const deviceModel = sanitizeSegment(request.headers.get("X-Hisn-Device-Model"), "unknown");
    const installId = sanitizeSegment(request.headers.get("X-Hisn-Install-Id"), "anon");

    const dateDir = new Date().toISOString().slice(0, 10);
    const referenceCode = generateReferenceCode();
    const objectKey = `logs/${channel}/v${versionCode}/${dateDir}/${referenceCode}_${trigger}_${deviceModel}_${installId.slice(0, 8)}.md`;

    await env.LOGS_BUCKET.put(objectKey, bodyText, {
      httpMetadata: { contentType: "text/markdown; charset=utf-8" },
      customMetadata: {
        referenceCode,
        channel,
        trigger,
        versionCode,
        deviceModel,
        uploadedAt: new Date().toISOString(),
      },
    });

    return new Response(JSON.stringify({ ok: true, referenceCode }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  },
};
