# Hisn Design System & UX V2 Contract (v2.0 — Single Source of Truth)

> Verified verbatim against commit `841f1ba4` (`dr-mohammed-hamed/hisn-nofap`). Mandatory for all UI, XML, Kotlin, and string changes.

## 1. Top 10 Non-Negotiable Rules (Pre-Flight Checklist)

 1. **Semantic Tokens Only**: Use `?attr/*` (Material 3 + `HisnTheme`); NEVER write raw Hex (`#RRGGBB`) or `@color/hisn_palette_*` in layouts or Kotlin UI code.
 2. **Typography Scale Only**: Apply `@style/TextAppearance.Hisn.*` exclusively; NEVER set raw `android:textSize` or `@font/tajawal` in layout XML (`@font/hisn_font_primary` is the single font switch).
 3. **Strict RTL Logical Props**: Use `Start`/`End` (`paddingStart`, `layout_marginEnd`, `textAlignment="viewStart"`); NEVER use `Left`/`Right`. Force `android:textDirection="ltr"` on URLs, domains, and phone/code inputs.
 4. **Anti-Truncation (`360dp–390dp`)**: Wrap flexible Arabic text in `0dp` + `layout_weight="1"` or `ConstraintLayout` `0dp` + `app:layout_constrainedWidth="true"` + `maxLines` + `ellipsize="end"`. Use `Flow` for multi-badge rows.
 5. **XML + ViewBinding Mandatory**: Build all new/refactored UI in XML with ViewBinding; NEVER construct screens or cards programmatically in Kotlin (exception: `createGateStepBadgeView` inside dialog builders).
 6. **Lock Pill Visibility Contract**: Primary hubs pass `hideWhenUnlocked = true`; sub-screen option rows pass `hideWhenUnlocked = false` (`18dp`, `0.78f` alpha, `1dp` border); toolbar page locks use `bindToolbarPageLock` (`showUnlockedLabel = true`, `14dp`, `0.65f` alpha).
 7. **Save & Interception Law**: Simple local toggles save immediately with `interceptWeakeningAction` (Pre-change guard). Complex local forms or `isRemote = true` screens use a draft + Smart Sticky Save Bar (`isVisible = dirty`) + `OnBackPressedCallback` unsaved guard + `قفل %1$d من %2$d` chain progress.
 8. **Curiosity-Footgun & Polarity (80/20)**: Keep developer diagnostics and niche options collapsed/gated. Never invert persisted DB/Firestore flags—invert UI-only via `OtherSettingsUiPolarity` (`ON = منع / Protected`).
 9. **Off-Main-Thread & Binder Safety**: Compute hub summaries and lock/policy I/O on `Dispatchers.IO`/`Dispatchers.Default`. Pass remote `DevicePolicyBundle` via `RemotePolicyHandoffCache` (`EXTRA_POLICY_HANDOFF_TOKEN`, 48K-char inline cap) and use `EXTRA_IS_REMOTE`.
10. **Immutable IDs & Glossary Sync**: Never rename/delete canonical `LockTargetIds` strings. Mirror every Arabic string edit in both `values/strings.xml` and `values-ar/strings.xml`, and pass all 5 `rg` Audit Gates before commit.

---

## 2. Verified Visual Tokens & RTL Rules

### 2.1 Theme & 3-Tier Color Architecture

* **Base Theme**: `Theme.Antiporn` (parent `Theme.Material3.DayNight.NoActionBar`, `dynamicColorThemeOverlay = @null`).
* **Tier 1 (`res/values/colors_palette.xml`)**: Raw palette (`hisn_palette_<family>_<step>`). Strictly internal to `colors.xml` and `themes.xml`.
* **Tier 2 (`res/values/colors.xml`, `res/values-night/colors.xml`)**: Semantic Day/Night mappings (`md_theme_light_*`, `md_theme_dark_*`, `status_*`, `shield_*`, `nav_*`).
* **Tier 3 (`res/values/attrs.xml`, `themes.xml`, `values-night/themes.xml`)**: Public `?attr/*` contract consumed by layouts and Kotlin.

| Category | Verified `?attr/*` Attributes (Literal Names) | Usage Rule |
| :--- | :--- | :--- |
| **Surfaces & Canvas** | `?attr/colorSurface`, `?attr/colorSurfaceContainerLowest`, `?attr/colorSurfaceContainerLow`, `?attr/colorSurfaceContainer`, `?attr/colorSurfaceContainerHigh`, `?attr/colorSurfaceContainerHighest`, `?attr/colorSurfaceVariant` | Screen canvas = `colorSurface`; standard cards = `colorSurfaceContainer`; subtle nested panels = `colorSurfaceContainerLow`; chips/badges/inputs = `colorSurfaceContainerHigh`. |
| **Ink & Outlines** | `?attr/colorOnSurface`, `?attr/colorOnSurfaceVariant`, `?attr/colorOutline`, `?attr/colorOutlineVariant` | Primary text = `colorOnSurface`; secondary/captions = `colorOnSurfaceVariant`; standard `1dp` borders/dividers = `colorOutlineVariant`. |
| **Brand & Accent** | `?attr/colorPrimary`, `?attr/colorOnPrimary`, `?attr/colorPrimaryContainer`, `?attr/colorOnPrimaryContainer`, `?attr/colorSecondary`, `?attr/colorOnSecondary`, `?attr/colorSecondaryContainer`, `?attr/colorOnSecondaryContainer`, `?attr/colorTertiary`, `?attr/colorTertiaryContainer`, `?attr/colorOnTertiaryContainer` | Primary Teal (`teal_700`/`teal_400`), Secondary Sky (`sky_600`/`sky_400`), Tertiary Amber (`amber_500`/`amber_400`). `colorOnTertiary` is not explicitly overridden. |
| **Status (`HisnTheme`)** | `?attr/colorSuccess`, `?attr/colorSuccessContainer`, `?attr/colorOnSuccessContainer`, `?attr/colorCaution`, `?attr/colorCautionContainer`, `?attr/colorOnCautionContainer`, `?attr/colorDanger`, `?attr/colorOnDanger`, `?attr/colorDangerContainer`, `?attr/colorOnDangerContainer` | No `colorInfo`, `colorLock*`, or `colorGuardian*` attrs exist in `attrs.xml`. Lock pills reuse `?attr/colorPrimary`, `?attr/colorOutlineVariant`, `?attr/colorOnSurfaceVariant`, and status attrs. |
| **Hero Shield (Immutable Dark)** | `?attr/colorHeroSurface`, `?attr/colorHeroStroke`, `?attr/colorHeroAccent`, `?attr/colorHeroAccentContainer`, `?attr/colorHeroOnSurface`, `?attr/colorHeroOnSurfaceVariant` | Identical dark emerald-slate identity in both Day and Night modes. |
| **Feedback (`HisnFeedback`)** | `?attr/colorFeedbackSurface`, `?attr/colorFeedbackOnSurface`, `?attr/colorFeedbackActionSuccess`, `?attr/colorFeedbackActionPrimary`, `?attr/colorFeedbackActionCaution` | Consumed exclusively by `HisnFeedback` Snackbars (`ERROR` uses `colorDanger`/`colorOnDanger`). |
| **Floating Glass Nav** | `?attr/colorNavGlassSurface`, `?attr/colorNavGlassStroke`, `?attr/colorNavGlassHighlight`, `?attr/colorNavPillFill`, `?attr/colorNavPillStroke`, `?attr/colorNavItemActive`, `?attr/colorNavItemInactive`, `?attr/colorNavScrimBottom`, `?attr/colorNavScrimMid`, `?attr/colorNavShadow` | Consumed by `HisnFloatingNavBar` and nav drawables; auto-swaps via `values-night/colors.xml`. |

