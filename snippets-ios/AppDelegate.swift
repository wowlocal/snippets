import UIKit

@MainActor
protocol SnippetsRootController: AnyObject {
    var environment: AppEnvironment { get }
    var launchSearchFocus: LaunchSearchFocus { get set }
    /// Whether the library itself is on screen, not the editor in its place.
    var showsLibrary: Bool { get }
    func focusLibrarySearch()
    func open(_ url: URL)
    func handleEscapeBeforeSystemBehavior() -> Bool
    func handleReturnBeforeSystemBehavior() -> Bool
}

extension SnippetsRootController {
    func handleEscapeBeforeSystemBehavior() -> Bool { false }
    func handleReturnBeforeSystemBehavior() -> Bool { false }
}

/// UISearchController and UITableView can consume unmodified hardware keys before
/// responder-chain commands run. Catch Escape and Return at the window boundary
/// so their Mac-style list behavior remains reliable.
final class SnippetWindow: UIWindow {
    var onEscapePress: (() -> Bool)?
    var onReturnPress: (() -> Bool)?
    /// Runs for every finger and key that goes down, before the event is delivered.
    var onUserInput: (() -> Void)?

    private var isConsumingEscapePress = false
    private var isConsumingReturnPress = false

    override func sendEvent(_ event: UIEvent) {
        if event.allTouches?.contains(where: { $0.phase == .began }) == true
            || (event as? UIPressesEvent)?.allPresses.contains(where: { $0.phase == .began }) == true {
            onUserInput?()
        }
        guard let pressesEvent = event as? UIPressesEvent else {
            super.sendEvent(event)
            return
        }

        if let escapePress = pressesEvent.allPresses.first(where: {
            $0.key?.keyCode == .keyboardEscape
        }) {
            if isConsumingEscapePress {
                if escapePress.phase == .ended || escapePress.phase == .cancelled {
                    isConsumingEscapePress = false
                }
                return
            }

            if escapePress.phase == .began, onEscapePress?() == true {
                isConsumingEscapePress = true
                return
            }
        }

        let appModifiers: UIKeyModifierFlags = [.command, .alternate, .control, .shift]
        if let returnPress = pressesEvent.allPresses.first(where: {
            $0.key?.keyCode == .keyboardReturnOrEnter
                || $0.key?.keyCode == .keypadEnter
        }) {
            if isConsumingReturnPress {
                if returnPress.phase == .ended || returnPress.phase == .cancelled {
                    isConsumingReturnPress = false
                }
                return
            }

            if pressesEvent.modifierFlags.intersection(appModifiers).isEmpty,
               returnPress.phase == .began,
               onReturnPress?() == true {
                isConsumingReturnPress = true
                return
            }
        }

        super.sendEvent(event)
    }
}

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    let environment = AppEnvironment()

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        // CKSyncEngine is process-owned. Start before scene construction so a silent
        // CloudKit wake can restore its subscription/state without requiring visible UI.
        // Only an app on screen asks between rounds; `becameActive` turns that on.
        environment.syncCoordinator.pauseChangeChecks()
        environment.start()
        return true
    }

    nonisolated static func allowsExtensionPoint(_ identifier: UIApplication.ExtensionPointIdentifier) -> Bool {
        // UIKit has no public per-text-view switch for third-party keyboards. Secure
        // snippet bodies are editable plaintext after authentication, so allowing a
        // keyboard extension would hand every keystroke to another process. Apply the
        // platform-supported app-wide policy instead.
        identifier != .keyboard
    }

    func application(
        _ application: UIApplication,
        shouldAllowExtensionPointIdentifier extensionPointIdentifier: UIApplication.ExtensionPointIdentifier
    ) -> Bool {
        Self.allowsExtensionPoint(extensionPointIdentifier)
    }

    func application(
        _ application: UIApplication,
        configurationForConnecting connectingSceneSession: UISceneSession,
        options: UIScene.ConnectionOptions
    ) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(
            name: "Default Configuration",
            sessionRole: connectingSceneSession.role
        )
        configuration.delegateClass = SceneDelegate.self
        return configuration
    }

    func applicationDidReceiveMemoryWarning(_ application: UIApplication) {
        environment.receivedMemoryWarning()
    }
}

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var rootController: (UIViewController & SnippetsRootController)?

    static func presentsInteractiveWindow(for role: UISceneSession.Role) -> Bool {
        role == .windowApplication
    }

    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        // Before iPadOS 27, UIKit may offer an external-display scene without the
        // app requesting one. Attaching our normal window to that noninteractive
        // role makes it fill the entire display and suppresses normal Stage Manager
        // behavior. Snippets has no presentation-only external-display interface.
        guard Self.presentsInteractiveWindow(for: session.role),
              let windowScene = scene as? UIWindowScene,
              let appDelegate = UIApplication.shared.delegate as? AppDelegate else { return }

        let root: UIViewController & SnippetsRootController
        if windowScene.traitCollection.userInterfaceIdiom == .phone {
            root = PhoneRootViewController(environment: appDelegate.environment)
        } else {
            root = MainSplitViewController(environment: appDelegate.environment)
        }
        let window = SnippetWindow(windowScene: windowScene)
        window.onEscapePress = { [weak root] in
            root?.handleEscapeBeforeSystemBehavior() == true
        }
        window.onReturnPress = { [weak root] in
            root?.handleReturnBeforeSystemBehavior() == true
        }
        window.onUserInput = { [weak root] in root?.launchSearchFocus.cancel() }
        root.launchSearchFocus = LaunchSearchFocus(isPlainLaunch: connectionOptions.isPlainLaunch)
        window.tintColor = AppTheme.tint
        window.rootViewController = root
        window.makeKeyAndVisible()
        self.window = window
        rootController = root
        if CommandLine.arguments.contains("--ui-testing-reset"),
           CommandLine.arguments.contains("--ui-testing-show-shortcuts"),
           let splitRoot = root as? MainSplitViewController {
            DispatchQueue.main.async {
                splitRoot.shortcutsCommand()
            }
        }

        for context in connectionOptions.urlContexts {
            root.open(context.url)
        }
    }

    func scene(_ scene: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        rootController?.launchSearchFocus.cancel()
        for context in URLContexts {
            rootController?.open(context.url)
        }
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        guard let appDelegate = UIApplication.shared.delegate as? AppDelegate else { return }
        appDelegate.environment.becameActive()
        rootController?.focusSearchAfterLaunchIfNeeded()
    }

    func sceneDidEnterBackground(_ scene: UIScene) {
        rootController?.launchSearchFocus.cancel()
        guard let appDelegate = UIApplication.shared.delegate as? AppDelegate else { return }
        let anotherWindowIsOnScreen = UIApplication.shared.connectedScenes.contains {
            $0 !== scene && ($0.activationState == .foregroundActive
                || $0.activationState == .foregroundInactive)
        }
        appDelegate.environment.enteredBackground(
            anotherWindowIsOnScreen: anotherWindowIsOnScreen)
    }
}

extension MainSplitViewController: SnippetsRootController {}
