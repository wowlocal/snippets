import CoreImage
import XCTest

/// Settings › Sync › Add an Android Phone, played by `ICloudPhoneLinkFake`: no iCloud, no
/// Keychain and no owner prompt, in the disposable library of `--ui-testing-reset`.
final class AndroidPhoneLinkUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    @MainActor
    func testLinkingAPhoneFromSettings() throws {
        let app = launch("success")
        openSheet(in: app)
        app.buttons["androidLink.create"].tap()

        let code = app.staticTexts["androidLink.code"]
        XCTAssertTrue(code.waitForExistence(timeout: 20))
        // Read at once: the scripted phone takes the code after eight seconds.
        let picture = XCUIScreen.main.screenshot()
        let text = code.label
        XCTAssertNotNil(text.range(of: #"^([0-9A-Z]{4}-){6}[0-9A-Z]{3}$"#, options: .regularExpression))
        XCTAssertEqual(decode(picture), ["snippets://icloud-link?code=\(text)"])

        let done = app.buttons["androidLink.done"]
        XCTAssertTrue(done.waitForExistence(timeout: 30))
        XCTAssertFalse(code.exists)
        done.tap()
        XCTAssertTrue(app.cells["androidLink.row"].waitForExistence(timeout: 5))
        XCTAssertFalse(done.exists)
    }

    @MainActor
    func testSwipingTheSheetAwayWithdrawsTheCode() throws {
        let app = launch("waiting")
        openSheet(in: app)
        app.buttons["androidLink.create"].tap()
        let copy = app.buttons["androidLink.copy"]
        XCTAssertTrue(copy.waitForExistence(timeout: 20))
        let bar = app.buttons["androidLink.close"]
        let start = bar.coordinate(withNormalizedOffset: CGVector(dx: -1, dy: 0.5))
        start.press(
            forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: 700)),
            withVelocity: .fast, thenHoldForDuration: 0)
        XCTAssertTrue(copy.waitForNonExistence(timeout: 10))

        app.cells["androidLink.row"].tap()
        XCTAssertTrue(app.buttons["androidLink.create"].waitForExistence(timeout: 10), "it starts over")
        XCTAssertFalse(app.staticTexts["androidLink.code"].exists)
        app.buttons["androidLink.close"].tap()
        XCTAssertTrue(app.buttons["androidLink.create"].waitForNonExistence(timeout: 10))
    }

    @MainActor
    func testTheCodeComesBackAfterRotatingAndLeavingTheApp() throws {
        addTeardownBlock { @MainActor in XCUIDevice.shared.orientation = .portrait }
        let app = launch("waiting")
        openSheet(in: app)
        app.buttons["androidLink.create"].tap()
        let code = app.staticTexts["androidLink.code"]
        XCTAssertTrue(code.waitForExistence(timeout: 20))
        let payload = "snippets://icloud-link?code=\(code.label)"

        for orientation in [UIDeviceOrientation.landscapeLeft, .portrait] {
            XCUIDevice.shared.orientation = orientation
            XCTAssertTrue(screenShows(payload), "all of the QR code is on screen")
            XCTAssertTrue(code.exists)
        }

        XCUIDevice.shared.press(.home)
        XCTAssertTrue(app.wait(for: .runningBackground, timeout: 10) || app.state == .runningBackgroundSuspended)
        app.activate()
        XCTAssertTrue(screenShows(payload))
        XCTAssertTrue(code.exists)
    }

    @MainActor
    func testTheRowIsAbsentWhenLinkingIsNotOffered() throws {
        let app = launch("not-offered")
        openSyncSettings(in: app)
        XCTAssertTrue(app.switches["icloud-sync"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.cells["androidLink.row"].exists)
    }

    /// Pictures of every state for a review of the design. Runs only when asked, for the
    /// look the simulator already has: `TEST_RUNNER_SNIPPETS_ANDROID_LINK_SHOTS=light`,
    /// `dark` (after `simctl ui <device> appearance dark`) or `largest` (text size). The
    /// pictures are in the result bundle.
    @MainActor
    func testCaptureEveryState() throws {
        guard let look = ProcessInfo.processInfo.environment["SNIPPETS_ANDROID_LINK_SHOTS"] else {
            throw XCTSkip("capture only")
        }
        continueAfterFailure = true
        XCUIDevice.shared.orientation = .portrait
        addTeardownBlock { @MainActor in XCUIDevice.shared.orientation = .portrait }
        let arguments = look == "largest"
            ? ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"] : []

        var app = launch("success", arguments)
        openSyncSettings(in: app)
        _ = app.cells["androidLink.row"].waitForExistence(timeout: 10)
        shoot("\(look)-00-row")
        app.cells["androidLink.row"].tap()
        _ = app.buttons["androidLink.close"].waitForExistence(timeout: 10)
        shoot("\(look)-01-explain")
        reach(app.buttons["androidLink.create"], in: app)
        shoot("\(look)-01-explain-end")
        app.buttons["androidLink.create"].tap()
        _ = app.staticTexts["androidLink.status"].waitForExistence(timeout: 5)
        shoot("\(look)-04-publishing")
        _ = app.buttons["androidLink.done"].waitForExistence(timeout: 30)
        shoot("\(look)-06-linked")
        reach(app.buttons["androidLink.done"], in: app)
        shoot("\(look)-06-linked-end")

        app = launch("waiting", arguments)
        openSheet(in: app)
        create(in: app)
        _ = app.buttons["androidLink.copy"].waitForExistence(timeout: 20)
        shoot("\(look)-05-showing")
        reach(app.buttons["androidLink.copy"], in: app)
        app.buttons["androidLink.copy"].tap()
        _ = app.staticTexts["androidLink.copied"].waitForExistence(timeout: 5)
        shoot("\(look)-05-showing-copied")
        reach(app.staticTexts["androidLink.status"], in: app)
        shoot("\(look)-05-showing-copied-end")
        XCUIDevice.shared.orientation = .landscapeLeft
        for _ in 0..<4 where !app.staticTexts["androidLink.title"].isHittable { app.swipeDown() }
        if look != "largest" { _ = screenShows("snippets://icloud-link?code=\(app.staticTexts["androidLink.code"].label)") }
        shoot("\(look)-05-showing-landscape")
        XCUIDevice.shared.orientation = .portrait

        for scenario in ["no-vault", "sync-unfinished", "vault-key-missing", "vault-unreadable"] {
            app = launch(scenario, arguments)
            openSheet(in: app)
            reach(
                scenario == "no-vault" ? app.buttons["androidLink.create"] : app.staticTexts["androidLink.blocked"],
                in: app)
            shoot("\(look)-02-\(scenario)")
        }

        app = launch("manual", arguments)
        openSheet(in: app)
        create(in: app)
        shoot("\(look)-03-authenticating")

        for scenario in ["expiring", "storage-full", "replaced"] {
            app = launch(scenario, arguments)
            openSheet(in: app)
            create(in: app)
            _ = app.buttons["androidLink.retry"].waitForExistence(timeout: 40)
            shoot("\(look)-07-\(scenario)")
        }
    }

    // MARK: - Helpers

    @MainActor
    private func launch(_ scenario: String, _ arguments: [String] = []) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["--ui-testing-reset", "-fake-android-link", scenario] + arguments
        app.launch()
        return app
    }

    /// Through Settings search, which has to find the row by its name.
    @MainActor
    private func openSyncSettings(in app: XCUIApplication) {
        let more = app.buttons["More"].firstMatch
        XCTAssertTrue(more.waitForExistence(timeout: 20))
        more.tap()
        let settings = app.buttons["Settings"].firstMatch
        XCTAssertTrue(settings.waitForExistence(timeout: 10))
        settings.tap()
        let search = app.searchFields["settings-search"]
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        search.typeText("android")
        let result = app.cells["settings-search-addAndroidPhone"]
        XCTAssertTrue(result.waitForExistence(timeout: 10))
        result.tap()
    }

    @MainActor
    private func openSheet(in app: XCUIApplication) {
        openSyncSettings(in: app)
        let row = app.cells["androidLink.row"]
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        row.tap()
        XCTAssertTrue(app.buttons["androidLink.close"].waitForExistence(timeout: 10))
    }

    @MainActor
    private func create(in app: XCUIApplication) {
        reach(app.buttons["androidLink.create"], in: app)
        app.buttons["androidLink.create"].tap()
    }

    @MainActor
    private func reach(_ element: XCUIElement, in app: XCUIApplication) {
        for _ in 0..<6 where !element.isHittable { app.swipeUp() }
    }

    @MainActor
    private func shoot(_ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// Waits, because the code hides while the app is not active, as it is for a moment
    /// after a rotation or a return.
    @MainActor
    private func screenShows(_ payload: String) -> Bool {
        for _ in 0..<20 {
            if decode(XCUIScreen.main.screenshot()) == [payload] { return true }
            Thread.sleep(forTimeInterval: 0.5)
        }
        return false
    }

    private func decode(_ screenshot: XCUIScreenshot) -> [String] {
        guard let image = CIImage(data: screenshot.pngRepresentation) else { return [] }
        let detector = CIDetector(
            ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
        return (detector?.features(in: image) ?? []).compactMap { ($0 as? CIQRCodeFeature)?.messageString }
    }
}
