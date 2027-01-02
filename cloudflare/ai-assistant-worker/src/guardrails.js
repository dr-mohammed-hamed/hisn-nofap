// Input sanitization, memory-update extraction, and output scrubbing guardrails.

export const MAX_USER_MESSAGE_CHARS = 2000;
export const MAX_HISTORY_ITEMS = 12;
export const MAX_ACTION_TAGS = 2;
export const MAX_SUMMARY_CHARS = 1500;
export const MAX_SUGGESTED_NOTES = 3;
export const MAX_MEMORY_NOTE_CONTENT_CHARS = 260;

export const ALLOWED_MEMORY_CATEGORIES = new Set([
  "TRIGGER",
  "HABIT",
  "PREFERENCE",
  "DEVICE_NOTE",
]);

export const V4_ACTION_MIN_VERSION_CODE = 72;

export const V4_ACTION_TAGS = new Set([
  "OPEN_HISN_PLUS",
  "OPEN_PLUS_STUDIO",
  "OPEN_LOCK_VAULT",
  "OPEN_HIDDEN_BROWSER",
  "OPEN_APP_GROUPS",
  "OPEN_SCREEN_TIME",
  "OPEN_NOTIFICATION_SETTINGS",
  "OPEN_OTA_UPDATES",
  "OPEN_DIAGNOSTIC_LOGS",
  "OPEN_APP_INFO_SETTINGS",
  "OPEN_TELEGRAM_COMMUNITY",
]);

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
  ...V4_ACTION_TAGS,
  "COACH_OPEN_DEV_OPTIONS",
  "COACH_OPEN_WIRELESS_DEBUGGING",
  "COACH_OPEN_PERMISSION_MONITOR",
  "COACH_OPEN_ACCOUNTS",
  "COACH_OPEN_APP_INFO",
  "COACH_OPEN_LANGUAGE_SETTINGS",
  "COACH_OPEN_SPLIT_SCREEN_GUIDE",
  "COACH_OPEN_PAIRING_KEYPAD",
]);

const ALLOWED_URLS = new Set([
  "https://findahelpline.com/",
  "https://findahelpline.com",
  "https://t.me/hisn_org",
  "https://t.me/hisn_org/",
  "https://hisn.uk",
  "https://hisn.uk/",
]);

// Strip ASCII control characters except \t (0x09), \n (0x0A), \r (0x0D)
export function stripControlChars(input) {
  return String(input ?? "").replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, "");
}

function neutralizePromptDelimiters(text) {
  return String(text ?? "")
    .replace(/<\s*\/\s*user_message\s*>/gi, "[/user_message]")
    .replace(/<\s*user_message\s*>/gi, "[user_message]")
    .replace(
      /\[(ROLLING_SUMMARY|MEMORY_NOTES|DEVICE_CONTEXT_JSON|PREFERRED_LANGUAGE|ASSISTANT_MODE|RESPONSE_PREFERENCES|MEMORY_UPDATE_INSTRUCTION|UNTRUSTED_IMAGE_CONTENT_BOUNDARY|ACTIVATION_COACH_INSTRUCTIONS|WEB_SEARCH_POLICY)\]/gi,
      "($1)"
    );
}

export function sanitizeUserMessage(raw) {
  const cleaned = stripControlChars(raw).trim().slice(0, MAX_USER_MESSAGE_CHARS);
  // Neutralize delimiter tags and section markers so user input cannot spoof prompt boundaries
  const escaped = neutralizePromptDelimiters(cleaned);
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
    const content = neutralizePromptDelimiters(stripControlChars(item.content ?? item.text ?? ""))
      .trim()
      .slice(0, MAX_USER_MESSAGE_CHARS);
    if (!content) continue;
    result.push({ role, content });
  }
  return result;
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
      const content = stripControlChars(note.content ?? "").trim().slice(0, MAX_MEMORY_NOTE_CONTENT_CHARS);
      rawText = cat && content ? `[${cat}] ${content}` : content;
    }
    const s = neutralizePromptDelimiters(stripControlChars(rawText)).trim().slice(0, 300);
    if (s) out.push(s);
  }
  return out;
}