#### Day / Night Anchor Reference (Read-Only — Always Consume via `?attr/*`)

| Semantic Token | Day (`values/themes.xml`) | Night (`values-night/themes.xml`) |
| :--- | :--- | :--- |
| `?attr/colorSurface` / `colorSurfaceContainer` | `slate_60` (`#FFF3F6FA`) / `white` (`#FFFFFFFF`) | `dark_canvas` (`#FF090D14`) / `dark_card` (`#FF121824`) |
| `?attr/colorOnSurface` / `colorOnSurfaceVariant` | `slate_950` (`#FF0F172A`) / `slate_600` (`#FF475569`) | `slate_100` (`#FFF1F5F9`) / `slate_400` (`#FF94A3B8`) |
| `?attr/colorPrimary` / `colorPrimaryContainer` | `teal_700` (`#FF0F766E`) / `teal_tint_light` (`#FFDFF6F0`) | `teal_400` (`#FF2DD4BF`) / `teal_900` (`#FF134E4A`) |
| `?attr/colorSuccess` / `colorCaution` / `colorDanger` | `emerald_800` / `amber_800` / `red_700` | `emerald_400` / `amber_400` / `red_400` |
| `?attr/colorHeroSurface` / `colorHeroAccent` | `slate_925` (`#FF11161F`) / `emerald_500` (`#FF26E07F`) | Immutable (identical to Day) |

### 2.2 Typography Scale (`values/type.xml` & `values-v28/type.xml`)

All styles inherit `Base.TextAppearance.Hisn` (`@font/hisn_font_primary` -> Tajawal, `includeFontPadding="false"`, `letterSpacing="0"`). No `textColor` is baked into `TextAppearance.Hisn.*`—always pair with `?attr/colorOnSurface*`.

| Style Name | Size / LineHeight | Weight / Extras | Typical Role |
| :--- | :--- | :--- | :--- |
| `TextAppearance.Hisn.DisplayLarge` | `34sp` / `44sp` | Bold | Hero counters, major empty states |
| `TextAppearance.Hisn.DisplayMedium` | `24sp` / `34sp` | Bold | Screen hero headers |
| `TextAppearance.Hisn.HeadlineSmall` | `20sp` / `28sp` | Bold | Toolbar/section headlines |
| `TextAppearance.Hisn.TitleLarge` | `18sp` / `26sp` | Bold | Sheet titles, dialog headers |
| `TextAppearance.Hisn.TitleMedium` | `16sp` / `24sp` | Bold | Card titles, primary row headings |
| `TextAppearance.Hisn.TitleSmall` | `15sp` / `22sp` | Bold | Sticky save CTA, sub-card titles |
| `TextAppearance.Hisn.BodyLarge` | `15sp` / `22sp` | Regular | Primary reading body |
| `TextAppearance.Hisn.BodyMedium` | `14sp` / `21sp` | Regular | Default body & dialog messages |
| `TextAppearance.Hisn.BodySmall` | `13sp` / `19sp` | Regular | Row subtitles, helper descriptions |
| `TextAppearance.Hisn.LabelLarge` | `14sp` / `20sp` | Bold | Primary & Destructive buttons |
| `TextAppearance.Hisn.LabelMedium` | `13sp` / `18sp` | Bold | Tonal/Outlined/Text buttons, chips, section headers |
| `TextAppearance.Hisn.LabelSmall` | `12sp` / `17sp` | Bold | Lock pill text, compact badges |
| `TextAppearance.Hisn.Caption` | `12sp` / `18sp` | Regular | Metadata, timestamps, footnotes |
| `TextAppearance.Hisn.Overline` | `11sp` / `15sp` | Bold | Step badges (`قفل ١ من N`), micro tags |
| `TextAppearance.Hisn.Micro` | `11sp` / `15sp` | Regular | Fine-print hints |
| `TextAppearance.Hisn.NumericStat` | `22sp` / `28sp` | Bold + `tnum` | KPI metrics, streak/count tiles |
| `TextAppearance.Hisn.Monospace` | `11sp` / `16sp` | `monospace` | Developer diagnostics, domains/IDs |

### 2.3 Verified `Widget.Hisn.*` Component Styles

#### Cards (`values/styles_cards.xml` & `values/styles.xml`)

