# MF27 Overlay (Android)

**English** | [Русский](README.ru.md)

An unofficial Android floating overlay app (**English / Русский UI**) for the **Higher or Lower** mode in **MADFUT 27**. It captures your screen locally with `MediaProjection`, reads the active card and clue circles on-device, checks them against the **MADFUT 27** card database (not EA FC 27), and displays a compact floating verdict above the game:

- **HIGHER** (green) — unanimous higher or weighted probability `>= 70%`
- **LOWER** (blue) — unanimous lower or weighted probability `>= 70%`
- **SKIP** (amber) — probability `< 70%` (still displays the exact weighted `%` and lean direction)

All screen reading happens locally on your device. No screenshots are uploaded anywhere.

---

## Screenshots & Demo

<p align="center">
  <img src="docs/media/demo.gif" width="240" alt="MF27 Overlay live demo" />
</p>

<p align="center">
  <img src="docs/media/app.png" width="180" alt="Main screen" />
  <img src="docs/media/higher.png" width="180" alt="HIGHER 100%" />
  <img src="docs/media/lower.png" width="180" alt="LOWER 84%" />
  <img src="docs/media/skip.png" width="180" alt="SKIP 69%" />
</p>

---

## Features

- **On-device screen capture & floating overlay** (`MediaProjection` + `SYSTEM_ALERT_WINDOW`) — drag-to-move, expand/collapse drawer, top-center default placement so game buttons stay uncovered, and instant Stop action.
- **Bilingual UI (`EN` / `RU`)** — switch directly in the app header (also supported in Android 13+ per-app language settings); in-game OCR always reads English MADFUT 27 text regardless of UI language.
- **Pure-Kotlin vision pipeline (no OpenCV dependency)**:
  - Google ML Kit Text Recognition for card stats, question stat, timer, and button coordinates.
  - Custom neon-purple ring detector with dark-interior contrast and radius refinement (`CircleDetector`).
  - Aspect-ratio-preserving 2-stage RGBA template matcher (`24×24 → 64×64`) for club, league, nation, and card-type clue badges (`ClueMatcher`).
- **MADFUT 27 database only** — streamed directly on-device via `JsonReader` from `madfutdata.com/27`, `trivela-madfut` Firestore (`27_` docs), and `mf-data.b-cdn.net/27` badge PNGs (no third-party card/badge assets are bundled in this repository).
- **Accurate probability engine** — excludes goalkeepers (`GK`), non-men cards (`man != true`), ties, and the current card; weights rarity & OVR (`bronze: 0.19`, `silver: 0.08`, `gold: 1.0`, `special: 0.9`, `1.145^(ovr-80)`) with smoothing (`k = 0.25 * meanWeight`).
- **Small-pool card preview (optional)** — when enabled, shows matching candidates (`OVR`, name, queried stat) inside the expanded overlay when `pool <= 5`.
- **Compact session logger (optional)** — records only the **previous and last round** (~10–20 deduplicated lines) to copy to the clipboard without Wi-Fi ADB.
- **Optional Auto-tap (`AccessibilityService`, OFF by default)**:
  - Gesture-only service (`canRetrieveWindowContent="false"`).
  - Waits until all clues are recognized (or `100%` unanimous, or timer `< 7s`).
  - Taps `HIGHER` / `LOWER`, `SKIP` (when `< 70%` and skips remain, falling back to the heavier side when `skips == 0`), and `PLAY NEXT ROUND`.
  - Optional **ad-safe** `NO THANKS` / `CONTINUE` tapping that requires multiple simultaneous MADFUT 27 layout anchors (`WRONG` + `EXTRA LIFE` + `NO THANKS`; `RESULTS` + stats + `CONTINUE`) and 2 consecutive matching frames so ads are never tapped.
- **Demo overlay mode** — preview dragging and verdict colors without starting screen capture.
- **GitHub Releases update checker** — checks `AlbertAA9/mf27-overlay` on launch (and via **Check for updates**) and opens the latest APK in the browser with zero extra install permissions.

---

## Download & Install

1. Open the [**Releases**](https://github.com/AlbertAA9/mf27-overlay/releases/latest) page and download the latest `MF27-Overlay-v*.apk` (Android 8.0+ / API 26+).
2. Install the APK on your device.
3. Future versions will be offered automatically inside the app (via **Check for updates**).

---

## First-Time Setup on Android

1. Install the APK and open **MF27 Overlay**.
2. Grant **Display over other apps** and **Notifications** (Android 13+).
3. Load the MADFUT 27 database by tapping **Sync Live** inside the app.
4. *(Optional)* Toggle **Auto-tap** and enable **MF27 Overlay Auto-Tap** in Accessibility settings.
   - **Samsung / One UI (Android 13+):** if the toggle is greyed out (*Restricted setting*), open **Settings → Apps → MF27 Overlay → ⋮ → Allow restricted settings**, then enable the Accessibility service.
5. Tap **Start Overlay**, confirm the Android screen-capture prompt, and open **MADFUT 27 → Higher or Lower**.

---

## Known Limitations & Reporting Issues

- Detection coordinates are primarily tuned for portrait phones (tested live on `1080×2340`). Tablets, foldables, or landscape orientations may need calibration.
- To report a misread card or clue without ADB: enable **Record next game logs**, play until the issue occurs, return to the app (or tap **Stop Overlay**), tap **Copy**, and paste the short log into a GitHub Issue.

---

## Attribution & Disclaimer

- Card database sources and Higher or Lower probability methodology inspired by the MIT-licensed [nuccig/hilo-helper](https://github.com/nuccig/hilo-helper).
- Card data and badge images fetched at runtime belong to their respective owners (`madfutdata.com`, `mf-data.b-cdn.net/27`). **No third-party card databases or club crests are stored in this repository.**
- **Unofficial project** — not affiliated with or endorsed by MADFUT, EA, or any football club or league.
- **Auto-tap warning:** the optional `AccessibilityService` auto-tap feature is **OFF by default**. Using automation in online games may violate the game's Terms of Service and carries a ban risk. Use at your own discretion.
- Licensed under the [MIT License](LICENSE).
