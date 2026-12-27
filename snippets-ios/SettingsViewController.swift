import UIKit
import CoreImage
import CoreImage.CIFilterBuiltins
import LocalAuthentication
import UniformTypeIdentifiers
import Vision
import VisionKit

struct SettingsBackupActions {
    let importLibrary: () -> Void
    let exportForSharing: () -> Void
    let exportEncryptedBackup: () -> Void
}

final class SettingsViewController: UIViewController {
    private let environment: AppEnvironment
    private let backupActions: SettingsBackupActions
    private var phoneNavigationController: UINavigationController?
    private var splitController: UISplitViewController?

    init(environment: AppEnvironment, backupActions: SettingsBackupActions) {
        self.environment = environment
        self.backupActions = backupActions
        super.init(nibName: nil, bundle: nil)
        modalPresentationStyle = .formSheet
        preferredContentSize = CGSize(width: 900, height: 700)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemGroupedBackground
        view.accessibilityIdentifier = "settings-root"

        let sidebar = SettingsSidebarViewController()
        sidebar.navigationItem.rightBarButtonItem = UIBarButtonItem(
            systemItem: .done,
            primaryAction: UIAction { [weak self] _ in self?.dismiss(animated: true) }
        )

        if traitCollection.userInterfaceIdiom == .phone {
            let navigation = UINavigationController(rootViewController: sidebar)
            AppTheme.configureNavigationBar(navigation.navigationBar)
            phoneNavigationController = navigation
            sidebar.onSelection = { [weak self, weak navigation] destination, rowID in
                guard let self else { return }
                navigation?.pushViewController(
                    self.makePane(destination: destination, highlightedRow: rowID),
                    animated: true
                )
            }
            embed(navigation)
        } else {
            let split = UISplitViewController(style: .doubleColumn)
            split.preferredDisplayMode = .oneBesideSecondary
            split.preferredSplitBehavior = .tile
            split.minimumPrimaryColumnWidth = 250
            split.maximumPrimaryColumnWidth = 340

            let primary = UINavigationController(rootViewController: sidebar)
            let initial = makePane(destination: .sync, highlightedRow: nil)
            let secondary = UINavigationController(rootViewController: initial)
            AppTheme.configureNavigationBar(primary.navigationBar)
            AppTheme.configureNavigationBar(secondary.navigationBar)
            split.setViewController(primary, for: .primary)
            split.setViewController(secondary, for: .secondary)
            splitController = split

            sidebar.onSelection = { [weak self, weak split] destination, rowID in
                guard let self else { return }
                let pane = self.makePane(destination: destination, highlightedRow: rowID)
                let navigation = UINavigationController(rootViewController: pane)
                AppTheme.configureNavigationBar(navigation.navigationBar)
                split?.setViewController(navigation, for: .secondary)
                split?.show(.secondary)
            }
            embed(split)
            sidebar.select(destination: .sync)
        }
    }

    private func embed(_ child: UIViewController) {
        addChild(child)
        child.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(child.view)
        NSLayoutConstraint.activate([
            child.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            child.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            child.view.topAnchor.constraint(equalTo: view.topAnchor),
            child.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        child.didMove(toParent: self)
    }

    private func makePane(
        destination: SettingsDestination,
        highlightedRow: SettingsRowID?
    ) -> UIViewController {
        switch destination {
        case .sync, .secureSnippets, .diagnostics:
            return SettingsPaneViewController(
                environment: environment,
                destination: destination,
                highlightedRow: highlightedRow
            )
        case .backup:
            return BackupSettingsViewController(actions: backupActions, highlightedRow: highlightedRow)
        case .about:
            return AboutSettingsViewController(highlightedRow: highlightedRow)
        case .general, .expansion, .clipboardHistory, .integrations:
            preconditionFailure("macOS-only Settings destination used on iOS")
        }
    }
}

private final class SettingsSidebarViewController: UITableViewController, UISearchResultsUpdating {
    var onSelection: ((SettingsDestination, SettingsRowID?) -> Void)?

    private let navigationSections = SettingsCatalog.navigationSections(for: .iOS)
    private var searchResults: [SettingsSearchEntry] = []
    private var isSearching = false

    init() {
        super.init(style: .insetGrouped)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Settings"
        navigationItem.largeTitleDisplayMode = .always
        navigationController?.navigationBar.prefersLargeTitles = true
        tableView.register(UITableViewCell.self, forCellReuseIdentifier: "destination")

        let search = UISearchController(searchResultsController: nil)
        search.obscuresBackgroundDuringPresentation = false
        search.searchResultsUpdater = self
        search.searchBar.placeholder = "Search Settings"
        search.searchBar.searchTextField.accessibilityIdentifier = "settings-search"
        navigationItem.searchController = search
        navigationItem.hidesSearchBarWhenScrolling = false
        definesPresentationContext = true
    }

    func select(destination: SettingsDestination) {
        for (sectionIndex, section) in navigationSections.enumerated() {
            guard let row = section.destinations.firstIndex(of: destination) else { continue }
            tableView.selectRow(
                at: IndexPath(row: row, section: sectionIndex),
                animated: false,
                scrollPosition: .none
            )
            return
        }
    }

    func updateSearchResults(for searchController: UISearchController) {
        let query = searchController.searchBar.text ?? ""
        isSearching = !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        searchResults = isSearching ? SettingsCatalog.search(query, platform: .iOS) : []
        tableView.reloadData()
    }

    override func numberOfSections(in tableView: UITableView) -> Int {
        isSearching ? 1 : navigationSections.count
    }

    override func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        isSearching ? "Search Results" : navigationSections[section].title
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        isSearching ? searchResults.count : navigationSections[section].destinations.count
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = UITableViewCell(style: isSearching ? .subtitle : .default, reuseIdentifier: nil)
        cell.accessoryType = .disclosureIndicator
        if isSearching {
            let entry = searchResults[indexPath.row]
            cell.textLabel?.text = entry.title
            cell.detailTextLabel?.text = entry.destination.title
            cell.detailTextLabel?.textColor = .secondaryLabel
            cell.imageView?.image = UIImage(systemName: entry.destination.systemImageName)
            cell.accessibilityIdentifier = "settings-search-\(entry.rowID.rawValue)"
        } else {
            let destination = navigationSections[indexPath.section].destinations[indexPath.row]
            cell.textLabel?.text = destination.title
            cell.imageView?.image = UIImage(systemName: destination.systemImageName)
            cell.accessibilityIdentifier = "settings-destination-\(destination.rawValue)"
        }
        cell.imageView?.tintColor = AppTheme.tint
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        if isSearching {
            let result = searchResults[indexPath.row]
            onSelection?(result.destination, result.rowID)
        } else {
            let destination = navigationSections[indexPath.section].destinations[indexPath.row]
            onSelection?(destination, nil)
        }
    }
}

private final class BackupSettingsViewController: UITableViewController {
    private enum Row: Int, CaseIterable {
        case importLibrary
        case exportForSharing
        case exportEncryptedBackup
    }

    private let actions: SettingsBackupActions
    private let highlightedRow: SettingsRowID?

    init(actions: SettingsBackupActions, highlightedRow: SettingsRowID?) {
        self.actions = actions
        self.highlightedRow = highlightedRow
        super.init(style: .insetGrouped)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = SettingsDestination.backup.title
        navigationItem.largeTitleDisplayMode = .never
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        guard let highlightedRow,
              let row = row(for: highlightedRow) else { return }
        let indexPath = IndexPath(row: row.rawValue, section: 0)
        tableView.scrollToRow(at: indexPath, at: .middle, animated: true)
        tableView.selectRow(at: indexPath, animated: true, scrollPosition: .none)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.7) { [weak self] in
            self?.tableView.deselectRow(at: indexPath, animated: true)
        }
    }

    override func numberOfSections(in tableView: UITableView) -> Int { 1 }
    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { Row.allCases.count }

    override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? {
        "Exports for sharing are readable JSON. Use an encrypted backup for safekeeping."
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let row = Row(rawValue: indexPath.row)!
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        cell.accessoryType = .disclosureIndicator
        switch row {
        case .importLibrary:
            cell.textLabel?.text = "Import Library"
            cell.detailTextLabel?.text = "Add snippets from a JSON library or restore an encrypted archive."
            cell.imageView?.image = UIImage(systemName: "square.and.arrow.down")
        case .exportForSharing:
            cell.textLabel?.text = "Export for Sharing"
            cell.detailTextLabel?.text = "Create a readable JSON copy of the library."
            cell.imageView?.image = UIImage(systemName: "square.and.arrow.up")
        case .exportEncryptedBackup:
            cell.textLabel?.text = "Export Encrypted Backup"
            cell.detailTextLabel?.text = "Create a password-protected archive."
            cell.imageView?.image = UIImage(systemName: "lock.doc")
        }
        cell.accessibilityIdentifier = "settings-backup-\(row)"
        cell.detailTextLabel?.numberOfLines = 0
        cell.imageView?.tintColor = AppTheme.tint
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        switch Row(rawValue: indexPath.row)! {
        case .importLibrary: actions.importLibrary()
        case .exportForSharing: actions.exportForSharing()
        case .exportEncryptedBackup: actions.exportEncryptedBackup()
        }
    }

    private func row(for rowID: SettingsRowID) -> Row? {
        switch rowID {
        case .importLibrary: .importLibrary
        case .exportSharing: .exportForSharing
        case .encryptedBackup: .exportEncryptedBackup
        default: nil
        }
    }
}

private final class AboutSettingsViewController: UITableViewController {
    private let highlightedRow: SettingsRowID?

    init(highlightedRow: SettingsRowID?) {
        self.highlightedRow = highlightedRow
        super.init(style: .insetGrouped)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = SettingsDestination.about.title
        navigationItem.largeTitleDisplayMode = .never
        tableView.tableHeaderView = makeHeader()
    }

    override func numberOfSections(in tableView: UITableView) -> Int { 1 }
    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { 2 }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        cell.accessoryType = .disclosureIndicator
        cell.imageView?.tintColor = AppTheme.tint
        if indexPath.row == 0 {
            cell.textLabel?.text = "View on GitHub"
            cell.detailTextLabel?.text = "Source code, releases, and issue tracker"
            cell.imageView?.image = UIImage(systemName: "safari")
        } else {
            cell.textLabel?.text = "MIT License"
            cell.detailTextLabel?.text = "Open-source license"
            cell.imageView?.image = UIImage(systemName: "doc.text")
        }
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        let urlString = indexPath.row == 0
            ? "https://github.com/wowlocal/snippets"
            : "https://github.com/wowlocal/snippets/blob/main/LICENSE"
        guard let url = URL(string: urlString) else { return }
        UIApplication.shared.open(url)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if highlightedRow == .version, let header = tableView.tableHeaderView {
            header.alpha = 0.35
            UIView.animate(withDuration: 0.55) { header.alpha = 1 }
            return
        }
        guard highlightedRow == .projectLink else { return }
        let indexPath = IndexPath(row: 0, section: 0)
        tableView.selectRow(at: indexPath, animated: true, scrollPosition: .middle)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.7) { [weak self] in
            self?.tableView.deselectRow(at: indexPath, animated: true)
        }
    }

    private func makeHeader() -> UIView {
        let header = UIView(frame: CGRect(x: 0, y: 0, width: 1, height: 180))
        let icon = UIImageView(
            image: UIImage(named: "AppIcon") ?? UIImage(systemName: "text.quote")
        )
        icon.translatesAutoresizingMaskIntoConstraints = false
        icon.contentMode = .scaleAspectFit
        icon.layer.cornerRadius = 18
        icon.clipsToBounds = true
        let title = UILabel()
        title.translatesAutoresizingMaskIntoConstraints = false
        title.text = "Snippets"
        title.font = .preferredFont(forTextStyle: .title1)
        let info = Bundle.main.infoDictionary ?? [:]
        let version = info["CFBundleShortVersionString"] as? String ?? "—"
        let build = info["CFBundleVersion"] as? String ?? "—"
        let versionLabel = UILabel()
        versionLabel.translatesAutoresizingMaskIntoConstraints = false
        versionLabel.text = "Version \(version) (\(build))"
        versionLabel.textColor = .secondaryLabel
        versionLabel.font = .preferredFont(forTextStyle: .subheadline)
        let labels = UIStackView(arrangedSubviews: [title, versionLabel])
        labels.translatesAutoresizingMaskIntoConstraints = false
        labels.axis = .vertical
        labels.spacing = 4
        header.addSubview(icon)
        header.addSubview(labels)
        NSLayoutConstraint.activate([
            icon.widthAnchor.constraint(equalToConstant: 92),
            icon.heightAnchor.constraint(equalToConstant: 92),
            icon.leadingAnchor.constraint(equalTo: header.layoutMarginsGuide.leadingAnchor, constant: 8),
            icon.centerYAnchor.constraint(equalTo: header.centerYAnchor),
            labels.leadingAnchor.constraint(equalTo: icon.trailingAnchor, constant: 20),
            labels.trailingAnchor.constraint(lessThanOrEqualTo: header.layoutMarginsGuide.trailingAnchor),
            labels.centerYAnchor.constraint(equalTo: icon.centerYAnchor),
        ])
        return header
    }
}

