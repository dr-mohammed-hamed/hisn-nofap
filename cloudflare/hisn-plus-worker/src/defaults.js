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
const DEFAULT_SUPPORT_URL = "https://t.me/hisn_org";
const WALLET_NUMBER_RE = /^[0-9+][0-9\s-]{7,20}$/;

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

export function buildDefaultPlusConfig(env = {}) {
  const instapayHandle = env?.DEFAULT_INSTAPAY_HANDLE || "mh22887565";
  const instapayUrl =
    env?.DEFAULT_INSTAPAY_URL || "https://ipn.eg/S/mh22887565/instapay/4zd31u";
  const supportTelegramUrl =
    normalizeSupportTelegramUrl(env?.DEFAULT_SUPPORT_TELEGRAM_URL) || DEFAULT_SUPPORT_URL;
  const walletNumber = normalizeWalletNumber(env?.DEFAULT_WALLET_NUMBER);
  const hasWallet = walletNumber.length > 0;
  const giftVaultEnabled =
    String(env?.GIFT_VAULT_ENABLED ?? "true").toLowerCase() !== "false";

  return {
    schemaVersion: 2,
    updatedAtMs: 0,
    plans: [
      {
        id: "quarterly_150",
        durationDays: 90,
        priceEgp: 150,
        monthlyEquivalentEgp: 50,
        isDefault: true,
        enabled: true,
        titleAr: "باقة 3 شهور (الأساسية)",
        titleEn: "3-Month Plan (Primary)",
        subtitleAr: "150 ج.م كل 3 شهور • أقل من 2 جنيه في اليوم (وفّر 30 ج.م)",
        subtitleEn: "150 EGP every 3 months • Less than 2 EGP/day (Save 30 EGP)",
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
        titleAr: "باقة شهر واحد",
        titleEn: "1-Month Plan",
        subtitleAr: "60 ج.م لمدة 30 يوماً",
        subtitleEn: "60 EGP for 30 days",
        badgeAr: null,
        badgeEn: null,
      },
    ],
    transparencyMeter: {
      enabled: true,
      monthLabelAr: "الشهر الحالي",
      monthLabelEn: "Current Month",
      coveragePercent: 0,
      activeSupportersCount: 0,
      noteAr:
        "تغطية نفقات الخوادم والذكاء الاصطناعي وتفرّغ المطوّر لإبقاء الحماية مجانية للجميع.",
      noteEn:
        "Covers servers, AI infrastructure, and developer dedication to keep protection 100% free.",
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
      schemaVersion: 2,
      plans: nextPlans,
      channels: nextChannels,
      supportTelegramUrl: nextSupportUrl,
    },
    migrated: changed,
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
