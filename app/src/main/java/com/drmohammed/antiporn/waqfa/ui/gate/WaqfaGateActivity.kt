package com.drmohammed.antiporn.waqfa.ui.gate

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWaqfaGateBinding
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.waqfa.engine.WaqfaReactionExecutor
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * شاشة الاعتراض الإجبارية لنظام «وَقْفَة» (Waqfa Mindful Intervention Gate).
 * صارمة وغير قابلة للتجاوز (Strict Non-Bypassable):
 * - زر الرجوع أو الإيماءات يخرج المستخدم فوراً إلى شاشة الهاتف الرئيسية (Home Screen).
 * - لا يمكن الدخول إلى التطبيق المستهدف إلا بإتمام بوابة الوعي وتحديد النية والمدة.
 */
class WaqfaGateActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWaqfaGateBinding
    private val viewModel: WaqfaGateViewModel by viewModel()

    private var targetPackageName: String = ""
    private var appName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWaqfaGateBinding.inflate(layoutInflater)
        setContentView(binding.root)

        targetPackageName = intent.getStringExtra(EXTRA_PACKAGE_NAME) ?: ""
        appName = intent.getStringExtra(EXTRA_APP_NAME) ?: targetPackageName

        if (targetPackageName.isBlank()) {
            WaqfaReactionExecutor.kickToHomeScreen(this)
            finish()
            return
        }

        setupAntiBypassBackGuard()
        setupFragmentResultListeners()
        setupViews()
        observeUiState()

        viewModel.init(targetPackageName, appName, forceReset = false)
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_CUSTOM_DURATION, this) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val mins = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (mins != null && mins in 1..180) {
                    viewModel.setCustomDuration(mins)
                }
            } else if (bundle.getBoolean(TextInputDialogFragment.RESULT_CANCELLED, false)) {
                if (viewModel.uiState.value.customDurationMinutes == null) {
                    lastRenderedDurationSignature = ""
                    renderUi(viewModel.uiState.value)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val newPkg = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        val newApp = intent.getStringExtra(EXTRA_APP_NAME).takeUnless { it.isNullOrBlank() } ?: newPkg

        if (newPkg.isBlank()) {
            WaqfaReactionExecutor.kickToHomeScreen(this)
            finish()
            return
        }

        targetPackageName = newPkg
        appName = newApp
        binding.tvTargetApp.text = getString(R.string.waqfa_attempting_open, appName)
        viewModel.init(newPkg, newApp, forceReset = true)
    }

    private fun setupAntiBypassBackGuard() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // إرجاع فوري للشاشة الرئيسية لمنع تسرب أي رؤية أو تفاعل مع التطبيق المستهدف
                WaqfaReactionExecutor.kickToHomeScreen(this@WaqfaGateActivity)
                finish()
            }
        })
    }

    private fun setupViews() {
        binding.tvTargetApp.text = getString(R.string.waqfa_attempting_open, appName)

        binding.btnRetreatHome.setOnClickListener {
            WaqfaReactionExecutor.kickToHomeScreen(this)
            finish()
        }

        binding.btnIntentPurposeful.setOnClickListener {
            viewModel.setIntentType(WaqfaIntentType.PURPOSEFUL)
        }

        binding.btnIntentEscapism.setOnClickListener {
            viewModel.setIntentType(WaqfaIntentType.ESCAPISM)
        }

        binding.etReason.doAfterTextChanged {
            viewModel.setReasonText(it?.toString().orEmpty())
        }

        binding.btnStartSession.setOnClickListener {
            viewModel.submitSession {
                if (isFinishing || isDestroyed) return@submitSession
                // عند نجاح تفعيل الجلسة، نغلق النافذة ليدخل المستخدم للتطبيق المعتمد
                finish()
            }
        }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    renderUi(state)
                }
            }
        }
    }

    private var lastRenderedDurationSignature = ""

    private fun renderUi(state: WaqfaGateUiState) {
        if (state.isSessionStarted && !isFinishing && !isDestroyed) {
            finish()
            return
        }
        // 1. تلوين أزرار النية وفقاً لمعايير Material 3 الدلالية والوضع الفاتح/الداكن
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val primaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorPrimaryContainer)
        val onPrimaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnPrimaryContainer)
        val secondaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSecondaryContainer)
        val onSecondaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSecondaryContainer)
        val surfaceContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val defaultBorder = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val onSurfaceColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurface)
        val onSurfaceVariant = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)

        if (state.intentType == WaqfaIntentType.PURPOSEFUL) {
            binding.btnIntentPurposeful.strokeColor = ColorStateList.valueOf(primaryColor)
            binding.btnIntentPurposeful.strokeWidth = 3
            binding.btnIntentPurposeful.backgroundTintList = ColorStateList.valueOf(primaryContainer)
            binding.btnIntentPurposeful.setTextColor(onPrimaryContainer)

            binding.btnIntentEscapism.strokeColor = ColorStateList.valueOf(defaultBorder)
            binding.btnIntentEscapism.strokeWidth = 1
            binding.btnIntentEscapism.backgroundTintList = ColorStateList.valueOf(surfaceContainer)
            binding.btnIntentEscapism.setTextColor(onSurfaceVariant)
            binding.tvReflectionPrompt.visibility = View.GONE
        } else {
            binding.btnIntentEscapism.strokeColor = ColorStateList.valueOf(primaryColor)
            binding.btnIntentEscapism.strokeWidth = 3
            binding.btnIntentEscapism.backgroundTintList = ColorStateList.valueOf(secondaryContainer)
            binding.btnIntentEscapism.setTextColor(onSecondaryContainer)

            binding.btnIntentPurposeful.strokeColor = ColorStateList.valueOf(defaultBorder)
            binding.btnIntentPurposeful.strokeWidth = 1
            binding.btnIntentPurposeful.backgroundTintList = ColorStateList.valueOf(surfaceContainer)
            binding.btnIntentPurposeful.setTextColor(onSurfaceVariant)
            binding.tvReflectionPrompt.visibility = View.VISIBLE
        }

        // 2. تحديث خطأ حقل السبب
        binding.tilReason.error = state.reasonError

        // 3. بناء وتحديث شرائح المدد السريعة والمخصصة والمفتوحة بكفاءة
        val durationSignature = "${state.availableDurations.joinToString(",")}_${state.allowCustomDuration}_${state.allowOpenSession}_${state.selectedDurationMinutes}_${state.isOpenSession}_${state.customDurationMinutes}"
        if (durationSignature != lastRenderedDurationSignature) {
            lastRenderedDurationSignature = durationSignature
            renderDurationChips(state, primaryColor, primaryContainer, onPrimaryContainer, surfaceContainer, defaultBorder, onSurfaceColor)
        }

        // 4. حالة زر المتابعة
        binding.btnStartSession.isEnabled = !state.isSubmitting

        // 5. إظهار تلميح الحصة اليومية المتبقية (الوقت المتاح للتطبيق) إن وُجد
        val limitMin = state.dailyLimitMinutes
        val remMin = state.dailyRemainingMinutes
        if (limitMin != null && remMin != null) {
            binding.tvDailyTimerHint.visibility = View.VISIBLE
            if (remMin <= 0) {
                binding.tvDailyTimerHint.text = getString(R.string.waqfa_daily_timer_exhausted_hint, limitMin)
                binding.tvDailyTimerHint.setBackgroundResource(R.drawable.bg_shield_status_badge_red)
                binding.tvDailyTimerHint.setTextColor(ContextCompat.getColor(this, R.color.status_red))
            } else {
                binding.tvDailyTimerHint.text = getString(R.string.waqfa_daily_timer_remaining_hint, remMin, limitMin)
                binding.tvDailyTimerHint.setBackgroundResource(R.drawable.bg_app_badge_amber)
                binding.tvDailyTimerHint.setTextColor(ContextCompat.getColor(this, R.color.shield_amber_calm))
            }
        } else {
            binding.tvDailyTimerHint.visibility = View.GONE
        }
    }

    private fun renderDurationChips(
        state: WaqfaGateUiState,
        primaryColor: Int,
        primaryContainer: Int,
        onPrimaryContainer: Int,
        surfaceContainer: Int,
        defaultBorder: Int,
        onSurfaceColor: Int
    ) {
        binding.cgDurations.isSingleSelection = true
        binding.cgDurations.removeAllViews()

        // 1. الشرائح السريعة المحددة في الإعدادات
        for (duration in state.availableDurations) {
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = getString(R.string.waqfa_minutes_format, duration)
                isCheckable = true
                isChecked = (!state.isOpenSession && state.customDurationMinutes == null && duration == state.selectedDurationMinutes)
                setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(onPrimaryContainer, onSurfaceColor)
                    )
                )
                chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(primaryContainer, surfaceContainer)
                )
                chipStrokeColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(primaryColor, defaultBorder)
                )
                chipStrokeWidth = 2f
                setOnClickListener {
                    viewModel.setDurationMinutes(duration)
                }
            }
            binding.cgDurations.addView(chip)
        }

        // 2. شريحة الوقت المخصص اليدوي (إذا كان مسموحاً)
        if (state.allowCustomDuration) {
            val customText = if (state.customDurationMinutes != null) {
                getString(R.string.waqfa_chip_custom_format, state.customDurationMinutes)
            } else {
                getString(R.string.waqfa_chip_custom)
            }
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = customText
                isCheckable = (state.customDurationMinutes != null)
                isChecked = (state.customDurationMinutes != null && !state.isOpenSession)
                setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(onPrimaryContainer, onSurfaceColor)
                    )
                )
                chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(primaryContainer, surfaceContainer)
                )
                chipStrokeColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(primaryColor, defaultBorder)
                )
                chipStrokeWidth = 2f
                setOnClickListener {
                    showCustomDurationDialog()
                }
            }
            binding.cgDurations.addView(chip)
        }

        // 3. شريحة الوقت المفتوح (إذا كان مسموحاً)
        if (state.allowOpenSession) {
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = getString(R.string.waqfa_chip_open)
                isCheckable = true
                isChecked = state.isOpenSession
                setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(onPrimaryContainer, onSurfaceColor)
                    )
                )
                chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(primaryContainer, surfaceContainer)
                )
                chipStrokeColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(primaryColor, defaultBorder)
                )
                chipStrokeWidth = 2f
                setOnClickListener {
                    viewModel.setOpenSession()
                }
            }
            binding.cgDurations.addView(chip)
        }
    }

    private fun showCustomDurationDialog() {
        val currentMins = viewModel.uiState.value.customDurationMinutes
        supportFragmentManager.showSafely(TAG_CUSTOM_DURATION) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_CUSTOM_DURATION,
                titleRes = R.string.waqfa_dialog_custom_duration_title,
                hintRes = R.string.waqfa_dialog_custom_duration_hint,
                initialText = currentMins?.toString().orEmpty(),
                positiveRes = R.string.waqfa_btn_set,
                negativeRes = R.string.waqfa_btn_cancel,
                inputType = InputType.TYPE_CLASS_NUMBER,
                singleLine = true,
                validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_180
            )
        }
    }

    companion object {
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_APP_NAME = "extra_app_name"
        private const val REQ_CUSTOM_DURATION = "req_waqfa_custom_duration"
        private const val TAG_CUSTOM_DURATION = "tag_waqfa_custom_duration"
    }
}
