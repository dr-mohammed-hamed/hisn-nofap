// Telegram Admin Bot integration for Hisn Plus payment verification and live config.
// ZERO-STORAGE: Receipt images are forwarded straight to Telegram and never stored.
// ZERO-LOG: Never log sender references, personal notes, receipt bytes, or secrets.

import { constantTimeEqual } from "./crypto.js";
import { WALLET_ENABLED_INSTRUCTIONS_AR, WALLET_ENABLED_INSTRUCTIONS_EN } from "./defaults.js";

const TELEGRAM_API_BASE = "https://api.telegram.org";
const MAX_TELEGRAM_BODY_BYTES = 64 * 1024;
const ACTIVE_PAGE_SIZE = 5;

async function readTelegramBodyWithLimit(request, maxBytes = MAX_TELEGRAM_BODY_BYTES) {
  const cl = Number(request.headers.get("Content-Length") || 0);
  if (Number.isFinite(cl) && cl > maxBytes) {
    return { ok: false, status: 413, error: "payload_too_large" };
  }
  if (!request.body || typeof request.body.getReader !== "function") {
    const ab = await request.arrayBuffer();
    if (ab.byteLength > maxBytes) {
      return { ok: false, status: 413, error: "payload_too_large" };
    }
    return { ok: true, bytes: new Uint8Array(ab) };
  }
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > maxBytes) {
      await reader.cancel().catch(() => {});
      return { ok: false, status: 413, error: "payload_too_large" };
    }
    chunks.push(value);
  }
  const out = new Uint8Array(total);
  let offset = 0;
  for (const c of chunks) {
    out.set(c, offset);
    offset += c.byteLength;
  }
  return { ok: true, bytes: out };
}

function giftModeLabelAr(giftMode) {
  if (giftMode === "DIRECT_CODE") return "🎁 قسيمة إهداء (كود مباشر لصديق)";
  if (giftMode === "VAULT") return "🎟️ قسيمة لبنك القسائم المُهداة";
  return "👤 اشتراك شخصي";
}

function planLabelAr(planId) {
  if (planId === "quarterly_150") return "باقة 3 شهور";
  if (planId === "monthly_60" || planId === "monthly_50") return "باقة شهر";
  if (planId === "partner_500") return "الباقة السنوية (500 ج.م)";
  if (planId === "partner_1000") return "حزمة الراعي (1000 ج.م • سنة + قسيمة سنة)";
  if (planId === "partner_custom") return "طلب سابق (مبلغ مخصص)";
  return planId || "حصن بلس";
}

function shortChannelLabelAr(channel) {
  if (channel?.id === "instapay_eg") return "إنستاباي";
  if (channel?.id === "wallet_eg") return "المحفظة";
  if (channel?.id === "kofi_intl") return "Ko-fi";
  const title = String(channel?.titleAr || channel?.id || "قناة").trim();
  return title.length > 18 ? `${title.slice(0, 18)}…` : title;
}

function buildInlineKeyboard(requestId) {
  return {
    inline_keyboard: [
      [
        { text: "✅ تفعيل 3 شهور", callback_data: `apr:${requestId}:90` },
        { text: "✅ تفعيل شهر", callback_data: `apr:${requestId}:30` },
      ],
      [
        { text: "✅ تفعيل سنة (365 يوم)", callback_data: `apr:${requestId}:365` },
        { text: "❌ رفض", callback_data: `rej:${requestId}` },
      ],
    ],
  };
}

function buildMainMenuView() {
  return {
    text: [
      "🛡️ لوحة إدارة حصن بلس",
      "",
      "اختر ما تريد إدارته من الأزرار بالأسفل:",
      "• لتحديث رابط الدعم: /setsupport https://t.me/...",
    ].join("\n"),
    replyMarkup: {
      inline_keyboard: [
        [
          { text: "🔔 الطلبات المعلقة", callback_data: "menu:pending" },
          { text: "👥 المشتركون النشطون", callback_data: "menu:active:0" },
        ],
        [
          { text: "📊 الإحصائيات", callback_data: "menu:stats" },
          { text: "🎁 إصدار كود هدية", callback_data: "menu:gift" },
        ],
        [
          { text: "💳 قنوات الدفع", callback_data: "menu:channels" },
          { text: "📈 عداد الشفافية", callback_data: "menu:meter" },
        ],
      ],
    },
  };
}

function homeButtonRow(refreshCallback = null) {
  const row = [];
  if (refreshCallback) {
    row.push({ text: "🔄 تحديث", callback_data: refreshCallback });
  }
  row.push({ text: "🏠 القائمة الرئيسية", callback_data: "menu:home" });
  return row;
}

function formatPaymentMessage(reqRecord) {
  const lines = [
    `🔔 طلب تفعيل حصن بلس جديد`,
    `• الطلب: ${reqRecord.requestId}`,
    `• النوع: ${giftModeLabelAr(reqRecord.giftMode)}`,
    `• الباقة: ${planLabelAr(reqRecord.planId)} (${reqRecord.amountEgp} ج.م)`,
    `• القناة: ${reqRecord.channelId}`,
    `• مرجع المرسل: ${reqRecord.senderRef}`,
    `• الجهاز: ${reqRecord.installId}`,
  ];
  if (reqRecord.aliasedFromPlan) {
    lines.push(`• تنبيه: الطلب من نسخة قديمة (${reqRecord.aliasedFromPlan} ← ${reqRecord.planId})`);
  }
  if (reqRecord.note) {
    lines.push(`• ملاحظة: ${reqRecord.note}`);
  }
  return lines.join("\n");
}

