> **ARCHIVED (Historical UX V2 Record):** Superseded as of commit `841f1ba4` by [`docs/DESIGN_SYSTEM.md`](./DESIGN_SYSTEM.md) (v2.0 — Single Source of Truth). Do not treat this file as the active UI or terminology specification.

# Hisn Android UX V2 — Phase 3 Execution Plan (Final Phase: Accountability & Guardian Control)

**Target Repository:** `dr-mohammed-hamed/hisn-nofap`
**Target Branch:** `main` (commit directly on `main` in clean sequential checkpoints — **DO NOT create a feature branch**)
**Baseline Commit:** `d641cee5` (Phase 2 merged and verified on `origin/main`)
**Authoritative Contracts (Read First):**

1. `docs/UX_V2_CONTRACT.md` (v1.1) — 1:1 Guardian/Self-Control Parity, Save Model, Lock Pill Visibility, Anti-Truncation, Unified Approvals Hub, and Remote AI Shield Internal Draft.
2. `docs/DESIGN_SYSTEM.md` — Semantic tokens (`?attr/color*` / `@style/TextAppearance.Hisn.*`), typography, RTL-safe spacing (`Start`/`End`), ViewBinding XML layouts, and `HisnFeedback`.

---

## Section 0 — Mandatory Agent Execution Rules

Read and obey every rule below before modifying any file.

### 0.1 Git & Checkpoint Workflow (Direct on `main`)

1. **Work directly on `main`.** Do **NOT** run `git checkout -b ...` or create any side branch.
2. Verify clean baseline before starting:

   ```bash
   git status --short && git rev-parse --short HEAD
   ```

   Expected `HEAD`: `d641cee5` (or newer on `main` after docs commit).
3. Commit sequentially directly on `main` at the end of each sub-phase (`Phase A`, `Phase B`, `Phase C`) only after that sub-phase's verification commands pass:
   * After **Phase A**: `feat(ux-v2): phase 3A - remote handoff cache rollout, EXTRA_IS_REMOTE contract and string cleanup`
   * After **Phase B**: `feat(ux-v2): phase 3B - guardian control 4-group parity, diff banner, ai shield sheet and unified approvals`
   * After **Phase C**: `feat(ux-v2): phase 3C - XML conversion for accountability cards and guardian lock picker`

### 0.2 Hard Design System Gates (Zero Matches Required)

Every modified and newly created XML and Kotlin file MUST pass all four `rg` checks with **0 matches**:

```bash
# Gate 1: No hardcoded hex colors in layouts
rg '#[0-9A-Fa-f]{6,8}' app/src/main/res/layout app/src/main/res/layout-land

# Gate 2: No raw hisn_palette_ references (must use semantic ?attr/... or @color/hisn_*)
rg 'hisn_palette_' app/src/main/res/layout app/src/main/res/layout-land app/src/main/java

# Gate 3: No raw textSize or @font/tajawal in layouts (must use ?attr/textAppearance* or @style/TextAppearance.Hisn.*)
rg 'android:textSize=|@font/tajawal' app/src/main/res/layout app/src/main/res/layout-land

# Gate 4: No LTR-only Left/Right attributes in layouts (must use Start/End)
rg 'android:(layout_margin|padding|drawable|layout_alignParent|layout_to)(Left|Right)' app/src/main/res/layout app/src/main/res/layout-land
```

### 0.3 Architectural & Backward-Compatibility Invariants (Non-Negotiable)

1. **Cloud Policy & `LockTargetIds` Immutability:** NEVER rename, delete, or change the wire values of any `LockTargetIds` constant, `GuardianTargetLockMode` wire string, or `DevicePolicyBundle` Firestore field name. Existing cloud policies written by older app versions MUST deserialize and apply cleanly.
2. **No `Toast.makeText` on Attached Surfaces:** Use `HisnFeedback.show(...)` on all attached Activities/Fragments/BottomSheets. Only keep `Toast.makeText(applicationContext, ...)` immediately before `finish()` where a Snackbar would be destroyed with the window.
3. **Off-Main-Thread Hub Summaries:** `GuardianControlViewModel` MUST compute live status strings for all 4 groups off the Main thread (`Dispatchers.Default`) inside an immutable `GuardianHubSummaries` data class (mirroring `SelfControlHubSummaries` from Phase 2).
4. **Anti-Truncation & Lock Pill Visibility:**
   * On `GuardianControlActivity` (main hub): EVERY `HisnLockPillView` (if shown for guardian-locked sections) MUST set `hideWhenUnlocked = true`, and every tile's live status subtitle MUST span full content width below the title row with `android:maxLines="2"` and `android:ellipsize="end"`.
   * Inside sub-screens: `hideWhenUnlocked = false` remains intact.
