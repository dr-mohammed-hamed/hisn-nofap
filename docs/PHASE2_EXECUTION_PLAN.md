> **ARCHIVED (Historical UX V2 Record):** Superseded as of commit `841f1ba4` by [`docs/DESIGN_SYSTEM.md`](./DESIGN_SYSTEM.md) (v2.0 — Single Source of Truth). Do not treat this file as the active UI or terminology specification.

# Hisn Android UX V2 — Phase 2 Execution Plan

**Target Repository:** `dr-mohammed-hamed/hisn-nofap`
**Target Branch:** `main` (commit directly on `main` in clean sequential checkpoints — **DO NOT create a feature branch**)
**Baseline Commit:** `628b11d38ffcc954431b92f69a6552d819c642d7` (Phase 1 merged and verified)
**Authoritative Contracts (Read First):**

1. `docs/UX_V2_CONTRACT.md` (v1.1) — IA, Save Model, Lock Pill Visibility, Anti-Truncation, and Curiosity Footgun Matrix.
2. `docs/DESIGN_SYSTEM.md` — Semantic tokens (`?attr/color*`), typography (`@style/TextAppearance.Hisn.*`), RTL-safe spacing (`Start`/`End`), and `HisnFeedback`.

---

## Section 0 — Mandatory Agent Execution Rules

Read and obey every rule below before touching a single file.

### 0.1 Git & Checkpoint Workflow (Direct on `main`)

1. **Work directly on `main`.** Do **NOT** run `git checkout -b ...` or create any side branch.
2. Verify clean baseline before starting:

   ```bash
   git status --short && git rev-parse --short HEAD
   ```

   Expected `HEAD`: `628b11d3` (or newer on `main` after docs commit).
3. Commit sequentially at the end of each sub-phase (`Phase A`, `Phase B`, `Phase C`) only after that sub-phase's verification commands pass with zero errors:
   * After **Phase A**: `feat(ux-v2): phase 2A - self-control 4-group hub, off-main summaries and approvals polish`
   * After **Phase B**: `feat(ux-v2): phase 2B - app control instant-save, cooldown link and new-install freeze UX`
   * After **Phase C**: `feat(ux-v2): phase 2C - fortresses, curfew, ai shield, word shield and waqfa UX v2`
4. Keep commits atomic and clean so a reviewer can audit each commit directly on `main`.

### 0.2 Hard Design System Gates (Zero Matches Required)

Every modified XML and Kotlin file MUST pass all four `rg` checks with **0 matches**:

```bash
# Gate 1: No hardcoded hex colors in layouts
rg '#[0-9A-Fa-f]{6,8}' app/src/main/res/layout app/src/main/res/layout-land

# Gate 2: No raw hisn_palette_ references (must use semantic ?attr/... or @color/hisn_*)
rg 'hisn_palette_' app/src/main/res/layout app/src/main/res/layout-land app/src/main/java

# Gate 3: No raw textSize or @font/tajawal in layouts (must use @style/TextAppearance.Hisn.*)
rg 'android:textSize=|@font/tajawal' app/src/main/res/layout app/src/main/res/layout-land

# Gate 4: No LTR-only Left/Right attributes in layouts (must use Start/End)
rg 'android:(layout_margin|padding|drawable|layout_alignParent|layout_to)(Left|Right)' app/src/main/res/layout app/src/main/res/layout-land
```

### 0.3 Behavioral & Architectural Invariants (Non-Negotiable)

