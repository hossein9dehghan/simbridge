import XCTest

extension XCUIElement {
    func text(containing part: String) -> XCUIElement {
        descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", part)).firstMatch
    }
}

extension XCUIApplication {
    /// The language of the checks, whatever the simulator is set to.
    static func english(_ arguments: [String] = []) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"] + arguments
        return app
    }
}

@MainActor
func allowSystemAlert(_ names: [String] = ["Allow", "OK"], timeout: TimeInterval = 5) {
    let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    let deadline = Date.now.addingTimeInterval(timeout)
    while Date.now < deadline {
        for name in names where springboard.alerts.buttons[name].firstMatch.exists {
            springboard.alerts.buttons[name].firstMatch.tap()
            return
        }
        Thread.sleep(forTimeInterval: 0.3)
    }
}

/// Screens without a phone. The slow machine is why the waits are long.
@MainActor
final class SmokeTests: XCTestCase {
    override func setUp() async throws { continueAfterFailure = false }

    /// Needs a new installation (scripts/ui-tests.sh removes the app first).
    func test1NewInstallationStartsEmpty() throws {
        let app = XCUIApplication.english()
        app.launch()
        XCTAssertTrue(app.buttons["Get Started"].waitForExistence(timeout: 60))
        XCTAssertFalse(app.tabBars.firstMatch.exists)
        app.buttons["Get Started"].tap()
        XCTAssertTrue(app.buttons["Continue"].waitForExistence(timeout: 20))
        app.buttons["Continue"].tap()
        XCTAssertTrue(app.buttons["Scan Pairing Code"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "Microphone").exists, "asked for at the first call")
        app.buttons["Scan Pairing Code"].tap()
        allowSystemAlert()
        XCTAssertTrue(app.staticTexts["No camera"].waitForExistence(timeout: 20))
        app.buttons["Help"].tap()
        XCTAssertTrue(app.text(containing: "The code expired?").waitForExistence(timeout: 20))
        app.terminate()

        // Still not paired: onboarding again.
        app.launch()
        XCTAssertTrue(app.buttons["Get Started"].waitForExistence(timeout: 60))
    }

