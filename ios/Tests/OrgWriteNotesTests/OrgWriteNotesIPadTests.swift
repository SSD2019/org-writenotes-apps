import XCTest
@testable import OrgWriteNotesKit

final class OrgWriteNotesIPadTests: XCTestCase {

    func testWriteSessionBridgeStrokeAndSvgzRoundtrip() {
        let session = WriteSessionBridge(width: 800, height: 480, xRuling: 0, yRuling: 40)
        XCTAssertEqual(session.width, 800)
        XCTAssertEqual(session.height, 480)
        XCTAssertEqual(session.strokeCount, 0)

        // Configure Chisel Nib with Apple Pencil Pro roll angle
        session.setPen(
            colorArgb: 0xFF1D4ED8,
            strokeWidth: 3.4,
            pressureSensitive: true,
            tipType: .chisel,
            snapToGrid: false,
            lineDrawing: false,
            chiselAngle: 62.0
        )

        session.beginStroke(PencilSample(x: 100, y: 120, pressure: 0.45, tiltX: 0.21, tiltY: -0.14, rollAngleDeg: 62, timestampMs: 0))
        session.moveStrokeBatch([
            PencilSample(x: 140, y: 135, pressure: 0.65, tiltX: 0.24, tiltY: -0.16, rollAngleDeg: 63, timestampMs: 4),
            PencilSample(x: 180, y: 150, pressure: 0.80, tiltX: 0.26, tiltY: -0.17, rollAngleDeg: 64, timestampMs: 8),
            PencilSample(x: 220, y: 165, pressure: 0.60, tiltX: 0.23, tiltY: -0.14, rollAngleDeg: 64, timestampMs: 12)
        ])
        let endInfo = session.endStroke()
        XCTAssertGreaterThan(endInfo.dirtyRect.width, 0)
        XCTAssertEqual(session.strokeCount, 1)
        XCTAssertTrue(session.canUndo)

        // Verify cancelStroke discards an in-flight stroke cleanly
        session.beginStroke(PencilSample(x: 300, y: 200, pressure: 0.5, tiltX: 0, tiltY: 0, rollAngleDeg: 0, timestampMs: 20))
        session.cancelStroke()
        XCTAssertEqual(session.strokeCount, 1)

        // Export .svgz and reload in a second session
        let svgz = session.exportSvgzData()
        XCTAssertGreaterThan(svgz.count, 32)
        XCTAssertEqual(svgz[0], 0x1F)
        XCTAssertEqual(svgz[1], 0x8B)

        let session2 = WriteSessionBridge(width: 400, height: 300)
        XCTAssertTrue(session2.loadSvgzData(svgz))
        XCTAssertEqual(session2.strokeCount, 1)
        XCTAssertTrue(session2.renderFullPage())
    }

    func testApplePencilPhysicsTiltPressureAndRoll() {
        // Perpendicular pencil (altitude = pi/2) -> 0 tilt
        let zeroTilt = ApplePencilPhysics.computeTiltDegrees(altitudeRad: .pi / 2.0, azimuthDx: 1.0, azimuthDy: 0.0)
        XCTAssertEqual(zeroTilt.tiltX, 0.0, accuracy: 0.01)
        XCTAssertEqual(zeroTilt.tiltY, 0.0, accuracy: 0.01)

        // 45-degree altitude along +X -> +45 deg tiltX and +pi/4 rad tiltX
        let tilt45 = ApplePencilPhysics.computeTiltDegrees(altitudeRad: .pi / 4.0, azimuthDx: 1.0, azimuthDy: 0.0)
        XCTAssertEqual(tilt45.tiltX, 45.0, accuracy: 0.05)
        let tiltRad45 = ApplePencilPhysics.computeTiltRadians(altitudeRad: .pi / 4.0, azimuthDx: 1.0, azimuthDy: 0.0)
        XCTAssertEqual(tiltRad45.tiltX, Float.pi / 4.0, accuracy: 0.01)

        // Pressure normalization (Pencil 2nd Gen / Pro vs USB-C fallback)
        XCTAssertEqual(ApplePencilPhysics.normalizePressure(force: 0.0, maxForce: 0.0), 0.55, accuracy: 0.01)
        XCTAssertEqual(ApplePencilPhysics.normalizePressure(force: 3.25, maxForce: 5.0), 1.0, accuracy: 0.01)

        // Apple Pencil Pro barrel roll normalization to [0, 180)
        let rollDeg = ApplePencilPhysics.normalizeRollAngleDegrees(rollRadians: -.pi / 4.0)
        XCTAssertEqual(rollDeg, 135.0, accuracy: 0.05)
    }

