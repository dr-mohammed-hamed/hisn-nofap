// Input sanitization and output scrubbing guardrails.

export const MAX_USER_MESSAGE_CHARS = 2000;
export const MAX_HISTORY_ITEMS = 12;
export const MAX_ACTION_TAGS = 2;

export const ALLOWED_ACTION_TAGS = new Set([
  "OPEN_DO_WIZARD",
  "OPEN_WEB_FILTER",
  "OPEN_CURFEW",
  "OPEN_FORTRESS",
  "OPEN_WAQFA",
  "OPEN_WORD_SHIELD",
  "OPEN_PAGE_SHIELD",
  "OPEN_OTHER_SETTINGS",
  "OPEN_APP_GUIDE",
  "OPEN_APP_MANAGER",
  "OPEN_ACCOUNTABILITY",
  "OPEN_BANKING_APPS",
  "OPEN_VISION_AI",
  "REPORT_BUG",
]);

const ALLOWED_URLS = new Set([
  "https://findahelpline.com/",
  "https://findahelpline.com",
]);

// Strip ASCII control characters except \t (0x09), \n (0x0A), \r (0x0D)
export function stripControlChars(input) {
  return String(input ?? "").replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, "");
}

export function sanitizeUserMessage(raw) {
  const cleaned = stripControlChars(raw).trim().slice(0, MAX_USER_MESSAGE_CHARS);
  // Neutralize delimiter tags so user input cannot break out of <user_message>
  const escaped = cleaned
    .replace(/<\s*\/\s*user_message\s*>/gi, "[/user_message]")
    .replace(/<\s*user_message\s*>/gi, "[user_message]");
  return {
    cleanText: escaped,
    wrapped: `<user_message>\n${escaped}\n</user_message>`,
  };
}

export function sanitizeHistory(rawHistory) {
  if (!Array.isArray(rawHistory)) return [];
  const slice = rawHistory.slice(-MAX_HISTORY_ITEMS);
  const result = [];
  for (const item of slice) {
    if (!item || typeof item !== "object") continue;
    const roleRaw = String(item.role || "").toLowerCase();
    const role = roleRaw === "assistant" || roleRaw === "model" ? "assistant" : roleRaw === "user" ? "user" : null;
    if (!role) continue;
    const content = stripControlChars(item.content ?? item.text ?? "").trim().slice(0, MAX_USER_MESSAGE_CHARS);
    if (!content) continue;
    result.push({ role, content });
  }
  return result;
}

function neutralizePromptDelimiters(text) {
  return String(text ?? "")
    .replace(/<\s*\/\s*user_message\s*>/gi, "[/user_message]")
    .replace(/<\s*user_message\s*>/gi, "[user_message]")
    .replace(/\[(ROLLING_SUMMARY|MEMORY_NOTES|DEVICE_CONTEXT_JSON|PREFERRED_LANGUAGE)\]/gi, "($1)");
}

export function sanitizeMemoryNotes(rawNotes) {
  if (!rawNotes) return [];
  if (typeof rawNotes === "string") {
    const s = neutralizePromptDelimiters(stripControlChars(rawNotes)).trim().slice(0, 500);
    return s ? [s] : [];
  }
  if (!Array.isArray(rawNotes)) return [];
  const out = [];
  for (const note of rawNotes.slice(0, 15)) {
    let rawText = note;
    if (note && typeof note === "object" && !Array.isArray(note)) {
      const cat = stripControlChars(note.category ?? "").trim().slice(0, 32);
      const content = stripControlChars(note.content ?? "").trim().slice(0, 260);
      rawText = cat && content ? `[${cat}] ${content}` : content;
    }
    const s = neutralizePromptDelimiters(stripControlChars(rawText)).trim().slice(0, 300);
    if (s) out.push(s);
  }
  return out;
}

