// Default cloud config seed for Hisn Plus (Egypt v1) and receipt image validator.
// ZERO-STORAGE: Receipt bytes are validated in memory only and never persisted.

export const ALLOWED_RECEIPT_MIME_TYPES = new Set([
  "image/jpeg",
  "image/png",
  "image/webp",
]);

export const MAX_RECEIPT_BYTES = 2 * 1024 * 1024; // 2 MiB

export const WALLET_ENABLED_INSTRUCTIONS_AR =
  "حوّل عبر فودافون كاش أو أي محفظة إلكترونية إلى الرقم أعلاه، ثم أدخل رقم المحفظة المحوّل منها أو آخر 4 أرقام لتأكيد التفعيل.";
export const WALLET_ENABLED_INSTRUCTIONS_EN =
  "Transfer via Vodafone Cash or any mobile wallet to the number above, then enter the sender wallet number or last 4 digits.";

const ALLOWED_SUPPORT_HOSTS = new Set(["t.me", "telegram.me"]);
const ALLOWED_KOFI_HOSTS = new Set(["ko-fi.com", "www.ko-fi.com"]);
const DEFAULT_SUPPORT_URL = "https://t.me/hisn_org";
const WALLET_NUMBER_RE = /^[0-9+][0-9\s-]{7,20}$/;

export function normalizeKofiUrl(raw) {
  if (typeof raw !== "string") return null;
  const candidate = raw.trim();
  if (!candidate || candidate.length > 300 || candidate.includes("\\")) return null;
  try {
    const parsed = new URL(candidate);
    if (parsed.protocol !== "https:") return null;
    if (parsed.username || parsed.password) return null;
    if (!ALLOWED_KOFI_HOSTS.has(parsed.hostname.toLowerCase())) return null;
    return parsed.toString();
  } catch {
    return null;
  }
}

export function normalizeSupportTelegramUrl(raw) {
  if (typeof raw !== "string") return null;
  const candidate = raw.trim();
  if (!candidate || candidate.length > 300 || candidate.includes("\\")) return null;
  try {
    const parsed = new URL(candidate);
    if (parsed.protocol !== "https:") return null;
    if (parsed.username || parsed.password) return null;
    if (!ALLOWED_SUPPORT_HOSTS.has(parsed.hostname.toLowerCase())) return null;
    return parsed.toString();
  } catch {
    return null;
  }
}

export function normalizeWalletNumber(raw) {
  if (typeof raw !== "string") return "";
  const candidate = raw.trim();
  if (!candidate || candidate.length > 120) return "";
  return WALLET_NUMBER_RE.test(candidate) ? candidate : "";
}

export const DEFAULT_INSTAPAY_HANDLE = "mh22887565@instapay";
export const DEFAULT_KOFI_URL = "https://ko-fi.com/dr_mohammed_hamed";
export const QUARTERLY_SUBTITLE_AR = "150 ج.م كل 3 شهور • تفتح جميع مزايا حِصْن بلس";
export const QUARTERLY_SUBTITLE_EN = "150 EGP every 3 months • Unlocks all Hisn Plus features";

export function buildPartnerPlans() {
  return [
    {
      id: "partner_500",
      durationDays: 365,
      priceEgp: 500,
      monthlyEquivalentEgp: 42,
      isDefault: false,
      enabled: true,
      allowCustomAmount: false,
      titleAr: "الباقة السنوية (500 ج.م)",
      titleEn: "Annual Plan (500 EGP)",
      subtitleAr: "اشتراك حِصْن بلس لمدة سنة كاملة (365 يوماً) بجميع المزايا",
      subtitleEn: "Full Hisn Plus subscription for 1 full year (365 days)",
      badgeAr: "سنة كاملة",
      badgeEn: "1 Full Year",
    },
    {
      id: "partner_1000",
      durationDays: 365,
      priceEgp: 1000,
      monthlyEquivalentEgp: 84,
      isDefault: false,
      enabled: true,
      allowCustomAmount: false,
      titleAr: "حزمة الراعي (1000 ج.م)",
      titleEn: "Patron Bundle (1000 EGP)",
      subtitleAr: "اشتراك سنة كاملة لك + كود قسيمة إهداء سنة كاملة (GIFT) لصديق",
      subtitleEn: "1 full year for you + 1-year gift license code (GIFT) for a friend",
      badgeAr: "سنة + قسيمة سنة",
      badgeEn: "1 Year + 1-Year Gift",
    },
    {
      id: "partner_custom",
      durationDays: 90,
      priceEgp: 500,
      monthlyEquivalentEgp: 167,
      isDefault: false,
      enabled: false,
      allowCustomAmount: false,
      titleAr: "موقوفة",
      titleEn: "Disabled",
      subtitleAr: "",
      subtitleEn: "",
      badgeAr: null,
      badgeEn: null,
    },
  ];
}

