import UIKit
import XCTest
@testable import Snippets

@MainActor
final class LaunchSearchFocusTests: XCTestCase {
    private var rootURL: URL!
    private var previousSyncPreference: Any?
    private var windows: [UIWindow] = []

    override func setUpWithError() throws {
        rootURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("LaunchSearchFocusTests-\(UUID().uuidString)", isDirectory: true)
        setenv(SnippetStorageLocations.rootOverrideEnvironmentKey, rootURL.path, 1)
        previousSyncPreference = UserDefaults.standard.object(
            forKey: SyncCoordinator.enabledDefaultsKey)
        UserDefaults.standard.set(false, forKey: SyncCoordinator.enabledDefaultsKey)
        UIView.setAnimationsEnabled(false)
    }

    override func tearDownWithError() throws {
        windows.forEach { $0.isHidden = true }
        windows.removeAll()
        UIView.setAnimationsEnabled(true)
        unsetenv(SnippetStorageLocations.rootOverrideEnvironmentKey)
        UserDefaults.standard.set(
            previousSyncPreference, forKey: SyncCoordinator.enabledDefaultsKey)
        if let rootURL { try? FileManager.default.removeItem(at: rootURL) }
    }

    // MARK: The decision

    func testAPlainLaunchFocusesOnce() {
        var focus = LaunchSearchFocus(isPlainLaunch: true)
        XCTAssertTrue(focus.shouldFocus(in: .init()))
        XCTAssertFalse(focus.shouldFocus(in: .init()))
        XCTAssertFalse(focus.isPending)
    }

    func testALaunchWithARequestNeverFocuses() {
        var focus = LaunchSearchFocus(isPlainLaunch: false)
        XCTAssertFalse(focus.shouldFocus(in: .init()))
    }

    func testAnEmptyLibraryWaitsForItsSnippets() {
        var focus = LaunchSearchFocus(isPlainLaunch: true)
        XCTAssertFalse(focus.shouldFocus(in: .init(hasSnippets: false)))
        XCTAssertFalse(focus.shouldFocus(in: .init(hasSnippets: false)))
        XCTAssertTrue(focus.shouldFocus(in: .init()))
    }

    func testASceneThatIsNotOnScreenYetWaits() {
        var focus = LaunchSearchFocus(isPlainLaunch: true)
        XCTAssertFalse(focus.shouldFocus(in: .init(isOnScreen: false, showsLibrary: false)))
        XCTAssertTrue(focus.shouldFocus(in: .init()))
    }

    func testAnythingElseOnScreenEndsItForGood() {
        for situation in [
            LaunchSearchFocus.Situation(showsLibrary: false),
            .init(isCovered: true),
            .init(isVoiceOverRunning: true),
            .init(isCovered: true, hasSnippets: false),
        ] {
            var focus = LaunchSearchFocus(isPlainLaunch: true)
            XCTAssertFalse(focus.shouldFocus(in: situation), "\(situation)")
            XCTAssertFalse(focus.shouldFocus(in: .init()), "\(situation)")
        }
    }

    func testTheUsersFirstTouchEndsIt() {
        var focus = LaunchSearchFocus(isPlainLaunch: true)
        XCTAssertFalse(focus.shouldFocus(in: .init(hasSnippets: false)))
        focus.cancel()
        XCTAssertFalse(focus.shouldFocus(in: .init()))
    }

    // MARK: The library

    func testALibraryThatArrivesLaterTakesTheKeyboardOnce() throws {
        let root = makeRoot()
        root.launchSearchFocus = LaunchSearchFocus(isPlainLaunch: true)
        host(root)
        root.focusSearchAfterLaunchIfNeeded()
        let search = try XCTUnwrap(root.view.launchSearchField)
        XCTAssertFalse(search.isFirstResponder, "No keyboard over an empty library")

        _ = try root.environment.store.addSnippet(name: "Arrived", content: "Later")
        XCTAssertTrue(waitUntil { search.isFirstResponder })
        drainMainRunLoop(for: 1)

        search.resignFirstResponder()
        _ = try root.environment.store.addSnippet(name: "Second", content: "Later")
        drainMainRunLoop()
        XCTAssertFalse(search.isFirstResponder, "Only once")
    }

    func testARootWithoutALaunchKeepsTheKeyboardDown() throws {
        let root = makeRoot()
        _ = try root.environment.store.addSnippet(name: "There", content: "Already")
        host(root)
        root.focusSearchAfterLaunchIfNeeded()
        drainMainRunLoop()
        XCTAssertFalse(try XCTUnwrap(root.view.launchSearchField).isFirstResponder)
    }

    func testAnAlertKeepsTheKeyboardDownForGood() throws {
        let root = makeRoot()
        root.launchSearchFocus = LaunchSearchFocus(isPlainLaunch: true)
        host(root)
        root.present(
            UIAlertController(title: "Review", message: nil, preferredStyle: .alert),
            animated: false)
        _ = try root.environment.store.addSnippet(name: "Behind", content: "The alert")
        root.dismiss(animated: false)
        drainMainRunLoop()
        root.focusSearchAfterLaunchIfNeeded()
        drainMainRunLoop()
        XCTAssertFalse(root.launchSearchFocus.isPending)
        XCTAssertFalse(try XCTUnwrap(root.view.launchSearchField).isFirstResponder)
    }

    // MARK: Helpers

    /// The root of the device the test runs on.
    private func makeRoot() -> UIViewController & SnippetsRootController {
        let environment = AppEnvironment()
        return UIDevice.current.userInterfaceIdiom == .phone
            ? PhoneRootViewController(environment: environment)
            : MainSplitViewController(environment: environment)
    }

    private func host(_ controller: UIViewController) {
        let scene = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }.first!
        let window = UIWindow(windowScene: scene)
        window.rootViewController = controller
        window.makeKeyAndVisible()
        window.layoutIfNeeded()
        windows.append(window)
        drainMainRunLoop()
    }

    private func drainMainRunLoop(for interval: TimeInterval = 0.1) {
        RunLoop.main.run(until: Date().addingTimeInterval(interval))
    }

    private func waitUntil(_ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(3)
        while !condition(), Date() < deadline {
            RunLoop.main.run(until: Date().addingTimeInterval(0.02))
        }
        return condition()
    }
}

private extension UIView {
    var launchSearchField: UISearchTextField? {
        if let field = self as? UISearchTextField { return field }
        for subview in subviews {
            if let field = subview.launchSearchField { return field }
        }
        return nil
    }
}