| Style Name | Background / Stroke | Radius / Elevation | Intended Use |
| :--- | :--- | :--- | :--- |
| `Widget.Hisn.Card.Surface` | `?attr/colorSurfaceContainer` / `1dp` `colorOutlineVariant` | `18dp` / `0dp` | Standard card (aliases: `Widget.Hisn.Card`, `Widget.Hisn.Tile`, `Widget.Hisn.StatusRow`) |
| `Widget.Hisn.Card.InteractiveTile` | Inherits `Card.Surface` (`clickable`, `focusable`) | `18dp` / `0dp` | Tappable hub tiles & navigation cards |
| `Widget.Hisn.Card.Subtle` | `?attr/colorSurfaceContainerLow` / `1dp` `colorOutlineVariant` | `16dp` / `0dp` | Nested info panels & secondary containers |
| `Widget.Hisn.Card.Outlined` | `?attr/colorSurface` / `1dp` `colorOutlineVariant` | `18dp` / `0dp` | Flat outlined containers |
| `Widget.Hisn.Card.Elevated` | Inherits `Card.Surface` | `16dp` / `2dp` | Elevated callouts & floating cards |
| `Widget.Hisn.Card.Badge` | `?attr/colorSurfaceContainerHigh` / `0dp` | `8dp` / `0dp` | Compact inline badge containers |
| `Widget.Hisn.Card.Hero` | `?attr/colorHeroSurface` / `1dp` `colorHeroStroke` | `24dp` / `0dp` | Top shield status hero card (immutable dark) |
| `Widget.Hisn.Card.StatusSuccess` | `?attr/colorSuccessContainer` / `1dp` `colorSuccess` | `16dp` / `0dp` | Positive confirmation banners |
| `Widget.Hisn.Card.StatusWarning` | `?attr/colorCautionContainer` / `1.5dp` `colorCaution` | `16dp` / `0dp` | Caution & advisory warning banners |
| `Widget.Hisn.Card.StatusDanger` | `?attr/colorDangerContainer` / `1.5dp` `colorDanger` | `16dp` / `0dp` | Critical risk & error banners |
| `Widget.Hisn.Card.StickyBar` | `?attr/colorSurfaceContainer` / `1dp` `colorOutlineVariant` | `0dp` / `8dp` | Bottom docked Smart Sticky Save Bar |

#### Buttons, Chips, Inputs & Sheets (`styles_buttons.xml`, `styles_chips.xml`, `styles_sheets.xml`, `styles.xml`)

| Style Name | Key Spec | Intended Use |
| :--- | :--- | :--- |
| `Widget.Hisn.Button.Primary` | `minHeight=48dp`, `LabelLarge`, `cornerRadius=12dp` | Primary CTA & sticky save actions |
| `Widget.Hisn.Button.Tonal` | `minHeight=48dp`, `LabelMedium`, `cornerRadius=12dp` | Secondary emphasized actions |
| `Widget.Hisn.Button.Outlined` | `minHeight=48dp`, `LabelMedium`, `cornerRadius=12dp` | Alternative / cancel actions |
| `Widget.Hisn.Button.Destructive` | `minHeight=48dp`, `LabelLarge`, `12dp` radius; `@color/hisn_destructive_button_bg`/`_fg` (ColorStateLists in `res/color/`) | Irreversible delete / remove / reset actions |
| `Widget.Hisn.Button.Text` | `minHeight=48dp`, `LabelMedium` | Low-emphasis inline actions |
| `Widget.Hisn.FortressButton` / `.Hero` | `14dp` radius / `.Hero`: `60dp` height, `16sp`, `18dp` radius | Fortress activation CTA |
| `Widget.Hisn.Chip.Filter` | `ShapeAppearance.Hisn.Pill`, `36dp` height, `ensureMinTouchTargetSize=true`, `@color/hisn_chip_filter_*` | Horizontal filter bars |
| `Widget.Hisn.SearchInput` | Filled `colorSurfaceContainerHigh`, `16dp` corners, `endIconMode=clear_text` | Search bars (apps, websites, logs) |
| `Widget.Hisn.BottomSheet.Handle` | `44dp x 4dp`, `@drawable/bg_bottom_sheet_handle` | Top drag handle on all BottomSheets |
| `Widget.Hisn.SectionHeader` | `TextAppearance.Hisn.LabelMedium`, `?attr/colorOnSurfaceVariant` | Group section headers |
| `Widget.Hisn.SettingRow` | `minHeight=48dp`, `paddingStart/End=16dp`, `?attr/selectableItemBackground` | Interactive preference/option rows |
| `Widget.Hisn.Button.Segmented` | `minHeight=48dp`, `LabelMedium`, `@color/hisn_segmented_button_{bg,fg,stroke}` (`checked`: `colorPrimary`/`colorOnPrimary`) | `MaterialButtonToggleGroup` segmented controls across app |
| `Widget.Hisn.Toolbar` | Default `toolbarStyle` in Day/Night `Theme.Antiporn`; `TitleLarge` (`18sp Bold`), `?attr/colorOnSurface` | Global bold MaterialToolbar titles |
| `Widget.Hisn.NavigationRail.ActiveIndicator` | `56dp x 32dp`, `?attr/colorPrimaryContainer`, `Corner.Full` | Tablet/landscape navigation rail |

### 2.4 Shapes, Spacing Grid & `sw360dp` Breakpoints (`shape.xml`, `dimens.xml`)

| Token Group | Verified Names & Values |
| :--- | :--- |
| **Shapes (`shape.xml` & `themes.xml`)** | `ShapeAppearance.Hisn.Small` (`12dp`), `Medium` (`16dp`), `Large` (`18dp`), `Hero` (`24dp`), `Pill` (`50%`), `ShapeAppearance.Antiporn.RoundedAppIcon` (`10dp`) |
| **Spacing (`dimens.xml`)** | `hisn_space_xxs=4dp`, `xs=8dp`, `sm=12dp`, `md=16dp`, `lg=20dp`, `xl=24dp`, `xxl=32dp` |
| **Touch / Stroke / Icon** | `hisn_touch_min=48dp`, `hisn_control_height=48dp`, `hisn_stroke_thin=1dp`, `hisn_stroke_emphasis=1.5dp`, `hisn_icon_sm=18dp`, `md=20dp`, `lg=24dp` |
| **`values-sw360dp/dimens.xml` Upgrades** | `hisn_card_padding` `12dp->16dp`, `hisn_card_gap` `10dp->12dp`, `hisn_screen_horizontal_padding` `12dp->16dp`, `hisn_home_horizontal_padding` `12dp->20dp`, `hisn_sheet_horizontal_padding` `14dp->20dp` |

---

## 3. Standard UI Components & Anti-Truncation Patterns

### 3.1 `HisnLockPillView` (`ui/control/gate/ui/HisnLockPillView.kt` + `view_hisn_lock_pill.xml`)

* **Configuration**: Programmatic only (no custom XML attrs in `attrs.xml`). Outer `FrameLayout` enforces `48dp x 48dp` (`hisn_touch_min`) touch target around a `26dp` inner capsule (`lockPillCapsule`). Constants: `LOCKED_ICON_SIZE_DP = 14`, `UNLOCKED_ICON_SIZE_DP = 18`.
* **Entry points**: `bindForTarget(targetId, lockStore, isGuardianLocked, showUnlockedLabel, isCompactIconOnly, policy, hideWhenUnlocked)` or via `SelfControlOptionLockHelper.attachTargetLockPill(...)` / `bindToolbarPageLock(...)`.

