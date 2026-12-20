// Zero-dependency image attachment validation and normalization.
// SECURITY: No remote URLs (SSRF prevention), strict MIME allowlist, strict Base64 check,
// decoded byte-size cap computed before decoding, magic-bytes and header/dimension checks on first 24 bytes only.
// ZERO-LOG: Never log, persist, or embed raw image bytes or base64 data in errors or metrics.

export const ALLOWED_IMAGE_MIME_TYPES = new Set([
  "image/jpeg",
  "image/png",
  "image/webp",
]);

export const DEFAULT_MAX_IMAGES = 2;
export const DEFAULT_MAX_IMAGE_BYTES = 2 * 1024 * 1024; // 2 MiB
export const MAX_IMAGE_DIMENSION = 8192;

const BASE64_REGEX = /^[A-Za-z0-9+/]*={0,2}$/;
const REMOTE_SCHEME_REGEX = /^(?:https?|file|ftp|blob):/i;
const DATA_URI_REGEX = /^data:([^;,]+);base64,([\s\S]*)$/i;
const DATA_MIME_PREFIX_REGEX = /^data:([^;,]+)/i;

function parsePositiveInt(val, fallback) {
  if (typeof val === "number") {
    return Number.isInteger(val) && val > 0 ? val : fallback;
  }
  if (typeof val === "string") {
    const trimmed = val.trim();
    if (!/^\d+$/.test(trimmed)) return fallback;
    const n = Number(trimmed);
    return Number.isSafeInteger(n) && n > 0 ? n : fallback;
  }
  return fallback;
}

export function getImageConfig(env) {
  return {
    maxImages: parsePositiveInt(env?.MAX_IMAGES_PER_REQUEST, DEFAULT_MAX_IMAGES),
    maxImageBytes: parsePositiveInt(env?.MAX_IMAGE_BYTES, DEFAULT_MAX_IMAGE_BYTES),
  };
}

function isPlainObject(value) {
  if (value === null || typeof value !== "object" || Array.isArray(value)) {
    return false;
  }
  const proto = Object.getPrototypeOf(value);
  return proto === Object.prototype || proto === null;
}

function hasValidMagicBytes(bytes, mimeType, decodedBytes) {
  if (mimeType === "image/jpeg") {
    return (
      decodedBytes >= 16 &&
      bytes.length >= 4 &&
      bytes[0] === 0xff &&
      bytes[1] === 0xd8 &&
      bytes[2] === 0xff &&
      bytes[3] >= 0xc0 &&
      bytes[3] <= 0xff
    );
  }
  if (mimeType === "image/png") {
    if (
      decodedBytes < 24 ||
      bytes.length < 24 ||
      bytes[0] !== 0x89 ||
      bytes[1] !== 0x50 ||
      bytes[2] !== 0x4e ||
      bytes[3] !== 0x47 ||
      bytes[4] !== 0x0d ||
      bytes[5] !== 0x0a ||
      bytes[6] !== 0x1a ||
      bytes[7] !== 0x0a ||
      bytes[12] !== 0x49 || // I
      bytes[13] !== 0x48 || // H
      bytes[14] !== 0x44 || // D
      bytes[15] !== 0x52 // R
    ) {
      return false;
    }
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const width = view.getUint32(16, false);
    const height = view.getUint32(20, false);
    return width > 0 && width <= MAX_IMAGE_DIMENSION && height > 0 && height <= MAX_IMAGE_DIMENSION;
  }
  if (mimeType === "image/webp") {
    if (
      decodedBytes < 16 ||
      bytes.length < 16 ||
      bytes[0] !== 0x52 || // R
      bytes[1] !== 0x49 || // I
      bytes[2] !== 0x46 || // F
      bytes[3] !== 0x46 || // F
      bytes[8] !== 0x57 || // W
      bytes[9] !== 0x45 || // E
      bytes[10] !== 0x42 || // B
      bytes[11] !== 0x50 // P
    ) {
      return false;
    }
    const fourCc = String.fromCharCode(bytes[12], bytes[13], bytes[14], bytes[15]);
    return fourCc === "VP8 " || fourCc === "VP8L" || fourCc === "VP8X";
  }
  return false;
}

function invalidImageError(messageAr, messageEn) {
  return {
    ok: false,
    status: 400,
    error: "invalid_image",
    messageAr: messageAr || "تعذر قراءة إحدى الصور المرفقة. يرجى اختيار صورة صالحة بصيغة JPEG أو PNG أو WebP.",
    messageEn: messageEn || "One of the attached images is invalid. Please attach a valid JPEG, PNG, or WebP image.",
  };
}

function unsupportedTypeError() {
  return {
    ok: false,
    status: 400,
    error: "unsupported_image_type",
    messageAr: "نوع الصورة غير مدعوم. الصيغ المدعومة هي JPEG وPNG وWebP فقط.",
    messageEn: "Unsupported image type. Only JPEG, PNG, and WebP images are supported.",
  };
}

function tooLargeError(maxImageBytes) {
  const isMb = maxImageBytes >= 1024 * 1024;
  const mbStr = (maxImageBytes / (1024 * 1024)).toFixed(1).replace(/\.0$/, "");
  const kbVal = Math.max(1, Math.round(maxImageBytes / 1024));
  const labelEn = isMb ? `${mbStr} MB` : `${kbVal} KB`;
  const labelAr = isMb ? `${mbStr} ميجابايت` : `${kbVal} كيلوبايت`;
  return {
    ok: false,
    status: 413,
    error: "image_too_large",
    messageAr: `حجم الصورة يتجاوز الحد المسموح (${labelAr}). يرجى تصغيرها والمحاولة مجدداً.`,
    messageEn: `Image size exceeds the allowed limit (${labelEn}). Please resize it and try again.`,
  };
}