    func test2SampleConversation() throws {
        let app = XCUIApplication.english(["-SBSample", "YES"])
        app.launch()
        XCTAssertTrue(app.text(containing: "Unreal").waitForExistence(timeout: 60))
        // Not the group with the same name.
        app.text(containing: "Unreal").tap()
        let field = app.textViews.firstMatch.exists ? app.textViews.firstMatch : app.textFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 20))
        field.tap()
        field.typeText("Smoke")
        app.buttons["Send"].tap()
        XCTAssertTrue(app.text(containing: "You: Smoke").waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "Delivered").waitForExistence(timeout: 20))
    }

    /// Keypad, emergency refusal, the call screen and its honest words. The sample mode stands in for CallKit and the phone.
    func test4SampleCall() throws {
        let app = XCUIApplication.english(["-SBSample", "YES"])
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Keypad"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Keypad"].tap()
        func type(_ digits: String) {
            for digit in digits { app.buttons[String(digit)].firstMatch.tap() }
        }
        XCTAssertTrue(app.buttons["5"].firstMatch.waitForExistence(timeout: 20))
        type("112")
        XCTAssertEqual(app.descendants(matching: .any)["typedNumber"].value as? String, "112", "no touch is lost")
        app.buttons["keypad.call"].tap()
        XCTAssertTrue(app.text(containing: "Emergency calls").waitForExistence(timeout: 20))
        app.alerts.buttons["OK"].tap()
        app.buttons["Delete"].firstMatch.press(forDuration: 1)
        XCTAssertFalse(app.buttons["Delete"].exists, "held: all is gone")
        // A long press of the zero is a plus.
        app.buttons["0"].firstMatch.press(forDuration: 1)
        XCTAssertEqual(app.descendants(matching: .any)["typedNumber"].value as? String, "+")
        app.buttons["Delete"].firstMatch.tap()
        // Letters and parts of numbers find people.
        type("6292")
        XCTAssertTrue(app.buttons["suggestion"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["suggestion"].label.contains("Maya Chen"), app.buttons["suggestion"].label)
        app.buttons["Delete"].firstMatch.press(forDuration: 1)
        type("6465550188")
        app.buttons["keypad.call"].tap()
        XCTAssertTrue(app.buttons["End call"].waitForExistence(timeout: 20))
        // The sample phone has no sound.
        XCTAssertFalse(app.buttons["Speaker"].isEnabled)
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = "in call"
        shot.lifetime = .keepAlways
        add(shot)
        XCTAssertTrue(app.buttons["Mute"].waitForExistence(timeout: 20))
        Thread.sleep(forTimeInterval: 5)
        app.buttons["Mute"].tap()
        XCTAssertTrue(app.text(containing: "Muted").waitForExistence(timeout: 20))
        // Tones, and the rest of the app during the call.
        app.buttons["Keypad"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Hide"].waitForExistence(timeout: 20))
        type("42")
        XCTAssertTrue(app.staticTexts["tones"].label.contains("42"), app.staticTexts["tones"].label)
        app.buttons["Hide"].tap()
        app.buttons["Hide Call Screen"].tap()
        XCTAssertTrue(app.text(containing: "Return to Call").waitForExistence(timeout: 20))
        app.text(containing: "Return to Call").tap()
        XCTAssertTrue(app.buttons["End call"].waitForExistence(timeout: 20))
        app.buttons["End call"].tap()
        XCTAssertTrue(app.tabBars.buttons["Calls"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["End call"].waitForNonExistence(timeout: 20))
    }

    /// A service code is asked about first, and its answer shown.
    func test11ServiceCode() throws {
        let app = XCUIApplication.english(["-SBSample", "YES"])
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Keypad"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Keypad"].tap()
        XCTAssertTrue(app.buttons["5"].firstMatch.waitForExistence(timeout: 20))
        for key in "*141#" { app.buttons[String(key)].firstMatch.tap() }
        app.buttons["keypad.call"].tap()
        XCTAssertTrue(app.alerts.buttons["Run"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "It can cost money").exists)
        app.alerts.buttons["Run"].tap()
        XCTAssertTrue(app.text(containing: "Your balance").waitForExistence(timeout: 20))
        app.buttons["Close"].firstMatch.tap()
        XCTAssertTrue(app.buttons["keypad.call"].waitForExistence(timeout: 20))
    }

    private func openSettings(_ app: XCUIApplication) {
        XCTAssertTrue(app.tabBars.buttons["Settings"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Settings"].tap()
    }

    private func openConnection(_ app: XCUIApplication) {
        openSettings(app)
        app.buttons["connection"].tap()
        for _ in 0..<6 where !app.buttons["connectWith"].exists || !app.buttons["connectWith"].isHittable { app.swipeUp(velocity: .slow) }
        app.buttons["connectWith"].tap()
        XCTAssertTrue(app.buttons["mode.wifiOnly"].waitForExistence(timeout: 20))
    }

    /// The choice of connection: its consequences are on the screen, and it is kept.
    func test5ConnectionChoice() throws {
        let app = XCUIApplication.english(["-SBSample", "YES"])
        app.launch()
        openConnection(app)
        // Whatever an earlier run left.
        app.buttons["mode.automatic"].tap()
        XCTAssertTrue(app.buttons["mode.automatic"].isSelected)
        XCTAssertTrue(app.buttons["mode.wifiOnly"].label.contains("calls do not ring"), app.buttons["mode.wifiOnly"].label)
        XCTAssertTrue(app.buttons["mode.bluetoothOnly"].label.contains("Wi‑Fi is never used"))
        app.buttons["mode.wifiOnly"].tap()
        XCTAssertTrue(app.buttons["mode.wifiOnly"].isSelected && !app.buttons["mode.automatic"].isSelected)
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = "connection choice"
        shot.lifetime = .keepAlways
        add(shot)
        app.terminate()
        app.launch()
        openConnection(app)
        XCTAssertTrue(app.buttons["mode.wifiOnly"].isSelected, "kept across launches")
        app.buttons["mode.automatic"].tap()
        XCTAssertTrue(app.buttons["mode.automatic"].isSelected)
    }

    /// The history: there, with the share button, and without anything that happened in a sample.
    func test8Diagnostics() throws {
        let app = XCUIApplication.english(["-SBSample", "YES"])
        app.launch()
        openConnection(app)
        app.buttons["mode.bluetoothOnly"].tap()
        app.buttons["mode.automatic"].tap()
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(app.buttons["connectWith"].waitForExistence(timeout: 20))
        app.navigationBars.buttons.firstMatch.tap()
        for _ in 0..<6 where !app.buttons["diagnostics"].exists || !app.buttons["diagnostics"].isHittable { app.swipeUp(velocity: .slow) }
        app.buttons["diagnostics"].tap()
        XCTAssertTrue(app.text(containing: "Connection set to automatic").waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["Share history"].isEnabled)
        XCTAssertTrue(app.text(containing: "no numbers, names or messages").exists)
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = "diagnostics"
        shot.lifetime = .keepAlways
        add(shot)
    }

    /// A network that keeps the phones apart, and a VPN: said with what is seen, and where the connection goes instead.
    func test6WifiProblems() throws {
        for (problem, title, isVPNNamed) in [("unreachable", "Wi‑Fi keeps the phones apart", true), ("notFound", "Not found on this Wi‑Fi", true), ("refused", "No answer over Wi‑Fi", false)] {
            let app = XCUIApplication.english(["-SBScreen", "connection", "-SBTransport", "bluetooth", "-SBWifiProblem", problem, "-SBVPN", "YES"])
            app.launch()
            XCTAssertTrue(app.text(containing: title).waitForExistence(timeout: 60), problem)
            XCTAssertTrue(app.text(containing: "Bluetooth is used instead").exists)
            XCTAssertEqual(app.text(containing: "A VPN is on").exists, isVPNNamed, problem)
            let shot = XCTAttachment(screenshot: app.screenshot())
            shot.name = problem
            shot.lifetime = .keepAlways
            add(shot)
            app.terminate()
        }
        // Without a VPN none is blamed.
        let app = XCUIApplication.english(["-SBScreen", "connection", "-SBTransport", "bluetooth", "-SBWifiProblem", "notFound"])
        app.launch()
        XCTAssertTrue(app.text(containing: "Not found on this Wi‑Fi").waitForExistence(timeout: 60))
        XCTAssertFalse(app.text(containing: "A VPN is on").exists)
    }

    func test10Licences() throws {
        let app = XCUIApplication.english(["-SBSample", "YES"])
        app.launch()
        openSettings(app)
        for _ in 0..<6 where !app.buttons["licences"].exists || !app.buttons["licences"].isHittable { app.swipeUp(velocity: .slow) }
        app.buttons["licences"].tap()
        for (name, text) in [("libopus", "Xiph.Org"), ("swift-protobuf", "Apache License")] {
            app.text(containing: name).tap()
            XCTAssertTrue(app.text(containing: text).waitForExistence(timeout: 20), name)
            app.navigationBars.buttons.firstMatch.tap()
        }
    }

    /// Recents and contacts of the sample: filter, detail, search.
    func test9RecentsAndContacts() throws {
        let app = XCUIApplication.english(["-SBSample", "YES"])
        app.launch()
        XCTAssertTrue(app.tabBars.buttons["Calls"].waitForExistence(timeout: 60))
        app.tabBars.buttons["Calls"].tap()
        XCTAssertTrue(app.buttons["Details"].firstMatch.waitForExistence(timeout: 20))
        let all = app.buttons.matching(identifier: "Details").count
        app.buttons["Missed"].tap()
        Thread.sleep(forTimeInterval: 1)
        XCTAssertLessThan(app.buttons.matching(identifier: "Details").count, all)
        app.buttons["Details"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Copy"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["Call"].firstMatch.exists)
        app.navigationBars.buttons.firstMatch.tap()
        app.tabBars.buttons["Contacts"].tap()
        XCTAssertTrue(app.text(containing: "Ben Carter").waitForExistence(timeout: 20))
        app.searchFields.firstMatch.tap()
        app.searchFields.firstMatch.typeText("priya")
        XCTAssertTrue(app.text(containing: "Dr. Priya Nair").waitForExistence(timeout: 20))
        XCTAssertTrue(app.text(containing: "Ben Carter").waitForNonExistence(timeout: 10))
    }

    /// The call screen names the way of the sound.
    func test7SoundRoute() throws {
        for (transport, name) in [("bluetooth", "Sound over Bluetooth"), ("wifi", "Sound over Wi‑Fi")] {
            let app = XCUIApplication.english(["-SBScreen", "inCall", "-SBTransport", transport])
            app.launch()
            XCTAssertTrue(app.text(containing: name).waitForExistence(timeout: 60), transport)
            let shot = XCTAttachment(screenshot: app.screenshot())
            shot.name = "in call over \(transport)"
            shot.lifetime = .keepAlways
            add(shot)
            app.terminate()
        }
    }

    /// Scrolling through a long conversation and back: pages join without gaps and without jumps.
    func test3LongConversation() throws {
        let app = XCUIApplication.english(["-SBSample", "YES", "-SBLong", "YES"])
        app.launch()
        XCTAssertTrue(app.text(containing: "Line 400").waitForExistence(timeout: 60))
        app.text(containing: "Line 400").tap()
        XCTAssertTrue(app.buttons["Send"].waitForExistence(timeout: 20))
        // One picture of all elements: asking each of some hundred bubbles takes half a minute.
        func visible() -> [Int] {
            guard let root = try? app.snapshot() else { return [] }
            var found: Set<Int> = []
            func walk(_ element: any XCUIElementSnapshot) {
                if root.frame.intersects(element.frame), let match = element.label.wholeMatch(of: /(?:You: )?Line ([0-9]+)/), let line = Int(match.1) { found.insert(line) }
                element.children.forEach(walk)
            }
            walk(root)
            return found.sorted()
        }
        Thread.sleep(forTimeInterval: 2)
        var seen = visible()
        XCTAssertEqual(seen.last, 400, "opens at the last message")
        var top = seen.first ?? 0
        for _ in 0..<120 where top > 1 {
            app.swipeDown(velocity: .fast)
            let now = visible()
            guard let first = now.first, let last = now.last else { continue }
            XCTAssertLessThanOrEqual(first, top, "scrolling back never moves forward")
            XCTAssertGreaterThan(last, top - 70, "no jump over messages (from \(top) to \(first)...\(last))")
            XCTAssertEqual(now, Array(first...last), "no gaps")
            top = first
            seen = now
        }
        XCTAssertEqual(top, 1)
        var bottom = seen.last ?? 0
        for _ in 0..<120 where bottom < 400 {
            app.swipeUp(velocity: .fast)
            let now = visible()
            guard let first = now.first, let last = now.last else { continue }
            XCTAssertGreaterThanOrEqual(last, bottom)
            XCTAssertLessThan(first, bottom + 70, "no jump over messages")
            bottom = last
        }
        XCTAssertEqual(bottom, 400)
    }

    /// Asked before anything goes, and on which phones.
    func testDeletingAndMuting() throws {
        let app = XCUIApplication.english(["-SBSample", "YES"])
        app.launch()
        let row = app.cells.containing(NSPredicate(format: "label CONTAINS 'Sofia Marin'")).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 90))
        // The menu: a busy Mac makes a touch of a swipe. The swipe has the same buttons.
        func reveal(_ button: String) {
            row.press(forDuration: 2)
            XCTAssertTrue(app.buttons[button].firstMatch.waitForExistence(timeout: 20), button)
        }
        XCTAssertTrue(app.text(containing: "Sofia Marin, Notifications are off").waitForExistence(timeout: 30))
        reveal("Unmute")
        app.buttons["Unmute"].firstMatch.tap()
        XCTAssertTrue(app.text(containing: "Sofia Marin, Notifications are off").waitForNonExistence(timeout: 20))
        reveal("Mute")
        app.buttons["Delete"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Delete on This iPhone"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["Delete on Both Phones"].exists)
        app.buttons["Delete on Both Phones"].tap()
        XCTAssertTrue(row.waitForNonExistence(timeout: 20))

        app.cells.containing(NSPredicate(format: "label CONTAINS 'Amir Haddad' AND label CONTAINS 'Unreal'")).firstMatch.tap()
        let bubble = app.text(containing: "Unreal")
        XCTAssertTrue(bubble.waitForExistence(timeout: 30))
        bubble.press(forDuration: 1.5)
        XCTAssertTrue(app.buttons["Select Messages"].firstMatch.waitForExistence(timeout: 20))
        app.buttons["Select Messages"].firstMatch.tap()
        XCTAssertTrue(app.staticTexts["1 selected"].waitForExistence(timeout: 20))
        app.buttons["chooseDelete"].tap()
        XCTAssertTrue(app.staticTexts["Delete this message?"].waitForExistence(timeout: 20))
        app.buttons["Delete on This iPhone"].tap()
        XCTAssertTrue(bubble.waitForNonExistence(timeout: 20))
        app.navigationBars.buttons.firstMatch.tap()

        app.tabBars.buttons["Calls"].tap()
        app.buttons["editCalls"].tap()
        app.buttons["deleteCalls"].tap()
        XCTAssertTrue(app.buttons["Delete All Calls"].waitForExistence(timeout: 20))
        app.buttons["Delete All Calls"].tap()
        XCTAssertTrue(app.buttons["Delete on Both Phones"].waitForExistence(timeout: 20))
        app.buttons["Delete on Both Phones"].tap()
        XCTAssertTrue(app.staticTexts["No calls yet"].waitForExistence(timeout: 20))
    }

    func testEditingAContactOfTheAndroidPhone() throws {
        let app = XCUIApplication.english(["-SBScreen", "contact"])
        app.launch()
        XCTAssertTrue(app.buttons["editOnAndroid"].waitForExistence(timeout: 90))
        app.swipeUp()
        XCTAssertTrue(app.buttons["Remove from Favorites"].waitForExistence(timeout: 20))
        app.buttons["Remove from Favorites"].tap()
        XCTAssertTrue(app.buttons["Add to Favorites"].waitForExistence(timeout: 20))
        app.buttons["editOnAndroid"].tap()
        let name = app.textFields["contactName"]
        XCTAssertTrue(name.waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["saveContact"].isEnabled, "nothing is changed yet")
        name.tap()
        name.typeText("x")
        XCTAssertTrue(app.buttons["saveContact"].isEnabled)
    }
}
