#include "eink_fb.h"
#include "scribe_app.h"
#include "scribe_input.h"
#include "ws_protocol.h"
#include "write_bridge_c_api.h"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

using namespace orgwritenotes::kindle;

namespace {

#define ASSERT_TRUE(cond, msg)                                                        \
    do {                                                                              \
        if (!(cond)) {                                                                \
            std::fprintf(stderr, "FAIL [%s:%d]: %s\n", __FILE__, __LINE__, (msg));    \
            std::exit(1);                                                             \
        }                                                                             \
    } while (0)

void testGoldenProtocolFixture(const std::string& fixturePath) {
    GoldenFixtureData golden{};
    ASSERT_TRUE(parseGoldenFixtureFile(fixturePath, &golden), "Failed to parse protocol-golden.json");
    ASSERT_TRUE(golden.protocolVersion == 2, "Expected protocolVersion == 2");
    ASSERT_TRUE(golden.handshakeMethod == "session.hello", "Expected session.hello method");
    ASSERT_TRUE(golden.token == "tok-12345", "Expected tok-12345");
    ASSERT_TRUE(golden.inkCommit.nodeId == "file:/tmp/test.org::id:abc-123", "Expected golden nodeId");
    ASSERT_TRUE(golden.inkCommit.fileName == "diagram.svgz", "Expected diagram.svgz");
    ASSERT_TRUE(golden.inkCommit.width == 1200 && golden.inkCommit.height == 600, "Expected 1200x600");
    ASSERT_TRUE(golden.inkCommit.baseEtag == "sha1-prev-hash", "Expected sha1-prev-hash");

    std::string helloJson = buildSessionHelloJson(
        1,
        golden.clientName,
        golden.version,
        golden.protocolVersion,
        golden.token
    );
    ASSERT_TRUE(extractJsonStringField(helloJson, "method") == "session.hello", "Handshake method mismatch");
    ASSERT_TRUE(extractJsonStringField(helloJson, "token") == "tok-12345", "Handshake token mismatch");
    ASSERT_TRUE(extractJsonIntField(helloJson, "protocolVersion", 0) == 2, "Handshake protocolVersion mismatch");

    std::string commitJson = buildInkCommitJson(2, golden.inkCommit);
    ASSERT_TRUE(extractJsonStringField(commitJson, "method") == "ink.commit", "ink.commit method mismatch");
    ASSERT_TRUE(extractJsonStringField(commitJson, "nodeId") == golden.inkCommit.nodeId, "ink.commit nodeId mismatch");
    ASSERT_TRUE(extractJsonStringField(commitJson, "baseEtag") == "sha1-prev-hash", "ink.commit baseEtag mismatch");
    std::printf("  [PASS] testGoldenProtocolFixture\n");
}

void testBase64AndSvgzEngineRoundTrip() {
    int64_t s1 = wn_session_create(800, 600, 0, 40);
    ASSERT_TRUE(s1 > 0, "wn_session_create failed");

    wn_session_set_pen(s1, static_cast<int>(0xFF000000), 3.0f, true, 0, false, false, 0.0f);
    wn_session_begin_stroke(s1, 100.0f, 120.0f, 0.5f, 0.0f, 0.0f, 1.0);
    wn_session_move_stroke(s1, 250.0f, 220.0f, 0.8f, 0.1f, 0.1f, 10.0);
    wn_session_move_stroke(s1, 400.0f, 300.0f, 0.6f, 0.1f, 0.1f, 20.0);
    int dims6[6] = {0};
    wn_session_end_stroke(s1, dims6);
    ASSERT_TRUE(wn_session_stroke_count(s1) == 1, "Expected 1 stroke in session 1");

    std::vector<uint8_t> svgz(256 * 1024);
    int len = wn_session_export_svgz(s1, svgz.data(), static_cast<int>(svgz.size()));
    ASSERT_TRUE(len > 32, "Expected non-empty .svgz export");
    svgz.resize(static_cast<size_t>(len));

    std::string b64 = base64Encode(svgz.data(), svgz.size());
    ASSERT_TRUE(!b64.empty(), "Expected non-empty base64 string");
    std::vector<uint8_t> decoded = base64Decode(b64);
    ASSERT_TRUE(decoded == svgz, "Base64 round-trip bytes mismatch");

    int64_t s2 = wn_session_create(800, 600, 0, 40);
    ASSERT_TRUE(wn_session_load_svgz(s2, decoded.data(), static_cast<int>(decoded.size())), "Failed to reload .svgz");
    ASSERT_TRUE(wn_session_stroke_count(s2) == 1, "Expected 1 stroke after reload in session 2");

    wn_session_destroy(s1);
    wn_session_destroy(s2);
    std::printf("  [PASS] testBase64AndSvgzEngineRoundTrip\n");
}

void testWacomRotationAndPalmRejection() {
    ScribeInputManager input(1860, 2480);
    AxisRange xRange{0, 1000};
    AxisRange yRange{0, 2000};

    float sx = 0.0f, sy = 0.0f;
    input.setRotation(ScreenRotation::ROT_0);
    input.mapSensorToScreen(500, 1000, xRange, yRange, &sx, &sy);
    ASSERT_TRUE(std::abs(sx - 930.0f) < 1.0f && std::abs(sy - 1240.0f) < 1.0f, "ROT_0 mapping failed");

    input.setRotation(ScreenRotation::ROT_90);
    input.mapSensorToScreen(0, 2000, xRange, yRange, &sx, &sy);
    ASSERT_TRUE(std::abs(sx - 1860.0f) < 1.0f && std::abs(sy - 2480.0f) < 1.0f, "ROT_90 mapping failed");

    input.setRotation(ScreenRotation::ROT_0);
    std::vector<ScribeInputEvent> events;

    // 1. Stylus enters hover proximity at t = 1000ms
    bool accepted = input.processRawSample(
        ScribeToolType::PEN,
        ScribeEventAction::HOVER,
        /*inProximity=*/true,
        200,
        400,
        xRange,
        yRange,
        0.0f,
        0.0f,
        0.0f,
        false,
        1000.0,
        events
    );
    ASSERT_TRUE(accepted, "Stylus hover should be accepted");

    // 2. Palm touches screen while stylus is in proximity -> MUST BE REJECTED
    bool palmWhileHover = input.processRawSample(
        ScribeToolType::FINGER,
        ScribeEventAction::DOWN,
        false,
        800,
        1500,
        xRange,
        yRange,
        0.5f,
        0.0f,
        0.0f,
        false,
        1050.0,
        events
    );
    ASSERT_TRUE(!palmWhileHover, "Finger touch while stylus in proximity must be rejected");

    // 3. Stylus leaves proximity at t = 1200ms, palm touches at t = 1500ms (within 700ms window) -> MUST BE REJECTED
    input.processRawSample(
        ScribeToolType::PEN,
        ScribeEventAction::UP,
        /*inProximity=*/false,
        200,
        400,
        xRange,
        yRange,
        0.0f,
        0.0f,
        0.0f,
        false,
        1200.0,
        events
    );
    bool palmWithinGuard = input.processRawSample(
        ScribeToolType::FINGER,
        ScribeEventAction::DOWN,
        false,
        800,
        1500,
        xRange,
        yRange,
        0.5f,
        0.0f,
        0.0f,
        false,
        1500.0,
        events
    );
    ASSERT_TRUE(!palmWithinGuard, "Finger touch within 700ms palm guard window must be rejected");

    // 4. Finger taps toolbar at t = 2100ms (> 700ms after stylus left) -> ACCEPTED
    bool fingerAfterGuard = input.processRawSample(
        ScribeToolType::FINGER,
        ScribeEventAction::DOWN,
        false,
        100,
        20,
        xRange,
        yRange,
        0.5f,
        0.0f,
        0.0f,
        false,
        2100.0,
        events
    );
    ASSERT_TRUE(fingerAfterGuard, "Finger tap after palm guard window should be accepted");
    std::printf("  [PASS] testWacomRotationAndPalmRejection\n");
}

void testEinkWaveformsAndAppWorkflow() {
    std::string testQueueDir = "/tmp/org-writenotes-kindle-test-queue";
    KindleScribeApp app("", testQueueDir, 930, 1240);
    app.syncClient().clearOfflineQueue();
    ASSERT_TRUE(app.initialize(), "Failed to initialize KindleScribeApp");

    app.framebuffer().clearUpdateHistory();

    // Draw a stroke on the canvas
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::DOWN, 200.0f, 300.0f, 0.6f, 0.0f, 0.0f, false, 100.0 });
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::MOVE, 350.0f, 420.0f, 0.8f, 0.0f, 0.0f, false, 116.0 });
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::UP,   350.0f, 420.0f, 0.0f, 0.0f, 0.0f, false, 132.0 });

    ASSERT_TRUE(app.strokeCount() == 1, "Expected 1 stroke on canvas");

    const auto& history = app.framebuffer().updateHistory();
    ASSERT_TRUE(!history.empty(), "Expected DU move update");
    ASSERT_TRUE(history[0].waveform == EinkWaveform::DU, "Active stroke move must use fast DU waveform");
    ASSERT_TRUE(app.hasPendingStrokeSettle(), "Stroke end should defer GC16_FAST settle");

    app.flushPendingStrokeSettle(/*force=*/true);
    ASSERT_TRUE(!app.hasPendingStrokeSettle(), "Pending settle should be cleared after flush");
    ASSERT_TRUE(history.back().waveform == EinkWaveform::GC16_FAST, "Deferred settle must use GC16_FAST waveform");

    // Offline commit queue should have recorded the stroke automatically
    ASSERT_TRUE(app.syncClient().pendingQueueCount() == 1, "Expected 1 queued offline commit after stroke");

    // Tap Undo button on compact floating pill (x = kPillX + 50 + 96 + 39 = 197, y = 30)
    float undoX = static_cast<float>(KindleScribeApp::kPillX + 50 + 96 + 39);
    app.handleInputEvent({ ScribeToolType::FINGER, ScribeEventAction::DOWN, undoX, 30.0f, 0.5f, 0.0f, 0.0f, false, 2000.0 });
    ASSERT_TRUE(app.strokeCount() == 0, "Expected 0 strokes after Undo pill tap");

    // Tap Redo button on compact floating pill (x = kPillX + 50 + 96 + 78 + 39 = 275, y = 30)
    float redoX = static_cast<float>(KindleScribeApp::kPillX + 50 + 96 + 78 + 39);
    app.handleInputEvent({ ScribeToolType::FINGER, ScribeEventAction::DOWN, redoX, 30.0f, 0.5f, 0.0f, 0.0f, false, 2100.0 });
    ASSERT_TRUE(app.strokeCount() == 1, "Expected 1 stroke after Redo pill tap");

    app.syncClient().clearOfflineQueue();
    std::printf("  [PASS] testEinkWaveformsAndAppWorkflow\n");
}

