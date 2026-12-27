import UIKit

private enum PhoneLibraryLayout {
    static let horizontalInset: CGFloat = 18
    static let headerHorizontalInset: CGFloat = 20
}

@MainActor
protocol PhoneLibraryViewControllerDelegate: AnyObject {
    func phoneLibrary(_ controller: PhoneLibraryViewController, requestedCopy id: UUID)
    func phoneLibrary(_ controller: PhoneLibraryViewController, requestedEdit id: UUID)
    func phoneLibrary(_ controller: PhoneLibraryViewController, requestedPin id: UUID)
    func phoneLibrary(_ controller: PhoneLibraryViewController, requestedDelete id: UUID)
    func phoneLibrary(_ controller: PhoneLibraryViewController, requestedDuplicate id: UUID)
    func phoneLibraryRequestedNewSnippet(_ controller: PhoneLibraryViewController)
    func phoneLibraryRequestedClipboardSnippet(_ controller: PhoneLibraryViewController)
    func phoneLibraryRequestedImport(_ controller: PhoneLibraryViewController)
    func phoneLibraryRequestedExport(_ controller: PhoneLibraryViewController)
    func phoneLibraryRequestedEncryptedBackup(_ controller: PhoneLibraryViewController)
    func phoneLibraryRequestedSync(_ controller: PhoneLibraryViewController)
    func phoneLibraryRequestedSettings(_ controller: PhoneLibraryViewController)
    func phoneLibraryRequestedConnectICloud(_ controller: PhoneLibraryViewController)
}

final class PhoneLibraryViewController: UIViewController {
    private struct Section {
        let title: String?
        let snippets: [Snippet]
    }

    private enum DefaultsKey {
        static let showedGestureCoaching = "SnippetsPhoneGestureCoachingShown"
    }

    weak var delegate: PhoneLibraryViewControllerDelegate?

    private let environment: AppEnvironment
    private let tableView = UITableView(frame: .zero, style: .grouped)
    private let searchController = UISearchController(searchResultsController: nil)
    private let emptyView = PhoneEmptyLibraryView()
    private let syncStatusHeader = UIView()
    private let syncStatusBanner = PhoneSyncStatusBanner()
    private let filterButton = UIButton(type: .system)
    private let toastPresenter = AppToastPresenter()
    private lazy var copyFeedbackGenerator = UIImpactFeedbackGenerator(style: .soft)
    private var filterItem: UIBarButtonItem?
    private lazy var moreItem = makeMoreItem()
    private var activeTagKeys = Set<String>()
    private var sections: [Section] = []
    private var syncObservation: UUID?
    /// The search text the rows were last asked for.
    private var requestedSearchText = ""
    private var pendingCoachingWorkItem: DispatchWorkItem?
    private var hasCompletedSync: Bool
    private let searchIndex = SnippetSearchIndex()
    private lazy var searchPipeline = SnippetSearchPipeline(index: searchIndex)
    private weak var activeSwipeCell: PhoneSnippetCell?

    init(environment: AppEnvironment) {
        self.environment = environment
        let activeBase = (try? environment.backendSelection.protocolLocations().baseURL)
            ?? SnippetStorageLocations.syncBaseFileURL
        hasCompletedSync = FileManager.default.fileExists(atPath: activeBase.path)
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Snippets"
        view.backgroundColor = .systemBackground
        navigationItem.largeTitleDisplayMode = .always
        navigationController?.navigationBar.prefersLargeTitles = true

        configureSearch()
        updateSearchBarItems(isSearching: false)
        configureTable()
        configureEmptyView()
        configureToolbar()

        syncObservation = environment.syncCoordinator.addStateObserver { [weak self] state in
            guard let self else { return }
            if case .idle(let lastSync) = state, lastSync != nil {
                self.hasCompletedSync = true
            }
            self.updateSyncPresentation()
            self.updateEmptyState()
        }
        // `viewWillAppear` follows immediately on first presentation and performs the
        // same reload. Doing it here as well sorted, filtered and reloaded the complete
        // library twice before the first frame.
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        navigationController?.setToolbarHidden(false, animated: animated)
        reload()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        closeActiveSwipe(animated: false)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        updateSyncHeaderLayout()
        pinEmptyLibraryToScrollEdge()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        // The editor covers the library now; an empty search has nothing to come back to.
        if (searchController.searchBar.text ?? "").isEmpty { searchController.isActive = false }
        if navigationController?.isBeingDismissed == true, let syncObservation {
            environment.syncCoordinator.removeStateObserver(syncObservation)
            self.syncObservation = nil
        }
    }

    func reload() {
        searchPipeline.cancelPending()
        let existingTags = environment.store.allTagKeys()
        activeTagKeys.formIntersection(existingTags)

        let snippets = environment.store.snippetsSortedForDisplay()
        let searchText = searchController.searchBar.text ?? ""
        requestedSearchText = searchText
        let matches: [Snippet]
        if SnippetSearchSnapshot.normalizedQuery(searchText).isEmpty {
            matches = SnippetSearchSnapshot.resultsForEmptySearch(
                in: snippets,
                activeTagKeys: activeTagKeys
            )
        } else {
            matches = searchIndex.results(
                in: snippets,
                searchText: searchText,
                activeTagKeys: activeTagKeys
            )
        }
        applySearchMatches(matches)
    }

    private func reloadSearchResults() {
        let existingTags = environment.store.allTagKeys()
        activeTagKeys.formIntersection(existingTags)

        let snippets = environment.store.snippetsSortedForDisplay()
        let searchText = searchController.searchBar.text ?? ""
        requestedSearchText = searchText
        guard !SnippetSearchSnapshot.normalizedQuery(searchText).isEmpty else {
            reload()
            return
        }
        let tagKeys = activeTagKeys
        searchPipeline.submit(
            snippets: snippets,
            searchText: searchText,
            activeTagKeys: tagKeys
        ) { [weak self] response in
            Task { @MainActor [weak self] in
                guard let self, self.searchPipeline.isCurrent(response.generation) else { return }
                self.applySearchMatches(response.snippets)
            }
        }
    }

    private func applySearchMatches(_ matches: [Snippet]) {
        sections = []
        let pinned = matches.filter(\.isPinned)
        let unpinned = matches.filter { !$0.isPinned }
        if !pinned.isEmpty {
            sections.append(Section(title: "Pinned", snippets: pinned))
        }
        if !unpinned.isEmpty {
            sections.append(Section(title: nil, snippets: unpinned))
        }

        closeActiveSwipe(animated: false)
        tableView.reloadData()
        updateFilterItem()
        updateSyncPresentation()
        updateEmptyState()
    }

    /// Restores a neutral Library before routing to content from outside the current
    /// search/filter flow (for example, after the user accepts an incoming share link).
    func clearActiveQuery() {
        searchController.searchBar.text = nil
        activeTagKeys.removeAll()
        reload()
    }

    func showCopyResult(_ result: SnippetActionService.CopyResult) {
        switch result {
        case .copied(let name, let secure):
            let detail = secure ? " Secure clipboard expires in 60 seconds." : ""
            toastPresenter.show(message: "Copied “\(name)”.\(detail)")
            copyFeedbackGenerator.impactOccurred(intensity: 0.75)
            scheduleGestureCoachingIfNeeded()
        case .empty(let name):
            toastPresenter.show(message: "“\(name)” has no content to copy.")
            copyFeedbackGenerator.impactOccurred(intensity: 0.5)
        }
    }

    func showStatus(_ message: String, actionTitle: String? = nil, action: (() -> Void)? = nil) {
        toastPresenter.show(message: message, actionTitle: actionTitle, action: action)
    }

    func selectSearch() {
        searchController.isActive = true
        searchController.searchBar.searchTextField.becomeFirstResponder()
    }

    /// Call before covering the library: UIKit gives the keyboard back on return to a
    /// search that still had it. Search itself must not end here, because UIKit drops a
    /// push that starts while a search is being dismissed.
    func releaseSearchKeyboard() {
        searchController.searchBar.searchTextField.resignFirstResponder()
    }

    /// Search leaves the title, More and the rows where they are. Only a phone on its
    /// side gives the bar's height to the rows, or the keyboard would leave none.
    private func updateSearchBarVisibility() {
        searchController.hidesNavigationBarDuringPresentation =
            traitCollection.verticalSizeClass == .compact
    }

    private func configureSearch() {
        searchController.searchResultsUpdater = self
        searchController.delegate = self
        searchController.obscuresBackgroundDuringPresentation = false
        searchController.searchBar.placeholder = "Search snippets"
        searchController.searchBar.accessibilityIdentifier = "phone-snippet-search"
        searchController.searchBar.searchTextField.accessibilityIdentifier = "phone-snippet-search"
        navigationItem.searchController = searchController
        // The large title should behave like Mail's: expanded at the scroll edge and
        // compact as soon as the library moves. Search remains in the floating toolbar.
        navigationItem.hidesSearchBarWhenScrolling = true
        navigationItem.preferredSearchBarPlacement = .integrated
        definesPresentationContext = true
        updateSearchBarVisibility()
        registerForTraitChanges([UITraitVerticalSizeClass.self]) { (library: Self, _) in
            library.updateSearchBarVisibility()
        }
    }

    /// UIKit owns this item's place in the bar through scrolling, search, rotation and
    /// navigation. It is installed once: the menu asks for its elements when it opens,
    /// so a sync state change never replaces the button or a menu that is on screen.
    private func makeMoreItem() -> UIBarButtonItem {
        let more = UIBarButtonItem(
            image: UIImage(systemName: "ellipsis"),
            menu: UIMenu(children: [
                UIDeferredMenuElement.uncached { [weak self] completion in
                    completion(self?.navigationMenuElements() ?? [])
                },
            ])
        )
        more.identifier = "more"
        more.accessibilityIdentifier = "phone-library-more"
        more.accessibilityLabel = "More"
        return more
    }

    func navigationMenuElements() -> [UIMenuElement] {
        let providerName = environment.backendSelection.provider.displayName
        let recoveryAction = environment.syncCoordinator.recoveryAction
        let needsSettings = environment.syncCoordinator.requiresSyncSettingsAttention
        let syncTitle = if let recoveryAction {
            recoveryAction.buttonTitle
        } else if needsSettings {
            "Open Sync Settings"
        } else if SyncCoordinator.isEnabled {
            "Sync Now"
        } else {
            "Connect \(providerName)"
        }
        let syncImage = recoveryAction != nil ? "exclamationmark.shield"
            : needsSettings ? "exclamationmark.triangle"
            : (SyncCoordinator.isEnabled ? "arrow.triangle.2.circlepath" : "icloud")
        return [
            UIAction(title: "New from Clipboard", image: UIImage(systemName: "doc.on.clipboard")) { [weak self] _ in
                guard let self else { return }
                self.delegate?.phoneLibraryRequestedClipboardSnippet(self)
            },
            UIMenu(title: "Transfer", image: UIImage(systemName: "arrow.left.arrow.right"), children: [
                UIAction(title: "Import", image: UIImage(systemName: "square.and.arrow.down")) { [weak self] _ in
                    guard let self else { return }
                    self.delegate?.phoneLibraryRequestedImport(self)
                },
                UIAction(title: "Export for Sharing", image: UIImage(systemName: "square.and.arrow.up")) { [weak self] _ in
                    guard let self else { return }
                    self.delegate?.phoneLibraryRequestedExport(self)
                },
                UIAction(title: "Encrypted Backup", image: UIImage(systemName: "lock.doc")) { [weak self] _ in
                    guard let self else { return }
                    self.delegate?.phoneLibraryRequestedEncryptedBackup(self)
                },
            ]),
            UIAction(
                title: syncTitle,
                image: UIImage(systemName: syncImage)
            ) { [weak self] _ in
                guard let self else { return }
                if recoveryAction != nil {
                    self.performSyncRecovery()
                } else if needsSettings {
                    self.delegate?.phoneLibraryRequestedSettings(self)
                } else if SyncCoordinator.isEnabled {
                    self.delegate?.phoneLibraryRequestedSync(self)
                } else {
                    self.delegate?.phoneLibraryRequestedConnectICloud(self)
                }
            },
            UIAction(title: "Settings", image: UIImage(systemName: "gearshape")) { [weak self] _ in
                guard let self else { return }
                self.delegate?.phoneLibraryRequestedSettings(self)
            },
        ]
    }