| Surface Type | `hideWhenUnlocked` | `showUnlockedLabel` | Visible? | Border | Icon Size | Icon Alpha | Label |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| Primary Hubs (`SelfControlFragment`, `GuardianPolicyTilesViewBinder`) | `true` | any | **No** (`GONE`) | No | `18dp` | `0.50f` | No |
| Sub-Screen Option Rows (`RemoteAppManagerActivity`, `AppControlBottomSheet`, `CurfewSettingsActivity`, `FortressEditorActivity`, `AppGroupsActivity`) | `false` | `false` | **Yes** | Yes (`1dp`) | `18dp` | `0.78f` | No |
| Toolbar Page Lock (`SelfControlOptionLockHelper.bindToolbarPageLock`) | `false` | `true` | **Yes** | Yes (`1dp`) | `14dp` | `0.65f` | Yes (`!isCompactIconOnly`) |

#### `LockBadgeState` Precedence & Visual Mapping (`SelfControlLockModels.kt:271–284`)

| Precedence | `LockBadgeState` | Background / Accent | Behavior / Notes |
| :---: | :--- | :--- | :--- |
| 1 | `GUARDIAN_LOCKED` | `bg_lock_pill_guardian` + `ic_shield_device_owner` | Hard override (`isGuardianLocked == true`); tap opens `GuardianLockedInfoDialogFragment` |
| 2 | `GUARDIAN_HARD_LOCKED` | `bg_badge_high_risk` + `colorError` + `ic_lock_closed_rounded` | Hard guardian approval block |
| 3 | `GUARDIAN_APPROVAL_PENDING` / `READY` / `IDLE` | Amber (`Pending`, `ic_lock_hourglass`) / Green (`Ready`, `ic_lock_open_rounded`) / Guardian pill (`Idle`/`Rejected`, `ic_shield_device_owner`) | Live guardian approval workflow states |
| 4 | `EMERGENCY_PENDING` | `bg_badge_high_risk` + `status_red` | Highest local priority when `supportsEmergencyDelay` recovery is active |
| 5 | `LOCKED_TIMELOCK` | `bg_app_badge_amber` + `ic_lock_hourglass` | Active `TIME_LOCK_VAULT` |
| 6 | `DELAY_PENDING` / `DELAY_READY` / `DELAY_IDLE` | Delay countdown / ready / idle styling | `DELAYED_UNLOCK` states |
| 7 | `LOCKED_STANDARD` | `bg_app_badge_primary` | Single or multi-lock (`lock_pill_multi_count` when `activeLocks.size > 1`) |
| 8 | `UNLOCKED` | Governed by `resolveUnlockedPresentation` table above | Transitions play `animateLockStateChange()` (Shackle Snap `0.92f->1.04f->1.0f` + `HisnHaptics.confirm`) |

### 3.2 `HisnFeedback` (`ui/common/HisnFeedback.kt`)

* **Scope**: Mandatory for all foreground UI (Activities, Fragments, BottomSheets with an attached `View`). Background Services, BroadcastReceivers, and Accessibility services keep `Toast`/Notifications.
* **API**: `HisnFeedback.show(anchorContainer, messageRes/message, severity = Severity.INFO, actionTextRes/actionText = null, anchorView = null, onDismissed = null, onAction = null): Boolean` + `dismissActive()`.

| `Severity` | Background / Text / Action Token | Duration | Haptic |
| :--- | :--- | :--- | :--- |
| `SUCCESS` | `colorFeedbackSurface` / `colorFeedbackOnSurface` / `colorFeedbackActionSuccess` | `LENGTH_SHORT` (`LONG` if action) | `HisnHaptics.confirm` |
| `INFO` | `colorFeedbackSurface` / `colorFeedbackOnSurface` / `colorFeedbackActionPrimary` | `LENGTH_SHORT` (`LONG` if action) | `HisnHaptics.toggle` |
| `WARNING` | `colorFeedbackSurface` / `colorFeedbackOnSurface` / `colorFeedbackActionCaution` | `LENGTH_LONG` | `HisnHaptics.reject` |
| `ERROR` | `colorDanger` / `colorOnDanger` / `colorOnDanger` | `LENGTH_LONG` | `HisnHaptics.reject` |

* Auto-anchors above `R.id.cardBottomNavFloating` or `R.id.bottomNavDock`, caps text at 3 lines (`setTextMaxLines(3)`), and dismisses prior active Snackbars via `WeakReference`.

### 3.3 Smart Sticky Save Bar & RTL Anti-Truncation Patterns (`360dp–390dp`)

* **Sticky Save Bar XML**: Dock `MaterialCardView` (`style="@style/Widget.Hisn.Card.StickyBar"`) outside `CoordinatorLayout`/`ScrollView` at the bottom of a root vertical `LinearLayout`, holding a full-width `MaterialButton` (`style="@style/Widget.Hisn.Button.Primary"`, `minHeight="54dp"`, `TextAppearance.Hisn.TitleSmall`). Toggle `cardBottomBar*.isVisible = dirty` (hide during compact IME in `RemoteAppManagerActivity`).
* **Text + Trailing Control rows**: Give the text column `android:layout_width="0dp"` + `android:layout_weight="1"` (in `LinearLayout`) or `0dp` match_constraint + `app:layout_constrainedWidth="true"` (in `ConstraintLayout`). Never place two `wrap_content` Arabic labels side-by-side without width caps.
* **Multi-Badge rows**: Use `androidx.constraintlayout.helper.widget.Flow` (`flow_wrapMode="chain"`, `flow_horizontalStyle="packed"`, `flow_horizontalBias="0"`, `flow_horizontalGap="6dp"`, `flow_verticalGap="4dp"`) with `app:layout_constrainedWidth="true"`, `maxLines="1"`, `ellipsize="end"` on every badge.
* **Filter Chip bars**: Wrap `ChipGroup` (`singleLine="true"`, `singleSelection="true"`, `selectionRequired="true"`) inside `HorizontalScrollView` (`requiresFadingEdge="horizontal"`, `fadingEdgeLength="24dp"`, `scrollbars="none"`).
* **Key-Value Diagnostics**: Cap trailing values with `maxWidth="180dp"`, `maxLines="2"`, `ellipsize="end"`, `gravity="end"`, `textAlignment="viewEnd"`.
* **Directional Icons**: Set `android:autoMirrored="true"` on directional chevrons/arrows (or on the vector drawable itself).

---

## 4. Permanent UX V2 Interaction & Curiosity-Footgun Rules

### 4.1 Save & Interception Law

