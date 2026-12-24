# Hisn (`hisn-nofap`) — Systems Architecture Blueprint

> **Baseline Version:** `v1.99.7-beta.7` (`versionCode = 67`, V2.0 Release Candidate; stable OTA manifest in `version.json`: `v1.99.6`; `minSdk = 24`, `targetSdk = 36` / Android 7.0–16)  
> **Codebase Footprint:** `780+` production Kotlin/Java files across modular Android packages + in-tree `spake2`, `130+` XML layouts, backed by `320+` Android unit test suites (`2,960+` `@Test` cases) + `2` Cloudflare Worker test suites (`35` tests).  
> **Core Stack:** Kotlin `2.4.10`, AGP `9.0.1`, KSP `2.2.0-2.0.2`, Koin `3.5.6`, Jetpack Room `2.7.0` (WAL, schema `v11`, `11` entities, `9` DAOs), LiteRT `1.4.0` (GPU Delegate + XNNPACK), WorkManager `2.9.1`, Firebase BOM `33.10.0` (opt-in), Cloudflare Workers (Node `>=20`) + R2.
> **Design Governance:** UX V2 & [`docs/DESIGN_SYSTEM.md`](docs/DESIGN_SYSTEM.md) v2.0 + [`AGENTS.md`](AGENTS.md) (5 CI-enforced `rg` audit gates + Arabic string parity + zero Kotlin `!!`).

---

## 1. System Overview & 5-Layer Topology

```mermaid
flowchart TB
    subgraph L1["1. Presentation & UI Layer (UX V2 / DESIGN_SYSTEM v2.0)"]
        UI["5-Tab Navigation: Home, AI Assistant, Self-Control, Accountability, Settings<br/>(ui/, ViewModels, StateFlow, SafeBankingLauncher, ProvisioningWizard + PiP Coach)"]
    end

    subgraph L2["2. Domain & Behavioral Defense Engines"]
        BEH["Fortress + Reusable Kiosk (HisnKioskController) · Waqfa (Intent Gate + Dhikr Counter & Haptics)<br/>AppTimer (TrustedTimeProvider) · PageShield (Shorts/Reels) · WordShield (Aho-Corasick)<br/>BankingCloakManager · TelecomZeroRatedBypassManager · QrLock"]
    end

    subgraph L3["3. Kernel Shields & Hybrid Network / VPN Layer"]
        SHD["6 Modular Shields (SystemTamperShield, DnsShield, VpnShield, CurfewShield, BrowserShield, AppSuspensionShield)<br/>HisnDeviceAdminService (BIND_DEVICE_ADMIN) · DnsFastHealEngine (1–3ms)"]
        NET["Local VPN & DNS Engine: BinaryDomainFilter (hisn_dns_filter.bin MappedByteBuffer, FNV-1a)<br/>30+ DoH Sinkholes · TcpRstPacketBuilder (RFC 9293 RST on 853/443/53) · 3-Tier DoT/DoH Failover"]
    end

    subgraph L4["4. 100% On-Device Vision AI Layer (Zero Cloud Frame Upload)"]
        VIS["takeScreenshotOfWindow (API 34+) / MediaProjection → FrameDifferencer (0% Static CPU)<br/>→ halalify_v2.tflite (YOLO26n-P2, LiteRT GPU/XNNPACK, Zero-GC)<br/>→ KltOpticalFlowTracker (5-Level Pyramidal, 60 FPS) → ScreenBlurOverlayManager"]
    end

    subgraph L5["5. OS Gateway, Local Persistence & Opt-In Cloud / Edge Layer"]
        OS["AOSP DevicePolicyManager via SafeDpmGateway · Room 2.7.0 WAL (antiporn_guard.db v11, 11 entities, 9 DAOs)<br/>BlackBoxRecorder (5,000-row ring) · AndroidKeyStore AES/GCM"]
        CLD["Zero-Cloud by Default (is_cloud_sync_enabled = false)<br/>Opt-In: Firebase Firestore (firestore.rules) + Silent FCM<br/>Cloudflare AI Assistant Worker (Zero-Log, OWASP Guardrails) · Telemetry Worker (R2) · R2 OTA (v2/v3 Lineage)"]
    end

    L1 --> L2
    L2 --> L3
    L2 --> L4
    L3 --> OS
    L4 --> L1
    L2 -. "Opt-In Only" .-> CLD
    OS -. "Opt-In / OTA" .-> CLD
```