final class SettingsPaneViewController: UITableViewController, UIDocumentPickerDelegate {
    private enum Section: Int, CaseIterable {
        case sync
        case security
        case diagnostics

        var title: String {
            switch self {
            case .sync: "Sync"
            case .security: "Secure Snippets"
            case .diagnostics: "Diagnostics"
            }
        }
    }

    private enum Row: Hashable {
        case syncProvider
        case syncToggle
        case syncStatus
        case addAndroidPhone
        case syncNow
        case syncRecovery
        case vaultStatus
        case keychainStatus
        case lockVault
        case addRecovery
        case restoreRecovery
        case forgetVault
        case diagnosticsStatus
        case exportDiagnostics
        case deleteDiagnostics
    }

    private let environment: AppEnvironment
    private let destination: SettingsDestination
    private let highlightedRow: SettingsRowID?
    private var didRevealHighlightedRow = false
    private var temporaryExportURL: URL?
    private var syncObservation: UUID?
    private var cloudSignInInProgress = false
    private var cloudBootstrap: SnippetsCloudAccountBootstrap {
        environment.cloudBootstrap
    }

    private var visibleSections: [Section] {
        switch destination {
        case .sync: [.sync]
        case .secureSnippets: [.security]
        case .diagnostics: [.diagnostics]
        case .general, .expansion, .clipboardHistory, .backup, .integrations, .about: []
        }
    }

