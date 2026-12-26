package com.drmohammed.antiporn.plus.ui.backdrop

import android.graphics.Path
import com.drmohammed.antiporn.plus.model.PlusThemeId
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure vector geometry builder for [HisnGeometricBackdropDrawable].
 * Produces balanced [Path] layers (tonal [fillPath] facets plus crisp stroke layers)
 * tailored to each [PlusThemeId] across top, mid-side, and lower above-nav zones.
 */
internal object HisnBackdropGeometryBuilder {

    fun rebuildPaths(
        themeId: PlusThemeId,
        isNight: Boolean,
        w: Float,
        h: Float,
        density: Float,
        fillPath: Path,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        fillPath.reset()
        primaryPath.reset()
        secondaryPath.reset()
        accentPath.reset()

        val safeDensity = if (density.isFinite()) density.coerceIn(1f, 8f) else 2f
        if (!w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) return

        when (themeId) {
            PlusThemeId.DEFAULT_EMERALD ->
                buildEmeraldLattice(w, h, safeDensity, fillPath, primaryPath, secondaryPath, accentPath)
            PlusThemeId.DEEP_SAPPHIRE ->
                buildSapphirePrisms(w, h, fillPath, primaryPath, secondaryPath, accentPath)
            PlusThemeId.WARM_PARCHMENT ->
                buildParchmentArches(w, h, safeDensity, fillPath, primaryPath, secondaryPath, accentPath)
            PlusThemeId.MIDNIGHT_AMOLED -> {
                if (isNight) {
                    buildAmoledNightCrown(w, h, safeDensity, primaryPath, secondaryPath, accentPath)
                } else {
                    buildHexagonalLattice(w, h, safeDensity, fillPath, primaryPath, secondaryPath, accentPath)
                }
            }
            PlusThemeId.MINIMAL_SLATE ->
                buildMinimalSlateGrid(w, h, safeDensity, fillPath, primaryPath, secondaryPath, accentPath)
        }
    }

    /**
     * DEFAULT_EMERALD: Modern Islamic diamond & 8-point star lattice distributed along
     * the top header band, mid-side card margins, and lower above-nav band.
     */
    private fun buildEmeraldLattice(
        w: Float,
        h: Float,
        density: Float,
        fillPath: Path,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val unit = (min(w, h) * 0.24f).coerceIn(58f * density, 118f * density)
        val r = unit * 0.48f

        // Top band (below status bar)
        addEightPointStar(primaryPath, accentPath, w * 0.88f, h * 0.13f, r * 1.12f)
        addDiamond(fillPath, w * 0.88f, h * 0.13f, r * 1.12f)
        addDiamond(secondaryPath, w * 0.88f, h * 0.13f, r * 1.48f)

        addEightPointStar(primaryPath, accentPath, w * 0.16f, h * 0.10f, r * 0.82f)
        addDiamond(fillPath, w * 0.16f, h * 0.10f, r * 0.82f)

        // Subtle sweeping top connecting lines
        secondaryPath.moveTo(0f, h * 0.24f)
        secondaryPath.lineTo(w * 0.34f, h * 0.04f)
        secondaryPath.moveTo(w, h * 0.28f)
        secondaryPath.lineTo(w * 0.62f, h * 0.02f)

        // Mid-side accents peeking beside floating cards
        addDiamond(fillPath, w * 0.01f, h * 0.46f, r * 0.92f)
        addEightPointStar(primaryPath, accentPath, w * 0.01f, h * 0.46f, r * 0.92f)
        addDiamond(secondaryPath, w * 0.99f, h * 0.56f, r * 0.96f)
        addEightPointStar(primaryPath, accentPath, w * 0.99f, h * 0.56f, r * 0.72f)

        // Lower band above floating navigation bar
        addDiamond(fillPath, w * 0.18f, h * 0.80f, r * 1.10f)
        addEightPointStar(primaryPath, accentPath, w * 0.18f, h * 0.80f, r * 1.10f)
        addDiamond(secondaryPath, w * 0.18f, h * 0.80f, r * 1.44f)

        addDiamond(fillPath, w * 0.86f, h * 0.84f, r * 0.84f)
        addEightPointStar(primaryPath, accentPath, w * 0.86f, h * 0.84f, r * 0.84f)

        secondaryPath.moveTo(0f, h * 0.72f)
        secondaryPath.lineTo(w * 0.42f, h * 0.92f)
        secondaryPath.moveTo(w, h * 0.74f)
        secondaryPath.lineTo(w * 0.66f, h * 0.92f)
    }

