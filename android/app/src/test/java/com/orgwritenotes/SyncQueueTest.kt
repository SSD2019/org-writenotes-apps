package com.orgwritenotes

import com.orgwritenotes.model.OrgBlock
import com.orgwritenotes.sync.EmacsSyncClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs the real sync client against [FakeEmacs]: edits must arrive in order, once, and never vanish. */
class SyncQueueTest {
    private val node = "file:/x/a.org::id:N"
    private val sketch = "s.svgz"

    private fun ink(svgz: String, etag: String) =
        JSONObject().put("type", "ink_canvas").put("blockId", "b1").put("startLine", 5).put("endLine", 5)
            .put("fileName", sketch).put("linkText", "[[file:s.svgz]]").put("width", 1200).put("height", 600)
            .put("svgzBase64", svgz).put("etag", etag)

    private fun checklist() =
        JSONObject().put("type", "checklist").put("blockId", "c1").put("startLine", 10).put("endLine", 12).put(
            "items",
            JSONArray().apply {
                listOf("milk", "eggs", "bread").forEachIndexed { i, text ->
                    put(JSONObject().put("index", i).put("line", 10 + i).put("state", "unchecked").put("text", text))
                }
            }
        )

    private fun snapshot(vararg blocks: JSONObject) =
        Reply.Result(
            JSONObject().put("nodeId", node).put("header", JSONObject().put("title", "T"))
                .put("blocks", JSONArray(blocks.toList()))
        )

    private fun result(vararg pairs: Pair<String, Any>) =
        Reply.Result(JSONObject().apply { pairs.forEach { (k, v) -> put(k, v) } })

    private fun hello() =
        result("activeNodeId" to node, "capabilities" to JSONArray(listOf("ink.commit.conflictFile")))

    /** Connects a client to an Emacs whose non-handshake replies come from [reply], and runs [body]. */
    private fun withClient(
        first: Reply = snapshot(ink("OLD", "e0")),
        reply: (String, JSONObject, Int) -> Reply,
        body: suspend (EmacsSyncClient, FakeEmacs) -> Unit
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var saved: Reply? = null
        val emacs = FakeEmacs { method, params, connection ->
            when (method) {
                "session.hello" -> hello()
                "node.get" -> saved ?: first
                else -> reply(method, params, connection).also {
                    // Like the real one, serve the ink it has accepted from then on.
                    if (method == "ink.commit" && it is Reply.Result && !it.json.optBoolean("conflict")) {
                        saved = snapshot(ink(params.getString("svgzBase64"), it.json.optString("etag")))
                    }
                }
            }
        }
        val client = EmacsSyncClient(scope)
        try {
            runBlocking { body(client, emacs) }
        } finally {
            client.shutdown()
            scope.cancel()
            emacs.close()
        }
    }

    private suspend fun waitFor(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val ok = withTimeoutOrNull(timeoutMs) {
            while (!condition()) delay(10)
            true
        }
        assertTrue("Timed out waiting for: $what", ok == true)
    }

    private suspend fun connect(client: EmacsSyncClient, emacs: FakeEmacs) {
        client.connectAdbUsb(emacs.port)
        waitFor("the node") { client.activeSnapshot.value != null }
    }

    private fun EmacsSyncClient.draw(svgz: String) {
        streamStrokeAndScheduleCommit(node, sketch, "<path/>", 1200, 600) { if (it) svgz else "" }
        flushPendingInkCommits()
    }

    private fun EmacsSyncClient.shownInk() =
        activeSnapshot.value?.blocks?.filterIsInstance<OrgBlock.InkCanvasBlock>()?.firstOrNull()?.svgzBase64

    private fun EmacsSyncClient.items() =
        activeSnapshot.value!!.blocks.filterIsInstance<OrgBlock.ChecklistBlock>().first().items

    private fun FakeEmacs.commits() = paramsOf("ink.commit").map { it.getString("svgzBase64") }

