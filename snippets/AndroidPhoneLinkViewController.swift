import AppKit
import CoreImage
import CoreImage.CIFilterBuiltins

/// Settings › Sync › Add an Android Phone: shows the link code the phone needs, as a QR
/// code and as text, for as long as it works.
///
/// The sheet owns only presentation; `ICloudPhoneLinking` does the rest. It calls `open()`
/// when it appears and `close()` whichever way it goes, which withdraws a code that shows.
/// Every state is drawn from nothing, so the code leaves the view with its state.
@MainActor
final class AndroidPhoneLinkViewController: NSViewController, NSWindowDelegate, NSMenuItemValidation {
    static let sheetWidth: CGFloat = 460
    private static let margin: CGFloat = 28
    private static let textWidth = sheetWidth - 2 * margin

    private let link: any ICloudPhoneLinking
    /// Test seams: the clipboard and VoiceOver.
    var copyToPasteboard: (String) -> Void = { MacGitSyncViewController.copyConcealed($0) }
    var announce: (String) -> Void = { _ in }

    private let stack = NSStackView()
    private weak var countdownLabel: NSTextField?
    private weak var copiedLabel: NSTextField?
    private var isOpen = false
    private var isVisible = true
    private var lastCountdown: Int?
    private var displayActivity: (any NSObjectProtocol)?
    private var observers: [any NSObjectProtocol] = []

    /// The display stays awake while a code shows.
    var keepsDisplayAwake: Bool { displayActivity != nil }