5. **Escape Hatch:** If any helper class or field name in a file differs slightly from a snippet below, inspect the actual declaration in that file first and implement the exact stated behavior without forcing invalid symbols.

---

## Phase A (P0) — Engineering Contracts, Backward Compatibility & String Cleanup

### Task 3.1 — Phase 3 String Cleanup & Localization Keys

**Problem:**

1. `guardian_zero_trust_title` still contains technical English jargon `(Strict Zero-Trust)` in Arabic and `Zero-Trust App Interceptor` in English.
2. `title_approvals_hub` says «مركز مراجعة التطبيقات» instead of the unified «مركز الطلبات والموافقات» (which covers both App Approvals and Lock/Unlock Requests).
3. Phase 3 requires Arabic/English strings for the Guardian 4-group hub, diff summary banner, unified approvals summary card, and AI Shield remote tile.

**Files to Modify:**

* `app/src/main/res/values/strings.xml`
* `app/src/main/res/values-ar/strings.xml`
* `app/src/main/res/values-en/strings.xml`

**Exact Changes:**

1. **Update existing keys** in all three files:
   * `guardian_zero_trust_title`:
     * `values` & `values-ar`: `"تجميد أي تطبيق جديد فوراً"`
     * `values-en`: `"Freeze New Apps Immediately"`
   * `title_approvals_hub`:
     * `values` & `values-ar`: `"مركز الطلبات والموافقات"`
     * `values-en`: `"Requests & Approvals Center"`
2. **Add new Phase 3 keys** in all three files (`values` & `values-ar` Arabic; `values-en` English):
   * `guardian_approvals_card_title`: `"مركز الطلبات والموافقات"` / `"Requests & Approvals Center"`
   * `guardian_approvals_card_empty`: `"لا توجد طلبات معلّقة حالياً"` / `"No pending requests right now"`
   * `guardian_approvals_card_pending_count`: `"%1$d طلبات بانتظار مراجعتك"` / `"%1$d pending requests awaiting review"`
   * `guardian_approvals_card_cta`: `"فتح المركز"` / `"Open Center"`
   * `guardian_self_control_diff_header`: `"ملخص التعديلات الذاتية:"` / `"Summary of self-control changes:"`
   * `guardian_self_control_diff_more`: `"و%1$d تعديلات أخرى"` / `"and %1$d more changes"`
   * `guardian_self_control_diff_fallback`: `"عدّل المكفول بعض إعدادات الحماية المسموح بها."` / `"The ward modified allowed protection settings."`
   * `guardian_tile_self_control_perms_summary_all`: `"التحكم الذاتي متاح"` / `"Self-control enabled"`
   * `guardian_tile_self_control_perms_summary_restricted`: `"مقيّد (%1$d أقسام مسموحة)"` / `"Restricted (%1$d sections allowed)"`
   * `guardian_tile_self_control_perms_summary_off`: `"التحكم الذاتي معطّل"` / `"Self-control disabled"`
   * `guardian_ai_sheet_saved_feedback`: `"تم تحديث إعدادات الدرع الذكي وإرسالها للمكفول"` / `"AI Shield settings saved and sent to ward"`
   * `guardian_ward_status_subtitle`: `"إشراف مفعّل"` / `"Supervision active"`

**Cross-Layer Check:** Verify `rg 'Strict Zero-Trust' app/src/main/res` returns 0 matches and resources merge cleanly.
**Verification Command:**

```bash
rg 'Strict Zero-Trust' app/src/main/res && echo "FAIL" || echo "PASS"
./gradlew :app:mergeDebugResources
```

---

### Task 3.2 — Roll Out `RemotePolicyHandoffCache` Across All 8 Remote Sub-Screens (With JSON Fallback)

**Problem:** Currently only `WordShieldSettingsActivity` and `HiddenBrowserShieldSettingsActivity` pass `DevicePolicyBundle` via `RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN`. The other 7 remote sub-screens launched from `GuardianPolicyTilesViewBinder` (`FortressesListActivity`, `FortressEditorActivity`, `CurfewSettingsActivity`, `WebFilterSettingsActivity`, `WaqfaSettingsActivity`, `PageShieldSettingsActivity`, `OtherSettingsActivity`, `GuardianSelfControlSettingsActivity`) still serialize raw `EXTRA_POLICY_JSON` directly into `Intent` extras, risking Android Binder `TransactionTooLargeException` on large policies.

**Files to Modify:**

* `app/src/main/java/com/drmohammed/antiporn/data/repository/RemotePolicyHandoffCache.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianPolicyTilesViewBinder.kt`
* `app/src/main/java/com/drmohammed/antiporn/fortress/ui/FortressesListActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/fortress/ui/FortressEditorActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/control/curfew/CurfewSettingsActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/control/web/WebFilterSettingsActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/waqfa/ui/settings/WaqfaSettingsActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/pageshield/ui/PageShieldSettingsActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/control/other/OtherSettingsActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianSelfControlSettingsActivity.kt`

**Exact Changes:**

1. In `RemotePolicyHandoffCache.kt`, add two concise helper methods:

   ```kotlin
   private const val SAFE_INLINE_JSON_MAX_CHARS = 96 * 1024

   fun writeToIntent(
       intent: Intent,
       policy: DevicePolicyBundle,
       jsonExtraKey: String
   ): String {
       val token = put(policy)
       intent.putExtra(EXTRA_POLICY_HANDOFF_TOKEN, token)
       val json = policy.toJson()
       if (json.length <= SAFE_INLINE_JSON_MAX_CHARS) {
           intent.putExtra(jsonExtraKey, json)
       }
       return token
   }

   fun resolveFromIntent(
       intent: Intent?,
       jsonExtraKey: String
   ): DevicePolicyBundle? {
       if (intent == null) return null
       val token = intent.getStringExtra(EXTRA_POLICY_HANDOFF_TOKEN)
       get(token)?.let { return it }
       val rawJson = intent.getStringExtra(jsonExtraKey)
       return rawJson?.takeIf { it.isNotBlank() }?.let { DevicePolicyBundle.fromJsonOrNull(it) }
   }
   ```

   *(Keep `get`, `put`, `remove` intact so existing callers like `WordShieldSettingsActivity` and `HiddenBrowserShieldSettingsActivity` continue working without disruption.)*
2. In `GuardianPolicyTilesViewBinder.kt`:
   * Replace every direct `putExtra(...EXTRA_POLICY_JSON, state.currentPolicy.toJson())` across all 8 sub-screen launchers with `RemotePolicyHandoffCache.writeToIntent(this, state.currentPolicy, <Activity>.EXTRA_POLICY_JSON)`.
3. In each of the 8 sub-screen Activities (`FortressesListActivity`, `FortressEditorActivity`, `CurfewSettingsActivity`, `WebFilterSettingsActivity`, `WaqfaSettingsActivity`, `PageShieldSettingsActivity`, `OtherSettingsActivity`, `GuardianSelfControlSettingsActivity`):
   * Resolve the incoming remote policy using `RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_POLICY_JSON)` (instead of only reading `intent.getStringExtra(EXTRA_POLICY_JSON)`).
   * For result intents returning `EXTRA_UPDATED_POLICY_JSON`, also attach a handoff token via `RemotePolicyHandoffCache.writeToIntent(resultIntent, savedPolicy, EXTRA_UPDATED_POLICY_JSON)` and update `GuardianControlActivity`'s result launcher to read via `RemotePolicyHandoffCache.resolveFromIntent(data, EXTRA_UPDATED_POLICY_JSON)`.

**Unit Tests:**

* Create `app/src/test/java/com/drmohammed/antiporn/data/repository/RemotePolicyHandoffCacheTest.kt`:
  * `writeToIntent_and_resolveFromIntent_returnsPolicyViaToken`
  * `resolveFromIntent_fallsBackToJsonWhenTokenEvictedOrMissing`
  * `writeToIntent_omitsInlineJsonWhenPayloadExceedsSafeThreshold`

**Verification Command:**

```bash
./gradlew :app:testDebugUnitTest --tests "com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCacheTest"
```

---

### Task 3.3 — Unify `EXTRA_IS_REMOTE` in `RemoteAppManagerActivity` (With `EXTRA_IS_LOCAL` Fallback)

**Problem:** Every other control sub-screen in Hisn uses `EXTRA_IS_REMOTE: Boolean`, whereas `RemoteAppManagerActivity` uniquely uses the inverted `EXTRA_IS_LOCAL: Boolean`, causing cognitive friction and subtle bugs when launching from `GuardianPolicyTilesViewBinder` vs `SelfControlFragment`.

**Files to Modify:**

* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/RemoteAppManagerActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianPolicyTilesViewBinder.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/control/SelfControlFragment.kt`
* `app/src/main/java/com/drmohammed/antiporn/analytics/ui/ScreenTimeAnalyticsActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/assistant/domain/AiActionRegistry.kt`
* `app/src/main/java/com/drmohammed/antiporn/notification/router/NotificationActionRouter.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/PlayStoreShareReceiverActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/settings/SettingsFragment.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/control/gate/engine/SelfControlSessionTracker.kt`

**Exact Changes:**

1. In `RemoteAppManagerActivity.kt` companion object:
   * Add `const val EXTRA_IS_REMOTE = "extra_is_remote"`.
   * Keep `const val EXTRA_IS_LOCAL = "extra_is_local"` marked `@Deprecated("Use EXTRA_IS_REMOTE")` for backward compatibility (e.g., pending notifications or shortcuts already scheduled on device).
   * Add an `internal fun resolveIsLocalMode(intent: Intent?, defaultLocal: Boolean = false): Boolean`:

     ```kotlin
     internal fun resolveIsLocalMode(intent: Intent?, defaultLocal: Boolean = false): Boolean {
         if (intent == null) return defaultLocal
         if (intent.hasExtra(EXTRA_IS_REMOTE)) {
             return !intent.getBooleanExtra(EXTRA_IS_REMOTE, !defaultLocal)
         }
         if (intent.hasExtra(EXTRA_IS_LOCAL)) {
             return intent.getBooleanExtra(EXTRA_IS_LOCAL, defaultLocal)
         }
         return defaultLocal
     }
     ```
   * Use `resolveIsLocalMode(intent, defaultLocal = false)` in `onCreate` (L207) and `resolveIsLocalMode(intent, defaultLocal = true)` in `onNewIntent` (L281).
2. Update all 8 in-app callers listed above to pass `RemoteAppManagerActivity.EXTRA_IS_REMOTE` (`true` in `GuardianPolicyTilesViewBinder`, `false` in local callers) instead of `EXTRA_IS_LOCAL`.

**Unit Tests:**

* Extend `app/src/test/java/com/drmohammed/antiporn/ui/accountability/RemoteAppManagerViewModelTest.kt` (or add `RemoteAppManagerIntentContractTest.kt`):
  * Verify `EXTRA_IS_REMOTE = true` resolves `isLocalMode == false`.
  * Verify `EXTRA_IS_REMOTE = false` resolves `isLocalMode == true`.
  * Verify legacy `EXTRA_IS_LOCAL = true` / `false` still resolves identically when `EXTRA_IS_REMOTE` is absent.
  * Verify `EXTRA_IS_REMOTE` takes precedence if both extras are present.

**Verification Command:**

```bash
./gradlew :app:compileDebugSources :app:testDebugUnitTest --tests "com.drmohammed.antiporn.ui.accountability.*"
```

**Checkpoint Commit (after Phase A passes):**

```bash
git add -A && git commit -m "feat(ux-v2): phase 3A - remote handoff cache rollout, EXTRA_IS_REMOTE contract and string cleanup"
```

---

## Phase B (P1) — `GuardianControlActivity` 1:1 Parity, Diff Banner, Remote AI Shield & Unified Approvals

### Task 3.4 — Off-Main-Thread `GuardianHubSummaries` & Self-Control Policy Diff Evaluator

**Problem:**

1. `GuardianControlActivity` lacks live status summaries on its tiles (unlike `SelfControlFragment`'s `SelfControlHubSummaries`).
2. `cardSelfControlAlertBanner` currently shows a generic message when the ward edits self-control settings, forcing the guardian to open every sub-screen to discover what changed.

**Files to Modify:**

* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianControlUiState.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianControlViewModel.kt`
* (New pure helper) `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianPolicyDiffSummarizer.kt`

**Exact Changes:**

1. Create `GuardianPolicyDiffSummarizer.kt`:
   * Implement a pure, stateless function `fun summarizeDiff(baseline: DevicePolicyBundle?, current: DevicePolicyBundle, res: Context): List<String>` (or return structured `enum class DiffDomain` + string formatting helper so unit tests run cleanly on JVM without Robolectric) comparing:
     * Web Filter (`dnsHost`, `blockedDomains`, `allowedDomains`, `isIncognitoBlocked`, `isYouTubeRestrictedModeEnabled`, `isForceGoogleSearchEnabled`, `isTelegramWebBlocked`, `hiddenBrowser*`)
     * App Manager (`frozenApps`, `appDailyLimits`, `appSessionLimits`, `lockNewInstallsUntilApproved`, `newInstallFreezeConfig`)
     * Fortresses (`fortressProfiles`)
     * Curfew (`isCurfewEnabled`, `curfewStartHour/Minute`, `curfewEndHour/Minute`, `isWeekendCurfewEnabled`, `curfewAppMode`, `curfewAllowedApps`)
     * Waqfa (`waqfaConfig`)
     * Page Shield (`pageShieldConfig`)
     * Word Shield (`wordShieldConfig`)
     * AI Shield (`isScreenAiEnabledGlobally`, `screenAiSensitivity`, `aiScanTargetApps`)
     * Other Settings (`isDateTimeLocked`, `isVpnBlackholeEnabled`, `allowAppDataClear`, `allowDualApps`, etc.)
   * Format up to 3 human-readable Arabic/English bullet items + `guardian_self_control_diff_more` if `> 3` domains changed; fall back to `guardian_self_control_diff_fallback` if `baseline == null` or no diffable field matched.
