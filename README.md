<div align="center">

# 🎬 SubDub Player

**AI Voice-Over Dubbing & Bilingual Dual-Subtitle Video Player for Android Phones & Android TV**

[![Latest Release](https://img.shields.io/github/v/release/hanlap091019-sketch/TTSSUB?style=for-the-badge&color=38BDF8&label=Release)](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest)
[![Direct APK](https://img.shields.io/badge/Download-Direct%20APK-4ADE80?style=for-the-badge&logo=android&logoColor=black)](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest/download/SubDubPlayer-latest.apk)
[![Platform](https://img.shields.io/badge/Android-6.0%2B%20%7C%20Phone%20%26%20TV-0284C7?style=for-the-badge)](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest)
[![Kotlin](https://img.shields.io/badge/Kotlin-Media3%20ExoPlayer-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](https://github.com/hanlap091019-sketch/TTSSUB)

**🇬🇧 English** | **[🇻🇳 Tiếng Việt](README.vi.md)**

</div>

---

**SubDub Player** is a lightweight, standalone **external video player** built with **Kotlin + Media3 (ExoPlayer)** for **Android phones, tablets, Android TV, and TV Boxes**. Designed to work seamlessly with **Stremio**, **CloudStream**, **Nuvio**, and local video files, it brings **real-time AI subtitle voice-over (auto-dubbing)**, **bilingual dual subtitles**, **multi-source subtitle search**, and **live TV display/aspect-ratio correction** in one app.

---

## ✨ Key Features

### 🔊 Real-Time AI Subtitle Dubbing (Voice-Over)
- **Microsoft Edge Neural TTS**: Connects directly via a **persistent reusable WebSocket** with a 6-cue lookahead cache for smooth, low-latency neural speech — no backend server or API key required.
- **Google Speech Services / System TTS**: Supports offline & online system voices with **live self-calibrating dynamic auto-speedup** (up to `2.35x`) and smart sentence-tail protection so long lines never get cut off or fall behind.
- **Google Translate TTS**: Built-in HTTPS voice option and automatic fallback.
- **Smooth Audio Ducking**: Automatically lowers movie volume (configurable, default `22%`) while AI speaks and restores it smoothly when finished.
- **Dynamic Speed Matching**: Measures actual spoken duration and available gap until the next line to keep dialogue perfectly in sync without chipmunk distortion (`pitch = 1.0`).

### 💬 Bilingual Dual Subtitles & Cinema Styling
- **Dual / Bilingual Mode**: Display two subtitles simultaneously — **Primary subtitle (crisp white)** on top and **Secondary subtitle (cinema gold)** underneath, with 1-tap top/bottom order swap.
- **4 Effortless Ways to Go Bilingual**:
  1. **Automatic with Embedded Subtitles**: Load an external subtitle as Sub 1 and the video's embedded subtitle track automatically appears as Sub 2.
  2. **In-App Search Picker**: Load any online search result directly into **Sub 1 (Primary • AI-spoken)** or **Sub 2 (Secondary)**.
  3. **Local `.srt` / `.vtt` / `.ass` Files**: Pick separate local subtitle files for Sub 1 and Sub 2.
  4. **Gemini AI Translation**: Translating an English subtitle preserves the original text as Sub 2 for instant, perfectly synced bilingual viewing.
- **Live Subtitle Customization**: Adjust **show/hide**, **font size** (`12sp`–`40sp`), **vertical height**, **bilingual toggle**, and **timing offset** (`-0.5s` / `+0.5s`) live over the playing video with transparent cinema-outlined text (no ugly black box).

### 🔍 Built-In 4-Source Subtitle Search
- Searches **4 subtitle providers in parallel**, organized into clean per-source tabs (`All` | `Free` | `SubSource` | `SubDL` | `OpenSub`):
  - **Free (Zero API Key)**: Works out of the box with IMDb/Cinemeta matching.
  - **SubSource API v1**, **SubDL**, and **OpenSubtitles** (optional free user API keys).
- **Zero-Hassle TV Key Entry (LAN Web Config)**: Open a local Wi-Fi URL from your phone browser to paste API keys directly onto your Android TV / TV Box — no painful remote typing!

### 📺 Built for Both Touch Phones & Android TV / TV Box
- **Works as an External Player** for **Stremio**, **CloudStream** (including multi-server mirror lists & disguised HLS `.ts` streams), **Nuvio**, file managers, and Android Share sheets.
- **Watch History & Auto-Resume**: Automatically saves playback position, stream headers, subtitle offset, and last loaded subtitle so you can jump right back in (`Resume`).
- **Phone Touch Gestures**: Swipe left edge for **brightness**, right edge for **volume**, horizontal swipe to **seek**, and double-tap left/right for `±10s`.
- **TV Remote D-Pad Ready**: Full Leanback launcher banner, clear high-contrast focus highlights, and full remote media-key support.
- **TV Aspect-Ratio & Overscan Fix**: Real-time `16:9` lock (fixes TVs/boxes stretching 16:9 movies into 3:2), horizontal/vertical scale (`scaleX`/`scaleY`), position shift, and right-edge overscan trim — saved permanently.
- **Bilingual App UI**: Supports **English** and **Vietnamese** automatically (plus an in-app language switcher in Settings).

---

## 📥 Download & Install

Download the signed, **uncompressed APK** directly — no ZIP extraction needed:

👉 **[Download SubDubPlayer-latest.apk](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest/download/SubDubPlayer-latest.apk)**

Or browse all versions on the **[Releases Page](https://github.com/hanlap091019-sketch/TTSSUB/releases/latest)**.

> All official releases are signed with the same permanent certificate (`com.subdub.player`), so newer versions install directly over older ones without losing your settings or watch history.

---

## 🚀 Using as an External Player

| App | How to Enable |
| :--- | :--- |
| **Stremio** | `Settings` → `Playback` / `Player` → enable **External Player** → pick **SubDub Player** |
| **CloudStream** | `Settings` → `Player` → set **External Player** (or tap *Play in external player*) → pick **SubDub Player** |
| **Nuvio** | `Settings` → `Playback` → `Player` → choose **External** (or long-press a stream → *Open in external player*) → pick **SubDub Player** |
| **Local Files** | Open **SubDub Player** → tap **Open Local File** (or tap any video in your File Manager → *Open with SubDub Player*) |

---

## 📱 Send API Keys from Phone to Android TV (Same Wi-Fi)

Typing long API keys on a TV remote is painful. SubDub Player includes a temporary **local Wi-Fi web config server** (runs **only** while the Settings dialog is open and shuts down automatically when closed):

1. Make sure your **phone** and **Android TV / TV Box** are connected to the **same Wi-Fi network**.
2. On your TV, open **SubDub Player** → open **⚙ AI Voice & Sub Settings** (keep the Settings window open on screen).
3. Look at the blue banner at the top of Settings — it displays a local address such as **`http://192.168.1.x:8787`**.
4. Open that URL in your **phone browser** (Chrome / Safari).
5. Paste your optional free API keys (**SubSource**, **SubDL**, **OpenSubtitles**, **Gemini**) or pick voice/ducking settings, then tap **Save** — the TV updates instantly!
6. Close Settings on your TV — the temporary local server shuts down immediately.

> **Note:** You do **not** need any API keys to start! The built-in **Free-OSv3** subtitle tab and **Edge Neural AI / Google Speech** voices work out of the box with zero keys.

---

## 🎮 Controls

- **Phone**:
  - **Tap screen**: Show / hide controls overlay
  - **Double-tap left / right**: Rewind / forward `10s`
  - **Swipe up/down (left side)**: Brightness
  - **Swipe up/down (right side)**: Volume
  - **Swipe left/right**: Scrub timeline
- **Android TV / Remote**:
  - **OK / Enter / Up / Down / Menu**: Open controls overlay
  - **Left / Right**: Rewind / forward `10s`
  - **Back**: Close overlay / exit player

---

## 🛠️ Building from Source

```bash
git clone https://github.com/hanlap091019-sketch/TTSSUB.git
cd TTSSUB
./gradlew assembleRelease
```

Requires **JDK 17** and **Android SDK API 35**. For custom release signing configuration, see [`SIGNING_GUIDE.md`](SIGNING_GUIDE.md).

---

<div align="center">

If you find **SubDub Player** useful, consider giving it a ⭐ on GitHub!

</div>
