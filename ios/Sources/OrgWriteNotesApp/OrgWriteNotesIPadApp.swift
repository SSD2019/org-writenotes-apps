import Foundation
import OrgWriteNotesKit

#if canImport(SwiftUI)
import SwiftUI

@main
public struct OrgWriteNotesIPadApp: App {
    @StateObject private var syncClient = EmacsSyncClient()
    @State private var connectionConfig = ConnectionConfig(host: "127.0.0.1", port: 9876, token: "")
    @State private var showConnectSheet = false

    public init() {}

    public var body: some Scene {
        WindowGroup {
            IPadMainWorkspaceView(
                syncClient: syncClient,
                connectionConfig: $connectionConfig,
                showConnectSheet: $showConnectSheet
            )
            .onOpenURL { url in
                if let parsed = ConnectionConfig.parse(urlOrString: url.absoluteString) {
                    connectionConfig = parsed
                    syncClient.connect(config: parsed)
                }
            }
        }
    }
}

public struct IPadMainWorkspaceView: View {
    @ObservedObject var syncClient: EmacsSyncClient
    @Binding var connectionConfig: ConnectionConfig
    @Binding var showConnectSheet: Bool

    @State private var toolMode: WriteToolMode = .pen
    @State private var penColorArgb: UInt32 = 0xFF1E293B
    @State private var penWidth: Float = 2.8
    @State private var penTipType: WritePenTipType = .round
    @State private var stylusOnlyMode: Bool = true
    @State private var standaloneSession = WriteSessionBridge(width: 1200, height: 800, xRuling: 0, yRuling: 40)
    @State private var blockSessions: [String: WriteSessionBridge] = [:]
    @State private var loadedSvgzByKey: [String: String] = [:]
    @State private var activeSessionKey: String?
    @State private var refreshTick: Int = 0
    @State private var showRadialPalette: Bool = false
    @State private var radialPalettePosition: CGPoint = CGPoint(x: 400, y: 300)

    private let colorPresets: [(String, UInt32)] = [
        ("Ink Black", 0xFF1E293B),
        ("Royal Blue", 0xFF1D4ED8),
        ("Crimson", 0xFFB91C1C),
        ("Forest", 0xFF15803D),
        ("Purple", 0xFF6D28D9),
        ("Amber", 0xFFD97706)
    ]

    public init(
        syncClient: EmacsSyncClient,
        connectionConfig: Binding<ConnectionConfig>,
        showConnectSheet: Binding<Bool>
    ) {
        self.syncClient = syncClient
        self._connectionConfig = connectionConfig
        self._showConnectSheet = showConnectSheet
    }

    private var activeTargetSession: WriteSessionBridge {
        if let key = activeSessionKey, let s = blockSessions[key] {
            return s
        }
        if let firstInk = syncClient.snapshot.blocks.first(where: { $0.type == "ink_canvas" }),
           let s = blockSessions[sessionKey(for: firstInk)] {
            return s
        }
        return standaloneSession
    }

    private func sessionKey(for block: OrgBlockNode) -> String {
        "\(block.nodeId)::\(block.fileName ?? block.blockId)"
    }