void testServerSnapshotSyncAndUniformCanvasScaling() {
    // 1. Create a 1200x928 sketch with 1 stroke on the "server"
    int64_t serverSession = wn_session_create(1200, 928, 0, 64);
    ASSERT_TRUE(serverSession > 0, "Failed to create server session");
    wn_session_set_pen(serverSession, static_cast<int>(0xFF1E293B), 2.6f, true, 0, false, false, 0.0f);
    wn_session_begin_stroke(serverSession, 100.0f, 150.0f, 0.6f, 0.0f, 0.0f, 1.0);
    wn_session_move_stroke(serverSession, 600.0f, 450.0f, 0.8f, 0.0f, 0.0f, 16.0);
    int dims6[6] = {0};
    wn_session_end_stroke(serverSession, dims6);
    ASSERT_TRUE(wn_session_stroke_count(serverSession) == 1, "Expected 1 stroke in server session");

    std::vector<uint8_t> svgz(256 * 1024);
    int len = wn_session_export_svgz(serverSession, svgz.data(), static_cast<int>(svgz.size()));
    ASSERT_TRUE(len > 32, "Expected non-empty server .svgz");
    svgz.resize(static_cast<size_t>(len));
    wn_session_destroy(serverSession);

    std::string b64 = base64Encode(svgz.data(), svgz.size());

    // 2. Construct an OrgNodeSnapshot JSON matching Emacs org-writenotes.el output
    std::string snapJson =
        "{\"nodeId\":\"file:/home/saisan/notes/tasks.org::id:b5f243d3-c46c-4b41-8947-eb4faef2dfea\","
        "\"etag\":\"sha1-67d927edc41b74da\","
        "\"filePath\":\"/home/saisan/notes/tasks.org\","
        "\"header\":{\"level\":2,\"todoKeyword\":\"TODO\",\"title\":\"Withdraw stemopt.\"},"
        "\"blocks\":[{\"blockId\":\"blk-1\",\"type\":\"ink_canvas\","
        "\"fileName\":\"withdraw-stemopt-20261105-151918.svgz\","
        "\"width\":1200,\"height\":928,\"xRuling\":0,\"yRuling\":64,"
        "\"svgzBase64\":\"" + b64 + "\"}]}";

    OrgNodeSnapshotData parsed{};
    ASSERT_TRUE(parseNodeSnapshotJson(snapJson, &parsed), "Failed to parse OrgNodeSnapshot JSON");
    ASSERT_TRUE(parsed.nodeId == "file:/home/saisan/notes/tasks.org::id:b5f243d3-c46c-4b41-8947-eb4faef2dfea", "Snapshot nodeId mismatch");
    ASSERT_TRUE(parsed.title == "Withdraw stemopt.", "Snapshot title mismatch");
    ASSERT_TRUE(parsed.inkBlocks.size() == 1, "Expected 1 ink_canvas block");
    ASSERT_TRUE(parsed.inkBlocks[0].fileName == "withdraw-stemopt-20261105-151918.svgz", "Ink block fileName mismatch");
    ASSERT_TRUE(parsed.inkBlocks[0].width == 1200 && parsed.inkBlocks[0].height == 928, "Ink block 1200x928 mismatch");

    // 3. Apply snapshot to KindleScribeApp (1860x2480) and verify stroke count + preserved 1200x928 page dimensions
    std::string testQueueDir = "/tmp/org-writenotes-kindle-test-queue-sync";
    KindleScribeApp app("", testQueueDir, 1860, 2480);
    app.syncClient().clearOfflineQueue();
    ASSERT_TRUE(app.initialize(), "Failed to initialize KindleScribeApp");
    ASSERT_TRUE(app.applyNodeSnapshot(parsed), "Failed to apply node snapshot");
    ASSERT_TRUE(app.strokeCount() == 1, "Expected 1 remote stroke loaded into Kindle canvas");
    ASSERT_TRUE(app.pageWidth() == 1200 && app.pageHeight() == 928, "Expected logical page dimensions 1200x928 preserved");

    // 4. Draw a second stroke on the Kindle Scribe and verify page dimensions stay 1200x928
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::DOWN, 310.0f, 310.0f, 0.5f, 0.0f, 0.0f, false, 100.0 });
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::MOVE, 620.0f, 500.0f, 0.7f, 0.0f, 0.0f, false, 116.0 });
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::UP,   620.0f, 500.0f, 0.0f, 0.0f, 0.0f, false, 132.0 });
    ASSERT_TRUE(app.strokeCount() == 2, "Expected 2 strokes after drawing on Kindle");
    ASSERT_TRUE(app.pageWidth() == 1200 && app.pageHeight() == 928, "Page dimensions must remain 1200x928");

    auto queued = app.syncClient().readQueuedCommits();
    ASSERT_TRUE(queued.size() == 1, "Expected 1 queued commit for Withdraw stemopt.");
    ASSERT_TRUE(queued[0].nodeId == parsed.nodeId, "Queued commit nodeId must match server node");
    ASSERT_TRUE(queued[0].fileName == "withdraw-stemopt-20261105-151918.svgz", "Queued commit fileName must match server sketch");
    ASSERT_TRUE(queued[0].width == 1200 && queued[0].height == 928, "Queued commit width/height must be 1200x928");
    app.syncClient().clearOfflineQueue();

    // 5. Verify dual-endpoint USB + Wi-Fi host config loading
    std::string cfgPath = "/tmp/org-writenotes-kindle-test-config.json";
    {
        FILE* f = std::fopen(cfgPath.c_str(), "wb");
        ASSERT_TRUE(f != nullptr, "Failed to open test config file");
        std::string cfgJson =
            "{\n"
            "  \"v\": 2,\n"
            "  \"host\": \"192.168.15.201\",\n"
            "  \"wifiHost\": \"192.168.1.145\",\n"
            "  \"port\": 9876,\n"
            "  \"path\": \"/org-writenotes\",\n"
            "  \"token\": \"tok-123\"\n"
            "}\n";
        std::fwrite(cfgJson.data(), 1, cfgJson.size(), f);
        std::fclose(f);
    }
    ASSERT_TRUE(app.syncClient().loadConfigFile(cfgPath), "Failed to load dual-host config.json");
    ASSERT_TRUE(app.syncClient().host() == "192.168.15.201", "Primary USB host mismatch");
    ASSERT_TRUE(app.syncClient().wifiHost() == "192.168.1.145", "Fallback Wi-Fi host mismatch");
    std::remove(cfgPath.c_str());

    std::printf("  [PASS] testServerSnapshotSyncAndUniformCanvasScaling\n");
}

