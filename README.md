# Redcode-Agent for Android

Autonomous coding agent and Gemini Live voice-controlled phone assistant for Android, built with **Kotlin**, **Jetpack Compose**, and **Material 3 Expressive**.

Redcode-Agent bundles the **Redcode CLI** (`red-code-cli/redcodecli`) inside an on-device Ubuntu 24.04 runtime (`127.0.0.1:4440`), pairs with remote Redcode/OpenCode servers, and integrates a full **Gemini Live** voice layer with Android Accessibility, OCR, notifications, calls, SMS, apps, and direct coding-agent output reading.

---

## Key Features

### On-Device Coding Runtime & CLI
- **Bundled Redcode CLI:** Ships `redcode-linux-arm64` (`v2.4.25`) inside `runtime-asset-pack` (`runtime/ubuntu-rootfs.tgz`, Ubuntu 24.04.5).
- **Local Server Management:** Runs and auto-recovers the local Redcode server on `http://127.0.0.1:4440` with foreground service persistence (`LocalServerService`).
- **Native Redcode Config:** Uses `~/.config/redcode/redcode.json` (or `redcode.jsonc`), plus built-in management for **Plugins**, **Tools**, **Terminal Console**, **MCPs**, **Agents**, **Providers**, and **Skills**.
- **Built-in CLI Auto-Updater:** Tracks the latest releases from [`red-code-cli/redcodecli`](https://github.com/red-code-cli/redcodecli).
- **Multi-Server & Remote Pairing:** Connect to remote servers via QR/pairing code or manual server configuration in **Settings → Connections** (including custom providers).

### Rich Mobile Coding UI
- **Session & Transcript:** Show Thinking & Transcript Verbosity (`Low` / `Medium` / `High`), Code Mode script diffs, MCP Apps interactive cards, `/btw` side questions, `/compact`, `/connect`, and the Session Goal Panel.
- **Composer & Mentions:** Folder `@` mentions with file-type SVG icons, voice prompts as audio, and Experimental Auto-Accept Permissions.
- **Customization & System:** 45+ desktop color themes, Resonance onboarding, redesigned Home Screen Widgets, multi-server Session List options, and 56 localized languages.

### Gemini Live Voice & Redcode Agent Bridge
- **Direct Gemini Live Engine:** Low-latency bidirectional voice with high-sensitivity VAD, interruption handling, session resumption, and proactive 10-minute rotation (`GeminiCallCoordinator`).
- **Persistent API Key & Fallback:** Stores the Gemini API key with Keystore + DataStore backup (`geminiAPIKeyBackup`) and falls back from automatic server voice errors directly to the saved phone key.
- **Always-On Redcode Agent Tool (`redcode_agent`):** Wakes the local server if needed, lists sessions, sends coding prompts, reads live/completed session outputs and tool results, approves permissions, and aborts runs by voice.
- **Long-Session & Background Stability:** `VoiceCallService` foreground service, wake/Wi-Fi locks, non-pausing audio-focus handling, and automatic hardware recovery (`AudioRecord`/`AudioTrack` rebuild on `ERROR_DEAD_OBJECT`).

### Full Android Phone Control (Accessibility & System)
Powered by `RedcodeAccessibilityService`, `RedcodeNotificationListenerService`, `JarvisScreenOcr`, and `PhoneActionSerializer`:

| Category | Tools |
| :--- | :--- |
| **Screen & Gestures** | `phone_screen_read`, `phone_tap`, `phone_gesture` (swipe, scroll, drag, pinch), `phone_text_action` |
| **Navigation & Popups** | `phone_system_nav` (back, home, recents, split screen, notifications, quick settings, screenshot, lock, popup/ad dismissal) |
| **Calls, SMS & Messaging** | `phone_call`, `phone_sms`, `phone_contacts`, `phone_messaging_app` (WhatsApp/Telegram/Gmail flows) |
| **Notifications & OTP** | `phone_notifications` (read, speak, reply, dismiss, snooze, OTP extraction) |
| **Settings & Utilities** | `phone_setting` (volume, DND, brightness, rotation, timeout, torch, Wi-Fi/BT/data/airplane panels), `phone_device_status`, `phone_utilities` |
| **Apps, Media & Orders** | `phone_play_media` (YouTube & media playback), `phone_app_order_or_launch` (Zomato, Swiggy, Blinkit, Zepto, Amazon, Flipkart, Uber, Ola, Rapido, and installed apps) |
| **Autonomous Loop & Setup** | `phone_agent_loop` (plan → observe → act → verify → retry), `phone_permissions` |
| **Coding Agent Bridge** | `redcode_agent` (status, list sessions, read output, send prompt, reply permission, abort) |

> **Safety note:** Destructive/payment-stage UI actions (for example *Pay now*, *Place order*, *Complete payment*, *Confirm booking*, *UPI PIN*, *Delete forever*) are guarded by the **Confirm sensitive actions** toggle (`confirmSensitiveActions`, enabled by default).

### Incremental Binary Delta Updates (`RCDELTA1`)
- Built-in self-updater checks `release-latest/redcode-update.json`, verifies SHA-256 and signing certificates before installing, and supports automatic resume & retry.
- Because the bundled `ubuntu-rootfs.tgz` (~282 MB) stays unchanged across most app releases, CI generates a deterministic **`RCDELTA1`** binary patch (`redcode-android-release.rcpatch`) via `scripts/build-apk-delta.py`.
- `DeltaPatchApplier` reconstructs the exact bit-for-bit signed APK from the installed `sourceDir` APK using `OP_COPY` + gzip `OP_ZDATA`, falling back automatically to the full APK if the base digest differs or a patch is missing. (Releases that also update the bundled rootfs binary ship a larger patch or fall back to full download.)

---

## Install on Android

**Requirements:** Android 13+ (`minSdk 33`, `targetSdk 37`, `arm64-v8a` for the bundled local CLI runtime).

Download the latest signed release from [GitHub Releases (`release-latest`)](https://github.com/red-code-cli/Redcode-Agent/releases/tag/release-latest):

- **Direct APK:** [`redcode-android-release.apk`](https://github.com/red-code-cli/Redcode-Agent/releases/download/release-latest/redcode-android-release.apk)
- **Checksum:** [`redcode-android-release.apk.sha256`](https://github.com/red-code-cli/Redcode-Agent/releases/download/release-latest/redcode-android-release.apk.sha256)
- **Update Manifest:** [`redcode-update.json`](https://github.com/red-code-cli/Redcode-Agent/releases/download/release-latest/redcode-update.json)
- **Delta Patch:** [`redcode-android-release.rcpatch`](https://github.com/red-code-cli/Redcode-Agent/releases/download/release-latest/redcode-android-release.rcpatch) (used automatically by the in-app updater when base APK matches)
- **Play Asset Delivery Bundle:** `redcode-android-release.aab`

Install from a device browser (allow **Install unknown apps** when prompted), or over ADB:

```sh
adb install -r redcode-android-release.apk
```

After launch:
1. Open **Settings → Voice** to configure your **Gemini API Key** and enable the desired **Phone Control** permissions (Accessibility, Notification Access, Calls/SMS, Overlay/Mic).
2. The local Ubuntu + Redcode CLI environment initializes automatically on `127.0.0.1:4440`, or connect to a remote server in **Settings → Connections**.

---

## Project Structure

| Module | Responsibility |
| :--- | :--- |
| `:app` | Application entry point, DI wiring, local runtime/plugin/toolchain managers, and delta updater (`app/update/`) |
| `:core` | Shared store, keys (`SharedKeys`), logging, dependencies, localization, and design system |
| `:server` | REST/streaming client and models for Redcode/OpenCode servers |
| `:feature:session` | Active session UI, routing, goal panel, and prompt state |
| `:feature:transcript` | Markdown, diffs, reasoning, tool calls, and MCP card rendering |
| `:feature:composer` | Message composer, attachments, dictation, `@` mentions, and model picker |
| `:feature:drawer` | Workspace drawer, session list, and multi-server switching |
| `:feature:settings` | Connections, custom providers, voice, phone control permissions, plugins, tools, and themes |
| `:feature:voice` | Gemini Live protocol, audio engine, foreground call service, `redcode_agent` bridge, and `phonecontrol/` |
| `:feature:media` | Image/file viewer, browser view, Mermaid rendering, and sharing |
| `:feature:system` | Widgets, notifications, and OS integration |
| `:devtools` | Internal diagnostics and developer tooling |
| `:runtime-asset-pack` | Bundled Ubuntu rootfs and `redcodecli` manifest (`runtime-manifest.json`) |

---

## Build & Verify

**Prerequisites:** JDK 17, Android SDK with platform **37** (`compileSdk 37`, minor `1`), and Python 3.

```sh
# Fetch the bundled Ubuntu rootfs + pinned redcodecli arm64 binary
./scripts/fetch-bundled-runtime.sh

# Run full checks (translations, assemble, lint, unit tests)
./scripts/check.sh

# Build APK with embedded runtime assets
./gradlew :app:assembleDebug -Pdistribution=apk

# Build Play Store AAB with Play Asset Delivery (:runtime-asset-pack)
./gradlew :app:bundleRelease -Pdistribution=aab
```

### Utility Scripts
- `scripts/fetch-bundled-runtime.sh` — Downloads the base rootfs and merges the pinned `redcode-linux-arm64` binary specified in `runtime-asset-pack/src/main/assets/runtime/runtime-manifest.json`.
- `scripts/build-apk-delta.py` — Builds and verifies bit-exact `RCDELTA1` patches (`python3 scripts/build-apk-delta.py --self-test`).
- `scripts/translations.py all` — Validates string resources across all 56 app languages.
- `scripts/check.sh` — Mirrors the CI verification suite locally.

### Package & Versioning
- **Release Application ID:** `ai.redcode.mobilecode`
- **Debug Application ID:** `ai.redcode.mobilecode.debug`
- **Bundled CLI Manifest:** `runtime-asset-pack/src/main/assets/runtime/runtime-manifest.json` (`v2.4.25`)
- **CI Releases:** Every passing push to `dev` updates the rolling `dev-latest` and `release-latest` GitHub Releases with APK, SHA-256, `redcode-update.json`, optional `.rcpatch`, and AAB artifacts.

---

## Documentation

- [AGENTS.md](AGENTS.md) — Repository conventions and contributor/agent rules
- [RELEASE_NOTES.md](RELEASE_NOTES.md) — Latest release highlights
- [docs/releasing.md](docs/releasing.md) — Release process notes
- [docs/translating.md](docs/translating.md) — Localization guide
- [docs/parity/README.md](docs/parity/README.md) — Upstream feature parity tracking
