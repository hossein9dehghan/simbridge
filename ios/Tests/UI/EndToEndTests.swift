import XCTest

/// The real link over TCP against the Kotlin harness (scripts/ui-tests.sh starts it). Skipped without one.
@MainActor
final class EndToEndTests: XCTestCase {
    private let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")

    override func setUp() async throws { continueAfterFailure = false }

    private func composer(_ app: XCUIApplication) -> XCUIElement {
        app.textViews.firstMatch.exists ? app.textViews.firstMatch : app.textFields.firstMatch
    }

    private func send(_ text: String, _ app: XCUIApplication) {
        let field = composer(app)
        XCTAssertTrue(field.waitForExistence(timeout: 20))
        field.tap()
        field.typeText(text)
        app.buttons["Send"].tap()
    }

    private func snapshot(_ app: XCUIApplication, _ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    func test1PairAndText() throws {
        guard let code = ProcessInfo.processInfo.environment["SB_PAIR_CODE"], !code.isEmpty else { throw XCTSkip("no harness") }
        let app = XCUIApplication.english()
        app.launchEnvironment["SB_DEBUG_PAIR_CODE"] = code
        app.launch()
        XCTAssertTrue(app.buttons["Get Started"].waitForExistence(timeout: 60))
        app.buttons["Get Started"].tap()
        app.buttons["Continue"].tap()
        app.buttons["Scan Pairing Code"].tap()
        allowSystemAlert(timeout: 3)
        XCTAssertTrue(app.staticTexts["Your phones are paired"].waitForExistence(timeout: 70))
        snapshot(app, "paired")
        app.buttons["Open Messages"].tap()
        allowSystemAlert(["Allow"], timeout: 15)

        // History of the harness: 45 messages in two conversations.
        XCTAssertTrue(app.text(containing: "Harness history 45").waitForExistence(timeout: 30))
        snapshot(app, "messages")
        app.text(containing: "Harness history 44").tap()

        send("Hello harness", app)
        XCTAssertTrue(app.text(containing: "You: Hello harness").waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "Delivered").waitForExistence(timeout: 20))
        // The echo is a text from the same number, so it is in this conversation.
        XCTAssertTrue(app.staticTexts["Hello harness"].waitForExistence(timeout: 20))
        snapshot(app, "echo")

        send("Please #fail", app)
        XCTAssertTrue(app.text(containing: "Not sent. Tap to try again.").waitForExistence(timeout: 20))
        snapshot(app, "failed")
        app.buttons["Send Again"].firstMatch.tap()
        Thread.sleep(forTimeInterval: 2)
        XCTAssertTrue(app.text(containing: "Not sent. Tap to try again.").waitForExistence(timeout: 20))
        XCTAssertEqual(app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", "You: Please #fail")).count, 1, "a retry must not add a second message")

        // Older messages come as the conversation is scrolled.
        for _ in 0..<12 where !app.text(containing: "Harness history 2").exists { app.swipeDown(velocity: .fast) }
        XCTAssertTrue(app.text(containing: "Harness history 2").waitForExistence(timeout: 10))
        app.navigationBars.buttons.firstMatch.tap()

        app.tabBars.buttons["Calls"].tap()
        // The harness has 12 calls and 5 contacts.
        XCTAssertTrue(app.buttons["Details"].firstMatch.waitForExistence(timeout: 20))
        XCTAssertTrue(app.tabBars.buttons["Keypad"].exists)
        snapshot(app, "calls")
        app.tabBars.buttons["Contacts"].tap()
        XCTAssertTrue(app.text(containing: "Harness").waitForExistence(timeout: 20))
        snapshot(app, "contacts")
        app.tabBars.buttons["Settings"].tap()
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 10))
        app.buttons["connection"].tap()
        XCTAssertTrue(app.text(containing: "80%").waitForExistence(timeout: 10))
        snapshot(app, "settings")
    }

    func test2RelaunchKeepsMessagesAndReconnects() throws {
        guard ProcessInfo.processInfo.environment["SB_PAIR_CODE"]?.isEmpty == false else { throw XCTSkip("no harness") }
        let app = XCUIApplication.english()
        app.launch()
        XCTAssertTrue(app.text(containing: "Harness history 45").waitForExistence(timeout: 60))
        XCTAssertFalse(app.buttons["Get Started"].exists)

        // The script sends a text every two seconds now; one that arrives after the user left becomes a notification.
        XCUIDevice.shared.press(.home)
        let banner = springboard.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Late message")).firstMatch
        XCTAssertTrue(banner.waitForExistence(timeout: 30), "notification")
        let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        shot.name = "notification"
        shot.lifetime = .keepAlways
        add(shot)
        app.activate()
        XCTAssertTrue(app.text(containing: "Late message").waitForExistence(timeout: 20))
    }

    /// The real link and the real call rules, without CallKit: the simulator has no call screen, so its system ends
    /// every call at once. The phone's side is the harness; incoming calls are answered by the app after 3 s.
    func test3ACalls() throws {
        let environment = ProcessInfo.processInfo.environment
        guard environment["SB_PAIR_CODE"]?.isEmpty == false, let pipe = environment["SB_HARNESS_IN"] else { throw XCTSkip("no harness") }
        func phone(_ command: String) throws {
            let handle = try FileHandle(forWritingTo: URL(fileURLWithPath: pipe))
            handle.write(Data((command + "\n").utf8))
            try handle.close()
        }
        let app = XCUIApplication.english(["-SBLoopbackCalls", "YES"])
        // Only the call screen has it.
        let screen = app.buttons["Speaker"]
        try phone("audio on")
        try phone("sound echo")
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Settings"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Settings"].tap()
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
        // Placed here, hung up here.
        app.tabBars.buttons["Keypad"].tap()
        XCTAssertTrue(app.buttons["5"].firstMatch.waitForExistence(timeout: 20))
        for digit in "5550100" { app.buttons[String(digit)].firstMatch.tap() }
        app.buttons["keypad.call"].tap()
        XCTAssertTrue(screen.waitForExistence(timeout: 20))
        Thread.sleep(forTimeInterval: 4)
        snapshot(app, "placed")
        // A tone goes to the phone and comes back; the harness counts it.
        XCTAssertTrue(app.text(containing: "Sound over Wi").waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "Sound over Wi").exists)
        try phone("sound")
        XCTAssertFalse(app.text(containing: "Calling…").exists, "answered by the other side")
        app.buttons["Mute"].tap()
        XCTAssertTrue(app.text(containing: "Muted").waitForExistence(timeout: 20))
        Thread.sleep(forTimeInterval: 1)
        try phone("sound")
        app.buttons["Speaker"].tap()
        app.buttons["End call"].tap()
        XCTAssertTrue(screen.waitForNonExistence(timeout: 20))

        // On the Android phone only.
        app.tabBars.buttons["Calls"].tap()
        try phone("dial 1 +15550143")
        XCTAssertTrue(app.text(containing: "Calling on the Android phone").waitForExistence(timeout: 20))
        snapshot(app, "on the phone")
        app.buttons["End call"].firstMatch.tap()
        XCTAssertTrue(app.text(containing: "on the Android phone").waitForNonExistence(timeout: 20) || !app.buttons["End call"].exists)

        // Incoming, answered here, hung up there.
        try phone("ring 1 +15550142")
        XCTAssertTrue(screen.waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "Sound over Wi").waitForExistence(timeout: 20))
        snapshot(app, "answered")
        // To the Android phone and back.
        app.buttons["giveToPhone"].tap()
        XCTAssertTrue(app.buttons["takeHere"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "On the Android phone").exists)
        snapshot(app, "on the other phone")
        app.buttons["takeHere"].tap()
        XCTAssertTrue(app.text(containing: "Sound over Wi").waitForExistence(timeout: 30), "the sound is here again")
        // The connection breaks and comes back; the call stays.
        try phone("drop")
        Thread.sleep(forTimeInterval: 5)
        XCTAssertTrue(screen.exists)
        XCTAssertTrue(app.text(containing: "Sound over Wi").waitForExistence(timeout: 30), "the sound comes back too")
        // The phone's side of the sound is gone.
        try phone("audio off")
        try phone("drop")
        // The phone says why (DeviceStatus), or refused only.
        XCTAssertTrue(app.text(containing: "Speak and listen on the Android phone").waitForExistence(timeout: 60))
        XCTAssertFalse(app.text(containing: "Sound over Wi").exists)
        snapshot(app, "no sound")
        try phone("hangup")
        XCTAssertTrue(screen.waitForNonExistence(timeout: 20))

        // The caller gives up before the answer.
        try phone("ring 1 withheld")
        try phone("hangup")
        Thread.sleep(forTimeInterval: 5)
        XCTAssertFalse(screen.exists)
    }

    /// The real engine of the app with the simulator's microphone and speaker. It proves that it starts and sends frames,
    /// not that anybody hears anything.
    /// Not on this Mac: its simulator aborts any app that touches the audio hardware (the audio server does not answer).
    func test3BRealEngine() throws {
        let environment = ProcessInfo.processInfo.environment
        guard environment["SB_REAL_ENGINE"] != nil else { throw XCTSkip("TEST_RUNNER_SB_REAL_ENGINE is not set") }
        guard environment["SB_PAIR_CODE"]?.isEmpty == false, let pipe = environment["SB_HARNESS_IN"] else { throw XCTSkip("no harness") }
        func phone(_ command: String) throws {
            let handle = try FileHandle(forWritingTo: URL(fileURLWithPath: pipe))
            handle.write(Data((command + "\n").utf8))
            try handle.close()
        }
        try phone("audio on")
        try phone("sound tone")
        let app = XCUIApplication.english(["-SBLoopbackCalls", "YES", "-SBRealAudio", "YES"])
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Settings"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Settings"].tap()
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
        app.tabBars.buttons["Calls"].tap()
        try phone("ring 1 +15550142")
        XCTAssertTrue(app.buttons["Speaker"].waitForExistence(timeout: 20))
        allowSystemAlert(["Allow", "OK"], timeout: 10)
        Thread.sleep(forTimeInterval: 5)
        snapshot(app, "real engine")
        try phone("sound")
        XCTAssertTrue(app.text(containing: "Sound over Wi").waitForExistence(timeout: 20))
        try phone("hangup")
        XCTAssertTrue(app.buttons["Speaker"].waitForNonExistence(timeout: 20))
    }

    /// The call log and the contacts of the phone: what is new there comes here by itself, with names everywhere.
    func test3CallLogAndContacts() throws {
        let environment = ProcessInfo.processInfo.environment
        guard environment["SB_PAIR_CODE"]?.isEmpty == false, let pipe = environment["SB_HARNESS_IN"] else { throw XCTSkip("no harness") }
        func phone(_ command: String) throws {
            let handle = try FileHandle(forWritingTo: URL(fileURLWithPath: pipe))
            handle.write(Data((command + "\n").utf8))
            try handle.close()
        }
        let app = XCUIApplication.english()
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Calls"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Contacts"].tap()
        XCTAssertTrue(app.text(containing: "Harness").waitForExistence(timeout: 40))
        try phone("contact add +15559876543 Zed Newcomer")
        app.searchFields.firstMatch.tap()
        app.searchFields.firstMatch.typeText("Zed")
        XCTAssertTrue(app.text(containing: "Zed Newcomer").waitForExistence(timeout: 60), "pushed")
        app.text(containing: "Zed Newcomer").tap()
        XCTAssertTrue(app.text(containing: "Synced from").waitForExistence(timeout: 20))
        snapshot(app, "contact")
        // The search hides the tab bar.
        app.navigationBars.buttons.firstMatch.tap()
        for name in ["Close", "Cancel", "close"] where app.buttons[name].exists { app.buttons[name].firstMatch.tap(); break }
        XCTAssertTrue(app.tabBars.buttons["Calls"].waitForExistence(timeout: 20))
        app.tabBars.buttons["Calls"].tap()
        try phone("log missed 1 +15559876543")
        XCTAssertTrue(app.text(containing: "Zed Newcomer").waitForExistence(timeout: 30), "the missed call has the name")
        snapshot(app, "missed")
        app.buttons["Missed"].tap()
        XCTAssertTrue(app.text(containing: "Zed Newcomer").exists)
        app.buttons["Details"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Message"].waitForExistence(timeout: 20))
        snapshot(app, "call detail")
        app.buttons["Message"].tap()
        XCTAssertTrue(app.buttons["Send"].waitForExistence(timeout: 20))
        // In the background: a notification with the name.
        XCUIDevice.shared.press(.home)
        Thread.sleep(forTimeInterval: 1)
        try phone("log missed 1 +15559876543")
        Thread.sleep(forTimeInterval: 4)
        app.activate()
        // Still in the conversation, which hides the tab bar.
        if !app.tabBars.buttons["Calls"].waitForExistence(timeout: 5) { app.navigationBars.buttons.firstMatch.tap() }
        XCTAssertTrue(app.tabBars.buttons["Calls"].waitForExistence(timeout: 20))
        app.tabBars.buttons["Calls"].tap()
        if app.buttons["Copy"].exists { app.navigationBars.buttons.firstMatch.tap() }
        XCTAssertTrue(app.text(containing: "(2)").waitForExistence(timeout: 30), "folded")
    }

    /// The choice of connection with the real link. The simulator has no Bluetooth: with Bluetooth only there is no connection.
    func test3ConnectionChoice() throws {
        guard ProcessInfo.processInfo.environment["SB_PAIR_CODE"]?.isEmpty == false else { throw XCTSkip("no harness") }
        let app = XCUIApplication.english()
        app.launch()
        func openSettings() {
            XCTAssertTrue(app.tabBars.buttons["Settings"].waitForExistence(timeout: 60))
            app.tabBars.buttons["Settings"].tap()
            XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
            app.buttons["connection"].tap()
        }
        func choose(_ mode: String) {
            for _ in 0..<6 where !app.buttons["connectWith"].exists || !app.buttons["connectWith"].isHittable { app.swipeUp(velocity: .slow) }
            app.buttons["connectWith"].tap()
            XCTAssertTrue(app.buttons["mode.\(mode)"].waitForExistence(timeout: 20))
            app.buttons["mode.\(mode)"].tap()
            XCTAssertTrue(app.buttons["mode.\(mode)"].isSelected)
            app.navigationBars.buttons.firstMatch.tap()
        }
        openSettings()
        choose("bluetoothOnly")
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForNonExistence(timeout: 20), "closed at once")
        choose("wifiOnly")
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
        app.terminate()
        // Kept: the session comes back over Wi-Fi alone.
        app.launch()
        openSettings()
        snapshot(app, "wifi only")
        choose("automatic")
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
    }

    /// The code of a text, from its notification to the pasteboard, without opening the app.
    func test3CopyCode() throws {
        let environment = ProcessInfo.processInfo.environment
        guard environment["SB_PAIR_CODE"]?.isEmpty == false, let pipe = environment["SB_HARNESS_IN"] else { throw XCTSkip("no harness") }
        let app = XCUIApplication.english()
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Settings"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Settings"].tap()
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
        // The script sends texts while the app is open for the second time.
        app.terminate()
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Settings"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Settings"].tap()
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
        Thread.sleep(forTimeInterval: 3)
        XCUIDevice.shared.press(.home)
        Thread.sleep(forTimeInterval: 1)
        let handle = try FileHandle(forWritingTo: URL(fileURLWithPath: pipe))
        handle.write(Data("sms Your code: ۷۳۹۱۲۸\n".utf8))
        try handle.close()
        let banner = springboard.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Your code")).firstMatch
        XCTAssertTrue(banner.waitForExistence(timeout: 30), "notification")
        banner.press(forDuration: 1.5)
        let copy = springboard.buttons["Copy Code"].firstMatch
        XCTAssertTrue(copy.waitForExistence(timeout: 10))
        copy.tap()
        Thread.sleep(forTimeInterval: 3)
        XCTAssertNotEqual(app.state, .runningForeground, "the app stays closed")
        app.activate()
        app.tabBars.buttons["Keypad"].tap()
        let number = app.descendants(matching: .any)["typedNumber"]
        XCTAssertTrue(number.waitForExistence(timeout: 20))
        number.press(forDuration: 1)
        XCTAssertTrue(app.menuItems["Paste"].waitForExistence(timeout: 10) || app.buttons["Paste"].exists)
        (app.menuItems["Paste"].exists ? app.menuItems["Paste"] : app.buttons["Paste"]).tap()
        XCTAssertEqual(number.value as? String, "739128")
    }

    /// A contact typed here, saved on the phone, and back here like any other change.
    func test3SaveContact() throws {
        guard ProcessInfo.processInfo.environment["SB_PAIR_CODE"]?.isEmpty == false else { throw XCTSkip("no harness") }
        let app = XCUIApplication.english()
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Contacts"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Contacts"].tap()
        XCTAssertTrue(app.text(containing: "Harness").waitForExistence(timeout: 40))
        app.buttons["Add Contact"].tap()
        let name = app.textFields["First name"]
        XCTAssertTrue(name.waitForExistence(timeout: 20))
        name.tap()
        name.typeText("Quill")
        app.textFields["phone"].tap()
        app.textFields["phone"].typeText("+15550166")
        for _ in 0..<3 where !app.buttons["place.android"].isHittable { app.swipeUp() }
        app.buttons["place.iPhone"].tap()
        app.buttons["place.android"].tap()
        snapshot(app, "new contact")
        app.buttons["saveContact"].tap()
        XCTAssertTrue(app.text(containing: "Quill").waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "On the way to").waitForNonExistence(timeout: 40), "the phone has it and sent it back")
        app.searchFields.firstMatch.tap()
        app.searchFields.firstMatch.typeText("Quill")
        app.text(containing: "Quill").firstMatch.tap()
        XCTAssertTrue(app.text(containing: "Synced from").waitForExistence(timeout: 20))
    }

    /// A command for the harness; nil without one.
    private func harness() throws -> (String) throws -> Void {
        let environment = ProcessInfo.processInfo.environment
        guard environment["SB_PAIR_CODE"]?.isEmpty == false, let pipe = environment["SB_HARNESS_IN"] else { throw XCTSkip("no harness") }
        return { command in
            let handle = try FileHandle(forWritingTo: URL(fileURLWithPath: pipe))
            handle.write(Data((command + "\n").utf8))
            try handle.close()
        }
    }

    /// Connected, in Settings, and not in its second launch: there the script sends texts all the time, and their banners lie over buttons.
    private func connected() -> XCUIApplication {
        let app = XCUIApplication.english()
        for _ in 0..<2 {
            app.terminate()
            app.launch()
            XCTAssertTrue(app.tabBars.buttons["Settings"].waitForExistence(timeout: 60))
            app.tabBars.buttons["Settings"].tap()
            XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
        }
        return app
    }

    /// A file from the phone, and the same one back through the share sheet of iOS and this app's extension.
    func test3Files() throws {
        let phone = try harness()
        let app = connected()
        app.buttons["filesPage"].tap()
        try phone("file send 200000 Report.txt")
        XCTAssertTrue(app.buttons["acceptFile"].waitForExistence(timeout: 30))
        snapshot(app, "offered")
        app.buttons["acceptFile"].tap()
        XCTAssertTrue(app.text(containing: "Arrived").waitForExistence(timeout: 30))
        snapshot(app, "arrived")
        app.buttons.matching(NSPredicate(format: "label CONTAINS 'Report'")).firstMatch.press(forDuration: 1.2)
        XCTAssertTrue(app.buttons["Share"].waitForExistence(timeout: 10))
        app.buttons["Share"].tap()
        let extensionIcon = app.cells.matching(NSPredicate(format: "label == 'SimBridge'")).firstMatch
        XCTAssertTrue(extensionIcon.waitForExistence(timeout: 30))
        extensionIcon.tap()
        let send = app.buttons["Send"].firstMatch
        // A busy Mac starts the extension slowly, or misses the touch.
        if !send.waitForExistence(timeout: 60), extensionIcon.exists { extensionIcon.tap() }
        XCTAssertTrue(send.waitForExistence(timeout: 90))
        snapshot(app, "share extension")
        send.tap()
        // The app takes it when it is opened again.
        XCUIDevice.shared.press(.home)
        Thread.sleep(forTimeInterval: 1)
        app.activate()
        XCTAssertTrue(app.text(containing: "Waits for a yes on the Android phone").waitForExistence(timeout: 40))
        try phone("file accept")
        XCTAssertTrue(app.text(containing: "Saved on the Android phone").waitForExistence(timeout: 30))
        snapshot(app, "both")
    }

    /// Picture messages and a group, as they arrive.
    func test3Pictures() throws {
        let phone = try harness()
        let app = connected()
        app.tabBars.buttons["Messages"].tap()
        try phone("mms 2")
        XCTAssertTrue(app.text(containing: "Harness picture").waitForExistence(timeout: 30))
        app.text(containing: "Harness picture").tap()
        // The harness's bytes are no picture: there is no thumbnail, only its place.
        XCTAssertTrue(app.images["Photo"].firstMatch.waitForExistence(timeout: 20) || app.buttons["Photo"].firstMatch.exists)
        snapshot(app, "picture message")
        app.navigationBars.buttons.firstMatch.tap()
        try phone("mms group")
        XCTAssertTrue(app.text(containing: "Harness group text").waitForExistence(timeout: 30))
        app.text(containing: "Harness group text").tap()
        XCTAssertTrue(app.text(containing: "Groups can only be read here").waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["Send"].exists)
        snapshot(app, "group")
        app.text(containing: "Groups can only be read here").tap()
        XCTAssertTrue(app.text(containing: "Group messages can be read here").waitForExistence(timeout: 20))
        snapshot(app, "group people")
    }

    /// A text for later, cancelled, and one that the phone sends.
    func test3Scheduled() throws {
        let phone = try harness()
        let app = connected()
        app.tabBars.buttons["Messages"].tap()
        XCTAssertTrue(app.text(containing: "Harness history").waitForExistence(timeout: 30))
        app.text(containing: "Harness history").tap()
        func schedule(_ text: String) {
            let field = composer(app)
            XCTAssertTrue(field.waitForExistence(timeout: 20))
            field.tap()
            field.typeText(text)
            app.buttons["Send"].press(forDuration: 1.2)
            XCTAssertTrue(app.buttons["Send Later…"].waitForExistence(timeout: 10))
            app.buttons["Send Later…"].tap()
            XCTAssertTrue(app.buttons["schedule"].waitForExistence(timeout: 20))
            snapshot(app, "send later")
            app.buttons["schedule"].tap()
            XCTAssertTrue(app.text(containing: "Will be sent").waitForExistence(timeout: 20))
        }
        schedule("Cancel me")
        app.buttons["You: Cancel me"].tap()
        app.buttons["Cancel Sending"].tap()
        XCTAssertTrue(app.text(containing: "Cancel me").waitForNonExistence(timeout: 20))
        schedule("From the past")
        snapshot(app, "scheduled")
        try phone("scheduled skip 4000")
        XCTAssertTrue(app.text(containing: "Will be sent").waitForNonExistence(timeout: 30))
        XCTAssertTrue(app.text(containing: "You: From the past").waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "Delivered").waitForExistence(timeout: 20))
        snapshot(app, "sent later")
    }

    /// Blocked from its conversation: put aside, and its calls do not ring.
    func test3Blocking() throws {
        let phone = try harness()
        let app = connected()
        for _ in 0..<4 where !app.buttons["blockedPage"].isHittable { app.swipeUp(velocity: .slow) }
        app.buttons["blockedPage"].tap()
        app.buttons["addBlock"].tap()
        XCTAssertTrue(app.buttons["Number"].waitForExistence(timeout: 10))
        app.buttons["Number"].tap()
        let field = app.textFields["Phone number"]
        XCTAssertTrue(field.waitForExistence(timeout: 20))
        field.tap()
        field.typeText("+15550142")
        app.buttons["saveBlock"].tap()
        XCTAssertTrue(app.text(containing: "Calls and messages").waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "gets the change").waitForNonExistence(timeout: 20), "the phone has it")
        snapshot(app, "blocked")
        try phone("block emergency")
        XCTAssertTrue(app.text(containing: "After an emergency call nothing is blocked until").waitForExistence(timeout: 20))
    }

    /// Off until it is switched on; then what the phone shows, and no more when it is off again. And the counters.
    func test3Mirror() throws {
        let phone = try harness()
        let app = connected()
        for command in ["mirror on", "mirror allowed", "mirror app chat on", "mirror post chat Before"] { try phone(command) }
        for _ in 0..<4 where !app.buttons["mirrorPage"].isHittable { app.swipeUp(velocity: .slow) }
        app.buttons["mirrorPage"].tap()
        let toggle = app.switches["mirror"].firstMatch
        XCTAssertTrue(toggle.waitForExistence(timeout: 20))
        XCTAssertFalse(app.text(containing: "Before").exists)
        toggle.switches.firstMatch.exists ? toggle.switches.firstMatch.tap() : toggle.tap()
        XCTAssertTrue(app.text(containing: "Before").waitForExistence(timeout: 20))
        try phone("mirror post chat Later on")
        XCTAssertTrue(app.text(containing: "Later on").waitForExistence(timeout: 20))
        try phone("mirror code chat")
        XCTAssertTrue(app.text(containing: "Content hidden").waitForExistence(timeout: 20))
        XCTAssertFalse(app.text(containing: "482913").exists)
        snapshot(app, "mirror")
        app.navigationBars.buttons.firstMatch.tap()
        for _ in 0..<6 where !app.buttons["privacyPage"].isHittable { app.swipeUp(velocity: .slow) }
        app.buttons["privacyPage"].tap()
        XCTAssertTrue(app.text(containing: "Everything goes directly").waitForExistence(timeout: 20))
        snapshot(app, "privacy")
    }

    func test3Unpair() throws {
        guard ProcessInfo.processInfo.environment["SB_PAIR_CODE"]?.isEmpty == false else { throw XCTSkip("no harness") }
        let app = XCUIApplication.english()
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Settings"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Settings"].tap()
        XCTAssertTrue(app.text(containing: "Connected over Wi").waitForExistence(timeout: 40))
        for _ in 0..<5 where !app.buttons["Unpair Android Phone"].isHittable { app.swipeUp() }
        app.buttons["Unpair Android Phone"].tap()
        XCTAssertTrue(app.buttons["Unpair"].waitForExistence(timeout: 10))
        app.buttons["Unpair"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Get Started"].waitForExistence(timeout: 20))
        app.terminate()
        app.launch()
        XCTAssertTrue(app.buttons["Get Started"].waitForExistence(timeout: 60))
    }
}