async function tgCallJson(env, method, payload) {
  if (!env?.TELEGRAM_BOT_TOKEN) return { ok: false, skipped: true };
  const url = `${TELEGRAM_API_BASE}/bot${env.TELEGRAM_BOT_TOKEN}/${method}`;
  const res = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/json; charset=utf-8" },
    body: JSON.stringify(payload),
    signal: AbortSignal.timeout(10_000),
  });
  const data = await res.json().catch(() => ({ ok: res.ok }));
  if (!res.ok || data?.ok === false) {
    console.error(JSON.stringify({ event: "tg_api_failed", method, status: res.status, errorCode: data?.error_code || null }));
  }
  return data;
}

async function tgSendPhoto(env, chatId, caption, replyMarkup, receiptImage) {
  const url = `${TELEGRAM_API_BASE}/bot${env.TELEGRAM_BOT_TOKEN}/sendPhoto`;
  const form = new FormData();
  form.append("chat_id", String(chatId));
  form.append("caption", String(caption || "").slice(0, 1024));
  form.append("reply_markup", JSON.stringify(replyMarkup));
  const ext =
    receiptImage.mimeType === "image/png"
      ? "png"
      : receiptImage.mimeType === "image/webp"
        ? "webp"
        : "jpg";
  const blob = new Blob([receiptImage.bytes], { type: receiptImage.mimeType });
  form.append("photo", blob, `receipt.${ext}`);
  const res = await fetch(url, {
    method: "POST",
    body: form,
    signal: AbortSignal.timeout(10_000),
  });
  const data = await res.json().catch(() => ({ ok: res.ok }));
  if (!res.ok || data?.ok === false) {
    console.error(JSON.stringify({ event: "tg_api_failed", method: "sendPhoto", status: res.status, errorCode: data?.error_code || null }));
  }
  return data;
}

export async function sendPaymentRequestToAdmin(env, reqRecord, receiptImage = null) {
  if (!env?.TELEGRAM_BOT_TOKEN || !env?.TELEGRAM_ADMIN_CHAT_ID) {
    return { ok: false, skipped: true };
  }
  const text = formatPaymentMessage(reqRecord);
  const replyMarkup = buildInlineKeyboard(reqRecord.requestId);
  if (receiptImage?.bytes && receiptImage?.mimeType) {
    return await tgSendPhoto(env, env.TELEGRAM_ADMIN_CHAT_ID, text, replyMarkup, receiptImage);
  }
  return await tgCallJson(env, "sendMessage", {
    chat_id: env.TELEGRAM_ADMIN_CHAT_ID,
    text,
    reply_markup: replyMarkup,
  });
}

async function replyText(env, chatId, text, replyMarkup = null) {
  const payload = { chat_id: chatId, text };
  if (replyMarkup) payload.reply_markup = replyMarkup;
  return await tgCallJson(env, "sendMessage", payload);
}

async function sendOrEditView(env, chatId, messageId, hasMedia, view) {
  if (chatId && messageId && !hasMedia) {
    return await tgCallJson(env, "editMessageText", {
      chat_id: chatId,
      message_id: messageId,
      text: view.text,
      reply_markup: view.replyMarkup || { inline_keyboard: [] },
    });
  }
  return await replyText(env, chatId, view.text, view.replyMarkup || null);
}

async function callStore(storeStub, path, options = {}) {
  const res = await storeStub.fetch(`https://plus-store${path}`, options);
  const data = await res.json().catch(() => ({}));
  return { ok: res.ok, status: res.status, data };
}

async function setAdminPrompt(storeStub, prompt) {
  await callStore(storeStub, "/admin/prompt", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ prompt }),
  });
}

async function consumeAdminPrompt(storeStub) {
  const res = await callStore(storeStub, "/admin/prompt/consume", { method: "POST" });
  return res.ok ? res.data?.prompt || null : null;
}

async function buildStatsView(storeStub) {
  const res = await callStore(storeStub, "/admin/stats");
  if (!res.ok) {
    return {
      text: `⚠️ تعذر جلب الإحصائيات: ${res.data?.error || res.status}`,
      replyMarkup: { inline_keyboard: [homeButtonRow("menu:stats")] },
    };
  }
  const s = res.data || {};
  return {
    text: [
      "📊 إحصائيات حصن بلس:",
      `• الاشتراكات النشطة: ${s.activeLicenses ?? 0}`,
      `• الطلبات المعلقة: ${s.pendingRequests ?? 0}`,
      `• قسائم بنك القسائم المتاحة: ${s.vaultAvailable ?? 0}`,
      `• الأكواد المستبدلة: ${s.redeemedGifts ?? 0}`,
    ].join("\n"),
    replyMarkup: { inline_keyboard: [homeButtonRow("menu:stats")] },
  };
}