    @Test
    fun inkSentAsTheConnectionDropsIsResentAndStaysVisible() =
        withClient(
            reply = { method, _, connection ->
                if (method == "ink.commit" && connection == 1) Reply.Close else result("etag" to "e1")
            }
        ) { client, emacs ->
            connect(client, emacs)
            client.draw("NEW")
            waitFor("the resend") { emacs.commits().size == 2 }
            assertEquals(listOf("NEW", "NEW"), emacs.commits())
            waitFor("the refresh after it") { emacs.requests.last().first == "node.get" }
            delay(300)
            assertEquals("NEW", client.shownInk())
        }

    @Test
    fun liveInkWaitsBehindQueuedInk() {
        val release = CountDownLatch(1)
        withClient(
            reply = { method, params, _ ->
                if (method == "node.setProperty") release.await(10, TimeUnit.SECONDS)
                if (method == "ink.commit") result("etag" to "e-" + params.getString("svgzBase64")) else result()
            }
        ) { client, emacs ->
            client.setProperty(node, "K", "V")
            client.draw("A")
            waitFor("offline ink in the queue") { client.pendingOfflineCount.value == 2 }
            client.connectAdbUsb(emacs.port)
            waitFor("the first queued edit") { emacs.paramsOf("node.setProperty").isNotEmpty() }
            client.draw("A+B")
            delay(200)
            release.countDown()
            waitFor("the newest ink") { emacs.commits().lastOrNull() == "A+B" }
            delay(300)
            assertEquals("The newest ink must be what Emacs ends up with", "A+B", emacs.commits().last())
            assertTrue(emacs.paramsOf("ink.commit").all { it.getBoolean("strictEtag") })
        }
    }

    @Test
    fun inkDrawnWhileACommitIsInFlightBuildsOnItsResult() {
        val release = CountDownLatch(1)
        withClient(
            reply = { method, params, _ ->
                if (method == "ink.commit" && params.getString("svgzBase64") == "A") release.await(10, TimeUnit.SECONDS)
                result("etag" to "e-" + params.optString("svgzBase64"))
            }
        ) { client, emacs ->
            connect(client, emacs)
            client.draw("A")
            waitFor("the first commit") { emacs.commits().size == 1 }
            client.draw("A+B")
            waitFor("the second commit in the queue") { client.pendingOfflineCount.value == 1 }
            release.countDown()
            waitFor("the second commit") { emacs.commits().size == 2 }
            assertEquals("e-A", emacs.paramsOf("ink.commit")[1].getString("baseEtag"))
        }
    }

    @Test
    fun refusedEditIsKeptAndCanBeRetried() {
        var refuse = true
        withClient(
            reply = { method, _, _ ->
                if (method == "node.updateParagraph" && refuse) Reply.Error(-32603, "Disk full") else result()
            }
        ) { client, emacs ->
            client.updateParagraph(node, 3, 3, "a", "typed offline")
            client.connectAdbUsb(emacs.port)
            waitFor("the refusal") { client.rejectedEdits.value.size == 1 }
            assertEquals("Disk full", client.rejectedEdits.value.single().message)
            waitFor("an empty queue") { client.pendingOfflineCount.value == 0 }
            refuse = false
            client.retryRejectedEdits()
            waitFor("the retry") { emacs.paramsOf("node.updateParagraph").size == 2 }
            assertEquals("typed offline", emacs.paramsOf("node.updateParagraph")[1].getString("text"))
            assertTrue(client.rejectedEdits.value.isEmpty())
        }
    }

    @Test
    fun resentEditKeepsItsMutationId() =
        withClient(
            reply = { method, _, connection ->
                if (method == "node.addChecklistItem" && connection == 1) Reply.Close else result()
            }
        ) { client, emacs ->
            connect(client, emacs)
            client.addChecklistItem(node, "jam", 12)
            waitFor("the resend") { emacs.paramsOf("node.addChecklistItem").size == 2 }
            val ids = emacs.paramsOf("node.addChecklistItem").map { it.getString("mutationId") }
            assertTrue(ids[0].isNotEmpty())
            assertEquals(ids[0], ids[1])
        }

