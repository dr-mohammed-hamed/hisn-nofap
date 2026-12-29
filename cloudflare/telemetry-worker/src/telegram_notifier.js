export const USER_NOTE_START = "<!-- HISN_USER_NOTE_START -->";
export const USER_NOTE_END = "<!-- HISN_USER_NOTE_END -->";

const DEFAULT_MAX_CAPTION_CHARS = 1000;
const TELEGRAM_TIMEOUT_MS = 8000;

export function extractUserNote(reportText) {
  if (typeof reportText !== "string") return "";
  const startIdx = reportText.indexOf(USER_NOTE_START);
  if (startIdx === -1) return "";
  const contentStart = startIdx + USER_NOTE_START.length;
  const endIdx = reportText.indexOf(USER_NOTE_END, contentStart);
  if (endIdx === -1) return "";
  return reportText.slice(contentStart, endIdx).trim();
}

export function truncateCaption(text, maxChars = DEFAULT_MAX_CAPTION_CHARS) {
  const safeText = String(text ?? "");
  if (maxChars <= 0) return "";
  const codePoints = Array.from(safeText);
  if (codePoints.length <= maxChars) return safeText;
  return `${codePoints.slice(0, maxChars - 1).join("")}…`;
}

export function buildTelegramCaption({
  referenceCode,
  channel,
  trigger,
  versionCode,
  deviceModel,
  userNote,
}) {
  const lines = [
    `Reference: ${referenceCode}`,
    `Trigger: ${trigger}`,
    `Channel: ${channel}`,
    `Version: ${versionCode}`,
    `Device: ${deviceModel}`,
  ];

  const trimmedNote = typeof userNote === "string" ? userNote.trim() : "";
  if (trimmedNote) {
    lines.push("", "User message:", trimmedNote);
  }

  return truncateCaption(lines.join("\n"), DEFAULT_MAX_CAPTION_CHARS);
}

export async function notifyTelegram(
  env,
  {
    referenceCode,
    channel,
    trigger,
    versionCode,
    deviceModel,
    bodyText,
    fileName,
    fetchImpl = fetch,
  }
) {
  const token = typeof env?.TELEGRAM_BOT_TOKEN === "string" ? env.TELEGRAM_BOT_TOKEN.trim() : "";
  const chatId =
    env?.TELEGRAM_ADMIN_CHAT_ID !== undefined && env?.TELEGRAM_ADMIN_CHAT_ID !== null
      ? String(env.TELEGRAM_ADMIN_CHAT_ID).trim()
      : "";

  if (!token || !chatId) {
    return { sent: false, reason: "not_configured" };
  }

  try {
    const userNote = extractUserNote(bodyText);
    const caption = buildTelegramCaption({
      referenceCode,
      channel,
      trigger,
      versionCode,
      deviceModel,
      userNote,
    });

    const formData = new FormData();
    formData.append("chat_id", chatId);
    formData.append("caption", caption);
    formData.append(
      "document",
      new Blob([bodyText], { type: "text/markdown; charset=utf-8" }),
      fileName || `${referenceCode}_${trigger}.md`
    );

    const response = await fetchImpl(`https://api.telegram.org/bot${token}/sendDocument`, {
      method: "POST",
      body: formData,
      signal: AbortSignal.timeout(TELEGRAM_TIMEOUT_MS),
    });

    if (!response.ok) {
      console.warn(
        JSON.stringify({
          event: "telegram_notify_failed",
          status: response.status,
          errorName: "HttpError",
          referenceCode,
        })
      );
      return { sent: false, reason: `http_${response.status}` };
    }

    return { sent: true };
  } catch (err) {
    console.warn(
      JSON.stringify({
        event: "telegram_notify_failed",
        status: null,
        errorName: err?.name || "Error",
        referenceCode,
      })
    );
    return { sent: false, reason: "request_failed" };
  }
}