function buildKofiChannel(env = {}) {
  const actionUrl = normalizeKofiUrl(env?.DEFAULT_KOFI_URL) || DEFAULT_KOFI_URL;
  const parsed = new URL(actionUrl);
  const displayValue = `${parsed.hostname}${parsed.pathname}`.replace(/\/$/, "");
  return {
    id: "kofi_intl",
    type: "OTHER",
    enabled: true,
    titleAr: "خارج مصر — بطاقة بنكية / PayPal (Ko-fi)",
    titleEn: "International — Card / PayPal (Ko-fi)",
    displayValue,
    actionUrl,
    targetPackage: null,
    requiresBankingCloak: false,
    instructionsAr:
      "لمن خارج مصر: افتح صفحة Ko-fi واشترِ باقة حِصْن بلس المناسبة ($5 لـ 3 شهور أو $15 لسنة)، ثم أدخل الاسم أو الإيميل المستخدم في الدفع لتأكيد التفعيل.",
    instructionsEn:
      "Outside Egypt: open Ko-fi and purchase a Hisn Plus pass ($5 / 3 months or $15 / year), then enter the payer name or email to confirm activation.",
  };
}

export function buildDefaultPlusConfig(env = {}) {
  const rawInstapay = (env?.DEFAULT_INSTAPAY_HANDLE || DEFAULT_INSTAPAY_HANDLE).trim();
  const instapayHandle = rawInstapay && !rawInstapay.includes("@")
    ? `${rawInstapay}@instapay`
    : (rawInstapay || DEFAULT_INSTAPAY_HANDLE);
  const instapayUrl =
    env?.DEFAULT_INSTAPAY_URL || "https://ipn.eg/S/mh22887565/instapay/4zd31u";
  const supportTelegramUrl =
    normalizeSupportTelegramUrl(env?.DEFAULT_SUPPORT_TELEGRAM_URL) || DEFAULT_SUPPORT_URL;
  const walletNumber = normalizeWalletNumber(env?.DEFAULT_WALLET_NUMBER);
  const hasWallet = walletNumber.length > 0;
  const giftVaultEnabled =
    String(env?.GIFT_VAULT_ENABLED ?? "true").toLowerCase() !== "false";

  return {
    schemaVersion: 4,
    updatedAtMs: 0,
    plans: [
      {
        id: "quarterly_150",
        durationDays: 90,
        priceEgp: 150,
        monthlyEquivalentEgp: 50,
        isDefault: true,
        enabled: true,
        allowCustomAmount: false,
        titleAr: "باقة 3 شهور (الأساسية)",
        titleEn: "3-Month Plan (Primary)",
        subtitleAr: QUARTERLY_SUBTITLE_AR,
        subtitleEn: QUARTERLY_SUBTITLE_EN,
        badgeAr: "أقل من 2 جنيه في اليوم",
        badgeEn: "Less than 2 EGP/day",
      },
      {
        id: "monthly_60",
        durationDays: 30,
        priceEgp: 60,
        monthlyEquivalentEgp: 60,
        isDefault: false,
        enabled: true,
        allowCustomAmount: false,
        titleAr: "باقة شهر واحد",
        titleEn: "1-Month Plan",
        subtitleAr: "60 ج.م لمدة 30 يوماً",
        subtitleEn: "60 EGP for 30 days",
        badgeAr: null,
        badgeEn: null,
      },
      ...buildPartnerPlans(),
    ],
    transparencyMeter: {
      enabled: true,
      monthLabelAr: "الشهر الحالي",
      monthLabelEn: "Current Month",
      coveragePercent: 0,
      activeSupportersCount: 0,
      noteAr:
        "اشتراكات حِصْن بلس تغطي تكاليف الخوادم والذكاء الاصطناعي وتطوير التطبيق ليبقى الإصدار الأساسي مجانياً للجميع.",
      noteEn:
        "Hisn Plus subscriptions fund servers, AI infrastructure, and development so core protection stays free for everyone.",
    },
    channels: [
      {
        id: "instapay_eg",
        type: "INSTAPAY",
        enabled: true,
        titleAr: "إنستاباي (InstaPay)",
        titleEn: "InstaPay",
        displayValue: instapayHandle,
        actionUrl: instapayUrl,
        targetPackage: "com.egyptianbanks.instapay",
        requiresBankingCloak: true,
        instructionsAr:
          "اضغط لفتح إنستاباي والتحويل إلى العنوان أعلاه، ثم أدخل اسم المرسل أو آخر 4 أرقام لتأكيد التفعيل.",
        instructionsEn:
          "Tap to open InstaPay and transfer to the handle above, then enter the sender name or last 4 digits.",
      },
      buildKofiChannel(env),
      {
        id: "wallet_eg",
        type: "MOBILE_WALLET",
        enabled: hasWallet,
        titleAr: "محفظة إلكترونية (فودافون كاش / غيرها)",
        titleEn: "Mobile Wallet (Egypt)",
        displayValue: walletNumber,
        actionUrl: null,
        targetPackage: null,
        requiresBankingCloak: false,
        instructionsAr: hasWallet
          ? WALLET_ENABLED_INSTRUCTIONS_AR
          : "قريباً — يمكنك تفعيلها من بوت الإدارة أو الدفع عبر إنستاباي حالياً.",
        instructionsEn: hasWallet
          ? WALLET_ENABLED_INSTRUCTIONS_EN
          : "Coming soon — enable via the Telegram admin bot or use InstaPay for now.",
      },
    ],
    giftVaultEnabled,
    supportTelegramUrl,
  };
}