    private func configureToolbar() {
        var filterConfiguration = UIButton.Configuration.plain()
        filterConfiguration.image = UIImage(systemName: "line.3.horizontal.decrease.circle")
        filterConfiguration.imagePadding = 4
        filterConfiguration.contentInsets = NSDirectionalEdgeInsets(
            top: 6,
            leading: 8,
            bottom: 6,
            trailing: 8
        )
        filterButton.configuration = filterConfiguration
        filterButton.accessibilityIdentifier = "phone-tag-filter"
        filterButton.accessibilityLabel = "Filter by tags"
        filterButton.accessibilityHint = "Shows the available tag filters"
        filterButton.addAction(
            UIAction { [weak self] _ in self?.showFilters() },
            for: .touchUpInside
        )
        NSLayoutConstraint.activate([
            filterButton.widthAnchor.constraint(greaterThanOrEqualToConstant: 44),
            filterButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
        ])
        let filter = UIBarButtonItem(customView: filterButton)
        filterItem = filter

        let add = makeNewSnippetItem()
        add.accessibilityIdentifier = "phone-new-snippet"

        toolbarItems = [
            filter,
            UIBarButtonItem(systemItem: .flexibleSpace),
            navigationItem.searchBarPlacementBarButtonItem,
            UIBarButtonItem(systemItem: .flexibleSpace),
            add,
        ]
    }

    private func makeNewSnippetItem() -> UIBarButtonItem {
        UIBarButtonItem(
            image: UIImage(systemName: "plus"),
            primaryAction: UIAction { [weak self] _ in
                guard let self else { return }
                self.delegate?.phoneLibraryRequestedNewSnippet(self)
            }
        )
    }

    /// While search is active, UIKit gives its field the whole toolbar. The toolbar's
    /// other two actions move into the bar above the title until search ends.
    ///
    /// Animated, the bar turns one set of buttons into the other: their glass grows,
    /// parts and joins while the keyboard moves. The identifiers tell it which button of
    /// the new set continues one of the old.
    private func updateSearchBarItems(isSearching: Bool) {
        // Nobody has seen the old set before the library is on screen.
        let animated = viewIfLoaded?.window != nil && UIView.areAnimationsEnabled
        guard isSearching else {
            navigationItem.setLeftBarButtonItems(nil, animated: animated)
            navigationItem.setRightBarButtonItems([moreItem], animated: animated)
            return
        }
        let filter = UIBarButtonItem(
            image: UIImage(systemName: activeTagKeys.isEmpty
                ? "line.3.horizontal.decrease.circle"
                : "line.3.horizontal.decrease.circle.fill"),
            primaryAction: UIAction { [weak self] _ in self?.showFilters() }
        )
        filter.identifier = "filter"
        filter.accessibilityIdentifier = "phone-search-tag-filter"
        filter.accessibilityLabel = "Filter by tags"
        filter.accessibilityValue = filterButton.accessibilityValue
        let add = makeNewSnippetItem()
        add.identifier = "new-snippet"
        add.accessibilityIdentifier = "phone-search-new-snippet"
        navigationItem.setLeftBarButtonItems([filter], animated: animated)
        navigationItem.setRightBarButtonItems([moreItem, add], animated: animated)
    }