    func testApplePencilDoubleTapAndSqueezeStateMachine() {
        let machine = ApplePencilToolStateMachine(initialTool: .pen)
        XCTAssertEqual(machine.currentTool, .pen)

        // Double-tap toggles pen <-> eraser
        XCTAssertEqual(machine.handleShortcut(.togglePenEraser), .eraserStroke)
        XCTAssertEqual(machine.handleShortcut(.togglePenEraser), .pen)

        // Apple Pencil Pro Squeeze toggles radial menu at hover pose
        _ = machine.handleShortcut(.showRadialMenu(at: CGPoint(x: 320, y: 240)))
        XCTAssertTrue(machine.isRadialMenuVisible)
        XCTAssertEqual(machine.radialMenuAnchor, CGPoint(x: 320, y: 240))
    }

    func testConnectionConfigProtocolV2AndAckGatedOfflineQueue() throws {
        let cfg = ConnectionConfig.parse(urlOrString: "orgwritenotes://connect?host=100.64.1.12&port=9876&token=abc123xyz")
        XCTAssertEqual(cfg?.host, "100.64.1.12")
        XCTAssertEqual(cfg?.port, 9876)
        XCTAssertEqual(cfg?.token, "abc123xyz")
        XCTAssertEqual(cfg?.webSocketURL?.absoluteString, "ws://100.64.1.12:9876/org-writenotes")

        // Also parse JSON QR payloads emitted by Emacs M-x org-writenotes-pair-qr
        let qrCfg = ConnectionConfig.parse(urlOrString: #"{"v":1,"url":"ws://192.168.1.42:9876/org-writenotes","token":"qr-tok-99"}"#)
        XCTAssertEqual(qrCfg?.host, "192.168.1.42")
        XCTAssertEqual(qrCfg?.port, 9876)
        XCTAssertEqual(qrCfg?.token, "qr-tok-99")

        // Verify Protocol v2 OrgNodeSnapshot parsing (header + ink_canvas + checklist + paragraphs with distinct IDs)
        let snapDict: [String: Any] = [
            "nodeId": "file:/tmp/notes.org::id:abc-123",
            "etag": "etag-1",
            "filePath": "/tmp/notes.org",
            "header": ["level": 2, "todoKeyword": "TODO", "title": "Architecture", "tags": ["design"]],
            "blocks": [
                ["blockId": "blk-1", "type": "paragraph", "text": "First paragraph"],
                ["blockId": "blk-2", "type": "paragraph", "text": "Second paragraph"],
                ["blockId": "blk-3", "type": "checklist", "items": [["index": 0, "line": 12, "state": "checked", "text": "Ship WebSocket"]]],
                ["blockId": "blk-4", "type": "ink_canvas", "fileName": "diag.svgz", "width": 1200, "height": 600, "etag": "e-diag"]
            ]
        ]
        let parsedSnap = EmacsSyncClient.parseSnapshot(from: snapDict)
        XCTAssertEqual(parsedSnap?.title, "Architecture")
        XCTAssertEqual(parsedSnap?.blocks.count, 4)
        XCTAssertNotEqual(parsedSnap?.blocks[0].id, parsedSnap?.blocks[1].id)
        XCTAssertEqual(parsedSnap?.blocks[3].type, "ink_canvas")

        let tmpDir = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("wn-ios-test-\(UUID().uuidString)")
        let store = OfflineSyncStore(customDirectory: tmpDir)
        store.enqueueCommit(PendingInkCommit(
            nodeId: "node-1",
            fileName: "sketch1.svgz",
            svgzBase64: "H4sIAAAAAAAAA==",
            baseEtag: "etag-old",
            width: 1080,
            height: 420,
            timestamp: 100.0
        ))
        // Coalesce second commit to same sketch, preserving original baseEtag
        store.enqueueCommit(PendingInkCommit(
            nodeId: "node-1",
            fileName: "sketch1.svgz",
            svgzBase64: "H4sIBBBBBBBBB==",
            baseEtag: nil,
            width: 1080,
            height: 500,
            timestamp: 105.0
        ))
        XCTAssertEqual(store.pendingCount, 1)
        let peeked = store.peekCommits()
        XCTAssertEqual(peeked.count, 1)
        XCTAssertEqual(store.pendingCount, 1, "peekCommits must keep items durable until server ACK")
        XCTAssertEqual(peeked[0].svgzBase64, "H4sIBBBBBBBBB==")
        XCTAssertEqual(peeked[0].baseEtag, "etag-old")
        store.acknowledgeCommit(nodeId: "node-1", fileName: "sketch1.svgz", upToTimestamp: 105.0)
        XCTAssertEqual(store.pendingCount, 0)
    }
}
