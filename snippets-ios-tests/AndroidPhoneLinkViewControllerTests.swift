import CoreImage
import UIKit
import XCTest
@testable import Snippets

/// Drives the sheet with `ICloudPhoneLinkFake`: no iCloud, no Keychain, no owner prompt.
@MainActor
final class AndroidPhoneLinkViewControllerTests: XCTestCase {
    private let code = ICloudPhoneLinkFake.code
    private var windows: [UIWindow] = []

    override func tearDown() async throws {
        for window in windows {
            window.rootViewController?.dismiss(animated: false)
            window.isHidden = true
            window.rootViewController = nil
        }
        windows = []
        UIApplication.shared.isIdleTimerDisabled = false
    }

    // MARK: - Opening and closing

    func testOpensOnceWhenItAppearsAndClosesWhenItIsDismissed() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        XCTAssertEqual(link.calls, ["open"])

        // A swipe that is let go: about to disappear, then back, never gone.
        link.set(.showing(code))
        sheet.controller.beginAppearanceTransition(false, animated: false)
        sheet.controller.beginAppearanceTransition(true, animated: false)
        sheet.controller.endAppearanceTransition()
        XCTAssertEqual(link.calls, ["open"], "the code that shows survives")
        XCTAssertNotNil(sheet.find("androidLink.code"))

