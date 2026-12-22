package com.omlight.session

import com.omlight.opc.CameraInfo
import com.omlight.opc.CameraProfile
import com.omlight.opc.Capabilities
import com.omlight.opc.ConnectMode
import com.omlight.opc.OpcCamera
import com.omlight.opc.OpcException
import com.omlight.opc.OpcHttp
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionCoreTest {

    private class FakeLink(override val camera: OpcCamera) : SessionLink {
        var answers = true
        var closed: Boolean? = null // graceful flag once closed
        var lost: (() -> Unit)? = null
        override fun watch(onLost: () -> Unit) { lost = onLost }
        override suspend fun stillAnswers() = answers
        override suspend fun close(graceful: Boolean) { closed = graceful }
    }

    /** Hands out fresh links; [failNext] opens throw first. */
    private class FakeConnector : SessionConnector {
        val links = ArrayList<FakeLink>()
        var failNext = 0
        var opens = 0
        override suspend fun open(ap: ApCredentials?): SessionLink {
            opens++
            if (failNext > 0) {
                failNext--
                throw ConnectFailure(Problem.NOT_FOUND)
            }
            return FakeLink(camera()).also { links += it }
        }
    }

    private val connector = FakeConnector()

    private fun TestScope.core() = SessionCore(connector, backgroundScope)

    @Test
    fun connectGoesReadyAndSharesOneAttempt() = runTest {
        val core = core()
        val a = async { core.connect() }
        val b = async { core.connect() }
        assertSame(a.await(), b.await())
        assertEquals(1, connector.opens)
        assertTrue(core.state.value is SessionState.Ready)
    }

    @Test
    fun connectFailureExplainsWhy() = runTest {
        connector.failNext = 1
        val core = core()
        core.connect()
        assertEquals(SessionState.Failed(Problem.NOT_FOUND, null), core.state.value)
    }

    @Test
    fun lostCameraIsReopenedWithBackoff() = runTest {
        val core = core()
        val first = core.connect()!!
        connector.links[0].answers = false
        connector.failNext = 2
        core.report(first, IOException("reset"))
        runCurrent()
        assertEquals(SessionState.Connecting("E-M5MarkII"), core.state.value)
        assertEquals("old link dropped without goodbye", false, connector.links[0].closed)
        advanceTimeBy(1_000 + 2_000 + 4_000 + 1)
        runCurrent()
        val again = core.camera
        assertNotSame(first, again)
        assertTrue(core.state.value is SessionState.Ready)
        assertEquals(4, connector.opens)
    }

    @Test
    fun recoveryGivesUpAfterTheLastBackoff() = runTest {
        val core = core()
        val first = core.connect()!!
        connector.links[0].answers = false
        connector.failNext = 99
        core.report(first, IOException("reset"))
        settle()
        assertEquals(SessionState.Failed(Problem.LINK_LOST), core.state.value)
        assertEquals(1 + 4, connector.opens)
    }

    @Test
    fun cameraRefusalsAndLiveCamerasDoNotReconnect() = runTest {
        val core = core()
        val cam = core.connect()!!
        core.report(cam, OpcException("refused"))
        core.report(cam, IOException("blip")) // still answers the probe
        settle()
        assertSame(cam, core.camera)
        assertEquals(1, connector.opens)
    }

    @Test
    fun disconnectStopsARecoveryInProgress() = runTest {
        val core = core()
        val cam = core.connect()!!
        connector.links[0].answers = false
        connector.failNext = 99
        core.report(cam, IOException("reset"))
        advanceTimeBy(1_500)
        core.disconnect()
        settle()
        assertEquals(SessionState.Idle, core.state.value)
        assertEquals("no more attempts after disconnect", 2, connector.opens)
    }

    @Test
    fun networkLossTriggersRecovery() = runTest {
        val core = core()
        core.connect()
        connector.links[0].lost!!.invoke()
        runCurrent()
        assertEquals(SessionState.Connecting("E-M5MarkII"), core.state.value)
        settle()
        assertTrue(core.state.value is SessionState.Ready)
    }

    @Test
    fun releaseWaitsOutTheGraceAndRetainCancelsIt() = runTest {
        val core = core()
        core.retain("ui")
        core.connect()
        core.release("ui")
        advanceTimeBy(2_000)
        core.retain("transfer") // hand-over within the grace period
        settle()
        assertTrue(core.state.value is SessionState.Ready)

        core.release("transfer")
        settle()
        assertEquals(SessionState.Idle, core.state.value)
        assertEquals("goodbye on a normal disconnect", true, connector.links[0].closed)
    }

    @Test
    fun awaitWithoutConnectReturnsNullWhenIdle() = runTest {
        val core = core()
        assertEquals(null, core.await(connectIfIdle = false))
        assertEquals(0, connector.opens)
    }

    /** advanceUntilIdle() skips backgroundScope work: move the clock instead. */
    private fun TestScope.settle() {
        advanceTimeBy(60_000)
        runCurrent()
    }

    companion object {
        /** A camera object without a handshake; never touches the network here. */
        fun camera(): OpcCamera = OpcCamera(
            OpcHttp("127.0.0.1", 9),
            CameraProfile.resolve(ConnectMode.PRIVATE, CameraInfo("E-M5MarkII"), Capabilities()),
        )
    }
}
