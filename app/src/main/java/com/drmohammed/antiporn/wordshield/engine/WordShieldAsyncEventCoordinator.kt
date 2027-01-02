package com.drmohammed.antiporn.wordshield.engine

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import timber.log.Timber
import java.lang.ref.WeakReference

/**
 * Coordinates bounded off-main-thread queues, per-package split-screen text-change coalescing,
 * epoch-aware click batching, and snapshot task scheduling for [WordShieldAccessibilityModule].
 */
internal class WordShieldAsyncEventCoordinator(
    private val isClickInCooldown: (String) -> Boolean,
    private val fallbackDelayedScheduler: () -> ((Long, Runnable) -> Unit)?,
    private val onEvaluateClick: (AccessibilityService, WordShieldAsyncEventSnapshot, () -> Boolean) -> ModuleDispatchResult,
    private val onEvaluateTextChange: (AccessibilityService, WordShieldAsyncEventSnapshot, () -> Boolean) -> ModuleDispatchResult,
    private val isBlockedClick: (WordShieldAsyncEventSnapshot) -> Boolean = { false }
) {
    private data class PendingTextChangeSlot(
        val snapshot: WordShieldAsyncEventSnapshot,
        val generation: Long,
        val scheduled: Boolean,
        val immediateScheduled: Boolean
    )

    @Volatile private var backgroundTaskScheduler: ((Long, Runnable) -> Boolean)? = null
    @Volatile private var epochBackgroundTaskScheduler: ((Long, Long, (() -> Boolean) -> Unit) -> Boolean)? = null

    private val textChangeLock = Any()
    private val clickQueueLock = Any()

    private val pendingTextChanges = LinkedHashMap<String, PendingTextChangeSlot>()
    private var pendingTextChangeGen: Long = 0L

    private val pendingClickQueue = ArrayDeque<WordShieldAsyncEventSnapshot>()
    private var pendingClickScheduled: Boolean = false
    private var pendingClickEpoch: Long = UNSET_EPOCH
    private var pendingClickGen: Long = 0L

    fun getBackgroundTaskScheduler(): ((Long, Runnable) -> Boolean)? = backgroundTaskScheduler

    fun setBackgroundTaskScheduler(scheduler: ((Long, Runnable) -> Boolean)?) {
        backgroundTaskScheduler = scheduler
    }

    fun setEpochBackgroundTaskScheduler(scheduler: ((Long, Long, (() -> Boolean) -> Unit) -> Boolean)?) {
        epochBackgroundTaskScheduler = scheduler
    }

    fun cancelPending() {
        synchronized(textChangeLock) {
            pendingTextChangeGen++
            pendingTextChanges.clear()
        }
        synchronized(clickQueueLock) {
            pendingClickGen++
            pendingClickQueue.clear()
            pendingClickScheduled = false
            pendingClickEpoch = UNSET_EPOCH
        }
    }

    fun enqueue(
        service: AccessibilityService,
        snapshot: WordShieldAsyncEventSnapshot
    ): Boolean {
        val svcRef = WeakReference(service)
        return when (snapshot.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> enqueueClick(svcRef, snapshot)
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> enqueueTextChange(svcRef, snapshot)
            else -> false
        }
    }

    private fun enqueueClick(
        svcRef: WeakReference<AccessibilityService>,
        snapshot: WordShieldAsyncEventSnapshot
    ): Boolean {
        val pkg = snapshot.packageName
        if (isClickInCooldown(pkg)) return false

        val (gen, shouldSchedule) = synchronized(clickQueueLock) {
            val sameEpochScheduled = pendingClickScheduled && pendingClickEpoch == snapshot.epoch
            if (sameEpochScheduled) {
                val isDuplicate = pendingClickQueue.any {
                    it.packageName == pkg &&
                        it.epoch == snapshot.epoch &&
                        it.windowId == snapshot.windowId &&
                        it.className == snapshot.className &&
                        it.eventText == snapshot.eventText &&
                        it.contentDescription == snapshot.contentDescription &&
                        it.sourceSensitivityChecked == snapshot.sourceSensitivityChecked &&
                        it.isSourceSensitiveOrEditable == snapshot.isSourceSensitiveOrEditable &&
                        it.hasNonBlankClickText == snapshot.hasNonBlankClickText
                }
                if (!isDuplicate) {
                    enqueueBoundedClickLocked(snapshot)
                }
                pendingClickGen to false
            } else {
                // Drop stale-epoch queued clicks so a bumped epoch (e.g. password window change)
                // can never deadlock future click scheduling.
                pendingClickQueue.clear()
                pendingClickQueue.addLast(snapshot)
                pendingClickScheduled = true
                pendingClickEpoch = snapshot.epoch
                (++pendingClickGen) to true
            }
        }
        if (!shouldSchedule) return true

        val scheduled = scheduleSnapshotTask(0L, snapshot.epoch) { shouldAbort ->
            val batch = synchronized(clickQueueLock) {
                if (pendingClickGen != gen) {
                    null
                } else {
                    val drained = pendingClickQueue.toList()
                    pendingClickQueue.clear()
                    pendingClickScheduled = false
                    pendingClickEpoch = UNSET_EPOCH
                    drained
                }
            } ?: return@scheduleSnapshotTask
            val activeSvc = svcRef.get() ?: return@scheduleSnapshotTask
            for (item in batch) {
                if (shouldAbort()) break
                val res = onEvaluateClick(activeSvc, item, shouldAbort)
                if (res == ModuleDispatchResult.ACTION_TAKEN) break
            }
        }
        if (!scheduled) {
            synchronized(clickQueueLock) {
                if (pendingClickGen == gen) {
                    pendingClickQueue.clear()
                    pendingClickScheduled = false
                    pendingClickEpoch = UNSET_EPOCH
                }
            }
        }
        return scheduled
    }

    private fun enqueueBoundedClickLocked(snapshot: WordShieldAsyncEventSnapshot) {
        if (pendingClickQueue.size >= MAX_PENDING_CLICKS) {
            val strippedBenignIdx = pendingClickQueue.indexOfFirst {
                it.hasNonBlankClickText &&
                    it.eventText.isBlank() &&
                    it.contentDescription.isNullOrBlank() &&
                    !isBlockedClick(it)
            }
            if (strippedBenignIdx >= 0) {
                pendingClickQueue.removeAt(strippedBenignIdx)
            } else {
                val blankIdx = pendingClickQueue.indexOfFirst {
                    !it.hasNonBlankClickText && it.eventText.isBlank() && it.contentDescription.isNullOrBlank()
                }
                if (blankIdx >= 0) {
                    pendingClickQueue.removeAt(blankIdx)
                } else {
                    val nonBlockedIdx = pendingClickQueue.indexOfFirst { !isBlockedClick(it) }
                    if (nonBlockedIdx >= 0) {
                        pendingClickQueue.removeAt(nonBlockedIdx)
                    } else {
                        if (!isBlockedClick(snapshot)) return
                        if (snapshot.sourceSensitivityChecked && !snapshot.isSourceSensitiveOrEditable) {
                            val unverifiedIdx = pendingClickQueue.indexOfFirst { !it.sourceSensitivityChecked }
                            if (unverifiedIdx >= 0) {
                                pendingClickQueue.removeAt(unverifiedIdx)
                            } else {
                                return
                            }
                        } else {
                            return
                        }
                    }
                }
            }
        }
        pendingClickQueue.addLast(snapshot)
    }

    private fun enqueueTextChange(
        svcRef: WeakReference<AccessibilityService>,
        snapshot: WordShieldAsyncEventSnapshot
    ): Boolean {
        val pkg = snapshot.packageName
        val (gen, delayMs, shouldSchedule) = synchronized(textChangeLock) {
            val existing = pendingTextChanges[pkg]
            if (existing != null && existing.scheduled && existing.snapshot.epoch == snapshot.epoch) {
                val merged = WordShieldFastEventEvaluator.mergePendingTextChange(existing.snapshot, snapshot)
                pendingTextChanges.remove(pkg)
                if (merged.matchedBlockedEventText && !existing.immediateScheduled) {
                    val nextGen = ++pendingTextChangeGen
                    pendingTextChanges[pkg] = PendingTextChangeSlot(
                        snapshot = merged,
                        generation = nextGen,
                        scheduled = true,
                        immediateScheduled = true
                    )
                    Triple(nextGen, 0L, true)
                } else {
                    pendingTextChanges[pkg] = existing.copy(snapshot = merged)
                    Triple(existing.generation, 0L, false)
                }
            } else {
                pendingTextChanges.remove(pkg)
                while (pendingTextChanges.size >= MAX_PENDING_TEXT_CHANGES) {
                    val oldestKey = pendingTextChanges.entries.firstOrNull()?.key ?: break
                    pendingTextChanges.remove(oldestKey)
                }
                val isImmediate = snapshot.matchedBlockedEventText
                val nextGen = ++pendingTextChangeGen
                pendingTextChanges[pkg] = PendingTextChangeSlot(
                    snapshot = snapshot,
                    generation = nextGen,
                    scheduled = true,
                    immediateScheduled = isImmediate
                )
                val delay = if (isImmediate) 0L else WordShieldFastEventEvaluator.TEXT_CHANGE_COALESCE_MS
                Triple(nextGen, delay, true)
            }
        }
        if (!shouldSchedule) return true

        val scheduled = scheduleSnapshotTask(delayMs, snapshot.epoch) { shouldAbort ->
            val toRun = synchronized(textChangeLock) {
                val slot = pendingTextChanges[pkg]
                if (slot == null || slot.generation != gen) {
                    null
                } else {
                    pendingTextChanges.remove(pkg)
                    slot.snapshot
                }
            } ?: return@scheduleSnapshotTask
            val activeSvc = svcRef.get() ?: return@scheduleSnapshotTask
            onEvaluateTextChange(activeSvc, toRun, shouldAbort)
        }
        if (!scheduled) {
            synchronized(textChangeLock) {
                if (pendingTextChanges[pkg]?.generation == gen) {
                    pendingTextChanges.remove(pkg)
                }
            }
        }
        return scheduled
    }

    private fun scheduleSnapshotTask(
        delayMs: Long,
        expectedEpoch: Long,
        task: (shouldAbort: () -> Boolean) -> Unit
    ): Boolean {
        val epochScheduler = epochBackgroundTaskScheduler
        if (epochScheduler != null) {
            return runCatching { epochScheduler.invoke(delayMs, expectedEpoch, task) }
                .onFailure { e -> Timber.tag(TAG).d(e, "Epoch background scheduler failed (delayMs=%d)", delayMs) }
                .getOrDefault(false)
        }
        val bgScheduler = backgroundTaskScheduler
        if (bgScheduler != null) {
            return runCatching { bgScheduler.invoke(delayMs, Runnable { task { false } }) }
                .onFailure { e -> Timber.tag(TAG).d(e, "Background scheduler failed (delayMs=%d)", delayMs) }
                .getOrDefault(false)
        }
        val testScheduler = fallbackDelayedScheduler()
        if (testScheduler != null) {
            testScheduler.invoke(delayMs, Runnable { task { false } })
            return true
        }
        return false
    }

    companion object {
        private const val TAG = "AntiPorn_WordAsyncCoord"
        internal const val MAX_PENDING_CLICKS = 4
        internal const val MAX_PENDING_TEXT_CHANGES = 4
        private const val UNSET_EPOCH = -1L
    }
}
