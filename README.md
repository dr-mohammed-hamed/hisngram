# HisnGram Android (حِصن جرام) — formerly Puregram

<p align="center">
  <img src="docs/assets/logo.jpg" alt="HisnGram Logo" width="160" />
</p>

[![Telegram Base Version](https://img.shields.io/badge/Telegram%20Base-13.1.1%20(7237)-blue.svg?logo=telegram)](https://github.com/DrKLO/Telegram)
[![Target SDK](https://img.shields.io/badge/Target%20SDK-Android%2036-green.svg?logo=android)](https://developer.android.com)
[![Min SDK](https://img.shields.io/badge/Min%20SDK-Android%2021-orange.svg)](https://developer.android.com)
[![Architecture](https://img.shields.io/badge/ABI-arm64--v8a-purple.svg)](https://developer.android.com/ndk)
[![License: GPL-2.0](https://img.shields.io/badge/License-GPL%202.0-yellow.svg)](LICENSE)
[![Cloud Engine](https://img.shields.io/badge/Cloud%20Engine-Cloudflare%20Workers%20%2B%20D1-orange.svg?logo=cloudflare)](server/cloudflare-worker/)
[![Official Channel](https://img.shields.io/badge/Official%20Channel-@hisn__org-blue.svg?logo=telegram)](https://t.me/hisn_org)

> **HisnGram (حِصن جرام)** is a hardened, family-safe Android client for Telegram built under the **Hisn Ecosystem (منظومة حِصن)** with zero-tolerance moral safety policies, real-time AI content classification, zero-byte media download interception, and active session sentinel controls.

---

> [!NOTE]
> ### 🛡️ ملاحظة معمارية وتاريخية (Architectural & Historical Identity)
> انطلق هذا المشروع في بدايته تحت اسم **Puregram (بيورجرام)** ليعبر عن النقاء التام والبيئة النظيفة الآمنة للأسرة. ومع التوسع والتطوير المعماري، أصبح التطبيق رسمياً العميل الأساسي المعتمد ضمن **منظومة حِصن (Hisn Ecosystem)** تحت اسم **HisnGram (حِصن جرام)**.
>
> **لماذا تحتفظ الملفات والدوال بالبادئة `puregram`؟**  
> لضمان استقرار البنية التحتية، وتفادي كسر الروابط والتوافق الخلفي مع قواعد البيانات المحلية (`MessagesStorage`)، وقنوات MTProto المعتمدة، تم الإبقاء على مسميات الحزم الأساسية `org.telegram.messenger.puregram` وكافة التوابع البرمجية، مع توجيه هوية التطبيق الظاهرة للمستخدم بالكامل نحو **HisnGram / حِصن جرام** والقناة الرسمية `@hisn_org`.

---

## 1. Project Overview & Foundational Philosophy

Telegram is an open, high-performance messaging infrastructure. However, its unmoderated public index exposes families, children, and youth to explicit adult content (NSFW/18+), scam networks, gambling bots, uncurated global searches, and intrusive tracking.

**Puregram** re-engineers the upstream Telegram Android client (`DrKLO/Telegram`) from the ground up to establish a safe, pure, and distraction-free messaging environment. It is not a cosmetic client mod; it is an architectural fork that enforces five fundamental safety contracts:

```
                                    PUREGRAM SAFETY PIPELINE
                                    
  [ User Action ] ──► [ ChannelAccessGate (Fail-Closed) ] ──► [ TelegramNativeGuard (Scam/Adult/Fake) ]
                                    │                                          │
                                    ├── Verdict: ALLOWED                       ▼ Violation Detected
                                    │         │                         [ Immediate Auto-Ban ]
                                    │         ▼                                │
                                    │   [ Chat Opens ]                         ▼
                                    │                          [ Zero-Byte Download Shield Active ]
                                    │                                          │
                                    └── Verdict: UNKNOWN / REVIEW              ▼
                                              │               [ Forward Sanitized & Media Wiped ]
                                              ▼
                                 [ Manual AI Scan (5-LLM Cascade) ] ──► [ Cloudflare D1 Sync ]
```

1. **Synchronous Fail-Closed Pre-Open Gating**: Channels, megagroups, basic groups, and bots are blocked from rendering by default until evaluated and explicitly marked `ALLOWED`. Unknown entities require deliberate, manual AI verification before access is granted.
2. **Zero-Byte Download Contract**: If an entity is unverified, under review, or blocked, media downloads are halted before network sockets emit or receive file chunks (`FileLoader.loadFileInternal` returns `null`).
3. **Universal Forward Sanitization**: Forwarded messages from prohibited sources are scrubbed in real-time across all chat dialogs (including private 1-to-1 chats), stripping media and replacing text with moral alerts.
4. **Active Session Sentinel & Anti-Circumvention**: A background watchdog monitors account sessions in real-time, instantly revoking unauthorized Web sessions, blocking external web QR logins, and redacting Web OTP codes sent by Telegram (`777000`).
5. **Radical De-Cluttering & Performance**: Stories, sponsored promotional ads, inline bot triggers, mini-app WebViews, and in-app browser exploits are stripped or disabled at the controller and MTProto network layers.

---

## 2. Competitive Matrix

| Feature / Capability | Official Telegram | Nekogram / Plus / Forkgram | AyuGram | Puregram Android |
| :--- | :---: | :---: | :---: | :---: |
| **Fail-Closed Content Gate** | ❌ None (Open) | ❌ None | ❌ None | ✅ **Yes (O(1) Pre-Open Check)** |
| **Zero-Byte Media Interception** | ❌ Buffers preview | ❌ Buffers preview | ❌ Buffers preview | ✅ **Yes (`FileLoader` Hard-Stop)** |
| **Multi-Provider AI Inspection** | ❌ None | ❌ None | ❌ None | ✅ **Multi-Tier Cascade + D1** |
| **Native NSFW/Scam Fast-Path** | ❌ Client renders | ❌ Client renders | ❌ Bypasses flags | ✅ **Instant Auto-Ban & Cloud Sync** |
| **Forward Sanitization** | ❌ Raw forward | ❌ Raw forward | ❌ Raw forward | ✅ **Dynamic Text & Media Scrub** |
| **Session Sentinel (Anti-Web)** | ❌ Allows all | ❌ Allows all | ❌ Allows all | ✅ **Instant Web Session Eviction** |
| **Web OTP Code Redaction** | ❌ Cleartext | ❌ Cleartext | ❌ Cleartext | ✅ **Regex Redaction for Web OTP** |
| **Stories Elimination** | ⚠️ Toggle/Mute only | ⚠️ UI-only hide | ⚠️ UI-only hide | ✅ **Total Core & Network Bypass** |
| **Global Search Lockdown** | ❌ Global results | ❌ Global results | ❌ Global results | ✅ **Local Storage Search Only** |
| **Inline Bots & Mini-Apps** | ❌ Enabled | ❌ Enabled | ❌ Enabled | ✅ **Disabled at MTProto Choke** |
| **Sponsored Ads Elimination** | ❌ Requires Premium | ⚠️ UI-only hide | ⚠️ UI-only hide | ✅ **Network-Level Request Drop** |
| **Desktop Companion Sync** | ❌ None | ❌ None | ❌ None | ✅ **PureGram Desktop (Unigram) Whitelist** |
| **Native RTL & Arabic Typography** | ⚠️ Generic | ⚠️ Generic | ⚠️ Generic | ✅ **Deep Arabic / Islamic Theme Parity** |

---

## 3. Key Features & Implementation Details

### 🛡️ AI Content Inspection Engine (5-Provider Cascade)
Puregram integrates a serverless AI inspection gateway deployed on Cloudflare Workers and backed by Cloudflare D1 persistent storage:
- **Cascade Priority**: Automatically fails over across **Groq Cloud** (`qwen/qwen3.8-27b`), **Cerebras Cloud** (`qwen-3.8-27b`), **Google Gemini** (`gemma-4-26b-a4b-it`), **OpenRouter**, and **NVIDIA NIM** (`minimaxai/minimax-m3.1-flash`), with fallback to custom OpenAI-compatible endpoints.
- **Fail-Closed Anti-Poisoning Floor**: Clean verdicts require a minimum confidence score of `50%` and an explicit reason. Any ambiguous verdict is quarantined to `REVIEW` status.
- **Permanent Verdict Caching**: Stored verdicts remain valid in memory and persistent storage, triggering re-scans only upon manual user request.

### ⚡ Native Telegram Guard & Keyword Heuristics
- **Native Restriction Inspector**: Inspects `TLRPC.Chat.restriction_reason` and detects native platform tags (`sensitive`, `porn`, `nsfw`, `adult`, `fake`, `scam`), excluding non-adult flags (such as copyright or local statutes).
- **Curated Word-Boundary Matcher**: Scans titles and usernames for unambiguous Arabic and Latin explicit terms, routing matches into the fail-closed `REVIEW` tier without triggering false positives on common words.

### 🔒 Session Sentinel & Anti-Circumvention
To prevent children or family members from bypassing Puregram's guardrails via uncensored browsers or desktop clients:
- **Telegram Web Interception**: Detects login attempts to `web.telegram.org` and immediately terminates the session via `TL_account.resetAuthorization`.
- **OTP Code Shielding**: Automatically redacts login verification codes delivered by service notifications (`777000`) if the destination is identified as a web browser.
- **QR Authorization Filter**: Intercepts QR auth scans in `LaunchActivity`, rejecting unapproved web clients and permitting only certified clients such as PureGram Desktop (Unigram API ID: `20448456`).
- **Resilience Engine**: Built-in 15-minute background throttling, 1.5-second debouncing, and a 24-hour circuit-breaker cooldown protecting against Telegram's `FRESH_RESET_AUTHORISATION_FORBIDDEN` error.

### 🚫 Complete Elimination of Distractions & Risk Vectors
- **Stories Fully Disabled**: Zero CPU cycles, storage operations, or network requests spent on stories. Completely eliminated across `MessagesController`, `NotificationsController`, `StoriesStorage`, and `SharedMediaLayout`.
- **Global Search Blocked**: Blocks `TL_messages_searchGlobal`, `TL_contacts_search`, and `TL_channels_searchPosts`. Search is strictly limited to local messages, contacts, and participants.
- **Inline Bots & Mini-Apps Gated**: Inline queries (`@bot ...`) and bot store views (`TL_bots.getPopularAppBots`) are short-circuited at the network layer (`ConnectionsManager`).
- **In-App Browser & YouTube Gated**: Enforces navigation via hardened external browsers; in-app WebViews and embedded YouTube web players are disabled.
- **Media Cache Purge**: Blocking a channel immediately triggers an asynchronous transaction on `storageQueue` to wipe all associated rows in SQLite (`media_v4`, `media_topics`, `media_counts_v2`).

---

## 4. Architecture & Key Modifications

Puregram isolates its custom logic inside `org.telegram.messenger.puregram` while surgically placing hook points within core upstream Telegram classes:

```
TMessagesProj/src/main/java/org/telegram/
├── messenger/
│   ├── puregram/                           <-- Puregram Core Logic
│   │   ├── PuregramBridge.java             # Unified façade for all core hooks
│   │   ├── config/                         # PuregramConfig & PuregramConstants
│   │   ├── guard/
│   │   │   ├── ChannelAccessGate.java      # Pre-open fail-closed gate (O(1) RAM evaluation)
│   │   │   ├── ContentGuardManager.java    # Verdict cache, disk persistence & sync engine
│   │   │   ├── PuregramSessionSentinel.java# Real-time web session watcher & circuit breaker
│   │   │   ├── PuregramSessionWhitelist.java# Permitted client ecosystem definitions
│   │   │   ├── PuregramSearchGate.java     # Choke-point for global search & inline bot RPCs
│   │   │   └── TelegramNativeGuardHelper.java# Telegram native violation & keyword inspector
│   │   ├── ai/                             # Sampling fetchers & LLM provider drivers
│   │   ├── cloud/                          # Cloudflare D1, Supabase, and Firebase sync
│   │   ├── community/                      # Official channel auto-pinning lifecycle
│   │   └── ui/
│   │       ├── PuregramGateView.java       # Fullscreen fail-closed lock overlay
│   │       ├── PuregramScanUIHelper.java   # Scanning progress & alert dialogues
│   │       └── PuregramSettingsActivity.java# Settings screen for AI and cloud configurations
│   ├── MessagesController.java             # Hooked: pre-open gate, bot unblock block, stories bypass
│   ├── FileLoader.java                     # Hooked: zero-byte media download block
│   ├── DownloadController.java             # Hooked: media download eligibility check
│   ├── SendMessagesHelper.java             # Hooked: outgoing forward sanitization & error alerts
│   ├── MediaDataController.java            # Hooked: media load gating & SQLite cache purging
│   ├── browser/Browser.java                # Hooked: web.telegram.org URL blocks
│   └── video/VideoAds.java                 # Hooked: sponsored advertisement drops
├── tgnet/
│   └── ConnectionsManager.java             # Hooked: MTProto request-level blocking for global search
└── ui/
    ├── ChatActivity.java                   # Hooked: in-fragment gate overlay & live ejection
    ├── TopicsFragment.java                 # Hooked: forum topic defensive gate overlay
    ├── DialogsActivity.java                # Hooked: drawer shortcuts for settings and community
    ├── SettingsActivity.java               # Hooked: Puregram settings entry
    └── Components/SearchViewPager.java     # Hooked: bot tab suppression & search layout cleanup
```

---

## 5. Building from Source

### Prerequisites

| Tool | Version Requirement |
| :--- | :--- |
| **Operating System** | Linux, macOS, or Windows |
| **Android Studio** | Ladybug (2024.2.1+) or newer |
| **Java Development Kit** | OpenJDK 17 or OpenJDK 21 |
| **Android SDK** | Android 15 (API 36), Build Tools `36.0.0` |
| **Android NDK** | `27.0.12077973` |
| **Gradle** | `8.13` (managed via `./gradlew`) |

### Step 1: Clone Repository
```bash
git clone --recursive https://github.com/dr-mohammed-hamed/puregram.git
cd puregram
```

### Step 2: Configure Environment (`local.properties`)
Copy the provided template [`local.properties.example`](local.properties.example) to `local.properties` in the project root to configure your SDK path, Telegram API credentials, and signing configuration without modifying version-controlled files:

```bash
cp local.properties.example local.properties
```

```properties
sdk.dir=/path/to/android-sdk
ndk.dir=/path/to/android-sdk/ndk/27.0.12077973

# Telegram API Credentials (Obtain from https://my.telegram.org)
APP_ID=YOUR_APP_ID
APP_HASH=YOUR_APP_HASH

# Puregram Cloud Shared Secret (Optional for custom Cloudflare Worker guard)
PUREGRAM_SHARED_SECRET=your_secret_token

# Puregram / HisnGuard Cloudflare Worker URL (Optional - defaults to public gateway)
CLOUDFLARE_URL=https://your-guard-api.your-subdomain.workers.dev

# Keystore configuration (Optional for custom signed release)
RELEASE_STORE_FILE=../TMessagesProj/config/release.keystore
RELEASE_STORE_PASSWORD=android
RELEASE_KEY_ALIAS=androidkey
RELEASE_KEY_PASSWORD=android
```

### Step 3: Native Library Setup (Prebuilt vs C++ Compilation)

> [!IMPORTANT]
> ### ⚙️ لماذا نستخدم المكتبة الثنائية المبنية مسبقاً (`puregram.usePrebuiltSo=true`)؟
> **Why Prebuilt Native Libraries?**  
> تعتمد نواة تيليجرام الأصلية (`tmessages.49`) على أكثر من **2.5 مليون سطر كود بلغة C/C++** (تتضمن BoringSSL, WebRTC, FFmpeg, Opus, libvpx, TDLib). تتطلب عملية تجميع النواة من الصفر بيئة NDK صارمة (`27.0.12077973`) و CMake (`3.22.1`)، وتستغرق عملية التجميع ما بين **45 إلى 60 دقيقة** وتستهلك موارد الذاكرة والمعالج بشكل هائل.
>
> لتسريع عملية البناء للمطورين وجعل التطوير مقتصراً على طبقة Java/Kotlin في ثوانٍ معدودة، تم تفعيل خيار `puregram.usePrebuiltSo=true` افتراضياً في `gradle.properties`. ولتجنب تضخم مستودع Git بملفات ثنائية ضخمة، يتم تجهيز المكتبة عبر سكربت إعداد سريع بخطوة واحدة:
>
> **أمر التجهيز الآلي بخطوة واحدة:**
> - **Windows (PowerShell)**:
>   ```powershell
>   powershell -ExecutionPolicy Bypass -File scripts\setup_prebuilt_so.ps1
>   ```
> - **Linux / macOS (Bash)**:
>   ```bash
>   chmod +x scripts/setup_prebuilt_so.sh
>   ./scripts/setup_prebuilt_so.sh
>   ```
> *يقوم السكربت تلقائياً باستخراج `libtmessages.49.so` من أي ملف APK محلي أو تنزيلها مباشرة من إصدارات GitHub Releases وتثبيتها في `TMessagesProj/src/main/jniLibs/arm64-v8a/`.*
>
> **هل تريد تجميع C++ NDK بنفسك من المصدر؟**  
> إذا كنت ترغب في تعديل كود الـ C++ أو بنائه بنفسك:
> 1. تأكد من تحميل الحزم الفرعية كاملة: `git submodule update --init --recursive`
> 2. عيّن `puregram.usePrebuiltSo=false` في `gradle.properties`.

### Step 4: Build APK

```bash
# Build arm64-v8a debug APK
./gradlew assembleAfatDebug

# Build release APK
./gradlew assembleAfatRelease
```

Compiled APK artifacts will be generated in:
`TMessagesProj_App/build/outputs/apk/afat/`

---

## 6. Server Infrastructure

The companion Cloudflare Worker API powering centralized channel verdicts and AI provider failover is located in [`server/cloudflare-worker/`](server/cloudflare-worker/):

```bash
cd server/cloudflare-worker
npm install

# Deploy to Cloudflare Workers with D1 bindings
npx wrangler d1 execute puregram-guard-db --file=schema.sql
npx wrangler deploy
```

---

## 7. Credits & Upstream Attribution

Puregram is a downstream fork of the official open-source [Telegram for Android](https://github.com/DrKLO/Telegram) client:
- Upstream Base: Telegram for Android `13.1.1 (7237)`
- Original Author: [Telegram FZ-LLC / DrKLO](https://github.com/DrKLO)
- Puregram Lead Architect: [Dr. Mohammed Hamed](https://github.com/dr-mohammed-hamed)
- Desktop Architecture Inspiration: [Unigram](https://github.com/UnigramDev/Unigram)

### Licensing & Compliance
This project is licensed under the **GNU General Public License v2.0 (GPL-2.0)**.
- In compliance with the GPL-2.0 license and Telegram API Terms of Service, the full source code for Puregram's modifications is publicly available.
- Puregram is an unofficial application and is neither affiliated with nor endorsed by Telegram FZ-LLC.
- All trademarks and brand names belong to their respective owners.
