> **ARCHIVED (Historical UX V2 Record):** Superseded as of commit `841f1ba4` by [`docs/DESIGN_SYSTEM.md`](./DESIGN_SYSTEM.md) (v2.0 — Single Source of Truth). Do not treat this file as the active UI or terminology specification.

# Hisn (`hisn-nofap`) — UX V2 Phase 1 Agent Execution Plan

* **Target Repository:** `dr-mohammed-hamed/hisn-nofap` (baseline commit `2bc9a1db1fea78eb71e01f7542a679131b937e55`)
* **Tech Stack:** Android (Kotlin, Material 3 XML Layouts, ViewBinding/findViewById, Koin DI, Coroutines/StateFlow, JUnit 4 + Robolectric/Unit Tests)
* **Scope:** **Phase 1 ONLY** — Unified Lock Pill (`HisnLockPillView`) & Terminology Cleanup, Lock Vault 3-Tab Refactor, Step-Counter Save Chain (`قفل ١ من ٣`), Web & Network Redesign (Eliminating Local VPN & Whitelist Footguns), Hidden Browser Shield Cleanup, and High-Risk Curiosity Footgun Fixes (`OtherSettingsActivity`, `SystemAppsManagerActivity`, `PageShieldSettingsActivity`).
* **Mandatory Rule Files to Read First:**
  1. `docs/DESIGN_SYSTEM.md` (3-Tier Colors, One-Switch Font, RTL Start/End, `HisnFeedback`, automated `rg` audit gates)
  2. `UX_V2_CONTRACT.md` (Approved Arabic glossary, Save/Guard matrix, Backward-Compatibility guards)

---

## Section 0 — Mandatory Agent Execution Rules

1. **Sequential Execution:** Execute tasks strictly in order (`Task 1.1` → `Task 1.10`). Do not batch unrelated tasks or skip verification commands.
2. **Design System Zero-Violation Gate (Run after every XML/Kotlin UI task):**

   ```bash
   rg '#[0-9A-Fa-f]{6,8}' app/src/main/res/layout app/src/main/res/layout-land
   rg 'hisn_palette_' app/src/main/res/layout app/src/main/res/layout-land app/src/main/java
   rg 'android:textSize=|@font/tajawal' app/src/main/res/layout app/src/main/res/layout-land
   rg 'android:(layout_margin|padding|drawable|layout_alignParent|layout_to)(Left|Right)' app/src/main/res/layout app/src/main/res/layout-land
   ```

   All four commands MUST return **0 matches**.
3. **Build & Test Gate (Run after every task):**
   * Targeted unit test command listed under each task MUST pass with 0 failures.
   * At the end of Phase D, `./gradlew compileDebugSources lintDebug testDebugUnitTest assembleDebug` MUST pass with 0 errors.
4. **Non-Negotiable Backward-Compatibility Invariants:**
   * **UI-Only Inversion:** In `OtherSettingsActivity`, inverting `allowAppsDataClearing` and `allowDualApps` MUST happen strictly in the UI binding layer (`switch.isChecked = !storedFlag`). NEVER rename, invert, or migrate the persisted fields in `DevicePolicyBundle`, `PolicyRepository`, or Firestore JSON.
   * **Immutable Lock IDs:** NEVER change any string constant in `LockTargetIds.kt`.
   * **Legacy PIN Preservation:** NEVER remove the Legacy PIN unlock branch in `SelfControlLockSettingsActivity` or `SecretCodeUnlockDialog`.
   * **RTL & Anti-Truncation:** Any row displaying a live status subtitle next to a `HisnLockPillView` MUST either align the lock pill to the title row or set `android:maxLines="2"` on the subtitle so Arabic text never clips on `360dp–390dp` screens.
5. **Escape-Hatch Rule:** If an exact line number or helper method signature differs slightly from a snippet below, read the full target file first, preserve existing imports/Koin injections, and implement the stated contract cleanly without forcing invalid code.

---

## Phase A: P0 — Lock System, Terminology & Multi-Step Unlock Foundation

### Task 1.1 — Unify Approved Arabic Terminology in `values-ar/strings.xml`

* **Problem:** Six conflicting Arabic terms are used for the guardian role (`الوصي`, `الرقيب`, `الحارس`, `شريك التعافي`, `الصديق`, `المشرف`), three terms for time-lock (`قفل المؤقت الصارم`, `خزنة`, `خزنة الوقت`), English jargon leaks (`(AND)`, `(OR)`, `(Exit Only)`, `(Exit & Freeze)`, `WebView`, `Custom Tabs`), and `btn_reset_to_makkah` displays Cairo text.
* **Files to Modify:**
  * `app/src/main/res/values-ar/strings.xml`
  * `app/src/main/res/values/strings.xml` (keep default/English fallback keys in sync for any new keys added)
