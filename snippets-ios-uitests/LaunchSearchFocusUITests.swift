import XCTest

/// A launch by the icon starts in the library's search field, on iPhone and iPad.
final class LaunchSearchFocusUITests: XCTestCase {
    private var app: XCUIApplication!
    private var isPhone = false
    private var search: XCUIElement {
        app.searchFields[isPhone ? "phone-snippet-search" : "snippet-search"]
    }
    private var list: XCUIElement {
        app.tables[isPhone ? "phone-snippet-list" : "snippet-list"]
    }

    override func setUpWithError() throws {
        continueAfterFailure = false
        XCUIDevice.shared.orientation = .portrait
        addTeardownBlock { XCUIDevice.shared.orientation = .portrait }
        app = XCUIApplication()
        app.launchArguments = ["--ui-testing-reset", "--ui-testing-sample-library"]
    }

    func testLaunchFocusesSearchAndTheFirstTapOnARowWorks() throws {
        launch()
        assertSearchHasTheKeyboard()
        retainScreenshot("launch-1-focused")

        app.staticTexts["Sample 2"].firstMatch.tap()
        if isPhone {
            XCTAssertTrue(app.staticTexts["Copied “Sample 2”."].waitForExistence(timeout: 3))
            retainScreenshot("launch-2-first-tap")
        } else {
            let name = app.textFields["snippet-name"]
            XCTAssertTrue(wait { name.value as? String == "Sample 2" })
            XCTAssertTrue(wait { !self.searchIsFocused })
            retainScreenshot("launch-2-first-tap")
        }
    }

    func testTypingRightAfterLaunchSearches() throws {
        launch()
        assertSearchHasTheKeyboard()
        app.typeText("Sample 17")
        XCTAssertTrue(wait { !self.list.staticTexts["Sample 2"].exists })
        XCTAssertTrue(list.staticTexts["Sample 17"].exists)
    }

    func testDraggingTheListHidesTheKeyboard() throws {
        launch()
        assertSearchHasTheKeyboard()
        dragList()
        XCTAssertTrue(wait { !self.app.keyboards.firstMatch.exists })
        XCTAssertFalse(searchIsFocused)
        retainScreenshot("launch-3-dragged")
    }

    func testCreatingAndFilteringStayReachableAfterLaunch() throws {
        launch()
        assertSearchHasTheKeyboard()
        if isPhone {
            let filter = app.buttons["phone-search-tag-filter"]
            XCTAssertTrue(filter.isHittable)
            filter.tap()
            XCTAssertTrue(app.cells.staticTexts["Even"].firstMatch.waitForExistence(timeout: 3))
            app.terminate()
            launch()
            assertSearchHasTheKeyboard()
            let create = app.buttons["phone-search-new-snippet"]
            XCTAssertTrue(create.isHittable)
            create.tap()
        } else {
            XCTAssertTrue(libraryMore.isHittable)
            let tag = app.buttons.matching(
                NSPredicate(format: "label BEGINSWITH 'Filter by tag Even'")).firstMatch
            XCTAssertTrue(tag.isHittable)
            tag.tap()
            XCTAssertTrue(wait { !self.list.staticTexts["Sample 1"].exists })
            let create = app.buttons["new-snippet"]
            XCTAssertTrue(create.isHittable)
            create.tap()
            app.buttons["New Snippet"].tap()
        }
        let content = app.textViews["snippet-content"]
        XCTAssertTrue(content.waitForExistence(timeout: 3))
        XCTAssertTrue(wait { self.isFocused(content) }, "The new snippet takes the keyboard")
        XCTAssertFalse(searchIsFocused)
    }

    func testReturningFromTheEditorKeepsTheKeyboardDown() throws {
        launch()
        assertSearchHasTheKeyboard()
        if isPhone {
            app.staticTexts["Sample 2"].swipeRight()
            XCTAssertTrue(app.textFields["snippet-name"].waitForExistence(timeout: 3))
            app.navigationBars.buttons["Snippets"].tap()
            XCTAssertTrue(list.waitForExistence(timeout: 3))
        } else {
            app.staticTexts["Sample 2"].firstMatch.tap()
            app.textViews["snippet-content"].tap()
            app.staticTexts["Sample 3"].firstMatch.tap()
        }
        assertSearchStaysUnfocused()
        retainScreenshot("launch-4-back-from-editor")
    }

