# Changelog

## 1.7.2

- **PC music queue on the phone:** the home's media card shows the next song and opens the
  whole queue, and Media Mode can show the queue in place of the lyrics. A tap plays that
  song on the PC. Works with YouTube Music, local files and media servers; sent only while
  it is on screen (`pcQueue`).
- **Fix covers of phone players missing on the PC (#12):** a cover published after the
  track's title (Spotify) is now sent, and sent again after a track that has none.

## 1.7.1

- **Fix Android relay Wake-on-LAN with Tailscale active (issue #10):** falls back to an
  unbound UDP socket when `Network.bindSocket()` is rejected by an active VPN on the relay
  phone, handles `failed` / `invalid` / `rate_limited` `wakeResult` replies while in
  `REQUEST_SENT` (waiting for other pending relays), and logs relay wake failures in
  *Diagnostics & logs*.

## 1.7.0

- **Wear OS companion app (`:wear`):** new Compose watch app and ProtoLayout Tile for
  media controls with album art, Lock and biometric-approved *Request unlock*, rotary-crown
  volume and mute, Wake-on-LAN, and PC switching via Wear Data Layer; every watch and PC
  starts disabled by default in *Tools → Wear OS*. Built and published alongside the phone
  APK (`stelnet-tools-wear-<version>.apk`).
- **Dedicated Relays & Android relay server mode:** *Settings → Connection → Relays* keeps
  Wake-on-LAN relays out of the PC switcher with per-PC associations, legacy relay migration
  without re-pairing, and live wake status feedback (`wakeAck` / `wakeResult`). Optional
  *Use this device as a relay* mode (*Tools → Relay*) turns an Android phone into a
  restricted TLS + WebSocket WoL relay server with QR pairing, per-client PC authorization,
  *Only while charging*, and LAN-bound UDP broadcasts.
- **Offline dictation in Mirror and Extend:** tap the toolbar microphone to type into
  the focused PC field over USB or Wi-Fi. Choose Android recognition
  or download Whisper Small Q5 separately (190 MB). Both run on the phone. Includes
  language search, automatic detection and progressive insertion into the PC field.
- **Mirror gestures, Tablet mode prompt & floating window drag:** three-finger workspace
  and launcher/dashboard swipes, two-finger local zoom, four-finger floating window drag,
  temporary Tablet mode with mid-session restore, and temporary floating/centering of tiled
  windows.
- **Shared PC keyboard panel & open app switcher:** unified **Text** / **PC** keyboard in
  Touchpad, Mirror, and Extend with one-shot/held modifiers, function and navigation keys,
  up to four pinned shortcuts per PC, open app switcher, and physical evdev keycodes on the
  PC helper.

## 1.6.2

- **Stelnet Link over USB:** with the phone on a USB cable and USB debugging allowed, the shell's
  `IiLinkUsbService` runs `adb reverse` of the link's port and nudges the app (`UsbNudge`,
  guarded by `DUMP`), which connects to `127.0.0.1` with the same TLS pinning. The cable's
  state comes from the sticky `USB_STATE` broadcast; on a cable loopback is tried first,
  pairing included (a QR code may carry no address), and never stored as the PC's address.
  The PC mounts the phone's storage through `adb forward`. Status: *Connected over USB*.
- **Stays connected while asleep:** the PC pings the phone every 60 s too, since a sleeping
  phone's OkHttp ping timer stalls and the helper dropped sockets silent for 200 s.
- **Instant reconnect when the PC is up:** `PcBeacon` listens for the helper's `iilink!`
  announce (at its start and after a resume) and retries that PC at once, dropping a dead
  socket left by a PC that lost power.
- **Media crash fix:** `PhoneMedia` and `WidgetMedia` guard their binder reads, so a
  `system_server` death (`DeadSystemRuntimeException`) in a session callback no longer
  crashes the app.

## 1.6.1

- **Fix Wi-Fi Mirror & Extend freezes:** resolves an `awaitingKey` deadlock with intra-refresh
  encoders (`hevc_nvenc` / `x264`), prevents `ScreenDecoder` from initializing AVC before codec
  config arrives, recreates the decoder on critical-frame timeouts, handles initial UDP
  reordering and packet-error isolation, and adds a watchdog for forced IDR and instant
  UDP → WebSocket fallback when UDP stalls.
- **Smoother adaptive PC audio:** guards `catchingUp` with `playing` so pre-buffering never
  drops packets, raises the adaptive ceiling to 400 ms (keeping the 40 ms floor for LAN
  lip-sync), and slows `underrunBoostMs` decay to eliminate stutter loops on Tailscale /
  high-jitter Wi-Fi.
- **Android 16 OEM notification guards (issue #6):** wraps `Notification.ProgressStyle`,
  `setShortCriticalText`, and `setRequestPromotedOngoing` in `PcLive` and `AppUpdate` with
  automatic fallback to standard progress notifications on ROMs that omit Live Update APIs.
- **Home PC Volume card UI:** adds inner padding to the clickable header row so `PC VOLUME` is
  no longer clipped by the corner radius.

## 1.6.0

- **Vitals (contributed by @Scrimas):** shares the phone's Health Connect data (steps, heart
  rate, sleep, calories, workouts, and history) over `Stelnet Link` with the shell's new *Stelnet Vitals*
  app and desktop widgets, sending only days with data and falling back to the full window when
  no steps exist in the last 30 days.
- **Unlock shell with biometrics:** adds a direct *Unlock with biometrics* button to the
  *Unlock shell* card on Home using Android's native `BiometricPrompt` and the new `unlockBio`
  command, unlocking the PC without typing the shell password (password stays as fallback).
- **Android 9+ support:** lowers `minSdk` to 28 (Android 9) with API fallbacks and manual
  pairing link support.
- **Fix mirroring and extend issues:** avoids Exynos `NO_MEMORY` in `ScreenDecoder` by falling
  back across decoder tiers, and falls back to Wi-Fi when second-screen USB connect fails in
  *Auto* mode.
- **Temperature units toggle in Settings:** adds a *Use Fahrenheit* switch under *Settings →
  Home screen widgets* that immediately redraws the weather widgets in °C or °F.

## 1.5.2

- **Lock state on Home & remote unlock:** when the PC's lock screen is active, the home hides
  all other cards and shortcuts, keeping only the PC hero, a new M3E *Unlock shell* password
  card (submits on Enter or button, returns wrong-password errors from PAM over the encrypted
  link), and a pinned *Touchpad* card. On the shell, `cmd unlock` verifies via the active
  `LockScreen`'s `PamContext` and other remote/deck/power/share/clip commands are refused with
  `locked` while locked.
- **In-app diagnostics & crash logs:** installs an uncaught exception handler and rotating
  event log (`AppLog`), includes `ApplicationExitInfo` (native crashes/ANRs), `LinkStats`,
  device/ROM info, and the app's own PID logcat in an exportable `.txt` report from
  *Settings → Diagnostics & logs* (preview, copy, share, clear; never records passwords,
  tokens, or notification text). Keeps `SourceFile,LineNumberTable` in release builds for
  readable traces.
- **Safer PC live notifications (issue #6):** guards `PcLive` notification calls and
  `LinkHub.onMessage` dispatch against crashes and isolates Android 16's `ProgressStyle` /
  promoted-ongoing APIs into a `@RequiresApi(36)` helper.

## 1.5.1

- **Second-screen sound over UDP:** the PC's sound rides the same encrypted UDP socket as
  the video, each datagram carrying the two packets before it, so a slow video frame no
  longer holds it back and short losses cost nothing. The OpusHead stays on the WebSocket
  with a capture number, so packets from an old capture are dropped.
- **A sound switch that sticks:** it moves at once on the phone; the PC confirms on the
  first sound packet instead of when ffmpeg starts, waits rather than refusing a second
  tap, applies a tap made while the session starts, and gives up after 5 s without sound.
  ffmpeg's errors go to the shell's log.
- **Less sound delay:** no input probing before the capture, a tighter skip margin and a
  faster return to the short buffer after underruns.
- **Webcam fixes from issue #5:** the PC reopens the virtual camera's writer when it ends
  (an app opening the device) instead of ending the session, logs the writer's and the
  decoder's errors, shows a readable message instead of *device*, and the Arch install
  hint names the running kernel's headers.
- **Updates download in the app from both buttons:** the home card's Download no longer
  opens the browser; both fetch the release APK and check its SHA-256. A notice of its own
  (*Update downloads* channel) shows the progress, as a Live Update on Android 16, then
  *Tap to install* or the error. The APK is named by version and reused if the installer
  was closed, and deleted after the update installs (`MY_PACKAGE_REPLACED`), when it is
  dismissed, or when a newer release replaces it.

## 1.5.0

- **Faster file transfers:** a *Safe / Faster* choice in Settings and on the Send to PC
  screen. Faster sends files over 1 MB, both ways, on an encrypted connection of their own
  at the network's full speed, up to 16 GB a file; Safe keeps the link's own connection.
- **Voice and meeting console:** control Discord/Vesktop calls (mute, deafen, voice activity vs
  push-to-talk, speaking roster with cached avatars, per-user volume 0–200% and mute for me,
  join/leave notices), mute or switch the PC's microphone outside a call, adjust Discord's app
  volume and output device, and see active camera/mic/screen sensors (`Privacy`), with a
  landscape layout and a home summary card.
- **Focus and timers:** control the PC's pomodoro, countdown timers, stopwatch and ringing
  alarms from the phone in the shell's clock app design, with the wavy progress ring,
  cycle dots, stopwatch laps, one-tap saved presets, a duration keypad, optional vibration
  on phase changes and a landscape desk-stand layout that keeps the screen on.
- **Fixes from issue #5:** no crash when the link drops while the app is open (Tailscale
  off, the shell restarting) or when a shared file was already let go; the touchpad sends
  each touch's timing so the PC replays bursts at their real pace over Tailscale and slow
  Wi-Fi; second-screen sound plays on the phone and keeps playing on the PC (a switch on the
  PC sends it to the phone alone), with a buffer that adapts to the network; the shell can
  stop the phone ringing; the drawing pad warns when live draw is off or closed on the PC,
  with *Turn on* and *Reopen*; the webcam in device mode also shows up to PipeWire apps.

## 1.4.2

- **Game HUD on the phone:** the Performance screen draws the shell's game overlay HUD:
  the frame rate with its average, lows, frame-time graph and stutters, CPU and RAM, GPU
  and VRAM, network and battery, and chips for the game, resolution, driver, session and
  power profile. It follows the rows, style and palette set for the HUD on the PC, and
  fills the screen held sideways.
- **Lighter on battery and memory:** with the screen off the phone is no longer woken
  for workspaces, volume, toggles or PC copies (the latest arrives when the screen comes
  on); a reconnect no longer downloads the PC's wallpaper again; no connection attempts
  over mobile data when the PC cannot be reached from there; the PC's media notification
  is posted only when what it shows changes; the media widgets' clock is counted by the
  launcher and their seek line steps about a hundred times per track instead of every
  second; the weather widgets share one alarm that does not wake the phone; the PC's
  wallpaper behind the home card and other screen-only images are let go when the app
  leaves the screen.
- **PC wallpaper through the phone's wallpaper app:** *Use the PC's wallpaper* now opens
  the phone's own wallpaper dialog (One UI's *Set as wallpaper*), so the system and other
  apps see the change; from the background a notification opens it.

