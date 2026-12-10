# Capabilities

**Verified** means it was done against this TV and the result read back. **Unverified** means it
is standard Android behaviour that has not been exercised on this TV yet. Do not promote an item
to verified without doing it.

## Control from outside (adb shell)

| capability | how | status |
|---|---|---|
| Read brightness | `tcl_tv_display` tx 101 → the menu's Settings → Display → Picture → Brightness | verified: read 0, menu showed 0 |
| Set brightness | `tcl_tv_display` tx 100 `(applyType=0, value, act=2)` | verified: set 30 via binder, reopened menu showed 30; saved, not just applied |
| Android `screen_brightness` | `settings put system screen_brightness` | **does nothing to the panel.** Android's own value moves; TCL's Brightness does not. Do not use it |
| Contrast | `tcl_tv_display` tx 31 `(window=0, type=0, value, act=2)`, read tx 32 | verified: 100 → 60, read back 60 |
| Dynamic Contrast | tx 47 set / tx 48 read (0 off … 2 High) | verified: High → off |
| Read colour settings | `bin/tv picture`: picture mode, blue light filter, colour temperature, colour space, saturation, hue | verified 2026-11-05: read Vivid / blue light on / Native / 60, all matching the menu |
| Set colour space | `tcl_tv_display` tx 72 `(window=0, applyType=0, value, act=2)`, 0 Auto, 1 Native | verified: Native to Auto, read back Auto |
| Open the Picture menu on screen | `bin/tv picture menu` (PictureActivity with action `android.settings.DISPLAY_SETTINGS`) | verified. Started without that action it closes itself after 500 ms and shows nothing |
| Screenshot shows the picture settings | no. `screencap` captures the frame before TCL's picture processing, so a colour cast on the panel never appears in a screenshot; read the settings instead | verified |
| Rest of the picture menu | other `tcl_tv_display` calls (HDR, gamma, white balance, …) | unverified; codes are in TCL-DISPLAY-SERVICE.md |
| Read volume | `cmd media_session volume --stream 3 --get` (range 0–100) | verified: read 5 |
| Set volume | `--set N` is **ignored** by TCL's audio (returns, level unchanged); `bin/tv` steps with `KEYCODE_VOLUME_UP/DOWN` and reads back after each press | verified: 5 → 4 with one key press. The key shows the volume bar briefly |
| Power state | `dumpsys power` → `mWakefulness` | verified (read "Awake") |
| Sleep / wake | `bin/tv power off` (`KEYCODE_SLEEP`) / `power on` (Wake-on-LAN, adb fallback) | verified from the Mac and the Pi, after minutes in standby; needs Network standby (POWER.md) |
| Sleep timer | `bin/tv sleep <minutes>`, a systemd timer on the Pi running `power off` (POWER.md) | first set 2026-11-04; firing not yet seen |
| Idle auto-off | screensaver after 10 min (`screen_off_timeout`), off 30 min later (`sleep_timeout`); never while something plays (POWER.md) | set and measured 2026-12-03 |
| Inactivity auto-off | `settings put secure attentive_timeout <ms>`, set to 4h (14400000) | set 2026-11-03; seen firing overnight 2026-11-07. Needs Auto Store Mode off, or three of these auto-offs put the TV in Store Mode (POWER.md) |
| Deep links into streaming apps | `bin/tv open '<intent:…>'`, from the `catalog` tool | verified: Prime Video and Apple TV land on the title; Netflix and Disney+ stop at sign-in (WATCHING.md). Apple TV's Play press after the link: unverified |
| Screenshot of an HDMI input | `screencap` | fails: returns nothing on an HDMI input |
| Open a specific YouTube video | `am start -a VIEW -d https://www.youtube.com/watch?v=<id> com.google.android.youtube.tv` | verified twice, the second time through `bin/tv open`: playing, title read back from the media session |
| Launch an app | companion app `launch` (`getLeanbackLaunchIntentForPackage`), or `monkey -p <pkg> -c LEANBACK_LAUNCHER 1` over adb | verified 2026-10-31: Prime Video through `bedroom_tv launch`. Needs the manifest's `<queries>` block — without it package visibility hides every store app and `launch` answers "not installed" |
| Switch HDMI input | `content://android.media.tv/passthrough/com.tcl.tvinput%2F.TvPassThroughService%2FHW1<n>` | unverified. HW15–HW18 exist; HW15 = HDMI 1 is an assumption |
| What is playing | `dumpsys media_session` for the app's claim; `bin/tv check` for sound actually going out (VOICE.md) | verified 2026-11-06: Apple TV's session said PLAYING over a stopped film, and the sound check told it apart |
| Seek in Max (com.wbd.stream) | `KEYCODE_MEDIA_REWIND` / `MEDIA_FAST_FORWARD` start a continuous scrub (about 20 s of film per second of wall time, and it keeps going until another key); the opposite key or `KEYCODE_MEDIA_PLAY` ends it and resumes playing there. D-pad left/right do nothing during playback. Read the result from `dumpsys media_session` position: the on-screen scrub time does not match it | verified 2026-12-09: rewound a minute by overshooting with REWIND, then FAST_FORWARD for ~4.5 s and PLAY, landing within 20 s of the target |
| Foreground app | `dumpsys window` → `mCurrentFocus` | verified |
| Remote buttons | `input keyevent` | verified (D-pad, Enter, Back, Settings all drove the menus) |
| Read the screen as text | `uiautomator dump` | verified for Settings and the home screen. The YouTube player exposes no text |
| Screenshot | `screencap -p` | verified for Android UI. DRM video captures black while it plays on screen (verified with Prime Video): a black picture behind the UI is not a dark TV |
| Pair another machine with no one at the TV | drive Developer options → Wireless debugging → Pair from an already-paired machine and read the code off the screen | verified: that is how the Pi was paired |

