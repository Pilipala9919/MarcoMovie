// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only
// Marco Movie iOS — Unified Subscription / Live / Netdisk Card Wallet Entry, Runtime Status Sheet & Spider Gateway

import MarcoIOSCore
import UIKit

// MARK: - 订阅与片源管理

/// Embeds the same wallet and source actions as the iPad settings detail.
public final class SourcesSettingsViewController: UIViewController {
    private let walletHub: ConfigCenterViewController

    /// Exposed for simulator QA verifying physical card deck, pinch-to-zoom, and 3-way tab switching.
    public var subscriptionsWalletDeckForTesting: MarcoWalletCardStackView { walletHub.subscriptionsWalletDeckForTesting }
    public var liveSourcesWalletDeckForTesting: MarcoWalletCardStackView { walletHub.liveSourcesWalletDeckForTesting }
    public var netdiskWalletDeckForTesting: MarcoWalletCardStackView { walletHub.netdiskWalletDeckForTesting }
    public var activeWalletTabForTesting: MarcoWalletHubTab { walletHub.activeWalletTabForTesting }
    public var floatingTabBarForTesting: MarcoFloatingDeckTabBarView { walletHub.floatingTabBarForTesting }

    public func selectWalletTabForTesting(_ tab: MarcoWalletHubTab, animated: Bool = false) {
        walletHub.selectWalletTabForTesting(tab, animated: animated)
    }

    public init(store: AppStateStore = .shared, initialTab: MarcoWalletHubTab = .subscriptions) {
        self.walletHub = ConfigCenterViewController(store: store, initialTab: initialTab)
        super.init(nibName: nil, bundle: nil)
        self.title = "订阅与片源管理"
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    public override func viewDidLoad() {
        super.viewDidLoad()
        navigationItem.title = ""
        navigationItem.largeTitleDisplayMode = .never
        view.backgroundColor = MarcoColors.canvasBackground

        addChild(walletHub)
        walletHub.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(walletHub.view)
        NSLayoutConstraint.activate([
            walletHub.view.topAnchor.constraint(equalTo: view.topAnchor),
            walletHub.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            walletHub.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            walletHub.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        walletHub.didMove(toParent: self)
    }

    public override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        if let nav = navigationController {
            MarcoInteractivePopCoordinator.install(on: nav)
            if !nav.isNavigationBarHidden {
                nav.setNavigationBarHidden(true, animated: animated)
            }
        }
    }

    public override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if isMovingFromParent || isBeingDismissed {
            walletHub.subscriptionsWalletDeckForTesting.putBackLiftedCard(animated: false)
        }
        if let nav = navigationController,
           !(nav.topViewController is SourcesSettingsViewController || nav.topViewController is ConfigCenterViewController)
        {
            nav.setNavigationBarHidden(false, animated: animated)
        }
    }
}

// MARK: - Built-in Runtime Graphic Mini-Card Sheet (QuickJS / CatPaw Node / CPython 3 / libmpv)

internal final class SourcesRuntimeStatusSheetController: UIViewController {
    static func presentSheet(from presenter: UIViewController) {
        let vc = SourcesRuntimeStatusSheetController()
        MarcoModalPresenter.present(
            vc,
            from: presenter,
            options: MarcoModalOptions(
                detents: [.medium, .large],
                preferredFormSheetSize: CGSize(width: 480, height: 440),
                prefersGrabberVisible: true,
                wrapInNavigationController: true
            )
        )
    }

    private let containerStack = UIStackView()
    private var runtimeCardViews: [SourcesRuntimeMiniCardView] = []

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "本机脚本与解码运行时"
        view.backgroundColor = MarcoColors.canvasBackground
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            title: "完成",
            style: .done,
            target: self,
            action: #selector(closeTapped)
        )

        let specs: [SourcesRuntimeCardSpec] = [
            SourcesRuntimeCardSpec(
                id: "quickjs",
                name: "QuickJS",
                role: "DRPY2 / JS 源",
                symbol: "bolt.fill",
                tint: UIColor(red: 0.94, green: 0.56, blue: 0.14, alpha: 1.0),
                isReady: MarcoBuildCapabilities.hasQuickJS,
                statusText: "已内置",
                detailNote: "内置轻量原生 JavaScript 引擎，离线解析 DRPY2 / CatVod JS 规则源，无需依赖外部服务。"
            ),
            SourcesRuntimeCardSpec(
                id: "catpaw",
                name: "CatPaw Node",
                role: "Node.js 扩展源",
                symbol: "hexagon.fill",
                tint: UIColor(red: 0.14, green: 0.68, blue: 0.44, alpha: 1.0),
                isReady: MarcoBuildCapabilities.hasCatpaw,
                statusText: MarcoBuildCapabilities.hasCatpaw ? "已嵌入" : "轻量模式",
                detailNote: MarcoBuildCapabilities.hasCatpaw
                    ? "完整版 NodeMobile 运行时已嵌入，支持直接运行 CatPaw / OpenJS 全特性节点脚本源。"
                    : "当前为轻量模拟器构建模式，真机完整版已自动嵌入 NodeMobile 运行时。"
            ),
            SourcesRuntimeCardSpec(
                id: "cpython",
                name: "CPython 3",
                role: "Python 爬虫源",
                symbol: "chevron.left.forwardslash.chevron.right",
                tint: UIColor(red: 0.16, green: 0.52, blue: 0.92, alpha: 1.0),
                isReady: MarcoBuildCapabilities.hasCPython,
                statusText: MarcoBuildCapabilities.hasCPython ? "已嵌入" : "轻量模式",
                detailNote: MarcoBuildCapabilities.hasCPython
                    ? "原生 CPython 3 嵌入式框架已就绪，可直接在本机执行 TVBox Python 源与网盘配置中心脚本。"
                    : "当前为轻量模拟器构建模式，真机完整版已自动嵌入 Python.framework。"
            ),
            SourcesRuntimeCardSpec(
                id: "libmpv",
                name: "libmpv",
                role: "全能软硬解内核",
                symbol: "play.rectangle.fill",
                tint: UIColor(red: 0.56, green: 0.34, blue: 0.88, alpha: 1.0),
                isReady: MarcoBuildCapabilities.hasMpv,
                statusText: MarcoBuildCapabilities.hasMpv ? "已嵌入" : "轻量模式",
                detailNote: MarcoBuildCapabilities.hasMpv
                    ? "全能 libmpv + FFmpeg 播放内核已嵌入，支持 MKV / 蓝光原盘 / ASS 特效字幕 / HDR 映射与 Anime4K。"
                    : "当前为轻量模拟器构建模式，真机完整版已自动嵌入 Mpv.framework。"
            ),
        ]

        let readyCount = specs.filter(\.isReady).count