1. **No Raw `Toast` on Attached Surfaces:** Replace any touched `Toast.makeText(...)` calls inside Phase 2 Activities/Fragments/BottomSheets with `HisnFeedback.show(...)` (using the actual severity enum in `HisnFeedback.kt`).
2. **Lock Target IDs Immutable:** NEVER rename, delete, or alter any constant in `LockTargetIds.kt`, nor alter `DevicePolicyBundle` JSON field names or serialized semantics.
3. **Off-Main-Thread Hub Aggregation:** `SelfControlFragment` MUST NOT synchronously read Room/SharedPreferences/PackageManager/DataStore on the Main thread inside `onResume()` to build group status subtitles. All live status summary computation MUST run inside `SelfControlViewModel` on `Dispatchers.IO` / `Dispatchers.Default` and emit an immutable state snapshot via `StateFlow`.
4. **Anti-Truncation on Narrow Arabic Screens (360dp–390dp):** Every hub tile subtitle that shares horizontal space with an active `HisnLockPillView` MUST use `android:maxLines="2"` and `android:ellipsize="end"`, OR place the `HisnLockPillView` aligned strictly to the title row (`0dp` width with `layout_weight="1"` on the title) while the live status subtitle spans full width below it.
5. **Lock Pill Visibility Split (`UX_V2_CONTRACT.md` §1):**
   * **Hub (`SelfControlFragment`):** `hideWhenUnlocked = true` on EVERY `HisnLockPillView` — zero unlocked lock icons visible on the main hub.
   * **Sub-screens (`AppControlBottomSheet`, `CurfewSettingsActivity`, `WordShieldSettingsActivity`, `WaqfaSettingsActivity`, `FortressEditorActivity`, `AppGroupsActivity`):** `hideWhenUnlocked = false` (default) so unlocked options show the subtle `18dp` muted lock icon (`alpha = 0.45f`, icon-only) and transition to the full colored pill when locked.
6. **Save Model Split (`UX_V2_CONTRACT.md` §2):**
   * **Instant Save + Pre-Change Lock Guard:** Local mode (`!isRemote`) in `AppControlBottomSheet`, `NewInstallFreezeConfigBottomSheet`, and `AiShieldSettingsBottomSheet`.
   * **Smart Draft + Sticky Save Bar + Unsaved Back Guard + Save-Time Lock Chain (`قفل ١ من N`):** `FortressEditorActivity`, `CurfewSettingsActivity`, `WordShieldSettingsActivity`, `WaqfaSettingsActivity`, and **all `isRemote = true` surfaces** (including `AppControlBottomSheet`, `NewInstallFreezeConfigBottomSheet`, and `AiShieldSettingsBottomSheet` internal remote draft).
7. **Deferred to Phase 3 (DO NOT TOUCH IN PHASE 2):**
   * Do **NOT** modify `GuardianControlActivity` or `guardian_zero_trust_title` (`Strict Zero-Trust`) in Phase 2 (except ensuring `AiShieldSettingsBottomSheet` supports an `isRemote = true` argument contract ready for Phase 3 to wire).

---

## Phase A (P0) — String Cleanup & `SelfControlFragment` 4-Group Hub Redesign

### Task 2.1 — Legacy String Cleanup & Phase 2 String Resources

**Files to Modify:**
* `app/src/main/res/values/strings.xml`
* `app/src/main/res/values-ar/strings.xml`
* `app/src/main/res/values-en/strings.xml`

