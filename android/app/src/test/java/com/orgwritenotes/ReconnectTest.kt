package com.orgwritenotes

import com.orgwritenotes.sync.ConnectionState
import com.orgwritenotes.sync.EmacsSyncClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The client keeps trying after anything but a rejected token. */
class ReconnectTest {
    private val ok = Reply.Result(JSONObject())

    private fun withClient(emacs: FakeEmacs, timeoutMs: Long = 1_000, body: suspend (EmacsSyncClient) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = EmacsSyncClient(scope, handshakeTimeoutMs = timeoutMs)
        try {
            runBlocking {
                client.connectAdbUsb(emacs.port)
                body(client)
            }
        } finally {
            client.shutdown()
            scope.cancel()
            emacs.close()
        }
    }

    private suspend fun waitFor(what: String, timeoutMs: Long = 8_000, condition: () -> Boolean) {
        val met = withTimeoutOrNull(timeoutMs) {
            while (!condition()) delay(10)
            true
        }
        assertTrue("Timed out waiting for: $what", met == true)
    }

    @Test
    fun retriesWhenTheSocketOpensButNothingAnswers() =
        withClient(FakeEmacs(stalledConnections = 1) { _, _, _ -> ok }) { client ->
            waitFor("a connection on the second attempt") { client.isConnected() }
        }

    @Test
    fun retriesWhenHelloGetsNoReply() =
        withClient(FakeEmacs { _, _, connection -> if (connection == 1) Reply.Silence else ok }) { client ->
            waitFor("a connection on the second attempt") { client.isConnected() }
        }

    @Test
    fun retriesWhenHelloFailsInEmacs() {
        val emacs = FakeEmacs { _, _, connection -> if (connection == 1) Reply.Error(-32603, "boom") else ok }
        withClient(emacs) { client ->
            waitFor("a connection on the second attempt") { client.isConnected() }
            assertEquals(null, client.lastErrorMessage.value)
        }
    }

    @Test
    fun stopsWhenTheTokenIsRejected() {
        val emacs = FakeEmacs { _, _, _ -> Reply.Error(-32001, "invalid session token") }
        withClient(emacs) { client ->
            waitFor("the error") { client.connectionState.value == ConnectionState.ERROR }
            delay(2_500)
            client.onAppResumed()
            delay(300)
            assertEquals(1, emacs.connections)
        }
    }

    @Test
    fun resumingTheAppReplacesAStuckAttempt() {
        val emacs = FakeEmacs(stalledConnections = 1) { _, _, _ -> ok }
        withClient(emacs, timeoutMs = 60_000) { client ->
            delay(3_200)
            assertEquals(ConnectionState.CONNECTING, client.connectionState.value)
            client.onAppResumed()
            waitFor("a new attempt") { client.isConnected() }
        }
    }

    @Test
    fun reconnectsPromptlyAfterEmacsClosesTheConnection() {
        val emacs = FakeEmacs { method, _, connection ->
            if (method == "node.list" && connection == 1) Reply.CloseFrame else ok
        }
        withClient(emacs) { client ->
            waitFor("a second connection") { emacs.connections == 2 && client.isConnected() }
        }
    }

    @Test
    fun aConnectedSessionOutlivesTheHandshakeTimeout() {
        val emacs = FakeEmacs { _, _, _ -> ok }
        withClient(emacs) { client ->
            waitFor("the connection") { client.isConnected() }
            delay(1_500)
            assertTrue(client.isConnected())
            assertEquals(1, emacs.connections)
        }
    }
}