export function migrateConfigToV2(merged, env = {}) {
  const defaultSupport =
    normalizeSupportTelegramUrl(env?.DEFAULT_SUPPORT_TELEGRAM_URL) || DEFAULT_SUPPORT_URL;
  const walletNumber = normalizeWalletNumber(env?.DEFAULT_WALLET_NUMBER);
  const currentVersion = Number(merged?.schemaVersion || 0);
  const plans = Array.isArray(merged?.plans) ? merged.plans : [];
  const hasLegacyMonthly50 = plans.some((p) => p?.id === "monthly_50");
  const hasMonthly60 = plans.some((p) => p?.id === "monthly_60");
  const channels = Array.isArray(merged?.channels) ? merged.channels : [];
  const shouldMigrateV1 = currentVersion < 2 || hasLegacyMonthly50;
  const walletNeedsEnvFill =
    currentVersion < 2 &&
    walletNumber.length > 0 &&
    channels.some(
      (c) =>
        c?.id === "wallet_eg" &&
        !String(c.displayValue || "").trim()
    );
  const supportMissing =
    !merged?.supportTelegramUrl ||
    !String(merged.supportTelegramUrl).trim();

  if (
    !shouldMigrateV1 &&
    !walletNeedsEnvFill &&
    !supportMissing
  ) {
    return { config: merged, migrated: false };
  }

  let changed = currentVersion < 2;

  const nextPlans = [];
  for (const p of plans) {
    if (p?.id === "monthly_50") {
      changed = true;
      if (hasMonthly60) {
        continue;
      }
      nextPlans.push({
        ...p,
        id: "monthly_60",
        durationDays: 30,
        priceEgp: 60,
        monthlyEquivalentEgp: 60,
        isDefault: Boolean(p.isDefault),
        enabled: typeof p.enabled === "boolean" ? p.enabled : true,
        titleAr: "باقة شهر واحد",
        titleEn: "1-Month Plan",
        subtitleAr: "60 ج.م لمدة 30 يوماً",
        subtitleEn: "60 EGP for 30 days",
        badgeAr: null,
        badgeEn: null,
      });
      continue;
    }
    if (shouldMigrateV1 && p?.id === "quarterly_150") {
      const targetSubAr = "150 ج.م كل 3 شهور • أقل من 2 جنيه في اليوم (وفّر 30 ج.م)";
      const targetSubEn = "150 EGP every 3 months • Less than 2 EGP/day (Save 30 EGP)";
      const targetBadgeAr = "أقل من 2 جنيه في اليوم";
      const targetBadgeEn = "Less than 2 EGP/day";
      if (
        p.subtitleAr !== targetSubAr ||
        p.subtitleEn !== targetSubEn ||
        p.badgeAr !== targetBadgeAr ||
        p.badgeEn !== targetBadgeEn
      ) {
        changed = true;
        nextPlans.push({
          ...p,
          titleAr: p.titleAr || "باقة 3 شهور (الأساسية)",
          titleEn: p.titleEn || "3-Month Plan (Primary)",
          subtitleAr: targetSubAr,
          subtitleEn: targetSubEn,
          badgeAr: targetBadgeAr,
          badgeEn: targetBadgeEn,
        });
        continue;
      }
    }
    nextPlans.push(p);
  }

  const nextChannels = channels.map((c) => {
    if (
      walletNeedsEnvFill &&
      c?.id === "wallet_eg" &&
      !String(c.displayValue || "").trim()
    ) {
      changed = true;
      return {
        ...c,
        enabled: true,
        displayValue: walletNumber,
        instructionsAr: WALLET_ENABLED_INSTRUCTIONS_AR,
        instructionsEn: WALLET_ENABLED_INSTRUCTIONS_EN,
      };
    }
    return c;
  });

  const nextSupportUrl = supportMissing
    ? defaultSupport
    : merged.supportTelegramUrl;
  if (supportMissing) {
    changed = true;
  }

  return {
    config: {
      ...merged,
      schemaVersion: Math.max(currentVersion, 2),
      plans: nextPlans,
      channels: nextChannels,
      supportTelegramUrl: nextSupportUrl,
    },
    migrated: changed,
  };
}