    private func configureTable() {
        tableView.translatesAutoresizingMaskIntoConstraints = false
        tableView.delegate = self
        tableView.dataSource = self
        tableView.backgroundColor = .clear
        tableView.contentInsetAdjustmentBehavior = .always
        tableView.keyboardDismissMode = .onDrag
        tableView.sectionHeaderTopPadding = 8
        tableView.estimatedSectionHeaderHeight = 38
        tableView.sectionHeaderHeight = UITableView.automaticDimension
        tableView.estimatedSectionFooterHeight = 0
        tableView.sectionFooterHeight = .leastNormalMagnitude
        tableView.estimatedRowHeight = 96
        tableView.rowHeight = UITableView.automaticDimension
        // PhoneSnippetCell owns its divider and horizontal geometry. UITableView can
        // rewrite cell/contentView margins while cells enter and leave the reuse queue.
        tableView.separatorStyle = .none
        tableView.insetsContentViewsToSafeArea = true
        tableView.register(PhoneSnippetCell.self, forCellReuseIdentifier: PhoneSnippetCell.reuseIdentifier)
        tableView.register(
            PhoneSectionHeaderView.self,
            forHeaderFooterViewReuseIdentifier: PhoneSectionHeaderView.reuseIdentifier
        )
        tableView.accessibilityIdentifier = "phone-snippet-list"

        let refresh = UIRefreshControl()
        refresh.addAction(UIAction { [weak self] _ in
            self?.requestedRefresh()
        }, for: .valueChanged)
        tableView.refreshControl = refresh

        syncStatusHeader.backgroundColor = .clear
        syncStatusHeader.directionalLayoutMargins = NSDirectionalEdgeInsets(
            top: 0,
            leading: PhoneLibraryLayout.headerHorizontalInset,
            bottom: 0,
            trailing: PhoneLibraryLayout.headerHorizontalInset
        )
        syncStatusBanner.onRequestRecovery = { [weak self] in
            self?.performSyncRecovery()
        }
        syncStatusHeader.addSubview(syncStatusBanner)
        NSLayoutConstraint.activate([
            syncStatusBanner.leadingAnchor.constraint(
                equalTo: syncStatusHeader.layoutMarginsGuide.leadingAnchor
            ),
            syncStatusBanner.trailingAnchor.constraint(
                lessThanOrEqualTo: syncStatusHeader.layoutMarginsGuide.trailingAnchor
            ),
            syncStatusBanner.topAnchor.constraint(equalTo: syncStatusHeader.topAnchor, constant: 2),
            syncStatusBanner.bottomAnchor.constraint(equalTo: syncStatusHeader.bottomAnchor, constant: -10),
        ])

        // The table remains underneath both bars so native iOS controls can refract its
        // content. Sync status is part of the table's content and scrolls away with it.
        view.addSubview(tableView)
        NSLayoutConstraint.activate([
            tableView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            tableView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            tableView.topAnchor.constraint(equalTo: view.topAnchor),
            tableView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        toastPresenter.install(in: view)
    }

    private func updateSyncHeaderLayout() {
        guard !syncStatusBanner.isHidden else {
            if tableView.tableHeaderView != nil {
                tableView.tableHeaderView = nil
            }
            return
        }

        let width = tableView.bounds.width
        guard width > 0 else { return }
        if tableView.tableHeaderView !== syncStatusHeader {
            syncStatusHeader.frame = CGRect(x: 0, y: 0, width: width, height: 1)
            tableView.tableHeaderView = syncStatusHeader
        }

        syncStatusHeader.bounds.size.width = width
        syncStatusHeader.setNeedsLayout()
        syncStatusHeader.layoutIfNeeded()
        let fittingSize = syncStatusHeader.systemLayoutSizeFitting(
            CGSize(width: width, height: UIView.layoutFittingCompressedSize.height),
            withHorizontalFittingPriority: .required,
            verticalFittingPriority: .fittingSizeLevel
        )
        let height = ceil(fittingSize.height)
        guard abs(syncStatusHeader.frame.width - width) > 0.5
                || abs(syncStatusHeader.frame.height - height) > 0.5 else { return }
        syncStatusHeader.frame = CGRect(x: 0, y: 0, width: width, height: height)
        // UITableView snapshots this frame when the header is assigned.
        tableView.tableHeaderView = syncStatusHeader
    }

    private func configureEmptyView() {
        emptyView.onConnect = { [weak self] in
            guard let self else { return }
            self.delegate?.phoneLibraryRequestedConnectICloud(self)
        }
        emptyView.onSync = { [weak self] in
            guard let self else { return }
            if self.environment.syncCoordinator.recoveryAction != nil {
                self.performSyncRecovery()
            } else if self.environment.syncCoordinator.requiresSyncSettingsAttention {
                self.delegate?.phoneLibraryRequestedSettings(self)
            } else {
                self.delegate?.phoneLibraryRequestedSync(self)
            }
        }
        emptyView.onClearFilters = { [weak self] in
            guard let self else { return }
            self.activeTagKeys.removeAll()
            self.reload()
            UIAccessibility.post(notification: .announcement, argument: "Tag filters cleared")
        }
    }

    private func updateFilterItem() {
        let count = activeTagKeys.count
        var configuration = filterButton.configuration ?? .plain()
        configuration.image = UIImage(
            systemName: count == 0
                ? "line.3.horizontal.decrease.circle"
                : "line.3.horizontal.decrease.circle.fill"
        )
        // The count is intentionally visible rather than encoded only by the filled
        // symbol. That makes a narrowed library apparent without opening the sheet.
        configuration.title = count == 0 ? nil : "\(count)"
        filterButton.configuration = configuration
        filterButton.accessibilityValue = count == 0
            ? "No active filters"
            : "\(count) active filter\(count == 1 ? "" : "s")"
        filterItem?.accessibilityValue = filterButton.accessibilityValue
        if let filter = navigationItem.leftBarButtonItem {
            filter.image = configuration.image
            filter.accessibilityValue = filterButton.accessibilityValue
        }
    }

    private func updateEmptyState() {
        guard sections.isEmpty else {
            tableView.isScrollEnabled = true
            tableView.backgroundView = nil
            return
        }

        // With no rows, UITableView's only vertical movement is refresh-control bounce.
        // That movement still collapses the navigation bar's large title, making an
        // otherwise static empty screen appear to have scrollable content. The nested
        // empty-state scroll view remains available for accessibility Dynamic Type.
        tableView.isScrollEnabled = false
        pinEmptyLibraryToScrollEdge()

        let libraryIsEmpty = environment.store.snippetsSortedForDisplay().isEmpty
        let hasQuery = !(searchController.searchBar.text ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        if libraryIsEmpty {
            if environment.store.isLibraryQuarantined {
                emptyView.configureLibraryRecovery(
                    syncStatus: environment.syncCoordinator.statusDescription)
            } else if isAwaitingFirstFetch {
                let recoveryAction = environment.syncCoordinator.recoveryAction
                let needsSettings = environment.syncCoordinator.requiresSyncSettingsAttention
                emptyView.configureFirstFetch(
                    syncStatus: firstFetchStatus,
                    actionTitle: recoveryAction?.buttonTitle
                        ?? (needsSettings ? "Open Sync Settings" : "Try Again"),
                    actionSymbol: recoveryAction != nil ? "exclamationmark.shield"
                        : needsSettings ? "exclamationmark.triangle" : "arrow.clockwise",
                    showsAction: !environment.syncCoordinator.state.isSyncing
                )
            } else {
                emptyView.configureEmptyLibrary(
                    offersCloud: !SyncCoordinator.isEnabled,
                    providerName: environment.backendSelection.provider.displayName,
                    syncStatus: environment.syncCoordinator.statusDescription
                )
            }
        } else if hasQuery {
            emptyView.configureNoResults(
                title: "No Results",
                message: activeTagKeys.isEmpty
                    ? "Try a different search."
                    : "Try changing the search or clearing a tag filter.",
                offersClearFilters: !activeTagKeys.isEmpty
            )
        } else {
            emptyView.configureNoResults(
                title: "No Snippets Match",
                message: "Clear a tag filter to see more snippets.",
                offersClearFilters: true
            )
        }
        tableView.backgroundView = emptyView
    }

    private func pinEmptyLibraryToScrollEdge() {
        guard sections.isEmpty, !tableView.isScrollEnabled else { return }
        let scrollEdgeY = -tableView.adjustedContentInset.top
        guard abs(tableView.contentOffset.y - scrollEdgeY) > 0.5 else { return }
        tableView.setContentOffset(CGPoint(x: 0, y: scrollEdgeY), animated: false)
    }

    private var isAwaitingFirstFetch: Bool {
        SyncCoordinator.isEnabled && !hasCompletedSync
    }

    private var firstFetchStatus: String {
        let providerName = environment.backendSelection.provider.displayName
        switch environment.syncCoordinator.state {
        case .disabled, .idle(lastSync: nil):
            return "Preparing the first \(providerName) fetch. Your local library will stay empty until it finishes."
        case .syncing:
            return "Checking \(providerName) for the library from your other devices."
        case .offline, .needsAuthentication, .needsAttention, .waitingForVault, .halted:
            return "The first fetch has not finished. \(environment.syncCoordinator.statusDescription)"
        case .idle(lastSync: _):
            return environment.syncCoordinator.statusDescription
        }
    }

    private func updateSyncPresentation() {
        let hasLocalRecovery = environment.store.isLibraryQuarantined
            || environment.syncCoordinator.recoveryAction == .checkAgain
        guard SyncCoordinator.isEnabled || hasLocalRecovery else {
            syncStatusBanner.isHidden = true
            view.setNeedsLayout()
            return
        }

        syncStatusBanner.isHidden = false
        syncStatusBanner.configure(
            state: environment.syncCoordinator.state,
            status: environment.syncCoordinator.statusDescription,
            isFirstFetch: !hasCompletedSync,
            recoveryAction: environment.syncCoordinator.recoveryAction,
            providerName: environment.backendSelection.provider.displayName
        )
        // State changes are visual only. Pull-to-refresh owns the haptic for an explicit
        // user gesture; background polling must never manufacture one by moving insets.
        view.setNeedsLayout()
    }

    private func performSyncRecovery() {
        guard let action = environment.syncCoordinator.recoveryAction,
              presentedViewController == nil else { return }

        guard action.confirmationTitle != nil else {
            environment.syncCoordinator.performRecovery(action)
            return
        }
        let alert = SyncRecoveryConfirmation.makeAlert(
            action: action,
            statusDescription: environment.syncCoordinator.statusDescription
        ) { [weak self] in
            self?.environment.syncCoordinator.performRecovery(action)
        }
        present(alert, animated: true)
    }

    private func requestedRefresh() {
        // Local quarantine exists independently of the cloud opt-in. Its Check Again
        // action must outrank the normal "enable sync" prompt.
        if environment.syncCoordinator.recoveryAction != nil {
            finishRefresh()
            performSyncRecovery()
            return
        }
        guard SyncCoordinator.isEnabled else {
            finishRefresh()
            confirmSyncEnablementForRefresh()
            return
        }

        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.finishRefresh() }
            // The request completes after the requested round (including a coalesced
            // replay). A halt no-op completes with its final state, manual refresh may
            // bypass a pending network backoff once, and an unavailable start returns
            // immediately as not-started. The spinner follows the real lifecycle.
            _ = await self.environment.syncCoordinator.requestSync(trigger: .manual)
        }
    }

    private func finishRefresh() {
        tableView.refreshControl?.endRefreshing()
    }

    private func confirmSyncEnablementForRefresh() {
        guard presentedViewController == nil else { return }
        let providerName = environment.backendSelection.provider.displayName
        let alert = UIAlertController(
            title: "Turn On \(providerName) Sync?",
            message: "Pull to refresh uses \(providerName). Snippets encrypts records before uploading them, and you can turn sync off later in Settings.",
            preferredStyle: .alert
        )
        alert.addAction(UIAlertAction(title: "Not Now", style: .cancel))
        alert.addAction(UIAlertAction(title: "Turn On", style: .default) { [weak self] _ in
            guard let self else { return }
            self.delegate?.phoneLibraryRequestedConnectICloud(self)
        })
        present(alert, animated: true)
    }

    private func showFilters() {
        releaseSearchKeyboard()
        let controller = PhoneTagFilterViewController(
            tags: environment.store.tagUsage(),
            activeKeys: activeTagKeys
        )
        controller.onChange = { [weak self] keys in
            self?.activeTagKeys = keys
            self?.reload()
        }
        let navigation = UINavigationController(rootViewController: controller)
        navigation.modalPresentationStyle = .pageSheet
        if let sheet = navigation.sheetPresentationController {
            sheet.detents = [.medium(), .large()]
            sheet.prefersGrabberVisible = true
        }
        present(navigation, animated: true)
    }

    private func snippet(at indexPath: IndexPath) -> Snippet {
        sections[indexPath.section].snippets[indexPath.row]
    }

    private func closeActiveSwipe(animated: Bool, excluding cell: PhoneSnippetCell? = nil) {
        guard let activeSwipeCell, activeSwipeCell !== cell else { return }
        activeSwipeCell.closeSwipe(animated: animated)
        self.activeSwipeCell = nil
    }

    private func scheduleGestureCoachingIfNeeded() {
        guard !UserDefaults.standard.bool(forKey: DefaultsKey.showedGestureCoaching) else { return }
        UserDefaults.standard.set(true, forKey: DefaultsKey.showedGestureCoaching)
        pendingCoachingWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            self?.toastPresenter.show(
                message: "Tip: swipe right to edit. Swipe left to pin or delete.",
                duration: 5
            )
        }
        pendingCoachingWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.4, execute: workItem)
    }

    private func contextMenu(for snippet: Snippet) -> UIMenu {
        let isSecure = environment.store.isSecure(snippet.id)
        var actions: [UIMenuElement] = [
            UIAction(title: "Copy", image: UIImage(systemName: isSecure ? "faceid" : "doc.on.doc")) { [weak self] _ in
                guard let self else { return }
                self.delegate?.phoneLibrary(self, requestedCopy: snippet.id)
            },
            UIAction(title: "Edit", image: UIImage(systemName: "pencil")) { [weak self] _ in
                guard let self else { return }
                self.delegate?.phoneLibrary(self, requestedEdit: snippet.id)
            },
            UIAction(
                title: snippet.isPinned ? "Unpin" : "Pin",
                image: UIImage(systemName: snippet.isPinned ? "pin.slash" : "pin")
            ) { [weak self] _ in
                guard let self else { return }
                self.delegate?.phoneLibrary(self, requestedPin: snippet.id)
            },
        ]
        if !isSecure {
            actions.append(UIAction(title: "Duplicate", image: UIImage(systemName: "plus.square.on.square")) { [weak self] _ in
                guard let self else { return }
                self.delegate?.phoneLibrary(self, requestedDuplicate: snippet.id)
            })
        }
        actions.append(UIAction(title: "Delete", image: UIImage(systemName: "trash"), attributes: .destructive) { [weak self] _ in
            guard let self else { return }
            self.delegate?.phoneLibrary(self, requestedDelete: snippet.id)
        })
        return UIMenu(children: actions)
    }
}

extension PhoneLibraryViewController: UISearchResultsUpdating {
    func updateSearchResults(for searchController: UISearchController) {
        // This also runs when search only gains or loses focus. Reloading then would
        // take a row from under the finger that tapped it.
        guard (searchController.searchBar.text ?? "") != requestedSearchText else { return }
        reloadSearchResults()
    }
}

extension PhoneLibraryViewController: UISearchControllerDelegate {
    func willPresentSearchController(_ searchController: UISearchController) {
        updateSearchBarItems(isSearching: true)
    }

    func willDismissSearchController(_ searchController: UISearchController) {
        updateSearchBarItems(isSearching: false)
    }
}

extension PhoneLibraryViewController: UITableViewDataSource, UITableViewDelegate {
    func scrollViewWillBeginDragging(_ scrollView: UIScrollView) {
        closeActiveSwipe(animated: true)
    }

    func numberOfSections(in tableView: UITableView) -> Int { sections.count }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        sections[section].snippets.count
    }

    func tableView(
        _ tableView: UITableView,
        viewForHeaderInSection section: Int
    ) -> UIView? {
        guard let title = sections[section].title else { return nil }
        let header = tableView.dequeueReusableHeaderFooterView(
            withIdentifier: PhoneSectionHeaderView.reuseIdentifier
        ) as! PhoneSectionHeaderView
        header.configure(title: title)
        return header
    }

    func tableView(_ tableView: UITableView, heightForHeaderInSection section: Int) -> CGFloat {
        sections[section].title == nil
            ? .leastNormalMagnitude
            : UITableView.automaticDimension
    }

    func tableView(_ tableView: UITableView, estimatedHeightForHeaderInSection section: Int) -> CGFloat {
        sections[section].title == nil ? 0 : 38
    }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(
            withIdentifier: PhoneSnippetCell.reuseIdentifier,
            for: indexPath
        ) as! PhoneSnippetCell
        let snippet = snippet(at: indexPath)
        cell.configure(
            snippet: snippet,
            isSecure: environment.store.isSecure(snippet.id),
            showsSeparator: indexPath.row < sections[indexPath.section].snippets.count - 1
        )
        cell.swipeDelegate = self
        cell.accessibilityCustomActions = [
            UIAccessibilityCustomAction(name: "Copy") { [weak self] _ in
                guard let self else { return false }
                self.delegate?.phoneLibrary(self, requestedCopy: snippet.id)
                return true
            },
            UIAccessibilityCustomAction(name: "Edit") { [weak self] _ in
                guard let self else { return false }
                self.delegate?.phoneLibrary(self, requestedEdit: snippet.id)
                return true
            },
            UIAccessibilityCustomAction(name: snippet.isPinned ? "Unpin" : "Pin") { [weak self] _ in
                guard let self else { return false }
                self.delegate?.phoneLibrary(self, requestedPin: snippet.id)
                return true
            },
            UIAccessibilityCustomAction(name: "Delete") { [weak self] _ in
                guard let self else { return false }
                self.delegate?.phoneLibrary(self, requestedDelete: snippet.id)
                return true
            },
        ]
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        delegate?.phoneLibrary(self, requestedCopy: snippet(at: indexPath).id)
    }

    func tableView(_ tableView: UITableView, shouldHighlightRowAt indexPath: IndexPath) -> Bool {
        guard activeSwipeCell != nil else { return true }
        closeActiveSwipe(animated: true)
        return false
    }

    func tableView(_ tableView: UITableView, didHighlightRowAt indexPath: IndexPath) {
        copyFeedbackGenerator.prepare()
    }

    func tableView(
        _ tableView: UITableView,
        contextMenuConfigurationForRowAt indexPath: IndexPath,
        point: CGPoint
    ) -> UIContextMenuConfiguration? {
        let snippet = snippet(at: indexPath)
        return UIContextMenuConfiguration(identifier: snippet.id as NSUUID, previewProvider: nil) { [weak self] _ in
            self?.contextMenu(for: snippet)
        }
    }

}