export function sanitizeRollingSummary(rawSummary) {
  if (typeof rawSummary !== "string") return "";
  return neutralizePromptDelimiters(stripControlChars(rawSummary)).trim().slice(0, 1500);
}

export function sanitizeDeviceContext(rawCtx) {
  if (!rawCtx || typeof rawCtx !== "object" || Array.isArray(rawCtx)) return null;
  const safe = {};
  const entries = Object.entries(rawCtx).slice(0, 30);
  for (const [key, val] of entries) {
    const cleanKey = String(key).replace(/[^a-zA-Z0-9_.-]/g, "").slice(0, 48);
    if (!cleanKey) continue;
    if (typeof val === "boolean" || typeof val === "number") {
      safe[cleanKey] = val;
    } else if (typeof val === "string") {
      safe[cleanKey] = stripControlChars(val).trim().slice(0, 200);
    } else if (Array.isArray(val)) {
      safe[cleanKey] = val
        .slice(0, 10)
        .map((v) => stripControlChars(String(v)).trim().slice(0, 120))
        .filter(Boolean);
    }
  }
  return Object.keys(safe).length > 0 ? safe : null;
}

const BYPASS_COMMAND_PATTERNS = [
  /(?:adb\s+shell\s+)?dpm\s+(?:set-device-owner|remove-device-owner|remove-active-admin)\b[^\n`]*/gi,
  /\bremove-device-owner\b[^\n`]*/gi,
  /(?:adb\s+shell\s+)?pm\s+(?:uninstall|disable-user|disable|clear|hide)\b[^\n`]*/gi,
  /(?:adb\s+shell\s+)?settings\s+put\s+(?:global|secure|system)\s+private_dns_mode\b[^\n`]*/gi,
];

function stripDisallowedUrls(text) {
  return text.replace(/https?:\/\/[^\s<>()[\]"'`]+/gi, (match) => {
    // Strip trailing punctuation if attached (e.g. period or comma) while checking allowlist
    const trimmed = match.replace(/[.,;:!?)]+$/, "");
    const suffix = match.slice(trimmed.length);
    if (ALLOWED_URLS.has(trimmed) || ALLOWED_URLS.has(`${trimmed}/`)) {
      return match;
    }
    return `[link removed]${suffix}`;
  });
}

function redactBypassCommands(text) {
  let out = text;
  for (const pattern of BYPASS_COMMAND_PATTERNS) {
    out = out.replace(pattern, "[command redacted]");
  }
  return out;
}

function filterActionTags(text) {
  const acceptedTags = [];
  const seen = new Set();

  const cleanedText = text.replace(/\[\[ACTION:([A-Z0-9_]+)(?:\|summary=([^\]]*))?\]\]/g, (full, tagName, summary) => {
    if (!ALLOWED_ACTION_TAGS.has(tagName)) {
      return "";
    }
    if (acceptedTags.length >= MAX_ACTION_TAGS) {
      return "";
    }
    if (tagName === "REPORT_BUG") {
      const cleanSummary = stripControlChars(summary || "User issue report")
        .replace(/[\r\n[\]]/g, " ")
        .trim()
        .slice(0, 140);
      const formatted = cleanSummary
        ? `[[ACTION:REPORT_BUG|summary=${cleanSummary}]]`
        : "[[ACTION:REPORT_BUG]]";
      if (seen.has("REPORT_BUG")) return "";
      seen.add("REPORT_BUG");
      acceptedTags.push(formatted);
      return formatted;
    }
    if (seen.has(tagName)) return "";
    seen.add(tagName);
    const formatted = `[[ACTION:${tagName}]]`;
    acceptedTags.push(formatted);
    return formatted;
  });

  return {
    text: cleanedText.replace(/\n{3,}/g, "\n\n").trim(),
    actions: acceptedTags,
  };
}

export function scrubModelOutput(rawText) {
  let out = stripControlChars(rawText || "");
  out = stripDisallowedUrls(out);
  out = redactBypassCommands(out);
  return filterActionTags(out);
}