export function migrateConfigToV3(merged, env = {}) {
  const v2 = migrateConfigToV2(merged, env);
  const base = v2.config;
  const currentVersion = Number(base?.schemaVersion || 0);
  if (currentVersion >= 3 && !v2.migrated) {
    return { config: base, migrated: false };
  }
  let changed = v2.migrated || currentVersion < 3;

  const plans = Array.isArray(base?.plans) ? [...base.plans] : [];
  const nextPlans = plans.map((p) => {
    if (p?.id === "quarterly_150") {
      const subAr = String(p.subtitleAr || "");
      const subEn = String(p.subtitleEn || "");
      if (subAr.includes("وفّر 30") || subEn.includes("Save 30")) {
        changed = true;
        return {
          ...p,
          subtitleAr: QUARTERLY_SUBTITLE_AR,
          subtitleEn: QUARTERLY_SUBTITLE_EN,
        };
      }
    }
    return p;
  });

  const existingPlanIds = new Set(nextPlans.map((p) => p?.id));
  for (const partnerPlan of buildPartnerPlans()) {
    if (!existingPlanIds.has(partnerPlan.id)) {
      nextPlans.push(partnerPlan);
      changed = true;
    }
  }

  const channels = Array.isArray(base?.channels) ? base.channels : [];
  const nextChannels = channels.map((c) => {
    if (!c) return c;
    if (c.id === "instapay_eg") {
      const val = String(c.displayValue || "").trim();
      if (val && !val.includes("@") && !/^\+?\d{10,15}$/.test(val)) {
        changed = true;
        return { ...c, displayValue: `${val}@instapay` };
      }
    }
    if (
      c.id === "wallet_eg" &&
      c.enabled === true &&
      String(c.displayValue || "").trim().length > 0
    ) {
      let next = c;
      const ar = String(c.instructionsAr || "");
      const en = String(c.instructionsEn || "");
      if (!ar.trim() || ar.includes("قريباً")) {
        changed = true;
        next = { ...next, instructionsAr: WALLET_ENABLED_INSTRUCTIONS_AR };
      }
      if (!en.trim() || en.includes("Coming soon")) {
        changed = true;
        next = { ...next, instructionsEn: WALLET_ENABLED_INSTRUCTIONS_EN };
      }
      return next;
    }
    return c;
  });

  if (!changed) {
    return { config: base, migrated: false };
  }

  return {
    config: {
      ...base,
      schemaVersion: Math.max(currentVersion, 3),
      plans: nextPlans,
      channels: nextChannels,
    },
    migrated: true,
  };
}

