# Soul Knight AI Player — Milestone 1 (observe only)

Android app (Kotlin, OpenCV) that captures the screen with MediaProjection, analyses it **entirely on-device**
and shows what it sees in real time. **It sends no input yet** — autonomous movement, combat, evasion and item
collection are deliberately gated behind this milestone (see Roadmap).

## Verification status — read this first

| Item | Status |
|---|---|
| Perception algorithm (camera-motion removal, blob tracking in world space, classification, HP bar) | Run in Python (`tools/perception_reference.py`) on **synthetic** scenes only: 3 seeds x 420 frames. Camera shift within 1 px on 100 % of frames; room-cut detected 3/3; bullet recall 94.8 % / precision 98.2 %; coin+orb recall 96.4 %; HP-bar error 0.00. |
| Kotlin port of that algorithm | **Not compiled, not run.** The authoring sandbox had no Android SDK, Gradle, Kotlin compiler or network. Static checks only: bracket/string balance, import resolution, preference keys, XML validity, and constant parity with the Python reference. |
| Android integration (MediaProjection, foreground service, overlay, UI) | **Not built, not installed on a device.** Written against the Android 14 rules (see below) but untested. |
| Accuracy on real Soul Knight footage | **Unknown.** Every threshold and HUD region is a starting guess that must be calibrated on your device. |
| Debug APK | **Not produced.** Build it with the steps in *Get it onto your phone* / *Build*. Expect to fix a few compile errors on the first build; the project's rule is to fix those before adding features. |

## Get it onto your phone

You need an APK. Nothing here has been compiled yet, so the first build may report errors: send them to the
person/assistant who maintains the project and they get fixed before anything else is added.

**A. Without installing anything (GitHub cloud build) — workflow not yet tested**

1. Create a free GitHub account and a new repository (private is fine).
2. Upload the project files *with their folders* ("Add file > Upload files", drag the folder contents on a computer).
   The workflow lives in `.github/workflows/build-apk.yml`. Dot-folders are hidden on some systems; if it did not
   upload, choose "Add file > Create new file", type the name `.github/workflows/build-apk.yml` and paste the
   contents of `ci/build-apk.yml`.
3. Open the **Actions** tab > *Build debug APK* > **Run workflow** (it also runs on every push).
4. After ~5-10 minutes a green tick means success: open the run, download the **SoulKnightAI-debug-apk** artifact
   (a zip containing `app-debug.apk`). A red cross means a build error: open the failed step and copy the red lines.

**B. Android Studio** — see *Build* below.

**Installing on the phone**

1. Copy `app-debug.apk` to the phone and open it (allow "Install unknown apps" for the app you opened it from; if Play Protect warns about an unrecognised debug app, choose *Install anyway*).
2. Open **Soul Knight AI**, tap **Overlay permission**, enable *Display over other apps*, go back.
3. Tap **Start AI**, allow notifications, and in the screen-capture dialog choose **Entire screen** > *Start now*.
4. Press Home, open Soul Knight, play. A small preview appears at the top centre of the screen with boxes and predicted paths. Pull down the notification and tap it to return to the app, or use **Stop AI**.

## What Milestone 1 recognises (and what it does not)

Recognised, with OpenCV heuristics (no learned model):

* **Camera scroll** between frames (phase correlation + residual refinement, validity test against an "unrelated alignment" baseline so a room cut or fade is reported as `INVALID` and trackers reset).
* **Small saturated blobs**, tracked in *world* coordinates (screen position + accumulated camera offset), so scrolling floor does not look like motion.
  * moving in world space -> **projectile-like** (with predicted path drawn),
  * still in world space for several frames -> **static colourful** (coin / orb / *also scenery*),
  * still on screen while the world scrolls -> HUD / player, suppressed.
* **HP bar fill** from a red region you calibrate.
* Camera-validity, FPS, latency (avg / p95), CPU, memory, activity log.

**Not** recognised in Milestone 1: player, enemies, doors, walls/obstacles, dropped weapons, UI elements. These need a
learned detector. No `.tflite` model is shipped because none exists yet (no labelled Soul Knight data was available, and
a placeholder model would be fake detection). The player is shown as an *assumed* crosshair at the view centre. Known
limits of the heuristics: friendly and hostile bullets look alike; coins that magnet toward the player look like
projectiles; static scenery looks like a collectible (in the synthetic test 34 % of static detections were scenery, but that share is set by how much scenery I put in the scenes: 17 of 45 static items).

## Architecture

```
MediaProjection -> VirtualDisplay -> ImageReader (latest frame only, own thread)
   -> PerceptionManager
        EgoMotion (camera scroll) -> BlobDetector -> BlobTracker/classify -> HpBarReader
   -> Observation  -> Bus -> MainActivity (metrics, log, settings) + OverlayWindow (live preview over the game)
```