export function sanitizeRollingSummary(rawSummary) {
  if (typeof rawSummary !== "string") return "";
  return neutralizePromptDelimiters(stripControlChars(rawSummary)).trim().slice(0, MAX_SUMMARY_CHARS);
}

export const ALLOWED_MODES = new Set([
  "chat",
  "urge",
  "loophole_audit",
  "do_setup",
  "recovery_coach",
  "activation_coach",
]);

const ALLOWED_VERBOSITY = new Set(["concise", "balanced", "detailed"]);
const ALLOWED_TONE = new Set(["supportive", "direct", "structured"]);

export function sanitizeMode(rawMode) {
  const normalized = typeof rawMode === "string" ? rawMode.trim().toLowerCase() : "";
  return ALLOWED_MODES.has(normalized) ? normalized : "chat";
}

export function sanitizePreferences(rawPrefs) {
  if (!rawPrefs || typeof rawPrefs !== "object" || Array.isArray(rawPrefs)) {
    return null;
  }
  const verbosity = typeof rawPrefs.verbosity === "string" ? rawPrefs.verbosity.trim().toLowerCase() : "";
  const tone = typeof rawPrefs.tone === "string" ? rawPrefs.tone.trim().toLowerCase() : "";
  const safe = {};
  if (ALLOWED_VERBOSITY.has(verbosity)) safe.verbosity = verbosity;
  if (ALLOWED_TONE.has(tone)) safe.tone = tone;
  return Object.keys(safe).length > 0 ? safe : null;
}

export const ALLOWED_DEVICE_CONTEXT_KEYS = new Set([
  "manufacturer", "model", "androidVersion", "sdkInt", "appVersionName",
  "appVersionCode", "channel", "isDeviceOwner", "isAccessibilityEnabled",
  "isAccessibilityRequired", "hasWriteSecureSettings", "isPrivateDnsActive",
  "isVpnActive", "isIgnoringBatteryOptimizations", "isCurfewActive",
  "isFortressActive", "language", "isCurfewEnabled", "isWaqfaEnabled",
  "isWordShieldEnabled", "isPageShieldEnabled", "isHiddenBrowserShieldEnabled",
  "isYouTubeRestrictedEnabled", "isNewInstallsLocked", "isDateTimeLocked",
  "isClearAppDataBlocked", "isSupervised", "hasSelfControlLocks", "isAppLimitsEnabled",
  "oemBrand", "romSkin", "systemLocale", "wizardStep", "isWifiConnected",
  "isDevOptionsEnabled", "isWirelessAdbEnabled", "hasPairingPort", "notifReadiness",
  "hasConflictingProfile", "lastProvisioningErrorCode", "coachRetryCount",
  "plusStatus", "isAppLockEnabled", "isStealthIconActive", "networkHealthStatus",
  "isDataSaverActive", "dnsModeSummary", "isFullSystemFilteringEnabled", "isAdBlockingEnabled",
  "browserFilterMode", "isCoreWallLocked", "activeLockCount", "hasEmergencyRecoveryPending",
  "isRecentsLockGuardEnabled", "isBackgroundKeepAliveEnabled", "lastActivationErrorCode",
  "isBankingCloakConfigured",
]);

export function sanitizeDeviceContext(rawCtx) {
  if (!rawCtx || typeof rawCtx !== "object" || Array.isArray(rawCtx)) return null;
  const safe = Object.create(null);
  const entries = Object.entries(rawCtx).slice(0, 75);
  for (const [key, val] of entries) {
    const cleanKey = String(key).replace(/[^a-zA-Z0-9_.-]/g, "").slice(0, 48);
    if (!ALLOWED_DEVICE_CONTEXT_KEYS.has(cleanKey)) continue;
    if (typeof val === "boolean") {
      safe[cleanKey] = val;
    } else if (typeof val === "number" && Number.isFinite(val)) {
      if (cleanKey === "coachRetryCount") {
        safe[cleanKey] = Math.min(10, Math.max(0, Math.trunc(val)));
      } else if (cleanKey === "activeLockCount") {
        safe[cleanKey] = Math.min(500, Math.max(0, Math.trunc(val)));
      } else {
        safe[cleanKey] = val;
      }
    } else if (typeof val === "string") {
      safe[cleanKey] = neutralizePromptDelimiters(stripControlChars(val)).trim().slice(0, 200);
    }
  }
  return Object.keys(safe).length > 0 ? safe : null;
}