    init(
        environment: AppEnvironment,
        destination: SettingsDestination,
        highlightedRow: SettingsRowID?
    ) {
        self.environment = environment
        self.destination = destination
        self.highlightedRow = highlightedRow
        super.init(style: .insetGrouped)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = destination.title
        navigationItem.largeTitleDisplayMode = .never
        tableView.register(UITableViewCell.self, forCellReuseIdentifier: "cell")
        syncObservation = environment.syncCoordinator.addStateObserver { [weak self] _ in
            self?.tableView.reloadData()
        }
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(vaultChanged),
            name: .snippetsVaultStateChanged,
            object: nil
        )
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        navigationController?.setToolbarHidden(true, animated: animated)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        revealHighlightedRowIfNeeded()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if isBeingDismissed || isMovingFromParent
            || navigationController?.isBeingDismissed == true {
            removeSyncObservation()
        }
    }

    private func removeSyncObservation() {
        guard let syncObservation else { return }
        environment.syncCoordinator.removeStateObserver(syncObservation)
        self.syncObservation = nil
    }

    override func numberOfSections(in tableView: UITableView) -> Int { visibleSections.count }

    override func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        visibleSections[section].title
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        rows(in: visibleSections[section]).count
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let row = rows(in: visibleSections[indexPath.section])[indexPath.row]
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        cell.textLabel?.numberOfLines = 0
        cell.detailTextLabel?.numberOfLines = 0
        cell.detailTextLabel?.textColor = .secondaryLabel
        cell.selectionStyle = .default
        cell.accessoryView = nil
        cell.accessoryType = .none

        switch row {
        case .syncProvider:
            let selection = environment.backendSelection
            cell.textLabel?.text = "Cloud Provider"
            cell.detailTextLabel?.text = if selection.provider == .git,
                                           let coordinates = selection.gitCoordinates {
                "Git · \(coordinates.displayLocation)"
            } else {
                selection.provider.displayName
            }
            cell.accessoryType = .disclosureIndicator
            cell.accessibilityIdentifier = "sync-provider"
        case .syncToggle:
            cell.textLabel?.text = "Sync this library"
            cell.detailTextLabel?.text = environment.backendSelection.syncsPlainText
                ? SyncBackendSelectionStore.plainTextSummary
                : (environment.backendSelection.availableProviders.count > 1
                    ? "Encrypted before it is sent. Only one cloud provider is writable at a time."
                    : "Encrypted before it is sent to iCloud.")
            let control = UISwitch()
            control.isOn = SyncCoordinator.isEnabled
            control.accessibilityIdentifier = "icloud-sync"
            control.addAction(UIAction { [weak self, weak control] _ in
                guard let self, let control else { return }
                self.environment.syncCoordinator.setEnabled(control.isOn)
                self.tableView.reloadData()
            }, for: .valueChanged)
            cell.accessoryView = control
            cell.selectionStyle = .none
        case .syncStatus:
            cell.textLabel?.text = "Status"
            cell.detailTextLabel?.text = environment.syncCoordinator.statusDescription
            cell.selectionStyle = .none
        case .addAndroidPhone:
            cell.textLabel?.text = ICloudPhoneLinkText.rowTitle
            cell.imageView?.image = UIImage(systemName: "plus.circle")
            cell.textLabel?.textColor = AppTheme.tint
            cell.accessibilityTraits.insert(.button)
            cell.accessibilityIdentifier = "androidLink.row"
        case .syncNow:
            cell.textLabel?.text = "Sync Now"
            cell.imageView?.image = UIImage(systemName: "arrow.triangle.2.circlepath")
            cell.textLabel?.textColor = AppTheme.tint
        case .syncRecovery:
            if let action = environment.syncCoordinator.recoveryAction {
                cell.textLabel?.text = action.buttonTitle
                cell.detailTextLabel?.text = action.explanation
            }
            cell.imageView?.image = UIImage(systemName: "exclamationmark.shield")
            cell.textLabel?.textColor = AppTheme.warning
        case .vaultStatus:
            cell.textLabel?.text = "Secure Snippets Status"
            if !environment.secureStore.hasVault {
                cell.detailTextLabel?.text = "Not set up. Make any snippet secure to create your encrypted vault."
            } else if environment.vaultSession.state.isUnlocked {
                cell.detailTextLabel?.text = "Unlocked for this session. Secure snippets still authenticate before reveal or insertion."
            } else {
                cell.detailTextLabel?.text = "Locked. Secure snippets stay encrypted until you authenticate."
            }
            cell.imageView?.image = UIImage(
                systemName: environment.vaultSession.state.isUnlocked ? "lock.open" : "lock"
            )
            cell.selectionStyle = .none
        case .keychainStatus:
            cell.textLabel?.text = "Key Storage"
            cell.detailTextLabel?.text = environment.vaultSession.keychainStatusDescription
            cell.selectionStyle = .none
        case .lockVault:
            cell.textLabel?.text = "Lock Now"
            cell.imageView?.image = UIImage(systemName: "lock")
            cell.textLabel?.textColor = AppTheme.tint
        case .addRecovery:
            cell.textLabel?.text = "Add Recovery Key"
            cell.detailTextLabel?.text = "Create the offline recovery key this vault does not have yet."
            cell.imageView?.image = UIImage(systemName: "key")
        case .restoreRecovery:
            cell.textLabel?.text = "Restore with Recovery Key"
            cell.imageView?.image = UIImage(systemName: "key.viewfinder")
        case .forgetVault:
            cell.textLabel?.text = "Remove Secure Snippets from This Device"
            cell.detailTextLabel?.text = environment.secureStore.usesSynchronizableVaultKey
                ? "The shared Keychain key remains available to your other devices."
                : "This also removes the device-only vault key."
            cell.textLabel?.textColor = .systemRed
            cell.imageView?.image = UIImage(systemName: "trash")
        case .diagnosticsStatus:
            let summary = environment.diagnostics.summary()
            cell.textLabel?.text = "Persistent Logs"
            let bytes = ByteCountFormatter.string(
                fromByteCount: Int64(min(summary.byteCount, UInt64(Int64.max))),
                countStyle: .file)
            var detail = summary.storageAvailable
                ? "\(summary.fileCount) file(s), \(bytes). Kept for up to \(DiagnosticsService.retentionDays) days."
                : "The diagnostics folder is unavailable."
            if summary.privacyCleanupNeeded {
                detail += " Legacy audit cleanup still needs attention."
                cell.detailTextLabel?.textColor = .systemRed
            }
            cell.detailTextLabel?.text = detail
            cell.selectionStyle = .none
        case .exportDiagnostics:
            cell.textLabel?.text = "Export Diagnostic Logs"
            cell.detailTextLabel?.text = "Plaintext JSON Lines. Operation counts, CloudKit "
                + "callback and scheduler states, sign-in stages and HTTP status codes, Git key-replacement outcomes and reasons, Android phone link outcomes, reasons and timings, paste outcomes and methods, insertion stages, interruption reasons and source categories, selection verification and restoration outcomes, Accessibility replacement outcomes, write-attempt status and timings, delete-attempt counts, paste-dispatch status, clipboard restoration outcomes and timings, Secure Paste stages, destination categories, failure reasons, retry and focus-confirmation counts, authentication-handoff status and numeric AX codes, and secure-snippet keywords may be included; "
                + "bodies, clipboard contents, names, tags, IDs, paths, account keys, account IDs, tokens, keys and ciphertext are excluded."
            cell.imageView?.image = UIImage(systemName: "square.and.arrow.up")
            cell.textLabel?.textColor = AppTheme.tint
        case .deleteDiagnostics:
            cell.textLabel?.text = "Delete Diagnostic Logs"
            cell.imageView?.image = UIImage(systemName: "trash")
            cell.textLabel?.textColor = .systemRed
        }
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        let row = rows(in: visibleSections[indexPath.section])[indexPath.row]
        switch row {
        case .syncProvider:
            chooseSyncProvider()
        case .addAndroidPhone:
            present(AndroidPhoneLinkViewController.sheet(link: environment.androidPhoneLink), animated: true)
        case .syncNow:
            environment.syncCoordinator.syncNow()
        case .syncRecovery:
            performSyncRecovery()
        case .lockVault:
            environment.vaultSession.lock()
        case .addRecovery:
            addRecoveryKey()
        case .restoreRecovery:
            promptForRecoveryKey()
        case .forgetVault:
            confirmForgetVault()
        case .exportDiagnostics:
            exportDiagnostics()
        case .deleteDiagnostics:
            confirmDeleteDiagnostics()
        default:
            break
        }
    }

    private func rows(in section: Section) -> [Row] {
        switch section {
        case .sync:
            var rows: [Row] = environment.backendSelection.availableProviders.count > 1
                ? [.syncProvider, .syncToggle, .syncStatus]
                : [.syncToggle, .syncStatus]
            if environment.androidPhoneLink.isOffered { rows.append(.addAndroidPhone) }
            if environment.syncCoordinator.recoveryAction != nil {
                rows.append(.syncRecovery)
            } else if environment.syncCoordinator.canRequestManualSync {
                rows.append(.syncNow)
            }
            return rows
        case .security:
            var rows: [Row] = [.vaultStatus, .keychainStatus]
            if environment.secureStore.hasVault {
                rows.append(.lockVault)
                if !environment.secureStore.hasRecoveryKey { rows.append(.addRecovery) }
                rows.append(.restoreRecovery)
                rows.append(.forgetVault)
            }
            return rows
        case .diagnostics:
            return [.diagnosticsStatus, .exportDiagnostics, .deleteDiagnostics]
        }
    }

    private func revealHighlightedRowIfNeeded() {
        guard !didRevealHighlightedRow, let highlightedRow else { return }
        didRevealHighlightedRow = true

        let candidateIDs: Set<SettingsRowID> = switch highlightedRow {
        case .cloudAccount: [.cloudProvider, .syncEnabled]
        case .vaultSetup: [.vaultStatus]
        case .recoveryKey, .restoreRecovery, .forgetVault: [highlightedRow, .vaultStatus]
        default: [highlightedRow]
        }

        for (sectionIndex, section) in visibleSections.enumerated() {
            let sectionRows = rows(in: section)
            guard let rowIndex = sectionRows.firstIndex(where: {
                candidateIDs.contains(settingsRowID(for: $0))
            }) else { continue }
            reveal(indexPath: IndexPath(row: rowIndex, section: sectionIndex))
            return
        }

        if let firstSection = visibleSections.first, !rows(in: firstSection).isEmpty {
            reveal(indexPath: IndexPath(row: 0, section: 0))
        }
    }

    private func reveal(indexPath: IndexPath) {
        tableView.scrollToRow(at: indexPath, at: .middle, animated: true)
        tableView.selectRow(at: indexPath, animated: true, scrollPosition: .none)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.7) { [weak self] in
            self?.tableView.deselectRow(at: indexPath, animated: true)
        }
    }

    private func settingsRowID(for row: Row) -> SettingsRowID {
        switch row {
        case .syncProvider: .cloudProvider
        case .syncToggle: .syncEnabled
        case .syncStatus: .syncStatus
        case .addAndroidPhone: .addAndroidPhone
        case .syncNow: .syncNow
        case .syncRecovery: .syncRecovery
        case .vaultStatus: .vaultStatus
        case .keychainStatus: .keyStorage
        case .lockVault: .lockVault
        case .addRecovery: .recoveryKey
        case .restoreRecovery: .restoreRecovery
        case .forgetVault: .forgetVault
        case .diagnosticsStatus: .persistentLogs
        case .exportDiagnostics: .exportLogs
        case .deleteDiagnostics: .deleteLogs
        }
    }

    private func chooseSyncProvider() {
        let selection = environment.backendSelection
        guard selection.availableProviders.count > 1 else { return }
        let current = selection.provider
        let alert = UIAlertController(
            title: "Cloud Provider",
            message: "Switching keeps your snippets and the other provider’s copy.",
            preferredStyle: .actionSheet)
        alert.addAction(UIAlertAction(title: current == .iCloud ? "iCloud ✓" : "iCloud", style: .default) { [weak self] _ in
            self?.confirmProviderSwitch(to: .iCloud)
        })
        if selection.snippetsCloudEnabled {
            alert.addAction(UIAlertAction(
                title: current == .snippetsCloud ? "Snippets Cloud ✓" : "Snippets Cloud…", style: .default
            ) { [weak self] _ in
                self?.showSnippetsCloudAccount()
            })
        }
        if selection.gitSyncEnabled {
            alert.addAction(UIAlertAction(
                title: current == .git ? "Git Repository ✓" : "Git Repository…", style: .default
            ) { [weak self] _ in
                self?.showGitRepository()
            })
        }
        if !selection.snippetsCloudEnabled {
            // Snippets Cloud credential maintenance belongs to builds that offer it.
        } else if selection.cloudCredentialResetRequired {
            alert.addAction(UIAlertAction(
                title: "Reset Unreadable Cloud Sign-In",
                style: .destructive
            ) { [weak self] _ in
                self?.confirmUnreadableCloudCredentialReset()
            })
        } else if selection.hasPendingRemoteRevocation || selection.hasPendingLocalErase {
            alert.addAction(UIAlertAction(
                title: "Retry Sign Out",
                style: .destructive
            ) { [weak self] _ in
                self?.retryInterruptedCloudSignOut()
            })
        } else if selection.hasCloudSession {
            alert.addAction(UIAlertAction(
                title: "Sign Out of Snippets Cloud on This Device",
                style: .destructive
            ) { [weak self] _ in
                guard let self else { return }
                confirmCloudSignOut()
            })
        }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        if let popover = alert.popoverPresentationController {
            // Anchored to the Cloud Provider row when it is on screen.
            if let row = tableView.visibleCells.first(where: { $0.accessibilityIdentifier == "sync-provider" }) {
                popover.sourceView = row
                popover.sourceRect = row.bounds
            } else {
                popover.sourceView = view
                popover.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.midY, width: 1, height: 1)
            }
        }
        present(alert, animated: true)
    }

    private func showSnippetsCloudAccount() {
        let controller = SnippetsCloudAccountViewController(
            environment: environment,
            bootstrap: cloudBootstrap,
            continueSetup: { [weak self] in
                guard let self else { return }
                if cloudBootstrap.hasPendingRecoveryKit && cloudBootstrap.stateForDisplay() == .ready { authenticateRecoveryKitPresentation() }
                else { configureSnippetsCloud() }
            },
            switchToCloud: { [weak self] in self?.confirmProviderSwitch(to: .snippetsCloud) },
            syncNow: { [weak self] in self?.syncSnippetsCloudBeforeShowingReady() },
            addDevice: { [weak self] in self?.presentCloudScanner(mode: .pairing) },
            replaceRecoveryKit: { [weak self] in
                self?.runCloudTask(title: "Couldn’t Replace Recovery Kit") {
                    guard let self else { return }
                    try self.presentCloudState(
                        try await self.cloudBootstrap.prepareRecoveryReplacement())
                }
            },
            showAccountKey: { [weak self] in self?.showCloudAccountKey() },
            changeAccount: { [weak self] in
                self?.confirmCloudAccountChange()
            },
            changeLibrary: { [weak self] in
                guard let self else { return }
                navigationController?.popViewController(animated: true)
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    do {
                        try presentCloudState(try await cloudBootstrap.changeLibrary(
                            chooseLibrary: chooseCloudLibrary))
                    } catch is CancellationError {
                        // Explicit chooser cancellation leaves the current library intact.
                    } catch {
                        showError(title: "Couldn’t Change Library", error: error)
                    }
                }
            },
            disconnect: { [weak self] in self?.confirmCloudSignOut() })
        navigationController?.pushViewController(controller, animated: true)
    }

    private func showGitRepository() {
        let controller = GitSyncSettingsViewController(
            environment: environment,
            requestProviderSwitch: { [weak self] in self?.confirmProviderSwitch(to: .git) })
        navigationController?.pushViewController(controller, animated: true)
    }

    private func confirmProviderSwitch(to provider: SyncBackendSelectionStore.Provider) {
        let current = environment.backendSelection.provider
        guard current != provider else { return }
        if provider == .snippetsCloud {
            guard cloudBootstrap.stateForDisplay() == .ready else {
                configureSnippetsCloud()
                return
            }
        }
        if provider == .git, !environment.backendSelection.gitIsReady {
            showGitRepository()
            return
        }
        let copy = environment.backendSelection.switchConfirmation(
            to: provider, snippetCount: environment.store.snippets.count, syncEnabled: SyncCoordinator.isEnabled,
            device: UIDevice.current.userInterfaceIdiom == .pad ? "iPad" : "iPhone",
            snippetsCloudLibraryID: cloudBootstrap.libraryID)
        let alert = UIAlertController(title: copy.title, message: copy.message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        let switchAction = UIAlertAction(title: "Switch and Sync", style: .default) {
            [weak self] _ in
            guard let self else { return }
            syncSelectedProviderAfterSwitch(provider)
        }
        alert.addAction(switchAction)
        alert.preferredAction = switchAction
        present(alert, animated: true)
    }

    private func syncSelectedProviderAfterSwitch(_ provider: SyncBackendSelectionStore.Provider) {
        let progress = UIAlertController(
            title: "Switching to \(provider.displayName)…",
            message: "Checking destination · comparing libraries · uploading changes · verifying sync",
            preferredStyle: .alert)
        present(progress, animated: true)
        Task { @MainActor [weak self, weak progress] in
            guard let self else { return }
            let result = await environment.syncCoordinator.switchProvider(to: provider)
            progress?.dismiss(animated: true) { [weak self] in
                guard let self else { return }
                tableView.reloadData()
                // Success shows in the status line; only a problem needs an alert.
                if case .completed(.idle(let lastSync)) = result, lastSync != nil {
                    UIAccessibility.post(
                        notification: .announcement, argument: "\(provider.displayName) is active and up to date.")
                    return
                }
                let done = UIAlertController(
                    title: "Switch Needs Attention",
                    message: "Your libraries were not deleted. \(environment.syncCoordinator.statusDescription)",
                    preferredStyle: .alert)
                done.addAction(UIAlertAction(title: "OK", style: .default))
                present(done, animated: true)
            }
        }
    }

    private func configureSnippetsCloud() {
        let selection = environment.backendSelection
        guard selection.snippetsCloudEnabled else { return }
        let bootstrapState = cloudBootstrap.stateForDisplay()
        if bootstrapState == .setupInterrupted || bootstrapState == .setupStateUnverified {
            try? presentCloudState(bootstrapState)
            return
        }
        if selection.cloudCredentialResetRequired {
            confirmUnreadableCloudCredentialReset()
            return
        }
        if selection.hasPendingRemoteRevocation || selection.hasPendingLocalErase {
            retryInterruptedCloudSignOut()
            return
        }
        guard let bundled = SyncBackendSelectionStore.bundledServerURL else {
            let unavailable = UIAlertController(
                title: "Snippets Cloud Isn’t Configured",
                message: "This build has no verified cloud endpoint. A self-hosted build must pin its server address at build time.",
                preferredStyle: .alert)
            unavailable.addAction(UIAlertAction(title: "OK", style: .default))
            present(unavailable, animated: true)
            return
        }
        if selection.hasCloudSession {
            do {
                try presentCloudState(cloudBootstrap.state())
            } catch {
                showError(title: "Couldn’t Open Snippets Cloud", error: error)
            }
            return
        }
        signInToSnippetsCloud(bundled, selection: selection)
    }

    private func confirmUnreadableCloudCredentialReset() {
        let alert = UIAlertController(
            title: "Reset Unreadable Cloud Sign-In?",
            message: "Snippets cannot verify the saved sign-in history or confirm that every older sign-in was disconnected. Unreadable sessions cannot be signed out remotely and may remain active until they expire. Reset removes this device’s cloud connection and its access to open the library; local snippets and the cloud library are not deleted.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        alert.addAction(UIAlertAction(title: "Reset This Device", style: .destructive) {
            [weak self] _ in
            guard let self else { return }
            runCloudTask(title: "Couldn’t Reset Cloud Sign-In") {
                try await self.environment.syncCoordinator.withQuiescedCloudTransport {
                    try self.cloudBootstrap.resetUnreadableCredentialsOnThisDevice()
                }
                self.tableView.reloadData()
            }
        })
        present(alert, animated: true)
    }

    private func retryInterruptedCloudSignOut() {
        runCloudTask(title: "Couldn’t Finish Signing Out") { [weak self] in
            guard let self else { return }
            try await environment.syncCoordinator.withQuiescedCloudTransport {
                try await self.cloudBootstrap.signOutThisDevice()
            }
            tableView.reloadData()
        }
    }

    private func signInToSnippetsCloud(
        _ serverURL: URL,
        selection: SyncBackendSelectionStore,
        changeAccount: Bool = false
    ) {
        guard !cloudSignInInProgress else { return }
        cloudSignInInProgress = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                cloudSignInInProgress = false
                reloadVisibleCloudAccountPage()
            }
            do {
                let state = try await cloudBootstrap.signIn(
                    serverURL: serverURL,
                    changeAccount: changeAccount,
                    chooseLibrary: chooseCloudLibrary,
                    authenticate: authenticateCloudAccount)
                reloadVisibleCloudAccountPage()
                try presentCloudState(state)
            } catch is CancellationError {
                // The native sign-in sheet was cancelled.
            } catch SnippetsCloudAccountKeySignInFailure.cancelled {
            } catch {
                showError(title: "Couldn’t Sign In to Snippets Cloud", error: error)
            }
        }
    }

    /// The account page stays pushed while the sign-in sheet is presented over it.
    /// Refresh it so its Account ID and actions match the new session.
    private func reloadVisibleCloudAccountPage() {
        navigationController?.viewControllers
            .compactMap { $0 as? SnippetsCloudAccountViewController }
            .forEach { $0.tableView.reloadData() }
    }

    private func authenticateCloudAccount(_ flow: SnippetsCloudAccountKeySignInFlow) async throws {
        try await CloudAccountKeySignInViewController.authenticate(flow: flow, presenting: self)
    }

    /// Uses the same fresh device-owner authentication as recovery-kit disclosure.
    private func showCloudAccountKey() {
        guard environment.backendSelection.cloudAccountKeyIsStored else {
            // ADR 0007: a device signed in by another device never received the key.
            let alert = UIAlertController(
                title: "Account Key",
                message: SnippetsCloudAccountKeyCopy.signedInByAnotherDevice,
                preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default))
            ((try? CloudAccountKeySignInViewController.visiblePresenter(for: self)) ?? self)
                .present(alert, animated: true)
            return
        }
        runCloudTask(title: "Couldn’t Show Account Key") { [weak self] in
            guard let self else { return }
            try await requireDeviceOwnerAuthentication(
                reason: "Show your Snippets Cloud account key")
            let key = try environment.backendSelection.cloudAccountKeyAfterLocalAuthentication()
            let controller = CloudAccountKeyRevealViewController(key: key)
            let navigation = UINavigationController(rootViewController: controller)
            navigation.modalPresentationStyle = .formSheet
            try CloudAccountKeySignInViewController.visiblePresenter(for: self)
                .present(navigation, animated: true)
        }
    }

    private func confirmCloudAccountChange() {
        guard let server = SyncBackendSelectionStore.bundledServerURL else { return }
        let alert = UIAlertController(
            title: "Change Snippets Cloud Account?",
            message: "Current library: Library ID \(cloudBootstrap.libraryID ?? "—")\n\nYour current cloud library and local snippets will not be deleted. After sign-in, Snippets will show the new Library ID and ask before switching.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        alert.addAction(UIAlertAction(title: "Choose Another Account", style: .default) {
            [weak self] _ in
            guard let self else { return }
            self.signInToSnippetsCloud(
                server,
                selection: self.environment.backendSelection,
                changeAccount: true)
        })
        present(alert, animated: true)
    }

    private func chooseCloudLibrary(
        _ choices: [SnippetsCloudLibraryChoice]
    ) async throws -> UUID {
        try await withCheckedThrowingContinuation { continuation in
            let isSwitchConfirmation = choices.count == 1 && cloudBootstrap.libraryID != nil
            let alert = UIAlertController(
                title: isSwitchConfirmation
                    ? "Switch Snippets Library?"
                    : "Choose a Snippets Library",
                message: isSwitchConfirmation
                    ? "Current: Library ID \(cloudBootstrap.libraryID ?? "—")\nNew: Library ID \(choices[0].libraryID)\n\nThe current cloud library will not be deleted. The new library may require an approved device or recovery kit."
                    : "This account can open more than one encrypted library. Choose which one to use on this device.",
                preferredStyle: .alert)
            for choice in choices {
                let role = choice.role.prefix(1).uppercased() + choice.role.dropFirst()
                alert.addAction(UIAlertAction(
                    title: "Library ID \(choice.libraryID) · \(role)",
                    style: .default
                ) { _ in
                    continuation.resume(returning: choice.spaceID)
                })
            }
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in
                continuation.resume(throwing: CancellationError())
            })
            present(alert, animated: true)
        }
    }

    private func presentCloudState(_ state: SnippetsCloudAccountBootstrap.State) throws {
        switch state {
        case .signedOut:
            configureSnippetsCloud()
        case .ready:
            continueAfterCloudBecameReady()
        case .setupInterrupted:
            presentInterruptedCloudSetup()
        case .setupStateUnverified:
            presentUnverifiedCloudSetupState()
        case .needsTrustedDeviceOrRecovery:
            presentCloudUnlockMenu()
        case .waitingForApproval(let payload, let code, let expiresAt):
            presentPairingQR(
                payload: payload,
                confirmationCode: code,
                expiresAt: expiresAt)
        case .approvalReady(let code):
            confirmPairingApproval(code: code)
        case .deviceSignInApprovalReady(let code):
            confirmDeviceSignInApproval(code: code)
        case .deviceSignInApproved:
            tableView.reloadData()
            let done = UIAlertController(
                title: "New Device Signed In",
                message: SnippetsCloudPairingApprovalCopy.deviceSignInApprovedMessage,
                preferredStyle: .alert)
            done.addAction(UIAlertAction(title: "OK", style: .default))
            present(done, animated: true)
        case .localAuthenticationRequired(let action):
            authenticateAndContinue(action: action)
        case .recoveryKitAuthenticationRequired:
            authenticateRecoveryKitPresentation()
        case .recoveryKitReady(let payload, let code):
            presentRecoveryKit(payload: payload, longCode: code)
        }
    }

    private func presentInterruptedCloudSetup() {
        let alert = UIAlertController(
            title: "Library Setup Was Interrupted",
            message: "Snippets was preparing this cloud library but could not determine whether it is new or already contains encrypted data. Local snippets remain available while cloud setup is paused.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Not Now", style: .cancel))
        alert.addAction(UIAlertAction(title: "Resume Setup", style: .default) {
            [weak self] _ in
            self?.runCloudTask(title: "Couldn’t Resume Library Setup") {
                guard let self else { return }
                try self.presentCloudState(
                    try await self.cloudBootstrap.resumePostAuthorizationSetup(
                        reauthenticatingIfNeededWith: self.authenticateCloudAccount))
            }
        })
        present(alert, animated: true)
    }

    private func presentUnverifiedCloudSetupState() {
        let alert = UIAlertController(
            title: "Cloud Setup State Could Not Be Verified",
            message: "Snippets could not read the saved cloud setup transaction. Local snippets remain available and cloud sync is paused.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Not Now", style: .cancel))
        alert.addAction(UIAlertAction(title: "Retry", style: .default) { [weak self] _ in
            guard let self else { return }
            runCloudTask(title: "Couldn’t Verify Cloud Setup") {
                try self.presentCloudState(self.cloudBootstrap.state())
            }
        })
        present(alert, animated: true)
    }

    private func authenticateRecoveryKitPresentation() {
        runCloudTask(title: "Couldn’t Reveal Recovery Kit") { [weak self] in
            guard let self else { return }
            try await requireDeviceOwnerAuthentication(
                reason: "Reveal your Snippets Cloud recovery kit")
            try presentCloudState(
                cloudBootstrap.revealRecoveryKitAfterLocalAuthentication())
        }
    }

    private func presentCloudUnlockMenu() {
        let alert = UIAlertController(
            title: "Unlock Your Encrypted Library",
            message: "Use a device that already has this library, or your offline recovery kit. Snippets Cloud cannot read or recover the library key.",
            preferredStyle: .actionSheet)
        alert.addAction(UIAlertAction(title: "Use an Approved Device", style: .default) {
            [weak self] _ in
            self?.runCloudTask(title: "Couldn’t Create Invitation") {
                guard let self else { return }
                try self.presentCloudState(try await self.cloudBootstrap.beginPairing())
            }
        })
        alert.addAction(UIAlertAction(title: "Scan Recovery QR", style: .default) {
            [weak self] _ in self?.presentCloudScanner(mode: .recovery)
        })
        alert.addAction(UIAlertAction(title: "Enter Recovery Code", style: .default) {
            [weak self] _ in self?.promptForCloudRecoveryCode()
        })
        alert.addAction(UIAlertAction(title: "I Have Neither", style: .destructive) {
            [weak self] _ in self?.showIrrecoverableCloudDataWarning()
        })
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        presentActionSheet(alert)
    }

    private func syncSnippetsCloudBeforeShowingReady() {
        let progress = UIAlertController(
            title: "Syncing Your Library…",
            message: "Account connected. Snippets is downloading and verifying your encrypted library.",
            preferredStyle: .alert)
        present(progress, animated: true)
        Task { @MainActor [weak self, weak progress] in
            guard let self else { return }
            let result = await environment.syncCoordinator.requestSync()
            progress?.dismiss(animated: true) { [weak self] in
                guard let self else { return }
                tableView.reloadData()
                let alert: UIAlertController
                if case .completed(.idle(let lastSync)) = result, lastSync != nil {
                    alert = UIAlertController(
                        title: "Snippets Cloud Is Up to Date",
                        message: "\(environment.store.snippets.count) snippets are available on this device. The first verified sync completed successfully.",
                        preferredStyle: .alert)
                } else {
                    alert = UIAlertController(
                        title: "Account Connected — Sync Needs Attention",
                        message: "Your local snippets are safe. Setup will remain incomplete until a sync finishes. \(environment.syncCoordinator.statusDescription)",
                        preferredStyle: .alert)
                }
                alert.addAction(UIAlertAction(title: "OK", style: .default))
                present(alert, animated: true)
            }
        }
    }

    private func presentPairingQR(
        payload: String,
        confirmationCode: String,
        expiresAt: Date
    ) {
        let controller = CloudPairingWaitViewController(
            payload: payload,
            confirmationCode: confirmationCode,
            expiresAt: expiresAt,
            poll: { [cloudBootstrap] in try await cloudBootstrap.checkPairing() },
            stateChanged: { [weak self] state in
                try? self?.presentCloudState(state)
            },
            cancel: { [cloudBootstrap] in try? await cloudBootstrap.cancelPairing() })
        present(UINavigationController(rootViewController: controller), animated: true)
    }

    private func presentRecoveryKit(payload: String, longCode: String) {
        let controller = RecoveryKitViewController(
            payload: payload,
            longCode: longCode,
            verified: { [weak self] in
                guard let self else { return }
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    do {
                        try await cloudBootstrap.acknowledgeRecoveryKitSaved()
                        continueAfterCloudBecameReady()
                    } catch {
                        showError(title: "Couldn’t Finish Setup", error: error)
                    }
                }
            })
        present(UINavigationController(rootViewController: controller), animated: true)
    }

    private func continueAfterCloudBecameReady() {
        tableView.reloadData()
        if environment.backendSelection.provider == .snippetsCloud {
            environment.syncCoordinator.reloadProviderSelection()
            syncSnippetsCloudBeforeShowingReady()
        } else {
            confirmProviderSwitch(to: .snippetsCloud)
        }
    }

    private func presentCloudScanner(mode: CloudQRScannerViewController.Mode) {
        guard DataScannerViewController.isSupported,
              DataScannerViewController.isAvailable else {
            let alert = UIAlertController(
                title: "Camera Scanning Is Unavailable",
                message: mode == .recovery
                    ? "Use Enter Recovery Code instead."
                    : "Open this screen on an iPhone or iPad with an available camera.",
                preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default))
            present(alert, animated: true)
            return
        }
        let scanner = CloudQRScannerViewController(mode: mode) { [weak self] payload in
            guard let self else { return }
            switch mode {
            case .pairing:
                runCloudTask(title: "Couldn’t Read Invitation") {
                    try self.presentCloudState(
                        try await self.cloudBootstrap.prepareApproval(qrPayload: payload))
                }
            case .recovery:
                restoreCloudLibrary(with: payload)
            }
        }
        present(UINavigationController(rootViewController: scanner), animated: true)
    }

    private func confirmPairingApproval(code: String) {
        let alert = UIAlertController(
            title: "Approve This Device?",
            message: SnippetsCloudPairingApprovalCopy.message(
                code: code,
                localAuthentication: "Face ID or Touch ID"),
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { [weak self] _ in
            try? self?.cloudBootstrap.cancelApproval()
        })
        alert.addAction(UIAlertAction(
            title: SnippetsCloudPairingApprovalCopy.approveButtonTitle(code: code),
            style: .default
        ) { [weak self] _ in
            self?.authenticateAndContinue(action: .approveDevice)
        })
        present(alert, animated: true)
    }

    /// ADR 0007: the code and warning are shown before any network call; approval then
    /// requires the same fresh device-owner authentication as pairing approval.
    private func confirmDeviceSignInApproval(code: String) {
        let alert = UIAlertController(
            title: "Sign In a New Device?",
            message: SnippetsCloudPairingApprovalCopy.deviceSignInMessage(code: code),
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { [weak self] _ in
            try? self?.cloudBootstrap.cancelApproval()
        })
        alert.addAction(UIAlertAction(
            title: SnippetsCloudPairingApprovalCopy.approveButtonTitle(code: code),
            style: .default
        ) { [weak self] _ in
            self?.authenticateAndContinue(action: .signInDevice)
        })
        present(alert, animated: true)
    }

    private func authenticateAndContinue(action: SnippetsCloudAccountBootstrap.LocalAction) {
        runCloudTask(title: "Approval Failed") { [weak self] in
            guard let self else { return }
            let reason = switch action {
            case .approveDevice: "Approve a new device for your encrypted Snippets library"
            case .signInDevice: "Sign in a new device to your Snippets Cloud account"
            case .replaceRecovery: "Replace your Snippets Cloud recovery kit"
            }
            try await requireDeviceOwnerAuthentication(reason: reason)
            try presentCloudState(try await cloudBootstrap.continueAfterLocalAuthentication())
        }
    }

    private func promptForCloudRecoveryCode() {
        let controller = CloudRecoveryCodeViewController(
            restore: { [weak self] value in self?.restoreCloudLibrary(with: value) },
            scan: { [weak self] in self?.presentCloudScanner(mode: .recovery) })
        present(UINavigationController(rootViewController: controller), animated: true)
    }

    private func restoreCloudLibrary(with value: String) {
        runCloudTask(title: "Couldn’t Restore Library") { [weak self] in
            guard let self else { return }
            try presentCloudState(try await cloudBootstrap.restore(recoveryCodeOrQR: value))
        }
    }

    private func showIrrecoverableCloudDataWarning() {
        let alert = UIAlertController(
            title: "Old Data Cannot Be Recovered",
            message: "Your account can still be used, but without any approved device or the recovery kit, the old encrypted snippets are mathematically unrecoverable. Snippets Cloud has no decryption key.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "I Understand", style: .default))
        present(alert, animated: true)
    }

    private func confirmCloudSignOut() {
        let recoveryStatus = cloudBootstrap.recoveryKitStatus
        let recoveryMessage = switch recoveryStatus {
        case .verifiedCurrent: "Verified against the current cloud recovery envelope."
        case .knownReplaced:
            "Your previously saved recovery kit was replaced and can no longer unlock this library."
        case .statusUnconfirmed:
            "The saved verification will be checked against the server before disconnecting."
        case .neverVerified: "Not verified on this device."
        case .replacementInProgress: "Finish saving and checking the replacement recovery kit first."
        }
        let alert = UIAlertController(
            title: "Disconnect Snippets Cloud from This Device?",
            message: "This removes this device’s cloud connection and its access to open the library. Your cloud library is not deleted. You will need another approved device or the recovery kit to reconnect. \(SnippetsCloudAccountKeyCopy.signOutReminder)\n\nRecovery check: \(recoveryMessage)",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        guard recoveryStatus != .knownReplaced,
              recoveryStatus != .replacementInProgress else {
            present(alert, animated: true)
            return
        }
        alert.addAction(UIAlertAction(title: "Disconnect This Device", style: .destructive) { [weak self] _ in
            self?.runCloudTask(title: "Couldn’t Sign Out") {
                guard let self else { return }
                try await self.environment.syncCoordinator.withQuiescedCloudTransport {
                    try await self.cloudBootstrap.signOutThisDevice()
                }
                self.tableView.reloadData()
                self.reloadVisibleCloudAccountPage()
            }
        })
        present(alert, animated: true)
    }

    private func runCloudTask(
        title: String,
        operation: @escaping @MainActor () async throws -> Void
    ) {
        Task { @MainActor [weak self] in
            do { try await operation() }
            catch is CancellationError { }
            catch SnippetsCloudAccountKeySignInFailure.cancelled { }
            catch { self?.showError(title: title, error: error) }
        }
    }

    private func presentActionSheet(_ alert: UIAlertController) {
        if let popover = alert.popoverPresentationController {
            popover.sourceView = view
            popover.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.midY, width: 1, height: 1)
        }
        present(alert, animated: true)
    }

    private func exportDiagnostics() {
        let destination = FileManager.default.temporaryDirectory.appendingPathComponent(
            DiagnosticsService.suggestedExportFilename(),
            isDirectory: false)
        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                let result = try await environment.diagnostics.export(to: destination)
                temporaryExportURL = result.url
                let picker = UIDocumentPickerViewController(
                    forExporting: [result.url],
                    asCopy: true)
                picker.delegate = self
                present(picker, animated: true)
            } catch {
                showError(title: "Couldn’t Export Diagnostics", error: error)
            }
            tableView.reloadData()
        }
    }

    private func confirmDeleteDiagnostics() {
        let alert = UIAlertController(
            title: "Delete Diagnostic Logs?",
            message: "This permanently removes retained diagnostics and any legacy reveal-audit file from this device.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        alert.addAction(UIAlertAction(title: "Delete Logs", style: .destructive) {
            [weak self] _ in
            guard let self else { return }
            Task { @MainActor in
                await self.environment.diagnostics.deleteStoredLogs()
                self.tableView.reloadData()
            }
        })
        present(alert, animated: true)
    }

    func documentPicker(
        _ controller: UIDocumentPickerViewController,
        didPickDocumentsAt urls: [URL]
    ) {
        removeTemporaryExport()
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        removeTemporaryExport()
    }

    private func removeTemporaryExport() {
        if let temporaryExportURL {
            try? FileManager.default.removeItem(at: temporaryExportURL)
        }
        temporaryExportURL = nil
    }

    private func performSyncRecovery() {
        // Startup prerequisites such as a temporarily unreadable sync key use
        // `needsAttention` with Check Again rather than a sticky halt. The coordinator
        // owns exact action validation for both state shapes.
        guard let action = environment.syncCoordinator.recoveryAction else { return }

        guard action.confirmationTitle != nil else {
            environment.syncCoordinator.performRecovery(action)
            tableView.reloadData()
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

    private func addRecoveryKey() {
        Task { @MainActor in
            do {
                let pending = try await environment.vaultSession.withOneUseAuthentication(
                    reason: "Create and display a recovery key"
                ) {
                    try environment.secureStore.prepareRecoveryKeyAddition()
                }
                guard let pending else { return }
                showRecoveryKey(pending)
            } catch {
                showError(title: "Couldn’t Add Recovery Key", error: error)
            }
        }
    }

    private func showRecoveryKey(_ pending: SecureSnippetStore.PendingRecoveryKeyAddition) {
        let key = pending.recoveryKeyText
        let alert = UIAlertController(
            title: "Save Your Recovery Key",
            message: "Store this somewhere safe.\n\n\(key)",
            preferredStyle: .alert
        )
        let commit = { [weak self] in
            guard let self else { return }
            do {
                _ = try self.environment.performLocalSecureChange {
                    try self.environment.secureStore.commitRecoveryKeyAddition(pending)
                }
                self.tableView.reloadData()
            } catch {
                self.showError(title: "Couldn’t Add Recovery Key", error: error)
            }
        }
        alert.addAction(UIAlertAction(title: "Copy & Save", style: .default) { _ in
            RecoveryKeyPasteboard.copy(key)
            commit()
        })
        alert.addAction(UIAlertAction(title: "I’ve Saved It", style: .default) { _ in commit() })
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in pending.cancel() })
        present(alert, animated: true)
    }

    private func promptForRecoveryKey() {
        let alert = UIAlertController(
            title: "Restore Vault Key",
            message: "Enter the recovery key created when Secure Snippets was set up.",
            preferredStyle: .alert
        )
        alert.addTextField { field in
            field.placeholder = "Recovery key"
            field.accessibilityIdentifier = "recovery-key"
            RecoveryKeyInputProtection.configure(field)
        }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        alert.addAction(UIAlertAction(title: "Restore", style: .default) { [weak self, weak alert] _ in
            guard let self, let field = alert?.textFields?.first,
                  let text = field.text else { return }
            field.text = nil
            do {
                try self.environment.performLocalSecureChange {
                    try self.environment.secureStore.restoreKey(fromRecoveryKey: text)
                }
                self.tableView.reloadData()
            } catch {
                self.showError(title: "Couldn’t Restore Vault Key", error: error)
            }
        })
        present(alert, animated: true)
    }

    private func confirmForgetVault() {
        let syncWarning = SyncCoordinator.isEnabled
            ? "Turn off cloud sync first."
            : "This removes every secure snippet stored on this device. This action cannot be undone."
        let alert = UIAlertController(
            title: "Remove Secure Snippets?",
            message: syncWarning,
            preferredStyle: .alert
        )
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        guard !SyncCoordinator.isEnabled else {
            present(alert, animated: true)
            return
        }
        alert.addAction(UIAlertAction(title: "Remove", style: .destructive) { [weak self] _ in
            guard let self else { return }
            do {
                try self.environment.performLocalSecureChange {
                    try self.environment.secureStore.forgetEverything(
                        syncIsQuiescent: self.environment.syncCoordinator.isQuiescent
                    )
                }
                // `SecureSnippetStore` scrubbed the sidecar on disk before deleting the
                // vault. Drop the bridge's same-process cache as the matching publication
                // step; otherwise a later opt-in can still project forgotten secure IDs.
                self.environment.syncLibrary.forgetSecureProjectionMetadata()
                self.tableView.reloadData()
            } catch {
                self.showError(title: "Couldn’t Remove Secure Snippets", error: error)
            }
        })
        present(alert, animated: true)
    }

    private func showError(title: String, error: Error) {
        let message = (error as? LocalizedError)?.errorDescription
            ?? "The request could not be completed. Your local snippets are unchanged; try again."
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        if let failure = error as? SnippetsCloudAccountBootstrap.Failure {
            switch failure {
            case .service(let code) where [
                "sign_in_required", "authentication_required", "refresh_token_missing",
                "reauthentication_required", "scope_review_required",
            ].contains(code):
                alert.addAction(UIAlertAction(title: "Continue Sign-In", style: .default) {
                    [weak self] _ in
                    guard let self,
                          let server = SyncBackendSelectionStore.bundledServerURL else { return }
                    self.signInToSnippetsCloud(
                        server,
                        selection: self.environment.backendSelection)
                })
            case .service("library_key_required"), .recoveryUnavailable:
                alert.addAction(UIAlertAction(title: "Choose Recovery Method", style: .default) {
                    [weak self] _ in self?.presentCloudUnlockMenu()
                })
            case .pairingExpired, .service("pairing_expired"), .service("pairing_missing"):
                alert.addAction(UIAlertAction(title: "Create New Invitation", style: .default) {
                    [weak self] _ in
                    self?.runCloudTask(title: "Couldn’t Create Invitation") {
                        guard let self else { return }
                        try self.presentCloudState(
                            try await self.cloudBootstrap.beginPairing())
                    }
                })
            default:
                break
            }
        }
        alert.addAction(UIAlertAction(title: "OK", style: .default))
        present(alert, animated: true)
    }

    @objc private func vaultChanged() {
        tableView.reloadData()
    }
}

