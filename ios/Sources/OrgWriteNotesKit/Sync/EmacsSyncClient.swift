import Foundation

/// RFC 6455 WebSocket + JSON-RPC 2.0 client communicating with `org-writenotes` in GNU Emacs.
/// Uses `URLSessionWebSocketTask` (automatic HTTP 101 upgrade + client frame masking) and Protocol v2.
public final class EmacsSyncClient: ObservableObject, @unchecked Sendable {
    public enum ConnectionState: String, Equatable, Sendable {
        case disconnected
        case connecting
        case connected
        case error
    }

    @Published public private(set) var state: ConnectionState = .disconnected
    @Published public private(set) var snapshot: OrgDocumentSnapshot = OrgDocumentSnapshot()
    @Published public private(set) var outlineNodes: [OrgNodeSummaryItem] = []
    @Published public private(set) var agendaNodes: [OrgNodeSummaryItem] = []
    @Published public private(set) var serverCapabilities: [String] = []
    @Published public private(set) var activeConflict: SketchConflictInfo?
    @Published public private(set) var statusMessage: String = "Disconnected"

    public let offlineStore: OfflineSyncStore
    private var nextRequestId: Int = 1
    private let lock = NSLock()
    private var sessionEstablished: Bool = false
    private var pendingCallbacks: [Int: (Result<[String: Any], Error>) -> Void] = [:]
    private var knownEtags: [String: String] = [:]
    private var webSocketTask: URLSessionWebSocketTask?
    private let urlSession: URLSession = URLSession(configuration: .default)

    public init(offlineStore: OfflineSyncStore = OfflineSyncStore()) {
        self.offlineStore = offlineStore
        if let cached = offlineStore.loadSnapshot() {
            self.snapshot = cached
            for blk in cached.blocks {
                if let f = blk.fileName, let e = blk.etag, !e.isEmpty {
                    knownEtags[f] = e
                }
            }
        }
    }

    // MARK: - JSON-RPC 2.0 Codec (Testable across all platforms)

    public func encodeRpcRequestText(id: Int, method: String, params: [String: Any]) -> String {
        let payload: [String: Any] = [
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: payload, options: []),
              let text = String(data: data, encoding: .utf8) else {
            return ""
        }
        return text
    }

    public func processIncomingMessage(_ text: String) {
        guard let data = text.data(using: .utf8),
              !data.isEmpty,
              let json = try? JSONSerialization.jsonObject(with: data, options: []) as? [String: Any] else {
            return
        }

        // Response to a client request
        if let id = json["id"] as? Int {
            lock.lock()
            let cb = pendingCallbacks.removeValue(forKey: id)
            lock.unlock()

            if let errObj = json["error"] as? [String: Any] {
                let code = (errObj["code"] as? Int) ?? -1
                let msg = (errObj["message"] as? String) ?? "RPC Error"
                cb?(.failure(NSError(domain: "OrgWriteNotesRPC", code: code, userInfo: [NSLocalizedDescriptionKey: msg])))
            } else if let result = json["result"] as? [String: Any] {
                cb?(.success(result))
            } else {
                cb?(.success([:]))
            }
            return
        }

        // Server-initiated notification
        if let method = json["method"] as? String,
           let params = json["params"] as? [String: Any] {
            handleServerNotification(method: method, params: params)
        }
    }

    private func handleServerNotification(method: String, params: [String: Any]) {
        switch method {
        case "emacs.focusNode", "emacs.nodeModified":
            if let snap = Self.parseSnapshot(from: params) {
                applyParsedSnapshot(snap)
            }
        case "emacs.zoomInkBlock":
            if let snapDict = params["snapshot"] as? [String: Any],
               let snap = Self.parseSnapshot(from: snapDict) {
                applyParsedSnapshot(snap)
            }
        default:
            break
        }
    }

