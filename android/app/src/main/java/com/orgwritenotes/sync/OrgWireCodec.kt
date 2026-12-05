package com.orgwritenotes.sync

import com.orgwritenotes.model.ChecklistItem
import com.orgwritenotes.model.ChecklistState
import com.orgwritenotes.model.OrgBlock
import com.orgwritenotes.model.OrgEmacsTheme
import com.orgwritenotes.model.OrgGalleryItem
import com.orgwritenotes.model.OrgNodeHeader
import com.orgwritenotes.model.OrgNodeSnapshot
import com.orgwritenotes.model.OrgNodeSummary
import com.orgwritenotes.model.OrgSubheadingItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure stateless wire-protocol codec between Emacs JSON-RPC 2.0 payloads and `OrgModels`.
 *
 * Includes a self-contained RFC 8259 JSON reader/writer so snapshot/summary round-trips are
 * directly testable in JVM JUnit without requiring Android's `org.json` runtime stubs.
 */
internal object OrgWireCodec {

    // -------------------------------------------------------------------------
    // OrgNodeSnapshot: JSON <-> Model
    // -------------------------------------------------------------------------

    fun parseSnapshot(
        json: String,
        onInkBlock: ((fileName: String, etag: String?, svgzBase64: String?) -> Unit)? = null
    ): OrgNodeSnapshot {
        val root = parseJsonObject(json)
        return parseSnapshotFromMap(root, onInkBlock)
    }

    fun parseSnapshot(
        obj: JSONObject,
        onInkBlock: ((fileName: String, etag: String?, svgzBase64: String?) -> Unit)? = null
    ): OrgNodeSnapshot {
        val hdrObj = obj.optJSONObject("header") ?: JSONObject()
        val propsMap = LinkedHashMap<String, String>()
        hdrObj.optJSONObject("properties")?.let { pObj ->
            val keys = pObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (!pObj.isNull(k)) {
                    propsMap[k] = pObj.optString(k, "")
                }
            }
        }

        val header = OrgNodeHeader(
            level = hdrObj.optInt("level", 1),
            todoKeyword = hdrObj.optNullableString("todoKeyword"),
            todoKeywordsAll = hdrObj.optJSONArray("todoKeywordsAll")?.let(::jsonArrayToStringList)
                ?: listOf("TODO", "DONE"),
            priority = hdrObj.optNullableString("priority"),
            title = hdrObj.optCleanString("title", ""),
            tags = hdrObj.optJSONArray("tags")?.let(::jsonArrayToStringList) ?: emptyList(),
            scheduled = hdrObj.optNullableString("scheduled"),
            deadline = hdrObj.optNullableString("deadline"),
            checkboxProgress = hdrObj.optNullableString("checkboxProgress"),
            properties = propsMap,
            breadcrumbs = hdrObj.optJSONArray("breadcrumbs")?.let(::jsonArrayToStringList) ?: emptyList(),
            parentNodeId = hdrObj.optNullableString("parentNodeId"),
            clockedIn = hdrObj.optBoolean("clockedIn", false),
            clockedMinutes = hdrObj.optInt("clockedMinutes", 0)
        )