    /**
     * DEEP_SAPPHIRE: Layered architectural triangular prisms & diagonal facet ribbons
     * sweeping gracefully across the top, opposing mid-sides, and lower above-nav zone.
     */
    private fun buildSapphirePrisms(
        w: Float,
        h: Float,
        fillPath: Path,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val unit = min(w, h) * 0.34f

        // Top-end layered prism cluster (visible behind header & top hero card)
        addTriangle(fillPath, w - unit * 1.85f, 0f, w, 0f, w, h * 0.25f)
        addTriangle(primaryPath, w - unit * 1.85f, 0f, w, h * 0.25f, w - unit * 0.78f, h * 0.22f)
        addTriangle(fillPath, w - unit * 0.98f, h * 0.03f, w + unit * 0.06f, h * 0.18f, w - unit * 0.48f, h * 0.31f)
        accentPath.moveTo(w - unit * 1.25f, 0f)
        accentPath.lineTo(w - unit * 0.78f, h * 0.22f)
        accentPath.lineTo(w, h * 0.11f)
        secondaryPath.moveTo(w - unit * 2.45f, 0f)
        secondaryPath.lineTo(w, h * 0.34f)

        // Top-start secondary facet
        addTriangle(fillPath, 0f, 0f, unit * 1.15f, 0f, 0f, h * 0.19f)
        addTriangle(primaryPath, 0f, h * 0.04f, unit * 0.92f, h * 0.02f, 0f, h * 0.22f)
        secondaryPath.moveTo(0f, h * 0.27f)
        secondaryPath.lineTo(unit * 1.48f, 0f)

        // Mid-start floating ribbon peeking around cards
        addPolygon4(fillPath, 0f, h * 0.37f, w * 0.18f, h * 0.44f, w * 0.12f, h * 0.59f, 0f, h * 0.53f)
        addPolygon4(primaryPath, 0f, h * 0.37f, w * 0.18f, h * 0.44f, w * 0.12f, h * 0.59f, 0f, h * 0.53f)
        accentPath.moveTo(0f, h * 0.42f)
        accentPath.lineTo(w * 0.24f, h * 0.51f)

        // Mid-end floating facet balancing the screen
        addPolygon4(fillPath, w, h * 0.47f, w * 0.80f, h * 0.53f, w * 0.86f, h * 0.68f, w, h * 0.62f)
        addPolygon4(secondaryPath, w, h * 0.47f, w * 0.80f, h * 0.53f, w * 0.86f, h * 0.68f, w, h * 0.62f)
        accentPath.moveTo(w, h * 0.52f)
        accentPath.lineTo(w * 0.76f, h * 0.60f)

        // Lower prism cluster lifted cleanly above floating bottom nav bar
        addTriangle(fillPath, 0f, h * 0.67f, w * 0.56f, h * 0.88f, 0f, h * 0.94f)
        addTriangle(primaryPath, 0f, h * 0.70f, w * 0.48f, h * 0.86f, w * 0.18f, h * 0.75f)
        secondaryPath.moveTo(0f, h * 0.62f)
        secondaryPath.lineTo(w * 0.66f, h * 0.90f)
        accentPath.moveTo(w * 0.18f, h * 0.75f)
        accentPath.lineTo(w * 0.34f, h * 0.93f)

        // Lower-end accent facet
        addTriangle(fillPath, w, h * 0.73f, w - unit * 1.15f, h * 0.92f, w, h * 0.94f)
        addTriangle(secondaryPath, w, h * 0.73f, w - unit * 1.15f, h * 0.92f, w - unit * 0.42f, h * 0.89f)
        accentPath.moveTo(w, h * 0.79f)
        accentPath.lineTo(w - unit * 0.82f, h * 0.92f)
    }