        containerStack.translatesAutoresizingMaskIntoConstraints = false
        containerStack.axis = .vertical
        containerStack.spacing = 14
        containerStack.alignment = .fill
        view.addSubview(containerStack)

        let subtitleLbl = UILabel()
        subtitleLbl.text = "当前设备已就绪 \(readyCount)/\(specs.count) 项原生运行时引擎，点击任意卡片查看说明。"
        subtitleLbl.font = MarcoTypography.caption
        subtitleLbl.textColor = MarcoColors.secondaryText
        subtitleLbl.numberOfLines = 0
        containerStack.addArrangedSubview(subtitleLbl)

        runtimeCardViews = specs.map { spec in
            let card = SourcesRuntimeMiniCardView()
            card.accessibilityIdentifier = "marco.settings.sources.runtime.\(spec.id)"
            card.configure(with: spec)
            card.onTap = { [weak self] in
                MarcoHaptics.selection()
                let alert = UIAlertController(
                    title: "\(spec.name)（\(spec.statusText)）",
                    message: spec.detailNote,
                    preferredStyle: .alert
                )
                alert.addAction(UIAlertAction(title: "好的", style: .default))
                self?.present(alert, animated: true)
            }
            return card
        }

        let row1 = UIStackView(arrangedSubviews: Array(runtimeCardViews.prefix(2)))
        row1.axis = .horizontal
        row1.spacing = 10
        row1.distribution = .fillEqually

        let row2 = UIStackView(arrangedSubviews: Array(runtimeCardViews.dropFirst(2)))
        row2.axis = .horizontal
        row2.spacing = 10
        row2.distribution = .fillEqually

        containerStack.addArrangedSubview(row1)
        containerStack.addArrangedSubview(row2)

        let moduleBtn = UIButton(type: .system)
        moduleBtn.translatesAutoresizingMaskIntoConstraints = false
        moduleBtn.heightAnchor.constraint(equalToConstant: 42).isActive = true
        moduleBtn.setTitle("  进入模块管理中心（按需安装 MPV / Python / JS 扩展）", for: .normal)
        moduleBtn.setImage(MarcoSymbols.image("puzzlepiece.extension.fill", pointSize: 14, weight: .semibold), for: .normal)
        moduleBtn.tintColor = MarcoColors.primaryActionForeground
        moduleBtn.setTitleColor(MarcoColors.primaryActionForeground, for: .normal)
        moduleBtn.titleLabel?.font = UIFont.systemFont(ofSize: 13.5, weight: .semibold)
        moduleBtn.backgroundColor = MarcoColors.primaryActionFill
        moduleBtn.applyContinuousCorners(12)
        moduleBtn.accessibilityIdentifier = "marco.settings.sources.open_module_manager"
        moduleBtn.addTarget(self, action: #selector(openModuleManagerTapped), for: .touchUpInside)
        containerStack.addArrangedSubview(moduleBtn)

        let guide = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            containerStack.topAnchor.constraint(equalTo: guide.topAnchor, constant: 16),
            containerStack.leadingAnchor.constraint(equalTo: guide.leadingAnchor, constant: 18),
            containerStack.trailingAnchor.constraint(equalTo: guide.trailingAnchor, constant: -18),
        ])
    }

    override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
        super.traitCollectionDidChange(previousTraitCollection)
        guard isViewLoaded else { return }
        if previousTraitCollection?.userInterfaceStyle != traitCollection.userInterfaceStyle {
            for card in runtimeCardViews {
                card.refreshBorderForTraitChange()
            }
        }
    }

    @objc private func openModuleManagerTapped() {
        MarcoHaptics.selection()
        let presenter = presentingViewController
        dismiss(animated: true) {
            if let host = presenter {
                ModuleManagerViewController.presentModalSheet(from: host)
            }
        }
    }

    @objc private func closeTapped() {
        dismiss(animated: true)
    }
}

private struct SourcesRuntimeCardSpec {
    let id: String
    let name: String
    let role: String
    let symbol: String
    let tint: UIColor
    let isReady: Bool
    let statusText: String
    let detailNote: String
}

private final class SourcesRuntimeMiniCardView: UIControl {
    var onTap: (() -> Void)?

    private let surface = UIView()
    private let iconBadge = UIView()
    private let iconView = UIImageView()
    private let statusDot = UIView()
    private let statusLabel = UILabel()
    private let nameLabel = UILabel()
    private let roleLabel = UILabel()

