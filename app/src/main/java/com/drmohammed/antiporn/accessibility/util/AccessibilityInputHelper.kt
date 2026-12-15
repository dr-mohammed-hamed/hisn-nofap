package com.drmohammed.antiporn.accessibility.util

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Privacy-safe helper for extracting editable input text and clearing/dismissing input
 * across native EditText, Chrome Omnibox, WebView, and Compose/Flutter fields.
 */
object AccessibilityInputHelper {

    private const val TAG = "AntiPorn_A11yInput"
    internal const val SELF_SUPPRESSION_WINDOW_MS = 400L
    internal const val MAX_SELF_MUTATION_ENTRIES = 256

    private val selfMutationTimestamps = ConcurrentHashMap<String, Long>()

    private fun suppressionKey(packageName: String?, windowId: Int): String =
        "${packageName.orEmpty()}:$windowId"

    /**
     * Records a self-triggered input mutation for [packageName] and [windowId] so follow-up
     * `TYPE_VIEW_TEXT_CHANGED` events within [SELF_SUPPRESSION_WINDOW_MS] are suppressed.
     */
    fun markSelfMutation(
        packageName: String?,
        windowId: Int = -1,
        nowMs: Long = SystemClock.elapsedRealtime()
    ) {
        if (packageName.isNullOrBlank()) return
        if (selfMutationTimestamps.size >= MAX_SELF_MUTATION_ENTRIES) {
            pruneExpiredMutations(nowMs)
            if (selfMutationTimestamps.size >= MAX_SELF_MUTATION_ENTRIES) {
                selfMutationTimestamps.clear()
            }
        }
        selfMutationTimestamps[suppressionKey(packageName, windowId)] = nowMs
        if (windowId != -1) {
            selfMutationTimestamps[suppressionKey(packageName, -1)] = nowMs
        }
    }

