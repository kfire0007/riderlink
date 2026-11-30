# The Host encodes one Opus stream per rider, on worker threads, with native libopus

In a **Group ride** the **Host** now gives every rider their own Opus encoder for the whole **Ride**: each rider's **Mix-minus** is one stream, end to end. The playback thread still sets the pace (one mix every time its own playback write returns), but it only mixes; it hands each rider's frame to a small pool of encoder threads, each rider pinned to one thread so its frames stay in order. Opus itself is native libopus (1.5.2, built with the NDK), not Concentus.

This reverses two choices. ADR 0002 had idle riders share one encode, and ADR 0003 one shared encode per **Music level**; both saved encodes. But a rider who starts or stops talking then moves between the shared encoder and their own, and that clicks. Measured with the real codec, most switches gave a high-frequency burst of +7 to +14 dB on speech, up to +28 dB with music, because each encoder's look-ahead still holds audio from seconds before. Recovering a lost frame across a switch was worse than plain concealment, one decoder per encoder at the rider didn't help, and priming the new encoder put spikes of about 6 ms into the mix tick. One encoder per rider costs an encode per rider per tick instead, which is why the encoding moved off the playback thread and to native code.

## Consequences

- **Cost:** with libopus an encode is about 0.1 ms on a realme 5 (about 2.4 ms with Concentus), so a realme-class Host is no longer limited by encoding; Wi-Fi and the mix are. The design target stays 6 riders on such a host; larger groups are best effort.
- **Delay:** handing frames to a worker adds at most one frame (20 ms), inside the 250 ms budget.
- **When the Host can't keep up:** a rider's frame that isn't encoded before the next one arrives is skipped for that rider (their receive buffer conceals it). If skips last more than a few seconds, the Host's ride screen says "This phone is struggling with the group size. A faster phone should host."
- **A rider's encoder is made when they join**, not on their first word, and freed when they leave or the ride ends.
- **The mix clock stays driven by playback**, as ticket 10 decided: no separate timer.
- **Native code:** the APK carries libopus for arm64 only (about 240 KB compressed), like ONNX Runtime. Its source is downloaded at build time from xiph.org and checked against its published SHA-256. Unit tests on the desktop, where the native library can't load, run the same API on Concentus.
- **Not done:** forwarding a lone talker's packets without re-encoding, which would bring the switch click back.