async function buildPendingView(storeStub) {
  const res = await callStore(storeStub, "/admin/pending");
  if (!res.ok) {
    return {
      text: `⚠️ تعذر جلب الطلبات المعلقة: ${res.data?.error || res.status}`,
      replyMarkup: { inline_keyboard: [homeButtonRow("menu:pending")] },
    };
  }
  const list = res.data?.pending || [];
  if (list.length === 0) {
    return {
      text: "✅ لا توجد طلبات معلقة حالياً.",
      replyMarkup: { inline_keyboard: [homeButtonRow("menu:pending")] },
    };
  }
  const shown = list.slice(0, 5);
  const lines = shown.map(
    (r, idx) =>
      `${idx + 1}) ${planLabelAr(r.planId)} (${r.amountEgp} ج.م) — ${giftModeLabelAr(r.giftMode)}\n   المرسل: ${r.senderRef}\n   الطلب: ${r.requestId}`
  );
  const keyboard = shown.flatMap((r, idx) => [
    [
      { text: `✅ #${idx + 1} (3 شهور)`, callback_data: `apr:${r.requestId}:90` },
      { text: `✅ #${idx + 1} (شهر)`, callback_data: `apr:${r.requestId}:30` },
    ],
    [
      { text: `✅ #${idx + 1} (سنة)`, callback_data: `apr:${r.requestId}:365` },
      { text: `❌ رفض #${idx + 1}`, callback_data: `rej:${r.requestId}` },
    ],
  ]);
  keyboard.push(homeButtonRow("menu:pending"));
  const header =
    list.length > shown.length
      ? `🔔 الطلبات المعلقة (عرض ${shown.length} من ${list.length}):`
      : `🔔 الطلبات المعلقة (${list.length}):`;
  return {
    text: `${header}\n\n${lines.join("\n\n")}`,
    replyMarkup: { inline_keyboard: keyboard },
  };
}

async function buildActiveView(storeStub, page = 0) {
  const res = await callStore(storeStub, "/admin/active");
  if (!res.ok) {
    return {
      text: `⚠️ تعذر جلب الاشتراكات النشطة: ${res.data?.error || res.status}`,
      replyMarkup: { inline_keyboard: [homeButtonRow("menu:active:0")] },
    };
  }
  const list = res.data?.active || [];
  const totalCount = Number(res.data?.totalCount ?? list.length);
  if (list.length === 0) {
    return {
      text: "لا توجد اشتراكات نشطة حالياً.",
      replyMarkup: { inline_keyboard: [homeButtonRow("menu:active:0")] },
    };
  }
  const totalPages = Math.max(1, Math.ceil(list.length / ACTIVE_PAGE_SIZE));
  const safePage = Math.max(0, Math.min(page, totalPages - 1));
  const start = safePage * ACTIVE_PAGE_SIZE;
  const slice = list.slice(start, start + ACTIVE_PAGE_SIZE);

  const lines = slice.map((l, idx) => {
    const num = start + idx + 1;
    return `${num}) ${planLabelAr(l.planId)} • متبقٍ ${l.daysRemaining} يوم\n   الكود: ${l.licenseId}\n   الجهاز: ${l.installId}`;
  });

  const keyboard = slice.map((l, idx) => {
    const num = start + idx + 1;
    return [
      {
        text: `🚫 إلغاء اشتراك #${num} (متبقٍ ${l.daysRemaining} يوم)`,
        callback_data: `rev_ask:${l.licenseId}`,
      },
    ];
  });

  if (totalPages > 1) {
    const navRow = [];
    if (safePage > 0) {
      navRow.push({ text: "⬅️ السابق", callback_data: `menu:active:${safePage - 1}` });
    }
    if (safePage < totalPages - 1) {
      navRow.push({ text: "التالي ➡️", callback_data: `menu:active:${safePage + 1}` });
    }
    if (navRow.length > 0) keyboard.push(navRow);
  }

  keyboard.push([{ text: "🔍 إلغاء بكود أو رقم جهاز", callback_data: "rev_prompt" }]);
  keyboard.push(homeButtonRow(`menu:active:${safePage}`));

  const header =
    totalCount > list.length
      ? `👥 الاشتراكات النشطة (صفحة ${safePage + 1}/${totalPages} • الإجمالي ${totalCount}):`
      : `👥 الاشتراكات النشطة (${list.length}):`;

  return {
    text: `${header}\n\n${lines.join("\n\n")}\n\nاضغط على أي مشترك بالأسفل لإلغاء اشتراكه:`,
    replyMarkup: { inline_keyboard: keyboard },
  };
}

function buildGiftView() {
  return {
    text: [
      "🎁 إصدار كود هدية أو تفعيل مباشر",
      "",
      "اختر المدة لإصدار كود هدية فوري، أو اختر تفعيل جهاز مباشرة:",
    ].join("\n"),
    replyMarkup: {
      inline_keyboard: [
        [{ text: "🎁 كود هدية — شهر (30 يوم)", callback_data: "gift_new:30" }],
        [{ text: "🎁 كود هدية — 3 شهور (90 يوم)", callback_data: "gift_new:90" }],
        [{ text: "🎁 كود هدية — سنة (365 يوم)", callback_data: "gift_new:365" }],
        [{ text: "👤 تفعيل جهاز مباشرة برقم الجهاز", callback_data: "grant_direct_prompt" }],
        [homeButtonRow()[0]],
      ],
    },
  };
}