* **Exact Changes:**
  1. Update existing Arabic strings in `app/src/main/res/values-ar/strings.xml` to match `UX_V2_CONTRACT.md` Table 1:
     * `lock_pill_guardian_locked` → `"بإشراف المشرف"` (was `"بإشراف الوصي"`)
     * `lock_pill_cd_guardian` → `"مقفول بإشراف المشرف"`
     * `lock_name_timelock` → `"خزنة الوقت"` (was `"قفل المؤقت الصارم"`)
     * `lock_combination_and` → `"يتطلب كل الأقفال"` (remove `(AND)`)
     * `lock_combination_or` → `"يكفي أي قفل"` (remove `(OR)`)
     * `qr_emergency_bypass_title` → `"طلب فتح الطوارئ"` (unify from `"تجاوز الطوارئ"`)
     * `page_shield_reaction_exit_only` → `"إغلاق التطبيق فقط"` (remove `(Exit Only)`)
     * `page_shield_reaction_exit_freeze` → `"إغلاق وتجميد مؤقت"` (remove `(Exit & Freeze)`)
     * `curfew_play_store_blocked` / `curfew_google_search_blocked` → replace `"حظر التجول الليلي"` with `"الحظر الليلي"` and remove trailing `!`.
     * Replace `"الوصي"` / `"الرقيب"` / `"الحارس"` with `"المشرف"` across lock & accountability strings (verify each match with `rg`).
  2. Add new dedicated strings (in both `values-ar/strings.xml` and `values/strings.xml`):
     * `lock_chain_step_indicator`: `"قفل %1$d من %2$d"` (EN: `"Lock %1$d of %2$d"`)
     * `web_engine_status_light_badge`: `"خفيف على البطارية"`
     * `web_engine_status_vpn_badge`: `"كل التطبيقات"`
     * `web_dns_adblock_included_badge`: `"يحجب الإعلانات عبر DNS"`
     * `web_advanced_vpn_section_title`: `"محرك الفلترة الشاملة (VPN محلي)"`
     * `web_advanced_vpn_impact_note`: `"حماية DNS تكفي 95%؛ فعّله فقط لحظر نطاقات داخل التطبيقات • يستهلك بطارية إضافية."`
     * `web_whitelist_switch_cta`: `"وضع القائمة البيضاء الصارم"`
     * `hidden_browser_mode_all`: `"الكل (موصى به)"`
     * `hidden_browser_mode_external`: `"الروابط الخارجية"`
     * `hidden_browser_mode_internal`: `"المتصفح الداخلي"`
     * `hidden_browser_freeze_duration_label`: `"مدة التجميد (بالدقائق)"` (replaces borrowed `word_shield_freeze_duration_label`)
     * `hidden_browser_fortress_dropdown_label`: `"اختر الحصن"` (replaces borrowed `word_shield_fortress_dropdown_label`)
     * `other_prevent_clear_data_title`: `"منع مسح بيانات التطبيقات"`
     * `other_prevent_dual_apps_title`: `"منع التطبيقات المزدوجة (شاومي)"`
     * `system_apps_badge_critical`: `"حرج"`
     * `system_apps_filter_show_critical`: `"إظهار حزم النظام الحرجة"`
     * `vault_tab_active`: `"الأقفال النشطة (%1$d)"`
     * `vault_tab_keys`: `"مفاتيحي (%1$d)"`
     * `vault_tab_emergency`: `"الطوارئ"`
* **Cross-Layer Check:** Verify no XML format specifiers (`%1$s`, `%1$d`) were broken when editing existing strings.
* **Unit Tests to Add/Update:** Run existing localization/resource tests.
* **Verification Command:**

  ```bash
  ./gradlew compileDebugSources lintDebug
  ```

---

### Task 1.2 — Upgrade `HisnLockPillView` (Hub Hide-When-Unlocked + Sub-Screen `18dp` Faint Icon + Unified Guardian Click)

* **Problem:** `HisnLockPillView` currently renders a visible bordered capsule with text `"قفل"` even when `LockBadgeState.UNLOCKED`, creating severe visual clutter (7–10 pills per screen) and squeezing Arabic labels. Additionally, `GUARDIAN_LOCKED` disables clicks (`isClickable = false`) whereas `GUARDIAN_HARD_LOCKED` remains clickable.
* **Files to Modify:**
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/gate/ui/HisnLockPillView.kt`
  * `app/src/main/res/layout/view_hisn_lock_pill.xml`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/gate/ui/SelfControlOptionLockHelper.kt`
