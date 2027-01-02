// Channel adapter abstraction so app and future Telegram bot share assistant_core.js cleanly.

export const TELEGRAM_COMMUNITY_URL = "https://t.me/hisn_org";
export const TELEGRAM_MAX_MESSAGE_CHARS = 4096;

const CHANNEL_CONFIGS = Object.freeze({
  app: Object.freeze({
    id: "app",
    supportsActionChips: true,
    supportsMemoryUpdate: true,
    maxReplyChars: 0, // 0 = no channel truncation
  }),
  telegram: Object.freeze({
    id: "telegram",
    supportsActionChips: false,
    supportsMemoryUpdate: false,
    maxReplyChars: TELEGRAM_MAX_MESSAGE_CHARS,
  }),
});

export function normalizeChannel(rawChannel) {
  if (typeof rawChannel !== "string") return "app";
  const normalized = rawChannel.trim().toLowerCase().replace(/[^a-z0-9_-]/g, "_").slice(0, 24);
  if (normalized === "telegram") return "telegram";
  return "app";
}

export function getChannelConfig(rawChannel) {
  const channel = normalizeChannel(rawChannel);
  return CHANNEL_CONFIGS[channel] || CHANNEL_CONFIGS.app;
}

/**
 * Formats an assistant reply and its scrubbed action tags for the target channel.
 * - `app`: preserves clean text + `[[ACTION:...]]` tags inside the reply and actions array.
 * - `telegram`: strips `[[ACTION:...]]` tags, appends `https://t.me/hisn_org` only if
 *   `OPEN_TELEGRAM_COMMUNITY` was emitted and not already present, and truncates safely <= 4096 chars.
 */
export function formatChannelReply(text, actions = [], rawChannel = "app") {
  const config = getChannelConfig(rawChannel);
  const safeText = typeof text === "string" ? text : "";
  const safeActions = Array.isArray(actions) ? actions : [];

  if (config.id === "app") {
    return {
      text: safeText,
      actions: safeActions,
      channel: config.id,
    };
  }

  // Telegram formatting: strip action markers and optionally surface community URL.
  let formatted = safeText
    .replace(/\[\[ACTION:[A-Z0-9_]+(?:\|[^\]]*)?\]\]/g, "")
    .replace(/[ \t]+\n/g, "\n")
    .replace(/\n{3,}/g, "\n\n")
    .trim();

  const emittedTelegramAction = safeActions.some((tag) =>
    String(tag).startsWith("[[ACTION:OPEN_TELEGRAM_COMMUNITY")
  );
  if (emittedTelegramAction && !formatted.toLowerCase().includes("t.me/hisn_org")) {
    formatted = formatted
      ? `${formatted}\n\n${TELEGRAM_COMMUNITY_URL}`
      : TELEGRAM_COMMUNITY_URL;
  }

  if (config.maxReplyChars > 0 && formatted.length > config.maxReplyChars) {
    formatted = `${formatted.slice(0, config.maxReplyChars - 1).trimEnd()}…`;
  }

  return {
    text: formatted,
    actions: [],
    channel: config.id,
  };
}