    override init(frame: CGRect) {
        super.init(frame: frame)
        setup()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private func setup() {
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .clear

        surface.translatesAutoresizingMaskIntoConstraints = false
        surface.isUserInteractionEnabled = false
        surface.backgroundColor = MarcoColors.cardSurface
        surface.applyContinuousCorners(16)
        surface.applyHairlineBorder(color: MarcoColors.hairlineBorder)
        addSubview(surface)

        iconBadge.translatesAutoresizingMaskIntoConstraints = false
        iconBadge.applyContinuousCorners(10)
        surface.addSubview(iconBadge)

        iconView.translatesAutoresizingMaskIntoConstraints = false
        iconView.contentMode = .scaleAspectFit
        iconBadge.addSubview(iconView)

        statusDot.translatesAutoresizingMaskIntoConstraints = false
        statusDot.layer.cornerRadius = 3.5
        surface.addSubview(statusDot)

        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        statusLabel.font = UIFont.systemFont(ofSize: 10.5, weight: .semibold)
        statusLabel.setContentHuggingPriority(.required, for: .horizontal)
        surface.addSubview(statusLabel)

        nameLabel.translatesAutoresizingMaskIntoConstraints = false
        nameLabel.font = UIFont.systemFont(ofSize: 14, weight: .bold)
        nameLabel.textColor = MarcoColors.primaryText
        nameLabel.numberOfLines = 1
        surface.addSubview(nameLabel)

        roleLabel.translatesAutoresizingMaskIntoConstraints = false
        roleLabel.font = UIFont.systemFont(ofSize: 11.5, weight: .regular)
        roleLabel.textColor = MarcoColors.secondaryText
        roleLabel.numberOfLines = 1
        roleLabel.lineBreakMode = .byTruncatingTail
        surface.addSubview(roleLabel)

        NSLayoutConstraint.activate([
            surface.topAnchor.constraint(equalTo: topAnchor),
            surface.leadingAnchor.constraint(equalTo: leadingAnchor),
            surface.trailingAnchor.constraint(equalTo: trailingAnchor),
            surface.bottomAnchor.constraint(equalTo: bottomAnchor),

            iconBadge.topAnchor.constraint(equalTo: surface.topAnchor, constant: 12),
            iconBadge.leadingAnchor.constraint(equalTo: surface.leadingAnchor, constant: 12),
            iconBadge.widthAnchor.constraint(equalToConstant: 30),
            iconBadge.heightAnchor.constraint(equalToConstant: 30),

            iconView.centerXAnchor.constraint(equalTo: iconBadge.centerXAnchor),
            iconView.centerYAnchor.constraint(equalTo: iconBadge.centerYAnchor),
            iconView.widthAnchor.constraint(equalToConstant: 15),
            iconView.heightAnchor.constraint(equalToConstant: 15),

            statusLabel.trailingAnchor.constraint(equalTo: surface.trailingAnchor, constant: -12),
            statusLabel.centerYAnchor.constraint(equalTo: iconBadge.centerYAnchor),

            statusDot.trailingAnchor.constraint(equalTo: statusLabel.leadingAnchor, constant: -5),
            statusDot.centerYAnchor.constraint(equalTo: statusLabel.centerYAnchor),
            statusDot.widthAnchor.constraint(equalToConstant: 7),
            statusDot.heightAnchor.constraint(equalToConstant: 7),

            nameLabel.topAnchor.constraint(equalTo: iconBadge.bottomAnchor, constant: 10),
            nameLabel.leadingAnchor.constraint(equalTo: surface.leadingAnchor, constant: 12),
            nameLabel.trailingAnchor.constraint(equalTo: surface.trailingAnchor, constant: -12),

            roleLabel.topAnchor.constraint(equalTo: nameLabel.bottomAnchor, constant: 2),
            roleLabel.leadingAnchor.constraint(equalTo: surface.leadingAnchor, constant: 12),
            roleLabel.trailingAnchor.constraint(equalTo: surface.trailingAnchor, constant: -12),
            roleLabel.bottomAnchor.constraint(equalTo: surface.bottomAnchor, constant: -12),
        ])

        addTarget(self, action: #selector(handleTap), for: .touchUpInside)
    }

    func configure(with spec: SourcesRuntimeCardSpec) {
        iconBadge.backgroundColor = spec.tint.withAlphaComponent(0.16)
        iconView.image = MarcoSymbols.image(spec.symbol, pointSize: 14, weight: .semibold, hierarchicalColor: spec.tint)
        statusDot.backgroundColor = spec.isReady ? MarcoColors.success : MarcoColors.secondaryText
        statusLabel.text = spec.statusText
        statusLabel.textColor = spec.isReady ? MarcoColors.success : MarcoColors.secondaryText
        nameLabel.text = spec.name
        roleLabel.text = spec.role
    }

    func refreshBorderForTraitChange() {
        surface.applyHairlineBorder(color: MarcoColors.hairlineBorder)
    }

    @objc private func handleTap() {
        onTap?()
    }

    override var isHighlighted: Bool {
        didSet {
            UIView.animate(withDuration: 0.14) {
                self.transform = self.isHighlighted ? CGAffineTransform(scaleX: 0.97, y: 0.97) : .identity
            }
        }
    }
}

// MARK: - Dedicated Spider Gateway Configuration Subpage

/// Dedicated subpage for configuring BYO Spider Gateway (Android JAR proxy forwarding),
/// opened from the single Spider Gateway entry tile in `SourcesSettingsViewController`.
public final class SpiderGatewaySettingsViewController: MarcoBaseSettingsTableController {
    private var gatewayHealthNote: String = "点击检测与自建蜘蛛网关的连通性及延迟"
    private var isCheckingGateway = false

    public init(store: AppStateStore = .shared) {
        super.init(pageTitle: "蜘蛛网关配置", store: store)
    }

    public override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        tableView.reloadData()
    }

    public override func numberOfSections(in tableView: UITableView) -> Int { 3 }

    public override func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        switch section {
        case 0: return "网关转发开关"
        case 1: return "节点地址与鉴权信息"
        case 2: return "连通性诊断"
        default: return nil
        }
    }

    public override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? {
        switch section {
        case 0:
            return "优先使用本地引擎和已安装的适配模块。只有仍需远程解析的 CSP 片源才会把源配置和请求参数发送到自建网关。请仅使用可信节点。"
        case 1:
            return "鉴权密钥 Token 会加密保存在 iOS 钥匙串中，不以明文暴露。"
        default:
            return nil
        }
    }

    public override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        switch section {
        case 0: return 1
        case 1: return 3
        case 2: return 1
        default: return 0
        }
    }

    public override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let gw = store.storage.spiderGatewayConfig()
        switch indexPath.section {
        case 0:
            let cell = makeToggleCell(
                title: "启用蜘蛛网关（BYO Spider Gateway）",
                subtitle: gw.enabled && !gw.normalizedBaseUrl.isEmpty ? "当前节点：\(gw.normalizedBaseUrl)" : "未开启转发",
                isOn: gw.enabled
            ) { [weak self] on in
                guard let self = self else { return }
                var next = self.store.storage.spiderGatewayConfig()
                next.enabled = on
                try? self.store.storage.saveSpiderGatewayConfig(next)
                self.tableView.reloadSections(IndexSet(integer: 0), with: .none)
                self.gatewayDidChange()
            }
            cell.accessibilityIdentifier = "marco.settings.spider_gateway.enabled"
            return cell

        case 1:
            if indexPath.row == 0 {
                let cell = makeValueCell(
                    title: "网关服务地址",
                    detail: gw.baseUrl.isEmpty ? "未配置" : gw.baseUrl,
                    accessory: .disclosureIndicator
                )
                cell.accessibilityIdentifier = "marco.settings.spider_gateway.base_url"
                return cell
            }
            if indexPath.row == 1 {
                let cell = makeValueCell(
                    title: "鉴权密钥 Token",
                    detail: gw.token.isEmpty ? "未填写" : "已安全保存",
                    accessory: .disclosureIndicator
                )
                cell.accessibilityIdentifier = "marco.settings.spider_gateway.token"
                return cell
            }
            let cell = makeValueCell(
                title: "设备标识名称",
                detail: gw.deviceName.isEmpty ? "默认设备名" : gw.deviceName,
                accessory: .disclosureIndicator
            )
            cell.accessibilityIdentifier = "marco.settings.spider_gateway.device_name"
            return cell

        default:
            let cell = makeSubtitleCell(
                title: isCheckingGateway ? "正在检测蜘蛛网关连通性…" : "立即检测连通性",
                subtitle: gatewayHealthNote,
                accessory: .disclosureIndicator
            )
            cell.accessibilityIdentifier = "marco.settings.spider_gateway.test_health"
            return cell
        }
    }

    public override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        switch indexPath.section {
        case 1:
            promptConfigureGateway()
        case 2:
            checkSpiderGatewayHealth()
        default:
            break
        }
    }

    private func promptConfigureGateway() {
        let gw = store.storage.spiderGatewayConfig()
        let alert = UIAlertController(
            title: "配置蜘蛛网关",
            message: "输入您自建的网关地址、鉴权 Token 与可选设备标识名。",
            preferredStyle: .alert
        )
        alert.addTextField {
            $0.placeholder = "https://gateway.example"
            $0.text = gw.baseUrl
            $0.keyboardType = .URL
            $0.autocapitalizationType = .none
            $0.autocorrectionType = .no
        }
        alert.addTextField {
            $0.placeholder = "网关密钥 Token（存入钥匙串）"
            $0.text = gw.token
            $0.isSecureTextEntry = true
        }
        alert.addTextField {
            $0.placeholder = "设备标识名称（选填）"
            $0.text = gw.deviceName
        }
        alert.addAction(UIAlertAction(title: "取消", style: .cancel))
        if !gw.baseUrl.isEmpty || !gw.token.isEmpty {
            alert.addAction(UIAlertAction(title: "清空配置", style: .destructive) { [weak self] _ in
                guard let self = self else { return }
                var cleared = gw
                cleared.enabled = false
                cleared.baseUrl = ""
                cleared.token = ""
                cleared.deviceName = ""
                try? self.store.storage.saveSpiderGatewayConfig(cleared)
                self.tableView.reloadData()
                self.gatewayDidChange()
            })
        }
        alert.addAction(UIAlertAction(title: "保存", style: .default) { [weak self, weak alert] _ in
            guard let self = self, let fields = alert?.textFields, fields.count >= 2 else { return }
            var next = gw
            next.baseUrl = fields[0].text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            next.token = fields[1].text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if fields.count >= 3 {
                next.deviceName = fields[2].text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            }
            try? self.store.storage.saveSpiderGatewayConfig(next)
            MarcoHaptics.success()
            self.tableView.reloadData()
            self.gatewayDidChange()
        })
        presentAlertSafely(alert)
    }

    private func gatewayDidChange() {
        store.cmsClient.clearDetailCache()
        PlaybackStreamPrewarmer.shared.invalidateAll()
        store.reloadConfig()
    }

    private func checkSpiderGatewayHealth() {
        guard !isCheckingGateway else { return }
        let gw = store.storage.spiderGatewayConfig()
        isCheckingGateway = true
        gatewayHealthNote = "正在连接 \(gw.normalizedBaseUrl.isEmpty ? "蜘蛛网关" : gw.normalizedBaseUrl)…"
        tableView.reloadSections(IndexSet(integer: 2), with: .none)

        Task { [weak self] in
            guard let self = self else { return }
            let client = SpiderGatewayClient()
            let health = await client.checkHealth(config: gw)
            self.isCheckingGateway = false
            self.gatewayHealthNote = health.message
            self.tableView.reloadSections(IndexSet(integer: 2), with: .none)
            self.showMessage(
                title: health.ok ? "蜘蛛网关连接正常" : "蜘蛛网关不可用",
                message: health.message
            )
        }
    }
}

