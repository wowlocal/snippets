#if os(macOS)
import AppKit
import CoreImage
import XCTest
@testable import Snippets_Debug

/// Drives the real "Add an Android Phone" sheet over the scripted link. The clipboard is
/// always a stand-in: the user's own is never written.
@MainActor
final class AndroidPhoneLinkMacTests: XCTestCase {
    private var link: ICloudPhoneLinkFake!
    private var parent: NSWindow!
    private var sheet: NSWindow!
    private var controller: AndroidPhoneLinkViewController!
    private var copied: [String] = []
    private var announced: [String] = []

    override func setUp() async throws {
        link = ICloudPhoneLinkFake(.manual)
        parent = NSWindow(contentRect: NSRect(x: 200, y: 200, width: 720, height: 480),
                          styleMask: [.titled, .closable], backing: .buffered, defer: false)
        parent.isReleasedWhenClosed = false
    }

    override func tearDown() async throws {
        if let sheet, let parent = sheet.sheetParent { parent.endSheet(sheet) }
        parent.close()
        settle()
        (link, parent, sheet, controller) = (nil, nil, nil, nil)
        (copied, announced) = ([], [])
    }

    // MARK: - The code

    func testTheCodeShowsAsTextAndAsAQRCodeWithThePayload() throws {
        present()
        link.set(.showing(ICloudPhoneLinkFake.code))
        link.setRemaining(581)

        XCTAssertEqual((try view("androidLink.code") as? NSTextField)?.stringValue, ICloudPhoneLinkFake.code.text)
        XCTAssertEqual((try view("androidLink.countdown") as? NSTextField)?.stringValue, "Expires in 9:41")
        XCTAssertTrue(texts.contains(ICloudPhoneLinkText.waiting))
        XCTAssertTrue(texts.contains(ICloudPhoneLinkText.warning))

        // From what is drawn on a dark sheet, not from the image it was given.
        sheet.appearance = NSAppearance(named: .darkAqua)
        let qr = try XCTUnwrap(try view("androidLink.qr") as? NSImageView)
        XCTAssertEqual(qr.frame.size, qr.image?.size, "drawn at its own size, so modules stay sharp")
        XCTAssertEqual(try decodeQR(drawn(qr)), ICloudPhoneLinkFake.code.qrPayload)
    }

    func testTheCodeLeavesTheViewWithItsState() throws {
        present()
        for next in [ICloudPhoneLinkState.linked, .expired, .failed(.replaced), .failed(.syncChanged)] {
            link.set(.showing(ICloudPhoneLinkFake.code))
            XCTAssertTrue(showsCode)
            link.set(next)
            XCTAssertFalse(showsCode, "\(next)")
        }
        link.set(.showing(ICloudPhoneLinkFake.code))
        press("androidLink.close")
        settle()
        XCTAssertFalse(showsCode, "after closing")
    }