* **Exact Changes:**
  1. In `HisnLockPillView.kt`:
     * Add `hideWhenUnlocked: Boolean = false` parameter (default `false` for backward compatibility) to `RenderedPillSignature`, `bindForTarget(...)`, and `bindState(...)`.
     * In `bindState(...)` for `LockBadgeState.UNLOCKED`:
       * If `hideWhenUnlocked == true`: set `this.isVisible = false` and return early.
       * Otherwise (`hideWhenUnlocked == false`, i.e., sub-screens): set `this.isVisible = true`, remove capsule border (`capsule.background = null`), size `iconView` to `18dp × 18dp` (when `showUnlockedLabel == false`), set `iconView.alpha = 0.50f`, and hide `labelView` (`labelView.isVisible = false` unless `showUnlockedLabel == true` for toolbar page lock).
     * For ALL locked states (`LOCKED_STANDARD`, `LOCKED_TIMELOCK`, `DELAY_*`, `EMERGENCY_PENDING`, `GUARDIAN_*`):
       * Ensure `this.isVisible = true`, restore `iconView` size to `14dp × 14dp`, and render the full colored capsule (`bg_app_badge_*` / `bg_lock_pill_guardian`).
     * In `LockBadgeState.GUARDIAN_LOCKED`: set `isClickable = true` and `isFocusable = true` (matching `GUARDIAN_HARD_LOCKED`) so tapping it consistently opens `GuardianLockedInfoDialogFragment` explaining who locked it.
  2. In `SelfControlOptionLockHelper.kt`:
     * Add `hideWhenUnlocked: Boolean = false` parameter to `AttachedPill` and `attachTargetLockPill(...)` (default `false`), forwarding it to `pill.bindForTarget(...)` and `refreshAllAttachedPills()`.
     * In `attachTargetLockPill(...)`'s click listener: handle `LockBadgeState.GUARDIAN_LOCKED` identically to `GUARDIAN_HARD_LOCKED` by showing `GuardianLockedInfoDialogFragment` with `isHardLocked = true`.
* **Cross-Layer Check:** Confirm `view_hisn_lock_pill.xml` preserves `48dp` minimum touch target on the outer `HisnLockPillView` `FrameLayout` even when the inner unlocked icon is `18dp` without background.
* **Unit Tests to Add/Update:**
  * Update/add cases in `app/src/test/java/com/drmohammed/antiporn/ui/control/gate/ui/SelfControlOptionLockHelperTest.kt`:
    * `attachTargetLockPill_hideWhenUnlocked_hidesUnlockedAndShowsWhenLocked`
    * `attachTargetLockPill_subScreenUnlocked_usesFaintIconWithoutLabel`
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.ui.control.gate.*"
  ```

---

### Task 1.3 — Add Multi-Lock Chain Step Progress Indicator (`قفل ١ من ٣`) in `SelfControlOptionLockHelper`

* **Problem:** When a user weakens multiple locked options on a draft screen and taps Save, `SelfControlOptionLockHelper.runNextInChain` (lines 408–425) opens sequential unlock dialogs one after another without telling the user how many locks remain.
* **Files to Modify:**
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/gate/ui/SelfControlOptionLockHelper.kt`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/gate/engine/SelfControlGuard.kt` (inspect exact signature of `requireUnlockForTarget`)
* **Exact Changes:**
  1. Inspect `SelfControlGuard.requireUnlockForTarget(...)`. Add an optional parameter `stepBadgeText: String? = null` (default `null` so all existing callers and mocks compile untouched).
  2. In `SelfControlOptionLockHelper.runNextInChain(chain, allTargets, index)`:
     * When `allTargets.size > 1`, compute `val stepText = activity?.getString(R.string.lock_chain_step_indicator, index + 1, allTargets.size)`.
     * Pass `stepText` into `requestTargetUnlock` (or show it cleanly in the unlock dialog header/subtitle and via `HisnFeedback` info banner if a lock dialog does not expose a custom subtitle).
  3. Ensure `stepIndex` and `totalSteps` survive configuration changes via `PendingStateStore` (`saveInstanceState` / `reattachPendingUnlocks`).
* **Cross-Layer Check:** Verify `SelfControlOptionLockHelper`'s `@VisibleForTesting internal constructor` keeps default/backward-compatible lambda signatures so existing unit tests do not break.
* **Unit Tests to Add/Update:**
  * `app/src/test/java/com/drmohammed/antiporn/ui/control/gate/ui/SelfControlOptionLockHelperTest.kt`:
    * `interceptSaveWithWeakeningDiff_multipleLockedTargets_emitsStepProgressInOrder`
    * `interceptSaveWithWeakeningDiff_singleLockedTarget_omitsStepBadge`
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelperTest"
  ```

---

### Task 1.4 — Split `SelfControlLockSettingsActivity` into 3 Clean Tabs (Active / Keys / Emergency)