@MainActor
private final class SnippetsCloudAccountViewController: UITableViewController {
    private enum Section: Int, CaseIterable { case account, sync, security, actions }
    private enum Action: CaseIterable {
        case continueSetup, saveRecovery, switchToCloud, syncNow, addDevice, replaceRecovery
        case showAccountKey, changeAccount, changeLibrary, disconnect
    }

    private let environment: AppEnvironment
    private let bootstrap: SnippetsCloudAccountBootstrap
    private let continueSetup: () -> Void
    private let switchToCloud: () -> Void
    private let syncNowAction: () -> Void
    private let addDevice: () -> Void
    private let replaceRecoveryKit: () -> Void
    private let showAccountKey: () -> Void
    private let changeAccount: () -> Void
    private let changeLibrary: () -> Void
    private let disconnect: () -> Void
    private var syncObservation: UUID?

    init(
        environment: AppEnvironment,
        bootstrap: SnippetsCloudAccountBootstrap,
        continueSetup: @escaping () -> Void,
        switchToCloud: @escaping () -> Void,
        syncNow: @escaping () -> Void,
        addDevice: @escaping () -> Void,
        replaceRecoveryKit: @escaping () -> Void,
        showAccountKey: @escaping () -> Void,
        changeAccount: @escaping () -> Void,
        changeLibrary: @escaping () -> Void,
        disconnect: @escaping () -> Void
    ) {
        self.environment = environment
        self.bootstrap = bootstrap
        self.continueSetup = continueSetup
        self.switchToCloud = switchToCloud
        self.syncNowAction = syncNow
        self.addDevice = addDevice
        self.replaceRecoveryKit = replaceRecoveryKit
        self.showAccountKey = showAccountKey
        self.changeAccount = changeAccount
        self.changeLibrary = changeLibrary
        self.disconnect = disconnect
        super.init(style: .insetGrouped)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Snippets Cloud"
        navigationItem.largeTitleDisplayMode = .never
        syncObservation = environment.syncCoordinator.addStateObserver { [weak self] _ in
            self?.tableView.reloadData()
        }
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        tableView.reloadData()
        Task { @MainActor [weak self] in
            guard let self else { return }
            if case .setupInterrupted = state {
                let resumed = try? await bootstrap.resumePostAuthorizationSetup()
                if resumed == .ready,
                   environment.backendSelection.provider == .snippetsCloud {
                    environment.syncCoordinator.reloadProviderSelection()
                }
            }
            _ = try? await bootstrap.refreshRecoveryKitStatus()
            tableView.reloadData()
        }
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        guard isMovingFromParent || navigationController?.isBeingDismissed == true,
              let syncObservation else { return }
        environment.syncCoordinator.removeStateObserver(syncObservation)
        self.syncObservation = nil
    }

