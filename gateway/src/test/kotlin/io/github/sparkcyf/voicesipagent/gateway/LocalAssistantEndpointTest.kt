package io.github.sparkcyf.voicesipagent.gateway

import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.Party
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAssistantEndpointTest {
    private class RecordingSession : LocalAudioPipeline.Session {
        val input = CopyOnWriteArrayList<ShortArray>()
        val output = java.util.ArrayDeque<ShortArray>()
        @Volatile var closed = false

        override fun onFrame(frame: ShortArray) {
            input += frame
        }

        override fun pollFrame(): ShortArray? = synchronized(output) { output.pollFirst() }

        override fun close() {
            closed = true
        }
    }

    private class RecordingPipeline : LocalAudioPipeline {
        val sessions = CopyOnWriteArrayList<RecordingSession>()
        override fun createSession(remote: Party, line: Int?): LocalAudioPipeline.Session =
            RecordingSession().also { sessions += it }
    }

    private class ImmediateEchoPipeline(private val format: PcmFormat) : LocalAudioPipeline {
        val sessions = CopyOnWriteArrayList<Session>()
        override fun createSession(remote: Party, line: Int?): LocalAudioPipeline.Session =
            Session(format).also { sessions += it }

        class Session(private val format: PcmFormat) : LocalAudioPipeline.Session {
            private val queue = java.util.ArrayDeque<ShortArray>()
            override fun onFrame(frame: ShortArray) {
                synchronized(queue) { queue.add(frame.copyOf()) }
            }
            override fun pollFrame(): ShortArray? = synchronized(queue) { queue.pollFirst() }
            override fun close() = synchronized(queue) { queue.clear() }
        }
    }

    @Test
    fun connectsAndCarriesFramesBothWays() {
        val pipeline = RecordingPipeline()
        val endpoint = LocalAssistantEndpoint(pipeline, PcmFormat.NARROWBAND, answerDelayMs = 0)
        try {
            val leg = endpoint.dial("local-assistant", Party("13800001234"), line = 1)
            assertEquals(LegState.CONNECTED, leg.state)
            assertNotNull(leg.media)
            assertEquals(PcmFormat.NARROWBAND, leg.media!!.format)

            val session = pipeline.sessions.single()
            val outgoing = ShortArray(PcmFormat.NARROWBAND.frameSamples) { 9 }
            leg.media!!.writeFrame(outgoing)
            assertTrue(session.input.single().all { it == 9.toShort() })

            val reply = ShortArray(PcmFormat.NARROWBAND.frameSamples) { 4 }
            synchronized(session.output) { session.output.add(reply) }
            assertTrue(leg.media!!.readFrame().all { it == 4.toShort() })

            leg.hangup(HangupCause.NORMAL)
            assertEquals(LegState.ENDED, leg.state)
            assertTrue(session.closed)
            assertNull(leg.media)
        } finally {
            endpoint.close()
        }
    }

    @Test
    fun secondDialWhileActiveIsBusyAndDoesNotCreateSession() {
        val pipeline = RecordingPipeline()
        val endpoint = LocalAssistantEndpoint(pipeline, PcmFormat.WIDEBAND, answerDelayMs = 0)
        try {
            val first: CallLeg = endpoint.dial("local-assistant", Party("100"), line = null)
            val second: CallLeg = endpoint.dial("local-assistant", Party("200"), line = null)
            assertEquals(LegState.CONNECTED, first.state)
            assertEquals(LegState.ENDED, second.state)
            assertEquals(HangupCause.BUSY, second.endCause)
            assertEquals(1, pipeline.sessions.size)

            first.hangup(HangupCause.NORMAL)
            val third: CallLeg = endpoint.dial("local-assistant", Party("300"), line = null)
            assertEquals(LegState.CONNECTED, third.state)
            assertEquals(2, pipeline.sessions.size)
        } finally {
            endpoint.close()
        }
    }

    @Test
    fun cellularInboundBridgesToLocalAssistant() {
        val cell = FakeEndpoint("cellular")
        val assistant = LocalAssistantEndpoint(
            ImmediateEchoPipeline(PcmFormat.NARROWBAND),
            PcmFormat.NARROWBAND,
            answerDelayMs = 0,
        )
        val bridge = CallBridge(
            sideA = cell,
            sideB = assistant,
            routeAtoB = { "local-assistant" },
            routeBtoA = { null },
            config = GatewayConfig(cellularInboundTarget = "local-assistant"),
        )
        bridge.start()
        try {
            val a = cell.incoming("13800001234")
            repeat(3) { bridge.drain() }
            assertEquals(LegState.CONNECTED, a.state)

            val cellPort = FakePort(isClockSource = true, fill = 11)
            a.mediaUp(cellPort)
            repeat(3) { bridge.drain() }
            assertNotNull(bridge.session?.media)

            cellPort.clock!!.onFrame()
            cellPort.clock!!.onFrame()
            assertTrue(
                "caller audio should be echoed back by the local pipeline",
                cellPort.written.any { frame -> frame.all { it == 11.toShort() } },
            )
        } finally {
            bridge.stop()
            assistant.close()
        }
    }

    @Test
    fun diagnosticPipelineGreetsThenEchoesWithDelay() {
        val format = PcmFormat.NARROWBAND
        val session = DiagnosticLocalAudioPipeline(format, greetingFrames = 3, echoDelayFrames = 2)
            .createSession(Party("100"), line = null)
        try {
            repeat(6) { session.onFrame(ShortArray(format.frameSamples) { 7 }) }
            val greeting = List(3) { session.pollFrame() ?: error("expected greeting frame") }
            assertTrue(greeting.all { frame -> frame.any { it != 0.toShort() } })
            assertNull(session.pollFrame())
            assertNull(session.pollFrame())
            val echoed = session.pollFrame()
            assertTrue(echoed != null && echoed.all { it == 7.toShort() })
        } finally {
            session.close()
        }
        assertNull(session.pollFrame())
    }
}
