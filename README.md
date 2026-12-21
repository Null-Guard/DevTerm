<div align="center">

# DevTerm

**Real Debian 13 (`trixie`, `arm64`) PRoot terminal for Android — built for 24/7 background execution.**

No root. No bloated VM image. No mock shell. Just native Jetpack Compose speed over real `libproot.so` with persistent background sessions, full PTY support, and an Android file bridge.

![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?style=flat-square&logo=android&logoColor=white)
![Debian](https://img.shields.io/badge/Debian-13%20Trixie%20(arm64)-A81D33?style=flat-square&logo=debian&logoColor=white)
![Runtime](https://img.shields.io/badge/Runtime-PRoot%20(Rootless)-111827?style=flat-square)
![UI](https://img.shields.io/badge/UI-Jetpack%20Compose%20%C2%B7%20M3-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![License](https://img.shields.io/badge/License-MIT-0EA5E9?style=flat-square)

[Screenshots](#-screenshots) · [Features](#-features) · [Architecture](#-architecture) · [Getting Started](#-getting-started) · [24/7 Background](#-247-background-persistence) · [Building](#-building-from-source) · [Releases](#-automated-releases) · [License](#-license)

</div>

---

## Overview

**DevTerm** *(Android app label: **DebTerm**)* runs a real **Debian 13 (`trixie`, `arm64`)** userspace directly on your Android phone using bundled **PRoot** binaries (`libproot.so`, `libproot-loader.so`, `libandroid-shmem.so`, `libtalloc.so.2`). Unlike simulated terminal apps or heavy virtual machines, DevTerm executes genuine ELF binaries, `apt`, `bash`, `node`, `nano`, `fastfetch`, and long-running servers directly on your device—and keeps every session alive inside a dedicated foreground service when you minimize the app, lock the screen, or swipe it from Recents.

---

## 📸 Screenshots

| `fastfetch` on Debian 13 (`trixie`, `arm64`) | `openclaw onboard` interactive session |
| :---: | :---: |
| *Add screenshot here*<!-- Replace with: ![fastfetch](docs/screenshots/fastfetch.png) --> | *Add screenshot here*<!-- Replace with: ![openclaw onboard](docs/screenshots/openclaw-onboard.png) --> |

---

## ✨ Features

### Terminal Engine
- **Real PTY support** via `util-linux` `/usr/bin/script` and `-b /dev/pts` so interactive programs like `nano`, `node`, and REPLs work properly.
- **VT100 / ANSI 256-color screen buffer** (`TerminalScreenBuffer` + `AnsiTextParser`) with alternate screen switching (`?1049h` / `?1049l`) for full-screen TUIs and crisp `fastfetch` / `apt` output.
- **Interactive inline `stdin`** — during running commands (such as `apt install` `[Y/n]` prompts), the prompt prefix hides while the editable cursor stays live and flushes straight to process `stdin`.
- **Full `Ctrl+A`–`Z` control bytes** and sticky extra-keys toolbar (`Esc`, `Ctrl`, `Alt`, `Tab`, arrow keys) anchored flush above the soft keyboard.
- **Multi-tab sessions** with independent processes, persisted per-tab command history, tap-anywhere keyboard focus, safe tab closing, `sudo su` root shell switching, and `exit` confirmation dialog.

### Debian 13 (`trixie`, `arm64`) Runtime
- **Rootless PRoot execution** with real `arm64-v8a` native binaries loaded from `applicationInfo.nativeLibraryDir` (`useLegacyPackaging = true`, `extractNativeLibs = true`).
- **One-tap Debian 13 Rootfs Setup** inside Settings — downloads official `images.linuxcontainers.org` Debian `trixie/arm64/default` archives with **SHA-256 verification**, or imports an existing `.tar.xz` / extracted rootfs folder.
- **Complete archive extraction** — preserves POSIX permissions (`Os.chmod`), merged-`/usr` symlinks (`Os.symlink`), and hardlinks (`Os.link` with deferred retry).
- **Automatic networking & APT setup** — configures `etc/resolv.conf` (Android active DNS + fallback), `etc/hosts`, `trixie-security` sources, and `/tmp` (`1777`) permissions automatically.
- **Real Debian 13 APT & `curl` clients** pointing directly to `trixie`, `trixie-updates`, and `trixie-security` (`binary-arm64`).

### Android Integration & UI
- **Clean dark Material 3 interface** with customizable themes (`OLED Black` default), font size, and cursor style (`Block`, `Underline`, `Bar`).
- **Android File Bridge (SAF)** — grant persisted Storage Access Framework permissions for `Downloads`, `Documents`, `Pictures`, and `Music` mapped cleanly under `/mnt/android/<folder>` (`~/android/<folder>`).
- **Real system telemetry** — displays actual device/process RAM, foreground service uptime, boot trigger status, and live permission checks.

### Limitations
- `sudo` runs via PRoot `-0` (simulated root inside the Debian userspace, **not** Android host root).
- Native `systemd` / `systemctl` is not available inside PRoot — use `pm2`, `supervisord`, or startup scripts in `~/.startup.sh` for background daemons like **OpenClaw**.
- Docker daemon (`dockerd`) is not supported inside PRoot (requires a full Linux kernel or VM).

---

## 🧱 Architecture

All live PRoot sessions are decoupled from the Activity/ViewModel lifecycle so UI recreation or task removal never kills running Linux processes.

```text
┌──────────────────────────────────────────────────────────┐
│                 MainActivity · Compose UI                │
│     TerminalScreen · Settings · FileBridge · Background  │
└────────────────────────────┬─────────────────────────────┘
                             │ bind / attach (onStart)
                             │ detach UI only (onStop)
                             ▼
┌──────────────────────────────────────────────────────────┐
│       DebianBackgroundService  (START_STICKY)            │
│  · Android 13–16 specialUse Foreground Notification      │
│  · Open action · Non-dismissible until manual exit       │
│  · PARTIAL_WAKE_LOCK + low-latency WifiLock              │
│  · android:stopWithTask="false" + BootReceiver           │
└────────────────────────────┬─────────────────────────────┘
                             │ owns
                             ▼
┌──────────────────────────────────────────────────────────┐
│           SessionRegistry  (Process Singleton)           │
│  · Live ProotDebianBackend instances & stdin/stdout      │
│  · VT100 screen buffers, dirty flush, & command history  │
└────────────────────────────┬─────────────────────────────┘
                             │ spawns
                             ▼
┌──────────────────────────────────────────────────────────┐
│      ProotDebianBackend  +  Debian 13 (trixie) arm64     │
│  libproot.so · libproot-loader.so · libandroid-shmem.so  │
│  libtalloc.so.2 · /usr/bin/script PTY · /dev/pts         │
└──────────────────────────────────────────────────────────┘
```

---

## 🚀 Getting Started

### Requirements
- **Device:** `arm64-v8a` Android device running **Android 7.0+ (API 24)** (Android 13–16 supported with full foreground service compliance)
- **Storage:** ~500 MB free space recommended for the extracted Debian 13 rootfs and packages
- **Network:** Active internet connection for downloading the rootfs image and `apt` packages

### Quick Setup
1. Download the latest `DebTerm-vX.Y.Z-release.apk` (and optional `.sha256` checksum) from **Releases**.
2. Install the APK and allow **Notifications** when prompted so the persistent status bar entry remains visible.
3. Open **Settings → Debian 13 Rootfs** and tap **Download** (or import a local Debian 13 `arm64` `.tar.xz` rootfs).
4. Wait for SHA-256 verification and extraction to finish, then return to the terminal tab — run:
   ```bash
   apt update && apt install -y fastfetch nano nodejs
   ```

---

## 🔋 24/7 Background Persistence

DebTerm is engineered to survive minimizing, screen lock, and swiping from Recents:

| Component | Behavior |
| :--- | :--- |
| **`DebianBackgroundService`** | Runs with `START_STICKY`, `android:stopWithTask="false"`, and `foregroundServiceType="specialUse"` (`Persistent local Linux terminal environment`). |
| **Persistent Notification** | Shows `DebTerm · Debian 13 running` with live tab count and **Open** action; non-dismissible (`FLAG_NO_CLEAR` + auto-repost) until you manually exit from the terminal. |
| **Wake & Wi-Fi Locks** | Acquires `PowerManager.PARTIAL_WAKE_LOCK` and `WifiManager.WifiLock` (`FULL_LOW_LATENCY` on API 29+) when WakeLock is enabled. |
| **Background Modes** | Choose between **Keep Alive** (always-on), **Eco Mode** (pauses under Battery Saver), or **Off**. |
| **Auto-Start on Boot** | `BootReceiver` listens for `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, and `MY_PACKAGE_REPLACED`. |
| **Live Diagnostics** | **Background & Startup** settings report real status for service, notification permission, battery optimization, CPU WakeLock, and Wi-Fi lock — with **Restart Service** and **Show Test Notification** buttons. |

---

## ⌨️ Extra Keys & Controls

| Key / Command | Action |
| :--- | :--- |
| `Esc`, `Tab`, `← ↑ ↓ →` | Sends raw terminal escape sequences directly to the active PTY |
| `Ctrl` *(sticky)* | Arms `Ctrl+A` through `Ctrl+Z` (e.g., `Ctrl+C` interrupts, `Ctrl+O` / `Ctrl+X` in `nano`) |
| `Alt` *(sticky)* | Prefixes the next key with ESC for terminal meta shortcuts |
| `sudo su` | Switches the active session into root prompt mode |
| `exit` | Exits root back to `debian`, or prompts for confirmation before closing from the base shell |

---

## 📁 Project Structure

```text
.
├── .github/workflows/
│   └── release-apk.yml          # Automated versioned APK release & changelog workflow
├── app/
│   ├── build.gradle.kts         # Android config (compileSdk 37, minSdk 24, legacy jniLibs)
│   └── src/main/
│       ├── AndroidManifest.xml  # Permissions, DebianBackgroundService, BootReceiver
│       ├── assets/
│       │   └── libtalloc.so.2   # Copied to filesDir/lib on startup for PRoot
│       ├── jniLibs/arm64-v8a/   # libproot.so, libproot-loader.so, libandroid-shmem.so
│       └── java/com/example/
│           ├── MainActivity.kt
│           ├── backend/         # ProotDebianBackend, RootfsExtractor, DebianAptClient, SAF bridge
│           ├── data/            # DebTermModels, DataStore preferences repository
│           ├── service/         # DebianBackgroundService, SessionRegistry, BootReceiver
│           └── ui/              # Terminal (VT100/ANSI), Settings, Background, FileBridge, Theme
├── gradle/libs.versions.toml    # Centralized dependency version catalog
├── LICENSE
└── README.md
```

---

## 🛠 Building from Source

### Prerequisites
- **JDK 21** (Temurin recommended)
- **Android SDK** with `platforms;android-37` and `build-tools;37.0.0`

### Build Commands
```bash
# Debug APK
./gradlew :app:assembleDebug

# Release APK (requires signing env vars)
VERSION_NAME=1.0.0 VERSION_CODE=10000 \
KEYSTORE_PATH=/path/to/upload-key.jks \
STORE_PASSWORD=your_store_password \
KEY_PASSWORD=your_key_password \
./gradlew :app:assembleRelease
```

---

## 📦 Automated Releases

Releases are published via `.github/workflows/release-apk.yml` (`workflow_dispatch`) and produce clean, conventional-commit release titles with GitHub's **`Latest`** badge, attached APKs, and SHA-256 checksums.

> **First public release:** Run the workflow with `bump: custom` and `custom_version: 1.0.0` to start cleanly at **`v1.0.0`**. It creates a full published GitHub Release (not just a bare git tag) marked as **`Latest`**.

### Workflow Inputs
| Input | Description | Default |
| :--- | :--- | :--- |
| `bump` | Semver bump (`patch`, `minor`, `major`, `custom`) | `patch` |
| `custom_version` | Explicit `X.Y.Z` tag (when `bump` is `custom`) | `""` |
| `release_title` | Headline shown in Releases sidebar (e.g. `feat: persistent PRoot service, nano PTY`). Leave blank to auto-generate from commits since the last tag. | `""` |
| `release_notes` | Optional extra notes added to the release body | `""` |
| `prerelease` | Mark release as a pre-release instead of `Latest` | `false` |

### Signing Secrets
Add these repository secrets for seamless in-place APK upgrades across releases (key alias `upload`):

| Secret | Description |
| :--- | :--- |
| `ANDROID_KEYSTORE_BASE64` | Base64-encoded JKS upload keystore |
| `STORE_PASSWORD` | Keystore password |
| `KEY_PASSWORD` | Private key password |

> If signing secrets are omitted, CI generates a temporary keystore and notes it in the release body.

---

## 📄 License

MIT License - see [LICENSE](LICENSE) for details.

### Third-Party Native Binaries

The MIT License applies to DevTerm's (`DebTerm`) original Kotlin/Compose source code in this repository. The bundled prebuilt `arm64-v8a` native binaries sourced from Termux remain under their respective upstream licenses:

| Binary | Project | License |
| :--- | :--- | :--- |
| `libproot.so`, `libproot-loader.so` | [`proot`](https://github.com/termux/proot) | **GPL-2.0** |
| `libtalloc.so.2` | `talloc` | **GPL-3.0** |
| `libandroid-shmem.so` | `libandroid-shmem` | **BSD-style / upstream license** |

---

<div align="center">

Built with ❤️ for developers who code 24/7

</div>
