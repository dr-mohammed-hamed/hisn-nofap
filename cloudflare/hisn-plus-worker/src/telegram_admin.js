// Telegram Admin Bot integration for Hisn Plus payment verification and live config.
// ZERO-STORAGE: Receipt images are forwarded straight to Telegram and never stored.
// ZERO-LOG: Never log sender references, personal notes, receipt bytes, or secrets.

import { constantTimeEqual } from "./crypto.js";

const TELEGRAM_API_BASE = "https://api.telegram.org";
const MAX_TELEGRAM_BODY_BYTES = 64 * 1024;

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
  if (giftMode === "DIRECT_CODE") return "🎁 هدية (كود مباشر لصديق)";
  if (giftMode === "VAULT") return "🤝 صدقة (خزنة الهدايا)";
  return "👤 تفعيل شخصي";
}

function buildInlineKeyboard(requestId) {
  return {
    inline_keyboard: [
      [
        { text: "✅ تفعيل 3 شهور", callback_data: `apr:${requestId}:90` },
        { text: "✅ تفعيل شهر", callback_data: `apr:${requestId}:30` },
      ],
      [{ text: "❌ رفض", callback_data: `rej:${requestId}` }],
    ],
  };
}

function formatPaymentMessage(reqRecord) {
  const lines = [
    `🔔 طلب تفعيل حصن بلس جديد`,
    `• الطلب: ${reqRecord.requestId}`,
    `• النوع: ${giftModeLabelAr(reqRecord.giftMode)}`,
    `• الباقة: ${reqRecord.planId} (${reqRecord.amountEgp} ج.م)`,
    `• القناة: ${reqRecord.channelId}`,
    `• مرجع المرسل: ${reqRecord.senderRef}`,
    `• الجهاز: ${reqRecord.installId}`,
  ];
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

async function replyText(env, chatId, text) {
  return await tgCallJson(env, "sendMessage", { chat_id: chatId, text });
}

async function callStore(storeStub, path, options = {}) {
  const res = await storeStub.fetch(`https://plus-store${path}`, options);
  const data = await res.json().catch(() => ({}));
  return { ok: res.ok, status: res.status, data };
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
    } else if (result.data.giftCode) {
      statusText = `✅ تم إصدار كود الهدية للطلب ${requestId} (${durationDays} يوم)\n🎁 الكود: ${result.data.giftCode}`;
    } else if (result.data.vaultId) {
      statusText = `✅ تمت إضافة مقعد لخزنة الهدايا (${requestId} • ${durationDays} يوم)\n🤝 المعرف: ${result.data.vaultId}`;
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

async function processCommand(env, storeStub, chatId, text) {
  const parts = String(text || "").trim().split(/\s+/);
  const cmd = (parts[0] || "").split("@")[0].toLowerCase();

  if (cmd === "/start" || cmd === "/help") {
    return await replyText(
      env,
      chatId,
      [
        "أوامر إدارة حصن بلس:",
        "",
        "• الطلبات المعلقة:",
        "/pending",
        "",
        "• إحصائيات سريعة:",
        "/stats",
        "",
        "• عرض قنوات الدفع:",
        "/channels",
        "",
        "• تحديث عداد الشفافية:",
        "/meter <percent> [supporters]",
        "",
        "• تحديث أو تفعيل قناة دفع:",
        "/setchannel <id> <displayValue> [actionUrl]",
        "",
        "• تفعيل أو إيقاف قناة دفع:",
        "/togglechannel <id> <on|off>",
        "",
        "• منح تفعيل مباشر أو إصدار كود هدية:",
        "/grant <days> [installId]",
        "",
        "• عرض الاشتراكات النشطة حالياً:",
        "/active",
        "",
        "• إلغاء اشتراك مشترك (بمعرّف الجهاز أو الطلب أو الترخيص):",
        "/revoke <installId|requestId|licenseId>",
      ].join("\n")
    );
  }

  if (cmd === "/pending") {
    const res = await callStore(storeStub, "/admin/pending");
    const list = res.data?.pending || [];
    if (list.length === 0) return await replyText(env, chatId, "لا توجد طلبات معلقة حالياً.");
    const msg = list
      .map((r) => `• ${r.requestId} | ${r.planId} | ${r.amountEgp} ج.م | ${r.giftMode} | ${r.senderRef}`)
      .join("\n");
    return await replyText(env, chatId, `الطلبات المعلقة (${list.length}):\n${msg}`);
  }

  if (cmd === "/stats") {
    const res = await callStore(storeStub, "/admin/stats");
    const s = res.data || {};
    return await replyText(
      env,
      chatId,
      [
        "📊 إحصائيات حصن بلس:",
        `• الاشتراكات النشطة: ${s.activeLicenses ?? 0}`,
        `• الطلبات المعلقة: ${s.pendingRequests ?? 0}`,
        `• خزنة الهدايا المتاحة: ${s.vaultAvailable ?? 0}`,
        `• الأكواد المستبدلة: ${s.redeemedGifts ?? 0}`,
      ].join("\n")
    );
  }

  if (cmd === "/meter") {
    const percent = Number(parts[1]);
    if (!Number.isFinite(percent)) {
      return await replyText(env, chatId, "الاستخدام: /meter <0-100> [supporters]");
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
      `✅ تم تحديث عداد الشفافية: ${m.coveragePercent}% (الداعمون: ${m.activeSupportersCount})`
    );
  }

  if (cmd === "/channels") {
    const res = await callStore(storeStub, "/config");
    const channels = res.data?.channels || [];
    const lines = channels.map(
      (c) => `• ${c.id}: ${c.enabled ? "ON" : "OFF"} | ${c.displayValue || "-"}`
    );
    return await replyText(env, chatId, `قنوات الدفع:\n${lines.join("\n")}`);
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
      res.ok ? `✅ تم تحديث القناة ${id} -> ${displayValue}` : `⚠️ فشل التحديث: ${res.data?.error}`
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
      res.ok ? `✅ القناة ${id} أصبحت ${enabled ? "مفعّلة" : "معطّلة"}.` : `⚠️ فشل: ${res.data?.error}`
    );
  }

  if (cmd === "/grant") {
    const days = Number(parts[1]);
    const installId = parts[2] || "";
    if (!Number.isFinite(days) || days <= 0) {
      return await replyText(env, chatId, "الاستخدام: /grant <days> [installId]");
    }
    const res = await callStore(storeStub, "/admin/grant", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ durationDays: Math.round(days), installId: installId || undefined }),
    });
    if (!res.ok) return await replyText(env, chatId, `⚠️ فشل المنح: ${res.data?.error}`);
    const effectiveDays = res.data.durationDays ?? Math.min(3660, Math.round(days));
    if (res.data.giftCode) {
      return await replyText(env, chatId, `🎁 تم إصدار كود هدية (${effectiveDays} يوم):\n${res.data.giftCode}`);
    }
    return await replyText(env, chatId, `✅ تم تفعيل ${installId} لمدة ${effectiveDays} يوم.`);
  }

  if (cmd === "/active") {
    const res = await callStore(storeStub, "/admin/active");
    if (!res.ok) {
      return await replyText(
        env,
        chatId,
        `⚠️ تعذر جلب الاشتراكات النشطة: ${res.data?.error || res.status}`
      );
    }
    const list = res.data?.active || [];
    const totalCount = Number(res.data?.totalCount ?? list.length);
    if (list.length === 0) return await replyText(env, chatId, "لا توجد اشتراكات نشطة حالياً.");
    const lines = list.map(
      (l) => `• ${l.licenseId} | ${l.planId} | متبقٍ ${l.daysRemaining} يوم\n  الجهاز: ${l.installId}`
    );
    const header =
      totalCount > list.length
        ? `الاشتراكات النشطة (عرض ${list.length} من أصل ${totalCount}):`
        : `الاشتراكات النشطة (${list.length}):`;
    return await replyText(env, chatId, `${header}\n\n${lines.join("\n\n")}`);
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
            ? "هذا الطلب هدية أو تبرع للخزنة وليس اشتراكاً مباشراً لصاحب الطلب. استخدم معرّف الترخيص (lic_...) أو الجهاز بدلاً من ذلك."
            : errCode === "invalid_target"
              ? "صيغة المعرّف غير صالحة."
              : `فشل الإلغاء: ${errCode || res.status}`;
      return await replyText(env, chatId, `⚠️ ${errMsg}`);
    }
    return await replyText(
      env,
      chatId,
      `🚫 تم إلغاء الاشتراك بنجاح (${res.data.revokedCount}).\n• الجهاز: ${res.data.installId || target}\nسيعود التطبيق تلقائياً للوضع المجاني عند أول مزامنة.`
    );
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