async function buildChannelsView(storeStub) {
  const res = await callStore(storeStub, "/config");
  if (!res.ok) {
    return {
      text: `⚠️ تعذر جلب قنوات الدفع: ${res.data?.error || res.status}`,
      replyMarkup: { inline_keyboard: [homeButtonRow("menu:channels")] },
    };
  }
  const channels = res.data?.channels || [];
  if (channels.length === 0) {
    return {
      text: "لا توجد قنوات دفع مضافة.",
      replyMarkup: { inline_keyboard: [homeButtonRow("menu:channels")] },
    };
  }
  const lines = channels.map((c) => {
    const status = c.enabled ? "🟢 مفعّلة" : "🔴 متوقفة";
    const val = c.displayValue || "غير محدد";
    return `• ${c.titleAr || c.id} (${status})\n  البيانات: ${val}`;
  });
  const keyboard = channels.map((c) => {
    const shortName = shortChannelLabelAr(c);
    return [
      {
        text: c.enabled ? `🔴 إيقاف ${shortName}` : `🟢 تشغيل ${shortName}`,
        callback_data: `ch_tog:${c.id}:${c.enabled ? "0" : "1"}`,
      },
      {
        text: `✏️ تعديل ${shortName}`,
        callback_data: `ch_edit:${c.id}`,
      },
    ];
  });
  keyboard.push(homeButtonRow("menu:channels"));
  return {
    text: `💳 قنوات الدفع:\n\n${lines.join("\n\n")}\n\n💡 لتفعيل المحفظة الإلكترونية (فودافون كاش)، اضغط «✏️ تعديل المحفظة» ثم أرسل الرقم وسيتم تفعيلها فوراً.`,
    replyMarkup: { inline_keyboard: keyboard },
  };
}

async function buildMeterView(storeStub) {
  const res = await callStore(storeStub, "/config");
  if (!res.ok) {
    return {
      text: `⚠️ تعذر جلب عداد الشفافية: ${res.data?.error || res.status}`,
      replyMarkup: { inline_keyboard: [homeButtonRow("menu:meter")] },
    };
  }
  const m = res.data?.transparencyMeter || {};
  return {
    text: [
      "📈 عداد الشفافية الشهري:",
      `• نسبة التغطية الحالية: ${m.coveragePercent ?? 0}%`,
      `• عدد الداعمين: ${m.activeSupportersCount ?? 0}`,
      "",
      "اختر نسبة سريعة أو أدخل النسبة وعدد الداعمين يدوياً:",
    ].join("\n"),
    replyMarkup: {
      inline_keyboard: [
        [
          { text: "25%", callback_data: "mtr_pct:25" },
          { text: "50%", callback_data: "mtr_pct:50" },
          { text: "75%", callback_data: "mtr_pct:75" },
          { text: "100%", callback_data: "mtr_pct:100" },
        ],
        [{ text: "✏️ إدخال نسبة وعدد داعمين يدوياً", callback_data: "mtr_edit" }],
        homeButtonRow("menu:meter"),
      ],
    },
  };
}

async function executeRevoke(storeStub, target) {
  const res = await callStore(storeStub, "/admin/revoke", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ target }),
  });
  if (!res.ok) {
    const errCode = res.data?.error;
    const errMsg =
      errCode === "active_license_not_found"
        ? "لم يتم العثور على اشتراك نشط مطابق لهذا المعرّف."
        : errCode === "request_has_no_direct_license"
          ? "هذا الطلب قسيمة إهداء أو رصيد لبنك القسائم وليس اشتراكاً مباشراً لصاحب الطلب. استخدم كود الاشتراك (lic_...) أو رقم الجهاز بدلاً من ذلك."
          : errCode === "invalid_target"
            ? "صيغة المعرّف غير صالحة."
            : `فشل الإلغاء: ${errCode || res.status}`;
    return { ok: false, text: `⚠️ ${errMsg}` };
  }
  const lines = [
    `🚫 تم إلغاء الاشتراك بنجاح (${res.data.revokedCount}).`,
    `• الجهاز: ${res.data.installId || target}`,
  ];
  if (res.data.bonusGiftRevoked && res.data.bonusGiftCode) {
    lines.push(`• تم إلغاء كود القسيمة الإضافي: ${res.data.bonusGiftCode}`);
  } else if (res.data.bonusGiftRedeemedBy && res.data.bonusGiftCode) {
    lines.push(`⚠️ تنبيه: تم استبدال القسيمة الإضافية (${res.data.bonusGiftCode}) مسبقاً من الجهاز: ${res.data.bonusGiftRedeemedBy}`);
  }
  lines.push("سيعود التطبيق تلقائياً للوضع المجاني عند أول مزامنة.");
  return { ok: true, text: lines.join("\n") };
}