        val blocksArr = obj.optJSONArray("blocks") ?: JSONArray()
        val blocks = mutableListOf<OrgBlock>()
        for (i in 0 until blocksArr.length()) {
            val b = blocksArr.optJSONObject(i) ?: continue
            val blockId = b.optCleanString("blockId", "blk-$i")
            val startLine = b.optInt("startLine", 0)
            val endLine = b.optInt("endLine", startLine)
            when (b.optCleanString("type", "")) {
                "checklist" -> {
                    val itemsArr = b.optJSONArray("items") ?: JSONArray()
                    val items = mutableListOf<ChecklistItem>()
                    for (j in 0 until itemsArr.length()) {
                        val itObj = itemsArr.optJSONObject(j) ?: continue
                        items.add(
                            ChecklistItem(
                                index = itObj.optInt("index", j),
                                line = itObj.optInt("line", startLine + j),
                                state = ChecklistState.fromWire(itObj.optNullableString("state")),
                                text = itObj.optCleanString("text", "")
                            )
                        )
                    }
                    val resolvedEndLine = if (b.has("endLine") && !b.isNull("endLine")) {
                        endLine
                    } else {
                        items.lastOrNull()?.line ?: startLine
                    }
                    blocks.add(OrgBlock.ChecklistBlock(blockId, startLine, resolvedEndLine, items))
                }
                "ink_canvas" -> {
                    val fileName = b.optCleanString("fileName", "sketch.svgz").ifEmpty { "sketch.svgz" }
                    val svgzBase64 = b.optNullableString("svgzBase64")
                    val blockEtag = b.optNullableString("etag")
                    onInkBlock?.invoke(fileName, blockEtag, svgzBase64)
                    blocks.add(
                        OrgBlock.InkCanvasBlock(
                            blockId = blockId,
                            startLine = startLine,
                            endLine = endLine,
                            fileName = fileName,
                            linkText = b.optCleanString("linkText", ""),
                            width = b.optInt("width", 1200),
                            height = b.optInt("height", 600),
                            xRuling = b.optInt("xRuling", 40),
                            yRuling = b.optInt("yRuling", 40),
                            svgzBase64 = svgzBase64
                        )
                    )
                }
                "paragraph" -> {
                    val txt = b.optCleanString("text", "")
                    val resolvedEndLine = if (b.has("endLine") && !b.isNull("endLine")) {
                        endLine
                    } else {
                        startLine + (txt.lines().size - 1).coerceAtLeast(0)
                    }
                    blocks.add(
                        OrgBlock.ParagraphBlock(
                            blockId = blockId,
                            startLine = startLine,
                            endLine = resolvedEndLine,
                            text = txt
                        )
                    )
                }
                "code_block" -> {
                    blocks.add(
                        OrgBlock.CodeBlock(
                            blockId = blockId,
                            startLine = startLine,
                            endLine = endLine,
                            language = b.optCleanString("language", "text").ifEmpty { "text" },
                            code = b.optCleanString("code", ""),
                            results = b.optNullableString("results")
                        )
                    )
                }
                "table" -> {
                    val rowsArr = b.optJSONArray("rows") ?: JSONArray()
                    val rows = mutableListOf<List<String>>()
                    for (r in 0 until rowsArr.length()) {
                        val rowArr = rowsArr.optJSONArray(r) ?: continue
                        rows.add(jsonArrayToStringList(rowArr))
                    }
                    blocks.add(
                        OrgBlock.TableBlock(
                            blockId = blockId,
                            startLine = startLine,
                            endLine = endLine,
                            rows = rows
                        )
                    )
                }
            }
        }

        val subArr = obj.optJSONArray("subheadings") ?: JSONArray()
        val subheadings = mutableListOf<OrgSubheadingItem>()
        for (i in 0 until subArr.length()) {
            val sObj = subArr.optJSONObject(i) ?: continue
            val nid = sObj.optCleanString("nodeId", "")
            if (nid.isNotEmpty()) {
                subheadings.add(
                    OrgSubheadingItem(
                        nodeId = nid,
                        level = sObj.optInt("level", 2),
                        todoKeyword = sObj.optNullableString("todoKeyword"),
                        priority = sObj.optNullableString("priority"),
                        title = sObj.optCleanString("title", "Untitled"),
                        tags = sObj.optJSONArray("tags")?.let(::jsonArrayToStringList) ?: emptyList(),
                        sketchCount = sObj.optInt("sketchCount", 0)
                    )
                )
            }
        }

