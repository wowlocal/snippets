import UIKit

/// Decides, once per scene, whether the library's search field takes the keyboard after
/// a launch by the app's icon.
///
/// The question is asked again whenever something it depends on may have changed: the
/// first appearance, activation and a library that arrives later. The first definite
/// answer, or the first thing the user does, ends it.
struct LaunchSearchFocus {
    struct Situation {
        var isOnScreen = true
        var showsLibrary = true
        var isCovered = false
        var hasSnippets = true
        var isVoiceOverRunning = false
    }

    private(set) var isPending: Bool

    init(isPlainLaunch: Bool) {
        isPending = isPlainLaunch
    }

    mutating func shouldFocus(in situation: Situation) -> Bool {
        guard isPending, situation.isOnScreen else { return false }
        guard situation.showsLibrary, !situation.isCovered, !situation.isVoiceOverRunning else {
            isPending = false
            return false
        }
        // An empty library may only be waiting for its first fetch.
        guard situation.hasSnippets else { return false }
        isPending = false
        return true
    }

    /// The user touched or typed something, left the app, or a link arrived.
    mutating func cancel() {
        isPending = false
    }
}

extension UIScene.ConnectionOptions {
    /// False when something other than the app's icon asked for this scene.
    var isPlainLaunch: Bool {
        urlContexts.isEmpty
            && userActivities.isEmpty
            && handoffUserActivityType == nil
            && shortcutItem == nil
            && notificationResponse == nil
            && cloudKitShareMetadata == nil
    }
}

extension SnippetsRootController where Self: UIViewController {
    func focusSearchAfterLaunchIfNeeded() {
        guard launchSearchFocus.isPending else { return }
        let state = viewIfLoaded?.window?.windowScene?.activationState
        let situation = LaunchSearchFocus.Situation(
            isOnScreen: state == .foregroundActive || state == .foregroundInactive,
            showsLibrary: showsLibrary,
            isCovered: presentedViewController != nil,
            hasSnippets: !environment.store.isLibraryQuarantined
                && !environment.store.snippetsSortedForDisplay().isEmpty,
            isVoiceOverRunning: UIAccessibility.isVoiceOverRunning
        )
        if launchSearchFocus.shouldFocus(in: situation) { focusLibrarySearch() }
    }
}