async function processCallbackQuery(env, storeStub, cq) {
  const data = String(cq.data || "");
  const message = cq.message || {};
  const chatId = message.chat?.id;
  const messageId = message.message_id;
  const hasMedia = Boolean(message.photo || message.caption !== undefined);

  // Immediately acknowledge click so Telegram removes the loading spinner.
  await tgCallJson(env, "answerCallbackQuery", {
    callback_query_id: cq.id,
    text: "جاري التنفيذ...",
  });

  // --- Navigation menus ---
  if (data === "menu:home") {
    await setAdminPrompt(storeStub, null);
    return await sendOrEditView(env, chatId, messageId, hasMedia, buildMainMenuView());
  }
  if (data === "menu:stats") {
    return await sendOrEditView(env, chatId, messageId, hasMedia, await buildStatsView(storeStub));
  }
  if (data === "menu:pending") {
    return await sendOrEditView(env, chatId, messageId, hasMedia, await buildPendingView(storeStub));
  }
  if (data === "menu:gift") {
    return await sendOrEditView(env, chatId, messageId, hasMedia, buildGiftView());
  }
  if (data === "menu:channels") {
    return await sendOrEditView(env, chatId, messageId, hasMedia, await buildChannelsView(storeStub));
  }
  if (data === "menu:meter") {
    return await sendOrEditView(env, chatId, messageId, hasMedia, await buildMeterView(storeStub));
  }

  const activePageMatch = /^menu:active:(\d+)$/.exec(data);
  if (activePageMatch) {
    const page = Number(activePageMatch[1]);
    return await sendOrEditView(env, chatId, messageId, hasMedia, await buildActiveView(storeStub, page));
  }

  // --- Cancel interactive prompt ---
  if (data === "prompt:cancel") {
    await setAdminPrompt(storeStub, null);
    return await sendOrEditView(env, chatId, messageId, hasMedia, buildMainMenuView());
  }

  // --- Revoke confirmation flow ---
  const revAskMatch = /^rev_ask:([A-Za-z0-9_-]+)$/.exec(data);
  if (revAskMatch) {
    const [, licenseId] = revAskMatch;
    return await sendOrEditView(env, chatId, messageId, hasMedia, {
      text: [
        "⚠️ تأكيد إلغاء الاشتراك",
        "",
        `هل أنت متأكد من إلغاء الاشتراك (${licenseId})؟`,
        "سيعود التطبيق للوضع المجاني تلقائياً عند أول اتصال بالإنترنت.",
      ].join("\n"),
      replyMarkup: {
        inline_keyboard: [
          [{ text: "✅ نعم، إلغاء الاشتراك", callback_data: `rev_yes:${licenseId}` }],
          [{ text: "↩️ تراجع", callback_data: "menu:active:0" }],
        ],
      },
    });
  }

  const revYesMatch = /^rev_yes:([A-Za-z0-9_-]+)$/.exec(data);
  if (revYesMatch) {
    const [, licenseId] = revYesMatch;
    const outcome = await executeRevoke(storeStub, licenseId);
    return await sendOrEditView(env, chatId, messageId, hasMedia, {
      text: outcome.text,
      replyMarkup: {
        inline_keyboard: [
          [
            { text: "👥 المشتركون النشطون", callback_data: "menu:active:0" },
            { text: "🏠 القائمة الرئيسية", callback_data: "menu:home" },
          ],
        ],
      },
    });
  }

  if (data === "rev_prompt") {
    await setAdminPrompt(storeStub, { action: "revoke_manual" });
    return await sendOrEditView(env, chatId, messageId, hasMedia, {
      text: [
        "🔍 إلغاء اشتراك يدوياً",
        "",
        "أرسل الآن كود الاشتراك (lic_...) أو رقم الجهاز أو رقم الطلب في رسالة عادية:",
      ].join("\n"),
      replyMarkup: {
        inline_keyboard: [[{ text: "❌ إلغاء", callback_data: "prompt:cancel" }]],
      },
    });
  }

  // --- Gift code & direct grant ---
  const giftNewMatch = /^gift_new:(\d+)$/.exec(data);
  if (giftNewMatch) {
    const days = Number(giftNewMatch[1]);
    const res = await callStore(storeStub, "/admin/grant", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ durationDays: days }),
    });
    const text = res.ok && res.data?.giftCode
      ? `🎁 تم إصدار كود هدية (${res.data.durationDays} يوم):\n\n${res.data.giftCode}\n\nانسخ الكود وأرسله لمن تريد.`
      : `⚠️ فشل إصدار الكود: ${res.data?.error || res.status}`;
    return await sendOrEditView(env, chatId, messageId, hasMedia, {
      text,
      replyMarkup: {
        inline_keyboard: [
          [
            { text: "🎁 إصدار كود آخر", callback_data: "menu:gift" },
            { text: "🏠 القائمة الرئيسية", callback_data: "menu:home" },
          ],
        ],
      },
    });
  }

  if (data === "grant_direct_prompt") {
    await setAdminPrompt(storeStub, { action: "grant_direct" });
    return await sendOrEditView(env, chatId, messageId, hasMedia, {
      text: [
        "👤 تفعيل جهاز مباشرة",
        "",
        "أرسل عدد الأيام ورقم الجهاز بينهما مسافة في رسالة عادية.",
        "مثال: 30 dev_1234567890abcdef",
      ].join("\n"),
      replyMarkup: {
        inline_keyboard: [[{ text: "❌ إلغاء", callback_data: "prompt:cancel" }]],
      },
    });
  }

  // --- Payment channels toggle & edit ---
  const chTogMatch = /^ch_tog:([A-Za-z0-9_-]+):(0|1)$/.exec(data);
  if (chTogMatch) {
    const [, id, stateStr] = chTogMatch;
    const enabled = stateStr === "1";
    await callStore(storeStub, "/config/channel", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id, enabled }),
    });
    return await sendOrEditView(env, chatId, messageId, hasMedia, await buildChannelsView(storeStub));
  }

  const chEditMatch = /^ch_edit:([A-Za-z0-9_-]+)$/.exec(data);
  if (chEditMatch) {
    const [, channelId] = chEditMatch;
    await setAdminPrompt(storeStub, { action: "edit_channel", channelId });
    return await sendOrEditView(env, chatId, messageId, hasMedia, {
      text: [
        `✏️ تعديل بيانات قناة الدفع (${channelId})`,
        "",
        "أرسل الآن الرقم أو العنوان الجديد في رسالة عادية (مثلاً: 01012345678 أو mh22887565@instapay).",
        "وإذا كان هناك رابط، يمكنك كتابته بعد مسافة.",
      ].join("\n"),
      replyMarkup: {
        inline_keyboard: [[{ text: "❌ إلغاء", callback_data: "prompt:cancel" }]],
      },
    });
  }

  // --- Transparency meter presets & edit ---
  const mtrPctMatch = /^mtr_pct:(\d+)$/.exec(data);
  if (mtrPctMatch) {
    const percent = Number(mtrPctMatch[1]);
    await callStore(storeStub, "/config/meter", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ coveragePercent: percent }),
    });
    return await sendOrEditView(env, chatId, messageId, hasMedia, await buildMeterView(storeStub));
  }

  if (data === "mtr_edit") {
    await setAdminPrompt(storeStub, { action: "edit_meter" });
    return await sendOrEditView(env, chatId, messageId, hasMedia, {
      text: [
        "📈 تحديث عداد الشفافية",
        "",
        "أرسل النسبة المئوية (من 0 إلى 100)، ويمكنك إضافة عدد الداعمين بعدها بمسافة.",
        "مثال: 65 40  (يعني 65% و40 داعم) أو 65 فقط.",
      ].join("\n"),
      replyMarkup: {
        inline_keyboard: [[{ text: "❌ إلغاء", callback_data: "prompt:cancel" }]],
      },
    });
  }

  // --- Payment request approval / rejection ---
  let statusText = "";
  const approveMatch = /^apr:([A-Za-z0-9_-]+):(\d+)$/.exec(data);
  const rejectMatch = /^rej:([A-Za-z0-9_-]+)$/.exec(data);

  if (approveMatch) {
    const [, requestId, daysStr] = approveMatch;
    const durationDays = Number(daysStr);
    const result = await callStore(storeStub, "/requests/approve", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ requestId, durationDays }),
    });
    if (!result.ok) {
      statusText = `⚠️ تعذر التفعيل (${requestId}): ${result.data?.error || result.status}`;
    } else if (result.data.license && result.data.giftCode) {
      const bonusDays = result.data.giftDurationDays ?? durationDays;
      const bonusLabel = bonusDays >= 365 ? "سنة" : `${bonusDays} يوم`;
      statusText = `✅ تم تفعيل حزمة الراعي للطلب ${requestId} لمدة ${durationDays} يوم.\n🎁 كود القسيمة الإضافي (${bonusLabel}): ${result.data.giftCode}`;
    } else if (result.data.license && result.data.vaultId) {
      statusText = `✅ تم تفعيل حزمة الراعي للطلب ${requestId} لمدة ${durationDays} يوم.\n🤝 تم إيداع قسيمة إضافية في بنك القسائم: ${result.data.vaultId}`;
    } else if (result.data.giftCode) {
      statusText = `✅ تم إصدار كود الهدية للطلب ${requestId} (${durationDays} يوم)\n🎁 الكود: ${result.data.giftCode}`;
    } else if (result.data.vaultId) {
      statusText = `✅ تم إيداع قسيمة في بنك القسائم (${requestId} • ${durationDays} يوم)\n🤝 المعرف: ${result.data.vaultId}`;
    } else {
      statusText = `✅ تم تفعيل حصن بلس للطلب ${requestId} لمدة ${durationDays} يوم.`;
    }
  } else if (rejectMatch) {
    const [, requestId] = rejectMatch;
    const result = await callStore(storeStub, "/requests/reject", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ requestId }),
    });
    statusText = result.ok
      ? `❌ تم رفض الطلب ${requestId}.`
      : `⚠️ تعذر الرفض (${requestId}): ${result.data?.error || result.status}`;
  } else {
    statusText = "⚠️ أمر غير معروف.";
  }

  if (chatId && messageId) {
    const method = hasMedia ? "editMessageCaption" : "editMessageText";
    const field = hasMedia ? "caption" : "text";
    await tgCallJson(env, method, {
      chat_id: chatId,
      message_id: messageId,
      [field]: statusText,
      reply_markup: { inline_keyboard: [] },
    });
  }
}