void testCollapsibleToolbarSelectionAndTier1Features() {
    std::string testQueueDir = "/tmp/org-writenotes-kindle-test-queue-tier1";
    KindleScribeApp app("", testQueueDir, 930, 1240);
    app.syncClient().clearOfflineQueue();
    ASSERT_TRUE(app.initialize(), "Failed to initialize KindleScribeApp");
    ASSERT_TRUE(!app.isToolbarExpanded(), "Toolbar should start collapsed");
    ASSERT_TRUE(!app.isCanvasDirty(), "Canvas cache should be clean after initialize");

    // 1. Expand floating pill [+] -> verify canvas cache stays clean (no CPU re-render)
    app.handleInputEvent({ ScribeToolType::FINGER, ScribeEventAction::DOWN,
        static_cast<float>(KindleScribeApp::kPillX + 25), 30.0f, 0.5f, 0.0f, 0.0f, false, 100.0 });
    ASSERT_TRUE(app.isToolbarExpanded(), "Toolbar should expand on [+] tap");
    ASSERT_TRUE(!app.isCanvasDirty(), "Expanding toolbar must not invalidate canvas cache");

    // 2. Open Tools popover from expanded strip (button 0 of 6)
    app.handleInputEvent({ ScribeToolType::FINGER, ScribeEventAction::DOWN,
        static_cast<float>(KindleScribeApp::kPillX + 40), static_cast<float>(KindleScribeApp::kStripY + 20),
        0.5f, 0.0f, 0.0f, false, 150.0 });
    ASSERT_TRUE(app.activePopover() == PopoverKind::TOOLS, "Tools popover should open");
    ASSERT_TRUE(!app.isCanvasDirty(), "Opening Tools popover must not invalidate canvas cache");

    // 3. Draw on canvas -> overlays must auto-collapse and stroke must be recorded
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::DOWN, 200.0f, 400.0f, 0.6f, 0.0f, 0.0f, false, 200.0 });
    ASSERT_TRUE(!app.isToolbarExpanded(), "Canvas tap must auto-collapse toolbar");
    ASSERT_TRUE(app.activePopover() == PopoverKind::NONE, "Canvas tap must auto-close popover");
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::MOVE, 350.0f, 480.0f, 0.7f, 0.0f, 0.0f, false, 216.0 });
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::UP,   350.0f, 480.0f, 0.0f, 0.0f, 0.0f, false, 232.0 });
    ASSERT_TRUE(app.strokeCount() == 1, "Expected 1 stroke after auto-collapse stroke");

    // 4. Select Rect via Tools popover (row 2, col 0 -> S:Rect) and duplicate the stroke
    app.handleInputEvent({ ScribeToolType::FINGER, ScribeEventAction::DOWN,
        static_cast<float>(KindleScribeApp::kPillX + 25), 30.0f, 0.5f, 0.0f, 0.0f, false, 300.0 });
    app.handleInputEvent({ ScribeToolType::FINGER, ScribeEventAction::DOWN,
        static_cast<float>(KindleScribeApp::kPillX + 40), static_cast<float>(KindleScribeApp::kStripY + 20),
        0.5f, 0.0f, 0.0f, false, 320.0 });
    app.handleInputEvent({ ScribeToolType::FINGER, ScribeEventAction::DOWN,
        static_cast<float>(KindleScribeApp::kPillX + 30), static_cast<float>(KindleScribeApp::kPopoverY + 140),
        0.5f, 0.0f, 0.0f, false, 340.0 });
    ASSERT_TRUE(app.activeTool() == ActiveTool::SELECT, "Expected SELECT tool active");

    // Drag rect around stroke
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::DOWN, 150.0f, 350.0f, 0.5f, 0.0f, 0.0f, false, 400.0 });
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::MOVE, 400.0f, 520.0f, 0.5f, 0.0f, 0.0f, false, 416.0 });
    app.handleInputEvent({ ScribeToolType::PEN, ScribeEventAction::UP,   400.0f, 520.0f, 0.0f, 0.0f, 0.0f, false, 432.0 });
    ASSERT_TRUE(wn_session_has_selection(app.engineHandle()), "Expected active selection around stroke");

    // Tap Duplicate on Selection Action Bar (button 1 of 4, kSelBarW = 440 -> x ~ kPillX + 165)
    app.handleInputEvent({ ScribeToolType::FINGER, ScribeEventAction::DOWN,
        static_cast<float>(KindleScribeApp::kPillX + 165), static_cast<float>(KindleScribeApp::kStripY + 20),
        0.5f, 0.0f, 0.0f, false, 500.0 });
    ASSERT_TRUE(app.strokeCount() == 2, "Expected 2 strokes after selection duplicate");

    // 5. Verify new RPC builder & agendaLabel parsing
    std::string updJson = buildNodeUpdateHeaderJson(9, "id:123", "NEXT", "A");
    ASSERT_TRUE(extractJsonStringField(updJson, "method") == "node.updateHeader", "Expected node.updateHeader method");
    ASSERT_TRUE(extractJsonStringField(updJson, "todoKeyword") == "NEXT", "Expected NEXT todoKeyword");

    std::string agendaResp =
        "{\"result\":{\"nodes\":[{\"nodeId\":\"id:a1\",\"title\":\"Standup\","
        "\"todoKeyword\":\"TODO\",\"agendaLabel\":\"10:30\",\"level\":2,\"sketchCount\":1}]}}";
    auto summaries = parseNodeSummariesJson(agendaResp);
    ASSERT_TRUE(summaries.size() == 1 && summaries[0].agendaLabel == "10:30", "Expected agendaLabel 10:30 parsed");

    // 6. Verify multi-sketch switching
    OrgNodeSnapshotData multiSnap;
    multiSnap.nodeId = "id:multi";
    multiSnap.title  = "Multi Sketch Node";
    InkBlockInfo b1; b1.fileName = "sketch-1.svgz"; b1.width = 1200; b1.height = 928;
    InkBlockInfo b2; b2.fileName = "sketch-2.svgz"; b2.width = 1200; b2.height = 928;
    multiSnap.inkBlocks = { b1, b2 };
    ASSERT_TRUE(app.applyNodeSnapshot(multiSnap), "Failed to apply multi-sketch snapshot");
    ASSERT_TRUE(app.switchSketchIndex(1), "switchSketchIndex(1) should succeed with 2 blocks");

    app.syncClient().clearOfflineQueue();
    std::printf("  [PASS] testCollapsibleToolbarSelectionAndTier1Features\n");
}