        return OrgNodeSnapshot(
            nodeId = obj.optCleanString("nodeId", ""),
            etag = obj.optCleanString("etag", ""),
            filePath = obj.optCleanString("filePath", ""),
            header = header,
            blocks = blocks,
            subheadings = subheadings
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseSnapshotFromMap(
        root: Map<String, Any?>,
        onInkBlock: ((fileName: String, etag: String?, svgzBase64: String?) -> Unit)? = null
    ): OrgNodeSnapshot {
        val hdrMap = (root["header"] as? Map<String, Any?>) ?: emptyMap()
        val propsRaw = (hdrMap["properties"] as? Map<String, Any?>) ?: emptyMap()
        val propsMap = LinkedHashMap<String, String>()
        for ((k, v) in propsRaw) {
            if (v != null) propsMap[k] = v.toString()
        }

        val header = OrgNodeHeader(
            level = hdrMap.intVal("level", 1),
            todoKeyword = hdrMap.nullableStr("todoKeyword"),
            todoKeywordsAll = hdrMap.strList("todoKeywordsAll") ?: listOf("TODO", "DONE"),
            priority = hdrMap.nullableStr("priority"),
            title = hdrMap.cleanStr("title", ""),
            tags = hdrMap.strList("tags") ?: emptyList(),
            scheduled = hdrMap.nullableStr("scheduled"),
            deadline = hdrMap.nullableStr("deadline"),
            checkboxProgress = hdrMap.nullableStr("checkboxProgress"),
            properties = propsMap,
            breadcrumbs = hdrMap.strList("breadcrumbs") ?: emptyList(),
            parentNodeId = hdrMap.nullableStr("parentNodeId"),
            clockedIn = hdrMap.boolVal("clockedIn", false),
            clockedMinutes = hdrMap.intVal("clockedMinutes", 0)
        )

        val blocksRaw = (root["blocks"] as? List<*>) ?: emptyList<Any?>()
        val blocks = mutableListOf<OrgBlock>()
        for ((i, rawBlk) in blocksRaw.withIndex()) {
            val b = (rawBlk as? Map<String, Any?>) ?: continue
            val blockId = b.cleanStr("blockId", "blk-$i")
            val startLine = b.intVal("startLine", 0)
            val hasExplicitEnd = b.containsKey("endLine") && b["endLine"] != null
            val endLine = b.intVal("endLine", startLine)
            when (b.cleanStr("type", "")) {
                "checklist" -> {
                    val itemsRaw = (b["items"] as? List<*>) ?: emptyList<Any?>()
                    val items = mutableListOf<ChecklistItem>()
                    for ((j, rawIt) in itemsRaw.withIndex()) {
                        val itMap = (rawIt as? Map<String, Any?>) ?: continue
                        items.add(
                            ChecklistItem(
                                index = itMap.intVal("index", j),
                                line = itMap.intVal("line", startLine + j),
                                state = ChecklistState.fromWire(itMap.nullableStr("state")),
                                text = itMap.cleanStr("text", "")
                            )
                        )
                    }
                    val resolvedEndLine = if (hasExplicitEnd) endLine else (items.lastOrNull()?.line ?: startLine)
                    blocks.add(OrgBlock.ChecklistBlock(blockId, startLine, resolvedEndLine, items))
                }
                "ink_canvas" -> {
                    val fileName = b.cleanStr("fileName", "sketch.svgz").ifEmpty { "sketch.svgz" }
                    val svgzBase64 = b.nullableStr("svgzBase64")
                    val blockEtag = b.nullableStr("etag")
                    onInkBlock?.invoke(fileName, blockEtag, svgzBase64)
                    blocks.add(
                        OrgBlock.InkCanvasBlock(
                            blockId = blockId,
                            startLine = startLine,
                            endLine = endLine,
                            fileName = fileName,
                            linkText = b.cleanStr("linkText", ""),
                            width = b.intVal("width", 1200),
                            height = b.intVal("height", 600),
                            xRuling = b.intVal("xRuling", 40),
                            yRuling = b.intVal("yRuling", 40),
                            svgzBase64 = svgzBase64
                        )
                    )
                }
                "paragraph" -> {
                    val txt = b.cleanStr("text", "")
                    val resolvedEndLine = if (hasExplicitEnd) {
                        endLine
                    } else {
                        startLine + (txt.lines().size - 1).coerceAtLeast(0)
                    }
                    blocks.add(OrgBlock.ParagraphBlock(blockId, startLine, resolvedEndLine, txt))
                }
                "code_block" -> {
                    blocks.add(
                        OrgBlock.CodeBlock(
                            blockId = blockId,
                            startLine = startLine,
                            endLine = endLine,
                            language = b.cleanStr("language", "text").ifEmpty { "text" },
                            code = b.cleanStr("code", ""),
                            results = b.nullableStr("results")
                        )
                    )
                }
                "table" -> {
                    val rowsRaw = (b["rows"] as? List<*>) ?: emptyList<Any?>()
                    val rows = rowsRaw.mapNotNull { r ->
                        (r as? List<*>)?.map { cell -> cell?.toString().orEmpty() }
                    }
                    blocks.add(OrgBlock.TableBlock(blockId, startLine, endLine, rows))
                }
            }
        }

        val subsRaw = (root["subheadings"] as? List<*>) ?: emptyList<Any?>()
        val subheadings = mutableListOf<OrgSubheadingItem>()
        for (rawSub in subsRaw) {
            val sMap = (rawSub as? Map<String, Any?>) ?: continue
            val nid = sMap.cleanStr("nodeId", "")
            if (nid.isNotEmpty()) {
                subheadings.add(
                    OrgSubheadingItem(
                        nodeId = nid,
                        level = sMap.intVal("level", 2),
                        todoKeyword = sMap.nullableStr("todoKeyword"),
                        priority = sMap.nullableStr("priority"),
                        title = sMap.cleanStr("title", "Untitled"),
                        tags = sMap.strList("tags") ?: emptyList(),
                        sketchCount = sMap.intVal("sketchCount", 0)
                    )
                )
            }
        }

        return OrgNodeSnapshot(
            nodeId = root.cleanStr("nodeId", ""),
            etag = root.cleanStr("etag", ""),
            filePath = root.cleanStr("filePath", ""),
            header = header,
            blocks = blocks,
            subheadings = subheadings
        )
    }

    fun serializeSnapshot(
        snapshot: OrgNodeSnapshot,
        knownEtags: Map<String, String> = emptyMap()
    ): String {
        val h = snapshot.header
        val headerMap = LinkedHashMap<String, Any?>().apply {
            put("level", h.level)
            put("todoKeyword", h.todoKeyword)
            put("todoKeywordsAll", h.todoKeywordsAll)
            put("priority", h.priority)
            put("title", h.title)
            put("tags", h.tags)
            put("scheduled", h.scheduled)
            put("deadline", h.deadline)
            put("checkboxProgress", h.checkboxProgress)
            put("properties", h.properties)
            put("breadcrumbs", h.breadcrumbs)
            put("parentNodeId", h.parentNodeId)
            put("clockedIn", h.clockedIn)
            put("clockedMinutes", h.clockedMinutes)
        }

        val blockMaps = snapshot.blocks.map { blk ->
            LinkedHashMap<String, Any?>().apply {
                put("blockId", blk.blockId)
                put("startLine", blk.startLine)
                put("endLine", blk.endLine)
                when (blk) {
                    is OrgBlock.ChecklistBlock -> {
                        put("type", "checklist")
                        put(
                            "items",
                            blk.items.map { item ->
                                LinkedHashMap<String, Any?>().apply {
                                    put("index", item.index)
                                    put("line", item.line)
                                    put("state", item.state.toWire())
                                    put("text", item.text)
                                }
                            }
                        )
                    }
                    is OrgBlock.InkCanvasBlock -> {
                        put("type", "ink_canvas")
                        put("fileName", blk.fileName)
                        put("linkText", blk.linkText)
                        put("width", blk.width)
                        put("height", blk.height)
                        put("xRuling", blk.xRuling)
                        put("yRuling", blk.yRuling)
                        put("svgzBase64", blk.svgzBase64)
                        knownEtags[blk.fileName]?.takeIf { it.isNotEmpty() }?.let { put("etag", it) }
                    }
                    is OrgBlock.ParagraphBlock -> {
                        put("type", "paragraph")
                        put("text", blk.text)
                    }
                    is OrgBlock.CodeBlock -> {
                        put("type", "code_block")
                        put("language", blk.language)
                        put("code", blk.code)
                        put("results", blk.results)
                    }
                    is OrgBlock.TableBlock -> {
                        put("type", "table")
                        put("rows", blk.rows)
                    }
                }
            }
        }

        val subMaps = snapshot.subheadings.map { sub ->
            LinkedHashMap<String, Any?>().apply {
                put("nodeId", sub.nodeId)
                put("level", sub.level)
                put("todoKeyword", sub.todoKeyword)
                put("priority", sub.priority)
                put("title", sub.title)
                put("tags", sub.tags)
                put("sketchCount", sub.sketchCount)
            }
        }

        val root = LinkedHashMap<String, Any?>().apply {
            put("nodeId", snapshot.nodeId)
            put("etag", snapshot.etag)
            put("filePath", snapshot.filePath)
            put("header", headerMap)
            put("blocks", blockMaps)
            put("subheadings", subMaps)
        }
        return writeJsonValue(root)
    }

    // -------------------------------------------------------------------------
    // OrgNodeSummary & OrgGalleryItem: JSON <-> Model
    // -------------------------------------------------------------------------

    fun parseSummary(json: String): OrgNodeSummary = parseSummaryFromMap(parseJsonObject(json))

    fun parseSummaryList(json: String): List<OrgNodeSummary> {
        val raw = parseJsonArray(json)
        val list = mutableListOf<OrgNodeSummary>()
        for (entry in raw) {
            @Suppress("UNCHECKED_CAST")
            val m = (entry as? Map<String, Any?>) ?: continue
            val nid = m.cleanStr("nodeId", "")
            if (nid.isNotEmpty()) {
                list.add(parseSummaryFromMap(m))
            }
        }
        return list.distinctBy { it.nodeId }
    }

    fun parseSummaryList(arr: JSONArray?): List<OrgNodeSummary> {
        if (arr == null) return emptyList()
        val list = mutableListOf<OrgNodeSummary>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val nid = obj.optCleanString("nodeId", "")
            if (nid.isNotEmpty()) {
                list.add(
                    OrgNodeSummary(
                        nodeId = nid,
                        filePath = obj.optCleanString("filePath", ""),
                        level = obj.optInt("level", 1),
                        todoKeyword = obj.optNullableString("todoKeyword"),
                        priority = obj.optNullableString("priority"),
                        title = obj.optCleanString("title", "Untitled"),
                        tags = obj.optJSONArray("tags")?.let(::jsonArrayToStringList) ?: emptyList(),
                        scheduled = obj.optNullableString("scheduled"),
                        deadline = obj.optNullableString("deadline"),
                        sketchCount = obj.optInt("sketchCount", 0),
                        agendaLabel = obj.optNullableString("agendaLabel")
                    )
                )
            }
        }
        return list.distinctBy { it.nodeId }
    }