async function handlePendingPromptReply(env, storeStub, chatId, text, prompt) {
  const parts = String(text || "").trim().split(/\s+/).filter(Boolean);

  if (prompt.action === "edit_channel" && prompt.channelId) {
    const [displayValue, actionUrl] = parts;
    if (!displayValue) {
      return await replyText(env, chatId, "⚠️ لم يتم إدخال قيمة. تم إلغاء التعديل.", buildMainMenuView().replyMarkup);
    }
    const payload = {
      id: prompt.channelId,
      displayValue,
      enabled: true,
    };
    if (actionUrl) {
      payload.actionUrl = actionUrl;
    }
    if (prompt.channelId === "wallet_eg") {
      payload.instructionsAr = WALLET_ENABLED_INSTRUCTIONS_AR;
      payload.instructionsEn = WALLET_ENABLED_INSTRUCTIONS_EN;
    }
    const res = await callStore(storeStub, "/config/channel", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
    const channelsView = await buildChannelsView(storeStub);
    const prefix = res.ok
      ? `✅ تم تحديث القناة (${prompt.channelId}) إلى: ${displayValue}\n\n`
      : `⚠️ فشل التحديث: ${res.data?.error || res.status}\n\n`;
    return await replyText(env, chatId, `${prefix}${channelsView.text}`, channelsView.replyMarkup);
  }

  if (prompt.action === "edit_meter") {
    const percent = Number(parts[0]);
    if (!Number.isFinite(percent)) {
      return await replyText(env, chatId, "⚠️ يرجى إدخال رقم صحيح للنسبة (مثلاً: 65 أو 65 40).", buildMainMenuView().replyMarkup);
    }
    const body = { coveragePercent: percent };
    if (parts[1] != null && Number.isFinite(Number(parts[1]))) {
      body.activeSupportersCount = Number(parts[1]);
    }
    const res = await callStore(storeStub, "/config/meter", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    const meterView = await buildMeterView(storeStub);
    const prefix = res.ok ? "✅ تم تحديث عداد الشفافية بنجاح.\n\n" : "⚠️ تعذر تحديث عداد الشفافية.\n\n";
    return await replyText(env, chatId, `${prefix}${meterView.text}`, meterView.replyMarkup);
  }

  if (prompt.action === "revoke_manual") {
    const target = parts[0] || "";
    const outcome = await executeRevoke(storeStub, target);
    return await replyText(env, chatId, outcome.text, {
      inline_keyboard: [
        [
          { text: "👥 المشتركون النشطون", callback_data: "menu:active:0" },
          { text: "🏠 القائمة الرئيسية", callback_data: "menu:home" },
        ],
      ],
    });
  }

  if (prompt.action === "grant_direct") {
    let days = Number(parts[0]);
    let installId = parts[1] || "";
    if (!Number.isFinite(days) && parts.length >= 2 && Number.isFinite(Number(parts[1]))) {
      days = Number(parts[1]);
      installId = parts[0];
    }
    if (!Number.isFinite(days) || days <= 0 || !installId) {
      return await replyText(
        env,
        chatId,
        "⚠️ الصيغة غير صحيحة. أرسل عدد الأيام ورقم الجهاز (مثال: 30 dev_1234567890abcdef).",
        buildMainMenuView().replyMarkup
      );
    }
    const res = await callStore(storeStub, "/admin/grant", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ durationDays: Math.round(days), installId }),
    });
    const msg = res.ok
      ? `✅ تم تفعيل الجهاز (${installId}) لمدة ${res.data.durationDays ?? Math.round(days)} يوم.`
      : `⚠️ فشل التفعيل: ${res.data?.error || res.status}`;
    return await replyText(env, chatId, msg, { inline_keyboard: [homeButtonRow()] });
  }

  const menu = buildMainMenuView();
  return await replyText(env, chatId, menu.text, menu.replyMarkup);
}