    func testCopyUsesTheConcealedClipboard() throws {
        present()
        let menuItem = NSMenuItem(title: "Copy", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        XCTAssertFalse(controller.validateMenuItem(menuItem))
        controller.copy(nil)
        XCTAssertEqual(copied, [], "there is nothing to copy before a code shows")

        link.set(.showing(ICloudPhoneLinkFake.code))
        let confirmation = try XCTUnwrap(labels.first { $0.stringValue == GitSyncSetup.recoveryCodeCopied })
        XCTAssertEqual(confirmation.alphaValue, 0)
        press("androidLink.copy")
        XCTAssertEqual(copied, [ICloudPhoneLinkFake.code.text])
        XCTAssertEqual(confirmation.alphaValue, 1)
        XCTAssertTrue(controller.validateMenuItem(menuItem))
        // Command-C finds its way to the sheet with nothing in it focused.
        XCTAssertTrue(sheet.makeFirstResponder(nil))
        XCTAssertTrue(sheet.tryToPerform(#selector(NSText.copy(_:)), with: nil))
        XCTAssertEqual(copied.count, 2)
        XCTAssertEqual((try view("androidLink.code") as? NSTextField)?.isSelectable, false,
                       "selecting would copy the code without the markers")

        let pasteboard = NSPasteboard(name: .init("AndroidPhoneLinkMacTests-\(UUID().uuidString)"))
        defer { pasteboard.releaseGlobally() }
        MacGitSyncViewController.copyConcealed("text", to: pasteboard)
        XCTAssertEqual(pasteboard.string(forType: .string), "text")
        XCTAssertNotNil(pasteboard.data(forType: .init("org.nspasteboard.ConcealedType")))
        XCTAssertNotNil(pasteboard.data(forType: .init("org.nspasteboard.TransientType")))
    }

    // MARK: - States

    func testExplanationEnablesCreateOnlyWhenReady() throws {
        present()
        XCTAssertEqual(link.calls, ["open"])
        XCTAssertTrue(try button("androidLink.create").isEnabled)
        XCTAssertFalse(texts.contains(ICloudPhoneLinkText.noSecureSnippets))

        link.set(.explain(.ready(hasSecureSnippets: false)))
        XCTAssertTrue(try button("androidLink.create").isEnabled)
        XCTAssertTrue(texts.contains(ICloudPhoneLinkText.noSecureSnippets))

        for blocker in ICloudPhoneLinkBlocker.allCases {
            link.set(.explain(.blocked(blocker)))
            XCTAssertFalse(try button("androidLink.create").isEnabled)
            XCTAssertTrue(texts.contains(ICloudPhoneLinkText.message(for: blocker)))
        }

        link.set(.explain(.ready(hasSecureSnippets: true)))
        press("androidLink.create")
        XCTAssertEqual(link.calls, ["open", "createCode"])
        XCTAssertEqual(link.state, .authenticating)
        XCTAssertFalse(try button("androidLink.create").isEnabled)
        link.set(.publishing)
        XCTAssertTrue(texts.contains(ICloudPhoneLinkText.publishing))
    }

    /// Each state with all its words, inside the sheet, which is exactly as tall as it needs.
    func testEveryStateFitsTheSheet() throws {
        present()
        let states: [ICloudPhoneLinkState] = [.showing(ICloudPhoneLinkFake.code), .linked, .expired]
            + ICloudPhoneLinkFailure.allCases.map { .failed($0) }
            + ICloudPhoneLinkBlocker.allCases.map { .explain(.blocked($0)) }
            + [.explain(.ready(hasSecureSnippets: false)), .authenticating, .publishing]
        for state in states {
            link.set(state)
            settle(0.02)
            let content = try XCTUnwrap(sheet.contentView)
            XCTAssertEqual(content.frame.height, content.fittingSize.height, accuracy: 1, "\(state)")
            XCTAssertEqual(content.frame.width, AndroidPhoneLinkViewController.sheetWidth, accuracy: 1)
            for label in labels {
                let frame = label.convert(label.bounds, to: content)
                XCTAssertTrue(content.bounds.insetBy(dx: 20, dy: 20).contains(frame),
                              "\(state): “\(label.stringValue)” is clipped")
                XCTAssertGreaterThanOrEqual(label.frame.height + 1, label.sizeThatFits(
                    NSSize(width: label.frame.width, height: .greatestFiniteMagnitude)).height)
            }
        }
        link.set(.failed(.storageFull))
        XCTAssertTrue(texts.contains(ICloudPhoneLinkText.title(for: .storageFull)))
        XCTAssertTrue(texts.contains(ICloudPhoneLinkText.message(for: .storageFull)))
        press("androidLink.retry")
        XCTAssertEqual(link.calls.last, "createCode")
    }

    func testReturnAndEscape() throws {
        present()
        XCTAssertEqual(try button("androidLink.create").keyEquivalent, "\r")
        XCTAssertEqual(try button("androidLink.close").keyEquivalent, "\u{1b}")
        link.set(.showing(ICloudPhoneLinkFake.code))
        XCTAssertFalse(buttons.contains { $0.keyEquivalent == "\r" }, "Return must not withdraw a code")
        link.set(.expired)
        XCTAssertEqual(try button("androidLink.retry").keyEquivalent, "\r")
        link.set(.linked)
        XCTAssertEqual(try button("androidLink.done").keyEquivalent, "\r")
        try pressEscape()
        settle()
        XCTAssertNil(parent.attachedSheet)
        XCTAssertEqual(link.calls, ["open", "close"])
    }

    func testTheDisplayStaysAwakeOnlyWhileTheCodeShows() {
        present()
        XCTAssertFalse(controller.keepsDisplayAwake)
        link.set(.publishing)
        XCTAssertFalse(controller.keepsDisplayAwake)
        link.set(.showing(ICloudPhoneLinkFake.code))
        XCTAssertTrue(controller.keepsDisplayAwake)
        link.set(.expired)
        XCTAssertFalse(controller.keepsDisplayAwake)
        link.set(.showing(ICloudPhoneLinkFake.code))
        press("androidLink.close")
        XCTAssertFalse(controller.keepsDisplayAwake)
    }

    func testVoiceOverHearsStatesAndTwoCountdownMarks() throws {
        present()
        link.set(.showing(ICloudPhoneLinkFake.code))
        let code = try view("androidLink.code") as? NSTextField
        XCTAssertEqual(code?.accessibilityValueDescription()?.hasPrefix("M 2 G T dash 5 8 X 4 dash"), true)
        announced = []
        for seconds in [302, 301, 299, 298, 61, 60, 59, 1] { link.setRemaining(seconds) }
        XCTAssertEqual(announced, ["Expires in 4:59", "Expires in 1:00"])
        link.set(.expired)
        XCTAssertEqual(announced.last?.hasPrefix(ICloudPhoneLinkText.expiredTitle), true)
        XCTAssertFalse(announced.contains { $0.contains(ICloudPhoneLinkFake.code.text) })
    }

    // MARK: - Ways out

    func testEveryWayOutWithdrawsTheCodeOnce() {
        let ways: [(String, () -> Void)] = [
            ("Close", { self.press("androidLink.close") }),
            ("Command-W", {
                let item = NSMenuItem(title: "Close", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
                XCTAssertTrue(self.sheet.validateUserInterfaceItem(item), "the menu item is enabled")
                self.sheet.performClose(nil)
            }),
            ("closing Settings", { self.parent.close() }),
            ("hiding to the menu bar", { self.sheet.orderOut(nil) }),
            ("quitting", {
                NotificationCenter.default.post(name: NSApplication.willTerminateNotification, object: nil)
            }),
        ]
        for (name, leave) in ways {
            link = ICloudPhoneLinkFake(.manual)
            present()
            link.set(.showing(ICloudPhoneLinkFake.code))
            leave()
            settle()
            XCTAssertEqual(link.calls.filter { $0 == "close" }.count, 1, name)
            XCTAssertNil(link.onStateChange, name)
            XCTAssertFalse(controller.keepsDisplayAwake, name)
            XCTAssertNil(sheet.sheetParent, name)
            XCTAssertFalse(sheet.isVisible, name)
        }
    }

    func testTheSheetDoesNotKeepSnippetsFromQuitting() {
        present()
        XCTAssertFalse(sheet.preventsApplicationTerminationWhenModal)
    }

    // MARK: - Settings

    func testSettingsOffersTheButtonAndTheSearchEntryOnlyWhenTheLinkIsOffered() throws {
        let app = try XCTUnwrap(NSApp.delegate as? AppDelegate)
        let previous = app.androidPhoneLink
        let previousOverride = SyncCoordinator.runtimeEnabledOverride
        SyncCoordinator.runtimeEnabledOverride = true
        defer {
            app.androidPhoneLink = previous
            SyncCoordinator.runtimeEnabledOverride = previousOverride
        }
        for offered in [false, true] {
            let fake = ICloudPhoneLinkFake(offered ? .manual : .notOffered)
            app.androidPhoneLink = fake
            let settings = SettingsWindowController()
            let window = try XCTUnwrap(settings.window)
            defer { window.close() }
            settings.showSyncSettings()
            settle(0.4)

            let shown = views(in: try XCTUnwrap(window.contentView)).compactMap { $0 as? NSButton }
                .filter { !$0.isHiddenOrHasHiddenAncestor }
            let add = shown.first { $0.title == ICloudPhoneLinkText.rowTitle }
            XCTAssertEqual(add != nil, offered)
            XCTAssertEqual(try searchFinds(ICloudPhoneLinkText.title, for: "android", in: window), offered)

            guard let add else { continue }
            let syncNow = try XCTUnwrap(shown.first { $0.title == "Sync Now" })
            XCTAssertTrue(syncNow.superview === add.superview)
            XCTAssertGreaterThan(add.frame.minX, syncNow.frame.maxX)
            XCTAssertEqual(add.frame.midY, syncNow.frame.midY, accuracy: 1)
            add.performClick(nil)
            settle()
            let sheet = try XCTUnwrap(window.attachedSheet)
            XCTAssertTrue(sheet.contentViewController is AndroidPhoneLinkViewController)
            fake.set(.showing(ICloudPhoneLinkFake.code))
            window.close()
            settle()
            XCTAssertEqual(fake.calls, ["open", "close"])
        }
    }

    // MARK: - Helpers

    private func present() {
        parent.orderFront(nil)
        sheet = AndroidPhoneLinkViewController.present(on: parent, link: link)
        controller = sheet.contentViewController as? AndroidPhoneLinkViewController
        controller.copyToPasteboard = { [weak self] in self?.copied.append($0) }
        controller.announce = { [weak self] in self?.announced.append($0) }
        settle()
    }

    private func settle(_ seconds: TimeInterval = 0.5) {
        RunLoop.main.run(until: Date().addingTimeInterval(seconds))
    }

    private func views(in root: NSView) -> [NSView] {
        [root] + root.subviews.flatMap { views(in: $0) }
    }

    private var shownViews: [NSView] { views(in: controller.view) }
    private var labels: [NSTextField] { shownViews.compactMap { $0 as? NSTextField } }
    private var buttons: [NSButton] { shownViews.compactMap { $0 as? NSButton } }
    private var texts: [String] { labels.map(\.stringValue) }

    private var showsCode: Bool {
        texts.contains { $0.contains(ICloudPhoneLinkFake.code.text) }
            || shownViews.contains { $0.accessibilityIdentifier() == "androidLink.qr" }
    }

    private func view(_ identifier: String) throws -> NSView {
        try XCTUnwrap(shownViews.first { $0.accessibilityIdentifier() == identifier }, identifier)
    }

    private func button(_ identifier: String) throws -> NSButton {
        try XCTUnwrap(try view(identifier) as? NSButton)
    }

    private func press(_ identifier: String) {
        do { try button(identifier).performClick(nil) } catch { XCTFail("\(error)") }
    }

    private func pressEscape() throws {
        sheet.sendEvent(try XCTUnwrap(NSEvent.keyEvent(
            with: .keyDown, location: .zero, modifierFlags: [], timestamp: ProcessInfo.processInfo.systemUptime,
            windowNumber: sheet.windowNumber, context: nil, characters: "\u{1b}",
            charactersIgnoringModifiers: "\u{1b}", isARepeat: false, keyCode: 53)))
    }

    private func drawn(_ view: NSView) throws -> CGImage {
        let rep = try XCTUnwrap(view.bitmapImageRepForCachingDisplay(in: view.bounds))
        view.cacheDisplay(in: view.bounds, to: rep)
        return try XCTUnwrap(rep.cgImage)
    }

    private func decodeQR(_ image: CGImage) throws -> String? {
        let detector = try XCTUnwrap(CIDetector(ofType: CIDetectorTypeQRCode, context: nil))
        return (detector.features(in: CIImage(cgImage: image)).first as? CIQRCodeFeature)?.messageString
    }

    private func searchFinds(_ title: String, for query: String, in window: NSWindow) throws -> Bool {
        let item = try XCTUnwrap(window.toolbar?.items.compactMap { $0 as? NSSearchToolbarItem }.first)
        item.beginSearchInteraction()
        settle(0.1)
        item.searchField.stringValue = query
        item.searchField.delegate?.controlTextDidChange?(
            Notification(name: NSControl.textDidChangeNotification, object: item.searchField))
        settle(0.1)
        defer {
            item.searchField.stringValue = ""
            item.searchField.delegate?.controlTextDidChange?(
                Notification(name: NSControl.textDidChangeNotification, object: item.searchField))
            item.endSearchInteraction()
        }
        return NSApp.windows.compactMap(\.contentViewController)
            .filter { String(describing: type(of: $0)).contains("SettingsSearchResultsViewController") }
            .filter { $0.view.window?.isVisible == true }
            .contains { views(in: $0.view).contains { ($0 as? NSTextField)?.stringValue == title } }
    }
}
#endif