2. In `GuardianControlUiState.kt`:
   * Add `data class GuardianHubSummaries(...)` mirroring `SelfControlHubSummaries` (webFilter, appManager, fortresses, curfew, waqfa, aiShield, pageShield, wordShield, otherSettings, selfControlPermissions).
   * Add `val hubSummaries: GuardianHubSummaries = GuardianHubSummaries()`, `val selfControlDiffLines: List<String> = emptyList()`, and `val pendingApprovalsCount: Int = 0` to `GuardianControlUiState`.
3. In `GuardianControlViewModel.kt`:
   * Compute `hubSummaries` and `selfControlDiffLines` asynchronously on `Dispatchers.Default` whenever `currentPolicy` changes (comparing `currentPolicy.lastGuardianBaselinePolicy` / revert baseline snapshot used by `SelfControlAlertBinder` against `currentPolicy` — inspect `SelfControlAlertBinder` first to reuse the exact baseline snapshot field already stored for the "Revert" button!).
   * Add `fun updateScreenAiSettingsFromSheet(enabled: Boolean, sensitivity: String)` replacing `updateScreenAiEnabledImmediately(enabled: Boolean)`: merges both `isScreenAiEnabledGlobally = enabled` and `screenAiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(sensitivity)` plus `screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION` via `policyRepository.mergeAndPushRemotePolicyPatch(...)`, and emits `GuardianControlEvent.ShowFeedbackRes(R.string.guardian_ai_sheet_saved_feedback, HisnFeedback.Severity.SUCCESS)`.
   * Add a lightweight real-time pending approvals count observer (for `state.wardId`, counting pending app approvals + pending lock unlock requests) that updates `pendingApprovalsCount` in `GuardianControlUiState`.

**Unit Tests:**

* Create `app/src/test/java/com/drmohammed/antiporn/ui/accountability/GuardianPolicyDiffSummarizerTest.kt`:
  * Test identical policies produce empty diff list.
  * Test changes across 2 domains (e.g., DNS host + Curfew enabled) return exact 2 domain entries.
  * Test changes across 5 domains truncate cleanly to 3 + remainder count.
  * Test `GuardianHubSummaries` builder produces accurate summaries for active & disabled states.

**Verification Command:**

```bash
./gradlew :app:testDebugUnitTest --tests "com.drmohammed.antiporn.ui.accountability.GuardianPolicyDiffSummarizerTest"
```

---

### Task 3.5 — `GuardianControlActivity` 4-Group 1:1 Parity, Deduplicated Header, Diff Banner & Remote AI Shield Tile

**Problem:**

1. `activity_guardian_control.xml` displays a flat list of 9 tiles + an anomalous inline `switchGuardianVisionAi` card (`cardGuardianVisionAi`) that pushes immediately to Firestore on tap (violating the Smart Draft / Sheet model).
2. The ward's name is duplicated in BOTH `toolbarGuardianControl` AND `cardSupervisorPanel`'s `tvWardName`.
3. `cardSelfControlAlertBanner` lacks the diff summary of what the ward changed.

**Files to Modify:**

