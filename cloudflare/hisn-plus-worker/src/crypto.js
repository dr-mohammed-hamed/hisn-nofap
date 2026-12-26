// Zero-dependency Web Crypto helpers for Hisn Plus (Workers & Node.js 20+).
// Uses Ed25519 signing/verification and SHA-256 constant-time equality.

const TEXT_ENCODER = new TextEncoder();
const TEXT_DECODER = new TextDecoder();

// ASN.1 DER SubjectPublicKeyInfo prefix for raw 32-byte Ed25519 public keys.
const ED25519_SPKI_PREFIX = new Uint8Array([
  0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
]);

export function base64Encode(bytes) {
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let binary = "";
  const chunkSize = 0x8000;
  for (let i = 0; i < arr.length; i += chunkSize) {
    binary += String.fromCharCode(...arr.subarray(i, i + chunkSize));
  }
  return btoa(binary);
}

export function base64Decode(b64) {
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

export function base64UrlEncode(bytes) {
  return base64Encode(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function base64UrlDecode(b64url) {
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

export async function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") {
    return false;
  }
  const [hashA, hashB] = await Promise.all([
    crypto.subtle.digest("SHA-256", TEXT_ENCODER.encode(a)),
    crypto.subtle.digest("SHA-256", TEXT_ENCODER.encode(b)),
  ]);
  const bytesA = new Uint8Array(hashA);
  const bytesB = new Uint8Array(hashB);
  if (bytesA.length !== bytesB.length) return false;
  let diff = 0;
  for (let i = 0; i < bytesA.length; i++) {
    diff |= bytesA[i] ^ bytesB[i];
  }
  return diff === 0;
}

function toUint8Array(input) {
  if (input instanceof Uint8Array) return input;
  if (input instanceof ArrayBuffer) return new Uint8Array(input);
  if (typeof input === "string") return TEXT_ENCODER.encode(input);
  throw new TypeError("Expected Uint8Array, ArrayBuffer, or string");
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

export async function signEd25519Bytes(payloadBytes, pkcs8PrivateKeyB64) {
  const payload = toUint8Array(payloadBytes);
  const pkcs8Bytes = base64Decode(pkcs8PrivateKeyB64);
  const key = await crypto.subtle.importKey(
    "pkcs8",
    pkcs8Bytes,
    { name: "Ed25519" },
    false,
    ["sign"]
  );
  const sigBuffer = await crypto.subtle.sign({ name: "Ed25519" }, key, payload);
  return new Uint8Array(sigBuffer);
}

export async function verifyEd25519Bytes(payloadBytes, signatureBytes, rawOrSpkiPublicKeyB64) {
  try {
    const payload = toUint8Array(payloadBytes);
    const sig = toUint8Array(signatureBytes);
    if (sig.length !== 64) return false;
    const keyBytes = base64Decode(rawOrSpkiPublicKeyB64);
    const spkiBytes = rawOrSpkiToSpkiDer(keyBytes);
    const key = await crypto.subtle.importKey(
      "spki",
      spkiBytes,
      { name: "Ed25519" },
      false,
      ["verify"]
    );
    return await crypto.subtle.verify({ name: "Ed25519" }, key, sig, payload);
  } catch {
    return false;
  }
}

export async function signEntitlementToken(payloadObj, pkcs8PrivateKeyB64) {
  const payloadJson = JSON.stringify(payloadObj);
  const payloadB64Url = base64UrlEncode(TEXT_ENCODER.encode(payloadJson));
  const sigBytes = await signEd25519Bytes(TEXT_ENCODER.encode(payloadB64Url), pkcs8PrivateKeyB64);
  return `${payloadB64Url}.${base64UrlEncode(sigBytes)}`;
}

export async function verifyEntitlementToken(token, publicKeyB64, nowMs = Date.now()) {
  if (typeof token !== "string" || !publicKeyB64) {
    return { valid: false, payload: null, reason: "missing_token_or_key" };
  }
  const parts = token.split(".");
  if (parts.length !== 2 || !parts[0] || !parts[1]) {
    return { valid: false, payload: null, reason: "malformed_token" };
  }
  let payloadBytes;
  let sigBytes;
  try {
    payloadBytes = base64UrlDecode(parts[0]);
    sigBytes = base64UrlDecode(parts[1]);
  } catch {
    return { valid: false, payload: null, reason: "invalid_encoding" };
  }
  const sigOk = await verifyEd25519Bytes(TEXT_ENCODER.encode(parts[0]), sigBytes, publicKeyB64);
  if (!sigOk) {
    return { valid: false, payload: null, reason: "invalid_signature" };
  }
  let payload;
  try {
    payload = JSON.parse(TEXT_DECODER.decode(payloadBytes));
  } catch {
    return { valid: false, payload: null, reason: "invalid_json" };
  }
  if (!payload || typeof payload !== "object") {
    return { valid: false, payload: null, reason: "invalid_payload" };
  }
  if (payload.v !== 1) {
    return { valid: false, payload: null, reason: "unsupported_version" };
  }
  if (payload.tier !== "plus") {
    return { valid: false, payload: null, reason: "invalid_tier" };
  }
  if (typeof payload.exp !== "number" || !Number.isFinite(payload.exp) || payload.exp <= nowMs) {
    return { valid: false, payload: null, reason: "expired" };
  }
  return { valid: true, payload, reason: null };
}