* **Problem:** `activity_self_control_lock_settings.xml` (753 lines) mixes 3 unrelated concerns in a single long scroll: live active lock monitoring, 4 reusable key managers, and the shared emergency delay policy.
* **Files to Modify:**
  * `app/src/main/res/layout/activity_self_control_lock_settings.xml`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/gate/ui/SelfControlLockSettingsActivity.kt`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/gate/ui/SelfControlLockSettingsRenderer.kt`
* **Exact Changes:**
  1. Add a Material 3 `MaterialButtonToggleGroup` (singleSelection=true, selectionRequired=true) directly below the compact summary header in `activity_self_control_lock_settings.xml` with 3 buttons:
     * `btnVaultTabActive` (`@string/vault_tab_active`)
     * `btnVaultTabKeys` (`@string/vault_tab_keys`)
     * `btnVaultTabEmergency` (`@string/vault_tab_emergency`)
  2. Group existing views cleanly into 3 containers (`layoutVaultTabActive`, `layoutVaultTabKeys`, `layoutVaultTabEmergency`) without changing any inner control IDs or business logic:
     * **Tab 1 (`layoutVaultTabActive`):** `cardActiveLocks` + live countdown rows. Default selected tab when `activeLocks.isNotEmpty()`; if `activeLocks.isEmpty()`, default to **Tab 2 (`layoutVaultTabKeys`)** so new users land directly on key setup.
     * **Tab 2 (`layoutVaultTabKeys`):** The 4 reusable key cards (QR, NFC, 15-char Secret Code with preserved Legacy PIN migration row, Willpower Window) + compact built-in conditions summary card.
     * **Tab 3 (`layoutVaultTabEmergency`):** Shared emergency delay chips (`12h–30d`) + custom hours input + exclusion note.
  3. Persist `selectedTabIndex` in `onSaveInstanceState`. Update tab counts dynamically in `SelfControlLockSettingsRenderer`.
* **Cross-Layer Check:** Verify `DESIGN_SYSTEM.md` rules (semantic `?attr/*`, `TextAppearance.Hisn.*`, Start/End margins, `HisnFeedback` on emergency delay save).
* **Unit Tests to Add/Update:**
  * `app/src/test/java/com/drmohammed/antiporn/ui/control/gate/ui/SelfControlLockSettingsViewModelTest.kt` (verify existing tests pass untouched).
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsViewModelTest"
  ```

---

## Phase B: P1 — Web & Network Redesign & Curiosity Footgun Elimination

### Task 1.5 — Redesign `WebFilterSettingsActivity` (DNS-First Hierarchy + Isolated Local VPN + Progressive Whitelist)

* **Problem:** `WebFilterSettingsActivity` exposes `switchFullSystemFilter` («تطبيق القواعد على كل التطبيقات») without warning that it starts a battery-draining Local VPN, hides `switchBlockAds` behind Local VPN (pushing users to enable VPN just for ad-blocking even when AdGuard/Control D already blocks ads via Private DNS), puts Whitelist (`حظر الكل باستثناء...`) at equal visual weight to Blocklist, and displays 10 always-visible lock pills.
* **Files to Modify:**
  * `app/src/main/res/layout/activity_web_filter_settings.xml`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/web/WebFilterSettingsActivity.kt`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/web/WebFilterViewModel.kt`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/web/WebFilterOptionLockDelegate.kt`