**Exact Changes:**
1. **Delete** `hidden_browser_mode_webview` and `hidden_browser_mode_custom_tabs` from all three files. Do NOT touch `guardian_zero_trust_title`.
2. **Add** all Phase 2 string keys across all three files (`values` & `values-ar` Arabic; `values-en` English):
   * **Hub Group Headers:**
     * `self_control_group_web_apps`: `"الشبكة والتطبيقات"` / `"Web & Apps"`
     * `self_control_group_time_focus`: `"الوقت والتركيز"` / `"Time & Focus"`
     * `self_control_group_smart_shields`: `"الدروع الذكية"` / `"Smart Shields"`
     * `self_control_group_system`: `"إعدادات النظام"` / `"System Settings"`
   * **Hub AI Shield Row & Live Summary Fallbacks:**
     * `self_control_tile_ai_shield_title`: `"الدرع الذكي (الذكاء الاصطناعي)"` / `"AI Visual Shield"`
     * `self_control_status_enabled`: `"مفعّل"` / `"Active"`
     * `self_control_status_disabled`: `"متوقف"` / `"Off"`
     * `self_control_summary_web_active`: `"%1$s • %2$d قاعدة"` / `"%1$s • %2$d rules"`
     * `self_control_summary_apps_counts`: `"%1$d مجمّد • %2$d محدّد وقت"` / `"%1$d frozen • %2$d timed"`
     * `self_control_summary_fortresses_counts`: `"%1$d حصون • %2$d نشط"` / `"%1$d fortresses • %2$d active"`
     * `self_control_summary_curfew_active`: `"مفعّل • %1$s – %2$s"` / `"Active • %1$s – %2$s"`
     * `self_control_summary_waqfa_active`: `"مفعّل على %1$d تطبيق"` / `"Active on %1$d apps"`
     * `self_control_summary_page_shield_active`: `"مفعّل على %1$d صفحة"` / `"Active on %1$d pages"`
     * `self_control_summary_word_shield_active`: `"%1$d كلمة محظورة"` / `"%1$d blocked words"`
     * `self_control_summary_ai_shield_active`: `"مفعّل • حساسية %1$s"` / `"Active • %1$s sensitivity"`
   * **Pending Approvals Undo/Confirm:**
     * `self_control_approval_reject_confirm_title`: `"رفض وتجميد التطبيق؟"` / `"Reject & freeze app?"`
     * `self_control_approval_reject_confirm_msg`: `"سيبقى %1$s مجمّداً ولن يُسمح بتشغيله حتى تفك تجميده من إدارة التطبيقات."` / `"%1$s will stay frozen until you unfreeze it in App Manager."`
     * `self_control_approval_rejected_feedback`: `"تم رفض %1$s وإبقاؤه مجمّداً"` / `"Rejected %1$s (kept frozen)"`
     * `action_undo`: `"تراجع"` / `"Undo"`
   * **App Management & Cooldown Link:**
     * `app_control_btn_close`: `"إغلاق"` / `"Close"`
     * `app_control_btn_apply_draft`: `"تطبيق في المسودة"` / `"Apply to Draft"`
     * `app_control_saved_instant`: `"تم حفظ التعديل"` / `"Change saved"`
     * `app_control_cooldown_quick_link`: `"مدة التهدئة بعد انتهاء الجلسة: %1$d دقيقة — تعديل"` / `"Post-session cooldown: %1$d min — Edit"`
     * `app_control_cooldown_dialog_title`: `"مدة التهدئة بعد الجلسة"` / `"Post-Session Cooldown"`
   * **New Install Freeze Config:**
     * `freeze_mode_smart_recommended_badge`: `"موصى به"` / `"Recommended"`
     * `freeze_mode_all_title_v2`: `"تجميد شامل (يجمّد كل تطبيق تثبّته)"` / `"Freeze All (freezes every app you install)"`
   * **Fortress & Curfew Unified Mode Labels & Context Picker:**
     * `restriction_mode_allow_selected_only`: `"سماح المحددة فقط"` / `"Allow selected only"`
     * `restriction_mode_block_selected_only`: `"حظر المحددة فقط"` / `"Block selected only"`
     * `fortress_picker_title_allowlist`: `"التطبيقات المسموحة في الحصن"` / `"Fortress Allowed Apps"`
     * `fortress_picker_desc_allowlist`: `"حدد التطبيقات التي يُسمح بفتحها أو اتصالها بالإنترنت أثناء تفعيل الحصن"` / `"Select apps allowed to open or access the internet while this fortress is active"`
     * `fortress_picker_desc_run_only`: `"حدد التطبيقات التي يُسمح بفتحها فقط أثناء الحصن (بدون إنترنت)"` / `"Select apps allowed to open only during the fortress (no internet)"`
     * `fortress_picker_title_blocklist`: `"التطبيقات المحظورة في الحصن"` / `"Fortress Blocked Apps"`
     * `fortress_picker_desc_blocklist`: `"اختر التطبيقات التي تريد حظر تشغيلها أثناء الحصن؛ ستعمل بقية التطبيقات بشكل طبيعي"` / `"Select apps to block during the fortress; all other apps will keep working"`
     * `fortress_strict_kiosk_warning_title`: `"تنبيه: حصن صارم بمدة طويلة أو وضع Kiosk"` / `"Warning: Strict Fortress with Kiosk or Long Duration"`
     * `fortress_strict_kiosk_warning_msg`: `"لن تتمكن من إيقاف هذا الحصن مبكراً لمدة %1$d دقيقة%2$s. تأكد من اختيار التطبيقات الضرورية قبل الحفظ."` / `"You will not be able to unlock this fortress early for %1$d minutes%2$s. Double-check your essential apps before saving."`
     * `fortress_strict_kiosk_warning_kiosk_suffix`: `" وسيتم قفل الشاشة في وضع Kiosk"` / `" and the screen will be locked in Kiosk mode"`
   * **AI Shield, Word Shield & Waqfa:**
     * `ai_shield_dev_diagnostics_header`: `"معلومات تقنية للمطورين"` / `"Technical Diagnostics (Developers)"`
     * `ai_shield_btn_save_and_send`: `"حفظ وإرسال للمكفول"` / `"Save & Send to Ward"`
     * `ai_shield_reprobe_locked_feedback`: `"الدرع الذكي مقفول — لا يمكن إعادة فحص المعالج الرسومي"` / `"AI Shield is locked — GPU re-probe is disabled"`
     * `word_shield_freeze_chip_5m`: `"5 د"` / `"5m"`
     * `word_shield_freeze_chip_15m`: `"15 د"` / `"15m"`
     * `word_shield_freeze_chip_30m`: `"30 د"` / `"30m"`
     * `word_shield_freeze_chip_1h`: `"1 س"` / `"1h"`
     * `word_shield_freeze_chip_custom`: `"مخصص"` / `"Custom"`
     * `word_shield_high_impact_caution`: `"تنبيه: الإجراء المختار قد يجمّد التطبيق لمدة طويلة أو يفعّل حصناً فورياً."` / `"Caution: This action may freeze the app for a long period or trigger an immediate fortress."`
     * `waqfa_flexible_options_header`: `"خيارات مرنة"` / `"Flexible Options"`
     * `waqfa_flexible_options_hint`: `"تقلّل صرامة الوقفة — استخدمها بحذر"` / `"Reduces pause strictness — use with caution"`
     * `waqfa_gate_neutral_prompt`: `"توقّف لحظة قبل المتابعة — هل تحتاج فتح هذا التطبيق الآن؟"` / `"Take a brief pause — do you need to open this app right now?"`

