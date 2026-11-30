package com.riderlink.intercom.ride.adapters

import com.riderlink.intercom.network.LinkState
import com.riderlink.intercom.network.UdpAudioTransport
import com.riderlink.intercom.protocol.ControlCode
import com.riderlink.intercom.protocol.JoinRequest
import com.riderlink.intercom.protocol.MusicCommand
import com.riderlink.intercom.protocol.PacketCodec
import com.riderlink.intercom.protocol.PacketHeader
import com.riderlink.intercom.protocol.PacketType
import com.riderlink.intercom.protocol.SenderId
import com.riderlink.intercom.ride.LinkEvents
import com.riderlink.intercom.ride.PeerControl
import com.riderlink.intercom.ride.PeerLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList

/** MUSIC_CMD on the UDP wire (both ends) and `ctrl:musiccmd:` from the Safari page. */
class MusicCommandWireTest {

    private val token = 4343

    @Test
    fun theSafariPagePressesAMusicButton() {
        for (command in MusicCommand.entries) assertEquals(command, parseMusicCommand("ctrl:musiccmd:${command.name}"))
        assertNull(parseMusicCommand("ctrl:musiccmd:STOP"))
        assertNull(parseMusicCommand("ctrl:musiccmd:"))
        assertNull("a music level is not a command", parseMusicCommand("ctrl:music:FULL"))
        assertNull("and a command is not a music level", parseMusicLevel("ctrl:musiccmd:NEXT"))
    }

    @Test
    fun theHostsGatewayHandsARidersMusicCommandToTheRide() {
        val gateway = UdpGroupGateway(io = { it.run() }, port = 0)
        val events = Events()
        val peer = UdpAudioTransport(SenderId.OBR, token, NoListener)
        try {
            val port = gateway.open(token, events)
            peer.start(localPort = 0, initialPeer = InetSocketAddress("127.0.0.1", port))
            peer.sendControl(ControlCode.JOIN_REQ, JoinRequest("Ana", JoinRequest.FLAG_ANDROID, 7).encode())
            eventually { events.linked.isNotEmpty() }

            peer.sendControl(ControlCode.MUSIC_CMD, byteArrayOf(42)) // unknown: dropped
            peer.sendControl(ControlCode.MUSIC_CMD, MusicCommand.NEXT.encode())
            eventually { events.commands.isNotEmpty() }
            assertEquals(MusicCommand.NEXT, events.commands.single().second)
            assertSame(events.linked.single(), events.commands.single().first)
        } finally {
            peer.stop()
            gateway.close()
        }
    }

    @Test
    fun aPeersLinkSendsMusicCmdToTheHost() {
        val host = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 3_000 }
        val dialer = UdpHostDialer(io = { it.run() }, identity = { JoinRequest("Ana", JoinRequest.FLAG_ANDROID, 7) })
        try {
            val link = dialer.dial("127.0.0.1", host.localPort, token, null, Events())
            link.sendMusicCommand(MusicCommand.PREVIOUS)

            val buffer = ByteArray(PacketHeader.MAX_DATAGRAM_SIZE)
            val header = PacketHeader()
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    host.receive(packet)
                } catch (_: SocketTimeoutException) {
                    break
                }
                val payloadLen = PacketCodec.decodeHeader(buffer, packet.length, token, header)
                if (payloadLen < 1 || header.packetType != PacketType.CONTROL) continue
                if (buffer[PacketHeader.HEADER_SIZE] != ControlCode.MUSIC_CMD) continue // JOIN_REQ retries
                assertEquals(1 + MusicCommand.PAYLOAD_SIZE, payloadLen)
                assertEquals(MusicCommand.PREVIOUS, MusicCommand.decode(buffer, PacketHeader.HEADER_SIZE + 1, payloadLen - 1))
                return
            }
            throw AssertionError("no MUSIC_CMD reached the Host")
        } finally {
            dialer.hangUp()
            host.close()
        }
    }

    private object NoListener : UdpAudioTransport.Listener {
        override fun onAudioPacket(header: PacketHeader, payload: ByteArray, offset: Int, length: Int) {}
        override fun onControlPacket(header: PacketHeader, controlCode: Byte) {}
        override fun onControlPacket(header: PacketHeader, controlCode: Byte, payload: ByteArray, offset: Int, length: Int) {}
        override fun onLinkStateChanged(state: LinkState) {}
    }

    private class Events : LinkEvents {
        val linked = CopyOnWriteArrayList<PeerLink>()
        val commands = CopyOnWriteArrayList<Pair<PeerLink, MusicCommand>>()
        override fun onLinked(link: PeerLink) {
            if (link !in linked) linked += link
        }
        override fun onReconnecting(link: PeerLink) {}
        override fun onGoodbye(link: PeerLink) {}
        override fun onControl(link: PeerLink, control: PeerControl) {}
        override fun onVoice(link: PeerLink, codecId: Byte, sequence: Long, senderTimeMs: Long, bytes: ByteArray, offset: Int, length: Int) {}
        override fun onMusicCommand(link: PeerLink, command: MusicCommand) {
            commands += link to command
        }
    }

    private fun eventually(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("condition not met within $timeoutMs ms", condition())
    }
}