---

## 2. Modular Android Package Directory

All Android application code resides under `app/src/main/java/com/drmohammed/antiporn/` (plus the in-tree `io.github.rhythmache.spake2` package):

| Package | Responsibility & Key Components |
| :--- | :--- |
| `accessibility/` | `HisnAccessibilityService`, `OnDemandA11yController` (Zero-Accessibility-When-Unused standby), strict password-node exclusion. |
| `accountability/` | Guardian/Ward pairing, `GuardianApprovalsHubActivity`, `RemoteAppManagerActivity`, `GuardianSelfControlSettingsActivity`, 24h/48h cooldowns. |
| `ai/` | 100% on-device Vision AI: `halalify_v2.tflite` (`YOLO26n-P2`), LiteRT GPU/XNNPACK runner, `FrameDifferencer`, `KltOpticalFlowTracker`, `ScreenBlurOverlayManager`. |
| `analytics/` | Local usage analytics (`DeviceDailyMetricsEntity`, `UsageAnalyticsRepository`, `DeviceUnlockTracker`, `ScreenTimeSummary`) and app-group management (`AppGroupsActivity`). |
| `appmanager/` | `AppPolicyRegistry` (SSOT 5-tier hierarchy), `PackageChangeHandler` (Zero-Trust new-install lock), pending-apps approval flow. |
| `appschedule/` | Per-app recurring schedule enforcement (`AppScheduleCoordinator`, `AppScheduleAlarmScheduler`, `AppScheduleAlarmReceiver`, `AppScheduleWindowMath`). |
| `apptimer/` | Event-driven daily app quotas (`AppDailyUsageEntity`), UsageStats gap healing, `TrustedTimeProvider` enforcement. |
| `assistant/` | In-app AI Assistant client, offline crisis override, prompt-injection sanitization, 14-action Zero-Agency navigation whitelist. |
| `banking/` | `BankingCloakManager` (temporary A11y/overlay cloak for InstaPay/GCC banks with dual fail-safe restore) & `TelecomZeroRatedBypassManager`. |
| `browserguard/` | Unmanaged browser URL guard (`UnmanagedBrowserUrlGuardModule`, `UnmanagedBrowserUrlEvaluator`, `UnmanagedBrowserEnforcementHelper`, `UnmanagedBrowserReactionExecutor`). |
| `cloud/` | `CloudSyncManager` (Zero-Cloud by Default), Firebase Firestore & Auth integration, silent FCM policy push & tamper alerts. |
| `core/` | Shared primitives, `TrustedTimeProvider`, `EffectiveRestrictionResolver`, `core/kiosk/` (`HisnKioskController`, `HisnKioskHostActivity`), and `core/network/` (`BinaryDomainFilter`, `DnsPolicyEvaluator`, `TcpRstPacketBuilder`). |
| `curfew/` | Weekday/weekend curfew scheduling (`ALLOW_LIST` / `BLOCK_LIST`), `CurfewVpnTunnelHandler`, VPN blackhole mode. |
| `data/` | Jetpack Room `2.7.0` (`antiporn_guard.db` `v11`, WAL, `11` entities, `9` DAOs, lossless migrations), scoped `SharedPreferences`. |
| `di/` | Koin `3.5.6` dependency injection modules (`AppModule.kt`). |
| `fortress/` | Non-bypassable focus/emergency lockdowns using dual-clock (`elapsedRealtime` + `TrustedTime`), set-algebra policy intersection, and allow-list Kiosk lockdown integration. |
| `hiddenbrowser/` | Hidden in-app browser shield (`HiddenBrowserDetector`, `HiddenBrowserShieldAccessibilityModule`, `HiddenBrowserReactionExecutor`) targeting embedded WebViews and Custom Tabs. |
| `notification/` | Notification channels, tamper alerts, pairing/approval alerts, and `RemoteInput` Wireless ADB pairing notifications. |
| `ota/` | `OtaRepository`, `OtaIntegrityVerifier` (HTTP Range resume, mandatory SHA-256 + v2/v3 signing lineage verification, silent DO install). |
| `pageshield/` | `PageShieldAccessibilityHook`, `PageShieldRegistry`, `PageShieldFreezeStore` — in-app blocking of YouTube Shorts & Facebook Reels. |
| `provisioning/` | Wireless ADB promotion (`AdbMdnsDiscovery`, `AdbPromotionExecutor` with embedded `SetupStateHelper` DEX, 3-layer account freeze, 7-step verifier), declarative 7-OEM `ActivationProfileRegistry` (`provisioning/profiles/`), auto-collapsing `WizardChecklistPlanner` (`provisioning/ui/`), native PiP `CoachPipController` + direct-reply notifications (`provisioning/coach/pip/`), Enterprise QR/OOBE, and `DeviceOwnerTeardownManager`. |
| `services/` | `HisnDeviceAdminReceiver`, `HisnDeviceAdminService` (zero-notification foreground priority via `BIND_DEVICE_ADMIN`), `DnsWatchdogService`. |
| `shields/` | 6 modular kernel shields: `SystemTamperShield`, `DnsShield`, `VpnShield`, `CurfewShield`, `BrowserShield`, `AppSuspensionShield`. |
| `telemetry/` | `SafeDpmGateway`, `UnsuspendSafetyGuard`, `BlackBoxRecorder` (5,000-row Room WAL ring), `TelemetryRedactor`, `TelemetryCloudUploader`. |
| `telegramlink/` | Telegram deep-link routing and enforcement (`TelegramLinkRouterActivity`, `TelegramLinkAccessibilityModule`, `TelegramLinkPolicyEvaluator`, `TelegramClientResolver`). |
| `ui/` | UX V2 screens (`docs/DESIGN_SYSTEM.md` v2.0) covering 5 bottom tabs, `ProvisioningWizardActivity`, `QrExportDialog`, `QrScannerBottomSheet`, `ActiveShieldsBottomSheet`. |
| `waqf/` | Waqf / community support screens and R2 distribution links. |
| `waqfa/` | `WaqfaSettingsActivity`, `WaqfaGateActivity` — mindful intent-and-timer circuit breaker before distracting apps, plus guided dhikr mode with pacing guard and `HisnHaptics`. |
| `watchdog/` | `WatchdogOrchestrator`, `PrivateDnsDriftWatcher`, `DnsFastHealEngine` (1–3ms heal), `VpnProcessResilienceGuard`. |
| `wordshield/` | `WordAhoCorasickMatcher` ($O(n)$ immutable), `WordTextNormalizer` (Arabic diacritics/letters + Scunthorpe protection), `BrowserUrlBarExtractor`, `WordShieldReactionExecutor`. |
| `work/` | WorkManager `2.9.1` periodic tasks (`CloudSyncWorker`, usage sync, OTA checks). |
| `io.github.rhythmache.spake2` | In-tree Edwards25519 `SPAKE2` implementation for Wireless ADB pairing (API 26+) with immediate key-material zeroization. |