* **Exact Changes:**
  1. **Engine Status Banner (`cardEngineStatus`):**
     * Add a concise status badge (`tvEngineStatusBadge`): `"خفيف على البطارية"` (`?attr/colorSuccessContainer`) in `LIGHT_PRIVATE_DNS` mode, switching to `"كل التطبيقات"` (`?attr/colorCautionContainer`) in `LOCAL_VPN` mode.
  2. **DNS Card (`layoutDnsSummaryRow`):**
     * Display `tvDnsAdblockBadge` (`@string/web_dns_adblock_included_badge`, `Widget.Hisn.Card.Badge` / `StatusSuccess` tint) whenever the active DNS provider is `ADGUARD_FAMILY` or `CONTROL_D` so users immediately see ad-blocking is active without Local VPN.
  3. **Website Rules Card (`web_card_content_title`):**
     * Replace the equal-weight `toggleGroupSiteMode` with a primary Blocklist presentation + a secondary progressive action row at the bottom of the card (`btnSwitchToWhitelistMode` / `tvWhitelistSwitchHint`).
     * When switching from Blocklist → Whitelist, require confirmation dialog AND prevent saving an empty whitelist in `WebFilterViewModel.saveChanges()` (emit a `HisnFeedback` WARNING if whitelist is empty).
     * Remove the duplicate `layoutWhitelistBrowserNotice` text when `WebsiteRulesBottomSheet` already shows it.
  4. **Installed Browsers Summary Card (`cardInstalledBrowsersSummary`):**
     * Render a horizontal cluster of up to 4 real browser app icons (`pm.getApplicationIcon`) with tiny green/amber compliance dots beside the summary count (keep fallback text for `isRemote = true`).
  5. **Collapsible Advanced Section (`layoutAdvancedSection`, collapsed by default):**
     * Wrap `switchFullSystemFilter`, `layoutBlockAdsRow`, and `switchLocalVpnFallback` inside a dedicated `Widget.Hisn.Card.Subtle` container titled `@string/web_advanced_vpn_section_title` with `@string/web_advanced_vpn_impact_note` directly beneath the switch title.
  6. **Smart Sticky Save Bar (`cardBottomBarWebFilter`):**
     * Show `cardBottomBarWebFilter` **only when `uiState.hasUnsavedChanges == true`** (`isVisible = state.hasUnsavedChanges`), eliminating permanent bottom chrome when clean.
  7. **Faint `18dp` Lock Icons:**
     * Ensure all 10 option pills in `WebFilterOptionLockDelegate` pass `showUnlockedLabel = false` and `hideWhenUnlocked = false` (only the toolbar page lock keeps `showUnlockedLabel = true`).
     * Ensure subtitle `TextView`s next to lock pills set `android:maxLines="2"` and `android:ellipsize="end"`.
* **Cross-Layer Check:** Verify `isRemote = true` works cleanly with all changes and still sends a single policy bundle on Save.
* **Unit Tests to Add/Update:**
  * `app/src/test/java/com/drmohammed/antiporn/ui/control/web/WebFilterViewModelTest.kt`:
    * `saveChanges_whitelistModeWithEmptyList_blocksSaveAndEmitsWarning`
    * `uiState_adguardOrControlD_exposesDnsAdblockBadge`
  * `app/src/test/java/com/drmohammed/antiporn/ui/control/web/WebFilterOptionLockDelegateTest.kt`
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.ui.control.web.*"
  ```

---

### Task 1.6 — Fix `InstalledBrowsersAdapter` & Upgrade `WebsiteRulesAdapter` (Real Icons, No Raw Package Names, Working Expand/Collapse)

* **Problem:** `InstalledBrowsersAdapter.kt` (line 48 & 72) displays raw `packageName` to non-technical users, and its badge text says «غير مُدار — اضغط لتخصيص الحماية» while `rgBrowserReaction` is always permanently expanded with no click-to-expand toggle. `WebsiteRulesAdapter` uses a generic globe icon for every domain.
* **Files to Modify:**
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/web/InstalledBrowsersAdapter.kt`
  * `app/src/main/res/layout/item_installed_browser_row.xml`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/web/WebsiteRulesAdapter.kt`
  * `app/src/main/res/layout/item_filtered_url.xml`
  * `app/src/main/res/layout/bottom_sheet_website_rules.xml`
* **Exact Changes:**
  1. In `item_installed_browser_row.xml` & `InstalledBrowsersAdapter.kt`:
     * Set `tvBrowserPackage.isVisible = false` (hide raw package ID from standard users; keep view or remove from layout cleanly).
     * Track `private val expandedPackages = mutableSetOf<String>()` in `InstalledBrowsersAdapter`.
     * For `BrowserComplianceTier.UNMANAGED`: set `rgBrowserReaction.isVisible = item.packageName in expandedPackages`, and toggle expansion on `root.setOnClickListener` with `notifyItemChanged(bindingAdapterPosition)`.
  2. In `WebsiteRulesAdapter.kt`:
     * Add a lightweight pure-Kotlin helper `resolveBrandMonogram(domain: String)` mapping well-known domains (`youtube.com`, `x.com`/`twitter.com`, `tiktok.com`, `instagram.com`, `facebook.com`, `reddit.com`, `t.me`/`telegram.org`) to a clean circular monogram/brand badge while falling back to `ic_globe` for custom domains.
  3. In `bottom_sheet_website_rules.xml`:
     * Update button text from `"تأكيد القائمة"` to `"تطبيق في المسودة"` so users clearly know they still press Save on the parent screen.
* **Cross-Layer Check:** Ensure RTL margins (`layout_marginStart`/`End`) and `TextAppearance.Hisn.*` are preserved in all modified item XMLs.
* **Unit Tests to Add/Update:**
  * `app/src/test/java/com/drmohammed/antiporn/ui/control/web/WebsiteRulesListBuilderTest.kt` (verify list building & brand resolution).
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.ui.control.web.*"
  ```

---

### Task 1.7 — Clean Up `HiddenBrowserShieldSettingsActivity` (Arabic Mode Labels, Preset Freeze Chips, Dedicated Strings, Hide Raw Package Name)