    private fun pruneExpiredMutations(nowMs: Long) {
        val it = selfMutationTimestamps.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs - entry.value !in 0L until SELF_SUPPRESSION_WINDOW_MS) {
                it.remove()
            }
        }
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        selfMutationTimestamps.clear()
    }

    /**
     * Returns true if [packageName] / [windowId] is within the 400ms monotonic self-suppression
     * window following a programmatic text clear.
     */
    fun shouldSuppressSelfTriggeredEvent(
        packageName: String?,
        windowId: Int = -1,
        nowMs: Long = SystemClock.elapsedRealtime()
    ): Boolean {
        if (packageName.isNullOrBlank()) return false
        val exact = selfMutationTimestamps[suppressionKey(packageName, windowId)]
        if (exact != null && nowMs - exact in 0L until SELF_SUPPRESSION_WINDOW_MS) {
            return true
        }
        val fallback = selfMutationTimestamps[suppressionKey(packageName, -1)]
        return fallback != null && nowMs - fallback in 0L until SELF_SUPPRESSION_WINDOW_MS
    }

    /**
     * Extracts editable input text from [event] or its focused input node, returning `null`
     * if the field is a password/sensitive input or if no non-blank text is available.
     *
     * Safely recycles all obtained [AccessibilityNodeInfo] instances in `finally` blocks.
     */
    fun extractInputText(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        expectedPackage: String? = null
    ): String? {
        val isPasswordEvent = if (event != null) {
            try {
                event.isPassword
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading event.isPassword")
                true
            }
        } else {
            false
        }
        if (isPasswordEvent) return null

        val sourceNode = if (event != null) {
            try {
                event.source
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading event.source")
                null
            }
        } else {
            null
        }

        if (sourceNode != null) {
            try {
                if (AccessibilityTreeWalker.isSensitiveInputNode(sourceNode)) {
                    return null
                }
                val sourcePkg = try {
                    sourceNode.packageName?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading sourceNode.packageName")
                    null
                }
                if (expectedPackage == null || sourcePkg == null || sourcePkg == expectedPackage) {
                    val nodeText = readNonHintNodeText(sourceNode)
                    if (!nodeText.isNullOrBlank()) {
                        return nodeText
                    }
                }
            } finally {
                AccessibilityTreeWalker.safeRecycle(sourceNode)
            }
        }

        val focusedNode = try {
            service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed finding FOCUS_INPUT node")
            null
        }

        if (focusedNode != null) {
            try {
                if (AccessibilityTreeWalker.isSensitiveInputNode(focusedNode)) {
                    return null
                }
                val focusedPkg = try {
                    focusedNode.packageName?.toString()
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading focusedNode.packageName")
                    null
                }
                if (expectedPackage == null || focusedPkg == null || focusedPkg == expectedPackage) {
                    val focusedText = readNonHintNodeText(focusedNode)
                    if (!focusedText.isNullOrBlank()) {
                        return focusedText
                    }
                }
            } finally {
                AccessibilityTreeWalker.safeRecycle(focusedNode)
            }
        }

        val eventPkg = if (event != null) {
            try {
                event.packageName?.toString()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading event.packageName")
                null
            }
        } else {
            null
        }
        val eventText = if (event != null &&
            (expectedPackage == null || eventPkg == null || eventPkg == expectedPackage)
        ) {
            AccessibilityTreeWalker.extractSafeEventText(event)
        } else {
            ""
        }
        return eventText.ifBlank { null }
    }

    fun hasEditableFocusedInput(
        service: AccessibilityService,
        expectedPackage: String? = null
    ): Boolean {
        val focused = try {
            service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed finding focused input node")
            null
        } ?: return false
        return try {
            val focusedPkg = try {
                focused.packageName?.toString()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading focused.packageName")
                null
            }
            if (expectedPackage != null && focusedPkg != expectedPackage) {
                return false
            }
            val editable = try {
                focused.isEditable
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading focused.isEditable")
                false
            }
            editable && !AccessibilityTreeWalker.isSensitiveInputNode(focused)
        } finally {
            AccessibilityTreeWalker.safeRecycle(focused)
        }
    }

    private fun readNonHintNodeText(node: AccessibilityNodeInfo): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) {
                return null
            }
            node.text?.toString()?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading node text")
            null
        }
    }

    /**
     * Convenience wrapper that resolves the target editable node from [event] or `FOCUS_INPUT`,
     * delegates to [clearInputTextOrHideKeyboard], and recycles obtained nodes safely.
     */
    fun clearFocusedInputOrHideKeyboard(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        fallbackPackageName: String? = null
    ): Boolean {
        val pkg = try {
            event?.packageName?.toString()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event packageName")
            null
        }?.takeIf { it.isNotBlank() } ?: fallbackPackageName?.takeIf { it.isNotBlank() }
        val source = try {
            event?.source
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading event source")
            null
        }
        if (source != null) {
            try {
                val isEditable = try {
                    source.isEditable
                } catch (e: Exception) {
                    Timber.tag(TAG).d(e, "Failed reading source.isEditable")
                    false
                }
                if (isEditable) {
                    return clearInputTextOrHideKeyboard(service, source, pkg)
                }
            } finally {
                AccessibilityTreeWalker.safeRecycle(source)
            }
        }
        val focused = try {
            service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed finding focused input node")
            null
        }
        val focusedPkg = try {
            focused?.packageName?.toString()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading focused.packageName")
            null
        }
        val resolvedPkg = pkg ?: focusedPkg?.takeIf { it.isNotBlank() }
        return try {
            if (pkg != null && focusedPkg != null && focusedPkg != pkg) {
                false
            } else {
                clearInputTextOrHideKeyboard(service, focused, resolvedPkg)
            }
        } finally {
            AccessibilityTreeWalker.safeRecycle(focused)
        }
    }

    /**
     * Attempts to clear [node] via `ACTION_SET_TEXT` and verifies via `node.refresh()`.
     * If `ACTION_SET_TEXT` fails or is unsupported (e.g. certain WebView/Compose/Flutter fields),
     * checks if an IME window is visible and dismisses the keyboard via `GLOBAL_ACTION_BACK`.
     *
     * Never mutates password/sensitive nodes and does not recycle [node] (caller owns [node]).
     */
    fun clearInputTextOrHideKeyboard(
        service: AccessibilityService,
        node: AccessibilityNodeInfo?,
        packageName: String?
    ): Boolean {
        if (node != null && AccessibilityTreeWalker.isSensitiveInputNode(node)) {
            return false
        }

        val windowId = try {
            node?.windowId ?: -1
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading node windowId")
            -1
        }

        if (node != null) {
            val setCleared = try {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                val performed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (performed) {
                    markSelfMutation(packageName, windowId)
                    node.refresh()
                    val remaining = readNonHintNodeText(node)
                    remaining.isNullOrEmpty()
                } else {
                    false
                }
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "ACTION_SET_TEXT failed for pkg=%s", packageName)
                false
            }
            if (setCleared) {
                return true
            }
        }

        if (isImeWindowVisible(service)) {
            return try {
                val dismissed = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                if (dismissed) {
                    markSelfMutation(packageName, windowId)
                }
                dismissed
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "GLOBAL_ACTION_BACK failed while dismissing IME")
                false
            }
        }
        return false
    }

    internal fun isImeWindowVisible(service: AccessibilityService): Boolean {
        return try {
            val windows = service.windows ?: return false
            hasInputMethodWindow(
                windows.asSequence().map { win ->
                    try {
                        win?.type
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Failed reading window.type")
                        null
                    }
                }
            )
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed inspecting windows for IME visibility")
            false
        }
    }

    internal fun hasInputMethodWindow(windowTypes: Sequence<Int?>): Boolean =
        windowTypes.any { it == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
}