---

## 3. Security & Privacy Invariants

1. **Permanent ADB Preservation (`PROJECT_CONSTITUTION.md` Article 2):** `UserManager.DISALLOW_DEBUGGING_FEATURES` and `UserManager.DISALLOW_CONFIG_DEVELOPER_OPTIONS` are **NEVER** applied. USB ADB remains permanently available for developer debugging and recovery.
2. **Centralized DPM Isolation (`SafeDpmGateway`):** UI and Repository classes never call `DevicePolicyManager` directly; all DPM calls pass through `shields/` and `SafeDpmGateway`. `UnsuspendSafetyGuard` enforces a fail-closed gate before unsuspending any package.
3. **Tamper-Resistant Time (`TrustedTimeProvider`):** Combines RFC 4330 SNTP quorum, HTTPS `HEAD` timestamps, `SystemClock.elapsedRealtime()`, `ELAPSED_REALTIME_WAKEUP`, and `BOOT_COUNT` to defeat manual clock rollbacks on `Curfew`, `AppTimer`, and `Fortress`.
4. **Zero-Cloud by Default (`CloudSyncManager`):** Solo users operate with `is_cloud_sync_enabled = false`—zero user data, screen frames, or typed text leave the device. Isolated opt-in cloud surfaces exist strictly for:
   - Accountability Partner sync (Firebase Firestore + silent FCM).
   - In-app AI Assistant (`cloudflare/ai-assistant-worker`, Zero-Log).
   - Opt-in redacted diagnostics (`cloudflare/telemetry-worker` via `TelemetryRedactor`).