async function processCommand(env, storeStub, chatId, text) {
  const trimmed = String(text || "").trim();
  const parts = trimmed.split(/\s+/);
  const firstToken = parts[0] || "";

  // Handle plain-text replies (either fulfilling an active prompt or opening the main menu).
  if (!firstToken.startsWith("/")) {
    const activePrompt = await consumeAdminPrompt(storeStub);
    if (activePrompt) {
      return await handlePendingPromptReply(env, storeStub, chatId, trimmed, activePrompt);
    }
    const menu = buildMainMenuView();
    return await replyText(env, chatId, menu.text, menu.replyMarkup);
  }

  const cmd = firstToken.split("@")[0].toLowerCase();

  if (cmd === "/start" || cmd === "/help" || cmd === "/menu" || cmd === "/cancel") {
    await setAdminPrompt(storeStub, null);
    const menu = buildMainMenuView();
    return await replyText(env, chatId, menu.text, menu.replyMarkup);
  }

  if (cmd === "/pending") {
    const view = await buildPendingView(storeStub);
    return await replyText(env, chatId, view.text, view.replyMarkup);
  }

  if (cmd === "/stats") {
    const view = await buildStatsView(storeStub);
    return await replyText(env, chatId, view.text, view.replyMarkup);
  }

  if (cmd === "/meter") {
    const percent = Number(parts[1]);
    if (!Number.isFinite(percent)) {
      const view = await buildMeterView(storeStub);
      return await replyText(env, chatId, view.text, view.replyMarkup);
    }
    const body = { coveragePercent: percent };
    if (parts[2] != null && Number.isFinite(Number(parts[2]))) {
      body.activeSupportersCount = Number(parts[2]);
    }
    const res = await callStore(storeStub, "/config/meter", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    if (!res.ok) return await replyText(env, chatId, "تعذر تحديث عداد الشفافية.");
    const m = res.data.config.transparencyMeter;
    return await replyText(
      env,
      chatId,
      `✅ تم تحديث عداد الشفافية: ${m.coveragePercent}% (الداعمون: ${m.activeSupportersCount})`,
      { inline_keyboard: [homeButtonRow()] }
    );
  }

  if (cmd === "/channels") {
    const view = await buildChannelsView(storeStub);
    return await replyText(env, chatId, view.text, view.replyMarkup);
  }

  if (cmd === "/setchannel") {
    const [, id, displayValue, actionUrl] = parts;
    if (!id || !displayValue) {
      return await replyText(env, chatId, "الاستخدام: /setchannel <id> <displayValue> [actionUrl]");
    }
    const res = await callStore(storeStub, "/config/channel", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id, displayValue, actionUrl: actionUrl || null, enabled: true }),
    });
    return await replyText(
      env,
      chatId,
      res.ok ? `✅ تم تحديث القناة ${id} -> ${displayValue}` : `⚠️ فشل التحديث: ${res.data?.error}`,
      { inline_keyboard: [homeButtonRow()] }
    );
  }

  if (cmd === "/togglechannel") {
    const [, id, state] = parts;
    if (!id || (state !== "on" && state !== "off")) {
      return await replyText(env, chatId, "الاستخدام: /togglechannel <id> <on|off>");
    }
    const enabled = state === "on";
    const res = await callStore(storeStub, "/config/channel", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id, enabled }),
    });
    return await replyText(
      env,
      chatId,
      res.ok ? `✅ القناة ${id} أصبحت ${enabled ? "مفعّلة" : "معطّلة"}.` : `⚠️ فشل: ${res.data?.error}`,
      { inline_keyboard: [homeButtonRow()] }
    );
  }

  if (cmd === "/setsupport") {
    const rawUrl = parts[1] || "";
    if (!rawUrl) {
      return await replyText(
        env,
        chatId,
        "الاستخدام:\n/setsupport https://t.me/your_support_handle",
        { inline_keyboard: [homeButtonRow()] }
      );
    }
    const res = await callStore(storeStub, "/config/support", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ supportTelegramUrl: rawUrl }),
    });
    return await replyText(
      env,
      chatId,
      res.ok
        ? `✅ تم تحديث رابط الدعم بنجاح:\n${res.data.supportTelegramUrl}`
        : `⚠️ رابط غير صالح. يجب أن يبدأ بـ https:// (${res.data?.error || res.status})`,
      { inline_keyboard: [homeButtonRow()] }
    );
  }

  if (cmd === "/grant") {
    const days = Number(parts[1]);
    const installId = parts[2] || "";
    if (!Number.isFinite(days) || days <= 0) {
      const view = buildGiftView();
      return await replyText(env, chatId, view.text, view.replyMarkup);
    }
    const res = await callStore(storeStub, "/admin/grant", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ durationDays: Math.round(days), installId: installId || undefined }),
    });
    if (!res.ok) return await replyText(env, chatId, `⚠️ فشل المنح: ${res.data?.error}`);
    const effectiveDays = res.data.durationDays ?? Math.min(3660, Math.round(days));
    if (res.data.giftCode) {
      return await replyText(env, chatId, `🎁 تم إصدار كود هدية (${effectiveDays} يوم):\n${res.data.giftCode}`, {
        inline_keyboard: [homeButtonRow()],
      });
    }
    return await replyText(env, chatId, `✅ تم تفعيل ${installId} لمدة ${effectiveDays} يوم.`, {
      inline_keyboard: [homeButtonRow()],
    });
  }

  if (cmd === "/active") {
    const view = await buildActiveView(storeStub, 0);
    return await replyText(env, chatId, view.text, view.replyMarkup);
  }

  if (cmd === "/revoke") {
    const target = parts[1] || "";
    if (!target) {
      return await replyText(
        env,
        chatId,
        "الاستخدام:\n/revoke <installId|requestId|licenseId>"
      );
    }
    const outcome = await executeRevoke(storeStub, target);
    return await replyText(env, chatId, outcome.text, { inline_keyboard: [homeButtonRow()] });
  }
}