* **Problem:** `item_hidden_browser_selected_app.xml` shows raw technical buttons (`WebView`, `Custom Tabs`) and raw `packageName`, `HiddenBrowserShieldSettingsActivity` allows unbounded `1–1440` minute freeze entry without quick presets, and borrows `word_shield_*` string keys.
* **Files to Modify:**
  * `app/src/main/res/layout/item_hidden_browser_selected_app.xml`
  * `app/src/main/java/com/drmohammed/antiporn/hiddenbrowser/ui/HiddenBrowserSelectedAppsAdapter.kt`
  * `app/src/main/res/layout/activity_hidden_browser_shield_settings.xml`
  * `app/src/main/java/com/drmohammed/antiporn/hiddenbrowser/ui/HiddenBrowserShieldSettingsActivity.kt`
  * `app/src/main/java/com/drmohammed/antiporn/hiddenbrowser/ui/HiddenBrowserSummaryCardBinder.kt`
* **Exact Changes:**
  1. In `item_hidden_browser_selected_app.xml` & `HiddenBrowserSelectedAppsAdapter.kt`:
     * Hide raw `packageName` from the row.
     * Replace toggle button labels with `@string/hidden_browser_mode_all`, `@string/hidden_browser_mode_external`, and `@string/hidden_browser_mode_internal`.
  2. In `activity_hidden_browser_shield_settings.xml` & `HiddenBrowserShieldSettingsActivity.kt`:
     * Replace borrowed `word_shield_freeze_duration_label` and `word_shield_fortress_dropdown_label` with dedicated `@string/hidden_browser_*` keys from Task 1.1.
     * Add a `ChipGroup` of preset freeze durations (`5 د`, `15 د`, `30 د`, `1 س`, `مخصص`) above the custom duration input; show the numeric input only when `مخصص` is selected, and display a concise inline caution badge if duration `> 120` minutes.
     * Add `OnBackPressedCallback` unsaved-changes confirmation dialog (if not already present) and show the sticky save bar only when `hasUnsavedChanges == true`.
  3. In `HiddenBrowserSummaryCardBinder.kt`:
     * Replace borrowed `word_shield_engine_status_*` string keys with dedicated `hidden_browser_engine_status_*` keys.
* **Cross-Layer Check:** Preserve `HiddenBrowserBlockMode` enum values and `HiddenBrowserShieldConfig` JSON serialization untouched.
* **Unit Tests to Add/Update:**
  * `app/src/test/java/com/drmohammed/antiporn/hiddenbrowser/HiddenBrowserShieldConfigTest.kt`
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.hiddenbrowser.*"
  ```

---

## Phase C: P1 — High-Risk Curiosity Footgun Fixes (`OtherSettings`, `SystemApps`, `PageShield`)

### Task 1.8 — `OtherSettingsActivity`: UI-Only Polarity Inversion + Local Instant Save with Pre-Change Lock Guard

* **Problem:** `switchAllowAppsDataClearing` and `switchAllowDualApps` have inverted polarity (ON = weakens protection, opposite to the rest of the app), causing users who turn on all switches to accidentally open bypass holes. Also, local simple toggles require a redundant bottom Save button, while `btnResetToMakkah` has a stale ID/name.
* **Files to Modify:**
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/other/OtherSettingsActivity.kt`
  * `app/src/main/java/com/drmohammed/antiporn/ui/control/other/OtherSettingsOptionLockDelegate.kt`
  * `app/src/main/res/layout/activity_other_settings.xml`
* **Exact Changes:**
  1. **UI-Only Inversion (CRITICAL BACKWARD-COMPATIBILITY GUARD):**
     * In `activity_other_settings.xml`: update titles to `@string/other_prevent_clear_data_title` («منع مسح بيانات التطبيقات») and `@string/other_prevent_dual_apps_title` («منع التطبيقات المزدوجة (شاومي)»).
     * In `OtherSettingsActivity.kt`:
       * When binding UI from stored state:

         ```kotlin
         switchAllowAppsDataClearing.isChecked = !isClearAppDataAllowed
         switchAllowDualApps.isChecked = !isDualAppsAllowed
         ```
       * When switch changes:

         ```kotlin
         val newAllowClearData = !isChecked // UI ON ("Prevent") == stored allow=false
         ```
       * **NEVER** change `DevicePolicyBundle.allowAppsDataClearing`, `allowDualApps`, or `PolicyWeakeningDiffEvaluator` field semantics!
  2. **Save Model Split (Local Instant Save vs Remote Smart Draft):**
     * When `!isRemote`:
       * Hide the bottom save bar (`btnSaveOtherSettingsChanges` container `isVisible = false`) and disable `backPressedCallback`.
       * On each toggle/timezone change: check `PolicyWeakeningDiffEvaluator` for that single option. If weakening, run **Pre-change lock guard** (`lockDelegate.interceptSingleWeakening(targetId)`); if denied/cancelled, revert the switch state cleanly (`isProgrammaticUpdate = true`). If allowed or strengthening, persist immediately via `PolicyRepository` and show `HisnFeedback.show(..., SUCCESS)`.
     * When `isRemote == true`:
       * Keep **Smart Draft** mode: show bottom save bar only when `hasUnsavedChanges() == true`, keep `backPressedCallback` discard guard, and send the full bundle on Save.
  3. **Resource Cleanup:** Ensure `btnResetToMakkah` displays the consistent default timezone label without changing any persisted timezone key (`CurfewConfig.DEFAULT_TIMEZONE_ID`).