    func testReturningFromSettingsKeepsTheKeyboardDown() throws {
        launch()
        assertSearchHasTheKeyboard()
        libraryMore.tap()
        let settings = app.buttons["Settings"].firstMatch
        XCTAssertTrue(settings.waitForExistence(timeout: 3))
        settings.tap()
        let done = app.buttons["Done"].firstMatch
        XCTAssertTrue(done.waitForExistence(timeout: 5))
        done.tap()
        XCTAssertTrue(wait { !done.exists })
        assertSearchStaysUnfocused()
    }

    func testReturningFromTheBackgroundKeepsTheKeyboardDown() throws {
        launch()
        assertSearchHasTheKeyboard()
        dragList()
        XCTAssertTrue(wait { !self.searchIsFocused })
        XCUIDevice.shared.press(.home)
        XCTAssertTrue(app.wait(for: .runningBackground, timeout: 5)
            || app.state == .runningBackgroundSuspended)
        app.activate()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 5))
        assertSearchStaysUnfocused()
    }

    func testAnEmptyLibraryShowsNoKeyboard() throws {
        app.launchArguments = ["--ui-testing-reset"]
        launch()
        assertSearchStaysUnfocused()
        retainScreenshot("launch-5-empty")
    }

    func testALinkLaunchShowsItsReviewWithoutTheKeyboard() throws {
        app.open(try XCTUnwrap(URL(string: "snippets://new?content=From%20a%20link")))
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 10))
        let cancel = app.alerts.buttons["Cancel"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 10))
        isPhone = app.tables["phone-snippet-list"].exists
        XCTAssertTrue(
            app.staticTexts["Sample 1"].firstMatch.exists, "The link must start a filled library")
        XCTAssertFalse(app.keyboards.firstMatch.exists)
        retainScreenshot("launch-6-link")
        cancel.tap()
        assertSearchStaysUnfocused()
    }

    func testALinkOpenedWhileSearchHasTheKeyboardReachesTheEditor() throws {
        launch()
        assertSearchHasTheKeyboard()
        app.open(try XCTUnwrap(URL(string: "snippets://new?content=From%20a%20link")))
        let create = app.alerts.buttons["Create Disabled"]
        XCTAssertTrue(create.waitForExistence(timeout: 10))
        create.tap()
        let content = app.textViews["snippet-content"]
        XCTAssertTrue(wait { content.exists && content.value as? String == "From a link" })
        XCTAssertFalse(searchIsFocused)
    }

    /// On the iPad the editor beside the library has a More button too.
    private var libraryMore: XCUIElement {
        isPhone
            ? app.buttons["phone-library-more"]
            : app.navigationBars.containing(.searchField, identifier: "snippet-search")
                .buttons["More"]
    }

    private func launch() {
        app.launch()
        isPhone = app.tables["phone-snippet-list"].waitForExistence(timeout: 3)
        XCTAssertTrue(search.waitForExistence(timeout: 5))
    }

    /// Between two rows, so the drag never starts on the keyboard that covers the list.
    private func dragList() {
        let row = list.staticTexts["Sample 3"]
        row.press(forDuration: 0.05, thenDragTo: list.staticTexts["Sample 1"])
    }

    private var searchIsFocused: Bool { isFocused(search) }

    private func isFocused(_ element: XCUIElement) -> Bool {
        element.exists && element.value(forKey: "hasKeyboardFocus") as? Bool == true
    }

    private func assertSearchHasTheKeyboard(
        file: StaticString = #filePath, line: UInt = #line
    ) {
        XCTAssertTrue(wait { self.searchIsFocused }, "Search has no focus", file: file, line: line)
        XCTAssertTrue(
            app.keyboards.firstMatch.waitForExistence(timeout: 5), "No keyboard",
            file: file, line: line)
    }

    private func assertSearchStaysUnfocused(
        file: StaticString = #filePath, line: UInt = #line
    ) {
        XCTAssertFalse(wait(2) { self.searchIsFocused }, "Search took focus", file: file, line: line)
        XCTAssertFalse(app.keyboards.firstMatch.exists, "A keyboard is up", file: file, line: line)
    }

    private func wait(_ timeout: TimeInterval = 5, until condition: () -> Bool) -> Bool {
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
