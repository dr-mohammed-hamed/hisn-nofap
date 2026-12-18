package com.drmohammed.antiporn.ai.overlay

import android.os.Handler

/**
 * واجهة جدولة لتسهيل اختبار المؤقت الزمني بدون الاعتماد القسري على Looper أندرويد في الـ Unit Tests.
 */
interface OverlayScheduler {
    fun post(runnable: Runnable)
    fun postDelayed(runnable: Runnable, delayMs: Long)
    fun removeCallbacks(runnable: Runnable)
}

/**
 * التطبيق الافتراضي لجدولة المهام عبر Handler نظام أندرويد.
 */
class HandlerOverlayScheduler(
    private val handler: Handler
) : OverlayScheduler {
    override fun post(runnable: Runnable) {
        handler.post(runnable)
    }

    override fun postDelayed(runnable: Runnable, delayMs: Long) {
        handler.postDelayed(runnable, delayMs)
    }

    override fun removeCallbacks(runnable: Runnable) {
        handler.removeCallbacks(runnable)
    }
}