Spec modules still to be written (not stubbed, to avoid placeholder logic): Game State Manager, Enemy Tracker,
Navigation Manager, Combat Manager (target selection / aiming / attack as separate modules), Item Collection Manager,
Decision Engine (hierarchical FSM; `AiState` already lists all states), Input Controller.

## Build

Requirements: Android Studio (recent), JDK 17, Android SDK Platform 34, device with Android 8.0+ (minSdk 26).

1. Open this folder in Android Studio and let Gradle sync. If Studio offers to upgrade AGP / Gradle / Kotlin, accept.
2. Run on a device (USB debugging) or build the APK:
   * Studio: *Build > Build APK(s)*, or
   * CLI (once): `gradle wrapper --gradle-version 8.7`, then `./gradlew assembleDebug`
   * Output: `app/build/outputs/apk/debug/app-debug.apk` — install with `adb install -r app-debug.apk`.
3. If `org.opencv:opencv:4.9.0` does not resolve, bump the version in `app/build.gradle.kts` (any 4.9+ AAR that provides `OpenCVLoader.initLocal()`).

### Release APK

```
keytool -genkeypair -v -keystore release.jks -alias skai -keyalg RSA -keysize 2048 -validity 10000
# create keystore.properties next to settings.gradle.kts (never commit it):
#   storeFile=release.jks
#   storePassword=...
#   keyAlias=skai
#   keyPassword=...
./gradlew assembleRelease        # -> app/build/outputs/apk/release/app-release.apk (R8 on, OpenCV kept)
```
Without `keystore.properties` the release build is unsigned and will not install.

## Permissions and platform limits

* **Screen capture (MediaProjection)** — consent dialog on every Start. Android 14+ tokens are single-use. In the dialog you may choose *entire screen* or *one app*; "one app" (pick Soul Knight) also keeps this app's overlay out of the capture.
* **Foreground-service notification** (Android 13+ asks for notification permission). The app still works if you decline, but the notification is how you stop it from the shade.
* **Display over other apps** (optional) — needed for the floating preview while the game is in the foreground. Without it you only see the in-app preview, which captures the game only while the game is on screen.
* The system can end capture at any time (the "stop sharing" chip, screen lock policies, revoked permission). The service detects `MediaProjection.Callback.onStop`, shuts down cleanly and logs it.
* Apps that set `FLAG_SECURE` appear black in captures. Whether Soul Knight does is **unverified**.
* Keep the device in landscape before pressing Start; the capture size is fixed at start and the activity is landscape-locked for that reason. Rotation mid-run is not handled.
* **Input (Milestones 2+)**: Android does not allow ordinary apps to inject touches into other apps. The planned mechanism is an `AccessibilityService` using `dispatchGesture` (multi-stroke gestures for joystick + attack at once). It must be enabled by the user in Settings; it is **not implemented or tested**, and distributing such an app through Google Play is restricted by its Accessibility policy. Automating online/co-op modes may violate the game's terms; use offline play.

## Calibrating on your device

1. Start the AI, switch to Soul Knight, play for a minute. Watch the overlay (or return to the app).
2. Tap **Save frame** at useful moments: PNG + JSON land in `Android/data/com.example.soulknightai/files/frames/`. Pull them with `adb pull`.
3. Adjust the **ignore regions** (joystick, buttons, HUD) and the **HP bar region** (must span the bar's full width), then **Apply regions**.
4. Tune sliders. If bullets are missed: lower *min saturation/brightness*, widen the area range. If scenery floods the "static" class: raise *min saturation* or accept it until a learned detector exists. If the camera is flagged INVALID during normal scrolling: raise *max residual*.
5. The same saved frames are the start of the dataset for the learned detector.

`tools/perception_reference.py` mirrors the Kotlin logic so thresholds can be explored on a PC (`python3 tools/perception_reference.py`, needs `opencv-python` and `numpy`).

## Testing mode

Available in Milestone 1: live captured frame, detections, predicted projectile paths (constant screen velocity, 0.45 s), AI state, per-frame processing time (avg / p95), FPS, CPU / memory, activity log, frame + JSON dump.
**Detection accuracy cannot be measured yet**: it needs ground-truth labels, which come from the saved frames. Replay of recorded video through the pipeline is not implemented.

## Performance

Capture is downscaled by the system (default long side 960 px), only the newest frame is processed, and all OpenCV
buffers are preallocated and reused. **No on-device timing has been measured**; read the in-app latency/CPU numbers.

## Roadmap (each step gated on the previous one working on a real device)

1. **M1 (this)** — build, run, calibrate; confirm the overlay shows sensible projectile/static detections and a valid camera.
2. **M2** — labelled dataset from saved frames; train a lightweight detector (player, enemies, projectiles, drops, doors); LiteRT inference; accuracy report.
3. **M3** — Input Controller (AccessibilityService) + movement state machine (EXPLORING / NAVIGATING).
4. **M4** — Combat (target selection, aiming, attack as separate modules) + projectile risk estimation and EVADING.
5. **M5** — Item collection, ROOM_TRANSITION / RECOVERING, soak tests.