    @Test
    fun writingOnDuringAConflictKeepsItOpen() =
        withClient(
            reply = { method, params, _ ->
                val conflict = params.optString("svgzBase64") == "A" || params.has("conflictFile")
                if (method == "ink.commit" && conflict) {
                    result("conflict" to true, "etag" to "eEmacs", "savedPath" to "/x/s.conflict-1.svgz")
                } else {
                    result("etag" to "e2")
                }
            }
        ) { client, emacs ->
            connect(client, emacs)
            client.draw("A")
            waitFor("the conflict") { client.conflictedFiles.value == setOf(sketch) }
            client.draw("A+B")
            waitFor("the second commit") { emacs.commits().size == 2 }
            waitFor("its reply") { client.pendingOfflineCount.value == 0 }
            delay(300)
            assertEquals("s.conflict-1.svgz", emacs.paramsOf("ink.commit")[1].getString("conflictFile"))
            assertEquals(setOf(sketch), client.conflictedFiles.value)
            client.fetchNode(node)
            delay(300)
            assertEquals("A+B", client.shownInk())
        }

    @Test
    fun checklistLinesFollowDeletesAndInserts() {
        val hold = CountDownLatch(1)
        withClient(
            first = snapshot(checklist()),
            reply = { method, _, _ ->
                if (method == "node.deleteChecklistItem") hold.await(10, TimeUnit.SECONDS)
                result()
            }
        ) { client, emacs ->
            connect(client, emacs)
            client.deleteChecklistItem(node, 10)
            assertEquals(listOf("eggs" to 10, "bread" to 11), client.items().map { it.text to it.line })
            client.addChecklistItem(node, "jam", 10)
            assertEquals(listOf("eggs" to 10, "jam" to 11, "bread" to 12), client.items().map { it.text to it.line })
            client.toggleCheckbox(node, 12, true)
            hold.countDown()
            waitFor("the toggle") { emacs.paramsOf("node.toggleCheckbox").isNotEmpty() }
            val toggle = emacs.paramsOf("node.toggleCheckbox").single()
            assertEquals("bread" to 12, toggle.getString("itemText") to toggle.getInt("line"))
        }
    }

    @Test
    fun updateDuringAStrokeDoesNotReplaceTheSketch() {
        var served = snapshot(ink("OLD", "e0"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val emacs = FakeEmacs { method, _, _ ->
            when (method) {
                "session.hello" -> hello()
                "node.get" -> served
                else -> result()
            }
        }
        val client = EmacsSyncClient(scope)
        try {
            runBlocking {
                connect(client, emacs)
                client.setLocalEditActive(sketch, true)
                served = snapshot(ink("FROM_EMACS", "e1"))
                val before = emacs.paramsOf("node.get").size
                client.fetchNode(node)
                waitFor("the update") { emacs.paramsOf("node.get").size > before }
                delay(300)
                assertEquals("OLD", client.shownInk())
                client.setLocalEditActive(sketch, false)
                waitFor("the missed update once the pen is up") { client.shownInk() == "FROM_EMACS" }
            }
        } finally {
            client.shutdown()
            scope.cancel()
            emacs.close()
        }
    }

    @Test
    fun nonstopWritingIsStillSaved() =
        withClient(reply = { _, _, _ -> result("etag" to "e1") }) { client, emacs ->
            connect(client, emacs)
            val start = System.nanoTime()
            while (emacs.commits().isEmpty() && System.nanoTime() - start < 14_000_000_000L) {
                client.streamStrokeAndScheduleCommit(node, sketch, "<path/>", 1200, 600) { if (it) "INK" else "" }
                delay(300)
            }
            assertEquals(listOf("INK"), emacs.commits().take(1))
        }
}
