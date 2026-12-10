# Research log: glasses button inputs and the 3K/1080p toggle

**Date:** 2026-12-08 · **Status:** solved. A capture-button double press toggles video, and it runs on Visor Custom (the `custom` branch of this fork).

Read this before poking at glasses inputs again. It lists every path we tried, what each one showed, and why the dead ends are dead, so nobody repeats them.

## Goal

A physical input on the glasses switches video between:

| Profile | `resolution_and_framerate` | `eis_mode` |
|---|---|---|
| 3K/30 | `1` | (unchanged) |
| 1080p/30, Auto-select stabilization | `0` | `0` |

It should confirm the switch with sound in the glasses, have no meaningful cooldown, and depend on as little as possible.

## Setup

- Ray-Ban Meta Gen 2 ("Scriber Optics"), model `zebra`, firmware `15394270056801290`. This is not a Display model.
- Pixel 9 Pro (Android 17).
- Visor v3.5.1 (`com.macedonga.visor`) at the start. It's now replaced by **Visor Custom** (`com.macedonga.visor.capturetest`), built from this fork with base commit `d5d5230`.
- The Meta AI app (`com.facebook.stella`) is disabled.
- The kit is reached from a PC with the `visor-kit` Python client (`uv run --no-project --with "visor-kit[network]" python ...`). `connect_adb()` forwards `localabstract:visor-kit`. Raw access needs Visor's Developer mode.

## Result (what ships)

`app/src/main/kotlin/com/macedonga/visor/outside/CaptureToggle.kt`:

- Opens a toolkit (DAT) session and starts the **input capability** with source `NAV_CAPTURE_BUTTON` (`Dat.inputStart([3])`). It re-arms after every link loss.
- On a capture event with `capturePress == 3` (double press), it flips `resolution_and_framerate` 0↔1. Going to 1080p also forces `eis_mode=0`. Then the glasses say "Three K" or "Ten eighty P" through `GlassesMotion.say()`, which is glasses-side TTS on svc28 and isn't routed through A2DP.
- Short presses are ignored. There's a 1.5 s debounce. While a video is recording it skips the switch and says "Stop recording first".
- Measured: the setting confirms on the glasses about 0.5 s after the press. Three double presses in 7 s all toggled correctly.

The same events are also available to any kit client on `glasses.inputs` with `{"sources": ["capture_button"]}`. They come through as `short_press`, `hold` or `double_press` (see `KitRoutes.kt`).

## How the inputs actually flow (key findings)

1. **The firmware doesn't publish button events to the companion outside OOBE.** The glasses log (bug report through svc7006 type 1) says it outright:
   `SgCompanionDeviceStatePublisher: publishActionButtonEvent/publishCaptureButton: Not publishing - Oobe is not active.`
   The svc28 input types (`2010` capture_button, `2011` captouch, `2035` action_button; DeviceState fields 4/5/29) **never arrive** in normal use. Mobileconfig flags such as `wearables_dat.enable_inputs_*` are all `true`, and that doesn't change this. We stopped there and didn't pursue forcing OOBE.
2. **The capture button does reach the phone through the DAT toolkit Inputs capability.** That's the path Meta's official Wearables Device Access Toolkit uses (`mwdat-inputs`, experimental). Visor already speaks DAT (`ToolkitSession`), but it only asked for inputs on Display glasses. Asking for `NAV_CAPTURE_BUTTON` on this non-Display pair works:
   - Event kind `7` (`EVENT_CAPTURE`), source `3`, with body varint 1 = press: `1` short, `2` hold, `3` double.
   - On this firmware a double press came through as a single `press=3`. We didn't see the "SHORT_PRESS then DOUBLE_PRESS" bug that the SDK docs warn about, but the code ignores shorts anyway.
   - A single press still takes a photo, as normal. The toolkit listener doesn't consume it.