    override func numberOfSections(in tableView: UITableView) -> Int { Section.allCases.count }

    override func tableView(
        _ tableView: UITableView,
        titleForHeaderInSection section: Int
    ) -> String? {
        switch Section(rawValue: section)! {
        case .account: "Account"
        case .sync: "Sync"
        case .security: "Security"
        case .actions: "Account Actions"
        }
    }

    override func tableView(
        _ tableView: UITableView,
        numberOfRowsInSection section: Int
    ) -> Int {
        switch Section(rawValue: section)! {
        case .account: 2
        case .sync: 3
        case .security: 2
        case .actions: visibleActions.count
        }
    }

    override func tableView(
        _ tableView: UITableView,
        cellForRowAt indexPath: IndexPath
    ) -> UITableViewCell {
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        cell.textLabel?.numberOfLines = 0
        cell.detailTextLabel?.numberOfLines = 0
        cell.detailTextLabel?.textColor = .secondaryLabel
        switch Section(rawValue: indexPath.section)! {
        case .account:
            if indexPath.row == 0 {
                cell.textLabel?.text = accountStatusTitle
                cell.detailTextLabel?.text = environment.backendSelection.cloudAccountIdentifier
                    .map { "Account ID \($0)" } ?? "Not signed in"
            } else {
                cell.textLabel?.text = "Selected library"
                cell.detailTextLabel?.text = bootstrap.libraryID.map { "Library ID \($0) · Used for support" }
            }
            cell.selectionStyle = .none
        case .sync:
            if indexPath.row == 0 {
                cell.textLabel?.text = "Active storage"
                cell.detailTextLabel?.text = environment.backendSelection.provider.displayName
            } else if indexPath.row == 1 {
                cell.textLabel?.text = syncStatusTitle
                cell.detailTextLabel?.text = environment.syncCoordinator.statusDescription
            } else {
                cell.textLabel?.text = "On this device"
                cell.detailTextLabel?.text = "\(environment.store.snippets.count) snippets"
            }
            cell.selectionStyle = .none
        case .security:
            if indexPath.row == 0 {
                cell.textLabel?.text = "Library access"
                cell.detailTextLabel?.text = libraryAccessDescription
            } else {
                cell.textLabel?.text = "Recovery kit"
                cell.detailTextLabel?.text = recoveryKitDescription
            }
            cell.selectionStyle = .none
        case .actions:
            let action = visibleActions[indexPath.row]
            cell.textLabel?.text = actionTitle(action)
            cell.textLabel?.textColor = action == .disconnect ? .systemRed : AppTheme.tint
            cell.accessoryType = .disclosureIndicator
        }
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        guard Section(rawValue: indexPath.section) == .actions else { return }
        switch visibleActions[indexPath.row] {
        case .continueSetup, .saveRecovery: continueSetup()
        case .switchToCloud: switchToCloud()
        case .syncNow: syncNowAction()
        case .addDevice: addDevice()
        case .replaceRecovery: replaceRecoveryKit()
        case .showAccountKey: showAccountKey()
        case .changeAccount: changeAccount()
        case .changeLibrary: changeLibrary()
        case .disconnect: disconnect()
        }
    }

