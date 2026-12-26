// Standalone Ed25519 key generator for Hisn Plus.
// Usage: node scripts/generate_keys.mjs

import { generateKeyPairSync } from "node:crypto";

const { privateKey, publicKey } = generateKeyPairSync("ed25519");

const pkcs8Der = privateKey.export({ format: "der", type: "pkcs8" });
const spkiDer = publicKey.export({ format: "der", type: "spki" });

// Raw 32-byte Ed25519 public key is the trailing 32 bytes of the 44-byte SPKI DER.
const rawPubKey = spkiDer.subarray(spkiDer.length - 32);

console.log("# Store in Cloudflare Worker secret (hisn-plus-worker):");
console.log(`HISN_PLUS_PRIVATE_KEY_PKCS8=${pkcs8Der.toString("base64")}`);
console.log("");
console.log("# Store in Android local.properties and ai-assistant-worker secret:");
console.log(`PLUS_PUBLIC_KEY_B64=${rawPubKey.toString("base64")}`);
console.log("");
console.log("# Optional SPKI DER (44-byte) format:");
console.log(`PLUS_PUBLIC_KEY_SPKI_B64=${spkiDer.toString("base64")}`);
