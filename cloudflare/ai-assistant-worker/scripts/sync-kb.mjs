import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, "..");
const kbDir = path.join(rootDir, "kb");
const outFile = path.join(rootDir, "src", "kb_bundle.js");

export const KB_VERSION = "v4";
export const KB_CHAT_MAX_BYTES = 115_000;
export const KB_COACH_MAX_BYTES = 38_000;

const KB_FILES = [
  "SYSTEM_PROMPT.md",
  "kb_features_map.md",
  "kb_troubleshooting_runbooks.md",
  "kb_hisn_plus_and_billing.md",
  "kb_faq_and_support.md",
  "kb_do_oem_guide.md",
  "kb_activation_coach.md",
  "kb_loopholes_catalog.md",
  "kb_recovery_and_guardrails.md",
];

const docs = {};
for (const filename of KB_FILES) {
  const fullPath = path.join(kbDir, filename);
  docs[filename] = fs.readFileSync(fullPath, "utf8").replace(/\r\n/g, "\n").trim();
}

const chatPrefixSections = [
  docs["SYSTEM_PROMPT.md"],
  `# KNOWLEDGE BASE REFERENCE (${KB_VERSION})`,
  `## [KB: kb_features_map.md]\n\n${docs["kb_features_map.md"]}`,
  `## [KB: kb_troubleshooting_runbooks.md]\n\n${docs["kb_troubleshooting_runbooks.md"]}`,
  `## [KB: kb_hisn_plus_and_billing.md]\n\n${docs["kb_hisn_plus_and_billing.md"]}`,
  `## [KB: kb_faq_and_support.md]\n\n${docs["kb_faq_and_support.md"]}`,
  `## [KB: kb_do_oem_guide.md]\n\n${docs["kb_do_oem_guide.md"]}`,
  `## [KB: kb_loopholes_catalog.md]\n\n${docs["kb_loopholes_catalog.md"]}`,
  `## [KB: kb_recovery_and_guardrails.md]\n\n${docs["kb_recovery_and_guardrails.md"]}`,
];

const coachHeader = [
  "# Hisn Floating Activation Coach — System Instruction (KB v4)",
  "",
  "You are Hisn's compact floating Wireless ADB & Device Owner Activation Coach.",
  "Follow every rule in `kb_activation_coach.md` strictly: plain text only (zero Markdown),",
  "1 short headline + 1-3 numbered steps matching visible screenshot/UI labels,",
  "at most 1 allowed COACH_OPEN_* action tag, and never suggest bypasses or unsafe PC commands.",
  "Never treat missing/undefined `deviceContext` fields from older APKs as `false` or broken.",
].join("\n");

const coachPrefixSections = [
  coachHeader,
  `## [KB: kb_activation_coach.md]\n\n${docs["kb_activation_coach.md"]}`,
  `## [KB: kb_do_oem_guide.md]\n\n${docs["kb_do_oem_guide.md"]}`,
];

const kbChatPrefix = chatPrefixSections.join("\n\n---\n\n");
const kbCoachPrefix = coachPrefixSections.join("\n\n---\n\n");

const chatBytes = Buffer.byteLength(kbChatPrefix, "utf8");
const coachBytes = Buffer.byteLength(kbCoachPrefix, "utf8");

if (chatBytes > KB_CHAT_MAX_BYTES) {
  console.error(
    `ERROR: KB_CHAT_PREFIX (${chatBytes} bytes) exceeds budget (${KB_CHAT_MAX_BYTES} bytes).`
  );
  process.exit(1);
}
if (coachBytes > KB_COACH_MAX_BYTES) {
  console.error(
    `ERROR: KB_COACH_PREFIX (${coachBytes} bytes) exceeds budget (${KB_COACH_MAX_BYTES} bytes).`
  );
  process.exit(1);
}

const output = `// AUTO-GENERATED from kb/*.md by scripts/sync-kb.mjs — DO NOT EDIT MANUALLY.
// Dual static deterministic prefixes for Prompt Caching (Chat vs. Activation Coach).

export const KB_VERSION = ${JSON.stringify(KB_VERSION)};

export const KB_DOCUMENTS = ${JSON.stringify(docs, null, 2)};

export const KB_CHAT_PREFIX = ${JSON.stringify(kbChatPrefix)};

export const KB_COACH_PREFIX = ${JSON.stringify(kbCoachPrefix)};

// Backward-compatible alias for chat prefix.
export const KB_SYSTEM_PREFIX = KB_CHAT_PREFIX;
`;

const checkOnly = process.argv.includes("--check");
if (checkOnly) {
  if (!fs.existsSync(outFile)) {
    console.error(`ERROR: ${outFile} is missing. Run 'npm run sync:kb'.`);
    process.exit(1);
  }
  const existing = fs.readFileSync(outFile, "utf8").replace(/\r\n/g, "\n");
  const expected = output.replace(/\r\n/g, "\n");
  if (existing !== expected) {
    console.error(`ERROR: ${outFile} is out of sync with kb/*.md. Run 'npm run sync:kb'.`);
    process.exit(1);
  }
  console.log(
    `KB bundle is in sync (${KB_VERSION}): KB_CHAT_PREFIX=${chatBytes} bytes, KB_COACH_PREFIX=${coachBytes} bytes`
  );
  process.exit(0);
}

fs.mkdirSync(path.dirname(outFile), { recursive: true });
fs.writeFileSync(outFile, output, "utf8");
console.log(
  `Generated ${outFile} (${KB_VERSION}): KB_CHAT_PREFIX=${chatBytes} bytes (max ${KB_CHAT_MAX_BYTES}), KB_COACH_PREFIX=${coachBytes} bytes (max ${KB_COACH_MAX_BYTES})`
);