| Screen Mode / Complexity | Persistence Model | Lock Interception (`SelfControlOptionLockHelper`) | Sticky Save Bar & Back Guard |
| :--- | :--- | :--- | :--- |
| **Local Simple Toggle / Single Option** (`OtherSettingsActivity` local, `AiShieldSettingsBottomSheet` local, `AppControlBottomSheet` local) | **Immediate Save** + `HisnFeedback.show(...)` | **Pre-change Guard**: `interceptWeakeningAction(targetId, section, requestKey) { ... }` (strict auto-relock via `consumeVerifiedTargetAccess`). | Sticky bar **hidden**; `AppControlBottomSheet` shows `إغلاق` (`app_control_btn_close`). |
| **Local Complex Multi-Field Screen** (`FortressEditorActivity`, `CurfewSettingsActivity`, `WebFilterSettingsActivity`, `HiddenBrowserShieldSettingsActivity`, `PageShieldSettingsActivity`, `WordShieldSettingsActivity`, `WaqfaSettingsActivity`, `SystemAppsManagerActivity`, `RemoteAppManagerActivity`) | **Draft + Explicit Save** | **Save-time Diff Chain**: `interceptSaveWithWeakeningDiff(weakenedIds, section, requestKey) { ... }`. When `>1` locked target is weakened, `runNextInChain` shows `lock_chain_step_indicator` (`قفل %1$d من %2$d`) via `createGateStepBadgeView`. | Sticky bar **visible only when `dirty`**. `OnBackPressedCallback` enabled when `dirty` -> `ConfirmActionDialogFragment` (`dialog_unsaved_changes_title` / `dialog_unsaved_changes_msg`). |
| **Remote Mode (`isRemote = true`)** (Guardian editing Ward policy) | **Draft + Remote Push** | Guardian authority (no local self-control prompt). | Sticky bar **visible only when `isRemote && dirty`**; `OnBackPressedCallback` enabled when `dirty` -> discard confirmation dialog. |
| **Remote BottomSheet** (`AiShieldSettingsBottomSheet.newRemoteInstance`, `AppControlBottomSheet` remote) | **Internal Sheet Draft** (`onSaveInstanceState` preserved) -> FragmentResult (`RESULT_KEY_REMOTE_AI_SAVED` / `تطبيق في المسودة`) | Guardian authority. | Save CTA visible only when `hasRemoteDraftChanges()`. Sets `isCancelable = !dirty`; guards **Back key**, **`touch_outside`**, **swipe-to-hide** (`STATE_HIDDEN`->`STATE_EXPANDED`), and **`onCancel`** with discard dialog. |

#### `SelfControlOptionLockHelper` Required Lifecycle Hooks

| Method | Contract |
| :--- | :--- |
| `observeLockStoreUpdates()` | Collects `lockStore.stateVersion` & `guardianApprovalGrantStore.stateVersion` under `repeatOnLifecycle(STARTED)` |
| `registerSingleUnlockHandler(...)` / `registerSaveChainHandler(...)` / `registerSaveChainDeniedHandler(...)` | Register before resuming so unlock results survive configuration changes |
| `exportPendingUnlocks(outState)` / `reattachPendingUnlocks(savedInstanceState)` | Persist/restore pending unlock chains across process death |
| `attachTargetLockPill(...)` / `bindToolbarPageLock(...)` / `refreshAllAttachedPills()` | Bind option/page lock pills and keep badges synchronized |

*(No shared sticky-bar/back-guard helper exists in `ui/common/`; every screen implements `OnBackPressedCallback` + `ConfirmActionDialogFragment`/`MaterialAlertDialogBuilder` using `R.string.dialog_unsaved_changes_title` & `dialog_unsaved_changes_msg`.)*

### 4.2 Curiosity-Footgun Prevention (80/20 & UI-Only Polarity)

* **80/20 Progressive Disclosure**: Keep primary hubs focused on the 80% daily controls. Collapse developer diagnostics by default (`AiShieldSettingsBottomSheet.cardAiDiagnostics`, `isDiagnosticsExpanded = false`), gate OEM-specific toggles (`OtherSettingsActivity.shouldShowDualAppsToggle()`), hide zero-count pending cards/chips, and bury strict whitelist / local VPN fallback inside secondary sections.
* **UI-Only Polarity Unification (`OtherSettingsUiPolarity` in `OtherSettingsActivity.kt`)**:
  * Every protection switch in UI MUST obey **`ON = Protected (منع)`** and **`OFF = Weakened (سماح)`**.
  * **NEVER rename or invert** legacy Room/Prefs/Firestore fields (`isClearAppDataAllowed`, `isDualAppsAllowed`). Invert strictly at the UI boundary:
    * `OtherSettingsUiPolarity.toPreventSwitchChecked(storedAllowFlag: Boolean) = !storedAllowFlag`
    * `OtherSettingsUiPolarity.toStoredAllowFlag(preventSwitchChecked: Boolean) = !preventSwitchChecked`

### 4.3 Remote Mode, Handoff Cache & Off-Main-Thread Performance

* **Canonical Remote Extra (`RemoteAppManagerIntentContract`)**: Always pass `EXTRA_IS_REMOTE = "extra_is_remote"` (never `@Deprecated` `EXTRA_IS_LOCAL`), along with `EXTRA_WARD_ID`, `EXTRA_WARD_NAME`, `EXTRA_FOCUS_PACKAGE`, `EXTRA_PREFILL_FREEZE_PACKAGE`. Resolve via `resolveIsLocalMode(intent, defaultLocal = false)`. Guard `onNewIntent` against local/remote mode mismatch (relaunch & `finish()`).
* **Binder-Safe Policy Handoff (`RemotePolicyHandoffCache`)**:
  * Write via `writeToIntent(intent, policy, jsonExtraKey)` and read via `resolveFromIntent(intent, jsonExtraKey)`.
  * Stores a UUID token in `EXTRA_POLICY_HANDOFF_TOKEN = "extra_policy_handoff_token"` inside a synchronized LRU cache (`MAX_ENTRIES = 16`, **no time-based TTL**). Attaches inline JSON only when `json.length <= SAFE_INLINE_JSON_MAX_CHARS` (`48 * 1024` chars); otherwise strips the JSON extra to prevent `TransactionTooLargeException`.
  * **Verified rollout (`GuardianPolicyTilesViewBinder`)**: Used for `FortressesListActivity`, `CurfewSettingsActivity`, `WebFilterSettingsActivity`, `WaqfaSettingsActivity`, `PageShieldSettingsActivity`, `WordShieldSettingsActivity`, `OtherSettingsActivity`, and `GuardianSelfControlSettingsActivity`. (`RemoteAppManagerActivity` loads directly via `viewModel.initialize(isLocalMode, wardId, wardName)`.)
  * Remote BottomSheets (e.g., `AiShieldSettingsBottomSheet.newRemoteInstance(...)`) pass **scalars only**, never full bundles.
