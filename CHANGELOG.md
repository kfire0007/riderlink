# Changelog

All notable changes to **RiderLink** are documented here.

## [Unreleased]

## [0.3.1] - 2026-12-04
### Fixed
- **5 GHz hotspot & screen-off stability:** Prefer a 5 GHz Wi-Fi Direct Group Owner (`WifiP2pConfig.GROUP_OWNER_BAND_5GHZ`) on Android 10+ to eliminate 2.4 GHz Bluetooth SCO contention, with automatic fallback to `LocalOnlyHotspot`.
- **Host mixer stalls & jitter buffer drops:** Moved Two-way Opus encoding/UDP sends off the playback thread (`workers = 1`), offloaded debug net-health logging to a dedicated daemon executor, and increased `JitterBuffer` burst backlog tolerance (`MAX_BACKLOG_FRAMES = 25`, 500 ms) so bursty Wi-Fi traffic is buffered instead of dropped.
- **Silent brief-hiccup reconnects:** Added `LinkChimePolicy` so brief RF/Wi-Fi hiccups under 5 s recover silently without chime spam; `LINK_LOST` and `RECONNECTED` chimes play only on prolonged drops (>= 5 s) with a 15 s cooldown.
- **EJEAS Q7 / narrowband 8 kHz mic pickup & AGC:** Added narrowband BT SCO detection in `SpeechDetector` so 8 kHz headsets open and hold reliably on speech even when Silero scores low, and tuned `VoiceLevel` (`TARGET_DBFS = -16.0`, `MAX_CUT_DB = 6.0`) so limiter peaks no longer crush speech gain.

### Added
- **Always Open mic mode & clearer pickup labels:** Added `ALWAYS_OPEN` (keeping AGC/ducking gated on active speech) and renamed mic pickup labels to **Strict / Normal / Sensitive / Open** with live descriptions in Ride Settings.
- **Per-rider local music volume slider:** Replaced the 4-step level toggle with a continuous 0–100% slider persisted across rides and available in both Two-way and Group rides, with automatic voice ducking on top.

## [0.3.0] - 2026-11-30
### Added (Phase 2 Milestone 3: group music)
- **Group music:**
  - The Host can add songs, or a whole folder, from its phone ("Add music" on the ride screen) and play them to the whole group, with previous, play/pause and next. Any format the phone plays works (MP3, M4A/AAC, FLAC, OGG, WAV).
  - RiderLink plays the songs in its own mini player and streams them through a ½-second buffer, so a song is never loaded into memory whole.
  - Every rider, Safari and v0.1.x riders included, hears the music inside the voice stream they already get.
  - [ADR 0003](docs/adr/0003-group-music-through-the-host-mix.md) covers the design.
- **Music levels:** each rider picks Off, Low, Medium or Full for themselves, iPhone Safari riders included; Peers tell the Host with a new `MUSIC_PREF` message, repeated every few seconds.
- **Ducking:** music drops to 20% as soon as anyone talks and comes back about a second after they stop, smoothly and without clicks, and stays down through a gap between songs.
- **Now playing:** every rider sees the song title on the ride screen. It rides along in `ROSTER_SYNC` as an optional trailer that older apps ignore.
- While music plays the Host sends Opus at 40 kbps instead of 24, for radio-quality music at 16 kHz.

### Fixed
- **The ride was silent in Bluetooth earbuds when the call volume was low.** RiderLink plays voice and music through the call volume, not the media volume. The volume keys now set the call volume on the ride screen, and a warning shows when it's below 40% (tap it to open the volume slider).
- **The ride notification was redrawn about 50 times a second** (every speaking badge and level change), more than Android allows, so it dropped most of them. It now updates only when the connection or mute state it shows changes.

