# EcoLens: live waste sorting on smart glasses

CS536 Bonus Project (Purdue, Fall 2026). The wearer of INMO Air 2 smart glasses sees every
disposable object in view circled and labeled with its waste bin: **RECYCLABLE, COMPOSTABLE,
GENERAL WASTE, E-WASTE or HAZARDOUS**. Objects made of parts that go to different bins are split,
e.g. *Peanuts in plastic jar: jar RECYCLABLE, peanuts COMPOSTABLE*. An Android phone mirrors the
glasses view for the audience and holds the runtime controls.

## Architecture

```
 INMO Air 2 glasses                    Laptop (server/ecolens_server.py)             Android phone
 ──────────────────                    ─────────────────────────────────             ─────────────
 camera ─ JPEG frames ── POST /frame ─▶ YOLO-World tracks objects (~5-9 fps)
 overlay ◀─ circles + labels (JSON) ─── top N objects, 1-s id handoff
                                        Gemini names each NEW object once ─▶ cache
                                        GET /stream, /detections ──────────────────▶ live view + overlay
                                        POST /control, /settings ◀──────────────────  Start/Pause/Stop/Settings
```

- **Live circles (local, fast):** YOLO-World (`yolov8s-worldv2`) with a 93-word everyday/classroom
  vocabulary runs on the laptop CPU and tracks objects with ByteTrack (`server/ecolens_tracker.yaml`).
- **Exact label + bins (cloud, once per object):** each newly tracked object is cropped and sent to
  Gemini (`gemini-3.5-flash`), which returns the object name and its parts with bins. Answers stay with
  the tracked object, so an object is named once (~2-6 s) and then shown instantly while in view.
- **Transport:** glasses and phone connect to the laptop over USB (`adb reverse`); only the laptop
  needs internet.

## Repository layout

| Path | What |
|---|---|
| `app/` | Android app (one APK for both devices) |
| `app/.../StreamerActivity.java` | Glasses: camera capture, frame upload, overlay drawing |
| `app/.../OverlayView.java` | Glasses: draws circles, labels and bins |
| `app/.../ViewerActivity.java` | Phone: shows the mirrored glasses view and controls |
| `app/.../EcoLensActivity.java` | Earlier single-shot "scan" prototype (Part B v1) |
| `server/ecolens_server.py` | Laptop server: YOLO tracking, Gemini, web view, controls |
| `server/ecolens_tracker.yaml` | Tracker tuning |
| `setup_demo.ps1` | One-command install + launch for a demo |

## Setup (once)

1. **Laptop:** Python 3.11+ and Android SDK platform-tools (`adb`).
   ```
   pip install -r server/requirements.txt
   ```
   YOLO-World and CLIP weights download automatically on first run (~380 MB).
2. **Gemini API key** (never committed):
   - server: put the key in `server/gemini_key.txt` (or set `GEMINI_API_KEY`)
   - app (only for `EcoLensActivity`): add `GEMINI_API_KEY=...` to `local.properties`
3. **Build the APK:** `gradlew assembleDebug`
4. **Glasses and phone:** enable Developer options and USB debugging, plug both into the laptop and
   tap **Allow** on the USB-debugging prompt.

## Run the demo

```
powershell -ExecutionPolicy Bypass -File setup_demo.ps1
```

The script detects which device is the glasses, installs the app on both, grants the camera
permission, connects both to the laptop over USB, starts the server in its own window and opens the
apps (~25 s). The laptop view is at `http://localhost:5000`. Close the server window to stop.

## Runtime controls and settings

Bottom bar on the phone (and laptop) view:

| Button | Effect |
|---|---|
| **Start** | Resume detection (after Stop, objects are identified fresh) |
| **Pause** | Video keeps streaming; detection and Gemini stop; glasses show "PAUSED" |
| **Stop** | Glasses stop sending video and show "STOPPED" until Start |
| **Settings** | Max objects (1-6, default 5), Gemini model (Full / Lite), sub-parts on/off |

Settings are saved to `server/settings.json` and apply on the next start too.

## Project parts

| Part | Status | Tag |
|---|---|---|
| A: live streaming glasses + phone + laptop | Done | `BONUS-PartA` |
| B: AI app (waste detection and sorting) | Done | `BONUS-PartB` |
| C: performance evaluation in the wild | Planned | `BONUS-PartC` |
| D: enhancement + preliminary evaluation | Planned | `BONUS-PartD` |