## 1.3.0

- **Stelnet Tools:** the app is now Stelnet Tools (application id `net.stelnet.tools`) and the
  connection is called Stelnet Link; the protocol is unchanged.
- **New icon:** a phone back with a square camera island.
- **Updates** now come from the releases of `stelnetxcis-create/stelos-tools`.
- Screenshots and wallpapers from the PC are saved in Pictures/Stelnet Tools.
- **Several PCs:** pair more than one PC without unpairing any. They all stay connected;
  the home's title is the controlled PC's name, and its arrow switches to another one or
  pairs a new one. The phone's notifications, calls and media reach every PC.
- **Away from home over Tailscale:** with *Away from home* on in the PC's Settings → Stelnet
  Tools, the app reaches the PC from any network: a *Connect over Tailscale* button when
  the PC is away, or *Tailscale away from home* to turn it on and off by itself.
- **Linked PCs and a universal clipboard:** *Link A and B* in the PC list introduces two
  PCs to each other once; then they talk directly, without the phone, and what you copy
  on one reaches the other. Each PC's shelf shows on the others (the file comes over when
  dragged or opened), *Send to <PC>* sends files, a web page playing continues on the other
  PC, PCs can link with a 6-digit code without the phone, and *Wake* asks a connected PC to
  wake one that is off, so it works from away over Tailscale.