// MARK: - Unified Subscription & Live Source Card Overwrite-Save Sheet Editor

internal final class SourceCardOverwriteEditorViewController: UIViewController {
    enum Target {
        case subscription(SubscriptionEntry)
        case standaloneLive(StandaloneLiveSource?)
        case bundledLive(LiveSource, ownerName: String)
    }

    static func presentSheet(
        from presenter: UIViewController,
        store: AppStateStore,
        target: Target,
        onImportLocalFileRequested: (() -> Void)? = nil,
        onSaved: @escaping (String) -> Void
    ) {
        let vc = SourceCardOverwriteEditorViewController(
            store: store,
            target: target,
            onImportLocalFileRequested: onImportLocalFileRequested,
            onSaved: onSaved
        )
        MarcoModalPresenter.present(
            vc,
            from: presenter,
            options: MarcoModalOptions(
                detents: [.large],
                preferredFormSheetSize: CGSize(width: 560, height: 640),
                prefersGrabberVisible: true,
                wrapInNavigationController: true
            )
        )
    }

    private let store: AppStateStore
    private let target: Target
    private let onImportLocalFileRequested: (() -> Void)?
    private let onSaved: (String) -> Void

    private let scrollView = UIScrollView()
    private let contentStack = UIStackView()

    private let nameField = UITextField()
    private let groupField = UITextField()
    private let modeSegment = UISegmentedControl()
    private let urlField = UITextField()
    private let contentTextView = UITextView()
    private let logoTemplateField = UITextField()
    private let userAgentField = UITextField()

    private let urlSectionCard = UIView()
    private let contentSectionCard = UIView()
    private let statusBannerLabel = UILabel()

    private var saveBarItem: UIBarButtonItem?
    private var isSaving = false
    private var keyboardObservers: [NSObjectProtocol] = []

