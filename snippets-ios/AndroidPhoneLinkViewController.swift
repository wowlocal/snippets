import CoreImage.CIFilterBuiltins
import UIKit

/// Settings › Sync › Add an Android Phone: explains the link, makes a code after the owner
/// check, and shows it until the phone has used it.
///
/// Everything on screen follows from `ICloudPhoneLinking.state`. Each state builds its own
/// views, so the code goes away with the state that shows it. The code is never kept here:
/// copying reads it from the state again.
@MainActor
final class AndroidPhoneLinkViewController: UIViewController {
    private enum Layout {
        static let margin: CGFloat = 24
        static let topSpace: CGFloat = 8
        static let columnWidth: CGFloat = 560
        /// Beside the QR code, in landscape on an iPhone.
        static let wideColumnWidth: CGFloat = 760
        /// On iPad. Holds the code in one line.
        static let sheetWidth: CGFloat = 580
        static let qrSide: CGFloat = 220
    }

    private let link: any ICloudPhoneLinking
    private let copyCode: @MainActor (String) -> Void

    private let scroll = UIScrollView()
    private let content = UIStackView()
    private var columnWidth: NSLayoutConstraint?

    private var isOpen = false
    private var isActive = true
    /// What the idle timer was before a code turned it off. Nil while no code shows.
    private var idleTimerDisabledBefore: Bool?
    private var observers: [NSObjectProtocol] = []

    // Parts of the current state that change without a new state.
    private weak var primaryButton: UIButton?
    private weak var countdownLabel: UILabel?
    private weak var copiedLabel: UILabel?
    private weak var recordingLabel: UILabel?
    /// Where VoiceOver goes when the state appears.
    private weak var firstSpoken: UIView?
    private var secretViews: [UIView] = []
    private var isWide = false
    /// The last height asked for. The navigation controller answers with its bar added.
    private var sheetHeight: CGFloat = 0

