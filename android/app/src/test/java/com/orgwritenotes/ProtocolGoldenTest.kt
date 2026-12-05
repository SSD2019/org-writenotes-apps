package com.orgwritenotes

import com.orgwritenotes.model.ChecklistItem
import com.orgwritenotes.model.ChecklistState
import com.orgwritenotes.model.OrgBlock
import com.orgwritenotes.model.OrgNodeHeader
import com.orgwritenotes.model.OrgNodeSnapshot
import com.orgwritenotes.model.OrgNodeSummary
import com.orgwritenotes.model.OrgSubheadingItem
import com.orgwritenotes.sync.EmacsSyncClient
import com.orgwritenotes.sync.OrgWireCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** D7: validates the shared fixture that the Elisp ERT suite also checks, plus OrgWireCodec round-trips. */
class ProtocolGoldenTest {
    private fun fixture(): String {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, "test-fixtures/protocol-golden.json")
            if (f.exists()) return f.readText(Charsets.UTF_8)
            dir = dir.parentFile
        }
        error("protocol-golden.json not found")
    }

    @Test
    fun fixtureProtocolVersionAndNodeIdMatchClient() {
        val parsed = OrgWireCodec.parseJsonObject(fixture())
        assertEquals(EmacsSyncClient.PROTOCOL_VERSION, (parsed["protocolVersion"] as Number).toInt())

        @Suppress("UNCHECKED_CAST")
        val handshake = parsed["handshake"] as Map<String, Any?>
        assertEquals("session.hello", handshake["method"])
        @Suppress("UNCHECKED_CAST")
        val helloParams = handshake["params"] as Map<String, Any?>
        assertEquals(EmacsSyncClient.PROTOCOL_VERSION, (helloParams["protocolVersion"] as Number).toInt())

        @Suppress("UNCHECKED_CAST")
        val inkCommit = parsed["inkCommit"] as Map<String, Any?>
        assertEquals("ink.commit", inkCommit["method"])
        @Suppress("UNCHECKED_CAST")
        val commitParams = inkCommit["params"] as Map<String, Any?>
        val nodeId = commitParams["nodeId"]?.toString().orEmpty()
        assertTrue(
            "Unexpected golden nodeId: $nodeId",
            nodeId == "file:test.org::id:abc-123" || nodeId == "file:/tmp/test.org::id:abc-123"
        )
        assertTrue(commitParams.containsKey("baseEtag"))
        assertTrue(commitParams.containsKey("svgzBase64"))
    }

    @Test
    fun fixtureContainsInkCommitFields() {
        val text = fixture()
        listOf("\"ink.commit\"", "\"baseEtag\"", "\"svgzBase64\"", "\"session.hello\"").forEach {
            assertTrue("missing $it", text.contains(it))
        }
    }

    @Test
    fun orgWireCodecSnapshotRoundTripAllBlockTypes() {
        val original = OrgNodeSnapshot(
            nodeId = "file:/tmp/test.org::id:abc-123",
            etag = "snap-etag-42",
            filePath = "/tmp/test.org",
            header = OrgNodeHeader(
                level = 2,
                todoKeyword = "TODO",
                todoKeywordsAll = listOf("TODO", "NEXT", "DONE"),
                priority = "A",
                title = "Sprint Architecture & \"Quotes\"",
                tags = listOf("work", "design"),
                scheduled = "<2026-12-03 Thu>",
                deadline = "<2026-12-10 Thu>",
                checkboxProgress = "[1/2]",
                properties = mapOf("ID" to "abc-123", "Effort" to "0:45"),
                breadcrumbs = listOf("Projects", "Org-WriteNotes"),
                parentNodeId = "file:/tmp/test.org::id:root-1",
                clockedIn = true,
                clockedMinutes = 35
            ),
            blocks = listOf(
                OrgBlock.ParagraphBlock(
                    blockId = "blk-para",
                    startLine = 8,
                    endLine = 9,
                    text = "First line of notes\nSecond line with \\backslash"
                ),
                OrgBlock.ChecklistBlock(
                    blockId = "blk-chk",
                    startLine = 11,
                    endLine = 12,
                    items = listOf(
                        ChecklistItem(0, 11, ChecklistState.CHECKED, "Verify wire codec"),
                        ChecklistItem(1, 12, ChecklistState.PARTIAL, "Test offline replay")
                    )
                ),
                OrgBlock.InkCanvasBlock(
                    blockId = "blk-ink",
                    startLine = 14,
                    endLine = 14,
                    fileName = "diagram.svgz",
                    linkText = "[[file:images/diagram.svgz]]",
                    width = 1400,
                    height = 900,
                    xRuling = 40,
                    yRuling = 40,
                    svgzBase64 = "H4sIAAAAAAAAA=="
                ),
                OrgBlock.CodeBlock(
                    blockId = "blk-code",
                    startLine = 16,
                    endLine = 19,
                    language = "elisp",
                    code = "(+ 1 2)",
                    results = "3"
                ),
                OrgBlock.TableBlock(
                    blockId = "blk-tbl",
                    startLine = 21,
                    endLine = 23,
                    rows = listOf(
                        listOf("Component", "Status"),
                        listOf("Sync", "Ready")
                    )
                )
            ),
            subheadings = listOf(
                OrgSubheadingItem(
                    nodeId = "file:/tmp/test.org::id:sub-1",
                    level = 3,
                    todoKeyword = null,
                    priority = "B",
                    title = "Follow-up Tasks",
                    tags = listOf("next"),
                    sketchCount = 1
                )
            )
        )

        val etags = mapOf("diagram.svgz" to "sha1-ink-v7")
        val json = OrgWireCodec.serializeSnapshot(original, etags)

        val observedInkEtags = mutableMapOf<String, String?>()
        val decoded = OrgWireCodec.parseSnapshot(json) { file, etag, _ ->
            observedInkEtags[file] = etag
        }

        assertEquals(original, decoded)
        assertEquals("sha1-ink-v7", observedInkEtags["diagram.svgz"])
        assertEquals("0:45", decoded.header.effort)
    }

    @Test
    fun orgWireCodecSummaryListAndEtagMapRoundTrip() {
        val summaries = listOf(
            OrgNodeSummary(
                nodeId = "file:/tmp/test.org::id:abc-123",
                filePath = "/tmp/test.org",
                level = 1,
                todoKeyword = "TODO",
                priority = "A",
                title = "Primary Node",
                tags = listOf("tag1", "tag2"),
                scheduled = "<2026-12-02 Wed>",
                deadline = null,
                sketchCount = 2,
                agendaLabel = "14:30"
            ),
            OrgNodeSummary(
                nodeId = "file:test.org::id:abc-123",
                filePath = "test.org",
                level = 2,
                todoKeyword = null,
                priority = null,
                title = "Secondary Node",
                tags = emptyList(),
                scheduled = null,
                deadline = "<2026-12-05 Sat>",
                sketchCount = 0,
                agendaLabel = null
            )
        )

        val encoded = OrgWireCodec.serializeSummaryList(summaries)
        val decoded = OrgWireCodec.parseSummaryList(encoded)
        assertEquals(summaries, decoded)

        val etagMap = mapOf("a.svgz" to "etag-1", "b.svgz" to "etag-2")
        assertEquals(etagMap, OrgWireCodec.parseStringMap(OrgWireCodec.serializeStringMap(etagMap)))
    }
}
