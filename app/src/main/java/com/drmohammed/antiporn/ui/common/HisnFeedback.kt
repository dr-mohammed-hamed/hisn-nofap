package com.drmohammed.antiporn.ui.common

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import androidx.annotation.AttrRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.BaseTransientBottomBar
import com.google.android.material.snackbar.Snackbar
import java.lang.ref.WeakReference

/**
 * Centralized UI feedback engine for Hisn (Snackbar + HisnHaptics + Edge-to-Edge / BottomNav anchoring).
 *
 * MANDATORY BOUNDARY:
 * - Use HisnFeedback ONLY when an attached View / Activity / Fragment / BottomSheet exists.
 * - Background components (Services, BroadcastReceivers, Accessibility modules, transparent trampolines
 *   without a content View) MUST continue using Toast or Notifications.
 */
object HisnFeedback {

    enum class Severity {
        SUCCESS,
        INFO,
        WARNING,
        ERROR
    }

    internal data class FeedbackSpec(
        val duration: Int,
        @AttrRes val backgroundAttr: Int,
        @AttrRes val textAttr: Int,
        @AttrRes val actionAttr: Int,
        val haptic: HapticKind
    )

    internal enum class HapticKind { CONFIRM, TOGGLE, REJECT }

    private var activeSnackbarRef: WeakReference<Snackbar>? = null

    fun dismissActive() {
        activeSnackbarRef?.get()?.dismiss()
        activeSnackbarRef = null
    }

    internal fun resolveSpec(severity: Severity, hasAction: Boolean): FeedbackSpec {
        val duration = when {
            hasAction -> Snackbar.LENGTH_LONG
            severity == Severity.ERROR || severity == Severity.WARNING -> Snackbar.LENGTH_LONG
            else -> Snackbar.LENGTH_SHORT
        }
        return when (severity) {
            Severity.SUCCESS -> FeedbackSpec(
                duration = duration,
                backgroundAttr = R.attr.colorFeedbackSurface,
                textAttr = R.attr.colorFeedbackOnSurface,
                actionAttr = R.attr.colorFeedbackActionSuccess,
                haptic = HapticKind.CONFIRM
            )
            Severity.INFO -> FeedbackSpec(
                duration = duration,
                backgroundAttr = R.attr.colorFeedbackSurface,
                textAttr = R.attr.colorFeedbackOnSurface,
                actionAttr = R.attr.colorFeedbackActionPrimary,
                haptic = HapticKind.TOGGLE
            )
            Severity.WARNING -> FeedbackSpec(
                duration = duration,
                backgroundAttr = R.attr.colorFeedbackSurface,
                textAttr = R.attr.colorFeedbackOnSurface,
                actionAttr = R.attr.colorFeedbackActionCaution,
                haptic = HapticKind.REJECT
            )
            Severity.ERROR -> FeedbackSpec(
                duration = duration,
                backgroundAttr = R.attr.colorDanger,
                textAttr = R.attr.colorOnDanger,
                actionAttr = R.attr.colorOnDanger,
                haptic = HapticKind.REJECT
            )
        }
    }

    fun show(
        anchorContainer: View?,
        @StringRes messageRes: Int,
        severity: Severity = Severity.INFO,
        @StringRes actionTextRes: Int? = null,
        anchorView: View? = null,
        onDismissed: ((event: Int) -> Unit)? = null,
        onAction: (() -> Unit)? = null
    ): Boolean {
        val view = anchorContainer ?: return false
        if (!view.isAttachedToWindow) return false
        val message = view.context.getString(messageRes)
        val actionText = actionTextRes?.let { view.context.getString(it) }
        return show(
            anchorContainer = view,
            message = message,
            severity = severity,
            actionText = actionText,
            anchorView = anchorView,
            onDismissed = onDismissed,
            onAction = onAction
        )
    }

    fun show(
        anchorContainer: View?,
        message: CharSequence,
        severity: Severity = Severity.INFO,
        actionText: CharSequence? = null,
        anchorView: View? = null,
        onDismissed: ((event: Int) -> Unit)? = null,
        onAction: (() -> Unit)? = null
    ): Boolean {
        val view = anchorContainer ?: return false
        if (!view.isAttachedToWindow) return false

        val snackbar = try {
            val spec = resolveSpec(severity, hasAction = actionText != null && onAction != null)
            val created = Snackbar.make(view, message, spec.duration)
            val resolvedAnchor = anchorView ?: findBottomNavAnchor(view.context)
            if (resolvedAnchor != null &&
                resolvedAnchor.isShown &&
                resolvedAnchor.isAttachedToWindow &&
                resolvedAnchor.rootView === view.rootView &&
                resolvedAnchor.alpha >= 0.99f &&
                (resolvedAnchor.parent as? View)?.let { it.alpha >= 0.99f && it.translationY == 0f } != false
            ) {
                created.anchorView = resolvedAnchor
            }

            val fallbackBg = ContextCompat.getColor(
                view.context,
                if (severity == Severity.ERROR) R.color.status_red else R.color.shield_hero_bg
            )
            val fallbackText = ContextCompat.getColor(view.context, R.color.white)
            val bgColor = MaterialColors.getColor(view, spec.backgroundAttr, fallbackBg)
            val textColor = MaterialColors.getColor(view, spec.textAttr, fallbackText)
            val actionColor = MaterialColors.getColor(view, spec.actionAttr, textColor)
            created.setBackgroundTint(bgColor)
            created.setTextColor(textColor)
            created.setActionTextColor(actionColor)
            created.setTextMaxLines(3)

            if (actionText != null && onAction != null) {
                created.setAction(actionText) { onAction() }
            }

            when (spec.haptic) {
                HapticKind.CONFIRM -> HisnHaptics.confirm(view)
                HapticKind.TOGGLE -> HisnHaptics.toggle(view)
                HapticKind.REJECT -> HisnHaptics.reject(view)
            }
            created
        } catch (_: IllegalArgumentException) {
            return false
        }

        activeSnackbarRef?.get()?.dismiss()
        activeSnackbarRef = WeakReference(snackbar)
        snackbar.addCallback(object : BaseTransientBottomBar.BaseCallback<Snackbar>() {
            override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                if (activeSnackbarRef?.get() === transientBottomBar) {
                    activeSnackbarRef = null
                }
                onDismissed?.invoke(event)
            }
        })
        snackbar.show()
        return true
    }

    private fun findBottomNavAnchor(context: Context): View? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) {
                return current.findViewById<View>(R.id.cardBottomNavFloating)
                    ?: current.findViewById(R.id.bottomNavDock)
            }
            current = current.baseContext
        }
        val activity = current as? Activity ?: return null
        return activity.findViewById<View>(R.id.cardBottomNavFloating)
            ?: activity.findViewById(R.id.bottomNavDock)
    }
}
