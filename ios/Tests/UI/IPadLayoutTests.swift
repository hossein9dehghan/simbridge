import XCTest

/// The sample mode on an iPad: two columns, the keyboard, every shape of the window. Skipped on an iPhone.
@MainActor
final class IPadLayoutTests: XCTestCase {
    override func setUp() async throws {
        continueAfterFailure = false
        try XCTSkipUnless(UIDevice.current.userInterfaceIdiom == .pad, "an iPad's")
    }

    private func launched(_ arguments: [String] = [], _ orientation: UIDeviceOrientation = .landscapeLeft) -> XCUIApplication {
        XCUIDevice.shared.orientation = orientation
        let app = XCUIApplication.english(["-SBSample", "YES"] + arguments)
        app.launch()
        XCTAssertTrue(app.text(containing: "Harbor Bank").waitForExistence(timeout: 60))
        fill(app)
        XCTAssertTrue(app.text(containing: "Grace Kim").waitForExistence(timeout: 20))
        return app
    }

    /// iPadOS opens the window as large as it was last time.
    private func fill(_ app: XCUIApplication) {
        let screen = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        guard app.windows.firstMatch.frame.width < screen.frame.width - 20 else { return }
        let corner = app.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 1)).withOffset(CGVector(dx: -6, dy: -6))
        corner.press(forDuration: 0.3, thenDragTo: screen.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 1)))
        Thread.sleep(forTimeInterval: 2)
    }

    private func keep(_ name: String) {
        let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    /// In the sidebar or in the bar at the top, whatever the iPad has.
    private func tab(_ app: XCUIApplication, _ name: String) { app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", name)).firstMatch.tap() }

    private func field(_ app: XCUIApplication) -> XCUIElement {
        XCTAssertTrue(app.buttons["composerMore"].waitForExistence(timeout: 20))
        return app.textViews.firstMatch.exists ? app.textViews.firstMatch : app.textFields.firstMatch
    }

    /// The list stays beside what is chosen in it.
    func test1SideBySide() throws {
        for orientation in [UIDeviceOrientation.landscapeLeft, .portrait] {
            let app = launched([], orientation)
            XCTAssertTrue(app.text(containing: "No conversation selected").exists)
            app.text(containing: "Grace Kim").tap()
            XCTAssertTrue(app.buttons["composerMore"].waitForExistence(timeout: 20))
            XCTAssertTrue(app.text(containing: "Jonah Reed").isHittable, "the list is still there")
            app.text(containing: "Jonah Reed").tap()
            XCTAssertTrue(app.text(containing: "Game moved to Sunday").waitForExistence(timeout: 20))
            keep("conversation")
            tab(app, "Contacts")
            XCTAssertTrue(app.text(containing: "No contact selected").waitForExistence(timeout: 20))
            app.staticTexts["Amir Haddad"].firstMatch.tap()
            XCTAssertTrue(app.buttons["Message"].waitForExistence(timeout: 20))
            keep("contact")
            tab(app, "Settings")
            XCTAssertTrue(app.buttons["connection"].waitForExistence(timeout: 20) || app.cells["connection"].exists || app.descendants(matching: .any)["connection"].exists)
            app.descendants(matching: .any)["filesPage"].firstMatch.tap()
            XCTAssertTrue(app.navigationBars["Files"].waitForExistence(timeout: 20))
            XCTAssertTrue(app.descendants(matching: .any)["scheduledPage"].firstMatch.isHittable, "the list of pages is still there")
            keep("settings")
            app.terminate()
        }
    }

    /// A row of the calls is chosen, not called.
    func test2CallsShowTheirDetails() throws {
        let app = launched()
        tab(app, "Calls")
        XCTAssertTrue(app.text(containing: "No call selected").waitForExistence(timeout: 20))
        app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'Maya'")).firstMatch.tap()
        XCTAssertTrue(app.buttons["Show Contact"].waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["End call"].exists)
        keep("call")
        app.buttons["Call"].firstMatch.tap()
        XCTAssertTrue(app.buttons["End call"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["audioMenu"].exists, "no earpiece, so no switch for the speaker")
        XCTAssertFalse(app.buttons["Speaker"].exists)
        keep("in call")
        // Escape itself does not arrive from the test runner; iPadOS takes this for it.
        app.typeKey(".", modifierFlags: .command)
        XCTAssertTrue(app.text(containing: "Return to Call").waitForExistence(timeout: 20))
        keep("call hidden")
    }

    /// Questions and share sheets are popovers here: they need a place, and the words of an iPad.
    func test6Popovers() throws {
        let app = launched()
        app.text(containing: "Grace Kim").press(forDuration: 1.2)
        XCTAssertTrue(app.buttons["Delete"].waitForExistence(timeout: 20))
        keep("menu")
        app.buttons["Delete"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Delete on This iPad"].waitForExistence(timeout: 20))
        keep("question of a row")
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.7, dy: 0.95)).tap()
        XCTAssertTrue(app.buttons["Delete on This iPad"].waitForNonExistence(timeout: 20))
        app.text(containing: "Grace Kim").press(forDuration: 1.2)
        app.buttons["Export…"].firstMatch.tap()
        XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label CONTAINS 'PDF'")).firstMatch.waitForExistence(timeout: 20))
        keep("export")
        app.buttons.matching(NSPredicate(format: "label CONTAINS 'PDF'")).firstMatch.tap()
        Thread.sleep(forTimeInterval: 4)
        keep("share")
        XCTAssertEqual(app.state, .runningForeground)
        app.terminate()

        app.launch()
        tab(app, "Calls")
        app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'Maya'")).firstMatch.tap()
        XCTAssertTrue(app.buttons["Show Contact"].waitForExistence(timeout: 20))
        app.buttons["Delete"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Delete on This iPad"].waitForExistence(timeout: 20))
        keep("question of a page")
    }

    func test3Keyboard() throws {
        let app = launched()
        app.typeKey("n", modifierFlags: .command)
        XCTAssertTrue(app.navigationBars["New Message"].waitForExistence(timeout: 20))
        app.typeKey(".", modifierFlags: .command)
        XCTAssertTrue(app.navigationBars["New Message"].waitForNonExistence(timeout: 20))
        app.typeKey("3", modifierFlags: .command)
        XCTAssertTrue(app.text(containing: "No contact selected").waitForExistence(timeout: 20))
        app.typeKey("f", modifierFlags: .command)
        app.typeText("Grace")
        XCTAssertTrue(app.staticTexts["Amir Haddad"].waitForNonExistence(timeout: 20))
        app.typeKey("1", modifierFlags: .command)
        XCTAssertTrue(app.text(containing: "Grace Kim").waitForExistence(timeout: 20))
        app.text(containing: "Grace Kim").tap()
        field(app).tap()
        app.typeText("By keyboard")
        // Nor can it type Return as a keyboard does.
        XCTAssertEqual(field(app).value as? String, "By keyboard")
        app.typeKey(",", modifierFlags: .command)
        XCTAssertTrue(app.descendants(matching: .any)["filesPage"].firstMatch.waitForExistence(timeout: 20))
    }

    /// What was typed is there again after another conversation was looked at, and after the iPad was turned.
    func test4ADraftStays() throws {
        let app = launched()
        app.text(containing: "Grace Kim").tap()
        field(app).tap()
        app.typeText("Half a sentence")
        app.text(containing: "Jonah Reed").tap()
        XCTAssertTrue(app.text(containing: "Game moved to Sunday").waitForExistence(timeout: 20))
        app.text(containing: "Grace Kim").tap()
        XCTAssertEqual(field(app).value as? String, "Half a sentence")
        XCUIDevice.shared.orientation = .portrait
        XCTAssertTrue(app.text(containing: "Jonah Reed").waitForExistence(timeout: 20))
        XCTAssertEqual(field(app).value as? String, "Half a sentence")
        keep("turned")
    }

    /// For scripts/screenshots.sh: leaves the iPad as it is asked for.
    func testShape() throws {
        guard let shape = ProcessInfo.processInfo.environment["SB_SHAPE"], !shape.isEmpty else { throw XCTSkip("for the pictures only") }
        XCUIDevice.shared.orientation = shape == "landscape" ? .landscapeLeft : .portrait
        let app = XCUIApplication.english(["-SBScreen", "messages"])
        app.launch()
        XCTAssertTrue(app.text(containing: "Harbor Bank").waitForExistence(timeout: 60))
        fill(app)
        keep(shape)
    }

    /// The pages in a window as wide as an iPhone, where the app is the iPhone's. iPadOS gives a window that is opened again any size, so each is made narrow.
    func test5Narrow() throws {
        XCUIDevice.shared.orientation = .portrait
        let folder = ProcessInfo.processInfo.environment["SB_PICTURES"].flatMap { $0.isEmpty ? nil : URL(fileURLWithPath: $0) }
        let pages = ["messages", "conversation", "calls", "contacts", "contact", "dialer", "inCall", "inCallKeypad", "settings", "onboarding", "pairing", "newMessage", "ringing"]
        for (language, locale, look) in [("en", "en_US", XCUIDevice.Appearance.light), ("fa", "fa_IR", .dark)] {
            XCUIDevice.shared.appearance = look
            for page in folder == nil ? Array(pages.prefix(1)) : pages {
                let app = XCUIApplication()
                app.launchArguments = ["-AppleLanguages", "(\(language))", "-AppleLocale", locale, "-SBNumber", "4155550132", "-SBScreen", page]
                app.launch()
                Thread.sleep(forTimeInterval: 4)
                if app.windows.firstMatch.frame.width > 500 {
                    let corner = app.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 1)).withOffset(CGVector(dx: -6, dy: -6))
                    corner.press(forDuration: 0.3, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.36, dy: 0.7)))
                    Thread.sleep(forTimeInterval: 2)
                }
                if page == "messages" {
                    XCTAssertTrue(app.tabBars.firstMatch.waitForExistence(timeout: 20), "the tab bar is at the bottom")
                    XCTAssertFalse(app.text(containing: "No conversation selected").exists)
                }
                if let folder { try app.windows.firstMatch.screenshot().pngRepresentation.write(to: folder.appending(path: "ipad-narrow-\(page)-\(language)-\(look == .dark ? "dark" : "light").png")) }
                app.terminate()
            }
        }
        XCUIDevice.shared.appearance = .light
    }
}