* **Off-Main-Thread Execution**: Hub summary derivations (`SelfControlViewModel.hubSummariesJob`, `GuardianControlViewModel.derivedComputeJob`), time-lock expiry sweeps (`SelfControlFragment.sweepExpiredTimeLocksAsync`), and policy/approval reads MUST run on `Dispatchers.IO` / `Dispatchers.Default` under `lifecycleScope` / `viewLifecycleOwner.lifecycleScope`.

### 4.4 `LockTargetIds` Immutability Contract (`SelfControlLockModels.kt`)

Persisted in local `SelfControlLockStore` and cloud `guardianLockedTargets` (`GuardianApprovalBounds`: `READY_WINDOW_MS = 2h`, `MAX_LOCKED_TARGETS = 100`, `MAX_CONSUMED_NONCES = 200`). **NEVER rename or delete existing IDs without a versioned migration.**

| Scope / Group | Canonical Persisted Target IDs |
| :--- | :--- |
| **Pages (`ALL_PAGES`, 10)** | `page:web_filter`, `page:hidden_browser`, `page:curfew`, `page:fortresses`, `page:app_manager`, `page:app_groups`, `page:waqfa`, `page:word_shield`, `page:page_shield`, `page:other_settings` |
| **Web Filter (10)** | `opt:web_dns`, `opt:web_site_mode`, `opt:web_site_rules`, `opt:web_external_vpn`, `opt:web_incognito`, `opt:web_youtube_restricted`, `opt:web_force_google`, `opt:web_full_system`, `opt:web_block_ads`, `opt:web_local_vpn_fallback` |
| **Curfew (7)** | `opt:curfew_master`, `opt:curfew_schedule`, `opt:curfew_weekend`, `opt:curfew_app_mode`, `opt:curfew_internet_kill`, `opt:curfew_apps`, `opt:curfew_early_unlock` |
| **Fortresses** | `opt:fortress:emergency`, `opt:fortress_early_unlock`, `fortress(id)` -> `opt:fortress:$id` |
| **Apps & Groups** | `opt:app_new_installs`, `opt:app_session_cooldown`, `appGroup(id)` -> `opt:app_group:$id`, `opt:app:$pkg:{freeze_247,daily_timer,session_limit,schedule,curfew_allow,protect}` |
| **Waqfa (8)** | `opt:waqfa_master`, `opt:waqfa_apps`, `opt:waqfa_pause_mode`, `opt:waqfa_progressive_delay`, `opt:waqfa_reason_required`, `opt:waqfa_custom_duration`, `opt:waqfa_open_session`, `opt:waqfa_reaction_cooldown` |
| **Hidden Browser (3)** | `opt:hb_master`, `opt:hb_apps`, `opt:hb_reaction` |
| **Word Shield (4)** | `opt:ws_master`, `opt:ws_words`, `opt:ws_reaction`, `opt:ws_scope` |
| **Other Settings (7)** | `opt:other_datetime`, `opt:other_timezone`, `opt:other_clear_data`, `opt:other_dual_apps`, `opt:other_tethering`, `opt:other_keep_alive`, `opt:other_recents_guard` |

*(Current gap: AI Shield has no `LockTargetIds` entry yet; uses binary `policy.isSelfControlAllowed`.)*

---

## 5. Unified Arabic Glossary & Banned Jargon Table

> Mirror every Arabic string change in **both** `app/src/main/res/values/strings.xml` and `app/src/main/res/values-ar/strings.xml`.

| Concept (EN) | Approved Arabic Term | Banned Terms (AR / EN) | Verified Key(s) & Context |
| :--- | :--- | :--- | :--- |
| Guardian / Supervisor | **المشرف** | `الوصي`، `الرقيب`، `الحارس`، `شريك التعافي`، `الصديق` | `lock_pill_guardian_locked`, accountability UI |
| Ward / Supervised User | **المكفول** | `الخاضع للحماية`، `صديقك` | `ui/accountability/`, `isRemote = true` screens |
| Time-Locked Vault | **خزنة الوقت** | `قفل المؤقت الصارم`، `خزنة` منفردة كاسم للقفل | `lock_name_timelock` (capsule: `خزنة 3ي`) |
| Emergency Unlock | **فتح الطوارئ** | `تجاوز الطوارئ` | `qr_emergency_bypass_title`, Key Vault, QR/NFC |
| Combined Lock (All) | **يتطلب كل الأقفال** | `الكل مطلوب (AND)`، `(AND)` | `lock_combination_and` |
| Combined Lock (Any) | **يكفي أي قفل** | `أي قفل يكفي (OR)`، `(OR)` | `lock_combination_or` |
| Lock Chain Progress | **قفل %1$d من %2$d** | خطوات قفل غير مرقّمة | `lock_chain_step_indicator` |
| Night Curfew | **الحظر الليلي** | `حظر التجول الليلي` | `curfew_play_store_blocked` (no trailing `!`) |
| Allowlist Mode | **سماح المحددة فقط** | `استثناء تطبيقات معينة (حظر الكل)`، `سماح المحددة` | `restriction_mode_allow_selected_only` |
| Blocklist Mode | **حظر المحددة فقط** | `حظر تطبيقات معينة فقط`، `حظر المحددة` | `restriction_mode_block_selected_only` |
| Full Kiosk Mode | **وضع العزل الكامل (الكشك)** | `استخدام القوة الكاملة لتطبيق حصن`، `وضع القوة الكاملة` | `FortressEditorActivity`, start dialog |
| Strict Whitelist Mode | **وضع القائمة البيضاء الصارم** | `حظر الكل باستثناء...` كزر رئيسي موازٍ | `web_whitelist_switch_cta` (secondary option) |
| In-App / External Links | **المتصفح الداخلي / الروابط الخارجية** | `WebView`، `Custom Tabs` | `hidden_browser_mode_{all,external,internal}` |
| Shield Reaction (Exit) | **رجوع للخلف ومنع البقاء في الصفحة** | `الإخراج من التطبيق فقط (Exit Only)`، `Exit Only` | `page_shield_reaction_exit_only` |
| Shield Reaction (Freeze) | **إغلاق وتجميد مؤقت** | `الإخراج وتجميد التطبيق (Exit & Freeze)`، `Exit & Freeze` | `page_shield_reaction_exit_and_freeze` |
| Prevent Clear Data | **منع مسح بيانات التطبيقات** | `السماح بمسح بيانات التطبيقات` | `other_prevent_clear_data_title` (UI-inverted) |
| Prevent Dual Apps | **منع التطبيقات المزدوجة (شاومي)** | `السماح بالتطبيقات المزدوجة (شاومي)` | `other_prevent_dual_apps_title` (UI-inverted) |
| Freeze All New Apps | **تجميد شامل (يجمّد كل تطبيق تثبّته)** / **تجميد أي تطبيق جديد فوراً** | `Strict Zero-Trust`، `Zero-Trust` | `freeze_mode_all_title_v2`, `guardian_zero_trust_title` |
| Smart Auto-Freeze | **تجميد تلقائي ذكي (موصى به)** | `فئات أو تطبيقات محددة فقط` | `freeze_mode_smart_recommended_badge` |
| Approvals Center | **مركز الطلبات والموافقات** | `مركز مراجعة التطبيقات` | `title_approvals_hub`, `guardian_approvals_card_title` |
| Sheet Dismiss vs Draft | **إغلاق** / **تطبيق في المسودة** | `تم` المبهمة في `AppControlBottomSheet` | `app_control_btn_close`, `app_control_btn_apply_draft` |
| Developer Diagnostics | **معلومات تقنية للمطورين** | `تشخيص المحرك والتسريع`، `GPU FP16`، `XNNPACK` (في الواجهة المفتوحة) | Collapsed-only section in `AiShieldSettingsBottomSheet` |

