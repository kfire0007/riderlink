# A Ride is Two-way or Group, chosen by the Host when it starts

The **Host** now chooses, on its pairing screen, between a **Two-way ride** (exactly one other **Rider**: a pillion, or one more bike) and a **Group ride** (three or more). The choice is remembered on the phone, and a Ride never changes kind: picking the other kind on the pairing screen starts a new Ride with a new invitation. Most rides are a rider and pillion, so Two-way is the default.

A Two-way ride keeps everything a rider uses (voice both ways, the speech detector, Mic sensitivity and push-to-talk, the other rider's speaking badge, headset handling, the Host's **Group music** ducked while either rider talks, and an iPhone as the other rider) and leaves out what only a group needs: the **Roster** and **Host mute** (the screen shows just the other rider), the per-rider **Music level**, and inviting more riders. A third phone is turned away. An Android Peer is told "This is a two-way ride" (an older Peer sees "the group is full"), an iPhone is sent goodbye, and the Host's ride screen says another phone tried to join and that it should start a group ride to add riders. A rider who is reconnecting keeps the one place.

We kept the Host's voice path the same in both kinds. The decision we made while specifying said a Two-way ride should carry the voice directly, with nothing mixed. But the Host's group music has to be mixed with its mic and sent continuously, and switching between a direct path (no music) and a mixed one (music playing) would bring back the click that ADR 0005 removed by giving each rider one encoder for the whole ride. With ADR 0005's per-rider encoder and the Host mic's queue, the one-rider mix costs at most one frame (20 ms) over a direct path, and the receive buffer already starts at its 40 ms minimum and grows only when packets arrive late, which suits a pillion who also hears the rider directly.

## Consequences

- **Wire:** `JOIN_ACK` gains a fourth byte, `flags`. `FLAG_TWO_WAY` on an accepted join tells the Peer it's a Two-way ride; on a refused one, that the refusal is because of it. Older Peers read three bytes.
- **Admission** is decided by the Ride, asked by each gateway (`LinkEvents.admitNewRider`) before it admits a new phone; a reconnecting rider isn't new.
- **The Ride's state** carries its kind (the Host's choice; on a Peer, what the Host said), and on a Two-way Host how many phones were turned away.
- **If the voice path ever needs to change**, for example to send a Two-way rider's voice without the Host's mix when no music is played all ride, it should switch once per Ride, never mid-ride.

## Two-way tuning (after the second road test)

A Two-way ride now tunes the pipeline for its kind, once per ride: on the Host when the ride starts, and on a Peer when the Host's answer arrives, a few ms after the link and before any speech. The riders said the start of words went missing, the voice sounded robotic, and it sounded muffled; delay didn't bother them.

- **Speech look-ahead 100 ms** (ADR 0004 uses 60 ms): every frame in the line when speech is confirmed is sent, so a soft word start goes out too. That costs 40 ms of delay.
- **Mic sensitivity is kept per ride kind**, and a Two-way ride starts at Normal: both road-test rides ran on Low, set for a group.
- **32 kbps voice both ways**, up from 24: one stream each way, so the top of the spec's range.
- **The Host encodes the one rider's stream inline** on the playback thread (about 0.1 ms with libopus), not on a worker (ADR 0005), saving that frame. It is still one encoder for the whole ride.
- The voice path is otherwise unchanged: still the one-rider mix, so music keeps working without a switch.
