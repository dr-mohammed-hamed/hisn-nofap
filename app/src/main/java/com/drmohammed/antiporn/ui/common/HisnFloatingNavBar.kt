package com.drmohammed.antiporn.ui.common

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import androidx.core.widget.TextViewCompat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.IdRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.viewpager2.widget.ViewPager2
import com.drmohammed.antiporn.R
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin

/**
 * World-class Telegram-inspired floating frosted-glass bottom navigation bar.
 *
 * Features:
 * - Sculpted stadium glass capsule with hairline border and top specular sheen (Light & Dark).
 * - Unified concentric sliding glass pill enclosing both icon and label together.
 * - Real-time 1:1 ViewPager2 swipe tracking + elastic spring-glide animation on tap.
 * - Cross-fading dual-state icons (refined outlined inactive -> solid filled active).
 * - Automatic RTL (Arabic) and LTR (English) geometry via laid-out child coordinates.
 * - Full TalkBack accessibility, 48dp+ touch targets, and reduced-motion compliance.
 */
class HisnFloatingNavBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    data class TabItem(
        @IdRes val id: Int,
        @StringRes val labelRes: Int,
        @DrawableRes val outlinedIconRes: Int,
        @DrawableRes val filledIconRes: Int
    )

    private data class TabSlot(
        val item: TabItem,
        val container: LinearLayout,
        val iconFrame: FrameLayout,
        val iconOutlined: ImageView,
        val iconFilled: ImageView,
        val label: TextView,
        var lastWeight: Float = -1f
    )

    private val density = resources.displayMetrics.density
    private val pillInsetPx = resources.getDimension(R.dimen.hisn_floating_nav_pill_inset)
    private val iconSizePx = resources.getDimensionPixelSize(R.dimen.hisn_floating_nav_icon_size)
    private val strokeWidthPx = 1f * density

    private val surfaceColor: Int
    private val strokeColor: Int
    private val highlightColor: Int
    private val pillFillColor: Int
    private val pillStrokeColor: Int
    private val activeItemColor: Int
    private val inactiveItemColor: Int
    private val shadowColor: Int

    private val mediumTypeface: Typeface?
    private val boldTypeface: Typeface?

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }

    private val outerRect = RectF()
    private val strokeRect = RectF()
    private val pillRect = RectF()

    private val tabsContainer: LinearLayout
    private val slots = mutableListOf<TabSlot>()

    private var currentIndex: Int = 0
    private var indicatorPosition: Float = 0f
    private var stretchAmount: Float = 0f
    private var isDraggingPager: Boolean = false
    private var pillAnimator: ValueAnimator? = null
    private var onTabSelectedListener: ((index: Int, itemId: Int, isReselect: Boolean) -> Unit)? = null

    var selectedIndex: Int
        get() = currentIndex
        set(value) {
            selectTab(value, animate = false, notifyListener = false)
        }

    var selectedItemId: Int
        get() = slots.getOrNull(currentIndex)?.item?.id ?: View.NO_ID
        set(value) {
            val idx = slots.indexOfFirst { it.item.id == value }
            if (idx >= 0) {
                selectTab(idx, animate = false, notifyListener = false)
            }
        }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        clipToOutline = true
        isClickable = true

        surfaceColor = resolveAttrColor(R.attr.colorNavGlassSurface, R.color.nav_glass_surface)
        strokeColor = resolveAttrColor(R.attr.colorNavGlassStroke, R.color.nav_glass_stroke)
        highlightColor = resolveAttrColor(R.attr.colorNavGlassHighlight, R.color.nav_glass_highlight)
        val rawPillFill = resolveAttrColor(R.attr.colorNavPillFill, R.color.nav_pill_fill)
        val rawPillStroke = resolveAttrColor(R.attr.colorNavPillStroke, R.color.nav_pill_stroke)
        activeItemColor = resolveAttrColor(R.attr.colorNavItemActive, R.color.nav_item_active)
        pillFillColor = ColorUtils.setAlphaComponent(activeItemColor, Color.alpha(rawPillFill))
        pillStrokeColor = ColorUtils.setAlphaComponent(activeItemColor, Color.alpha(rawPillStroke))
        inactiveItemColor = resolveAttrColor(R.attr.colorNavItemInactive, R.color.nav_item_inactive)
        shadowColor = resolveAttrColor(R.attr.colorNavShadow, R.color.nav_shadow)

        val (resolvedMedium, resolvedBold) = if (isInEditMode) {
            null to null
        } else {
            resolveThemeTypefaces()
        }
        mediumTypeface = resolvedMedium
        boldTypeface = resolvedBold

        surfacePaint.color = surfaceColor
        strokePaint.color = strokeColor
        pillFillPaint.color = pillFillColor
        pillStrokePaint.color = pillStrokeColor

        elevation = resources.getDimension(R.dimen.hisn_floating_nav_elevation)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            outlineAmbientShadowColor = shadowColor
            outlineSpotShadowColor = shadowColor
        }

        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val radius = view.height / 2f
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }

        val insetInt = pillInsetPx.toInt()
        tabsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(insetInt, insetInt, insetInt, insetInt)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        addView(tabsContainer)
    }

    fun setTabs(items: List<TabItem>) {
        cancelAllAnimations()
        tabsContainer.removeAllViews()
        slots.clear()

        items.forEachIndexed { index, item ->
            val slot = buildTabSlot(index, item)
            slots.add(slot)
            tabsContainer.addView(slot.container)
        }

        currentIndex = currentIndex.coerceIn(0, (slots.size - 1).coerceAtLeast(0))
        indicatorPosition = currentIndex.toFloat()
        stretchAmount = 0f
        applyVisualProgress(indicatorPosition)
        syncLabelTypefaces(currentIndex)
        updateAccessibilitySelection()
        invalidate()
    }

    fun setOnTabSelectedListener(listener: ((index: Int, itemId: Int, isReselect: Boolean) -> Unit)?) {
        onTabSelectedListener = listener
    }

    fun selectTab(index: Int, animate: Boolean = true, notifyListener: Boolean = false) {
        if (slots.isEmpty()) return
        isDraggingPager = false
        val target = index.coerceIn(0, slots.lastIndex)
        val isReselect = (target == currentIndex)
        if (!isReselect) {
            cancelIconBouncesExcept(target)
        }
        currentIndex = target
        updateAccessibilitySelection()

        if (!animate || !areAnimationsEnabled() || !isLaidOut || isReselect) {
            pillAnimator?.cancel()
            indicatorPosition = target.toFloat()
            stretchAmount = 0f
            applyVisualProgress(indicatorPosition)
            syncLabelTypefaces(currentIndex)
            invalidate()
        } else {
            syncLabelTypefaces(currentIndex)
            animateIndicatorTo(target)
        }

        if (notifyListener) {
            onTabSelectedListener?.invoke(target, slots[target].item.id, isReselect)
        }
    }

    /**
     * Synchronizes the sliding glass capsule 1:1 with interactive ViewPager2 horizontal swipes.
     */
    fun onPagerScrolled(position: Int, positionOffset: Float) {
        if (slots.isEmpty() || !isDraggingPager || pillAnimator?.isRunning == true) return
        val clamped = (position + positionOffset).coerceIn(0f, slots.lastIndex.toFloat())
        indicatorPosition = clamped
        stretchAmount = sin(positionOffset * Math.PI).toFloat().coerceIn(0f, 1f) * 0.55f
        applyVisualProgress(indicatorPosition)
        invalidate()
    }

    fun onPagerScrollStateChanged(state: Int) {
        when (state) {
            ViewPager2.SCROLL_STATE_DRAGGING -> {
                isDraggingPager = true
                pillAnimator?.cancel()
                cancelIconBouncesExcept(-1)
            }
            ViewPager2.SCROLL_STATE_IDLE -> {
                val wasDragging = isDraggingPager
                isDraggingPager = false
                syncLabelTypefaces(currentIndex)
                if (wasDragging && pillAnimator?.isRunning != true && abs(indicatorPosition - currentIndex.toFloat()) > 0.001f) {
                    animateIndicatorTo(currentIndex)
                } else if (pillAnimator?.isRunning != true) {
                    stretchAmount = 0f
                    invalidate()
                }
            }
        }
    }

    /**
     * Called from ViewPager2.OnPageChangeCallback.onPageSelected.
     * Avoids starting a competing pill animation while an interactive swipe drag/fling is active.
     */
    fun onPageSelectedFromPager(position: Int) {
        if (slots.isEmpty()) return
        val target = position.coerceIn(0, slots.lastIndex)
        if (isDraggingPager) {
            currentIndex = target
            updateAccessibilitySelection()
        } else if (target != currentIndex) {
            selectTab(target, animate = true, notifyListener = false)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTabSlot(index: Int, item: TabItem): TabSlot {
        val labelText = context.getString(item.labelRes)

        val iconOutlined = ImageView(context).apply {
            layoutParams = LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(item.outlinedIconRes)
            imageTintList = ColorStateList.valueOf(inactiveItemColor)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val iconFilled = ImageView(context).apply {
            layoutParams = LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(item.filledIconRes)
            imageTintList = ColorStateList.valueOf(activeItemColor)
            alpha = 0f
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val iconFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(iconSizePx, iconSizePx)
            clipChildren = false
            addView(iconOutlined)
            addView(iconFilled)
        }

        val labelView = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2.5f * density).toInt()
            }
            text = labelText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this,
                8,
                11,
                1,
                TypedValue.COMPLEX_UNIT_SP
            )
            typeface = mediumTypeface
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextColor(inactiveItemColor)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val tabContainer = LinearLayout(context).apply {
            id = item.id
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            foreground = ContextCompat.getDrawable(context, R.drawable.bg_nav_tab_focus_ring)
            contentDescription = labelText
            minimumWidth = (48 * density).toInt()
            minimumHeight = (48 * density).toInt()
            setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                1f
            )
            addView(iconFrame)
            addView(labelView)
        }

        ViewCompat.setAccessibilityDelegate(tabContainer, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfoCompat
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.isSelected = (index == currentIndex)
                info.roleDescription = context.getString(R.string.nav_tab_role_description)
            }
        })

        tabContainer.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (areAnimationsEnabled()) {
                        view.animate().cancel()
                        view.animate()
                            .scaleX(0.92f)
                            .scaleY(0.92f)
                            .setDuration(90L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().cancel()
                    if (areAnimationsEnabled()) {
                        view.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(180L)
                            .setInterpolator(OvershootInterpolator(1.2f))
                            .start()
                    } else {
                        view.scaleX = 1f
                        view.scaleY = 1f
                    }
                }
            }
            false
        }

        tabContainer.setOnClickListener {
            val isReselect = (index == currentIndex)
            selectTab(index, animate = true, notifyListener = true)
            if (!isReselect) {
                HisnHaptics.toggle(this)
                animateIconBounce(index, iconFrame)
            }
        }

        return TabSlot(
            item = item,
            container = tabContainer,
            iconFrame = iconFrame,
            iconOutlined = iconOutlined,
            iconFilled = iconFilled,
            label = labelView
        )
    }

    private fun animateIndicatorTo(targetIndex: Int) {
        pillAnimator?.cancel()
        val start = indicatorPosition
        val end = targetIndex.toFloat()
        val distance = abs(end - start).coerceAtLeast(1f)
        val durationMs = (240L + ((distance - 1f) * 35L).toLong()).coerceAtMost(330L)

        pillAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = OvershootInterpolator(0.55f)
            addUpdateListener { anim ->
                val t = anim.animatedValue as? Float ?: return@addUpdateListener
                val rawFraction = anim.animatedFraction
                indicatorPosition = (start + (end - start) * t)
                    .coerceIn(-0.15f, slots.lastIndex + 0.15f)
                stretchAmount = sin(rawFraction * Math.PI).toFloat().coerceIn(0f, 1f)
                applyVisualProgress(indicatorPosition.coerceIn(0f, slots.lastIndex.toFloat()))
                invalidate()
            }
            start()
        }
    }

    private var bouncingTabIndex: Int = -1

    private fun cancelIconBouncesExcept(keepIndex: Int) {
        slots.forEachIndexed { idx, slot ->
            if (idx != keepIndex) {
                slot.iconFrame.animate().cancel()
                if (bouncingTabIndex == idx) {
                    bouncingTabIndex = -1
                }
            }
        }
    }

    private fun cancelAllAnimations() {
        pillAnimator?.cancel()
        pillAnimator = null
        bouncingTabIndex = -1
        slots.forEach {
            it.iconFrame.animate().cancel()
            it.container.animate().cancel()
        }
    }

    private fun animateIconBounce(targetIndex: Int, iconFrame: View) {
        if (!areAnimationsEnabled()) return
        cancelIconBouncesExcept(targetIndex)
        bouncingTabIndex = targetIndex
        iconFrame.animate().cancel()
        iconFrame.animate()
            .scaleX(1.14f)
            .scaleY(1.14f)
            .setDuration(110L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isAttachedToWindow || currentIndex != targetIndex) {
                    if (bouncingTabIndex == targetIndex) bouncingTabIndex = -1
                    return@withEndAction
                }
                iconFrame.animate()
                    .scaleX(1.06f)
                    .scaleY(1.06f)
                    .setDuration(160L)
                    .setInterpolator(OvershootInterpolator(1.1f))
                    .withEndAction {
                        if (bouncingTabIndex == targetIndex) bouncingTabIndex = -1
                    }
                    .start()
            }
            .start()
    }

    private fun applyVisualProgress(position: Float) {
        slots.forEachIndexed { idx, slot ->
            val weight = (1f - abs(position - idx)).coerceIn(0f, 1f)
            val weightChanged = abs(weight - slot.lastWeight) >= 0.001f
            if (!weightChanged && idx == bouncingTabIndex) return@forEachIndexed
            if (weightChanged) {
                slot.lastWeight = weight
                val tint = ColorUtils.blendARGB(inactiveItemColor, activeItemColor, weight)
                slot.iconOutlined.alpha = 1f - weight
                slot.iconFilled.alpha = weight
                slot.label.setTextColor(tint)
            }

            if (idx != bouncingTabIndex) {
                val baseScale = 1f + 0.06f * weight
                slot.iconFrame.scaleX = baseScale
                slot.iconFrame.scaleY = baseScale
            }
        }
    }

    private fun syncLabelTypefaces(activeIndex: Int) {
        slots.forEachIndexed { idx, slot ->
            val targetTypeface = if (idx == activeIndex) boldTypeface else mediumTypeface
            if (slot.label.typeface !== targetTypeface) {
                slot.label.typeface = targetTypeface
            }
        }
    }

    private fun updateAccessibilitySelection() {
        slots.forEachIndexed { idx, slot ->
            slot.container.isSelected = (idx == currentIndex)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        outerRect.set(0f, 0f, w.toFloat(), h.toFloat())
        val halfStroke = strokeWidthPx / 2f
        strokeRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)

        // Subtle frosted-glass top specular sheen (top 36% fades smoothly to transparent)
        sheenPaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            h * 0.36f,
            highlightColor,
            ColorUtils.setAlphaComponent(highlightColor, 0),
            Shader.TileMode.CLAMP
        )
        invalidateOutline()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val outerRadius = h / 2f

        // 1. Frosted glass outer capsule base
        canvas.drawRoundRect(outerRect, outerRadius, outerRadius, surfacePaint)

        // 2. Delicate top specular glass reflection
        canvas.drawRoundRect(outerRect, outerRadius, outerRadius, sheenPaint)

        // 3. Sliding concentric inner glass pill wrapping active icon + label
        if (slots.isNotEmpty()) {
            drawSlidingActivePill(canvas, h)
        }

        // 4. Crisp outer glass hairline rim
        canvas.drawRoundRect(strokeRect, outerRadius - strokeWidthPx / 2f, outerRadius - strokeWidthPx / 2f, strokePaint)
    }

    private fun drawSlidingActivePill(canvas: Canvas, totalHeight: Float) {
        val maxIdx = slots.lastIndex
        val clampedPos = indicatorPosition.coerceIn(0f, maxIdx.toFloat())
        val low = floor(clampedPos).toInt().coerceIn(0, maxIdx)
        val high = ceil(clampedPos).toInt().coerceIn(0, maxIdx)
        val fraction = clampedPos - low

        val childLow = slots[low].container
        val childHigh = slots[high].container
        if (childLow.width <= 0) return

        val offsetX = tabsContainer.left.toFloat()
        val lowLeft = offsetX + childLow.left
        val lowRight = offsetX + childLow.right
        val highLeft = offsetX + childHigh.left
        val highRight = offsetX + childHigh.right

        // Interpolate actual laid-out child bounds (automatically RTL & LTR safe!)
        var left = lowLeft + (highLeft - lowLeft) * fraction
        var right = lowRight + (highRight - lowRight) * fraction

        // Allow subtle spring overshoot beyond edge without escaping outer capsule
        val overshootDelta = indicatorPosition - clampedPos
        if (abs(overshootDelta) > 0.0001f) {
            val slotWidth = (lowRight - lowLeft).coerceAtLeast(1f)
            val isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
            val shift = overshootDelta * slotWidth * (if (isRtl) -0.25f else 0.25f)
            left += shift
            right += shift
        }

        // Liquid-glass gentle horizontal stretch while gliding
        val baseWidth = (right - left).coerceAtLeast(1f)
        val extraHalfWidth = baseWidth * 0.045f * stretchAmount
        left = (left - extraHalfWidth).coerceAtLeast(pillInsetPx)
        right = (right + extraHalfWidth).coerceAtMost(width - pillInsetPx)

        val top = pillInsetPx
        val bottom = totalHeight - pillInsetPx
        val pillRadius = ((bottom - top) / 2f).coerceAtLeast(0f)

        pillRect.set(left, top, right, bottom)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillFillPaint)

        val halfStroke = strokeWidthPx / 2f
        pillRect.inset(halfStroke, halfStroke)
        canvas.drawRoundRect(pillRect, (pillRadius - halfStroke).coerceAtLeast(0f), (pillRadius - halfStroke).coerceAtLeast(0f), pillStrokePaint)
    }

    override fun onDetachedFromWindow() {
        cancelAllAnimations()
        super.onDetachedFromWindow()
    }

    private fun areAnimationsEnabled(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled()
        } else {
            true
        }
    }

    private fun resolveAttrColor(attrRes: Int, fallbackColorRes: Int): Int {
        val fallback = ContextCompat.getColor(context, fallbackColorRes)
        return MaterialColors.getColor(context, attrRes, fallback)
    }

    private fun resolveThemeTypefaces(): Pair<Typeface?, Typeface?> {
        val tv = TypedValue()
        val fontRes = if (context.theme.resolveAttribute(R.attr.hisnFontFamily, tv, true) && tv.resourceId != 0) {
            tv.resourceId
        } else {
            R.font.hisn_font_primary
        }
        val (mediumRes, boldRes) = when (fontRes) {
            R.font.hisn_font_cairo -> R.font.cairo_regular to R.font.cairo_bold
            R.font.hisn_font_ibm_plex -> R.font.ibm_plex_arabic_regular to R.font.ibm_plex_arabic_bold
            R.font.hisn_font_amiri -> R.font.amiri_regular to R.font.amiri_bold
            else -> R.font.tajawal_medium to R.font.tajawal_bold
        }
        val medium = runCatching { ResourcesCompat.getFont(context, mediumRes) }.getOrNull()
        val bold = runCatching { ResourcesCompat.getFont(context, boldRes) }.getOrNull()
            ?: medium?.let { Typeface.create(it, Typeface.BOLD) }
        return medium to bold
    }
}
