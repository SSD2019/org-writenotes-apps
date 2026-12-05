import Foundation

/// Summary of an Org heading returned by `node.list` (Outline, History, Agenda, Search).
public struct OrgNodeSummaryItem: Identifiable, Codable, Equatable, Sendable {
    public var id: String { nodeId }
    public var nodeId: String
    public var filePath: String
    public var title: String
    public var level: Int
    public var todoKeyword: String?
    public var priority: String?
    public var tags: [String]
    public var scheduled: String?
    public var deadline: String?
    public var agendaLabel: String?
    public var sketchCount: Int

    public init(
        nodeId: String,
        filePath: String = "",
        title: String,
        level: Int = 1,
        todoKeyword: String? = nil,
        priority: String? = nil,
        tags: [String] = [],
        scheduled: String? = nil,
        deadline: String? = nil,
        agendaLabel: String? = nil,
        sketchCount: Int = 0
    ) {
        self.nodeId = nodeId
        self.filePath = filePath
        self.title = title
        self.level = level
        self.todoKeyword = todoKeyword
        self.priority = priority
        self.tags = tags
        self.scheduled = scheduled
        self.deadline = deadline
        self.agendaLabel = agendaLabel
        self.sketchCount = sketchCount
    }
}

/// Checklist item inside an Org `checklist` block.
public struct OrgChecklistItemModel: Identifiable, Codable, Equatable, Sendable {
    public var id: String { "\(line):\(index)" }
    public var index: Int
    public var line: Int
    public var state: String // "checked", "unchecked", "partial"
    public var text: String

    public init(index: Int, line: Int, state: String, text: String) {
        self.index = index
        self.line = line
        self.state = state
        self.text = text
    }
}

/// Represents a block in an Org subtree snapshot (`node.get` / `emacs.focusNode` / `emacs.nodeModified`).
public struct OrgBlockNode: Identifiable, Codable, Equatable, Sendable {
    public var id: String { blockId }
    public var blockId: String
    public var nodeId: String
    public var type: String // "ink_canvas", "paragraph", "checklist", "code_block", "table"
    public var level: Int?
    public var title: String?
    public var todoState: String?
    public var tags: [String]?
    public var text: String?
    public var language: String?
    public var checklistItems: [OrgChecklistItemModel]?
    public var fileName: String?
    public var linkText: String?
    public var svgzBase64: String?
    public var etag: String?
    public var width: Int?
    public var height: Int?
    public var xRuling: Int?
    public var yRuling: Int?

    public init(
        blockId: String = UUID().uuidString,
        nodeId: String,
        type: String,
        level: Int? = nil,
        title: String? = nil,
        todoState: String? = nil,
        tags: [String]? = nil,
        text: String? = nil,
        language: String? = nil,
        checklistItems: [OrgChecklistItemModel]? = nil,
        fileName: String? = nil,
        linkText: String? = nil,
        svgzBase64: String? = nil,
        etag: String? = nil,
        width: Int? = nil,
        height: Int? = nil,
        xRuling: Int? = nil,
        yRuling: Int? = nil
    ) {
        self.blockId = blockId
        self.nodeId = nodeId
        self.type = type
        self.level = level
        self.title = title
        self.todoState = todoState
        self.tags = tags
        self.text = text
        self.language = language
        self.checklistItems = checklistItems
        self.fileName = fileName
        self.linkText = linkText
        self.svgzBase64 = svgzBase64
        self.etag = etag
        self.width = width
        self.height = height
        self.xRuling = xRuling
        self.yRuling = yRuling
    }
}

/// Snapshot of an active Org subtree from Emacs (`OrgNodeSnapshot` in Protocol v2).
public struct OrgDocumentSnapshot: Codable, Equatable, Sendable {
    public var nodeId: String
    public var etag: String
    public var filePath: String
    public var title: String
    public var level: Int
    public var todoKeyword: String?
    public var tags: [String]
    public var blocks: [OrgBlockNode]

    public init(
        nodeId: String = "",
        etag: String = "",
        filePath: String = "",
        title: String = "Untitled",
        level: Int = 1,
        todoKeyword: String? = nil,
        tags: [String] = [],
        blocks: [OrgBlockNode] = []
    ) {
        self.nodeId = nodeId
        self.etag = etag
        self.filePath = filePath
        self.title = title
        self.level = level
        self.todoKeyword = todoKeyword
        self.tags = tags
        self.blocks = blocks
    }
}

