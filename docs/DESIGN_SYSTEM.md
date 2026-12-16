# Hisn («حِصْن») — Design System Constitution

Single source of truth for colors, typography, spacing, shapes, component styles, and UI feedback across all Android XML layouts and ViewBinders.

---

## 1. 3-Tier Color Rule

Colors flow strictly through three layers:

1. **Tier 1 — Raw Palette ([colors_palette.xml](file:///d:/b/antiporn/app/src/main/res/values/colors_palette.xml)):**
   - Houses pure hex definitions (`hisn_palette_*`).
   - **FORBIDDEN** in `res/layout/`, `res/layout-land/`, and Kotlin code. Only semantic files (`colors.xml`, `themes.xml`, `values-night/themes.xml`, styles, drawables) may reference Tier 1.
2. **Tier 2 — Semantic Roles ([attrs.xml](file:///d:/b/antiporn/app/src/main/res/values/attrs.xml), [themes.xml](file:///d:/b/antiporn/app/src/main/res/values/themes.xml), [values-night/themes.xml](file:///d:/b/antiporn/app/src/main/res/values-night/themes.xml)):**
   - Layouts and Kotlin UI code must use semantic `?attr/...` tokens:
     - Material 3 surfaces/accents (`?attr/colorSurface`, `?attr/colorSurfaceContainer`, `?attr/colorSurfaceContainerHigh`, `?attr/colorSurfaceContainerLow`, `?attr/colorOnSurface`, `?attr/colorOnSurfaceVariant`, `?attr/colorOutline`, `?attr/colorOutlineVariant`, `?attr/colorPrimary`, `?attr/colorError`, `?attr/colorErrorContainer`).
     - Hisn status/hero/feedback tokens: `?attr/colorSuccess`, `?attr/colorSuccessContainer`, `?attr/colorOnSuccessContainer`, `?attr/colorCaution`, `?attr/colorCautionContainer`, `?attr/colorOnCautionContainer`, `?attr/colorDanger`, `?attr/colorOnDanger`, `?attr/colorDangerContainer`, `?attr/colorOnDangerContainer`, `?attr/colorHeroSurface`, `?attr/colorHeroStroke`, `?attr/colorHeroAccent`, `?attr/colorHeroAccentContainer`, `?attr/colorHeroOnSurfaceVariant`, `?attr/colorFeedbackSurface`, `?attr/colorFeedbackOnSurface`, `?attr/colorFeedbackActionSuccess`, `?attr/colorFeedbackActionPrimary`, `?attr/colorFeedbackActionCaution`.
3. **Tier 3 — Immutable Functional Exceptions ([colors.xml](file:///d:/b/antiporn/app/src/main/res/values/colors.xml)):**
   - Only approved non-theming exceptions may be used directly where white/brand ink is functionally invariant across Light and Dark modes:
     - `@color/hisn_qr_surface_pure_white` (QR scanning surface contrast in `dialog_qr_export.xml`).
     - `@color/splash_title_on_dark` (splash wordmark on dark hero overlay in `view_splash_overlay.xml`).
     - Existing semantic status aliases in `colors.xml` (`@color/status_red`, `@color/status_green`, `@color/status_orange`, `@color/shield_amber_calm`, `@color/shield_emerald_radiant`, `@color/shield_hero_stroke`, etc.).
   - **Hardcoded hex colors (`#RRGGBB` / `#AARRGGBB`) are strictly forbidden in `res/layout` and `res/layout-land`.**

---

## 2. One-Switch Font Rule

- **Single Font Anchor ([hisn_font_primary.xml](file:///d:/b/antiporn/app/src/main/res/font/hisn_font_primary.xml)):** Maps weights (`400` -> `tajawal_regular`, `500` -> `tajawal_medium`, `700` -> `tajawal_bold`). Swapping the font family in `hisn_font_primary.xml` updates the entire app globally in one edit.
- **Zero Ad-Hoc Sizing/Font in Layouts:** Never set `android:textSize` or `android:fontFamily="@font/tajawal"` in layout XMLs. Always set `android:textAppearance="@style/TextAppearance.Hisn.<Token>"`.
- **Arabic Legibility:** All `TextAppearance.Hisn.*` styles include generous `lineHeight` (~1.35x–1.5x) and `includeFontPadding="false"` in [type.xml](file:///d:/b/antiporn/app/src/main/res/values/type.xml) to avoid clipping Arabic diacritics and ascenders.
- **API 24+ Safety:** Themes and `TextAppearance` reference `@font/hisn_font_primary` directly (never `?attr/` inside `android:fontFamily`).

| Token (`@style/TextAppearance.Hisn.*`) | Size / Line Height | Weight / Style | Intended Use |
| --- | --- | --- | --- |
| `DisplayLarge` | `34sp` / `44sp` | Bold | Splash hero, large lock timers |
| `DisplayMedium` | `24sp` / `34sp` | Bold | Screen hero titles |
| `NumericStat` | `22sp` / `28sp` | Bold (`tnum`) | KPI counters, live countdowns |
| `HeadlineSmall` | `20sp` / `28sp` | Bold | Section/page headlines |
| `TitleLarge` | `18sp` / `26sp` | Bold | Sheet headers, dialog titles |
| `TitleMedium` | `16sp` / `24sp` | Bold | Navigation tiles, major cards |
| `TitleSmall` | `15sp` / `22sp` | Bold | Card titles, list row headers |
| `BodyLarge` | `15sp` / `22sp` | Normal | Primary reading copy, chat text |
| `BodyMedium` | `14sp` / `21sp` | Normal | Standard body copy, dialogs |
| `BodySmall` | `13sp` / `19sp` | Normal | Secondary copy, descriptions |
| `LabelLarge` | `14sp` / `20sp` | Bold | Primary CTAs, emphasized headers |
| `LabelMedium` | `13sp` / `18sp` | Bold | Tonal/outlined buttons, subheaders |
| `LabelSmall` | `12sp` / `17sp` | Bold | Compact actions, status emphasis |
| `Caption` | `12sp` / `18sp` | Normal | Subtitles, hints, helper lines |
| `Overline` | `11sp` / `15sp` | Bold | Badges, pills, uppercase tags |
| `Micro` | `11sp` / `15sp` | Normal | Timestamps, muted footnotes |
| `Monospace` | `11sp` / `16sp` | Normal (`monospace`) | Package IDs, hashes, codes |

---

## 3. Component Style Catalog

### Cards ([styles_cards.xml](file:///d:/b/antiporn/app/src/main/res/values/styles_cards.xml))

| Style (`@style/Widget.Hisn.Card.*`) | Background | Stroke | Radius / Elevation | Usage |
| --- | --- | --- | --- | --- |
| `Surface` | `?attr/colorSurfaceContainer` | `colorOutlineVariant` (`1dp`) | `@dimen/hisn_card_radius` / `0dp` | Standard content cards |
| `Elevated` | `?attr/colorSurfaceContainer` | `colorOutlineVariant` (`1dp`) | `16dp` / `2dp` | Floating/preview emphasis cards |
| `Subtle` | `?attr/colorSurfaceContainerLow` | `colorOutlineVariant` (`1dp`) | `16dp` / `0dp` | Nested containers, log items |
| `Outlined` | `?attr/colorSurface` | `colorOutlineVariant` (`1dp`) | `@dimen/hisn_card_radius` / `0dp` | Lightly bordered sections |
| `InteractiveTile` | `?attr/colorSurfaceContainer` | `colorOutlineVariant` (`1dp`) | Clickable + focusable | Settings / policy hub tiles |
| `Hero` | `?attr/colorHeroSurface` | `?attr/colorHeroStroke` (`1dp`) | `24dp` / `0dp` | Hero status & waqf banner cards |
| `StatusWarning` | `?attr/colorCautionContainer` | `?attr/colorCaution` (`1.5dp`) | `16dp` / `0dp` | Amber warnings |
| `StatusDanger` | `?attr/colorDangerContainer` | `?attr/colorDanger` (`1.5dp`) | `16dp` / `0dp` | Error / critical risk banners |
| `StatusSuccess` | `?attr/colorSuccessContainer` | `?attr/colorSuccess` (`1dp`) | `16dp` / `0dp` | Active/verified status banners |
| `StickyBar` | `?attr/colorSurfaceContainer` | `colorOutlineVariant` (`1dp`) | `0dp` / `8dp` | Docked bottom CTA bars |
| `Badge` | `?attr/colorSurfaceContainerHigh` | `0dp` | `8dp` / `0dp` | Compact inline badge cards |

### Buttons ([styles_buttons.xml](file:///d:/b/antiporn/app/src/main/res/values/styles_buttons.xml))

All button styles enforce `minHeight="@dimen/hisn_control_height"` (`48dp+` touch compliance).

| Style (`@style/Widget.Hisn.Button.*`) | Parent | TextAppearance | Corner Radius |
| --- | --- | --- | --- |
| `Primary` | `Widget.Material3.Button` | `LabelLarge` | `12dp` |
| `Tonal` | `Widget.Material3.Button.TonalButton` | `LabelMedium` | `12dp` |
| `Outlined` | `Widget.Material3.Button.OutlinedButton` | `LabelMedium` | `12dp` |
| `Destructive` | `Widget.Material3.Button` (`?attr/colorDanger`) | `LabelLarge` | `12dp` |
| `Text` | `Widget.Material3.Button.TextButton` | `LabelMedium` | M3 default |

### Shapes ([shape.xml](file:///d:/b/antiporn/app/src/main/res/values/shape.xml)) & Spacing ([dimens.xml](file:///d:/b/antiporn/app/src/main/res/values/dimens.xml))

- **Shapes (`ShapeAppearance.Hisn.*`):** `Small` (`12dp`), `Medium` (`16dp`), `Large` (`18dp`), `Hero` (`24dp`), `Pill` (`50%`).
- **Spacing grid:** `hisn_space_xxs` (`4dp`), `hisn_space_xs` (`8dp`), `hisn_space_sm` (`12dp`), `hisn_space_md` (`16dp`), `hisn_space_lg` (`20dp`), `hisn_space_xl` (`24dp`), `hisn_space_xxl` (`32dp`).
- **Bottom Sheets & Rows ([styles_sheets.xml](file:///d:/b/antiporn/app/src/main/res/values/styles_sheets.xml)):**
  - `Widget.Hisn.BottomSheet.Handle`: Standardized `44dp × 4dp` drag pill.
  - `Widget.Hisn.SectionHeader`: `LabelMedium` + `?attr/colorOnSurfaceVariant`.
  - `Widget.Hisn.SettingRow`: `minHeight="@dimen/hisn_touch_min"` (`48dp`), vertical centering, ripple background.

---

## 4. Feedback Rule (`HisnFeedback`)

All attached UI feedback MUST go through [HisnFeedback.kt](file:///d:/b/antiporn/app/src/main/java/com/drmohammed/antiporn/ui/common/HisnFeedback.kt):

- **UI vs. Background Boundary:**
  - **UI Screens (Activities, Fragments, BottomSheets, ViewBinders with an attached `View`):** Use `HisnFeedback.show(anchorContainer, messageResOrText, severity, ...)`. It automatically triggers `HisnHaptics`, respects Edge-to-Edge / `bottomNavigationView` anchoring, and resolves semantic `?attr/colorFeedback*` or `?attr/colorDanger` colors.
  - **Background / Headless Contexts (`Service`, `BroadcastReceiver`, `AccessibilityService`, headless trampolines without a `View`, or when `anchorContainer == null`):** Keep using `Toast` or system `NotificationCompat`.
- **Severities:**
  - `SUCCESS`: `LENGTH_SHORT` (upgraded to `LENGTH_LONG` if action provided), `?attr/colorFeedbackActionSuccess` action, `HisnHaptics.confirm`.
  - `INFO`: `LENGTH_SHORT` (`LENGTH_LONG` with action), `?attr/colorFeedbackActionPrimary` action, `HisnHaptics.toggle`.
  - `WARNING`: `LENGTH_LONG`, `?attr/colorFeedbackActionCaution` action, `HisnHaptics.reject`.
  - `ERROR`: `LENGTH_LONG`, `?attr/colorDanger` background with `?attr/colorOnDanger` text/action, `HisnHaptics.reject`.

---

## 5. Automated Governance Audit Commands

Every future UI change must pass these checks with **0 matches / 0 errors**:

```bash
# 1. Zero hardcoded hex colors in layout XMLs
rg '#[0-9A-Fa-f]{6,8}' app/src/main/res/layout app/src/main/res/layout-land

# 2. Zero direct references to Tier 1 primitive palette in layout XMLs or Kotlin
rg 'hisn_palette_' app/src/main/res/layout app/src/main/res/layout-land app/src/main/java

# 3. Zero hardcoded android:textSize or direct @font/tajawal in layout XMLs
rg 'android:textSize=|@font/tajawal' app/src/main/res/layout app/src/main/res/layout-land

# 4. Zero Left/Right RTL violations in layout XMLs
rg 'android:(layout_margin|padding|drawable|layout_alignParent|layout_to)(Left|Right)' app/src/main/res/layout app/src/main/res/layout-land

# 5. Build, Lint & Unit Tests
./gradlew compileDebugSources
./gradlew lintDebug
./gradlew testDebugUnitTest
./gradlew assembleDebug
```