    private func applyParsedSnapshot(_ snap: OrgDocumentSnapshot) {
        lock.lock()
        for blk in snap.blocks {
            if let f = blk.fileName, let e = blk.etag, !e.isEmpty {
                knownEtags[f] = e
            }
        }
        lock.unlock()
        offlineStore.saveSnapshot(snap)
        DispatchQueue.main.async {
            self.snapshot = snap
        }
    }

    public static func parseNodeSummaries(from dict: [String: Any]) -> [OrgNodeSummaryItem] {
        let rawNodes = (dict["nodes"] as? [[String: Any]]) ?? []
        var items: [OrgNodeSummaryItem] = []
        items.reserveCapacity(rawNodes.count)
        for n in rawNodes {
            guard let nodeId = n["nodeId"] as? String, !nodeId.isEmpty else { continue }
            items.append(OrgNodeSummaryItem(
                nodeId: nodeId,
                filePath: (n["filePath"] as? String) ?? "",
                title: (n["title"] as? String) ?? "Untitled",
                level: (n["level"] as? Int) ?? 1,
                todoKeyword: (n["todoKeyword"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 },
                priority: (n["priority"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 },
                tags: (n["tags"] as? [String]) ?? [],
                scheduled: (n["scheduled"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 },
                deadline: (n["deadline"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 },
                agendaLabel: (n["agendaLabel"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 },
                sketchCount: (n["sketchCount"] as? Int) ?? 0
            ))
        }
        return items
    }

    public static func parseSnapshot(from dict: [String: Any]) -> OrgDocumentSnapshot? {
        let nodeId = (dict["nodeId"] as? String) ?? ""
        guard !nodeId.isEmpty else { return nil }
        let etag = (dict["etag"] as? String) ?? ""
        let filePath = (dict["filePath"] as? String) ?? ""
        let header = (dict["header"] as? [String: Any]) ?? [:]
        let title = (header["title"] as? String)
            ?? (dict["title"] as? String)
            ?? "Untitled"
        let level = (header["level"] as? Int) ?? 1
        let todo = (header["todoKeyword"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 }
        let tags = (header["tags"] as? [String]) ?? []

        let rawBlocks = (dict["blocks"] as? [[String: Any]]) ?? []
        var blocks: [OrgBlockNode] = []
        blocks.reserveCapacity(rawBlocks.count)
        for (idx, b) in rawBlocks.enumerated() {
            let blockId = (b["blockId"] as? String) ?? "blk-\(idx)"
            let rawType = (b["type"] as? String) ?? "paragraph"
            let normalizedType = (rawType == "ink") ? "ink_canvas" : rawType
            let checklistItems: [OrgChecklistItemModel]? = (b["items"] as? [[String: Any]])?.enumerated().map { i, item in
                OrgChecklistItemModel(
                    index: (item["index"] as? Int) ?? i,
                    line: (item["line"] as? Int) ?? 0,
                    state: (item["state"] as? String) ?? "unchecked",
                    text: (item["text"] as? String) ?? ""
                )
            }
            blocks.append(OrgBlockNode(
                blockId: blockId,
                nodeId: nodeId,
                type: normalizedType,
                level: b["level"] as? Int,
                title: b["title"] as? String,
                todoState: b["todoState"] as? String,
                tags: b["tags"] as? [String],
                text: b["text"] as? String,
                language: b["language"] as? String,
                checklistItems: checklistItems,
                fileName: b["fileName"] as? String,
                linkText: b["linkText"] as? String,
                svgzBase64: (b["svgzBase64"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 },
                etag: (b["etag"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 },
                width: b["width"] as? Int,
                height: b["height"] as? Int,
                xRuling: b["xRuling"] as? Int,
                yRuling: b["yRuling"] as? Int
            ))
        }
        return OrgDocumentSnapshot(
            nodeId: nodeId,
            etag: etag,
            filePath: filePath,
            title: title,
            level: level,
            todoKeyword: todo,
            tags: tags,
            blocks: blocks
        )
    }

    // MARK: - WebSocket Lifecycle

    public func connect(config: ConnectionConfig) {
        disconnect()
        guard let wsURL = config.webSocketURL else {
            DispatchQueue.main.async {
                self.state = .error
                self.statusMessage = "Invalid WebSocket URL"
            }
            return
        }

        DispatchQueue.main.async {
            self.state = .connecting
            self.statusMessage = "Connecting to \(config.host):\(config.port)…"
        }

        var request = URLRequest(url: wsURL)
        request.timeoutInterval = 10
        let task = urlSession.webSocketTask(with: request)
        lock.lock()
        self.webSocketTask = task
        self.sessionEstablished = false
        lock.unlock()

        task.resume()
        receiveNextMessage(on: task)
        sendHello(token: config.token, host: config.host, port: config.port)
    }

    public func disconnect() {
        lock.lock()
        let task = webSocketTask
        webSocketTask = nil
        sessionEstablished = false
        let callbacks = pendingCallbacks.values
        pendingCallbacks.removeAll()
        lock.unlock()

        task?.cancel(with: .goingAway, reason: nil)
        let cancelErr = NSError(domain: "OrgWriteNotesRPC", code: -32000, userInfo: [NSLocalizedDescriptionKey: "Disconnected"])
        for cb in callbacks {
            cb(.failure(cancelErr))
        }
        DispatchQueue.main.async {
            self.state = .disconnected
            self.statusMessage = "Disconnected"
        }
    }

    private func receiveNextMessage(on task: URLSessionWebSocketTask) {
        task.receive { [weak self] result in
            guard let self = self else { return }
            self.lock.lock()
            let isCurrent = (self.webSocketTask === task)
            self.lock.unlock()
            guard isCurrent else { return }

            switch result {
            case .success(let message):
                switch message {
                case .string(let text):
                    self.processIncomingMessage(text)
                case .data(let data):
                    if let text = String(data: data, encoding: .utf8) {
                        self.processIncomingMessage(text)
                    }
                @unknown default:
                    break
                }
                self.receiveNextMessage(on: task)
            case .failure(let err):
                self.lock.lock()
                self.sessionEstablished = false
                self.webSocketTask = nil
                let callbacks = self.pendingCallbacks.values
                self.pendingCallbacks.removeAll()
                self.lock.unlock()
                for cb in callbacks {
                    cb(.failure(err))
                }
                DispatchQueue.main.async {
                    self.state = .error
                    self.statusMessage = "Connection failed: \(err.localizedDescription)"
                }
            }
        }
    }

    // MARK: - Protocol v2 RPC Methods

    public func call(
        method: String,
        params: [String: Any],
        completion: ((Result<[String: Any], Error>) -> Void)? = nil
    ) {
        lock.lock()
        let id = nextRequestId
        nextRequestId += 1
        let task = webSocketTask
        if let completion = completion {
            pendingCallbacks[id] = completion
        }
        lock.unlock()

        guard let task = task else {
            lock.lock()
            let cb = pendingCallbacks.removeValue(forKey: id)
            lock.unlock()
            cb?(.failure(NSError(domain: "OrgWriteNotesRPC", code: -32000, userInfo: [NSLocalizedDescriptionKey: "Not connected"])))
            return
        }

        let text = encodeRpcRequestText(id: id, method: method, params: params)
        task.send(.string(text)) { [weak self] err in
            guard let err = err, let self = self else { return }
            self.lock.lock()
            let cb = self.pendingCallbacks.removeValue(forKey: id)
            self.lock.unlock()
            cb?(.failure(err))
        }
    }

    private func sendHello(token: String, host: String, port: UInt16) {
        var params: [String: Any] = [
            "clientName": "iPad",
            "version": "0.2.0",
            "protocolVersion": 2
        ]
        if !token.isEmpty {
            params["token"] = token
        }
        call(method: "session.hello", params: params) { [weak self] result in
            guard let self = self else { return }
            switch result {
            case .success(let res):
                self.lock.lock()
                self.sessionEstablished = true
                self.lock.unlock()
                let caps = (res["capabilities"] as? [String]) ?? []
                let activeNodeId = (res["activeNodeId"] as? String).flatMap { $0 == "null" || $0.isEmpty ? nil : $0 }
                DispatchQueue.main.async {
                    self.state = .connected
                    self.statusMessage = "Connected to \(host):\(port)"
                    self.serverCapabilities = caps
                }
                self.flushOfflineQueue {
                    self.refreshOutline()
                    self.refreshAgenda()
                    if let activeNodeId = activeNodeId {
                        self.fetchNode(nodeId: activeNodeId)
                    }
                }
            case .failure(let err):
                self.disconnect()
                DispatchQueue.main.async {
                    self.state = .error
                    self.statusMessage = "Handshake failed: \(err.localizedDescription)"
                }
            }
        }
    }

    public func refreshOutline() {
        call(method: "node.list", params: ["filter": "buffer_outline", "query": ""]) { [weak self] result in
            guard let self = self, case .success(let res) = result else { return }
            let items = Self.parseNodeSummaries(from: res)
            DispatchQueue.main.async {
                self.outlineNodes = items
            }
        }
    }

    public func refreshAgenda() {
        call(method: "node.list", params: ["filter": "agenda", "query": ""]) { [weak self] result in
            guard let self = self, case .success(let res) = result else { return }
            let items = Self.parseNodeSummaries(from: res)
            DispatchQueue.main.async {
                self.agendaNodes = items
            }
        }
    }

    public func fetchNode(nodeId: String) {
        guard !nodeId.isEmpty else { return }
        call(method: "node.get", params: ["nodeId": nodeId]) { [weak self] result in
            guard let self = self, case .success(let res) = result,
                  let snap = Self.parseSnapshot(from: res) else { return }
            self.applyParsedSnapshot(snap)
        }
    }

    public func toggleCheckbox(nodeId: String, item: OrgChecklistItemModel) {
        let nextState = (item.state == "checked") ? "unchecked" : "checked"
        call(
            method: "node.toggleCheckbox",
            params: [
                "nodeId": nodeId,
                "line": item.line,
                "itemIndex": item.index,
                "state": nextState
            ]
        ) { [weak self] result in
            guard let self = self, case .success(let res) = result,
                  let snap = Self.parseSnapshot(from: res) else { return }
            self.applyParsedSnapshot(snap)
        }
    }

    public func insertInkBlock(nodeId: String, width: Int = 1200, height: Int = 600) {
        guard !nodeId.isEmpty else { return }
        call(
            method: "node.insertInkBlock",
            params: [
                "nodeId": nodeId,
                "width": width,
                "height": height,
                "xRuling": 0,
                "yRuling": 40
            ]
        ) { [weak self] result in
            guard let self = self, case .success(let res) = result else { return }
            if let snap = Self.parseSnapshot(from: res) {
                self.applyParsedSnapshot(snap)
            } else {
                self.fetchNode(nodeId: nodeId)
            }
        }
    }

    public func sendStrokeDelta(
        nodeId: String,
        fileName: String,
        pathXml: String,
        canvasWidth: Int,
        canvasHeight: Int
    ) {
        lock.lock()
        let ready = sessionEstablished
        lock.unlock()
        guard ready, !pathXml.isEmpty else { return }
        call(
            method: "ink.delta",
            params: [
                "nodeId": nodeId,
                "fileName": fileName,
                "op": "stroke_add",
                "pathXml": pathXml,
                "canvasWidth": canvasWidth,
                "canvasHeight": canvasHeight
            ]
        )
    }

    public func commitInk(
        nodeId: String,
        fileName: String,
        svgzData: Data,
        baseEtag: String?,
        width: Int,
        height: Int
    ) {
        let b64 = svgzData.base64EncodedString()
        lock.lock()
        let effectiveEtag = baseEtag ?? knownEtags[fileName]
        let ready = sessionEstablished && webSocketTask != nil
        lock.unlock()

        let pendingItem = PendingInkCommit(
            nodeId: nodeId,
            fileName: fileName,
            svgzBase64: b64,
            baseEtag: effectiveEtag,
            width: width,
            height: height
        )
        // Always persist durably first; remove only when server ACKs!
        offlineStore.enqueueCommit(pendingItem)
        guard ready else { return }

        sendCommitItem(pendingItem, completion: nil)
    }

    private func sendCommitItem(_ item: PendingInkCommit, completion: (() -> Void)?) {
        var params: [String: Any] = [
            "nodeId": item.nodeId,
            "fileName": item.fileName,
            "svgzBase64": item.svgzBase64,
            "width": item.width,
            "height": item.height
        ]
        if let baseEtag = item.baseEtag, !baseEtag.isEmpty {
            params["baseEtag"] = baseEtag
        }
        call(method: "ink.commit", params: params) { [weak self] result in
            guard let self = self else {
                completion?()
                return
            }
            if case .success(let res) = result {
                self.offlineStore.acknowledgeCommit(
                    nodeId: item.nodeId,
                    fileName: item.fileName,
                    upToTimestamp: item.timestamp
                )
                if let newEtag = res["etag"] as? String, !newEtag.isEmpty, newEtag != "null" {
                    self.lock.lock()
                    self.knownEtags[item.fileName] = newEtag
                    self.lock.unlock()
                }
                if let conflict = res["conflict"] as? Bool, conflict {
                    self.fetchConflictInfo(nodeId: item.nodeId, fileName: item.fileName)
                }
            }
            completion?()
        }
    }

    public func fetchConflictInfo(nodeId: String, fileName: String) {
        call(method: "ink.conflictInfo", params: ["nodeId": nodeId, "fileName": fileName]) { [weak self] result in
            guard let self = self, case .success(let res) = result else { return }
            let info = SketchConflictInfo(
                nodeId: nodeId,
                fileName: (res["fileName"] as? String) ?? fileName,
                conflictFile: (res["conflictFile"] as? String) ?? "",
                conflictCount: (res["conflictCount"] as? Int) ?? 1,
                emacsSvgzBase64: (res["emacsSvgzBase64"] as? String) ?? "",
                tabletSvgzBase64: (res["tabletSvgzBase64"] as? String) ?? "",
                etag: (res["etag"] as? String) ?? ""
            )
            DispatchQueue.main.async {
                self.activeConflict = info
            }
        }
    }

    public func resolveConflict(
        nodeId: String,
        fileName: String,
        conflictFile: String = "",
        choice: String,
        mergedSvgzBase64: String? = nil
    ) {
        var params: [String: Any] = [
            "nodeId": nodeId,
            "fileName": fileName,
            "choice": choice
        ]
        if !conflictFile.isEmpty {
            params["conflictFile"] = conflictFile
        }
        if let merged = mergedSvgzBase64 {
            params["svgzBase64"] = merged
        }
        call(method: "ink.resolveConflict", params: params) { [weak self] result in
            guard let self = self else { return }
            if case .success(let res) = result,
               let newEtag = res["etag"] as? String, !newEtag.isEmpty {
                self.lock.lock()
                self.knownEtags[fileName] = newEtag
                self.lock.unlock()
            }
            DispatchQueue.main.async {
                self.activeConflict = nil
            }
            self.fetchNode(nodeId: nodeId)
        }
    }

    public func dismissConflict() {
        DispatchQueue.main.async {
            self.activeConflict = nil
        }
    }

    /// Sequentially replays queued offline commits, deleting each item only after server ACK.
    public func flushOfflineQueue(completion: (() -> Void)? = nil) {
        let pending = offlineStore.peekCommits()
        guard !pending.isEmpty else {
            completion?()
            return
        }
        func sendNext(_ index: Int) {
            guard index < pending.count else {
                completion?()
                return
            }
            lock.lock()
            let connected = sessionEstablished && webSocketTask != nil
            lock.unlock()
            guard connected else {
                completion?()
                return
            }
            sendCommitItem(pending[index]) {
                sendNext(index + 1)
            }
        }
        sendNext(0)
    }
}
