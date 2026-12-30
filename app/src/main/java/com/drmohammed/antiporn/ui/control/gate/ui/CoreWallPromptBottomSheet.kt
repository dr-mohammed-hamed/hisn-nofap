package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.RadioGroup
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetCoreWallPromptBinding
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec.CoreWallConflictPolicy
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import com.google.android.material.radiobutton.MaterialRadioButton

/**
 * Material 3 XML bottom sheet prompting the user to apply a chosen key
 * to Hisn's Core Protection Wall, with key selection and conflict policy
 * options when applicable.
 */
class CoreWallPromptBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetCoreWallPromptBinding? = null
    private val binding get() = _binding ?: error("View binding accessed outside lifecycle")

    private val requestKey: String
        get() = arguments?.getString(ARG_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY

    private val isFromSetup: Boolean
        get() = arguments?.getBoolean(ARG_IS_FROM_SETUP, true) ?: true

    private val totalTargets: Int
        get() = arguments?.getInt(ARG_TOTAL_TARGETS, 0) ?: 0

    private val alreadyLockedCount: Int
        get() = arguments?.getInt(ARG_ALREADY_LOCKED_COUNT, 0) ?: 0

    private val unlockedCount: Int
        get() = arguments?.getInt(ARG_UNLOCKED_COUNT, 0) ?: 0

    private val anyOneEscalationCounts: IntArray
        get() = arguments?.getIntArray(ARG_ESCALATION_COUNTS) ?: IntArray(0)

    private val availableKeys: List<SelfControlLockType>
        get() {
            val raw = arguments?.getStringArrayList(ARG_AVAILABLE_KEYS).orEmpty()
            val parsed = raw.mapNotNull { SelfControlLockType.fromKey(it) }
            if (parsed.isNotEmpty()) return parsed
            return listOfNotNull(SelfControlLockType.fromKey(arguments?.getString(ARG_LOCK_TYPE_KEY)))
        }

    private var selectedLockTypeKey: String = ""
    private var initialLockTypeKey: String = ""
    private var selectedConflictPolicy: CoreWallConflictPolicy = CoreWallConflictPolicy.SKIP_ALREADY_LOCKED
    private val keyRadioIds = linkedMapOf<Int, String>()
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetCoreWallPromptBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(binding.root, includeIme = false)

        val keys = availableKeys
        val defaultKey = arguments?.getString(ARG_LOCK_TYPE_KEY).orEmpty()
            .ifBlank { keys.firstOrNull()?.storageKey.orEmpty() }
        initialLockTypeKey = defaultKey
        selectedLockTypeKey = savedInstanceState?.getString(STATE_SELECTED_LOCK_TYPE_KEY)
            ?.takeIf { key -> keys.any { it.storageKey == key } }
            ?: defaultKey
        selectedConflictPolicy = CoreWallConflictPolicy.fromKey(
            savedInstanceState?.getString(STATE_SELECTED_CONFLICT_POLICY_KEY)
        )

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = {
                selectedLockTypeKey != initialLockTypeKey ||
                    selectedConflictPolicy != CoreWallConflictPolicy.SKIP_ALREADY_LOCKED
            }
        ).also { it.attach() }

        val titleRes = if (isFromSetup) {
            R.string.vault_core_wall_prompt_title
        } else {
            R.string.vault_core_wall_prompt_title_banner
        }
        val titleText = getString(titleRes)
        binding.tvCoreWallPromptTitle.text = titleText
        ViewCompat.setAccessibilityPaneTitle(view, titleText)

        bindKeySection(keys)
        bindConflictPolicySection()
        updateEscalationNoteVisibility()

        binding.btnCoreWallPromptConfirm.setOnClickListener {
            parentFragmentManager.setFragmentResult(
                requestKey,
                Bundle().apply {
                    putBoolean(RESULT_CONFIRMED, true)
                    putString(RESULT_LOCK_TYPE_KEY, selectedLockTypeKey)
                    putString(RESULT_CONFLICT_POLICY, selectedConflictPolicy.storageKey)
                }
            )
            dismissGuard?.markCompletedAndDismiss()
        }
        binding.btnCoreWallPromptLater.setOnClickListener {
            dismissGuard?.requestClose()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_LOCK_TYPE_KEY, selectedLockTypeKey)
        outState.putString(STATE_SELECTED_CONFLICT_POLICY_KEY, selectedConflictPolicy.storageKey)
    }

    private fun bindKeySection(keys: List<SelfControlLockType>) {
        if (keys.size == 1) {
            val singleKey = keys.first()
            selectedLockTypeKey = singleKey.storageKey
            binding.cardSingleSelectedKey.isVisible = true
            binding.cardKeyPickerSection.isVisible = false
            binding.ivSingleSelectedKeyIcon.setImageResource(
                LockTargetLabelResolver.resolveLockTypeIconRes(singleKey)
            )
            binding.tvSingleSelectedKeyLabel.text = getString(
                R.string.vault_core_wall_selected_key_label,
                LockTargetLabelResolver.resolveLockTypeName(requireContext(), singleKey)
            )
            return
        }

        if (keys.size >= 2) {
            binding.cardSingleSelectedKey.isVisible = false
            binding.cardKeyPickerSection.isVisible = true
            binding.rgCoreWallKeys.setOnCheckedChangeListener(null)
            binding.rgCoreWallKeys.removeAllViews()
            keyRadioIds.clear()

            val padStartPx = (8 * resources.displayMetrics.density).toInt()
            val minHeightPx = (48 * resources.displayMetrics.density).toInt()
            var preselectedId = View.NO_ID

            keys.forEach { lockType ->
                val btn = MaterialRadioButton(requireContext()).apply {
                    id = View.generateViewId()
                    text = LockTargetLabelResolver.resolveLockTypeName(requireContext(), lockType)
                    TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodyMedium)
                    setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
                    minHeight = minHeightPx
                    setPaddingRelative(padStartPx, 0, 0, 0)
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                    layoutDirection = View.LAYOUT_DIRECTION_LOCALE
                    layoutParams = RadioGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                keyRadioIds[btn.id] = lockType.storageKey
                if (lockType.storageKey == selectedLockTypeKey) {
                    preselectedId = btn.id
                }
                binding.rgCoreWallKeys.addView(btn)
            }

            if (preselectedId != View.NO_ID) {
                binding.rgCoreWallKeys.check(preselectedId)
            } else {
                keyRadioIds.entries.firstOrNull()?.let { (id, key) ->
                    selectedLockTypeKey = key
                    binding.rgCoreWallKeys.check(id)
                }
            }

            binding.rgCoreWallKeys.setOnCheckedChangeListener { _, checkedId ->
                keyRadioIds[checkedId]?.let { key ->
                    selectedLockTypeKey = key
                    updateEscalationNoteVisibility()
                    dismissGuard?.syncState()
                }
            }
            return
        }

        binding.cardSingleSelectedKey.isVisible = false
        binding.cardKeyPickerSection.isVisible = false
    }

    private fun bindConflictPolicySection() {
        if (alreadyLockedCount <= 0) {
            binding.cardConflictPolicySection.isVisible = false
            return
        }
        binding.cardConflictPolicySection.isVisible = true
        binding.tvCoreWallConflictsHeader.text = getString(
            R.string.vault_core_wall_conflicts_header,
            alreadyLockedCount,
            totalTargets
        )
        binding.rbPolicySkipAlreadyLocked.text = getString(
            R.string.vault_core_wall_policy_skip,
            unlockedCount
        )

        binding.rgCoreWallConflictPolicy.setOnCheckedChangeListener(null)
        val checkedId = if (selectedConflictPolicy == CoreWallConflictPolicy.COMBINE_ALL_REQUIRED) {
            R.id.rbPolicyCombineAllRequired
        } else {
            R.id.rbPolicySkipAlreadyLocked
        }
        binding.rgCoreWallConflictPolicy.check(checkedId)
        binding.rgCoreWallConflictPolicy.setOnCheckedChangeListener { _, id ->
            selectedConflictPolicy = if (id == R.id.rbPolicyCombineAllRequired) {
                CoreWallConflictPolicy.COMBINE_ALL_REQUIRED
            } else {
                CoreWallConflictPolicy.SKIP_ALREADY_LOCKED
            }
            updateEscalationNoteVisibility()
            dismissGuard?.syncState()
        }
    }

    private fun updateEscalationNoteVisibility() {
        val showNote = alreadyLockedCount > 0 &&
            selectedConflictPolicy == CoreWallConflictPolicy.COMBINE_ALL_REQUIRED &&
            escalationCountFor(selectedLockTypeKey) > 0
        binding.tvCoreWallEscalationNote.isVisible = showNote
    }

    private fun escalationCountFor(storageKey: String): Int {
        val idx = availableKeys.indexOfFirst { it.storageKey == storageKey }
        return if (idx >= 0) anyOneEscalationCounts.getOrNull(idx) ?: 0 else 0
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        keyRadioIds.clear()
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "CoreWallPromptBottomSheet"
        const val DEFAULT_REQUEST_KEY = "req_core_wall_prompt"
        const val RESULT_CONFIRMED = "result_core_wall_confirmed"
        const val RESULT_LOCK_TYPE_KEY = "result_core_wall_lock_type_key"
        const val RESULT_CONFLICT_POLICY = "result_core_wall_conflict_policy"

        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val ARG_LOCK_TYPE_KEY = "arg_lock_type_key"
        private const val ARG_AVAILABLE_KEYS = "arg_available_keys"
        private const val ARG_IS_FROM_SETUP = "arg_is_from_setup"
        private const val ARG_TOTAL_TARGETS = "arg_total_targets"
        private const val ARG_ALREADY_LOCKED_COUNT = "arg_already_locked_count"
        private const val ARG_UNLOCKED_COUNT = "arg_unlocked_count"
        private const val ARG_ESCALATION_COUNTS = "arg_escalation_counts"

        private const val STATE_SELECTED_LOCK_TYPE_KEY = "state_selected_lock_type_key"
        private const val STATE_SELECTED_CONFLICT_POLICY_KEY = "state_selected_conflict_policy_key"

        fun newInstance(
            lockType: SelfControlLockType,
            requestKey: String = DEFAULT_REQUEST_KEY,
            availableKeys: List<SelfControlLockType> = listOf(lockType),
            isFromSetup: Boolean = true,
            totalTargets: Int = 0,
            alreadyLockedCount: Int = 0,
            unlockedCount: Int = 0,
            anyOneEscalationCounts: IntArray = IntArray(availableKeys.size)
        ): CoreWallPromptBottomSheet = CoreWallPromptBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_LOCK_TYPE_KEY, lockType.storageKey)
                putString(ARG_REQUEST_KEY, requestKey)
                putStringArrayList(
                    ARG_AVAILABLE_KEYS,
                    ArrayList(availableKeys.map { it.storageKey })
                )
                putBoolean(ARG_IS_FROM_SETUP, isFromSetup)
                putInt(ARG_TOTAL_TARGETS, totalTargets)
                putInt(ARG_ALREADY_LOCKED_COUNT, alreadyLockedCount)
                putInt(ARG_UNLOCKED_COUNT, unlockedCount)
                putIntArray(ARG_ESCALATION_COUNTS, anyOneEscalationCounts)
            }
        }
    }
}
