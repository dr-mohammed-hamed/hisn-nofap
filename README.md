# «Hisn» (حِصْن) - Enterprise Zero-Trust AntiPorn Device Owner 🛡️

<p align="center">
  <a href="README.ar.md"><strong>🇸🇦 اقرأ التوثيق الكامل باللغة العربية (Read in Arabic)</strong></a>
  <br />
  <a href="ARCHITECTURE.md"><strong>🏗️ Full Systems Architecture</strong></a> · <a href="llms.txt"><strong>🤖 AI / LLM Index (llms.txt)</strong></a>
</p>

<p align="center">
  <img src="art/hisn_brand_logo.png" alt="Hisn Brand Logo" width="160" style="border-radius: 28px; box-shadow: 0 8px 24px rgba(0,0,0,0.18);" />
</p>

<p align="center">
  <strong>Advanced Self-Control & Zero-Trust Digital Defense Stack for Android</strong>
  <br />
  <em>On-Device Vision AI (LiteRT + KLT) + Kernel-Level Device Owner Enforcement + Zero-Cloud by Default</em>
</p>

<p align="center">
  <a href="version.json"><img src="https://img.shields.io/badge/Main-V2.0%20RC%20(v1.99.7--beta.7%20%7C%20Stable%20v1.99.6)-0D9488.svg?style=for-the-badge" alt="Version: V2.0 RC / Stable v1.99.6" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg?style=for-the-badge&logo=gnu" alt="License: GPL-3.0" /></a>
  <a href="https://developer.android.com/about/versions/16"><img src="https://img.shields.io/badge/Platform-Android%207.0--16%20(API%2024--36)-brightgreen.svg?style=for-the-badge&logo=android" alt="Platform: Android" /></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.4.10%20(KSP%202.2)-7F52FF.svg?style=for-the-badge&logo=kotlin" alt="Kotlin" /></a>
  <a href="app/src/test/java"><img src="https://img.shields.io/badge/Tests-2%2C960%2B%20Android%20%2B%2035%20Worker%20Tests-success.svg?style=for-the-badge&logo=testinglibrary" alt="Automated Tests" /></a>
  <a href="docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md"><img src="https://img.shields.io/badge/Vision%20AI-100%25%20On--Device%20(LiteRT%20%2B%20KLT)-purple.svg?style=for-the-badge&logo=tensorflow" alt="Vision AI" /></a>
  <a href="ARCHITECTURE.md"><img src="https://img.shields.io/badge/Privacy-Zero--Cloud%20by%20Default-0284C7.svg?style=for-the-badge&logo=securityscorecard" alt="Privacy: Zero-Cloud by Default" /></a>
  <a href="docs/OTA_DISTRIBUTION.md"><img src="https://img.shields.io/badge/OTA-Cloudflare%20R2%20%7C%20v2%2Fv3%20Lineage-orange.svg?style=for-the-badge&logo=cloudflare" alt="OTA Distribution" /></a>
  <a href="#-support-the-developer"><img src="https://img.shields.io/badge/Support-💖%20Support_Hisn-ff69b4.svg?style=for-the-badge&logo=githubsponsors" alt="Support Hisn Development" /></a>
</p>

---

## 📑 Table of Contents