* `app/src/main/res/layout/activity_guardian_control.xml`
* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianControlActivity.kt`
* `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianPolicyTilesViewBinder.kt`

**Exact Changes:**

1. **Deduplicate Ward Name (`activity_guardian_control.xml` & `GuardianControlActivity.kt`):**
   * Keep the ward's name as the primary `toolbarGuardianControl.title` (with `btnEditWardName` accessible as a compact edit icon inside the supervisor status card or toolbar menu).
   * In `cardSupervisorPanel`, remove the redundant second ward-name heading (replace with `@string/guardian_ward_status_subtitle` + live sync badge + rename icon button cleanly aligned in one compact row).
2. **4-Group 1:1 Parity with `SelfControlFragment` (`activity_guardian_control.xml`):**
   * Organize all policy tiles into the exact same **4 labeled groups** using `@style/TextAppearance.Hisn.LabelLarge` / semantic tokens, `MaterialCardView`, and `1dp` divider hairlines:
     1. **الشبكة والتطبيقات (`self_control_group_web_apps`):** `tileWebFilter`, `tileAppManager`
     2. **الوقت والتركيز (`self_control_group_time_focus`):** `tileFortresses`, `tileCurfew`, `tileWaqfa`
     3. **الدروع الذكية (`self_control_group_smart_shields`):** `tileAiShield` (**replaces `cardGuardianVisionAi` + `switchGuardianVisionAi`**), `tilePageShield`, `tileWordShield`
     4. **إعدادات النظام (`self_control_group_system`):** `tileOtherSettings`, `tileSelfControlPermissions`
   * Apply the exact Phase 2 **Anti-Truncation Layout Pattern** on every tile:
     * Title row (`LinearLayout` horizontal): Title `TextView` (`0dp`, `weight=1`, `maxLines=1`, `ellipsize=end`) + optional `HisnLockPillView` (`hideWhenUnlocked = true`, showing guardian lock status badge only when locked).
     * Live status subtitle `TextView` (`tv*Status`) below the title row spanning full width with `android:maxLines="2"` and `android:ellipsize="end"`.
3. **Wire `tileAiShield` to `AiShieldSettingsBottomSheet` (`isRemote = true`):**
   * Remove `cardGuardianVisionAi`, `switchGuardianVisionAi`, and `updateScreenAiEnabledImmediately(...)` listener from `GuardianControlActivity`.
   * In `GuardianPolicyTilesViewBinder` / `GuardianControlActivity`, clicking `tileAiShield` opens `AiShieldSettingsBottomSheet` without risking `TransactionTooLargeException` from passing raw `currentPolicy.toJson()` in the Fragment `Bundle` (pass `enabled` & `sensitivity` directly or use `RemotePolicyHandoffCache`).
   * Register a fragment result listener on `supportFragmentManager` for `AiShieldSettingsBottomSheet.RESULT_KEY_REMOTE_AI_SAVED` inside `setupFragmentResultListeners()`, extracting `RESULT_REMOTE_AI_ENABLED` and `RESULT_REMOTE_AI_SENSITIVITY` and calling `viewModel.updateScreenAiSettingsFromSheet(enabled, sensitivity)`.
4. **Render Diff Summary inside `cardSelfControlAlertBanner`:**
   * Add `tvSelfControlDiffSummary` (`maxLines="4"`) inside `cardSelfControlAlertBanner` below `tvSelfControlAlertMsg`.
   * Populate it from `state.selfControlDiffLines` (hidden when empty).
5. **Replace `Toast` with `HisnFeedback`:**
   * Update `handleEvent` in `GuardianControlActivity.kt` to show `HisnFeedback.show(findViewById(R.id.layoutRootGuardianControl), ...)` for all non-finishing feedback events.

**Verification Command:**

```bash
./gradlew :app:compileDebugSources :app:testDebugUnitTest --tests "com.drmohammed.antiporn.ui.accountability.*"
```

---

### Task 3.6 — Unify Approvals Center & Delete Duplicate `GuardianApprovalsViewBinder`

**Problem:** `GuardianControlActivity` currently embeds a duplicate programmatic approvals list (`GuardianApprovalsViewBinder.kt` rendering `layoutWardApprovalsSection`) that duplicates `GuardianApprovalsHubActivity` without its full filters, app icons, or lock-request unification.

**Files to Modify / Delete:**

* **DELETE:** `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianApprovalsViewBinder.kt`
* **MODIFY:** `app/src/main/res/layout/activity_guardian_control.xml`
* **MODIFY:** `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianControlActivity.kt`
* **MODIFY:** `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianApprovalsHubActivity.kt`
* **MODIFY:** `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianApprovalsAdapter.kt`

**Exact Changes:**

1. In `activity_guardian_control.xml`:
   * Replace `layoutWardApprovalsSection` (`tvNoPendingApps`, `layoutPendingApps`) with a single clean summary card `cardWardApprovalsSummary` containing:
     * Title `@string/guardian_approvals_card_title` («مركز الطلبات والموافقات»)
     * Live count subtitle `tvWardApprovalsSummary` (shows `guardian_approvals_card_pending_count` when `pendingApprovalsCount > 0`, or `guardian_approvals_card_empty` when `0`)
     * Semantic count badge `tvWardApprovalsBadge` (`?attr/colorErrorContainer` / `?attr/colorOnErrorContainer` when `> 0`, `GONE` when `0`)
     * Action button `btnOpenWardApprovalsHub` (`@string/guardian_approvals_card_cta`)
2. In `GuardianControlActivity.kt`:
   * Remove `approvalsViewBinder` field, initialization, `onResume` listener, and `layoutWardApprovalsSection` references.
   * Bind `cardWardApprovalsSummary` and `btnOpenWardApprovalsHub` to launch `GuardianApprovalsHubActivity` passing `EXTRA_INITIAL_WARD_ID = state.wardId` so the hub opens pre-filtered to that ward.
3. Delete `GuardianApprovalsViewBinder.kt` (verify 0 references remain across `app/src`).
4. In `GuardianApprovalsHubActivity.kt` & `GuardianApprovalsAdapter.kt`:
   * Support optional `EXTRA_INITIAL_WARD_ID` extra to pre-select that ward's filter chip on launch.
   * Verify toolbar title uses `@string/title_approvals_hub` («مركز الطلبات والموافقات»).
   * Ensure Reject actions in `GuardianApprovalsHubActivity` show a confirmation dialog (`self_control_approval_reject_confirm_title` or equivalent guardian reject confirmation) and emit `HisnFeedback.show(...)` instead of raw `Toast`.

**Unit Tests:**

* Extend `app/src/test/java/com/drmohammed/antiporn/ui/accountability/GuardianApprovalsHubViewModelTest.kt` to verify pre-filtering by `initialWardId` works cleanly and resets to All when `initialWardId` is null/blank.

**Verification Command:**

```bash
rg 'GuardianApprovalsViewBinder' app/src && echo "FAIL" || echo "PASS"
./gradlew :app:testDebugUnitTest --tests "com.drmohammed.antiporn.ui.accountability.GuardianApprovalsHubViewModelTest"
```

**Checkpoint Commit (after Phase B passes):**

```bash
git add -A && git commit -m "feat(ux-v2): phase 3B - guardian control 4-group parity, diff banner, ai shield sheet and unified approvals"
```

---

## Phase C (P2) — Convert Programmatic UI Cards to Standard Design-System XML

### Task 3.7 — Convert `AccountabilityFragment` Guardian & Ward Cards to Standard XML

**Problem:** `AccountabilityFragment.kt` (`createGuardianCard` and `createWardCard`) builds ~380 lines of nested `MaterialCardView`, `LinearLayout`, `TextView`, and `MaterialButton` trees programmatically in Kotlin with manual `dp` math, `Typeface`, and `Color` imports—bypassing `DESIGN_SYSTEM.md` XML gates and inflating maintenance risk.

**Files to Create / Modify:**

* **CREATE:** `app/src/main/res/layout/item_accountability_guardian_card.xml`
* **CREATE:** `app/src/main/res/layout/item_accountability_ward_card.xml`
* **MODIFY:** `app/src/main/java/com/drmohammed/antiporn/ui/accountability/AccountabilityFragment.kt`

**Exact Changes:**

1. Create `item_accountability_guardian_card.xml` using ViewBinding (`ItemAccountabilityGuardianCardBinding`):
   * `MaterialCardView` with semantic tokens (`?attr/colorSurfaceContainerLow`, `?attr/colorOutlineVariant` stroke, `16dp` corner radius).
   * Header row (`ivGuardianIcon`, `tvGuardianName`, `tvGuardianStatus`).
   * Breakout status box (`layoutBreakoutBox`, default `GONE`: `tvBreakoutTitle`, `tvBreakoutCountdown`, `btnCancelBreakout`, `btnCompleteBreakout`).
   * `btnInitiateBreakout` (`MaterialButton` outlined/tonal semantic style).
   * Zero hex colors, zero `textSize`, zero `Left`/`Right` attributes.
2. Create `item_accountability_ward_card.xml` using ViewBinding (`ItemAccountabilityWardCardBinding`):
   * `MaterialCardView` with semantic styling.
   * Name row (`tvWardCardName` `0dp` `weight=1` `maxLines=1` `ellipsize=end`, `btnEditWardCardName` `48dp` touch target icon button).
   * Pairing code subtitle (`tvWardCardCode`, default `GONE`) + live status pill (`tvWardCardStatusPill`).
   * Action row (`btnManageWard` primary `MaterialButton`, `btnDeleteWard` outlined error `MaterialButton`).
   * Zero hex colors, zero `textSize`, zero `Left`/`Right` attributes.
3. Refactor `AccountabilityFragment.kt`:
   * Replace `createGuardianCard(...)` body with `ItemAccountabilityGuardianCardBinding.inflate(layoutInflater, container, false)` and bind all listeners/visibility states identically.
   * Replace `createWardCard(...)` body with `ItemAccountabilityWardCardBinding.inflate(layoutInflater, container, false)` and bind all listeners/visibility states identically.
   * Remove now-unused `android.graphics.Color`, `android.graphics.Typeface`, and manual view-building boilerplate. Replace any touched `Toast.makeText` with `HisnFeedback.show(...)`.

**Verification Command:**

```bash
./gradlew :app:compileDebugSources
```

---

### Task 3.8 — Convert `GuardianOptionLockPickerBottomSheet` to Standard XML

**Problem:** `GuardianOptionLockPickerBottomSheet.kt` constructs its entire bottom sheet layout programmatically in Kotlin.

**Files to Create / Modify:**

* **CREATE:** `app/src/main/res/layout/bottom_sheet_guardian_option_lock_picker.xml`
* **CREATE:** `app/src/main/res/layout/item_guardian_lock_mode_option.xml`
* **MODIFY:** `app/src/main/java/com/drmohammed/antiporn/ui/accountability/GuardianOptionLockPickerBottomSheet.kt`

**Exact Changes:**

1. Create `bottom_sheet_guardian_option_lock_picker.xml` (`BottomSheetGuardianOptionLockPickerBinding`):
   * Standard drag handle (`?attr/colorOutlineVariant`), `tvLockPickerTitle`, `tvLockPickerSubtitle`, `layoutLockModeOptions` (`LinearLayout` vertical), and `btnApplyLockMode` (`MaterialButton`).
2. Create `item_guardian_lock_mode_option.xml` (`ItemGuardianLockModeOptionBinding`):
   * `MaterialCardView` (`cardLockOption`) with horizontal `LinearLayout`: `ivLockOptionIcon` (`24dp`), vertical text column (`tvLockOptionTitle`, `tvLockOptionDesc`), and `rbLockOption` (`RadioButton`, `clickable=false`, `focusable=false`).
3. Refactor `GuardianOptionLockPickerBottomSheet.kt`:
   * Inflate `BottomSheetGuardianOptionLockPickerBinding` in `onCreateView` (clearing `_binding = null` in `onDestroyView`).
   * Inflate `ItemGuardianLockModeOptionBinding` for each of the 3 `OptionSpec` entries (Unlocked, Approval Required, Hard Locked) and preserve exact `setFragmentResult(...)`, `savedInstanceState`, and `updateOptionSelectionVisuals()` behavior using semantic `MaterialColors`.

**Verification Command:**

```bash
./gradlew :app:compileDebugSources :app:testDebugUnitTest --tests "com.drmohammed.antiporn.ui.accountability.*"
```

**Checkpoint Commit (after Phase C passes):**

```bash
git add -A && git commit -m "feat(ux-v2): phase 3C - XML conversion for accountability cards and guardian lock picker"
```

---

## Phase D — Final Regression Gate & Full UX V2 Sign-Off Checklist

### D.1 Automated Verification Gate (All Must Pass with 0 Errors / 0 Violations)

Run the complete gate sequence on `main`:

```bash
# 1. Design System Hard Gates (MUST all return 0 matches)
rg '#[0-9A-Fa-f]{6,8}' app/src/main/res/layout app/src/main/res/layout-land
rg 'hisn_palette_' app/src/main/res/layout app/src/main/res/layout-land app/src/main/java
rg 'android:textSize=|@font/tajawal' app/src/main/res/layout app/src/main/res/layout-land
rg 'android:(layout_margin|padding|drawable|layout_alignParent|layout_to)(Left|Right)' app/src/main/res/layout app/src/main/res/layout-land