5. **SPAKE2 Scope Clarification:** The in-tree `io.github.rhythmache.spake2` package is used **strictly** for local Wireless ADB pairing on API 26+ (with immediate memory zeroization of key material). Accountability Partner cloud sync uses TLS + Firebase Auth + `firestore.rules`.

---

## 4. Hybrid Network & Anti-Bypass Pipeline

Hisn combines OS-level Private DNS locking with a zero-allocation local VPN engine (`core/network/`, `curfew/`, `shields/`):

- **Private DNS Enforcement (`DnsShield` + `DnsFastHealEngine`):** Locks system Private DNS to a DoT provider (default: `family.cloudflare-dns.com`) via Device Owner. `PrivateDnsDriftWatcher` and `DnsFastHealEngine` detect and heal tampering within **1–3ms**.
- **Zero-Allocation Binary Domain Filter (`BinaryDomainFilter`):** Memory-maps `hisn_dns_filter.bin` via `MappedByteBuffer` using 64-bit FNV-1a hashing with bit-0 porn/ad tagging and $O(1)$ bucket jumps.
- **6-Tier `DnsPolicyEvaluator`:** Evaluates custom allowlists, custom blocklists, Telegram Web block, ad-blocking, SafeSearch VIP / YouTube Restricted synthetic responses, and the binary porn/ad index.
- **Bypass Port Neutralization (`TcpRstPacketBuilder`):** Sinks 30+ known DoH resolver IPs and injects RFC 9293 `TCP RST` packets on bypass ports (`853`, `443`, `53`) when local VPN filtering is active.
- **3-Tier Upstream Failover:** `DoT` → bootstrap-free `DoH` → family-safe `UDP` fallback, guarded by `VpnProcessResilienceGuard` against OEM background killers.
- **Managed Browser Policies (`BrowserShield`):** Pushes Chromium Enterprise Policies (`IncognitoModeAvailability = 1`, `ForceGoogleSafeSearch = true`, `BrowserGuestModeEnabled = false`, `BuiltInDnsClientEnabled = false`, `DnsOverHttpsMode = "off"`) to supported Chromium browsers, while `AppPolicyRegistry` permanently suspends unmanaged/proxy browsers (Tor, Firefox, Opera, Puffin, UC, Aloha, Kiwi, DuckDuckGo, Yandex).

---

## 5. 100% On-Device Vision AI Pipeline

All visual content inspection executes locally with zero cloud frame uploads:

1. **Zero-Occlusion Capture:** Uses Android 14+ `takeScreenshotOfWindow` (avoiding `MediaProjection` re-prompting and self-occlusion) with `MediaProjection` fallback on older APIs.
2. **Static Frame Skip (`FrameDifferencer`):** Sub-millisecond (`<0.2ms`) frame comparison yields **0% AI CPU** when the screen is static.
3. **Inference (`halalify_v2.tflite`):** `YOLO26n-P2` (`2.85 MB`) executed via LiteRT `1.4.0` (GPU Delegate with XNNPACK fallback) using pre-allocated zero-GC buffers.
4. **60 FPS Motion Tracking (`KltOpticalFlowTracker`):** 5-level pyramidal Lucas-Kanade tracker (`~1.2–1.8ms/frame`) keeps blur overlays locked smoothly onto scrolling or moving regions (`ScreenBlurOverlayManager` via `TYPE_ACCESSIBILITY_OVERLAY`).
5. **Archived Legacy Model (`features_archive/nudenet/`):** `NudeNet v3` (`nudenet_320.onnx`) is archived outside the production APK with `RESTORE_GUIDE.md`, saving ~37 MB of APK size. See [LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md](docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md) for full benchmarks and FMEA.