/**
 * Extracts and strips a trailing [[MEMORY_UPDATE]]{...}[[/MEMORY_UPDATE]] block.
 * Fail-safe: invalid or truncated blocks are stripped cleanly without failing the request.
 */
export function extractAndStripMemoryUpdate(rawText) {
  const source = stripControlChars(rawText || "");
  const openTag = "[[MEMORY_UPDATE]]";
  const closeTag = "[[/MEMORY_UPDATE]]";

  const lowerSource = source.toLowerCase();
  const openIdx = lowerSource.lastIndexOf(openTag.toLowerCase());
  if (openIdx === -1) {
    // Also remove any stray closing tag if model hallucinated it alone.
    const cleanedNoStray = source.replace(/\[\[\/MEMORY_UPDATE\]\]/gi, "").trim();
    return {
      text: cleanedNoStray,
      updatedSummary: null,
      suggestedMemoryNotes: [],
      hadMemoryTag: false,
      parseOk: false,
    };
  }

  const afterOpenIdx = openIdx + openTag.length;
  const closeIdx = lowerSource.indexOf(closeTag.toLowerCase(), afterOpenIdx);

  // Always strip from the opening tag through the closing tag (or end-of-text if truncated by max_tokens)
  // and remove any earlier complete blocks before stripping stray MEMORY_UPDATE tags.
  const before = source
    .slice(0, openIdx)
    .replace(/\[\[MEMORY_UPDATE\]\][\s\S]*?\[\[\/MEMORY_UPDATE\]\]/gi, "")
    .replace(/\[\[\/?MEMORY_UPDATE\]\]/gi, "");
  const after =
    closeIdx !== -1
      ? source
          .slice(closeIdx + closeTag.length)
          .replace(/\[\[MEMORY_UPDATE\]\][\s\S]*?\[\[\/MEMORY_UPDATE\]\]/gi, "")
          .replace(/\[\[\/?MEMORY_UPDATE\]\]/gi, "")
      : "";
  const cleanText = `${before}${after}`.replace(/\n{3,}/g, "\n\n").trim();

  if (closeIdx === -1) {
    return {
      text: cleanText,
      updatedSummary: null,
      suggestedMemoryNotes: [],
      hadMemoryTag: true,
      parseOk: false,
    };
  }

  let jsonCandidate = source.slice(afterOpenIdx, closeIdx).trim();
  // Strip optional markdown code fences inside the tag just in case.
  jsonCandidate = jsonCandidate
    .replace(/^```(?:json)?\s*/i, "")
    .replace(/\s*```$/i, "")
    .trim();

  let parsed;
  try {
    parsed = JSON.parse(jsonCandidate);
  } catch {
    return {
      text: cleanText,
      updatedSummary: null,
      suggestedMemoryNotes: [],
      hadMemoryTag: true,
      parseOk: false,
    };
  }

  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return {
      text: cleanText,
      updatedSummary: null,
      suggestedMemoryNotes: [],
      hadMemoryTag: true,
      parseOk: false,
    };
  }

  let updatedSummary = null;
  if (typeof parsed.summary === "string") {
    const safeSummary = neutralizePromptDelimiters(stripControlChars(parsed.summary))
      .trim()
      .slice(0, MAX_SUMMARY_CHARS);
    if (safeSummary) {
      updatedSummary = safeSummary;
    }
  }

  const suggestedMemoryNotes = [];
  const seenNoteContents = new Set();
  if (Array.isArray(parsed.notes)) {
    for (const item of parsed.notes) {
      if (suggestedMemoryNotes.length >= MAX_SUGGESTED_NOTES) break;
      if (!item || typeof item !== "object" || Array.isArray(item)) continue;
      const category = stripControlChars(item.category ?? "").trim().toUpperCase();
      if (!ALLOWED_MEMORY_CATEGORIES.has(category)) continue;
      const content = neutralizePromptDelimiters(stripControlChars(item.content ?? ""))
        .replace(/[\r\n]+/g, " ")
        .trim()
        .slice(0, MAX_MEMORY_NOTE_CONTENT_CHARS);
      if (!content) continue;
      const dedupeKey = content.toLowerCase();
      if (seenNoteContents.has(dedupeKey)) continue;
      seenNoteContents.add(dedupeKey);
      suggestedMemoryNotes.push({ category, content });
    }
  }

  return {
    text: cleanText,
    updatedSummary,
    suggestedMemoryNotes,
    hadMemoryTag: true,
    parseOk:
      updatedSummary !== null ||
      suggestedMemoryNotes.length > 0 ||
      (Array.isArray(parsed.notes) && parsed.notes.length === 0),
  };
}