---

## 6. Executable `rg` Audit Gates (5 Mandatory Pre-Commit Gates)

Run all 5 gates from the repository root before any commit touching UI, layouts, Kotlin views, or strings. **Every gate MUST return 0 matches** (exit code `1` from `rg`).

```bash
# Gate 1 — No hardcoded Hex colors in layout XML (use ?attr/*)
rg -n '#[0-9A-Fa-f]{6,8}' app/src/main/res/layout app/src/main/res/layout-land app/src/main/res/layout-w600dp-land

# Gate 2 — No direct Tier-1 palette references in layouts or Kotlin/Java code
rg -n 'hisn_palette_' app/src/main/res/layout app/src/main/res/layout-land app/src/main/res/layout-w600dp-land app/src/main/java

# Gate 3 — No hardcoded textSize or raw @font/tajawal in layout XML (use TextAppearance.Hisn.*)
rg -n 'android:textSize=|@font/tajawal' app/src/main/res/layout app/src/main/res/layout-land app/src/main/res/layout-w600dp-land

# Gate 4 — No physical Left/Right attributes or gravity in layout XML (use Start/End for RTL)
rg -n 'android:(layout_margin|padding|drawable|layout_alignParent|layout_to|layout_align)(Left|Right)|android:(gravity|layout_gravity|textAlignment)="[^"]*\b(left|right)\b' app/src/main/res/layout app/src/main/res/layout-land app/src/main/res/layout-w600dp-land

# Gate 5 — No banned UX V2 Arabic/English jargon in Arabic string resources
rg -n '(^|[^\p{Arabic}])(الوصي|الرقيب)([^\p{Arabic}]|$)|Strict Zero-Trust|\(AND\)|\(OR\)|Exit Only|حظر التجول الليلي' app/src/main/res/values/strings.xml app/src/main/res/values-ar/strings.xml
```

### Companion Verification Checks & Legacy Drift Baseline (`841f1ba4`)

* **Arabic String Parity**: `diff -q app/src/main/res/values/strings.xml app/src/main/res/values-ar/strings.xml` MUST return exit code `0`.
* **Build & Static Gate**: `./gradlew compileDebugSources lintDebug testDebugUnitTest` (per `PROJECT_CONSTITUTION.md`).
* **Known Legacy Debt (Do Not Expand)**: As of `841f1ba4`, all 5 `rg` gates pass with `0` matches. Legacy debt tracked separately for incremental cleanup (never introduce new instances): `findViewById` in 17 legacy Activities/Dialogs, `@color/status_*`/`@color/shield_*` in 32 layout files (prefer `?attr/colorDanger`/`colorSuccess`/`colorCaution` in new XML), `Toast.makeText` in foreground UI (use `HisnFeedback` for all new/edited screens), 5 active Arabic string keys + 7 English jargon strings, and missing `LockTargetIds` entry for AI Shield.

---

## 7. UX V3.5 / V4 Governance (Locks, Sheets, Banners & Local Notifications)

### 7.1 Persistent Guardian Approval `Ready` Contract

* **Wire Compatibility**: `READY_WINDOW_MS = 7_200_000L` (2 hours) is preserved on the wire/Firestore contract so existing `firestore.rules` remain untouched and compatible.
* **Local Persistence**: Once a Guardian Approval grant enters `Ready` locally, it **persists until consumed or revoked** — there is no client-side 2-hour expiry countdown or auto-expiration message in UI or notifications.
* **Ward Self-Revoke**: Both `GuardianApprovalUnlockDialogFragment` and `OptionLockConfigBottomSheet` (Inspect mode) expose an explicit revoke button (**«تراجعت — إلغاء الموافقة وإبقاء القفل»**) executing `UnlockRequestRepository.markGrantConsumed(targetId)` on `Dispatchers.IO + NonCancellable` with `guardianApprovalGrantStore.consumeGrant(targetId)` fallback.

### 7.2 Unified Material 3 XML `BottomSheetDialogFragment` Standard (`ui/control/gate/`)

* **Zero `MaterialAlertDialogBuilder`**: All gate unlock/setup/info dialogs inside `ui/control/gate/` MUST use XML + ViewBinding `BottomSheetDialogFragment` (with `Widget.Hisn.BottomSheet.Handle`, semantic `?attr/*`, `@style/TextAppearance.Hisn.*`, strict RTL `Start`/`End`, and `HisnFeedback` instead of foreground `Toast.makeText`).
* **Input & Security Hygiene**:
  * Every Secret Code sheet (`SecretCodeSetupDialog`, `SecretCodeUnlockDialog`) MUST set `WindowManager.LayoutParams.FLAG_SECURE` to block screenshots and recents previews.
  * Sheets with text inputs use `configureLandscapeFriendlySheet(enableImeResize = true)` + `NestedScrollView` so CTAs remain reachable on small/landscape viewports with the IME open.
* **Exact Unlock ETA**: Every active countdown (Time-Lock Vault, Delayed Unlock, Emergency Recovery, closed Willpower Window, and Guardian telemetry) displays exact unlock date/time via `LockTargetLabelResolver.formatUnlockEta(...)` alongside remaining duration.