extension PhoneLibraryViewController: PhoneSnippetCellSwipeDelegate {
    func phoneSnippetCellWillBeginSwipe(_ cell: PhoneSnippetCell) {
        closeActiveSwipe(animated: true, excluding: cell)
        activeSwipeCell = cell
    }

    func phoneSnippetCellDidCloseSwipe(_ cell: PhoneSnippetCell) {
        if activeSwipeCell === cell {
            activeSwipeCell = nil
        }
    }

    func phoneSnippetCell(
        _ cell: PhoneSnippetCell,
        requested action: PhoneSnippetSwipeAction
    ) {
        guard let indexPath = tableView.indexPath(for: cell) else { return }
        let snippet = snippet(at: indexPath)
        switch action {
        case .edit:
            delegate?.phoneLibrary(self, requestedEdit: snippet.id)
        case .pin:
            delegate?.phoneLibrary(self, requestedPin: snippet.id)
        case .delete:
            delegate?.phoneLibrary(self, requestedDelete: snippet.id)
        }
    }
}

private final class PhoneSectionHeaderView: UITableViewHeaderFooterView {
    static let reuseIdentifier = "PhoneSectionHeaderView"

    private let titleLabel = UILabel()

    override init(reuseIdentifier: String?) {
        super.init(reuseIdentifier: reuseIdentifier)
        backgroundConfiguration = .clear()
        contentView.backgroundColor = .clear

        titleLabel.translatesAutoresizingMaskIntoConstraints = false
        titleLabel.font = AppTheme.scaledFont(
            size: 14,
            weight: .semibold,
            textStyle: .subheadline
        )
        titleLabel.adjustsFontForContentSizeCategory = true
        titleLabel.textColor = .secondaryLabel
        titleLabel.accessibilityIdentifier = "phone-section-title"
        contentView.addSubview(titleLabel)
        NSLayoutConstraint.activate([
            titleLabel.leadingAnchor.constraint(
                equalTo: contentView.leadingAnchor,
                constant: PhoneLibraryLayout.horizontalInset
            ),
            titleLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: contentView.trailingAnchor,
                constant: -PhoneLibraryLayout.horizontalInset
            ),
            titleLabel.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 14),
            titleLabel.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -7),
        ])
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func configure(title: String) {
        titleLabel.text = title
    }
}

final class PhoneSnippetCell: UITableViewCell {
    static let reuseIdentifier = "PhoneSnippetCell"
    static let actionWidth: CGFloat = 76
    static let actionSpacing: CGFloat = 8
    static let actionEdgeInset: CGFloat = 8
    static let actionSurfaceGap: CGFloat = 8
    static let highlightHorizontalInset: CGFloat = 6
    static let highlightVerticalInset: CGFloat = 4
    static let leadingActionWidth = actionEdgeInset + actionWidth + actionSurfaceGap
    static let trailingActionWidth = actionEdgeInset
        + actionWidth * 2
        + actionSpacing
        + actionSurfaceGap

    weak var swipeDelegate: PhoneSnippetCellSwipeDelegate?

    private let actionsHostView = UIView()
    private let swipeSurfaceView = UIView()
    private let editActionButton = PhoneSwipeActionButton()
    private let pinActionButton = PhoneSwipeActionButton()
    private let deleteActionButton = PhoneSwipeActionButton()
    private let leadingActionsGroup = UIStackView()
    private let trailingActionsGroup = UIStackView()
    private let highlightView = UIView()
    private let rowContentView = UIView()
    private let separatorView = UIView()
    private lazy var separatorHeightConstraint = separatorView.heightAnchor.constraint(
        equalToConstant: 0.5
    )
    private let secureSymbolView = UIImageView(image: UIImage(systemName: "lock.fill"))
    private let pinnedSymbolView = UIImageView(image: UIImage(systemName: "pin.fill"))
    private let disabledSymbolView = UIImageView(image: UIImage(systemName: "pause.circle.fill"))
    private let statusSymbols = UIStackView()
    private let nameLabel = UILabel()
    private let dateLabel = UILabel()
    private let detailLabel = UILabel()
    private let titleRow = UIStackView()
    private let tagsStack = UIStackView()
    private let tagsSpacer = UIView()
    private let tagPillLabels = (0..<3).map { _ in PhoneTagPillLabel() }
    private let moreTagsLabel: UILabel = {
        let label = UILabel()
        label.font = AppTheme.scaledFont(size: 11, weight: .medium, textStyle: .caption1)
        label.adjustsFontForContentSizeCategory = true
        label.textColor = .secondaryLabel
        return label
    }()
    private let contentStack = UIStackView()
    private var settleAnimator: UIViewPropertyAnimator?
    private var restingSide: PhoneSnippetSwipeSide?
    private var revealedSide: PhoneSnippetSwipeSide?
    private var panStartLogicalOffset: CGFloat = 0
    private var latestRawLogicalOffset: CGFloat = 0
    private var interactionSide: PhoneSnippetSwipeSide?
    private var isLeadingActionArmed = false
    private let actionArmingFeedback = UIImpactFeedbackGenerator(style: .rigid)
    private lazy var swipePanGesture: UIPanGestureRecognizer = {
        let gesture = UIPanGestureRecognizer(target: self, action: #selector(handleSwipePan(_:)))
        gesture.delegate = self
        gesture.cancelsTouchesInView = true
        gesture.maximumNumberOfTouches = 1
        gesture.name = "PhoneSnippetCell.swipe"
        return gesture
    }()
    private lazy var closeSwipeTapGesture: UITapGestureRecognizer = {
        let gesture = UITapGestureRecognizer(target: self, action: #selector(handleCloseSwipeTap))
        gesture.delegate = self
        gesture.cancelsTouchesInView = true
        gesture.name = "PhoneSnippetCell.closeSwipe"
        return gesture
    }()

    var swipeSide: PhoneSnippetSwipeSide? { restingSide }

    var swipeOffset: CGFloat {
        swipeSurfaceView.transform.tx * layoutDirectionScale
    }

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        selectionStyle = .default
        backgroundColor = .clear
        contentView.backgroundColor = .clear
        automaticallyUpdatesBackgroundConfiguration = false
        backgroundConfiguration = .clear()
        selectedBackgroundView = UIView()
        selectedBackgroundView?.backgroundColor = .clear
        preservesSuperviewLayoutMargins = false
        contentView.clipsToBounds = true

        actionsHostView.translatesAutoresizingMaskIntoConstraints = false
        actionsHostView.backgroundColor = .clear
        actionsHostView.isHidden = true
        actionsHostView.accessibilityIdentifier = "phone-snippet-swipe-actions"
        actionsHostView.isAccessibilityElement = false

        swipeSurfaceView.translatesAutoresizingMaskIntoConstraints = false
        swipeSurfaceView.backgroundColor = .systemBackground
        swipeSurfaceView.accessibilityIdentifier = "phone-snippet-swipe-surface"

        editActionButton.translatesAutoresizingMaskIntoConstraints = false
        editActionButton.configure(title: "Edit", symbolName: "pencil", color: AppTheme.tint)
        editActionButton.accessibilityIdentifier = "phone-swipe-edit"
        editActionButton.addAction(UIAction { [weak self] _ in
            self?.performSwipeAction(.edit)
        }, for: .touchUpInside)

        pinActionButton.translatesAutoresizingMaskIntoConstraints = false
        pinActionButton.accessibilityIdentifier = "phone-swipe-pin"
        pinActionButton.addAction(UIAction { [weak self] _ in
            self?.performSwipeAction(.pin)
        }, for: .touchUpInside)

        deleteActionButton.translatesAutoresizingMaskIntoConstraints = false
        deleteActionButton.configure(title: "Delete", symbolName: "trash", color: .systemRed)
        deleteActionButton.accessibilityIdentifier = "phone-swipe-delete"
        deleteActionButton.addAction(UIAction { [weak self] _ in
            self?.performSwipeAction(.delete)
        }, for: .touchUpInside)

        [leadingActionsGroup, trailingActionsGroup].forEach { group in
            group.translatesAutoresizingMaskIntoConstraints = false
            group.axis = .horizontal
            group.alignment = .fill
            group.distribution = .fill
            group.spacing = Self.actionSpacing
        }
        leadingActionsGroup.addArrangedSubview(editActionButton)
        [pinActionButton, deleteActionButton].forEach(trailingActionsGroup.addArrangedSubview)

        highlightView.translatesAutoresizingMaskIntoConstraints = false
        highlightView.backgroundColor = AppTheme.selectedRow
        highlightView.layer.cornerRadius = 20
        highlightView.layer.cornerCurve = .continuous
        highlightView.alpha = 0
        highlightView.accessibilityIdentifier = "phone-snippet-highlight"
        highlightView.isAccessibilityElement = false

        rowContentView.translatesAutoresizingMaskIntoConstraints = false
        rowContentView.backgroundColor = .clear
        rowContentView.accessibilityIdentifier = "phone-snippet-row-content"

        separatorView.translatesAutoresizingMaskIntoConstraints = false
        separatorView.backgroundColor = .separator

        secureSymbolView.tintColor = AppTheme.warning
        pinnedSymbolView.tintColor = AppTheme.tint
        disabledSymbolView.tintColor = .secondaryLabel
        [secureSymbolView, pinnedSymbolView, disabledSymbolView].forEach { symbol in
            symbol.contentMode = .scaleAspectFit
            symbol.setContentHuggingPriority(.required, for: .horizontal)
            symbol.setContentCompressionResistancePriority(.required, for: .horizontal)
            NSLayoutConstraint.activate([
                symbol.widthAnchor.constraint(equalToConstant: 16),
                symbol.heightAnchor.constraint(equalToConstant: 16),
            ])
        }
        statusSymbols.axis = .horizontal
        statusSymbols.spacing = 5
        statusSymbols.alignment = .center
        [secureSymbolView, pinnedSymbolView, disabledSymbolView]
            .forEach(statusSymbols.addArrangedSubview)

        nameLabel.font = AppTheme.scaledFont(size: 17, weight: .semibold, textStyle: .headline)
        nameLabel.adjustsFontForContentSizeCategory = true
        nameLabel.numberOfLines = 1
        nameLabel.lineBreakMode = .byTruncatingTail
        nameLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)

        dateLabel.font = AppTheme.scaledFont(size: 13, textStyle: .subheadline)
        dateLabel.adjustsFontForContentSizeCategory = true
        dateLabel.textColor = .tertiaryLabel
        dateLabel.setContentHuggingPriority(.required, for: .horizontal)
        dateLabel.setContentCompressionResistancePriority(.required, for: .horizontal)
        dateLabel.accessibilityElementsHidden = true

        detailLabel.font = AppTheme.scaledFont(size: 15, textStyle: .subheadline)
        detailLabel.adjustsFontForContentSizeCategory = true
        detailLabel.textColor = .secondaryLabel
        detailLabel.numberOfLines = 2
        detailLabel.lineBreakMode = .byTruncatingTail

        tagsStack.axis = .horizontal
        tagsStack.spacing = 5
        tagsStack.alignment = .center
        tagsSpacer.setContentHuggingPriority(.defaultLow, for: .horizontal)
        tagsSpacer.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        tagPillLabels.forEach { label in
            label.isHidden = true
            tagsStack.addArrangedSubview(label)
        }
        moreTagsLabel.isHidden = true
        tagsStack.addArrangedSubview(moreTagsLabel)
        tagsStack.addArrangedSubview(tagsSpacer)

        [statusSymbols, nameLabel, dateLabel].forEach(titleRow.addArrangedSubview)
        titleRow.axis = .horizontal
        titleRow.spacing = 7
        titleRow.alignment = .center
        [titleRow, detailLabel, tagsStack].forEach(contentStack.addArrangedSubview)
        contentStack.translatesAutoresizingMaskIntoConstraints = false
        contentStack.axis = .vertical
        contentStack.spacing = 5

        contentView.addSubview(actionsHostView)
        contentView.addSubview(swipeSurfaceView)
        actionsHostView.addSubview(leadingActionsGroup)
        actionsHostView.addSubview(trailingActionsGroup)
        swipeSurfaceView.addSubview(highlightView)
        swipeSurfaceView.addSubview(rowContentView)
        swipeSurfaceView.addSubview(separatorView)
        rowContentView.addSubview(contentStack)
        swipeSurfaceView.addGestureRecognizer(swipePanGesture)
        swipeSurfaceView.addGestureRecognizer(closeSwipeTapGesture)

        NSLayoutConstraint.activate([
            actionsHostView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            actionsHostView.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            actionsHostView.topAnchor.constraint(equalTo: contentView.topAnchor),
            actionsHostView.bottomAnchor.constraint(equalTo: contentView.bottomAnchor),

            swipeSurfaceView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            swipeSurfaceView.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            swipeSurfaceView.topAnchor.constraint(equalTo: contentView.topAnchor),
            swipeSurfaceView.bottomAnchor.constraint(equalTo: contentView.bottomAnchor),

            leadingActionsGroup.leadingAnchor.constraint(
                equalTo: actionsHostView.leadingAnchor,
                constant: Self.actionEdgeInset
            ),
            leadingActionsGroup.topAnchor.constraint(
                equalTo: actionsHostView.topAnchor,
                constant: 7
            ),
            leadingActionsGroup.bottomAnchor.constraint(
                equalTo: actionsHostView.bottomAnchor,
                constant: -7
            ),
            editActionButton.widthAnchor.constraint(equalToConstant: Self.actionWidth),

            trailingActionsGroup.trailingAnchor.constraint(
                equalTo: actionsHostView.trailingAnchor,
                constant: -Self.actionEdgeInset
            ),
            trailingActionsGroup.topAnchor.constraint(
                equalTo: actionsHostView.topAnchor,
                constant: 7
            ),
            trailingActionsGroup.bottomAnchor.constraint(
                equalTo: actionsHostView.bottomAnchor,
                constant: -7
            ),
            deleteActionButton.widthAnchor.constraint(equalToConstant: Self.actionWidth),
            pinActionButton.widthAnchor.constraint(equalToConstant: Self.actionWidth),

            highlightView.leadingAnchor.constraint(
                equalTo: swipeSurfaceView.leadingAnchor,
                constant: Self.highlightHorizontalInset
            ),
            highlightView.trailingAnchor.constraint(
                equalTo: swipeSurfaceView.trailingAnchor,
                constant: -Self.highlightHorizontalInset
            ),
            highlightView.topAnchor.constraint(
                equalTo: swipeSurfaceView.topAnchor,
                constant: Self.highlightVerticalInset
            ),
            highlightView.bottomAnchor.constraint(
                equalTo: swipeSurfaceView.bottomAnchor,
                constant: -Self.highlightVerticalInset
            ),

            // Fixed anchors, rather than layoutMarginsGuide, keep every reused row on
            // exactly the same horizontal grid.
            rowContentView.leadingAnchor.constraint(
                equalTo: swipeSurfaceView.leadingAnchor,
                constant: PhoneLibraryLayout.horizontalInset
            ),
            rowContentView.trailingAnchor.constraint(
                equalTo: swipeSurfaceView.trailingAnchor,
                constant: -PhoneLibraryLayout.horizontalInset
            ),
            rowContentView.topAnchor.constraint(equalTo: swipeSurfaceView.topAnchor, constant: 12),
            rowContentView.bottomAnchor.constraint(equalTo: swipeSurfaceView.bottomAnchor, constant: -12),

            contentStack.leadingAnchor.constraint(equalTo: rowContentView.leadingAnchor),
            contentStack.trailingAnchor.constraint(equalTo: rowContentView.trailingAnchor),
            contentStack.topAnchor.constraint(equalTo: rowContentView.topAnchor),
            contentStack.bottomAnchor.constraint(equalTo: rowContentView.bottomAnchor),

            separatorView.leadingAnchor.constraint(
                equalTo: swipeSurfaceView.leadingAnchor,
                constant: PhoneLibraryLayout.horizontalInset
            ),
            separatorView.trailingAnchor.constraint(
                equalTo: swipeSurfaceView.trailingAnchor,
                constant: -PhoneLibraryLayout.horizontalInset
            ),
            separatorView.bottomAnchor.constraint(equalTo: swipeSurfaceView.bottomAnchor),
            separatorHeightConstraint,
        ])
        registerForTraitChanges([UITraitPreferredContentSizeCategory.self]) {
            (cell: PhoneSnippetCell, _: UITraitCollection) in
            cell.updateTagLayout()
        }
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        separatorHeightConstraint.constant = 1 / max(traitCollection.displayScale, 1)
    }

