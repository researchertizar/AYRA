# AIRA Mobile (Android · Realme 13 5G)

Local-first, performance-optimized Android assistant built with **Kotlin + Jetpack Compose + MediaPipe LiteRT (`tasks-genai`)**.

## Architecture (Optimized for Realme 13 5G · 8 GB RAM · Android 16)
1. **Tier 0 · Always-On Standby:** Lightweight foreground microphone service (`WakeWordService`) listening for `"Hey AIRA"` / `"AIRA"`.
2. **Tier 1 · Instant Local Router (`<20 ms`, 0 MB LLM RAM):** Offline commands for apps, flashlight, alarms, timers, volume, media, calls, SMS, WhatsApp, YouTube/Google/Maps search, and `AiraAccessibilityService` tap/scroll/type/back/home.
3. **Tier 2 · Lazy-Loaded On-Device LLM:** Auto-detects device RAM and recommends **Gemma 3n E2B-IT (Multimodal INT4)** for 8 GB RAM. Automatically unloads weights after **90 seconds idle**, immediately releases on `onTrimMemory()`, and throttles if thermal status reaches `SEVERE`.
4. **Optional Tier 3 · Cloud Fallback (OFF by default):** Optional OpenRouter/Gemini key stored encrypted via Android Keystore (`EncryptedSharedPreferences`).

## Build APK in the Cloud (Zero Disk/RAM on Your Laptop)
No Android Studio needed on your Windows PC:
1. Push this repo to GitHub (or run manually in **Actions → Build AIRA Android APK (Realme 13 5G) → Run workflow**).
2. CI runs JVM tests and builds both an unsigned release and a minified preview for ARM64.
3. Download **AIRA-Android-Realme13-preview** and extract **app-preview.apk** for testing.
4. Use a test device without an existing installation. Preview builds use a debug key that may vary across runners. Do not uninstall an existing app containing data to resolve a signature mismatch.

For distribution, use Gradle 8.11.1 and JDK 17 after provisioning the Sherpa AAR as in the workflow. Run **gradle assembleRelease** from this directory. Sign the unsigned APK with the established distribution identity outside the repository. Confirm the previous certificate, increment versionCode relative to the distributed version and verify an in-place upgrade with retained test history before release.

## Realme 13 5G (Realme UI / Android 16) Setup Checklist
Open the **Realme** tab inside AIRA and enable:
1. **Battery → Unrestricted** (prevents Realme UI from sleeping AIRA).
2. **Display Over Other Apps** (enables floating JARVIS cyan overlay).
3. **AIRA Screen Control (Accessibility)** (enables `<50 ms` offline tap/scroll/type & Android 11+ in-memory screenshots).
4. **Default Digital Assistant** (lets Power-button / swipe-up launch AIRA).
5. **App Info → Auto-launch / Allow background activity**.
6. Toggle **Background Wake Word ('Hey AIRA')** ON.

## Loading a Local Model
1. Download a LiteRT `.task` model on Wi-Fi (recommended for your 8 GB Realme 13 5G: **Gemma 3n E2B-IT INT4**; lightweight alternative: **Gemma 3 1B-IT INT4**).
2. Open AIRA → **Models** tab → **Import .task Model** → select the downloaded file.
3. AIRA copies it into app-private storage, lazy-loads it only when needed, and frees RAM automatically after 90 s idle.