    public var body: some View {
        NavigationSplitView {
            List {
                Section("Connection") {
                    HStack {
                        Circle()
                            .fill(syncClient.state == .connected ? Color.green : (syncClient.state == .connecting ? Color.orange : Color.red))
                            .frame(width: 10, height: 10)
                        Text(syncClient.statusMessage)
                            .font(.caption)
                    }
                    Button("Connect to Emacs…") {
                        showConnectSheet = true
                    }
                    if syncClient.offlineStore.pendingCount > 0 {
                        Text("\(syncClient.offlineStore.pendingCount) offline sketch edit(s) queued")
                            .font(.caption2)
                            .foregroundColor(.secondary)
                    }
                }

                Section("Outline") {
                    if syncClient.outlineNodes.isEmpty {
                        Text("No outline headings loaded")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(syncClient.outlineNodes) { item in
                            Button(action: { syncClient.fetchNode(nodeId: item.nodeId) }) {
                                HStack {
                                    Text(String(repeating: "  ", count: max(0, item.level - 1)) + item.title)
                                        .font(.subheadline)
                                        .foregroundColor(.primary)
                                    Spacer()
                                    if let todo = item.todoKeyword {
                                        Text(todo)
                                            .font(.caption2.bold())
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Color.blue.opacity(0.15))
                                            .cornerRadius(4)
                                    }
                                }
                            }
                        }
                    }
                }

                if !syncClient.agendaNodes.isEmpty {
                    Section("Today's Agenda") {
                        ForEach(syncClient.agendaNodes) { item in
                            Button(action: { syncClient.fetchNode(nodeId: item.nodeId) }) {
                                HStack {
                                    if let label = item.agendaLabel {
                                        Text(label)
                                            .font(.caption.monospaced())
                                            .foregroundColor(.secondary)
                                    }
                                    Text(item.title)
                                        .font(.subheadline)
                                        .foregroundColor(.primary)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("Org-WriteNotes")
        } detail: {
            ZStack {
                VStack(spacing: 0) {
                    pencilToolbar
                    Divider()
                    if syncClient.snapshot.nodeId.isEmpty {
                        #if canImport(UIKit)
                        WriteCanvasSwiftUIView(
                            session: standaloneSession,
                            toolMode: $toolMode,
                            penColorArgb: $penColorArgb,
                            penWidth: $penWidth,
                            penTipType: $penTipType,
                            stylusOnlyMode: $stylusOnlyMode,
                            onCommit: { _ in },
                            onRadialMenu: { pt in
                                radialPalettePosition = pt
                                showRadialPalette.toggle()
                            }
                        )
                        .id(refreshTick)
                        #else
                        Text("Standalone Write Session Ready (\(standaloneSession.width)x\(standaloneSession.height))")
                        #endif
                    } else {
                        ScrollView {
                            LazyVStack(alignment: .leading, spacing: 16) {
                                HStack {
                                    if let todo = syncClient.snapshot.todoKeyword {
                                        Text(todo)
                                            .font(.caption.bold())
                                            .padding(.horizontal, 8)
                                            .padding(.vertical, 4)
                                            .background(Color.blue.opacity(0.18))
                                            .cornerRadius(6)
                                    }
                                    Text(syncClient.snapshot.title)
                                        .font(.title2.bold())
                                    Spacer()
                                    Button("+ Sketch") {
                                        syncClient.insertInkBlock(nodeId: syncClient.snapshot.nodeId)
                                    }
                                    .buttonStyle(.bordered)
                                }
                                ForEach(syncClient.snapshot.blocks) { block in
                                    blockRow(for: block)
                                }
                            }
                            .padding(20)
                        }
                    }
                }

                if showRadialPalette {
                    radialMenuOverlay
                }
            }
            .sheet(isPresented: $showConnectSheet) {
                connectSheetView
            }
            .sheet(item: Binding(
                get: { syncClient.activeConflict.map { ConflictWrapper(info: $0) } },
                set: { newVal in
                    if newVal == nil { syncClient.dismissConflict() }
                }
            )) { wrapper in
                conflictResolutionSheet(wrapper.info)
            }
        }
    }

    private var pencilToolbar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 12) {
                Button(action: { showConnectSheet = true }) {
                    Circle()
                        .fill(syncClient.state == .connected ? Color.green : (syncClient.state == .connecting ? Color.orange : Color.red))
                        .frame(width: 10, height: 10)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(syncClient.state == .connected ? "Connected" : "Disconnected")

                Group {
                    Button(action: { toolMode = .pen }) {
                        Label("Pen", systemImage: "pencil.tip")
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(toolMode == .pen ? .blue : .gray)

                    Menu {
                        Button("Round Nib") { penTipType = .round; toolMode = .pen }
                        Button("Flat Calligraphy") { penTipType = .flat; toolMode = .pen }
                        Button("Chisel (Pencil Pro Roll)") { penTipType = .chisel; toolMode = .pen }
                    } label: {
                        Label("Nib", systemImage: "scribble.variable")
                    }

                    Menu {
                        Button("Stroke Eraser") { toolMode = .eraserStroke }
                        Button("Ruled Line Eraser") { toolMode = .eraserRuledLine }
                        Button("Free Segment Eraser") { toolMode = .eraserFreeSegment }
                    } label: {
                        Label("Eraser", systemImage: "eraser")
                    }

                    Menu {
                        Button("Lasso Select") { toolMode = .selectLasso }
                        Button("Rectangle Select") { toolMode = .selectRect }
                        Button("Ruled Line Select") { toolMode = .selectRuled }
                    } label: {
                        Label("Select", systemImage: "lasso")
                    }

                    Menu {
                        Button("Vertical Space") { toolMode = .insertSpaceVertical }
                        Button("Horizontal Space") { toolMode = .insertSpaceHorizontal }
                        Button("Ruled Space (Word Reflow)") { toolMode = .insertSpaceRuled }
                    } label: {
                        Label("Space", systemImage: "arrow.up.and.down.text.horizontal")
                    }
                }

                Divider().frame(height: 24)

                ForEach(colorPresets, id: \.0) { name, argb in
                    Button(action: {
                        penColorArgb = argb
                        toolMode = .pen
                    }) {
                        Text(name)
                            .font(.caption)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(penColorArgb == argb ? Color.accentColor.opacity(0.2) : Color.clear)
                            .cornerRadius(6)
                    }
                }

                Divider().frame(height: 24)

                Button(action: {
                    let target = activeTargetSession
                    if target.undo() {
                        refreshTick += 1
                    }
                }) {
                    Image(systemName: "arrow.uturn.backward")
                }
                Button(action: {
                    let target = activeTargetSession
                    if target.redo() {
                        refreshTick += 1
                    }
                }) {
                    Image(systemName: "arrow.uturn.forward")
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
        }
    }

    @ViewBuilder
    private func blockRow(for block: OrgBlockNode) -> some View {
        switch block.type {
        case "heading":
            Text(block.title ?? "")
                .font(block.level == 1 ? .title : (block.level == 2 ? .title2 : .headline))
                .padding(.top, 8)
        case "checklist":
            VStack(alignment: .leading, spacing: 8) {
                ForEach(block.checklistItems ?? []) { item in
                    Button(action: {
                        syncClient.toggleCheckbox(nodeId: block.nodeId, item: item)
                    }) {
                        HStack(spacing: 8) {
                            Image(systemName: item.state == "checked" ? "checkmark.square.fill" : "square")
                                .foregroundColor(item.state == "checked" ? .accentColor : .secondary)
                            Text(item.text)
                                .strikethrough(item.state == "checked")
                                .foregroundColor(.primary)
                        }
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(12)
            .background(Color.secondary.opacity(0.08))
            .cornerRadius(8)
        case "code_block":
            VStack(alignment: .leading, spacing: 6) {
                if let lang = block.language, !lang.isEmpty {
                    Text(lang.uppercased())
                        .font(.caption2.monospaced().bold())
                        .foregroundColor(.secondary)
                }
                Text(block.text ?? "")
                    .font(.system(.callout, design: .monospaced))
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(12)
            .background(Color.secondary.opacity(0.1))
            .cornerRadius(8)
        case "ink_canvas":
            let key = sessionKey(for: block)
            let blockSession = cachedOrCreatedSession(for: block, key: key)
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Label(block.fileName ?? "sketch.svgz", systemImage: "pencil.and.outline")
                        .font(.caption.monospaced())
                        .foregroundColor(.secondary)
                    Spacer()
                }
                #if canImport(UIKit)
                WriteCanvasSwiftUIView(
                    session: blockSession,
                    toolMode: $toolMode,
                    penColorArgb: $penColorArgb,
                    penWidth: $penWidth,
                    penTipType: $penTipType,
                    stylusOnlyMode: $stylusOnlyMode,
                    onCommit: { svgzData in
                        activeSessionKey = key
                        let latestBlock = syncClient.snapshot.blocks.first(where: { $0.fileName == block.fileName }) ?? block
                        syncClient.commitInk(
                            nodeId: latestBlock.nodeId,
                            fileName: latestBlock.fileName ?? "sketch.svgz",
                            svgzData: svgzData,
                            baseEtag: latestBlock.etag,
                            width: blockSession.width,
                            height: blockSession.height
                        )
                    },
                    onRadialMenu: { pt in
                        activeSessionKey = key
                        radialPalettePosition = pt
                        showRadialPalette.toggle()
                    }
                )
                .id("\(key):\(refreshTick)")
                .frame(height: CGFloat(block.height ?? 420))
                .cornerRadius(10)
                .overlay(RoundedRectangle(cornerRadius: 10).stroke(Color.secondary.opacity(0.25), lineWidth: 1))
                #endif
            }
        default:
            Text(block.text ?? "")
                .font(.body)
        }
    }

    private func cachedOrCreatedSession(for block: OrgBlockNode, key: String) -> WriteSessionBridge {
        if let existing = blockSessions[key] {
            if let b64 = block.svgzBase64, !b64.isEmpty, loadedSvgzByKey[key] != b64,
               let data = Data(base64Encoded: b64) {
                _ = existing.loadSvgzData(data)
                DispatchQueue.main.async {
                    self.loadedSvgzByKey[key] = b64
                }
            }
            return existing
        }
        let created = WriteSessionBridge(
            width: block.width ?? 1200,
            height: block.height ?? 600,
            xRuling: block.xRuling ?? 0,
            yRuling: block.yRuling ?? 40
        )
        if let b64 = block.svgzBase64, let data = Data(base64Encoded: b64) {
            _ = created.loadSvgzData(data)
        }
        DispatchQueue.main.async {
            if self.blockSessions[key] == nil {
                self.blockSessions[key] = created
                if let b64 = block.svgzBase64 {
                    self.loadedSvgzByKey[key] = b64
                }
            }
        }
        return created
    }

    private var radialMenuOverlay: some View {
        VStack(spacing: 10) {
            Text("Apple Pencil Quick Palette")
                .font(.caption.bold())
            HStack(spacing: 12) {
                Button("Pen") { toolMode = .pen; showRadialPalette = false }
                Button("Chisel") { penTipType = .chisel; toolMode = .pen; showRadialPalette = false }
                Button("Eraser") { toolMode = .eraserStroke; showRadialPalette = false }
                Button("Lasso") { toolMode = .selectLasso; showRadialPalette = false }
                Button("Space") { toolMode = .insertSpaceRuled; showRadialPalette = false }
            }
            .buttonStyle(.bordered)
        }
        .padding(14)
        .background(.regularMaterial)
        .cornerRadius(14)
        .shadow(radius: 8)
        .position(radialPalettePosition)
    }

    private var connectSheetView: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("Connect iPad to Emacs")
                .font(.title2.bold())
            Text("Connect over Wi-Fi / Tailscale LAN IP or scan the pairing QR from `M-x org-writenotes-connect-ipad`.")
                .font(.caption)
                .foregroundColor(.secondary)

            TextField("Host or QR JSON (e.g. 192.168.1.50)", text: $connectionConfig.host)
                .textFieldStyle(.roundedBorder)
            TextField("Token (from M-x org-writenotes-connect-ipad)", text: $connectionConfig.token)
                .textFieldStyle(.roundedBorder)

            HStack {
                Button("Cancel") { showConnectSheet = false }
                Spacer()
                Button("Connect") {
                    if let parsed = ConnectionConfig.parse(urlOrString: connectionConfig.host) {
                        var effective = parsed
                        if effective.token.isEmpty { effective.token = connectionConfig.token }
                        connectionConfig = effective
                    }
                    syncClient.connect(config: connectionConfig)
                    showConnectSheet = false
                }
                .buttonStyle(.borderedProminent)
            }
        }
        .padding(24)
        .frame(minWidth: 380)
    }

    private func conflictResolutionSheet(_ info: SketchConflictInfo) -> some View {
        VStack(spacing: 16) {
            Text("Sketch Sync Conflict: \(info.fileName)")
                .font(.headline)
            Text("Both Emacs and this iPad modified \(info.fileName). Choose which version to keep:")
                .font(.subheadline)
                .foregroundColor(.secondary)
            HStack(spacing: 16) {
                Button("Keep Emacs Version") {
                    syncClient.resolveConflict(
                        nodeId: info.nodeId,
                        fileName: info.fileName,
                        conflictFile: info.conflictFile,
                        choice: "emacs"
                    )
                }
                .buttonStyle(.bordered)

                Button("Keep iPad Version") {
                    syncClient.resolveConflict(
                        nodeId: info.nodeId,
                        fileName: info.fileName,
                        conflictFile: info.conflictFile,
                        choice: "tablet"
                    )
                }
                .buttonStyle(.borderedProminent)

                Button("Later") {
                    syncClient.dismissConflict()
                }
                .buttonStyle(.plain)
            }
        }
        .padding(24)
    }
}

private struct ConflictWrapper: Identifiable {
    let info: SketchConflictInfo
    var id: String { "\(info.nodeId):\(info.fileName):\(info.conflictFile)" }
}
#else
@main
public struct OrgWriteNotesIPadApp {
    public static func main() {
        let session = WriteSessionBridge(width: 1080, height: 540, xRuling: 0, yRuling: 40)
        print("Org-WriteNotes iPadOS Engine CLI initialized: \(session.width)x\(session.height)")
    }
}
#endif