3. **The Action Button gives nothing usable.** We tried DAT Inputs with `NAV_ACTION_BUTTON`, short press and hold, mapped to Meta AI and to None. No event in any case.
4. **Side effect of the Action Button mapped to Meta AI:** each press starts an assistant interaction, which shows up as svc28 type `2037` assistant_attention: field 31 → field 1 enum, where `1` is idle, `3` is button wake, `2` is listening and `4` is ending. The first working trigger (the switch app) keyed off `attention == 3`. It worked, but it depends on the assistant path and on Visor being the assistant.
5. **Touchpad taps come through as Android media keys:** a single tap is Pause and a double tap is Next, through AVRCP/MediaSession. They can be captured, but they're shared with media playback. Only tap and double tap were seen as keys; swipes weren't tested as triggers.

## Experiments run

| # | Experiment | Result |
|---|---|---|
| 1 | Subscribe `glasses.inputs` (stock Visor) and press every button | Nothing. Visor only decodes svc28 input pushes, and those never arrive. |
| 2 | `raw.messages` on every service 0–79 (`probes/wide_probe.py`) and press buttons | Only svc4 keepalives, svc28 `2032`/`2022`/`2007`/`2005` state pushes, and svc31/33 settings. No input types. Services 29, 36, 54 and 79 are refused ("Visor keeps service N to itself"). |
| 3 | Re-send svc28 CompanionDeviceInit (type 1000) with subscription types 1–16, one at a time and all together (`probes/sub_probe.py`) | Acknowledged (1001/2402), with a fresh 2005 snapshot. Still no input pushes. Subscribing twice duplicates every push until Visor restarts. |
| 4 | Glasses bug report through svc7006 (`probes/req_bugreport.py`) | Found the "Not publishing - Oobe is not active" gate and the mobileconfig flags. `oobe_session_id` is read-only. |
| 5 | Action Button mapped to None | Firmware TTS says "This action is not set up…". No event reaches the phone. |
| 6 | Action Button mapped to Meta AI, watching assistant_attention | `attention=3` on each press. That's usable as a trigger (the switch app). |
| 7 | Official DAT SDK probe app (`dat-inputs-probe/`) with Inputs on capture, action and captouch | Capture SHORT_PRESS and DOUBLE_PRESS arrive. Action Button gives nothing. |
| 8 | Visor patched to start DAT Inputs on `NAV_CAPTURE_BUTTON` (this branch) | `press=1` for single, `press=3` for double, both confirmed. |
| 9 | Media keys through a MediaSession | Touchpad tap is Pause and double tap is Next. The Action Button sends no key. |
| 10 | Web, GitHub and forum search for anyone getting Action Button events | No public workaround found. The DAT Inputs docs (experimental) were the only lead, and they led to #7 and #8. |

## Things that work

- **Visor Custom capture toggle.** This is the shipped approach: one app, no PC, no Meta AI app.
- The kit's `settings.get`/`settings.set` on `resolution_and_framerate` and `eis_mode`, from a PC (`probes/set_setting.py`) or from an app on the phone through the network door with a token.
- Glasses-side TTS through `GlassesMotion.say()`.
- An A2DP tone routed to the glasses' Bluetooth output. The old switch app does this, and it matches on the BT name "RB Meta …".
- Backup and restore of a Visor encrypted backup into a separately-installed build. You need the passphrase, and must tap *Restore* on both sheets.

## Things that don't work (don't retry)

- Any svc28 input push (Action, capture, captouch) outside OOBE, whatever the subscription types.
- Action Button events through DAT Inputs on this non-Display firmware.
- Raw access to svc 29 (OTA), 36 (identity), 54 (AirShield) and 79 (constellation). Visor refuses these on purpose.
- Running two Visors that both want the glasses at once. Only one owns the link. See the gotchas below.

## Superseded approaches (kept for reference)

