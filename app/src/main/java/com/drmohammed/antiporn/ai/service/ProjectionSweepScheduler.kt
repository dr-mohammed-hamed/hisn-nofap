package com.drmohammed.antiporn.ai.service

import android.os.SystemClock
import com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure, testable sweep planner and bounded single-slot scheduler for owned projection snapshots.
 * Holds at most 1 in-flight + 1 latest pending snapshot per healthy worker; never cancels an
 * in-flight sweep solely because a newer frame arrived; drains all planned stages even on static frames.
 */
class ProjectionSweepScheduler<T>(
    private val maxSweepAgeMs: Long = DEFAULT_MAX_SWEEP_AGE_MS,
    private val defaultSettleDelayMs: Long = DEFAULT_SCROLL_SETTLE_DELAY_MS,
    private val clockMs: () -> Long = { defaultMonotonicClockMs() }
) {
    enum class SweepTrigger { SCENE_ENTRY, SCROLL_SETTLE, MAJOR_CONTENT_CHANGE, HEARTBEAT, NEW_FRAME }
    enum class SweepStageKind { PRIORITY_SLICE, SECONDARY_SLICE, OVERVIEW_FULL, TARGETED_OFFSET }
    enum class SweepSkipReason {
        NONE, STALE_TOKEN, BUSY_REPLACED_PENDING, THERMAL_DROPPED_OPTIONAL,
        EXPIRED_MAX_AGE, NO_STAGES, WORKER_ISOLATED
    }

    data class SweepStage(
        val stageIndex: Int,
        val kind: SweepStageKind,
        val isOptional: Boolean,
        val offsetX: Int,
        val offsetY: Int,
        val width: Int,
        val height: Int
    ) {
        fun normLeft(w: Int): Float = (offsetX.toFloat() / w.coerceAtLeast(1)).coerceIn(0f, 1f)
        fun normTop(h: Int): Float = (offsetY.toFloat() / h.coerceAtLeast(1)).coerceIn(0f, 1f)
        fun normRight(w: Int): Float = ((offsetX + width).toFloat() / w.coerceAtLeast(1)).coerceIn(0f, 1f)
        fun normBottom(h: Int): Float = ((offsetY + height).toFloat() / h.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    data class PlannedSweep<T>(
        val sweepId: Long,
        val token: AiSceneSession.AiFrameRequestToken,
        val trigger: SweepTrigger,
        val snapshotWidth: Int,
        val snapshotHeight: Int,
        val stages: List<SweepStage>,
        val createdAtMs: Long,
        val isThermalDegraded: Boolean,
        val payload: T
    )

    data class SubmitResult<T>(
        val startedNow: Boolean,
        val queuedAsPending: Boolean,
        val evictedPending: PlannedSweep<T>? = null,
        val rejectedReason: SweepSkipReason = SweepSkipReason.NONE
    )

    data class ActiveStagePoll<T>(val sweep: PlannedSweep<T>, val stage: SweepStage)
    data class ResetRelease<T>(val inFlight: PlannedSweep<T>?, val pending: PlannedSweep<T>?)

    data class SweepMetricsSnapshot(
        val completedSweeps: Long,
        val incompleteSweeps: Long,
        val droppedPendingSnapshots: Long,
        val thermalDegradedSweeps: Long,
        val skippedByReason: Map<SweepSkipReason, Long>,
        val lastSweepDurationMs: Long,
        val lastStageDurationMs: Long,
        val avgStageDurationMs: Long
    )

    private val lock = Any()
    private val sweepIdCounter = AtomicLong(0L)
    private var activeSweep: PlannedSweep<T>? = null
    private var nextStageIndex: Int = 0
    private var pendingSweep: PlannedSweep<T>? = null
    private var lastScrollMotionMs: Long = 0L
    private var scrollSettlePending: Boolean = false
    private var scrollSettleMotionRevision: Long = 0L
    private var lastAcceptedMotionRevision: Long = -1L
    private var workerIsolated: Boolean = false

    private var completedSweeps: Long = 0L
    private var incompleteSweeps: Long = 0L
    private var droppedPendingSnapshots: Long = 0L
    private var thermalDegradedSweeps: Long = 0L
    private var lastSweepDurationMs: Long = 0L
    private var lastStageDurationMs: Long = 0L
    private var totalStageDurationMs: Long = 0L
    private var totalStagesCompleted: Long = 0L
    private val skippedCounts = EnumMap<SweepSkipReason, Long>(SweepSkipReason::class.java)

    fun setWorkerIsolated(isolated: Boolean) = synchronized(lock) { workerIsolated = isolated }

    @JvmOverloads
    fun onScrollMotionObserved(atMs: Long = clockMs(), motionRevision: Long = scrollSettleMotionRevision + 1L) = synchronized(lock) {
        lastScrollMotionMs = atMs
        scrollSettlePending = true
        if (motionRevision > scrollSettleMotionRevision) {
            scrollSettleMotionRevision = motionRevision
        }
    }

    fun hasPendingScrollSettle(): Boolean = synchronized(lock) { scrollSettlePending }

    fun needsSnapshotForMotionRevision(currentMotionRevision: Long): Boolean = synchronized(lock) {
        scrollSettlePending || currentMotionRevision > lastAcceptedMotionRevision
    }

    fun pendingScrollSettleMotionRevision(): Long = synchronized(lock) { scrollSettleMotionRevision }

    fun remainingScrollSettleDelayMs(nowMs: Long = clockMs(), settleDelayMs: Long = defaultSettleDelayMs): Long =
        synchronized(lock) {
            if (!scrollSettlePending) return 0L
            (settleDelayMs - (nowMs - lastScrollMotionMs)).coerceAtLeast(0L)
        }

    fun isScrollSettleDue(nowMs: Long = clockMs(), settleDelayMs: Long = defaultSettleDelayMs): Boolean =
        synchronized(lock) { scrollSettlePending && (nowMs - lastScrollMotionMs) >= settleDelayMs }

    @JvmOverloads
    fun consumeScrollSettle(
        nowMs: Long = clockMs(),
        settleDelayMs: Long = defaultSettleDelayMs,
        acceptedMotionRevision: Long = Long.MAX_VALUE
    ): Boolean =
        synchronized(lock) {
            if (!scrollSettlePending) return false
            if (acceptedMotionRevision < scrollSettleMotionRevision) return false
            if ((nowMs - lastScrollMotionMs) < settleDelayMs) return false
            scrollSettlePending = false
            true
        }

    fun markMotionRevisionAccepted(motionRevision: Long) = synchronized(lock) {
        if (motionRevision > lastAcceptedMotionRevision) {
            lastAcceptedMotionRevision = motionRevision
        }
        if (scrollSettlePending && motionRevision >= scrollSettleMotionRevision) {
            scrollSettlePending = false
        }
    }

    fun hasActiveSweep(): Boolean = synchronized(lock) { activeSweep != null }
    fun hasPendingSweep(): Boolean = synchronized(lock) { pendingSweep != null }
    fun currentActiveSweep(): PlannedSweep<T>? = synchronized(lock) { activeSweep }

    /**
     * Evicts and returns the pending snapshot (if any) before acquiring a replacement buffer,
     * keeping the total owned snapshots per worker strictly <= 2 (1 in-flight + 1 pending).
     */
    fun evictPending(): PlannedSweep<T>? = synchronized(lock) {
        val evicted = pendingSweep ?: return null
        pendingSweep = null
        droppedPendingSnapshots++
        incrementSkipLocked(SweepSkipReason.BUSY_REPLACED_PENDING)
        evicted
    }

    fun submit(
        token: AiSceneSession.AiFrameRequestToken,
        trigger: SweepTrigger,
        snapshotWidth: Int,
        snapshotHeight: Int,
        payload: T,
        thermalTier: VisionThermalGovernor.ThermalTier = VisionThermalGovernor.ThermalTier.NORMAL,
        includeOverview: Boolean = true,
        preferredOffsetPx: Int? = null,
        tileSize: Int = DEFAULT_TILE_SIZE
    ): SubmitResult<T> = synchronized(lock) {
        if (workerIsolated) {
            incrementSkipLocked(SweepSkipReason.WORKER_ISOLATED)
            return SubmitResult(false, false, rejectedReason = SweepSkipReason.WORKER_ISOLATED)
        }
        val (stages, degraded) = planStages(
            snapshotWidth, snapshotHeight, tileSize, thermalTier, includeOverview, preferredOffsetPx
        )
        if (stages.isEmpty()) {
            incrementSkipLocked(SweepSkipReason.NO_STAGES)
            return SubmitResult(false, false, rejectedReason = SweepSkipReason.NO_STAGES)
        }
        if (degraded) {
            thermalDegradedSweeps++
            incrementSkipLocked(SweepSkipReason.THERMAL_DROPPED_OPTIONAL)
        }
        val sweep = PlannedSweep(
            sweepIdCounter.incrementAndGet(), token, trigger,
            snapshotWidth, snapshotHeight, stages, clockMs(), degraded, payload
        )
        if (activeSweep == null) {
            activeSweep = sweep
            nextStageIndex = 0
            SubmitResult(startedNow = true, queuedAsPending = false)
        } else {
            val evicted = pendingSweep
            if (evicted != null) {
                droppedPendingSnapshots++
                incrementSkipLocked(SweepSkipReason.BUSY_REPLACED_PENDING)
            }
            pendingSweep = sweep
            SubmitResult(startedNow = false, queuedAsPending = true, evictedPending = evicted)
        }
    }

    fun pollNextStage(
        isTokenCurrent: (AiSceneSession.AiFrameRequestToken) -> Boolean,
        nowMs: Long = clockMs(),
        onDiscarded: (PlannedSweep<T>, SweepSkipReason) -> Unit = { _, _ -> }
    ): ActiveStagePoll<T>? {
        val toDiscard = ArrayList<Pair<PlannedSweep<T>, SweepSkipReason>>(2)
        val result = synchronized(lock) {
            while (true) {
                val active = activeSweep ?: run {
                    val pending = pendingSweep ?: return@synchronized null
                    pendingSweep = null
                    activeSweep = pending
                    nextStageIndex = 0
                    pending
                }
                if (!isTokenCurrent(active.token)) {
                    activeSweep = null; nextStageIndex = 0; incompleteSweeps++
                    incrementSkipLocked(SweepSkipReason.STALE_TOKEN)
                    toDiscard.add(active to SweepSkipReason.STALE_TOKEN)
                    continue
                }
                if ((nowMs - active.createdAtMs) > maxSweepAgeMs) {
                    activeSweep = null; nextStageIndex = 0; incompleteSweeps++
                    incrementSkipLocked(SweepSkipReason.EXPIRED_MAX_AGE)
                    toDiscard.add(active to SweepSkipReason.EXPIRED_MAX_AGE)
                    continue
                }
                val stage = active.stages.getOrNull(nextStageIndex) ?: run {
                    activeSweep = null; nextStageIndex = 0; completedSweeps++
                    lastSweepDurationMs = (nowMs - active.createdAtMs).coerceAtLeast(0L)
                    toDiscard.add(active to SweepSkipReason.NONE)
                    continue
                }
                return@synchronized ActiveStagePoll(sweep = active, stage = stage)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        toDiscard.forEach { (sweep, reason) -> onDiscarded(sweep, reason) }
        return result
    }

    fun completeCurrentStage(stageDurationMs: Long, nowMs: Long = clockMs()): PlannedSweep<T>? = synchronized(lock) {
        val active = activeSweep ?: return null
        val safeDuration = stageDurationMs.coerceAtLeast(0L)
        lastStageDurationMs = safeDuration
        totalStageDurationMs += safeDuration
        totalStagesCompleted++
        nextStageIndex++
        if (nextStageIndex >= active.stages.size) {
            activeSweep = null
            nextStageIndex = 0
            completedSweeps++
            lastSweepDurationMs = (nowMs - active.createdAtMs).coerceAtLeast(0L)
            pendingSweep?.let { next ->
                pendingSweep = null
                activeSweep = next
            }
            active
        } else {
            null
        }
    }

    fun abortActiveSweep(reason: SweepSkipReason): PlannedSweep<T>? = synchronized(lock) {
        val active = activeSweep ?: return null
        activeSweep = null
        nextStageIndex = 0
        incompleteSweeps++
        incrementSkipLocked(reason)
        active
    }

    fun resetForSceneChange(): ResetRelease<T> = synchronized(lock) {
        val oldActive = activeSweep
        val oldPending = pendingSweep
        activeSweep = null
        pendingSweep = null
        nextStageIndex = 0
        scrollSettlePending = false
        scrollSettleMotionRevision = 0L
        lastAcceptedMotionRevision = -1L
        if (oldActive != null) {
            incompleteSweeps++
            incrementSkipLocked(SweepSkipReason.STALE_TOKEN)
        }
        if (oldPending != null) {
            droppedPendingSnapshots++
            incrementSkipLocked(SweepSkipReason.STALE_TOKEN)
        }
        ResetRelease(inFlight = oldActive, pending = oldPending)
    }

    fun metricsSnapshot(): SweepMetricsSnapshot = synchronized(lock) {
        SweepMetricsSnapshot(
            completedSweeps = completedSweeps,
            incompleteSweeps = incompleteSweeps,
            droppedPendingSnapshots = droppedPendingSnapshots,
            thermalDegradedSweeps = thermalDegradedSweeps,
            skippedByReason = EnumMap(skippedCounts),
            lastSweepDurationMs = lastSweepDurationMs,
            lastStageDurationMs = lastStageDurationMs,
            avgStageDurationMs = if (totalStagesCompleted == 0L) 0L else totalStageDurationMs / totalStagesCompleted
        )
    }

    private fun incrementSkipLocked(reason: SweepSkipReason) {
        if (reason != SweepSkipReason.NONE) {
            skippedCounts[reason] = (skippedCounts[reason] ?: 0L) + 1L
        }
    }

    companion object {
        const val DEFAULT_TILE_SIZE = 416
        const val DEFAULT_MAX_SWEEP_AGE_MS = 2_000L
        const val DEFAULT_SCROLL_SETTLE_DELAY_MS = 150L

        fun planStages(
            width: Int,
            height: Int,
            tileSize: Int = DEFAULT_TILE_SIZE,
            thermalTier: VisionThermalGovernor.ThermalTier = VisionThermalGovernor.ThermalTier.NORMAL,
            includeOverview: Boolean = true,
            preferredOffsetPx: Int? = null
        ): Pair<List<SweepStage>, Boolean> {
            if (width <= 0 || height <= 0) return emptyList<SweepStage>() to false
            val isPortrait = height >= width
            val tileW = tileSize.coerceAtLeast(1).coerceAtMost(width)
            val tileH = tileSize.coerceAtLeast(1).coerceAtMost(height)
            val maxOffset = if (isPortrait) (height - tileH).coerceAtLeast(0) else (width - tileW).coerceAtLeast(0)

            val offsets = ArrayList<Int>(4)
            offsets.add(preferredOffsetPx?.coerceIn(0, maxOffset) ?: (maxOffset / 2))
            if (maxOffset > 0) {
                val sliceSpan = if (isPortrait) tileH else tileW
                val totalSpan = if (isPortrait) height else width
                val stepCount = (((totalSpan + sliceSpan - 1) / sliceSpan).coerceAtLeast(3) - 1).coerceAtLeast(2)
                for (i in 0..stepCount) {
                    val candidate = if (i == stepCount) maxOffset else (maxOffset * i) / stepCount
                    if (candidate !in offsets) offsets.add(candidate)
                }
            }

            val stages = ArrayList<SweepStage>(offsets.size + 1)
            val seenKeys = HashSet<Long>(offsets.size + 2)
            fun addUnique(kind: SweepStageKind, isOptional: Boolean, ox: Int, oy: Int, w: Int, h: Int) {
                val key = ((ox.toLong() and 0xFFFFL) shl 48) or ((oy.toLong() and 0xFFFFL) shl 32) or
                    ((w.toLong() and 0xFFFFL) shl 16) or (h.toLong() and 0xFFFFL)
                if (seenKeys.add(key)) stages.add(SweepStage(stages.size, kind, isOptional, ox, oy, w, h))
            }

            offsets.forEachIndexed { idx, offset ->
                addUnique(
                    kind = if (idx == 0) SweepStageKind.PRIORITY_SLICE else SweepStageKind.SECONDARY_SLICE,
                    isOptional = false,
                    ox = if (isPortrait) 0 else offset,
                    oy = if (isPortrait) offset else 0,
                    w = tileW,
                    h = tileH
                )
            }

            val allowOverview = includeOverview && maxOffset > 0 &&
                thermalTier != VisionThermalGovernor.ThermalTier.HOT_THROTTLED
            val degraded = includeOverview && maxOffset > 0 && !allowOverview
            if (allowOverview) {
                addUnique(SweepStageKind.OVERVIEW_FULL, isOptional = true, ox = 0, oy = 0, w = width, h = height)
            }
            return stages to degraded
        }

        private fun defaultMonotonicClockMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        } catch (_: LinkageError) {
            System.nanoTime() / 1_000_000L
        }
    }
}
