package com.drmohammed.antiporn.plus.ui.backdrop

import android.graphics.Path
import com.drmohammed.antiporn.plus.model.PlusThemeId
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure vector geometry builder for [HisnGeometricBackdropDrawable].
 * Produces corner-weighted geometric [Path] layers tailored to each [PlusThemeId].
 */
internal object HisnBackdropGeometryBuilder {

    fun rebuildPaths(
        themeId: PlusThemeId,
        isNight: Boolean,
        w: Float,
        h: Float,
        density: Float,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        primaryPath.reset()
        secondaryPath.reset()
        accentPath.reset()

        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 2f
        if (!w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) return

        when (themeId) {
            PlusThemeId.DEFAULT_EMERALD ->
                buildEmeraldLattice(w, h, safeDensity, primaryPath, secondaryPath, accentPath)
            PlusThemeId.DEEP_SAPPHIRE ->
                buildSapphirePrisms(w, h, primaryPath, secondaryPath, accentPath)
            PlusThemeId.WARM_PARCHMENT ->
                buildParchmentArches(w, h, safeDensity, primaryPath, secondaryPath, accentPath)
            PlusThemeId.MIDNIGHT_AMOLED -> {
                if (isNight) {
                    buildAmoledNightTopAccent(w, h, safeDensity, primaryPath, secondaryPath, accentPath)
                } else {
                    buildHexagonalLattice(w, h, safeDensity, primaryPath, secondaryPath, accentPath)
                }
            }
            PlusThemeId.MINIMAL_SLATE ->
                buildMinimalSlateBrackets(w, h, safeDensity, primaryPath, secondaryPath, accentPath)
        }
    }

    /**
     * DEFAULT_EMERALD: Islamic geometric diamond & 8-point star lattice concentrated along
     * top and bottom corners, harmonizing with `bg_hero_geometric_overlay.xml`.
     */
    private fun buildEmeraldLattice(
        w: Float,
        h: Float,
        density: Float,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val step = (min(w, h) * 0.22f).coerceIn(64f * density, 112f * density)
        val half = step * 0.5f

        val topCenters = listOf(
            Pair(half * 0.6f, half * 0.45f),
            Pair(w - half * 0.5f, half * 0.55f),
            Pair(w - half * 2.1f, half * 0.35f)
        )
        for ((cx, cy) in topCenters) {
            addEightPointStar(primaryPath, accentPath, cx, cy, half * 0.88f)
            addDiamond(secondaryPath, cx, cy, half * 1.18f)
        }

        val bottomCenters = listOf(
            Pair(half * 0.55f, h - half * 0.6f),
            Pair(half * 2.15f, h - half * 0.38f),
            Pair(w - half * 0.6f, h - half * 0.5f)
        )
        for ((cx, cy) in bottomCenters) {
            addEightPointStar(primaryPath, accentPath, cx, cy, half * 0.90f)
            addDiamond(secondaryPath, cx, cy, half * 1.20f)
        }

        secondaryPath.moveTo(0f, step * 0.9f)
        secondaryPath.lineTo(step * 0.9f, 0f)
        secondaryPath.moveTo(w, step * 1.05f)
        secondaryPath.lineTo(w - step * 1.05f, 0f)
        secondaryPath.moveTo(0f, h - step * 1.05f)
        secondaryPath.lineTo(step * 1.05f, h)
        secondaryPath.moveTo(w, h - step * 0.9f)
        secondaryPath.lineTo(w - step * 0.9f, h)
    }