    /**
     * WARM_PARCHMENT: Contemporary Andalusian arches, concentric octagons,
     * and refined double margin lines framing cards with warmth.
     */
    private fun buildParchmentArches(
        w: Float,
        h: Float,
        density: Float,
        fillPath: Path,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val margin = 14f * density
        val innerMargin = 20f * density
        val archR = (min(w, h) * 0.28f).coerceIn(72f * density, 148f * density)

        // Refined vertical framing lines
        secondaryPath.moveTo(margin, h * 0.06f)
        secondaryPath.lineTo(margin, h * 0.88f)
        secondaryPath.moveTo(w - margin, h * 0.06f)
        secondaryPath.lineTo(w - margin, h * 0.88f)
        accentPath.moveTo(innerMargin, h * 0.34f)
        accentPath.lineTo(innerMargin, h * 0.64f)
        accentPath.moveTo(w - innerMargin, h * 0.34f)
        accentPath.lineTo(w - innerMargin, h * 0.64f)

        // Top-end medallion
        addOctagon(fillPath, w * 0.86f, h * 0.12f, archR * 0.56f)
        addOctagon(primaryPath, w * 0.86f, h * 0.12f, archR * 0.56f)
        addOctagon(accentPath, w * 0.86f, h * 0.12f, archR * 0.38f)

        // Top sweeping double arch
        primaryPath.moveTo(0f, archR * 0.95f)
        primaryPath.quadTo(w * 0.30f, h * 0.14f, w * 0.44f, 0f)
        secondaryPath.moveTo(0f, archR * 1.18f)
        secondaryPath.quadTo(w * 0.36f, h * 0.18f, w * 0.56f, 0f)

        // Mid-side subtle semi-octagons peeking beside cards
        addOctagon(fillPath, w * 0.02f, h * 0.49f, archR * 0.42f)
        addOctagon(primaryPath, w * 0.02f, h * 0.49f, archR * 0.42f)
        addOctagon(accentPath, w * 0.98f, h * 0.52f, archR * 0.38f)

        // Lower-start medallion & arch above floating nav
        addOctagon(fillPath, w * 0.16f, h * 0.81f, archR * 0.58f)
        addOctagon(primaryPath, w * 0.16f, h * 0.81f, archR * 0.58f)
        addOctagon(accentPath, w * 0.16f, h * 0.81f, archR * 0.40f)

        primaryPath.moveTo(w, h * 0.72f)
        primaryPath.quadTo(w * 0.68f, h * 0.80f, w * 0.52f, h * 0.93f)
        secondaryPath.moveTo(w, h * 0.66f)
        secondaryPath.quadTo(w * 0.62f, h * 0.77f, w * 0.42f, h * 0.93f)
    }

    /**
     * MIDNIGHT_AMOLED (Day): Crisp hexagonal constellation around top, mid-sides, and lower band.
     */
    private fun buildHexagonalLattice(
        w: Float,
        h: Float,
        density: Float,
        fillPath: Path,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val r = (min(w, h) * 0.115f).coerceIn(30f * density, 52f * density)
        val dx = r * 1.732f
        val dy = r * 1.5f

        val topCluster = listOf(
            Triple(w * 0.14f, h * 0.10f, true),
            Triple(w * 0.14f + dx * 0.5f, h * 0.10f + dy, false),
            Triple(w * 0.86f, h * 0.11f, true),
            Triple(w * 0.86f - dx, h * 0.11f, false),
            Triple(w * 0.86f - dx * 0.5f, h * 0.11f + dy, false)
        )
        for ((cx, cy, filled) in topCluster) {
            if (filled) addHexagon(fillPath, cx, cy, r)
            addHexagon(if (filled) primaryPath else secondaryPath, cx, cy, r)
        }
        addHexagon(accentPath, w * 0.86f, h * 0.11f, r * 0.62f)

        // Mid-side accents
        addHexagon(fillPath, w * 0.02f, h * 0.48f, r * 0.92f)
        addHexagon(primaryPath, w * 0.02f, h * 0.48f, r * 0.92f)
        addHexagon(fillPath, w * 0.98f, h * 0.56f, r * 0.92f)
        addHexagon(accentPath, w * 0.98f, h * 0.56f, r * 0.92f)

        // Lower cluster above floating nav bar
        val bottomCluster = listOf(
            Triple(w * 0.16f, h * 0.82f, true),
            Triple(w * 0.16f + dx, h * 0.82f, false),
            Triple(w * 0.16f + dx * 0.5f, h * 0.82f - dy, false),
            Triple(w * 0.86f, h * 0.83f, true),
            Triple(w * 0.86f - dx * 0.5f, h * 0.83f - dy, false)
        )
        for ((cx, cy, filled) in bottomCluster) {
            if (filled) addHexagon(fillPath, cx, cy, r)
            addHexagon(if (filled) primaryPath else secondaryPath, cx, cy, r)
        }
        addHexagon(accentPath, w * 0.16f, h * 0.82f, r * 0.60f)
    }

    /**
     * MIDNIGHT_AMOLED (Night): Preserves true black across the screen with a whisper-faint
     * hexagonal emerald crown along the top edge only.
     */
    private fun buildAmoledNightCrown(
        w: Float,
        h: Float,
        density: Float,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val r = (w * 0.095f).coerceIn(26f * density, 44f * density)
        val dx = r * 1.732f

        addHexagon(primaryPath, w - r * 0.9f, r * 0.85f, r)
        addHexagon(accentPath, w - r * 0.9f, r * 0.85f, r * 0.60f)

        addHexagon(secondaryPath, w - r * 0.9f - dx, r * 0.55f, r * 0.82f)
        addHexagon(primaryPath, r * 0.95f, r * 0.65f, r * 0.80f)

        secondaryPath.moveTo(w - r * 2.8f, r * 0.18f)
        secondaryPath.lineTo(w, h * 0.16f)
    }