# 2. Phase 3 Cleanup Gates (MUST all return 0 matches)
rg 'Strict Zero-Trust' app/src/main/res
rg 'GuardianApprovalsViewBinder' app/src

# 3. Full Build, Lint & Entire Unit Test Suite
./gradlew :app:compileDebugSources :app:lintDebug :app:testDebugUnitTest :app:assembleDebug
```

### D.2 Human Real-Device Smoke-Test Checklist (RTL Arabic, Light & Dark Themes)

Before signing off UX V2 as 100% complete:

1. **`GuardianControlActivity` 1:1 Parity (360dp–390dp RTL):**
   * Ward name appears once in the Toolbar (no duplicate heading in the status card), with rename action working cleanly.
   * All 4 groups match `SelfControlFragment` 1:1 with live status subtitles wrapping cleanly (`maxLines="2"`, zero clipping) and zero unlocked lock icons.
   * Edit a setting on the ward device (e.g., Web Filter or Curfew) → open `GuardianControlActivity` → verify `cardSelfControlAlertBanner` displays the exact **Diff Summary** of changed domains before tapping Revert/Dismiss.
2. **Remote AI Shield (`isRemote = true`):**
   * Tap `الدرع الذكي (الذكاء الاصطناعي)` in `GuardianControlActivity` → verify `AiShieldSettingsBottomSheet` opens without crashing, holds edits in internal draft, prompts on accidental close if dirty, and shows `حفظ وإرسال للمكفول` to push both enabled state & sensitivity to Firestore.
3. **Unified Requests & Approvals Center:**
   * Verify `GuardianControlActivity` shows the single compact `مركز الطلبات والموافقات` summary card with accurate badge count.
   * Tap it → verify `GuardianApprovalsHubActivity` opens titled «مركز الطلبات والموافقات», pre-filtered to that ward, with reject confirmation and `HisnFeedback`.
4. **Handoff & Intent Contracts:**
   * Open all 8 remote sub-screens from `GuardianControlActivity` (including with a large Word Shield list > 100 KB) → verify zero `TransactionTooLargeException` crashes and clean result sync back to `GuardianControlActivity`.
   * Open `RemoteAppManagerActivity` from both `SelfControlFragment` (`EXTRA_IS_REMOTE = false`) and `GuardianControlActivity` (`EXTRA_IS_REMOTE = true`) → verify instant-save local mode vs draft remote mode still work cleanly.
5. **XML Card Conversions:**
   * Inspect `AccountabilityFragment` (Guardian & Ward cards, including active Breakout countdown state) and `GuardianOptionLockPickerBottomSheet` in both Light and Dark modes (RTL) → verify zero visual regressions, proper touch targets, and crisp semantic colors.
