import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const workerRoot = path.resolve(__dirname, "..");
const repoRoot = path.resolve(workerRoot, "..", "..");

const errors = [];

function readFileSafe(absPath) {
  if (!fs.existsSync(absPath)) {
    errors.push(`Missing file: ${absPath}`);
    return null;
  }
  return fs.readFileSync(absPath, "utf8");
}

// Load Worker modules dynamically.
const { KB_CHAT_PREFIX, KB_COACH_PREFIX, KB_VERSION } = await import(
  pathToFileURL(path.join(workerRoot, "src", "kb_bundle.js")).href
);
const { ALLOWED_ACTION_TAGS, ALLOWED_DEVICE_CONTEXT_KEYS } = await import(
  pathToFileURL(path.join(workerRoot, "src", "guardrails.js")).href
);

const systemPrompt = readFileSafe(path.join(workerRoot, "kb", "SYSTEM_PROMPT.md")) || "";
const featuresMap = readFileSafe(path.join(workerRoot, "kb", "kb_features_map.md")) || "";

// 1. Byte budgets & KB version
const chatBytes = Buffer.byteLength(KB_CHAT_PREFIX, "utf8");
const coachBytes = Buffer.byteLength(KB_COACH_PREFIX, "utf8");
if (KB_VERSION !== "v4") {
  errors.push(`Expected KB_VERSION === "v4", got "${KB_VERSION}".`);
}
if (chatBytes > 115_000) {
  errors.push(`KB_CHAT_PREFIX (${chatBytes} bytes) exceeds 115_000 byte budget.`);
}
if (coachBytes > 38_000) {
  errors.push(`KB_COACH_PREFIX (${coachBytes} bytes) exceeds 38_000 byte budget.`);
}

// 2. App versionName / versionCode in SYSTEM_PROMPT.md & kb_features_map.md
const gradlePath = path.join(repoRoot, "app", "build.gradle.kts");
const gradleText = readFileSafe(gradlePath);
if (gradleText) {
  const versionNameMatch = gradleText.match(/versionName\s*=\s*"([^"]+)"/);
  const versionCodeMatch = gradleText.match(/versionCode\s*=\s*(\d+)/);
  if (versionNameMatch) {
    const versionName = versionNameMatch[1];
    if (!systemPrompt.includes(versionName)) {
      errors.push(`SYSTEM_PROMPT.md missing current app versionName "${versionName}".`);
    }
    if (!featuresMap.includes(versionName)) {
      errors.push(`kb_features_map.md missing current app versionName "${versionName}".`);
    }
  } else {
    errors.push("Could not parse versionName from app/build.gradle.kts.");
  }
  if (versionCodeMatch) {
    const versionCode = versionCodeMatch[1];
    if (!systemPrompt.includes(versionCode)) {
      errors.push(`SYSTEM_PROMPT.md missing current app versionCode "${versionCode}".`);
    }
    if (!featuresMap.includes(versionCode)) {
      errors.push(`kb_features_map.md missing current app versionCode "${versionCode}".`);
    }
  } else {
    errors.push("Could not parse versionCode from app/build.gradle.kts.");
  }
}

// 3. PageShield apps & pages from PageShieldDefaultCatalog.kt
const pageShieldPath = path.join(
  repoRoot,
  "app",
  "src",
  "main",
  "java",
  "com",
  "drmohammed",
  "antiporn",
  "pageshield",
  "registry",
  "PageShieldDefaultCatalog.kt"
);
const pageShieldText = readFileSafe(pageShieldPath);
if (pageShieldText) {
  const pageMatches = [...pageShieldText.matchAll(/PageShieldRegistry\.(PAGE_[A-Z0-9_]+)/g)];
  const pageIds = [...new Set(pageMatches.map((m) => m[1].replace(/^PAGE_/, "").toLowerCase()))];
  for (const pageId of pageIds) {
    if (!featuresMap.includes(pageId)) {
      errors.push(`kb_features_map.md missing PageShield page "${pageId}" from PageShieldDefaultCatalog.kt.`);
    }
  }
}