* **Cross-Layer Check:** Verify `PolicyWeakeningDiffEvaluator.evaluateOtherSettings(...)` still detects weakening accurately (turning OFF «منع مسح البيانات» sets `allowClearData = true` = weakening → triggers `OTHER_CLEAR_DATA` pre-change lock!).
* **Unit Tests to Add/Update:**
  * Add pure helper unit test in `app/src/test/java/com/drmohammed/antiporn/ui/control/gate/engine/PolicyWeakeningDiffEvaluatorTest.kt` verifying UI-only inversion mapping (`preventChecked = false` → `allowFlag = true` → weakening detected).
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluatorTest"
  ```

---

### Task 1.9 — `SystemAppsManagerActivity`: Hide Critical Packages by Default + Visible Danger Badge + Smart Draft Save

* **Problem:** `SystemAppsManagerActivity` exposes every critical Android system package with an immediate-apply freeze toggle and no pre-tap danger indicator, creating a severe device-bricking footgun.
* **Files to Modify:**
  * `app/src/main/java/com/drmohammed/antiporn/provisioning/ui/SystemAppsManagerActivity.kt`
  * `app/src/main/java/com/drmohammed/antiporn/provisioning/ui/SystemAppsManagerViewModel.kt` (inspect exact class name)
  * `app/src/main/res/layout/activity_system_apps_manager.xml`
  * `app/src/main/res/layout-land/activity_system_apps_manager.xml`
  * `app/src/main/res/layout/item_system_app.xml`
* **Exact Changes:**
  1. In `item_system_app.xml` and adapter:
     * Add a visible red badge `tvCriticalBadge` (`@string/system_apps_badge_critical`, `?attr/colorDangerContainer` / `?attr/colorOnDangerContainer`) whenever `item.isCritical == true`, shown **before** the user touches the toggle.
  2. In `activity_system_apps_manager.xml` (and `layout-land/`) + ViewModel:
     * Add a default-OFF filter chip `chipShowCriticalSystemApps` (`@string/system_apps_filter_show_critical`). When unchecked (default), filter out `isCritical == true` packages (unless already frozen so users can always unfreeze them!).
  3. Convert toggle execution from immediate freeze to **Smart Draft**:
     * Toggling a switch updates `pendingChanges: Map<String, Boolean>` in ViewModel instead of freezing immediately.
     * Show a `Widget.Hisn.Card.StickyBar` at the bottom **only when `pendingChanges.isNotEmpty()`** with `"حفظ التغييرات (%d)"` and `"تراجع"` buttons.
     * Add `OnBackPressedCallback` unsaved-changes discard dialog.
* **Cross-Layer Check:** Verify `layout-land/activity_system_apps_manager.xml` stays in sync with all new view IDs (zero `NullPointerException` on landscape rotation).
* **Unit Tests to Add/Update:**
  * `app/src/test/java/com/drmohammed/antiporn/provisioning/ui/SystemAppsManagerViewModelTest.kt`:
    * `defaultFilter_hidesCriticalNonFrozenPackages_keepsFrozenCriticalPackagesVisible`
    * `togglePackage_recordsDraftChangeWithoutImmediateExecution`
    * `discardDraft_clearsPendingChanges`
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.provisioning.ui.SystemAppsManagerViewModelTest"
  ```

---

### Task 1.10 — `PageShieldSettingsActivity`: Remove Duplicate Hidden Browser Card, Fix Silent Freeze Validation, Add Back Guard

* **Problem:** `PageShieldSettingsActivity` duplicates `includeHiddenBrowserSummary` (which belongs exclusively in `WebFilterSettingsActivity`), silently saves stale values when `etFreezeDuration` is blank/invalid, lacks an unsaved-changes back guard, and keeps all 4 apps expanded by default.
* **Files to Modify:**
  * `app/src/main/res/layout/activity_page_shield_settings.xml`
  * `app/src/main/java/com/drmohammed/antiporn/pageshield/ui/PageShieldSettingsActivity.kt`
  * `app/src/main/java/com/drmohammed/antiporn/pageshield/ui/PageShieldSettingsViewModel.kt`
  * `app/src/main/java/com/drmohammed/antiporn/pageshield/ui/adapter/PageShieldAppsAdapter.kt`