- `visor-phone-switch/`: an Android app (Java) that connects to Visor's network door (`ws://127.0.0.1:7333/rpc` with a Bearer token), triggers on `assistant_attention == 3`, toggles the profile and plays a tone in the glasses. It also has a Quick Settings tile and a boot receiver. It worked, but it needs the Action Button on Meta AI and stock Visor. It doesn't work with Visor Custom (different port and token).
- `visor_video_toggle.py`: the PC version of the same toggle and listener.

## Operational notes and gotchas

- **Two Visors on one phone.** Stock Visor's companion-device service (`GlassesPresence`) gets re-bound by Android whenever the glasses appear, so `am force-stop` doesn't last. Both apps bind TCP 7333, and Ktor's async bind crashes the loser with `BindException` ("Visor keeps stopping"). Visor Custom uses **port 7334**. `pm disable` of another app's component is blocked for the shell user. We uninstalled stock Visor in the end.
- **Companion association for a sideloaded build:** `adb shell cmd companiondevice associate 0 <package> <mac-lowercase>`. The MAC is positional; `--mac-address` fails to parse. Visor registers presence observation (`observeCompanions`) at start, so restart it once after associating.
- **Permissions for a fresh install:** the app shows "Allow Bluetooth" until `BLUETOOTH_CONNECT`/`BLUETOOTH_SCAN` are granted (`pm grant` works).
- **Toolkit setup:** the first input request shows a "Let apps use your glasses' screen?" sheet (the wording is generic). Tap *Set up*. It installs Meta's toolkit app (v1.1.0.6.0) on the glasses and adds a trust entry. Swiping the sheet away counts as "no". The sheet is cancelled if the kit client that asked disconnects.
- **Folded glasses refuse the toolkit.** Fold them or put them in the case and the session ends ("the wearer left the toolkit app"). Every restart is then refused with status 2 until the hinge opens. CaptureToggle waits for a known, open hinge before asking. A missing device state isn't treated as open.
- **A touchpad tap pauses the toolkit session.** The glasses send 7009 type 6 (pause) and, on the next tap, type 7 (resume); DAT documents tapping the glasses as pause/resume. Paused, the session sends no capture events, and nothing resumes it but another tap. Seen 2026-12-09 at 20:36 and 21:26, each time the toggle went dead until a restart. The listener now ends a session that stays paused for 3 s and opens a new one (not yet confirmed on hardware that the new session hears presses).
- **Wireless ADB drops** every 30–40 s while Visor pulls media over Wi-Fi Direct. Anything that has to stay subscribed should run on the phone, not on a PC over ADB. Pushing a 98 MB APK needs `adb disconnect && adb connect` first.
- **Signing:** Visor Custom is debug-signed with this PC's `~/.android/debug.keystore`. Updates have to use the same key, or you'll need to uninstall and restore the backup again.
- Debug builds keep `files/wire.log`, every Bluetooth frame, capped at 64 MB.

## Open leads (not yet tried)

- Captouch (`NAV_TOUCHPAD`) and band sources through DAT Inputs on this firmware. The capture result suggests other sources might work too.
- A `hold` (press=2) action for a second function.
- Moving the toggle's profile pair into a Visor setting instead of constants.

## Files

| Path | What it is |
|---|---|
| `../../app/.../outside/CaptureToggle.kt` | The shipped toggle |
| `../../app/.../dat/ToolkitSession.kt` | `captureButtons()` (DAT input capability for the capture button) |
| `../../app/.../outside/KitRoutes.kt` | `glasses.inputs` capture_button route |
| `../../core/protocol/.../Dat.kt` | `EVENT_CAPTURE`, `CAPTURE_*` constants, `capturePress` |
| `../../dat-inputs-probe/` | Probe app on the official DAT SDK |
| `probes/` | Python kit probes (status, settings, raw sweep, subscription probe, bug report, capture listener) |
| `visor_video_toggle.py` | PC toggle and listener (superseded) |
| `visor-phone-switch/` | Android switch app (superseded) |

The probe logs and glasses bug reports were left out on purpose, because they contain the device serial.