---

## 6. OEM Compatibility Matrix (7 Android Skins)

| OEM / Android Skin | Key Challenges | Hisn Engineering Mitigation |
| :--- | :--- | :--- |
| **Samsung One UI 8.5+ / Knox 3.13+** | Galaxy Store hidden under DO; KSP DNS/policy quirks | `KspPolicySchemaMapper`, `KspDnsBypassManager`, `SamsungGalaxyStoreHelper`, `KspFeedbackService` |
| **Xiaomi HyperOS / MIUI** | Dual Apps (`User 999`), Second Space (`User 10`), aggressive VPN/service killing | `XiaomiDualAppsHelper`, `VpnProcessResilienceGuard`, `DnsWatchdogService` |
| **OPPO / Realme / OnePlus (ColorOS)** | `o-stop` background kills; Android 13–15 `ACCESS_RESTRICTED_SETTINGS` | `o-stop` exit-reason detection + guided App Info restricted-settings unlock |
| **Huawei / Honor (EMUI / MagicOS)** | Aggressive battery/App Launch killers | Guided App Launch manual management + `HisnDeviceAdminService` |
| **Vivo / iQOO (Funtouch / OriginOS)** | Background process & high-power consumption restrictions | Keep-alive watchdog + OEM battery whitelist guidance |
| **Transsion (Infinix / Tecno / itel)** | HiOS/XOS background freeze & auto-start blocks | Guided Auto-start & battery exemption + watchdog recovery |
| **Stock Android 15 / 16 (AOSP / Pixel)** | Private Space (`DISALLOW_ADD_PRIVATE_PROFILE`), Clone profiles | `SystemTamperShield` blocks Private Space & clone-profile creation |

---

## 7. Cloud, Edge & Distribution Architecture

- **Firebase Accountability (`firestore.rules`):** Enforces single-guardian lock per ward, monotonic tightening of guardian floor limits, server-clock 24h/48h deactivation/breakout cooldowns, and Zero-Trust new-install approval workflows.
- **AI Assistant Worker (`cloudflare/ai-assistant-worker/`):** Stateless Cloudflare Worker (`Gemini 2.5 Flash` + OpenAI-compatible failover, Zero-Log, implicit KB caching over 5 Markdown KB docs) protected by 4-layer OWASP LLM guardrails (offline crisis override, prompt-injection sanitization, output command/URL redaction, 14-action Zero-Agency whitelist).
- **Telemetry Worker (`cloudflare/telemetry-worker/`):** Accepts opt-in redacted Markdown diagnostic reports from `TelemetryRedactor` + `TelemetryCloudUploader`, storing them in Cloudflare R2 under an `HSN-XXXX` reference code.
- **Independent OTA (`ota/`, `docs/OTA_DISTRIBUTION.md`):** Dual-channel (`stable` / `beta`) Cloudflare R2 + GitHub distribution using `version.json`, HTTP Range resume, mandatory SHA-256 verification, APK `v2/v3` signing key rotation (`lineage`), and silent DO installation (deferred while `BankingCloakManager` is active).

---

## 8. Persistence & Concurrency Model

- **Jetpack Room `2.7.0` (`antiporn_guard.db`):** Schema `v11` in WAL mode with `11` entities and `9` DAOs, lossless migrations, and `BlackBoxRecorder` (5,000-row diagnostic ring buffer).
- **Preferences & Hardware-Backed Keys:** Scoped `SharedPreferences` (no Jetpack DataStore) for lightweight flags; `AndroidKeyStore` AES/GCM encryption for QR delay-lock payloads.
- **Concurrency:** Coroutines (`1.10.1`) with injected `@ApplicationScope`, `viewModelScope`/`lifecycleScope`, `goAsync()` in `BroadcastReceiver`s, and `WorkManager 2.9.1` for periodic tasks (`>= 15m`, zero fast-polling loops).
