# IP TV on Android TV

A standalone Android TV app. The UI and the portal client both run on the TV, the same
way the LG webOS build works (`tv/`). `server.py` is **not** needed.

- `app/src/main/java/.../Portal.java`: port of the LG build's Node service
  (`tv/app/service/services.js`), with `Subtitles.java` and `WikiInfo.java` for the
  subtitle and details lookups.
- `app/src/main/java/.../MainActivity.java`: a full-screen WebView that loads the UI
  from the app's assets, and the `fkNative` bridge the page calls into.
- `stage.py`: copies `web/` and `tv/app/transport.js` into the app's assets, with your
  `config.json` (the same file the LG and MAG builds use). Gradle runs it on every build.

## What to install first (on the build PC)

| Need | Why | Get it |
|---|---|---|
| **Android Studio** (Ladybug 2024.2 or newer) | builds and installs the APK; includes JDK 17 and Gradle | https://developer.android.com/studio |
| **Android SDK Platform 34** and **Build-Tools 34** | the project compiles against API 34 | Studio → Settings → Languages & Frameworks → Android SDK |
| **Python 3** (`python3`, or `py` on Windows) | `stage.py` runs on every build | https://www.python.org/ |
| `config.json` in the repo root | your MAC and device IDs (see the main README) | already set up for the MAG and the LG |

No libraries beyond the Android framework are needed.

## On the TV

1. Settings → Device Preferences → About → press **OK** on *Build* seven times.
2. Settings → Device Preferences → Developer options → turn on **USB debugging** and
   **ADB / network debugging**.
3. Note the TV's IP address (Settings → Network).

## Build and install

1. Check `config.json` in the repo root has your MAC, `device_id` and `device_id2`.
2. In Android Studio, open the `android-tv/` folder and let Gradle sync. Studio runs
   `stage.py` as part of the build.
3. Connect to the TV over ADB: `adb connect TV_IP:5555`, accept the prompt on the TV,
   pick the TV in Studio's device list and press **Run**.
   Or from the terminal: `./gradlew installDebug`.

To update the UI or the config later, rebuild and run again; `stage.py` copies the
latest `web/`, `tv/app/transport.js` and `config.json` every time.

## Remote keys

| Remote | Does |
|---|---|
| D-pad, OK | navigate and select |
| Back | back one screen (the page's Back). At the home screen it does nothing: press **Home** to leave |
| Play / Pause, Stop, Rewind, Fast forward | play-pause, close the player, rewind, fast-forward |
| Channel up / down | next / previous channel in Live TV |
| Red / Green / Yellow / Blue | the page's colour-key actions, if the remote has them |
| Info | details |

## Not tested yet: check these on the TV first

- **The Java port has not run against the real portal.** It compiles against the
  `org.json` library, and its helpers (titles, stream-URL cleaning, live-TV grouping,
  subtitle timing and WebVTT output) were spot-checked. Log in, browse, play a
  movie, use Live TV and check resume points.
- **Video**: the streams are HLS (`.m3u8`). The Android WebView plays them only if its
  `<video>` supports HLS on that device. If playback fails, the fix is to add hls.js
  to `web/`.
- **Not built here**: this machine has no Android SDK, so the APK has not been built.
- **Subtitles**: the WebVTT path is the same as on the LG. Check that Green → subtitles
  shows a track and the timing is right.