    override func prepareForReuse() {
        super.prepareForReuse()
        closeSwipe(animated: false)
        swipeDelegate = nil
        accessibilityCustomActions = nil
        separatorView.isHidden = false
        updateHighlight(animated: false)
    }

    override func setHighlighted(_ highlighted: Bool, animated: Bool) {
        super.setHighlighted(highlighted, animated: animated)
        updateHighlight(animated: animated)
    }

    override func setSelected(_ selected: Bool, animated: Bool) {
        super.setSelected(selected, animated: animated)
        updateHighlight(animated: animated)
    }

    func configure(snippet: Snippet, isSecure: Bool, showsSeparator: Bool) {
        backgroundColor = .clear
        contentView.backgroundColor = .clear
        pinActionButton.configure(
            title: snippet.isPinned ? "Unpin" : "Pin",
            symbolName: snippet.isPinned ? "pin.slash" : "pin",
            color: AppTheme.tint
        )
        separatorView.isHidden = !showsSeparator
        nameLabel.text = snippet.displayName
        dateLabel.text = Self.updatedText(for: snippet.updatedAt)
        secureSymbolView.isHidden = !isSecure
        pinnedSymbolView.isHidden = !snippet.isPinned
        disabledSymbolView.isHidden = snippet.isEnabled
        statusSymbols.isHidden = !isSecure && !snippet.isPinned && snippet.isEnabled

        let keyword = snippet.normalizedKeyword.isEmpty ? nil : "\\\(snippet.normalizedKeyword)"
        let firstLine = snippet.contentFirstLine
        let statePrefix = snippet.isEnabled ? "" : "Disabled · "
        if isSecure {
            detailLabel.text = statePrefix + (keyword.map { "Secure · \($0)" } ?? "Secure snippet")
        } else if let keyword, !firstLine.isEmpty {
            detailLabel.text = "\(statePrefix)\(keyword) · \(firstLine)"
        } else {
            detailLabel.text = statePrefix + (keyword ?? (firstLine.isEmpty ? "No content" : firstLine))
        }
        contentView.alpha = 1
        nameLabel.textColor = snippet.isEnabled ? .label : .secondaryLabel
        detailLabel.textColor = snippet.isEnabled ? .secondaryLabel : .tertiaryLabel

        for (index, label) in tagPillLabels.enumerated() {
            guard index < snippet.tags.count else {
                label.isHidden = true
                continue
            }
            label.configure(tag: snippet.tags[index])
            label.isHidden = false
        }
        let additionalTagCount = max(snippet.tags.count - tagPillLabels.count, 0)
        moreTagsLabel.text = additionalTagCount > 0 ? "+\(additionalTagCount)" : nil
        moreTagsLabel.isHidden = additionalTagCount == 0
        tagsStack.isHidden = snippet.tags.isEmpty
        updateTagLayout()

        isAccessibilityElement = true
        accessibilityTraits = .button
        accessibilityLabel = snippet.displayName
        accessibilityValue = [
            isSecure ? "Secure" : "Standard",
            snippet.isPinned ? "Pinned" : nil,
            snippet.isEnabled ? "Enabled" : "Disabled",
            keyword.map { "Keyword \($0)" },
            snippet.tags.isEmpty ? nil : "Tags: \(snippet.tags.joined(separator: ", "))",
        ].compactMap { $0 }.joined(separator: ", ")
        accessibilityHint = isSecure
            ? "Double tap to authenticate and copy"
            : "Double tap to copy"
    }

    func openSwipeActions(on side: PhoneSnippetSwipeSide, animated: Bool) {
        swipeDelegate?.phoneSnippetCellWillBeginSwipe(self)
        settle(
            at: side == .leading ? Self.leadingActionWidth : -Self.trailingActionWidth,
            side: side,
            physicalVelocity: 0,
            animated: animated
        )
    }

    func closeSwipe(animated: Bool) {
        let wasActive = restingSide != nil
            || abs(swipeOffset) > 0.5
            || settleAnimator != nil
            || !actionsHostView.isHidden
        guard wasActive else {
            resetSwipePresentation()
            return
        }
        if animated {
            settle(at: 0, side: nil, physicalVelocity: 0, animated: true)
        } else {
            stopSettleAnimatorAtCurrentPosition()
            resetSwipePresentation()
            swipeDelegate?.phoneSnippetCellDidCloseSwipe(self)
        }
    }