    init(
        link: any ICloudPhoneLinking,
        copyCode: @escaping @MainActor (String) -> Void = { CloudSecretPasteboard.copy($0) }
    ) {
        self.link = link
        self.copyCode = copyCode
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    /// The screen in the sheet Settings presents.
    static func sheet(link: any ICloudPhoneLinking) -> UINavigationController {
        let navigation = UINavigationController(rootViewController: AndroidPhoneLinkViewController(link: link))
        AppTheme.configureNavigationBar(navigation.navigationBar)
        navigation.modalPresentationStyle = .formSheet
        return navigation
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        view.accessibilityIdentifier = "androidLink"

        content.axis = .vertical
        content.spacing = 16
        content.translatesAutoresizingMaskIntoConstraints = false
        scroll.alwaysBounceVertical = true
        scroll.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scroll)
        scroll.addSubview(content)
        let fill = content.widthAnchor.constraint(
            equalTo: view.safeAreaLayoutGuide.widthAnchor, constant: -2 * Layout.margin)
        // Above what any text asks for: the column is as wide as the sheet allows, never wider.
        fill.priority = .required - 1
        let columnWidth = content.widthAnchor.constraint(lessThanOrEqualToConstant: Layout.columnWidth)
        self.columnWidth = columnWidth
        NSLayoutConstraint.activate([
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scroll.topAnchor.constraint(equalTo: view.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            scroll.contentLayoutGuide.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor),
            content.centerXAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerXAnchor),
            fill,
            content.widthAnchor.constraint(
                lessThanOrEqualTo: view.safeAreaLayoutGuide.widthAnchor, constant: -2 * Layout.margin),
            columnWidth,
            content.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: Layout.topSpace),
            content.bottomAnchor.constraint(
                equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -Layout.margin),
        ])

        registerForTraitChanges(
            [UITraitVerticalSizeClass.self, UITraitPreferredContentSizeCategory.self]
        ) { (controller: AndroidPhoneLinkViewController, _: UITraitCollection) in
            controller.updateArrangement()
        }
        registerForTraitChanges([UITraitSceneCaptureState.self]) {
            (controller: AndroidPhoneLinkViewController, _: UITraitCollection) in
            controller.updateConcealment()
        }
        updateArrangement()
        render(link.state)
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        // Comes again without a disappearance when a swipe that would close the sheet is
        // let go; a code that shows has to survive that.
        guard !isOpen else { return }
        isOpen = true
        observeLifecycle()
        link.open()
        render(link.state)
        link.onStateChange = { [weak self] state in
            guard let self else { return }
            render(state)
            announce(state)
        }
        link.onCountdown = { [weak self] seconds in self?.updateCountdown(seconds) }
    }

    /// The one place the link is closed: Cancel, Close, Done, a swipe, and Settings going
    /// away underneath all end here.
    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        finish()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        updateSheetHeight()
    }

    /// On iPad the sheet is as tall as its content. Its size class is compact, like an
    /// iPhone's; there the preferred size changes nothing.
    private func updateSheetHeight() {
        guard traitCollection.userInterfaceIdiom == .pad, !content.arrangedSubviews.isEmpty else { return }
        // Two short lines on the way to the code: the sheet would shrink and grow again.
        if case .publishing = link.state { return }
        // Measured, because the scroll view learns its content's size only after this.
        let column = CGSize(
            width: min(Layout.sheetWidth - 2 * Layout.margin, Layout.columnWidth),
            height: UIView.layoutFittingCompressedSize.height)
        let measured = content.systemLayoutSizeFitting(
            column, withHorizontalFittingPriority: .required, verticalFittingPriority: .fittingSizeLevel)
        // Without the navigation bar: the sheet adds the room that takes.
        let height = ceil(Layout.topSpace + measured.height + Layout.margin)
        guard let navigationController, abs(sheetHeight - height) > 1 else { return }
        sheetHeight = height
        // Set there and not here: it follows a child that grows, but not one that shrinks.
        navigationController.preferredContentSize = CGSize(width: Layout.sheetWidth, height: height)
    }

    private func finish() {
        guard isOpen else { return }
        isOpen = false
        link.onStateChange = nil
        link.onCountdown = nil
        link.close()
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        observers = []
        clearContent()
        keepDisplayAwake(false)
    }

    // MARK: - App switcher, recordings, idle timer

    private func observeLifecycle() {
        isActive = true
        func observe(_ name: Notification.Name, _ action: @escaping (AndroidPhoneLinkViewController) -> Void) {
            observers.append(NotificationCenter.default.addObserver(
                forName: name, object: nil, queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self else { return }
                    action(self)
                }
            })
        }
        // Hide before the app switcher takes its picture.
        observe(UIApplication.willResignActiveNotification) {
            $0.isActive = false
            $0.updateConcealment()
        }
        observe(UIApplication.didBecomeActiveNotification) {
            $0.isActive = true
            $0.updateConcealment()
        }
        observe(UIApplication.didEnterBackgroundNotification) { $0.link.setVisible(false) }
        observe(UIApplication.willEnterForegroundNotification) { $0.link.setVisible(true) }
        // The app has one scene. When iOS drops it, nothing disappears first.
        observe(UIScene.didDisconnectNotification) { $0.finish() }
    }

    private func updateConcealment() {
        let isRecorded = traitCollection.sceneCaptureState == .active
        for view in secretViews { view.isHidden = isRecorded || !isActive }
        recordingLabel?.isHidden = !isRecorded
        view.setNeedsLayout()
    }

    private func keepDisplayAwake(_ awake: Bool) {
        let application = UIApplication.shared
        if awake {
            guard idleTimerDisabledBefore == nil else { return }
            idleTimerDisabledBefore = application.isIdleTimerDisabled
            application.isIdleTimerDisabled = true
        } else if let before = idleTimerDisabledBefore {
            application.isIdleTimerDisabled = before
            idleTimerDisabledBefore = nil
        }
    }

    // MARK: - States

    private func render(_ state: ICloudPhoneLinkState) {
        if case .authenticating = state {
            // The system's prompt is over whatever asked for it.
            primaryButton?.isEnabled = false
            return
        }
        clearContent()
        var closeTitle: String? = ICloudPhoneLinkText.close
        var showsCode = false
        switch state {
        case .explain(let readiness):
            closeTitle = ICloudPhoneLinkText.cancel
            renderExplanation(readiness)
        case .authenticating:
            break
        case .publishing:
            closeTitle = ICloudPhoneLinkText.cancel
            renderPublishing()
        case .showing(let code):
            showsCode = true
            renderCode(code)
        case .linked:
            closeTitle = nil
            renderOutcome(
                symbol: "checkmark.circle.fill", color: AppTheme.enabled,
                title: ICloudPhoneLinkText.linkedTitle, message: ICloudPhoneLinkText.linkedMessage,
                footer: ICloudPhoneLinkText.linkedFooter,
                button: primary(ICloudPhoneLinkText.done, identifier: "androidLink.done") { [weak self] in
                    self?.dismiss(animated: true)
                })
        case .expired:
            renderOutcome(
                symbol: "clock.badge.exclamationmark", color: AppTheme.warning,
                title: ICloudPhoneLinkText.expiredTitle, message: ICloudPhoneLinkText.expiredMessage,
                button: retryButton(ICloudPhoneLinkText.newCode))
        case .failed(let failure):
            renderOutcome(
                symbol: "exclamationmark.triangle.fill", color: AppTheme.warning,
                title: ICloudPhoneLinkText.title(for: failure), message: ICloudPhoneLinkText.message(for: failure),
                button: retryButton(ICloudPhoneLinkText.tryAgain))
        }
        keepDisplayAwake(showsCode)
        showCloseItem(closeTitle)
        scroll.setContentOffset(CGPoint(x: 0, y: -scroll.adjustedContentInset.top), animated: false)
        view.setNeedsLayout()
    }

    private func clearContent() {
        secretViews = []
        content.arrangedSubviews.forEach { $0.removeFromSuperview() }
        content.isLayoutMarginsRelativeArrangement = false
    }

    private func renderExplanation(_ readiness: ICloudPhoneLinkReadiness) {
        let intro = label(ICloudPhoneLinkText.intro, style: .body, color: .secondaryLabel)
        let steps = UIStackView(arrangedSubviews: ICloudPhoneLinkText.steps.enumerated().map { index, text in
            step(index + 1, text)
        })
        steps.axis = .vertical
        steps.spacing = 10
        add(
            heading(ICloudPhoneLinkText.title), intro, steps,
            label(ICloudPhoneLinkText.dataProtection, style: .subheadline, color: .secondaryLabel))
        switch readiness {
        case .ready(let hasSecureSnippets):
            if !hasSecureSnippets {
                let note = label(ICloudPhoneLinkText.noSecureSnippets, style: .subheadline, color: .secondaryLabel)
                note.accessibilityIdentifier = "androidLink.noSecureSnippets"
                add(note)
            }
            separateLast()
            add(primary(ICloudPhoneLinkText.create, identifier: "androidLink.create") { [weak self] in
                self?.link.createCode()
            })
        case .blocked(let blocker):
            separateLast()
            add(blockedNotice(ICloudPhoneLinkText.message(for: blocker)))
        }
    }

    private func renderPublishing() {
        let status = label(ICloudPhoneLinkText.publishing, style: .body, color: .secondaryLabel, centered: true)
        status.accessibilityIdentifier = "androidLink.status"
        firstSpoken = status
        let spinner = UIActivityIndicatorView(style: .large)
        spinner.startAnimating()
        insetTop()
        add(spinner, status)
    }

    private func renderCode(_ code: ICloudPhoneLinkCode) {
        let instruction = label(ICloudPhoneLinkText.enterCode, style: .body, color: .secondaryLabel)
        instruction.accessibilityIdentifier = "androidLink.instruction"
        firstSpoken = instruction
        let intro = UIStackView(arrangedSubviews: [heading(ICloudPhoneLinkText.title), instruction])
        intro.axis = .vertical
        intro.spacing = content.spacing

        let details = UIStackView(arrangedSubviews: [
            codeBox(code), copyButton(), copiedNotice(), countdown(),
        ])
        details.axis = .vertical
        details.spacing = 12
        if isWide { details.insertArrangedSubview(intro, at: 0) } else { add(intro) }
        let row = UIStackView(arrangedSubviews: [qrCard(code), details])
        row.axis = isWide ? .horizontal : .vertical
        row.alignment = isWide ? .top : .fill
        row.spacing = isWide ? 28 : 20

        let recording = label(
            "Screen recording detected. The code stays hidden.", style: .footnote, color: .secondaryLabel,
            centered: true)
        recording.accessibilityIdentifier = "androidLink.recording"
        recordingLabel = recording

        let spinner = UIActivityIndicatorView(style: .medium)
        spinner.startAnimating()
        spinner.isAccessibilityElement = false
        spinner.setContentHuggingPriority(.required, for: .horizontal)
        spinner.setContentCompressionResistancePriority(.required, for: .horizontal)
        let waitingLabel = label(ICloudPhoneLinkText.waiting, style: .subheadline, color: .secondaryLabel)
        waitingLabel.accessibilityIdentifier = "androidLink.status"
        let waiting = UIStackView(arrangedSubviews: [spinner, waitingLabel])
        waiting.spacing = 8
        waiting.alignment = .center

        add(
            recording, row,
            label(ICloudPhoneLinkText.warning, style: .footnote, color: .secondaryLabel), waiting)
        updateConcealment()
        updateCountdown(link.remainingSeconds)
    }

    private func renderOutcome(
        symbol: String, color: UIColor, title: String, message: String, footer: String? = nil, button: UIButton
    ) {
        let icon = UIImageView(image: UIImage(systemName: symbol))
        icon.preferredSymbolConfiguration = UIImage.SymbolConfiguration(pointSize: 48)
        icon.tintColor = color
        icon.contentMode = .center
        icon.isAccessibilityElement = false
        let messageLabel = label(message, style: .body, color: .secondaryLabel, centered: true)
        messageLabel.accessibilityIdentifier = "androidLink.message"
        let heading = heading(title, centered: true)
        firstSpoken = heading
        insetTop()
        add(icon, heading, messageLabel)
        if let footer { add(label(footer, style: .footnote, color: .secondaryLabel, centered: true)) }
        separateLast()
        add(button)
    }

    // MARK: - The code

    private func qrCard(_ code: ICloudPhoneLinkCode) -> UIView {
        let image = UIImageView(image: AndroidPhoneLinkQRCode.image(
            for: code.qrPayload, side: Layout.qrSide, scale: max(traitCollection.displayScale, 1)))
        image.contentMode = .center
        image.translatesAutoresizingMaskIntoConstraints = false
        image.isAccessibilityElement = true
        image.accessibilityLabel = "QR code with the link code"
        image.accessibilityTraits = .image
        image.accessibilityIdentifier = "androidLink.qr"
        // A white card in dark mode and with inverted colors: cameras need dark on light.
        let card = UIView()
        card.backgroundColor = .white
        card.layer.cornerRadius = 12
        card.layer.cornerCurve = .continuous
        card.clipsToBounds = true
        card.accessibilityIgnoresInvertColors = true
        card.addSubview(image)
        let holder = UIView()
        card.translatesAutoresizingMaskIntoConstraints = false
        holder.addSubview(card)
        NSLayoutConstraint.activate([
            card.widthAnchor.constraint(equalToConstant: Layout.qrSide),
            card.heightAnchor.constraint(equalToConstant: Layout.qrSide),
            card.centerXAnchor.constraint(equalTo: holder.centerXAnchor),
            card.topAnchor.constraint(equalTo: holder.topAnchor),
            card.bottomAnchor.constraint(equalTo: holder.bottomAnchor),
            holder.widthAnchor.constraint(greaterThanOrEqualTo: card.widthAnchor),
            image.centerXAnchor.constraint(equalTo: card.centerXAnchor),
            image.centerYAnchor.constraint(equalTo: card.centerYAnchor),
        ])
        holder.setContentHuggingPriority(.required, for: .horizontal)
        secretViews.append(image)
        return holder
    }

    private func codeBox(_ code: ICloudPhoneLinkCode) -> UIView {
        let text = UILabel()
        // Break only between groups.
        text.text = code.text.replacingOccurrences(of: "-", with: "-\u{200B}")
        // Capped so that two groups still fit in a line on the narrowest iPhone.
        text.font = UIFontMetrics(forTextStyle: .title2).scaledFont(
            for: .monospacedSystemFont(ofSize: 24, weight: .semibold), maximumPointSize: 44)
        text.adjustsFontForContentSizeCategory = true
        text.numberOfLines = 0
        text.lineBreakMode = .byWordWrapping
        text.textAlignment = .center
        text.accessibilityIdentifier = "androidLink.code"
        text.accessibilityAttributedLabel = NSAttributedString(
            string: code.text, attributes: [.accessibilitySpeechSpellOut: true])
        secretViews.append(text)
        return box(around: text)
    }

    private func copyButton() -> UIButton {
        var configuration = UIButton.Configuration.bordered()
        configuration.title = ICloudPhoneLinkText.copyCode
        configuration.image = UIImage(systemName: "doc.on.doc")
        configuration.imagePadding = 6
        let button = UIButton(configuration: configuration, primaryAction: UIAction { [weak self] _ in
            self?.copyShownCode()
        })
        button.accessibilityIdentifier = "androidLink.copy"
        return button
    }

    private func copyShownCode() {
        guard case .showing(let code) = link.state else { return }
        copyCode(code.text)
        copiedLabel?.isHidden = false
        view.setNeedsLayout()
        UIAccessibility.post(notification: .announcement, argument: copiedLabel?.text)
    }

    private func copiedNotice() -> UILabel {
        let copied = label(
            GitSyncSetup.recoveryCodeCopied, style: .footnote, color: .secondaryLabel, centered: true)
        copied.isHidden = true
        copied.accessibilityIdentifier = "androidLink.copied"
        copiedLabel = copied
        return copied
    }

    private func countdown() -> UILabel {
        let countdown = label("", style: .headline, centered: true)
        countdown.font = UIFontMetrics(forTextStyle: .headline).scaledFont(
            for: .monospacedDigitSystemFont(ofSize: 17, weight: .semibold))
        countdown.accessibilityTraits = .updatesFrequently
        countdown.accessibilityIdentifier = "androidLink.countdown"
        countdownLabel = countdown
        return countdown
    }

    private func updateCountdown(_ seconds: Int?) {
        guard let countdownLabel, let seconds else { return }
        countdownLabel.text = ICloudPhoneLinkText.expires(in: seconds)
        countdownLabel.accessibilityLabel = Self.spokenCountdown(seconds)
        if seconds == 60 {
            UIAccessibility.post(notification: .announcement, argument: countdownLabel.accessibilityLabel)
        }
    }

    /// VoiceOver reads "9:41" as a time of day.
    static func spokenCountdown(_ seconds: Int) -> String {
        func count(_ value: Int, _ unit: String) -> String { "\(value) \(unit)\(value == 1 ? "" : "s")" }
        let seconds = max(0, seconds)
        let parts = [
            seconds >= 60 ? count(seconds / 60, "minute") : nil,
            seconds % 60 > 0 || seconds == 0 ? count(seconds % 60, "second") : nil,
        ]
        return "Expires in " + parts.compactMap(\.self).joined(separator: ", ")
    }

    /// Where a sheet is wide and low, everything goes beside the QR code, so that it fits
    /// without scrolling. Elsewhere the QR code stands between the words and the code.
    private func updateArrangement() {
        let isWide = traitCollection.verticalSizeClass == .compact
            && !traitCollection.preferredContentSizeCategory.isAccessibilityCategory
        columnWidth?.constant = isWide ? Layout.wideColumnWidth : Layout.columnWidth
        guard isWide != self.isWide else { return }
        self.isWide = isWide
        guard case .showing = link.state else { return }
        let wasCopied = copiedLabel?.isHidden == false
        render(link.state)
        copiedLabel?.isHidden = !wasCopied
    }

    // MARK: - VoiceOver

    /// Moves VoiceOver to what the new state says first.
    private func announce(_ state: ICloudPhoneLinkState) {
        if case .authenticating = state { return }
        if case .explain = state {
            UIAccessibility.post(notification: .layoutChanged, argument: content.arrangedSubviews.last)
        } else {
            UIAccessibility.post(notification: .screenChanged, argument: firstSpoken)
        }
    }

    // MARK: - Pieces

    private func add(_ views: UIView...) { views.forEach(content.addArrangedSubview) }

    /// More room between what is read and what is pressed.
    private func separateLast() {
        if let last = content.arrangedSubviews.last { content.setCustomSpacing(28, after: last) }
    }

    /// The short, centered states start a little lower.
    private func insetTop() {
        content.isLayoutMarginsRelativeArrangement = true
        content.directionalLayoutMargins = NSDirectionalEdgeInsets(top: 24, leading: 0, bottom: 0, trailing: 0)
    }

    private func showCloseItem(_ title: String?) {
        guard let title else {
            navigationItem.rightBarButtonItem = nil
            return
        }
        guard navigationItem.rightBarButtonItem?.title != title else { return }
        let item = UIBarButtonItem(title: title, primaryAction: UIAction { [weak self] _ in
            self?.dismiss(animated: true)
        })
        item.accessibilityIdentifier = "androidLink.close"
        navigationItem.rightBarButtonItem = item
    }

    private func heading(_ text: String, centered: Bool = false) -> UILabel {
        let heading = label(text, style: .title2, centered: centered)
        heading.font = AppTheme.scaledFont(size: 22, weight: .bold, textStyle: .title2)
        heading.accessibilityTraits = .header
        heading.accessibilityIdentifier = "androidLink.title"
        return heading
    }

    private func label(
        _ text: String, style: UIFont.TextStyle, color: UIColor = .label, centered: Bool = false
    ) -> UILabel {
        let label = UILabel()
        label.text = text
        label.font = .preferredFont(forTextStyle: style)
        label.adjustsFontForContentSizeCategory = true
        label.textColor = color
        label.textAlignment = centered ? .center : .natural
        label.numberOfLines = 0
        return label
    }

    private func step(_ number: Int, _ text: String) -> UIView {
        let numberLabel = label("\(number).", style: .body)
        // Digits of one width, so the texts start in line.
        numberLabel.font = UIFontMetrics(forTextStyle: .body).scaledFont(
            for: .monospacedDigitSystemFont(ofSize: 17, weight: .regular))
        numberLabel.isAccessibilityElement = false
        numberLabel.setContentHuggingPriority(.required, for: .horizontal)
        numberLabel.setContentCompressionResistancePriority(.required, for: .horizontal)
        let textLabel = label(text, style: .body)
        textLabel.accessibilityLabel = "\(number). \(text)"
        let step = UIStackView(arrangedSubviews: [numberLabel, textLabel])
        step.alignment = .firstBaseline
        step.spacing = 8
        return step
    }

    private func primary(_ title: String, identifier: String, action: @escaping () -> Void) -> UIButton {
        var configuration = UIButton.Configuration.borderedProminent()
        configuration.title = title
        configuration.buttonSize = .large
        let button = UIButton(configuration: configuration, primaryAction: UIAction { _ in action() })
        button.accessibilityIdentifier = identifier
        primaryButton = button
        return button
    }

    private func retryButton(_ title: String) -> UIButton {
        primary(title, identifier: "androidLink.retry") { [weak self] in self?.link.createCode() }
    }

    /// Stands where Create Code… would.
    private func blockedNotice(_ message: String) -> UIView {
        let text = label(message, style: .subheadline)
        text.accessibilityIdentifier = "androidLink.blocked"
        return box(around: text)
    }

    private func box(around view: UIView) -> UIView {
        let box = UIView()
        box.backgroundColor = .secondarySystemBackground
        box.layer.cornerRadius = 12
        box.layer.cornerCurve = .continuous
        view.translatesAutoresizingMaskIntoConstraints = false
        box.addSubview(view)
        NSLayoutConstraint.activate([
            view.leadingAnchor.constraint(equalTo: box.leadingAnchor, constant: 16),
            view.trailingAnchor.constraint(equalTo: box.trailingAnchor, constant: -16),
            view.topAnchor.constraint(equalTo: box.topAnchor, constant: 16),
            view.bottomAnchor.constraint(equalTo: box.bottomAnchor, constant: -16),
        ])
        return box
    }
}

/// A QR code whose modules are whole pixels, black on white, with the four modules of quiet
/// zone the standard asks for.
enum AndroidPhoneLinkQRCode {
    private static let quietZone = 4

    /// At most `side` points wide.
    static func image(for payload: String, side: CGFloat, scale: CGFloat) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(payload.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage,
              // One pixel per module, one module of quiet zone included.
              let modules = CIContext().createCGImage(output, from: output.extent) else { return nil }
        let count = modules.width + 2 * (quietZone - 1)
        let pixels = Int(side * scale) / count
        guard pixels > 0 else { return nil }

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let size = CGSize(width: count * pixels, height: count * pixels)
        let image = UIGraphicsImageRenderer(size: size, format: format).image { context in
            UIColor.white.setFill()
            context.fill(CGRect(origin: .zero, size: size))
            context.cgContext.interpolationQuality = .none
            let inset = CGFloat((quietZone - 1) * pixels)
            UIImage(cgImage: modules).draw(in: CGRect(origin: .zero, size: size).insetBy(dx: inset, dy: inset))
        }
        guard let bitmap = image.cgImage else { return nil }
        return UIImage(cgImage: bitmap, scale: scale, orientation: .up)
    }
}