### 7.3 Multi-Target `LockStatusBannerBinder` Priority Hierarchy

* Rollout covers protected local settings screens and **MUST stay hidden when `isRemote == true`** (Guardian editing Ward policy).
* Priority resolution order (highest shown first):
  1. **Emergency Recovery Ready** / **Pending** (with direct **«إلغاء فتح الطوارئ»** action).
  2. **Guardian Approval Ready** (persistent, with direct **«تراجعت — إلغاء الموافقة»** action) / **Pending**.
  3. **Delayed Unlock Ready** / **Pending** (with ETA + remaining time).
  4. **Time-Lock Vault Active** (with ETA + remaining time).

### 7.4 Local Notification Reconciliation Policy

* Scheduled local notifications and WorkManager reminders apply **exclusively** to:
  * **Delayed Unlock Ready** (`DelayedUnlockNotificationScheduler`).
  * **Emergency Recovery Ready** (`EmergencyRecoveryNotificationScheduler`).
* **Explicit Exclusion**: Do **NOT** add automatic expiry notifications or WorkManager reminders for `TIME_LOCK_VAULT`.
* Disabling an emergency-recoverable lock (`QR_CODE`, `NFC_TAG`, `RANDOM_SECRET_CODE`) via `SelfControlLockStore.trySetLockEnabled(type, false)` clears any pending emergency recovery state and invokes `onEmergencyRecoveryCancelled(type)` so no stale notification or scheduled task remains.

### 7.5 Outcome-First Lock Config Sheet & Hold-to-Confirm Standard

* **4 Behavioral Contexts (`LockTargetSemantics`)**: Every `LockTargetIds` entry resolves to one of 4 user-facing prompt contexts — `PAGE_ENTRY`, `POLICY_WEAKENING`, `EARLY_UNLOCK_ACTION`, or `APPROVAL_ACTION` — used by both `OptionLockConfigBottomSheet` (`configurePromptRes`) and `GuardianOptionLockPickerBottomSheet` (`guardianPromptRes`) without altering any persisted wire/storage target ID.
* **Exact Standard Lock Order**: Inside a single grouped Material 3 surface card (`cardStandardLocksGroup`), standard unlock-condition rows render in this exact order: `QR_CODE → GUARDIAN_APPROVAL (supervised only) → NFC_TAG (hardware supported only) → RANDOM_SECRET_CODE → DELAYED_UNLOCK → WILLPOWER_WINDOW → MOTIVATIONAL_PARAGRAPH → CHARGER`, followed below by an isolated caution-bordered `TIME_LOCK_VAULT` card (`layoutStrictTimeLockContainer`).
* **No Quick Presets**: Quick Preset cards (`Gentle`/`Balanced`/`Strict`) and "Most Popular" badges are removed permanently from `OptionLockConfigBottomSheet` to prevent decision fatigue.
* **Hold-to-Confirm Activation**: All lock activations in `OptionLockConfigBottomSheet` and irreversible Time-Lock Vault activations/extensions in `TimeLockVaultConfigDialog` use the reusable 1.2-second `HoldToConfirmButton` (`view_hold_to_confirm_button.xml`) with RTL-aware fill animation, subtle haptics, and a TalkBack `performClick()` accessibility fallback. Multi-lock combination controls (`AND/OR`) stay hidden until `>= 2` locks are selected.

### 7.6 Centralized Modal & BottomSheet Dismiss Governance

* **Single Delegate for BottomSheets**: All `BottomSheetDialogFragment` surfaces MUST delegate dismissal, drag-lock, outside-tap interception, and Android 14–16 Predictive Back handling to `HisnSheetDismissGuard` (`ui/common/HisnSheetDismissGuard.kt`) backed by the pure-Kotlin `HisnSheetDismissDecisionEngine` and one of three explicit `HisnSheetDismissPolicy` modes:
  * **`FREE_DISMISS`**: Read-only info or instant-save lists/toggles. Set `disableSwipeToDismiss = true` on tall scrollable sheets to eliminate accidental scroll-back-to-top dismissal; set `isBusy` while async work runs.
  * **`GUARDED_DRAFT`**: All editable forms, configuration sheets, and multi-select pickers. Disables `behavior.isDraggable` automatically the moment `isDirty() == true`, confirms discard (`R.string.dialog_unsaved_changes_title` / `msg`) on outside tap or Back, and blocks all exit vectors while `isBusy() == true`.
  * **`ACTIVE_FLOW`**: Active hardware scans (CameraX QR / NFC), typing challenges, Secret Code setup/unlock, QR export, active gate unlock sheets, and critical onboarding. `behavior.isDraggable` is always `false`, stray outside taps are always ignored, and Back confirms discard when `isDirty() == true`.
* **Predictive Back & Lifecycle Contract**: `HisnSheetDismissGuard` registers an `OnBackPressedCallback` on `(dialog as ComponentDialog).onBackPressedDispatcher` (plus legacy `KEYCODE_BACK` fallback) so Android 14–16 Predictive Back gestures cannot bypass discard protection. Do NOT toggle `isCancelable = !dirty` or add ad-hoc `STATE_HIDDEN -> STATE_EXPANDED` bounce guards; call `attach()` after `configureLandscapeFriendlySheet(...)`, `syncState()` on dirty/busy changes, `markCompletedAndDismiss()` on intentional completion, `handleOnCancel()` in `onCancel`, and `detach()` in `onDestroyView()`.
* **Editable Center Dialogs**: All editable center `AlertDialog` / `DialogFragment` forms MUST use `HisnEditableDialogGuard` (`ui/common/HisnEditableDialogGuard.kt`) or `TextInputDialogFragment` (which defaults to `cancelableOnTouchOutside = false`, `confirmDiscardWhenDirty = true`). `HisnEditableDialogGuard` MUST remain free of Koin, Room, Firebase, and `BlackBoxRecorder` imports so it stays safe in the isolated `:crash_reporter` process (`DiagnosticNoteDialogHelper`).
* **Scrollable Sheet Layout Mandate**: Every `bottom_sheet_*.xml` and `sheet_*.xml` layout MUST use `<androidx.core.widget.NestedScrollView>` rather than classic `<ScrollView>` (enforced automatically by `ResponsiveLayoutGuardrailTest.noBottomSheetLayoutsUsePlainScrollView`), and any `<RecyclerView>` nested inside a `NestedScrollView` MUST set `android:nestedScrollingEnabled="false"`.