    @objc private func handleSwipePan(_ gesture: UIPanGestureRecognizer) {
        switch gesture.state {
        case .began:
            stopSettleAnimatorAtCurrentPosition()
            panStartLogicalOffset = swipeOffset
            latestRawLogicalOffset = panStartLogicalOffset
            let logicalVelocity = gesture.velocity(in: self).x * layoutDirectionScale
            interactionSide = restingSide ?? (logicalVelocity >= 0 ? .leading : .trailing)
            actionArmingFeedback.prepare()
            swipeDelegate?.phoneSnippetCellWillBeginSwipe(self)
            setHighlighted(false, animated: false)
        case .changed:
            updateInteractiveOffset(from: gesture)
        case .ended:
            updateInteractiveOffset(from: gesture)
            finishInteractiveSwipe(with: gesture.velocity(in: self).x)
            interactionSide = nil
        case .cancelled, .failed:
            let target: CGFloat
            if let restingSide {
                target = restingSide == .leading
                    ? Self.leadingActionWidth
                    : -Self.trailingActionWidth
            } else {
                target = 0
            }
            settle(
                at: target,
                side: restingSide,
                physicalVelocity: gesture.velocity(in: self).x,
                animated: true
            )
            interactionSide = nil
        default:
            break
        }
    }

    @objc private func handleCloseSwipeTap() {
        closeSwipe(animated: true)
    }

    override func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        if gestureRecognizer === closeSwipeTapGesture {
            return restingSide != nil || abs(swipeOffset) > 0.5
        }
        guard gestureRecognizer === swipePanGesture,
              let pan = gestureRecognizer as? UIPanGestureRecognizer else { return true }
        let velocity = pan.velocity(in: self)
        return abs(velocity.x) > abs(velocity.y) * 1.15
    }

    private var layoutDirectionScale: CGFloat {
        effectiveUserInterfaceLayoutDirection == .leftToRight ? 1 : -1
    }

    private func updateInteractiveOffset(from gesture: UIPanGestureRecognizer) {
        let translation = gesture.translation(in: self).x * layoutDirectionScale
        let proposedOffset = panStartLogicalOffset + translation
        let constrainedOffset: CGFloat
        switch interactionSide {
        case .leading:
            constrainedOffset = max(proposedOffset, 0)
        case .trailing:
            constrainedOffset = min(proposedOffset, 0)
        case nil:
            constrainedOffset = proposedOffset
        }
        latestRawLogicalOffset = constrainedOffset
        let fullSwipeThreshold = PhoneSwipePhysics.leadingFullSwipeThreshold(
            leadingWidth: Self.leadingActionWidth,
            containerWidth: bounds.width
        )
        let displayedOffset = PhoneSwipePhysics.displayedOffset(
            for: constrainedOffset,
            leadingLimit: Self.leadingActionWidth,
            trailingLimit: Self.trailingActionWidth,
            containerWidth: bounds.width,
            leadingExpansionLimit: fullSwipeThreshold
        )
        applyInteractiveOffset(displayedOffset)
        setLeadingActionArmed(
            constrainedOffset >= fullSwipeThreshold,
            animated: true,
            providesFeedback: true
        )
    }

    private func applyInteractiveOffset(_ logicalOffset: CGFloat) {
        if logicalOffset > 0.5 {
            showActions(for: .leading)
        } else if logicalOffset < -0.5 {
            showActions(for: .trailing)
        }
        // The finger-tracking path deliberately touches only an animatable transform.
        // Action views are created and constrained once, so no Auto Layout or button
        // configuration work is introduced into a 120 Hz gesture.
        swipeSurfaceView.transform = CGAffineTransform(
            translationX: logicalOffset * layoutDirectionScale,
            y: 0
        )
        applyActionPresentation(for: logicalOffset)
        updateHighlight(animated: false)
    }

    private func finishInteractiveSwipe(with physicalVelocity: CGFloat) {
        let logicalVelocity = physicalVelocity * layoutDirectionScale
        let resolution = PhoneSwipePhysics.resolution(
            rawOffset: latestRawLogicalOffset,
            velocity: logicalVelocity,
            leadingWidth: Self.leadingActionWidth,
            trailingWidth: Self.trailingActionWidth,
            containerWidth: bounds.width
        )
        switch resolution {
        case .closed:
            settle(at: 0, side: nil, physicalVelocity: physicalVelocity, animated: true)
        case .open(let side):
            settle(
                at: side == .leading ? Self.leadingActionWidth : -Self.trailingActionWidth,
                side: side,
                physicalVelocity: physicalVelocity,
                animated: true
            )
        case .triggerLeadingAction:
            setLeadingActionArmed(true, animated: true, providesFeedback: true)
            commitLeadingFullSwipe(with: physicalVelocity)
        }
    }

    private func settle(
        at logicalOffset: CGFloat,
        side: PhoneSnippetSwipeSide?,
        physicalVelocity: CGFloat,
        animated: Bool
    ) {
        stopSettleAnimatorAtCurrentPosition()
        if let side {
            showActions(for: side)
        }

        let targetTransform = CGAffineTransform(
            translationX: logicalOffset * layoutDirectionScale,
            y: 0
        )
        let complete = { [weak self] in
            guard let self else { return }
            self.restingSide = side
            self.latestRawLogicalOffset = logicalOffset
            if side == nil {
                self.resetSwipePresentation()
                self.swipeDelegate?.phoneSnippetCellDidCloseSwipe(self)
            }
        }

        guard animated, UIView.areAnimationsEnabled else {
            swipeSurfaceView.transform = targetTransform
            applyActionPresentation(for: logicalOffset)
            setLeadingActionArmed(false, animated: false, providesFeedback: false)
            complete()
            return
        }

        let animator = makeSettleAnimator(
            targetTransform: targetTransform,
            physicalVelocity: physicalVelocity
        )
        animator.addAnimations { [weak self] in
            guard let self else { return }
            self.applyActionPresentation(for: logicalOffset)
            if side == nil {
                self.setLeadingActionArmed(
                    false,
                    animated: false,
                    providesFeedback: false
                )
            }
        }
        animator.addCompletion { [weak self, weak animator] position in
            guard let self,
                  let animator,
                  self.settleAnimator === animator else { return }
            self.settleAnimator = nil
            if position == .end {
                complete()
            }
        }
        settleAnimator = animator
        animator.startAnimation()
    }

    private func makeSettleAnimator(
        targetTransform: CGAffineTransform,
        physicalVelocity: CGFloat
    ) -> UIViewPropertyAnimator {
        let animator: UIViewPropertyAnimator
        if UIAccessibility.isReduceMotionEnabled {
            animator = UIViewPropertyAnimator(duration: 0.15, curve: .easeOut)
        } else {
            let distance = targetTransform.tx - swipeSurfaceView.transform.tx
            let normalizedVelocity = abs(distance) > 0.5
                ? max(min(physicalVelocity / distance, 12), -12)
                : 0
            let timing = UISpringTimingParameters(
                dampingRatio: 0.88,
                initialVelocity: CGVector(dx: normalizedVelocity, dy: 0)
            )
            animator = UIViewPropertyAnimator(duration: 0.34, timingParameters: timing)
        }
        animator.isUserInteractionEnabled = true
        animator.addAnimations { [weak self] in
            self?.swipeSurfaceView.transform = targetTransform
        }
        return animator
    }

    /// Starts the visual commit and requests Edit in the same event-loop turn. The
    /// navigation transition must not wait for the row to travel offscreen.
    func commitLeadingFullSwipe(with physicalVelocity: CGFloat) {
        stopSettleAnimatorAtCurrentPosition()
        showActions(for: .leading)
        let targetTransform = CGAffineTransform(
            translationX: bounds.width * layoutDirectionScale,
            y: 0
        )
        let animator = makeSettleAnimator(
            targetTransform: targetTransform,
            physicalVelocity: physicalVelocity
        )
        animator.addAnimations { [weak self] in
            guard let self else { return }
            self.applyActionPresentation(for: self.bounds.width)
        }
        animator.addCompletion { [weak self, weak animator] position in
            guard let self,
                  let animator,
                  self.settleAnimator === animator else { return }
            self.settleAnimator = nil
            guard position == .end else { return }
            self.resetSwipePresentation()
            self.swipeDelegate?.phoneSnippetCellDidCloseSwipe(self)
        }
        settleAnimator = animator
        animator.startAnimation()
        swipeDelegate?.phoneSnippetCell(self, requested: .edit)
    }

    private func showActions(for side: PhoneSnippetSwipeSide) {
        guard revealedSide != side else { return }
        revealedSide = side
        actionsHostView.isHidden = false
        leadingActionsGroup.isHidden = side != .leading
        trailingActionsGroup.isHidden = side != .trailing
        if side == .trailing {
            setLeadingActionArmed(false, animated: false, providesFeedback: false)
        }
    }

    private func applyActionPresentation(for logicalOffset: CGFloat) {
        let side: PhoneSnippetSwipeSide?
        if logicalOffset > 0.5 {
            side = .leading
        } else if logicalOffset < -0.5 {
            side = .trailing
        } else {
            side = revealedSide
        }
        guard let side else { return }

        let targetWidth = side == .leading
            ? Self.leadingActionWidth
            : Self.trailingActionWidth
        let progress = min(max(abs(logicalOffset) / targetWidth, 0), 1)
        let opacityProgress = min(max((progress - 0.08) / 0.52, 0), 1)
        let scale = 0.96 + 0.04 * progress
        let parallaxDistance = 12 * (1 - progress)
        let physicalTranslation: CGFloat
        if side == .leading {
            physicalTranslation = -parallaxDistance * layoutDirectionScale
        } else {
            physicalTranslation = parallaxDistance * layoutDirectionScale
        }
        let group = side == .leading ? leadingActionsGroup : trailingActionsGroup
        group.alpha = opacityProgress
        group.transform = CGAffineTransform(
            translationX: physicalTranslation,
            y: 0
        ).scaledBy(x: scale, y: scale)
    }

    private func setLeadingActionArmed(
        _ armed: Bool,
        animated: Bool,
        providesFeedback: Bool
    ) {
        guard isLeadingActionArmed != armed else { return }
        isLeadingActionArmed = armed
        if providesFeedback {
            actionArmingFeedback.impactOccurred(intensity: armed ? 0.8 : 0.45)
            actionArmingFeedback.prepare()
        }
        let changes = { [weak self] in
            guard let self else { return }
            self.editActionButton.transform = armed
                ? CGAffineTransform(scaleX: 1.06, y: 1.06)
                : .identity
        }
        if animated, UIView.areAnimationsEnabled, !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(
                withDuration: 0.16,
                delay: 0,
                options: [.beginFromCurrentState, .allowUserInteraction],
                animations: changes
            )
        } else {
            changes()
        }
    }

    private func performSwipeAction(_ action: PhoneSnippetSwipeAction) {
        let delegate = swipeDelegate
        closeSwipe(animated: false)
        delegate?.phoneSnippetCell(self, requested: action)
    }

    private func stopSettleAnimatorAtCurrentPosition() {
        guard let settleAnimator else { return }
        settleAnimator.pauseAnimation()
        let currentTransform = swipeSurfaceView.layer.presentation().map {
            CATransform3DGetAffineTransform($0.transform)
        } ?? swipeSurfaceView.transform
        settleAnimator.stopAnimation(true)
        self.settleAnimator = nil
        swipeSurfaceView.transform = currentTransform
    }

    private func resetSwipePresentation() {
        settleAnimator?.stopAnimation(true)
        settleAnimator = nil
        restingSide = nil
        revealedSide = nil
        interactionSide = nil
        panStartLogicalOffset = 0
        latestRawLogicalOffset = 0
        swipeSurfaceView.transform = .identity
        actionsHostView.isHidden = true
        leadingActionsGroup.isHidden = false
        trailingActionsGroup.isHidden = false
        leadingActionsGroup.alpha = 1
        trailingActionsGroup.alpha = 1
        leadingActionsGroup.transform = .identity
        trailingActionsGroup.transform = .identity
        setLeadingActionArmed(false, animated: false, providesFeedback: false)
        updateHighlight(animated: false)
    }

    private func updateHighlight(animated: Bool) {
        let changes = {
            let isAtRest = abs(self.swipeOffset) < 0.5 && self.restingSide == nil
            self.highlightView.alpha = isAtRest && (self.isHighlighted || self.isSelected) ? 1 : 0
        }
        if animated {
            UIView.animate(
                withDuration: 0.16,
                delay: 0,
                options: [.beginFromCurrentState, .allowUserInteraction],
                animations: changes
            )
        } else {
            changes()
        }
    }

    private func updateTagLayout() {
        let usesVerticalTags = traitCollection.preferredContentSizeCategory.isAccessibilityCategory
        nameLabel.numberOfLines = usesVerticalTags ? 0 : 1
        dateLabel.isHidden = usesVerticalTags
        tagsStack.axis = usesVerticalTags ? .vertical : .horizontal
        tagsStack.alignment = usesVerticalTags ? .leading : .center
        tagsSpacer.isHidden = usesVerticalTags
    }

    private static func updatedText(for date: Date) -> String {
        let calendar = Calendar.autoupdatingCurrent
        if calendar.isDateInToday(date) {
            return date.formatted(date: .omitted, time: .shortened)
        }
        if calendar.isDateInYesterday(date) {
            return "Yesterday"
        }
        if let sixDaysAgo = calendar.date(byAdding: .day, value: -6, to: Date()),
           date >= sixDaysAgo {
            return date.formatted(.dateTime.weekday(.abbreviated))
        }
        return date.formatted(.dateTime.month(.abbreviated).day())
    }
}