    init(link: any ICloudPhoneLinking) {
        self.link = link
        super.init(nibName: nil, bundle: nil)
        announce = { [weak self] text in
            NSAccessibility.post(
                element: self?.viewIfLoaded?.window ?? NSApplication.shared, notification: .announcementRequested,
                userInfo: [.announcement: text, .priority: NSAccessibilityPriorityLevel.high.rawValue])
        }
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    // MARK: - Presenting

    @discardableResult
    static func present(on parent: NSWindow, link: any ICloudPhoneLinking) -> NSWindow {
        let controller = AndroidPhoneLinkViewController(link: link)
        let sheet = Sheet(contentViewController: controller)
        sheet.title = ICloudPhoneLinkText.title
        sheet.styleMask = [.titled, .closable]
        sheet.isReleasedWhenClosed = false
        // Quit works while the sheet shows, and withdraws the code.
        sheet.preventsApplicationTerminationWhenModal = false
        sheet.delegate = controller
        parent.beginSheet(sheet)
        return sheet
    }

    /// A sheet has no close button, so AppKit disables Command-W on it, and Escape does
    /// nothing where no button has it (Phone Linked). Both close this one.
    private final class Sheet: NSWindow {
        override func performClose(_ sender: Any?) { _ = delegate?.windowShouldClose?(self) }

        override func validateUserInterfaceItem(_ item: any NSValidatedUserInterfaceItem) -> Bool {
            item.action == #selector(performClose(_:)) || super.validateUserInterfaceItem(item)
        }

        override func keyDown(with event: NSEvent) {
            if event.charactersIgnoringModifiers == "\u{1b}" { performClose(nil) } else { super.keyDown(with: event) }
        }
    }

    override func loadView() {
        view = NSView(frame: NSRect(x: 0, y: 0, width: Self.sheetWidth, height: 300))
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 12
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            view.widthAnchor.constraint(equalToConstant: Self.sheetWidth),
            stack.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: Self.margin),
            stack.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -Self.margin),
            stack.topAnchor.constraint(equalTo: view.topAnchor, constant: 24),
            // Equal, not less-or-equal: the sheet is as tall as what it shows.
            stack.bottomAnchor.constraint(equalTo: view.bottomAnchor, constant: -24),
        ])
        render(link.state)
        view.setFrameSize(view.fittingSize)
    }

    override func viewDidAppear() {
        super.viewDidAppear()
        guard !isOpen else { return }
        isOpen = true
        link.onStateChange = { [weak self] state in self?.stateChanged(to: state) }
        link.onCountdown = { [weak self] seconds in self?.countdownChanged(to: seconds) }
        observeWaysOut()
        link.open()
        render(link.state)
    }

    override func viewDidDisappear() {
        super.viewDidDisappear()
        // Command-H hides Snippets and its sheet comes back with it: the ten minutes go on.
        // Anything else is a way out: Settings was closed, or Snippets went to the menu bar.
        guard !NSApp.isHidden else { return }
        dismiss()
        clear()
    }

    private func observeWaysOut() {
        let center = NotificationCenter.default
        let dismiss: @Sendable (Notification) -> Void = { [weak self] _ in
            MainActor.assumeIsolated { self?.dismiss() }
        }
        observers = [center.addObserver(
            forName: NSApplication.willTerminateNotification, object: nil, queue: nil, using: dismiss)]
        if let parent = view.window?.sheetParent {
            observers.append(center.addObserver(
                forName: NSWindow.willCloseNotification, object: parent, queue: nil, using: dismiss))
        }
    }

    /// Every way out ends here, more than once if need be.
    private func dismiss() {
        guard isOpen else { return }
        isOpen = false
        observers.forEach(NotificationCenter.default.removeObserver)
        observers = []
        // What the sheet shows stays until it is gone instead of flashing the first page.
        link.onStateChange = nil
        link.onCountdown = nil
        link.close()
        setDisplayAwake(false)
        if let sheet = viewIfLoaded?.window, let parent = sheet.sheetParent { parent.endSheet(sheet) }
    }

    // MARK: - NSWindowDelegate

    /// Command-W on the sheet.
    func windowShouldClose(_ sender: NSWindow) -> Bool {
        dismiss()
        return false
    }

    /// Nobody looks for the phone while the sheet is fully covered.
    func windowDidChangeOcclusionState(_ notification: Notification) {
        guard isOpen, let window = viewIfLoaded?.window else { return }
        let visible = window.occlusionState.contains(.visible)
        guard visible != isVisible else { return }
        isVisible = visible
        link.setVisible(visible)
    }

    // MARK: - Following the link

    private func stateChanged(to state: ICloudPhoneLinkState) {
        render(state)
        switch state {
        case .explain, .authenticating:
            break
        case .publishing:
            announce(ICloudPhoneLinkText.publishing)
        case .showing:
            announce(ICloudPhoneLinkText.enterCode)
        case .linked:
            announce(ICloudPhoneLinkText.linkedTitle + ". " + ICloudPhoneLinkText.linkedMessage)
        case .expired:
            announce(ICloudPhoneLinkText.expiredTitle + ". " + ICloudPhoneLinkText.expiredMessage)
        case .failed(let failure):
            announce(ICloudPhoneLinkText.title(for: failure) + ". " + ICloudPhoneLinkText.message(for: failure))
        }
    }

    private func countdownChanged(to seconds: Int) {
        guard case .showing = link.state else { return }
        let text = ICloudPhoneLinkText.expires(in: seconds)
        countdownLabel?.stringValue = text
        // At 5:00 and 1:00, not every second; the end is a state of its own.
        if let last = lastCountdown, [300, 60].contains(where: { last > $0 && seconds <= $0 }) {
            announce(text)
        }
        lastCountdown = seconds
    }

    private func setDisplayAwake(_ awake: Bool) {
        if awake, displayActivity == nil {
            displayActivity = ProcessInfo.processInfo.beginActivity(
                options: [.userInitiated, .idleDisplaySleepDisabled], reason: "Showing a link code")
        } else if !awake, let activity = displayActivity {
            ProcessInfo.processInfo.endActivity(activity)
            displayActivity = nil
        }
    }

    // MARK: - Drawing

    private func clear() {
        for view in stack.arrangedSubviews { view.removeFromSuperview() }
        countdownLabel = nil
        copiedLabel = nil
        lastCountdown = nil
    }

    private func render(_ state: ICloudPhoneLinkState) {
        clear()
        switch state {
        case .explain(let readiness): renderExplanation(readiness)
        case .authenticating: renderExplanation(nil)
        case .publishing: renderExplanation(nil, progress: ICloudPhoneLinkText.publishing)
        case .showing(let code): renderCode(code)
        case .linked:
            addHeading(ICloudPhoneLinkText.linkedTitle, symbol: "checkmark.circle.fill", color: .systemGreen)
            addText(ICloudPhoneLinkText.linkedMessage)
            addText(ICloudPhoneLinkText.linkedFooter, color: .secondaryLabelColor)
            addButtons([dismissButton(ICloudPhoneLinkText.done, identifier: "androidLink.done", key: "\r")])
        case .expired:
            renderProblem(ICloudPhoneLinkText.expiredTitle, ICloudPhoneLinkText.expiredMessage,
                          retry: ICloudPhoneLinkText.newCode)
        case .failed(let failure):
            renderProblem(ICloudPhoneLinkText.title(for: failure), ICloudPhoneLinkText.message(for: failure),
                          retry: ICloudPhoneLinkText.tryAgain)
        }
        if case .showing = state { setDisplayAwake(isOpen) } else { setDisplayAwake(false) }
        fitSheet()
        view.window?.recalculateKeyViewLoop()
    }

    /// The window grows with its content by itself but does not shrink with it.
    private func fitSheet() {
        guard let window = view.window else { return }
        view.layoutSubtreeIfNeeded()
        let size = window.frameRect(forContentRect: NSRect(origin: .zero, size: view.fittingSize)).size
        guard size != window.frame.size else { return }
        window.setFrame(NSRect(x: window.frame.midX - size.width / 2, y: window.frame.maxY - size.height,
                               width: size.width, height: size.height), display: true)
    }

    /// - Parameter readiness: nil while a code is being made; Create Code… then waits.
    private func renderExplanation(_ readiness: ICloudPhoneLinkReadiness?, progress: String? = nil) {
        addHeading(ICloudPhoneLinkText.title)
        addText(ICloudPhoneLinkText.intro)
        for (index, step) in ICloudPhoneLinkText.steps.enumerated() {
            let label = addText(step)
            label.attributedStringValue = Self.numbered(index + 1, step)
        }
        stack.setCustomSpacing(6, after: stack.arrangedSubviews[stack.arrangedSubviews.count - 2])
        addText(ICloudPhoneLinkText.dataProtection, color: .secondaryLabelColor)

        var isReady = false
        switch readiness {
        case .ready(let hasSecureSnippets):
            isReady = true
            if !hasSecureSnippets {
                addText(ICloudPhoneLinkText.noSecureSnippets, color: .secondaryLabelColor)
            }
        case .blocked(let blocker):
            addNote(ICloudPhoneLinkText.message(for: blocker), symbol: "exclamationmark.triangle.fill")
        case nil:
            break
        }

        let create = button(ICloudPhoneLinkText.create, identifier: "androidLink.create",
                            action: #selector(createPressed), key: "\r")
        create.isEnabled = isReady
        addButtons([dismissButton(ICloudPhoneLinkText.cancel), create], progress: progress)
    }

    private func renderCode(_ code: ICloudPhoneLinkCode) {
        addHeading(ICloudPhoneLinkText.title)
        addText(ICloudPhoneLinkText.enterCode)

        let picture = NSImageView()
        picture.image = AndroidPhoneLinkQRCode.image(for: code.qrPayload)
        picture.imageScaling = .scaleNone
        picture.wantsLayer = true
        picture.layer?.cornerRadius = 8
        picture.layer?.masksToBounds = true
        picture.setAccessibilityElement(true)
        picture.setAccessibilityRole(.image)
        picture.setAccessibilityLabel("QR code with the link code")
        picture.setAccessibilityIdentifier("androidLink.qr")

        let text = NSTextField(labelWithString: code.text)
        text.font = .monospacedSystemFont(ofSize: 17, weight: .semibold)
        // Not selectable: a selection would bypass the concealed, this-Mac-only copy.
        text.isSelectable = false
        text.setAccessibilityIdentifier("androidLink.code")
        text.setAccessibilityLabel("Link code")
        // Read character by character, not as words and numbers.
        text.setAccessibilityValueDescription(
            code.text.map { $0 == "-" ? "dash" : String($0) }.joined(separator: " "))

        let copy = button(ICloudPhoneLinkText.copyCode, identifier: "androidLink.copy", action: #selector(copy(_:)))
        let copied = NSTextField(labelWithString: GitSyncSetup.recoveryCodeCopied)
        copied.font = .systemFont(ofSize: 12)
        copied.textColor = .secondaryLabelColor
        // Laid out from the start, so nothing moves on Copy.
        copied.alphaValue = 0
        copied.setAccessibilityElement(false)
        copiedLabel = copied

        let seconds = link.remainingSeconds
        let countdown = NSTextField(labelWithString: seconds.map(ICloudPhoneLinkText.expires(in:)) ?? "")
        countdown.font = .monospacedDigitSystemFont(ofSize: 13, weight: .medium)
        countdown.setAccessibilityIdentifier("androidLink.countdown")
        countdownLabel = countdown
        lastCountdown = seconds

        let group = NSStackView(views: [picture, text, countdown, copy, copied])
        group.orientation = .vertical
        group.alignment = .centerX
        group.spacing = 10
        group.setCustomSpacing(14, after: picture)
        group.setCustomSpacing(4, after: text)
        group.setCustomSpacing(6, after: copy)
        stack.addArrangedSubview(group)
        group.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
        // The line for "Copied" already leaves a gap.
        stack.setCustomSpacing(4, after: group)

        addText(ICloudPhoneLinkText.warning)
        addButtons([dismissButton(ICloudPhoneLinkText.close)], progress: ICloudPhoneLinkText.waiting)
    }

    private func renderProblem(_ title: String, _ message: String, retry: String) {
        addHeading(title, symbol: "exclamationmark.triangle.fill", color: .systemOrange)
        addText(message)
        addButtons([
            dismissButton(ICloudPhoneLinkText.close),
            button(retry, identifier: "androidLink.retry", action: #selector(createPressed), key: "\r"),
        ])
    }

    // MARK: - Parts

    private func addHeading(_ text: String, symbol: String? = nil, color: NSColor = .labelColor) {
        let heading = NSTextField(labelWithString: text)
        heading.font = .systemFont(ofSize: 20, weight: .bold)
        heading.setAccessibilityIdentifier("androidLink.title")
        guard let symbol else { return stack.addArrangedSubview(heading) }
        stack.addArrangedSubview(Self.row([Self.symbol(symbol, size: 20, color: color), heading], spacing: 8))
    }

    @discardableResult
    private func addText(_ text: String, color: NSColor = .labelColor) -> NSTextField {
        let label = Self.wrappingLabel(text, color: color, width: Self.textWidth)
        stack.addArrangedSubview(label)
        return label
    }

    /// Why nothing can be done yet.
    private func addNote(_ text: String, symbol: String) {
        let image = Self.symbol(symbol, size: 13, color: .systemOrange)
        let label = Self.wrappingLabel(text, color: .labelColor, width: Self.textWidth - 24)
        label.setAccessibilityIdentifier("androidLink.blocked")
        let row = Self.row([image, label], spacing: 6)
        row.alignment = .firstBaseline
        stack.addArrangedSubview(row)
    }

    /// macOS order: the default button rightmost, the dismissing one to its left.
    private func addButtons(_ buttons: [NSButton], progress: String? = nil) {
        var views: [NSView] = []
        if let progress {
            let spinner = NSProgressIndicator()
            spinner.style = .spinning
            spinner.controlSize = .small
            spinner.setAccessibilityElement(false)
            spinner.startAnimation(nil)
            let label = NSTextField(labelWithString: progress)
            label.textColor = .secondaryLabelColor
            label.setAccessibilityIdentifier("androidLink.progress")
            views = [spinner, label]
        }
        let row = Self.row(views + [NSView()] + buttons, spacing: 8)
        if let last = stack.arrangedSubviews.last { stack.setCustomSpacing(20, after: last) }
        stack.addArrangedSubview(row)
        row.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
    }

    private func dismissButton(
        _ title: String, identifier: String = "androidLink.close", key: String = "\u{1b}"
    ) -> NSButton {
        button(title, identifier: identifier, action: #selector(dismissPressed), key: key)
    }

    private func button(_ title: String, identifier: String, action: Selector, key: String = "") -> NSButton {
        let button = NSButton(title: title, target: self, action: action)
        button.bezelStyle = .rounded
        button.keyEquivalent = key
        button.setAccessibilityIdentifier(identifier)
        return button
    }

    private static func row(_ views: [NSView], spacing: CGFloat) -> NSStackView {
        let row = NSStackView(views: views)
        row.orientation = .horizontal
        row.alignment = .centerY
        row.spacing = spacing
        return row
    }

    private static func symbol(_ name: String, size: CGFloat, color: NSColor) -> NSImageView {
        let view = NSImageView(image: LiquidGlassDesign.symbol(name, pointSize: size) ?? NSImage())
        view.contentTintColor = color
        view.setAccessibilityElement(false)
        view.setContentHuggingPriority(.required, for: .horizontal)
        return view
    }

    private static func wrappingLabel(_ text: String, color: NSColor, width: CGFloat) -> NSTextField {
        let label = NSTextField(wrappingLabelWithString: text)
        label.isSelectable = false
        label.font = .systemFont(ofSize: 13)
        label.textColor = color
        label.preferredMaxLayoutWidth = width
        return label
    }

    /// "1.  On the phone, …" with its further lines under the first.
    private static func numbered(_ number: Int, _ text: String) -> NSAttributedString {
        let indent: CGFloat = 20
        let paragraph = NSMutableParagraphStyle()
        paragraph.tabStops = [NSTextTab(textAlignment: .natural, location: indent)]
        paragraph.headIndent = indent
        return NSAttributedString(string: "\(number).\t\(text)", attributes: [
            .font: NSFont.systemFont(ofSize: 13), .foregroundColor: NSColor.labelColor, .paragraphStyle: paragraph,
        ])
    }

    // MARK: - Actions

    @objc private func createPressed() { link.createCode() }

    @objc private func dismissPressed() { dismiss() }

    /// Copy Code, and Command-C while the code shows.
    @objc func copy(_ sender: Any?) {
        guard case .showing(let code) = link.state else { return }
        copyToPasteboard(code.text)
        copiedLabel?.alphaValue = 1
        copiedLabel?.setAccessibilityElement(true)
        announce("Copied")
    }

    func validateMenuItem(_ menuItem: NSMenuItem) -> Bool {
        guard menuItem.action == #selector(copy(_:)) else { return true }
        if case .showing = link.state { return true }
        return false
    }
}

/// A QR code whose modules fall on whole pixels, black on white in dark mode too, with the
/// quiet zone scanners need.
enum AndroidPhoneLinkQRCode {
    private static let quietModules = 4
    private static let pixelsPerPoint = 2

    static func image(for payload: String, targetSide: CGFloat = 220) -> NSImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(payload.utf8)
        filter.correctionLevel = "M"
        // One pixel per module, with a border of one module.
        guard let output = filter.outputImage,
              let modules = CIContext().createCGImage(output, from: output.extent) else { return nil }
        let border = quietModules - 1
        let side = modules.width + 2 * border
        let modulePoints = max(1, Int(targetSide) / side)
        let scale = modulePoints * pixelsPerPoint
        guard let context = CGContext(
            data: nil, width: side * scale, height: side * scale, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue) else { return nil }
        context.setFillColor(gray: 1, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: side * scale, height: side * scale))
        context.interpolationQuality = .none
        context.draw(modules, in: CGRect(
            x: border * scale, y: border * scale, width: modules.width * scale, height: modules.height * scale))
        guard let image = context.makeImage() else { return nil }
        let points = CGFloat(side * modulePoints)
        return NSImage(cgImage: image, size: NSSize(width: points, height: points))
    }
}
