// Hisn-Native Scoped Memory Gate (Hard Architectural Isolation + Live-Shield Auto-Suppression).
// Ensures recovery/trigger memories NEVER bleed into technical support, greetings, or closing turns,
// and auto-suppresses trigger notes whose corresponding shield is already active in deviceContext.

const ARABIC_DIACRITICS_PATTERN = /[\u064B-\u065F\u0670]/g;

const EXPLICIT_MEMORY_INSPECTION_PATTERN =
  /(?:فاكر\s*(?:عني|ايه|إيه|عن\s*نفسي)|تتذكر\s*(?:عني|ايه|إيه|ماذا)|الذاكرة|ذاكرتك|ملاحظاتي|ايه\s+اللي\s+حافظه|إيه\s+اللي\s+حافظه|ما\s+الذي\s+تحفظه|what\s+do\s+you\s+remember|my\s+memory|saved\s+notes|saved\s+memories)/iu;

const RECOVERY_OR_LOOPHOLE_INTENT_PATTERN =
  /(?:ثغرة|ثغرات|نقطة\s*ضعف|نقاط\s*ضعف|بضعف|أضعف|اضعف|لحظة\s*ضعف|شهوة|الشهوة|انتكاس|انتكاسة|انتكست|فتنة|رغبة\s*(?:ملحة|قوية)|مش\s*قادر\s*(?:أقاوم|اقاوم)|أحصن\s*نفسي|احصن\s*نفسي|أقفل\s*باب|اقفل\s*باب|أسد\s*باب|اسد\s*باب|عادة\s*سرية|عادات|تعافي|التعافي|محفز|محفزات|urge|urges|relapse|loophole|loopholes|weak\s*spot|trigger|triggers|habit|habits|recovery\s*coach|temptation)/iu;

const LEGACY_TRIGGER_CONTENT_PATTERN =
  /(?:محفز|محفزات|ثغرة|نقطة\s*ضعف|باب\s*الوصول|شهوة|انتكاس|فتنة|trigger|relapse|weak\s*spot|temptation)/iu;

const SHIELD_SUPPRESSION_RULES = [
  {
    contextFlag: "isHiddenBrowserShieldEnabled",
    pattern:
      /(?:المتصفح(?:ات)?\s*المخف|متصفح\s*مخفي|جوه\s*واتساب|داخل\s*واتساب|من\s*واتساب|فتح\s*يوتيوب\s*من\s*واتساب|hidden\s*browser|in-app\s*browser|webview)/iu,
  },
  {
    contextFlag: "isCurfewEnabled",
    pattern: /(?:الحظر\s*الليلي|أوقات\s*الليل|اوقات\s*الليل|بالليل|ليلا|ليلاً|قبل\s*النوم|curfew|late\s*night)/iu,
  },
  {
    contextFlag: "isPageShieldEnabled",
    pattern:
      /(?:درع\s*الصفحات|شورتس|ريلز|الاستكشاف|استكشاف|منصة\s*الأضواء|منصة\s*الاضواء|بث\s*مباشر|page\s*shield|shorts|reels|explore|spotlight)/iu,
  },
  {
    contextFlag: "isWordShieldEnabled",
    pattern: /(?:درع\s*الكلمات|كلمات\s*البحث|كلمات\s*محفز|word\s*shield)/iu,
  },
  {
    contextFlag: "isWaqfaEnabled",
    pattern: /(?:وقفة|وَقْفَة|waqfa)/iu,
  },
  {
    contextFlag: "isNewInstallsLocked",
    pattern: /(?:تجميد\s*التطبيقات\s*الجديدة|تثبيت\s*تطبيقات\s*جديدة|new\s*install)/iu,
  },
  {
    contextFlag: "isYouTubeRestrictedEnabled",
    pattern: /(?:وضع\s*(?:تقييد\s*)?يوتيوب\s*المقيد|تقييد\s*يوتيوب|youtube\s*restricted)/iu,
  },
];

const SELF_CONTROL_LOCK_NOTE_PATTERN =
  /(?:تعديل\s*الإعدادات|تعديل\s*الاعدادات|إلغاء\s*الدروع|الغاء\s*الدروع|فك\s*الحماية|أقفال\s*التحكم|خزنة\s*الوقت|حائط\s*الصد|self.?control\s*lock|tamper)/iu;