    /**
     * DEEP_SAPPHIRE: Angled architectural triangular prism & facet ribbons along edges and corners.
     */
    private fun buildSapphirePrisms(
        w: Float,
        h: Float,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val unit = min(w, h) * 0.28f

        primaryPath.moveTo(w - unit * 1.6f, 0f)
        primaryPath.lineTo(w, unit * 0.95f)
        primaryPath.lineTo(w - unit * 0.72f, unit * 1.25f)
        primaryPath.close()

        secondaryPath.moveTo(w - unit * 2.25f, 0f)
        secondaryPath.lineTo(w, unit * 1.45f)
        accentPath.moveTo(w - unit * 0.95f, 0f)
        accentPath.lineTo(w - unit * 0.72f, unit * 1.25f)
        accentPath.lineTo(w, unit * 0.52f)

        secondaryPath.moveTo(0f, 0f)
        secondaryPath.lineTo(unit * 0.95f, 0f)
        secondaryPath.lineTo(0f, unit * 0.85f)
        secondaryPath.close()

        primaryPath.moveTo(0f, h - unit * 1.15f)
        primaryPath.lineTo(unit * 1.45f, h)
        primaryPath.lineTo(unit * 0.65f, h - unit * 0.35f)
        primaryPath.close()

        secondaryPath.moveTo(0f, h - unit * 1.75f)
        secondaryPath.lineTo(unit * 2.0f, h)
        accentPath.moveTo(0f, h - unit * 0.65f)
        accentPath.lineTo(unit * 0.65f, h - unit * 0.35f)
        accentPath.lineTo(unit * 0.92f, h)

        secondaryPath.moveTo(w, h - unit * 0.9f)
        secondaryPath.lineTo(w - unit * 0.88f, h)
        accentPath.moveTo(w, h - unit * 0.55f)
        accentPath.lineTo(w - unit * 0.55f, h)
    }

    /**
     * WARM_PARCHMENT: Delicate architectural arches, intersecting octagons, and fine margin frames.
     */
    private fun buildParchmentArches(
        w: Float,
        h: Float,
        density: Float,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val margin = 16f * density
        val archRadius = (min(w, h) * 0.24f).coerceIn(64f * density, 128f * density)

        secondaryPath.moveTo(margin, 28f * density)
        secondaryPath.lineTo(margin, h * 0.32f)
        secondaryPath.moveTo(w - margin, 28f * density)
        secondaryPath.lineTo(w - margin, h * 0.32f)
        secondaryPath.moveTo(margin, h * 0.68f)
        secondaryPath.lineTo(margin, h - 28f * density)
        secondaryPath.moveTo(w - margin, h * 0.68f)
        secondaryPath.lineTo(w - margin, h - 28f * density)

        addOctagon(primaryPath, w - archRadius * 0.52f, archRadius * 0.42f, archRadius * 0.58f)
        addOctagon(accentPath, w - archRadius * 0.52f, archRadius * 0.42f, archRadius * 0.40f)
        addOctagon(primaryPath, archRadius * 0.52f, h - archRadius * 0.45f, archRadius * 0.60f)
        addOctagon(accentPath, archRadius * 0.52f, h - archRadius * 0.45f, archRadius * 0.42f)

        primaryPath.moveTo(0f, archRadius * 0.92f)
        primaryPath.quadTo(archRadius * 0.52f, archRadius * 0.72f, archRadius * 0.76f, 0f)

        secondaryPath.moveTo(0f, archRadius * 1.18f)
        secondaryPath.quadTo(archRadius * 0.68f, archRadius * 0.88f, archRadius * 1.0f, 0f)

        primaryPath.moveTo(w, h - archRadius * 0.92f)
        primaryPath.quadTo(w - archRadius * 0.52f, h - archRadius * 0.72f, w - archRadius * 0.76f, h)

        secondaryPath.moveTo(w, h - archRadius * 1.18f)
        secondaryPath.quadTo(w - archRadius * 0.68f, h - archRadius * 0.88f, w - archRadius * 1.0f, h)
    }