export function validateAndNormalizeImages(
  rawImages,
  { maxImages = DEFAULT_MAX_IMAGES, maxImageBytes = DEFAULT_MAX_IMAGE_BYTES } = {}
) {
  if (rawImages === undefined || rawImages === null) {
    return { ok: true, images: [] };
  }
  if (!Array.isArray(rawImages)) {
    return invalidImageError();
  }
  if (rawImages.length === 0) {
    return { ok: true, images: [] };
  }
  if (rawImages.length > maxImages) {
    return {
      ok: false,
      status: 400,
      error: "too_many_images",
      messageAr: `يمكنك إرفاق ما يصل إلى ${maxImages} صور في الرسالة الواحدة.`,
      messageEn: `You can attach up to ${maxImages} images per message.`,
    };
  }

  const normalized = [];
  for (const item of rawImages) {
    if (!isPlainObject(item)) {
      return invalidImageError();
    }
    if (Object.prototype.hasOwnProperty.call(item, "url") && item.url !== undefined) {
      return invalidImageError(
        "لا يُسمح بروابط الصور الخارجية. يرجى إرفاق الصورة مباشرة.",
        "Remote image URLs are not allowed. Please attach the image directly."
      );
    }

    let rawData = null;
    if (item.dataBase64 !== undefined) {
      if (typeof item.dataBase64 !== "string") {
        return invalidImageError();
      }
      rawData = item.dataBase64;
    } else if (item.data !== undefined) {
      if (typeof item.data !== "string") {
        return invalidImageError();
      }
      rawData = item.data;
    } else {
      return invalidImageError();
    }

    const trimmed = rawData.trim();
    if (!trimmed) {
      return invalidImageError();
    }
    if (REMOTE_SCHEME_REGEX.test(trimmed)) {
      return invalidImageError(
        "لا يُسمح بروابط الصور الخارجية. يرجى إرفاق الصورة مباشرة.",
        "Remote image URLs are not allowed. Please attach the image directly."
      );
    }

    let declaredMime = "";
    if (item.mimeType !== undefined && item.mimeType !== null) {
      if (typeof item.mimeType !== "string") {
        return unsupportedTypeError();
      }
      declaredMime = item.mimeType.trim().toLowerCase();
      if (declaredMime && !ALLOWED_IMAGE_MIME_TYPES.has(declaredMime)) {
        return unsupportedTypeError();
      }
    }

    let prefixMime = "";
    let payloadStr = trimmed;
    if (/^data:/i.test(trimmed)) {
      const uriMatch = DATA_URI_REGEX.exec(trimmed);
      if (!uriMatch) {
        const mimeMatch = DATA_MIME_PREFIX_REGEX.exec(trimmed);
        if (mimeMatch && !ALLOWED_IMAGE_MIME_TYPES.has(mimeMatch[1].trim().toLowerCase())) {
          return unsupportedTypeError();
        }
        return invalidImageError();
      }
      prefixMime = uriMatch[1].trim().toLowerCase();
      if (!ALLOWED_IMAGE_MIME_TYPES.has(prefixMime)) {
        return unsupportedTypeError();
      }
      if (declaredMime && declaredMime !== prefixMime) {
        return invalidImageError();
      }
      payloadStr = uriMatch[2];
    }

    const effectiveMime = prefixMime || declaredMime;
    if (!effectiveMime || !ALLOWED_IMAGE_MIME_TYPES.has(effectiveMime)) {
      return unsupportedTypeError();
    }

    // Avoid allocating an extra multi-MB copy when base64 contains no whitespace.
    const cleanB64 = /\s/.test(payloadStr) ? payloadStr.replace(/\s+/g, "") : payloadStr;
    if (!cleanB64 || cleanB64.length % 4 !== 0 || !BASE64_REGEX.test(cleanB64)) {
      return invalidImageError();
    }

    const padding = cleanB64.endsWith("==") ? 2 : cleanB64.endsWith("=") ? 1 : 0;
    const decodedBytes = Math.floor((cleanB64.length * 3) / 4) - padding;
    if (decodedBytes <= 0) {
      return invalidImageError();
    }
    if (decodedBytes > maxImageBytes) {
      return tooLargeError(maxImageBytes);
    }

    // Decode only the first 32 base64 chars (up to 24 bytes) to verify magic bytes & PNG IHDR/WebP FourCC without double-decoding.
    const prefixSlice = cleanB64.slice(0, 32);
    let binaryPrefix;
    try {
      binaryPrefix = atob(prefixSlice);
    } catch {
      return invalidImageError();
    }
    const headerBytes = new Uint8Array(binaryPrefix.length);
    for (let i = 0; i < binaryPrefix.length; i++) {
      headerBytes[i] = binaryPrefix.charCodeAt(i);
    }
    if (!hasValidMagicBytes(headerBytes, effectiveMime, decodedBytes)) {
      return invalidImageError();
    }

    normalized.push({
      mimeType: effectiveMime,
      dataBase64: cleanB64,
      approxBytes: decodedBytes,
    });
  }

  return { ok: true, images: normalized };
}
