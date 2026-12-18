package com.drmohammed.antiporn.ui.common

import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import java.lang.ref.WeakReference
import java.util.WeakHashMap

private val pendingShowTags = WeakHashMap<FragmentManager, MutableSet<String>>()
private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

/**
 * Safely displays a [DialogFragment] only when not destroyed, state has not been saved,
 * and no fragment with [tag] is already attached or queued on this [FragmentManager].
 */
@MainThread
fun FragmentManager.showSafely(tag: String, factory: () -> DialogFragment): Boolean {
    check(Looper.myLooper() == Looper.getMainLooper()) { "showSafely must be called on the main thread" }
    if (isDestroyed || isStateSaved || findFragmentByTag(tag) != null) return false
    val pending = pendingShowTags.getOrPut(this) { mutableSetOf() }
    if (!pending.add(tag)) return false
    try {
        factory().show(this, tag)
    } catch (t: Throwable) {
        pending.remove(tag)
        if (pending.isEmpty()) pendingShowTags.remove(this)
        throw t
    }
    val fmRef = WeakReference(this)
    mainHandler.post {
        fmRef.get()?.let { fm ->
            pendingShowTags[fm]?.remove(tag)
            if (pendingShowTags[fm]?.isEmpty() == true) pendingShowTags.remove(fm)
        }
    }
    return true
}

/**
 * Returns true if a fragment with [tag] is already attached to this [FragmentManager]
 * or has a pending [showSafely] transaction queued on the main thread.
 */
@MainThread
fun FragmentManager.hasActiveOrPendingDialog(tag: String): Boolean {
    check(Looper.myLooper() == Looper.getMainLooper()) { "hasActiveOrPendingDialog must be called on the main thread" }
    if (isDestroyed) return false
    return findFragmentByTag(tag) != null || pendingShowTags[this]?.contains(tag) == true
}