void testConnectionStatusIcon() {
    EinkFramebuffer fb;
    ASSERT_TRUE(fb.openDevice("/dev/null", 200, 100), "Failed to open simulator framebuffer");
    fb.clear(0xFF);
    fb.drawCircle(50, 50, 6, 0x00, /*filled=*/true, 2);
    ASSERT_TRUE(fb.getPixelGray(50, 50) == 0x00, "Filled circle center should be black");
    ASSERT_TRUE(fb.getPixelGray(55, 50) == 0x00, "Filled circle edge should be black");

    fb.clear(0xFF);
    fb.drawCircle(120, 50, 6, 0x00, /*filled=*/false, 2);
    ASSERT_TRUE(fb.getPixelGray(120, 50) == 0xFF, "Hollow ring center should remain white");
    ASSERT_TRUE(fb.getPixelGray(125, 50) == 0x00, "Hollow ring border should be black");

    KindleScribeApp app("/dev/null", "/tmp/org_writenotes_kindle_test_icon_q", 1860, 2480);
    ASSERT_TRUE(app.initialize(), "Failed to initialize KindleScribeApp for icon test");
    app.renderFullScreen(false);
    const int iconCx = KindleScribeApp::kPillX + 50 + 96 + 78 + 78 + 14;
    const int iconCy = KindleScribeApp::kPillY + KindleScribeApp::kPillHeight / 2;
    ASSERT_TRUE(app.framebuffer().getPixelGray(iconCx, iconCy) >= 0xF0,
        "Disconnected pill status icon should be a hollow ring");
    ASSERT_TRUE(app.framebuffer().getPixelGray(iconCx + 5, iconCy) <= 0x10,
        "Disconnected pill status icon ring border should be black");

    // Live connected: solid dot (center black)
    app.setCachedStatusForTest(/*connected=*/true, /*hasConflicts=*/false);
    app.renderFullScreen(false);
    ASSERT_TRUE(app.framebuffer().getPixelGray(iconCx, iconCy) <= 0x10,
        "Live pill status icon should be a solid dot");

    // Connected with conflicts: ring with center dot, ring gap in between stays light
    app.setCachedStatusForTest(/*connected=*/true, /*hasConflicts=*/true);
    app.renderFullScreen(false);
    ASSERT_TRUE(app.framebuffer().getPixelGray(iconCx, iconCy) <= 0x10, "Conflict icon should have a center dot");
    ASSERT_TRUE(app.framebuffer().getPixelGray(iconCx + 3, iconCy) >= 0xF0, "Conflict icon should have a light gap");
    ASSERT_TRUE(app.framebuffer().getPixelGray(iconCx + 5, iconCy) <= 0x10, "Conflict icon should have a ring border");
    app.setCachedStatusForTest(false, false);
    std::printf("  [PASS] testConnectionStatusIcon\n");
}