1. [Full Capability Matrix (At a Glance)](#-full-capability-matrix-at-a-glance)
2. [Executive Vision & Medical-Engineering Paradigm](#-executive-vision--medical-engineering-paradigm)
3. [Visual Product Showcase](#-visual-product-showcase)
4. [Core Developer Invariant: Permanent ADB Preservation](#-core-developer-invariant-permanent-adb-preservation)
5. [High-Level System Topology & Architecture](#-high-level-system-topology--architecture)
6. [The 6 Modular Kernel Shields + Behavioral Defense Layer](#-the-6-modular-kernel-shields--behavioral-defense-layer)
7. [On-Device Vision AI & Neural Tracking Pipeline](#-on-device-vision-ai--neural-tracking-pipeline)
8. [The "Waqfa" Behavioral Circuit Breaker](#-the-waqfa-behavioral-circuit-breaker)
9. [Zero-Account-Loss Activation & Provisioning Guide](#-zero-account-loss-activation--provisioning-guide)
10. [Verified Engineering Metrics & Test Suites](#-verified-engineering-metrics--test-suites)
11. [Architectural Documentation Portal](#-architectural-documentation-portal)
12. [Local Build, CI/CD Pipeline & Zero-Leak Gate](#-local-build-cicd-pipeline--zero-leak-gate)
13. [Support the Developer](#-support-the-developer)
14. [Contributing, Responsible Disclosure & License](#-contributing-responsible-disclosure--license)

---

## ⚡ Full Capability Matrix (At a Glance)

| Subsystem | Key Capabilities & Mechanisms | Code & Deep Docs |
| :--- | :--- | :--- |
| **1. Device Owner, OEM Profiles & PiP Coach** | PC-less, zero-account-loss Wireless ADB (`AdbMdnsDiscovery`, in-tree `SPAKE2` with memory zeroization, 3-layer account freeze, 7-step verifier), declarative 7-OEM `ActivationProfileRegistry`, auto-collapsing `WizardChecklistPlanner`, native PiP `CoachPipController` + direct-reply notifications, and Enterprise QR/OOBE. | [`provisioning/`](app/src/main/java/com/drmohammed/antiporn/provisioning), [DO Guide](docs/device-owner-guide.md) |
| **2. 6 Kernel Shields & Watchdog** | `SystemTamperShield`, `DnsShield`, `VpnShield`, `CurfewShield`, `BrowserShield`, `AppSuspensionShield`, `HisnDeviceAdminService` (`BIND_DEVICE_ADMIN`), and `DnsFastHealEngine` (1–3ms). | [`shields/`](app/src/main/java/com/drmohammed/antiporn/shields), [`watchdog/`](app/src/main/java/com/drmohammed/antiporn/watchdog) |
| **3. Hybrid Zero-Alloc VPN & DNS** | Memory-mapped `hisn_dns_filter.bin` (`MappedByteBuffer`, 64-bit FNV-1a), 30+ DoH sinkholes, RFC 9293 `TCP RST` on ports `853/443/53`, 3-tier DoT/DoH failover, SafeSearch & YouTube Restricted. | [`core/network/`](app/src/main/java/com/drmohammed/antiporn/core/network), [`curfew/`](app/src/main/java/com/drmohammed/antiporn/curfew) |
| **4. 100% On-Device Vision AI** | `halalify_v2.tflite` (`YOLO26n-P2`, 2.85 MB) via LiteRT 1.4.0 GPU/XNNPACK (Zero-GC), 5-level `KltOpticalFlowTracker` (60 FPS), Android 14+ `takeScreenshotOfWindow`, `FrameDifferencer` (0% static CPU). | [`ai/`](app/src/main/java/com/drmohammed/antiporn/ai), [AI Spec](docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md) |
| **5. Fortress & Reusable Kiosk Mode** | Non-bypassable emergency & custom focus lockdowns with dual-clock (`elapsedRealtime` + `TrustedTime`), set-algebra policy intersection (`EffectiveRestrictionResolver`), and allow-list Kiosk lockdown (`HisnKioskController` / `HisnKioskHostActivity`). | [`fortress/`](app/src/main/java/com/drmohammed/antiporn/fortress), [`core/kiosk/`](app/src/main/java/com/drmohammed/antiporn/core/kiosk) |
| **6. Waqfa Circuit Breaker & Dhikr Mode** | Mindful intent-and-timer gate before opening distracting apps (`WaqfaGateActivity`), timed session limits, escalating cooldowns, and guided dhikr counter with pacing guard & `HisnHaptics`. | [`waqfa/`](app/src/main/java/com/drmohammed/antiporn/waqfa) |
| **7. PageShield** | In-app detection and blocking of addictive short-form feeds (YouTube Shorts & Facebook Reels) with backstack-trap protection. | [`pageshield/`](app/src/main/java/com/drmohammed/antiporn/pageshield) |
| **8. WordShield** | $O(n)$ immutable Aho-Corasick matcher with Arabic diacritic/letter normalization and Scunthorpe protection across browser URL bars and chosen apps; zero text logging. | [`wordshield/`](app/src/main/java/com/drmohammed/antiporn/wordshield) |
| **9. AppTimer** | Event-driven daily app quotas with `TrustedTimeProvider` (SNTP quorum + `ELAPSED_REALTIME_WAKEUP` + `BOOT_COUNT`) and UsageStats gap healing. | [`apptimer/`](app/src/main/java/com/drmohammed/antiporn/apptimer) |
| **10. Zero-Trust New-Install & Browsers** | `PackageChangeHandler` freezes newly installed APKs until approved; `BrowserShield` locks Incognito, SafeSearch, and built-in DoH across Chromium browsers. | [`appmanager/`](app/src/main/java/com/drmohammed/antiporn/appmanager), [Policy Registry](docs/APP_POLICY_REGISTRY.md) |
| **11. Safe Banking & Telecom Bypass** | `BankingCloakManager` temporarily cloaks A11y/overlays for Egyptian/GCC banking apps (InstaPay, NBE, CIB, etc.) with dual fail-safe restore + zero-rated carrier VPN bypass. | [`banking/`](app/src/main/java/com/drmohammed/antiporn/banking) |
| **12. 7-OEM Hardening** | Samsung One UI 8.5+ / Knox 3.13+ Galaxy Store restoration (`KspPolicySchemaMapper`), Xiaomi Dual Apps & MIUI process-killer resilience, Android 15/16 Private Space block. | [`kb_do_oem_guide.md`](cloudflare/ai-assistant-worker/kb/kb_do_oem_guide.md), [`kb_loopholes_catalog.md`](cloudflare/ai-assistant-worker/kb/kb_loopholes_catalog.md) |
| **13. Accountability & Cloud Sync** | Zero-Cloud by Default (`is_cloud_sync_enabled = false`). Opt-in single-guardian lock, 780-line `firestore.rules` (24h/48h server cooldowns), remote teardown/unlock, silent FCM. | [`accountability/`](app/src/main/java/com/drmohammed/antiporn/accountability), [`firestore.rules`](firestore.rules) |
| **14. In-App AI Assistant** | Stateless Cloudflare Worker (`Gemini 2.5 Flash` + failover, Zero-Log), 4-layer OWASP LLM guardrails, offline crisis override, 14-action Zero-Agency whitelist. | [`assistant/`](app/src/main/java/com/drmohammed/antiporn/assistant), [`ai-assistant-worker`](cloudflare/ai-assistant-worker/README.md) |
| **15. Signed OTA & Diagnostics** | Direct signed distribution via Cloudflare R2 OTA + GitHub Releases (outside Google Play, required for Device Owner & zero-account-loss Wireless ADB), HTTP Range resume, SHA-256 + `v2/v3` signing lineage, Room WAL `BlackBoxRecorder`, opt-in `TelemetryRedactor`. | [`ota/`](app/src/main/java/com/drmohammed/antiporn/ota), [`telemetry/`](app/src/main/java/com/drmohammed/antiporn/telemetry) |
| **16. UX V2 & Design System v2.0** | Semantic `?attr/*` tokens, `@style/TextAppearance.Hisn.*` typography, strict RTL logical properties, unified Arabic glossary, and 5 CI-enforced `rg` audit gates. | [`docs/DESIGN_SYSTEM.md`](docs/DESIGN_SYSTEM.md), [`AGENTS.md`](AGENTS.md) |

> **Direct Distribution Note:** Hisn is distributed directly via signed **Cloudflare R2 OTA** and **GitHub Releases** (outside Google Play) because Device Owner provisioning and zero-account-loss Wireless ADB setup rely on system-level capabilities incompatible with Play Store policies.

---

## 📖 Executive Vision & Medical-Engineering Paradigm

**«Hisn» (AntiPorn DO)** is an enterprise-grade digital defense system engineered at the intersection of **clinical neurobiology** and **AOSP kernel-level zero-trust systems engineering**.

Developed by **Dr. Mohammed Hamed** (physician and systems engineer), this project dismantles the traditional, flawed paradigm of relying on ephemeral human willpower during impulsive dopamine rushes. Instead, it deploys **friction-enforced behavioral circuit breakers** and **immutable OS-level barriers**.

### Core Architectural Pillars:
* **The Dopamine Circuit Breaker:** Neuroscience proves that impulsive cravings follow a temporal wave (*Urge Surfing*) peaking within the first 90 seconds. Hisn enforces intentional physiological friction (mindful breathing gates, delayed QR unlocks, non-skippable reflection prompts) allowing the prefrontal cortex to regain control.
* **Kernel & OS-Level Zero-Trust Enforcement:** Leveraging Android Enterprise **Device Owner (DPM)** privileges, the system applies tamper-proof restrictions immune to bypass, force-stops, safe-mode reboots, guest user creation, or impulsive uninstallation.
* **100% On-Device Neural Vision (Zero-Cloud Privacy):** All visual stream inferences run entirely locally on the phone's NPU/CPU. Zero frames, zero telemetry, and zero screenshots ever leave the hardware boundary.
* **Mobile Engineer Invariant:** Full digital discipline is maintained without compromising software engineering workflows. USB debugging and ADB connectivity are permanently preserved by design.

---

## 📸 Visual Product Showcase

<div align="center">

### 1. Core Protection Ecosystem & Active Shields
| Home Dashboard & Commitment Status | 7 Active Protection Shields | Self-Control & Willpower Portal |
|:---:|:---:|:---:|
| <img src="art/screenshots/01_home_screen.jpg" width="240" alt="Home Dashboard" style="border-radius: 14px;" /> | <img src="art/screenshots/02_active_shields.jpg" width="240" alt="Active Shields" style="border-radius: 14px;" /> | <img src="art/screenshots/03_self_control_panel.jpg" width="240" alt="Self-Control Panel" style="border-radius: 14px;" /> |
| **Real-time defense state & score** | **Granular OS-level shield status** | **Friction delays & emergency locks** |

### 2. Temporal Discipline & Encrypted Network Infrastructure
| Time-Locked QR Unlock Delay | Night Curfew & Smart Nap Control | Encrypted DNS over TLS (DoT) |
|:---:|:---:|:---:|
| <img src="art/screenshots/04_qr_scanner_delay.jpg" width="240" alt="QR Scanner Delay" style="border-radius: 14px;" /> | <img src="art/screenshots/05_night_curfew.jpg" width="240" alt="Night Curfew" style="border-radius: 14px;" /> | <img src="art/screenshots/06_network_and_dns_settings.jpg" width="240" alt="Network & DNS Settings" style="border-radius: 14px;" /> |
| **Physical paper QR + intentional timer** | **Scheduled app suspension & curfew** | **Enforced Cloudflare Family DoT** |

### 3. Application Governance & Mindful Reflection Gate
| App Policy Manager (SSOT) | «Waqfa» Mindful Gate | Remote Ward Supervision Portal |
|:---:|:---:|:---:|
| <img src="art/screenshots/07_app_policy_manager.jpg" width="240" alt="App Policy Manager" style="border-radius: 14px;" /> | <img src="art/screenshots/08_waqfa_mindful_gate.jpg" width="240" alt="Waqfa Gate" style="border-radius: 14px;" /> | <img src="art/screenshots/09_remote_ward_control.jpg" width="240" alt="Remote Ward Control" style="border-radius: 14px;" /> |
| **Dynamic app suspension & policy rules** | **Paced breathing & cognitive friction** | **Encrypted guardian policy monitoring** |

### 4. Accountability Center & Mutual Verification
| Cryptographically Paired Accountability Center |
|:---:|
| <img src="art/screenshots/10_accountability_supervision.jpg" width="260" alt="Accountability Center" style="border-radius: 14px;" /> |
| **Trusted guardians, supervised wards, and end-to-end synced policies** |

</div>

---

## 📌 Core Developer Invariant: Permanent ADB Preservation

> [!IMPORTANT]
> ### 🛡️ Permanent USB Debugging & ADB Guarantee:
> * The author of this project and a substantial segment of its target developer community work professionally in **Mobile Software Engineering**.
> * Therefore, the architecture enforces an immutable, non-negotiable **Contractual Invariant**:
>   - ❌ `UserManager.DISALLOW_DEBUGGING_FEATURES` is **NEVER** applied.
>   - ❌ `UserManager.DISALLOW_CONFIG_DEVELOPER_OPTIONS` is **NEVER** applied.
> * **Design Objective:** Close all impulsive on-screen bypass vectors during individual phone usage (enforcing Private DNS, locking down third-party VPNs, disabling incognito browsers, instant AI screen blurring, and freezing distracting apps) while preserving the device as a complete, fully operable development and test workstation via computer-tethered ADB.

---

## 🏗️ High-Level System Topology & Architecture

Hisn follows Clean Architecture with strict modular boundaries between Presentation, Domain/State, Defense Shields, Local AI, and Android OS Kernel APIs:

```mermaid
graph TD
    subgraph UI_Layer ["1. Presentation & UX Layer (UX V2 / DESIGN_SYSTEM v2.0)"]
        UI1["5-Tab Navigation: Home, AI Assistant, Self-Control, Accountability, Settings"]
        UI2["Waqfa Mindful Gate & Fortress Lockdowns"]
        UI3["ScreenBlurOverlayManager (TYPE_ACCESSIBILITY_OVERLAY)"]
    end

    subgraph Domain_State ["2. Domain, Behavioral & Policy Layer (Koin 3.5.6)"]
        VM["ViewModels, StateFlow & EffectiveRestrictionResolver"]
        AP_REG["AppPolicyRegistry (SSOT 5-Tier) + PackageChangeHandler"]
        BEH["WordShield (Aho-Corasick) · PageShield · AppTimer · BankingCloak"]
        TT["TrustedTimeProvider (SNTP Quorum + ELAPSED_REALTIME + BOOT_COUNT)"]
    end

    subgraph Defense_Shields ["3. Six Modular Kernel Shields & Hybrid Network"]
        S1["SystemTamperShield (Anti-SafeMode, Private Space & MultiUser)"]
        S2["AppSuspensionShield (Silent Freeze / Blacklist)"]
        S3["DnsShield + DnsFastHealEngine (1–3ms DoT Self-Heal)"]
        S4["VpnShield + Local VPN (hisn_dns_filter.bin + TcpRstPacketBuilder)"]
        S5["CurfewShield (Weekday/Weekend Schedules + Blackhole)"]
        S6["BrowserShield (11 Chromium Policies, No Incognito/DoH)"]
        A11Y["HisnAccessibilityService (OnDemandA11yController Standby)"]
    end

    subgraph Local_Edge_AI ["4. 100% On-Device Vision AI Pipeline (Zero Frame Upload)"]
        CAP["Android 14+ takeScreenshotOfWindow / MediaProjection"]
        FD["FrameDifferencer (0% CPU Static Skip)"]
        HLF["Halalify v2 (halalify_v2.tflite / YOLO26n-P2 / LiteRT GPU+XNNPACK)"]
        KLT["5-Level Pyramidal KLT Tracker (60 FPS, ~1.2–1.8ms)"]
    end

    subgraph OS_Kernel ["5. AOSP Device Owner & Local Persistence"]
        DPM["DevicePolicyManager via SafeDpmGateway + HisnDeviceAdminService"]
        ADB_G["Permanent USB Debugging Preservation Invariant"]
        ROOM["Room 2.7.0 WAL (Schema v11, 11 Entities, 9 DAOs) + BlackBoxRecorder"]
    end

    subgraph OptIn_Cloud ["6. Opt-In Cloud & Edge Layer (Zero-Cloud by Default)"]
        FS["Firebase Firestore (780-line Rules) + Silent FCM"]
        AIW["Cloudflare AI Assistant Worker (Zero-Log, OWASP Guardrails)"]
        TEL["Cloudflare Telemetry Worker (Redacted R2)"]
        R2["Cloudflare R2 OTA (v2/v3 Signing Lineage)"]
    end

    UI1 --> VM
    VM --> AP_REG
    VM --> BEH
    AP_REG --> Defense_Shields
    Defense_Shields --> DPM
    DPM --> ADB_G
    CAP --> FD
    FD --> HLF
    HLF --> KLT
    KLT --> UI3
    DPM --> ROOM
    R2 --> DPM
    VM -. "Opt-In Only" .-> FS
    UI1 -. "Opt-In Only" .-> AIW
    ROOM -. "Opt-In Redacted" .-> TEL
```

---

## 🛡️ The 6 Modular Kernel Shields + Behavioral Defense Layer

System policies are governed centrally by [`AppPolicyRegistry`](docs/APP_POLICY_REGISTRY.md) (Single Source of Truth - SSOT) and enforced by 6 modular kernel shields in [`shields/`](app/src/main/java/com/drmohammed/antiporn/shields):

| Defense Shield | Target Vector | AOSP Enforcement APIs | Resilience & Recovery Mechanism |
| :--- | :--- | :--- | :--- |
| **1. `SystemTamperShield`** | OS tampering, Private Space, Multi-User, Safe Mode | `DISALLOW_SAFE_BOOT`, `DISALLOW_ADD_USER`, `DISALLOW_USER_SWITCH`, `DISALLOW_ADD_MANAGED_PROFILE`, `DISALLOW_ADD_PRIVATE_PROFILE`, `DISALLOW_FACTORY_RESET` | Detects tampering or profile creation attempts and reapplies restrictions via `HisnDeviceAdminService` (`BIND_DEVICE_ADMIN`). |
| **2. `AppSuspensionShield`** | Impulsive distraction, proxy browsers, bypass tools | `setPackagesSuspended`, `setApplicationHidden` | Immediate silent suspension of permanently blacklisted packages (Telegram/forks, Reddit, X, TikTok, Tor/Opera/Firefox, LADB/Termux) + custom/new-install locks. |
| **3. `DnsShield`** | Unfiltered DNS, DoH bypass, DNS drift | `setGlobalPrivateDnsModeSpecifiedHost`, `DISALLOW_CONFIG_PRIVATE_DNS` | Enforces DoT (default `family.cloudflare-dns.com`), audited by `PrivateDnsDriftWatcher` + `DnsFastHealEngine` (**1–3ms** fast-heal), paired with Hybrid Local VPN (`hisn_dns_filter.bin` + `TcpRstPacketBuilder`). |
| **4. `VpnShield`** | Filter evasion via third-party VPN tunnels | `UserManager.DISALLOW_CONFIG_VPN` | System-wide kernel restriction preventing third-party VPN apps from starting a `VpnService` tunnel. |
| **5. `CurfewShield`** | Late-night usage & impulsive focus breaks | `CurfewVpnTunnelHandler`, `ALLOW_LIST` / `BLOCK_LIST` suspension | Enforces customizable weekday and weekend curfew schedules with optional VPN blackhole, plus `Fortress` dual-clock focus lockdowns. |
| **6. `BrowserShield`** | Incognito browsing, SafeSearch off, built-in DoH | Chromium Enterprise `setApplicationRestrictions` | Locks `IncognitoModeAvailability = 1`, `ForceGoogleSafeSearch = true`, `BrowserGuestModeEnabled = false`, `BuiltInDnsClientEnabled = false`, and `DnsOverHttpsMode = "off"` across Chromium browsers. |

### Modular Accessibility & Behavioral Defense Engines
* **`OnDemandA11yController`:** `Zero-Accessibility-When-Unused` standby architecture with strict password-node exclusion.
* **`WordShield` (`wordshield/`):** $O(n)$ immutable Aho-Corasick matcher with Arabic diacritic/letter normalization and Scunthorpe protection; zero text logging.
* **`PageShield` (`pageshield/`):** In-app detection and blocking of YouTube Shorts and Facebook Reels with backstack-trap mitigation.
* **`Waqfa` & `AppTimer` & `Fortress`:** Mindful intent-and-timer gates, event-driven daily quotas (`TrustedTimeProvider`), and dual-clock non-bypassable lockdowns.
* **`BankingCloakManager` (`banking/`):** Temporarily cloaks Accessibility/overlays for registered Egyptian & GCC banking apps with dual fail-safe restoration.

---

## 🧠 On-Device Vision AI & Neural Tracking Pipeline

To protect user privacy with **zero cloud frame uploads** and minimal battery impact, Hisn uses a unified LiteRT + KLT pipeline:

```
[Android 14+ takeScreenshotOfWindow / MediaProjection]
                 ↓
[FrameDifferencer (<0.2ms)] ──(Screen is Static)──> Skip Processing (0% CPU / Zero Battery Waste)
                 ↓ (Motion or Content Change Detected)
[Halalify v2 (halalify_v2.tflite — YOLO26n-P2, LiteRT 1.4.0 GPU/XNNPACK, Zero-GC)]
                 ↓ (Detection Bounding Boxes)
[5-Level Pyramidal KltOpticalFlowTracker (60 FPS, ~1.2–1.8ms/frame)]
                 ↓
[ScreenBlurOverlayManager] ──> Instant TYPE_ACCESSIBILITY_OVERLAY blur
```

* **Zero-Occlusion Capture:** Uses `takeScreenshotOfWindow` on Android 14+ (API 34+) so Hisn's own blur overlays never occlude detection, with `MediaProjection` fallback on older OS versions.
* **Archived Legacy Model:** `NudeNet v3` (`nudenet_320.onnx`) is cleanly archived in [`features_archive/nudenet/`](features_archive/nudenet/RESTORE_GUIDE.md) with a 4-step restore guide, reducing production APK size by ~37 MB. See [`LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md`](docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md) for full benchmarks (51.2 FPS stress test, 0.11 MB memory drift) and FMEA.

---

## ⏳ The "Waqfa" Behavioral Circuit Breaker

Impulsive urges follow a neurobiological surge curve. The **«Waqfa» (وقفة) Gate** acts as an intentional circuit breaker:

* **Paced Breathing & Reflection:** Opening borderline or shopping applications triggers a full-screen mindful overlay requiring controlled breathing and reflection before access is granted.
* **Non-Skippable Delay Countdown:** A timed cooling-off window interrupts autonomic dopamine spikes, returning executive control to the user's prefrontal cortex.
* **Session Rate Limiting:** Managed by `WaqfaSessionManager`, successive attempts to reopen restricted apps incur progressively longer cooling periods.

---

## ⚡ Zero-Account-Loss Activation & Provisioning Guide

> [!TIP]
> ### 🔓 The AOSP Zero-Account Bypass Breakthrough:
> In pure Android (AOSP), `DevicePolicyManagerService.enforceCanSetDeviceOwnerLocked()` rejects Device Owner setup if any user accounts (Google, WhatsApp, banking) exist.  
> However, an architectural exception exists: **when `user_setup_complete = 0`, AOSP skips all account and multi-user checks entirely!**  
> Hisn leverages this mechanism natively, allowing users to activate full Device Owner rights **WITHOUT wiping their phone or removing a single account**. Read the complete deep-dive in **[The Complete Device Owner Guide](docs/device-owner-guide.md)**.

```mermaid
graph TD
    Start["Install Hisn APK on Device"] --> Choice{"Preferred Activation Vector"}
    
    Choice -->|Zero PC Required| AdbWay["Method 1: In-App Self-Activation<br/>Native Local Wireless ADB Engine (TLS 1.3 / SPAKE2)"]
    Choice -->|Connected to PC via USB| PCWay["Method 2: One-Click Desktop ADB Script<br/>Zero user_setup_complete + Cache Refresh"]
    Choice -->|Brand New Device / Factory Reset| QRWay["Method 3: Android Enterprise QR Code<br/>Zero-Touch Optical Camera Setup"]
    
    AdbWay --> Success["Full Device Owner Activated with All Accounts Preserved!"]
    PCWay --> Success
    QRWay --> Success
```

### Method 1: On-Device Self-Activation (Zero PC, Zero Account Deletion)
1. Install the APK: `adb install -r app-release.apk` (or download and install directly on device).
2. Enable **Wireless Debugging** in Android Developer Options.
3. Open Hisn and navigate to the **Provisioning Wizard**:
   - The app natively supports automated pairing over local loopback TLS 1.3 / SPAKE2 (`DeviceOwnerPromoter.kt`) directly from the device.
4. Tap **"Confirm & Activate Maximum Protection"**; the app automatically zeroes `user_setup_complete`, flushes the DPM cache, and promotes itself in seconds without touching your accounts.

---

### Method 2: Fast PC Command-Line Activation (ADB Without Account Loss)
With the phone connected to your PC via USB:

#### For Android 12 to 16 (API 31 to 36):
```cmd
:: 1. Temporarily toggle user_setup_complete to bypass account checks
adb shell settings put secure user_setup_complete 0

:: 2. Grant Device Owner privileges
adb shell dpm set-device-owner com.drmohammed.antiporn/.AdminReceiver

:: 3. Restore setup state immediately
adb shell settings put secure user_setup_complete 1
```

> [!NOTE]
> On certain OEM skins (OneUI, HyperOS) where DPM caches state in memory, **Hisn's built-in Wireless ADB Promoter (`AdbPromotionExecutor`)** embeds the `SetupStateHelper` DEX payload automatically and falls back to 3-layer safe temporary account freezing—no external `.jar` file is needed.

#### For Legacy Devices (Android 7 to 11):
Temporarily disable Google account services, assign owner, and re-enable:
```cmd
adb shell pm disable-user com.google.android.gms
adb shell dpm set-device-owner com.drmohammed.antiporn/.AdminReceiver
adb shell pm enable com.google.android.gms
```

---

### Method 3: Android Enterprise QR Code Provisioning (Fresh Setup)
1. On a new or factory-reset device, tap the welcome screen 6 times to open the QR camera.
2. Scan the enterprise payload generated by:
   ```powershell
   .\scripts\generate_qr_payload.ps1
   ```
3. Android OS automatically downloads, installs, and provisions Hisn as the immutable Device Owner.

---

### 🛡️ Tamper Resistance & Safe Deactivation Architecture
To prevent impulsive relapses during psychological vulnerability, Hisn does not expose unauthenticated instant teardown buttons. Complete de-provisioning and Device Owner removal is securely managed from within the app via `DeviceOwnerTeardownManager`:
* **Standalone Mode:** Requires an immutable 48-hour cooling-off cooldown period before privileges can be revoked.
* **Supervised Mode:** Requires partner approval or a 24-hour emergency breakout countdown tracked strictly by server timestamps.

> 🛠️ **Engineering & Testing Reference:**  
> Legitimate developers and security researchers testing on development devices can consult the [Developer De-provisioning Reference in docs/device-owner-guide.md](docs/device-owner-guide.md#developer-de-provisioning) for ADB teardown commands.

---

## 📊 Verified Engineering Metrics & Test Suites

The codebase is continuously audited and verified against rigorous static and dynamic analysis gates:

| Engineering Metric | Current Verified Value | Architecture Notes |
| :--- | :---: | :--- |
| **Main Branch / Stable Channel** | **`v1.99.7-beta.7` (`versionCode = 67`, V2.0 RC)** | Active `main` baseline; stable OTA manifest ([`version.json`](version.json)) tracks the current public release (`v1.99.6`). |
| **Production Codebase Footprint** | **`780+` Kotlin/Java files & `130+` XML layouts** | Modular Android packages + in-tree `spake2`, governed by [`PROJECT_CONSTITUTION.md`](PROJECT_CONSTITUTION.md) (zero `!!` force-unwraps) and [`docs/DESIGN_SYSTEM.md`](docs/DESIGN_SYSTEM.md) v2.0. |
| **Automated Test Suites** | **`320+` Android Suites + `2` Worker Suites** | **`2,960+`** Android `@Test` cases + **`35`** Cloudflare Worker tests covering shields, AI, DNS/VPN, DB migrations, provisioning, and UI logic. |
| **Cloud & Edge Infrastructure** | **2 Cloudflare Workers + Firestore** | `ai-assistant-worker`, `telemetry-worker`, and [`firestore.rules`](firestore.rules) with CI-verified Node 20+ test suites. |
| **Target Android Environment** | **Android 16 (API 36)** | Fully backward compatible down to Android 7.0 (API 24 - Nougat). |
| **Core Libraries & Runtime** | **Kotlin 2.4.10 / AGP 9.0.1 / KSP 2.2.0** | **Koin 3.5.6**, **Jetpack Room 2.7.0** (WAL, **schema `v11`**, **11 entities**, **9 DAOs**), **LiteRT 1.4.0**, **WorkManager 2.9.1**. |

---

## 📚 Architectural Documentation Portal

Comprehensive documentation is indexed across [`docs/`](docs/README.md), [`ARCHITECTURE.md`](ARCHITECTURE.md), [`llms.txt`](llms.txt), and [`scripts/`](scripts/README.md):

* 🏗️ **[Full Systems Architecture Blueprint (ARCHITECTURE.md)](ARCHITECTURE.md):**  
  Unified English reference covering all 26 Android packages, network/VPN pipeline, Vision AI, 7-OEM matrix, and Cloudflare/Firestore infrastructure.
* 🤖 **[AI / LLM Fast-Read Index (llms.txt)](llms.txt):**  
  Concise machine-friendly index of all 15+ production subsystems, verified metrics, and documentation entrypoints.
* 🧠 **[On-Device Vision AI Spec & Benchmarks (LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md)](docs/LOCAL_AI_MODELS_SPEC_AND_BENCHMARKS.md):**  
  `halalify_v2.tflite` channel decoding, 51.2 FPS KLT stress test (0.11 MB drift), and FMEA.
* 🛡️ **[33 Android Bypass Vectors & Defenses (kb_loopholes_catalog.md)](cloudflare/ai-assistant-worker/kb/kb_loopholes_catalog.md):**  
  Exhaustive defensive catalog of Android 10–16 bypass loopholes and how Hisn closes each one.
* 📲 **[7-OEM Device Owner & Keep-Alive Guide (kb_do_oem_guide.md)](cloudflare/ai-assistant-worker/kb/kb_do_oem_guide.md):**  
  Manufacturer-specific hardening for Samsung, Xiaomi, OPPO/Realme, Huawei, Vivo, Transsion, and Stock Android.
* 🤖 **[In-App AI Assistant Worker (cloudflare/ai-assistant-worker/README.md)](cloudflare/ai-assistant-worker/README.md):**  
  Stateless Zero-Log Cloudflare Worker (`Gemini 2.5 Flash` + failover) with 4-layer OWASP LLM guardrails.
* 🎨 **[Design System v2.0 & UX Governance (docs/DESIGN_SYSTEM.md)](docs/DESIGN_SYSTEM.md) & [AGENTS.md](AGENTS.md):**  
  Single Source of Truth for semantic tokens, typography, RTL layout rules, unified Arabic glossary, and the 5 CI-enforced `rg` audit gates.
* 📜 **[Project Engineering Constitution (PROJECT_CONSTITUTION.md)](PROJECT_CONSTITUTION.md) & [CLA.md](CLA.md):**  
  Immutable security laws (permanent ADB, `!!` ban, `SafeDpmGateway` isolation) and contributor license agreement.
* 📱 **[AOSP Device Owner Bypass Guide (device-owner-guide.md)](docs/device-owner-guide.md):**  
  Deep analysis of AOSP source code detailing all 5 methods to activate Device Owner without deleting accounts.
* 📘 **[App Policy Registry Architecture (APP_POLICY_REGISTRY.md)](docs/APP_POLICY_REGISTRY.md):**  
  Complete Single Source of Truth (SSOT) specification and 5-tier app policy hierarchy.
* 📡 **[Independent OTA Distribution & Key Rotation (OTA_DISTRIBUTION.md)](docs/OTA_DISTRIBUTION.md):**  
  Guide to hosting releases on Cloudflare R2 and rotating keys via APK Signature Scheme v2/v3 Lineage Rotation.
* 🗺️ **[Generational Anti-Porn Roadmap (GENERATIONAL_ANTIPORN_ROADMAP.md)](docs/GENERATIONAL_ANTIPORN_ROADMAP.md) `[Archived Vision]`:**  
  Foundational architectural philosophy and early generational design vision.
* 🛠️ **[Automation & Deployment Scripts Hub (scripts/README.md)](scripts/README.md):**  
  PowerShell toolset for one-click release publishing, Lineage key signing, backup creation, and QR payload generation.
* 📸 **[Visual Screenshots Gallery (art/screenshots/README.md)](art/screenshots/README.md):**  
  Complete indexed catalog of high-resolution UI screen captures and feature walkthroughs.

---

## 💻 Local Build, CI/CD Pipeline & Zero-Leak Gate

### Clean Clone Setup (Zero Configuration)
1. Clone the repository:
   ```bash
   git clone https://github.com/dr-mohammed-hamed/hisn-nofap.git
   cd hisn-nofap
   ```
2. **Automatic Mock Firebase Setup:**  
   The Gradle build configuration automatically generates a mock `app/google-services.json` if none exists, allowing immediate compilation and unit test execution out of the box without manual setup.
3. **Execute Unit Tests:**
   ```bash
   # Windows (PowerShell)
   .\gradlew.bat testDebugUnitTest

   # Linux / macOS
   ./gradlew testDebugUnitTest
   ```

### CI Quality & Zero-Leak Gates
Our GitHub Actions pipeline ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) enforces strict constitutional and Design System v2.0 gates on every push and pull request: zero secret leaks (`antiporn-release.jks`, `local.properties`, `HISN_CONTEXT.md`), all 5 `rg` Design System gates, Arabic `strings.xml` parity, zero Kotlin `!!` force-unwraps, Android `lintDebug`, full unit test execution, and Node 20+ Cloudflare Worker test suites.

---

## 💖 Support the Developer

**Hisn** is built and maintained independently to remain **100% free, open-source (GPL-3.0), and ad-free** for everyone seeking focus, self-discipline, and digital protection. Voluntary support helps cover Cloudflare R2 OTA/worker hosting, on-device AI hardware, and ongoing engineering time.

> **Transparency Note:** Hisn is an independent open-source software project maintained by an individual developer—not a registered charity, NGO, or official endowment (Waqf). Any contribution is a voluntary personal sponsorship directly to the developer. *(Full Arabic details are in [README.ar.md](README.ar.md).)*

### ✨ Hisn Plus (Optional Supporter Perks)
Core protection in **Hisn** is always **100% free**. **Hisn Plus** is an optional supporter tier that unlocks visual customization perks—including the **Theme Closet** carousel—while helping fund servers, AI infrastructure, and ongoing development.

International **Ko-fi** passes (**one-time payment**, no auto-renewal) at **[ko-fi.com/dr_mohammed_hamed](https://ko-fi.com/dr_mohammed_hamed)**:
* **$5** — 3 Months
* **$15** — 1 Full Year
* **$30** — Patron Bundle (1 Year + 1-Year Gift Code for a friend)

After paying, return to the **Hisn** app and enter the payer name or email to confirm activation.

<div align="center">

<a href="https://paypal.me/mh22887565" target="_blank">
  <img src="https://img.shields.io/badge/PayPal-Sponsor_Hisn-00457C?style=for-the-badge&logo=paypal&logoColor=white" alt="PayPal Developer Support" />
</a>
&nbsp;&nbsp;
<a href="https://ko-fi.com/dr_mohammed_hamed" target="_blank">
  <img src="https://img.shields.io/badge/Ko--fi-Support_Hisn-FF5E5B?style=for-the-badge&logo=kofi&logoColor=white" alt="Ko-fi Developer Support" />
</a>
&nbsp;&nbsp;
<a href="https://ipn.eg/S/mh22887565/instapay/4zd31u" target="_blank">
  <img src="https://img.shields.io/badge/InstaPay-Egypt_Direct-0A6C74?style=for-the-badge&logo=cashapp&logoColor=white" alt="InstaPay Developer Support" />
</a>

</div>

---

## 🤝 Contributing, Responsible Disclosure & License

* 🔒 **Security Disclosures:** Please review our [Security Policy (SECURITY.md)](SECURITY.md) for responsible disclosure guidelines.
* 🛠️ **Contributing Code:** Read our [Contribution Guide (CONTRIBUTING.md)](CONTRIBUTING.md) to adhere to clean code standards.
* 📜 **Open Source Attributions:** Third-party licenses and acknowledgments are cataloged in [NOTICE](NOTICE).

---

## 📜 License

**«Hisn» (AntiPorn DO)** is free and open-source software licensed under the **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**.  
*Free and open-source software maintained independently to protect youth and families from digital addiction.* 🛡️