        sheet.host.dismiss(animated: false)
        await settle { link.calls.last == "close" }
        XCTAssertEqual(link.calls, ["open", "close"])
        XCTAssertNil(link.onStateChange)
        XCTAssertNil(link.onCountdown)
    }

    func testClosesWhenSettingsGoesAwayUnderneath() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let host = makeHost()
        let settings = UIViewController()
        host.present(settings, animated: false)
        await settle { settings.viewIfLoaded?.window != nil }
        settings.present(AndroidPhoneLinkViewController.sheet(link: link), animated: false)
        await settle { link.calls == ["open"] }
        link.set(.showing(code))

        host.dismiss(animated: false)
        await settle { link.calls.last == "close" }
        XCTAssertEqual(link.calls, ["open", "close"])
    }

    func testClosesWhenTheSceneIsDropped() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        link.set(.showing(code))
        NotificationCenter.default.post(name: UIScene.didDisconnectNotification, object: nil)
        XCTAssertEqual(link.calls, ["open", "close"])
        XCTAssertFalse(sheet.showsCode(code))
    }

    func testCloseButtonAndDoneDismissTheSheet() async throws {
        for state in [ICloudPhoneLinkState.explain(.ready(hasSecureSnippets: true)), .linked] {
            let link = ICloudPhoneLinkFake(.manual)
            let sheet = try await present(link)
            link.set(state)
            if state == .linked {
                XCTAssertNil(sheet.controller.navigationItem.rightBarButtonItem)
                try sheet.press("androidLink.done")
            } else {
                let item = try XCTUnwrap(sheet.controller.navigationItem.rightBarButtonItem)
                XCTAssertEqual(item.accessibilityIdentifier, "androidLink.close")
                item.primaryAction?.performWithSender(nil, target: nil)
            }
            await settle { link.calls.last == "close" }
            XCTAssertEqual(link.calls, ["open", "close"])
        }
    }

    // MARK: - States

    func testExplanationOffersCreateOnlyWhenReady() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        XCTAssertEqual(sheet.controller.navigationItem.rightBarButtonItem?.title, ICloudPhoneLinkText.cancel)
        XCTAssertTrue(sheet.texts.contains(ICloudPhoneLinkText.intro))
        for step in ICloudPhoneLinkText.steps { XCTAssertTrue(sheet.texts.contains(step)) }
        XCTAssertTrue(sheet.texts.contains(ICloudPhoneLinkText.dataProtection))
        XCTAssertFalse(sheet.texts.contains(ICloudPhoneLinkText.noSecureSnippets))
        XCTAssertTrue(try sheet.button("androidLink.create").isEnabled)

        link.set(.explain(.ready(hasSecureSnippets: false)))
        XCTAssertTrue(sheet.texts.contains(ICloudPhoneLinkText.noSecureSnippets))
        XCTAssertTrue(try sheet.button("androidLink.create").isEnabled)

        for blocker in ICloudPhoneLinkBlocker.allCases {
            link.set(.explain(.blocked(blocker)))
            XCTAssertNil(sheet.find("androidLink.create"))
            XCTAssertEqual(
                (sheet.find("androidLink.blocked") as? UILabel)?.text, ICloudPhoneLinkText.message(for: blocker))
        }
    }

    func testCreateAsksOnceAndACancelledOwnerCheckIsSilent() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        try sheet.press("androidLink.create")
        XCTAssertEqual(link.state, .authenticating)
        XCTAssertFalse(try sheet.button("androidLink.create").isEnabled)
        XCTAssertEqual(link.calls, ["open", "createCode"])

        link.set(.explain(.ready(hasSecureSnippets: true)))
        XCTAssertTrue(try sheet.button("androidLink.create").isEnabled)
        XCTAssertNil(sheet.find("androidLink.message"))
    }

    func testPublishingShowsNoCode() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        link.set(.publishing)
        XCTAssertEqual((sheet.find("androidLink.status") as? UILabel)?.text, ICloudPhoneLinkText.publishing)
        XCTAssertEqual(sheet.controller.navigationItem.rightBarButtonItem?.title, ICloudPhoneLinkText.cancel)
        XCTAssertNil(sheet.find("androidLink.code"))
        XCTAssertNil(sheet.find("androidLink.qr"))
    }

    func testShowingACodeWithItsCountdown() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        link.set(.showing(code))
        XCTAssertEqual(sheet.controller.navigationItem.rightBarButtonItem?.title, ICloudPhoneLinkText.close)
        let label = try XCTUnwrap(sheet.find("androidLink.code") as? UILabel)
        XCTAssertEqual(label.text?.replacingOccurrences(of: "\u{200B}", with: ""), code.text)
        let spoken = try XCTUnwrap(label.accessibilityAttributedLabel)
        XCTAssertEqual(spoken.string, code.text)
        XCTAssertEqual(spoken.attribute(.accessibilitySpeechSpellOut, at: 0, effectiveRange: nil) as? Bool, true)
        XCTAssertTrue(sheet.texts.contains(ICloudPhoneLinkText.warning))
        XCTAssertTrue(sheet.texts.contains(ICloudPhoneLinkText.waiting))

        let countdown = try XCTUnwrap(sheet.find("androidLink.countdown") as? UILabel)
        XCTAssertEqual(countdown.text, "Expires in 10:00")
        link.setRemaining(581)
        XCTAssertEqual(countdown.text, "Expires in 9:41")
        XCTAssertEqual(countdown.accessibilityLabel, "Expires in 9 minutes, 41 seconds")
        XCTAssertEqual(AndroidPhoneLinkViewController.spokenCountdown(60), "Expires in 1 minute")
        XCTAssertEqual(AndroidPhoneLinkViewController.spokenCountdown(1), "Expires in 1 second")
        XCTAssertEqual(AndroidPhoneLinkViewController.spokenCountdown(0), "Expires in 0 seconds")
    }

    func testTheCodeLeavesTheViewWithItsState() async throws {
        let next: [ICloudPhoneLinkState] = [
            .linked, .expired, .publishing, .explain(.ready(hasSecureSnippets: true)),
        ] + ICloudPhoneLinkFailure.allCases.map(ICloudPhoneLinkState.failed)
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        for state in next {
            link.set(.showing(code))
            XCTAssertTrue(sheet.showsCode(code))
            link.set(state)
            XCTAssertFalse(sheet.showsCode(code), "\(state)")
            XCTAssertNil(sheet.find("androidLink.qr"), "\(state)")
        }
        link.set(.showing(code))
        sheet.host.dismiss(animated: false)
        await settle { link.calls.last == "close" }
        XCTAssertFalse(sheet.showsCode(code), "closing takes the code away too")
    }

    func testOutcomes() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)

        link.set(.linked)
        XCTAssertEqual((sheet.find("androidLink.title") as? UILabel)?.text, ICloudPhoneLinkText.linkedTitle)
        XCTAssertTrue(sheet.texts.contains(ICloudPhoneLinkText.linkedFooter))
        XCTAssertNil(sheet.find("androidLink.retry"))

        link.set(.expired)
        XCTAssertEqual((sheet.find("androidLink.title") as? UILabel)?.text, ICloudPhoneLinkText.expiredTitle)
        XCTAssertEqual(try sheet.button("androidLink.retry").configuration?.title, ICloudPhoneLinkText.newCode)

        for failure in ICloudPhoneLinkFailure.allCases {
            link.set(.failed(failure))
            XCTAssertEqual(
                (sheet.find("androidLink.title") as? UILabel)?.text, ICloudPhoneLinkText.title(for: failure))
            XCTAssertEqual(
                (sheet.find("androidLink.message") as? UILabel)?.text, ICloudPhoneLinkText.message(for: failure))
            XCTAssertEqual(sheet.controller.navigationItem.rightBarButtonItem?.title, ICloudPhoneLinkText.close)
        }
        try sheet.press("androidLink.retry")
        XCTAssertEqual(link.state, .authenticating)
        XCTAssertFalse(try sheet.button("androidLink.retry").isEnabled)
    }

    func testEveryStateFillsTheColumnAtEveryTextSize() async throws {
        let states: [ICloudPhoneLinkState] = [
            .explain(.ready(hasSecureSnippets: false)), .explain(.blocked(.vaultKeyMissing)), .publishing,
            .showing(code), .linked, .expired, .failed(.account),
        ]
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        let view = try XCTUnwrap(sheet.controller.view)
        for size in [UIContentSizeCategory.extraSmall, .large, .accessibilityExtraExtraExtraLarge] {
            sheet.controller.traitOverrides.preferredContentSizeCategory = size
            sheet.controller.updateTraitsIfNeeded()
            for state in states {
                link.set(state)
                view.layoutIfNeeded()
                let room = view.safeAreaLayoutGuide.layoutFrame.insetBy(dx: 24, dy: 0)
                let column = min(room.width, 560)
                let title = sheet.find("androidLink.title") ?? sheet.find("androidLink.status")
                let content = try XCTUnwrap(title?.superview)
                XCTAssertEqual(content.frame.width, column, accuracy: 1, "\(size.rawValue) \(state)")
                for label in sheet.all.compactMap({ $0 as? UILabel }) where !label.isHidden {
                    let frame = label.convert(label.bounds, to: view)
                    XCTAssertGreaterThanOrEqual(frame.minX, room.minX - 1, label.text ?? "")
                    XCTAssertLessThanOrEqual(frame.maxX, room.maxX + 1, label.text ?? "")
                    let needed = label.sizeThatFits(CGSize(width: label.bounds.width, height: .infinity))
                    XCTAssertLessThanOrEqual(needed.height, label.bounds.height + 1, "cut off: \(label.text ?? "")")
                }
            }
        }
    }

    func testTurningThePhoneRearrangesTheCodeAndTurnsBack() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        link.set(.showing(code))
        link.setRemaining(300)
        try sheet.press("androidLink.copy")
        for sizeClass in [UIUserInterfaceSizeClass.regular, .compact, .regular] {
            sheet.controller.traitOverrides.verticalSizeClass = sizeClass
            sheet.controller.updateTraitsIfNeeded()
            sheet.controller.view.layoutIfNeeded()
            let frames = try ["title", "instruction", "qr", "code", "copy", "copied", "countdown", "status"].map {
                let view = try XCTUnwrap(sheet.find("androidLink.\($0)"), $0)
                XCTAssertGreaterThan(view.bounds.height, 10, $0)
                return view.convert(view.bounds, to: sheet.controller.view)
            }
            for (index, frame) in frames.enumerated() {
                for other in frames[(index + 1)...] { XCTAssertFalse(frame.intersects(other)) }
            }
            let (qr, code) = (frames[2], frames[3])
            if sizeClass == .compact {
                XCTAssertLessThan(qr.maxX, code.minX, "beside each other")
            } else {
                XCTAssertLessThan(qr.maxY, code.minY, "under each other")
            }
            XCTAssertEqual((sheet.find("androidLink.countdown") as? UILabel)?.text, "Expires in 5:00")
            XCTAssertEqual(sheet.find("androidLink.copied")?.isHidden, false)
        }
    }

    func testTheSheetIsAsTallAsItsContentOnIPad() async throws {
        try XCTSkipUnless(UIDevice.current.userInterfaceIdiom == .pad, "iPhone sheets have one height")
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        let view = try XCTUnwrap(sheet.controller.view)
        let scroll = try XCTUnwrap(sheet.all.compactMap { $0 as? UIScrollView }.first)
        var heights: [CGFloat] = []
        for state in [ICloudPhoneLinkState.explain(.ready(hasSecureSnippets: true)), .showing(code), .linked] {
            link.set(state)
            func needed() -> CGFloat {
                view.layoutIfNeeded()
                return scroll.adjustedContentInset.top + scroll.contentSize.height + scroll.adjustedContentInset.bottom
            }
            for _ in 0..<500 where abs(needed() - view.bounds.height) >= 2 {
                try await Task.sleep(for: .milliseconds(10))
            }
            XCTAssertEqual(
                view.bounds.height, needed(), accuracy: 2,
                "\(state) insets \(scroll.adjustedContentInset) safe area \(view.safeAreaInsets) "
                    + "preferred \(sheet.controller.navigationController?.preferredContentSize ?? .zero) "
                    + "column \(scroll.contentSize) in \(view.bounds.size)")
            heights.append(view.bounds.height)
        }
        XCTAssertGreaterThan(heights[1], heights[0])
        XCTAssertGreaterThan(heights[1], heights[2])
    }

    // MARK: - Protection

    func testCopyHandsOutTheCodeOnlyWhileItShows() async throws {
        var copied: [String] = []
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link) { copied.append($0) }
        link.set(.showing(code))
        XCTAssertEqual(sheet.find("androidLink.copied")?.isHidden, true)
        let copy = try sheet.button("androidLink.copy")
        copy.sendActions(for: .primaryActionTriggered)
        XCTAssertEqual(copied, [code.text])
        XCTAssertEqual(sheet.find("androidLink.copied")?.isHidden, false)

        link.set(.expired)
        copy.sendActions(for: .primaryActionTriggered)
        XCTAssertEqual(copied, [code.text])
        // The default copy is `CloudSecretPasteboard`: local only, two minutes.
        let options = CloudSecretPasteboard.options(now: Date(timeIntervalSince1970: 0))
        XCTAssertEqual(options[.localOnly] as? Bool, true)
        XCTAssertEqual(options[.expirationDate] as? Date, Date(timeIntervalSince1970: 120))
    }

    func testTheCodeIsHiddenInTheAppSwitcherAndThePhoneIsNotLookedForInTheBackground() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        link.set(.showing(code))
        let center = NotificationCenter.default
        func hidden() -> [Bool?] { ["androidLink.code", "androidLink.qr"].map { sheet.find($0)?.isHidden } }
        XCTAssertEqual(hidden(), [false, false])

        center.post(name: UIApplication.willResignActiveNotification, object: nil)
        XCTAssertEqual(hidden(), [true, true])
        XCTAssertEqual(link.calls, ["open"])
        center.post(name: UIApplication.didEnterBackgroundNotification, object: nil)
        center.post(name: UIApplication.willEnterForegroundNotification, object: nil)
        XCTAssertEqual(link.calls, ["open", "hidden", "visible"])
        XCTAssertEqual(hidden(), [true, true], "not before the app is active")
        center.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        XCTAssertEqual(hidden(), [false, false])

        // A code that arrives while the owner prompt still covers the app.
        center.post(name: UIApplication.willResignActiveNotification, object: nil)
        link.set(.publishing)
        link.set(.showing(code))
        XCTAssertEqual(hidden(), [true, true])
        center.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        XCTAssertEqual(hidden(), [false, false])
    }

    func testTheCodeIsHiddenFromRecordings() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        link.set(.showing(code))
        XCTAssertEqual(sheet.find("androidLink.recording")?.isHidden, true)

        sheet.controller.traitOverrides.sceneCaptureState = .active
        sheet.controller.updateTraitsIfNeeded()
        XCTAssertEqual(sheet.find("androidLink.code")?.isHidden, true)
        XCTAssertEqual(sheet.find("androidLink.qr")?.isHidden, true)
        XCTAssertEqual(sheet.find("androidLink.recording")?.isHidden, false)

        sheet.controller.traitOverrides.sceneCaptureState = .inactive
        sheet.controller.updateTraitsIfNeeded()
        XCTAssertEqual(sheet.find("androidLink.code")?.isHidden, false)
        XCTAssertEqual(sheet.find("androidLink.recording")?.isHidden, true)
    }

    func testTheDisplayStaysAwakeOnlyWhileTheCodeShows() async throws {
        let application = UIApplication.shared
        application.isIdleTimerDisabled = false
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        link.set(.publishing)
        XCTAssertFalse(application.isIdleTimerDisabled)
        link.set(.showing(code))
        XCTAssertTrue(application.isIdleTimerDisabled)
        link.set(.expired)
        XCTAssertFalse(application.isIdleTimerDisabled)
        link.set(.showing(code))
        sheet.host.dismiss(animated: false)
        await settle { link.calls.last == "close" }
        XCTAssertFalse(application.isIdleTimerDisabled)

        // Somebody else's setting comes back as it was.
        application.isIdleTimerDisabled = true
        let second = ICloudPhoneLinkFake(.manual)
        _ = try await present(second)
        second.set(.showing(code))
        second.set(.linked)
        XCTAssertTrue(application.isIdleTimerDisabled)
    }

    // MARK: - QR code

    func testTheQRCodeHoldsThePayloadInWholePixelsWithAQuietZone() throws {
        for scale in [CGFloat(2), 3] {
            let image = try XCTUnwrap(AndroidPhoneLinkQRCode.image(for: code.qrPayload, side: 220, scale: scale))
            let bitmap = try XCTUnwrap(image.cgImage)
            XCTAssertLessThanOrEqual(image.size.width, 220)
            XCTAssertEqual(Self.decode(bitmap), [code.qrPayload])

            // The first black pixel is the corner of a finder pattern: seven modules wide,
            // and four modules in.
            let row = try Self.firstRowWithBlack(in: bitmap)
            let left = try XCTUnwrap(row.firstIndex(where: { $0 < 128 }))
            let run = row[left...].prefix(while: { $0 < 128 }).count
            XCTAssertEqual(run % 7, 0, "modules are whole pixels")
            XCTAssertEqual(left, 4 * run / 7, "four modules of quiet zone")
            XCTAssertTrue(row.allSatisfy { $0 == 0 || $0 == 255 }, "no blurred edges")
        }
    }

    func testTheQRCodeReadsFromTheScreenInLightAndDark() async throws {
        let link = ICloudPhoneLinkFake(.manual)
        let sheet = try await present(link)
        link.set(.showing(code))
        for style in [UIUserInterfaceStyle.light, .dark] {
            let view = try XCTUnwrap(sheet.controller.view)
            sheet.controller.overrideUserInterfaceStyle = style
            view.layoutIfNeeded()
            let picture = UIGraphicsImageRenderer(bounds: view.bounds).image { _ in
                view.drawHierarchy(in: view.bounds, afterScreenUpdates: true)
            }
            XCTAssertEqual(Self.decode(try XCTUnwrap(picture.cgImage)), [code.qrPayload])
        }
    }

    // MARK: - Helpers

    private struct Sheet {
        let host: UIViewController
        let controller: AndroidPhoneLinkViewController

        @MainActor var all: [UIView] {
            func below(_ view: UIView) -> [UIView] { [view] + view.subviews.flatMap(below) }
            return below(controller.view)
        }

        @MainActor var texts: [String] { all.compactMap { ($0 as? UILabel)?.text } }

        @MainActor func find(_ identifier: String) -> UIView? {
            all.first { $0.accessibilityIdentifier == identifier }
        }

        @MainActor func button(_ identifier: String) throws -> UIButton {
            try XCTUnwrap(find(identifier) as? UIButton, identifier)
        }

        @MainActor func press(_ identifier: String) throws {
            try button(identifier).sendActions(for: .primaryActionTriggered)
        }

        @MainActor func showsCode(_ code: ICloudPhoneLinkCode) -> Bool {
            all.contains { view in
                [(view as? UILabel)?.text, view.accessibilityLabel, view.accessibilityValue]
                    .contains { $0?.replacingOccurrences(of: "\u{200B}", with: "").contains(code.text) == true }
            }
        }
    }

    private func makeHost() -> UIViewController {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first!
        let window = UIWindow(windowScene: scene)
        let host = UIViewController()
        window.rootViewController = host
        window.makeKeyAndVisible()
        windows.append(window)
        return host
    }

    private func present(
        _ link: ICloudPhoneLinkFake, copyCode: @escaping @MainActor (String) -> Void = { _ in }
    ) async throws -> Sheet {
        let host = makeHost()
        let controller = AndroidPhoneLinkViewController(link: link, copyCode: copyCode)
        let navigation = UINavigationController(rootViewController: controller)
        navigation.modalPresentationStyle = .formSheet
        host.present(navigation, animated: false)
        await settle { controller.viewIfLoaded?.window != nil && link.calls == ["open"] }
        XCTAssertEqual(link.calls, ["open"])
        return Sheet(host: host, controller: controller)
    }

    private func settle(_ condition: () -> Bool) async {
        for _ in 0..<500 where !condition() { try? await Task.sleep(for: .milliseconds(10)) }
        XCTAssertTrue(condition(), "timed out")
    }

    private static func decode(_ image: CGImage) -> [String] {
        let detector = CIDetector(
            ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
        return (detector?.features(in: CIImage(cgImage: image)) ?? []).compactMap {
            ($0 as? CIQRCodeFeature)?.messageString
        }
    }

    private static func firstRowWithBlack(in image: CGImage) throws -> [UInt8] {
        var pixels = [UInt8](repeating: 0, count: image.width * image.height)
        let context = try XCTUnwrap(CGContext(
            data: &pixels, width: image.width, height: image.height, bitsPerComponent: 8,
            bytesPerRow: image.width, space: CGColorSpaceCreateDeviceGray(),
            bitmapInfo: CGImageAlphaInfo.none.rawValue))
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        let rows = stride(from: 0, to: pixels.count, by: image.width).map { Array(pixels[$0..<$0 + image.width]) }
        return try XCTUnwrap(rows.first { $0.contains { $0 < 128 } })
    }
}
