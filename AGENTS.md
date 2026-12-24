# Repository Agent Instructions (`hisn-nofap`)

Mandatory rules for all AI coding agents and contributors working in this repository.

## 1. Engineering Constitution & Security Invariants

Before modifying code, read [`PROJECT_CONSTITUTION.md`](./PROJECT_CONSTITUTION.md). In particular:
- Never apply `UserManager.DISALLOW_DEBUGGING_FEATURES` or `UserManager.DISALLOW_CONFIG_DEVELOPER_OPTIONS`.
- Never use Kotlin force-unwrap (`!!`).
- Never commit secrets, signing keys, or local IDE/environment files.
- Use Timber instead of `Log.*` / `println`, Koin DI instead of new rigid singletons, and `SafeDpmGateway` / shields for DPM access.

## 2. Design System & UX V2 Governance (Mandatory)

Before making **any** change to UI, XML layouts, Kotlin views, or string resources, you **MUST** read [`docs/DESIGN_SYSTEM.md`](./docs/DESIGN_SYSTEM.md) (v2.0 — Single Source of Truth) and obey all rules, including:
- Semantic `?attr/*` tokens only (no hardcoded Hex or `@color/hisn_palette_*`).
- `@style/TextAppearance.Hisn.*` typography only (no raw `android:textSize` or `@font/tajawal`).
- Strict RTL logical properties (`Start`/`End`, never `Left`/`Right`).
- XML + ViewBinding for new/refactored UI and `HisnFeedback` for foreground UI feedback.
- Unified Arabic glossary & UI-only polarity (`OtherSettingsUiPolarity`: `ON = منع / Protected`).
- Immutable `LockTargetIds` strings and `RemotePolicyHandoffCache` / `EXTRA_IS_REMOTE` contracts.
- Mirror every Arabic string edit identically in both `app/src/main/res/values/strings.xml` and `app/src/main/res/values-ar/strings.xml`.

*(Historical docs `docs/UX_V2_CONTRACT.md` and `docs/PHASE{1,2,3}_EXECUTION_PLAN.md` are **archived** and superseded by `docs/DESIGN_SYSTEM.md`.)*

## 3. Mandatory Pre-Commit Verification Gates

Before committing any UI, layout, Kotlin view, or string change:
1. Run all **5 `rg` Audit Gates** defined in [`docs/DESIGN_SYSTEM.md` §6](./docs/DESIGN_SYSTEM.md#6-executable-rg-audit-gates-5-mandatory-pre-commit-gates) — every gate MUST return **0 matches** (exit code `1` from `rg`).
2. Verify Arabic string parity:
   ```bash
   diff -q app/src/main/res/values/strings.xml app/src/main/res/values-ar/strings.xml
   ```
   MUST return exit code `0`.
3. Run Gradle verification:
   ```bash
   ./gradlew :app:mergeDebugResources :app:compileDebugSources :app:testDebugUnitTest
   ```
   (Plus `lintDebug` per `PROJECT_CONSTITUTION.md` when closing feature work.)