### Changed (speech detection, [ADR 0004](docs/adr/0004-speech-detection-on-each-sender.md))
- **Only speech is sent.** Each phone, and the Safari page, now runs a speech detector instead of the old noise gate. Room noise, fans, breathing, rustling, taps and wind no longer reach the other riders, no longer duck the music, and no longer show you as "speaking".
- **Mic sensitivity (Low / Normal / High) replaces the Wind gate slider.** It's remembered on each phone and shown in Push-to-talk mode too.
- The phone's own echo canceller, noise suppressor and automatic gain are switched off for the intercom mic, and RiderLink sets the level itself, so quiet background noise is no longer boosted into the mix.
- Voice reaches the others 60 ms later than before, so that the first syllable of a sentence isn't cut off.
- Taps and handling on the earbuds no longer count as speech. On phones a small speech model (Silero VAD v6.2.3, MIT, on ONNX Runtime 1.31.1) makes the final call; without it, a sound must hold one pitch for 60 ms, as a vowel does. The APK grows by about 15 MB, and keeps only the 64-bit ARM library.
- A phone playing through its speaker no longer ducks the music: its mic hears the music itself. Peers tell the Host in a third `MUSIC_PREF` byte.
- The diagnostics drawer shows your mic's noise floor, voice level and whether it counts as speaking.
- Riders still on v0.2 keep the old gate until they update.

### Added (since the first v0.3.0 road test)
- **Two-way and Group rides ([ADR 0006](docs/adr/0006-two-way-and-group-rides.md)):** the Host picks Two-way (rider and pillion, or one more bike) or Group (3 or more). A Two-way ride tunes the voice for two people and turns a third phone away; the Host of a Group ride can invite another rider mid-ride.
- **Music queue and library:** a queue you can reorder, the phone's music library (songs, albums, artists, playlists), shuffle and repeat, lock-screen and notification controls, and an option to let riders play, pause and skip.
- **A new ride screen** for a glance on the handlebars, **Sun mode** (high contrast for daylight), **Pocket mode** (touch and hold to wake), a ride settings sheet, and a first-run guide.
- **Settings and About:** rider name, background battery, version, source code, open-source licences and a privacy note. RiderLink is now licensed under the **GPL-3.0**.
- **Ride recorder (for testing):** records each ride's mic, what was played and connection logs for the last 3 rides, in storage only RiderLink can read. Always on in test builds; otherwise only with the Diagnostics switch. "Share last ride log" on Home sends the newest one.
- A new launcher icon with a themed-icon layer for Android 13+, and a "Made by KENECHIRO" footer.

### Changed
- **Opus runs on libopus through the NDK**, about 20 times faster than Concentus, and the Host encodes one stream per rider on worker threads ([ADR 0005](docs/adr/0005-host-encodes-one-stream-per-rider.md)).
- **Lost packets are repaired** with Opus FEC and concealment instead of repeating the last frame.
- The iPhone Safari page plays with the same buffer rules as the app, levels what it sends, comes back by itself after the iPhone locks, and shows as Away on the Host meanwhile.
- A sleeker cockpit look on every screen, with even spacing and buttons that fit.

### Fixed
- **The intercom records from the headset's mic, not the phone's,** also when earbuds connect mid-ride, without freezing the screen. The ride screen warns when the phone's mic is still in use.
- The Host's own mic reaches the mix through a small queue, so no frames are lost.
- If Android shuts the hotspot down, the Host restarts it and the other rider is offered a rescan.
- Joining says what to do when the phone can't find the Host.

## [0.2.0] - 2026-11-28
### Added (Phase 2 Milestone 1: group intercom)
- **Group rides:**
  - A Host now takes up to 9 Android Peers plus the iPhone Safari peer.
  - Each Peer introduces itself with `JOIN_REQ` (rider name, rider key) and gets its own sender id in `JOIN_ACK`.
  - A Peer rejoining from a new address keeps its place.
  - A tenth Peer is told "The group is full".
  - [ADR 0002](docs/adr/0002-host-mixed-star-with-mix-minus.md) covers the design.
- **Mix-minus:**
  - The Host mixes its own mic with every rider and sends each rider everyone except themselves (`GroupAudioMixer`, with one jitter buffer per rider and a soft limiter when several riders talk at once).
  - Android and Safari riders now hear each other.
