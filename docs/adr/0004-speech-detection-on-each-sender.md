# Each sender's speech detector decides when a rider is Speaking: what it sends, the ducking and the badge

Every phone, and the Safari page, now runs a **speech detector** on its own mic (`audio/SpeechDetector.kt`; the same rules in `assets/web/index.html`). One verdict per 20 ms frame decides three things at once: whether the frame is sent at all, whether it ducks the group music on the **Host**, and the **Speaking** badge in the **Roster**. The Host doesn't judge audio again: a frame that arrives is speech.

It replaces a plain RMS gate (`NoiseGateProcessor`, default 150, about -47 dBFS) that a single 20 ms sound could open for 280 ms. With Android's gain control turning quiet noise up to that level, room noise, fans, breathing, rustling, taps and the music itself were all sent to everyone, showed as speaking, and ducked the music for about 1.3 s each time. The Safari page wasn't gated at all, so a hands-free Safari rider kept the music ducked for the whole ride.

We chose a small adaptive detector over a better-tuned fixed gate, because one threshold can't fit every phone's mic, quiet roads and windy ones. We also chose it over a machine-learning one (Silero, or Google's WebRTC voice detector), which would add a model or native code and more CPU next to the music work. A learned model could replace it later behind the same `process()` call.

## Consequences

- **What counts as speech:** in the voice band (300–3,400 Hz), sound must be:
  - at least the rider's **Mic sensitivity** margin above the learned noise floor, and above an absolute minimum;
  - for 3 frames (60 ms), so clicks are too short to count;
  - with one pitch held over all 3 frames: a normalised autocorrelation of 0.45 or more that peaks inside 70–400 Hz, with the period moving less than 10% from frame to frame. A vowel holds its pitch like that. Breathing, rustling, wind and fans have none, and a knock on the earbuds rings for a frame or two at a pitch of its own;
  - still going when it's confirmed: the last frame within 6 dB of the loudest, which a tap ringing out isn't.

  Once speaking, each loud frame (down to 4 dB below the opening level) that holds the pitch of the two before it keeps it open, until 300 ms after the last one. Unvoiced consonants and pauses between words ride on those 300 ms.
- **Found in the field:** on a realme 5 with Redmi Buds, taps and handling reached the buds' mic at -10 to -40 dBFS, pitched in 30–50% of frames. A first version that only asked for a pitch in 2 of 3 frames called them speech; requiring the pitch to *hold*, and the sound to still be going, fixed it in `SpeechDetectorTest`. That phone's mic is also digital silence between sounds (Redmi Buds plus Android's noise suppressor), so there the learned floor sits at -118 dBFS and only the absolute minimum applies.
- **What it can't tell apart:** any sound that holds a pitch for 60 ms counts, like a whistle, music, or another person talking nearby. That's why a phone on its speaker doesn't duck the music (below).
- **The noise floor** is the quietest frame of the last two seconds (20 blocks of 5 frames), plus 1.5 dB. Steady noise such as a fan, an engine or wind becomes the floor within about two seconds. For the first second after the mic opens (ride start, a call ending, a headset swap) the floor isn't known, so sound must also reach -38 dBFS. A quiet first word can be missed; noise can't sneak in.
- **Mic sensitivity** replaces the Wind gate slider: Low, Normal or High, with margins of 14, 10 and 6 dB (minimums -46, -50 and -54 dBFS). It's remembered on each phone (`RiderProfile`), no longer reset every ride, and shown in hands-free and Push-to-talk modes. Safari riders get Normal.
- **60 ms later, but words start whole.** The detector hands each frame back three frames late, so the frames that confirmed a word go out with it, and so does the frame before them: the consonant leading into the vowel, the "h" of "hey". A Peer's voice and the Host's own voice both reach listeners 60 ms later than before.
- **Push-to-talk is absolute:** while PTT is held, every frame counts as speech; the detector keeps learning.
- **A phone playing through its speaker never ducks the music**, because its mic hears the music too. Its rider is still heard. The Host tracks its own route. A Peer says so in a third `MUSIC_PREF` byte (`[muted:1][volume0to100:1][onSpeaker:1]`), sent with its level on joining, on every change and every 5 s. Older Hosts read two bytes, and a two-byte `MUSIC_PREF` means a headset. Safari riders always count as on a headset, because a web page can't tell AirPods from the speaker.
- **Android's NoiseSuppressor** is switched on next to the echo canceller and gain control wherever the phone offers it, to take out steady noise before the detector.
- **Packet-loss fades aren't speech.** The jitter buffer still plays up to three fading frames after a lost packet, but only a real frame from the sender counts towards the ducking and the badge.
- **Diagnostics** shows the phone's noise floor, voice level and verdict live, for tuning on the road.
- **v0.2 Peers keep the old gate.** They still send noise and still duck the music until they update.
- **Starting values:** the numbers above (10 dB, 60 ms, 10%, 6 dB, 300 ms, -38 dBFS) come from synthetic clips (`SpeechDetectorTest`) and one field log, not from rides. Debug builds log the detector every half second (`adb logcat -s RiderLink-Speech`) for tuning on the road.