// 4. Freeze Catalog categories from NewInstallFreezeCatalog.kt
const freezeCatalogPath = path.join(
  repoRoot,
  "app",
  "src",
  "main",
  "java",
  "com",
  "drmohammed",
  "antiporn",
  "core",
  "policy",
  "NewInstallFreezeCatalog.kt"
);
const freezeCatalogText = readFileSafe(freezeCatalogPath);
if (freezeCatalogText) {
  const catMatches = [...freezeCatalogText.matchAll(/const val CAT_[A-Z0-9_]+\s*=\s*"([^"]+)"/g)];
  const catIds = [...new Set(catMatches.map((m) => m[1]))];
  for (const catId of catIds) {
    if (!featuresMap.includes(catId)) {
      errors.push(`kb_features_map.md missing FreezeCatalog category "${catId}" from NewInstallFreezeCatalog.kt.`);
    }
  }
}

// 5. Android SafeAiAction enum values in Worker ALLOWED_ACTION_TAGS
const actionRegistryPath = path.join(
  repoRoot,
  "app",
  "src",
  "main",
  "java",
  "com",
  "drmohammed",
  "antiporn",
  "assistant",
  "domain",
  "AiActionRegistry.kt"
);
const actionRegistryText = readFileSafe(actionRegistryPath);
if (actionRegistryText) {
  const enumBlock = actionRegistryText.match(/enum class SafeAiAction\s*\{([\s\S]*?);/);
  if (enumBlock) {
    const enumValues = enumBlock[1]
      .split(",")
      .map((s) => s.replace(/\/\/.*$/gm, "").trim())
      .filter((s) => /^[A-Z0-9_]+$/.test(s));
    for (const action of enumValues) {
      if (!ALLOWED_ACTION_TAGS.has(action)) {
        errors.push(`Worker ALLOWED_ACTION_TAGS missing Android SafeAiAction "${action}".`);
      }
    }
  } else {
    errors.push("Could not parse SafeAiAction enum from AiActionRegistry.kt.");
  }
}

// 6. Android DeviceContextSnapshot.ALLOWED_KEYS in Worker ALLOWED_DEVICE_CONTEXT_KEYS
const deviceCtxPath = path.join(
  repoRoot,
  "app",
  "src",
  "main",
  "java",
  "com",
  "drmohammed",
  "antiporn",
  "assistant",
  "domain",
  "DeviceContextSnapshot.kt"
);
const deviceCtxText = readFileSafe(deviceCtxPath);
if (deviceCtxText) {
  const keys = new Set();
  for (const match of deviceCtxText.matchAll(
    /(?:ACTIVATION_COACH_ALLOWED_KEYS|ALLOWED_KEYS)\s*:\s*Set<String>\s*=\s*setOf\(([\s\S]*?)\)/g
  )) {
    for (const keyMatch of match[1].matchAll(/"([a-zA-Z0-9_]+)"/g)) {
      keys.add(keyMatch[1]);
    }
  }
  if (keys.size === 0) {
    errors.push("Could not parse ALLOWED_KEYS from DeviceContextSnapshot.kt.");
  }
  for (const key of keys) {
    if (!ALLOWED_DEVICE_CONTEXT_KEYS.has(key)) {
      errors.push(`Worker ALLOWED_DEVICE_CONTEXT_KEYS missing Android context key "${key}".`);
    }
  }
}

if (errors.length > 0) {
  console.error("KB DRIFT CHECK FAILED:");
  for (const err of errors) {
    console.error(`  - ${err}`);
  }
  process.exit(1);
}

console.log(
  `KB DRIFT CHECK PASSED (${KB_VERSION}): chat=${chatBytes}B, coach=${coachBytes}B, actions=${ALLOWED_ACTION_TAGS.size}, contextKeys=${ALLOWED_DEVICE_CONTEXT_KEYS.size}`
);