private final class PhoneTagPillLabel: UILabel {
    private let insets = UIEdgeInsets(top: 2, left: 7, bottom: 2, right: 7)

    override init(frame: CGRect) {
        super.init(frame: frame)
        accessibilityIdentifier = "phone-tag-pill"
        font = AppTheme.scaledFont(size: 11, weight: .medium, textStyle: .caption1)
        adjustsFontForContentSizeCategory = true
        numberOfLines = 1
        layer.cornerRadius = 8
        layer.cornerCurve = .continuous
        clipsToBounds = true
        setContentHuggingPriority(.required, for: .horizontal)
        setContentCompressionResistancePriority(.required, for: .horizontal)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override var intrinsicContentSize: CGSize {
        let size = super.intrinsicContentSize
        return CGSize(
            width: size.width + insets.left + insets.right,
            height: size.height + insets.top + insets.bottom
        )
    }

    override func drawText(in rect: CGRect) {
        super.drawText(in: rect.inset(by: insets))
    }

    func configure(tag: String) {
        text = tag
        textColor = AppTheme.tagColor(for: tag)
        backgroundColor = AppTheme.tagFillColor(for: tag)
    }
}

private final class PhoneEmptyLibraryView: UIView {
    var onConnect: (() -> Void)?
    var onSync: (() -> Void)?
    var onClearFilters: (() -> Void)?

    private let scrollView = UIScrollView()
    private let contentView = UIView()
    private let titleLabel = UILabel()
    private let messageLabel = UILabel()
    private let connectButton = UIButton(type: .system)
    private let clearFiltersButton = UIButton(type: .system)
    private let actions = UIStackView()
    private let stack = UIStackView()
    private var primaryButtonStartsSync = false

    override init(frame: CGRect) {
        super.init(frame: frame)
        scrollView.translatesAutoresizingMaskIntoConstraints = false
        scrollView.alwaysBounceVertical = false
        scrollView.contentInsetAdjustmentBehavior = .never
        contentView.translatesAutoresizingMaskIntoConstraints = false

        titleLabel.font = AppTheme.scaledFont(size: 20, weight: .bold, textStyle: .title2)
        titleLabel.adjustsFontForContentSizeCategory = true
        titleLabel.textAlignment = .center
        titleLabel.numberOfLines = 0
        titleLabel.accessibilityIdentifier = "phone-empty-title"

        messageLabel.font = AppTheme.scaledFont(size: 15, textStyle: .body)
        messageLabel.adjustsFontForContentSizeCategory = true
        messageLabel.textColor = .secondaryLabel
        messageLabel.textAlignment = .center
        messageLabel.numberOfLines = 0
        messageLabel.accessibilityIdentifier = "phone-empty-message"

        configureButton(connectButton, title: "Connect Cloud", symbol: "icloud", prominent: true) { [weak self] in
            guard let self else { return }
            if self.primaryButtonStartsSync {
                self.onSync?()
            } else {
                self.onConnect?()
            }
        }
        connectButton.accessibilityIdentifier = "phone-connect-icloud"
        configureButton(
            clearFiltersButton,
            title: "Clear Filters",
            symbol: "line.3.horizontal.decrease.circle",
            prominent: true
        ) { [weak self] in
            self?.onClearFilters?()
        }
        clearFiltersButton.accessibilityIdentifier = "phone-clear-filters"

        actions.axis = .vertical
        actions.spacing = 10
        actions.alignment = .center
        [connectButton, clearFiltersButton].forEach(actions.addArrangedSubview)

        stack.translatesAutoresizingMaskIntoConstraints = false
        stack.axis = .vertical
        stack.alignment = .fill
        stack.spacing = 14
        [titleLabel, messageLabel, actions].forEach(stack.addArrangedSubview)
        stack.setCustomSpacing(18, after: messageLabel)

        addSubview(scrollView)
        scrollView.addSubview(contentView)
        contentView.addSubview(stack)
        let viewportHeight = contentView.heightAnchor.constraint(
            equalTo: scrollView.frameLayoutGuide.heightAnchor
        )
        viewportHeight.priority = .defaultLow
        NSLayoutConstraint.activate([
            scrollView.leadingAnchor.constraint(equalTo: leadingAnchor),
            scrollView.trailingAnchor.constraint(equalTo: trailingAnchor),
            scrollView.topAnchor.constraint(equalTo: topAnchor),
            scrollView.bottomAnchor.constraint(equalTo: bottomAnchor),
            contentView.leadingAnchor.constraint(equalTo: scrollView.contentLayoutGuide.leadingAnchor),
            contentView.trailingAnchor.constraint(equalTo: scrollView.contentLayoutGuide.trailingAnchor),
            contentView.topAnchor.constraint(equalTo: scrollView.contentLayoutGuide.topAnchor),
            contentView.bottomAnchor.constraint(equalTo: scrollView.contentLayoutGuide.bottomAnchor),
            contentView.widthAnchor.constraint(equalTo: scrollView.frameLayoutGuide.widthAnchor),
            contentView.heightAnchor.constraint(greaterThanOrEqualTo: scrollView.frameLayoutGuide.heightAnchor),
            viewportHeight,
            stack.centerXAnchor.constraint(equalTo: centerXAnchor),
            stack.leadingAnchor.constraint(greaterThanOrEqualTo: contentView.leadingAnchor, constant: 24),
            stack.trailingAnchor.constraint(lessThanOrEqualTo: contentView.trailingAnchor, constant: -24),
            stack.widthAnchor.constraint(lessThanOrEqualToConstant: 420),
            stack.topAnchor.constraint(greaterThanOrEqualTo: contentView.topAnchor, constant: 24),
            stack.bottomAnchor.constraint(lessThanOrEqualTo: contentView.bottomAnchor, constant: -24),
            actions.widthAnchor.constraint(lessThanOrEqualToConstant: 360),
            actions.centerXAnchor.constraint(equalTo: stack.centerXAnchor),
        ])
        let centered = stack.centerYAnchor.constraint(equalTo: contentView.centerYAnchor, constant: -20)
        centered.priority = .defaultHigh
        centered.isActive = true

        updateForContentSizeCategory()
        registerForTraitChanges([UITraitPreferredContentSizeCategory.self]) {
            (view: PhoneEmptyLibraryView, _: UITraitCollection) in
            view.updateForContentSizeCategory()
        }
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func configureEmptyLibrary(
        offersCloud: Bool,
        providerName: String,
        syncStatus: String
    ) {
        primaryButtonStartsSync = false
        titleLabel.text = offersCloud ? "Bring Your Library to iPhone" : "Your Library Is Empty"
        messageLabel.text = offersCloud
            ? "Connect \(providerName) to fetch the library from your other devices."
            : "\(syncStatus) You can also create a snippet on this device."
        connectButton.isHidden = !offersCloud
        connectButton.configuration?.title = "Connect \(providerName)"
        connectButton.configuration?.image = UIImage(systemName: "icloud")
        connectButton.accessibilityIdentifier = "phone-connect-icloud"
        clearFiltersButton.isHidden = true
        actions.isHidden = !offersCloud
    }

    func configureFirstFetch(
        syncStatus: String,
        actionTitle: String,
        actionSymbol: String,
        showsAction: Bool
    ) {
        primaryButtonStartsSync = true
        titleLabel.text = showsAction ? "Library Hasn’t Been Fetched" : "Fetching Your Library"
        messageLabel.text = syncStatus
        connectButton.configuration?.title = actionTitle
        connectButton.configuration?.image = UIImage(systemName: actionSymbol)
        connectButton.accessibilityIdentifier = "phone-sync-now"
        connectButton.isHidden = !showsAction
        clearFiltersButton.isHidden = true
        actions.isHidden = !showsAction
    }

    func configureLibraryRecovery(syncStatus: String) {
        primaryButtonStartsSync = false
        titleLabel.text = "Library Recovery Required"
        messageLabel.text = "The ordinary snippet library could not be read and remains "
            + "preserved. Import a complete Snippets JSON export, then review Sync and "
            + "choose Check Again. \(syncStatus)"
        connectButton.isHidden = true
        clearFiltersButton.isHidden = true
        actions.isHidden = true
    }

    func configureNoResults(
        title: String,
        message: String,
        offersClearFilters: Bool
    ) {
        primaryButtonStartsSync = false
        titleLabel.text = title
        messageLabel.text = message
        connectButton.isHidden = true
        clearFiltersButton.isHidden = !offersClearFilters
        actions.isHidden = !offersClearFilters
    }

    private func updateForContentSizeCategory() {
        let isAccessibilitySize = traitCollection.preferredContentSizeCategory.isAccessibilityCategory
        stack.spacing = isAccessibilitySize ? 10 : 14
        scrollView.alwaysBounceVertical = isAccessibilitySize
    }

    private func configureButton(
        _ button: UIButton,
        title: String,
        symbol: String,
        prominent: Bool,
        action: @escaping () -> Void
    ) {
        var configuration = prominent ? UIButton.Configuration.filled() : UIButton.Configuration.tinted()
        configuration.title = title
        configuration.image = UIImage(systemName: symbol)
        configuration.imagePadding = 8
        configuration.cornerStyle = .capsule
        configuration.baseBackgroundColor = AppTheme.tint
        configuration.contentInsets = NSDirectionalEdgeInsets(
            top: 11,
            leading: 18,
            bottom: 11,
            trailing: 18
        )
        button.configuration = configuration
        button.titleLabel?.adjustsFontForContentSizeCategory = true
        button.titleLabel?.numberOfLines = 0
        button.titleLabel?.textAlignment = .center
        button.heightAnchor.constraint(greaterThanOrEqualToConstant: 48).isActive = true
        button.addAction(UIAction { _ in action() }, for: .touchUpInside)
    }
}

private final class PhoneTagFilterViewController: UITableViewController {
    private let tags: [(tag: String, count: Int)]
    private var activeKeys: Set<String>
    var onChange: ((Set<String>) -> Void)?

