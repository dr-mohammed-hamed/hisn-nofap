// Default cloud config seed for Hisn Plus (Egypt v1) and receipt image validator.
// ZERO-STORAGE: Receipt bytes are validated in memory only and never persisted.

export const ALLOWED_RECEIPT_MIME_TYPES = new Set([
  "image/jpeg",
  "image/png",
  "image/webp",
]);

export const MAX_RECEIPT_BYTES = 2 * 1024 * 1024; // 2 MiB

export function buildDefaultPlusConfig(env = {}) {
  const instapayHandle = env?.DEFAULT_INSTAPAY_HANDLE || "mh22887565";
  const instapayUrl =
    env?.DEFAULT_INSTAPAY_URL || "https://ipn.eg/S/mh22887565/instapay/4zd31u";
  const giftVaultEnabled =
    String(env?.GIFT_VAULT_ENABLED ?? "true").toLowerCase() !== "false";

  return {
    schemaVersion: 1,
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
        subtitleAr: "150 ج.م كل 3 شهور • تعادل 50 ج.م/شهرياً",
        subtitleEn: "150 EGP every 3 months • 50 EGP/month",
        badgeAr: "الاختيار الأساسي",
        badgeEn: "Primary Choice",
      },
      {
        id: "monthly_50",
        durationDays: 30,
        priceEgp: 50,
        monthlyEquivalentEgp: 50,
        isDefault: false,
        enabled: true,
        titleAr: "تجربة شهر واحد",
        titleEn: "1-Month Trial",
        subtitleAr: "50 ج.م لمدة 30 يوماً",
        subtitleEn: "50 EGP for 30 days",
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
        enabled: false,
        titleAr: "محفظة إلكترونية (فودافون كاش / غيرها)",
        titleEn: "Mobile Wallet (Egypt)",
        displayValue: "",
        actionUrl: null,
        targetPackage: null,
        requiresBankingCloak: false,
        instructionsAr: "قريباً — يمكنك الدفع عبر إنستاباي حالياً.",
        instructionsEn: "Coming soon — please use InstaPay for now.",
      },
    ],
    giftVaultEnabled,
    supportTelegramUrl: null,
  };
}

export function mergeConfigWithDefaults(stored, env = {}) {
  const base = buildDefaultPlusConfig(env);
  if (!stored || typeof stored !== "object") return base;

  const merged = {
    ...base,
    ...stored,
    schemaVersion: 1,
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