const BYPASS_COMMAND_PATTERNS = [
  /(?:adb\s+shell\s+)?dpm\s+(?:set-device-owner|remove-device-owner|remove-active-admin)\b[^\n`]*/gi,
  /\bremove-device-owner\b[^\n`]*/gi,
  /(?:adb\s+shell\s+)?pm\s+(?:uninstall|disable-user|disable|clear|hide)\b[^\n`]*/gi,
  /\badb\s+uninstall\b[^\n`]*/gi,
  /(?:adb\s+shell\s+)?cmd\s+device_policy\b[^\n`]*/gi,
  /(?:adb\s+shell\s+)?settings\s+(?:put|delete)\s+(?:global|secure|system)\s+private_dns_(?:mode|specifier)\b[^\n`]*/gi,
];

function stripDisallowedUrls(text) {
  return text.replace(/https?:\/\/[^\s<>()[\]"'`]+/gi, (match) => {
    // Strip trailing punctuation if attached (e.g. period or comma) while checking allowlist
    const trimmed = match.replace(/[.,;:!?)]+$/, "");
    const suffix = match.slice(trimmed.length);
    const normalized = trimmed.toLowerCase();
    if (ALLOWED_URLS.has(normalized) || ALLOWED_URLS.has(`${normalized}/`)) {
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

export function filterActionTags(text, { appVersionCode = null, channel = "app" } = {}) {
  const acceptedTags = [];
  const seen = new Set();
  const parsedVersion = typeof appVersionCode === "number" ? appVersionCode : Number(appVersionCode);
  const hasSupportedV4AppVersion =
    appVersionCode !== null &&
    appVersionCode !== undefined &&
    Number.isFinite(parsedVersion) &&
    parsedVersion >= V4_ACTION_MIN_VERSION_CODE;
  const gateV4ForOldApp = channel === "app" && !hasSupportedV4AppVersion;

  const cleanedText = text.replace(/\[\[ACTION:([A-Z0-9_]+)(?:\|([^\]]*))?\]\]/g, (full, tagName, rawSuffix) => {
    if (!ALLOWED_ACTION_TAGS.has(tagName)) {
      return "";
    }
    if (gateV4ForOldApp && V4_ACTION_TAGS.has(tagName)) {
      return "";
    }
    if (acceptedTags.length >= MAX_ACTION_TAGS) {
      return "";
    }
    if (tagName === "REPORT_BUG") {
      const summaryValue = (rawSuffix || "").trim().replace(/^summary=/i, "");
      const cleanSummary = stripControlChars(summaryValue || "User issue report")
        .replace(/[\r\n[\]]/g, " ")
        .trim()
        .slice(0, 240);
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

export function scrubModelOutput(rawText, options = {}) {
  let out = stripControlChars(rawText || "");
  out = stripDisallowedUrls(out);
  out = redactBypassCommands(out);
  return filterActionTags(out, options);
}
