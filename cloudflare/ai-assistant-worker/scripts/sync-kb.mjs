import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, "..");
const kbDir = path.join(rootDir, "kb");
const outFile = path.join(rootDir, "src", "kb_bundle.js");

const KB_FILES = [
  "SYSTEM_PROMPT.md",
  "kb_features_map.md",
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

const prefixSections = [
  docs["SYSTEM_PROMPT.md"],
  "\n\n---\n\n# KNOWLEDGE BASE REFERENCE (v3)\n",
  `## [KB: kb_features_map.md]\n\n${docs["kb_features_map.md"]}`,
  `## [KB: kb_do_oem_guide.md]\n\n${docs["kb_do_oem_guide.md"]}`,
  `## [KB: kb_activation_coach.md]\n\n${docs["kb_activation_coach.md"]}`,
  `## [KB: kb_loopholes_catalog.md]\n\n${docs["kb_loopholes_catalog.md"]}`,
  `## [KB: kb_recovery_and_guardrails.md]\n\n${docs["kb_recovery_and_guardrails.md"]}`,
];

const kbSystemPrefix = prefixSections.join("\n\n---\n\n");

const output = `// AUTO-GENERATED from kb/*.md by scripts/sync-kb.mjs — DO NOT EDIT MANUALLY.
// Static deterministic prefix for Gemini Implicit Context Caching.

export const KB_VERSION = "v3";

export const KB_DOCUMENTS = ${JSON.stringify(docs, null, 2)};

export const KB_SYSTEM_PREFIX = ${JSON.stringify(kbSystemPrefix)};
`;

fs.mkdirSync(path.dirname(outFile), { recursive: true });
fs.writeFileSync(outFile, output, "utf8");
console.log(`Generated ${outFile} (${Buffer.byteLength(kbSystemPrefix, "utf8")} bytes)`);