    init(tags: [(tag: String, count: Int)], activeKeys: Set<String>) {
        self.tags = tags
        self.activeKeys = activeKeys
        super.init(style: .insetGrouped)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        updateTitleAndClearButton()
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            title: "Clear",
            primaryAction: UIAction { [weak self] _ in
                guard let self else { return }
                self.activeKeys.removeAll()
                self.tableView.reloadData()
                self.updateTitleAndClearButton()
                self.onChange?(self.activeKeys)
            }
        )
        navigationItem.leftBarButtonItem?.accessibilityHint = "Removes every active tag filter"
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            systemItem: .done,
            primaryAction: UIAction { [weak self] _ in self?.dismiss(animated: true) }
        )
        updateTitleAndClearButton()

        if tags.isEmpty {
            var configuration = UIContentUnavailableConfiguration.empty()
            configuration.image = UIImage(systemName: "tag")
            configuration.text = "No Tags Yet"
            configuration.secondaryText = "Add tags to a snippet, then return here to filter your library."
            contentUnavailableConfiguration = configuration
        }
    }

    override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? {
        "A snippet must match every selected tag."
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        tags.count
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let item = tags[indexPath.row]
        let cell = UITableViewCell(style: .value1, reuseIdentifier: nil)
        cell.textLabel?.text = item.tag
        cell.detailTextLabel?.text = "\(item.count)"
        cell.imageView?.image = UIImage(systemName: "tag.fill")
        cell.imageView?.tintColor = AppTheme.tagColor(for: item.tag)
        let isActive = activeKeys.contains(SnippetTagging.filterKey(for: item.tag))
        cell.accessoryType = isActive ? .checkmark : .none
        cell.textLabel?.adjustsFontForContentSizeCategory = true
        cell.detailTextLabel?.adjustsFontForContentSizeCategory = true
        cell.accessibilityLabel = item.tag
        cell.accessibilityValue = "\(item.count) snippet\(item.count == 1 ? "" : "s"), \(isActive ? "selected" : "not selected")"
        cell.accessibilityHint = "Double tap to \(isActive ? "remove" : "apply") this filter"
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        let key = SnippetTagging.filterKey(for: tags[indexPath.row].tag)
        if !activeKeys.insert(key).inserted {
            activeKeys.remove(key)
        }
        tableView.reloadRows(at: [indexPath], with: .automatic)
        updateTitleAndClearButton()
        onChange?(activeKeys)
    }

    private func updateTitleAndClearButton() {
        let count = activeKeys.count
        title = count == 0 ? "Filter by Tags" : "Filter by Tags (\(count))"
        navigationItem.leftBarButtonItem?.isEnabled = count > 0
        navigationItem.leftBarButtonItem?.accessibilityValue = count == 0
            ? "No active filters"
            : "\(count) active filter\(count == 1 ? "" : "s")"
    }
}

final class PhoneSyncStatusBanner: UIVisualEffectView {
    private let symbolView = UIImageView()
    private let activityIndicator = UIActivityIndicatorView(style: .medium)
    private let statusLabel = UILabel()
    private let recoveryLabel = UILabel()
    private let recoverySymbolView = UIImageView()
    private let recoveryGroup = UIStackView()
    private var isRecoveryAvailable = false

    var onRequestRecovery: (() -> Void)?

    init() {
        let glass = UIGlassEffect(style: .regular)
        glass.tintColor = AppTheme.tint.withAlphaComponent(0.035)
        super.init(effect: glass)
        translatesAutoresizingMaskIntoConstraints = false
        layer.cornerRadius = 22
        layer.cornerCurve = .continuous
        clipsToBounds = true
        accessibilityIdentifier = "phone-sync-status"
        isAccessibilityElement = true
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(requestRecovery)))

        symbolView.translatesAutoresizingMaskIntoConstraints = false
        symbolView.tintColor = AppTheme.tint
        symbolView.contentMode = .scaleAspectFit
        activityIndicator.translatesAutoresizingMaskIntoConstraints = false
        activityIndicator.color = AppTheme.tint

        statusLabel.font = AppTheme.scaledFont(size: 12, weight: .medium, textStyle: .footnote)
        statusLabel.adjustsFontForContentSizeCategory = true
        statusLabel.textColor = .secondaryLabel
        statusLabel.numberOfLines = 2
        statusLabel.lineBreakMode = .byTruncatingTail
        statusLabel.accessibilityIdentifier = "phone-sync-status-text"
        statusLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)

        recoveryLabel.font = AppTheme.scaledFont(size: 12, weight: .semibold, textStyle: .footnote)
        recoveryLabel.adjustsFontForContentSizeCategory = true
        recoveryLabel.textColor = AppTheme.tint
        recoveryLabel.accessibilityIdentifier = "phone-sync-recovery-label"

        recoverySymbolView.image = UIImage(systemName: "chevron.right")
        recoverySymbolView.tintColor = AppTheme.tint
        recoverySymbolView.contentMode = .scaleAspectFit
        recoverySymbolView.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            recoverySymbolView.widthAnchor.constraint(equalToConstant: 8),
            recoverySymbolView.heightAnchor.constraint(equalToConstant: 12),
        ])

        recoveryGroup.addArrangedSubview(recoveryLabel)
        recoveryGroup.addArrangedSubview(recoverySymbolView)
        recoveryGroup.axis = .horizontal
        recoveryGroup.alignment = .center
        recoveryGroup.spacing = 4
        recoveryGroup.isHidden = true
        recoveryGroup.setContentCompressionResistancePriority(.required, for: .horizontal)

        let leadingStatus = UIView()
        leadingStatus.translatesAutoresizingMaskIntoConstraints = false
        leadingStatus.addSubview(symbolView)
        leadingStatus.addSubview(activityIndicator)
        let row = UIStackView(arrangedSubviews: [leadingStatus, statusLabel, recoveryGroup])
        row.translatesAutoresizingMaskIntoConstraints = false
        row.axis = .horizontal
        row.alignment = .center
        row.spacing = 7
        contentView.addSubview(row)

        NSLayoutConstraint.activate([
            heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            leadingStatus.widthAnchor.constraint(equalToConstant: 16),
            leadingStatus.heightAnchor.constraint(equalToConstant: 16),
            symbolView.centerXAnchor.constraint(equalTo: leadingStatus.centerXAnchor),
            symbolView.centerYAnchor.constraint(equalTo: leadingStatus.centerYAnchor),
            symbolView.widthAnchor.constraint(equalToConstant: 15),
            symbolView.heightAnchor.constraint(equalToConstant: 15),
            activityIndicator.centerXAnchor.constraint(equalTo: leadingStatus.centerXAnchor),
            activityIndicator.centerYAnchor.constraint(equalTo: leadingStatus.centerYAnchor),
            row.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 11),
            row.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -13),
            row.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 8),
            row.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -8),
        ])
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func configure(
        state: SyncEngine.State,
        status: String,
        isFirstFetch: Bool,
        recoveryAction: SyncRecoveryAction?,
        providerName: String
    ) {
        let text: String
        let symbolName: String
        switch state {
        case .disabled:
            text = isFirstFetch ? "Preparing the first cloud fetch…" : "Preparing cloud sync…"
            symbolName = "icloud"
        case .syncing:
            text = isFirstFetch ? "Fetching your cloud library…" : "Syncing changes…"
            symbolName = "arrow.triangle.2.circlepath"
        case .idle(let lastSync):
            if isFirstFetch && lastSync == nil {
                text = "Waiting to fetch your cloud library…"
                symbolName = "icloud.and.arrow.down"
            } else if let lastSync {
                let formatter = DateFormatter()
                formatter.timeStyle = .short
                text = "Synced at \(formatter.string(from: lastSync))"
                symbolName = "checkmark.icloud"
            } else {
                text = "\(providerName) on · Not synced yet"
                symbolName = "checkmark.icloud"
            }
        case .offline:
            text = isFirstFetch ? "First sync paused" : "\(providerName) unavailable"
            symbolName = "icloud.slash"
        case .needsAuthentication:
            text = status
            symbolName = "person.crop.circle.badge.exclamationmark"
        case .needsAttention:
            text = status
            symbolName = "exclamationmark.triangle"
        case .waitingForVault:
            text = status
            symbolName = "lock.icloud"
        case .halted(let reason, _):
            if reason == .schemaTooNew {
                text = "Update Snippets to resume sync"
                symbolName = "arrow.down.app"
            } else {
                text = status
                symbolName = "exclamationmark.icloud"
            }
        }

        statusLabel.text = text
        isRecoveryAvailable = recoveryAction != nil
        recoveryLabel.text = recoveryAction?.compactButtonTitle
        recoveryGroup.isHidden = !isRecoveryAvailable
        isUserInteractionEnabled = isRecoveryAvailable
        accessibilityLabel = "Sync"
        if let recoveryAction {
            accessibilityValue = "\(status). Action: \(recoveryAction.buttonTitle)."
        } else {
            accessibilityValue = state.requiresSyncAttention ? status : text
        }
        accessibilityTraits = isRecoveryAvailable ? .button : .staticText
        if let recoveryAction {
            accessibilityHint = "Double-tap to \(recoveryAction.buttonTitle)"
        } else {
            accessibilityHint = state.requiresSyncAttention
                ? "Details are available in Settings"
                : nil
        }

        let isSyncing = state.isSyncing
        symbolView.isHidden = isSyncing
        activityIndicator.isHidden = !isSyncing
        if isSyncing {
            activityIndicator.startAnimating()
        } else {
            activityIndicator.stopAnimating()
            symbolView.image = UIImage(systemName: symbolName)
        }
    }

    override func accessibilityActivate() -> Bool {
        performRecoveryRequestIfAvailable()
    }

    @objc private func requestRecovery() {
        _ = performRecoveryRequestIfAvailable()
    }

    private func performRecoveryRequestIfAvailable() -> Bool {
        guard isRecoveryAvailable else { return false }
        onRequestRecovery?()
        return true
    }
}

private extension SyncEngine.State {
    var isSyncing: Bool {
        if case .syncing = self { return true }
        return false
    }

    var requiresSyncAttention: Bool {
        switch self {
        case .offline, .needsAuthentication, .needsAttention, .waitingForVault, .halted:
            return true
        case .disabled, .idle, .syncing:
            return false
        }
    }
}