    private fun parseSummaryFromMap(m: Map<String, Any?>): OrgNodeSummary =
        OrgNodeSummary(
            nodeId = m.cleanStr("nodeId", ""),
            filePath = m.cleanStr("filePath", ""),
            level = m.intVal("level", 1),
            todoKeyword = m.nullableStr("todoKeyword"),
            priority = m.nullableStr("priority"),
            title = m.cleanStr("title", "Untitled"),
            tags = m.strList("tags") ?: emptyList(),
            scheduled = m.nullableStr("scheduled"),
            deadline = m.nullableStr("deadline"),
            sketchCount = m.intVal("sketchCount", 0),
            agendaLabel = m.nullableStr("agendaLabel")
        )

    fun serializeSummary(summary: OrgNodeSummary): String = writeJsonValue(summaryToMap(summary))

    fun serializeSummaryList(summaries: List<OrgNodeSummary>): String =
        writeJsonValue(summaries.map(::summaryToMap))

    private fun summaryToMap(s: OrgNodeSummary): Map<String, Any?> =
        LinkedHashMap<String, Any?>().apply {
            put("nodeId", s.nodeId)
            put("filePath", s.filePath)
            put("level", s.level)
            put("todoKeyword", s.todoKeyword)
            put("priority", s.priority)
            put("title", s.title)
            put("tags", s.tags)
            put("scheduled", s.scheduled)
            put("deadline", s.deadline)
            put("sketchCount", s.sketchCount)
            put("agendaLabel", s.agendaLabel)
        }