function normalizeForMatch(text) {
  return String(text || "")
    .replace(ARABIC_DIACRITICS_PATTERN, "")
    .trim();
}

export function parseMemoryNoteCategory(rawNote) {
  const text = String(rawNote || "").trim();
  const match = text.match(/^\[([A-Z_]+)\]\s*(.*)$/i);
  if (match) {
    return {
      category: match[1].toUpperCase(),
      body: match[2].trim(),
    };
  }
  const normalized = normalizeForMatch(text);
  if (LEGACY_TRIGGER_CONTENT_PATTERN.test(normalized)) {
    return { category: "TRIGGER", body: text };
  }
  return { category: "OTHER", body: text };
}

export function isExplicitMemoryInspection(cleanMessage = "") {
  const normalized = normalizeForMatch(cleanMessage);
  if (!normalized) return false;
  return EXPLICIT_MEMORY_INSPECTION_PATTERN.test(normalized);
}

export function isRecoveryOrLoopholeTurn({ mode = "chat", cleanMessage = "" } = {}) {
  if (mode === "urge" || mode === "loophole_audit" || mode === "recovery_coach") {
    return true;
  }
  if (mode === "activation_coach") {
    return false;
  }
  const normalized = normalizeForMatch(cleanMessage);
  if (!normalized) return false;
  return RECOVERY_OR_LOOPHOLE_INTENT_PATTERN.test(normalized);
}

export function isShieldAlreadyClosingNote(noteBody, deviceContext) {
  if (!deviceContext || typeof deviceContext !== "object") return false;
  const normalized = normalizeForMatch(noteBody);
  if (!normalized) return false;

  for (const rule of SHIELD_SUPPRESSION_RULES) {
    if (deviceContext[rule.contextFlag] === true && rule.pattern.test(normalized)) {
      return true;
    }
  }

  if (
    (deviceContext.hasSelfControlLocks === true || deviceContext.isCoreWallLocked === true) &&
    SELF_CONTROL_LOCK_NOTE_PATTERN.test(normalized)
  ) {
    return true;
  }

  return false;
}

/**
 * Filters sanitized `[CATEGORY] content` memory notes BEFORE prompt assembly:
 * 1. Explicit memory inspection ("فاكر عني إيه؟") -> return all notes for full user transparency.
 * 2. Operational notes (`PREFERENCE`, `DEVICE_NOTE`) -> always allowed as silent background context.
 * 3. Recovery notes (`TRIGGER`, `HABIT`) -> HARD-DROPPED outside recovery/loophole turns so they
 *    never cue or distract users during greetings, thanks, or tech support.
 * 4. Inside recovery/loophole turns -> `TRIGGER` notes whose bound shield is already `=== true`
 *    in live `deviceContext` are auto-suppressed.
 */
export function filterMemoryNotesForTurn(
  memoryNotes,
  { mode = "chat", cleanMessage = "", deviceContext = null } = {}
) {
  if (!Array.isArray(memoryNotes) || memoryNotes.length === 0) {
    return [];
  }

  if (mode === "activation_coach") {
    return [];
  }

  if (isExplicitMemoryInspection(cleanMessage)) {
    return memoryNotes;
  }

  const allowRecoveryNotes = isRecoveryOrLoopholeTurn({ mode, cleanMessage });
  const filtered = [];

  for (const note of memoryNotes) {
    const { category, body } = parseMemoryNoteCategory(note);
    if (category === "PREFERENCE" || category === "DEVICE_NOTE") {
      filtered.push(note);
      continue;
    }
    if (category === "TRIGGER") {
      if (!allowRecoveryNotes) continue;
      if (isShieldAlreadyClosingNote(body, deviceContext)) continue;
      filtered.push(note);
      continue;
    }
    if (category === "HABIT") {
      if (!allowRecoveryNotes) continue;
      filtered.push(note);
      continue;
    }
    // Uncategorized non-trigger notes remain available.
    filtered.push(note);
  }

  return filtered;
}