Installed apps with a launcher entry: YouTube, YouTube Music, YouTube TV, Netflix, Prime Video,
Disney+, Hulu, Max, Tubi, Apple TV, Instagram, TCL TV+, TCL browser, Play Store.

## Companion app on the TV (`app/`)

Writing and installing an app needs no developer account; that is only for publishing to the
Play Store. `app/build.sh` builds it with the bare SDK tools (no Gradle), then:

    adb install -r app/build/tvcompanion.apk
    adb shell pm grant com.jaredgantt.tvcompanion android.permission.WRITE_SECURE_SETTINGS
    adb shell appops set com.jaredgantt.tvcompanion SYSTEM_ALERT_WINDOW allow
    adb shell appops set com.jaredgantt.tvcompanion AUTO_START allow   # else TCL never restarts it once killed
    adb shell cmd notification allow_listener com.jaredgantt.tvcompanion/.Listener   # now / media (VOICE.md)

The grants persist across reboots and reinstalls with `-r`; a full uninstall loses them.
A reinstall stops the app's process, so `bin/tv link` afterwards restarts its connection to the hub.

An app cannot inject key presses into other apps; the adb shell remains the way to drive other
apps' UIs. Everything else checked so far, it can do itself:

| capability | status |
|---|---|
| Call `tcl_tv_display` (read and set brightness) as an ordinary app | verified: `getBacklight` returned 0; `setBacklight(0, 0, 2)` returned 1 (accepted). No hidden-API workaround needed |
| Write `adb_wifi_enabled=1` (WRITE_SECURE_SETTINGS) | verified when the receiver is triggered by hand |
| Re-enable wireless debugging on a real reboot | unverified. Needs a reboot; TCL may also hold back boot broadcasts for apps it has not whitelisted |
| Overlay permission | verified granted (`canDrawOverlays=true`) |
| Overlay visible over an HDMI input | unverified. HDMI video is a hardware plane under Android's UI, and TCL's own settings panel draws over the Apple TV picture, so it is expected to work |

