#!/usr/bin/env node
/**
 * Signs a Freeze Catalog JSON payload with an Ed25519 PKCS#8 PEM private key
 * and outputs the signed envelope ready for upload to Cloudflare R2 (`freeze-catalog.json`).
 *
 * Usage:
 *   node scripts/sign_freeze_catalog.mjs --key <path/to/ed25519_private.pem> [--in <catalog.json>] [--out <dist/freeze-catalog.json>]
 *
 * Or pass the PEM contents via env var FREEZE_CATALOG_PRIVATE_KEY_PEM.
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const SIGNATURE_DOMAIN_PREFIX = 'hisn-freeze-catalog-v1\n';
const MAX_ENVELOPE_BYTES = 512 * 1024;
const PACKAGE_NAME_REGEX = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;

function parseArgs(argv) {
  const args = {
    inPath: 'app/src/main/assets/freeze_catalog.json',
    outPath: 'dist/freeze-catalog.json',
    keyPath: null,
  };
  for (let i = 0; i < argv.length; i++) {
    const flag = argv[i];
    if (flag === '--in' || flag === '--out' || flag === '--key') {
      if (i + 1 >= argv.length) {
        console.error(`Error: Missing value for flag ${flag}.`);
        process.exit(1);
      }
      const value = argv[++i];
      if (flag === '--in') args.inPath = value;
      else if (flag === '--out') args.outPath = value;
      else if (flag === '--key') args.keyPath = value;
    } else {
      console.error(`Error: Unknown flag ${flag}.`);
      process.exit(1);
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
  : process.env.FREEZE_CATALOG_PRIVATE_KEY_PEM;

if (!pem || !pem.trim()) {
  console.error('Error: Provide --key <ed25519_private.pem> or FREEZE_CATALOG_PRIVATE_KEY_PEM env var.');
  process.exit(1);
}

const privateKey = crypto.createPrivateKey(pem);
if (privateKey.asymmetricKeyType !== 'ed25519') {
  console.error(`Error: Expected an ed25519 private key, got ${privateKey.asymmetricKeyType}.`);
  process.exit(1);
}

const rawJson = fs.readFileSync(inPath, 'utf8');
const parsed = JSON.parse(rawJson);

if (parsed.schemaVersion !== 1) {
  console.error(`Error: Unsupported schemaVersion=${parsed.schemaVersion} (expected 1).`);
  process.exit(1);
}
if (!Number.isInteger(parsed.catalogVersion) || parsed.catalogVersion < 1) {
  console.error(`Error: catalogVersion must be an integer >= 1 (got ${parsed.catalogVersion}).`);
  process.exit(1);
}
if (parsed.minAppVersionCode !== undefined && (!Number.isInteger(parsed.minAppVersionCode) || parsed.minAppVersionCode < 1)) {
  console.error(`Error: minAppVersionCode must be an integer >= 1 (got ${parsed.minAppVersionCode}).`);
  process.exit(1);
}
if (!Array.isArray(parsed.apps) || parsed.apps.length === 0) {
  console.error('Error: apps must be a non-empty array.');
  process.exit(1);
}

for (const [idx, app] of parsed.apps.entries()) {
  if (typeof app?.packageName !== 'string' || !PACKAGE_NAME_REGEX.test(app.packageName.trim())) {
    console.error(`Error: apps[${idx}].packageName is invalid (${app?.packageName}).`);
    process.exit(1);
  }
  if (typeof app?.displayName !== 'string' || app.displayName.trim().length === 0) {
    console.error(`Error: apps[${idx}].displayName must be a non-empty string.`);
    process.exit(1);
  }
}

const canonicalPayload = JSON.stringify(parsed);
const payloadB64 = toBase64UrlNoPadding(Buffer.from(canonicalPayload, 'utf8'));
const signedMessage = Buffer.from(SIGNATURE_DOMAIN_PREFIX + payloadB64, 'utf8');
const signature = crypto.sign(null, signedMessage, privateKey);
const signatureB64 = toBase64UrlNoPadding(signature);

const envelope = {
  schemaVersion: parsed.schemaVersion,
  catalogVersion: parsed.catalogVersion,
  generatedAtUtc: new Date().toISOString(),
  payloadB64,
  signatureB64,
};

const envelopeText = `${JSON.stringify(envelope, null, 2)}\n`;
if (Buffer.byteLength(envelopeText, 'utf8') > MAX_ENVELOPE_BYTES) {
  console.error(`Error: Signed envelope exceeds ${MAX_ENVELOPE_BYTES} bytes.`);
  process.exit(1);
}

fs.mkdirSync(path.dirname(outPath), { recursive: true });
fs.writeFileSync(outPath, envelopeText, 'utf8');
console.log(
  `Signed freeze-catalog.json (catalogVersion=${parsed.catalogVersion}, apps=${parsed.apps.length}) -> ${outPath}`
);
