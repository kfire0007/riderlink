package com.riderlink.intercom.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupAudioMixerTest {

    private val n = 4
    private val mixer = GroupAudioMixer<String>(frameSamples = n, newBuffer = { JitterBuffer(frameSamples = n) })
    private val hostOut = ShortArray(n)
    private val seq = HashMap<String, Long>()

    private fun talk(rider: String, value: Int, frames: Int = 6) {
        repeat(frames) {
            val s = seq.getOrDefault(rider, 0L)
            mixer.onIncoming(rider, s, ShortArray(n) { value.toShort() }, n)
            seq[rider] = s + 1
        }
    }

    /** Ticks until the jitter buffers are primed; returns the sends of the first tick with audio. */
    private fun tickUntilAudio(riders: List<String>, mic: Int? = null): Map<String, Int> {
        repeat(5) {
            mic?.let { mixer.submitHostMic(ShortArray(n) { _ -> it.toShort() }) }
            val sent = HashMap<String, Int>()
            mixer.tick(riders, hostOut) { rider, pcm, _ -> sent[rider] = pcm[0].toInt() }
            if (sent.isNotEmpty() || hostOut[0] != 0.toShort()) return sent
        }
        return emptyMap()
    }

    @Test
    fun theHostHearsEveryRider_andEachRiderHearsEveryoneButThemselves() {
        talk("ana", 1000)
        talk("ben", 2000)

        val sent = tickUntilAudio(listOf("ana", "ben"), mic = 500)

        assertEquals(3000, hostOut[0].toInt())
        assertEquals(2500, sent["ana"]) // Ben + Host
        assertEquals(1500, sent["ben"]) // Ana + Host
    }

    @Test
    fun aSilentRiderStillHearsTheOthers_andTheTalkerGetsNothingBack() {
        talk("ana", 1000)

        val sent = tickUntilAudio(listOf("ana", "ben"))

        assertEquals(mapOf("ben" to 1000), sent)
        assertEquals(1000, hostOut[0].toInt())
    }

    @Test
    fun onlyTheHostTalking_reachesEveryRider_andTheHostHearsNothing() {
        val sent = HashMap<String, Int>()
        mixer.submitHostMic(ShortArray(n) { 700 })
        val hostHasAudio = mixer.tick(listOf("ana", "ben"), hostOut) { r, pcm, _ -> sent[r] = pcm[0].toInt() }

        assertFalse(hostHasAudio)
        assertEquals(mapOf("ana" to 700, "ben" to 700), sent)
        assertEquals(0, hostOut[0].toInt())
    }

    @Test
    fun aQuietGroupSendsNothing() {
        var sends = 0
        mixer.tick(listOf("ana", "ben"), hostOut) { _, _, _ -> sends++ }
        assertEquals(0, sends)
    }

    /** Runs [ticks] mix ticks and returns the Host-mic value each rider "ben" heard (0 when none). */
    private fun hostMicHeard(ticks: Int, feed: (tick: Int) -> Unit): List<Int> = List(ticks) { t ->
        feed(t)
        var heard = 0
        mixer.tick(listOf("ben"), hostOut) { r, pcm, _ -> if (r == "ben") heard = pcm[0].toInt() }
        heard
    }

    @Test
    fun aHostMicThatHandsFramesOverInPairs_losesNone() {
        // Two frames every 40 ms (the vivo with the Q7), numbered 1, 2, 3, ...; ticks every 20 ms.
        var next = 1
        val heard = hostMicHeard(20) { t ->
            if (t % 2 == 0 && next < 20) repeat(2) { mixer.submitHostMic(ShortArray(n) { next.toShort() }); next++ }
        }.filter { it != 0 }
        assertEquals((1 until next).toList(), heard)
        assertEquals(0L, mixer.debugMicOverwritten)
    }

    @Test
    fun aSteadyHostMic_playsEveryFrameOnTime() {
        var next = 1
        val heard = hostMicHeard(10) { mixer.submitHostMic(ShortArray(n) { next.toShort() }); next++ }
        assertEquals((1..10).toList(), heard)
    }

    @Test
    fun notSpeaking_leavesQueuedFramesToPlay() {
        mixer.submitHostMic(ShortArray(n) { 1 })
        mixer.submitHostMic(ShortArray(n) { 2 })
        mixer.submitHostMic(null) // the detector says the talkspurt is over
        assertEquals(listOf(1, 2, 0), hostMicHeard(3) {})
    }

    @Test
    fun aFullMicQueue_dropsTheOldestFrame() {
        for (v in 1..(GroupAudioMixer.MIC_QUEUE_FRAMES + 2)) mixer.submitHostMic(ShortArray(n) { v.toShort() })
        assertEquals(2L, mixer.debugMicOverwritten)
        assertEquals(listOf(3, 4, 5, 6, 0), hostMicHeard(5) {})
    }

    @Test
    fun resetEmptiesTheMicQueue() {
        mixer.submitHostMic(ShortArray(n) { 9 })
        mixer.reset()
        assertEquals(listOf(0), hostMicHeard(1) {})
    }

    @Test
    fun aMicFrameIsUsedOnce() {
        mixer.submitHostMic(ShortArray(n) { 700 })
        var sends = 0
        mixer.tick(listOf("ana"), hostOut) { _, _, _ -> sends++ }
        mixer.tick(listOf("ana"), hostOut) { _, _, _ -> sends++ }
        assertEquals(1, sends)
    }

    @Test
    fun loudOverlapIsLimited_notWrappedAround() {
        talk("ana", 30_000)
        talk("ben", 30_000)

        tickUntilAudio(listOf("ana", "ben"))

        val heard = hostOut[0].toInt()
        assertTrue("expected a limited positive peak, got $heard", heard in GroupAudioMixer.LIMITER_KNEE..Short.MAX_VALUE.toInt())
    }

    @Test
    fun aRiderWhoLeftIsNoLongerMixed() {
        talk("ana", 1000)
        talk("ben", 2000)

        tickUntilAudio(listOf("ben"))

        assertEquals(2000, hostOut[0].toInt())
    }

    @Test
    fun listenersShareOneMix_andATalkerGetsItsOwn() {
        talk("ana", 1000)

        val shared = HashMap<String, Boolean>()
        repeat(5) {
            mixer.submitHostMic(ShortArray(n) { 500 })
            mixer.tick(listOf("ana", "ben", "cai"), hostOut) { r, _, key -> shared[r] = key != GroupAudioMixer.OWN_MIX }
        }

        assertEquals(mapOf("ana" to false, "ben" to true, "cai" to true), shared)
    }

    @Test
    fun aHostMutedRiderIsHeardByNobody_butStillHearsTheGroup() {
        talk("ana", 1000)
        talk("ben", 2000)

        val sent = HashMap<String, Int>()
        repeat(5) {
            mixer.submitHostMic(ShortArray(n) { 500 })
            mixer.tick(listOf("ana", "ben"), hostOut, isMuted = { it == "ana" }) { r, pcm, _ -> sent[r] = pcm[0].toInt() }
        }

        assertEquals(2000, hostOut[0].toInt()) // the Host hears Ben only
        assertEquals(2500, sent["ana"]) // Ana still hears Ben + Host
        assertEquals(500, sent["ben"]) // Ben hears the Host, not Ana
    }

    @Test
    fun recentTalkersHoldsASpeakerBriefly_includingMutedOnes() {
        talk("ana", 1000, frames = 3)
        mixer.submitHostMic(ShortArray(n) { 500 })
        repeat(4) { mixer.tick(listOf("ana", "ben"), hostOut, isMuted = { it == "ana" }) { _, _, _ -> } }

        val (host, riders) = mixer.recentTalkers()
        assertTrue(host)
        assertEquals(setOf("ana"), riders)

        // The jitter buffer conceals a few frames after a talker stops, waiting for more.
        repeat(GroupAudioMixer.SPEAKING_HOLD_TICKS + JitterBuffer.MAX_CONCEAL_FRAMES + 2) {
            mixer.tick(listOf("ana", "ben"), hostOut) { _, _, _ -> }
        }
        assertEquals(false to emptySet<String>(), mixer.recentTalkers())
    }

    // --- Group music ------------------------------------------------------------------------

    private fun music(value: Int, host: com.riderlink.intercom.music.MusicLevel = com.riderlink.intercom.music.MusicLevel.FULL,
                      levels: Map<String, com.riderlink.intercom.music.MusicLevel> = emptyMap()) =
        GroupAudioMixer.MusicInput<String>(ShortArray(n) { value.toShort() }, host) { levels[it] ?: com.riderlink.intercom.music.MusicLevel.FULL }

    @Test
    fun musicReachesEveryRiderAtTheirLevel_andTheHostToo() {
        val levels = mapOf("ana" to com.riderlink.intercom.music.MusicLevel.FULL, "ben" to com.riderlink.intercom.music.MusicLevel.LOW,
            "cai" to com.riderlink.intercom.music.MusicLevel.OFF)
        val sent = HashMap<String, Pair<Int, Int>>()
        mixer.tick(listOf("ana", "ben", "cai"), hostOut, music = music(10_000, levels = levels)) { r, pcm, key -> sent[r] = pcm[0].toInt() to key }

        val full = (10_000 * GroupAudioMixer.MUSIC_BASE_GAIN).toInt()
        assertEquals(full, sent["ana"]!!.first)
        assertEquals((full * 0.3f).toDouble(), sent["ben"]!!.first.toDouble(), 1.0)
        assertFalse("music OFF and nobody talking: nothing to send", "cai" in sent)
        assertEquals(full, hostOut[0].toInt())
        assertEquals(setOf(100, 30),
            sent.values.map { it.second }.toSet())
    }

    @Test
    fun musicDucksWhileSomeoneTalks() {
        talk("ana", 1000)
        var benHears = 0
        repeat(5) { // Ana's 6 frames are still playing; the ducker reached its floor after 3 ticks
            mixer.tick(listOf("ana", "ben"), hostOut, music = music(10_000)) { r, pcm, _ -> if (r == "ben") benHears = pcm[0].toInt() }
        }
        val ducked = (10_000 * GroupAudioMixer.MUSIC_BASE_GAIN * com.riderlink.intercom.music.MusicDucker.DUCKED_GAIN).toInt()
        assertEquals((1000 + ducked).toDouble(), benHears.toDouble(), 2.0)
    }

    @Test
    fun listenersOnTheSameLevelShareAMix_andATalkerStillGetsItsOwn() {
        talk("ana", 1000)
        val keys = HashMap<String, Int>()
        repeat(5) {
            mixer.tick(listOf("ana", "ben", "cai"), hostOut, music = music(5_000)) { r, _, key -> keys[r] = key }
        }
        assertEquals(GroupAudioMixer.OWN_MIX, keys["ana"])
        assertEquals(keys["ben"], keys["cai"])
    }

    /** One tick with the Host talking (a silent mic frame still counts as talking); what Ben hears. */
    private fun tickWithHostTalking(music: GroupAudioMixer.MusicInput<String>?): ShortArray {
        mixer.submitHostMic(ShortArray(n))
        val benHears = ShortArray(n)
        mixer.tick(listOf("ben"), hostOut, music = music) { r, pcm, _ -> if (r == "ben") pcm.copyInto(benHears) }
        return benHears
    }

    @Test
    fun theHostTalkingAlone_ducksTheMusicToo() {
        var benHears = ShortArray(n)
        repeat(4) { benHears = tickWithHostTalking(music(10_000)) }
        val ducked = 10_000 * GroupAudioMixer.MUSIC_BASE_GAIN * com.riderlink.intercom.music.MusicDucker.DUCKED_GAIN
        assertEquals(ducked.toDouble(), benHears[n - 1].toDouble(), 2.0)
    }

    @Test
    fun duckingRampsAcrossTheFrame_insteadOfSteppingAtItsEdge() {
        val benHears = tickWithHostTalking(music(10_000))
        for (i in 1 until n) assertTrue("each sample a little quieter: ${benHears.toList()}", benHears[i] < benHears[i - 1])
        // The frame ends exactly where the ducker's gain for this tick is (1 - 0.3).
        assertEquals((10_000 * GroupAudioMixer.MUSIC_BASE_GAIN * 0.7f).toDouble(), benHears[n - 1].toDouble(), 2.0)
    }

    @Test
    fun aGapInTheMusic_doesNotBringItBackLoudOverATalker() {
        repeat(4) { tickWithHostTalking(music(10_000)) } // ducked to the floor
        tickWithHostTalking(music = null) // between songs: no music frame this tick
        val benHears = tickWithHostTalking(music(10_000))
        val ducked = 10_000 * GroupAudioMixer.MUSIC_BASE_GAIN * com.riderlink.intercom.music.MusicDucker.DUCKED_GAIN
        assertEquals("still ducked after the gap", ducked.toDouble(), benHears[0].toDouble(), 2.0)
    }

    @Test
    fun aTalkerHearsTheMusic_butNotTheirOwnVoice() {
        talk("ana", 1000)
        var anaHears = 0
        var benHears = 0
        repeat(5) {
            mixer.tick(listOf("ana", "ben"), hostOut, music = music(10_000)) { r, pcm, _ ->
                if (r == "ana") anaHears = pcm[0].toInt() else benHears = pcm[0].toInt()
            }
        }
        val ducked = (10_000 * GroupAudioMixer.MUSIC_BASE_GAIN * com.riderlink.intercom.music.MusicDucker.DUCKED_GAIN).toInt()
        assertEquals("Ana: the ducked music only", ducked.toDouble(), anaHears.toDouble(), 2.0)
        assertEquals("Ben: Ana plus the ducked music", (1000 + ducked).toDouble(), benHears.toDouble(), 2.0)
    }

    // --- Who counts as speaking (docs/adr/0004) ------------------------------------------------

    @Test
    fun aRiderOnTheirSpeaker_isHeardButDoesNotDuckTheMusic() {
        talk("ana", 1000)
        var benHears = 0
        repeat(5) {
            mixer.tick(listOf("ana", "ben"), hostOut, music = music(10_000), ducksMusic = { it != "ana" }) { r, pcm, _ ->
                if (r == "ben") benHears = pcm[0].toInt()
            }
        }
        val full = (10_000 * GroupAudioMixer.MUSIC_BASE_GAIN).toInt()
        assertEquals("Ana plus full music", (1000 + full).toDouble(), benHears.toDouble(), 2.0)
    }

    @Test
    fun theHostOnItsSpeaker_isHeardButDoesNotDuckTheMusic() {
        var benHears = ShortArray(n)
        repeat(4) {
            mixer.submitHostMic(ShortArray(n) { 500 }, ducksMusic = false)
            mixer.tick(listOf("ben"), hostOut, music = music(10_000)) { r, pcm, _ -> if (r == "ben") benHears = pcm.copyOf() }
        }
        val full = (10_000 * GroupAudioMixer.MUSIC_BASE_GAIN).toInt()
        assertEquals((500 + full).toDouble(), benHears[n - 1].toDouble(), 2.0)
    }

    @Test
    fun concealmentAfterATalkspurt_doesNotCountAsSpeaking() {
        talk("ana", 1000, frames = 3) // a short talkspurt: the buffer then conceals a few frames, waiting for more
        val talkers = ArrayList<Boolean>()
        var lastTickHeardAna = false
        repeat(12) {
            var heard = false
            mixer.tick(listOf("ana", "ben"), hostOut) { r, pcm, _ -> if (r == "ben" && pcm[0] != 0.toShort()) heard = true }
            talkers += "ana" in mixer.recentTalkers(withinTicks = 1).second
            if (heard) lastTickHeardAna = true
        }
        assertTrue(lastTickHeardAna)
        assertEquals("only the 3 real frames count as speaking", 3, talkers.count { it })
    }

    @Test
    fun limiterKeepsQuietSamplesUntouched_andIsSymmetric() {
        assertEquals(1234, GroupAudioMixer.limit(1234).toInt())
        assertEquals(-1234, GroupAudioMixer.limit(-1234).toInt())
        assertEquals(-GroupAudioMixer.limit(60_000).toInt(), GroupAudioMixer.limit(-60_000).toInt())
    }

    @Test
    fun continuousVolumeSlider_scalesPerRiderAndDucksOnSpeech() {
        val m = GroupAudioMixer.MusicInput<String>(ShortArray(n) { 10_000 }, hostVolume = 40) { rider ->
            if (rider == "ana") 75 else 25
        }
        val sent = HashMap<String, Int>()
        mixer.tick(listOf("ana", "ben"), hostOut, music = m) { r, pcm, _ -> sent[r] = pcm[n - 1].toInt() }
        val base = 10_000 * GroupAudioMixer.MUSIC_BASE_GAIN
        assertEquals((base * 0.40f).toDouble(), hostOut[n - 1].toDouble(), 2.0)
        assertEquals((base * 0.75f).toDouble(), sent["ana"]!!.toDouble(), 2.0)
        assertEquals((base * 0.25f).toDouble(), sent["ben"]!!.toDouble(), 2.0)

        // When the Host speaks, music ducks on top of each rider's slider volume.
        repeat(4) {
            mixer.submitHostMic(ShortArray(n) { 0 })
            mixer.tick(listOf("ana", "ben"), hostOut, music = m) { r, pcm, _ -> sent[r] = pcm[n - 1].toInt() }
        }
        val ducked = base * com.riderlink.intercom.music.MusicDucker.DUCKED_GAIN
        assertEquals((ducked * 0.75f).toDouble(), sent["ana"]!!.toDouble(), 2.0)
        assertEquals((ducked * 0.25f).toDouble(), sent["ben"]!!.toDouble(), 2.0)
    }
}