- **Phone calendar on the PC:** every calendar the phone syncs (Google, Samsung, Outlook,
  local) in the shell's Timetable, widgets and calendar panels, without khal or vdirsyncer
  on the PC, and deduplicated when both are used. Choose which calendars leave the phone;
  with *Edit calendar* allowed and *Let the PC edit events* on, the Timetable creates,
  moves, edits and deletes phone events too.

## 1.2.0

- **Shell widgets on the home screen:** Poster, Deck, Halo and Cover media, Bloom clock,
  Month Tall, Date Type, Date Shapes, Date Banner, Weather Strip and Weather Monolith,
  ported from the shell at its proportions. They work without the PC: the media ones
  follow any app's player, the weather ones fetch on their own. Optional calendar and
  location access in Settings → Home screen widgets.
- **Updates in the app:** a card on the home, a row in Settings and one quiet notification
  when a new version is out, with the changelog of every release since yours and a direct
  download from GitHub.
- **Volume keys for the PC:** an option (Audio and Settings) for the phone's volume buttons
  to change the PC's volume while the phone itself plays nothing.
- **Bluetooth batteries on the PC:** the battery of the earbuds, watch or headset connected
  to the phone shows next to the phone's own in the shell.
- **Wireless microphone without a tap:** with *Display over other apps* allowed, the PC
  turns the phone's microphone on by itself, even with the phone locked.
- **Edit the home:** reorder, remove and add back the home's cards (Settings → Edit home
  screen).
- **Fixed:** the PC's sound during a Wi-Fi second-screen session (needs the shell's
  `ii_link` helper rebuilt: *Settings → Stelnet Tools* flags an outdated helper).

## 1.0.0

First public release.

- **Link:** pairing by QR code or `iilink://` link, a pinned TLS WebSocket to the shell's
  `ii_link` helper on the LAN or Tailscale, kept alive in the background with a ping a minute.
- **Home:** a dashboard of the PC (lock, what plays, volume with output and input pickers,
  live activity, tools, controls, load, the phone as the PC's microphone, the PC's clipboard).
- **Media Mode:** a landscape full-screen player with cover-tinted backdrop and synced lyrics.
- **Tools:** touchpad, deck, draw, present, second screen (extend or mirror over USB),
  webcam, microphone, file sharing both ways, SFTP browsing of the phone, screenshots and
  gallery, calls, clipboard, Wake-on-LAN, routines and Modes triggers, phone status and
  data (alarm, contacts, screen time).
- **Live notifications relay** for the shell, including Android 16 Live Updates.
- Material 3 Expressive with Material You colour, in English and Portuguese (Brazil).