Probes run invisibly: `am broadcast -n com.jaredgantt.tvcompanion/.ProbeReceiver` (results in
`logcat`, tag `TvCompanion`). The overlay is
`am start-foreground-service -n com.jaredgantt.tvcompanion/.OverlayService --es text "…" --ei seconds 5`.

### Sidebar (`bin/tv sidebar on|off`)

The hub's `/tv-sidebar` page (status-hub docs/HUB-INTERNALS.md § The TV sidebar) in a WebView overlay
down the right 30% of the screen (`--ef width` / `bin/tv sidebar on 0.25` to change it): one
conversation, live, see-through, over whatever is playing: the focused session, the voice
orchestrator's conversation, or `content`, a blank canvas showing whatever markdown an agent puts on
it (the voice op's `content`). Which one, its text size and its width are hub settings the `sidebar`
voice op's `view`, `font_size` and `width` change (status-hub HUB-INTERNALS § The TV sidebar); by
voice the width defaults to 35%, while `bin/tv` passes its own. Verified 2026-10-30 over YouTube: it rendered
the session as it updated, and the remote still drove the video. Over HDMI unverified.

It signs in with the hub's device token, which `bin/tv sidebar on` pushes into the app every time
(`ConfigReceiver`) from `~/.config/google-tv/hub-token` on the machine running it. That file is
per machine and never in the repo: the Mac has one; the Pi needs a copy before it can show the
sidebar. Every adb entry point of the app requires `android.permission.DUMP`, which the adb shell
holds and an ordinary app does not, so nothing else on the TV can push a token or draw through them.

Voice control rides the app too (`TvLink`, docs/VOICE.md): commands reach the TV with no Pi in the
path, so they work when the voice worker is on Fly.

### Hub wall (`bin/tv launch hub`)

`Hub`, the app's second launcher entry ("Hub" on the home screen's apps row): the hub's `/tv`, the
same wall the Pi's kiosk shows, full screen. It follows `set_wall` like the kiosk does, since the
page moves itself (status-hub `wallmode.js`). Verified 2026-11-12: the home wall rendered complete and
live.

- **Scale.** The wall is laid out for a 1920x1080 CSS canvas, and a WebView CSS pixel is a dp. This
  TV runs 1920x1080 at density 2, so a full-screen WebView is 960 CSS pixels wide and the wall falls
  into its phone scaling. The WebView is therefore laid out at 1920x1080 dp and scaled down to fit.
- **Sign-in** is the sidebar's: the device token in `X-Hub-Token` on the first load, traded by the hub
  for its device cookie. It needs the token pushed (`bin/tv sidebar on` or `bin/tv link` does it).
- **Staying up.** It keeps the screen on while in front (no screensaver over it). A failed load
  retries from 5 s doubling to 5 min; a dead renderer is replaced. Both log as errors under
  `TvCompanion`; nothing reports them off the TV.
- **Time zone.** The wall draws in the TV's local time. The TV's automatic time zone leaves it on GMT,
  so it is set by hand to America/New_York (`settings put global auto_time_zone 0;
  cmd alarm set-timezone America/New_York`); back on GMT, every time on the wall is five hours ahead.
- **Launching it** goes by component (`am start -n com.jaredgantt.tvcompanion/.Hub`). Launching by
  package alone (`TvLink` `launch`, the voice tool's `guide`) takes the first launcher activity, which
  is the Guide because it comes first in the manifest; keep it there.

Not built yet:
- **Accessibility service** (enabled once in settings, or from adb via
  `enabled_accessibility_services`) can read and act inside other apps' UIs.
- A **screensaver** (DreamService).

## Limits

- No firmware changes, no root.
- Wireless debugging may switch off after a reboot or a network change; unmeasured.
- The adb port changes each time wireless debugging is enabled; `bin/tv` rediscovers it over mDNS.
