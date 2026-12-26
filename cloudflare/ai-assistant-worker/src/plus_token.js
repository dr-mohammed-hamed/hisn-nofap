// Stateless Ed25519 Hisn Plus entitlement token verification (zero dependencies).
// Matches cloudflare/hisn-plus-worker/src/crypto.js byte-for-byte.
// Works in both Cloudflare Workers and Node.js 20+ via Web Crypto API.

const TEXT_ENCODER = new TextEncoder();
const TEXT_DECODER = new TextDecoder();
const MAX_TOKEN_LENGTH = 2048;

// ASN.1 DER SubjectPublicKeyInfo prefix for raw 32-byte Ed25519 public keys.
const ED25519_SPKI_PREFIX = new Uint8Array([
  0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
]);

function base64Decode(b64) {
  if (typeof b64 !== "string") {
    throw new TypeError("Expected base64 string");
  }
  const clean = b64.trim();
  const binary = atob(clean);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

function base64UrlEncode(bytes) {
  let binary = "";
  const chunkSize = 0x8000;
  for (let i = 0; i < bytes.length; i += chunkSize) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunkSize));
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function base64UrlDecode(b64url) {
  if (typeof b64url !== "string" || !/^[A-Za-z0-9_-]+$/.test(b64url)) {
    throw new TypeError("Invalid base64url string");
  }
  const padded = b64url.replace(/-/g, "+").replace(/_/g, "/");
  const padLen = (4 - (padded.length % 4)) % 4;
  const bytes = base64Decode(padded + "=".repeat(padLen));
  if (base64UrlEncode(bytes) !== b64url) {
    throw new TypeError("Non-canonical base64url string");
  }
  return bytes;
}

function rawOrSpkiToSpkiDer(keyBytes) {
  if (keyBytes.length === 32) {
    const spki = new Uint8Array(ED25519_SPKI_PREFIX.length + 32);
    spki.set(ED25519_SPKI_PREFIX, 0);
    spki.set(keyBytes, ED25519_SPKI_PREFIX.length);
    return spki;
  }
  if (keyBytes.length === 44) {
    for (let i = 0; i < ED25519_SPKI_PREFIX.length; i++) {
      if (keyBytes[i] !== ED25519_SPKI_PREFIX[i]) {
        throw new Error("Invalid Ed25519 SPKI prefix");
      }
    }
    return keyBytes;
  }
  throw new Error("Ed25519 public key must be 32 (raw) or 44 (SPKI) bytes");
}

async function verifyEd25519Bytes(payloadBytes, signatureBytes, rawOrSpkiPublicKeyB64) {
  try {
    if (!(signatureBytes instanceof Uint8Array) || signatureBytes.length !== 64) {
      return false;
    }
    const keyBytes = base64Decode(rawOrSpkiPublicKeyB64);
    const spkiBytes = rawOrSpkiToSpkiDer(keyBytes);
    const key = await crypto.subtle.importKey(
      "spki",
      spkiBytes,
      { name: "Ed25519" },
      false,
      ["verify"]
    );
    return await crypto.subtle.verify({ name: "Ed25519" }, key, signatureBytes, payloadBytes);
  } catch {
    return false;
  }
}

function fail(reason) {
  return { isPlus: false, planId: null, expiresAtMs: null, reason };
}

/**
 * Verifies the `X-Hisn-Plus-Token` header statelessly.
 * NEVER throws; invalid/expired/missing tokens gracefully fall back to Free tier.
 *
 * @param {string|null|undefined} tokenHeader
 * @param {string|null|undefined} publicKeyB64 - raw 32-byte or 44-byte SPKI base64
 * @param {string|null|undefined} expectedInstallId - safeInstallId for strict device binding
 * @param {number} [nowMs]
 * @returns {Promise<{ isPlus: boolean, planId: string|null, expiresAtMs: number|null, reason: string|null }>}
 */
export async function verifyPlusTokenHeader(
  tokenHeader,
  publicKeyB64,
  expectedInstallId,
  nowMs = Date.now()
) {
  if (typeof publicKeyB64 !== "string" || !publicKeyB64.trim()) {
    return fail("public_key_not_configured");
  }
  if (typeof tokenHeader !== "string" || !tokenHeader.trim()) {
    return fail("missing_token");
  }
  const token = tokenHeader.trim();
  if (token.length > MAX_TOKEN_LENGTH) {
    return fail("token_too_long");
  }
  const parts = token.split(".");
  if (parts.length !== 2 || !parts[0] || !parts[1]) {
    return fail("malformed_token");
  }

  let payloadBytes;
  let sigBytes;
  try {
    payloadBytes = base64UrlDecode(parts[0]);
    sigBytes = base64UrlDecode(parts[1]);
  } catch {
    return fail("invalid_encoding");
  }

  const sigOk = await verifyEd25519Bytes(
    TEXT_ENCODER.encode(parts[0]),
    sigBytes,
    publicKeyB64
  );
  if (!sigOk) {
    return fail("invalid_signature");
  }

  let payload;
  try {
    payload = JSON.parse(TEXT_DECODER.decode(payloadBytes));
  } catch {
    return fail("invalid_json");
  }

  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    return fail("invalid_payload");
  }
  if (payload.v !== 1) {
    return fail("unsupported_version");
  }
  if (payload.tier !== "plus") {
    return fail("invalid_tier");
  }
  if (typeof payload.exp !== "number" || !Number.isFinite(payload.exp) || payload.exp <= nowMs) {
    return fail("expired");
  }
  const tokenInstallId =
    typeof payload.sub === "string" && payload.sub
      ? payload.sub
      : typeof payload.iid === "string" && payload.iid
        ? payload.iid
        : "";
  if (
    typeof expectedInstallId !== "string" ||
    !expectedInstallId ||
    expectedInstallId === "anon" ||
    !tokenInstallId ||
    tokenInstallId === "anon" ||
    tokenInstallId !== expectedInstallId
  ) {
    return fail("install_id_mismatch");
  }

  const planId =
    typeof payload.plan === "string" && payload.plan
      ? payload.plan
      : typeof payload.planId === "string" && payload.planId
        ? payload.planId
        : null;

  return {
    isPlus: true,
    planId,
    expiresAtMs: payload.exp,
    reason: null,
  };
}