    fun summaryFromSnapshot(snap: OrgNodeSnapshot): OrgNodeSummary =
        OrgNodeSummary(
            nodeId = snap.nodeId,
            filePath = snap.filePath,
            level = snap.header.level,
            todoKeyword = snap.header.todoKeyword,
            priority = snap.header.priority,
            title = snap.header.title.ifEmpty { "Untitled" },
            tags = snap.header.tags,
            scheduled = snap.header.scheduled,
            deadline = snap.header.deadline,
            sketchCount = snap.blocks.count { it is OrgBlock.InkCanvasBlock }
        )

    fun parseGalleryList(arr: JSONArray?): List<OrgGalleryItem> {
        if (arr == null) return emptyList()
        val items = mutableListOf<OrgGalleryItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val fname = obj.optCleanString("fileName", "")
            if (fname.isNotEmpty()) {
                items.add(
                    OrgGalleryItem(
                        fileName = fname,
                        nodeId = obj.optNullableString("nodeId"),
                        nodeTitle = obj.optCleanString("nodeTitle", "Unlinked Sketch"),
                        modifiedTime = obj.optCleanString("modifiedTime", ""),
                        width = obj.optInt("width", 1200),
                        height = obj.optInt("height", 600),
                        svgzBase64 = obj.optNullableString("svgzBase64"),
                        ocrText = obj.optCleanString("ocrText", "")
                    )
                )
            }
        }
        return items
    }

    fun resolveEmacsTheme(themeObj: JSONObject, userDarkThemeOverride: Boolean?): OrgEmacsTheme {
        val remoteDark = themeObj.optBoolean("isDark", true)
        val effectiveDark = userDarkThemeOverride ?: remoteDark
        val rawBg = themeObj.optCleanString("bgColor", if (effectiveDark) "#1E293B" else "#FFFDF8")
        val rawFg = themeObj.optCleanString("fgColor", if (effectiveDark) "#F8FAFC" else "#1E293B")
        val bg = if (effectiveDark) {
            val parsed = OrgEmacsTheme.parseColorOrNull(rawBg)
            if (parsed != null && OrgEmacsTheme.isColorDark(parsed)) rawBg else "#181825"
        } else {
            val parsed = OrgEmacsTheme.parseColorOrNull(rawBg)
            if (parsed != null && !OrgEmacsTheme.isColorDark(parsed)) rawBg else "#FFFDF8"
        }
        val fg = if (effectiveDark) {
            val parsed = OrgEmacsTheme.parseColorOrNull(rawFg)
            if (parsed != null && !OrgEmacsTheme.isColorDark(parsed)) rawFg else "#CDD6F4"
        } else {
            val parsed = OrgEmacsTheme.parseColorOrNull(rawFg)
            if (parsed != null && OrgEmacsTheme.isColorDark(parsed)) rawFg else "#1E293B"
        }
        return OrgEmacsTheme(
            isDark = effectiveDark,
            bgColor = bg,
            fgColor = fg,
            accentColor = themeObj.optCleanString("accentColor", "#38BDF8")
        )
    }

    // -------------------------------------------------------------------------
    // String-Map Helpers (e.g. `known_etags` persistence)
    // -------------------------------------------------------------------------

    fun parseStringMap(json: String): Map<String, String> {
        if (json.isBlank()) return emptyMap()
        val obj = parseJsonObject(json)
        val out = LinkedHashMap<String, String>(obj.size)
        for ((k, v) in obj) {
            if (v != null) {
                val s = v.toString()
                if (s.isNotEmpty() && s != "null") out[k] = s
            }
        }
        return out
    }

    fun serializeStringMap(map: Map<String, String>): String = writeJsonValue(map)

    fun jsonArrayToStringList(arr: JSONArray): List<String> =
        (0 until arr.length()).map { if (arr.isNull(it)) "" else arr.optString(it, "") }

    private fun JSONObject.optNullableString(key: String): String? {
        if (isNull(key)) return null
        val v = optString(key, "")
        return if (v.isEmpty() || v == "null") null else v
    }

    private fun JSONObject.optCleanString(key: String, default: String): String {
        if (isNull(key)) return default
        return optString(key, default)
    }

    private fun Map<String, Any?>.cleanStr(key: String, default: String): String =
        this[key]?.toString() ?: default

    private fun Map<String, Any?>.nullableStr(key: String): String? {
        val v = this[key]?.toString() ?: return null
        return if (v.isEmpty() || v == "null") null else v
    }

    private fun Map<String, Any?>.intVal(key: String, default: Int): Int =
        when (val v = this[key]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: default
            else -> default
        }

    private fun Map<String, Any?>.boolVal(key: String, default: Boolean): Boolean =
        when (val v = this[key]) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true)
            else -> default
        }

    private fun Map<String, Any?>.strList(key: String): List<String>? =
        (this[key] as? List<*>)?.map { it?.toString().orEmpty() }

    // -------------------------------------------------------------------------
    // Minimal RFC 8259 JSON Reader & Writer (zero Android stub dependency)
    // -------------------------------------------------------------------------

    fun parseJsonObject(json: String): Map<String, Any?> {
        val parser = Rfc8259Parser(json)
        val v = parser.parseValue()
        @Suppress("UNCHECKED_CAST")
        return (v as? Map<String, Any?>) ?: error("Expected JSON object")
    }

    fun parseJsonArray(json: String): List<Any?> {
        val parser = Rfc8259Parser(json)
        val v = parser.parseValue()
        @Suppress("UNCHECKED_CAST")
        return (v as? List<Any?>) ?: error("Expected JSON array")
    }

    fun writeJsonValue(value: Any?): String {
        val sb = StringBuilder(256)
        appendJson(sb, value)
        return sb.toString()
    }

    private fun appendJson(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> {
                val d = value.toDouble()
                if (d.isNaN() || d.isInfinite()) sb.append("null") else sb.append(value.toString())
            }
            is CharSequence -> appendJsonString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (k == null) continue
                    if (!first) sb.append(',')
                    first = false
                    appendJsonString(sb, k.toString())
                    sb.append(':')
                    appendJson(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendJson(sb, item)
                }
                sb.append(']')
            }
            is Array<*> -> {
                sb.append('[')
                for (i in value.indices) {
                    if (i > 0) sb.append(',')
                    appendJson(sb, value[i])
                }
                sb.append(']')
            }
            else -> appendJsonString(sb, value.toString())
        }
    }

    private fun appendJsonString(sb: StringBuilder, s: CharSequence) {
        sb.append('"')
        for (i in 0 until s.length) {
            when (val ch = s[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u00")
                        sb.append(Character.forDigit((ch.code ushr 4) and 0xF, 16))
                        sb.append(Character.forDigit(ch.code and 0xF, 16))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Rfc8259Parser(private val src: String) {
        private var pos = 0
        private val len = src.length

        private fun skipWs() {
            while (pos < len) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(): Any? {
            skipWs()
            if (pos >= len) error("Unexpected end of JSON input")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    expectLiteral("true")
                    true
                }
                'f' -> {
                    expectLiteral("false")
                    false
                }
                'n' -> {
                    expectLiteral("null")
                    null
                }
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected character '${src[pos]}' at $pos")
            }
        }

        private fun expectLiteral(lit: String) {
            if (!src.startsWith(lit, pos)) error("Expected '$lit' at $pos")
            pos += lit.length
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (pos < len && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                if (pos >= len || src[pos] != '"') error("Expected string key at $pos")
                val key = parseString()
                skipWs()
                if (pos >= len || src[pos] != ':') error("Expected ':' at $pos")
                pos++
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos >= len) error("Unterminated object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            skipWs()
            val list = ArrayList<Any?>()
            if (pos < len && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                if (pos >= len) error("Unterminated array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < len) {
                val ch = src[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= len) error("Unterminated escape at $pos")
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > len) error("Invalid unicode escape at $pos")
                            val code = src.substring(pos, pos + 4).toInt(16)
                            pos += 4
                            sb.append(code.toChar())
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            error("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < len && src[pos] == '-') pos++
            while (pos < len && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < len && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < len && src[pos] in '0'..'9') pos++
            }
            if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < len && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < len && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDouble()
            } else {
                token.toLongOrNull() ?: token.toDouble()
            }
        }
    }
}