### Task 2.2 — Off-Main-Thread Hub Live Status Aggregation (`SelfControlViewModel` & `SelfControlUiState`)

* Add `SelfControlHubSummaries` immutable data class to `SelfControlUiState.kt` and `val hubSummaries: SelfControlHubSummaries = SelfControlHubSummaries()` to `SelfControlUiState`.
* Pure, unit-testable `internal fun buildHubSummaries(...)` in `SelfControlViewModel.kt`, computed off-main-thread (`Dispatchers.IO` / `Dispatchers.Default`), with `Job` cancel-and-relaunch on rapid `onResume()` calls.
* Unit test: `app/src/test/java/com/drmohammed/antiporn/ui/control/SelfControlHubSummariesTest.kt`.

### Task 2.3 — `SelfControlFragment` 4-Group Layout, Anti-Truncation, AI Shield Row & Pending Approvals Polish

* Reorganize `fragment_self_control.xml` into 4 visual groups (`Web & Apps`, `Time & Focus`, `Smart Shields`, `System Settings`).
* Anti-truncation pattern on every tile: `HisnLockPillView` aligned to title row; subtitle full-width below with `maxLines="2"`, `ellipsize="end"`.
* Add `tileAiShield` (`tvAiShieldStatus`, `pillLockAiShield`), remove `btnQuickAddWord` completely.
* All hub `HisnLockPillView`s use `hideWhenUnlocked = true`.
* `SelfControlApprovalsViewBinder.kt`: hide raw `packageName`, add confirmation dialog on Reject, and `HisnFeedback` Undo action.

---

## Phase B (P1) — App Management: Instant Save, Cooldown Quick Link & Freeze Config

### Task 2.4 — `AppControlBottomSheet` Local Instant-Save, Cooldown Quick Link & Remote Draft Parity