    /**
     * MINIMAL_SLATE: Calm Swiss architectural grid panels, corner brackets, and hairline rules.
     */
    private fun buildMinimalSlateGrid(
        w: Float,
        h: Float,
        density: Float,
        fillPath: Path,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val inset = 14f * density
        val arm = (min(w, h) * 0.15f).coerceIn(42f * density, 74f * density)

        fillPath.addRect(0f, 0f, w * 0.36f, h * 0.16f, Path.Direction.CW)
        fillPath.addRect(w * 0.68f, h * 0.08f, w, h * 0.26f, Path.Direction.CW)
        fillPath.addRect(0f, h * 0.72f, w * 0.32f, h * 0.90f, Path.Direction.CW)

        primaryPath.moveTo(inset, inset + arm)
        primaryPath.lineTo(inset, inset)
        primaryPath.lineTo(inset + arm, inset)

        primaryPath.moveTo(w - inset - arm, inset)
        primaryPath.lineTo(w - inset, inset)
        primaryPath.lineTo(w - inset, inset + arm)

        primaryPath.moveTo(inset, h * 0.90f - arm)
        primaryPath.lineTo(inset, h * 0.90f)
        primaryPath.lineTo(inset + arm, h * 0.90f)

        primaryPath.moveTo(w - inset - arm, h * 0.90f)
        primaryPath.lineTo(w - inset, h * 0.90f)
        primaryPath.lineTo(w - inset, h * 0.90f - arm)

        secondaryPath.moveTo(inset, h * 0.34f)
        secondaryPath.lineTo(inset, h * 0.64f)
        secondaryPath.moveTo(w - inset, h * 0.34f)
        secondaryPath.lineTo(w - inset, h * 0.64f)
        secondaryPath.moveTo(w * 0.68f, h * 0.17f)
        secondaryPath.lineTo(w - inset, h * 0.17f)
        secondaryPath.moveTo(inset, h * 0.81f)
        secondaryPath.lineTo(w * 0.32f, h * 0.81f)

        val inner = inset + 9f * density
        accentPath.moveTo(inner, h * 0.16f)
        accentPath.lineTo(w * 0.36f, h * 0.16f)
        accentPath.moveTo(w * 0.68f, h * 0.08f)
        accentPath.lineTo(w * 0.68f, h * 0.26f)
        accentPath.moveTo(w * 0.32f, h * 0.72f)
        accentPath.lineTo(w * 0.32f, h * 0.90f)
    }

    private fun addTriangle(
        path: Path,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        x3: Float,
        y3: Float
    ) {
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
        path.lineTo(x3, y3)
        path.close()
    }

    private fun addPolygon4(
        p: Path,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        x3: Float,
        y3: Float,
        x4: Float,
        y4: Float
    ) {
        p.moveTo(x1, y1)
        p.lineTo(x2, y2)
        p.lineTo(x3, y3)
        p.lineTo(x4, y4)
        p.close()
    }

    private fun addDiamond(path: Path, cx: Float, cy: Float, r: Float) {
        path.moveTo(cx, cy - r)
        path.lineTo(cx + r, cy)
        path.lineTo(cx, cy + r)
        path.lineTo(cx - r, cy)
        path.close()
    }

    private fun addEightPointStar(diamondTarget: Path, squareTarget: Path, cx: Float, cy: Float, r: Float) {
        addDiamond(diamondTarget, cx, cy, r)
        val half = r * 0.7071f
        squareTarget.moveTo(cx - half, cy - half)
        squareTarget.lineTo(cx + half, cy - half)
        squareTarget.lineTo(cx + half, cy + half)
        squareTarget.lineTo(cx - half, cy + half)
        squareTarget.close()
    }

    private fun addHexagon(path: Path, cx: Float, cy: Float, r: Float) {
        for (i in 0 until 6) {
            val angle = Math.toRadians((60.0 * i) - 30.0)
            val x = cx + (r * cos(angle)).toFloat()
            val y = cy + (r * sin(angle)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
    }

    private fun addOctagon(path: Path, cx: Float, cy: Float, r: Float) {
        for (i in 0 until 8) {
            val angle = Math.toRadians((45.0 * i) + 22.5)
            val x = cx + (r * cos(angle)).toFloat()
            val y = cy + (r * sin(angle)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
    }
}
