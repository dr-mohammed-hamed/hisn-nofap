#!/usr/bin/env node
/**
 * Signs a Page Shield rules JSON payload with an Ed25519 PKCS#8 PEM private key
 * and outputs the signed envelope ready for upload to Cloudflare R2 (`page-shield-rules.json`).
 *
 * Usage:
 *   node scripts/sign_page_shield_rules.mjs --key <path/to/ed25519_private.pem> [--in <rules.json>] [--out <dist/page-shield-rules.json>]
 *
 * Or pass the PEM contents via env var PAGE_SHIELD_RULES_PRIVATE_KEY_PEM.
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

function parseArgs(argv) {
  const args = {
    inPath: 'app/src/main/assets/page_shield_rules.json',
    outPath: 'dist/page-shield-rules.json',
    keyPath: null,
  };
  for (let i = 0; i < argv.length; i++) {
    const flag = argv[i];
    if (flag === '--in' && i + 1 < argv.length) {
      args.inPath = argv[++i];
    } else if (flag === '--out' && i + 1 < argv.length) {
      args.outPath = argv[++i];
    } else if (flag === '--key' && i + 1 < argv.length) {
      args.keyPath = argv[++i];
    }
  }
  return args;
}

function toBase64UrlNoPadding(buf) {
  return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

const { inPath, outPath, keyPath } = parseArgs(process.argv.slice(2));
const pem = keyPath
  ? fs.readFileSync(keyPath, 'utf8')
  : process.env.PAGE_SHIELD_RULES_PRIVATE_KEY_PEM;

if (!pem || !pem.trim()) {
  console.error('Error: Provide --key <ed25519_private.pem> or PAGE_SHIELD_RULES_PRIVATE_KEY_PEM env var.');
  process.exit(1);
}

const rawJson = fs.readFileSync(inPath, 'utf8');
const parsed = JSON.parse(rawJson);

if (parsed.schemaVersion !== 1) {
  console.error(`Error: Unsupported schemaVersion=${parsed.schemaVersion} (expected 1).`);
  process.exit(1);
}
if (!Number.isInteger(parsed.rulesVersion) || parsed.rulesVersion < 1) {
  console.error(`Error: rulesVersion must be an integer >= 1 (got ${parsed.rulesVersion}).`);
  process.exit(1);
}

const canonicalPayload = JSON.stringify(parsed);
const payloadB64 = toBase64UrlNoPadding(Buffer.from(canonicalPayload, 'utf8'));
const privateKey = crypto.createPrivateKey(pem);
const signature = crypto.sign(null, Buffer.from(payloadB64, 'utf8'), privateKey);
const signatureB64 = toBase64UrlNoPadding(signature);

const envelope = {
  schemaVersion: parsed.schemaVersion,
  rulesVersion: parsed.rulesVersion,
  generatedAtUtc: new Date().toISOString(),
  payloadB64,
  signatureB64,
};

fs.mkdirSync(path.dirname(outPath), { recursive: true });
fs.writeFileSync(outPath, `${JSON.stringify(envelope, null, 2)}\n`, 'utf8');
console.log(
  `Signed page-shield-rules.json (rulesVersion=${parsed.rulesVersion}, pages=${Object.keys(parsed.pages ?? {}).length}) -> ${outPath}`
);