* **Exact Changes:**
  1. Remove `includeHiddenBrowserSummary` from `activity_page_shield_settings.xml` and its unused `hiddenBrowserLauncher` / `HiddenBrowserSummaryCardBinder` binding from `PageShieldSettingsActivity.kt`.
  2. Fix `etFreezeDuration` validation:
     * Track per-app validation state in `PageShieldSettingsViewModel` (e.g., `hasValidationErrors: Boolean`).
     * When `reaction == EXIT_AND_FREEZE` and input is blank or outside `1..1440`, set field error AND block `saveSettings()` with `HisnFeedback.show(..., WARNING)` instead of silently saving the old value.
  3. Add `OnBackPressedCallback` checking `viewModel.uiState.value.hasUnsavedChanges` and showing `ConfirmActionDialogFragment` to discard or continue editing.
  4. Show the sticky save bar (`btnSavePageShieldSettings` container) **only when `hasUnsavedChanges == true`**.
* **Cross-Layer Check:** Verify `isRemote = true` continues to work cleanly and `PageShieldAppsAdapter` supports collapsing inactive apps cleanly without breaking existing bindings.
* **Unit Tests to Add/Update:**
  * `app/src/test/java/com/drmohammed/antiporn/pageshield/PageShieldUnitTest.kt`:
    * `validateFreezeDuration_blankOrOutOfRange_blocksSave`
* **Verification Command:**

  ```bash
  ./gradlew testDebugUnitTest --tests "com.drmohammed.antiporn.pageshield.*"
  ```

---

## Phase D: Final Verification, Governance Audit & Human Smoke-Test

### Task 1.11 — Full Phase 1 Regression & Design System Audit Gate

* **Verification Commands (MUST ALL PASS WITH 0 ERRORS / 0 MATCHES):**

  ```bash
  # 1. Design System automated governance checks (0 matches required)
  rg '#[0-9A-Fa-f]{6,8}' app/src/main/res/layout app/src/main/res/layout-land
  rg 'hisn_palette_' app/src/main/res/layout app/src/main/res/layout-land app/src/main/java
  rg 'android:textSize=|@font/tajawal' app/src/main/res/layout app/src/main/res/layout-land
  rg 'android:(layout_margin|padding|drawable|layout_alignParent|layout_to)(Left|Right)' app/src/main/res/layout app/src/main/res/layout-land
  
  # 2. Full Android build, lint, and unit test suite
  ./gradlew compileDebugSources
  ./gradlew lintDebug
  ./gradlew testDebugUnitTest
  ./gradlew assembleDebug
  ```

### Human Smoke-Test Checklist (On Real Device — `360dp–390dp` RTL + Light/Dark Mode)

* \[ \] **Lock Pills:** Sub-screens show subtle `18dp` faint lock icons when unlocked, transforming into full colored pills when locked, with zero Arabic subtitle truncation.
* \[ \] **Multi-Lock Chain:** Weakening 2+ locked options in `WebFilterSettingsActivity` and tapping Save displays `قفل ١ من ٢` then `قفل ٢ من ٢`.
* \[ \] **Lock Vault Tabs:** `SelfControlLockSettingsActivity` opens cleanly into 3 tabs (`الأقفال النشطة` / `مفاتيحي` / `الطوارئ`) and preserves active tab on rotation.
* \[ \] **Web Filter & Local VPN Guard:** DNS card shows `يحجب الإعلانات عبر DNS` with AdGuard/Control D; Local VPN stays collapsed under Advanced with battery impact note; Sticky Save Bar appears only after a change.
* \[ \] **Installed Browsers:** Raw `packageName` is hidden; tapping an unmanaged browser expands/collapses its reaction options.
* \[ \] **OtherSettings UI-Only Inversion:** Existing user with `allowAppsDataClearing = false` sees «منع مسح بيانات التطبيقات» **ON** after upgrade; toggling it OFF triggers `OTHER_CLEAR_DATA` pre-change lock guard and saves immediately locally (while remaining draft-based in `isRemote = true`).
* \[ \] **SystemApps Footgun Guard:** Critical system packages are hidden by default behind the filter chip, show a red `حرج` badge when revealed, and require explicit Save in the sticky bar.
* \[ \] **PageShield:** Hidden Browser duplicate card is gone, blank freeze duration blocks Save with error, and pressing Back with unsaved changes prompts confirmation.
