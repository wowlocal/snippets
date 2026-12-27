import XCTest

/// The More button once hung on the navigation bar by hand. It jumped while the large
/// title collapsed and climbed over the clock when search brought up the keyboard.
final class PhoneLibraryMoreButtonUITests: XCTestCase {
    private var app: XCUIApplication!
    private var more: XCUIElement { app.buttons["phone-library-more"] }
    private var search: XCUIElement { app.searchFields["phone-snippet-search"] }
    private var list: XCUIElement { app.tables["phone-snippet-list"] }

    override func setUpWithError() throws {
        continueAfterFailure = true
        XCUIDevice.shared.orientation = .portrait
        addTeardownBlock { XCUIDevice.shared.orientation = .portrait }
        app = XCUIApplication()
        app.launchArguments = ["--ui-testing-reset", "--ui-testing-sample-library"]
        app.launch()
        try XCTSkipUnless(
            list.waitForExistence(timeout: 5),
            "This covers the iPhone Library")
        XCTAssertTrue(more.waitForExistence(timeout: 5))
    }

    func testMoreButtonKeepsItsPlaceWhileTheListMoves() throws {
        endSearchIfNeeded()
        let place = more.frame
        XCTAssertTrue(more.isHittable)
        retainScreenshot("more-1-top")

        list.swipeUp(velocity: .slow)
        assertPlace(place, "after a slow scroll")
        retainScreenshot("more-2-scrolled")
        list.swipeUp(velocity: .fast)
        assertPlace(place, "after a fast scroll")
        list.swipeDown(velocity: .fast)
        list.swipeDown(velocity: .fast)
        assertPlace(place, "after the large title expanded again")

        // Half a collapse is where the old button was between two places.
        let middle = list.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.6))
        middle.press(
            forDuration: 0.1, thenDragTo: middle.withOffset(CGVector(dx: 0, dy: -30)),
            withVelocity: .slow, thenHoldForDuration: 0.3)
        assertPlace(place, "after a small scroll")

        openAndCloseMenu()
        assertPlace(place, "after its menu closed")
    }

    func testMoreButtonKeepsItsPlaceThroughTheEditor() throws {
        endSearchIfNeeded()
        let place = more.frame

        app.staticTexts["Sample 1"].swipeRight()
        XCTAssertTrue(app.textFields["snippet-name"].waitForExistence(timeout: 3))
        app.navigationBars.buttons["Snippets"].tap()
        XCTAssertTrue(more.waitForExistence(timeout: 3))
        assertPlace(place, "after the editor was closed")

        app.staticTexts["Sample 1"].swipeRight()
        XCTAssertTrue(app.textFields["snippet-name"].waitForExistence(timeout: 3))
        let edge = app.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0.5))
        edge.press(
            forDuration: 0.05,
            thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.5)))
        XCTAssertTrue(list.waitForExistence(timeout: 3))
        assertPlace(place, "after swiping back")
        openAndCloseMenu()
    }

    func testMoreButtonKeepsItsPlaceThroughPullToRefresh() throws {
        endSearchIfNeeded()
        let place = more.frame

        // With sync off, pulling asks before it turns anything on.
        let top = list.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.3))
        top.press(
            forDuration: 0.1,
            thenDragTo: list.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.85)))
        let notNow = app.alerts.buttons["Not Now"]
        XCTAssertTrue(notNow.waitForExistence(timeout: 3))
        notNow.tap()
        assertPlace(place, "after pull to refresh")
    }

    func testMoreButtonNeverCoversTheStatusBarWithTheKeyboardUp() throws {
        assertBelowStatusBar("after launch")
        startSearchIfNeeded()
        assertBelowStatusBar("while searching")
        retainScreenshot("more-3-search-keyboard")
        endSearchIfNeeded()
        assertBelowStatusBar("after cancelling search")
        XCTAssertTrue(more.isHittable)
        retainScreenshot("more-4-search-cancelled")

        XCUIDevice.shared.orientation = .landscapeLeft
        XCTAssertTrue(wait { self.app.frame.width > self.app.frame.height })
        assertBelowStatusBar("in landscape")
        startSearchIfNeeded()
        // On its side the phone hides the whole bar while searching.
        if more.exists { assertBelowStatusBar("while searching in landscape") }
        retainScreenshot("more-5-search-landscape")
        endSearchIfNeeded()
        assertBelowStatusBar("after cancelling search in landscape")
        XCUIDevice.shared.orientation = .portrait
        XCTAssertTrue(wait { self.app.frame.width < self.app.frame.height })
        assertBelowStatusBar("after rotating back")
        openAndCloseMenu()
    }

    private func openAndCloseMenu() {
        more.tap()
        let settings = app.buttons["Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 3), "The More menu did not open")
        XCTAssertTrue(app.buttons["Transfer"].exists)
        retainScreenshot("more-6-menu")
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.7)).tap()
        XCTAssertTrue(wait { !settings.exists })
    }

    private func startSearchIfNeeded() {
        if app.keyboards.firstMatch.exists { return }
        search.tap()
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 5))
    }

    private func endSearchIfNeeded() {
        guard app.keyboards.firstMatch.exists else { return }
        let close = app.buttons.matching(
            NSPredicate(format: "label IN {'Close', 'Cancel', 'close', 'cancel'}")).firstMatch
        XCTAssertTrue(close.waitForExistence(timeout: 3))
        close.tap()
        XCTAssertTrue(wait { !self.app.keyboards.firstMatch.exists })
    }

    private func assertPlace(
        _ place: CGRect, _ moment: String, file: StaticString = #filePath, line: UInt = #line
    ) {
        XCTAssertTrue(
            wait { self.more.exists && self.more.isHittable && self.isSame(self.more.frame, place) },
            "More moved from \(place) to \(more.exists ? "\(more.frame)" : "nowhere") \(moment)",
            file: file, line: line)
    }

    private func isSame(_ one: CGRect, _ other: CGRect) -> Bool {
        abs(one.midX - other.midX) <= 1 && abs(one.midY - other.midY) <= 1
            && abs(one.width - other.width) <= 1 && abs(one.height - other.height) <= 1
    }

    /// The button stays usable and clear of the clock, whatever the keyboard does.
    private func assertBelowStatusBar(
        _ moment: String, file: StaticString = #filePath, line: UInt = #line
    ) {
        // The keyboard and the bar move together; look only when both have arrived.
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        guard more.exists else {
            // Also what a button pushed out of the bar looks like from here.
            return XCTFail("More is gone \(moment)", file: file, line: line)
        }
        // Portrait iPhones with a Dynamic Island keep at least 54 points for the system;
        // in landscape the status bar is hidden and the bar starts at the screen's top.
        let statusBar = XCUIApplication(bundleIdentifier: "com.apple.springboard")
            .statusBars.firstMatch
        let isPortrait = app.frame.height > app.frame.width
        let systemBottom = isPortrait ? max(statusBar.exists ? statusBar.frame.maxY : 0, 54) : 0
        XCTAssertGreaterThanOrEqual(
            more.frame.minY, systemBottom, "More covers the status bar \(moment)",
            file: file, line: line)
        XCTAssertTrue(more.isHittable, "More is visible but dead \(moment)", file: file, line: line)
    }

    private func wait(_ timeout: TimeInterval = 4, until condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition() {
            if Date() >= deadline { return false }
            RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        }
        return true
    }

    private func retainScreenshot(_ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