- **Opus voice (Phase 2 M1, part 2):**
  - Android riders now talk in Opus (24 kbps, ~44 bytes per 20 ms frame instead of 640). That's about 15x less Wi-Fi airtime per rider.
  - Each Peer offers Opus in `JOIN_REQ` and the Host agrees in `JOIN_ACK`; Safari and v0.1.x riders stay on PCM.
  - The Host encodes the mix for everyone who isn't talking once, and gives each talker their own.
  - The diagnostics drawer shows how long the Host's mix takes per 20 ms frame.
- **Rider names and the live group roster (Phase 2 M1, part 3):**
  - Riders pick a name the first time they ride; it's editable from Home ("Riding as … · Edit").
  - The ride screen lists everyone in the group with speaking, reconnecting, on-call and muted badges, the same on every phone.
  - The Host can tap a rider to **mute** them (nobody hears them, they still hear the group) or **remove** them (their ride ends and they can't rejoin until the Host ends the ride).
  - With more than 5 Android riders, the Host sees a "Wi-Fi may get crowded" note.
- **Riders on v0.1.x still work:**
  - On a new Host, they join as Legacy Peers named "Rider".
  - A new Peer still joins an old Host as before.

## [0.1.7] - 2026-11-28
### Changed
- **App-scoped Ride module** (`ride/Ride.kt`, [ADR 0001](docs/adr/0001-app-scoped-ride-service-as-foreground-keeper.md)): pairing, the local network, links to other phones, and ending a ride now live in one module built by `RiderLinkApp`. It replaces `ConnectionController`, the service's `start*`/`join*`/`stopSession` pass-throughs, `pendingJoinQr`, `ConnectionState` and `TransportMode`. Activities call the Ride directly and never bind the service.
- `IntercomForegroundService` only keeps the app in the foreground (notification, wake/Wi-Fi locks) while a ride is live, and is `START_NOT_STICKY`. The voice side (audio engine, talk control, headset routing, call pause, buttons) moved to the app-scoped `RideVoice`.
- Android Wi-Fi, UDP and Safari code now sit behind small replaceable interfaces (`ride/RidePorts.kt`), with 35 JVM tests for the Ride running against fakes.

### Fixed
- **QR join on Android's Wi-Fi chooser:** the app no longer cancels the system "Searching for device…" prompt mid-way (no request timeout; auto-retry only on fast fails under 3 s), and waits 350 ms after the scanner closes before asking to join.
- **Dual-SIM phones:** a phone call on either SIM now pauses the ride. Previously a call on the non-default SIM went unnoticed and the intercom kept transmitting.
- **The Host ending the ride is now audible:** the Peer hears the "link lost" chime before the audio stops, instead of only an on-screen message.
- **The Host sees a fresh QR when it needs one:** after Try again on Network lost, or when the last Peer leaves, the Host goes back to the pairing screen, which opens on the ride's own tab.
- **No dead QR on screen:** the pairing screen closes when its ride ends (for example End ride from the notification), and clears an old error once the ride recovers.
- **Switching rides starts clean:** changing the Host's tab or joining while hosting no longer carries mute or call-pause state into the new ride.
- **Manual join and "I connected on Wi-Fi" taps no longer do nothing** when pressed before the service had bound.
- **iPhone Safari peers:**
  - A Safari peer that disconnected no longer leaves the stats stuck on the dead peer.
  - Safari mute (`ctrl:muted`) now reaches the Ride.
- **Losing the network after linking:**
  - Android stopping the Hotspot mid-ride, or a Peer losing the Host's Wi-Fi, now shows **Network lost** with a Try again action on the ride screen.
  - Previously the ride stayed on Reconnecting forever, with UDP running on a dead network.
- **Goodbyes:**
  - A Host's goodbye now ends the Peer's ride ("The Host ended the ride").
  - A Peer's goodbye removes it from the Host's ride, which goes back to waiting with the same invitation.
- **Shared Wi-Fi:**
  - Joining a Shared Wi-Fi invitation now dials the invitation's address, not the router's.
  - Retrying a Shared Wi-Fi host keeps the same session code.
- Starting a new ride while the previous one is still ending now waits for it to finish, instead of seeing a stale "hosting" state.

## [0.1.6] - 2026-11-27
### Fixed
- **1st-attempt QR pairing reliability:**
  - Queued scanned QR payloads in `PairActivity` (`pendingJoinQr`) when the camera returns before `IntercomForegroundService` finishes binding.
  - Added a `1.5 s` SoftAP beacon warm-up settle window in `LocalHotspotHost` before advertising the QR code, plus unexpected system hotspot-stop reporting.
  - Added automatic 1-time retry (`1.8 s` delay) inside `WifiSpecifierClient.onUnavailable()` to handle Android's first-attempt `WifiNetworkSpecifier` scan race.
- Added an on-screen clarity note on the Host QR screen explaining that Android's Quick Settings Hotspot toggle stays OFF during a private `LocalOnlyHotspot` session.

### Documentation
- Added [README.md](README.md) with install instructions, quick-start guide, range expectations, and Phase 2 roadmap.
- Added [docs/intent/phase2-group-intercom.md](docs/intent/phase2-group-intercom.md) and [docs/spec-phase2.md](docs/spec-phase2.md) detailing the Phase 2 Group, Self-Healing, Opus, and Music Sharing architecture.

## [0.1.5] - 2026-11-27
### Fixed
- Removed duplicated `webHostObserverJob` coroutine collectors in `IntercomForegroundService` and extracted `NotificationController` and `SessionLockManager`.
- Fixed `LocalWebBridgeServer` session-token rotation on mode switch, moved startup off the Main thread, added a non-blocking 4-frame TX ring buffer (`RiderLink-WebBridge-AudioTX`), bounded worker pool, `3.5 s` WebSocket read timeout, HTTP method/header validation, and `/ws` brute-force rate-limiting.
- Fixed iPhone Safari (`assets/web/index.html`) 48 kHz → 16 kHz resampling phase discontinuity, `blobUrl` leak, `403`/`429` reconnect loop, and added peer call-pause alerts.
- Fixed `IntercomAudioEngine` `AudioRecord`/`AudioTrack` concurrent release race during call pause / teardown.
- Fixed `HeartbeatMonitor` 32-bit `timestampMs` uptime wraparound, `UdpAudioTransport` peer pinning + zero-allocation `DatagramPacket` reuse, and Wi-Fi Settings fallback `boundNetwork` routing when cellular data is active.
- Synced `RideActivity` talk mode / wind gate controls on recreate and stopped the service cleanly on **End ride**.

## [0.1.4] - 2026-11-26
### Fixed
- Required Location ON on Android 10–12 for Join mode as well as Host mode.
- Added 1-tap **Copy password & open Wi-Fi** + **I connected on Wi-Fi, start voice** fallback after QR scan.
- Prioritized `192.168.x.1` SoftAP IPs and improved dark-on-amber PTT contrast.

## [0.1.3] - 2026-11-26
### Fixed
- Reset `JitterBuffer` talkspurt state cleanly after silence/PTT pauses so speech resumes with zero late drops.
- Separated audio and control sequence counters in `UdpAudioTransport` to prevent false packet-loss percentages.
- Lowered default wind gate threshold to `150` RMS and applied system bar window insets for Android 15+.

## [0.1.2] - 2026-11-26
### Fixed
- Bound `MediaSession.setCallback` to `Looper.getMainLooper()` and dispatched link-state transitions onto `Dispatchers.Main.immediate`.
- Filtered cellular interfaces (`rmnet`, `ccmni`, `tun`, etc.) from local IP selection.

## [0.1.1] - 2026-11-26
### Fixed
- Snapshotted pre-existing IPs before starting `LocalOnlyHotspot` and resolved SoftAP gateway IP from `LinkProperties` in `WifiSpecifierClient`.

## [0.1.0] - 2026-11-26
### Added
- Initial RiderLink Phase 1 offline Android intercom + embedded iPhone Safari HTTPS/WSS (`:8443`) bridge.