    init(
        store: AppStateStore,
        target: Target,
        onImportLocalFileRequested: (() -> Void)? = nil,
        onSaved: @escaping (String) -> Void
    ) {
        self.store = store
        self.target = target
        self.onImportLocalFileRequested = onImportLocalFileRequested
        self.onSaved = onSaved
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    deinit {
        for obs in keyboardObservers {
            NotificationCenter.default.removeObserver(obs)
        }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = MarcoColors.canvasBackground
        configureNavigationBar()
        setupScrollLayout()
        buildEditorSections()
        populateInitialValues()
        registerKeyboardNotifications()
    }

    private var isCreatingNew: Bool {
        if case .standaloneLive(let existing) = target {
            return existing == nil
        }
        return false
    }

    private func configureNavigationBar() {
        switch target {
        case .subscription:
            title = "编辑订阅源"
        case .standaloneLive(let existing):
            title = existing == nil ? "添加独立直播源" : "编辑独立直播源"
        case .bundledLive:
            title = "编辑订阅内置直播源"
        }

        navigationItem.leftBarButtonItem = UIBarButtonItem(
            title: "取消",
            style: .plain,
            target: self,
            action: #selector(cancelTapped)
        )
        let saveTitle = isCreatingNew ? "保存" : "覆盖保存"
        let item = UIBarButtonItem(
            title: saveTitle,
            style: .done,
            target: self,
            action: #selector(saveTapped)
        )
        item.accessibilityIdentifier = "marco.source_editor.save_button"
        navigationItem.rightBarButtonItem = item
        saveBarItem = item
    }

    private func setupScrollLayout() {
        scrollView.translatesAutoresizingMaskIntoConstraints = false
        scrollView.alwaysBounceVertical = true
        scrollView.keyboardDismissMode = .interactive
        view.addSubview(scrollView)

        contentStack.translatesAutoresizingMaskIntoConstraints = false
        contentStack.axis = .vertical
        contentStack.spacing = 14
        contentStack.alignment = .fill
        scrollView.addSubview(contentStack)

        let guide = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            scrollView.topAnchor.constraint(equalTo: guide.topAnchor),
            scrollView.leadingAnchor.constraint(equalTo: guide.leadingAnchor),
            scrollView.trailingAnchor.constraint(equalTo: guide.trailingAnchor),
            scrollView.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            contentStack.topAnchor.constraint(equalTo: scrollView.contentLayoutGuide.topAnchor, constant: 14),
            contentStack.leadingAnchor.constraint(equalTo: scrollView.contentLayoutGuide.leadingAnchor, constant: 16),
            contentStack.trailingAnchor.constraint(equalTo: scrollView.contentLayoutGuide.trailingAnchor, constant: -16),
            contentStack.bottomAnchor.constraint(equalTo: scrollView.contentLayoutGuide.bottomAnchor, constant: -28),
            contentStack.widthAnchor.constraint(equalTo: scrollView.frameLayoutGuide.widthAnchor, constant: -32),
        ])
    }

    private func buildEditorSections() {
        // Intro note
        let introLabel = UILabel()
        introLabel.font = MarcoTypography.caption
        introLabel.textColor = MarcoColors.secondaryText
        introLabel.numberOfLines = 0
        switch target {
        case .subscription(let sub):
            let scopeNote = sub.isEffectivelyPrivate ? "（隐私空间订阅，仅保存在本机隐私空间）" : ""
            introLabel.text = "修改后点击右上角「覆盖保存」将原位更新此订阅卡片\(scopeNote)，保留原有标星、启停状态与排序位置。"
        case .standaloneLive(let existing):
            if existing == nil {
                introLabel.text = "支持填写远程 M3U / TXT 直播源地址，或直接粘贴频道列表文本保存。"
            } else {
                introLabel.text = "修改名称、直播地址、频道列表文本或台标模板后，点击「覆盖保存」原位更新此直播源卡片。"
            }
        case .bundledLive(_, let ownerName):
            introLabel.text = "所属订阅：\(ownerName)。修改后点击「覆盖保存」将原位覆盖此内置直播源配置，不影响所属订阅中的其他影视站点。"
        }
        contentStack.addArrangedSubview(introLabel)

        // Basic metadata card (Name + optional Group)
        var metaViews: [UIView] = []
        styleTextField(nameField, identifier: "marco.source_editor.name_field", isUrl: false)
        switch target {
        case .subscription:
            nameField.placeholder = "订阅源名称 / 备注（例如：主力 4K 源）"
            metaViews.append(makeFieldColumn(label: "订阅名称 / 备注", field: nameField))

            styleTextField(groupField, identifier: "marco.source_editor.group_field", isUrl: false)
            groupField.placeholder = "例如：默认分组、4K片源、网盘源"
            let groupCol = makeFieldColumn(label: "所属分组", field: groupField)
            metaViews.append(groupCol)

            let suggested = Array(store.suggestedSubscriptionGroups().prefix(6))
            if !suggested.isEmpty {
                metaViews.append(makeQuickChipRow(titles: suggested) { [weak self] picked in
                    self?.groupField.text = picked
                })
            }
        case .standaloneLive, .bundledLive:
            nameField.placeholder = "直播源名称（例如：客厅电视源）"
            metaViews.append(makeFieldColumn(label: "直播源名称", field: nameField))
        }
        contentStack.addArrangedSubview(makeCardContainer(arrangedSubviews: metaViews))

        // Mode switcher (Remote URL vs Inline Text)
        switch target {
        case .subscription:
            modeSegment.insertSegment(withTitle: "远程订阅地址", at: 0, animated: false)
            modeSegment.insertSegment(withTitle: "配置内容文本 (JSON/多仓)", at: 1, animated: false)
        case .standaloneLive, .bundledLive:
            modeSegment.insertSegment(withTitle: "远程直播地址", at: 0, animated: false)
            modeSegment.insertSegment(withTitle: "频道列表文本 (M3U/TXT)", at: 1, animated: false)
        }
        modeSegment.accessibilityIdentifier = "marco.source_editor.mode_segment"
        modeSegment.addTarget(self, action: #selector(modeSegmentChanged), for: .valueChanged)
        contentStack.addArrangedSubview(modeSegment)

        // Remote URL card
        styleTextField(urlField, identifier: "marco.source_editor.url_field", isUrl: true)
        switch target {
        case .subscription:
            urlField.placeholder = "https://source.example/config.json"
        case .standaloneLive, .bundledLive:
            urlField.placeholder = "https://iptv.example/playlist.m3u"
        }
        let urlActionsRow = makeUtilityButtonRow(buttons: [
            (title: "粘贴地址", symbol: "doc.on.clipboard", handler: { [weak self] in
                if let clip = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines), !clip.isEmpty {
                    self?.urlField.text = clip
                    MarcoHaptics.selection()
                }
            }),
            (title: "清空", symbol: "xmark.circle", handler: { [weak self] in
                self?.urlField.text = ""
            }),
        ])
        let urlLabelTitle: String = {
            if case .subscription = target { return "订阅源 URL（支持单仓 / 多仓 / Base64）" }
            return "直播源 URL（支持 M3U / M3U8 / TXT）"
        }()
        populateCardContainer(urlSectionCard, arrangedSubviews: [
            makeFieldColumn(label: urlLabelTitle, field: urlField),
            urlActionsRow,
        ])
        contentStack.addArrangedSubview(urlSectionCard)

        // Inline Content Editor card
        contentTextView.accessibilityIdentifier = "marco.source_editor.content_textview"
        contentTextView.font = UIFont.monospacedSystemFont(ofSize: 12.5, weight: .regular)
        contentTextView.textColor = MarcoColors.primaryText
        contentTextView.backgroundColor = MarcoColors.subtleFill
        contentTextView.applyContinuousCorners(12)
        contentTextView.applyHairlineBorder(color: MarcoColors.hairlineBorder)
        contentTextView.autocapitalizationType = .none
        contentTextView.autocorrectionType = .no
        contentTextView.smartQuotesType = .no
        contentTextView.smartDashesType = .no
        contentTextView.textContainerInset = UIEdgeInsets(top: 10, left: 8, bottom: 10, right: 8)
        contentTextView.translatesAutoresizingMaskIntoConstraints = false
        contentTextView.heightAnchor.constraint(equalToConstant: 210).isActive = true

        var contentButtons: [(title: String, symbol: String, handler: () -> Void)] = [
            (title: "粘贴覆盖", symbol: "doc.on.clipboard", handler: { [weak self] in
                if let clip = UIPasteboard.general.string, !clip.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    self?.contentTextView.text = clip
                    MarcoHaptics.selection()
                }
            }),
        ]
        if case .subscription = target {
            contentButtons.append((title: "格式化 JSON", symbol: "curlybraces", handler: { [weak self] in
                self?.prettyPrintJsonIfPossible()
            }))
        }
        contentButtons.append((title: "复制全文", symbol: "doc.on.doc", handler: { [weak self] in
            let text = self?.contentTextView.text ?? ""
            guard !text.isEmpty else { return }
            UIPasteboard.general.string = text
            MarcoHaptics.success()
        }))

        let contentTitle: String = {
            if case .subscription = target { return "配置内容文本（可直接修改站点 / 规则后覆盖保存）" }
            return "直播频道列表内容（支持 #EXTM3U 或 频道名,URL 格式）"
        }()
        let contentHeader = UILabel()
        contentHeader.text = contentTitle
        contentHeader.font = UIFont.systemFont(ofSize: 12.5, weight: .semibold)
        contentHeader.textColor = MarcoColors.secondaryText

        populateCardContainer(contentSectionCard, arrangedSubviews: [
            contentHeader,
            contentTextView,
            makeUtilityButtonRow(buttons: contentButtons),
        ])
        contentStack.addArrangedSubview(contentSectionCard)

        // Live-specific optional fields (logoTemplate + userAgent + optional local file import / restore default)
        switch target {
        case .subscription:
            break
        case .standaloneLive(let existing):
            styleTextField(logoTemplateField, identifier: "marco.source_editor.logo_field", isUrl: true)
            logoTemplateField.placeholder = "https://logo.example/{name}.png（选填）"
            styleTextField(userAgentField, identifier: "marco.source_editor.ua_field", isUrl: false)
            userAgentField.placeholder = "自定义 User-Agent（选填）"
            contentStack.addArrangedSubview(makeCardContainer(arrangedSubviews: [
                makeFieldColumn(label: "自定义台标模板（选填）", field: logoTemplateField),
                makeFieldColumn(label: "自定义请求 User-Agent（选填）", field: userAgentField),
            ]))
            if existing == nil, let onImport = onImportLocalFileRequested {
                let importBtn = makeSecondaryFullButton(
                    title: "从本地文件导入 (M3U / TXT)",
                    symbol: "folder.badge.plus",
                    destructive: false
                ) { [weak self] in
                    self?.dismiss(animated: true) {
                        onImport()
                    }
                }
                contentStack.addArrangedSubview(importBtn)
            }
        case .bundledLive(let live, _):
            styleTextField(logoTemplateField, identifier: "marco.source_editor.logo_field", isUrl: true)
            logoTemplateField.placeholder = "https://logo.example/{name}.png（选填）"
            styleTextField(userAgentField, identifier: "marco.source_editor.ua_field", isUrl: false)
            userAgentField.placeholder = "自定义 User-Agent（选填）"
            contentStack.addArrangedSubview(makeCardContainer(arrangedSubviews: [
                makeFieldColumn(label: "自定义台标模板（选填）", field: logoTemplateField),
                makeFieldColumn(label: "自定义请求 User-Agent（选填）", field: userAgentField),
            ]))
            if store.storage.bundledLiveOverride(for: live) != nil {
                let resetBtn = makeSecondaryFullButton(
                    title: "恢复订阅源默认直播配置",
                    symbol: "arrow.uturn.backward.circle",
                    destructive: true
                ) { [weak self] in
                    self?.restoreBundledLiveDefault(live)
                }
                resetBtn.accessibilityIdentifier = "marco.source_editor.restore_bundled_default"
                contentStack.addArrangedSubview(resetBtn)
            }
        }

        statusBannerLabel.font = MarcoTypography.caption
        statusBannerLabel.textColor = MarcoColors.destructive
        statusBannerLabel.numberOfLines = 0
        statusBannerLabel.isHidden = true
        contentStack.addArrangedSubview(statusBannerLabel)
    }

    private func populateInitialValues() {
        switch target {
        case .subscription(let sub):
            nameField.text = sub.name
            groupField.text = sub.group
            let effectiveUrl = !sub.warehouseUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                ? sub.warehouseUrl
                : sub.url
            urlField.text = effectiveUrl
            contentTextView.text = sub.rawContent
            modeSegment.selectedSegmentIndex = effectiveUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? 1 : 0

        case .standaloneLive(let existing):
            nameField.text = existing?.name ?? ""
            let rawUrl = existing?.url ?? ""
            let cleanUrl = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            let isDataUrl = cleanUrl.lowercased().hasPrefix("data:")
            var decodedInline = existing?.inlineContent ?? ""
            if decodedInline.isEmpty && isDataUrl,
               let range = cleanUrl.range(of: "base64,", options: .caseInsensitive)
            {
                let b64 = String(cleanUrl[range.upperBound...])
                if let data = Data(base64Encoded: b64) {
                    decodedInline = ConfigDecoder.decodeText(data)
                }
            }
            urlField.text = isDataUrl ? "" : rawUrl
            contentTextView.text = decodedInline
            logoTemplateField.text = existing?.logoTemplate ?? ""
            userAgentField.text = existing?.userAgent ?? ""
            let preferInline = (cleanUrl.isEmpty || isDataUrl) && !decodedInline.isEmpty
            modeSegment.selectedSegmentIndex = preferInline ? 1 : 0

        case .bundledLive(let live, _):
            nameField.text = live.name
            let cleanUrl = live.url.trimmingCharacters(in: .whitespacesAndNewlines)
            let isDataUrl = cleanUrl.lowercased().hasPrefix("data:")
            var decodedInline = live.inlineContent
            if decodedInline.isEmpty && isDataUrl,
               let range = cleanUrl.range(of: "base64,", options: .caseInsensitive)
            {
                let b64 = String(cleanUrl[range.upperBound...])
                if let data = Data(base64Encoded: b64) {
                    decodedInline = ConfigDecoder.decodeText(data)
                }
            }
            urlField.text = isDataUrl ? "" : live.url
            contentTextView.text = decodedInline
            logoTemplateField.text = live.logoTemplate
            let existingUa = live.headers.first(where: { $0.key.caseInsensitiveCompare("User-Agent") == .orderedSame })?.value ?? ""
            userAgentField.text = existingUa
            let preferInline = (cleanUrl.isEmpty || isDataUrl) && !decodedInline.isEmpty
            modeSegment.selectedSegmentIndex = preferInline ? 1 : 0
        }
        syncVisibleModeSections()
    }

    @objc private func modeSegmentChanged() {
        MarcoHaptics.selection()
        statusBannerLabel.isHidden = true
        syncVisibleModeSections()
    }

    private func syncVisibleModeSections() {
        let isInlineMode = modeSegment.selectedSegmentIndex == 1
        urlSectionCard.isHidden = isInlineMode
        contentSectionCard.isHidden = !isInlineMode
    }

    private func prettyPrintJsonIfPossible() {
        let raw = contentTextView.text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty,
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]),
              JSONSerialization.isValidJSONObject(obj),
              let prettyData = try? JSONSerialization.data(withJSONObject: obj, options: [.prettyPrinted, .sortedKeys]),
              let prettyText = String(data: prettyData, encoding: .utf8)
        else {
            showInlineError("当前文本不是标准 JSON（若为多仓加密或 Base64 文本可直接点击覆盖保存）。")
            return
        }
        statusBannerLabel.isHidden = true
        contentTextView.text = prettyText
        MarcoHaptics.success()
    }

    private func showInlineError(_ message: String) {
        statusBannerLabel.text = message
        statusBannerLabel.isHidden = false
        MarcoHaptics.error()
    }

    private func setSavingState(_ saving: Bool) {
        isSaving = saving
        isModalInPresentation = saving
        navigationController?.isModalInPresentation = saving
        saveBarItem?.isEnabled = !saving
        modeSegment.isEnabled = !saving
        if saving {
            let spinner = UIActivityIndicatorView(style: .medium)
            spinner.startAnimating()
            navigationItem.rightBarButtonItem = UIBarButtonItem(customView: spinner)
        } else if let item = saveBarItem {
            navigationItem.rightBarButtonItem = item
        }
    }

    @objc private func cancelTapped() {
        guard !isSaving else { return }
        dismiss(animated: true)
    }

    @objc private func saveTapped() {
        guard !isSaving else { return }
        view.endEditing(true)
        statusBannerLabel.isHidden = true

        let trimmedName = nameField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let isInlineMode = modeSegment.selectedSegmentIndex == 1
        let trimmedUrl = urlField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let rawContent = contentTextView.text ?? ""
        let trimmedContent = rawContent.trimmingCharacters(in: .whitespacesAndNewlines)

        switch target {
        case .subscription(let existingSub):
            let trimmedGroup = groupField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if isInlineMode {
                guard !trimmedContent.isEmpty else {
                    showInlineError("配置内容不能为空，请粘贴或输入有效的订阅配置文本。")
                    return
                }
            } else {
                guard !trimmedUrl.isEmpty else {
                    showInlineError("请输入有效的远程订阅 URL 地址。")
                    return
                }
            }
            setSavingState(true)
            Task { @MainActor [weak self] in
                guard let self = self else { return }
                do {
                    let saved = try await self.store.overwriteSubscription(
                        existingSub,
                        name: trimmedName,
                        group: trimmedGroup,
                        urlInput: isInlineMode ? nil : trimmedUrl,
                        rawContentInput: isInlineMode ? rawContent : nil
                    )
                    self.setSavingState(false)
                    MarcoHaptics.success()
                    let receipt = "✓ 已覆盖保存订阅「\(saved.name)」（\(saved.siteCount) 站点 / \(saved.liveCount) 直播）"
                    self.dismiss(animated: true) { [onSaved = self.onSaved] in
                        onSaved(receipt)
                    }
                } catch {
                    self.setSavingState(false)
                    self.showInlineError("覆盖保存失败：\(error.localizedDescription)")
                }
            }

        case .standaloneLive(let existingLive):
            let logoTpl = logoTemplateField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let customUa = userAgentField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if isInlineMode {
                guard !trimmedContent.isEmpty else {
                    showInlineError("频道列表内容不能为空，请输入 M3U 或 TXT 频道列表。")
                    return
                }
            } else {
                guard !trimmedUrl.isEmpty else {
                    showInlineError("请输入有效的直播源 URL 地址，或切换至「频道列表文本」直接粘贴内容。")
                    return
                }
            }
            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
            let finalName = trimmedName.isEmpty ? (existingLive?.name.isEmpty == false ? existingLive!.name : "自建直播源") : trimmedName
            let savedLive: StandaloneLiveSource
            if var updated = existingLive {
                updated.name = finalName
                if isInlineMode {
                    updated.url = ""
                    updated.inlineContent = rawContent
                } else {
                    updated.url = trimmedUrl
                    updated.inlineContent = ""
                }
                updated.logoTemplate = logoTpl
                updated.userAgent = customUa
                updated.updatedAt = nowMs
                self.store.storage.upsertStandaloneLiveSource(updated)
                savedLive = updated
            } else {
                let created = StandaloneLiveSource(
                    id: UUID().uuidString,
                    name: finalName,
                    url: isInlineMode ? "" : trimmedUrl,
                    inlineContent: isInlineMode ? rawContent : "",
                    userAgent: customUa,
                    logoTemplate: logoTpl,
                    enabled: true,
                    updatedAt: nowMs,
                    isPrivate: self.store.isPrivacySpaceUnlocked
                )
                self.store.storage.upsertStandaloneLiveSource(created)
                savedLive = created
            }
            self.store.reloadConfig()
            if !savedLive.isPrivate {
                self.store.scheduleAutoSyncIfEnabled(delaySeconds: 2.5)
            }
            MarcoHaptics.success()
            let receipt = existingLive == nil
                ? "✓ 已添加独立直播源「\(savedLive.name)」"
                : "✓ 已覆盖保存直播源「\(savedLive.name)」"
            dismiss(animated: true) { [onSaved] in
                onSaved(receipt)
            }

        case .bundledLive(let live, _):
            let logoTpl = logoTemplateField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let customUa = userAgentField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if isInlineMode {
                guard !trimmedContent.isEmpty else {
                    showInlineError("频道列表内容不能为空。")
                    return
                }
            } else {
                guard !trimmedUrl.isEmpty else {
                    showInlineError("请输入有效的直播源 URL 地址，或切换至「频道列表文本」。")
                    return
                }
            }
            let finalName = trimmedName.isEmpty ? (live.name.isEmpty ? "订阅直播源" : live.name) : trimmedName
            let overrideVal = BundledLiveOverride(
                name: finalName,
                url: isInlineMode ? "" : trimmedUrl,
                inlineContent: isInlineMode ? rawContent : "",
                userAgent: customUa,
                logoTemplate: logoTpl
            )
            store.storage.upsertBundledLiveOverride(overrideVal, for: live)
            store.reloadConfig()
            MarcoHaptics.success()
            let receipt = "✓ 已覆盖保存直播源「\(finalName)」"
            dismiss(animated: true) { [onSaved] in
                onSaved(receipt)
            }
        }
    }

    private func restoreBundledLiveDefault(_ live: LiveSource) {
        store.storage.removeBundledLiveOverride(for: live)
        store.reloadConfig()
        MarcoHaptics.success()
        dismiss(animated: true) { [onSaved] in
            onSaved("✓ 已恢复订阅内置直播源默认配置")
        }
    }

    // MARK: - UI Helpers (iOS 14.0+ Compatible)

    private func styleTextField(_ tf: UITextField, identifier: String, isUrl: Bool) {
        tf.accessibilityIdentifier = identifier
        tf.font = isUrl
            ? UIFont.monospacedSystemFont(ofSize: 13.5, weight: .regular)
            : UIFont.systemFont(ofSize: 14.5, weight: .regular)
        tf.textColor = MarcoColors.primaryText
        tf.backgroundColor = MarcoColors.subtleFill
        tf.applyContinuousCorners(10)
        tf.applyHairlineBorder(color: MarcoColors.hairlineBorder)
        tf.clearButtonMode = .whileEditing
        tf.leftView = UIView(frame: CGRect(x: 0, y: 0, width: 10, height: 10))
        tf.leftViewMode = .always
        tf.translatesAutoresizingMaskIntoConstraints = false
        tf.heightAnchor.constraint(equalToConstant: 40).isActive = true
        if isUrl {
            tf.keyboardType = .URL
            tf.autocapitalizationType = .none
            tf.autocorrectionType = .no
            tf.smartQuotesType = .no
            tf.smartDashesType = .no
        }
    }

    private func makeFieldColumn(label: String, field: UIView) -> UIView {
        let stack = UIStackView()
        stack.axis = .vertical
        stack.spacing = 6
        let lbl = UILabel()
        lbl.text = label
        lbl.font = UIFont.systemFont(ofSize: 12.5, weight: .semibold)
        lbl.textColor = MarcoColors.secondaryText
        stack.addArrangedSubview(lbl)
        stack.addArrangedSubview(field)
        return stack
    }

    private func makeCardContainer(arrangedSubviews: [UIView]) -> UIView {
        let card = UIView()
        populateCardContainer(card, arrangedSubviews: arrangedSubviews)
        return card
    }

    private func populateCardContainer(_ card: UIView, arrangedSubviews: [UIView]) {
        card.backgroundColor = MarcoColors.cardSurface
        card.applyContinuousCorners(16)
        card.applyHairlineBorder(color: MarcoColors.hairlineBorder)
        let stack = UIStackView(arrangedSubviews: arrangedSubviews)
        stack.translatesAutoresizingMaskIntoConstraints = false
        stack.axis = .vertical
        stack.spacing = 12
        card.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.topAnchor.constraint(equalTo: card.topAnchor, constant: 14),
            stack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 14),
            stack.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -14),
            stack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -14),
        ])
    }

    private func makeQuickChipRow(titles: [String], onPick: @escaping (String) -> Void) -> UIView {
        let scroller = UIScrollView()
        scroller.showsHorizontalScrollIndicator = false
        scroller.translatesAutoresizingMaskIntoConstraints = false
        scroller.heightAnchor.constraint(equalToConstant: 28).isActive = true

        let row = UIStackView()
        row.translatesAutoresizingMaskIntoConstraints = false
        row.axis = .horizontal
        row.spacing = 8
        scroller.addSubview(row)

        NSLayoutConstraint.activate([
            row.topAnchor.constraint(equalTo: scroller.contentLayoutGuide.topAnchor),
            row.leadingAnchor.constraint(equalTo: scroller.contentLayoutGuide.leadingAnchor),
            row.trailingAnchor.constraint(equalTo: scroller.contentLayoutGuide.trailingAnchor),
            row.bottomAnchor.constraint(equalTo: scroller.contentLayoutGuide.bottomAnchor),
            row.heightAnchor.constraint(equalTo: scroller.frameLayoutGuide.heightAnchor),
        ])

        for item in titles {
            let btn = UIButton(type: .system)
            btn.setTitle("  \(item)  ", for: .normal)
            btn.titleLabel?.font = UIFont.systemFont(ofSize: 12, weight: .medium)
            btn.setTitleColor(MarcoColors.accentTint, for: .normal)
            btn.backgroundColor = MarcoColors.accentTint.withAlphaComponent(0.12)
            btn.applyContinuousCorners(14)
            btn.addAction(UIAction { _ in
                MarcoHaptics.selection()
                onPick(item)
            }, for: .touchUpInside)
            row.addArrangedSubview(btn)
        }
        return scroller
    }

    private func makeUtilityButtonRow(buttons: [(title: String, symbol: String, handler: () -> Void)]) -> UIView {
        let row = UIStackView()
        row.axis = .horizontal
        row.spacing = 8
        row.alignment = .center
        for spec in buttons {
            let btn = UIButton(type: .system)
            btn.setTitle(" \(spec.title)", for: .normal)
            btn.setImage(UIImage(systemName: spec.symbol), for: .normal)
            btn.tintColor = MarcoColors.accentTint
            btn.setTitleColor(MarcoColors.accentTint, for: .normal)
            btn.titleLabel?.font = UIFont.systemFont(ofSize: 12.5, weight: .semibold)
            btn.backgroundColor = MarcoColors.accentTint.withAlphaComponent(0.11)
            btn.contentEdgeInsets = UIEdgeInsets(top: 6, left: 10, bottom: 6, right: 10)
            btn.applyContinuousCorners(10)
            btn.addAction(UIAction { _ in
                spec.handler()
            }, for: .touchUpInside)
            row.addArrangedSubview(btn)
        }
        let spacer = UIView()
        spacer.setContentHuggingPriority(.defaultLow, for: .horizontal)
        row.addArrangedSubview(spacer)
        return row
    }

    private func makeSecondaryFullButton(
        title: String,
        symbol: String,
        destructive: Bool,
        handler: @escaping () -> Void
    ) -> UIButton {
        let btn = UIButton(type: .system)
        btn.translatesAutoresizingMaskIntoConstraints = false
        btn.heightAnchor.constraint(equalToConstant: 44).isActive = true
        btn.setTitle("  \(title)", for: .normal)
        btn.setImage(UIImage(systemName: symbol), for: .normal)
        let fg = destructive ? MarcoColors.destructive : MarcoColors.accentTint
        btn.tintColor = fg
        btn.setTitleColor(fg, for: .normal)
        btn.titleLabel?.font = UIFont.systemFont(ofSize: 14, weight: .semibold)
        btn.backgroundColor = MarcoColors.cardSurface
        btn.applyContinuousCorners(14)
        btn.applyHairlineBorder(color: MarcoColors.hairlineBorder)
        btn.addAction(UIAction { _ in
            MarcoHaptics.selection()
            handler()
        }, for: .touchUpInside)
        return btn
    }

    private func registerKeyboardNotifications() {
        let nc = NotificationCenter.default
        keyboardObservers.append(
            nc.addObserver(forName: UIResponder.keyboardWillChangeFrameNotification, object: nil, queue: .main) { [weak self] note in
                guard let self = self,
                      let frameVal = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? NSValue
                else { return }
                let kbInView = self.view.convert(frameVal.cgRectValue, from: nil)
                let overlap = max(0, self.view.bounds.maxY - kbInView.minY)
                self.scrollView.contentInset.bottom = overlap + 16
                self.scrollView.verticalScrollIndicatorInsets.bottom = overlap
            }
        )
        keyboardObservers.append(
            nc.addObserver(forName: UIResponder.keyboardWillHideNotification, object: nil, queue: .main) { [weak self] _ in
                self?.scrollView.contentInset.bottom = 0
                self?.scrollView.verticalScrollIndicatorInsets.bottom = 0
            }
        )
    }
}