export async function handleTelegramWebhook(request, env, ctx, storeStub) {
  const secretHeader = request.headers.get("X-Telegram-Bot-Api-Secret-Token") || "";
  const expectedSecret = env?.TELEGRAM_WEBHOOK_SECRET || "";
  if (
    !expectedSecret ||
    !secretHeader ||
    expectedSecret.length > 512 ||
    secretHeader.length > 512 ||
    !(await constantTimeEqual(secretHeader, expectedSecret))
  ) {
    return new Response(JSON.stringify({ ok: false, error: "forbidden" }), {
      status: 403,
      headers: { "Content-Type": "application/json; charset=utf-8" },
    });
  }

  const rawBody = await readTelegramBodyWithLimit(request, MAX_TELEGRAM_BODY_BYTES);
  if (!rawBody.ok) {
    return new Response(JSON.stringify({ ok: false, error: rawBody.error }), {
      status: rawBody.status,
      headers: { "Content-Type": "application/json; charset=utf-8" },
    });
  }

  let update;
  try {
    update = JSON.parse(new TextDecoder().decode(rawBody.bytes));
  } catch {
    return new Response(JSON.stringify({ ok: true }), { status: 200 });
  }

  const adminId = String(env?.TELEGRAM_ADMIN_CHAT_ID || "").trim();
  if (!adminId) {
    return new Response(JSON.stringify({ ok: true }), { status: 200 });
  }

  const cq = update?.callback_query;
  const msg = update?.message;
  const chatId = String(cq?.message?.chat?.id ?? msg?.chat?.id ?? "");
  const fromId = String(cq?.from?.id ?? msg?.from?.id ?? "");

  // Silently ignore any non-admin update.
  if (chatId !== adminId || fromId !== adminId) {
    return new Response(JSON.stringify({ ok: true }), { status: 200 });
  }

  const task = cq
    ? processCallbackQuery(env, storeStub, cq)
    : msg?.text
      ? processCommand(env, storeStub, chatId, msg.text)
      : Promise.resolve();

  const guarded = task.catch((err) => {
    console.error(JSON.stringify({ event: "telegram_webhook_error", errorName: err?.name || "Error" }));
  });

  if (ctx && typeof ctx.waitUntil === "function") {
    ctx.waitUntil(guarded);
  } else {
    await guarded;
  }

  return new Response(JSON.stringify({ ok: true }), {
    status: 200,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
}