/// Conflict details returned by `ink.conflictInfo` (A3 ETag conflict resolution).
public struct SketchConflictInfo: Codable, Equatable, Sendable {
    public var nodeId: String
    public var fileName: String
    public var conflictFile: String
    public var conflictCount: Int
    public var emacsSvgzBase64: String
    public var tabletSvgzBase64: String
    public var etag: String

    public init(
        nodeId: String,
        fileName: String,
        conflictFile: String,
        conflictCount: Int,
        emacsSvgzBase64: String,
        tabletSvgzBase64: String,
        etag: String
    ) {
        self.nodeId = nodeId
        self.fileName = fileName
        self.conflictFile = conflictFile
        self.conflictCount = conflictCount
        self.emacsSvgzBase64 = emacsSvgzBase64
        self.tabletSvgzBase64 = tabletSvgzBase64
        self.etag = etag
    }
}

/// Parses JSON QR payloads (`{"v":1,"url":"ws://...","token":"..."}`), `ws://` URLs,
/// and `orgwritenotes://connect?host=<ip>&port=<port>&token=<token>` deep-link URLs.
public struct ConnectionConfig: Equatable, Codable, Sendable {
    public var host: String
    public var port: UInt16
    public var path: String
    public var token: String
    public var useTLS: Bool

    public init(
        host: String = "127.0.0.1",
        port: UInt16 = 9876,
        path: String = "/org-writenotes",
        token: String = "",
        useTLS: Bool = false
    ) {
        self.host = host
        self.port = port
        self.path = path.hasPrefix("/") ? path : "/\(path)"
        self.token = token
        self.useTLS = useTLS
    }

    public var webSocketURL: URL? {
        var comps = URLComponents()
        comps.scheme = useTLS ? "wss" : "ws"
        comps.host = host
        comps.port = Int(port)
        comps.path = path.isEmpty ? "/org-writenotes" : path
        return comps.url
    }

    public static func parse(urlOrString: String) -> ConnectionConfig? {
        let trimmed = urlOrString.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        // 1. JSON QR payload from `M-x org-writenotes-pair-qr` / `pair-tailscale`
        if trimmed.hasPrefix("{"),
           let data = trimmed.data(using: .utf8),
           let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let urlStr = obj["url"] as? String {
            let tok = (obj["token"] as? String) ?? ""
            if var parsed = parse(urlOrString: urlStr) {
                if !tok.isEmpty { parsed.token = tok }
                return parsed
            }
        }

        // 2. Deep-link `orgwritenotes://` or `org-writenotes://` or direct `ws://` / `wss://`
        if let comps = URLComponents(string: trimmed), let scheme = comps.scheme?.lowercased() {
            if scheme == "orgwritenotes" || scheme == "org-writenotes" {
                let items = comps.queryItems ?? []
                if let nestedUrl = items.first(where: { $0.name == "url" })?.value,
                   var parsed = parse(urlOrString: nestedUrl) {
                    if let tok = items.first(where: { $0.name == "token" })?.value, !tok.isEmpty {
                        parsed.token = tok
                    }
                    return parsed
                }
                let host = items.first(where: { $0.name == "host" })?.value
                    ?? comps.host.flatMap({ $0 == "connect" ? nil : $0 })
                    ?? "127.0.0.1"
                let portStr = items.first(where: { $0.name == "port" })?.value
                let port = portStr.flatMap { UInt16($0) } ?? comps.port.map { UInt16($0) } ?? 9876
                let token = items.first(where: { $0.name == "token" })?.value ?? ""
                return ConnectionConfig(host: host, port: port, token: token)
            } else if scheme == "ws" || scheme == "wss" {
                guard let host = comps.host, !host.isEmpty else { return nil }
                let port = comps.port.map { UInt16($0) } ?? (scheme == "wss" ? 443 : 9876)
                let path = comps.path.isEmpty ? "/org-writenotes" : comps.path
                let token = comps.queryItems?.first(where: { $0.name == "token" })?.value ?? ""
                return ConnectionConfig(host: host, port: port, path: path, token: token, useTLS: scheme == "wss")
            }
        }

        // 3. Fallback: "host", "host:port", or "host:port:token"
        let parts = trimmed.split(separator: ":").map(String.init)
        if parts.count == 1 {
            return ConnectionConfig(host: parts[0], port: 9876, token: "")
        } else if parts.count >= 2, let p = UInt16(parts[1]) {
            let tok = parts.count >= 3 ? parts[2] : ""
            return ConnectionConfig(host: parts[0], port: p, token: tok)
        }
        return nil
    }
}