void testEngineFreeEraseUndoTemplatesAndTilt() {
    int64_t s = wn_session_create(800, 600, 40, 40);
    ASSERT_TRUE(s > 0, "wn_session_create failed");

    // 1. Procedural template must NOT unlock into user strokes
    int dims4[4] = {0};
    wn_session_set_page_setup(s, 800, 600, 40, 40, 0, static_cast<int>(0xFFFFFFFF), static_cast<int>(0xFF888888), 1, dims4);
    ASSERT_TRUE(!wn_session_unlock_template_to_content(s), "Procedural dotted template must not unlock as user strokes");
    ASSERT_TRUE(wn_session_stroke_count(s) == 0, "Expected 0 strokes after rejected procedural template unlock");

    // 2. Draw a horizontal stroke and split it in the middle via free-segment eraser, then Undo!
    wn_session_set_pen(s, static_cast<int>(0xFF000000), 3.0f, true, 1, false, false, 0.0f);
    wn_session_begin_stroke(s, 100.0f, 200.0f, 0.7f, 0.4f, 0.0f, 1.0);
    for (int i = 1; i <= 10; ++i) {
        wn_session_move_stroke(s, 100.0f + i * 40.0f, 200.0f, 0.7f, 0.4f, 0.0f, 1.0 + i * 5.0);
    }
    int dims6[6] = {0};
    wn_session_end_stroke(s, dims6);
    ASSERT_TRUE(wn_session_stroke_count(s) == 1, "Expected 1 stroke before free-segment erase");

    float dirty4[4] = {0};
    wn_session_begin_undo_group(s);
    bool erased = wn_session_erase_free_segment(s, 300.0f, 160.0f, 300.0f, 240.0f, 18.0f, dirty4);
    wn_session_end_undo_group(s);
    ASSERT_TRUE(erased, "Expected free-segment eraser to hit horizontal stroke");
    int dims2[2] = {0};
    ASSERT_TRUE(wn_session_undo(s, dims2), "Undo after free-segment erase should succeed");
    ASSERT_TRUE(wn_session_stroke_count(s) == 1, "Expected 1 restored stroke after Undo");

    // Verify restored stroke actually renders ink pixels (not an emptied d="" path!)
    std::vector<uint8_t> tile(256 * 256 * 4, 0xFF);
    ASSERT_TRUE(wn_session_render_tile_scaled_rgba(s, tile.data(), 256, 256, 150.0f, 100.0f, 1.0f),
        "wn_session_render_tile_scaled_rgba failed");
    int darkPixels = 0;
    for (size_t i = 0; i < tile.size(); i += 4) {
        if (tile[i] < 128 && tile[i + 1] < 128 && tile[i + 2] < 128) ++darkPixels;
    }
    ASSERT_TRUE(darkPixels > 20, "Restored stroke after free-erase undo must render visible dark ink pixels");

    // 3. Reload .svgz and verify new strokes do not collide with s_1, and etags + jsonEscape work
    std::vector<uint8_t> svgz(256 * 1024);
    int len = wn_session_export_svgz(s, svgz.data(), static_cast<int>(svgz.size()));
    ASSERT_TRUE(len > 32, "Export failed");
    svgz.resize(static_cast<size_t>(len));

    int64_t sReload = wn_session_create(800, 600, 40, 40);
    ASSERT_TRUE(wn_session_load_svgz(sReload, svgz.data(), len), "Reload failed");
    wn_session_set_pen(sReload, static_cast<int>(0x55FFEB3B), 14.0f, false, 0, false, false, 0.0f);
    wn_session_begin_stroke(sReload, 120.0f, 300.0f, 0.5f, 0.0f, 0.0f, 50.0);
    wn_session_move_stroke(sReload, 400.0f, 300.0f, 0.5f, 0.0f, 0.0f, 60.0);
    wn_session_end_stroke(sReload, dims6);
    ASSERT_TRUE(wn_session_stroke_count(sReload) == 2, "Expected 2 strokes after drawing on reloaded sketch");

    // 4. Verify ROT_90 tilt rotation and persistent knownEtags
    ScribeInputManager input(1860, 2480);
    input.setRotation(ScreenRotation::ROT_90);
    std::vector<ScribeInputEvent> evs;
    input.processRawSample(ScribeToolType::PEN, ScribeEventAction::DOWN, true, 500, 500, {0, 1000}, {0, 1000}, 0.6f, 30.0f, 0.0f, false, 100.0, evs);
    ASSERT_TRUE(!evs.empty() && std::abs(evs[0].tiltX) < 0.01f && evs[0].tiltY < -0.4f, "ROT_90 should rotate Wacom tilt axes");

    std::string escaped = jsonEscape(std::string("a\x01z", 3));
    ASSERT_TRUE(escaped == "a\\u0001z", "jsonEscape must escape control chars < 0x20");

    {
        WriteNotesSyncClient c1("/tmp/org_writenotes_kindle_etag_persist");
        c1.setKnownEtagForFile("note.svgz", "etag-v9");
    }
    {
        WriteNotesSyncClient c2("/tmp/org_writenotes_kindle_etag_persist");
        ASSERT_TRUE(c2.knownEtagForFile("note.svgz") == "etag-v9", "knownEtags must persist across restarts");
    }

    wn_session_destroy(s);
    wn_session_destroy(sReload);
    std::printf("  [PASS] testEngineFreeEraseUndoTemplatesAndTilt\n");
}

} // namespace

int main(int argc, char** argv) {
    std::string fixturePath = "../../test-fixtures/protocol-golden.json";
    if (argc > 1 && argv[1][0] != '\0') {
        fixturePath = argv[1];
    }

    std::printf("Running Kindle Scribe Companion Unit & Integration Tests...\n");
    testGoldenProtocolFixture(fixturePath);
    testBase64AndSvgzEngineRoundTrip();
    testWacomRotationAndPalmRejection();
    testEinkWaveformsAndAppWorkflow();
    testServerSnapshotSyncAndUniformCanvasScaling();
    testCollapsibleToolbarSelectionAndTier1Features();
    testConnectionStatusIcon();
    testEngineFreeEraseUndoTemplatesAndTilt();
    std::printf("All Kindle Scribe tests passed!\n");
    return 0;
}