    private var state: SnippetsCloudAccountBootstrap.State {
        bootstrap.stateForDisplay()
    }

    private var visibleActions: [Action] {
        let actions = stateActions
        // The key is stored with the session, so it can be shown whenever one exists.
        guard environment.backendSelection.cloudAccountIdentifier != nil else { return actions }
        var withKey = actions
        withKey.insert(.showAccountKey, at: actions.firstIndex(of: .changeAccount) ?? actions.endIndex)
        return withKey
    }

    private var stateActions: [Action] {
        switch state {
        case .signedOut:
            [.continueSetup]
        case .ready, .deviceSignInApproved:
            (environment.backendSelection.provider == .snippetsCloud
                ? [.syncNow]
                : [.switchToCloud])
                + (bootstrap.hasPendingRecoveryKit ? [.saveRecovery] : [])
                + [.addDevice, .replaceRecovery, .changeLibrary, .changeAccount, .disconnect]
        case .setupInterrupted:
            [.continueSetup, .changeAccount]
        case .setupStateUnverified:
            [.continueSetup]
        case .localAuthenticationRequired(.replaceRecovery),
             .recoveryKitAuthenticationRequired, .recoveryKitReady:
            [.continueSetup, .changeAccount]
        case .needsTrustedDeviceOrRecovery, .waitingForApproval,
             .approvalReady, .deviceSignInApprovalReady, .localAuthenticationRequired:
            [.continueSetup, .changeAccount, .disconnect]
        }
    }

    private var accountStatusTitle: String {
        switch bootstrap.cloudSessionState {
        case .signedOut: "Not connected"
        case .connected: "Account connected"
        case .reviewRequired: "Account needs review"
        }
    }

    private var syncStatusTitle: String {
        guard environment.backendSelection.provider == .snippetsCloud else {
            return "Snippets Cloud is not the active storage"
        }
        if case .idle(let lastSync) = environment.syncCoordinator.state, lastSync != nil {
            return "Up to date"
        }
        if case .syncing = environment.syncCoordinator.state { return "Syncing your library…" }
        return "Sync needs attention"
    }

    private var libraryAccessDescription: String {
        switch bootstrap.libraryAccessState {
        case .unlocked: "Unlocked on this device"
        case .locked: "Use an approved device or recovery kit"
        case .setupPending: "Library setup needs to be completed"
        }
    }

    private var recoveryKitDescription: String {
        switch bootstrap.recoveryKitStatus {
        case .verifiedCurrent: "Verified against the current cloud recovery envelope"
        case .knownReplaced:
            "The previously saved recovery kit was replaced and no longer works"
        case .statusUnconfirmed:
            "Saved verification has not yet been confirmed against the current cloud envelope"
        case .neverVerified: "Not saved on this device. Sync is available; save a kit before losing access to your devices."
        case .replacementInProgress: "Replacement still needs to be saved and checked"
        }
    }

    private func actionTitle(_ action: Action) -> String {
        switch action {
        case .continueSetup:
            switch state {
            case .signedOut: "Create account or sign in"
            case .setupInterrupted: "Resume library setup"
            case .setupStateUnverified: "Retry setup verification"
            case .waitingForApproval: "Return to device approval"
            case .recoveryKitAuthenticationRequired, .recoveryKitReady:
                "Save and check recovery kit"
            default: "Continue setup"
            }
        case .saveRecovery: "Save recovery kit — recommended"
        case .switchToCloud: "Use Snippets Cloud for sync"
        case .syncNow: "Sync now"
        case .addDevice: "Scan a new device invitation"
        case .replaceRecovery: "Replace recovery kit"
        case .showAccountKey: "Show account key"
        case .changeAccount: "Change account"
        case .changeLibrary: "Change library"
        case .disconnect: "Disconnect this device"
        }
    }
}

@MainActor
func requireDeviceOwnerAuthentication(reason: String) async throws {
    let context = LAContext()
    context.touchIDAuthenticationAllowableReuseDuration = 0
    var error: NSError?
    guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &error) else {
        throw error ?? SnippetsCloudAccountBootstrap.Failure.invalidState
    }
    guard try await context.evaluatePolicy(
        .deviceOwnerAuthentication,
        localizedReason: reason) else {
        throw SnippetsCloudAccountBootstrap.Failure.invalidState
    }
}