export function migrateConfigToV4(merged, env = {}) {
  const originalVersion = Number(merged?.schemaVersion || 0);
  const v3 = migrateConfigToV3(merged, env);
  const base = v3.config;
  const currentVersion = Number(base?.schemaVersion || 0);
  if (currentVersion >= 4 && !v3.migrated) {
    return { config: base, migrated: false };
  }

  const partnerMap = new Map(buildPartnerPlans().map((p) => [p.id, p]));
  const plans = Array.isArray(base?.plans) ? [...base.plans] : [];
  const seenPartnerIds = new Set();
  const nextPlans = plans.map((p) => {
    if (p?.id && partnerMap.has(p.id)) {
      seenPartnerIds.add(p.id);
      if (originalVersion >= 4) return p;
      const target = partnerMap.get(p.id);
      if (p.id === "partner_custom") {
        return { ...p, enabled: false, allowCustomAmount: false };
      }
      if (Number(p.durationDays) !== 90) return p;
      return {
        ...target,
        enabled: p.enabled !== false,
        priceEgp: p.priceEgp ?? target.priceEgp,
      };
    }
    return p;
  });
  for (const [id, plan] of partnerMap.entries()) {
    if (!seenPartnerIds.has(id)) {
      nextPlans.push({ ...plan });
    }
  }

  const channels = Array.isArray(base?.channels) ? [...base.channels] : [];
  if (!channels.some((c) => c?.id === "kofi_intl")) {
    channels.push(buildKofiChannel(env));
  }

  return {
    config: {
      ...base,
      schemaVersion: Math.max(currentVersion, 4),
      plans: nextPlans,
      channels,
    },
    migrated: true,
  };
}

export function mergeConfigWithDefaults(stored, env = {}) {
  const base = buildDefaultPlusConfig(env);
  if (!stored || typeof stored !== "object") return base;

  const merged = {
    ...base,
    ...stored,
    schemaVersion: stored.schemaVersion ?? 1,
    transparencyMeter: {
      ...base.transparencyMeter,
      ...(stored.transparencyMeter || {}),
    },
    plans: Array.isArray(stored.plans) && stored.plans.length > 0 ? stored.plans : base.plans,
    channels:
      Array.isArray(stored.channels) && stored.channels.length > 0
        ? stored.channels
        : base.channels,
  };
  return merged;
}

export function validateReceiptImageBytes(bytes, mimeType, maxBytes = MAX_RECEIPT_BYTES) {
  const normalizedMime = typeof mimeType === "string" ? mimeType.trim().toLowerCase() : "";
  if (!ALLOWED_RECEIPT_MIME_TYPES.has(normalizedMime)) {
    return {
      ok: false,
      status: 400,
      error: "unsupported_receipt_type",
      messageAr: "صيغة صورة الإيصال غير مدعومة. الصيغ المقبولة: JPEG وPNG وWebP.",
      messageEn: "Unsupported receipt format. Allowed: JPEG, PNG, WebP.",
    };
  }
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes || 0);
  if (arr.byteLength === 0) {
    return {
      ok: false,
      status: 400,
      error: "empty_receipt",
      messageAr: "ملف الإيصال فارغ.",
      messageEn: "Receipt image is empty.",
    };
  }
  if (arr.byteLength > maxBytes) {
    return {
      ok: false,
      status: 413,
      error: "receipt_too_large",
      messageAr: "حجم صورة الإيصال يتجاوز 2 ميجابايت.",
      messageEn: "Receipt image exceeds the 2 MB limit.",
    };
  }

  let validMagic = false;
  if (normalizedMime === "image/jpeg") {
    validMagic =
      arr.length >= 3 && arr[0] === 0xff && arr[1] === 0xd8 && arr[2] === 0xff;
  } else if (normalizedMime === "image/png") {
    validMagic =
      arr.length >= 8 &&
      arr[0] === 0x89 &&
      arr[1] === 0x50 &&
      arr[2] === 0x4e &&
      arr[3] === 0x47 &&
      arr[4] === 0x0d &&
      arr[5] === 0x0a &&
      arr[6] === 0x1a &&
      arr[7] === 0x0a;
  } else if (normalizedMime === "image/webp") {
    validMagic =
      arr.length >= 12 &&
      arr[0] === 0x52 && // R
      arr[1] === 0x49 && // I
      arr[2] === 0x46 && // F
      arr[3] === 0x46 && // F
      arr[8] === 0x57 && // W
      arr[9] === 0x45 && // E
      arr[10] === 0x42 && // B
      arr[11] === 0x50; // P
  }

  if (!validMagic) {
    return {
      ok: false,
      status: 400,
      error: "invalid_receipt_magic",
      messageAr: "ملف الإيصال لا يطابق صيغة صورة صالحة.",
      messageEn: "Receipt file does not match a valid image signature.",
    };
  }

  return { ok: true, mimeType: normalizedMime, sizeBytes: arr.byteLength };
}