    /**
     * MIDNIGHT_AMOLED (Day): Crisp hexagonal lattice along top & bottom edges with subtle emerald accent.
     */
    private fun buildHexagonalLattice(
        w: Float,
        h: Float,
        density: Float,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val hexR = (min(w, h) * 0.11f).coerceIn(28f * density, 48f * density)
        val dx = hexR * 1.732f
        val dy = hexR * 1.5f

        for (row in 0..1) {
            val offsetX = if (row % 2 == 1) dx * 0.5f else 0f
            val cy = row * dy + hexR * 0.45f
            addHexagon(primaryPath, hexR * 0.65f + offsetX, cy, hexR)
            addHexagon(accentPath, w - hexR * 0.65f - offsetX, cy, hexR)
            if (row == 0) {
                addHexagon(secondaryPath, w - hexR * 0.65f - dx, cy, hexR)
            }
        }

        for (row in 0..1) {
            val offsetX = if (row % 2 == 1) dx * 0.5f else 0f
            val cy = h - row * dy - hexR * 0.45f
            addHexagon(primaryPath, w - hexR * 0.65f - offsetX, cy, hexR)
            addHexagon(accentPath, hexR * 0.65f + offsetX, cy, hexR)
            if (row == 0) {
                addHexagon(secondaryPath, hexR * 0.65f + dx, cy, hexR)
            }
        }
    }

    /**
     * MIDNIGHT_AMOLED (Night): Whisper-faint sharp geometric accent along the top edge ONLY,
     * preserving true black across 85%+ of the screen.
     */
    private fun buildAmoledNightTopAccent(
        w: Float,
        h: Float,
        density: Float,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val bandH = min(h * 0.13f, 96f * density)
        val hexR = (w * 0.085f).coerceIn(24f * density, 38f * density)

        secondaryPath.moveTo(20f * density, 1f * density)
        secondaryPath.lineTo(w - 20f * density, 1f * density)

        addHexagon(primaryPath, w - hexR * 0.8f, hexR * 0.35f, hexR)
        addHexagon(accentPath, w - hexR * 2.55f, hexR * 0.15f, hexR * 0.72f)
        addHexagon(secondaryPath, hexR * 0.75f, hexR * 0.25f, hexR * 0.78f)

        primaryPath.moveTo(w - 56f * density, 0f)
        primaryPath.lineTo(w, bandH)
    }

    /**
     * MINIMAL_SLATE: Ultra-calm architectural corner brackets and thin straight edge rules.
     */
    private fun buildMinimalSlateBrackets(
        w: Float,
        h: Float,
        density: Float,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        val inset = 18f * density
        val arm = (min(w, h) * 0.14f).coerceIn(36f * density, 64f * density)

        primaryPath.moveTo(inset, inset + arm)
        primaryPath.lineTo(inset, inset)
        primaryPath.lineTo(inset + arm, inset)

        primaryPath.moveTo(w - inset - arm, inset)
        primaryPath.lineTo(w - inset, inset)
        primaryPath.lineTo(w - inset, inset + arm)

        primaryPath.moveTo(inset, h - inset - arm)
        primaryPath.lineTo(inset, h - inset)
        primaryPath.lineTo(inset + arm, h - inset)

        primaryPath.moveTo(w - inset - arm, h - inset)
        primaryPath.lineTo(w - inset, h - inset)
        primaryPath.lineTo(w - inset, h - inset - arm)

        val tick = 10f * density
        val inner = inset + 10f * density
        secondaryPath.moveTo(w - inner - arm * 0.45f, inner)
        secondaryPath.lineTo(w - inner, inner)
        secondaryPath.lineTo(w - inner, inner + arm * 0.45f)

        secondaryPath.moveTo(inner, h - inner - arm * 0.45f)
        secondaryPath.lineTo(inner, h - inner)
        secondaryPath.lineTo(inner + arm * 0.45f, h - inner)

        accentPath.moveTo(inset + arm * 0.5f, inset + tick)
        accentPath.lineTo(inset + arm * 1.15f, inset + tick)
        accentPath.moveTo(w - inset - arm * 1.15f, h - inset - tick)
        accentPath.lineTo(w - inset - arm * 0.5f, h - inset - tick)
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
        val halfSide = r * 0.7071f
        squareTarget.moveTo(cx - halfSide, cy - halfSide)
        squareTarget.lineTo(cx + halfSide, cy - halfSide)
        squareTarget.lineTo(cx + halfSide, cy + halfSide)
        squareTarget.lineTo(cx - halfSide, cy + halfSide)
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