@MainActor
private final class CloudQRViewController: UIViewController {
    private let message: String
    private let payload: String
    private let displayedCode: String
    private let warning: String
    private let primaryTitle: String
    private let primary: () -> Void
    private let secondaryTitle: String?
    private let secondary: (() -> Void)?
    private let relocksWhenInactive: Bool
    private let expiresAt: Date?
    private var inactivityObserver: NSObjectProtocol?
    private weak var countdownLabel: UILabel?
    private var countdownTimer: Timer?

    init(
        title: String,
        message: String,
        payload: String,
        displayedCode: String,
        warning: String,
        primaryTitle: String,
        primary: @escaping () -> Void,
        secondaryTitle: String? = nil,
        secondary: (() -> Void)? = nil,
        relocksWhenInactive: Bool = false,
        expiresAt: Date? = nil
    ) {
        self.message = message
        self.payload = payload
        self.displayedCode = displayedCode
        self.warning = warning
        self.primaryTitle = primaryTitle
        self.primary = primary
        self.secondaryTitle = secondaryTitle
        self.secondary = secondary
        self.relocksWhenInactive = relocksWhenInactive
        self.expiresAt = expiresAt
        super.init(nibName: nil, bundle: nil)
        self.title = title
        modalPresentationStyle = .formSheet
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        view.isHidden = false
        guard relocksWhenInactive, inactivityObserver == nil else { return }
        inactivityObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.willResignActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                // Hide synchronously before the system captures the app-switcher image.
                self.view.isHidden = true
                self.dismiss(animated: false)
            }
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        countdownTimer?.invalidate()
        countdownTimer = nil
        if let inactivityObserver {
            NotificationCenter.default.removeObserver(inactivityObserver)
            self.inactivityObserver = nil
        }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            systemItem: .close,
            primaryAction: UIAction { [weak self] _ in self?.dismiss(animated: true) })

        let explanation = UILabel()
        explanation.text = message
        explanation.numberOfLines = 0
        explanation.textAlignment = .center
        explanation.font = .preferredFont(forTextStyle: .body)

        let imageView = UIImageView(image: Self.qrImage(payload))
        imageView.contentMode = .scaleAspectFit
        imageView.setContentHuggingPriority(.required, for: .vertical)
        imageView.heightAnchor.constraint(equalTo: imageView.widthAnchor).isActive = true

        let code = UILabel()
        code.text = displayedCode
        code.numberOfLines = 0
        code.textAlignment = .center
        code.font = .monospacedSystemFont(ofSize: 17, weight: .semibold)
        code.adjustsFontSizeToFitWidth = true
        code.minimumScaleFactor = 0.65
        code.accessibilityLabel = "Verification or recovery code"
        code.accessibilityValue = displayedCode

        let warningLabel = UILabel()
        warningLabel.text = warning
        warningLabel.numberOfLines = 0
        warningLabel.textAlignment = .center
        warningLabel.font = .preferredFont(forTextStyle: .footnote)
        warningLabel.textColor = .systemRed

        let countdown = UILabel()
        countdown.font = .monospacedDigitSystemFont(ofSize: 17, weight: .semibold)
        countdown.textColor = AppTheme.tint
        countdown.textAlignment = .center
        countdown.isHidden = expiresAt == nil
        countdownLabel = countdown

        let primaryButton = UIButton(type: .system)
        var primaryConfiguration = UIButton.Configuration.filled()
        primaryConfiguration.title = primaryTitle
        primaryButton.configuration = primaryConfiguration
        primaryButton.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            dismiss(animated: true, completion: primary)
        }, for: .touchUpInside)

        let stack = UIStackView(arrangedSubviews: [
            explanation, imageView, code, countdown, warningLabel, primaryButton,
        ])
        stack.axis = .vertical
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)

        if let secondaryTitle, let secondary {
            let button = UIButton(type: .system)
            button.setTitle(secondaryTitle, for: .normal)
            button.setTitleColor(.systemRed, for: .normal)
            button.addAction(UIAction { [weak self] _ in
                guard let self else { return }
                dismiss(animated: true, completion: secondary)
            }, for: .touchUpInside)
            stack.addArrangedSubview(button)
        }

        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 24),
            stack.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -24),
            stack.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 20),
            stack.bottomAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -20),
            imageView.widthAnchor.constraint(lessThanOrEqualToConstant: 320),
        ])
        updateCountdown()
        if expiresAt != nil {
            let timer = Timer(timeInterval: 1, repeats: true) { [weak self] _ in
                MainActor.assumeIsolated { self?.updateCountdown() }
            }
            countdownTimer = timer
            RunLoop.main.add(timer, forMode: .common)
        }
    }

    private func updateCountdown() {
        guard let expiresAt else { return }
        let seconds = max(0, Int(ceil(expiresAt.timeIntervalSinceNow)))
        countdownLabel?.text = String(
            format: "Waiting for approval… %02d:%02d",
            seconds / 60,
            seconds % 60)
    }

    fileprivate static func qrImage(_ value: String) -> UIImage? {
        CloudQRCodeImage.image(for: value)
    }
}

@MainActor
private final class CloudPairingWaitViewController: UIViewController {
    private let payload: String
    private let confirmationCode: String
    private let expiresAt: Date
    private let poll: () async throws -> SnippetsCloudAccountBootstrap.State
    private let stateChanged: (SnippetsCloudAccountBootstrap.State) -> Void
    private let cancel: () async -> Void
    private let statusLabel = UILabel()
    private var pollingTask: Task<Void, Never>?
    private var checkInProgress = false

    init(
        payload: String,
        confirmationCode: String,
        expiresAt: Date,
        poll: @escaping () async throws -> SnippetsCloudAccountBootstrap.State,
        stateChanged: @escaping (SnippetsCloudAccountBootstrap.State) -> Void,
        cancel: @escaping () async -> Void
    ) {
        self.payload = payload
        self.confirmationCode = confirmationCode
        self.expiresAt = expiresAt
        self.poll = poll
        self.stateChanged = stateChanged
        self.cancel = cancel
        super.init(nibName: nil, bundle: nil)
        title = "Add This Device"
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            title: "Cancel Pairing",
            primaryAction: UIAction { [weak self] _ in
                guard let self else { return }
                Task { await self.cancel() }
                self.dismiss(animated: true)
            })

        let instructions = UILabel()
        instructions.text = "On a device that already opens this library, open Snippets Cloud, choose Add device, and scan this QR. Confirm that both devices show the same code."
        instructions.numberOfLines = 0
        instructions.textAlignment = .center

        let image = UIImageView(image: CloudQRViewController.qrImage(payload))
        image.contentMode = .scaleAspectFit
        image.heightAnchor.constraint(equalTo: image.widthAnchor).isActive = true

        let code = UILabel()
        code.text = "Check code: \(confirmationCode)"
        code.font = .monospacedDigitSystemFont(ofSize: 20, weight: .semibold)
        code.textAlignment = .center
        code.accessibilityLabel = "Confirmation code"
        code.accessibilityValue = confirmationCode

        statusLabel.textAlignment = .center
        statusLabel.textColor = AppTheme.tint
        statusLabel.numberOfLines = 0
        statusLabel.font = .monospacedDigitSystemFont(ofSize: 17, weight: .semibold)

        let checkAgain = UIButton(type: .system)
        checkAgain.setTitle("Check Again", for: .normal)
        checkAgain.addAction(UIAction { [weak self] _ in
            self?.checkOnce()
        }, for: .touchUpInside)

        let stack = UIStackView(arrangedSubviews: [instructions, image, code, statusLabel, checkAgain])
        stack.axis = .vertical
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 24),
            stack.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -24),
            stack.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 20),
            stack.bottomAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -20),
            image.widthAnchor.constraint(lessThanOrEqualToConstant: 320),
        ])
        updateStatus()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        startPolling()
    }

    override func viewWillDisappear(_ animated: Bool) {
        pollingTask?.cancel()
        pollingTask = nil
        super.viewWillDisappear(animated)
    }

    private func startPolling() {
        guard pollingTask == nil else { return }
        pollingTask = Task { @MainActor [weak self] in
            guard let self else { return }
            while !Task.isCancelled {
                updateStatus()
                guard expiresAt > Date() else {
                    statusLabel.text = "Invitation expired. Create a new invitation to continue."
                    statusLabel.textColor = .systemRed
                    return
                }
                try? await Task.sleep(for: .seconds(2))
                guard !Task.isCancelled else { return }
                await checkOnceAndWait()
            }
        }
    }

    private func checkOnce() {
        Task { @MainActor [weak self] in await self?.checkOnceAndWait() }
    }

    private func checkOnceAndWait() async {
        guard !checkInProgress, expiresAt > Date() else { return }
        checkInProgress = true
        defer { checkInProgress = false }
        do {
            let state = try await poll()
            if case .waitingForApproval = state {
                updateStatus()
                return
            }
            pollingTask?.cancel()
            dismiss(animated: true) { [stateChanged] in stateChanged(state) }
        } catch {
            statusLabel.text = "Couldn’t check approval. Your invitation is still safe; Snippets will keep trying."
            statusLabel.textColor = .systemOrange
        }
    }

    private func updateStatus() {
        let seconds = max(0, Int(ceil(expiresAt.timeIntervalSinceNow)))
        statusLabel.textColor = AppTheme.tint
        statusLabel.text = String(
            format: "Waiting for approval… %02d:%02d",
            seconds / 60,
            seconds % 60)
    }
}

@MainActor
private final class RecoveryKitViewController: UIViewController, UITextFieldDelegate {
    private let payload: String
    private let longCode: String
    private let verified: () -> Void
    private let contentStack = UIStackView()
    private let verificationStack = UIStackView()
    private let verificationField = UITextField()
    private let verificationError = UILabel()
    private var inactivityObserver: NSObjectProtocol?