* Local (`!isRemote`): Pre-change lock guard before any weakening (clean UI revert on cancel without duplicate listeners), immediate full policy save keeping `hasUnsavedChanges == false`, sticky save bar hidden, sheet button = `إغلاق`.
* Remote (`isRemote == true`): Keep Smart Draft intact, sheet button = `تطبيق في المسودة`.
* Add `tvAppCooldownQuickLink` below `cgMaxSessionPresets` (visible only when session limit enabled, range `1–120` min, lock-guarded).
* `hideWhenUnlocked = false` on sub-screen lock pills; replace `Toast.makeText` with `HisnFeedback.show(...)` in modified files (`RemoteAppManagerActivity`, `AppControlBottomSheet`, `AppGroupsActivity`).
* Extend `RemoteAppManagerViewModelTest.kt`.

### Task 2.5 — `NewInstallFreezeConfigBottomSheet` Clarity & Instant/Draft Alignment

* Add `موصى به` badge on `cardModeCustom`, update `cardModeAll` title to `freeze_mode_all_title_v2`.
* Add `isRemote: Boolean = false` parameter; local instant-save + pre-change lock guard vs remote draft (`تطبيق في المسودة`).
* Replace `Toast.makeText` with `HisnFeedback.show(...)`.

---

## Phase C (P1) — Fortresses, Curfew, AI Shield, Word Shield & Waqfa

### Task 2.6 — `CurfewAppPickerBottomSheet`, `FortressEditorActivity` & `CurfewSettingsActivity`

* `CurfewAppPickerBottomSheet`: add `ARG_PICKER_CONTEXT` (`CONTEXT_CURFEW` / `CONTEXT_FORTRESS`) with fortress copy.
* Unified labels: `سماح المحددة فقط` / `حظر المحددة فقط` in both editors.
* `FortressEditorActivity`: full `hasUnsavedChanges()` back guard for both local & remote modes, smart sticky save bar, `shouldWarnStrictFortressSave(isStrictNoEarlyUnlock, isKioskModeEnabled, durationMinutes)` compound warning dialog, `HisnFeedback`.
* `CurfewSettingsActivity`: smart sticky save bar (`visibility = if (dirty) View.VISIBLE else View.GONE`), `HisnFeedback`.
* Extend `CurfewAppPickerLogicTest.kt` and `FortressesConfigTest.kt`.

### Task 2.7 — `AiShieldSettingsBottomSheet` Safe Scoping, Developer Collapse, GPU Lock & Remote Internal Draft

* Decouple `requireParentFragment()` so sheet works from `SelfControlFragment`, `SettingsFragment`, and `GuardianControlActivity` **while keeping `SettingsFragment` in sync after sheet dismissal**.
* Collapse developer diagnostics (`layoutAiDiagnosticsContent`, default `gone`) under `rowToggleAiDiagnostics`.
* Block/disable `btnReprobeGpu` when `isAiControlLocked`.
* Local instant-save + pre-change guard vs Remote internal draft (`حفظ وإرسال للمكفول` + dismiss guard + `setFragmentResult`).

### Task 2.8 — `WordShieldSettingsActivity` & `WaqfaSettingsActivity` UX V2 Overhaul

* `WordShieldSettingsActivity`: freeze preset chips (`5 د`, `15 د`, `30 د`, `1 س`, `مخصص`), high-impact caution banner (`APPLY_FORTRESS` or `EXIT_AND_FREEZE` + `> 120m`), unsaved back guard, smart sticky save bar, `hideWhenUnlocked = false`, `HisnFeedback`.
* `WaqfaSettingsActivity`: collapse permissive options (`خيارات مرنة`, auto-expand if already active), actually disable child interactive controls (`isEnabled = false`, `isClickable = false`) when master switch off, neutral gate prompt, smart sticky save bar, `HisnFeedback`.
* Extend WordShield and Waqfa unit tests.

---

## Phase D — Final Regression Gate & Human Smoke-Test Checklist

* All 4 `DESIGN_SYSTEM.md` `rg` checks (0 matches).
* Legacy string removal `rg` check (0 matches).
* `./gradlew :app:compileDebugSources :app:lintDebug :app:testDebugUnitTest :app:assembleDebug`.
* Verify `git diff pre-ux-v2-phase2..HEAD` leaves `LockTargetIds`, `DevicePolicyBundle`, and `GuardianControlActivity` untouched.