    init(payload: String, longCode: String, verified: @escaping () -> Void) {
        self.payload = payload
        self.longCode = longCode
        self.verified = verified
        super.init(nibName: nil, bundle: nil)
        title = "Save Your Recovery Kit"
        modalPresentationStyle = .formSheet
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        view.isHidden = false
        guard inactivityObserver == nil else { return }
        inactivityObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.willResignActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.view.isHidden = true
                self.dismiss(animated: false)
            }
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        verificationField.text = nil
        if let inactivityObserver {
            NotificationCenter.default.removeObserver(inactivityObserver)
            self.inactivityObserver = nil
        }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            title: "Save Later",
            primaryAction: UIAction { [weak self] _ in self?.dismiss(animated: true) })

        let explanation = UILabel()
        explanation.text = "Keep this QR or long code offline. It is the only fallback if every approved device is lost."
        explanation.numberOfLines = 0
        explanation.textAlignment = .center

        let imageView = UIImageView(image: CloudQRViewController.qrImage(payload))
        imageView.contentMode = .scaleAspectFit
        imageView.heightAnchor.constraint(equalTo: imageView.widthAnchor).isActive = true

        let codeLabel = UILabel()
        codeLabel.text = longCode
        codeLabel.numberOfLines = 0
        codeLabel.textAlignment = .center
        codeLabel.font = .monospacedSystemFont(ofSize: 17, weight: .semibold)
        codeLabel.adjustsFontSizeToFitWidth = true
        codeLabel.minimumScaleFactor = 0.65
        codeLabel.accessibilityLabel = "Recovery code"
        codeLabel.accessibilityValue = longCode

        let copy = actionButton("Copy Code", selector: #selector(copyCode))
        let share = actionButton("Share (May Use Cloud)", selector: #selector(shareSheet))
        let printButton = actionButton("Print", selector: #selector(printSheet))
        let actions = UIStackView(arrangedSubviews: [copy, share, printButton])
        actions.axis = .horizontal
        actions.distribution = .fillEqually
        actions.spacing = 8

        let warning = UILabel()
        warning.text = "Anyone with this kit and access to your account can unlock the library. Keep it offline and private. The system share menu may offer mail, messages, or cloud storage; Print is the safer offline option."
        warning.numberOfLines = 0
        warning.textAlignment = .center
        warning.font = .preferredFont(forTextStyle: .footnote)
        warning.textColor = .systemRed

        let beginVerification = UIButton(type: .system)
        var primary = UIButton.Configuration.filled()
        primary.title = "Verify Recovery Kit"
        beginVerification.configuration = primary
        beginVerification.addAction(UIAction { [weak self] _ in
            self?.showVerification()
        }, for: .touchUpInside)

        contentStack.addArrangedSubview(explanation)
        contentStack.addArrangedSubview(imageView)
        contentStack.addArrangedSubview(codeLabel)
        contentStack.addArrangedSubview(actions)
        contentStack.addArrangedSubview(warning)
        contentStack.addArrangedSubview(beginVerification)

        let verificationMessage = UILabel()
        verificationMessage.text = "Use the copy you saved and enter its final 8 characters. This checks the copy on this device; it cannot prove where it was stored."
        verificationMessage.numberOfLines = 0
        verificationMessage.textAlignment = .center

        verificationField.borderStyle = .roundedRect
        verificationField.placeholder = "Final 8 characters"
        verificationField.autocapitalizationType = .allCharacters
        verificationField.autocorrectionType = .no
        verificationField.spellCheckingType = .no
        verificationField.textContentType = .oneTimeCode
        verificationField.delegate = self
        RecoveryKeyInputProtection.configure(verificationField)

        verificationError.text = "Those characters do not match the recovery kit."
        verificationError.textColor = .systemRed
        verificationError.numberOfLines = 0
        verificationError.isHidden = true

        let verifyButton = UIButton(type: .system)
        var verifyConfiguration = UIButton.Configuration.filled()
        verifyConfiguration.title = "Complete Recovery Check"
        verifyButton.configuration = verifyConfiguration
        verifyButton.addAction(UIAction { [weak self] _ in self?.verify() }, for: .touchUpInside)

        let showAgain = UIButton(type: .system)
        showAgain.setTitle("Show Recovery Kit Again", for: .normal)
        showAgain.addAction(UIAction { [weak self] _ in self?.showContent() }, for: .touchUpInside)

        [verificationMessage, verificationField, verificationError, verifyButton, showAgain]
            .forEach(verificationStack.addArrangedSubview)
        verificationStack.isHidden = true

        let stack = UIStackView(arrangedSubviews: [contentStack, verificationStack])
        stack.axis = .vertical
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        for arranged in [contentStack, verificationStack] {
            arranged.axis = .vertical
            arranged.spacing = 16
        }

        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 24),
            stack.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -24),
            stack.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 20),
            stack.bottomAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -20),
            imageView.widthAnchor.constraint(lessThanOrEqualToConstant: 320),
        ])
    }

    func textField(
        _ textField: UITextField,
        shouldChangeCharactersIn range: NSRange,
        replacementString string: String
    ) -> Bool {
        guard let current = textField.text, let swiftRange = Range(range, in: current) else {
            return false
        }
        textField.text = String(
            SnippetsCloudRecoveryVerification.normalized(
                current.replacingCharacters(in: swiftRange, with: string))
                .suffix(SnippetsCloudRecoveryVerification.suffixLength))
        verificationError.isHidden = true
        return false
    }

    private func actionButton(_ title: String, selector: Selector) -> UIButton {
        let button = UIButton(type: .system)
        button.setTitle(title, for: .normal)
        button.addTarget(self, action: selector, for: .touchUpInside)
        return button
    }

    private func recoverySheetText() -> String {
        "Snippets Cloud Recovery Kit\n\n\(longCode)\n\nKeep this offline. Anyone with this kit and access to your account can unlock your library."
    }

    @objc private func copyCode() {
        CloudSecretPasteboard.copy(longCode)
    }

    @objc private func shareSheet() {
        let controller = UIActivityViewController(
            activityItems: [recoverySheetText()],
            applicationActivities: nil)
        controller.popoverPresentationController?.sourceView = view
        controller.popoverPresentationController?.sourceRect = view.bounds
        present(controller, animated: true)
    }

    @objc private func printSheet() {
        let controller = UIPrintInteractionController.shared
        let formatter = UISimpleTextPrintFormatter(text: recoverySheetText())
        formatter.perPageContentInsets = UIEdgeInsets(top: 72, left: 72, bottom: 72, right: 72)
        controller.printFormatter = formatter
        controller.present(animated: true)
    }

    private func showVerification() {
        contentStack.isHidden = true
        verificationStack.isHidden = false
        verificationField.becomeFirstResponder()
    }

    private func showContent() {
        verificationField.text = nil
        verificationError.isHidden = true
        verificationStack.isHidden = true
        contentStack.isHidden = false
    }

    private func verify() {
        guard SnippetsCloudRecoveryVerification.matches(
            longCode: longCode,
            enteredSuffix: verificationField.text ?? "") else {
            verificationError.isHidden = false
            return
        }
        verificationField.text = nil
        dismiss(animated: true, completion: verified)
    }
}

@MainActor
private final class CloudRecoveryCodeViewController: UIViewController, UITextFieldDelegate {
    private static let codeLength = 52
    private let restore: (String) -> Void
    private let scan: () -> Void
    private let field = UITextField()
    private let progress = UILabel()
    private let restoreButton = UIButton(type: .system)

    init(restore: @escaping (String) -> Void, scan: @escaping () -> Void) {
        self.restore = restore
        self.scan = scan
        super.init(nibName: nil, bundle: nil)
        title = "Recovery Kit"
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            systemItem: .cancel,
            primaryAction: UIAction { [weak self] _ in self?.dismiss(animated: true) })

        let explanation = UILabel()
        explanation.text = "Paste or enter the long code from your offline recovery kit. Spaces and hyphens are handled automatically."
        explanation.numberOfLines = 0
        explanation.textAlignment = .center

        field.borderStyle = .roundedRect
        field.placeholder = "XXXX-XXXX-…"
        field.font = .monospacedSystemFont(ofSize: 16, weight: .medium)
        field.autocapitalizationType = .allCharacters
        field.autocorrectionType = .no
        field.spellCheckingType = .no
        field.textContentType = .oneTimeCode
        field.isSecureTextEntry = true
        field.delegate = self
        RecoveryKeyInputProtection.configure(field)

        progress.text = "Code is incomplete · 0/52 characters"
        progress.textColor = .secondaryLabel
        progress.textAlignment = .center

        let paste = UIButton(type: .system)
        paste.setTitle("Paste", for: .normal)
        paste.addAction(UIAction { [weak self] _ in
            self?.setCode(UIPasteboard.general.string ?? "")
        }, for: .touchUpInside)

        let visibility = UIButton(type: .system)
        visibility.setTitle("Show Code", for: .normal)
        visibility.addAction(UIAction { [weak self, weak visibility] _ in
            guard let self else { return }
            field.isSecureTextEntry.toggle()
            visibility?.setTitle(field.isSecureTextEntry ? "Show Code" : "Hide Code", for: .normal)
        }, for: .touchUpInside)

        let scanButton = UIButton(type: .system)
        scanButton.setTitle("Scan Recovery QR", for: .normal)
        scanButton.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            field.text = nil
            dismiss(animated: true, completion: scan)
        }, for: .touchUpInside)

        let actions = UIStackView(arrangedSubviews: [paste, visibility, scanButton])
        actions.axis = .horizontal
        actions.distribution = .fillEqually
        actions.spacing = 8

        var primary = UIButton.Configuration.filled()
        primary.title = "Restore Encrypted Library"
        restoreButton.configuration = primary
        restoreButton.isEnabled = false
        restoreButton.addAction(UIAction { [weak self] _ in
            guard let self, let value = field.text else { return }
            field.text = nil
            dismiss(animated: true) { [restore] in restore(value) }
        }, for: .touchUpInside)

        let stack = UIStackView(arrangedSubviews: [
            explanation, field, progress, actions, restoreButton,
        ])
        stack.axis = .vertical
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 24),
            stack.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -24),
            stack.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 32),
        ])
    }

    override func viewDidDisappear(_ animated: Bool) {
        field.text = nil
        super.viewDidDisappear(animated)
    }

    func textField(
        _ textField: UITextField,
        shouldChangeCharactersIn range: NSRange,
        replacementString string: String
    ) -> Bool {
        guard let current = textField.text, let swiftRange = Range(range, in: current) else {
            return false
        }
        setCode(current.replacingCharacters(in: swiftRange, with: string))
        return false
    }

    private func setCode(_ value: String) {
        let normalized = SnippetsCloudRecoveryVerification.normalized(value)
            .filter { ($0 >= "A" && $0 <= "Z") || ($0 >= "2" && $0 <= "7") }
        let bounded = String(normalized.prefix(Self.codeLength))
        var groups: [String] = []
        var index = bounded.startIndex
        while index < bounded.endIndex {
            let end = bounded.index(index, offsetBy: 4, limitedBy: bounded.endIndex)
                ?? bounded.endIndex
            groups.append(String(bounded[index..<end]))
            index = end
        }
        field.text = groups.joined(separator: "-")
        restoreButton.isEnabled = bounded.count == Self.codeLength
        progress.text = bounded.count == Self.codeLength
            ? "Code is complete"
            : "Code is incomplete · \(bounded.count)/\(Self.codeLength) characters"
        progress.textColor = bounded.count == Self.codeLength ? .systemGreen : .secondaryLabel
    }
}

@MainActor
private final class CloudQRScannerViewController:
    UIViewController, DataScannerViewControllerDelegate
{
    enum Mode { case pairing, recovery }

    private let mode: Mode
    private let completion: (String) -> Void
    private let scanner = DataScannerViewController(
        recognizedDataTypes: [.barcode(symbologies: [.qr])],
        qualityLevel: .accurate,
        recognizesMultipleItems: false,
        isHighFrameRateTrackingEnabled: false,
        isPinchToZoomEnabled: true,
        isGuidanceEnabled: true,
        isHighlightingEnabled: true)
    private var completed = false

    init(mode: Mode, completion: @escaping (String) -> Void) {
        self.mode = mode
        self.completion = completion
        super.init(nibName: nil, bundle: nil)
        title = mode == .pairing ? "Scan New Device" : "Scan Recovery Kit"
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            systemItem: .cancel,
            primaryAction: UIAction { [weak self] _ in self?.dismiss(animated: true) })
        scanner.delegate = self
        addChild(scanner)
        scanner.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scanner.view)
        NSLayoutConstraint.activate([
            scanner.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scanner.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scanner.view.topAnchor.constraint(equalTo: view.topAnchor),
            scanner.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        scanner.didMove(toParent: self)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        try? scanner.startScanning()
    }

    override func viewWillDisappear(_ animated: Bool) {
        scanner.stopScanning()
        super.viewWillDisappear(animated)
    }

    func dataScanner(
        _ dataScanner: DataScannerViewController,
        didAdd addedItems: [RecognizedItem],
        allItems: [RecognizedItem]
    ) {
        _ = dataScanner
        _ = allItems
        guard !completed else { return }
        for item in addedItems {
            guard case .barcode(let barcode) = item,
                  let payload = barcode.payloadStringValue,
                  !payload.isEmpty,
                  payload.utf8.count <= 4_096 else { continue }
            completed = true
            scanner.stopScanning()
            dismiss(animated: true) { [completion] in completion(payload) }
            return
        }
    }
}
