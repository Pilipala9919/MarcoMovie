// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only
// Marco Movie iOS — Hosted iOS / iPadOS Simulator UI, Runtime & HD Screenshot Verification Suite

import CryptoKit
import Foundation
import Network
import XCTest
@testable import MarcoIOSCore

#if os(iOS)
import UIKit
@testable import MarcoMovieIOS

// MARK: - Orientation & Trait Override Host Container

private final class SimHostContainerViewController: UIViewController {
    let embeddedController: UIViewController
    let targetOrientations: UIInterfaceOrientationMask
    let overrideTraits: UITraitCollection

    init(
        embeddedController: UIViewController,
        targetOrientations: UIInterfaceOrientationMask,
        overrideTraits: UITraitCollection
    ) {
        self.embeddedController = embeddedController
        self.targetOrientations = targetOrientations
        self.overrideTraits = overrideTraits
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        targetOrientations
    }

    override var shouldAutorotate: Bool {
        true
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = MarcoColors.canvasBackground
        addChild(embeddedController)
        setOverrideTraitCollection(overrideTraits, forChild: embeddedController)
        embeddedController.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(embeddedController.view)
        NSLayoutConstraint.activate([
            embeddedController.view.topAnchor.constraint(equalTo: view.topAnchor),
            embeddedController.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            embeddedController.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            embeddedController.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        embeddedController.didMove(toParent: self)
    }
}

// MARK: - Hosted iOS / iPadOS Simulator Verification Suite

@MainActor
final class IOSSimulatorVerificationTests: XCTestCase {
    // MARK: - Helpers

    private func settle(seconds: Double) async {
        let deadline = Date().addingTimeInterval(seconds)
        while Date() < deadline {
            let remaining = deadline.timeIntervalSinceNow
            let slice = min(max(remaining, 0.01), 0.05)
            try? await Task.sleep(nanoseconds: UInt64(slice * 1_000_000_000))
        }
    }

    private func activeWindowScene() throws -> UIWindowScene {
        guard let scene = UIApplication.shared.connectedScenes
            .compactMap({ $0 as? UIWindowScene })
            .first
        else {
            throw NSError(
                domain: "IOSSimulatorVerificationTests",
                code: 10,
                userInfo: [NSLocalizedDescriptionKey: "No active UIWindowScene in iOS Simulator"]
            )
        }
        return scene
    }

    private func activeSimulatorWindow(in scene: UIWindowScene) -> UIWindow {
        if let existing = scene.windows.first(where: { $0.isKeyWindow }) ?? scene.windows.first {
            existing.makeKeyAndVisible()
            return existing
        }
        let created = UIWindow(windowScene: scene)
        created.makeKeyAndVisible()
        return created
    }

    private func simEnvironment() -> (prefix: String, isPad: Bool, wantLandscape: Bool) {
        let env = ProcessInfo.processInfo.environment
        let rawPrefix = (env["MARCO_SIM_CAPTURE_PREFIX"] ?? "sim").trimmingCharacters(in: .whitespacesAndNewlines)
        let prefix = rawPrefix.isEmpty ? "sim" : rawPrefix
        let orientationRaw = (env["MARCO_SIM_ORIENTATION"] ?? "portrait")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        let isPad = UIDevice.current.userInterfaceIdiom == .pad
        let wantLandscape = orientationRaw == "landscape"
        return (prefix, isPad, wantLandscape)
    }

    private func mountInWindow(
        _ controller: UIViewController,
        window: UIWindow,
        scene: UIWindowScene,
        isPad: Bool,
        wantLandscape: Bool
    ) async -> SimHostContainerViewController {
        // Allow any previous test's defer rootViewController restoration / orientation transition to settle cleanly.
        await settle(seconds: 0.20)
        let screenBounds = window.screen.bounds
        let shortSide = min(screenBounds.width, screenBounds.height)
        let longSide = max(screenBounds.width, screenBounds.height)
        let targetSize: CGSize = wantLandscape
            ? CGSize(width: longSide, height: shortSide)
            : CGSize(width: shortSide, height: longSide)

        let targetMask: UIInterfaceOrientationMask = wantLandscape ? .landscapeRight : .portrait
        let overrideTraits: UITraitCollection = isPad
            ? UITraitCollection(traitsFrom: [
                UITraitCollection(horizontalSizeClass: .regular),
                UITraitCollection(verticalSizeClass: .regular),
                UITraitCollection(userInterfaceIdiom: .pad),
            ])
            : UITraitCollection(traitsFrom: [
                UITraitCollection(horizontalSizeClass: .compact),
                UITraitCollection(verticalSizeClass: wantLandscape ? .compact : .regular),
                UITraitCollection(userInterfaceIdiom: .phone),
            ])

        if let existingPresented = window.rootViewController?.presentedViewController {
            existingPresented.dismiss(animated: false)
            await settle(seconds: 0.1)
        }

        let host = SimHostContainerViewController(
            embeddedController: controller,
            targetOrientations: targetMask,
            overrideTraits: overrideTraits
        )
        UIView.performWithoutAnimation {
            window.rootViewController = host
            window.makeKeyAndVisible()
        }

        if #available(iOS 16.0, *) {
            host.setNeedsUpdateOfSupportedInterfaceOrientations()
            let needsOrientationChange = (wantLandscape != scene.interfaceOrientation.isLandscape)
            if needsOrientationChange {
                let prefs = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: targetMask)
                scene.requestGeometryUpdate(prefs) { _ in }
                await settle(seconds: 0.45)
            } else {
                await settle(seconds: 0.15)
            }
        }

        UIView.performWithoutAnimation {
            if (wantLandscape && window.bounds.width < window.bounds.height)
                || (!wantLandscape && window.bounds.width > window.bounds.height)
            {
                window.frame = CGRect(origin: .zero, size: targetSize)
                window.bounds = CGRect(origin: .zero, size: targetSize)
            }
            host.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.25)
        return host
    }

    private func findDescendant<T: UIViewController>(
        ofType type: T.Type,
        in root: UIViewController
    ) -> T? {
        if let matched = root as? T {
            return matched
        }
        if let presented = root.presentedViewController,
           let found = findDescendant(ofType: type, in: presented)
        {
            return found
        }
        for child in root.children {
            if let found = findDescendant(ofType: type, in: child) {
                return found
            }
        }
        return nil
    }

    private func findChildDescendant<T: UIViewController>(
        ofType type: T.Type,
        in root: UIViewController
    ) -> T? {
        if let matched = root as? T {
            return matched
        }
        for child in root.children {
            if let found = findChildDescendant(ofType: type, in: child) {
                return found
            }
        }
        return nil
    }

    private func findSubview<T: UIView>(ofType type: T.Type, in root: UIView) -> T? {
        if let matched = root as? T {
            return matched
        }
        for subview in root.subviews {
            if let found = findSubview(ofType: type, in: subview) {
                return found
            }
        }
        return nil
    }

    private func findAllSubviews<T: UIView>(ofType type: T.Type, in root: UIView) -> [T] {
        var result: [T] = []
        if let matched = root as? T {
            result.append(matched)
        }
        for subview in root.subviews {
            result.append(contentsOf: findAllSubviews(ofType: type, in: subview))
        }
        return result
    }

    private func findView(accessibilityIdentifier id: String, in root: UIView) -> UIView? {
        if root.accessibilityIdentifier == id {
            return root
        }
        for subview in root.subviews {
            if let found = findView(accessibilityIdentifier: id, in: subview) {
                return found
            }
        }
        return nil
    }

    private func hasAncestor<T: UIView>(ofType type: T.Type, from view: UIView) -> Bool {
        var cursor = view.superview
        while let current = cursor {
            if current is T { return true }
            cursor = current.superview
        }
        return false
    }

    private func assertBrandHeaderIsStaticNonButton(_ header: MarcoBrandHeaderView, context: String) {
        let headerView: UIView = header
        XCTAssertFalse(headerView is UIButton, "\(context): MarcoBrandHeaderView must NEVER be a UIButton")
        XCTAssertFalse(
            hasAncestor(ofType: UINavigationBar.self, from: header),
            "\(context): MarcoBrandHeaderView must NEVER be embedded inside a UINavigationBar / UIBarButtonItem"
        )
        XCTAssertNil(
            findSubview(ofType: UIButton.self, in: header),
            "\(context): MarcoBrandHeaderView must contain ZERO UIButton descendants"
        )
        XCTAssertFalse(
            header.accessibilityTraits.contains(.button),
            "\(context): MarcoBrandHeaderView accessibilityTraits must NOT include .button"
        )
        if let logoBox = findView(accessibilityIdentifier: "marco.brand.logo", in: header) {
            XCTAssertFalse(
                logoBox.accessibilityTraits.contains(.button),
                "\(context): marco.brand.logo accessibilityTraits must NOT include .button"
            )
            XCTAssertEqual(logoBox.layer.borderWidth, 0, accuracy: 0.001, "\(context): logo must have zero border")
            XCTAssertTrue(
                logoBox.backgroundColor == nil || logoBox.backgroundColor == .clear,
                "\(context): logo must have zero capsule/backdrop fill"
            )
        }
    }

    private func countNonBlackPixels(_ image: UIImage) -> Int {
        guard let cg = image.cgImage else { return 0 }
        let width = 128
        let height = 128
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        guard let ctx = CGContext(
            data: &pixels,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            return 0
        }
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: width, height: height))
        var count = 0
        for idx in stride(from: 0, to: pixels.count, by: 4) {
            if pixels[idx] > 18 || pixels[idx + 1] > 18 || pixels[idx + 2] > 18 {
                count += 1
            }
        }
        return count
    }

    private func countOpaquePixels(_ image: UIImage) -> Int {
        guard let cg = image.cgImage else { return 0 }
        let width = 64
        let height = 64
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        guard let ctx = CGContext(
            data: &pixels,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            return 0
        }
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: width, height: height))
        var count = 0
        for idx in stride(from: 3, to: pixels.count, by: 4) {
            if pixels[idx] > 10 {
                count += 1
            }
        }
        return count
    }

    @discardableResult
    private func captureWindow(
        _ window: UIWindow,
        filename: String,
        settleSeconds: Double = 0.65
    ) async throws -> (image: UIImage, pngData: Data) {
        window.setNeedsLayout()
        window.layoutIfNeeded()
        await settle(seconds: settleSeconds)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let renderSize = window.bounds.size
        XCTAssertGreaterThan(renderSize.width, 200, "Window width unexpectedly tiny for \(filename)")
        XCTAssertGreaterThan(renderSize.height, 200, "Window height unexpectedly tiny for \(filename)")

        let format = UIGraphicsImageRendererFormat.default()
        format.scale = min(max(window.screen.scale, 1.0), 2.0)
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: renderSize, format: format)
        let image = renderer.image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }

        let pngData = try XCTUnwrap(image.pngData(), "Failed to encode iOS Simulator screenshot \(filename)")
        XCTAssertGreaterThan(
            pngData.count,
            8_000,
            "Screenshot \(filename) unexpectedly small/blank (\(pngData.count) bytes)"
        )
        let nonBlack = countNonBlackPixels(image)
        XCTAssertGreaterThan(
            nonBlack,
            100,
            "Screenshot \(filename) appears blank/black (nonBlackPixels=\(nonBlack))"
        )

        let cachesDir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first!
        let shotDir = cachesDir.appendingPathComponent("sim-screenshots", isDirectory: true)
        try FileManager.default.createDirectory(at: shotDir, withIntermediateDirectories: true)
        try pngData.write(to: shotDir.appendingPathComponent(filename), options: .atomic)

        let attachment = XCTAttachment(image: image)
        attachment.name = filename
        attachment.lifetime = .keepAlways
        add(attachment)
        return (image, pngData)
    }

    private func popAllNavigationStacks(under root: UIViewController) {
        if let nav = root as? UINavigationController {
            nav.popToRootViewController(animated: false)
        }
        for child in root.children {
            popAllNavigationStacks(under: child)
        }
    }

    private func assertPadSettingsTwoColumnFormSheet(
        settingsVC: SettingsSplitViewController,
        coordinator: RootNavigationCoordinator,
        window: UIWindow
    ) throws {
        let modalNav = try XCTUnwrap(
            settingsVC.navigationController,
            "iPad SettingsSplitViewController must be wrapped in a modal UINavigationController"
        )
        XCTAssertEqual(
            modalNav.modalPresentationStyle,
            .formSheet,
            "iPad Settings must present as centered .formSheet instead of nesting inside root split view"
        )
        XCTAssertNotNil(
            modalNav.presentingViewController,
            "iPad Settings .formSheet must be modally presented"
        )
        // V14: Zero legacy root UISplitViewController sidebar on iPad; Settings presents cleanly as .formSheet modal
        XCTAssertNil(
            findChildDescendant(ofType: UISplitViewController.self, in: coordinator),
            "V14 iPad shell must NEVER mount a root UISplitViewController sidebar around Settings .formSheet"
        )

        window.layoutIfNeeded()
        settingsVC.view.layoutIfNeeded()

        let masterTable = try XCTUnwrap(
            settingsVC.view.subviews.compactMap { $0 as? UITableView }.first,
            "Master category UITableView missing in SettingsSplitViewController"
        )
        let detailNav = try XCTUnwrap(
            settingsVC.children.compactMap { $0 as? UINavigationController }.first,
            "Right detail UINavigationController missing in SettingsSplitViewController"
        )
        let detailContainer = try XCTUnwrap(
            detailNav.view.superview,
            "Right detail container missing in SettingsSplitViewController"
        )

        let masterFrame = masterTable.convert(masterTable.bounds, to: settingsVC.view)
        let detailFrame = detailContainer.convert(detailContainer.bounds, to: settingsVC.view)

        XCTAssertFalse(masterTable.isHidden, "iPad Settings left category column must be visible")
        XCTAssertFalse(detailContainer.isHidden, "iPad Settings right detail column must be visible")
        XCTAssertFalse(detailNav.view.isHidden, "iPad Settings right detail nav must be visible")
        XCTAssertGreaterThanOrEqual(masterFrame.width, 240, "Left category column width too small: \(masterFrame)")
        XCTAssertGreaterThanOrEqual(detailFrame.width, 400, "Right detail column width too small: \(detailFrame)")
        XCTAssertGreaterThanOrEqual(
            detailFrame.minX,
            masterFrame.maxX - 2.0,
            "Settings master (\(masterFrame)) and detail (\(detailFrame)) must render side-by-side simultaneously"
        )
    }

    private func assertSettingsLastRowUnobstructedAboveDock(
        settingsVC: SettingsSplitViewController,
        dock: MarcoFloatingDockView,
        window: UIWindow
    ) async throws {
        let tableView = try XCTUnwrap(
            settingsVC.view.subviews.compactMap { $0 as? UITableView }.first,
            "SettingsSplitViewController UITableView missing on iPhone"
        )
        window.layoutIfNeeded()
        tableView.layoutIfNeeded()
        let lastSection = max(0, tableView.numberOfSections - 1)
        let lastRow = max(0, tableView.numberOfRows(inSection: lastSection) - 1)
        let lastIndexPath = IndexPath(row: lastRow, section: lastSection)

        let maxOffsetY = max(
            -tableView.adjustedContentInset.top,
            tableView.contentSize.height + tableView.adjustedContentInset.bottom - tableView.bounds.height
        )
        tableView.setContentOffset(CGPoint(x: 0, y: maxOffsetY), animated: false)
        tableView.layoutIfNeeded()
        await settle(seconds: 0.2)

        let lastRowRect = tableView.rectForRow(at: lastIndexPath)
        let lastRowInWindow = tableView.convert(lastRowRect, to: window)
        let dockFrameInWindow = dock.convert(dock.bounds, to: window)
        XCTAssertLessThanOrEqual(
            lastRowInWindow.maxY,
            dockFrameInWindow.minY + 2.0,
            "Settings last row (\(lastRowInWindow)) must sit completely above floating Dock (\(dockFrameInWindow))"
        )

        // Restore top scroll position cleanly
        tableView.setContentOffset(CGPoint(x: 0, y: -tableView.adjustedContentInset.top), animated: false)
        tableView.layoutIfNeeded()
    }

    // MARK: - Sim Test 1: Real iOS App Bundle, Assets.car, QuickJS-NG & Keychain

    func testSim01_BundleAssetsQuickJSAndKeychainOnIOS() throws {
        XCTAssertEqual(Bundle.main.bundleIdentifier, "com.pilipala.marcoMovie")

        let resourceRoot = try XCTUnwrap(Bundle.main.resourceURL, "MarcoMovieIOS.app resourceURL missing")

        let jsHostDir = resourceRoot.appendingPathComponent("js-host", isDirectory: true)
        for required in [
            "bootstrap.js",
            "catvod.mjs",
            "crypto-js.js",
            "crypto.LICENSE",
            "drpy-core.js",
            "module-interop.js",
            "cat-lib.mjs",
            "utils-lib.mjs",
            "lodash-shim.mjs",
            "cheerio-bridge.mjs",
            "jsonpath.mjs",
            "jsonpath.LICENSE",
            "http-shim.mjs",
        ] {
            XCTAssertTrue(
                FileManager.default.fileExists(atPath: jsHostDir.appendingPathComponent(required).path),
                "Missing bundled js-host/\(required) inside MarcoMovieIOS.app on iOS Simulator"
            )
        }

        let badgeRulesFile = resourceRoot
            .appendingPathComponent("ui-spec", isDirectory: true)
            .appendingPathComponent("badge-rules.json")
        XCTAssertTrue(
            FileManager.default.fileExists(atPath: badgeRulesFile.path),
            "Missing bundled ui-spec/badge-rules.json inside MarcoMovieIOS.app on iOS Simulator"
        )

        let catpawDir = resourceRoot.appendingPathComponent("catpaw", isDirectory: true)
        for required in ["drpy-assets.json", "host.cjs", "fetch.cjs"] {
            XCTAssertTrue(
                FileManager.default.fileExists(atPath: catpawDir.appendingPathComponent(required).path),
                "Missing bundled catpaw/\(required) inside MarcoMovieIOS.app on iOS Simulator"
            )
        }

        let shaderManifest = resourceRoot
            .appendingPathComponent("shaders", isDirectory: true)
            .appendingPathComponent("anime4k", isDirectory: true)
            .appendingPathComponent("manifest.json")
        XCTAssertTrue(
            FileManager.default.fileExists(atPath: shaderManifest.path),
            "Missing bundled shaders/anime4k/manifest.json inside MarcoMovieIOS.app"
        )

        let brandLogo = UIImage(named: "BrandLogoMark")
        XCTAssertNotNil(brandLogo, "BrandLogoMark missing from compiled Assets.car")
        if let logo = brandLogo {
            XCTAssertGreaterThan(logo.size.width, 0)
            XCTAssertGreaterThan(logo.size.height, 0)
        }

        for brandAssetName in ["BrandHorizontalDark", "BrandHorizontalLight"] {
            let lockup = try XCTUnwrap(
                UIImage(named: brandAssetName),
                "\(brandAssetName) missing from compiled Assets.car"
            )
            let cgImage = try XCTUnwrap(
                lockup.cgImage,
                "\(brandAssetName) must decode a valid CGImage from compiled Assets.car"
            )
            XCTAssertGreaterThanOrEqual(
                cgImage.width,
                300,
                "\(brandAssetName) pixel width too small: \(cgImage.width)"
            )
            XCTAssertGreaterThanOrEqual(
                cgImage.height,
                60,
                "\(brandAssetName) pixel height too small: \(cgImage.height)"
            )
        }

        // Live QuickJS-NG evaluation on iOS Simulator
        let bridge = try QuickJSBridge()
        defer { bridge.close() }
        let arithmetic = try bridge.evaluate("String(21 * 2)")
        XCTAssertEqual(arithmetic, "42")
        let encoded = try bridge.evaluate("JSON.stringify({ ok: true, engine: 'quickjs-ng', platform: 'ios' })")
        XCTAssertTrue(encoded.contains("quickjs-ng"), "Unexpected QuickJS JSON output: \(encoded)")

        // SystemKeychainStore write / read / delete roundtrip on iOS Simulator
        let keychain = SystemKeychainStore(service: "com.pilipala.marcoMovie.simverify")
        let account = "sim_verify_\(UUID().uuidString)"
        let secretPayload = Data("marco-ios-keychain-roundtrip-\(UUID().uuidString)".utf8)
        defer { try? keychain.removeData(forAccount: account) }

        try keychain.setData(secretPayload, forAccount: account)
        let fetched = try keychain.data(forAccount: account)
        XCTAssertEqual(fetched, secretPayload, "SystemKeychainStore readback mismatch")

        try keychain.removeData(forAccount: account)
        let afterDelete = try keychain.data(forAccount: account)
        XCTAssertNil(afterDelete, "SystemKeychainStore entry must be nil after deletion")
    }

    // MARK: - Sim Test 2: Full Walkthrough & HD Screenshot Capture (iPhone Portrait/Landscape + iPad Portrait/Landscape)

    func testSim02_WalkthroughAndCaptureAllKeyScreens() async throws {
        let (prefix, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        AppStateStore.shared.reloadConfig()

        let coordinator = RootNavigationCoordinator()
        let host = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        if wantLandscape {
            XCTAssertGreaterThan(
                window.bounds.width,
                window.bounds.height,
                "Expected landscape bounds on landscape pass"
            )
        }

        // 1. 01_home.png — Home hero + shelves, static non-button BrandHeader & native shell verification
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.85)
        XCTAssertEqual(
            AppSection.compactTabs,
            [.home, .live, .library, .settings],
            "iPhone Dock must strictly contain 4 tabs (Home/Live/Library/Settings) with NO 5th Curated tab"
        )
        XCTAssertEqual(
            AppSection.padTopTabs,
            [.home, .live, .library, .settings],
            "iPad Top Capsule must strictly contain 4 primary tabs (Home/Live/Library/Settings)"
        )
        let brandHeader = try XCTUnwrap(
            findSubview(ofType: MarcoBrandHeaderView.self, in: coordinator.view),
            "Static MarcoBrandHeaderView missing on Home screen"
        )
        assertBrandHeaderIsStaticNonButton(brandHeader, context: isPad ? "iPad Home" : "iPhone Home")

        if isPad {
            XCTAssertNil(
                findDescendant(ofType: UISplitViewController.self, in: coordinator),
                "V14 iPad must NEVER mount legacy UISplitViewController sidebar"
            )
            XCTAssertEqual(
                coordinator.currentShellModeDescriptionForTesting,
                "padTopCapsule",
                "V14 iPad root shell must report padTopCapsule mode"
            )
            let tabBarController = try XCTUnwrap(
                findDescendant(ofType: UITabBarController.self, in: coordinator),
                "iPad must mount unified persistent UITabBarController root shell"
            )
            XCTAssertTrue(tabBarController.tabBar.isHidden, "Default system UITabBar must stay hidden under top floating capsule")

            let padNav = try XCTUnwrap(
                coordinator.padTopTabBarViewForTesting,
                "iPad must mount floating Liquid Glass MarcoPadTopTabBarView"
            )
            XCTAssertFalse(padNav.isHidden, "iPad MarcoPadTopTabBarView must not be hidden on Home")
            XCTAssertFalse(padNav.isVisuallyHiddenForTesting, "iPad MarcoPadTopTabBarView must be visible on Home")
            let padNavFrameInWindow = padNav.convert(padNav.bounds, to: window)
            XCTAssertEqual(
                padNavFrameInWindow.midX,
                window.bounds.midX,
                accuracy: 16.0,
                "iPad MarcoPadTopTabBarView must be horizontally centered in top safe area (frame=\(padNavFrameInWindow), window=\(window.bounds))"
            )
            XCTAssertGreaterThanOrEqual(
                padNavFrameInWindow.minY,
                window.safeAreaInsets.top - 2.0,
                "iPad MarcoPadTopTabBarView must sit inside top safe area (frame=\(padNavFrameInWindow), safeTop=\(window.safeAreaInsets.top))"
            )
            for padNavId in [
                "marco.pad_nav.container",
                "marco.pad_nav.tab.home",
                "marco.pad_nav.tab.live",
                "marco.pad_nav.tab.library",
                "marco.pad_nav.tab.settings",
                "marco.pad_nav.search",
            ] {
                let item = try XCTUnwrap(
                    findView(accessibilityIdentifier: padNavId, in: padNav),
                    "Missing iPad top capsule element: \(padNavId)"
                )
                XCTAssertGreaterThan(item.bounds.width, 20, "iPad top capsule element \(padNavId) collapsed width")
            }

            let dock = findSubview(ofType: MarcoFloatingDockView.self, in: coordinator.view)
            XCTAssertTrue(
                dock == nil || dock?.isHidden == true || (dock?.alpha ?? 0) < 0.01,
                "iPad must keep bottom MarcoFloatingDockView hidden"
            )
            if let activeNav = coordinator.currentActiveNavigationController() {
                XCTAssertEqual(
                    activeNav.additionalSafeAreaInsets.left,
                    0.0,
                    accuracy: 0.01,
                    "iPad active navigation controller must guarantee additionalSafeAreaInsets.left == 0"
                )
            }
            if let homeVC = findDescendant(ofType: HomeViewController.self, in: coordinator) {
                XCTAssertEqual(
                    homeVC.additionalSafeAreaInsets.left,
                    0.0,
                    accuracy: 0.01,
                    "iPad HomeViewController must guarantee additionalSafeAreaInsets.left == 0"
                )
            }
        } else {
            let tabBarController = try XCTUnwrap(
                findDescendant(ofType: UITabBarController.self, in: coordinator),
                "iPhone must mount a real UITabBarController root shell (no manual addChild wrapper)"
            )
            XCTAssertTrue(tabBarController.tabBar.isHidden, "Default system UITabBar must stay hidden under floating glass Dock")
            let dock = try XCTUnwrap(
                findSubview(ofType: MarcoFloatingDockView.self, in: coordinator.view),
                "iPhone must mount floating Liquid Glass MarcoFloatingDockView"
            )
            XCTAssertNil(
                findDescendant(ofType: UISplitViewController.self, in: coordinator),
                "iPhone must not mount regular UISplitViewController"
            )
            for dockId in [
                "marco.dock.container",
                "marco.dock.tab.home",
                "marco.dock.tab.live",
                "marco.dock.tab.library",
                "marco.dock.tab.settings",
                "marco.dock.search",
            ] {
                let item = try XCTUnwrap(
                    findView(accessibilityIdentifier: dockId, in: dock),
                    "Missing floating dock element: \(dockId)"
                )
                XCTAssertGreaterThan(item.bounds.width, 20, "Dock element \(dockId) collapsed width")
            }
        }
        let homeShot = try await captureWindow(window, filename: "\(prefix)_01_home.png", settleSeconds: 0.45)

        // 2. 02_sidebar_or_discover.png — Pushed CuratedPosterWallViewController on BOTH iPhone and iPad
        coordinator.presentDemoScreen("curated")
        window.setNeedsLayout()
        window.layoutIfNeeded()
        await settle(seconds: 0.85)
        XCTAssertNotNil(
            findDescendant(ofType: CuratedPosterWallViewController.self, in: coordinator),
            "Expected CuratedPosterWallViewController after opening curated discovery wall"
        )
        if isPad {
            XCTAssertNil(
                findDescendant(ofType: UISplitViewController.self, in: coordinator),
                "iPad must NEVER mount UISplitViewController while CuratedPosterWallViewController is pushed"
            )
            let padNav = try XCTUnwrap(
                coordinator.padTopTabBarViewForTesting,
                "Expected MarcoPadTopTabBarView on iPad"
            )
            XCTAssertTrue(
                padNav.isVisuallyHiddenForTesting,
                "iPad MarcoPadTopTabBarView must visually hide while CuratedPosterWallViewController is pushed"
            )
        }
        let discoverShot = try await captureWindow(window, filename: "\(prefix)_02_sidebar_or_discover.png", settleSeconds: 0.45)
        XCTAssertNotEqual(
            discoverShot.pngData,
            homeShot.pngData,
            "02_sidebar_or_discover.png must strictly differ from 01_home.png (no duplicate/ghost screenshots)"
        )

        // 3. 03_search.png — Search screen (iPhone hides root Dock; iPad bounds search bar <= 480pt)
        coordinator.presentDemoScreen("search")
        await settle(seconds: 0.75)
        let searchVC = try XCTUnwrap(
            findDescendant(ofType: SearchViewController.self, in: coordinator),
            "SearchViewController missing after navigating to search"
        )
        window.layoutIfNeeded()
        let searchBar = try XCTUnwrap(
            findSubview(ofType: UISearchBar.self, in: searchVC.view),
            "UISearchBar missing in SearchViewController"
        )
        XCTAssertGreaterThan(searchBar.bounds.width, 160, "UISearchBar width unexpectedly collapsed")
        if isPad {
            XCTAssertLessThanOrEqual(
                searchBar.bounds.width,
                480,
                "iPad search bar must stay width-bounded <= 480pt (got \(searchBar.bounds.width)pt)"
            )
            let searchBarFrame = searchBar.convert(searchBar.bounds, to: searchVC.view)
            XCTAssertLessThanOrEqual(
                searchBarFrame.minX,
                64,
                "iPad search bar must align to the leading axis (got minX=\(searchBarFrame.minX)pt)"
            )
        } else if let dock = findSubview(ofType: MarcoFloatingDockView.self, in: coordinator.view) {
            XCTAssertTrue(
                dock.alpha < 0.1 || !dock.isUserInteractionEnabled,
                "iPhone SearchViewController must hide the floating root Dock (alpha=\(dock.alpha))"
            )
        }
        // Verify `AI 找片` pill uses adaptive high-contrast capsule styling (never dark smoked MarcoGlassSurfaceView)
        let aiPill = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.search.ai_find_pill", in: searchVC.view),
            "marco.search.ai_find_pill missing in SearchViewController"
        )
        XCTAssertFalse(
            aiPill is MarcoGlassSurfaceView,
            "marco.search.ai_find_pill must NOT use dark smoked MarcoGlassSurfaceView"
        )
        let aiButton = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.search.ai_find_button", in: aiPill) as? UIButton,
            "marco.search.ai_find_button missing inside marco.search.ai_find_pill"
        )
        func relativeLuminance(_ color: UIColor) -> CGFloat {
            var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
            color.getRed(&r, green: &g, blue: &b, alpha: &a)
            func lin(_ c: CGFloat) -> CGFloat {
                c <= 0.03928 ? (c / 12.92) : pow((c + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
        }
        let savedOverrideStyle = searchVC.overrideUserInterfaceStyle
        for style in [UIUserInterfaceStyle.light, UIUserInterfaceStyle.dark] {
            searchVC.overrideUserInterfaceStyle = style
            searchVC.view.layoutIfNeeded()
            let bg = (aiPill.backgroundColor ?? .clear).resolvedColor(with: searchVC.traitCollection)
            let fg = (aiButton.titleColor(for: .normal) ?? .clear).resolvedColor(with: searchVC.traitCollection)
            let lBg = relativeLuminance(bg)
            let lFg = relativeLuminance(fg)
            let contrast = (max(lBg, lFg) + 0.05) / (min(lBg, lFg) + 0.05)
            XCTAssertGreaterThanOrEqual(
                contrast,
                4.5,
                "Search AI pill contrast must be >= 4.5:1 in \(style == .dark ? "dark" : "light") mode (got \(contrast))"
            )
            if style == .light {
                XCTAssertGreaterThan(lBg, 0.70, "Search AI pill background in light mode must be light, not dark (L=\(lBg))")
            }
        }
        searchVC.overrideUserInterfaceStyle = savedOverrideStyle
        searchVC.view.layoutIfNeeded()
        try await captureWindow(window, filename: "\(prefix)_03_search.png", settleSeconds: 0.4)
        if !isPad {
            popAllNavigationStacks(under: coordinator)
        }

        // 4. 04_detail.png — Video Detail with 16:9 episode stills & localized back button
        coordinator.presentDemoScreen("detail")
        await settle(seconds: 0.85)
        XCTAssertNotNil(
            findDescendant(ofType: VideoDetailViewController.self, in: coordinator),
            "VideoDetailViewController missing after presentDemoScreen(\"detail\")"
        )
        try await captureWindow(window, filename: "\(prefix)_04_detail.png", settleSeconds: 0.45)
        popAllNavigationStacks(under: coordinator)

        // 5. 05_live.png — Live TV EPG screen
        coordinator.presentDemoScreen("live")
        await settle(seconds: 0.85)
        XCTAssertNotNil(
            findDescendant(ofType: LiveTvViewController.self, in: coordinator),
            "LiveTvViewController missing after presentDemoScreen(\"live\")"
        )
        try await captureWindow(window, filename: "\(prefix)_05_live.png", settleSeconds: 0.45)

        // 6. 06_settings.png — Settings (iPhone unobstructed above Dock; iPad centered .formSheet two-column modal)
        coordinator.presentDemoScreen("settings")
        await settle(seconds: 0.75)
        let settingsVC = try XCTUnwrap(
            findDescendant(ofType: SettingsSplitViewController.self, in: coordinator),
            "SettingsSplitViewController missing after navigating to settings"
        )
        if isPad {
            try assertPadSettingsTwoColumnFormSheet(
                settingsVC: settingsVC,
                coordinator: coordinator,
                window: window
            )
            try await captureWindow(window, filename: "\(prefix)_06_settings.png", settleSeconds: 0.45)
        } else {
            try await captureWindow(window, filename: "\(prefix)_06_settings.png", settleSeconds: 0.45)
            if let dock = findSubview(ofType: MarcoFloatingDockView.self, in: coordinator.view) {
                try await assertSettingsLastRowUnobstructedAboveDock(
                    settingsVC: settingsVC,
                    dock: dock,
                    window: window
                )
            }
        }

        // 7. 07_player.png — CinemaPlayerViewController in demoPreviewMode = true with HUD & 120Hz danmaku
        coordinator.presentDemoScreen("player")
        await settle(seconds: 1.0)
        let playerVC = try XCTUnwrap(
            findDescendant(ofType: CinemaPlayerViewController.self, in: host),
            "CinemaPlayerViewController was not presented for demoPreviewMode"
        )
        XCTAssertNotNil(playerVC.view.window, "CinemaPlayerViewController must be attached to active window")
        try await captureWindow(window, filename: "\(prefix)_07_player.png", settleSeconds: 0.55)

        XCTAssertGreaterThan(
            playerVC.progressSliderForTesting.bounds.width,
            120.0,
            "[\(prefix)] 07_player progressSlider must span full scrubber width (got \(playerVC.progressSliderForTesting.bounds.width))"
        )
        XCTAssertFalse(
            playerVC.scrubberBaseTrackViewForTesting.isHidden,
            "[\(prefix)] 07_player custom cinema progress track must remain visible"
        )
        XCTAssertGreaterThan(
            playerVC.scrubberBaseTrackViewForTesting.bounds.width,
            110.0,
            "[\(prefix)] 07_player scrubberBaseTrackView must span full track width"
        )
        XCTAssertEqual(
            playerVC.longPressPillForTesting.layer.borderWidth,
            0.0,
            "[\(prefix)] 07_player longPressPill outer host layer must never draw a rectangular border"
        )

        let aiHud = playerVC.inspectAiFloatingHudForTesting()
        XCTAssertFalse(aiHud.aiButtonHidden, "[\(prefix)] 07_player floating AI button must be visible")
        XCTAssertLessThanOrEqual(
            abs(aiHud.aiButtonFrame.width - 44.0),
            0.5,
            "[\(prefix)] 07_player AI button width must be 44pt (got \(aiHud.aiButtonFrame.width))"
        )
        XCTAssertLessThanOrEqual(
            abs(aiHud.aiButtonFrame.height - 44.0),
            0.5,
            "[\(prefix)] 07_player AI button height must be 44pt (got \(aiHud.aiButtonFrame.height))"
        )
        XCTAssertLessThanOrEqual(
            aiHud.centerYDelta,
            1.0,
            "[\(prefix)] 07_player AI button must stay horizontally aligned with lockToggleButton (delta=\(aiHud.centerYDelta))"
        )
        XCTAssertGreaterThan(
            aiHud.aiButtonFrame.midX,
            aiHud.lockButtonFrame.midX,
            "[\(prefix)] 07_player AI button must sit on the right side opposite lockToggleButton (ai.midX=\(aiHud.aiButtonFrame.midX), lock.midX=\(aiHud.lockButtonFrame.midX))"
        )
        XCTAssertTrue(
            aiHud.showsMenuAsPrimaryAction,
            "[\(prefix)] 07_player AI button must enable showsMenuAsPrimaryAction"
        )
        XCTAssertTrue(
            aiHud.hasMenuMounted,
            "[\(prefix)] 07_player AI button must mount native UIMenu"
        )

        let hudPayload: [String: Any] = [
            "prefix": prefix,
            "ai_width": Double(aiHud.aiButtonFrame.width),
            "ai_height": Double(aiHud.aiButtonFrame.height),
            "lock_width": Double(aiHud.lockButtonFrame.width),
            "lock_height": Double(aiHud.lockButtonFrame.height),
            "center_y_delta": Double(aiHud.centerYDelta),
            "ai_mid_x": Double(aiHud.aiButtonFrame.midX),
            "lock_mid_x": Double(aiHud.lockButtonFrame.midX),
            "ai_hidden": aiHud.aiButtonHidden,
            "shows_menu_as_primary_action": aiHud.showsMenuAsPrimaryAction,
            "has_menu_mounted": aiHud.hasMenuMounted,
        ]
        let hudCachesDir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first!
        let hudShotDir = hudCachesDir.appendingPathComponent("sim-screenshots", isDirectory: true)
        try FileManager.default.createDirectory(at: hudShotDir, withIntermediateDirectories: true)
        let hudJsonData = try JSONSerialization.data(
            withJSONObject: hudPayload,
            options: [.prettyPrinted, .sortedKeys]
        )
        try hudJsonData.write(
            to: hudShotDir.appendingPathComponent("\(prefix)_07_player_hud.json"),
            options: .atomic
        )

        playerVC.dismiss(animated: false)
        await settle(seconds: 0.3)
    }

    // MARK: - Sim Test 3: Native Dock 3-Sibling Structure, 3-Section Logo Bubble Menu & Settings Clearance

    func testSim03_NativeDockStructureThreeSectionLogoMenuAndSettingsClearance() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        AppStateStore.shared.reloadConfig()

        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.5)

        if isPad {
            // Verify tapping Settings on iPad presents .formSheet without disturbing underlying Home content
            coordinator.selectSection(.settings)
            await settle(seconds: 0.55)
            let settingsVC = try XCTUnwrap(
                findDescendant(ofType: SettingsSplitViewController.self, in: coordinator),
                "iPad selectSection(.settings) must present SettingsSplitViewController"
            )
            try assertPadSettingsTwoColumnFormSheet(
                settingsVC: settingsVC,
                coordinator: coordinator,
                window: window
            )
            XCTAssertNil(
                findChildDescendant(ofType: UISplitViewController.self, in: coordinator),
                "V14 iPad must not mount legacy UISplitViewController"
            )
            let tabController = try XCTUnwrap(
                findChildDescendant(ofType: UITabBarController.self, in: coordinator),
                "V14 iPad must mount unified persistent UITabBarController"
            )
            XCTAssertNotNil(
                findChildDescendant(ofType: HomeViewController.self, in: tabController),
                "Underlying iPad HomeViewController must stay intact behind .formSheet Settings modal"
            )
            XCTAssertEqual(
                coordinator.activeSectionForTesting,
                .home,
                "Presenting iPad Settings .formSheet must keep coordinator.activeSectionForTesting == .home"
            )
            settingsVC.navigationController?.dismiss(animated: false)
            await settle(seconds: 0.25)
            return
        }

        // iPhone: verify 3 direct siblings inside UIGlassContainerEffect (no intermediate UIView wrapper) & zero dark shadows
        let dock = try XCTUnwrap(
            findSubview(ofType: MarcoFloatingDockView.self, in: coordinator.view),
            "MarcoFloatingDockView missing on iPhone"
        )
        let directSiblings = dock.dockGlassContentSubviews
        XCTAssertEqual(
            directSiblings.count,
            3,
            "Glass container contentView must directly contain 3 siblings (tabCapsule, searchButton, logoButton), got \(directSiblings.count)"
        )
        XCTAssertTrue(
            directSiblings.contains(where: { $0 === dock.searchActionButton }),
            "searchActionButton must be a direct sibling inside glassContainer.contentView"
        )
        XCTAssertTrue(
            directSiblings.contains(where: { $0 === dock.collapsedLogoButton }),
            "collapsedLogoButton must be a direct sibling inside glassContainer.contentView"
        )
        for sibling in directSiblings {
            XCTAssertEqual(
                sibling.layer.shadowOpacity,
                0,
                accuracy: 0.001,
                "Dock glass sibling \(sibling) must have zero dark drop shadow (shadowOpacity == 0)"
            )
        }

        // Collapse Dock and verify native 3-section inline bubble UIMenu on collapsed logo button
        dock.updateScrollCollapseProgress(1.0)
        dock.settleCollapseProgress(1.0, animated: false)
        await settle(seconds: 0.2)

        let logoBtn = dock.collapsedLogoButton
        XCTAssertTrue(
            logoBtn.showsMenuAsPrimaryAction,
            "Collapsed logo button MUST set showsMenuAsPrimaryAction = true"
        )
        let directTouchActions = logoBtn.actions(forTarget: dock, forControlEvent: .touchUpInside) ?? []
        XCTAssertTrue(
            directTouchActions.isEmpty,
            "Collapsed logo button must open native bubble UIMenu instead of calling scrollToTop on tap"
        )

        let menu = try XCTUnwrap(logoBtn.menu, "Collapsed logo button must attach a native UIMenu")
        XCTAssertEqual(
            menu.children.count,
            3,
            "Collapsed logo bubble menu must have 3 inline sections (Search / 4 Tabs / Back to Top)"
        )
        let sec0 = try XCTUnwrap(menu.children[0] as? UIMenu)
        let sec1 = try XCTUnwrap(menu.children[1] as? UIMenu)
        let sec2 = try XCTUnwrap(menu.children[2] as? UIMenu)
        XCTAssertTrue(sec0.options.contains(.displayInline))
        XCTAssertTrue(sec1.options.contains(.displayInline))
        XCTAssertTrue(sec2.options.contains(.displayInline))
        XCTAssertEqual((sec0.children.first as? UIAction)?.title, "搜索影片")
        let tabActions = sec1.children.compactMap { $0 as? UIAction }
        XCTAssertEqual(tabActions.map(\.title), ["主页", "直播", "我的", "设置"])
        XCTAssertEqual(tabActions.filter { $0.state == .on }.map(\.title), ["主页"])
        XCTAssertEqual((sec2.children.first as? UIAction)?.title, "回到顶部")

        // Verify Settings root bottom row clears Dock and pushed subpages hide Dock cleanly
        coordinator.selectSection(.settings)
        await settle(seconds: 0.45)
        let settingsVC = try XCTUnwrap(
            findDescendant(ofType: SettingsSplitViewController.self, in: coordinator)
        )
        try await assertSettingsLastRowUnobstructedAboveDock(
            settingsVC: settingsVC,
            dock: dock,
            window: window
        )

        if let settingsNav = settingsVC.navigationController {
            let orderVC = HomeSectionsOrderViewController(store: AppStateStore.shared)
            settingsNav.pushViewController(orderVC, animated: false)
            await settle(seconds: 0.35)
            XCTAssertTrue(
                dock.alpha < 0.1 || !dock.isUserInteractionEnabled,
                "Pushed HomeSectionsOrderViewController must hide floating Dock so bottom rows stay unobstructed"
            )
            settingsNav.popViewController(animated: false)
            await settle(seconds: 0.2)

            let toolbarVC = PlayerToolbarCustomizerViewController(store: AppStateStore.shared)
            settingsNav.pushViewController(toolbarVC, animated: false)
            await settle(seconds: 0.35)
            XCTAssertTrue(
                dock.alpha < 0.1 || !dock.isUserInteractionEnabled,
                "Pushed PlayerToolbarCustomizerViewController must hide floating Dock"
            )
            settingsNav.popToRootViewController(animated: false)
            await settle(seconds: 0.2)
        }
    }

    // MARK: - Sim Test 4: Non-Zero Icons & Gradients, Full-Width ConfigCenter & Light Mode Screenshots

    func testSim04_IconsGradientsFullWidthConfigCenterAndDualThemeSnapshots() async throws {
        let (prefix, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        AppStateStore.shared.reloadConfig()

        // A. Verify all 20 custom vector brand icons render non-nil with real drawn pixels
        XCTAssertEqual(MarcoResourceBrandIcon.allCases.count, 20)
        for brand in MarcoResourceBrandIcon.allCases {
            let img = try XCTUnwrap(
                MarcoResourceBrandIcons.glyphImage(for: brand, size: CGSize(width: 38, height: 38)),
                "MarcoResourceBrandIcons.glyphImage returned nil for \(brand.rawValue)"
            )
            XCTAssertGreaterThanOrEqual(img.size.width, 30, "Tiny glyph width for \(brand.rawValue)")
            XCTAssertGreaterThanOrEqual(img.size.height, 30, "Tiny glyph height for \(brand.rawValue)")
            XCTAssertGreaterThan(
                countOpaquePixels(img),
                40,
                "Brand vector glyph \(brand.rawValue) appears blank/transparent"
            )
        }

        // Verify all critical app SF Symbols resolve non-nil
        for sym in [
            "house.fill", "tv.fill", "square.grid.2x2.fill", "gearshape.fill",
            "icloud.and.arrow.up", "square.3.stack.3d", "opticaldisc",
            "line.horizontal.3.decrease.circle", "arrow.right.square",
            "lock.shield.fill", "play.rectangle.fill", "wand.and.stars",
            "sparkles", "magnifyingglass", "folder.badge.gear",
        ] {
            XCTAssertNotNil(
                MarcoSymbols.image(sym, pointSize: 18, weight: .semibold),
                "SF Symbol '\(sym)' resolved to nil via MarcoSymbols.image"
            )
        }

        // B. AddResourceLibraryViewController — verify icons & gradients non-zero in BOTH Dark & Light
        for theme in [MarcoThemeMode.dark, MarcoThemeMode.light] {
            MarcoThemeManager.shared.apply(theme, animated: false, persist: false)
            let addVC = AddResourceLibraryViewController(store: AppStateStore.shared)
            let addNav = UINavigationController(rootViewController: addVC)
            _ = await mountInWindow(
                addNav,
                window: window,
                scene: scene,
                isPad: isPad,
                wantLandscape: wantLandscape
            )
            await settle(seconds: 0.45)

            let squircles = findAllSubviews(ofType: MarcoGradientSquircleView.self, in: addVC.view)
            let minAddSquircles = (!isPad && wantLandscape) ? 3 : 6
            XCTAssertGreaterThanOrEqual(
                squircles.count,
                minAddSquircles,
                "AddResourceLibraryViewController (\(theme)) expected >= \(minAddSquircles) visible MarcoGradientSquircleView mini-cards, got \(squircles.count)"
            )
            XCTAssertLessThanOrEqual(
                squircles.count,
                6,
                "AddResourceLibraryViewController (\(theme)) must only display the 6 Media Server & Network Storage mini-cards, got \(squircles.count)"
            )
            for sq in squircles {
                XCTAssertNotNil(sq.iconImageView.image, "AddResource tile icon missing in \(theme) mode")
                XCTAssertGreaterThanOrEqual(sq.bounds.width, 36, "AddResource squircle width collapsed: \(sq.bounds)")
                XCTAssertGreaterThanOrEqual(sq.bounds.height, 36, "AddResource squircle height collapsed: \(sq.bounds)")
                XCTAssertGreaterThanOrEqual(sq.gradientLayerFrame.width, 36, "AddResource gradientLayer width collapsed (0x0 bug!): \(sq.gradientLayerFrame)")
                XCTAssertGreaterThanOrEqual(sq.gradientLayerFrame.height, 36, "AddResource gradientLayer height collapsed (0x0 bug!): \(sq.gradientLayerFrame)")
            }
            if theme == .light {
                try await captureWindow(window, filename: "\(prefix)_09_add_resource_light.png", settleSeconds: 0.35)
            }
        }

        // C. ConfigCenterViewController — verify full-width contentStack, 11 brand badges & sync-all CTA in BOTH Dark & Light
        for theme in [MarcoThemeMode.dark, MarcoThemeMode.light] {
            MarcoThemeManager.shared.apply(theme, animated: false, persist: false)
            let cfgVC = ConfigCenterViewController(store: AppStateStore.shared)
            let cfgNav = UINavigationController(rootViewController: cfgVC)
            _ = await mountInWindow(
                cfgNav,
                window: window,
                scene: scene,
                isPad: isPad,
                wantLandscape: wantLandscape
            )
            await settle(seconds: 0.45)
            cfgVC.view.layoutIfNeeded()

            let stackWidth = cfgVC.mainContentStackForTesting.frame.width
            let safeWidth = cfgVC.view.safeAreaLayoutGuide.layoutFrame.width
            let effectiveWidth = safeWidth > 0 ? safeWidth : cfgVC.view.bounds.width
            let expectedMinWidth: CGFloat = (isPad || cfgVC.view.bounds.width > 860.0)
                ? min(effectiveWidth - 48.0, 680.0)
                : (effectiveWidth - 48.0)
            XCTAssertGreaterThanOrEqual(
                stackWidth,
                expectedMinWidth,
                "ConfigCenterViewController (\(theme)) contentStack shrunk too narrow: \(stackWidth)pt vs expected >= \(expectedMinWidth)pt (safe=\(effectiveWidth)pt, view=\(cfgVC.view.bounds.width)pt)"
            )

            let cfgSquircles = findAllSubviews(ofType: MarcoGradientSquircleView.self, in: cfgVC.view)
            XCTAssertGreaterThanOrEqual(
                cfgSquircles.count,
                11,
                "ConfigCenter should display >= 11 netdisk brand squircles, got \(cfgSquircles.count)"
            )
            for sq in cfgSquircles {
                XCTAssertNotNil(sq.iconImageView.image, "ConfigCenter badge icon missing in \(theme)")
                XCTAssertGreaterThanOrEqual(sq.gradientLayerFrame.width, 36, "ConfigCenter gradientLayer collapsed: \(sq.gradientLayerFrame)")
                XCTAssertGreaterThanOrEqual(sq.gradientLayerFrame.height, 36, "ConfigCenter gradientLayer collapsed: \(sq.gradientLayerFrame)")
            }
            let syncAllBtn = try XCTUnwrap(
                findView(accessibilityIdentifier: "marco.config_center.sync_all_button", in: cfgVC.view),
                "ConfigCenter (\(theme)) must expose one-tap sync button (marco.config_center.sync_all_button)"
            )
            XCTAssertFalse(syncAllBtn.isHidden, "ConfigCenter sync_all_button must stay visible in \(theme)")
            XCTAssertGreaterThanOrEqual(syncAllBtn.bounds.width, effectiveWidth >= 404 ? 72 : 44, "ConfigCenter sync_all_button pill width collapsed: \(syncAllBtn.bounds)")
            XCTAssertGreaterThanOrEqual(syncAllBtn.bounds.height, 28, "ConfigCenter sync_all_button pill height collapsed: \(syncAllBtn.bounds)")
            if theme == .light {
                try await captureWindow(window, filename: "\(prefix)_10_config_center_light.png", settleSeconds: 0.35)
            }
        }

        // D. Light-Mode Full App Walkthrough: Library (Personal Resources Hub), Home (+ Curated gradient cards), Settings
        MarcoThemeManager.shared.apply(.light, animated: false, persist: false)
        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        // D1. Library ("我的" Apple Settings Personal Center) in Light mode
        coordinator.presentDemoScreen("library")
        await settle(seconds: 0.55)
        let libraryVC = try XCTUnwrap(findDescendant(ofType: LibraryViewController.self, in: coordinator))
        libraryVC.view.layoutIfNeeded()
        XCTAssertEqual(libraryVC.tableViewForTesting.style, .insetGrouped, "我的页面必须采用 Apple Settings .insetGrouped 风格")
        XCTAssertGreaterThanOrEqual(libraryVC.tableViewForTesting.numberOfSections, 3, "我的页面必须包含个人资料卡、观影资产、个人媒体资源库三大分组")
        let libSquircles = findAllSubviews(ofType: MarcoGradientSquircleView.self, in: libraryVC.view)
        for sq in libSquircles {
            XCTAssertNotNil(sq.iconImageView.image, "Library resource tile icon missing in Light mode")
            XCTAssertGreaterThanOrEqual(sq.bounds.width, 24, "Library resource squircle collapsed: \(sq.bounds)")
            XCTAssertGreaterThanOrEqual(sq.gradientLayerFrame.width, 24, "Library resource gradientLayer collapsed: \(sq.gradientLayerFrame)")
            XCTAssertGreaterThanOrEqual(sq.gradientLayerFrame.height, 24, "Library resource gradientLayer collapsed: \(sq.gradientLayerFrame)")
        }
        try await captureWindow(window, filename: "\(prefix)_08_library_light.png", settleSeconds: 0.35)

        // D2. Home in Light mode + verify CuratedEditorialCardCell MarcoGradientCardView non-zero
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.75)
        try await captureWindow(window, filename: "\(prefix)_11_home_light.png", settleSeconds: 0.35)

        if let homeVC = findDescendant(ofType: HomeViewController.self, in: coordinator) {
            let cv = homeVC.collectionViewForTesting
            var gradientCards: [MarcoGradientCardView] = []
            for probeY in [CGFloat(480), 780, 1080, 1400, 1750, 2100, 2450] {
                let targetY = min(max(0, cv.contentSize.height - cv.bounds.height), probeY)
                cv.setContentOffset(CGPoint(x: 0, y: targetY), animated: false)
                cv.layoutIfNeeded()
                await settle(seconds: 0.25)
                gradientCards = findAllSubviews(ofType: MarcoGradientCardView.self, in: cv)
                if !gradientCards.isEmpty { break }
            }
            XCTAssertFalse(gradientCards.isEmpty, "Expected visible MarcoGradientCardView curated cards after scrolling Home")
            for card in gradientCards {
                XCTAssertGreaterThanOrEqual(card.bounds.width, 100, "Curated card width collapsed: \(card.bounds)")
                XCTAssertGreaterThanOrEqual(card.bounds.height, 80, "Curated card height collapsed: \(card.bounds)")
                XCTAssertGreaterThanOrEqual(card.gradientLayerFrame.width, 100, "Curated card gradientLayer width collapsed: \(card.gradientLayerFrame)")
                XCTAssertGreaterThanOrEqual(card.gradientLayerFrame.height, 80, "Curated card gradientLayer height collapsed: \(card.gradientLayerFrame)")
            }
            homeVC.scrollToTop(animated: false)
        }

        // D3. Settings in Light mode
        coordinator.presentDemoScreen("settings")
        await settle(seconds: 0.65)
        try await captureWindow(window, filename: "\(prefix)_12_settings_light.png", settleSeconds: 0.35)
        if let presented = coordinator.presentedViewController {
            presented.dismiss(animated: false)
            await settle(seconds: 0.2)
        }
    }

    // MARK: - Sim Test 5: Poster Anti-Hotlink Engine & Home 6 Curated Shelves Live Refresh

    func testSim05_PosterAntiHotlinkAndHomeCuratedSixShelfRefresh() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
        }

        // 1. Douban CDN anti-hotlink Referer & HD upgrade
        let doubanAttempts = PosterImageLoader.buildFetchAttempts(
            rawUrlString: "https://img1.doubanio.com/view/photo/s_ratio_poster/public/p2886.jpg"
        )
        XCTAssertGreaterThanOrEqual(doubanAttempts.count, 2)
        XCTAssertEqual(doubanAttempts.first?.headers["Referer"], "https://movie.douban.com/")
        XCTAssertTrue(
            doubanAttempts.first?.url.absoluteString.contains("/m_ratio_poster/") == true,
            "Douban poster should upgrade s_ratio_poster -> m_ratio_poster"
        )

        // 2. Inline @Referer & @User-Agent directive extraction
        let inlineAttempts = PosterImageLoader.buildFetchAttempts(
            rawUrlString: "https://cdn.marco.test/posters/film.jpg@Referer=https://source.marco.test/@User-Agent=CustomAgent/2.0"
        )
        let firstInline = try XCTUnwrap(inlineAttempts.first)
        XCTAssertEqual(firstInline.url.absoluteString, "https://cdn.marco.test/posters/film.jpg")
        XCTAssertEqual(firstInline.headers["Referer"], "https://source.marco.test/")
        XCTAssertEqual(firstInline.headers["User-Agent"], "CustomAgent/2.0")

        // 3. HomeViewController mounts all 6 curated shelves & refreshes every curated card fingerprint on module update
        AppStateStore.shared.isSimulatorDemoMode = true
        AppStateStore.shared.reloadConfig()

        let homeVC = HomeViewController(store: AppStateStore.shared)
        _ = await mountInWindow(
            homeVC,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.6)

        XCTAssertEqual(
            homeVC.curatedSectionCountForTesting(),
            6,
            "HomeViewController must render all 6 curated discovery shelves"
        )
        let beforeFingerprints = homeVC.curatedCardFingerprintsForTesting()
        XCTAssertGreaterThanOrEqual(
            beforeFingerprints.count,
            12,
            "Expected curated editorial/mood/studio/mosaic cards in Home snapshot"
        )

        var freshModules: [String: [CmsVideo]] = [:]
        for spec in CuratedDiscoveryService.modules {
            freshModules[spec.id] = [
                CmsVideo(
                    id: "fresh_\(spec.id)_1",
                    title: "新上架·\(spec.title)",
                    poster: "https://cdn.marco.test/fresh_\(spec.id)_1.jpg",
                    year: "2026"
                ),
                CmsVideo(
                    id: "fresh_\(spec.id)_2",
                    title: "口碑推荐·\(spec.title)",
                    poster: "https://cdn.marco.test/fresh_\(spec.id)_2.jpg",
                    year: "2026"
                ),
            ]
        }
        homeVC.injectCuratedModulesForTesting(freshModules)
        await settle(seconds: 0.25)

        let afterFingerprints = homeVC.curatedCardFingerprintsForTesting()
        XCTAssertEqual(afterFingerprints.count, beforeFingerprints.count)
        for (cardId, oldFp) in beforeFingerprints {
            let newFp = try XCTUnwrap(afterFingerprints[cardId], "Curated card \(cardId) missing after refresh")
            XCTAssertNotEqual(
                newFp,
                oldFp,
                "Curated card '\(cardId)' contentFingerprint failed to refresh after CuratedDiscoveryService update"
            )
        }
    }

    // MARK: - Sim Test 6: V3 Rex Seamless Hero, Immersive Detail, Compact Inline Headers, 3D Studio Helix & Oversized Dock Loupe

    func testSim06_V3RexHeroDetailCompactInlineHeadersStudio3DAndOversizedDockLoupe() async throws {
        let (prefix, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        AppStateStore.shared.reloadConfig()

        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        // 1. Home Rex Seamless Fusion & Zero Header Blur Bar
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.85)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let homeVC = try XCTUnwrap(
            findDescendant(ofType: HomeViewController.self, in: coordinator),
            "HomeViewController missing after presentDemoScreen(\"home\")"
        )
        XCTAssertFalse(
            homeVC.heroHasBottomDissolveLayerForTesting,
            "Home Hero must NOT mount per-cell bottom dissolve seam layer"
        )
        XCTAssertTrue(
            homeVC.isHeroCenteredForTesting,
            "Home Hero must use centered dramatic Rex editorial composition"
        )
        XCTAssertFalse(
            homeVC.hasHeaderBlurBarForTesting,
            "Home must NOT mount a solid/blur header bar at top"
        )

        let depthTitleView = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.cinema.depth_title", in: homeVC.view),
            "CinemaDepthTitleView (marco.cinema.depth_title) must be mounted in Home hero"
        )
        XCTAssertTrue(
            depthTitleView is CinemaDepthTitleView,
            "Expected marco.cinema.depth_title view to be CinemaDepthTitleView"
        )
        XCTAssertGreaterThan(depthTitleView.bounds.width, 40, "Home CinemaDepthTitleView width collapsed")

        // Scroll Home down 560pt and verify header blur bar remains absent
        let homeCV = homeVC.collectionViewForTesting
        let scrollTargetY = min(max(0, homeCV.contentSize.height - homeCV.bounds.height), CGFloat(560))
        homeCV.setContentOffset(CGPoint(x: 0, y: scrollTargetY), animated: false)
        homeCV.layoutIfNeeded()
        await settle(seconds: 0.25)
        XCTAssertFalse(
            homeVC.hasHeaderBlurBarForTesting,
            "Home must keep zero header blur bar even after scrolling down 560pt"
        )
        homeVC.scrollToTop(animated: false)
        homeCV.layoutIfNeeded()
        await settle(seconds: 0.2)

        // 2. VideoDetail Immersive Hero, Zero Blank Gap, Hidden Nav Bar & Non-Empty Episode Stills
        coordinator.presentDemoScreen("detail")
        await settle(seconds: 0.85)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let detailVC = try XCTUnwrap(
            findDescendant(ofType: VideoDetailViewController.self, in: coordinator),
            "VideoDetailViewController missing after presentDemoScreen(\"detail\")"
        )
        detailVC.view.setNeedsLayout()
        detailVC.view.layoutIfNeeded()
        for cv in findAllSubviews(ofType: UICollectionView.self, in: detailVC.view) {
            cv.layoutIfNeeded()
        }

        XCTAssertTrue(
            detailVC.heroUsesAlphaMaskForTesting,
            "VideoDetail hero artwork must dissolve seamlessly via alpha mask (zero horizontal seam)"
        )
        XCTAssertTrue(
            detailVC.isDetailNavigationBarHiddenForTesting,
            "VideoDetail must keep UINavigationBar hidden for edge-to-edge immersive canvas"
        )
        XCTAssertGreaterThanOrEqual(
            detailVC.floatingBackButtonForTesting.bounds.width,
            36,
            "VideoDetail floating Liquid Glass back button must be >= 36pt wide"
        )

        let gap = detailVC.synopsisToPrimaryActionGapForTesting
        XCTAssertGreaterThanOrEqual(gap, 0, "Synopsis-to-Play gap invalid: \(gap)")
        XCTAssertLessThan(
            gap,
            40.0,
            "Synopsis-to-Play gap must stay compact < 40pt (got \(gap)pt) — no giant blank gap!"
        )
        XCTAssertGreaterThan(
            detailVC.loadedEpisodeStillCountForTesting,
            0,
            "Episode still cards must render non-empty artwork"
        )

        let detailNav = try XCTUnwrap(
            detailVC.navigationController,
            "VideoDetailViewController must reside inside a UINavigationController"
        )
        let detailPopGesture = try XCTUnwrap(
            detailNav.interactivePopGestureRecognizer,
            "VideoDetail UINavigationController must expose interactivePopGestureRecognizer"
        )
        XCTAssertTrue(
            detailPopGesture.isEnabled,
            "VideoDetail left-edge interactivePopGestureRecognizer must stay enabled when nav bar is hidden"
        )
        XCTAssertNotNil(
            detailPopGesture.delegate,
            "VideoDetail interactivePopGestureRecognizer must retain a non-nil delegate"
        )

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.25)

        // 3. Live, Library, Settings Compact Inline Headers (iPhone)
        if !isPad {
            let safeTop = window.safeAreaInsets.top

            // Live
            coordinator.presentDemoScreen("live")
            await settle(seconds: 0.55)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            let liveVC = try XCTUnwrap(
                findDescendant(ofType: LiveTvViewController.self, in: coordinator),
                "LiveTvViewController missing after presentDemoScreen(\"live\")"
            )
            liveVC.view.layoutIfNeeded()
            XCTAssertEqual(
                liveVC.navigationController?.isNavigationBarHidden,
                true,
                "iPhone Live root tab must hide UINavigationBar in favor of compact inline header"
            )
            let liveTitleView = liveVC.pageTitleTopViewForTesting
            let liveTitleFrame = liveTitleView.convert(liveTitleView.bounds, to: window)
            XCTAssertLessThanOrEqual(
                liveTitleFrame.minY - safeTop,
                28.0,
                "iPhone Live inline title must align tightly below safeAreaInsets.top (delta=\(liveTitleFrame.minY - safeTop)pt)"
            )
            XCTAssertGreaterThanOrEqual(
                liveTitleFrame.minY,
                safeTop - 2.0,
                "iPhone Live inline title must not clip above safeAreaInsets.top (minY=\(liveTitleFrame.minY), safeTop=\(safeTop))"
            )

            // Library
            coordinator.presentDemoScreen("library")
            await settle(seconds: 0.55)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            let libraryVC = try XCTUnwrap(
                findDescendant(ofType: LibraryViewController.self, in: coordinator),
                "LibraryViewController missing after presentDemoScreen(\"library\")"
            )
            libraryVC.view.layoutIfNeeded()
            XCTAssertEqual(
                libraryVC.navigationController?.isNavigationBarHidden,
                true,
                "iPhone Library root tab must hide UINavigationBar in favor of compact inline header"
            )
            let libTitleView = libraryVC.pageTitleTopViewForTesting
            let libTitleFrame = libTitleView.convert(libTitleView.bounds, to: window)
            XCTAssertLessThanOrEqual(
                libTitleFrame.minY - safeTop,
                28.0,
                "iPhone Library inline title must align tightly below safeAreaInsets.top (delta=\(libTitleFrame.minY - safeTop)pt)"
            )
            XCTAssertGreaterThanOrEqual(
                libTitleFrame.minY,
                safeTop - 2.0,
                "iPhone Library inline title must not clip above safeAreaInsets.top (minY=\(libTitleFrame.minY), safeTop=\(safeTop))"
            )

            // Settings
            coordinator.presentDemoScreen("settings")
            await settle(seconds: 0.55)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            let settingsVC = try XCTUnwrap(
                findDescendant(ofType: SettingsSplitViewController.self, in: coordinator),
                "SettingsSplitViewController missing after presentDemoScreen(\"settings\")"
            )
            settingsVC.view.layoutIfNeeded()
            let settingsNav = try XCTUnwrap(
                settingsVC.navigationController,
                "iPhone SettingsSplitViewController must reside inside a UINavigationController"
            )
            XCTAssertTrue(
                settingsNav.isNavigationBarHidden,
                "iPhone Settings root tab must hide UINavigationBar in favor of compact inline header"
            )
            let settingsTitleView = settingsVC.pageTitleTopViewForTesting
            let settingsTitleFrame = settingsTitleView.convert(settingsTitleView.bounds, to: window)
            XCTAssertLessThanOrEqual(
                settingsTitleFrame.minY - safeTop,
                28.0,
                "iPhone Settings inline title must align tightly below safeAreaInsets.top (delta=\(settingsTitleFrame.minY - safeTop)pt)"
            )
            XCTAssertGreaterThanOrEqual(
                settingsTitleFrame.minY,
                safeTop - 2.0,
                "iPhone Settings inline title must not clip above safeAreaInsets.top (minY=\(settingsTitleFrame.minY), safeTop=\(safeTop))"
            )

            // Push secondary Settings detail VC -> normal compact single-row nav bar & pop gesture enabled
            let appearanceVC = AppearanceSettingsViewController(store: AppStateStore.shared)
            settingsNav.pushViewController(appearanceVC, animated: false)
            await settle(seconds: 0.35)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            XCTAssertFalse(
                settingsNav.isNavigationBarHidden,
                "Pushed Settings secondary page must show compact single-row navigation bar"
            )
            XCTAssertEqual(
                settingsNav.interactivePopGestureRecognizer?.isEnabled,
                true,
                "Pushed Settings secondary page must keep interactivePopGestureRecognizer enabled"
            )
            settingsNav.popToRootViewController(animated: false)
            await settle(seconds: 0.25)
        }

        // 4. Studio Gallery 3D Ribbon Helix (StudioRibbonHelixViewController)
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.45)
        coordinator.pushStudioRibbonHelix(
            initialPresetId: "marvel",
            customTitle: "制片厂画廊",
            customSubtitle: "漫威宇宙 · 3D 飘带画廊",
            initialVideos: SimulatorDemoFixtures.videos,
            animated: false
        )
        await settle(seconds: 0.7)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let helixVC = try XCTUnwrap(
            findDescendant(ofType: StudioRibbonHelixViewController.self, in: coordinator),
            "StudioRibbonHelixViewController missing after pushStudioRibbonHelix"
        )
        helixVC.view.setNeedsLayout()
        helixVC.view.layoutIfNeeded()

        XCTAssertTrue(
            helixVC.isHelixStageActive,
            "StudioRibbonHelixViewController 3D CATransformLayer perspective stage must be active"
        )
        XCTAssertGreaterThanOrEqual(
            helixVC.cardCount,
            4,
            "StudioRibbonHelixViewController must populate >= 4 studio poster cards (got \(helixVC.cardCount))"
        )
        XCTAssertEqual(helixVC.activePresetId, "marvel")
        XCTAssertNotNil(helixVC.focusedVideo, "StudioRibbonHelixViewController must focus a valid video card")

        let helixNav = try XCTUnwrap(
            helixVC.navigationController,
            "StudioRibbonHelixViewController must reside inside a UINavigationController"
        )
        XCTAssertTrue(
            helixNav.isNavigationBarHidden,
            "StudioRibbonHelixViewController must keep UINavigationBar hidden for edge-to-edge 3D stage"
        )
        let helixPopGesture = try XCTUnwrap(
            helixNav.interactivePopGestureRecognizer,
            "StudioRibbonHelix UINavigationController must expose interactivePopGestureRecognizer"
        )
        XCTAssertTrue(
            helixPopGesture.isEnabled,
            "StudioRibbonHelix left-edge interactivePopGestureRecognizer must stay enabled"
        )
        XCTAssertNotNil(
            helixPopGesture.delegate,
            "StudioRibbonHelix interactivePopGestureRecognizer must retain a non-nil delegate"
        )

        // V25 Item 5: iPhone & iPad enter StudioRibbonHelix at minimum card state (zoomLevel == 0.0)
        XCTAssertEqual(
            helixVC.currentZoomLevel,
            0.0,
            accuracy: 0.001,
            "V25 StudioRibbonHelix must start at minimum card zoomLevel == 0.0 on iPhone and iPad (got \(helixVC.currentZoomLevel))"
        )

        // Compact spiral zoom -> capture 13_studio_helix.png
        helixVC.setZoomLevelForTesting(0.18)
        helixVC.view.layoutIfNeeded()
        await settle(seconds: 0.35)
        try await captureWindow(window, filename: "\(prefix)_13_studio_helix.png", settleSeconds: 0.25)

        // Expanded upright gallery zoom -> verify zoomLevel & capture 14_studio_helix_expanded.png
        helixVC.setZoomLevelForTesting(0.95)
        helixVC.view.layoutIfNeeded()
        await settle(seconds: 0.35)
        XCTAssertGreaterThanOrEqual(
            helixVC.currentZoomLevel,
            0.90,
            "Expanded StudioRibbonHelix currentZoomLevel should be >= 0.90 (got \(helixVC.currentZoomLevel))"
        )
        try await captureWindow(window, filename: "\(prefix)_14_studio_helix_expanded.png", settleSeconds: 0.25)

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.35)

        // 5. Dock Lowering, Symmetric Margins, Rex Sculpted 4 Icons & Oversized Protruding Liquid Glass Loupe (iPhone)
        if !isPad {
            coordinator.presentDemoScreen("home")
            await settle(seconds: 0.45)
            window.setNeedsLayout()
            window.layoutIfNeeded()

            let dock = try XCTUnwrap(
                findSubview(ofType: MarcoFloatingDockView.self, in: coordinator.view),
                "MarcoFloatingDockView missing on iPhone Home"
            )
            dock.updateScrollCollapseProgress(0.0)
            dock.settleCollapseProgress(0.0, animated: false)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            await settle(seconds: 0.2)

            XCTAssertGreaterThan(
                dock.alpha,
                0.9,
                "Floating Dock must be visible and expanded on Home (alpha=\(dock.alpha))"
            )
            XCTAssertTrue(
                dock.hasRexSculptedTabIconsForTesting,
                "Left 4 Dock tabs must use Rex sculpted solid+shadow icons"
            )

            let dockFrame = dock.convert(dock.bounds, to: window)
            let bottomGap = window.bounds.maxY - dockFrame.maxY
            XCTAssertGreaterThanOrEqual(
                bottomGap,
                10.0,
                "Dock bottom gap too cramped: \(bottomGap)pt"
            )
            XCTAssertLessThanOrEqual(
                bottomGap,
                28.0,
                "Dock must sit lower near bottom (~20pt), got \(bottomGap)pt"
            )

            let leadingMargin = dockFrame.minX - window.bounds.minX
            let trailingMargin = window.bounds.maxX - dockFrame.maxX
            XCTAssertLessThanOrEqual(
                abs(leadingMargin - trailingMargin),
                4.0,
                "Dock horizontal margins must stay symmetric (leading=\(leadingMargin)pt, trailing=\(trailingMargin)pt)"
            )

            // Activate oversized protruding Liquid Glass Loupe preview & capture 15_dock_loupe.png
            dock.setScrubbingPreviewForTesting(active: true, slotIndex: 1)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            await settle(seconds: 0.3)

            let loupeView = dock.scrubbingLoupeViewForTesting
            let loupeFrame = loupeView.convert(loupeView.bounds, to: window)
            XCTAssertGreaterThan(
                loupeFrame.height,
                dockFrame.height + 10.0,
                "Oversized Liquid Glass Loupe (\(loupeFrame.height)pt) must protrude taller than Dock (\(dockFrame.height)pt)"
            )
            try await captureWindow(window, filename: "\(prefix)_15_dock_loupe.png", settleSeconds: 0.25)

            dock.setScrubbingPreviewForTesting(active: false, slotIndex: 0)
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
    }

    // MARK: - Sim Test 7: V4 Overhaul (Landscape Safe Area, Pro Max Dock, Uniform Cards, Non-Fullscreen Modal, Vertical 3D Helix, Player HUD, High-Res Poster Cache & Appearance)

    func testSim07_V4OverhaulLandscapeSafeAreaUniformCardsHelixModalAndPlayerHud() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        AppStateStore.shared.reloadConfig()

        let coordinator = RootNavigationCoordinator()
        let host = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        // 1. Home Top-Right 3 Pills Strictly Inside safeAreaLayoutGuide (Portrait & Landscape)
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.7)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let homeVC = try XCTUnwrap(
            findDescendant(ofType: HomeViewController.self, in: coordinator),
            "HomeViewController missing after presentDemoScreen(\"home\")"
        )
        homeVC.view.setNeedsLayout()
        homeVC.view.layoutIfNeeded()

        let safeFrameInWindow = homeVC.view.convert(homeVC.view.safeAreaLayoutGuide.layoutFrame, to: window)
        var visiblePillCount = 0
        for pillId in ["marco.home.pill.depot", "marco.home.pill.site", "marco.home.pill.config"] {
            let pill = try XCTUnwrap(
                findView(accessibilityIdentifier: pillId, in: homeVC.view),
                "Missing Home header pill: \(pillId)"
            )
            if !pill.isHidden && pill.alpha > 0.01 {
                visiblePillCount += 1
                let pillFrame = pill.convert(pill.bounds, to: window)
                XCTAssertGreaterThan(
                    pillFrame.width,
                    20.0,
                    "Home pill \(pillId) width collapsed: \(pillFrame)"
                )
                XCTAssertLessThanOrEqual(
                    pillFrame.maxX,
                    safeFrameInWindow.maxX + 0.5,
                    "Home pill \(pillId) overflows trailing safeAreaLayoutGuide (pill=\(pillFrame), safe=\(safeFrameInWindow))"
                )
                XCTAssertGreaterThanOrEqual(
                    pillFrame.minX,
                    safeFrameInWindow.minX - 0.5,
                    "Home pill \(pillId) overflows leading safeAreaLayoutGuide (pill=\(pillFrame), safe=\(safeFrameInWindow))"
                )
            }
        }
        XCTAssertGreaterThanOrEqual(
            visiblePillCount,
            2,
            "Expected at least site & config pills visible in Home floating header"
        )

        // 3. Poster Card Uniform Heights (Side-by-Side 1-Line vs Long 2-Line + Live Home Cells)
        let cardWidth: CGFloat = 116.0
        let cardHeight: CGFloat = cardWidth * 1.5 + 68.0
        let cardTestHost = UIView(frame: CGRect(x: 0, y: 0, width: cardWidth * 2 + 16, height: cardHeight))
        let shortCard = PosterCardCell(frame: CGRect(x: 0, y: 0, width: cardWidth, height: cardHeight))
        let longCard = PosterCardCell(frame: CGRect(x: cardWidth + 16, y: 0, width: cardWidth, height: cardHeight))
        cardTestHost.addSubview(shortCard)
        cardTestHost.addSubview(longCard)
        window.addSubview(cardTestHost)

        shortCard.configure(with: PosterCardModel(
            id: "v4_uniform_short",
            title: "沙丘",
            subtitle: "2024 · 科幻",
            badge: "4K",
            rating: "8.8"
        ))
        longCard.configure(with: PosterCardModel(
            id: "v4_uniform_long",
            title: "星际穿越：超长双行标题测试影片终极导演剪辑珍藏重制版",
            subtitle: "2024 · 科幻 · 4K HDR",
            badge: "杜比视界",
            rating: "9.4"
        ))
        cardTestHost.setNeedsLayout()
        cardTestHost.layoutIfNeeded()
        shortCard.setNeedsLayout()
        shortCard.layoutIfNeeded()
        longCard.setNeedsLayout()
        longCard.layoutIfNeeded()

        let shortPosterHeight = shortCard.zoomSourceView.bounds.height
        let longPosterHeight = longCard.zoomSourceView.bounds.height
        let expectedPosterHeight = cardWidth * 1.5
        XCTAssertLessThan(
            abs(shortPosterHeight - longPosterHeight),
            1.0,
            "1-line vs 2-line PosterCardCell poster heights must match within 1pt (short=\(shortPosterHeight), long=\(longPosterHeight))"
        )
        XCTAssertLessThan(
            abs(shortPosterHeight - expectedPosterHeight),
            1.5,
            "Short-title PosterCardCell poster height (\(shortPosterHeight)) must match width*1.5 (\(expectedPosterHeight))"
        )
        XCTAssertLessThan(
            abs(longPosterHeight - expectedPosterHeight),
            1.5,
            "Long-title PosterCardCell poster height (\(longPosterHeight)) must match width*1.5 (\(expectedPosterHeight))"
        )
        cardTestHost.removeFromSuperview()

        let homeCV = homeVC.collectionViewForTesting
        let maxHomeScrollY = max(0, homeCV.contentSize.height - homeCV.bounds.height)
        var livePosterCellsBySection: [Int: [PosterCardCell]] = [:]
        for probeY in stride(from: CGFloat(0), through: max(maxHomeScrollY, 1), by: 260) {
            homeCV.setContentOffset(CGPoint(x: 0, y: min(probeY, maxHomeScrollY)), animated: false)
            homeCV.layoutIfNeeded()
            var grouped: [Int: [PosterCardCell]] = [:]
            for cell in homeCV.visibleCells {
                guard let posterCell = cell as? PosterCardCell,
                      let indexPath = homeCV.indexPath(for: posterCell)
                else { continue }
                grouped[indexPath.section, default: []].append(posterCell)
            }
            if grouped.values.contains(where: { $0.count >= 2 }) {
                livePosterCellsBySection = grouped
                break
            }
        }
        for (sectionIndex, cells) in livePosterCellsBySection where cells.count >= 2 {
            let heights = cells.map { $0.zoomSourceView.bounds.height }
            if let minH = heights.min(), let maxH = heights.max() {
                XCTAssertLessThan(
                    maxH - minH,
                    1.0,
                    "Live Home section \(sectionIndex) PosterCardCell heights drifted: min=\(minH), max=\(maxH)"
                )
            }
            for cell in cells {
                let w = cell.zoomSourceView.bounds.width
                let h = cell.zoomSourceView.bounds.height
                XCTAssertLessThan(
                    abs(h - w * 1.5),
                    1.5,
                    "Live Home PosterCardCell poster must keep 2:3 aspect (w=\(w), h=\(h), expected=\(w * 1.5))"
                )
            }
        }
        homeVC.scrollToTop(animated: false)
        homeCV.layoutIfNeeded()

        // 4. AddResourceLibraryViewController Non-Fullscreen Sheet & Enlarged 64x64 Icons (Compact iPhone)
        if !isPad {
            AddResourceLibraryViewController.presentSheet(from: coordinator, store: AppStateStore.shared)
            await settle(seconds: 0.65)
            window.setNeedsLayout()
            window.layoutIfNeeded()

            let presentedSheet = try XCTUnwrap(
                coordinator.presentedViewController ?? host.presentedViewController,
                "AddResourceLibraryViewController.presentSheet must present a modal sheet"
            )
            let addVC = try XCTUnwrap(
                findDescendant(ofType: AddResourceLibraryViewController.self, in: presentedSheet),
                "Presented modal must host AddResourceLibraryViewController"
            )
            addVC.view.setNeedsLayout()
            addVC.view.layoutIfNeeded()

            XCTAssertEqual(
                presentedSheet.modalPresentationStyle,
                .pageSheet,
                "Compact AddResourceLibraryViewController must present as .pageSheet"
            )
            if #available(iOS 15.0, *), let sheet = presentedSheet.sheetPresentationController {
                XCTAssertGreaterThanOrEqual(
                    sheet.detents.count,
                    2,
                    "AddResourceLibrary sheet must provide partial + large detents"
                )
                XCTAssertNotEqual(
                    sheet.selectedDetentIdentifier,
                    .large,
                    "AddResourceLibrary sheet must open at partial detent instead of fullscreen .large"
                )
            }
            if !wantLandscape {
                let sheetFrame = presentedSheet.view.convert(presentedSheet.view.bounds, to: window)
                XCTAssertGreaterThan(sheetFrame.height, 200.0, "AddResourceLibrary sheet height collapsed")
                XCTAssertLessThan(
                    sheetFrame.height,
                    window.bounds.height * 0.85,
                    "AddResourceLibrary sheet must be non-fullscreen (< 85% window height), got \(sheetFrame.height)pt / \(window.bounds.height)pt"
                )
            }

            XCTAssertEqual(
                addVC.sectionTitlesForTesting,
                ["媒体服务器", "网络存储"],
                "AddResourceLibraryViewController must ONLY expose 媒体服务器 and 网络存储 (no 网盘 / 订阅与本地)"
            )
            let allAddTexts = findAllSubviews(ofType: UILabel.self, in: addVC.view)
                .compactMap(\.text)
                .joined(separator: " | ")
            for forbidden in ["个人网盘", "11 大网盘", "订阅与本地", "本地文件夹", "百度网盘", "夸克网盘"] {
                XCTAssertFalse(
                    allAddTexts.contains(forbidden),
                    "AddResourceLibraryViewController must not display removed item '\(forbidden)', got: \(allAddTexts)"
                )
            }
            let addCollection = try XCTUnwrap(findSubview(ofType: UICollectionView.self, in: addVC.view))
            XCTAssertEqual(addCollection.numberOfSections, 2)
            XCTAssertEqual(addCollection.numberOfItems(inSection: 0), 3, "媒体服务器 must contain Emby, Jellyfin, Plex")
            XCTAssertEqual(addCollection.numberOfItems(inSection: 1), 3, "网络存储 must contain WebDAV, SMB, AList")
            for visibleKey in ["emby", "jellyfin"] {
                let miniCard = try XCTUnwrap(
                    findView(accessibilityIdentifier: "marco.add_resource.card.\(visibleKey)", in: addVC.view),
                    "AddResourceLibraryViewController must mount visible top mini-card marco.add_resource.card.\(visibleKey)"
                )
                XCTAssertGreaterThanOrEqual(miniCard.bounds.width, 130.0, "Mini-card width must fill tactile card column")
                XCTAssertGreaterThanOrEqual(miniCard.bounds.height, 108.0, "Mini-card height must be >= 108pt (116pt spec)")
            }

            let squircles = findAllSubviews(ofType: MarcoGradientSquircleView.self, in: addVC.view)
            XCTAssertFalse(squircles.isEmpty, "AddResourceLibrary sheet must display visible MarcoGradientSquircleView emblems inside mini-cards")
            for sq in squircles {
                XCTAssertGreaterThanOrEqual(
                    sq.bounds.width,
                    44.0,
                    "AddResourceLibrary mini-card squircle width must be >= 44pt (48x48), got \(sq.bounds)"
                )
                XCTAssertGreaterThanOrEqual(
                    sq.bounds.height,
                    44.0,
                    "AddResourceLibrary mini-card squircle height must be >= 44pt (48x48), got \(sq.bounds)"
                )
            }

            presentedSheet.dismiss(animated: false)
            await settle(seconds: 0.3)
        }

        // 5. 3D Vertical Helix Center Card 0° Upright & Zero Legacy Edge Strips
        let homeNav = try XCTUnwrap(
            homeVC.navigationController,
            "HomeViewController must reside inside a UINavigationController"
        )
        let helixVC = StudioRibbonHelixViewController(
            initialPresetId: "marvel",
            initialVideos: SimulatorDemoFixtures.videos
        )
        homeNav.pushViewController(helixVC, animated: false)
        await settle(seconds: 0.45)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        helixVC.view.setNeedsLayout()
        helixVC.view.layoutIfNeeded()

        XCTAssertFalse(
            helixVC.hasLegacyEdgeStripLayersForTesting,
            "StudioRibbonHelixViewController V4 slabs must have zero legacy edge-strip layers"
        )
        XCTAssertEqual(
            helixVC.overrideUserInterfaceStyle,
            .dark,
            "StudioRibbonHelixViewController must enforce .dark cinema presentation"
        )
        for zoom in [CGFloat(0.18), CGFloat(0.95)] {
            helixVC.setZoomLevelForTesting(zoom)
            helixVC.view.layoutIfNeeded()
            let rot = helixVC.centerCardRotationForTesting
            XCTAssertLessThan(abs(rot.x), 0.001, "Center card rotateX must stay 0° at zoom=\(zoom), got \(rot.x)")
            XCTAssertLessThan(abs(rot.y), 0.001, "Center card rotateY must stay 0° at zoom=\(zoom), got \(rot.y)")
            XCTAssertLessThan(abs(rot.z), 0.001, "Center card rotateZ must stay 0° at zoom=\(zoom), got \(rot.z)")
            XCTAssertGreaterThanOrEqual(
                helixVC.centerCardElevationZForTesting,
                65.0,
                "Center card Z elevation must stay >= 65pt at zoom=\(zoom), got \(helixVC.centerCardElevationZForTesting)"
            )
        }
        homeNav.popViewController(animated: false)
        await settle(seconds: 0.25)

        // 6. CinemaPlayer HUD Real Resolution & Dolby Vision Badges Visible
        coordinator.presentDemoScreen("player")
        await settle(seconds: 0.85)
        let playerVC = try XCTUnwrap(
            findDescendant(ofType: CinemaPlayerViewController.self, in: host),
            "CinemaPlayerViewController missing after presentDemoScreen(\"player\")"
        )
        window.setNeedsLayout()
        window.layoutIfNeeded()
        playerVC.view.setNeedsLayout()
        playerVC.view.layoutIfNeeded()

        for badgeId in [
            "marco.player.spec_bar",
            "marco.player.resolution_badge",
            "marco.player.dolby_badge",
            "marco.player.strategy_badge",
        ] {
            let badgeView = try XCTUnwrap(
                findView(accessibilityIdentifier: badgeId, in: playerVC.view),
                "CinemaPlayerViewController missing HUD spec element: \(badgeId)"
            )
            XCTAssertFalse(badgeView.isHidden, "CinemaPlayer HUD element \(badgeId) must not be hidden in demoPreviewMode")
            XCTAssertGreaterThan(
                badgeView.bounds.width,
                20.0,
                "CinemaPlayer HUD element \(badgeId) width collapsed: \(badgeView.bounds)"
            )
            XCTAssertGreaterThanOrEqual(
                badgeView.bounds.height,
                16.0,
                "CinemaPlayer HUD element \(badgeId) height collapsed: \(badgeView.bounds)"
            )
        }
        playerVC.dismiss(animated: false)
        await settle(seconds: 0.3)

        // 2. iPhone Pro Max Landscape Stays in compactDock (Never SplitView)
        if !isPad {
            let proMaxCoordinator = RootNavigationCoordinator()
            let proMaxTraits = UITraitCollection(traitsFrom: [
                UITraitCollection(horizontalSizeClass: .regular),
                UITraitCollection(verticalSizeClass: .compact),
                UITraitCollection(userInterfaceIdiom: .phone),
            ])
            let proMaxBounds = CGRect(origin: .zero, size: CGSize(width: 932, height: 430))
            let proMaxHost = SimHostContainerViewController(
                embeddedController: proMaxCoordinator,
                targetOrientations: .landscapeRight,
                overrideTraits: proMaxTraits
            )
            window.rootViewController = proMaxHost
            window.frame = proMaxBounds
            window.bounds = proMaxBounds
            proMaxHost.view.frame = proMaxBounds
            window.makeKeyAndVisible()
            window.setNeedsLayout()
            window.layoutIfNeeded()
            await settle(seconds: 0.35)

            XCTAssertEqual(
                proMaxCoordinator.currentShellModeDescriptionForTesting,
                "compactDock",
                "iPhone Pro Max landscape (.regular horizontal + .compact vertical + .phone) must stay in compactDock shell"
            )
            XCTAssertNil(
                findDescendant(ofType: UISplitViewController.self, in: proMaxCoordinator),
                "iPhone Pro Max landscape must NEVER mount UISplitViewController"
            )
            XCTAssertNotNil(
                findDescendant(ofType: UITabBarController.self, in: proMaxCoordinator),
                "iPhone Pro Max landscape must mount UITabBarController + floating Dock"
            )
        }

        // 7. High-Res Poster Cache Bucket Isolation & URL Upgrades
        let thumbCacheKey = PosterImageLoader.cacheKeyForTesting(
            urlString: "https://cdn.marco.test/p.jpg",
            preferHighRes: false,
            maxPixelDimension: 360
        )
        let cardCacheKey = PosterImageLoader.cacheKeyForTesting(
            urlString: "https://cdn.marco.test/p.jpg",
            preferHighRes: false,
            maxPixelDimension: 1280
        )
        let heroUhdCacheKey = PosterImageLoader.cacheKeyForTesting(
            urlString: "https://cdn.marco.test/p.jpg",
            preferHighRes: true,
            maxPixelDimension: 2600
        )
        XCTAssertNotEqual(
            thumbCacheKey,
            heroUhdCacheKey,
            "Thumb (360px) and Hero UHD (2600px) cache keys must be strictly isolated"
        )
        XCTAssertNotEqual(thumbCacheKey, cardCacheKey, "Thumb and Card cache keys must be isolated")
        XCTAssertNotEqual(cardCacheKey, heroUhdCacheKey, "Card and Hero UHD cache keys must be isolated")

        let thumbBackfillKey = PosterImageLoader.backfillKeyForTesting(
            title: "星际穿越",
            year: "2014",
            preferHighRes: false,
            maxPixelDimension: 360
        )
        let cardBackfillKey = PosterImageLoader.backfillKeyForTesting(
            title: "星际穿越",
            year: "2014",
            preferHighRes: false,
            maxPixelDimension: 1280
        )
        let heroUhdBackfillKey = PosterImageLoader.backfillKeyForTesting(
            title: "星际穿越",
            year: "2014",
            preferHighRes: true,
            maxPixelDimension: 2600
        )
        XCTAssertFalse(thumbBackfillKey.isEmpty)
        XCTAssertFalse(cardBackfillKey.isEmpty)
        XCTAssertFalse(heroUhdBackfillKey.isEmpty)
        XCTAssertEqual(
            Set([thumbBackfillKey, cardBackfillKey, heroUhdBackfillKey]).count,
            3,
            "backfillKeyForTesting must strictly isolate thumb / card / heroUhd buckets"
        )

        let doubanHiResAttempts = PosterImageLoader.buildFetchAttempts(
            rawUrlString: "https://img1.doubanio.com/view/photo/s_ratio_poster/public/p2886.jpg",
            preferHighRes: true
        )
        XCTAssertTrue(
            doubanHiResAttempts.first?.url.absoluteString.contains("/view/photo/l_ratio_poster/public/") == true,
            "V8 Douban high-res primary attempt must upgrade directly to zero-403 /view/photo/l_ratio_poster/public/ (got \(doubanHiResAttempts.first?.url.absoluteString ?? "nil"))"
        )
        XCTAssertTrue(
            doubanHiResAttempts.contains(where: { $0.url.absoluteString.contains("/m_ratio_poster/") }),
            "V8 Douban high-res attempts must include /m_ratio_poster/ secondary fallback"
        )
        XCTAssertTrue(
            doubanHiResAttempts.allSatisfy {
                !$0.url.absoluteString.contains("/view/photo/l/public/")
                    && !$0.url.absoluteString.contains("/view/photo/raw/public/")
            },
            "V8 Douban high-res attempts must NOT perform 403-prone /view/photo/l/public/ or /raw/ retries"
        )

        let tmdbHiResAttempts = PosterImageLoader.buildFetchAttempts(
            rawUrlString: "https://image.tmdb.org/t/p/w500/abc.jpg",
            preferHighRes: true
        )
        XCTAssertTrue(
            tmdbHiResAttempts.first?.url.absoluteString.contains("/t/p/w1280/") == true,
            "V7 TMDB high-res primary attempt must upgrade to bounded /t/p/w1280/ (got \(tmdbHiResAttempts.first?.url.absoluteString ?? "nil"))"
        )
        XCTAssertTrue(
            tmdbHiResAttempts.contains(where: { $0.url.absoluteString.contains("/t/p/w780/") }),
            "V7 TMDB high-res attempts must include /t/p/w780/ fallback"
        )
        XCTAssertTrue(
            tmdbHiResAttempts.allSatisfy { !$0.url.absoluteString.contains("/t/p/original/") },
            "V7 TMDB high-res attempts must NEVER request unbounded /t/p/original/"
        )

        // 8. AppearanceSettingsViewController Zero Ambient Glow Residual
        let appearanceVC = AppearanceSettingsViewController(store: AppStateStore.shared)
        appearanceVC.loadViewIfNeeded()
        let appearanceSectionCount = appearanceVC.numberOfSections(in: appearanceVC.tableView)
        XCTAssertGreaterThan(appearanceSectionCount, 0, "AppearanceSettingsViewController must expose appearance sections")
        for section in 0..<appearanceSectionCount {
            let header = appearanceVC.tableView(appearanceVC.tableView, titleForHeaderInSection: section) ?? ""
            XCTAssertFalse(
                header.contains("环境光晕") || header.localizedCaseInsensitiveContains("Ambient"),
                "AppearanceSettingsViewController section \(section) must not retain removed Ambient Glow header: \(header)"
            )
        }
    }

    // MARK: - Sim Test 8: V5 Architecture (Brand Lockups, Split Detail, 3-Key Player + Portrait Mode, Poker Deck Helix, Multi-Touch Curated & Dynamic Island)

    func testSim08_V5ArchitectureBrandSplitDetailGalleryCuratedPlayerAndDynamicIsland() async throws {
        let (prefix, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevToolbarItems = AppStateStore.shared.storage.preferences().iosPlayerToolbarItems
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.storage.updatePreferences { prefs in
                prefs.iosPlayerToolbarItems = prevToolbarItems
            }
            NotificationCenter.default.post(name: .marcoStateDidChange, object: nil)
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        AppStateStore.shared.reloadConfig()

        let coordinator = RootNavigationCoordinator()
        let host = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        MarcoThemeManager.shared.apply(to: window)

        // A. Home Brand Asset Pack + Top-Right 多仓 / 源管理 / 配置 Safe Area + Giant Hero + Single Compact 播放 Button
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.8)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let homeVC = try XCTUnwrap(
            findDescendant(ofType: HomeViewController.self, in: coordinator),
            "HomeViewController missing after presentDemoScreen(\"home\")"
        )
        homeVC.view.setNeedsLayout()
        homeVC.view.layoutIfNeeded()

        var resolvedBrandHeader: MarcoBrandHeaderView?
        if let homeBrand = findSubview(ofType: MarcoBrandHeaderView.self, in: homeVC.view),
           !homeBrand.isHidden
        {
            resolvedBrandHeader = homeBrand
        } else {
            resolvedBrandHeader = findSubview(ofType: MarcoBrandHeaderView.self, in: coordinator.view)
        }
        let activeBrandHeader = try XCTUnwrap(
            resolvedBrandHeader,
            "MarcoBrandHeaderView missing on Home"
        )
        assertBrandHeaderIsStaticNonButton(activeBrandHeader, context: isPad ? "V5 iPad Home" : "V5 iPhone Home")
        XCTAssertTrue(
            activeBrandHeader.usesOfficialBrandLockupForTesting,
            "MarcoBrandHeaderView must render the official horizontal brand lockup asset"
        )
        XCTAssertEqual(
            activeBrandHeader.activeBrandAssetNameForTesting,
            "BrandHorizontalDark",
            "Dark mode MarcoBrandHeaderView must use BrandHorizontalDark"
        )
        XCTAssertGreaterThan(
            activeBrandHeader.brandLockupImageSizeForTesting.width,
            80.0,
            "Official horizontal brand lockup width too small: \(activeBrandHeader.brandLockupImageSizeForTesting)"
        )

        // Verify light mode polarity switches cleanly to BrandHorizontalLight
        let lightBrandProbe = MarcoBrandHeaderView(frame: CGRect(x: 0, y: 0, width: 180, height: 44))
        lightBrandProbe.forceLightInk = false
        lightBrandProbe.overrideUserInterfaceStyle = .light
        window.addSubview(lightBrandProbe)
        lightBrandProbe.setNeedsLayout()
        lightBrandProbe.layoutIfNeeded()
        lightBrandProbe.refreshState()
        assertBrandHeaderIsStaticNonButton(lightBrandProbe, context: "V5 Light BrandHeader Probe")
        XCTAssertTrue(
            lightBrandProbe.usesOfficialBrandLockupForTesting,
            "Light mode MarcoBrandHeaderView must render the official horizontal brand lockup"
        )
        XCTAssertEqual(
            lightBrandProbe.activeBrandAssetNameForTesting,
            "BrandHorizontalLight",
            "Light mode MarcoBrandHeaderView (forceLightInk=false, .light) must use BrandHorizontalLight"
        )
        lightBrandProbe.removeFromSuperview()

        XCTAssertEqual(
            homeVC.topRightPillTitlesForTesting,
            ["多仓", "源管理", "配置"],
            "Home top-right pills must strictly display [多仓, 源管理, 配置]"
        )

        let homeSafeInWindow = homeVC.view.convert(homeVC.view.safeAreaLayoutGuide.layoutFrame, to: window)
        for pillId in ["marco.home.pill.depot", "marco.home.pill.site", "marco.home.pill.config"] {
            let pill = try XCTUnwrap(
                findView(accessibilityIdentifier: pillId, in: homeVC.view),
                "Missing V5 Home header pill: \(pillId)"
            )
            XCTAssertFalse(pill.isHidden, "V5 Home pill \(pillId) must be visible")
            XCTAssertGreaterThan(pill.alpha, 0.01, "V5 Home pill \(pillId) alpha must be > 0.01")
            let pillFrame = pill.convert(pill.bounds, to: window)
            XCTAssertGreaterThan(pillFrame.width, 20.0, "V5 Home pill \(pillId) width collapsed: \(pillFrame)")
            XCTAssertGreaterThanOrEqual(
                pillFrame.minX,
                homeSafeInWindow.minX - 0.5,
                "V5 Home pill \(pillId) overflows leading safeAreaLayoutGuide (pill=\(pillFrame), safe=\(homeSafeInWindow))"
            )
            XCTAssertLessThanOrEqual(
                pillFrame.maxX,
                homeSafeInWindow.maxX + 0.5,
                "V5 Home pill \(pillId) overflows trailing safeAreaLayoutGuide (pill=\(pillFrame), safe=\(homeSafeInWindow))"
            )
        }

        XCTAssertFalse(
            homeVC.heroHasDetailButtonForTesting,
            "V7 Home Hero must NOT expose a secondary 详情 button"
        )
        XCTAssertNil(
            homeVC.heroPlayButtonTitleForTesting,
            "V7 Home Hero must remove playButton CTA"
        )
        XCTAssertNil(
            findView(accessibilityIdentifier: "marco.home.hero.play_button", in: homeVC.view),
            "V7 Home Hero must NOT mount marco.home.hero.play_button"
        )

        let heroCell = try XCTUnwrap(
            homeVC.collectionViewForTesting.visibleCells.first(where: { cell in
                findView(accessibilityIdentifier: "marco.cinema.depth_title", in: cell) != nil
            }),
            "Visible Home Hero cell containing marco.cinema.depth_title missing"
        )
        let heroButtons = findAllSubviews(ofType: UIButton.self, in: heroCell)
        if isPad {
            XCTAssertTrue(
                homeVC.isPadSpatialHeroActiveForTesting,
                "iPad Home Hero must activate spatial Apple TV+ editorial stage"
            )
            let padPlayBtn = try XCTUnwrap(
                homeVC.padHeroPlayButtonForTesting,
                "iPad spatial Home Hero must expose inline Play CTA (marco.home.pad_hero.play_cta)"
            )
            let padFavBtn = try XCTUnwrap(
                homeVC.padHeroFavoriteButtonForTesting,
                "iPad spatial Home Hero must expose inline Favorite CTA (marco.home.pad_hero.favorite_cta)"
            )
            XCTAssertEqual(padPlayBtn.accessibilityIdentifier, "marco.home.pad_hero.play_cta")
            XCTAssertEqual(padFavBtn.accessibilityIdentifier, "marco.home.pad_hero.favorite_cta")
            XCTAssertFalse(padPlayBtn.isHidden, "iPad inline Play CTA must be visible")
            XCTAssertFalse(padFavBtn.isHidden, "iPad inline Favorite CTA must be visible")
        } else {
            XCTAssertTrue(
                heroButtons.isEmpty,
                "iPhone Home Hero cell must contain ZERO UIButton subviews (neither 播放 nor 详情)"
            )
        }

        // Verify Home Hero Frameless Tri-Rating Brand Emblems (豆瓣 / TMDB / 烂番茄) & Taxonomy Metadata (剧集类别 / 国家地区 / 剧集类型)
        let expectedHeroBadges: [(id: String, expectedToken: String, mustBeFrameless: Bool)] = [
            ("marco.home.hero.rating.douban", "9.1", true),
            ("marco.home.hero.rating.tmdb", "8.7", true),
            ("marco.home.hero.rating.rt", "95%", true),
            ("marco.home.hero.taxonomy.category", "剧集", false),
            ("marco.home.hero.taxonomy.area", "国际合拍", true),
            ("marco.home.hero.taxonomy.genre", "科幻", true),
        ]
        heroCell.layoutIfNeeded()
        for entry in expectedHeroBadges {
            let badgeView = try XCTUnwrap(
                findView(accessibilityIdentifier: entry.id, in: heroCell),
                "Home Hero missing expected badge \(entry.id)"
            )
            XCTAssertFalse(badgeView.isHidden, "Home Hero badge \(entry.id) must be visible")
            XCTAssertTrue(
                badgeView.accessibilityLabel?.contains(entry.expectedToken) == true,
                "Home Hero badge \(entry.id) accessibilityLabel (\(badgeView.accessibilityLabel ?? "nil")) must contain \(entry.expectedToken)"
            )
            if entry.mustBeFrameless {
                XCTAssertEqual(
                    badgeView.layer.borderWidth,
                    0.0,
                    accuracy: 0.01,
                    "Home Hero frameless badge \(entry.id) must have zero border box"
                )
                let bgAlpha = badgeView.backgroundColor?.cgColor.alpha ?? 0.0
                XCTAssertEqual(
                    bgAlpha,
                    0.0,
                    accuracy: 0.01,
                    "Home Hero frameless badge \(entry.id) must have transparent background (no filled box)"
                )
            }
            let badgeFrameInCell = badgeView.convert(badgeView.bounds, to: heroCell.contentView)
            XCTAssertGreaterThan(badgeFrameInCell.width, 24.0, "Home Hero badge \(entry.id) width collapsed: \(badgeFrameInCell)")
            XCTAssertGreaterThan(badgeFrameInCell.height, 16.0, "Home Hero badge \(entry.id) height collapsed: \(badgeFrameInCell)")
            XCTAssertGreaterThanOrEqual(
                badgeFrameInCell.minX,
                -1.0,
                "Home Hero badge \(entry.id) clips leading edge: \(badgeFrameInCell)"
            )
            XCTAssertLessThanOrEqual(
                badgeFrameInCell.maxX,
                heroCell.contentView.bounds.width + 1.0,
                "Home Hero badge \(entry.id) overflows trailing edge (\(badgeFrameInCell) vs width \(heroCell.contentView.bounds.width))"
            )
        }

        let heroHeight = homeVC.heroHeightForTesting
        if !isPad && !wantLandscape {
            XCTAssertGreaterThanOrEqual(
                heroHeight,
                window.bounds.height * 0.72,
                "iPhone portrait V5 Giant Hero height (\(heroHeight)) must be >= 72% of window height (\(window.bounds.height))"
            )
        } else if isPad && wantLandscape {
            XCTAssertGreaterThanOrEqual(
                heroHeight,
                window.bounds.height * 0.65,
                "iPad landscape spatial Hero height (\(heroHeight)) must be >= 65% of window height (\(window.bounds.height))"
            )
        } else if isPad && !wantLandscape {
            XCTAssertGreaterThanOrEqual(
                heroHeight,
                min(420.0, window.bounds.height * 0.44),
                "iPad portrait restrained 50% Hero height (\(heroHeight)) unexpectedly small"
            )
            XCTAssertLessThanOrEqual(
                heroHeight,
                window.bounds.height * 0.62,
                "iPad portrait restrained 50% Hero height (\(heroHeight)) must stay restrained <= 62% of screen height"
            )
        }

        // B. V6 Two-Stage Detail: Stage 1 (Full-Bleed Immersive Poster) -> Stage 2 (Split Mini-Player without Play CTA)
        coordinator.presentDemoScreen("detail")
        await settle(seconds: 0.8)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let detailVC = try XCTUnwrap(
            findDescendant(ofType: VideoDetailViewController.self, in: coordinator),
            "Stage 1 VideoDetailViewController missing after presentDemoScreen(\"detail\")"
        )
        detailVC.view.setNeedsLayout()
        detailVC.view.layoutIfNeeded()

        let primaryPlayTitle = detailVC.primaryPlayButtonTitleForTesting
        XCTAssertTrue(
            primaryPlayTitle == "播放" || primaryPlayTitle == "继续播放",
            "Stage 1 Detail primary play CTA must strictly be 播放 or 继续播放, got '\(primaryPlayTitle)'"
        )
        XCTAssertFalse(primaryPlayTitle.contains("第"))
        XCTAssertFalse(primaryPlayTitle.lowercased().contains(".mkv"))

        let matchedFileName = detailVC.matchedFileNameTextForTesting
        XCTAssertFalse(matchedFileName.isEmpty, "Detail matched original filename label must be non-empty")
        XCTAssertTrue(
            matchedFileName.contains("Stellar.Horizon"),
            "Detail matched filename must prioritize episode.originalFileName ('Stellar.Horizon'), got '\(matchedFileName)'"
        )

        let headerDownloadButton = detailVC.headerDownloadButtonForTesting
        let headerFavoriteButton = detailVC.headerFavoriteButtonForTesting
        XCTAssertFalse(headerDownloadButton.isHidden, "Stage 1 download button must be visible")
        XCTAssertGreaterThan(headerDownloadButton.bounds.width, 20.0)
        XCTAssertFalse(headerFavoriteButton.isHidden, "Stage 1 favorite button must be visible")
        XCTAssertGreaterThan(headerFavoriteButton.bounds.width, 20.0)

        let stage1Sections = detailVC.orderedSectionMinYsForTesting
        XCTAssertEqual(
            stage1Sections.map(\.id),
            ["cast", "route", "episodes"],
            "Stage 1 Detail lower sections must follow V6 order [cast, route, episodes]"
        )

        // Transition Stage 1 -> Stage 2 SplitMiniPlayerViewController
        detailVC.enterStage2MiniPlayer(episodeIndex: 0, startPositionMs: 0, animated: false)
        await settle(seconds: 0.75)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let splitVC = try XCTUnwrap(
            findDescendant(ofType: SplitMiniPlayerViewController.self, in: coordinator),
            "Stage 2 SplitMiniPlayerViewController missing after enterStage2MiniPlayer"
        )
        splitVC.view.setNeedsLayout()
        splitVC.view.layoutIfNeeded()

        let compactFavorite = splitVC.headerFavoriteButtonForTesting
        XCTAssertGreaterThan(compactFavorite.bounds.height, 0)
        XCTAssertEqual(compactFavorite.layer.cornerRadius, compactFavorite.bounds.height * 0.5, accuracy: 0.5)
        XCTAssertTrue(compactFavorite.clipsToBounds)
        let miniStage = splitVC.miniPlayerStageViewForTesting
        let lowerContainer = splitVC.lowerDetailContainerForTesting
        XCTAssertFalse(miniStage.isHidden, "Stage 2 upper mini-player stage must be visible")
        XCTAssertGreaterThan(miniStage.alpha, 0.01)
        let miniFrame = miniStage.convert(miniStage.bounds, to: splitVC.view)
        let lowerFrame = lowerContainer.convert(lowerContainer.bounds, to: splitVC.view)
        XCTAssertGreaterThanOrEqual(miniFrame.height, 130.0, "Stage 2 upper mini-player height too small: \(miniFrame)")
        XCTAssertGreaterThan(miniFrame.width, 200.0)
        XCTAssertGreaterThanOrEqual(lowerFrame.minY, miniFrame.maxY - 2.0)
        XCTAssertFalse(
            splitVC.hasPrimaryPlayButtonForTesting,
            "Stage 2 SplitMiniPlayerViewController lower pane must contain ZERO 播放/继续播放 primary button"
        )
        XCTAssertEqual(
            splitVC.orderedSectionMinYsForTesting.map(\.id),
            ["route", "episodes", "cast"],
            "Stage 2 lower pane must present unified route card -> direct episodes -> cast"
        )

        try await captureWindow(window, filename: "\(prefix)_16_v5_split_detail.png", settleSeconds: 0.35)

        // C. Landscape Fullscreen Player (Strictly 3 Top-Right Keys for VOD) + Customizable Toolbar Sync + Portrait Cinema + Seamless Return to Stage 2
        let originalSessionId = splitVC.sharedPlaybackSessionIdentifierForTesting
        splitVC.openFullscreenPlayer(mode: .landscapeCinema)
        await settle(seconds: 0.65)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let presentedPlayer = findDescendant(ofType: CinemaPlayerViewController.self, in: coordinator)
            ?? findDescendant(ofType: CinemaPlayerViewController.self, in: host)
        let playerVC = try XCTUnwrap(
            presentedPlayer,
            "CinemaPlayerViewController was not presented after splitVC.openFullscreenPlayer(mode: .landscapeCinema)"
        )
        playerVC.view.setNeedsLayout()
        playerVC.view.layoutIfNeeded()

        XCTAssertEqual(
            playerVC.topRightActionIdentifiersForTesting,
            ["marco.player.top.download", "marco.player.top.favorite", "marco.player.top.cast"],
            "VOD fullscreen player top-right capsule must expose download / favorite / cast"
        )
        XCTAssertEqual(
            playerVC.sharedPlaybackSessionIdentifierForTesting,
            originalSessionId,
            "Fullscreen player must inherit exact MarcoSharedPlaybackSession instance from Stage 2 (zero reload)"
        )
        if !isPad {
            XCTAssertEqual(
                playerVC.preferredOrientationMask,
                .landscape,
                "iPhone landscape fullscreen player must strictly lock preferredOrientationMask == .landscape"
            )
        }

        // Verify live customizable bottom toolbar preference sync
        let reorderedToolbar = ["speed", "episodes", "engine", "lines", "more"]
        AppStateStore.shared.storage.updatePreferences { prefs in
            prefs.iosPlayerToolbarItems = reorderedToolbar
        }
        NotificationCenter.default.post(name: .marcoStateDidChange, object: nil)
        await settle(seconds: 0.25)
        XCTAssertEqual(
            playerVC.renderedToolbarItemIdsForTesting,
            reorderedToolbar,
            "CinemaPlayerViewController bottom toolbar must live-sync when PlaybackPreferences.iosPlayerToolbarItems changes"
        )
        AppStateStore.shared.storage.updatePreferences { prefs in
            prefs.iosPlayerToolbarItems = prevToolbarItems
        }
        NotificationCenter.default.post(name: .marcoStateDidChange, object: nil)
        await settle(seconds: 0.15)

        // Switch to Native Portrait Cinema Mode
        playerVC.setPresentationMode(.portraitCinema, animated: false)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        playerVC.view.setNeedsLayout()
        playerVC.view.layoutIfNeeded()
        await settle(seconds: 0.35)

        XCTAssertTrue(playerVC.isPortraitCinemaModeForTesting)
        if !isPad {
            XCTAssertEqual(
                playerVC.preferredOrientationMask,
                .portrait,
                "iPhone portrait cinema player must strictly lock preferredOrientationMask == .portrait"
            )
        }
        let portraitStageFrame = playerVC.portraitVideoStageFrameForTesting
        XCTAssertGreaterThan(portraitStageFrame.width, 180.0)
        XCTAssertGreaterThan(portraitStageFrame.height, 100.0)
        let portraitToLandscapeBtn = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.player.portrait_to_landscape_button", in: playerVC.view)
        )
        XCTAssertFalse(portraitToLandscapeBtn.isHidden)

        try await captureWindow(window, filename: "\(prefix)_17_v5_portrait_player.png", settleSeconds: 0.35)

        // Tap Back -> dismiss cleanly & seamlessly return playback to Stage 2 SplitMiniPlayerViewController
        playerVC.triggerBackButtonForTesting()
        await settle(seconds: 0.5)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let remainingPlayer = findDescendant(ofType: CinemaPlayerViewController.self, in: coordinator)
            ?? findDescendant(ofType: CinemaPlayerViewController.self, in: host)
        XCTAssertNil(remainingPlayer)
        let returnedSplitVC = try XCTUnwrap(
            findDescendant(ofType: SplitMiniPlayerViewController.self, in: coordinator),
            "Stage 2 SplitMiniPlayerViewController must remain visible after fullscreen player dismissal"
        )
        XCTAssertTrue(returnedSplitVC === splitVC)
        XCTAssertNotNil(returnedSplitVC.view.window)
        XCTAssertEqual(returnedSplitVC.sharedPlaybackSessionIdentifierForTesting, originalSessionId)
        XCTAssertTrue(returnedSplitVC.isMiniPlayerStageAttachedForTesting)

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.3)

        if wantLandscape && !isPad {
            if #available(iOS 16.0, *) {
                host.setNeedsUpdateOfSupportedInterfaceOrientations()
                scene.requestGeometryUpdate(.iOS(interfaceOrientations: .landscapeRight)) { _ in }
                await settle(seconds: 0.35)
            }
            let screenBounds = window.screen.bounds
            let targetSize = CGSize(
                width: max(screenBounds.width, screenBounds.height),
                height: min(screenBounds.width, screenBounds.height)
            )
            if window.bounds.width < window.bounds.height {
                window.frame = CGRect(origin: .zero, size: targetSize)
                window.bounds = CGRect(origin: .zero, size: targetSize)
            }
            host.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }

        // D. Studio 3D Ribbon Helix Gallery (No Hint Pill + Large Bold Title + Top-Right StudioLensDialSwitcherView)
        coordinator.pushStudioRibbonHelix(
            initialPresetId: "marvel",
            initialVideos: SimulatorDemoFixtures.videos,
            animated: false
        )
        await settle(seconds: 0.6)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let helixVC = try XCTUnwrap(
            findDescendant(ofType: StudioRibbonHelixViewController.self, in: coordinator),
            "StudioRibbonHelixViewController missing after pushStudioRibbonHelix"
        )
        helixVC.view.setNeedsLayout()
        helixVC.view.layoutIfNeeded()

        XCTAssertFalse(helixVC.hasHintPillForTesting)
        let helixLabels = findAllSubviews(ofType: UILabel.self, in: helixVC.view)
        XCTAssertTrue(helixLabels.filter { ($0.text ?? "").contains("双指捏合缩放 · 上下滑动旋展") }.isEmpty)
        XCTAssertGreaterThanOrEqual(helixVC.focusTitleFontSizeForTesting, 32.0)
        XCTAssertGreaterThanOrEqual(helixVC.focusTitleZPositionForTesting, 200.0)

        let lensDial = helixVC.lensDialSwitcherViewForTesting
        lensDial.setNeedsLayout()
        lensDial.layoutIfNeeded()
        XCTAssertFalse(lensDial.isHidden, "Top-right StudioLensDialSwitcherView must be visible")
        XCTAssertGreaterThan(lensDial.alpha, 0.01)
        let dialFrame = lensDial.convert(lensDial.bounds, to: helixVC.view)
        let helixSafeFrame = helixVC.view.safeAreaLayoutGuide.layoutFrame
        XCTAssertGreaterThanOrEqual(dialFrame.width, 160.0, "Lens dial width too small: \(dialFrame)")
        XCTAssertEqual(dialFrame.height, 38.0, accuracy: 2.0, "Lens dial height must be ~38pt: \(dialFrame)")
        XCTAssertGreaterThanOrEqual(dialFrame.minX, helixSafeFrame.minX + 44.0, "Lens dial overlapped back button: \(dialFrame) vs safe=\(helixSafeFrame)")
        XCTAssertGreaterThanOrEqual(dialFrame.midX, helixSafeFrame.midX - 10.0, "Lens dial must sit on top-right half: \(dialFrame) vs safe=\(helixSafeFrame)")
        XCTAssertLessThanOrEqual(dialFrame.maxX, helixSafeFrame.maxX + 2.0, "Lens dial overflowed right safe area: \(dialFrame) vs safe=\(helixSafeFrame)")
        for studioId in ["disney", "marvel", "dc"] {
            let studioLabel = try XCTUnwrap(
                findView(accessibilityIdentifier: "marco.studio.lens_dial.\(studioId)", in: lensDial),
                "Missing StudioLensDialSwitcherView optical label for \(studioId)"
            )
            XCTAssertGreaterThanOrEqual(studioLabel.bounds.width, 30.0, "Optical label '\(studioId)' collapsed: \(studioLabel.bounds)")
            XCTAssertGreaterThanOrEqual(studioLabel.bounds.height, 12.0, "Optical label '\(studioId)' height collapsed: \(studioLabel.bounds)")
            XCTAssertGreaterThan(studioLabel.alpha, 0.3, "Optical label '\(studioId)' invisible")
        }

        helixVC.selectStudioViaDialForTesting("disney")
        helixVC.view.layoutIfNeeded()
        await settle(seconds: 0.2)
        XCTAssertEqual(helixVC.activePresetId, "disney", "Lens dial switch must update active studio to disney")

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.3)

        // E. Curated Discovery 5 Bespoke Spatial Stages (Zero Plain Grid Fallback + Multi-Touch Gestures)
        coordinator.pushCuratedPosterWall(initialPresetId: "weekly_trending", animated: false)
        await settle(seconds: 0.55)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let curatedVC = try XCTUnwrap(
            findDescendant(ofType: CuratedPosterWallViewController.self, in: coordinator),
            "CuratedPosterWallViewController missing after pushCuratedPosterWall"
        )
        curatedVC.view.setNeedsLayout()
        curatedVC.view.layoutIfNeeded()

        XCTAssertFalse(curatedVC.has3DHelixEntryForTesting)
        XCTAssertFalse(curatedVC.hasPlainGridFallbackForTesting)
        XCTAssertNil(findView(accessibilityIdentifier: "marco.curated.helix_entry", in: curatedVC.view))

        let multiTouchGestures = curatedVC.registeredMultiTouchGesturesForTesting
        XCTAssertTrue(multiTouchGestures.contains(where: { $0 is UIPinchGestureRecognizer }))

        let expectedStages: [(id: String, stage: String)] = [
            ("weekly_trending", "imax_arc"),
            ("cn_hot", "hardcover_deck"),
            ("douban_top", "gold_chronicle"),
            ("rotten_tomatoes", "rotten_lightbox"),
            ("cn_variety", "variety_turntable"),
        ]
        for pair in expectedStages {
            curatedVC.switchPresetForTesting(pair.id)
            curatedVC.view.layoutIfNeeded()
            XCTAssertEqual(
                curatedVC.activeSpatialStageIdentifierForTesting,
                pair.stage,
                "Topic \(pair.id) must mount dedicated V6 spatial stage \(pair.stage)"
            )
            let stateBefore = curatedVC.activeTopicInteractiveStateForTesting
            XCTAssertTrue(stateBefore.hasPrefix(pair.id))
            // V25 Item 5: iPhone & iPad enter every Curated Discovery gallery stage at minimum card state
            switch pair.id {
            case "weekly_trending":
                XCTAssertTrue(
                    stateBefore.contains("zoom=0.00"),
                    "V25 weekly_trending must start at zoom=0.00 (got \(stateBefore))"
                )
            case "cn_hot":
                XCTAssertTrue(
                    stateBefore.contains("spread=0.00"),
                    "V25 cn_hot must start at spread=0.00 (got \(stateBefore))"
                )
            case "douban_top":
                XCTAssertTrue(
                    stateBefore.contains("mode=stepped_chronicle"),
                    "V25 douban_top must start in non-expanded stepped_chronicle mode (got \(stateBefore))"
                )
            case "rotten_tomatoes":
                XCTAssertTrue(
                    stateBefore.contains("mode=lightbox|"),
                    "V25 rotten_tomatoes must start in non-zoomed lightbox mode (got \(stateBefore))"
                )
            case "cn_variety":
                XCTAssertTrue(
                    stateBefore.contains("zoom=0.85"),
                    "V25 cn_variety must start at spotlight zoom=0.85 (got \(stateBefore))"
                )
            default:
                break
            }

            curatedVC.applyTwoFingerPinchForTesting(scale: 1.45)
            curatedVC.view.layoutIfNeeded()
            let stateAfterPinch = curatedVC.activeTopicInteractiveStateForTesting
            XCTAssertNotEqual(stateAfterPinch, stateBefore)

            curatedVC.triggerThreeFingerCreativeGestureForTesting()
            curatedVC.view.layoutIfNeeded()
            let stateAfterThreeFinger = curatedVC.activeTopicInteractiveStateForTesting
            XCTAssertNotEqual(stateAfterThreeFinger, stateAfterPinch)
        }

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.3)

        // F. Favorite Capsule V6 Unified OLED Dynamic Island Coordinates (minY == 11.0, 356x96 on DI devices)
        let islandCapsuleRect = DynamicIslandDockingMath.favoriteExpandedCapsuleRect(
            windowWidth: 393.0,
            safeAreaTop: 59.0
        )
        XCTAssertEqual(islandCapsuleRect.minY, 11.0, accuracy: 0.001, "V6 OLED Dynamic Island capsule must lock minY == 11.0pt")
        XCTAssertEqual(islandCapsuleRect.width, 356.0, accuracy: 0.001)
        XCTAssertEqual(islandCapsuleRect.height, 96.0, accuracy: 0.001)

        let capsuleFrame = FavoritePostcardFlightOverlay.resolvedExpandedCapsuleFrame(in: window)
        XCTAssertGreaterThanOrEqual(capsuleFrame.width, 200.0)
        XCTAssertGreaterThanOrEqual(capsuleFrame.height, 58.0)
    }

    // MARK: - Sim Test 9: V6 End-to-End (Enlarged Brand Logo, Route Card, Live Dual-Column + Mini-Stage Zero Fav/DL, Mine Center + Real Media Library, 5-Group Settings + Double-Tap & AI 精译字幕)

    func testSim09_V6MasterOverhaulLogoRouteCardLiveMineSettingsAndAiSubtitles() async throws {
        let (prefix, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevProfile = AppStateStore.shared.storage.userProfile()
        let prevPrefs = AppStateStore.shared.storage.preferences()
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.storage.updateUserProfile { p in p = prevProfile }
            AppStateStore.shared.storage.updatePreferences { p in p = prevPrefs }
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        AppStateStore.shared.reloadConfig()

        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        // 1. Enlarged Top-Left Brand Logo & Wordmark
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.65)
        window.layoutIfNeeded()
        var visibleBrandHeader: MarcoBrandHeaderView?
        if let homeVC = findDescendant(ofType: HomeViewController.self, in: coordinator),
           let homeBrand = findSubview(ofType: MarcoBrandHeaderView.self, in: homeVC.view),
           !homeBrand.isHidden
        {
            visibleBrandHeader = homeBrand
        } else {
            visibleBrandHeader = findSubview(ofType: MarcoBrandHeaderView.self, in: coordinator.view)
        }
        if let brandHeader = visibleBrandHeader {
            XCTAssertGreaterThanOrEqual(
                brandHeader.renderedLockupHeightForTesting,
                35.0,
                "Enlarged top-left brand lockup height must be >= 35pt (got \(brandHeader.renderedLockupHeightForTesting))"
            )
        }

        // 2. Stage 2 Unified PlaybackRouteControlCardView (52pt collapsed -> expand -> collapse)
        coordinator.presentDemoScreen("stage2")
        await settle(seconds: 0.65)
        window.layoutIfNeeded()
        let stage2 = try XCTUnwrap(findDescendant(ofType: SplitMiniPlayerViewController.self, in: coordinator))
        let routeCard = stage2.routeControlCardForTesting
        XCTAssertEqual(routeCard.collapsedBarHeightForTesting, 52.0, accuracy: 0.5)
        XCTAssertFalse(routeCard.isExpandedForTesting)
        routeCard.toggleSegmentForTesting(.line)
        stage2.view.layoutIfNeeded()
        XCTAssertTrue(routeCard.isExpandedForTesting)
        XCTAssertEqual(routeCard.activeExpandedSegmentForTesting, .line)
        routeCard.selectLineForTesting(at: 0)
        stage2.view.layoutIfNeeded()
        XCTAssertFalse(routeCard.isExpandedForTesting, "Selecting a line must auto-collapse PlaybackRouteControlCardView")

        // 3. CinemaPlayerViewController: 3-Zone Double-Tap & AI 精译字幕 Menu
        stage2.openFullscreenPlayer(mode: .landscapeCinema)
        await settle(seconds: 0.55)
        let vodPlayer = try XCTUnwrap(findDescendant(ofType: CinemaPlayerViewController.self, in: window.rootViewController ?? coordinator))
        XCTAssertTrue(
            vodPlayer.subtitleMenuTitlesForTesting.contains(where: { $0.contains("精译字幕") }),
            "VOD player subtitle menu must expose 'AI 实时精译字幕' / 'AI 精译字幕' submenu"
        )
        let sampleSrt = "1\n00:00:01,000 --> 00:00:10,000\nHold the line!"
        vodPlayer.applyAiRefinedSubtitlesForTesting(
            rawSrt: sampleSrt,
            refinedCues: [SubtitleCueItem(index: 1, startMs: 1_000, endMs: 10_000, text: "Hold the line!", translatedText: "守住防线！")],
            overwriteIncomplete: true
        )
        XCTAssertTrue(vodPlayer.isAiRefinedSubtitleActiveForTesting)
        XCTAssertTrue(vodPlayer.isAiSubtitleOverwritingIncompleteForTesting)
        vodPlayer.performDoubleTapAction(.toggleScreenLock)
        XCTAssertTrue(vodPlayer.isScreenLockedForTesting)
        vodPlayer.performDoubleTapAction(.toggleScreenLock)
        XCTAssertFalse(vodPlayer.isScreenLockedForTesting)
        vodPlayer.triggerBackButtonForTesting()
        await settle(seconds: 0.45)

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.25)

        // 4. Live TV Dual-Column + Card-Expanding Mini-Stage (Zero Download/Favorite in Mini-Stage AND Live Fullscreen!)
        coordinator.presentDemoScreen("live")
        await settle(seconds: 0.65)
        window.layoutIfNeeded()
        let liveVC = try XCTUnwrap(findDescendant(ofType: LiveTvViewController.self, in: coordinator))
        XCTAssertTrue(liveVC.isDualColumnVisibleForTesting, "Live TV must display intuitive dual-column group + channel layout")
        XCTAssertFalse(liveVC.liveMiniStageHasDownloadOrFavoriteForTesting)
        liveVC.selectChannelForTesting(at: 0)
        await settle(seconds: 0.55)
        liveVC.view.layoutIfNeeded()
        XCTAssertTrue(liveVC.isLiveMiniStageExpandedForTesting, "Tapping a channel card must expand the upper 16:9 live mini-stage")
        XCTAssertGreaterThanOrEqual(liveVC.liveMiniStageHeightForTesting, 160.0)
        try await captureWindow(window, filename: "\(prefix)_18_v6_live_mini_stage.png", settleSeconds: 0.3)

        // Verify Live Fullscreen Player strictly hides Download & Favorite buttons
        let liveChannel = SimulatorDemoFixtures.liveGroups.first?.channels.first ?? LiveChannel(name: "CCTV-1", group: "央视", urls: ["https://live.marco.test/cctv1.m3u8"])
        let liveEpisodes: [CmsEpisode] = liveChannel.streams.isEmpty
            ? liveChannel.urls.enumerated().map { CmsEpisode(name: "线路\($0.offset + 1)", url: $0.element) }
            : liveChannel.streams
        let liveCtx = CinemaPlayerLaunchContext(
            video: CmsVideo(
                id: liveChannel.id,
                title: liveChannel.name,
                lines: [CmsLine(id: "live_1", name: "线路1", episodes: liveEpisodes)]
            ),
            isLive: true,
            demoPreviewMode: true
        )
        let livePlayer = CinemaPlayerViewController(
            context: liveCtx,
            cmsClient: AppStateStore.shared.cmsClient,
            storage: AppStateStore.shared.storage,
            danmuService: AppStateStore.shared.danmuService,
            castService: AppStateStore.shared.castService
        )
        livePlayer.loadViewIfNeeded()
        livePlayer.view.layoutIfNeeded()
        XCTAssertEqual(
            livePlayer.topRightActionIdentifiersForTesting,
            ["marco.player.top.cast"],
            "Live fullscreen player must hide Download & Favorite and keep only Cast top-right"
        )

        // 5. Dock "我的" Personal Center (Custom Nickname + Real Personal Media Library)
        AppStateStore.shared.storage.updateUserProfile { p in
            p.nickname = "V6 真机影迷"
            p.bio = "私人影院测试中"
        }
        coordinator.presentDemoScreen("library")
        await settle(seconds: 0.55)
        window.layoutIfNeeded()
        let mineVC = try XCTUnwrap(findDescendant(ofType: LibraryViewController.self, in: coordinator))
        XCTAssertEqual(mineVC.tableViewForTesting.style, .insetGrouped)
        XCTAssertEqual(mineVC.profileNicknameForTesting, "V6 真机影迷")
        let greetingLabel = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.mine.greeting_label", in: mineVC.view) as? UILabel,
            "Mine profile card must render time-of-day greeting label"
        )
        XCTAssertEqual(greetingLabel.text, mineVC.profileGreetingForTesting)
        XCTAssertFalse((greetingLabel.text ?? "").isEmpty)
        for presetId in UserProfile.presetAvatarIds {
            XCTAssertNotNil(
                UIImage(named: presetId),
                "Built-in Android-parity Punk Monster avatar asset \(presetId) must be compiled into Assets.xcassets"
            )
        }
        try await captureWindow(window, filename: "\(prefix)_19_v6_mine_center.png", settleSeconds: 0.3)

        // 6. Settings 5 Clean Groups
        coordinator.presentDemoScreen("settings")
        await settle(seconds: 0.55)
        window.layoutIfNeeded()
        let settingsVC = try XCTUnwrap(findDescendant(ofType: SettingsSplitViewController.self, in: coordinator))
        XCTAssertEqual(settingsVC.settingsGroupCountForTesting, 4, "Settings must be organized into 4 clear groups")
        XCTAssertEqual(
            settingsVC.settingsGroupTitlesForTesting,
            ["内容与资源", "观看体验", "界面定制", "通用"]
        )
        if let presented = coordinator.presentedViewController {
            presented.dismiss(animated: false)
            await settle(seconds: 0.2)
        }
    }

    func testLiveWalletHandlesDuplicateSubscriptionsFromBothEntryPoints() throws {
        let subs = [
            SubscriptionEntry(id: "same", name: "甲"), SubscriptionEntry(id: "same", name: "乙"),
            SubscriptionEntry(id: "", name: "丙"), SubscriptionEntry(id: "", name: "丁"),
            SubscriptionEntry(id: "   ", name: "空白编号"), SubscriptionEntry(id: "valid", name: "正常订阅"),
        ]
        let standalone = StandaloneLiveSource(id: "local", name: "本地频道", inlineContent: "#EXTM3U")
        let bundled = [
            LiveSource(name: "一", url: "", subscriptionId: "same", origin: "内置频道"),
            LiveSource(name: "二", url: "", subscriptionId: ""),
            LiveSource(name: "三", url: "", subscriptionId: "   "),
            LiveSource(name: "四", url: "", subscriptionId: "valid"),
        ]

        let sources: [ConfigCenterViewController.WalletSources] = [
            (subs, [], []), (subs, [standalone], []), (subs, [standalone], bundled),
        ]
        for snapshot in sources {
            for initialTab in [MarcoWalletHubTab.live, .subscriptions] {
                let wallet = ConfigCenterViewController(initialTab: initialTab)
                wallet.readWalletSources = { _ in snapshot }
                wallet.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
                wallet.view.layoutIfNeeded()
                let selector = try XCTUnwrap(findView(
                    accessibilityIdentifier: "marco.wallet.tab_selector", in: wallet.view
                ) as? UISegmentedControl)
                let deck = wallet.liveSourcesWalletDeckForTesting
                if initialTab == .subscriptions {
                    XCTAssertEqual(deck.cardCountForTesting, subs.count)
                    selector.selectedSegmentIndex = MarcoWalletHubTab.live.rawValue
                    selector.sendActions(for: .valueChanged)
                }
                wallet.view.layoutIfNeeded()
                XCTAssertEqual(wallet.activeWalletTabForTesting, .live)
                XCTAssertEqual(deck.cardCountForTesting, snapshot.standalone.count + snapshot.merged.count)
                XCTAssertEqual(deck.accessibilityIdentifier, "marco.settings.sources.live_wallet")
                if !snapshot.merged.isEmpty {
                    let cards = wallet.buildLiveSourceCardSpecs().dropFirst()
                    XCTAssertEqual(cards.map(\.subtitle), [
                        "来自订阅：内置频道", "来自订阅：订阅内置", "来自订阅：订阅内置", "来自订阅：正常订阅",
                    ])
                    XCTAssertEqual(cards.filter { $0.quickActions.contains { $0.title == "所属订阅" } }.map(\.title), ["四"])
                }
                for tab in [MarcoWalletHubTab.netdisk, .live, .subscriptions, .live] {
                    selector.selectedSegmentIndex = tab.rawValue
                    selector.sendActions(for: .valueChanged)
                    wallet.view.layoutIfNeeded()
                    XCTAssertEqual(wallet.activeWalletTabForTesting, tab)
                }
                XCTAssertEqual(deck.cardCountForTesting, snapshot.standalone.count + snapshot.merged.count)
            }
        }
    }

    func testMixedLiveWalletSkipsMergedImportsAndKeepsInlineCardsDistinct() throws {
        let file = StandaloneLiveSource(id: "a", name: "本地", inlineContent: "#EXTM3U")
        let remote = StandaloneLiveSource(id: "b", name: "远程", url: "https://example.invalid/list.m3u")
        let dataURL = "data:text/plain;base64," + String(repeating: "QUJD", count: 65536)
        let merged = [
            file.toLiveSource(), remote.toLiveSource(),
            LiveSource(name: "同地址", url: remote.url, subscriptionId: "sub"),
            LiveSource(name: "内嵌频道", url: "", subscriptionId: "sub", inlineContent: "#EXTM3U"),
            LiveSource(name: "内嵌频道", url: dataURL, subscriptionId: "sub"),
        ]
        let wallet = ConfigCenterViewController(initialTab: .live)
        wallet.readWalletSources = { _ in
            ([SubscriptionEntry(id: "sub", name: "频道订阅")], [file, remote], merged)
        }
        wallet.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        wallet.view.layoutIfNeeded()
        let cards = wallet.buildLiveSourceCardSpecs()
        XCTAssertEqual(cards.map(\.title), ["本地", "远程", "内嵌频道", "内嵌频道"])
        XCTAssertEqual(Set(cards.map(\.id)).count, 4)
        XCTAssertTrue(cards.allSatisfy { $0.id.utf8.count < 128 })
        XCTAssertEqual(wallet.liveSourcesWalletDeckForTesting.cardCountForTesting, 4)
        wallet.selectWalletTabForTesting(.subscriptions)
        wallet.selectWalletTabForTesting(.live)
        XCTAssertEqual(wallet.buildLiveSourceCardSpecs().map(\.id), cards.map(\.id))
        let embedded = try XCTUnwrap(cards.last)
        XCTAssertNotNil(embedded.expandedBodyBuilder?())
    }

    func testSettingsWalletShortcutsAndSearchStayInSync() throws {
        let categories = SettingsCategory.groupedSections.flatMap { $0.items }
        XCTAssertEqual(Set(categories), Set(SettingsCategory.allCases.map(\.settingsRow)))
        XCTAssertEqual(categories.count, Set(categories).count)
        XCTAssertEqual(SettingsCategory.groupedSections.first?.items, [.sources, .mediaLibrary])

        let settings = SettingsSplitViewController(store: .shared)
        settings.prefersTwoColumnModalLayout = true
        settings.view.frame = CGRect(x: 0, y: 0, width: 780, height: 660)
        settings.view.layoutIfNeeded()
        let table = try XCTUnwrap(settings.view.subviews.compactMap { $0 as? UITableView }.first)
        let detail = try XCTUnwrap(settings.children.compactMap { $0 as? UINavigationController }.first)
        let wallet = try XCTUnwrap(detail.topViewController as? ConfigCenterViewController)
        wallet.loadViewIfNeeded()
        XCTAssertEqual(wallet.activeWalletTabForTesting, .subscriptions)

        let search = UISearchBar()
        settings.searchBar(search, textDidChange: "IPTV")
        XCTAssertEqual(settings.tableView(table, numberOfRowsInSection: 0), 1)
        settings.tableView(table, didSelectRowAt: IndexPath(row: 0, section: 0))
        XCTAssertEqual(wallet.activeWalletTabForTesting, .live)
        settings.searchBar(search, textDidChange: "")

        XCTAssertEqual(settings.tableView(table, numberOfRowsInSection: 0), 2)
        settings.searchBar(search, textDidChange: "网盘管理")
        XCTAssertEqual(settings.tableView(table, numberOfRowsInSection: 0), 1)
        settings.tableView(table, didSelectRowAt: IndexPath(row: 0, section: 0))
        settings.searchBar(search, textDidChange: "")
        XCTAssertTrue(detail.topViewController === wallet)
        XCTAssertEqual(wallet.activeWalletTabForTesting, .netdisk)
        for tab in MarcoWalletHubTab.allCases {
            wallet.selectWalletTabForTesting(tab)
            let row = settings.tableView(table, cellForRowAt: IndexPath(row: 0, section: 0))
            XCTAssertTrue(row.accessibilityTraits.contains(.selected))
            XCTAssertEqual(row.accessibilityLabel, "源与网盘")
        }
        settings.tableView(table, didSelectRowAt: IndexPath(row: 1, section: 0))
        XCTAssertTrue(detail.topViewController is MediaLibrarySettingsViewController)
    }

    // MARK: - Sim Test 10: V7 Singleton Unification, Privacy Space Stealth, TMDB Mirrors & Mine/Route Visual Hierarchy

    func testSim10_V7PerfPrivacyStealthMirrorsAndVisualHierarchy() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            if let presented = window.rootViewController?.presentedViewController {
                presented.dismiss(animated: false)
            }
            AppStateStore.shared.lockPrivacySpace()
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }

        // 1. Storage Singleton Unification
        XCTAssertTrue(
            AppStateStore.shared.storage === IOSStorageManager.shared,
            "AppStateStore.shared.storage must reference the unified IOSStorageManager.shared singleton"
        )

        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        AppStateStore.shared.lockPrivacySpace()
        XCTAssertFalse(AppStateStore.shared.isPrivacySpaceUnlocked, "Privacy Space must start locked")

        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        // 2. Privacy Space Stealth in Settings List, Search Index & AI Lab Footer
        coordinator.presentDemoScreen("settings")
        await settle(seconds: 0.55)
        window.layoutIfNeeded()

        let settingsVC = try XCTUnwrap(
            findDescendant(ofType: SettingsSplitViewController.self, in: coordinator),
            "SettingsSplitViewController missing after presentDemoScreen(\"settings\")"
        )
        settingsVC.view.layoutIfNeeded()

        let expectedGroupTitles = ["内容与资源", "观看体验", "界面定制", "通用"]
        XCTAssertEqual(settingsVC.settingsGroupCountForTesting, expectedGroupTitles.count)
        XCTAssertEqual(settingsVC.settingsGroupTitlesForTesting, expectedGroupTitles)

        let masterTable = try XCTUnwrap(
            settingsVC.view.subviews.compactMap { $0 as? UITableView }.first,
            "Master UITableView missing in SettingsSplitViewController"
        )

        func collectAllRowTexts(in tableView: UITableView, controller: SettingsSplitViewController) -> [String] {
            var texts: [String] = []
            let sections = controller.numberOfSections(in: tableView)
            for section in 0..<sections {
                let rows = controller.tableView(tableView, numberOfRowsInSection: section)
                for row in 0..<rows {
                    let cell = controller.tableView(tableView, cellForRowAt: IndexPath(row: row, section: section))
                    let labels = findAllSubviews(ofType: UILabel.self, in: cell)
                    texts.append(contentsOf: labels.compactMap(\.text))
                }
            }
            return texts
        }

        func collectSectionRowTexts(_ section: Int, in tableView: UITableView, controller: SettingsSplitViewController) -> [String] {
            var texts: [String] = []
            let rows = controller.tableView(tableView, numberOfRowsInSection: section)
            for row in 0..<rows {
                let cell = controller.tableView(tableView, cellForRowAt: IndexPath(row: row, section: section))
                let labels = findAllSubviews(ofType: UILabel.self, in: cell)
                texts.append(contentsOf: labels.compactMap(\.text))
            }
            return texts
        }

        masterTable.reloadData()
        masterTable.layoutIfNeeded()
        XCTAssertEqual(settingsVC.numberOfSections(in: masterTable), expectedGroupTitles.count)
        let lockedRowTexts = collectAllRowTexts(in: masterTable, controller: settingsVC)
        XCTAssertFalse(
            lockedRowTexts.contains("隐私空间"),
            "Locked Settings masterTableView must contain ZERO row titled 隐私空间"
        )
        XCTAssertEqual(
            settingsVC.tableView(masterTable, numberOfRowsInSection: 3),
            2,
            "Group 3 (通用) must hide Privacy Space row while locked"
        )

        let probeSearchBar = findSubview(ofType: UISearchBar.self, in: settingsVC.view) ?? UISearchBar()
        settingsVC.searchBar(probeSearchBar, textDidChange: "隐私")
        masterTable.layoutIfNeeded()
        XCTAssertEqual(
            settingsVC.tableView(masterTable, numberOfRowsInSection: 0),
            0,
            "Settings search for '隐私' must return ZERO hits while Privacy Space is locked"
        )
        settingsVC.searchBar(probeSearchBar, textDidChange: "")
        masterTable.layoutIfNeeded()

        let aiLabVC = AiLabSettingsViewController(store: AppStateStore.shared)
        aiLabVC.loadViewIfNeeded()
        let lockedAiFooter = aiLabVC.tableView(aiLabVC.tableView, titleForFooterInSection: 0) ?? ""
        XCTAssertFalse(
            lockedAiFooter.contains("隐私空间"),
            "AiLabSettingsViewController section 0 footer must NOT reveal 隐私空间 while locked (got '\(lockedAiFooter)')"
        )

        // Unlock Privacy Space -> verify row appears in group 3 ("通用") & search matches
        AppStateStore.shared.unlockPrivacySpace()
        await settle(seconds: 0.25)
        masterTable.reloadData()
        masterTable.layoutIfNeeded()
        XCTAssertTrue(AppStateStore.shared.isPrivacySpaceUnlocked)
        XCTAssertEqual(
            settingsVC.tableView(masterTable, numberOfRowsInSection: 3),
            3,
            "Group 3 (通用) must expose Privacy Space row when unlocked"
        )
        let unlockedGroup3Texts = collectSectionRowTexts(3, in: masterTable, controller: settingsVC)
        XCTAssertTrue(
            unlockedGroup3Texts.contains("隐私空间"),
            "Unlocked Group 3 (通用) must display row titled 隐私空间"
        )

        settingsVC.searchBar(probeSearchBar, textDidChange: "隐私")
        masterTable.layoutIfNeeded()
        XCTAssertGreaterThanOrEqual(
            settingsVC.tableView(masterTable, numberOfRowsInSection: 0),
            1,
            "Settings search for '隐私' must surface Privacy Space entry while unlocked"
        )
        settingsVC.searchBar(probeSearchBar, textDidChange: "")
        masterTable.layoutIfNeeded()

        // Lock back immediately -> verify row disappears cleanly
        AppStateStore.shared.lockPrivacySpace()
        await settle(seconds: 0.25)
        masterTable.reloadData()
        masterTable.layoutIfNeeded()
        XCTAssertFalse(AppStateStore.shared.isPrivacySpaceUnlocked)
        XCTAssertEqual(
            settingsVC.tableView(masterTable, numberOfRowsInSection: 3),
            2,
            "Group 3 must immediately hide Privacy Space row upon re-locking"
        )
        let relockedRowTexts = collectAllRowTexts(in: masterTable, controller: settingsVC)
        XCTAssertFalse(
            relockedRowTexts.contains("隐私空间"),
            "Re-locked Settings masterTableView must immediately remove 隐私空间 row"
        )

        if let presented = coordinator.presentedViewController {
            presented.dismiss(animated: false)
            await settle(seconds: 0.2)
        }

        // 3. Appearance Settings TMDB Mirrors & Zero Ambient Glow Headers
        let appearanceVC = AppearanceSettingsViewController(store: AppStateStore.shared)
        appearanceVC.loadViewIfNeeded()
        appearanceVC.view.layoutIfNeeded()
        let appearanceSections = appearanceVC.numberOfSections(in: appearanceVC.tableView)
        XCTAssertGreaterThanOrEqual(appearanceSections, 3)
        XCTAssertEqual(
            appearanceVC.tableView(appearanceVC.tableView, titleForHeaderInSection: 2),
            "片方艺术字标与高清剧照",
            "AppearanceSettingsViewController section 2 must be 片方艺术字标与高清剧照"
        )
        let tmdbSectionRows = appearanceVC.tableView(appearanceVC.tableView, numberOfRowsInSection: 2)
        XCTAssertGreaterThanOrEqual(
            tmdbSectionRows,
            3,
            "AppearanceSettingsViewController section 2 must expose API Key + API Mirror + Image Mirror (>= 3 rows)"
        )
        let tmdbRowTitles: [String] = (0..<tmdbSectionRows).compactMap { row in
            appearanceVC.tableView(appearanceVC.tableView, cellForRowAt: IndexPath(row: row, section: 2)).textLabel?.text
        }
        XCTAssertTrue(tmdbRowTitles.contains(where: { $0.contains("TMDB API Key") }))
        XCTAssertTrue(tmdbRowTitles.contains(where: { $0.contains("TMDB API 镜像") }))
        XCTAssertTrue(tmdbRowTitles.contains(where: { $0.contains("TMDB 图片镜像") }))
        for section in 0..<appearanceSections {
            let header = appearanceVC.tableView(appearanceVC.tableView, titleForHeaderInSection: section) ?? ""
            XCTAssertFalse(
                header.contains("环境光晕") || header.localizedCaseInsensitiveContains("Ambient"),
                "AppearanceSettingsViewController section \(section) must have ZERO Ambient Glow header (got '\(header)')"
            )
        }

        // 3B. Dedicated HeroRatingsSettingsViewController (8 rating toggles + 4 taxonomy toggles + 7 API route/guide rows)
        let heroRatingsEntryCell = appearanceVC.tableView(appearanceVC.tableView, cellForRowAt: IndexPath(row: 1, section: 1))
        XCTAssertEqual(heroRatingsEntryCell.accessibilityIdentifier, "marco.settings.home.hero_ratings")
        let heroRatingsVC = HeroRatingsSettingsViewController(store: AppStateStore.shared)
        heroRatingsVC.loadViewIfNeeded()
        heroRatingsVC.view.layoutIfNeeded()
        XCTAssertEqual(heroRatingsVC.numberOfSections(in: heroRatingsVC.tableView), 3)
        XCTAssertEqual(heroRatingsVC.tableView(heroRatingsVC.tableView, numberOfRowsInSection: 0), 8)
        XCTAssertEqual(heroRatingsVC.tableView(heroRatingsVC.tableView, numberOfRowsInSection: 1), 4)
        XCTAssertEqual(heroRatingsVC.tableView(heroRatingsVC.tableView, numberOfRowsInSection: 2), 7)
        let expectedHeroToggleIds = [
            (0, 0, "marco.settings.hero.toggle.douban"),
            (0, 1, "marco.settings.hero.toggle.tmdb"),
            (0, 2, "marco.settings.hero.toggle.rt"),
            (0, 3, "marco.settings.hero.toggle.rt_audience"),
            (0, 4, "marco.settings.hero.toggle.imdb"),
            (0, 5, "marco.settings.hero.toggle.metacritic"),
            (0, 6, "marco.settings.hero.toggle.trakt"),
            (0, 7, "marco.settings.hero.toggle.letterboxd"),
            (1, 0, "marco.settings.hero.toggle.category"),
            (1, 1, "marco.settings.hero.toggle.area"),
            (1, 2, "marco.settings.hero.toggle.genres"),
            (1, 3, "marco.settings.hero.toggle.year"),
            (2, 0, "marco.settings.hero.route_priority"),
            (2, 1, "marco.settings.hero.tmdb_key"),
            (2, 2, "marco.settings.hero.mdblist_key"),
            (2, 3, "marco.settings.hero.omdb_key"),
            (2, 4, "marco.settings.hero.trakt_key"),
            (2, 5, "marco.settings.hero.douban_status"),
            (2, 6, "marco.settings.hero.datasource_guide"),
        ]
        for (sec, row, expectedId) in expectedHeroToggleIds {
            let cell = heroRatingsVC.tableView(heroRatingsVC.tableView, cellForRowAt: IndexPath(row: row, section: sec))
            XCTAssertEqual(cell.accessibilityIdentifier, expectedId)
        }

        // 3C. Both full-screen entry points must suppress the system bar.
        for controller in [ConfigCenterViewController(store: .shared) as UIViewController,
                           SourcesSettingsViewController(store: .shared, initialTab: .netdisk)] {
            let nav = UINavigationController(rootViewController: UIViewController())
            nav.pushViewController(controller, animated: false)
            coordinator.navigationController(nav, willShow: controller, animated: false)
            XCTAssertTrue(nav.isNavigationBarHidden)
        }

        // 4. Mine Profile KPI & Route Card Visual Hierarchy
        coordinator.presentDemoScreen("library")
        await settle(seconds: 0.55)
        window.layoutIfNeeded()
        let mineVC = try XCTUnwrap(
            findDescendant(ofType: LibraryViewController.self, in: coordinator),
            "LibraryViewController missing after presentDemoScreen(\"library\")"
        )
        mineVC.view.setNeedsLayout()
        mineVC.view.layoutIfNeeded()
        mineVC.tableViewForTesting.layoutIfNeeded()
        XCTAssertEqual(mineVC.tableViewForTesting.style, .insetGrouped)
        XCTAssertGreaterThanOrEqual(mineVC.tableViewForTesting.numberOfSections, 3)
        let profileCard = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.mine.profile_card", in: mineVC.view),
            "LibraryViewController must mount marco.mine.profile_card"
        )
        XCTAssertFalse(profileCard.isHidden, "marco.mine.profile_card must be visible")

        coordinator.presentDemoScreen("stage2")
        await settle(seconds: 0.55)
        window.layoutIfNeeded()
        let stage2VC = try XCTUnwrap(
            findDescendant(ofType: SplitMiniPlayerViewController.self, in: coordinator),
            "SplitMiniPlayerViewController missing after presentDemoScreen(\"stage2\")"
        )
        stage2VC.view.layoutIfNeeded()
        let routeCard = stage2VC.routeControlCardForTesting
        XCTAssertEqual(
            routeCard.collapsedBarHeightForTesting,
            52.0,
            accuracy: 0.5,
            "PlaybackRouteControlCardView must preserve collapsedBarHeightForTesting == 52.0 ± 0.5"
        )
        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.2)

        // 5. Home Hero 3-Plane 120Hz Pure-GPU Parallax Verification
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.65)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        let homeVC = try XCTUnwrap(
            findDescendant(ofType: HomeViewController.self, in: coordinator),
            "HomeViewController missing after presentDemoScreen(\"home\")"
        )
        homeVC.view.setNeedsLayout()
        homeVC.view.layoutIfNeeded()
        homeVC.collectionViewForTesting.layoutIfNeeded()

        let homeHoriz = try XCTUnwrap(
            homeVC.simulateHeroParallaxForTesting(horizontalRel: 120, verticalOffset: 0),
            "Visible HomeHeroSlideCell missing for horizontal 3-plane parallax verification"
        )
        XCTAssertGreaterThan(
            homeHoriz.plane0Transform.m41,
            30.0,
            "Home Hero Plane 0 must lag positively on horizontal swipe (m41=\(homeHoriz.plane0Transform.m41))"
        )
        XCTAssertGreaterThanOrEqual(
            homeHoriz.plane0Transform.m11,
            1.07,
            "Home Hero Plane 0 must maintain overscan scale >= 1.07 (m11=\(homeHoriz.plane0Transform.m11))"
        )
        XCTAssertLessThan(
            homeHoriz.plane1Transform.m41,
            -15.0,
            "Home Hero Plane 1 metadata must lead mildly on horizontal swipe (m41=\(homeHoriz.plane1Transform.m41))"
        )
        XCTAssertLessThan(
            homeHoriz.plane2Transform.m41,
            -20.0,
            "Home Hero Plane 2 CinemaDepthTitleView must lead on horizontal swipe (m41=\(homeHoriz.plane2Transform.m41))"
        )
        XCTAssertLessThanOrEqual(
            abs(homeHoriz.plane2Transform.m41),
            96.0,
            "Home Hero Plane 2 horizontal lead must stay clamped within ±96pt (m41=\(homeHoriz.plane2Transform.m41))"
        )
        let homeHorizGap: CGFloat = homeHoriz.plane0Transform.m41 - homeHoriz.plane2Transform.m41
        XCTAssertGreaterThan(
            homeHorizGap,
            60.0,
            "Home Hero horizontal differential gap (plane0.m41 - plane2.m41) must exceed 60.0pt (got \(homeHorizGap))"
        )

        let homeSettled = try XCTUnwrap(
            homeVC.simulateHeroParallaxForTesting(horizontalRel: 1.0, verticalOffset: 0),
            "Visible HomeHeroSlideCell missing for centered resting snap verification"
        )
        XCTAssertEqual(
            homeSettled.plane2Transform.m41,
            0.0,
            accuracy: 0.01,
            "Home Hero Plane 2 must snap to m41 == 0 at resting offset (horizontalRel=1.0)"
        )

        let homeExtreme = try XCTUnwrap(
            homeVC.simulateHeroParallaxForTesting(horizontalRel: 900, verticalOffset: 0),
            "Visible HomeHeroSlideCell missing for extreme horizontal clamp verification"
        )
        XCTAssertLessThanOrEqual(
            abs(homeExtreme.plane2Transform.m41),
            96.01,
            "Home Hero Plane 2 must clamp horizontal travel within ±96pt even at horizontalRel=900 (m41=\(homeExtreme.plane2Transform.m41))"
        )

        let homePull = try XCTUnwrap(
            homeVC.simulateHeroParallaxForTesting(horizontalRel: 0, verticalOffset: -120),
            "Visible HomeHeroSlideCell missing for pull-down overscroll parallax verification"
        )
        XCTAssertGreaterThan(
            homePull.plane0Transform.m11,
            1.15,
            "Home Hero Plane 0 must scale up elastically on pull-down overscroll (m11=\(homePull.plane0Transform.m11))"
        )
        XCTAssertGreaterThan(
            homePull.plane2Transform.m11,
            1.04,
            "Home Hero Plane 2 must float/scale up on pull-down overscroll (m11=\(homePull.plane2Transform.m11))"
        )
        XCTAssertGreaterThan(
            homePull.shadowRadius,
            16.0,
            "Home Hero Plane 2 optical shadow must breathe deeper on pull-down overscroll (shadowRadius=\(homePull.shadowRadius))"
        )

        let homeScrollDown = try XCTUnwrap(
            homeVC.simulateHeroParallaxForTesting(horizontalRel: 0, verticalOffset: 100),
            "Visible HomeHeroSlideCell missing for vertical scroll-down parallax verification"
        )
        XCTAssertGreaterThan(
            homeScrollDown.plane0Transform.m42,
            25.0,
            "Home Hero Plane 0 must sink on vertical scroll-down (m42=\(homeScrollDown.plane0Transform.m42))"
        )
        XCTAssertLessThan(
            homeScrollDown.plane2Transform.m42,
            -20.0,
            "Home Hero Plane 2 must rise on vertical scroll-down (m42=\(homeScrollDown.plane2Transform.m42))"
        )
        let homeVertGap: CGFloat = homeScrollDown.plane0Transform.m42 - homeScrollDown.plane2Transform.m42
        XCTAssertGreaterThan(
            homeVertGap,
            50.0,
            "Home Hero vertical differential gap (plane0.m42 - plane2.m42) must exceed 50.0pt (got \(homeVertGap))"
        )
        _ = homeVC.simulateHeroParallaxForTesting(horizontalRel: 0, verticalOffset: 0)

        // 6. Stage-1 Detail 3-Plane 120Hz Pure-GPU Vertical Parallax Verification
        coordinator.presentDemoScreen("detail")
        await settle(seconds: 0.75)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        let detailVC = try XCTUnwrap(
            findDescendant(ofType: VideoDetailViewController.self, in: coordinator),
            "Stage 1 VideoDetailViewController missing after presentDemoScreen(\"detail\")"
        )
        detailVC.view.setNeedsLayout()
        detailVC.view.layoutIfNeeded()

        let detailPull = detailVC.simulateDetailHeroScrollParallaxForTesting(verticalOffset: -120)
        XCTAssertGreaterThan(
            detailPull.plane0Transform.m11,
            1.10,
            "Stage 1 Detail Plane 0 must scale up elastically on pull-down (m11=\(detailPull.plane0Transform.m11))"
        )
        XCTAssertGreaterThan(
            detailPull.plane2Transform.m11,
            1.04,
            "Stage 1 Detail Plane 2 must float/scale up on pull-down (m11=\(detailPull.plane2Transform.m11))"
        )
        XCTAssertGreaterThan(
            detailPull.shadowRadius,
            16.0,
            "Stage 1 Detail Plane 2 optical shadow must breathe deeper on pull-down (shadowRadius=\(detailPull.shadowRadius))"
        )

        let detailScrollDown = detailVC.simulateDetailHeroScrollParallaxForTesting(verticalOffset: 100)
        XCTAssertGreaterThan(
            detailScrollDown.plane0Transform.m42,
            25.0,
            "Stage 1 Detail Plane 0 must sink on scroll-down (m42=\(detailScrollDown.plane0Transform.m42))"
        )
        XCTAssertLessThan(
            detailScrollDown.plane2Transform.m42,
            -20.0,
            "Stage 1 Detail Plane 2 must rise on scroll-down (m42=\(detailScrollDown.plane2Transform.m42))"
        )
        _ = detailVC.simulateDetailHeroScrollParallaxForTesting(verticalOffset: 0)

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.2)
    }

    // MARK: - Sim Test 11: V8 Source Manager Multi-Select, 3-Level Cascading Route, Synopsis Bounds, Privacy Vault Ceremony & Home Polish

    func testSim11_V8SourceManagerCascadingVaultAndSpeed() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let storage = AppStateStore.shared.storage
        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevOverrides = storage.siteOverrides()
        let prevRemoved = storage.pickerRemovedSites()
        let prevOrder = storage.pickerSiteOrder()
        let prevRoot = window.rootViewController
        let prevFrame = window.frame

        defer {
            if let presented = window.rootViewController?.presentedViewController {
                presented.dismiss(animated: false)
            }
            storage.saveSiteOverrides(prevOverrides)
            storage.savePickerRemovedSites(prevRemoved)
            storage.savePickerSiteOrder(prevOrder)
            AppStateStore.shared.lockPrivacySpace()
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }

        storage.saveSiteOverrides([:])
        storage.savePickerRemovedSites([])
        storage.savePickerSiteOrder([])
        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        AppStateStore.shared.lockPrivacySpace()

        // 1. SitePickerViewController Multi-Select Batch Bar (Enable / Disable / Delete / Restore)
        let sitePicker = SitePickerViewController(store: AppStateStore.shared)
        let pickerNav = UINavigationController(rootViewController: sitePicker)
        _ = await mountInWindow(
            pickerNav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.35)
        window.layoutIfNeeded()

        XCTAssertFalse(sitePicker.isMultiSelectModeForTesting)
        XCTAssertFalse(sitePicker.isBatchBarVisibleForTesting)

        sitePicker.setMultiSelectModeForTesting(true)
        await settle(seconds: 0.25)
        window.layoutIfNeeded()

        XCTAssertTrue(sitePicker.isMultiSelectModeForTesting, "SitePicker must enter native multi-select mode")
        XCTAssertTrue(sitePicker.isBatchBarVisibleForTesting, "Floating liquid glass batch bar must be visible in multi-select mode")
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.sitepicker.batch_bar", in: sitePicker.view),
            "marco.sitepicker.batch_bar must be mounted"
        )
        XCTAssertNotNil(findView(accessibilityIdentifier: "marco.sitepicker.batch_enable", in: sitePicker.view))
        XCTAssertNotNil(findView(accessibilityIdentifier: "marco.sitepicker.batch_disable", in: sitePicker.view))
        XCTAssertNotNil(findView(accessibilityIdentifier: "marco.sitepicker.batch_delete", in: sitePicker.view))

        // Verify zero duplicate overlapping group header labels in multi-select mode
        if let pickerTable = findSubview(ofType: UITableView.self, in: sitePicker.view) {
            let secCount = sitePicker.numberOfSections(in: pickerTable)
            XCTAssertGreaterThanOrEqual(secCount, 1, "SitePicker must have at least 1 section in multi-select mode")
            for sec in 0..<secCount {
                XCTAssertNil(
                    sitePicker.tableView(pickerTable, titleForHeaderInSection: sec),
                    "SitePicker must return nil from titleForHeaderInSection so UIKit never overlays a duplicate group title"
                )
                if let header = pickerTable.headerView(forSection: sec) {
                    let builtInText = header.textLabel?.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    XCTAssertTrue(
                        header.textLabel?.isHidden ?? true || builtInText.isEmpty,
                        "SitePickerSectionHeaderView built-in textLabel must stay hidden/empty to avoid overlapping 默认分组 labels"
                    )
                    let customTitle = findView(accessibilityIdentifier: "marco.sitepicker.section_header_title", in: header) as? UILabel
                    XCTAssertFalse(
                        (customTitle?.text ?? "").isEmpty,
                        "SitePickerSectionHeaderView must render its single custom group title label"
                    )
                }
            }
        }

        sitePicker.toggleSelectAllForTesting()
        XCTAssertGreaterThanOrEqual(
            sitePicker.selectedBatchCountForTesting,
            2,
            "Select All must select all visible simulator demo sites"
        )

        // Batch disable -> persists SiteOverride.hidden = true with preserved name/group metadata
        sitePicker.performBatchDisableForTesting()
        await settle(seconds: 0.2)
        let hiddenOverrides = storage.siteOverrides().filter { $0.value.hidden == true }
        XCTAssertGreaterThanOrEqual(hiddenOverrides.count, 2, "Batch disable must persist hidden overrides")
        for (_, ov) in hiddenOverrides {
            XCTAssertFalse((ov.name ?? "").isEmpty, "Disabled override must preserve site name")
        }

        // Batch re-enable all disabled sites
        sitePicker.setMultiSelectModeForTesting(true)
        sitePicker.toggleSelectAllForTesting()
        sitePicker.performBatchEnableForTesting()
        await settle(seconds: 0.2)
        XCTAssertTrue(
            storage.siteOverrides().filter { $0.value.hidden == true }.isEmpty,
            "Batch enable must clear hidden overrides"
        )

        // Batch delete first row -> persists pickerRemovedSites -> restore clears pickerRemovedSites
        sitePicker.setMultiSelectModeForTesting(true)
        sitePicker.toggleRowSelectionForTesting(section: 0, row: 0)
        XCTAssertEqual(sitePicker.selectedBatchCountForTesting, 1)
        sitePicker.performBatchDeleteWithoutAlertForTesting()
        await settle(seconds: 0.2)
        XCTAssertFalse(storage.pickerRemovedSites().isEmpty, "Batch delete must persist removed site identities")
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.sitepicker.restore_removed_button", in: sitePicker.view),
            "Restore deleted button must appear when pickerRemovedSites is non-empty"
        )

        sitePicker.restoreRemovedSitesForTesting()
        await settle(seconds: 0.2)
        XCTAssertTrue(storage.pickerRemovedSites().isEmpty, "Restoring removed sites must clear pickerRemovedSites")

        // Mount full RootNavigationCoordinator for Home, Detail Stage 1/2, Player & Privacy Vault checks
        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.5)

        // 2. Stage 1 Detail: 500-char Long Synopsis Safe-Area Overflow Guard + Cascading Source -> Line Drawer
        let longSynopsis500 = String(
            repeating: "在浩瀚无垠的深空纪元中，人类舰队跨越虫洞探索未知星系并展开史诗级救援行动，这段跨越时空的羁绊深刻描绘了勇气、亲情与希望。",
            count: 9
        )
        XCTAssertGreaterThanOrEqual(longSynopsis500.count, 500)

        coordinator.presentDemoScreen("detail")
        await settle(seconds: 0.65)
        window.layoutIfNeeded()

        let detailVC = try XCTUnwrap(
            findDescendant(ofType: VideoDetailViewController.self, in: coordinator),
            "Stage 1 VideoDetailViewController missing"
        )
        for expandedState in [false, true] {
            detailVC.injectSynopsisForTesting(longSynopsis500, expanded: expandedState)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            detailVC.view.setNeedsLayout()
            detailVC.view.layoutIfNeeded()

            let safeRect = detailVC.view.safeAreaLayoutGuide.layoutFrame
            let synLabel = detailVC.synopsisLabelForTesting
            let synInView = synLabel.convert(synLabel.bounds, to: detailVC.view)
            XCTAssertGreaterThan(synInView.width, 40.0, "Stage 1 synopsis width collapsed")
            XCTAssertGreaterThanOrEqual(
                synInView.minX,
                safeRect.minX - 1.0,
                "Stage 1 synopsis (expanded=\(expandedState)) overflowed left safe-area boundary (minX=\(synInView.minX), safeMinX=\(safeRect.minX))"
            )
            XCTAssertLessThanOrEqual(
                synInView.maxX,
                safeRect.maxX + 1.0,
                "Stage 1 synopsis (expanded=\(expandedState)) overflowed right safe-area boundary (maxX=\(synInView.maxX), safeMaxX=\(safeRect.maxX))"
            )
        }

        let stage1RouteCard = detailVC.routeControlCardForTesting
        XCTAssertEqual(stage1RouteCard.collapsedBarHeightForTesting, 52.0, accuracy: 0.5)
        stage1RouteCard.toggleSegmentForTesting(.source)
        detailVC.view.layoutIfNeeded()
        XCTAssertEqual(stage1RouteCard.activeExpandedSegmentForTesting, .source)
        if !stage1RouteCard.renderedSourceIdsForTesting.isEmpty {
            stage1RouteCard.selectSourceForTesting(at: 0)
            detailVC.view.layoutIfNeeded()
            XCTAssertEqual(
                stage1RouteCard.activeExpandedSegmentForTesting,
                .line,
                "Selecting a Source in Stage 1 must auto-transition drawer to .line instead of collapsing"
            )
            if !stage1RouteCard.renderedLineTitlesForTesting.isEmpty {
                stage1RouteCard.selectLineForTesting(at: 0)
                detailVC.view.layoutIfNeeded()
                XCTAssertFalse(stage1RouteCard.isExpandedForTesting, "Selecting a Line must auto-collapse drawer")
            }
        }

        // 3. Stage 2 SplitMiniPlayer: Depth Title, Light/Dark Contrast, 500-char Synopsis Guard & Cascading Route
        coordinator.presentDemoScreen("stage2")
        await settle(seconds: 0.65)
        window.layoutIfNeeded()

        let stage2 = try XCTUnwrap(
            findDescendant(ofType: SplitMiniPlayerViewController.self, in: coordinator),
            "Stage 2 SplitMiniPlayerViewController missing"
        )
        XCTAssertEqual(
            stage2.orderedSectionMinYsForTesting.map(\.id),
            ["route", "episodes", "cast"],
            "Stage 2 section ordering contract must remain [route, episodes, cast]"
        )
        XCTAssertFalse(stage2.hasPrimaryPlayButtonForTesting, "Stage 2 must keep zero primary play CTA")

        let stage2DepthTitle = stage2.depthTitleViewForTesting
        XCTAssertEqual(stage2DepthTitle.accessibilityIdentifier, "marco.stage2.depth_title")
        XCTAssertTrue(stage2DepthTitle.adaptsToInterfaceStyle, "Stage 2 depth title must adapt to Light/Dark themes")
        XCTAssertGreaterThanOrEqual(stage2DepthTitle.bounds.height, 32.0, "Stage 2 depth title height collapsed")

        let stage2Synopsis = stage2.synopsisLabelForTesting
        XCTAssertEqual(stage2Synopsis.accessibilityIdentifier, "marco.stage2.synopsis")
        for expandedState in [false, true] {
            stage2.injectSynopsisForTesting(longSynopsis500, expanded: expandedState)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            stage2.view.setNeedsLayout()
            stage2.view.layoutIfNeeded()

            let safeRect = stage2.view.safeAreaLayoutGuide.layoutFrame
            let synInView = stage2Synopsis.convert(stage2Synopsis.bounds, to: stage2.view)
            XCTAssertGreaterThan(synInView.width, 40.0, "Stage 2 synopsis width collapsed")
            XCTAssertGreaterThanOrEqual(
                synInView.minX,
                safeRect.minX - 1.0,
                "Stage 2 synopsis (expanded=\(expandedState)) overflowed left safe-area boundary (minX=\(synInView.minX), safeMinX=\(safeRect.minX))"
            )
            XCTAssertLessThanOrEqual(
                synInView.maxX,
                safeRect.maxX + 1.0,
                "Stage 2 synopsis (expanded=\(expandedState)) overflowed right safe-area boundary (maxX=\(synInView.maxX), safeMaxX=\(safeRect.maxX))"
            )
        }

        let stage2RouteCard = stage2.routeControlCardForTesting
        XCTAssertEqual(stage2RouteCard.collapsedBarHeightForTesting, 52.0, accuracy: 0.5)
        stage2RouteCard.toggleSegmentForTesting(.source)
        stage2.view.layoutIfNeeded()
        if !stage2RouteCard.renderedSourceIdsForTesting.isEmpty {
            stage2RouteCard.selectSourceForTesting(at: 0)
            stage2.view.layoutIfNeeded()
            XCTAssertEqual(
                stage2RouteCard.activeExpandedSegmentForTesting,
                .line,
                "Selecting a Source in Stage 2 must auto-transition drawer to .line"
            )
            if !stage2RouteCard.renderedLineTitlesForTesting.isEmpty {
                stage2RouteCard.selectLineForTesting(at: 0)
                stage2.view.layoutIfNeeded()
                XCTAssertFalse(stage2RouteCard.isExpandedForTesting)
            }
        }

        // 4. Fullscreen CinemaPlayerViewController Cascading Obsidian Glass Route Sheet
        stage2.openFullscreenPlayer(mode: .landscapeCinema)
        await settle(seconds: 0.55)
        let vodPlayer = try XCTUnwrap(
            findDescendant(ofType: CinemaPlayerViewController.self, in: window.rootViewController ?? coordinator),
            "Fullscreen CinemaPlayerViewController missing"
        )
        let rawSheet = vodPlayer.presentCascadingRouteSheetForTesting()
        await settle(seconds: 0.4)
        let cascadingSheet = try XCTUnwrap(
            rawSheet as? CinemaCascadingRouteSheetController,
            "Player route trigger must present CinemaCascadingRouteSheetController"
        )
        XCTAssertEqual(cascadingSheet.view.accessibilityIdentifier, "marco.player.cascading_route_sheet")
        XCTAssertEqual(cascadingSheet.overrideUserInterfaceStyle, .dark)
        XCTAssertFalse(cascadingSheet.renderedSourceIdsForTesting.isEmpty, "Cascading sheet must display current depot sources")
        XCTAssertFalse(cascadingSheet.renderedLineTitlesForTesting.isEmpty, "Cascading sheet must display selected source lines")
        cascadingSheet.selectLineForTesting(at: 0)
        await settle(seconds: 0.35)

        vodPlayer.triggerBackButtonForTesting()
        await settle(seconds: 0.45)

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.25)

        // 5. PrivacyPinViewController Fullscreen Obsidian Vault & Padlock->BrandLogo Unlock Ceremony
        var pinResult: PrivacyPinResult?
        PrivacyPinViewController.present(
            from: coordinator,
            mode: .verify,
            pinLength: 4,
            allowsBiometrics: false,
            autoPromptBiometrics: false,
            verifyHandler: { $0 == "1234" }
        ) { result in
            pinResult = result
        }
        await settle(seconds: 0.35)

        let pinVC = try XCTUnwrap(
            coordinator.presentedViewController as? PrivacyPinViewController,
            "PrivacyPinViewController must present directly as fullscreen modal without UINavigationController gray sheet"
        )
        XCTAssertTrue(pinVC.usesObsidianFullScreenStyleForTesting, "PrivacyPinViewController must use obsidian overFullScreen dark style")
        XCTAssertEqual(pinVC.view.accessibilityIdentifier, "marco.privacy.pin_vault")
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.privacy.close_button", in: pinVC.view),
            "Privacy vault must mount top-left liquid glass close button"
        )

        pinVC.enterPinDigitsForTesting("1234")
        await settle(seconds: 0.65)
        XCTAssertEqual(pinResult, .verified, "Entering valid 4-digit PIN must verify and complete")

        var midpointSwitched = false
        var ceremonyCompleted = false
        let ceremony = PrivacyUnlockCeremonyOverlayView.play(
            in: window,
            targetAnchorPoint: CGPoint(x: 96, y: 60),
            onMidpointSwitch: {
                midpointSwitched = true
            },
            completion: {
                ceremonyCompleted = true
            }
        )
        XCTAssertEqual(ceremony.accessibilityIdentifier, "marco.privacy.unlock_ceremony")
        XCTAssertTrue(ceremony.hasBrandLogoImageForTesting, "Unlock ceremony must load official Marco brand logo asset")
        await settle(seconds: 1.30)
        XCTAssertTrue(ceremony.didCompleteUnlockPhaseForTesting, "Unlock ceremony must complete padlock open phase")
        XCTAssertTrue(ceremony.didRevealBrandLogoForTesting, "Unlock ceremony must morph into Marco brand logo")
        XCTAssertTrue(ceremony.didFinishCeremonyForTesting, "Unlock ceremony must cleanly finish and remove itself")
        XCTAssertTrue(midpointSwitched, "Unlock ceremony must invoke midpoint privacy switch callback")
        XCTAssertTrue(ceremonyCompleted, "Unlock ceremony must invoke completion callback")

        // 6. HomeViewController Pull-to-Refresh Collapse, Upward Top Header, Strict zPosition & Scroll Blur Shield
        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.55)
        window.layoutIfNeeded()

        let homeVC = try XCTUnwrap(
            findDescendant(ofType: HomeViewController.self, in: coordinator),
            "HomeViewController missing"
        )

        // Pull-to-refresh must ALWAYS collapse cleanly (never stuck on "正在刷新…")
        homeVC.triggerPullRefreshForTesting()
        await settle(seconds: 0.55)
        XCTAssertFalse(
            homeVC.isPullRefreshVisibleForTesting,
            "HomeViewController pull-to-refresh pill must always collapse after load finishes"
        )

        // Header upward nudge + strict zPosition layering
        let zMap = homeVC.headerLayerZPositionsForTesting
        let zAmbient = try XCTUnwrap(zMap["ambientGlow"])
        let zCollection = try XCTUnwrap(zMap["collectionView"])
        let zBlurShield = try XCTUnwrap(zMap["topHeaderBlurShield"])
        let zFeather = try XCTUnwrap(zMap["topEdgeFeather"])
        let zPull = try XCTUnwrap(zMap["pullRefreshPill"])
        let zHeader = try XCTUnwrap(zMap["floatingHeaderBar"])
        XCTAssertLessThan(zAmbient, zCollection)
        XCTAssertLessThan(zCollection, zBlurShield)
        XCTAssertLessThan(zBlurShield, zFeather)
        XCTAssertLessThan(zFeather, zPull)
        XCTAssertLessThan(zPull, zHeader)

        if homeVC.view.safeAreaInsets.top >= 12 {
            // V14 iPad centers MarcoPadTopTabBarView at safeTop + 8pt:
            // - iPad Landscape (>= 940pt): Home header aligns beside the capsule (top offset ~10pt <= 14pt)
            // - iPad Portrait (< 940pt): Home header sits cleanly below the 46pt capsule (top offset ~60pt <= 64pt)
            // - iPhone: Home top header stays nudged cleanly near safe area top (<= 2pt)
            let maxTopOffset: CGFloat = isPad ? (wantLandscape ? 14.0 : 64.0) : 2.0
            XCTAssertLessThanOrEqual(
                homeVC.leftHeaderTopOffsetFromSafeAreaForTesting,
                maxTopOffset,
                "Home top header must be cleanly positioned for active form factor (got \(homeVC.leftHeaderTopOffsetFromSafeAreaForTesting), max \(maxTopOffset))"
            )
        }

        // Progressive scroll blur shield alpha: 0 at hero top, ~1 after scrolling past 76pt
        homeVC.simulateScrollOffsetForTesting(0)
        XCTAssertLessThan(
            homeVC.topHeaderBlurShieldAlphaForTesting,
            0.05,
            "Top header blur shield must remain transparent at hero rest (got \(homeVC.topHeaderBlurShieldAlphaForTesting))"
        )
        homeVC.simulateScrollOffsetForTesting(90)
        XCTAssertGreaterThan(
            homeVC.topHeaderBlurShieldAlphaForTesting,
            0.90,
            "Top header blur shield must activate smoothly when content scrolls beneath top bar (got \(homeVC.topHeaderBlurShieldAlphaForTesting))"
        )
        homeVC.simulateScrollOffsetForTesting(0)

        // MarcoBrandHeaderView contract + >= 44x44pt expanded hit target
        if let brandHeader = findSubview(ofType: MarcoBrandHeaderView.self, in: homeVC.view), !brandHeader.isHidden {
            XCTAssertGreaterThanOrEqual(brandHeader.renderedLockupHeightForTesting, 35.0)
            let midX = brandHeader.bounds.midX
            let expandedTopPoint = CGPoint(x: midX, y: brandHeader.bounds.midY - 21.0)
            let expandedBottomPoint = CGPoint(x: midX, y: brandHeader.bounds.midY + 21.0)
            XCTAssertTrue(
                brandHeader.point(inside: expandedTopPoint, with: nil)
                    && brandHeader.point(inside: expandedBottomPoint, with: nil),
                "MarcoBrandHeaderView must maintain >= 44pt comfortable vertical tap zone via point(inside:with:)"
            )
        }
    }

    // MARK: - Sim Test 12: V9 UHD Poster Gate, Source & Depot Health Cleanup, Helix ClearLogo & 120Hz Hardcover Deck

    func testSim12_V9UhdPostersSourceHealthHelixLogoAndHardcover120Hz() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let storage = AppStateStore.shared.storage
        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevOverrides = storage.siteOverrides()
        let prevRemoved = storage.pickerRemovedSites()
        let prevOrder = storage.pickerSiteOrder()
        let prevSubs = storage.subscriptions()
        let prevSiteHealth = storage.siteHealthResults()
        let prevDepotHealth = storage.depotHealthResults()
        let prevRoot = window.rootViewController
        let prevFrame = window.frame

        defer {
            if let presented = window.rootViewController?.presentedViewController {
                presented.dismiss(animated: false)
            }
            storage.saveSiteOverrides(prevOverrides)
            storage.savePickerRemovedSites(prevRemoved)
            storage.savePickerSiteOrder(prevOrder)
            storage.saveSubscriptions(prevSubs)
            storage.saveSiteHealthResults(prevSiteHealth)
            storage.saveDepotHealthResults(prevDepotHealth)
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }

        func makeSimUrl(host: String, path: String, query: String? = nil) -> String {
            var comps = URLComponents()
            comps.scheme = "https"
            comps.host = host
            comps.path = path
            comps.percentEncodedQuery = query
            return comps.url?.absoluteString ?? ""
        }

        // 1. Strict Portrait & Landscape KeyArt Dimension Gates + Domestic CDN HD Upgrades
        XCTAssertTrue(PosterImageLoader.isAcceptableKeyArtDimensions(width: 1000, height: 1500, preferPortrait: true))
        XCTAssertFalse(
            PosterImageLoader.isAcceptableKeyArtDimensions(width: 1920, height: 1080, preferPortrait: true),
            "16:9 horizontal still must NEVER pass portrait key-art dimension gate"
        )
        XCTAssertFalse(
            PosterImageLoader.isAcceptableKeyArtDimensions(width: 600, height: 900, preferPortrait: true),
            "Sub-900px portrait image must be rejected by UHD portrait gate"
        )
        XCTAssertTrue(PosterImageLoader.isAcceptableKeyArtDimensions(width: 1920, height: 1080, preferPortrait: false))
        XCTAssertFalse(
            PosterImageLoader.isAcceptableKeyArtDimensions(width: 1000, height: 1500, preferPortrait: false),
            "Portrait poster must NEVER pass landscape key-art dimension gate"
        )

        let qpicRaw = makeSimUrl(host: "puui.qpic.cn", path: "/vcover_vt_pic/0/abc123/260")
        let qpicHd = PosterImageLoader.upgradeUrlToHdForTesting(qpicRaw, preferHighRes: true)
        XCTAssertTrue(qpicHd.hasSuffix("/0"), "Tencent cover /260 must upgrade to /0 (got \(qpicHd))")
        let qpicAttempts = PosterImageLoader.buildFetchAttempts(rawUrlString: qpicRaw, preferHighRes: true)
        XCTAssertTrue(
            qpicAttempts.contains(where: { $0.url.absoluteString == qpicRaw }),
            "Upgraded domestic cover attempts must retain original URL as fallback"
        )

        let iqiyiRaw = makeSimUrl(host: "pic1.iqiyipic.com", path: "/image/2025/poster_260_360.jpg")
        let iqiyiHd = PosterImageLoader.upgradeUrlToHdForTesting(iqiyiRaw, preferHighRes: true)
        XCTAssertFalse(iqiyiHd.contains("_260_360"), "iQIYI cover must strip _260_360 thumbnail suffix (got \(iqiyiHd))")

        let mgtvRaw = makeSimUrl(host: "0img.mgtv.com", path: "/preview/internettv/poster.jpg_220x308.jpg")
        let mgtvHd = PosterImageLoader.upgradeUrlToHdForTesting(mgtvRaw, preferHighRes: true)
        XCTAssertTrue(mgtvHd.hasSuffix("/poster.jpg"), "MangoTV cover must strip _220x308.jpg suffix (got \(mgtvHd))")

        let youkuRaw = makeSimUrl(host: "m.ykimg.com", path: "/0584000066.jpg", query: "x-oss-process=image/resize,w_260&fmt=webp")
        let youkuHd = PosterImageLoader.upgradeUrlToHdForTesting(youkuRaw, preferHighRes: true)
        XCTAssertFalse(youkuHd.contains("x-oss-process=image/resize"), "Youku/Aliyun cover must strip resize query (got \(youkuHd))")

        let doubanStill = "https://img2.doubanio.com/view/photo/l/public/p999999.jpg"
        XCTAssertEqual(
            PosterImageLoader.upgradeUrlToHdForTesting(doubanStill, preferHighRes: true),
            doubanStill,
            "Douban non-poster still /view/photo/l/public/ must NOT be corrupted into /l_ratio_poster/"
        )

        // 2. SitePickerViewController V9 One-Click Verify, Quick-Select Strip & One-Click Clean
        storage.saveSiteOverrides([:])
        storage.savePickerRemovedSites([])
        storage.savePickerSiteOrder([])
        storage.saveSiteHealthResults([:])
        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)

        let sitePicker = SitePickerViewController(store: AppStateStore.shared)
        let sitePickerNav = UINavigationController(rootViewController: sitePicker)
        _ = await mountInWindow(
            sitePickerNav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.30)
        window.layoutIfNeeded()

        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.sitepicker.verify_all_button", in: sitePicker.view),
            "SitePicker must expose marco.sitepicker.verify_all_button"
        )
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.sitepicker.one_click_clean_button", in: sitePicker.view),
            "SitePicker must expose marco.sitepicker.one_click_clean_button"
        )

        let demoSites = SimulatorDemoFixtures.sites
        let firstKey = demoSites.first?.key ?? ""
        let secondKey = demoSites.dropFirst().first?.key ?? ""
        await sitePicker.startProbeForTesting { site in
            if site.key == firstKey { return .unreachable(reason: "HTTP 502") }
            if site.key == secondKey { return .empty(latencyMs: 180) }
            return .slow(latencyMs: 2600, count: 8)
        }
        await settle(seconds: 0.20)
        XCTAssertFalse(sitePicker.currentHealthResultsForTesting.isEmpty, "Probe must populate currentHealthResultsForTesting")

        let preselectedAbnormal = sitePicker.enterSelectiveCleanModeForTesting()
        XCTAssertTrue(sitePicker.isMultiSelectModeForTesting, "Selective clean must enter multi-select mode")
        XCTAssertEqual(preselectedAbnormal, 2, "Selective clean must pre-select both dead and empty demo sites")
        XCTAssertEqual(sitePicker.selectedBatchCountForTesting, 2)
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.sitepicker.quick_select_bar", in: sitePicker.view),
            "Multi-select mode must mount marco.sitepicker.quick_select_bar"
        )
        sitePicker.applyQuickSelectForTesting("invert")
        XCTAssertEqual(sitePicker.selectedBatchCountForTesting, 0, "Invert from all-selected must clear selection to 0")
        sitePicker.applyQuickSelectForTesting("dead")
        XCTAssertEqual(sitePicker.selectedBatchCountForTesting, 1, "Quick-select dead must pick the 1 unreachable site")
        sitePicker.applyQuickSelectForTesting("invert")
        XCTAssertEqual(sitePicker.selectedBatchCountForTesting, 1, "Invert from dead-only must flip to the 1 empty site")
        sitePicker.applyQuickSelectForTesting("dead")
        XCTAssertEqual(sitePicker.selectedBatchCountForTesting, 2, "Additive quick-select dead must union back to 2 sites")
        sitePicker.setMultiSelectModeForTesting(false)

        let cleanedDeletedCount = sitePicker.performOneClickCleanDeleteForTesting()
        XCTAssertGreaterThanOrEqual(cleanedDeletedCount, 2, "One-click clean delete must remove both empty and unreachable sites")
        XCTAssertFalse(storage.pickerRemovedSites().isEmpty, "Deleted sites must persist to pickerRemovedSites for restore")
        sitePicker.restoreRemovedSitesForTesting()
        await settle(seconds: 0.15)
        XCTAssertTrue(storage.pickerRemovedSites().isEmpty)

        // 3. MultiDepotPickerViewController V9 One-Click Verify, Clean Dead & Multi-Select Delete
        let multiDepots = [
            CmsDepot(name: "极速主仓", url: "https://sim-depot-a.marco.test/tv.json", subscriptionId: "sim_v9_multi"),
            CmsDepot(name: "备用绿仓", url: "https://sim-depot-b.marco.test/tv.json", subscriptionId: "sim_v9_multi"),
            CmsDepot(name: "失效废仓", url: "https://sim-depot-dead.marco.test/tv.json", subscriptionId: "sim_v9_multi"),
        ]
        let multiSub = try storage.upsertSubscription(
            id: "sim_v9_multi",
            name: "V9 测试多仓",
            url: "https://sim-warehouse.marco.test/dc.json",
            rawContent: #"{"sites":[{"key":"v9_s1","name":"测试站","type":1,"api":"https://sim-s1.marco.test/vod/"}]}"#,
            group: "默认分组",
            warehouseUrl: "https://sim-warehouse.marco.test/dc.json",
            activeDepotUrl: multiDepots[0].url,
            activeDepotName: multiDepots[0].name,
            depots: multiDepots
        ).entry

        let depotPicker = MultiDepotPickerViewController(subscription: multiSub, dismissOnSwitch: false)
        let depotNav = UINavigationController(rootViewController: depotPicker)
        _ = await mountInWindow(
            depotNav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.25)
        window.layoutIfNeeded()

        await depotPicker.startDepotProbeForTesting { depot in
            depot.url.contains("dead") ? .dead(reason: "HTTP 404") : .healthy(latencyMs: 140, siteCount: 25)
        }
        await settle(seconds: 0.15)

        let deadCleaned = try await depotPicker.performOneClickCleanDeadDepotsForTesting()
        XCTAssertEqual(deadCleaned, 1, "One-click clean dead depots must delete exactly the 1 dead sub-depot")
        XCTAssertEqual(depotPicker.visibleDepotUrlsForTesting.count, 2)
        XCTAssertFalse(depotPicker.visibleDepotUrlsForTesting.contains("https://sim-depot-dead.marco.test/tv.json"))

        depotPicker.setDepotMultiSelectModeForTesting(true)
        depotPicker.toggleDepotSelectionForTesting(url: multiDepots[0].url)
        let selectedDeleted = try await depotPicker.performDeleteSelectedDepotsWithoutAlertForTesting()
        XCTAssertEqual(selectedDeleted, 1, "Multi-select delete must delete selected active depot and fall back cleanly")
        XCTAssertEqual(depotPicker.visibleDepotUrlsForTesting, [multiDepots[1].url])
        XCTAssertEqual(depotPicker.activeDepotUrlForTesting, multiDepots[1].url)

        // 4. StudioRibbonHelixViewController V9 Bottom CinemaDepthTitleView, Prewarm & Micro-Parallax
        XCTAssertEqual(
            StudioRibbonHelixViewController.neighborFirstOrder(count: 6, around: 2),
            [2, 3, 1, 4, 0, 5],
            "Helix ClearLogo prewarm queue must expand neighbor-first from focusedIndex"
        )
        let sampleBatch = HomeViewController.studioPrewarmBatch(
            from: [
                "disney": (0..<12).map { CmsVideo(id: "d_\($0)", title: "迪士尼\($0)") },
                "marvel": (0..<12).map { CmsVideo(id: "m_\($0)", title: "漫威\($0)") },
                "dc": (0..<12).map { CmsVideo(id: "c_\($0)", title: "DC\($0)") },
            ],
            limitPerStudio: 8
        )
        XCTAssertEqual(sampleBatch.count, 24, "Home idle studio prewarm must cap at 8 titles per studio across disney/marvel/dc")

        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.40)

        // Prewarm a synthetic transparent PNG logo for the focused studio video so 0ms swap triggers
        let studioVideos = SimulatorDemoFixtures.videos
        let initialFocusIdx = min(2, max(0, studioVideos.count - 1))
        if studioVideos.indices.contains(initialFocusIdx) {
            let focusTarget = studioVideos[initialFocusIdx]
            let fmt = UIGraphicsImageRendererFormat.default()
            fmt.scale = 1.0
            fmt.opaque = false
            let logoImg = UIGraphicsImageRenderer(size: CGSize(width: 320, height: 96), format: fmt).image { ctx in
                UIColor.white.setFill()
                ctx.fill(CGRect(x: 40, y: 20, width: 240, height: 56))
            }
            if let png = logoImg.pngData() {
                let resolved = StylizedLogoResolved(
                    imageData: png,
                    sourceUrl: "https://cdn.marco.test/v9_helix_logo.png",
                    tier: 2,
                    pixelWidth: 320,
                    pixelHeight: 96
                )
                await CinemaDepthTitleView.prewarmDecodedLogo(
                    for: focusTarget,
                    resolved: resolved,
                    isPrivate: false,
                    scale: 2.0
                )
            }
        }

        coordinator.pushStudioRibbonHelix(
            initialPresetId: "marvel",
            initialVideos: studioVideos,
            animated: false
        )
        await settle(seconds: 0.45)
        window.layoutIfNeeded()

        let helixVC = try XCTUnwrap(
            findDescendant(ofType: StudioRibbonHelixViewController.self, in: coordinator),
            "StudioRibbonHelixViewController missing"
        )
        XCTAssertEqual(helixVC.focusDepthTitleViewForTesting.accessibilityIdentifier, "marco.studio_helix.focus_title")
        XCTAssertGreaterThanOrEqual(helixVC.focusTitleFontSizeForTesting, 32.0)
        XCTAssertGreaterThanOrEqual(helixVC.focusTitleZPositionForTesting, 200.0)
        XCTAssertTrue(
            helixVC.isShowingClearLogoForTesting,
            "Prewarmed ClearLogo must display synchronously at 0ms in StudioRibbonHelix bottom CinemaDepthTitleView"
        )

        helixVC.setScrollPositionForTesting(CGFloat(initialFocusIdx) + 0.35)
        let parallaxT = helixVC.focusTitleParallaxTransformForTesting
        XCTAssertNotEqual(
            parallaxT.m41,
            0.0,
            accuracy: 0.05,
            "Helix scroll must drive bottom CinemaDepthTitleView micro-parallax transform"
        )
        helixVC.setScrollPositionForTesting(CGFloat(initialFocusIdx))

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.20)

        // 5. CuratedHardcoverDeckStageView (cn_hot) 120Hz Continuous Physics & Zero Resident Rebinding
        coordinator.pushCuratedPosterWall(initialPresetId: "cn_hot", animated: false)
        await settle(seconds: 0.45)
        window.layoutIfNeeded()

        let curatedVC = try XCTUnwrap(
            findDescendant(ofType: CuratedPosterWallViewController.self, in: coordinator),
            "CuratedPosterWallViewController missing"
        )
        curatedVC.switchPresetForTesting("cn_hot")
        curatedVC.view.layoutIfNeeded()

        let deck = try XCTUnwrap(
            curatedVC.hardcoverDeckStageForTesting,
            "cn_hot must mount refactored CuratedHardcoverDeckStageView"
        )
        XCTAssertEqual(deck.accessibilityIdentifier, "marco.curated.stage.hardcover_deck")
        XCTAssertTrue(deck.isSettledForTesting)

        let initialCard2Id = try XCTUnwrap(
            deck.residentPlateObjectIdentifierForTesting(at: 2),
            "Resident pool must pre-mount index 2 inside [center-2...center+4]"
        )
        let configCountBeforeDrag = deck.totalPlateConfigureCountForTesting

        // Multi-card continuous drag + velocity handoff into 2nd-order critically damped spring
        deck.simulateContinuousDragForTesting(deltaCards: 1.6, releaseVelocityCardsPerSec: 3.2)
        XCTAssertGreaterThan(
            deck.scrollPositionForTesting,
            1.0,
            "Continuous scrollPosition must cross > 1.0 cards in a single drag with zero [-1,1] hard wall"
        )
        XCTAssertFalse(deck.isSettledForTesting)

        // Step 120Hz spring physics to convergence
        deck.stepSpringSimulationForTesting(steps: 180, dt: 1.0 / 120.0)
        XCTAssertTrue(deck.isSettledForTesting, "2nd-order critically damped spring (k=240, c=31) must converge cleanly")
        XCTAssertGreaterThanOrEqual(deck.focusedIndexForTesting, 2)

        // Resident card #2 MUST remain the exact same UIView instance (zero rebinding/recreation!)
        XCTAssertEqual(
            deck.residentPlateObjectIdentifierForTesting(at: 2),
            initialCard2Id,
            "Resident plate at index 2 must NEVER be destroyed or recreated during continuous scroll"
        )

        // Small intra-window drag must trigger ZERO additional plate configures
        let configCountAtCenter = deck.totalPlateConfigureCountForTesting
        deck.simulateContinuousDragForTesting(deltaCards: 0.35, releaseVelocityCardsPerSec: -0.5)
        deck.stepSpringSimulationForTesting(steps: 120, dt: 1.0 / 120.0)
        XCTAssertEqual(
            deck.totalPlateConfigureCountForTesting,
            configCountAtCenter,
            "Zero rebinding allowed for cards already resident in window (before=\(configCountBeforeDrag), atCenter=\(configCountAtCenter))"
        )

        // Rubber-band boundary damping at left edge (< 0)
        deck.simulateContinuousDragForTesting(deltaCards: -10.0, releaseVelocityCardsPerSec: 0)
        XCTAssertLessThan(deck.scrollPositionForTesting, 0.0)
        deck.stepSpringSimulationForTesting(steps: 180, dt: 1.0 / 120.0)
        XCTAssertEqual(deck.focusedIndexForTesting, 0)
        XCTAssertEqual(deck.scrollPositionForTesting, 0.0, accuracy: 0.01)

        popAllNavigationStacks(under: coordinator)
        await settle(seconds: 0.20)
    }

    // MARK: - Sim Test 13: V10 Orientation Normalization, ClearLogo Optical Inversion, Guide Removal, Abnormal SitePicker & Privacy Dual-Profile

    func testSim13_V10OrientationClearLogoAbnormalPickerAndPrivacyDualProfile() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let storage = AppStateStore.shared.storage
        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevPrivacyUnlocked = AppStateStore.shared.isPrivacySpaceUnlocked
        let prevStoragePrivate = storage.isPrivateSpaceActive
        let prevPublicPrefs = storage.publicPreferences()
        let prevPrivatePrefs = storage.privatePreferences()
        let prevOverrides = storage.siteOverrides()
        let prevRemoved = storage.pickerRemovedSites()
        let prevOrder = storage.pickerSiteOrder()
        let prevSiteHealth = storage.siteHealthResults()
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        let prevWindowStyle = window.overrideUserInterfaceStyle

        defer {
            if let presented = window.rootViewController?.presentedViewController {
                presented.dismiss(animated: false)
            }
            AppStateStore.shared.lockPrivacySpace()
            storage.setActiveSpace(isPrivate: false)
            storage.updatePublicPreferences { $0 = prevPublicPrefs }
            storage.updatePrivatePreferences { $0 = prevPrivatePrefs }
            storage.saveSiteOverrides(prevOverrides)
            storage.savePickerRemovedSites(prevRemoved)
            storage.savePickerSiteOrder(prevOrder)
            storage.saveSiteHealthResults(prevSiteHealth)
            if prevPrivacyUnlocked || prevStoragePrivate {
                AppStateStore.shared.unlockPrivacySpace()
                storage.setActiveSpace(isPrivate: prevStoragePrivate)
            } else {
                storage.setActiveSpace(isPrivate: false)
            }
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.overrideUserInterfaceStyle = prevWindowStyle
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }

        func makeTransparentLogoImage(inkColor: UIColor, size: CGSize = CGSize(width: 320, height: 96)) throws -> UIImage {
            let fmt = UIGraphicsImageRendererFormat.default()
            fmt.scale = 1.0
            fmt.opaque = false
            let rendered = UIGraphicsImageRenderer(size: size, format: fmt).image { ctx in
                inkColor.setFill()
                ctx.fill(CGRect(x: 48, y: 24, width: size.width - 96, height: size.height - 48))
            }
            let png = try XCTUnwrap(rendered.pngData(), "Failed to encode synthetic transparent ClearLogo PNG")
            return try XCTUnwrap(UIImage(data: png, scale: 1.0), "Failed to decode synthetic transparent ClearLogo PNG")
        }

        func samplePixelRgba(_ image: UIImage, x: Int, y: Int) -> (r: CGFloat, g: CGFloat, b: CGFloat, a: CGFloat)? {
            guard let cg = image.cgImage,
                  x >= 0, x < cg.width,
                  y >= 0, y < cg.height
            else {
                return nil
            }
            let width = cg.width
            let height = cg.height
            let bytesPerRow = width * 4
            var pixels = [UInt8](repeating: 0, count: bytesPerRow * height)
            let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
            guard let ctx = CGContext(
                data: &pixels,
                width: width,
                height: height,
                bitsPerComponent: 8,
                bytesPerRow: bytesPerRow,
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: bitmapInfo
            ) else {
                return nil
            }
            ctx.setBlendMode(.copy)
            ctx.draw(cg, in: CGRect(x: 0, y: 0, width: width, height: height))
            let offset = (y * width + x) * 4
            let a = CGFloat(pixels[offset + 3]) / 255.0
            guard a > 0.001 else {
                return (0.0, 0.0, 0.0, 0.0)
            }
            let r = min(max(CGFloat(pixels[offset]) / (255.0 * a), 0.0), 1.0)
            let g = min(max(CGFloat(pixels[offset + 1]) / (255.0 * a), 0.0), 1.0)
            let b = min(max(CGFloat(pixels[offset + 2]) / (255.0 * a), 0.0), 1.0)
            return (r, g, b, a)
        }

        AppStateStore.shared.lockPrivacySpace()
        storage.setActiveSpace(isPrivate: false)
        AppStateStore.shared.isSimulatorDemoMode = true

        // 1. Track 1 (PosterImageLoader): Schema v3 Key, Douban Rexxar index==0 Portrait Strict Gate & Orientation .up Normalization
        XCTAssertEqual(
            PosterImageLoader.keyArtCacheSchemaV3UserDefaultsKey,
            "marco.poster.keyart_cache_schema_v3",
            "Key-art cache schema v3 UserDefaults key must match contract"
        )
        let sampleKey = PosterImageLoader.textlessKeyArtCacheKeyForTesting(
            title: "星际穿越",
            year: "2014",
            preferPortrait: true
        )
        let diskKey = PosterImageLoader.textlessDiskCacheKeyForTesting(sampleKey)
        XCTAssertTrue(
            diskKey.hasPrefix("textless_v3|"),
            "Textless disk cache key must use textless_v3| namespace (got \(diskKey))"
        )

        let rexxarPortraitJson: [String: Any] = [
            "photos": [
                [
                    "image": [
                        "large": [
                            "url": "https://cdn.marco.test/douban_official_main_portrait.jpg",
                            "width": 1000,
                            "height": 1500,
                        ],
                    ],
                ],
                [
                    "image": [
                        "large": [
                            "url": "https://cdn.marco.test/douban_huge_secondary_portrait.jpg",
                            "width": 2400,
                            "height": 3600,
                        ],
                    ],
                ],
            ],
        ]
        let portraitUrls = PosterImageLoader.extractDoubanRexxarPhotoUrlsForTesting(
            from: rexxarPortraitJson,
            preferPortrait: true
        )
        XCTAssertEqual(
            portraitUrls,
            ["https://cdn.marco.test/douban_official_main_portrait.jpg"],
            "Douban Rexxar portrait extraction must return ONLY index==0 official portrait poster even when index==1 has larger pixel area"
        )

        let rexxarLandscapeFirstJson: [String: Any] = [
            "photos": [
                [
                    "image": [
                        "large": [
                            "url": "https://cdn.marco.test/douban_landscape_first.jpg",
                            "width": 1920,
                            "height": 1080,
                        ],
                    ],
                ],
                [
                    "image": [
                        "large": [
                            "url": "https://cdn.marco.test/douban_portrait_second.jpg",
                            "width": 1200,
                            "height": 1800,
                        ],
                    ],
                ],
            ],
        ]
        let landscapeFirstUrls = PosterImageLoader.extractDoubanRexxarPhotoUrlsForTesting(
            from: rexxarLandscapeFirstJson,
            preferPortrait: true
        )
        XCTAssertTrue(
            landscapeFirstUrls.isEmpty,
            "Douban Rexxar portrait extraction must return [] when index==0 is landscape"
        )

        let posterFmt = UIGraphicsImageRendererFormat.default()
        posterFmt.scale = 1.0
        posterFmt.opaque = true
        let syntheticPoster = UIGraphicsImageRenderer(size: CGSize(width: 240, height: 360), format: posterFmt).image { ctx in
            UIColor(red: 0.14, green: 0.24, blue: 0.42, alpha: 1.0).setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 240, height: 360))
        }
        let syntheticJpegData = try XCTUnwrap(syntheticPoster.jpegData(compressionQuality: 0.90))
        let decodedJpeg = try XCTUnwrap(
            PosterImageLoader.decodeDownsampledImageForTesting(
                from: syntheticJpegData,
                maxPixelDimension: 512,
                scale: 2.0
            ),
            "decodeDownsampledImageForTesting must decode valid synthetic JPEG"
        )
        XCTAssertEqual(
            decodedJpeg.imageOrientation,
            .up,
            "Decoded JPEG imageOrientation must be normalized to .up"
        )
        let syntheticPngData = try XCTUnwrap(syntheticPoster.pngData())
        let decodedPng = try XCTUnwrap(
            PosterImageLoader.decodeDownsampledImageForTesting(
                from: syntheticPngData,
                maxPixelDimension: 512,
                scale: 2.0
            ),
            "decodeDownsampledImageForTesting must decode valid synthetic PNG"
        )
        XCTAssertEqual(
            decodedPng.imageOrientation,
            .up,
            "Decoded PNG imageOrientation must be normalized to .up"
        )

        // 2. Track 2 (CinemaDepthTitleView + VideoDetailViewController + SplitMiniPlayerViewController)
        let blackInkLogo = try makeTransparentLogoImage(
            inkColor: UIColor(red: 8.0 / 255.0, green: 8.0 / 255.0, blue: 8.0 / 255.0, alpha: 1.0)
        )
        let blackCg = try XCTUnwrap(blackInkLogo.cgImage)
        let blackMetrics = CinemaDepthTitleView.analyzeLogoColorMetrics(cgImage: blackCg)
        XCTAssertLessThan(blackMetrics.p90Luminance, 0.30, "Pure black #080808 logo must have p90Luminance < 0.30")
        XCTAssertLessThan(blackMetrics.averageChroma, 0.16, "Pure black #080808 logo must have averageChroma < 0.16")
        XCTAssertEqual(
            CinemaDepthTitleView.classifyDarkBackdropTreatment(metrics: blackMetrics),
            .monochromeDarkInvert,
            "Pure black monochrome logo must classify as .monochromeDarkInvert"
        )

        let titleHostVC = UIViewController()
        titleHostVC.overrideUserInterfaceStyle = .dark
        let titleView = CinemaDepthTitleView(frame: CGRect(x: 0, y: 0, width: 320, height: 96))
        titleView.adaptsToInterfaceStyle = false
        titleHostVC.view.addSubview(titleView)
        _ = await mountInWindow(
            titleHostVC,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        titleView.frame = CGRect(x: 24, y: 120, width: 320, height: 96)
        titleView.applyClearLogoForTesting(blackInkLogo)
        window.layoutIfNeeded()

        let displayedDarkLogo = try XCTUnwrap(titleView.displayedLogoImageForTesting)
        let originalBlackLogo = try XCTUnwrap(titleView.originalLogoImageForTesting)
        XCTAssertTrue(
            displayedDarkLogo !== originalBlackLogo,
            "Monochrome black ClearLogo on dark Hero (adaptsToInterfaceStyle=false) must swap to warm-white inverted image"
        )
        let centerPixel = try XCTUnwrap(samplePixelRgba(displayedDarkLogo, x: 160, y: 48))
        let centerLuminance = 0.2126 * centerPixel.r + 0.7152 * centerPixel.g + 0.0722 * centerPixel.b
        XCTAssertGreaterThan(centerPixel.a, 0.90, "Opaque center pixel must preserve alpha")
        XCTAssertGreaterThan(
            centerLuminance,
            0.90,
            "Warm-white inverted ClearLogo center pixel luminance must exceed 0.90 (got \(centerLuminance))"
        )
        let cornerPixel = try XCTUnwrap(samplePixelRgba(displayedDarkLogo, x: 2, y: 2))
        XCTAssertEqual(cornerPixel.a, 0.0, accuracy: 0.01, "Transparent corner pixel must remain alpha 0")

        titleHostVC.overrideUserInterfaceStyle = .light
        titleView.overrideUserInterfaceStyle = .light
        window.layoutIfNeeded()
        titleView.adaptsToInterfaceStyle = true
        await settle(seconds: 0.05)
        let displayedLightLogo = try XCTUnwrap(titleView.displayedLogoImageForTesting)
        XCTAssertTrue(
            displayedLightLogo === originalBlackLogo,
            "Light trait with adaptsToInterfaceStyle=true must revert to original black ink ClearLogo"
        )

        let navyInkLogo = try makeTransparentLogoImage(
            inkColor: UIColor(red: 13.0 / 255.0, green: 27.0 / 255.0, blue: 76.0 / 255.0, alpha: 1.0)
        )
        let navyCg = try XCTUnwrap(navyInkLogo.cgImage)
        let navyMetrics = CinemaDepthTitleView.analyzeLogoColorMetrics(cgImage: navyCg)
        XCTAssertEqual(
            CinemaDepthTitleView.classifyDarkBackdropTreatment(metrics: navyMetrics),
            .darkColorBoostAndGlow,
            "Deep navy #0D1B4C colored logo must classify as .darkColorBoostAndGlow"
        )
        titleHostVC.overrideUserInterfaceStyle = .dark
        titleView.overrideUserInterfaceStyle = .dark
        titleView.adaptsToInterfaceStyle = false
        window.layoutIfNeeded()
        titleView.applyClearLogoForTesting(navyInkLogo)
        XCTAssertEqual(titleView.currentLogoTreatmentForTesting, .darkColorBoostAndGlow)
        XCTAssertGreaterThan(
            titleView.logoInnerHaloShadowOpacityForTesting,
            0.5,
            "Deep colored logo on dark backdrop must activate dual-layer soft white edge glow (inner halo opacity > 0.5)"
        )

        // Mount VideoDetailViewController in Light Mode and verify atmosphere banner override styles
        MarcoThemeManager.shared.apply(.light, animated: false, persist: false)
        window.overrideUserInterfaceStyle = .light
        let lightDetailVC = VideoDetailViewController(
            store: AppStateStore.shared,
            site: SimulatorDemoFixtures.demoSite,
            video: SimulatorDemoFixtures.featuredVideo
        )
        lightDetailVC.overrideUserInterfaceStyle = .light
        let lightDetailNav = UINavigationController(rootViewController: lightDetailVC)
        lightDetailNav.overrideUserInterfaceStyle = .light
        _ = await mountInWindow(
            lightDetailNav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.25)
        window.layoutIfNeeded()

        lightDetailVC.showStatusBannerForTesting("正在拉取聚合片源…", showActions: true)
        lightDetailVC.showNoticeBannerForTesting("当前为主站直连线路", showAction: true)
        lightDetailVC.updateAtmosphereInkForTesting(0.0)
        XCTAssertEqual(
            lightDetailVC.statusBannerOverrideStyleForTesting,
            .dark,
            "Over dark cinema backdrop (fadeProgress=0.0), status banner must enforce .dark override in Light Mode"
        )
        XCTAssertEqual(
            lightDetailVC.noticeBannerOverrideStyleForTesting,
            .dark,
            "Over dark cinema backdrop (fadeProgress=0.0), notice banner must enforce .dark override in Light Mode"
        )

        lightDetailVC.updateAtmosphereInkForTesting(1.0)
        XCTAssertEqual(
            lightDetailVC.overrideUserInterfaceStyle,
            .dark,
            "V21 VideoDetailViewController must remain permanently fixed .dark cinema polarity even inside a Light Mode host window"
        )
        XCTAssertEqual(
            lightDetailVC.statusBannerOverrideStyleForTesting,
            .dark,
            "V21 fixed dark cinema VideoDetailViewController keeps status banner in .dark polarity across all scroll positions"
        )
        XCTAssertEqual(
            lightDetailVC.noticeBannerOverrideStyleForTesting,
            .dark,
            "V21 fixed dark cinema VideoDetailViewController keeps notice banner in .dark polarity across all scroll positions"
        )

        // Verify SplitMiniPlayerViewController enforces V21 fixed dark cinema polarity with luminous legible ink
        let lightStage2VC = SplitMiniPlayerViewController(
            store: AppStateStore.shared,
            site: SimulatorDemoFixtures.demoSite,
            video: SimulatorDemoFixtures.featuredVideo
        )
        let lightStage2Nav = UINavigationController(rootViewController: lightStage2VC)
        lightStage2Nav.overrideUserInterfaceStyle = .light
        _ = await mountInWindow(
            lightStage2Nav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.20)
        XCTAssertEqual(
            lightStage2VC.overrideUserInterfaceStyle,
            .dark,
            "V21 SplitMiniPlayerViewController must enforce fixed .dark cinema polarity even inside a Light Mode host window"
        )
        lightStage2VC.showNoticeBannerForTesting("深色影院小窗提示横幅可读性验证", showAction: true)
        XCTAssertFalse(lightStage2VC.noticeBannerCardForTesting.isHidden)
        XCTAssertEqual(lightStage2VC.noticeLabelForTesting.text, "深色影院小窗提示横幅可读性验证")
        var nr: CGFloat = 0.0
        var ng: CGFloat = 0.0
        var nb: CGFloat = 0.0
        var na: CGFloat = 0.0
        lightStage2VC.noticeLabelForTesting.textColor
            .resolvedColor(with: lightStage2VC.traitCollection)
            .getRed(&nr, green: &ng, blue: &nb, alpha: &na)
        let noticeInkLuma = 0.2126 * nr + 0.7152 * ng + 0.0722 * nb
        XCTAssertGreaterThan(
            noticeInkLuma,
            0.60,
            "V21 fixed-dark SplitMiniPlayerViewController notice banner text must render crisp luminous light ink (luma=\(noticeInkLuma))"
        )

        // 3. Track 3 (VideoDetailViewController Guide Source Removal)
        let guideSite = CmsSite(
            key: "guide_qr",
            name: "片单 | <修复夸父扫码>",
            type: 3,
            api: "csp_Douban"
        )
        XCTAssertTrue(guideSite.isGuideOrDirectorySite, "guide_qr must be classified as guide/directory site")
        let guideDetailVC = VideoDetailViewController(
            store: AppStateStore.shared,
            site: guideSite,
            video: SimulatorDemoFixtures.featuredVideo
        )
        XCTAssertFalse(
            guideDetailVC.aggregatedSourcesForTesting.contains(where: { $0.site.key == "guide_qr" }),
            "Guide/directory placeholder site guide_qr must NOT appear in VideoDetailViewController aggregatedSources"
        )

        // 4. Track 4 (SitePickerViewController): Leading Circle Multi-Select, Abnormal Filter & Only Available
        storage.saveSiteOverrides([:])
        storage.savePickerRemovedSites([])
        storage.savePickerSiteOrder([])
        storage.saveSiteHealthResults([:])
        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        window.overrideUserInterfaceStyle = .dark

        var didInvokeSiteSelection = false
        let sitePicker = SitePickerViewController(store: AppStateStore.shared) { _ in
            didInvokeSiteSelection = true
        }
        let sitePickerNav = UINavigationController(rootViewController: sitePicker)
        _ = await mountInWindow(
            sitePickerNav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.25)
        window.layoutIfNeeded()

        let demoSites = SimulatorDemoFixtures.sites
        XCTAssertEqual(demoSites.count, 2, "Expected 2 simulator demo sites")
        let firstKey = demoSites[0].key
        let secondKey = demoSites[1].key

        await sitePicker.startProbeForTesting { site in
            if site.key == firstKey {
                return .unreachable(reason: "HTTP 502")
            }
            return .healthy(latencyMs: 120, count: 15)
        }
        await settle(seconds: 0.20)
        window.layoutIfNeeded()

        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.sitepicker.filter_abnormal_button", in: sitePicker.view),
            "SitePickerViewController must mount marco.sitepicker.filter_abnormal_button"
        )

        XCTAssertFalse(sitePicker.isMultiSelectModeForTesting)
        sitePicker.tapLeadingSelectButtonForTesting(section: 0, row: 0)
        await settle(seconds: 0.15)
        XCTAssertTrue(
            sitePicker.isMultiSelectModeForTesting,
            "Tapping leading circle in normal mode must activate multi-select mode"
        )
        XCTAssertEqual(
            sitePicker.selectedBatchCountForTesting,
            1,
            "Tapping leading circle on row 0 must select 1 site"
        )
        XCTAssertFalse(
            didInvokeSiteSelection,
            "Tapping leading circle must NOT select/switch site"
        )
        XCTAssertTrue(
            sitePicker.view.window === window && sitePickerNav.topViewController === sitePicker,
            "Tapping leading circle must NOT dismiss SitePickerViewController"
        )

        sitePicker.setMultiSelectModeForTesting(false)
        await settle(seconds: 0.10)
        XCTAssertFalse(sitePicker.isMultiSelectModeForTesting)

        _ = sitePicker.toggleAbnormalFilterForTesting()
        XCTAssertTrue(sitePicker.isOnlyAbnormalFilterActiveForTesting)
        XCTAssertEqual(
            sitePicker.visibleEnabledSiteKeysForTesting,
            [firstKey],
            "Abnormal filter must isolate ONLY the probed unreachable site"
        )

        _ = sitePicker.toggleAbnormalFilterForTesting()
        XCTAssertFalse(sitePicker.isOnlyAbnormalFilterActiveForTesting)
        XCTAssertEqual(
            sitePicker.visibleEnabledSiteKeysForTesting.count,
            2,
            "Disabling abnormal filter must restore both demo sites"
        )

        sitePicker.setOnlyAvailableForTesting(true)
        XCTAssertEqual(
            sitePicker.visibleEnabledSiteKeysForTesting,
            [secondKey],
            "仅看可用 filter must hide probed unreachable site and retain healthy site"
        )
        sitePicker.setOnlyAvailableForTesting(false)
        XCTAssertEqual(sitePicker.visibleEnabledSiteKeysForTesting.count, 2)

        // 5. Track 5 (Privacy Dual-Profile + Settings Banner + One-Click Import Outer Settings)
        AppStateStore.shared.lockPrivacySpace()
        storage.setActiveSpace(isPrivate: false)
        AppStateStore.shared.applyThemeMode(.light, animated: false)
        storage.updatePublicPreferences { prefs in
            prefs.homeSectionHidden = ["disc_weekly"]
            prefs.appThemeMode = .light
        }
        storage.updatePrivatePreferences { prefs in
            prefs.homeSectionHidden = []
            prefs.appThemeMode = .dark
        }

        AppStateStore.shared.unlockPrivacySpace()
        await settle(seconds: 0.15)
        XCTAssertTrue(AppStateStore.shared.isPrivacySpaceUnlocked)
        XCTAssertTrue(
            storage.isPrivateSpaceActive,
            "Unlocking Privacy Space must switch storage into active private space"
        )
        XCTAssertEqual(
            storage.preferences().homeSectionHidden,
            [],
            "Private space preferences must start isolated from outer homeSectionHidden"
        )

        let settingsVC = SettingsSplitViewController(store: AppStateStore.shared)
        let settingsNav = UINavigationController(rootViewController: settingsVC)
        _ = await mountInWindow(
            settingsNav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.25)
        window.layoutIfNeeded()
        settingsVC.view.layoutIfNeeded()

        XCTAssertEqual(
            settingsVC.settingsGroupCountForTesting,
            4,
            "SettingsSplitViewController must keep exactly 4 grouped sections when Privacy header banner is mounted"
        )
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.privacy.import_outer_settings_button", in: settingsVC.view),
            "SettingsSplitViewController must mount marco.privacy.import_outer_settings_button in header when Privacy Space is unlocked"
        )

        let importResult = try AppStateStore.shared.importOuterSettingsIntoPrivacySpace(scope: .allSettingsOnly)
        XCTAssertEqual(importResult.scope, .allSettingsOnly)
        XCTAssertEqual(
            storage.privatePreferences().homeSectionHidden,
            ["disc_weekly"],
            "One-click import (.allSettingsOnly) must copy outer homeSectionHidden into Privacy Space"
        )
        XCTAssertEqual(
            storage.privatePreferences().appThemeMode,
            .light,
            "One-click import (.allSettingsOnly) must copy outer light theme into Privacy Space"
        )

        storage.updatePreferences { prefs in
            prefs.homeSectionHidden = ["hero", "continue"]
        }
        XCTAssertEqual(storage.privatePreferences().homeSectionHidden, ["hero", "continue"])

        AppStateStore.shared.lockPrivacySpace()
        await settle(seconds: 0.15)
        window.layoutIfNeeded()

        XCTAssertFalse(AppStateStore.shared.isPrivacySpaceUnlocked)
        XCTAssertFalse(
            storage.isPrivateSpaceActive,
            "Locking Privacy Space must restore storage to outer public space"
        )
        XCTAssertEqual(
            storage.preferences().homeSectionHidden,
            ["disc_weekly"],
            "Mutating private homeSectionHidden must NOT alter outer space homeSectionHidden"
        )
        XCTAssertEqual(
            storage.publicPreferences().homeSectionHidden,
            ["disc_weekly"],
            "Outer publicPreferences.homeSectionHidden must remain intact after Privacy Space mutations"
        )
        XCTAssertNil(
            findView(accessibilityIdentifier: "marco.privacy.import_outer_settings_button", in: settingsVC.view),
            "Locking Privacy Space must remove marco.privacy.import_outer_settings_button from Settings header"
        )
    }

    // MARK: - Sim Test 14: V11 VPN Toggle Self-Healing Covers, Channel Isolation & Depot Switch Hard Timeout Recovery

    func testSim14VpnToggleSelfHealingCoversAndSwitchRecovery() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame

        defer {
            if let presented = window.rootViewController?.presentedViewController {
                presented.dismiss(animated: false)
            }
            NetworkPathTransitionCoordinator.shared.restoreLiveSamplingForTesting()
            TmdbNetworkCoordinator.shared.resetCircuitBreakers()
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }

        func makeSyntheticPoster(color: UIColor, size: CGSize = CGSize(width: 120, height: 180)) -> UIImage {
            let fmt = UIGraphicsImageRendererFormat.default()
            fmt.scale = 1.0
            fmt.opaque = true
            return UIGraphicsImageRenderer(size: size, format: fmt).image { ctx in
                color.setFill()
                ctx.fill(CGRect(origin: .zero, size: size))
            }
        }

        // 1. PosterImageLoader: memory warning preserves standardMemoryCache, .visibleCard == 12 slots,
        //    overseas TMDB isolated to 3 slots (never starves domestic covers), generic attempts <= 3,
        //    and VPN ON -> OFF atomically rotates all 4 URLSession pools.
        let keepAliveUrl = "https://poster.marco.test/v11_keep_alive_cover.jpg"
        let keepAliveImage = makeSyntheticPoster(color: .systemIndigo)
        PosterImageLoader.shared.storeMemoryImageForTesting(
            keepAliveImage,
            urlString: keepAliveUrl,
            isPrivate: false,
            preferHighRes: false,
            maxPixelDimension: 540
        )
        XCTAssertNotNil(
            PosterImageLoader.shared.cachedImage(urlString: keepAliveUrl, maxPixelDimension: 540),
            "Sanity: stored poster must hit standardMemoryCache"
        )

        NotificationCenter.default.post(name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
        await settle(seconds: 0.08)
        XCTAssertTrue(
            PosterImageLoader.shared.cachedImage(urlString: keepAliveUrl, maxPixelDimension: 540) === keepAliveImage,
            "V11 Zero-Loss Guard: didReceiveMemoryWarningNotification must NOT wipe standardMemoryCache"
        )

        XCTAssertEqual(PosterImageLoader.shared.visibleCardMaxConcurrencyForTesting, 12)
        XCTAssertEqual(PosterImageLoader.shared.tmdbOverseasMaxConcurrencyForTesting, 3)
        XCTAssertTrue(PosterImageLoader.isOverseasTmdbHost("https://image.tmdb.org/t/p/w500/abc.jpg"))
        XCTAssertTrue(PosterImageLoader.isOverseasTmdbHost("https://api.themoviedb.org/3/movie/1"))
        XCTAssertFalse(PosterImageLoader.isOverseasTmdbHost("https://img3.doubanio.com/view/photo/m_ratio_poster/public/p1.jpg"))

        let genericAttempts = PosterImageLoader.buildFetchAttempts(
            rawUrlString: "https://generic-cms.marco.test/posters/film.jpg"
        )
        XCTAssertGreaterThanOrEqual(genericAttempts.count, 2)
        XCTAssertLessThanOrEqual(genericAttempts.count, 3, "Generic CMS anti-hotlink chain must be capped at 3 high-hit attempts")

        // Prove 5 slow overseas TMDB tasks (capped at 3 slots) NEVER starve 6 concurrent domestic cards
        let domesticStart = CFAbsoluteTimeGetCurrent()
        let slowTmdbTasks: [Task<Void, Never>] = (0..<5).map { _ in
            Task.detached {
                _ = await PosterImageLoader.shared.runScheduledForTesting(
                    priority: .visibleCard,
                    isTmdbOverseas: true
                ) { () async -> Int? in
                    try? await Task.sleep(nanoseconds: 900_000_000)
                    return 1
                }
            }
        }
        try await Task.sleep(nanoseconds: 50_000_000)
        let domesticCompletedCount: Int = await withTaskGroup(of: Int.self) { group in
            for idx in 0..<6 {
                group.addTask {
                    let value = await PosterImageLoader.shared.runScheduledForTesting(
                        priority: .visibleCard,
                        isTmdbOverseas: false
                    ) { () async -> Int? in
                        idx
                    }
                    return value == nil ? 0 : 1
                }
            }
            var total = 0
            for await c in group { total += c }
            return total
        }
        let domesticElapsed = CFAbsoluteTimeGetCurrent() - domesticStart
        for task in slowTmdbTasks { task.cancel() }
        XCTAssertEqual(domesticCompletedCount, 6)
        XCTAssertLessThan(domesticElapsed, 0.5, "Slow overseas TMDB tasks must NEVER starve domestic visibleCard slots")

        // Simulate VPN ON -> VPN OFF and verify all 4 PosterImageLoader URLSessions rotate while memory cache stays intact
        let vpnOnSnap = NetworkEnvironmentSnapshot(
            isSatisfied: true,
            activeTunnelInterfaces: ["utun4"],
            primaryInterfaceNames: ["en0:wifi"],
            proxyFingerprint: "http=127.0.0.1:7890",
            hasActiveSystemProxy: true
        )
        let vpnOffSnap = NetworkEnvironmentSnapshot(
            isSatisfied: true,
            activeTunnelInterfaces: [],
            primaryInterfaceNames: ["en0:wifi"],
            proxyFingerprint: "none",
            hasActiveSystemProxy: false
        )
        NetworkPathTransitionCoordinator.shared.resetForTesting(initialSnapshot: vpnOnSnap, resetGeneration: false)
        let loaderGenBefore = PosterImageLoader.shared.sessionGenerationForTesting
        let loaderIdsBefore = Set(PosterImageLoader.shared.allSessionIdentitiesForTesting)

        AppStateStore.shared.isSimulatorDemoMode = true
        AppStateStore.shared.reloadConfig()
        let homeVC = HomeViewController(store: AppStateStore.shared)
        _ = await mountInWindow(
            homeVC,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.25)
        let heroSessionBefore = homeVC.heroEnrichmentSessionIdentityForTesting

        let emitted = NetworkPathTransitionCoordinator.shared.simulateTransitionForTesting(
            to: vpnOffSnap,
            trigger: "sim14_vpn_off"
        )
        XCTAssertEqual(emitted?.kind, .vpnTurnedOff)
        await settle(seconds: 0.15)

        let loaderGenAfter = PosterImageLoader.shared.sessionGenerationForTesting
        let loaderIdsAfter = Set(PosterImageLoader.shared.allSessionIdentitiesForTesting)
        XCTAssertGreaterThan(loaderGenAfter, loaderGenBefore, "PosterImageLoader must rotate sessions on VPN OFF")
        XCTAssertTrue(loaderIdsBefore.isDisjoint(with: loaderIdsAfter), "All 4 PosterImageLoader URLSessions must be freshly rebuilt")
        XCTAssertTrue(
            PosterImageLoader.shared.cachedImage(urlString: keepAliveUrl, maxPixelDimension: 540) === keepAliveImage,
            "VPN OFF session rotation must keep standardMemoryCache intact"
        )
        XCTAssertNotEqual(
            homeVC.heroEnrichmentSessionIdentityForTesting,
            heroSessionBefore,
            "HomeViewController.heroEnrichmentSession must rotate on .marcoNetworkEnvironmentDidChange"
        )

        // 2. PosterCardCell & LandscapeCardCell zero-loss preservation on rebind + titled failure fallback + reloadArtworkIfNeeded
        let cellModelA = PosterCardModel(
            id: "v11_zero_loss_card",
            title: "星际穿越",
            subtitle: "2014 · 科幻",
            posterURL: keepAliveUrl,
            year: "2014"
        )
        let posterCell = PosterCardCell(frame: CGRect(x: 0, y: 0, width: 140, height: 260))
        posterCell.configure(with: cellModelA)
        XCTAssertTrue(posterCell.hasLoadedRealArtworkForTesting)
        XCTAssertTrue(posterCell.displayedPosterImageForTesting === keepAliveImage)
        XCTAssertFalse(posterCell.needsArtworkReload)

        // Rebind same model.id after cache miss -> MUST retain real image without flashing blank placeholder!
        let uncachedRebindModel = PosterCardModel(
            id: "v11_zero_loss_card",
            title: "星际穿越",
            subtitle: "2014 · 科幻",
            posterURL: "",
            year: "2014"
        )
        posterCell.configure(with: uncachedRebindModel)
        XCTAssertTrue(posterCell.hasLoadedRealArtworkForTesting, "Same-ID rebind must keep hasLoadedRealArtwork == true")
        XCTAssertTrue(
            posterCell.displayedPosterImageForTesting === keepAliveImage,
            "Same-ID rebind must NEVER flash back to a blank placeholder"
        )

        // Failed private load (no Douban backfill) -> marks needsArtworkReload = true & renders titled cinema fallback
        let failedCell = PosterCardCell(frame: CGRect(x: 0, y: 0, width: 140, height: 260))
        failedCell.configure(
            with: PosterCardModel(
                id: "v11_failed_card",
                title: "沙丘2",
                subtitle: "2024",
                posterURL: "",
                isPrivate: true
            )
        )
        await settle(seconds: 0.12)
        XCTAssertFalse(failedCell.hasLoadedRealArtworkForTesting)
        XCTAssertTrue(failedCell.needsArtworkReload, "Failed poster cell must mark needsArtworkReload = true for VPN self-healing")
        XCTAssertNotNil(failedCell.displayedPosterImageForTesting, "Failed poster cell must render titled cinema fallback instead of nil")

        PosterImageLoader.shared.storeMemoryImageForTesting(
            keepAliveImage,
            urlString: keepAliveUrl,
            isPrivate: false,
            preferHighRes: false,
            maxPixelDimension: 780
        )
        let landscapeCell = LandscapeCardCell(frame: CGRect(x: 0, y: 0, width: 240, height: 180))
        landscapeCell.configure(with: cellModelA, showPlayGlyph: true)
        XCTAssertTrue(landscapeCell.hasLoadedRealArtworkForTesting)
        XCTAssertTrue(landscapeCell.displayedPosterImageForTesting === keepAliveImage)
        landscapeCell.configure(with: uncachedRebindModel, showPlayGlyph: true)
        XCTAssertTrue(
            landscapeCell.displayedPosterImageForTesting === keepAliveImage,
            "LandscapeCardCell must also preserve loaded real artwork on same-ID rebind"
        )

        // Mount SearchViewController and FavoritesCollectionViewController to confirm safe network self-heal observer wiring
        let searchVC = SearchViewController(store: AppStateStore.shared)
        _ = await mountInWindow(searchVC, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.15)
        let favVC = FavoritesCollectionViewController(store: AppStateStore.shared)
        _ = await mountInWindow(favVC, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.15)
        NetworkPathTransitionCoordinator.shared.simulateTransitionForTesting(to: vpnOnSnap, trigger: "sim14_vpn_on")
        await settle(seconds: 0.10)

        // 3. MultiDepotPickerViewController hard UI timeout stops spinner & resets busyDepotUrl on time
        let depotA = CmsDepot(name: "高速主仓", url: "https://depot-a.marco.test/config.json")
        let depotB = CmsDepot(name: "卡死测试仓", url: "https://depot-b.marco.test/config.json")
        let multiSub = SubscriptionEntry(
            id: "v11_sim14_sub",
            name: "V11 多仓测试",
            url: depotA.url,
            warehouseUrl: "https://warehouse.marco.test/dc.json",
            activeDepotUrl: depotA.url,
            activeDepotName: depotA.name,
            depots: [depotA, depotB]
        )
        let depotPicker = MultiDepotPickerViewController(subscription: multiSub, dismissOnSwitch: false)
        depotPicker.depotSwitchUiTimeoutSeconds = 0.35
        depotPicker.depotSwitchOverrideForTesting = { _, _ in
            try await Task.sleep(nanoseconds: 10_000_000_000)
            throw CancellationError()
        }
        let depotNav = UINavigationController(rootViewController: depotPicker)
        _ = await mountInWindow(
            depotNav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.15)

        depotPicker.triggerDepotSwitchForTesting(depotB)
        XCTAssertEqual(depotPicker.busyDepotUrlForTesting, depotB.url, "Switching depot must enter busy spinner state immediately")

        await settle(seconds: 0.65)
        XCTAssertNil(
            depotPicker.busyDepotUrlForTesting,
            "MultiDepotPickerViewController hard UI timeout MUST clear busyDepotUrl on time and never spin forever"
        )
        let presentedAlert = depotNav.presentedViewController as? UIAlertController
            ?? depotPicker.presentedViewController as? UIAlertController
        XCTAssertNotNil(presentedAlert, "Timed-out depot switch must present a clear error alert")
        presentedAlert?.dismiss(animated: false)
    }

    // MARK: - V12 Simulator QA: End-to-End Emby + WebDAV + Local Media Library Entry, Browse & Playback

    private final class Sim15LoopbackServer: @unchecked Sendable {
        typealias Handler = @Sendable (String, String) -> (statusLine: String, contentType: String, body: Data)

        private let queue = DispatchQueue(label: "com.pilipala.sim15.loopback")
        private let handler: Handler
        private var listener: NWListener?
        private var connections: [NWConnection] = []

        init(handler: @escaping Handler) {
            self.handler = handler
        }

        deinit {
            stop()
        }

        func start() async throws -> UInt16 {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: .any)
            let nwListener = try NWListener(using: params)
            let port: UInt16 = try await withCheckedThrowingContinuation { cont in
                let once = MarcoOnceFlag()
                nwListener.stateUpdateHandler = { state in
                    switch state {
                    case .ready:
                        guard once.tryClaim() else { return }
                        if let p = nwListener.port?.rawValue, p > 0 {
                            cont.resume(returning: p)
                        } else {
                            cont.resume(throwing: MarcoError.networkFailure("Sim15 bind failed"))
                        }
                    case .failed(let err):
                        guard once.tryClaim() else { return }
                        cont.resume(throwing: err)
                    case .cancelled:
                        guard once.tryClaim() else { return }
                        cont.resume(throwing: MarcoError.cancelled)
                    default:
                        break
                    }
                }
                nwListener.newConnectionHandler = { [weak self] conn in
                    self?.accept(conn)
                }
                nwListener.start(queue: queue)
            }
            self.listener = nwListener
            return port
        }

        func stop() {
            for c in connections { c.cancel() }
            connections.removeAll()
            listener?.cancel()
            listener = nil
        }

        private func accept(_ conn: NWConnection) {
            connections.append(conn)
            conn.start(queue: queue)
            read(conn: conn, buf: Data())
        }

        private func read(conn: NWConnection, buf: Data) {
            conn.receive(minimumIncompleteLength: 1, maximumLength: 32_768) { [weak self] data, _, done, err in
                guard let self = self, err == nil else { conn.cancel(); return }
                var next = buf
                if let d = data { next.append(d) }
                let sep = Data("\r\n\r\n".utf8)
                if let range = next.range(of: sep) {
                    let head = String(decoding: next.subdata(in: 0..<range.lowerBound), as: UTF8.self)
                    let first = (head.components(separatedBy: "\r\n").first ?? "").split(separator: " ")
                    let method = first.count >= 1 ? String(first[0]).uppercased() : "GET"
                    let target = first.count >= 2 ? String(first[1]) : "/"
                    let rep = self.handler(method, target)
                    let respHead = "HTTP/1.1 \(rep.statusLine)\r\nContent-Type: \(rep.contentType)\r\nContent-Length: \(rep.body.count)\r\nConnection: close\r\n\r\n"
                    var wire = Data(respHead.utf8)
                    if method != "HEAD" { wire.append(rep.body) }
                    conn.send(content: wire, isComplete: true, completion: .contentProcessed { _ in conn.cancel() })
                    return
                }
                if done || next.count > 131_072 { conn.cancel(); return }
                self.read(conn: conn, buf: next)
            }
        }
    }

    func testSim15EndToEndEmbyWebDavLocalMediaLibraryBrowseAndPlay() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            if let presented = window.rootViewController?.presentedViewController {
                presented.dismiss(animated: false)
            }
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.bounds = CGRect(origin: .zero, size: prevFrame.size)
        }
        let store = AppStateStore.shared
        let storage = store.storage

        let mockServer = Sim15LoopbackServer { method, target in
            let path = target.split(separator: "?").first.map(String.init) ?? target

            // Emby endpoints
            if path == "/emby/Users/u_sim15/Views" {
                let d = (try? JSONSerialization.data(withJSONObject: [
                    "Items": [["Id": "sim15_movies", "Name": "影院电影", "CollectionType": "movies"]]
                ])) ?? Data()
                return ("200 OK", "application/json", d)
            }
            if path == "/emby/Users/u_sim15/Items/Resume" || path == "/emby/Users/u_sim15/Items/Latest" || path == "/emby/Users/u_sim15/Items" {
                let d = (try? JSONSerialization.data(withJSONObject: [
                    "Items": [["Id": "sim15_mov_1", "Name": "沙丘2", "Type": "Movie", "ProductionYear": 2024]],
                    "TotalRecordCount": 1,
                ])) ?? Data()
                return ("200 OK", "application/json", d)
            }
            if path == "/emby/Users/u_sim15/Items/sim15_mov_1" {
                let d = (try? JSONSerialization.data(withJSONObject: [
                    "Id": "sim15_mov_1",
                    "Name": "沙丘2",
                    "Type": "Movie",
                    "ProductionYear": 2024,
                    "Overview": "Simulator V12 E2E Emby Movie",
                    "MediaSources": [["Id": "ms_sim15", "Name": "4K Remux", "Container": "mkv"]],
                ])) ?? Data()
                return ("200 OK", "application/json", d)
            }
            if method == "POST" && path == "/emby/Items/sim15_mov_1/PlaybackInfo" {
                let d = (try? JSONSerialization.data(withJSONObject: [
                    "PlaySessionId": "ps_sim15_001",
                    "MediaSources": [[
                        "Id": "ms_sim15",
                        "Protocol": "File",
                        "Container": "mkv",
                        "SupportsDirectStream": true,
                        "MediaStreams": [
                            ["Type": "Audio", "Index": 1, "Codec": "truehd"],
                            [
                                "Type": "Subtitle",
                                "Index": 2,
                                "Codec": "ass",
                                "DisplayTitle": "简体中文 ASS",
                                "IsExternal": true,
                                "DeliveryUrl": "/Videos/sim15_mov_1/ms_sim15/Subtitles/2/0/Stream.ass",
                            ],
                        ],
                    ]],
                ])) ?? Data()
                return ("200 OK", "application/json", d)
            }

            // WebDAV endpoints
            if method == "PROPFIND" && (path == "/dav/" || path == "/dav") {
                let xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response><D:href>/dav/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
                  <D:response><D:href>/dav/%E7%BB%8F%E5%85%B8%E7%94%B5%E5%BD%B1/</D:href><D:propstat><D:prop><D:displayname>经典电影</D:displayname><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
                  <D:response><D:href>/dav/Blade.S01E01.mkv</D:href><D:propstat><D:prop><D:displayname>Blade.S01E01.mkv</D:displayname><D:getcontentlength>4096</D:getcontentlength><D:resourcetype/></D:prop></D:propstat></D:response>
                  <D:response><D:href>/dav/Blade.S01E01.ass</D:href><D:propstat><D:prop><D:displayname>Blade.S01E01.ass</D:displayname><D:resourcetype/></D:prop></D:propstat></D:response>
                </D:multistatus>
                """
                return ("207 Multi-Status", "application/xml; charset=utf-8", Data(xml.utf8))
            }
            if method == "PROPFIND" && path.contains("%E7%BB%8F%E5%85%B8") {
                let xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response><D:href>/dav/%E7%BB%8F%E5%85%B8%E7%94%B5%E5%BD%B1/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
                  <D:response><D:href>/dav/%E7%BB%8F%E5%85%B8%E7%94%B5%E5%BD%B1/Classic.mp4</D:href><D:propstat><D:prop><D:displayname>Classic.mp4</D:displayname><D:getcontentlength>2048</D:getcontentlength><D:resourcetype/></D:prop></D:propstat></D:response>
                </D:multistatus>
                """
                return ("207 Multi-Status", "application/xml; charset=utf-8", Data(xml.utf8))
            }
            return ("404 Not Found", "text/plain", Data("not found".utf8))
        }

        let port = try await mockServer.start()
        defer { mockServer.stop() }

        // Create temp local media file + sibling .srt
        let localDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("marco-sim15-local-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: localDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: localDir) }

        let localMp4 = localDir.appendingPathComponent("SimLocalMovie.mp4")
        let localSrt = localDir.appendingPathComponent("SimLocalMovie.srt")
        try Data("SIM15_LOCAL_MP4".utf8).write(to: localMp4)
        try Data("1\n00:00:00,000 --> 00:00:02,000\nHello Sim15\n".utf8).write(to: localSrt)

        // Mount Emby, WebDAV, and Local Security-Scoped video library
        let embyKey = "sim15_emby"
        let davKey = "sim15_dav"
        let localKey = "sim15_local"

        let embyAcc = EmbyAccount(
            key: embyKey,
            label: "Sim15 Emby",
            baseUrl: "http://127.0.0.1:\(port)/emby",
            username: "tester",
            userId: "u_sim15",
            accessToken: "",
            deviceId: storage.embyDeviceId()
        )
        storage.upsertEmbyAccount(embyAcc)
        storage.setEmbyAccessToken("sim15_emby_tok", forAccountId: embyAcc.id)

        let davAcc = MediaLibraryAccount(
            kind: .webdav,
            key: davKey,
            label: "Sim15 WebDAV",
            baseUrl: "http://127.0.0.1:\(port)/dav",
            path: "/",
            username: "davuser"
        )
        storage.upsertMediaLibraryAccount(davAcc)
        try? storage.setMediaLibrarySecret("davpass", for: davAcc)

        let localAcc = storage.upsertLocalImportedFiles([localMp4], accountKey: localKey, label: "Sim15 本机影视", isPrivate: false)
        store.reloadConfig()

        defer {
            storage.deleteEmbyAccount(key: embyKey)
            storage.deleteMediaLibraryAccount(kind: .webdav, key: davKey)
            storage.deleteMediaLibraryAccount(kind: .local, key: localKey)
            store.reloadConfig()
        }

        // 1. HomeViewController displays mounted resource libraries strip (`我的资源库`)
        let homeVC = HomeViewController(store: store)
        _ = await mountInWindow(homeVC, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.20)
        XCTAssertGreaterThanOrEqual(homeVC.mountedMediaLibraryCountForTesting, 3, "Home must surface mounted Emby + WebDAV + Local libraries")

        // 2. AddResourceLibraryViewController displays accurate green mounted count badges
        let wizardVC = AddResourceLibraryViewController(store: store)
        _ = await mountInWindow(UINavigationController(rootViewController: wizardVC), window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.15)
        XCTAssertGreaterThanOrEqual(wizardVC.badgeCountForTesting(kind: .emby), 1)
        XCTAssertGreaterThanOrEqual(wizardVC.badgeCountForTesting(kind: .webdav), 1)
        XCTAssertGreaterThanOrEqual(wizardVC.badgeCountForTesting(kind: .local), 1)

        // 3. MediaLibrarySettingsViewController tapping an Emby entry directly pushes NetdiskAndMediaBrowserViewController
        let mediaSettingsVC = MediaLibrarySettingsViewController(store: store)
        let settingsNav = UINavigationController(rootViewController: mediaSettingsVC)
        _ = await mountInWindow(settingsNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.15)
        mediaSettingsVC.tableView(mediaSettingsVC.tableView, didSelectRowAt: IndexPath(row: 0, section: 1))
        await settle(seconds: 0.25)
        XCTAssertTrue(
            settingsNav.topViewController is NetdiskAndMediaBrowserViewController,
            "Tapping a configured library in MediaLibrarySettingsViewController MUST enter NetdiskAndMediaBrowserViewController directly"
        )

        // 4. End-to-end CmsClient browse + folder drill-down + playback resolution across Emby, WebDAV, and Local
        let embySite = store.makeMediaLibrarySite(forEmby: embyAcc)
        let embyHome = try await store.cmsClient.fetchHome(site: embySite, storage: storage)
        XCTAssertTrue(embyHome.categories.contains(where: { $0.id == "sim15_movies" }))
        let embyDetail = try await store.cmsClient.fetchDetail(
            site: embySite,
            video: CmsVideo(id: "sim15_mov_1", title: "沙丘2"),
            storage: storage
        )
        let embyEp = try XCTUnwrap(embyDetail.lines.first?.episodes.first)
        let embyResolved = try await store.cmsClient.resolvePlayableStream(
            site: embySite,
            lineName: embyDetail.lines.first?.name ?? "Emby",
            episode: embyEp,
            storage: storage
        )
        XCTAssertTrue(embyResolved.originalUrl.contains("/emby/Videos/sim15_mov_1/stream.mkv?"))
        XCTAssertTrue(embyResolved.subtitleUrls.contains(where: { $0.contains("Stream.ass") }))
        XCTAssertEqual(embyResolved.embyPlaybackSession?.playSessionId, "ps_sim15_001")

        let davSite = store.makeMediaLibrarySite(forMediaAccount: davAcc)
        let davHome = try await store.cmsClient.fetchHome(site: davSite, storage: storage)
        let davFolder = try XCTUnwrap(davHome.listing.videos.first(where: { $0.tag == ExternalMediaLibraryDispatcher.folderTag }))
        XCTAssertEqual(davFolder.title, "经典电影")
        let drilled = try await store.cmsClient.fetchCategory(
            site: davSite,
            categoryId: davFolder.id,
            page: 1,
            filters: [:],
            storage: storage
        )
        XCTAssertTrue(drilled.videos.contains(where: { $0.title.contains("Classic") }))

        let localSite = store.makeMediaLibrarySite(forMediaAccount: localAcc)
        let localHome = try await store.cmsClient.fetchHome(site: localSite, storage: storage)
        let localVideo = try XCTUnwrap(localHome.listing.videos.first)
        let localDetail = try await store.cmsClient.fetchDetail(site: localSite, video: localVideo, storage: storage)
        let localEp = try XCTUnwrap(localDetail.lines.first?.episodes.first)
        let localResolved = try await store.cmsClient.resolvePlayableStream(
            site: localSite,
            lineName: "本机影视",
            episode: localEp,
            storage: storage
        )
        XCTAssertTrue(localResolved.playableUrl.isFileURL)
        XCTAssertTrue(localResolved.subtitleUrls.contains(where: { $0.contains("SimLocalMovie.srt") }))
    }

    // MARK: - Sim Test 16: V14 iPad Top Capsule, UHD ClearLogo Clamp, Uniform Episode Pills, Netdisk Auth Overlay & iPhone Duo Postures

    func testSim16_V14PadTopCapsuleUhdClearLogoEpisodePillsNetdiskAndDuoPostures() async throws {
        let envPostureRaw = (ProcessInfo.processInfo.environment["MARCO_SIM_POSTURE"] ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        defer {
            MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        }

        let (prefix, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevThemeMode = MarcoThemeManager.shared.mode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            MarcoThemeManager.shared.apply(prevThemeMode, animated: false, persist: false)
            AppStateStore.shared.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.makeKeyAndVisible()
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        MarcoThemeManager.shared.apply(.dark, animated: false, persist: false)
        AppStateStore.shared.reloadConfig()

        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        coordinator.presentDemoScreen("home")
        await settle(seconds: 0.75)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let homeVC = try XCTUnwrap(
            findDescendant(ofType: HomeViewController.self, in: coordinator),
            "HomeViewController missing in testSim16"
        )
        homeVC.view.setNeedsLayout()
        homeVC.view.layoutIfNeeded()
        homeVC.collectionViewForTesting.layoutIfNeeded()

        // 1. iPad Full-Screen Symmetric Top Capsule (zero UISplitViewController, .formSheet Settings, Detail push/pop hide/restore)
        if isPad {
            XCTAssertNil(
                findDescendant(ofType: UISplitViewController.self, in: coordinator),
                "V14 iPad must NEVER mount UISplitViewController"
            )
            XCTAssertEqual(
                coordinator.currentShellModeDescriptionForTesting,
                "padTopCapsule",
                "V14 iPad must report padTopCapsule shell mode"
            )
            if let activeNav = coordinator.currentActiveNavigationController() {
                XCTAssertEqual(
                    activeNav.additionalSafeAreaInsets.left,
                    0.0,
                    accuracy: 0.01,
                    "iPad active navigation controller must keep additionalSafeAreaInsets.left == 0"
                )
            }
            XCTAssertEqual(
                homeVC.additionalSafeAreaInsets.left,
                0.0,
                accuracy: 0.01,
                "iPad HomeViewController must keep additionalSafeAreaInsets.left == 0"
            )

            let padNav = try XCTUnwrap(
                coordinator.padTopTabBarViewForTesting,
                "iPad must mount MarcoPadTopTabBarView"
            )
            XCTAssertFalse(padNav.isHidden, "iPad MarcoPadTopTabBarView must be visible on Home")
            XCTAssertFalse(padNav.isVisuallyHiddenForTesting, "iPad MarcoPadTopTabBarView must not be visually hidden on Home")
            let padNavFrame = padNav.convert(padNav.bounds, to: window)
            XCTAssertEqual(
                padNavFrame.midX,
                window.bounds.midX,
                accuracy: 16.0,
                "iPad MarcoPadTopTabBarView must be centered horizontally within ±16pt of window.bounds.midX (frame=\(padNavFrame), midX=\(window.bounds.midX))"
            )
            assertSingleLayerConcentricPadTopTabBar(
                padNav,
                expectedBarHeight: MarcoPadTopTabBarView.standardHeight,
                expectedInset: MarcoPadTopTabBarView.standardConcentricInset,
                activeSection: .home,
                context: "Live iPad Home MarcoPadTopTabBarView"
            )

            // Tapping Settings button inside MarcoPadTopTabBarView opens centered .formSheet Settings without leaving .home
            let settingsBtn = try XCTUnwrap(
                padNav.tabButtonsForTesting[.settings],
                "MarcoPadTopTabBarView settings button missing"
            )
            settingsBtn.sendActions(for: .touchUpInside)
            await settle(seconds: 0.55)
            let settingsVC = try XCTUnwrap(
                findDescendant(ofType: SettingsSplitViewController.self, in: coordinator),
                "Clicking Settings button in MarcoPadTopTabBarView must present SettingsSplitViewController"
            )
            try assertPadSettingsTwoColumnFormSheet(
                settingsVC: settingsVC,
                coordinator: coordinator,
                window: window
            )
            XCTAssertEqual(
                coordinator.activeSectionForTesting,
                .home,
                "Opening iPad Settings .formSheet must preserve activeSectionForTesting == .home"
            )
            settingsVC.navigationController?.dismiss(animated: false)
            await settle(seconds: 0.30)

            // Pushing Detail hides MarcoPadTopTabBarView; popping restores it
            coordinator.presentDemoScreen("detail")
            await settle(seconds: 0.55)
            XCTAssertTrue(
                padNav.isVisuallyHiddenForTesting,
                "Pushing Detail on iPad must visually hide MarcoPadTopTabBarView"
            )
            coordinator.currentActiveNavigationController()?.popToRootViewController(animated: false)
            await settle(seconds: 0.45)
            XCTAssertFalse(
                padNav.isVisuallyHiddenForTesting,
                "Popping back to Home on iPad must restore MarcoPadTopTabBarView"
            )
        }

        // 2. Home Hero Clipping & .groupPaging + CinemaDepthTitleView Plane 2 Resting Snap & ±96pt Clamp
        XCTAssertTrue(
            homeVC.heroSectionUsesGroupPagingForTesting,
            "Home Hero orthogonal scrolling behavior must use .groupPaging"
        )
        let heroCell = try XCTUnwrap(
            homeVC.activeHeroSlideCellForTesting,
            "Expected visible HomeHeroSlideCell for clipping verification"
        )
        XCTAssertTrue(
            heroCell.clipsToBounds,
            "HomeHeroSlideCell must enable clipsToBounds = true"
        )
        XCTAssertTrue(
            heroCell.contentView.clipsToBounds,
            "HomeHeroSlideCell.contentView must enable clipsToBounds = true"
        )

        // Clean fallback display typography: dirty suffixes like "（臻彩）" or year+genre+progress must render pure title
        let dirtyTitleProbe = CinemaDepthTitleView(frame: CGRect(x: 0, y: 0, width: 400, height: 80))
        dirtyTitleProbe.configure(
            video: CmsVideo(
                id: "v14_dirty_title_probe",
                title: "宝珠 (2026) 爱情 古装 代露娃 超前更新26集",
                remarks: "超前更新26集",
                tag: "臻彩4K"
            ),
            maxWidth: 360,
            maxHeight: 78,
            alignment: .center
        )
        dirtyTitleProbe.layoutIfNeeded()
        if let fallbackLabel = findSubview(ofType: UILabel.self, in: dirtyTitleProbe) {
            let renderedText = fallbackLabel.attributedText?.string ?? fallbackLabel.text ?? ""
            XCTAssertEqual(
                renderedText,
                "宝珠",
                "CinemaDepthTitleView fallback text must display CanonicalTitleCleaner clean title '宝珠' (got '\(renderedText)')"
            )
        }

        let titleProbe = CinemaDepthTitleView(frame: CGRect(x: 0, y: 0, width: 400, height: 80))
        titleProbe.configure(
            video: SimulatorDemoFixtures.featuredVideo,
            maxWidth: 360,
            maxHeight: 78,
            alignment: .center
        )
        titleProbe.layoutIfNeeded()
        let titleForeground = try XCTUnwrap(
            titleProbe.subviews.first,
            "CinemaDepthTitleView foregroundContainer subview missing"
        )

        titleProbe.applyPlane2Motion(
            horizontalRelativeOffset: 1.0,
            containerWidth: 400,
            verticalScrollOffset: 0
        )
        XCTAssertEqual(
            titleProbe.currentPlane2TransformForTesting.m41,
            0.0,
            accuracy: 0.01,
            "CinemaDepthTitleView must snap centered (m41 == 0) at rest (horizontalRelativeOffset=1.0)"
        )
        XCTAssertEqual(
            titleProbe.currentPlane2TransformForTesting.m34,
            0.0,
            accuracy: 0.0001,
            "CinemaDepthTitleView must stay level (m34 == 0) at rest"
        )
        XCTAssertEqual(titleForeground.alpha, 1.0, accuracy: 0.01)

        // Exact progress == 0.75 boundary (300 / 400 = 0.75) must strictly fade foreground alpha to 0.0
        titleProbe.applyPlane2Motion(
            horizontalRelativeOffset: 300,
            containerWidth: 400,
            verticalScrollOffset: 0
        )
        XCTAssertLessThanOrEqual(
            titleForeground.alpha,
            0.01,
            "CinemaDepthTitleView foreground must fade strictly to 0.0 at progress == 0.75 (got \(titleForeground.alpha))"
        )

        titleProbe.applyPlane2Motion(
            horizontalRelativeOffset: 600,
            containerWidth: 400,
            verticalScrollOffset: 0
        )
        XCTAssertLessThanOrEqual(
            abs(titleProbe.currentPlane2TransformForTesting.m41),
            96.01,
            "CinemaDepthTitleView horizontal parallax must clamp to ±96pt"
        )
        XCTAssertLessThanOrEqual(
            titleForeground.alpha,
            0.01,
            "CinemaDepthTitleView foreground must stay at alpha == 0.0 when progress > 0.75 (got \(titleForeground.alpha))"
        )

        // 3. Uniform Stadium Capsule Episode Number Pills + Separated Tap Interaction (Stage 1 & Stage 2) + Netdisk Auth Overlay
        let detailNav = try XCTUnwrap(
            coordinator.currentActiveNavigationController(),
            "Active UINavigationController missing before pushing Stage 1 VideoDetailViewController"
        )
        detailNav.popToRootViewController(animated: false)
        let detailVC = VideoDetailViewController(
            store: AppStateStore.shared,
            site: SimulatorDemoFixtures.demoSite,
            video: SimulatorDemoFixtures.featuredVideo,
            initialSources: [],
            autoResumeHistory: nil
        )
        detailNav.pushViewController(detailVC, animated: false)
        await settle(seconds: 0.65)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        detailVC.view.setNeedsLayout()
        detailVC.view.layoutIfNeeded()

        let expectedMargin: CGFloat = isPad ? (wantLandscape ? 36.0 : 28.0) : 16.0
        XCTAssertEqual(
            detailVC.currentHorizontalMarginForTesting,
            expectedMargin,
            accuracy: 0.5,
            "Stage 1 Detail horizontal margin must match responsive form factor (\(expectedMargin)pt)"
        )

        let pillsCV = detailVC.pillsCollectionViewForTesting
        let stillsCV = detailVC.stillsCollectionViewForTesting
        pillsCV.reloadData()
        stillsCV.reloadData()
        pillsCV.layoutIfNeeded()
        stillsCV.layoutIfNeeded()
        await settle(seconds: 0.15)
        pillsCV.layoutIfNeeded()
        stillsCV.layoutIfNeeded()

        let pillsFlow = try XCTUnwrap(pillsCV.collectionViewLayout as? UICollectionViewFlowLayout)
        let stillsFlow = try XCTUnwrap(stillsCV.collectionViewLayout as? UICollectionViewFlowLayout)
        XCTAssertEqual(
            pillsFlow.sectionInset.left,
            expectedMargin,
            accuracy: 0.5,
            "Stage 1 pillsFlow.sectionInset.left must match currentHorizontalMarginForTesting"
        )
        XCTAssertEqual(
            stillsFlow.sectionInset.left,
            expectedMargin,
            accuracy: 0.5,
            "Stage 1 stillsFlow.sectionInset.left must match currentHorizontalMarginForTesting"
        )
        XCTAssertGreaterThanOrEqual(
            pillsCV.numberOfItems(inSection: 0),
            5,
            "Featured demo series must provide >= 5 episode pills"
        )

        let visiblePillCells = pillsCV.visibleCells
        XCTAssertFalse(
            visiblePillCells.isEmpty,
            "Expected visible EpisodeIndexPillCell instances inside Stage 1 pillsCollectionView"
        )
        for cell in visiblePillCells {
            cell.setNeedsLayout()
            cell.layoutIfNeeded()
            XCTAssertEqual(
                cell.bounds.height,
                34.0,
                accuracy: 0.5,
                "EpisodeIndexPillCell height must be uniform 34pt (got \(cell.bounds.height))"
            )
            XCTAssertGreaterThanOrEqual(
                cell.bounds.width,
                53.5,
                "EpisodeIndexPillCell width must be >= 54pt (got \(cell.bounds.width))"
            )
            let pillSurface = try XCTUnwrap(
                cell.contentView.subviews.first,
                "EpisodeIndexPillCell pillView subview missing"
            )
            XCTAssertEqual(
                pillSurface.layer.cornerCurve,
                .continuous,
                "EpisodeIndexPillCell pillView must use continuous capsule curve"
            )
            XCTAssertEqual(
                pillSurface.layer.cornerRadius,
                17.0,
                accuracy: 0.5,
                "EpisodeIndexPillCell pillView cornerRadius must be 17pt stadium capsule (got \(pillSurface.layer.cornerRadius))"
            )
        }

        // Stage 1: Copyable SourceResourceTitleBarView removed; episodes sit directly below routeControlCard
        XCTAssertNil(
            findView(accessibilityIdentifier: "marco.detail.source_resource_title_bar", in: detailVC.view),
            "Stage 1 Detail must NOT mount removed copyable source_resource_title_bar"
        )
        let stage1RouteFrame = detailVC.routeControlCardForTesting.convert(detailVC.routeControlCardForTesting.bounds, to: detailVC.view)
        let stage1PillsFrame = pillsCV.convert(pillsCV.bounds, to: detailVC.view)
        XCTAssertGreaterThanOrEqual(
            stage1PillsFrame.minY,
            stage1RouteFrame.maxY - 2.0,
            "Stage 1 episodes section (\(stage1PillsFrame)) must sit cleanly below routeControlCard (\(stage1RouteFrame))"
        )

        // Separated Tap Interaction (Stage 1): tapping pill #1 focuses ONLY and NEVER pushes Stage 2
        detailVC.collectionView(pillsCV, didSelectItemAt: IndexPath(item: 1, section: 0))
        await settle(seconds: 0.35)
        XCTAssertEqual(
            detailVC.focusedVisibleIndexForTesting,
            1,
            "Tapping Stage 1 episode pill item 1 must update focusedVisibleIndexForTesting to 1"
        )
        XCTAssertNil(
            findDescendant(ofType: SplitMiniPlayerViewController.self, in: detailNav),
            "Tapping Stage 1 episode pill MUST NOT push SplitMiniPlayerViewController"
        )

        // Tapping still card item 1 MUST push Stage 2 SplitMiniPlayerViewController
        detailVC.collectionView(stillsCV, didSelectItemAt: IndexPath(item: 1, section: 0))
        await settle(seconds: 0.85)
        let miniVC = try XCTUnwrap(
            findDescendant(ofType: SplitMiniPlayerViewController.self, in: detailNav),
            "Tapping Stage 1 episode still card MUST push SplitMiniPlayerViewController"
        )
        miniVC.view.setNeedsLayout()
        miniVC.view.layoutIfNeeded()

        XCTAssertEqual(
            miniVC.currentHorizontalMarginForTesting,
            expectedMargin,
            accuracy: 0.5,
            "Stage 2 SplitMiniPlayerViewController horizontal margin must match Stage 1 (\(expectedMargin)pt)"
        )
        if isPad && wantLandscape {
            XCTAssertTrue(
                miniVC.isPadLandscapeDualColumnActiveForTesting,
                "Stage 2 SplitMiniPlayerViewController must activate native 60%/40% dual-column cinema split on iPad Landscape"
            )
        }
        XCTAssertNil(
            findView(accessibilityIdentifier: "marco.stage2.source_resource_title_bar", in: miniVC.view),
            "Stage 2 Detail must NOT mount removed copyable source_resource_title_bar"
        )

        miniVC.pillsCollectionViewForTesting.reloadData()
        miniVC.pillsCollectionViewForTesting.layoutIfNeeded()
        let playingBeforePillTap = miniVC.currentPlayingEpisodeIndexForTesting
        miniVC.collectionView(miniVC.pillsCollectionViewForTesting, didSelectItemAt: IndexPath(item: 2, section: 0))
        await settle(seconds: 0.25)
        XCTAssertEqual(
            miniVC.focusedVisibleIndexForTesting,
            2,
            "Tapping Stage 2 episode pill item 2 must update focusedVisibleIndexForTesting to 2 cleanly"
        )
        XCTAssertEqual(
            miniVC.currentPlayingEpisodeIndexForTesting,
            playingBeforePillTap,
            "Tapping Stage 2 episode pill MUST NOT trigger or switch mini-player playback"
        )

        // Stage 2 Visual Netdisk Auth Recovery Overlay
        miniVC.showNetdiskAuthOverlayForTesting(
            driveKey: "quark",
            isExpired: true,
            message: "夸克网盘授权已过期"
        )
        await settle(seconds: 0.15)
        XCTAssertFalse(
            miniVC.netdiskAuthOverlayViewForTesting.isHidden,
            "Stage 2 netdiskAuthOverlayViewForTesting must become visible after showNetdiskAuthOverlayForTesting"
        )
        let netdiskAuthBtn = miniVC.netdiskAuthButtonForTesting
        XCTAssertEqual(
            netdiskAuthBtn.accessibilityIdentifier,
            "marco.stage2.netdisk_auth_button",
            "Stage 2 netdisk auth button accessibilityIdentifier mismatch"
        )
        let netdiskAuthTitle = netdiskAuthBtn.title(for: .normal) ?? netdiskAuthBtn.currentTitle ?? ""
        XCTAssertTrue(
            netdiskAuthTitle.contains("扫码") || netdiskAuthTitle.contains("授权登录"),
            "Stage 2 netdisk auth button title must guide user to scan/authorize login (got '\(netdiskAuthTitle)')"
        )

        // 3c. CinemaPlayer .fill / .stretch Fullscreen Canvas Unlock Verification (zero 3.25:1 thin-strip regression)
        NSLog("[SIM16] 3c-player-present")
        UIView.performWithoutAnimation {
            AppStateStore.shared.presentPlayer(
                from: coordinator,
                video: SimulatorDemoFixtures.featuredVideo,
                site: SimulatorDemoFixtures.demoSite,
                lines: SimulatorDemoFixtures.featuredVideo.lines,
                initialLineIndex: 0,
                initialEpisodeIndex: 0,
                startPositionMs: 120_000,
                isLive: false,
                demoPreviewMode: true
            )
        }
        await settle(seconds: 0.65)
        if let aspectPlayerVC = findDescendant(ofType: CinemaPlayerViewController.self, in: coordinator)
            ?? findDescendant(ofType: CinemaPlayerViewController.self, in: window.rootViewController ?? coordinator)
        {
            aspectPlayerVC.view.setNeedsLayout()
            aspectPlayerVC.view.layoutIfNeeded()
            aspectPlayerVC.applyAspectModeForTesting(.fill)
            await settle(seconds: 0.15)
            XCTAssertFalse(
                aspectPlayerVC.isUsingPortraitHorizontalDeckForTesting,
                "CinemaPlayer .fill aspect mode MUST unlock fullscreen canvas (usePortraitHorizontalDeck == false)"
            )
            XCTAssertEqual(
                aspectPlayerVC.stageContainerFrameForTesting.height,
                aspectPlayerVC.view.bounds.height,
                accuracy: 4.0,
                "CinemaPlayer .fill stage height (\(aspectPlayerVC.stageContainerFrameForTesting)) must fill 100% of view height (\(aspectPlayerVC.view.bounds.height))"
            )
            aspectPlayerVC.applyAspectModeForTesting(.stretch)
            await settle(seconds: 0.15)
            XCTAssertFalse(
                aspectPlayerVC.isUsingPortraitHorizontalDeckForTesting,
                "CinemaPlayer .stretch aspect mode MUST unlock fullscreen canvas"
            )
            XCTAssertEqual(
                aspectPlayerVC.stageContainerFrameForTesting.height,
                aspectPlayerVC.view.bounds.height,
                accuracy: 4.0,
                "CinemaPlayer .stretch stage height must fill 100% of view height"
            )
            aspectPlayerVC.applyAspectModeForTesting(.fit)
            if isPad || wantLandscape {
                XCTAssertFalse(
                    aspectPlayerVC.isUsingPortraitHorizontalDeckForTesting,
                    "iPad / Landscape viewport must NEVER shrink into portrait horizontal deck thin strip"
                )
            }
            NSLog("[SIM16] 3c-player-dismiss")
            aspectPlayerVC.dismiss(animated: false)
            await settle(seconds: 0.30)
        }

        detailNav.popToRootViewController(animated: false)
        await settle(seconds: 0.25)

        // 4. Deterministic iPhone Duo V22 Full 6-Postures Pixel-Perfect Verification
        //    (duoOuter -> duoOuterLandscape -> duoInnerLandscape -> duoInnerPortrait -> duoBookFolded -> duoTabletop -> compactPhone)
        // Detach the prior phone/pad coordinator BEFORE flipping the simulated posture override
        // so the previous narrow-canvas hierarchy is never re-laid out under Duo before disposal.
        NSLog("[SIM16] 4-detach-prior")
        UIView.performWithoutAnimation {
            window.rootViewController = UIViewController()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.08)
        let captureDuoShots = (prefix == "iphone_duo") || !envPostureRaw.isEmpty
        // Dimensions fit natively inside the 820×1180 iPad Air simulator framebuffer while reproducing real hardware proportions
        let duoOuterSize = CGSize(width: 482, height: 678)
        let duoOuterBounds = CGRect(origin: .zero, size: duoOuterSize)
        let duoOuterLandscapeSize = CGSize(width: 678, height: 482)
        let duoOuterLandscapeBounds = CGRect(origin: .zero, size: duoOuterLandscapeSize)
        let duoInnerLandscapeSize = CGSize(width: 820, height: 678)
        let duoInnerLandscapeBounds = CGRect(origin: .zero, size: duoInnerLandscapeSize)
        let duoInnerPortraitSize = CGSize(width: 678, height: 950)
        let duoInnerPortraitBounds = CGRect(origin: .zero, size: duoInnerPortraitSize)
        let duoBookSize = CGSize(width: 820, height: 678)
        let duoBookBounds = CGRect(origin: .zero, size: duoBookSize)
        let duoTabletopSize = CGSize(width: 678, height: 950)
        let duoTabletopBounds = CGRect(origin: .zero, size: duoTabletopSize)
        let duoOuterTraits = UITraitCollection(traitsFrom: [
            UITraitCollection(horizontalSizeClass: .compact),
            UITraitCollection(verticalSizeClass: .regular),
            UITraitCollection(userInterfaceIdiom: .phone),
        ])
        let duoOuterLandscapeTraits = UITraitCollection(traitsFrom: [
            UITraitCollection(horizontalSizeClass: .compact),
            UITraitCollection(verticalSizeClass: .compact),
            UITraitCollection(userInterfaceIdiom: .phone),
        ])
        let duoPhoneTraits = UITraitCollection(traitsFrom: [
            UITraitCollection(horizontalSizeClass: .regular),
            UITraitCollection(verticalSizeClass: .regular),
            UITraitCollection(userInterfaceIdiom: .phone),
        ])

        defer {
            if let presented = window.rootViewController?.presentedViewController {
                presented.dismiss(animated: false)
            }
            UIView.performWithoutAnimation {
                window.frame = prevFrame
                window.bounds = CGRect(origin: .zero, size: prevFrame.size)
            }
            MarcoFormFactorPostureCoordinator.shared.resetConfirmedFoldableHardwareSessionForTesting()
            MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        }

        // 4a. Duo Outer Cover Portrait (482 × 678) — V22 Right-edge 56pt vertical Liquid Glass dock aligned to 48pt axis (`trailing = -20pt`, y >= 182pt) + bottom dock hidden
        NSLog("[SIM16] 4a-1-override")
        MarcoFormFactorPostureCoordinator.shared.setSimulatedOverride(.duoOuter)
        NSLog("[SIM16] 4a-2-init")
        let duoCoordinator = RootNavigationCoordinator()
        let duoHost = SimHostContainerViewController(
            embeddedController: duoCoordinator,
            targetOrientations: .all,
            overrideTraits: duoOuterTraits
        )
        NSLog("[SIM16] 4a-3-rootVC")
        UIView.performWithoutAnimation {
            window.frame = duoOuterBounds
            window.bounds = duoOuterBounds
            window.rootViewController = duoHost
            window.makeKeyAndVisible()
            duoHost.view.frame = duoOuterBounds
            NSLog("[SIM16] 4a-4-layoutIfNeeded")
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        NSLog("[SIM16] 4a-duoOuter-presentHome")
        duoCoordinator.presentDemoScreen("home")
        await settle(seconds: 0.60)
        NSLog("[SIM16] 4a-duoOuter-relayout")
        UIView.performWithoutAnimation {
            if window.bounds.size != duoOuterSize {
                window.frame = duoOuterBounds
                window.bounds = duoOuterBounds
            }
            duoHost.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }

        NSLog("[SIM16] 4a-duoOuter-assert")
        let persistentDuoTabController = try XCTUnwrap(
            findChildDescendant(ofType: UITabBarController.self, in: duoCoordinator),
            "Duo coordinator must mount persistent UITabBarController"
        )
        XCTAssertEqual(
            duoCoordinator.currentShellModeDescriptionForTesting,
            "duoVerticalSideDock",
            "V22 Duo Outer Portrait must activate duoVerticalSideDock shell mode"
        )
        let duoOuterSnapshot = duoCoordinator.currentPostureSnapshotForTesting
        XCTAssertEqual(duoOuterSnapshot.posture, .duoOuterCompact)
        XCTAssertTrue(duoOuterSnapshot.usesVerticalSideDock)
        XCTAssertFalse(duoOuterSnapshot.usesBottomFloatingDock)
        XCTAssertFalse(duoOuterSnapshot.usesTopGlassCapsuleNav)

        let duoOuterDock = try XCTUnwrap(
            duoCoordinator.floatingDockViewForTesting,
            "Duo coordinator retains MarcoFloatingDockView for portrait/tabletop/compact postures"
        )
        XCTAssertTrue(duoOuterDock.isHidden || duoOuterDock.alpha < 0.05, "V22 Duo Outer Portrait must hide bottom floating dock")
        let duoVerticalDock = try XCTUnwrap(
            duoCoordinator.verticalSideDockViewForTesting,
            "V22 Duo Outer Portrait must mount MarcoVerticalSideDockView"
        )
        XCTAssertFalse(duoVerticalDock.isHidden, "Vertical side dock must be visible on Duo Outer Portrait Home")
        XCTAssertFalse(duoVerticalDock.isVisuallyHiddenForTesting, "Vertical side dock must not be visually hidden on Duo Outer Portrait Home")
        let outerVDockFrame = duoVerticalDock.convert(duoVerticalDock.bounds, to: window)
        XCTAssertEqual(outerVDockFrame.width, MarcoVerticalSideDockView.dockWidth, accuracy: 1.0, "Outer Portrait vertical dock width must be 56pt")
        XCTAssertEqual(
            window.bounds.width - outerVDockFrame.midX,
            MarcoVerticalSideDockView.centerAxisFromPhysicalEdge,
            accuracy: 2.0,
            "Outer Portrait vertical dock center axis must align to 48pt from physical right edge (got \(outerVDockFrame))"
        )
        XCTAssertGreaterThanOrEqual(
            duoVerticalDock.topActionSurfaceFrameInSelfForTesting.minY,
            180.0,
            "Outer Portrait vertical dock capsules must clear y >= 182pt top camera/status band"
        )
        if let outerNav = duoCoordinator.currentActiveNavigationController() {
            XCTAssertEqual(
                outerNav.additionalSafeAreaInsets.right,
                0.0,
                accuracy: 0.01,
                "Duo Outer Portrait active nav must keep additionalSafeAreaInsets.right == 0 so Hero stays full-bleed under glass dock"
            )
        }
        if let outerHomeVC = findDescendant(ofType: HomeViewController.self, in: duoCoordinator) {
            if let ambient = findSubview(ofType: AmbientGlowView.self, in: outerHomeVC.view) {
                let ambientFrame = ambient.convert(ambient.bounds, to: window)
                XCTAssertEqual(
                    ambientFrame.width,
                    window.bounds.width,
                    accuracy: 2.0,
                    "Duo Outer AmbientGlowView must extend full width edge-to-edge (0 right black bar)"
                )
            }
            let rightPillsFrame = outerHomeVC.rightPillsContainerFrameForTesting
            if !rightPillsFrame.isEmpty {
                XCTAssertLessThanOrEqual(
                    rightPillsFrame.maxX,
                    window.bounds.width - 98.0,
                    "V22 Duo Outer Portrait Row-1 pills (\(rightPillsFrame)) must stay strictly within left 382pt safe zone"
                )
            }
        }
        if captureDuoShots {
            NSLog("[SIM16] 4a-duoOuter-capture")
            try await captureWindow(window, filename: "\(prefix)_23_duo_outer_vertical_dock.png", settleSeconds: 0.35)
        }

        // 4a2. Duo Outer Cover Landscape (678 × 482) — V22 Compact 52pt vertical dock (<= 310pt height, 48pt axis, y >= 96pt) + bottom dock hidden
        NSLog("[SIM16] 4a2-duoOuterLandscape")
        UIView.performWithoutAnimation {
            window.frame = duoOuterLandscapeBounds
            window.bounds = duoOuterLandscapeBounds
            duoHost.view.frame = duoOuterLandscapeBounds
            duoHost.setOverrideTraitCollection(duoOuterLandscapeTraits, forChild: duoCoordinator)
        }
        MarcoFormFactorPostureCoordinator.shared.setSimulatedOverride(.duoOuterLandscape)
        UIView.performWithoutAnimation {
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.35)
        UIView.performWithoutAnimation {
            if window.bounds.size != duoOuterLandscapeSize {
                window.frame = duoOuterLandscapeBounds
                window.bounds = duoOuterLandscapeBounds
            }
            duoHost.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        let duoOuterLandSnapshot = duoCoordinator.currentPostureSnapshotForTesting
        XCTAssertEqual(duoOuterLandSnapshot.posture, .duoOuterLandscape)
        XCTAssertTrue(duoOuterLandSnapshot.usesVerticalSideDock)
        XCTAssertFalse(duoOuterLandSnapshot.usesBottomFloatingDock)
        XCTAssertTrue(duoOuterLandSnapshot.verticalSideDockCompactMode)
        XCTAssertTrue(duoOuterDock.isHidden || duoOuterDock.alpha < 0.05, "V22 Duo Outer Landscape must hide bottom dock (never collapse to floating circle)")
        XCTAssertFalse(duoVerticalDock.isHidden, "Compact vertical side dock must be visible in Duo Outer Landscape")
        XCTAssertTrue(duoVerticalDock.isCompactDensityForTesting, "Vertical dock must enter 52pt compact density mode in Duo Outer Landscape")
        let outerLandVDockFrame = duoVerticalDock.convert(duoVerticalDock.bounds, to: window)
        XCTAssertEqual(outerLandVDockFrame.width, MarcoVerticalSideDockView.compactDockWidth, accuracy: 1.0, "Outer Landscape compact dock width must be 52pt")
        XCTAssertEqual(
            window.bounds.width - outerLandVDockFrame.midX,
            MarcoVerticalSideDockView.centerAxisFromPhysicalEdge,
            accuracy: 2.0,
            "Outer Landscape compact vertical dock center axis must align to 48pt from physical edge"
        )
        XCTAssertLessThanOrEqual(
            duoVerticalDock.totalClusterHeightForTesting,
            MarcoVerticalSideDockView.compactMaxTotalHeight + 1.0,
            "Outer Landscape compact vertical dock cluster height must be <= 310pt"
        )
        XCTAssertGreaterThanOrEqual(
            duoVerticalDock.topActionSurfaceFrameInSelfForTesting.minY,
            94.0,
            "Outer Landscape compact vertical dock must clear y >= 96pt"
        )

        // 4b. Duo Inner Landscape (820 × 678) — V22 Right-edge 56pt vertical dock (48pt axis, y >= 136pt) + Row-1 100pt avoidance + Detail symmetric 24pt body
        NSLog("[SIM16] 4b-duoInnerLandscape-resize")
        UIView.performWithoutAnimation {
            window.frame = duoInnerLandscapeBounds
            window.bounds = duoInnerLandscapeBounds
            duoHost.view.frame = duoInnerLandscapeBounds
            duoHost.setOverrideTraitCollection(duoPhoneTraits, forChild: duoCoordinator)
        }
        NSLog("[SIM16] 4b-duoInnerLandscape-override")
        MarcoFormFactorPostureCoordinator.shared.setSimulatedOverride(.duoInnerLandscape)
        NSLog("[SIM16] 4b-duoInnerLandscape-layout")
        UIView.performWithoutAnimation {
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.45)
        UIView.performWithoutAnimation {
            if window.bounds.size != duoInnerLandscapeSize {
                window.frame = duoInnerLandscapeBounds
                window.bounds = duoInnerLandscapeBounds
            }
            duoHost.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        NSLog("[SIM16] 4b-duoInnerLandscape-assert")
        let duoInnerLandscapeSnapshot = duoCoordinator.currentPostureSnapshotForTesting
        XCTAssertEqual(duoInnerLandscapeSnapshot.posture, .duoInnerLandscape)
        XCTAssertTrue(duoInnerLandscapeSnapshot.usesVerticalSideDock, "V22 Duo Inner Landscape must enable right vertical dock")
        XCTAssertFalse(duoInnerLandscapeSnapshot.usesTopGlassCapsuleNav, "V22 Duo Inner Landscape must NEVER use top glass capsule nav")
        XCTAssertFalse(duoInnerLandscapeSnapshot.usesBottomFloatingDock)
        XCTAssertFalse(duoInnerLandscapeSnapshot.isDuoUnfoldedDualCabin, "V22 flat unfolded Duo Inner Landscape must render 100% full-bleed single stage")
        XCTAssertEqual(
            duoCoordinator.currentShellModeDescriptionForTesting,
            "duoVerticalSideDock",
            "V22 Duo Inner Landscape posture must activate duoVerticalSideDock shell mode"
        )
        let duoInnerTopBar = try XCTUnwrap(
            duoCoordinator.padTopTabBarViewForTesting,
            "Root coordinator retains MarcoPadTopTabBarView for iPad postures"
        )
        XCTAssertTrue(duoInnerTopBar.isHidden || duoInnerTopBar.isVisuallyHiddenForTesting, "Top glass capsule must stay hidden in Duo Inner Landscape")
        XCTAssertFalse(duoVerticalDock.isHidden, "Vertical side dock must be visible on Duo Inner Landscape Home")
        XCTAssertFalse(duoVerticalDock.isVisuallyHiddenForTesting, "Vertical side dock must not be visually hidden on Duo Inner Landscape Home")
        XCTAssertFalse(duoVerticalDock.isCompactDensityForTesting, "Inner Landscape vertical dock must use standard 56pt density")
        let vDockFrame = duoVerticalDock.convert(duoVerticalDock.bounds, to: window)
        XCTAssertEqual(vDockFrame.width, MarcoVerticalSideDockView.dockWidth, accuracy: 1.0, "Vertical side dock width must be strictly 56pt")
        XCTAssertEqual(
            window.bounds.width - vDockFrame.midX,
            MarcoVerticalSideDockView.centerAxisFromPhysicalEdge,
            accuracy: 2.0,
            "Inner Landscape vertical dock center axis must align to 48pt from physical edge"
        )
        XCTAssertGreaterThanOrEqual(
            duoVerticalDock.topActionSurfaceFrameInSelfForTesting.minY,
            134.0,
            "Inner Landscape vertical dock capsules must clear y >= 136pt top status/camera zone"
        )
        if let innerHomeVC = findDescendant(ofType: HomeViewController.self, in: duoCoordinator),
           let firstPill = innerHomeVC.topRightPillViewsForTesting.first,
           let lastPill = innerHomeVC.topRightPillViewsForTesting.last
        {
            let lastPillFrame = lastPill.convert(lastPill.bounds, to: window)
            XCTAssertLessThanOrEqual(
                lastPillFrame.maxX,
                window.bounds.width - 98.0,
                "V22 Duo Inner Landscape Home right pills (\(lastPillFrame)) must clear 100pt right status/dock band"
            )
            if let brandHeader = findSubview(ofType: MarcoBrandHeaderView.self, in: innerHomeVC.view), !brandHeader.isHidden {
                let brandFrame = brandHeader.convert(brandHeader.bounds, to: window)
                let firstPillFrame = firstPill.convert(firstPill.bounds, to: window)
                XCTAssertLessThanOrEqual(
                    abs(brandFrame.midY - firstPillFrame.midY),
                    8.0,
                    "V22 Duo Home left brand (\(brandFrame)) and right pills (\(firstPillFrame)) must sit horizontally level on Row 1"
                )
            }
        }
        if let innerNav = duoCoordinator.currentActiveNavigationController() {
            XCTAssertEqual(
                innerNav.additionalSafeAreaInsets.right,
                0.0,
                accuracy: 0.01,
                "Duo Inner Landscape active nav must keep additionalSafeAreaInsets.right == 0 for 100% full-bleed Hero"
            )
            // Pushing Detail must auto-collapse right vertical dock, avoid top-right status, and center body symmetrically with 24pt margins (IMG_0009 fix)
            let landscapeDetailVC = VideoDetailViewController(
                store: AppStateStore.shared,
                site: SimulatorDemoFixtures.demoSite,
                video: SimulatorDemoFixtures.featuredVideo,
                initialSources: [],
                autoResumeHistory: nil
            )
            innerNav.pushViewController(landscapeDetailVC, animated: false)
            await settle(seconds: 0.45)
            UIView.performWithoutAnimation {
                window.setNeedsLayout()
                window.layoutIfNeeded()
                landscapeDetailVC.view.setNeedsLayout()
                landscapeDetailVC.view.layoutIfNeeded()
            }
            XCTAssertTrue(
                duoVerticalDock.isVisuallyHiddenForTesting,
                "V22 right vertical dock must auto-collapse when secondary Detail page is pushed"
            )
            XCTAssertFalse(
                landscapeDetailVC.isDuoBookDualPaneActiveForTesting,
                "V22 flat unfolded Duo Inner Landscape Detail must render full-bleed single stage (not dual-cabin)"
            )
            XCTAssertFalse(
                landscapeDetailVC.headerDownloadButtonForTesting.isHidden,
                "V22 Detail top-right Download capsule must stay visible in Duo Inner Landscape"
            )
            XCTAssertFalse(
                landscapeDetailVC.headerFavoriteButtonForTesting.isHidden,
                "V22 Detail top-right Favorite capsule must stay visible in Duo Inner Landscape"
            )
            let favFrame = landscapeDetailVC.headerFavoriteButtonForTesting.convert(
                landscapeDetailVC.headerFavoriteButtonForTesting.bounds,
                to: window
            )
            XCTAssertLessThanOrEqual(
                favFrame.maxX,
                window.bounds.width - 98.0,
                "V22 Duo Detail top-right Favorite pill (\(favFrame)) must clear 100pt top-right status area"
            )
            XCTAssertEqual(
                landscapeDetailVC.currentHorizontalMarginForTesting,
                24.0,
                accuracy: 1.0,
                "V22 Duo Inner Landscape Detail body must use physical full-width symmetric 24pt margins (IMG_0009 fix)"
            )
            let heroContentFrame = landscapeDetailVC.heroContentStackFrameForTesting
            if !heroContentFrame.isEmpty {
                XCTAssertEqual(
                    heroContentFrame.minX,
                    24.0,
                    accuracy: 6.0,
                    "V25 Duo Inner Landscape Detail Hero content (\(heroContentFrame)) must be left-aligned at 24pt leading margin"
                )
                XCTAssertLessThanOrEqual(
                    heroContentFrame.width,
                    561.0,
                    "V25 Duo Inner Landscape Detail Hero content width (\(heroContentFrame.width)) must stay within 560pt editorial cap"
                )
                XCTAssertLessThanOrEqual(
                    heroContentFrame.maxX,
                    landscapeDetailVC.view.bounds.width - 20.0,
                    "V25 Duo Inner Landscape Detail Hero content (\(heroContentFrame)) must remain inside view trailing bounds"
                )
            }
            innerNav.popToRootViewController(animated: false)
            await settle(seconds: 0.25)
            XCTAssertFalse(
                duoVerticalDock.isVisuallyHiddenForTesting,
                "V22 right vertical dock must restore cleanly after popping back to Duo Inner Landscape Home"
            )
        }
        XCTAssertTrue(
            findChildDescendant(ofType: UITabBarController.self, in: duoCoordinator) === persistentDuoTabController,
            "Duo Outer -> Inner Landscape must preserve exact same UITabBarController instance"
        )
        if captureDuoShots {
            NSLog("[SIM16] 4b-duoInnerLandscape-capture")
            try await captureWindow(window, filename: "\(prefix)_24_duo_inner_landscape_vertical_dock.png", settleSeconds: 0.35)
        }

        // 4c. Duo Inner Portrait (678 × 950) — V26 Bottom floating dock (maxWidth 430pt), 116pt camera-hugging right avoidance, non-collage 2:3 Hero (IMG_0008 fix)
        NSLog("[SIM16] 4c-duoInnerPortrait")
        MarcoFormFactorPostureCoordinator.shared.setSimulatedOverride(.duoInnerPortrait)
        UIView.performWithoutAnimation {
            window.frame = duoInnerPortraitBounds
            window.bounds = duoInnerPortraitBounds
            duoHost.view.frame = duoInnerPortraitBounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.35)
        let duoInnerPortraitSnapshot = duoCoordinator.currentPostureSnapshotForTesting
        XCTAssertEqual(duoInnerPortraitSnapshot.posture, .duoInnerPortrait)
        XCTAssertFalse(duoInnerPortraitSnapshot.usesVerticalSideDock)
        XCTAssertFalse(duoInnerPortraitSnapshot.usesTopGlassCapsuleNav, "V22 Duo Inner Portrait must NEVER use top glass capsule nav")
        XCTAssertTrue(duoInnerPortraitSnapshot.usesBottomFloatingDock, "V22 Duo Inner Portrait must enable centered bottom floating dock")
        XCTAssertEqual(
            duoCoordinator.currentShellModeDescriptionForTesting,
            "compactDock",
            "V22 Duo Inner Portrait posture must use compactDock shell mode (bottom floating dock)"
        )
        XCTAssertTrue(duoInnerTopBar.isHidden || duoInnerTopBar.isVisuallyHiddenForTesting, "Top glass capsule must stay hidden in Duo Inner Portrait")
        XCTAssertTrue(duoVerticalDock.isHidden || duoVerticalDock.isVisuallyHiddenForTesting, "Vertical side dock must stay hidden in Duo Inner Portrait")
        XCTAssertFalse(duoOuterDock.isHidden, "Centered bottom floating dock must be visible in Duo Inner Portrait")
        XCTAssertGreaterThan(duoOuterDock.alpha, 0.9, "Centered bottom floating dock must be visually visible in Duo Inner Portrait")
        let portraitDockFrame = duoOuterDock.convert(duoOuterDock.bounds, to: window)
        XCTAssertLessThanOrEqual(
            portraitDockFrame.width,
            431.0,
            "V22 Duo Inner Portrait bottom floating dock width must be capped at 430pt (got \(portraitDockFrame.width))"
        )
        XCTAssertEqual(
            portraitDockFrame.midX,
            window.bounds.midX,
            accuracy: 2.0,
            "V22 Duo Inner Portrait bottom floating dock must be horizontally centered"
        )
        if let innerPortraitHomeVC = findDescendant(ofType: HomeViewController.self, in: duoCoordinator) {
            XCTAssertFalse(
                innerPortraitHomeVC.isHeroUsingWidescreenCompositeForTesting,
                "V22 Duo Inner Portrait Home Hero must disable 3-panel widescreen collage and render direct 2:3 artwork (IMG_0008 fix)"
            )
            if let lastPill = innerPortraitHomeVC.topRightPillViewsForTesting.last {
                let lastPillFrame = lastPill.convert(lastPill.bounds, to: window)
                XCTAssertLessThanOrEqual(
                    lastPillFrame.maxX,
                    window.bounds.width - 114.0,
                    "V26 Duo Inner Portrait Row-1 pills (\(lastPillFrame)) must clear 116pt camera-hugging zone"
                )
            }
        }
        XCTAssertTrue(
            findChildDescendant(ofType: UITabBarController.self, in: duoCoordinator) === persistentDuoTabController,
            "Duo Inner Landscape -> Inner Portrait must preserve exact same UITabBarController instance"
        )

        // 4c-ii. Duo Inner Portrait + Dynamic Pill (`灵动丸` mode):
        // Editorial Top Bar (`发现 · 直播 · 我的` + Brand Logo) MUST align to status Row-1 (`centerY == 48pt`, trailing avoidance >= 148pt)
        // with ZERO ghost `电视直播` title overlap on Live and ZERO double safe-area top gap on Library.
        duoCoordinator.setBottomDockStyleOverrideForTesting(.dynamicPill)
        UIView.performWithoutAnimation {
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.25)
        do {
            let duoEditorialBar = try XCTUnwrap(
                duoCoordinator.editorialTopBarViewForTesting,
                "Duo Inner Portrait Dynamic Pill must mount MarcoEditorialTopBarView"
            )
            XCTAssertFalse(duoEditorialBar.isHidden, "Duo Inner Portrait Editorial Top Bar must be visible in Dynamic Pill mode")
            XCTAssertTrue(
                duoEditorialBar.isDuoHeaderLayoutActiveForTesting,
                "Duo Inner Portrait Editorial Top Bar must activate status-row Duo header layout"
            )
            let firstTabBtn = try XCTUnwrap(duoEditorialBar.tabButtonsForTesting.first)
            let firstTabFrame = firstTabBtn.convert(firstTabBtn.bounds, to: window)
            let brandFrame = duoEditorialBar.brandHubContainerForTesting.convert(
                duoEditorialBar.brandHubContainerForTesting.bounds,
                to: window
            )
            XCTAssertEqual(
                firstTabFrame.midY,
                48.0,
                accuracy: 2.5,
                "Duo Inner Portrait Editorial Top Bar tabs must align vertically with Row-1 clock/Wi-Fi cluster (48pt, got \(firstTabFrame.midY))"
            )
            XCTAssertEqual(
                brandFrame.midY,
                48.0,
                accuracy: 2.5,
                "Duo Inner Portrait Editorial Top Bar logo must align vertically with Row-1 clock/Wi-Fi cluster (48pt, got \(brandFrame.midY))"
            )
            XCTAssertLessThanOrEqual(
                brandFrame.maxX,
                window.bounds.width - 147.0,
                "Duo Inner Portrait Editorial Top Bar logo (\(brandFrame.maxX)) must clear right 148pt clock/Wi-Fi/battery ring cluster"
            )

            // Switch to Live tab in Duo Inner Portrait + Dynamic Pill: inline "电视直播" header MUST stay hidden and search bar must sit below Row-1
            duoCoordinator.selectSection(.live)
            UIView.performWithoutAnimation {
                window.setNeedsLayout()
                window.layoutIfNeeded()
            }
            await settle(seconds: 0.20)
            let duoLiveVC = try XCTUnwrap(
                findDescendant(ofType: LiveTvViewController.self, in: duoCoordinator),
                "Expected LiveTvViewController in Duo Inner Portrait"
            )
            duoLiveVC.view.setNeedsLayout()
            duoLiveVC.view.layoutIfNeeded()
            XCTAssertTrue(
                duoLiveVC.isInlineHeaderHiddenForTesting,
                "Duo Inner Portrait Live tab in Dynamic Pill mode must hide inline '电视直播' header so it never collides with Editorial Top Bar"
            )
            let searchFrame = duoLiveVC.inlineSearchBarForTesting.convert(
                duoLiveVC.inlineSearchBarForTesting.bounds,
                to: window
            )
            XCTAssertGreaterThanOrEqual(
                searchFrame.minY,
                74.0,
                "Duo Inner Portrait Live search bar (\(searchFrame.minY)) must sit cleanly below Row-1 Editorial Top Bar"
            )
            XCTAssertLessThanOrEqual(
                searchFrame.minY,
                110.0,
                "Duo Inner Portrait Live search bar (\(searchFrame.minY)) must not suffer double safe-area top inset"
            )

            // Switch to Library tab in Duo Inner Portrait + Dynamic Pill: verify effective safeAreaInsets.top is single-counted (~78pt, never >= 130pt)
            duoCoordinator.selectSection(.library)
            UIView.performWithoutAnimation {
                window.setNeedsLayout()
                window.layoutIfNeeded()
            }
            await settle(seconds: 0.20)
            if let duoLibVC = findDescendant(ofType: LibraryViewController.self, in: duoCoordinator) {
                duoLibVC.view.setNeedsLayout()
                duoLibVC.view.layoutIfNeeded()
                XCTAssertGreaterThanOrEqual(
                    duoLibVC.view.safeAreaInsets.top,
                    74.0,
                    "Duo Inner Portrait Library safeAreaInsets.top must clear Row-1 Editorial Top Bar"
                )
                XCTAssertLessThanOrEqual(
                    duoLibVC.view.safeAreaInsets.top,
                    104.0,
                    "Duo Inner Portrait Library safeAreaInsets.top (\(duoLibVC.view.safeAreaInsets.top)) must NEVER double-count hardware + additional top inset"
                )
            }
        }
        // Restore Home + default bottom dock style before proceeding to 4d (Duo Book)
        duoCoordinator.selectSection(.home)
        duoCoordinator.setBottomDockStyleOverrideForTesting(nil)
        UIView.performWithoutAnimation {
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.15)

        // 4d. Duo Book Folded (820 × 678) — V22 Left Hero + 40pt vertical crease + Right scrollable list + Retained right 84pt vertical dock
        NSLog("[SIM16] 4d-duoBook")
        MarcoFormFactorPostureCoordinator.shared.setSimulatedOverride(.duoBookFolded)
        UIView.performWithoutAnimation {
            window.frame = duoBookBounds
            window.bounds = duoBookBounds
            duoHost.view.frame = duoBookBounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        duoCoordinator.presentDemoScreen("home")
        await settle(seconds: 0.55)
        UIView.performWithoutAnimation {
            if window.bounds.size != duoBookSize {
                window.frame = duoBookBounds
                window.bounds = duoBookBounds
            }
            duoHost.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }

        XCTAssertEqual(
            duoCoordinator.currentShellModeDescriptionForTesting,
            "duoBookVerticalSideDock",
            "V22 Duo Book posture must activate duoBookVerticalSideDock shell mode"
        )
        let duoBookSnapshot = duoCoordinator.currentPostureSnapshotForTesting
        XCTAssertEqual(duoBookSnapshot.posture, .duoPartiallyFolded)
        XCTAssertEqual(duoBookSnapshot.partialFoldMode, .bookVertical)
        XCTAssertTrue(duoBookSnapshot.isDuoBook)
        XCTAssertTrue(duoBookSnapshot.usesVerticalSideDock)
        XCTAssertFalse(duoBookSnapshot.usesTopGlassCapsuleNav)
        XCTAssertGreaterThanOrEqual(
            duoBookSnapshot.hingeOcclusionRect.width,
            40.0,
            "V22 Duo Book Folded must apply 40pt vertical division crease"
        )
        XCTAssertTrue(duoInnerTopBar.isHidden || duoInnerTopBar.isVisuallyHiddenForTesting, "iPad top capsule must stay hidden in V22 Duo Book posture")
        XCTAssertFalse(duoVerticalDock.isHidden, "V22 Duo Book must retain right 84pt vertical side dock on Home")
        XCTAssertFalse(duoVerticalDock.isVisuallyHiddenForTesting)
        let bookVDockFrame = duoVerticalDock.convert(duoVerticalDock.bounds, to: window)
        XCTAssertEqual(
            window.bounds.width - bookVDockFrame.midX,
            MarcoVerticalSideDockView.centerAxisFromPhysicalEdge,
            accuracy: 2.0,
            "Duo Book vertical dock must align to 48pt axis from physical edge"
        )

        let duoHomeVC = try XCTUnwrap(
            findDescendant(ofType: HomeViewController.self, in: duoCoordinator),
            "Duo Book HomeViewController missing"
        )
        XCTAssertEqual(
            duoHomeVC.currentHomePostureForTesting,
            .duoPartiallyFolded,
            "Duo Book HomeViewController must resolve .duoPartiallyFolded posture"
        )
        XCTAssertTrue(duoHomeVC.isDuoBookSplitActiveForTesting, "HomeViewController must activate Book split layout")
        let bookHomeHeroFrame = duoHomeVC.duoSplitHeroFrameForTesting
        let bookHomeListFrame = duoHomeVC.mainCollectionViewFrameForTesting
        XCTAssertLessThanOrEqual(
            bookHomeHeroFrame.maxX,
            duoBookSnapshot.hingeOcclusionRect.minX + 2.0,
            "Duo Book Home Hero (\(bookHomeHeroFrame)) must stay strictly left of vertical crease"
        )
        XCTAssertGreaterThanOrEqual(
            bookHomeListFrame.minX,
            duoBookSnapshot.hingeOcclusionRect.maxX - 2.0,
            "Duo Book Home scrollable shelf (\(bookHomeListFrame)) must start strictly right of vertical crease"
        )
        XCTAssertLessThanOrEqual(
            bookHomeListFrame.maxX,
            duoBookSnapshot.trailingPaneRect.maxX + 2.0,
            "Duo Book Home scrollable shelf (\(bookHomeListFrame)) must clear right 84pt vertical dock"
        )
        if captureDuoShots {
            try await captureWindow(window, filename: "\(prefix)_20_duo_book_home.png", settleSeconds: 0.35)
        }

        // 4e. Duo Book Folded — Stage 1 Detail dual-pane layout (left poster/synopsis, right route & 2-col episodes extending to w-24 with dock hidden)
        NSLog("[SIM16] 4e-duoBookDetail")
        let duoNav = try XCTUnwrap(
            duoCoordinator.currentActiveNavigationController(),
            "Duo Book active navigation controller missing"
        )
        let duoDetailVC = VideoDetailViewController(
            store: AppStateStore.shared,
            site: SimulatorDemoFixtures.demoSite,
            video: SimulatorDemoFixtures.featuredVideo,
            initialSources: [],
            autoResumeHistory: nil
        )
        duoNav.pushViewController(duoDetailVC, animated: false)
        await settle(seconds: 0.65)
        UIView.performWithoutAnimation {
            if window.bounds.size != duoBookSize {
                window.frame = duoBookBounds
                window.bounds = duoBookBounds
            }
            duoHost.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
            duoDetailVC.view.setNeedsLayout()
            duoDetailVC.view.layoutIfNeeded()
        }
        XCTAssertTrue(
            duoDetailVC.isDuoBookDualPaneActiveForTesting,
            "VideoDetailViewController must activate dual-pane layout in Duo Book posture"
        )
        XCTAssertTrue(
            duoVerticalDock.isVisuallyHiddenForTesting,
            "Duo Book Detail must collapse right vertical dock so trailing pane uses full detailTrailingPaneRect"
        )
        let detailTrailingFrame = duoDetailVC.duoTrailingScrollFrameForTesting
        XCTAssertGreaterThanOrEqual(
            detailTrailingFrame.minX,
            duoBookSnapshot.hingeOcclusionRect.maxX - 2.0,
            "Duo Book Detail trailing pane (\(detailTrailingFrame)) must stay strictly right of vertical crease"
        )
        XCTAssertGreaterThanOrEqual(
            detailTrailingFrame.maxX,
            window.bounds.width - 28.0,
            "Duo Book Detail trailing pane (\(detailTrailingFrame)) must extend past collapsed right dock to ~w-24pt"
        )
        if captureDuoShots {
            try await captureWindow(window, filename: "\(prefix)_21_duo_book_detail.png", settleSeconds: 0.35)
        }

        // 4f. Duo Book Folded — PrivacyPinViewController strictly inside trailing pane (zero hinge or dock crossing)
        NSLog("[SIM16] 4f-duoBookPin")
        let duoPinVC = PrivacyPinViewController(
            mode: .verify,
            pinLength: 4,
            allowsBiometrics: false,
            autoPromptBiometrics: false,
            verifyHandler: { _ in false },
            onComplete: { _ in }
        )
        duoCoordinator.present(duoPinVC, animated: false)
        await settle(seconds: 0.35)
        UIView.performWithoutAnimation {
            if window.bounds.size != duoBookSize {
                window.frame = duoBookBounds
                window.bounds = duoBookBounds
            }
            duoHost.view.frame = window.bounds
            duoPinVC.view.frame = window.bounds
            duoPinVC.view.setNeedsLayout()
            duoPinVC.view.layoutIfNeeded()
            duoPinVC.view.setNeedsLayout()
            duoPinVC.view.layoutIfNeeded()
        }
        await settle(seconds: 0.15)
        let pinSnapshot = MarcoFormFactorPostureCoordinator.shared.snapshot(for: duoPinVC)
        XCTAssertEqual(pinSnapshot.posture, .duoPartiallyFolded)
        XCTAssertEqual(pinSnapshot.partialFoldMode, .bookVertical)
        XCTAssertGreaterThanOrEqual(pinSnapshot.hingeOcclusionRect.width, 40.0)
        XCTAssertGreaterThanOrEqual(
            duoPinVC.vaultContentFrameForTesting.minX,
            pinSnapshot.hingeOcclusionRect.maxX - 4.0,
            "Duo Book PrivacyPinViewController vault (\(duoPinVC.vaultContentFrameForTesting)) must stay strictly inside trailing pane (hinge maxX=\(pinSnapshot.hingeOcclusionRect.maxX))"
        )
        duoPinVC.dismiss(animated: false)
        await settle(seconds: 0.30)

        // 4g. Duo Tabletop (678 × 950) — V22 Horizontal crease y=455..495pt, bottom centered MarcoFloatingDockView (ZERO top capsule), Home/Detail/MiniPlayer/CinemaPlayer splits
        NSLog("[SIM16] 4g-duoTabletop")
        MarcoFormFactorPostureCoordinator.shared.setSimulatedOverride(.duoTabletop)
        duoNav.popToRootViewController(animated: false)
        UIView.performWithoutAnimation {
            window.frame = duoTabletopBounds
            window.bounds = duoTabletopBounds
            duoHost.view.frame = duoTabletopBounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.45)
        UIView.performWithoutAnimation {
            if window.bounds.size != duoTabletopSize {
                window.frame = duoTabletopBounds
                window.bounds = duoTabletopBounds
            }
            duoHost.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        let tabletopSnapshot = duoCoordinator.currentPostureSnapshotForTesting
        XCTAssertEqual(duoCoordinator.currentShellModeDescriptionForTesting, "duoTabletop")
        XCTAssertTrue(tabletopSnapshot.isDuoTabletop)
        XCTAssertTrue(tabletopSnapshot.usesBottomFloatingDock, "V22 Tabletop must use centered bottom MarcoFloatingDockView")
        XCTAssertFalse(tabletopSnapshot.usesTopGlassCapsuleNav, "V22 Tabletop must NEVER mount MarcoPadTopTabBarView under crease")
        XCTAssertFalse(tabletopSnapshot.usesVerticalSideDock)
        XCTAssertTrue(duoInnerTopBar.isHidden || duoInnerTopBar.isVisuallyHiddenForTesting, "MarcoPadTopTabBarView must stay hidden in Tabletop")
        XCTAssertFalse(duoOuterDock.isHidden, "Centered bottom MarcoFloatingDockView must be visible in Tabletop")
        XCTAssertGreaterThan(duoOuterDock.alpha, 0.9)
        XCTAssertTrue(duoHomeVC.isDuoTabletopSplitActiveForTesting, "HomeViewController must activate Tabletop upper-Hero / lower-console split")
        XCTAssertLessThanOrEqual(
            duoHomeVC.duoSplitHeroFrameForTesting.maxY,
            tabletopSnapshot.hingeOcclusionRect.minY + 2.0,
            "Tabletop Home Hero (\(duoHomeVC.duoSplitHeroFrameForTesting)) must stay strictly above y=455 crease"
        )
        XCTAssertGreaterThanOrEqual(
            duoHomeVC.mainCollectionViewFrameForTesting.minY,
            tabletopSnapshot.hingeOcclusionRect.maxY - 2.0,
            "Tabletop Home lower console (\(duoHomeVC.mainCollectionViewFrameForTesting)) must start strictly below y=495 crease"
        )

        // Tabletop VideoDetail split (0..455 showcase + 495..950 scroll)
        let tabletopDetailVC = VideoDetailViewController(
            store: AppStateStore.shared,
            site: SimulatorDemoFixtures.demoSite,
            video: SimulatorDemoFixtures.featuredVideo,
            initialSources: [],
            autoResumeHistory: nil
        )
        duoNav.pushViewController(tabletopDetailVC, animated: false)
        await settle(seconds: 0.45)
        UIView.performWithoutAnimation {
            window.setNeedsLayout()
            window.layoutIfNeeded()
            tabletopDetailVC.view.setNeedsLayout()
            tabletopDetailVC.view.layoutIfNeeded()
        }
        XCTAssertTrue(tabletopDetailVC.isDuoTabletopActiveForTesting, "VideoDetailViewController must activate Tabletop split")
        XCTAssertLessThanOrEqual(
            tabletopDetailVC.duoTabletopTopHostFrameForTesting.maxY,
            tabletopSnapshot.hingeOcclusionRect.minY + 2.0,
            "Tabletop Detail upper showcase must stay strictly above horizontal crease"
        )
        XCTAssertGreaterThanOrEqual(
            tabletopDetailVC.scrollViewFrameForTesting.minY,
            tabletopSnapshot.hingeOcclusionRect.maxY - 2.0,
            "Tabletop Detail lower scrollable console must stay strictly below horizontal crease"
        )
        duoNav.popToRootViewController(animated: false)

        // Tabletop Stage 2 MiniPlayer + CinemaPlayer
        let duoMiniVC = SplitMiniPlayerViewController(
            store: AppStateStore.shared,
            site: SimulatorDemoFixtures.sites.first ?? SimulatorDemoFixtures.demoSite,
            video: SimulatorDemoFixtures.featuredVideo
        )
        duoNav.pushViewController(duoMiniVC, animated: false)
        await settle(seconds: 0.55)
        UIView.performWithoutAnimation {
            if window.bounds.size != duoTabletopSize {
                window.frame = duoTabletopBounds
                window.bounds = duoTabletopBounds
            }
            duoHost.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
            duoMiniVC.view.setNeedsLayout()
            duoMiniVC.view.layoutIfNeeded()
            duoMiniVC.view.setNeedsLayout()
            duoMiniVC.view.layoutIfNeeded()
        }
        XCTAssertTrue(
            duoMiniVC.isDuoTabletopActiveForTesting,
            "SplitMiniPlayerViewController must activate tabletop layout under .duoTabletop"
        )

        UIView.performWithoutAnimation {
            AppStateStore.shared.presentPlayer(
                from: duoCoordinator,
                video: SimulatorDemoFixtures.featuredVideo,
                site: SimulatorDemoFixtures.demoSite,
                lines: SimulatorDemoFixtures.featuredVideo.lines,
                initialLineIndex: 0,
                initialEpisodeIndex: 0,
                startPositionMs: 185_000,
                isLive: false,
                demoPreviewMode: true
            )
        }
        await settle(seconds: 0.85)
        let duoPlayerVC = try XCTUnwrap(
            findDescendant(ofType: CinemaPlayerViewController.self, in: duoHost),
            "CinemaPlayerViewController was not presented in Duo Tabletop verification"
        )
        UIView.performWithoutAnimation {
            if window.bounds.size != duoTabletopSize {
                window.frame = duoTabletopBounds
                window.bounds = duoTabletopBounds
            }
            duoHost.view.frame = window.bounds
            duoPlayerVC.view.frame = window.bounds
            window.setNeedsLayout()
            window.layoutIfNeeded()
            duoPlayerVC.view.setNeedsLayout()
            duoPlayerVC.view.layoutIfNeeded()
            duoPlayerVC.view.setNeedsLayout()
            duoPlayerVC.view.layoutIfNeeded()
        }
        await settle(seconds: 0.20)
        let playerSnapshot = MarcoFormFactorPostureCoordinator.shared.snapshot(for: duoPlayerVC)
        XCTAssertEqual(
            duoPlayerVC.currentPlayerPostureForTesting,
            .duoPartiallyFolded,
            "CinemaPlayerViewController must resolve .duoPartiallyFolded in Tabletop posture"
        )
        XCTAssertTrue(playerSnapshot.isDuoTabletop, "Player snapshot must report isDuoTabletop == true")
        XCTAssertGreaterThanOrEqual(playerSnapshot.hingeOcclusionRect.height, 40.0)
        XCTAssertLessThanOrEqual(
            duoPlayerVC.stageContainerFrameForTesting.maxY,
            playerSnapshot.hingeOcclusionRect.minY + 4.0,
            "Duo Tabletop stage container (\(duoPlayerVC.stageContainerFrameForTesting)) must stay strictly above horizontal crease (\(playerSnapshot.hingeOcclusionRect))"
        )
        XCTAssertLessThanOrEqual(
            duoPlayerVC.subtitleBackdropFrameForTesting.maxY,
            playerSnapshot.hingeOcclusionRect.minY + 4.0,
            "Duo Tabletop subtitle backdrop (\(duoPlayerVC.subtitleBackdropFrameForTesting)) must stay strictly above horizontal crease (\(playerSnapshot.hingeOcclusionRect))"
        )
        if let deckAccessory = duoPlayerVC.duoTabletopDeckAccessoryBarForTesting {
            XCTAssertFalse(deckAccessory.isHidden, "Duo Tabletop inline cascading route/episode console must be visible")
            let deckFrame = deckAccessory.convert(deckAccessory.bounds, to: window)
            XCTAssertGreaterThanOrEqual(
                deckFrame.minY,
                playerSnapshot.hingeOcclusionRect.maxY - 2.0,
                "Duo Tabletop route/episode console (\(deckFrame)) must sit strictly below horizontal crease (\(playerSnapshot.hingeOcclusionRect))"
            )
        }
        if captureDuoShots {
            try await captureWindow(window, filename: "\(prefix)_22_duo_tabletop_player.png", settleSeconds: 0.40)
        }
        duoPlayerVC.dismiss(animated: false)
        await settle(seconds: 0.35)
        duoNav.popToRootViewController(animated: false)
        await settle(seconds: 0.20)

        // 4h. Standard Compact Phone — Seamless transition back to compactDock preserving the exact same UITabBarController (0 state loss)
        NSLog("[SIM16] 4h-compactPhone")
        let foldedBounds = CGRect(origin: .zero, size: CGSize(width: 393, height: 852))
        UIView.performWithoutAnimation {
            window.frame = foldedBounds
            window.bounds = foldedBounds
            duoHost.view.frame = foldedBounds
            duoHost.setOverrideTraitCollection(duoOuterTraits, forChild: duoCoordinator)
        }
        MarcoFormFactorPostureCoordinator.shared.setSimulatedOverride(.compactPhone)
        UIView.performWithoutAnimation {
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        await settle(seconds: 0.30)
        UIView.performWithoutAnimation {
            window.setNeedsLayout()
            window.layoutIfNeeded()
        }
        XCTAssertEqual(
            duoCoordinator.currentShellModeDescriptionForTesting,
            "compactDock",
            "Folding Duo to .compactPhone must transition shell cleanly to compactDock"
        )
        let foldedDock = try XCTUnwrap(
            duoCoordinator.floatingDockViewForTesting,
            "Floating bottom dock must exist in .compactPhone compactDock mode"
        )
        XCTAssertFalse(foldedDock.isHidden, "Floating bottom dock must be visible in .compactPhone")
        XCTAssertGreaterThan(foldedDock.alpha, 0.9, "Floating bottom dock alpha must be visible in .compactPhone")
        let foldedTabController = try XCTUnwrap(
            findChildDescendant(ofType: UITabBarController.self, in: duoCoordinator),
            "Persistent UITabBarController missing after folding Duo"
        )
        XCTAssertTrue(
            foldedTabController === persistentDuoTabController,
            "Duo 6-posture transitions must preserve the exact same UITabBarController instance (0 state loss)"
        )
        NSLog("[SIM16] DONE")
    }

    // MARK: - Sim Test 17: Single-Layer Concentric Selection Capsule for iPad Top Nav & Duo Vertical Dock

    private func assertTransparentButtonWithoutSystemSelectionPlate(
        _ button: UIButton,
        expectSelectedTrait: Bool,
        context: String
    ) {
        XCTAssertFalse(
            button.isSelected,
            "\(context): UIControl.isSelected must remain false so UIKit never synthesizes a second inner selection background plate"
        )
        XCTAssertEqual(
            button.accessibilityTraits.contains(.selected),
            expectSelectedTrait,
            "\(context): accessibilityTraits .selected mismatch (expected=\(expectSelectedTrait))"
        )
        XCTAssertEqual(
            button.backgroundColor,
            .clear,
            "\(context): UIButton.backgroundColor must remain .clear"
        )
        if #available(iOS 15.0, *) {
            XCTAssertFalse(
                button.automaticallyUpdatesConfiguration,
                "\(context): automaticallyUpdatesConfiguration must be false to block UIKit selection state background overrides"
            )
            let bg = button.configuration?.background
            XCTAssertNotNil(bg, "\(context): UIButton.Configuration.background must be explicitly configured")
            XCTAssertEqual(
                bg?.backgroundColor,
                .clear,
                "\(context): configuration.background.backgroundColor must be strictly .clear"
            )
            XCTAssertEqual(
                bg?.strokeWidth ?? -1,
                0,
                accuracy: 0.001,
                "\(context): configuration.background.strokeWidth must be 0"
            )
            XCTAssertEqual(
                bg?.strokeColor,
                .clear,
                "\(context): configuration.background.strokeColor must be .clear"
            )
            XCTAssertEqual(
                bg?.resolvedBackgroundColor(for: .systemBlue),
                .clear,
                "\(context): backgroundColorTransformer must resolve to .clear regardless of tint color"
            )
        }
    }

    private func assertSingleLayerConcentricPadTopTabBar(
        _ padNav: MarcoPadTopTabBarView,
        expectedBarHeight: CGFloat,
        expectedInset: CGFloat,
        activeSection: AppSection,
        context: String
    ) {
        let capsuleBounds = padNav.tabCapsuleContentBoundsForTesting
        let stackFrame = padNav.tabsStackFrameInCapsuleForTesting
        XCTAssertEqual(
            capsuleBounds.height,
            expectedBarHeight,
            accuracy: 0.5,
            "\(context): tabCapsule height mismatch (\(capsuleBounds))"
        )

        // Four-way equidistant concentric margins of tabsStackView inside tabCapsuleSurface.contentView
        XCTAssertEqual(stackFrame.minY, expectedInset, accuracy: 0.5, "\(context): top inset must equal \(expectedInset)pt")
        XCTAssertEqual(
            capsuleBounds.height - stackFrame.maxY,
            expectedInset,
            accuracy: 0.5,
            "\(context): bottom inset must equal \(expectedInset)pt"
        )
        XCTAssertEqual(stackFrame.minX, expectedInset, accuracy: 0.5, "\(context): leading inset must equal \(expectedInset)pt")
        XCTAssertEqual(
            capsuleBounds.width - stackFrame.maxX,
            expectedInset,
            accuracy: 0.5,
            "\(context): trailing inset must equal \(expectedInset)pt"
        )

        let expectedIndicatorHeight = expectedBarHeight - 2.0 * expectedInset
        let expectedIndicatorRadius = expectedIndicatorHeight * 0.5

        for (section, button) in padNav.tabButtonsForTesting {
            let expectSelected = (activeSection != .search) && (section == activeSection || (activeSection == .discover && section == .home))
            assertTransparentButtonWithoutSystemSelectionPlate(
                button,
                expectSelectedTrait: expectSelected,
                context: "\(context) tab[\(section)]"
            )
            button.layoutIfNeeded()
            let renderedTitle = (button.titleLabel?.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            XCTAssertFalse(
                renderedTitle.isEmpty,
                "\(context) tab[\(section)]: titleLabel text must remain visibly populated after locking configuration"
            )
            XCTAssertGreaterThan(
                button.titleLabel?.bounds.width ?? 0.0,
                8.0,
                "\(context) tab[\(section)]: titleLabel width collapsed (title=\(renderedTitle))"
            )
            XCTAssertNotNil(button.imageView?.image, "\(context) tab[\(section)]: SF Symbol icon must remain rendered")
        }
        assertTransparentButtonWithoutSystemSelectionPlate(
            padNav.searchButtonForTesting,
            expectSelectedTrait: activeSection == .search,
            context: "\(context) searchButton"
        )
        padNav.searchButtonForTesting.layoutIfNeeded()
        XCTAssertNotNil(padNav.searchButtonForTesting.imageView?.image, "\(context) searchButton: magnifyingglass icon must render")
        if !padNav.isCompactDuoLayout && !padNav.isCompactPortraitPadLayout {
            let searchTitle = (padNav.searchButtonForTesting.titleLabel?.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            XCTAssertEqual(searchTitle, "搜索", "\(context) searchButton: standard iPad search title must render")
            XCTAssertGreaterThan(
                padNav.searchButtonForTesting.titleLabel?.bounds.width ?? 0.0,
                8.0,
                "\(context) searchButton: standard iPad search titleLabel width collapsed"
            )
        }

        let indicator = padNav.selectionIndicatorViewForTesting
        let searchIndicator = padNav.searchSelectionIndicatorViewForTesting
        XCTAssertEqual(indicator.layer.cornerCurve, .continuous, "\(context): indicator cornerCurve must be .continuous")
        XCTAssertTrue(indicator.layer.masksToBounds, "\(context): indicator masksToBounds must be true")
        XCTAssertGreaterThan(indicator.layer.borderWidth, 0.0, "\(context): indicator must draw 1px hairline border on same layer")

        if activeSection == .search {
            XCTAssertLessThan(indicator.alpha, 0.05, "\(context): tab indicator must hide when search is active")
            XCTAssertGreaterThan(searchIndicator.alpha, 0.95, "\(context): search concentric indicator must be visible when search is active")
            let sFrame = searchIndicator.frame
            let sBounds = padNav.searchCapsuleContentBoundsForTesting
            XCTAssertEqual(sFrame.height, expectedIndicatorHeight, accuracy: 0.5, "\(context): search indicator height must equal \(expectedIndicatorHeight)pt")
            XCTAssertEqual(searchIndicator.layer.cornerRadius, expectedIndicatorRadius, accuracy: 0.5, "\(context): search indicator cornerRadius must equal \(expectedIndicatorRadius)pt")
            XCTAssertEqual(sFrame.minX, expectedInset, accuracy: 0.5, "\(context): search indicator leading inset")
            XCTAssertEqual(sBounds.width - sFrame.maxX, expectedInset, accuracy: 0.5, "\(context): search indicator trailing inset")
            XCTAssertEqual(sFrame.minY, expectedInset, accuracy: 0.5, "\(context): search indicator top inset")
            XCTAssertEqual(sBounds.height - sFrame.maxY, expectedInset, accuracy: 0.5, "\(context): search indicator bottom inset")
            XCTAssertEqual(searchIndicator.layer.cornerCurve, .continuous)
            XCTAssertTrue(searchIndicator.layer.masksToBounds)
            XCTAssertGreaterThan(searchIndicator.layer.borderWidth, 0.0)
        } else {
            XCTAssertGreaterThan(indicator.alpha, 0.95, "\(context): tab indicator must be visible for \(activeSection)")
            XCTAssertLessThan(searchIndicator.alpha, 0.05, "\(context): search indicator must hide when tab \(activeSection) is active")
            let frame = indicator.frame
            XCTAssertEqual(frame.height, expectedIndicatorHeight, accuracy: 0.5, "\(context): indicator height must equal barHeight - 2*inset (\(expectedIndicatorHeight)pt)")
            XCTAssertEqual(indicator.layer.cornerRadius, expectedIndicatorRadius, accuracy: 0.5, "\(context): indicator cornerRadius must equal half height (\(expectedIndicatorRadius)pt)")
            XCTAssertEqual(frame.minY, expectedInset, accuracy: 0.5, "\(context): indicator top inset must equal \(expectedInset)pt")
            XCTAssertEqual(capsuleBounds.height - frame.maxY, expectedInset, accuracy: 0.5, "\(context): indicator bottom inset must equal \(expectedInset)pt")
            if activeSection == .home {
                XCTAssertEqual(frame.minX, expectedInset, accuracy: 0.5, "\(context): first tab indicator leading inset must equal \(expectedInset)pt")
            } else if activeSection == .settings {
                XCTAssertEqual(capsuleBounds.width - frame.maxX, expectedInset, accuracy: 0.5, "\(context): last tab indicator trailing inset must equal \(expectedInset)pt")
            }
        }
    }

    private func assertSingleLayerVerticalSideDock(
        _ dock: MarcoVerticalSideDockView,
        activeSection: AppSection,
        expectFavorited: Bool,
        context: String
    ) {
        for (section, button) in dock.tabButtonsForTesting {
            let expectSelected = (activeSection != .search) && (section == activeSection || (activeSection == .discover && section == .home))
            assertTransparentButtonWithoutSystemSelectionPlate(
                button,
                expectSelectedTrait: expectSelected,
                context: "\(context) verticalTab[\(section)]"
            )
        }
        assertTransparentButtonWithoutSystemSelectionPlate(
            dock.favoriteButtonForTesting,
            expectSelectedTrait: expectFavorited,
            context: "\(context) favoriteButton"
        )
        let indicator = dock.selectionIndicatorViewForTesting
        XCTAssertEqual(indicator.layer.cornerCurve, .continuous, "\(context): vertical indicator cornerCurve must be .continuous")
        XCTAssertTrue(indicator.layer.masksToBounds, "\(context): vertical indicator masksToBounds must be true")
        XCTAssertGreaterThan(indicator.layer.borderWidth, 0.0, "\(context): vertical indicator must draw 1px hairline border")
        if activeSection != .search {
            let frame = indicator.frame
            XCTAssertGreaterThan(frame.width, 20.0)
            XCTAssertGreaterThan(frame.height, 20.0)
            XCTAssertEqual(
                indicator.layer.cornerRadius,
                min(frame.width, frame.height) * 0.5,
                accuracy: 0.5,
                "\(context): vertical indicator cornerRadius must equal half diameter"
            )
        }
    }

    func testSim17_PadTopTabBarAndVerticalDockSingleLayerConcentricSelection() async throws {
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let container = UIView(frame: window.bounds)
        container.backgroundColor = .clear
        window.addSubview(container)
        defer { container.removeFromSuperview() }

        // 1. Standard iPad MarcoPadTopTabBarView (46pt bar, 4.0pt equidistant concentric inset -> 38pt/r19 indicator)
        let standardBar = MarcoPadTopTabBarView()
        standardBar.translatesAutoresizingMaskIntoConstraints = false
        container.addSubview(standardBar)
        let standardWidthConstraint = standardBar.widthAnchor.constraint(equalToConstant: 404.0)
        let standardHeightConstraint = standardBar.heightAnchor.constraint(equalToConstant: MarcoPadTopTabBarView.standardHeight)
        NSLayoutConstraint.activate([
            standardBar.topAnchor.constraint(equalTo: container.topAnchor, constant: 40.0),
            standardBar.centerXAnchor.constraint(equalTo: container.centerXAnchor),
            standardWidthConstraint,
            standardHeightConstraint,
        ])
        container.setNeedsLayout()
        container.layoutIfNeeded()

        for section: AppSection in [.home, .live, .library, .settings, .search, .home] {
            standardBar.setSelectedSection(section, animated: false)
            standardBar.setNeedsLayout()
            standardBar.layoutIfNeeded()
            assertSingleLayerConcentricPadTopTabBar(
                standardBar,
                expectedBarHeight: MarcoPadTopTabBarView.standardHeight,
                expectedInset: MarcoPadTopTabBarView.standardConcentricInset,
                activeSection: section,
                context: "StandardPad[\(section)]"
            )
        }

        // 1b. Dynamic 46pt -> 42pt -> 46pt transition (matching RootNavigationCoordinator iPad <-> Duo Book resize)
        standardBar.isCompactDuoLayout = true
        standardWidthConstraint.constant = 296.0
        standardHeightConstraint.constant = MarcoPadTopTabBarView.compactDuoHeight
        container.setNeedsLayout()
        container.layoutIfNeeded()
        assertSingleLayerConcentricPadTopTabBar(
            standardBar,
            expectedBarHeight: MarcoPadTopTabBarView.compactDuoHeight,
            expectedInset: MarcoPadTopTabBarView.compactDuoConcentricInset,
            activeSection: .home,
            context: "DynamicResize46To42"
        )
        standardBar.isCompactDuoLayout = false
        standardWidthConstraint.constant = 404.0
        standardHeightConstraint.constant = MarcoPadTopTabBarView.standardHeight
        container.setNeedsLayout()
        container.layoutIfNeeded()
        assertSingleLayerConcentricPadTopTabBar(
            standardBar,
            expectedBarHeight: MarcoPadTopTabBarView.standardHeight,
            expectedInset: MarcoPadTopTabBarView.standardConcentricInset,
            activeSection: .home,
            context: "DynamicResize42To46"
        )

        // 2. Compact Duo MarcoPadTopTabBarView (42pt bar, 3.0pt equidistant concentric inset -> 36pt/r18 indicator)
        let compactBar = MarcoPadTopTabBarView()
        compactBar.isCompactDuoLayout = true
        compactBar.translatesAutoresizingMaskIntoConstraints = false
        container.addSubview(compactBar)
        NSLayoutConstraint.activate([
            compactBar.topAnchor.constraint(equalTo: standardBar.bottomAnchor, constant: 24.0),
            compactBar.centerXAnchor.constraint(equalTo: container.centerXAnchor),
            compactBar.widthAnchor.constraint(equalToConstant: 296.0),
            compactBar.heightAnchor.constraint(equalToConstant: MarcoPadTopTabBarView.compactDuoHeight),
        ])
        container.setNeedsLayout()
        container.layoutIfNeeded()

        for section: AppSection in [.home, .live, .library, .settings, .search, .library] {
            compactBar.setSelectedSection(section, animated: false)
            compactBar.setNeedsLayout()
            compactBar.layoutIfNeeded()
            assertSingleLayerConcentricPadTopTabBar(
                compactBar,
                expectedBarHeight: MarcoPadTopTabBarView.compactDuoHeight,
                expectedInset: MarcoPadTopTabBarView.compactDuoConcentricInset,
                activeSection: section,
                context: "CompactDuo[\(section)]"
            )
        }

        // 3. Duo MarcoVerticalSideDockView (all vertical tabs + favoriteButton toggled on/off)
        let verticalDock = MarcoVerticalSideDockView()
        verticalDock.translatesAutoresizingMaskIntoConstraints = false
        verticalDock.showsFavoriteButton = true
        container.addSubview(verticalDock)
        NSLayoutConstraint.activate([
            verticalDock.topAnchor.constraint(equalTo: container.topAnchor, constant: 40.0),
            verticalDock.trailingAnchor.constraint(equalTo: container.trailingAnchor, constant: -10.0),
            verticalDock.widthAnchor.constraint(equalToConstant: MarcoVerticalSideDockView.dockWidth),
            verticalDock.heightAnchor.constraint(equalToConstant: 460.0),
        ])
        container.setNeedsLayout()
        container.layoutIfNeeded()

        for (idx, section) in [AppSection.home, .live, .library, .settings].enumerated() {
            let fav = (idx % 2 == 1)
            verticalDock.isFavorited = fav
            verticalDock.setSelectedSection(section, animated: false)
            verticalDock.setNeedsLayout()
            verticalDock.layoutIfNeeded()
            assertSingleLayerVerticalSideDock(
                verticalDock,
                activeSection: section,
                expectFavorited: fav,
                context: "VerticalDock[\(section),fav=\(fav)]"
            )
        }
    }

    // MARK: - Sim Test 18: V17 iPad Status-Bar Clearance, Responsive Cards, Settings Cleanup, Episode Overview Gate & Stage 2 Rotation

    func testSim18_V17PadStatusBarClearanceResponsiveCardsStage2RotationAndMiniReturn() async throws {
        MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        defer {
            MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        }

        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.makeKeyAndVisible()
        }

        AppStateStore.shared.isSimulatorDemoMode = true
        AppStateStore.shared.reloadConfig()

        // 1. iPad Top Capsule (>= 32pt) & Home Header Clearance (>= 34pt wide landscape / >= 82pt portrait)
        if isPad {
            let coordinator = RootNavigationCoordinator()
            _ = await mountInWindow(
                coordinator,
                window: window,
                scene: scene,
                isPad: true,
                wantLandscape: wantLandscape
            )
            coordinator.presentDemoScreen("home")
            await settle(seconds: 0.65)
            window.setNeedsLayout()
            window.layoutIfNeeded()

            let padNav = try XCTUnwrap(
                coordinator.padTopTabBarViewForTesting,
                "iPad must mount MarcoPadTopTabBarView in testSim18"
            )
            let padNavFrame = padNav.convert(padNav.bounds, to: window)
            XCTAssertGreaterThanOrEqual(
                padNavFrame.minY,
                31.5,
                "V17 iPad top floating capsule must clear status bar (minY >= 32pt, got \(padNavFrame.minY))"
            )

            let homeVC = try XCTUnwrap(
                findDescendant(ofType: HomeViewController.self, in: coordinator),
                "HomeViewController missing in testSim18"
            )
            homeVC.view.setNeedsLayout()
            homeVC.view.layoutIfNeeded()

            let minHeaderY: CGFloat = window.bounds.width >= 700.0 ? 33.5 : 81.5
            if let brandHeader = findSubview(ofType: MarcoBrandHeaderView.self, in: homeVC.view), !brandHeader.isHidden {
                let brandFrame = brandHeader.convert(brandHeader.bounds, to: window)
                XCTAssertGreaterThanOrEqual(
                    brandFrame.minY,
                    minHeaderY,
                    "iPad Home brand header must clear status bar/capsule (expected >= \(minHeaderY)pt, got \(brandFrame.minY))"
                )
                if window.bounds.width >= 700.0 {
                    XCTAssertEqual(
                        brandFrame.midY,
                        padNavFrame.midY,
                        accuracy: 3.0,
                        "iPad Home brand header must stay vertically centered with top floating dock (brand=\(brandFrame), dock=\(padNavFrame))"
                    )
                }
            }
            if let firstRightPill = homeVC.topRightPillViewsForTesting.first {
                let pillFrame = firstRightPill.convert(firstRightPill.bounds, to: window)
                XCTAssertGreaterThanOrEqual(
                    pillFrame.minY,
                    minHeaderY,
                    "iPad Home right pills must clear status bar/capsule (expected >= \(minHeaderY)pt, got \(pillFrame.minY))"
                )
                if window.bounds.width >= 700.0 {
                    XCTAssertEqual(
                        pillFrame.midY,
                        padNavFrame.midY,
                        accuracy: 3.0,
                        "iPad Home right pills must stay vertically centered with top floating dock (pill=\(pillFrame), dock=\(padNavFrame))"
                    )
                }
            }

            // Stage 2 SplitMiniPlayerViewController attachment & orientation column adaptation
            coordinator.presentDemoScreen("stage2")
            await settle(seconds: 0.55)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            let stage2VC = try XCTUnwrap(
                findDescendant(ofType: SplitMiniPlayerViewController.self, in: coordinator),
                "SplitMiniPlayerViewController missing after presenting stage2"
            )
            XCTAssertTrue(
                stage2VC.isMiniPlayerStageAttachedForTesting,
                "Stage 2 mini-player stage must stay attached upon presentation"
            )
            if window.bounds.width >= 960.0 && window.bounds.width > window.bounds.height {
                XCTAssertTrue(
                    stage2VC.isPadLandscapeDualColumnActiveForTesting,
                    "Stage 2 iPad landscape must activate dual-column layout"
                )
            } else {
                XCTAssertFalse(
                    stage2VC.isPadLandscapeDualColumnActiveForTesting,
                    "Stage 2 iPad portrait must use single-column vertical layout"
                )
            }
            coordinator.currentActiveNavigationController()?.popToRootViewController(animated: false)
            await settle(seconds: 0.25)
        }

        // 2. Responsive Home shelf math contract
        XCTAssertEqual(DuoPostureLayoutMath.curatedTopicBentoColumns(usableWidth: 1120.0), 4)
        XCTAssertEqual(DuoPostureLayoutMath.curatedTopicBentoColumns(usableWidth: 780.0), 3)
        XCTAssertEqual(DuoPostureLayoutMath.curatedTopicBentoColumns(usableWidth: 420.0), 2)
        let cwPadLand = DuoPostureLayoutMath.continueWatchingCardWidth(usableWidth: 1108.0, isLandscape: true)
        XCTAssertGreaterThanOrEqual(cwPadLand, 236.0)
        XCTAssertLessThanOrEqual(cwPadLand, 276.0)
        let cwPadPort = DuoPostureLayoutMath.continueWatchingCardWidth(usableWidth: 764.0, isLandscape: false)
        XCTAssertGreaterThanOrEqual(cwPadPort, 220.0)
        XCTAssertLessThanOrEqual(cwPadPort, 260.0)

        // 3. AppearanceSettingsViewController MUST NOT contain removed Duo preview section or cells
        let appearanceVC = AppearanceSettingsViewController(store: AppStateStore.shared)
        appearanceVC.loadViewIfNeeded()
        appearanceVC.tableView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        appearanceVC.tableView.reloadData()
        appearanceVC.tableView.layoutIfNeeded()

        let sectionCount = appearanceVC.numberOfSections(in: appearanceVC.tableView)
        XCTAssertGreaterThan(sectionCount, 0)
        for section in 0..<sectionCount {
            let header = appearanceVC.tableView(appearanceVC.tableView, titleForHeaderInSection: section) ?? ""
            XCTAssertFalse(
                header.contains("显示姿态与折叠屏预览") || header.contains("折叠屏预览"),
                "AppearanceSettingsViewController must NOT retain removed Duo preview section header (got '\(header)')"
            )
            let rowCount = appearanceVC.tableView(appearanceVC.tableView, numberOfRowsInSection: section)
            for row in 0..<rowCount {
                let cell = appearanceVC.tableView(
                    appearanceVC.tableView,
                    cellForRowAt: IndexPath(row: row, section: section)
                )
                let accessId = cell.accessibilityIdentifier ?? ""
                XCTAssertFalse(
                    accessId.hasPrefix("marco.settings.duo_posture"),
                    "AppearanceSettingsViewController must NOT expose removed marco.settings.duo_posture.* cell (got '\(accessId)')"
                )
                let rowTitle = cell.textLabel?.text ?? ""
                XCTAssertFalse(
                    rowTitle.contains("显示姿态"),
                    "AppearanceSettingsViewController must NOT expose removed Duo posture row (got '\(rowTitle)')"
                )
            }
        }

        // 4. EpisodeStillCardCell hides overviewLabel when meta?.overview is nil or empty, and shows it when populated
        let stillCell = EpisodeStillCardCell(frame: CGRect(x: 0, y: 0, width: 248, height: 220))
        let demoEpisode = CmsEpisode(name: "第01集", url: "https://cdn.marco.test/ep01.m3u8")
        let overviewLabel = try XCTUnwrap(
            findAllSubviews(ofType: UILabel.self, in: stillCell).first(where: { $0.numberOfLines == 2 }),
            "EpisodeStillCardCell must contain 2-line overviewLabel"
        )

        stillCell.configure(
            episode: demoEpisode,
            lineName: "超清直连",
            meta: nil,
            fallbackStillUrl: nil,
            seriesTitle: "测试剧集",
            seriesBackdropFallbackUrl: "",
            isFocused: false,
            watchProgress: nil,
            isPrivate: false
        )
        XCTAssertTrue(overviewLabel.isHidden, "overviewLabel must be hidden when meta is nil")
        XCTAssertTrue((overviewLabel.text ?? "").isEmpty, "overviewLabel text must be empty when meta is nil")

        stillCell.configure(
            episode: demoEpisode,
            lineName: "超清直连",
            meta: EpisodeRichMetadata(episodeNumber: 1, title: "序幕", overview: "   "),
            fallbackStillUrl: nil,
            seriesTitle: "测试剧集",
            seriesBackdropFallbackUrl: "",
            isFocused: false,
            watchProgress: nil,
            isPrivate: false
        )
        XCTAssertTrue(overviewLabel.isHidden, "overviewLabel must be hidden when meta.overview is blank")
        XCTAssertTrue((overviewLabel.text ?? "").isEmpty, "overviewLabel text must be empty when meta.overview is blank")

        stillCell.configure(
            episode: demoEpisode,
            lineName: "超清直连",
            meta: EpisodeRichMetadata(episodeNumber: 1, title: "序幕", overview: "真实分集剧情简介"),
            fallbackStillUrl: nil,
            seriesTitle: "测试剧集",
            seriesBackdropFallbackUrl: "",
            isFocused: true,
            watchProgress: 0.4,
            isPrivate: false
        )
        XCTAssertFalse(overviewLabel.isHidden, "overviewLabel must be visible when meta.overview is non-empty")
        XCTAssertEqual(overviewLabel.text, "真实分集剧情简介")
    }

    // MARK: - Sim Test 21: V20 Player AI HUD Menu, Modal Dismiss Chain, AI Lab Strict Ed25519 Lock & Anime Cache Keys

    func testSim21_V20PlayerAiHudMenuModalDismissChainAiLabStrictLockAndAnimeCacheKeys() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let store = AppStateStore.shared
        let prevDemoMode = store.isSimulatorDemoMode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        let prevPrivacyUnlocked = store.isPrivacySpaceUnlocked
        let prevPasscodeToken = store.storage.aiLabPasscodeToken()
        let prevAiConfig = store.storage.aiConfig()
        let prevDefaultAiSecret = store.storage.aiSecret()
        let prevActiveProfileId = prevAiConfig.activeProfileId
        let prevActiveProfileSecret = prevActiveProfileId.isEmpty
            ? ""
            : store.storage.aiSecret(forProfileId: prevActiveProfileId)
        let dummyProfileId = "v20_sim21_dummy_profile"

        defer {
            window.rootViewController?.dismiss(animated: false)
            store.storage.saveAiConfig(prevAiConfig)
            try? store.storage.setAiSecret(prevDefaultAiSecret)
            if !prevActiveProfileId.isEmpty {
                try? store.storage.setAiSecret(prevActiveProfileSecret, forProfileId: prevActiveProfileId)
            }
            try? store.storage.setAiSecret("", forProfileId: dummyProfileId)
            store.storage.saveAiLabPasscodeToken(prevPasscodeToken)
            store.reloadAiLabClaims()
            if prevPrivacyUnlocked {
                store.unlockPrivacySpace()
            } else {
                store.lockPrivacySpace()
            }
            store.isSimulatorDemoMode = prevDemoMode
            store.reloadConfig()
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.makeKeyAndVisible()
        }

        store.isSimulatorDemoMode = true
        store.reloadConfig()

        let coordinator = RootNavigationCoordinator()
        let host = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )

        // 1. CinemaPlayerViewController (demoPreviewMode: true) floating AI HUD geometry & UIMenu contract
        UIView.performWithoutAnimation {
            store.presentPlayer(
                from: host,
                video: SimulatorDemoFixtures.featuredVideo,
                site: SimulatorDemoFixtures.demoSite,
                lines: SimulatorDemoFixtures.featuredVideo.lines,
                initialLineIndex: 0,
                initialEpisodeIndex: 0,
                startPositionMs: 120_000,
                isLive: false,
                demoPreviewMode: true
            )
        }
        await settle(seconds: 0.75)

        let playerVC = try XCTUnwrap(
            findDescendant(ofType: CinemaPlayerViewController.self, in: host),
            "CinemaPlayerViewController was not presented in demoPreviewMode for testSim21"
        )
        XCTAssertNotNil(playerVC.view.window, "CinemaPlayerViewController must be attached to active window")
        let aiHud = playerVC.inspectAiFloatingHudForTesting()
        XCTAssertFalse(aiHud.aiButtonHidden, "V20 floating AI HUD button must remain visible in demoPreviewMode")
        XCTAssertLessThanOrEqual(
            abs(aiHud.aiButtonFrame.width - 44.0),
            0.5,
            "V20 floating AI button width must be 44pt (got \(aiHud.aiButtonFrame.width))"
        )
        XCTAssertLessThanOrEqual(
            abs(aiHud.aiButtonFrame.height - 44.0),
            0.5,
            "V20 floating AI button height must be 44pt (got \(aiHud.aiButtonFrame.height))"
        )
        XCTAssertLessThanOrEqual(
            aiHud.centerYDelta,
            1.0,
            "V20 floating AI button must align horizontally with lockToggleButton (delta=\(aiHud.centerYDelta))"
        )
        XCTAssertGreaterThan(
            aiHud.aiButtonFrame.midX,
            aiHud.lockButtonFrame.midX,
            "V20 floating AI button must stay positioned on the right edge opposite lockToggleButton"
        )
        XCTAssertTrue(aiHud.showsMenuAsPrimaryAction, "V20 floating AI button must set showsMenuAsPrimaryAction = true")
        XCTAssertTrue(aiHud.hasMenuMounted, "V20 floating AI button must have native UIMenu mounted")

        playerVC.dismiss(animated: false)
        await settle(seconds: 0.35)

        // 2. MarcoModalPresenter chained presentation while modal A is actively dismissing
        let modalA = UIViewController()
        modalA.view.backgroundColor = .systemIndigo
        MarcoModalPresenter.present(modalA, from: host, animated: false)
        await settle(seconds: 0.2)
        XCTAssertNotNil(modalA.presentingViewController, "Modal A must be presented before chained dismiss test")

        let modalB = UIViewController()
        modalB.view.backgroundColor = .systemTeal
        modalA.dismiss(animated: true)
        MarcoModalPresenter.present(modalB, from: host)
        await settle(seconds: 0.8)
        XCTAssertNotNil(
            modalB.presentingViewController,
            "MarcoModalPresenter.present must never drop modal B when called while modal A is still dismissing"
        )
        modalB.dismiss(animated: false)
        await settle(seconds: 0.25)

        // 3. AiLabSettingsViewController strict Ed25519 lock & Privacy Space stealth footer
        store.lockPrivacySpace()
        XCTAssertFalse(store.isPrivacySpaceUnlocked, "Privacy Space must be locked for stealth footer check")
        store.clearAiLabPasscode()

        var dummyCfg = store.storage.aiConfig()
        dummyCfg.activeProfileId = dummyProfileId
        dummyCfg.enabled = true
        store.storage.saveAiConfig(dummyCfg)
        try store.storage.setAiSecret("dummy-placeholder-api-key")
        try store.storage.setAiSecret("dummy-placeholder-api-key", forProfileId: dummyProfileId)

        XCTAssertFalse(
            store.isAiLabUnlocked,
            "AI Lab must stay strictly locked without valid Ed25519 passcode even when a dummy API key is saved"
        )

        let aiLabVC = AiLabSettingsViewController(store: store)
        aiLabVC.loadViewIfNeeded()
        aiLabVC.tableView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        aiLabVC.tableView.reloadData()
        aiLabVC.tableView.layoutIfNeeded()

        let section0Footer = aiLabVC.tableView(aiLabVC.tableView, titleForFooterInSection: 0)
        XCTAssertNil(
            section0Footer,
            "AiLabSettingsViewController section 0 Privacy Space stealth footer must stay nil when Privacy Space is locked"
        )

        // 4. PosterImageLoader anime (`an1`), motion-comic (`mc1`), and standard (`mc0`) cache key isolation
        let backfillAnime = PosterImageLoader.backfillKeyForTesting(
            title: "凡人修仙传",
            year: "2020",
            preferPortrait: true,
            wantMotionComic: false,
            isAnime: true
        )
        let backfillMotionComic = PosterImageLoader.backfillKeyForTesting(
            title: "凡人修仙传",
            year: "2020",
            preferPortrait: true,
            wantMotionComic: true,
            isAnime: false
        )
        let backfillStandard = PosterImageLoader.backfillKeyForTesting(
            title: "凡人修仙传",
            year: "2020",
            preferPortrait: true,
            wantMotionComic: false,
            isAnime: false
        )
        XCTAssertTrue(backfillAnime.contains("an1"), "Anime backfill cache key must carry an1 isolation tag: \(backfillAnime)")
        XCTAssertTrue(backfillMotionComic.contains("mc1"), "Motion-comic backfill cache key must carry mc1 tag: \(backfillMotionComic)")
        XCTAssertFalse(backfillMotionComic.contains("an1"), "Motion-comic backfill cache key must not carry an1: \(backfillMotionComic)")
        XCTAssertTrue(backfillStandard.contains("mc0"), "Standard backfill cache key must carry mc0 tag: \(backfillStandard)")
        XCTAssertFalse(backfillStandard.contains("an1"), "Standard backfill cache key must not carry an1: \(backfillStandard)")
        XCTAssertEqual(
            Set([backfillAnime, backfillMotionComic, backfillStandard]).count,
            3,
            "Backfill cache keys must strictly isolate anime, motion-comic, and standard entries"
        )

        let keyArtAnime = PosterImageLoader.textlessKeyArtCacheKeyForTesting(
            title: "凡人修仙传",
            year: "2020",
            preferPortrait: true,
            wantMotionComic: false,
            isAnime: true
        )
        let keyArtMotionComic = PosterImageLoader.textlessKeyArtCacheKeyForTesting(
            title: "凡人修仙传",
            year: "2020",
            preferPortrait: true,
            wantMotionComic: true,
            isAnime: false
        )
        let keyArtStandard = PosterImageLoader.textlessKeyArtCacheKeyForTesting(
            title: "凡人修仙传",
            year: "2020",
            preferPortrait: true,
            wantMotionComic: false,
            isAnime: false
        )
        XCTAssertTrue(keyArtAnime.contains("an1"), "Anime key-art cache key must carry an1 isolation tag: \(keyArtAnime)")
        XCTAssertTrue(keyArtMotionComic.contains("mc1"), "Motion-comic key-art cache key must carry mc1 tag: \(keyArtMotionComic)")
        XCTAssertFalse(keyArtMotionComic.contains("an1"), "Motion-comic key-art cache key must not carry an1: \(keyArtMotionComic)")
        XCTAssertTrue(keyArtStandard.contains("mc0"), "Standard key-art cache key must carry mc0 tag: \(keyArtStandard)")
        XCTAssertFalse(keyArtStandard.contains("an1"), "Standard key-art cache key must not carry an1: \(keyArtStandard)")
        XCTAssertEqual(
            Set([keyArtAnime, keyArtMotionComic, keyArtStandard]).count,
            3,
            "Textless key-art cache keys must strictly isolate anime, motion-comic, and standard entries"
        )
    }

    func testSim20_DynamicPillLiquidGlassDock() async throws {
        let env = simEnvironment()
        guard !env.isPad else { return }

        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: false,
            wantLandscape: env.wantLandscape
        )
        defer {
            coordinator.setBottomDockStyleOverrideForTesting(nil)
            window.overrideUserInterfaceStyle = .unspecified
            window.rootViewController = originalRoot
        }

        coordinator.setBottomDockStyleOverrideForTesting(.dynamicPill)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        await settle(seconds: 0.35)

        let pill = try XCTUnwrap(
            coordinator.dynamicPillDockViewForTesting,
            "RootNavigationCoordinator must mount MarcoDynamicPillDockView"
        )
        let classicDock = try XCTUnwrap(
            coordinator.floatingDockViewForTesting,
            "RootNavigationCoordinator must retain MarcoFloatingDockView for classic mode"
        )

        XCTAssertFalse(pill.isHidden, "Dynamic Pill must be visible when .dynamicPill style is active")
        XCTAssertGreaterThan(pill.alpha, 0.9, "Dynamic Pill alpha must be visible on iPhone Home")
        XCTAssertTrue(pill.isUserInteractionEnabled, "Dynamic Pill must accept user interaction")
        XCTAssertTrue(classicDock.isHidden || classicDock.alpha < 0.05, "Classic Dock must stay hidden when Dynamic Pill is active")

        // Verify Android-aligned Persistent Editorial Top Bar mounts with `发现 · 直播 · 我的` + borderless Brand Wordmark
        let editorialTopBar = try XCTUnwrap(
            coordinator.editorialTopBarViewForTesting,
            "RootNavigationCoordinator must mount MarcoEditorialTopBarView for Dynamic Pill mode"
        )
        XCTAssertFalse(editorialTopBar.isHidden, "Editorial Top Bar must be visible in Dynamic Pill mode on Home")
        XCTAssertGreaterThan(editorialTopBar.alpha, 0.9)
        XCTAssertEqual(editorialTopBar.tabButtonsForTesting.count, 3, "Editorial Top Bar must render 发现 · 直播 · 我的 tabs")
        XCTAssertTrue(editorialTopBar.usesBorderlessBrandWordmarkForTesting, "Editorial Top Bar on Home must render borderless official Brand Wordmark")

        // Verify >= 44pt HIG hit targets & accurate hitTest routing
        for button in [
            pill.deckActionButtonForTesting,
            pill.searchActionButtonForTesting,
            pill.settingsActionButtonForTesting,
        ] {
            XCTAssertGreaterThanOrEqual(button.bounds.width, 44.0, "Dynamic Pill control width must be >= 44pt")
            XCTAssertGreaterThanOrEqual(button.bounds.height, 44.0, "Dynamic Pill control height must be >= 44pt")
            let centerInPill = button.convert(CGPoint(x: button.bounds.midX, y: button.bounds.midY), to: pill)
            XCTAssertTrue(pill.hitTest(centerInPill, with: nil) === button, "Dynamic Pill hitTest must route directly to \(button.accessibilityIdentifier ?? "button")")
        }

        // Capture Dark Mode Home with Brand Tactile Dynamic Pill & Editorial Top Bar
        window.overrideUserInterfaceStyle = .dark
        window.setNeedsLayout()
        window.layoutIfNeeded()
        _ = try await captureWindow(window, filename: "\(env.prefix)_25_dynamic_pill_dark.png", settleSeconds: 0.35)

        // Verify multi-button long-press settings popup menu is mounted (including inline dock toggle)
        XCTAssertNotNil(
            pill.settingsActionButtonForTesting.menu,
            "Dynamic Pill settings button must expose multi-button long-press UIMenu"
        )
        XCTAssertFalse(
            pill.settingsActionButtonForTesting.showsMenuAsPrimaryAction,
            "Tap on settings must open Settings directly while long-press shows multi-button menu"
        )

        // Verify upward curved tactile card fan showcase opens cleanly with the OTHER 5 cards (excluding held bottom card)
        pill.presentArcFanForTesting(animated: false)
        XCTAssertTrue(pill.isArcFanPresentedForTesting, "Long-press upward card fan overlay must present")
        XCTAssertEqual(
            pill.arcFanItemCountForTesting,
            DynamicPillCardKind.allCases.count - 1,
            "Upward card fan must show only the other 5 cards and never duplicate the currently held bottom card"
        )
        XCTAssertFalse(
            pill.arcFanPresentedKindsForTesting.contains(pill.frontCard),
            "Upward card fan must exclude the currently held front card"
        )
        XCTAssertEqual(
            pill.arcFanCardSizeForTesting.width,
            pill.deckCardSizeForTesting.width,
            accuracy: 2.0,
            "Upward fanned cards must match the Dynamic Pill card control width 1:1"
        )
        XCTAssertEqual(
            pill.arcFanCardSizeForTesting.height,
            pill.deckCardSizeForTesting.height,
            accuracy: 2.0,
            "Upward fanned cards must match the Dynamic Pill card control height 1:1"
        )
        _ = try await captureWindow(window, filename: "\(env.prefix)_25b_dynamic_pill_arc_fan.png", settleSeconds: 0.25)
        pill.dismissArcFanForTesting(animated: false)
        XCTAssertFalse(pill.isArcFanPresentedForTesting, "Upward card fan overlay must dismiss cleanly")

        // Verify scroll-down hides Dynamic Pill into a subtle bottom-edge blur mist + borderless floating official Brand Wordmark,
        // and scroll-stop blooms upward smoothly back into the full Dynamic Pill
        let fullWidth = pill.outerCapsuleViewForTesting.bounds.width
        pill.setScrollMinimized(true, animated: false)
        window.layoutIfNeeded()
        XCTAssertTrue(pill.isScrollMinimized)
        XCTAssertLessThan(pill.outerCapsuleViewForTesting.bounds.width, fullWidth - 40.0, "Scrolled shell footprint must contract toward floating logo anchor")
        XCTAssertLessThan(pill.outerCapsuleViewForTesting.alpha, 0.05, "Outer Dynamic Pill capsule must fade out into bottom mist while scrolling")
        XCTAssertFalse(pill.bottomMistBlurViewForTesting.isHidden, "Bottom-edge blur mist band must appear while scrolling")
        XCTAssertGreaterThan(pill.bottomMistBlurViewForTesting.alpha, 0.8)
        XCTAssertFalse(pill.slimBrandButtonForTesting.isHidden, "Borderless official Brand Wordmark must float over bottom mist while scrolling")
        XCTAssertGreaterThan(pill.slimBrandButtonForTesting.alpha, 0.9)
        _ = try await captureWindow(window, filename: "\(env.prefix)_25c_dynamic_pill_bottom_mist.png", settleSeconds: 0.20)
        pill.setScrollMinimized(false, animated: false)
        window.layoutIfNeeded()
        XCTAssertFalse(pill.isScrollMinimized)
        XCTAssertGreaterThan(pill.outerCapsuleViewForTesting.alpha, 0.95)
        XCTAssertTrue(pill.bottomMistBlurViewForTesting.isHidden, "Bottom mist band must hide when full Dynamic Pill expands")
        XCTAssertEqual(pill.outerCapsuleViewForTesting.bounds.width, fullWidth, accuracy: 2.0)

        // Verify full 6-card cyclic advance + playback-return Resume activation + Light Mode adaptive vs ceramic captures
        XCTAssertEqual(pill.frontCard, .brand)
        for expected in [DynamicPillCardKind.resume, .source, .live, .cloud, .favorites, .brand] {
            pill.advanceCardForTesting(animated: false)
            XCTAssertEqual(pill.frontCard, expected)
        }
        pill.setHasWatchHistory(true)
        pill.updateCard(
            .resume,
            content: MarcoDynamicPillCardContent(
                title: "沙丘2",
                subtitle: "正片 · 18:42 / 2:46:00",
                badge: "续播",
                progress: 0.34
            )
        )
        pill.markPlaybackReturned(animated: false)
        XCTAssertEqual(pill.frontCard, .resume, "Playback return with watch history must activate .resume card")

        window.overrideUserInterfaceStyle = .light
        pill.setOverDarkBackdrop(true, tintColor: UIColor(red: 0.22, green: 0.16, blue: 0.11, alpha: 1.0), animated: false)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        XCTAssertTrue(pill.effectiveDarkAppearanceForTesting, "Light Mode over dark immersive Hero must adapt Dynamic Pill to harmonized smoked dark palette")
        _ = try await captureWindow(window, filename: "\(env.prefix)_26_dynamic_pill_resume_light.png", settleSeconds: 0.30)

        // Switch to a real Light-canvas tab (.live) so Home Hero async callbacks cannot race the Light Ceramic check
        coordinator.selectSection(.live)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        await settle(seconds: 0.20)
        XCTAssertFalse(pill.effectiveDarkAppearanceForTesting, "Light Mode on Light-canvas tabs must render crisp Light Ceramic pill with high-contrast icons")
        _ = try await captureWindow(window, filename: "\(env.prefix)_26b_dynamic_pill_light_ceramic.png", settleSeconds: 0.25)
        coordinator.selectSection(.home)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        // Verify toggling back to Classic 4-Dock cleanly hides Editorial Top Bar and restores Classic Dock
        coordinator.setBottomDockStyleOverrideForTesting(.classicDock)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        XCTAssertTrue(editorialTopBar.isHidden || editorialTopBar.alpha < 0.05, "Editorial Top Bar must hide in Classic 4-Dock mode")
        XCTAssertFalse(classicDock.isHidden, "Classic 4-Dock must reappear when switched back")

        // Verify AppearanceSettingsViewController exposes the bottom dock style selector cleanly
        let appearanceVC = AppearanceSettingsViewController(store: AppStateStore.shared)
        appearanceVC.loadViewIfNeeded()
        appearanceVC.tableView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        appearanceVC.tableView.reloadData()
        let dockRow = appearanceVC.tableView(appearanceVC.tableView, cellForRowAt: IndexPath(row: 5, section: 1))
        XCTAssertEqual(dockRow.accessibilityIdentifier, "marco.settings.appearance.bottom_dock_style")
    }

    func testSim22_FloatingSearchSourceGroupsAndOnlineSubtitles() async throws {
        let env = simEnvironment()
        guard !env.isPad else { return }

        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(
            coordinator,
            window: window,
            scene: scene,
            isPad: false,
            wantLandscape: env.wantLandscape
        )
        defer {
            window.rootViewController = originalRoot
        }

        // 1. Single-tap search presents floating search overlay with grab handle and expands cleanly to SearchViewController
        coordinator.presentFloatingSearchForTesting(initialQuery: "沙丘", animated: false)
        await settle(seconds: 0.20)
        XCTAssertTrue(coordinator.isFloatingSearchPresentedForTesting, "Floating search overlay must be presented")
        let overlay = try XCTUnwrap(coordinator.floatingSearchOverlayForTesting)
        XCTAssertEqual(overlay.inputTextFieldForTesting.text, "沙丘")
        XCTAssertEqual(overlay.grabHandleViewForTesting.accessibilityIdentifier, "marco.floating_search.grab_handle")

        overlay.triggerExpandToFullSearchForTesting()
        await settle(seconds: 0.35)
        XCTAssertFalse(coordinator.isFloatingSearchPresentedForTesting, "Floating search overlay must dismiss on expansion")
        let searchVC = try XCTUnwrap(
            findDescendant(ofType: SearchViewController.self, in: coordinator),
            "Expanding floating search overlay must push full SearchViewController"
        )
        searchVC.applySearchScope(.adHoc(siteKeys: [SimulatorDemoFixtures.demoSite.key]), triggerSearchIfQueryPresent: false)
        XCTAssertEqual(
            searchVC.activeSourceScopeForTesting,
            .adHoc(siteKeys: [SimulatorDemoFixtures.demoSite.key]),
            "SearchViewController must support one-time ad-hoc single/multi source scope"
        )

        // 2. DanmuSettingsViewController exposes the Online Subtitle API Configuration section
        let danmuSettingsVC = DanmuSettingsViewController(store: AppStateStore.shared)
        danmuSettingsVC.loadViewIfNeeded()
        danmuSettingsVC.tableView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        danmuSettingsVC.tableView.reloadData()
        XCTAssertEqual(danmuSettingsVC.numberOfSections(in: danmuSettingsVC.tableView), 6)
        let apiRow = danmuSettingsVC.tableView(danmuSettingsVC.tableView, cellForRowAt: IndexPath(row: 0, section: 4))
        XCTAssertEqual(apiRow.accessibilityIdentifier, "marco.settings.danmu.online_subtitle_api")

        // 3. OnlineSubtitleApiConfigViewController & OnlineSubtitleSearchSheetViewController load cleanly without AutoLayout errors
        let apiConfigVC = OnlineSubtitleApiConfigViewController(store: AppStateStore.shared, isPrivateSpace: false)
        apiConfigVC.loadViewIfNeeded()
        apiConfigVC.tableView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        apiConfigVC.tableView.reloadData()
        XCTAssertEqual(apiConfigVC.numberOfSections(in: apiConfigVC.tableView), 4)

        let subtitleSheet = OnlineSubtitleSearchSheetViewController(
            store: AppStateStore.shared,
            rawTitle: "Inception (2010)",
            year: "2010",
            isPrivateSpace: false
        ) { _ in }
        subtitleSheet.loadViewIfNeeded()
        subtitleSheet.view.frame = CGRect(x: 0, y: 0, width: 390, height: 640)
        subtitleSheet.view.layoutIfNeeded()
        XCTAssertEqual(subtitleSheet.view.accessibilityIdentifier, "marco.online_subtitle.sheet")
        XCTAssertEqual(subtitleSheet.navigationItem.rightBarButtonItem?.accessibilityIdentifier, "marco.online_subtitle.api_config_button")
    }

    func testSim23_LandscapeCardPrefersAuthenticHorizontalArtworkOverPortraitPoster() async throws {
        func makeSyntheticImage(color: UIColor, size: CGSize) -> UIImage {
            let fmt = UIGraphicsImageRendererFormat.default()
            fmt.scale = 1.0
            fmt.opaque = true
            return UIGraphicsImageRenderer(size: size, format: fmt).image { ctx in
                color.setFill()
                ctx.fill(CGRect(origin: .zero, size: size))
            }
        }

        AppStateStore.shared.isSimulatorDemoMode = true

        let portraitImg = makeSyntheticImage(color: .systemOrange, size: CGSize(width: 240, height: 360))
        let squareImg = makeSyntheticImage(color: .systemTeal, size: CGSize(width: 500, height: 500))
        let tinyWideImg = makeSyntheticImage(color: .systemGray, size: CGSize(width: 480, height: 270))
        let landscapeImg = makeSyntheticImage(color: .systemBlue, size: CGSize(width: 960, height: 540))

        XCTAssertFalse(PosterImageLoader.isLandscapeCardImage(portraitImg))
        XCTAssertFalse(PosterImageLoader.isLandscapeCardImage(squareImg))
        XCTAssertTrue(PosterImageLoader.isLandscapeCardImage(landscapeImg))

        XCTAssertFalse(PosterImageLoader.isAcceptableLandscapeCardImage(portraitImg))
        XCTAssertFalse(PosterImageLoader.isAcceptableLandscapeCardImage(tinyWideImg))
        XCTAssertTrue(PosterImageLoader.isAcceptableLandscapeCardImage(landscapeImg))
        XCTAssertTrue(PosterImageLoader.isAcceptableLandscapeCardDimensions(width: 640, height: 360))
        XCTAssertFalse(PosterImageLoader.isAcceptableLandscapeCardDimensions(width: 639, height: 360))
        XCTAssertFalse(PosterImageLoader.isAcceptableLandscapeCardDimensions(width: 720, height: 720))

        XCTAssertFalse(
            PosterImageLoader.isLikelyDirectLandscapeOrLocalUrl(
                "https://img3.doubanio.com/view/photo/l_ratio_poster/public/p2910000001.jpg"
            )
        )
        XCTAssertTrue(
            PosterImageLoader.isLikelyDirectLandscapeOrLocalUrl(
                "https://emby.marco.test/Items/42/Images/Backdrop/0"
            )
        )
        XCTAssertTrue(
            PosterImageLoader.isLikelyDirectLandscapeOrLocalUrl(
                "https://vcover.marco.test/vcover_hz_pic/0/sample.jpg"
            )
        )

        XCTAssertEqual(
            PosterImageLoader.extractDoubanSubjectId(fromVideoId: "curated:weekly_trending:36123456"),
            "36123456"
        )
        XCTAssertNil(PosterImageLoader.extractDoubanSubjectId(fromVideoId: "curated:tmdb:550"))
        XCTAssertNil(PosterImageLoader.extractDoubanSubjectId(fromVideoId: "curated:bili:28228367"))

        let uniqueTitle = "光影横版回归片_\(UUID().uuidString.prefix(6))"
        let portraitUrl = "https://img3.doubanio.com/view/photo/l_ratio_poster/public/p_\(UUID().uuidString).jpg"
        PosterImageLoader.shared.storeMemoryImageForTesting(
            portraitImg,
            urlString: portraitUrl,
            isPrivate: false,
            preferHighRes: false,
            maxPixelDimension: 780
        )

        let cardModel = PosterCardModel(
            id: "radar|curated:weekly_trending:36123456",
            title: uniqueTitle,
            subtitle: "2024 · 悬疑",
            badge: "★ 8.5",
            posterURL: portraitUrl,
            isPrivate: false,
            year: "2024",
            videoId: "curated:weekly_trending:36123456"
        )

        // 1. Before landscape artwork resolves, cached portrait renders immediately with hasLoadedLandscapeArtwork == false
        let cell = LandscapeCardCell(frame: CGRect(x: 0, y: 0, width: 256, height: 184))
        cell.layoutIfNeeded()
        cell.configure(with: cardModel, showPlayGlyph: false)
        XCTAssertTrue(cell.hasLoadedRealArtworkForTesting)
        XCTAssertFalse(cell.hasLoadedLandscapeArtworkForTesting)
        XCTAssertTrue(cell.displayedPosterImageForTesting === portraitImg)

        // 2. Once landscape artwork mirrors into cache, reloadArtworkIfNeeded upgrades the card immediately
        PosterImageLoader.shared.mirrorScrapedLandscapeArtwork(
            landscapeImg,
            resolvedUrl: "https://image.tmdb.org/t/p/w1280/sim23_landscape.jpg",
            title: uniqueTitle,
            year: "2024",
            isPrivate: false
        )
        XCTAssertTrue(
            PosterImageLoader.shared.cachedLandscapeCardArtwork(
                urlString: portraitUrl,
                isPrivate: false,
                title: uniqueTitle,
                year: "2024"
            ) === landscapeImg,
            "cachedLandscapeCardArtwork must prefer mirrored 16:9 landscape artwork over vertical posterURL"
        )
        XCTAssertNil(
            PosterImageLoader.shared.cachedLandscapeCardArtwork(
                urlString: portraitUrl,
                isPrivate: true,
                title: uniqueTitle,
                year: "2024"
            ),
            "Privacy Space cards must never read public mirrored landscape caches"
        )

        cell.reloadArtworkIfNeeded()
        XCTAssertTrue(cell.hasLoadedLandscapeArtworkForTesting)
        XCTAssertTrue(
            cell.displayedPosterImageForTesting === landscapeImg,
            "LandscapeCardCell.reloadArtworkIfNeeded must upgrade temporary portrait fallback to verified 16:9 artwork"
        )

        // 3. A newly configured LandscapeCardCell hits the verified landscape image in 0ms instead of cropping portraitUrl
        let freshCell = LandscapeCardCell(frame: CGRect(x: 0, y: 0, width: 256, height: 184))
        freshCell.layoutIfNeeded()
        freshCell.configure(with: cardModel, showPlayGlyph: true)
        XCTAssertTrue(freshCell.hasLoadedRealArtworkForTesting)
        XCTAssertTrue(freshCell.hasLoadedLandscapeArtworkForTesting)
        XCTAssertTrue(
            freshCell.displayedPosterImageForTesting === landscapeImg,
            "Fresh LandscapeCardCell must display verified 16:9 landscape artwork synchronously over cached vertical poster"
        )
    }

    @MainActor
    func testSim24_AlwaysClockZeroRootRelayoutAndConfigCenterLazyPush() async throws {
        // 1. Pushing ConfigCenterViewController from NetdiskAccountsSettingsViewController must NOT eagerly build
        //    collapsed UITextView detail bodies (0 built detail cards on default open, 11 brand squircles intact).
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let origDemo = AppStateStore.shared.isSimulatorDemoMode
        AppStateStore.shared.isSimulatorDemoMode = true
        defer {
            AppStateStore.shared.isSimulatorDemoMode = origDemo
            if let originalRoot = originalRoot {
                window.rootViewController = originalRoot
                window.makeKeyAndVisible()
            }
        }
        let netdiskSettings = NetdiskAccountsSettingsViewController(store: AppStateStore.shared)
        let nav = UINavigationController(rootViewController: netdiskSettings)
        _ = await mountInWindow(nav, window: window, scene: scene, isPad: false, wantLandscape: false)
        await settle(seconds: 0.25)

        let cfgVC = ConfigCenterViewController(store: AppStateStore.shared)
        nav.pushViewController(cfgVC, animated: false)
        cfgVC.view.layoutIfNeeded()
        XCTAssertEqual(
            cfgVC.builtDetailCardCountForTesting,
            0,
            "Collapsed netdisk cards must lazily defer UITextView detail construction on initial Config Center push"
        )
        let squircles = findAllSubviews(ofType: MarcoGradientSquircleView.self, in: cfgVC.view)
        XCTAssertGreaterThanOrEqual(squircles.count, 11)

        let filteredVC = ConfigCenterViewController(store: AppStateStore.shared, initialDriveFilter: .quark)
        filteredVC.loadViewIfNeeded()
        XCTAssertEqual(
            filteredVC.builtDetailCardCountForTesting,
            1,
            "Opening Config Center focused on one drive must build only that expanded card's detail body"
        )

        // 2. CinemaPlayerViewController always-visible top-right progress & clock overlay must NEVER trigger
        //    root viewDidLayoutSubviews() during steady-state 1Hz playback ticks when HUD is hidden.
        let origAlwaysClock = AppStateStore.shared.storage.preferences().playerAlwaysShowClock
        AppStateStore.shared.storage.updatePreferences { $0.playerAlwaysShowClock = true }
        defer {
            AppStateStore.shared.storage.updatePreferences { $0.playerAlwaysShowClock = origAlwaysClock }
        }

        let vodCtx = CinemaPlayerLaunchContext(
            video: CmsVideo(
                id: "sim24_clock_perf",
                title: "时钟防卡顿回归测试",
                lines: [CmsLine(id: "l1", name: "测试线路", episodes: [CmsEpisode(name: "第1集", url: "https://media.marco.test/demo.m3u8")])]
            ),
            isLive: false,
            demoPreviewMode: true
        )
        let player = CinemaPlayerViewController(
            context: vodCtx,
            cmsClient: AppStateStore.shared.cmsClient,
            storage: AppStateStore.shared.storage,
            danmuService: AppStateStore.shared.danmuService,
            castService: AppStateStore.shared.castService
        )
        _ = await mountInWindow(player, window: window, scene: scene, isPad: false, wantLandscape: true)
        player.setHudVisibleForTesting(false)
        player.simulatePlaybackPositionTickForTesting(positionMs: 120_000, durationMs: 2_700_000)
        player.view.layoutIfNeeded()

        let baselineLayoutCount = player.viewDidLayoutCountForTesting
        for sec in 121...135 {
            player.simulatePlaybackPositionTickForTesting(positionMs: Int64(sec) * 1000, durationMs: 2_700_000)
            player.view.layoutIfNeeded()
        }
        XCTAssertEqual(
            player.viewDidLayoutCountForTesting,
            baselineLayoutCount,
            "Steady-state 1Hz always-clock ticks must trigger ZERO CinemaPlayerViewController.viewDidLayoutSubviews() passes"
        )
        XCTAssertTrue(
            player.alwaysClockDisplayTextForTesting.contains("02:15 / 45:00"),
            "Always-clock overlay must still display up-to-date playback timecode, got \(player.alwaysClockDisplayTextForTesting)"
        )
    }

    @MainActor
    func testSim25_BrandHubInstantMenuSitePickerZeroLagAndTwoPassSubtitleDanmakuPixels() async throws {
        // 1. Pixel-level verification on real iOS Simulator CoreText / PingFang SC:
        //    Two-pass compositing (Pass 1 black rounded outline + Pass 2 solid fill on top) must produce
        //    dense opaque fill pixels AND dense dark outer outline pixels, with ZERO negative .strokeWidth.
        func countRgbaPixels(
            in image: UIImage,
            predicate: (_ r: UInt8, _ g: UInt8, _ b: UInt8, _ a: UInt8) -> Bool
        ) throws -> Int {
            let cg = try XCTUnwrap(image.cgImage, "Expected CGImage backing rendered text snapshot")
            let width = cg.width
            let height = cg.height
            XCTAssertGreaterThan(width, 20)
            XCTAssertGreaterThan(height, 16)
            var buffer = [UInt8](repeating: 0, count: width * height * 4)
            let colorSpace = CGColorSpaceCreateDeviceRGB()
            let bitmapInfo = CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.premultipliedLast.rawValue
            let ctx = try XCTUnwrap(
                CGContext(
                    data: &buffer,
                    width: width,
                    height: height,
                    bitsPerComponent: 8,
                    bytesPerRow: width * 4,
                    space: colorSpace,
                    bitmapInfo: bitmapInfo
                )
            )
            ctx.clear(CGRect(x: 0, y: 0, width: width, height: height))
            ctx.draw(cg, in: CGRect(x: 0, y: 0, width: width, height: height))
            var count = 0
            for idx in stride(from: 0, to: buffer.count, by: 4) {
                if predicate(buffer[idx], buffer[idx + 1], buffer[idx + 2], buffer[idx + 3]) {
                    count += 1
                }
            }
            return count
        }

        let subtitleImg = MarcoOutlinedSubtitleLabel.renderTwoPassSnapshotForTesting(
            text: "即便告别尘世\n你们还都是灭霸大人的子民",
            fontSize: 22.0,
            maxWidth: 380.0,
            scale: 2.0
        )
        let subtitleWhitePixels = try countRgbaPixels(in: subtitleImg) { r, g, b, a in
            a >= 230 && r >= 220 && g >= 220 && b >= 220
        }
        let subtitleDarkOutlinePixels = try countRgbaPixels(in: subtitleImg) { r, g, b, a in
            a >= 150 && r <= 45 && g <= 45 && b <= 45
        }
        XCTAssertGreaterThanOrEqual(
            subtitleWhitePixels,
            1500,
            "Two-pass subtitle rendering must produce dense solid white PingFang SC glyph interiors (got \(subtitleWhitePixels))"
        )
        XCTAssertGreaterThanOrEqual(
            subtitleDarkOutlinePixels,
            1500,
            "Two-pass subtitle rendering must produce crisp dark outer outline halos (got \(subtitleDarkOutlinePixels))"
        )

        let yellowDanmakuImg = DanmakuMetalLayerView.renderOutlinedDanmakuImageForTesting(
            text: "灭霸大人太帅了 666",
            colorRgb: 0xFFE600,
            fontSize: 20.0,
            scale: 2.0
        )
        let yellowFillPixels = try countRgbaPixels(in: yellowDanmakuImg) { r, g, b, a in
            a >= 230 && r >= 210 && g >= 180 && b <= 60
        }
        let yellowOutlinePixels = try countRgbaPixels(in: yellowDanmakuImg) { r, g, b, a in
            a >= 150 && r <= 45 && g <= 45 && b <= 45
        }
        XCTAssertGreaterThanOrEqual(
            yellowFillPixels,
            400,
            "Two-pass colored danmaku must produce solid vibrant yellow glyph interiors (got \(yellowFillPixels))"
        )
        XCTAssertGreaterThanOrEqual(
            yellowOutlinePixels,
            400,
            "Two-pass colored danmaku must produce crisp dark outer outline halos (got \(yellowOutlinePixels))"
        )

        let whiteDanmakuImg = DanmakuMetalLayerView.renderOutlinedDanmakuImageForTesting(
            text: "即便告别尘世",
            colorRgb: 0xFFFFFF,
            fontSize: 20.0,
            scale: 2.0
        )
        let whiteDanmakuFillPixels = try countRgbaPixels(in: whiteDanmakuImg) { r, g, b, a in
            a >= 230 && r >= 220 && g >= 220 && b >= 220
        }
        XCTAssertGreaterThanOrEqual(
            whiteDanmakuFillPixels,
            300,
            "Two-pass white danmaku must produce dense solid white glyph interiors (got \(whiteDanmakuFillPixels))"
        )

        // Verify CinemaPlayerViewController subtitle attributed text contains ZERO negative .strokeWidth
        let vodCtx = CinemaPlayerLaunchContext(
            video: CmsVideo(
                id: "sim25_subtitle_check",
                title: "双通道字幕描边验证",
                lines: [CmsLine(id: "l1", name: "测试线路", episodes: [CmsEpisode(name: "第1集", url: "https://media.marco.test/demo.m3u8")])]
            ),
            isLive: false,
            demoPreviewMode: true
        )
        let playerProbe = CinemaPlayerViewController(
            context: vodCtx,
            cmsClient: AppStateStore.shared.cmsClient,
            storage: AppStateStore.shared.storage,
            danmuService: AppStateStore.shared.danmuService,
            castService: AppStateStore.shared.castService
        )
        let styledSub = playerProbe.styledSubtitleAttributedTextForTesting("即便告别尘世\n你们还都是灭霸大人的子民")
        styledSub.enumerateAttributes(in: NSRange(location: 0, length: styledSub.length), options: []) { attrs, _, _ in
            XCTAssertNil(attrs[.strokeWidth], "Subtitle NSAttributedString must NEVER set .strokeWidth (two-pass label handles outer stroke)")
            XCTAssertNil(attrs[.strokeColor], "Subtitle NSAttributedString must NEVER set .strokeColor directly")
        }

        // 2. Dynamic Pill Top-Right Brand Hub Instant Non-Blocking Popover & Same-Frame Handoff
        let (_, isPad, _) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let origDemo = AppStateStore.shared.isSimulatorDemoMode
        AppStateStore.shared.isSimulatorDemoMode = true
        defer {
            AppStateStore.shared.isSimulatorDemoMode = origDemo
            if let originalRoot = originalRoot {
                window.rootViewController = originalRoot
                window.makeKeyAndVisible()
            }
        }

        if !isPad {
            let coordinator = RootNavigationCoordinator()
            _ = await mountInWindow(coordinator, window: window, scene: scene, isPad: false, wantLandscape: false)
            defer {
                coordinator.dismiss(animated: false)
                coordinator.setBottomDockStyleOverrideForTesting(nil)
            }
            coordinator.setBottomDockStyleOverrideForTesting(.dynamicPill)
            window.setNeedsLayout()
            window.layoutIfNeeded()
            await settle(seconds: 0.30)

            coordinator.presentEditorialBrandHubMenuForTesting()
            XCTAssertTrue(
                coordinator.isEditorialBrandHubMenuVisibleForTesting,
                "Dynamic Pill top-right brand hub must present lightweight non-blocking overlay immediately"
            )
            XCTAssertNil(
                coordinator.presentedViewController,
                "Brand hub popover must NOT occupy presentedViewController like a blocking UIAlertController"
            )

            coordinator.triggerEditorialBrandHubActionForTesting(.switchSource)
            XCTAssertFalse(
                coordinator.isEditorialBrandHubMenuVisibleForTesting,
                "Triggering a brand hub action must immediately release overlay state on the same frame"
            )
            await settle(seconds: 0.35)
            XCTAssertNotNil(
                findDescendant(ofType: SitePickerViewController.self, in: coordinator),
                "Selecting .switchSource from brand hub popover must present SitePickerViewController directly"
            )
            coordinator.dismiss(animated: false)
            await settle(seconds: 0.20)
        }

        // 3. SitePickerViewController Zero Redundant Pool Resolution During Typing
        let sitePicker = SitePickerViewController(store: AppStateStore.shared)
        let nav = UINavigationController(rootViewController: sitePicker)
        _ = await mountInWindow(nav, window: window, scene: scene, isPad: isPad, wantLandscape: false)
        await settle(seconds: 0.20)

        let baselineResolutions = sitePicker.poolResolutionCountForTesting
        XCTAssertEqual(
            baselineResolutions,
            1,
            "Opening SitePickerViewController must resolve enabled/disabled pools exactly once (got \(baselineResolutions))"
        )

        let rapidQueries = ["豆", "豆瓣", "4k", "网", "网盘", "影视", "not_found_xyz", "a", "b", ""]
        for query in rapidQueries {
            sitePicker.setSearchQueryForTesting(query)
        }
        await settle(seconds: 0.15)
        XCTAssertEqual(
            sitePicker.poolResolutionCountForTesting,
            baselineResolutions,
            "Typing 10 rapid search queries in SitePickerViewController must trigger ZERO redundant pool/JSON resolutions"
        )
    }

    @MainActor
    func testWalletReusesOffscreenCardsAndRetainsLiftedIdentity() throws {
        let deck = MarcoWalletCardStackView(frame: CGRect(x: 0, y: 0, width: 390, height: 760))
        let cards = (0..<500).map { index in
            MarcoWalletCardSpec(
                id: "test-\(index)", title: "订阅 \(index)", expandedBodyBuilder: { UIView() }, onTap: {}
            )
        }
        deck.setCards(cards)
        deck.layoutIfNeeded()
        XCTAssertEqual(deck.bounds.size, CGSize(width: 390, height: 760))
        XCTAssertEqual(deck.cardCountForTesting, 500)
        for i in [0, 240, 499, 321] {
            deck.scrollToCard(at: i, animated: false)
            XCTAssertEqual(deck.focalCardIdForTesting, "test-\(i)")
            XCTAssertLessThan(deck.mountedCardCountForTesting, 24)
        }
        // Pinch around the exposed top edge of a card partway down the screen.
        let cardHeight = deck.bounds.width * 0.84 / CGFloat(MarcoPhysicalDeckPhysics.aspectRatio)
        let before = deck.cardViewportCenterYsForTesting
        let anchor = before[324] - cardHeight / 2
        deck.pinchForTesting(scale: 1.22, at: anchor)
        let after = deck.cardViewportCenterYsForTesting
        XCTAssertEqual(after[324], before[324], accuracy: 1)
        XCTAssertGreaterThan(after[325] - after[324], before[325] - before[324])
        deck.pinchForTesting(scale: 1 / 1.22, at: anchor)
        XCTAssertEqual(deck.cardViewportCenterYsForTesting[324], before[324], accuracy: 1)
        XCTAssertTrue(deck.liftCard(withId: "test-321", animated: false))
        deck.setCards(Array(cards.reversed()))
        XCTAssertEqual(deck.liftedCardIdForTesting, "test-321")
        deck.putBackLiftedCard(animated: false)
        XCTAssertEqual(deck.focalCardIdForTesting, "test-321")
        XCTAssertLessThan(deck.mountedCardCountForTesting, 24)
    }

    @MainActor
    func testWalletPopupLeavesTheDeckVisibleAndScrollsOnlyItsForm() throws {
        for size in [CGSize(width: 320, height: 568), CGSize(width: 844, height: 390),
                     CGSize(width: 1024, height: 1366)] {
            let deck = MarcoWalletCardStackView(frame: CGRect(origin: .zero, size: size))
            deck.floatingStageHostView = deck
            var returns = 0
            let specs = [CGFloat(64), CGFloat(1400)].enumerated().map { index, height in
                MarcoWalletCardSpec(id: "popup-\(index)", title: "弹窗测试", expandedBodyBuilder: {
                    let form = UIView()
                    form.heightAnchor.constraint(equalToConstant: height).isActive = true
                    return form
                }, onPutBack: { returns += 1 }, onTap: {})
            }
            deck.setCards(specs)
            deck.layoutIfNeeded()
            for (index, spec) in specs.enumerated() {
                XCTAssertTrue(deck.liftCard(withId: spec.id, animated: false))
                let panel = try XCTUnwrap(findView(accessibilityIdentifier: "marco.wallet.popup.panel", in: deck))
                let backdrop = try XCTUnwrap(findView(accessibilityIdentifier: "marco.wallet.popup.backdrop", in: deck))
                let scroll = try XCTUnwrap(findView(accessibilityIdentifier: "marco.wallet.popup.scroll", in: panel) as? UIScrollView)
                let hero = try XCTUnwrap(findView(accessibilityIdentifier: "marco.wallet.popup.card", in: deck))
                XCTAssertLessThan(backdrop.backgroundColor?.cgColor.alpha ?? 1, 1)
                XCTAssertTrue(deck.bounds.insetBy(dx: 16, dy: 16).contains(panel.frame))
                XCTAssertEqual(panel.center.x, deck.bounds.midX, accuracy: 1)
                XCTAssertEqual(panel.center.y, deck.bounds.midY, accuracy: 1)
                XCTAssertGreaterThan(panel.layer.cornerRadius, 20)
                XCTAssertGreaterThan(scroll.bounds.height, 40)
                XCTAssertTrue(panel.frame.contains(hero.frame))
                if index == 0 {
                    XCTAssertEqual(scroll.bounds.height, 64, accuracy: 1)
                } else {
                    XCTAssertGreaterThan(scroll.contentSize.height, scroll.bounds.height)
                    let cardFrame = hero.frame
                    scroll.contentOffset.y = 100
                    XCTAssertEqual(hero.frame, cardFrame)
                }
                deck.tapBlankSpaceToPutBackForTesting(animated: false)
                XCTAssertFalse(deck.isFloatingCardVisibleForTesting)
                XCTAssertEqual(returns, index + 1)
            }
        }
    }

    @MainActor
    func testSim26_FloatingWalletDeckLiftPutBackCustomSourceGroupsAndMultiRatings() async throws {
        let (_, isPad, _) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let origDemo = AppStateStore.shared.isSimulatorDemoMode
        let store = AppStateStore.shared
        store.isSimulatorDemoMode = true
        defer {
            store.isSimulatorDemoMode = origDemo
            if let originalRoot = originalRoot {
                window.rootViewController = originalRoot
                window.makeKeyAndVisible()
            }
        }

        // 1. Unified 3-Way Full-Bleed Floating Wallet Deck (No Solid Top Nav Bar), 4 Clean Modes & Zero-Ghosting Lift
        let cfgVC = ConfigCenterViewController(store: store)
        let cfgNav = UINavigationController(rootViewController: cfgVC)
        _ = await mountInWindow(cfgNav, window: window, scene: scene, isPad: isPad, wantLandscape: false)
        await settle(seconds: 0.25)

        let netdiskDeck = cfgVC.netdiskWalletDeckForTesting
        XCTAssertTrue(cfgNav.isNavigationBarHidden, "Wallet canvas must hide solid UINavigationBar to avoid split header")
        XCTAssertEqual(netdiskDeck.frame, cfgVC.view.bounds, "walletDeck must span full-bleed edge-to-edge across view.bounds")
        XCTAssertEqual(cfgVC.activeWalletTabForTesting, .netdisk, "ConfigCenterViewController must open on .netdisk tab")
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.wallet.floating_tab_bar", in: cfgVC.view),
            "Bottom floating 3-way pill bar (订阅 / 直播 / 网盘) must be mounted"
        )
        XCTAssertEqual(netdiskDeck.cardCountForTesting, 11, "Personal netdisk wallet deck must stack all 11 drives")
        XCTAssertEqual(cfgVC.builtDetailCardCountForTesting, 0, "Collapsed wallet deck must lazily defer detail card construction")
        XCTAssertFalse(netdiskDeck.isFloatingCardVisibleForTesting, "No card should be expanded before user tap")
        XCTAssertEqual(netdiskDeck.activeSpacingModeForTesting, .fannedStack, "Wallet must open on readable Apple-Wallet fanned cascade")

        let picker = try XCTUnwrap(findView(
            accessibilityIdentifier: "marco.wallet.spacing_mode_pill", in: cfgVC.view
        ) as? UIButton)
        XCTAssertTrue(picker.showsMenuAsPrimaryAction)
        XCTAssertEqual(cfgVC.mainContentStackForTesting.frame.minY, cfgVC.view.safeAreaInsets.top + 4, accuracy: 1)
        XCTAssertEqual(picker.accessibilityValue, "叠放，层叠")
        for id in ["marco.config_center.sync_all_button", "marco.wallet.spacing_mode_pill",
                   "marco.settings.sources.add_resource_library", "marco.wallet.more_management_button"] {
            let tool = try XCTUnwrap(findView(accessibilityIdentifier: id, in: cfgVC.view) as? UIButton)
            XCTAssertFalse(tool.isHidden)
            XCTAssertGreaterThanOrEqual(tool.bounds.width, 44)
            XCTAssertGreaterThanOrEqual(tool.bounds.height, 44)
            if #available(iOS 15.0, *) {
                XCTAssertNotNil(tool.configuration?.image ?? tool.currentImage, id)
            } else {
                XCTAssertNotNil(tool.currentImage, id)
            }
        }
        let selector = try XCTUnwrap(findView(
            accessibilityIdentifier: "marco.wallet.tab_selector", in: cfgVC.view
        ) as? UISegmentedControl)
        XCTAssertEqual(selector.numberOfSegments, 3)
        XCTAssertEqual(selector.selectedSegmentIndex, MarcoWalletHubTab.netdisk.rawValue)
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) {
            let surface = try XCTUnwrap(findView(
                accessibilityIdentifier: "marco.wallet.tab_surface", in: cfgVC.view
            ) as? UIVisualEffectView)
            XCTAssertTrue(surface.effect is UIGlassEffect)
            XCTAssertNotNil(picker.configuration?.image)
        }
        #endif
        let menu = try XCTUnwrap(picker.menu)
        XCTAssertEqual(menu.children.count, 2, "Layout menu must expose inline stack group + 散开 (no 立体翻转)")
        let spacing = try XCTUnwrap(menu.children.first as? UIMenu)
        XCTAssertEqual(spacing.children.map(\.title), ["紧凑", "层叠", "舒展"])
        XCTAssertEqual(menu.children.dropFirst().map(\.title), ["散开"])
        XCTAssertFalse(menu.children.map(\.title).contains("立体翻转"))

        // Verify strict >= 60pt Z-clearance across adjacent cards so 3D clipping ("穿模") is impossible
        let zPositions = netdiskDeck.cardZPositionsForTesting
        for idx in 1..<zPositions.count {
            XCTAssertGreaterThanOrEqual(zPositions[idx] - zPositions[idx - 1], 60.0)
        }

        let quark = try XCTUnwrap(findView(
            accessibilityIdentifier: "marco.config_center.wallet_card.quark", in: netdiskDeck
        ) as? MarcoWalletCardView)
        let face = try XCTUnwrap(quark.subviews.first as? UIImageView)
        XCTAssertEqual(face.frame, quark.bounds, "The face must reach the lower edge without an offset duplicate rim")
        XCTAssertEqual(face.layer.borderWidth, 0)
        XCTAssertEqual(face.layer.cornerCurve, .continuous)
        XCTAssertLessThanOrEqual(quark.layer.shadowOffset.height, 2)
        netdiskDeck.setSpacingMode(.tightDeck, animated: false)
        netdiskDeck.resetScrollToTop(animated: false)
        cfgVC.view.layoutIfNeeded()
        XCTAssertEqual(netdiskDeck.activeSpacingModeForTesting, .tightDeck)
        let tightYs = netdiskDeck.cardViewportCenterYsForTesting
        XCTAssertGreaterThanOrEqual(tightYs.count, 2)
        XCTAssertGreaterThan(tightYs[1] - tightYs[0], 20.0, "Tight deck must expose upper card headers in Apple-Wallet order")
        XCTAssertLessThan(tightYs[1] - tightYs[0], 55.0, "Tight deck must keep cards compactly stacked")

        let firstHeader = quark.titleFrameForTesting
        XCTAssertGreaterThanOrEqual(firstHeader.minY, 2)
        XCTAssertGreaterThan(firstHeader.height, 14)
        XCTAssertLessThan(firstHeader.maxY, tightYs[1] - tightYs[0])
        // Measure the first two full rows. A fixed screen Y instead anchors
        // a later row and tucks the first card under the toolbar on zoom.
        let topEdge = netdiskDeck.deckTopInset
        netdiskDeck.pinchForTesting(scale: 1.55, at: topEdge)
        await settle(seconds: 0.70)
        XCTAssertEqual(picker.accessibilityValue, "叠放，层叠")
        XCTAssertEqual(netdiskDeck.activeSpacingModeForTesting, .fannedStack)
        let fannedYs = netdiskDeck.cardViewportCenterYsForTesting
        XCTAssertEqual(fannedYs[0], tightYs[0], accuracy: 1)
        XCTAssertGreaterThan(fannedYs[1] - fannedYs[0], 55.0, "Fanned stack must reveal upper card headers")
        XCTAssertLessThan(fannedYs[1] - fannedYs[0], 130.0, "Fanned stack must keep overlapping cascade")

        XCTAssertGreaterThan(quark.titleFrameForTesting.height, firstHeader.height)
        // A gentle pinch must survive release and a cancelled pinch.
        let startProgress = netdiskDeck.spacingProgress
        netdiskDeck.pinchForTesting(scale: 1.08, at: 160)
        let adjusted = netdiskDeck.spacingProgress
        XCTAssertGreaterThan(adjusted, startProgress)
        XCTAssertEqual(adjusted, MarcoPhysicalDeckPhysics.continuousLinearPinchProgress(
            from: startProgress, scale: 1.08
        ), accuracy: 1e-7)
        netdiskDeck.setSpacingProgress(0.74, animated: false)
        XCTAssertTrue(netdiskDeck.currentSpacingMode.isLinearStack)
        XCTAssertEqual(netdiskDeck.cardTransformsForTesting[1].m12, 0, accuracy: 0.0001)
        netdiskDeck.setSpacingProgress(adjusted, animated: false)
        netdiskDeck.scrollToCard(at: 2, animated: false)
        netdiskDeck.pinchForTesting(scale: 0.61, at: 200, cancelled: true)
        XCTAssertEqual(netdiskDeck.spacingProgress, adjusted)
        XCTAssertEqual(netdiskDeck.activeSpacingModeForTesting, .fannedStack)

        netdiskDeck.setSpacingMode(.spacedGallery, animated: true)
        await settle(seconds: 0.10)
        netdiskDeck.setSpacingMode(.scattered, animated: true)
        await settle(seconds: 0.70)
        XCTAssertEqual(netdiskDeck.activeSpacingModeForTesting, .scattered)
        XCTAssertEqual(netdiskDeck.focalCardIdForTesting, NetdiskProvider.defaultOrder[2].rawValue)
        XCTAssertEqual(picker.accessibilityValue, "散开")
        let centerBeforeDetail = quark.center
        let angleBeforeDetail = quark.layer.transform.m12
        XCTAssertGreaterThan(abs(angleBeforeDetail), 0.01)

        // Tapping a card hides the duplicate backing sourceCard during flight and restores its exact slot on put-back
        quark.sendActions(for: .touchUpInside)
        XCTAssertTrue(netdiskDeck.isLiftedSourceCardHiddenForTesting, "Backing deck card must hide while hero card is lifted")
        await settle(seconds: 0.50)
        XCTAssertEqual(netdiskDeck.liftedCardIdForTesting, "quark")
        netdiskDeck.tapBlankSpaceToPutBackForTesting(animated: true)
        await settle(seconds: 0.50)
        XCTAssertFalse(netdiskDeck.isFloatingCardVisibleForTesting)
        XCTAssertFalse(netdiskDeck.isLiftedSourceCardHiddenForTesting, "Backing deck card must unhide on put-back completion")
        XCTAssertEqual(netdiskDeck.focalCardIdForTesting, NetdiskProvider.defaultOrder[2].rawValue)
        XCTAssertEqual(quark.center, centerBeforeDetail)
        XCTAssertEqual(quark.layer.transform.m12, angleBeforeDetail, accuracy: 0.001)
        XCTAssertTrue(findView(accessibilityIdentifier: "marco.config_center.wallet_card.quark", in: netdiskDeck) === quark)

        netdiskDeck.setSpacingMode(.fannedStack, animated: false)
        netdiskDeck.resetScrollToTop(animated: false)
        netdiskDeck.pinchForTesting(scale: 1.6, at: topEdge)
        await settle(seconds: 0.70)
        cfgVC.view.layoutIfNeeded()
        XCTAssertEqual(netdiskDeck.activeSpacingModeForTesting, .spacedGallery)
        let galleryYs = netdiskDeck.cardViewportCenterYsForTesting
        XCTAssertEqual(galleryYs[0], tightYs[0], accuracy: 1)
        XCTAssertGreaterThan(galleryYs[1] - galleryYs[0], quark.bounds.height, "Spaced gallery must completely separate cards")

        netdiskDeck.pinchForTesting(scale: 0.65, at: 160)
        await settle(seconds: 0.70)
        XCTAssertEqual(netdiskDeck.activeSpacingModeForTesting, .fannedStack)
        netdiskDeck.resetScrollToTop(animated: false)

        // Verify shared-element top-docked card expansion & back button put-back
        let didLiftQuark = netdiskDeck.liftCard(withId: "quark", animated: false)
        XCTAssertTrue(didLiftQuark, "Expanding Quark card must succeed")
        XCTAssertTrue(netdiskDeck.isFloatingCardVisibleForTesting, "Docked detail stage must appear when a card is tapped")
        XCTAssertTrue(netdiskDeck.isLiftedSourceCardHiddenForTesting)
        XCTAssertEqual(netdiskDeck.liftedCardIdForTesting, "quark")
        XCTAssertEqual(cfgVC.builtDetailCardCountForTesting, 1, "Expanding a single netdisk pass must lazily construct only that card")
        XCTAssertTrue(cfgNav.topViewController === cfgVC)
        XCTAssertEqual(cfgNav.viewControllers.count, 1)
        XCTAssertEqual(cfgVC.floatingTabBarForTesting.alpha, 1)
        XCTAssertEqual(cfgVC.mainContentStackForTesting.alpha, 1)
        let popup = try XCTUnwrap(findView(accessibilityIdentifier: "marco.wallet.popup.panel", in: cfgNav.view))
        XCTAssertLessThan(popup.bounds.height, cfgNav.view.bounds.height * 0.85)
        let closePopup = try XCTUnwrap(findView(
            accessibilityIdentifier: "marco.wallet.detail.back_button", in: cfgNav.view
        ) as? UIButton)
        XCTAssertEqual(closePopup.accessibilityLabel, "关闭弹窗")
        closePopup.sendActions(for: .touchUpInside)
        await settle(seconds: 0.55)
        XCTAssertFalse(netdiskDeck.isFloatingCardVisibleForTesting, "Dismissing docked card must smoothly return it to the deck")
        XCTAssertNil(netdiskDeck.liftedCardIdForTesting)

        // Interrupt immediately, while the hero is still in flight.
        quark.sendActions(for: .touchUpInside)
        XCTAssertEqual(netdiskDeck.liftedCardIdForTesting, "quark")
        netdiskDeck.tapBlankSpaceToPutBackForTesting(animated: true)
        netdiskDeck.putBackLiftedCard(animated: true)
        await settle(seconds: 0.55)
        XCTAssertNil(netdiskDeck.liftedCardIdForTesting)
        XCTAssertNil(findView(accessibilityIdentifier: "marco.wallet.floating_card_overlay", in: cfgNav.view))

        // Opening a card in tightDeck and switching tabs cleans up any overlay immediately
        netdiskDeck.setSpacingMode(.tightDeck, animated: false)
        let lastDrive = try XCTUnwrap(NetdiskProvider.defaultOrder.last)
        XCTAssertTrue(netdiskDeck.liftCard(withId: lastDrive.rawValue, animated: true))
        cfgVC.selectWalletTabForTesting(.subscriptions, animated: false)
        XCTAssertNil(findView(accessibilityIdentifier: "marco.wallet.floating_card_overlay", in: cfgNav.view))

        for tab in [MarcoWalletHubTab.subscriptions, .live, .netdisk] {
            selector.selectedSegmentIndex = tab.rawValue
            selector.sendActions(for: .valueChanged)
            XCTAssertEqual(cfgVC.activeWalletTabForTesting, tab)
            XCTAssertEqual(cfgVC.floatingTabBarForTesting.selectedTab, tab)
            let addBtn = try XCTUnwrap(
                findView(accessibilityIdentifier: "marco.settings.sources.add_resource_library", in: cfgVC.view) as? UIButton
            )
            let manageBtn = try XCTUnwrap(
                findView(accessibilityIdentifier: "marco.wallet.more_management_button", in: cfgVC.view) as? UIButton
            )
            XCTAssertTrue(addBtn.showsMenuAsPrimaryAction && addBtn.menu?.children.isEmpty == false)
            XCTAssertTrue(manageBtn.showsMenuAsPrimaryAction && manageBtn.menu?.children.isEmpty == false)
        }
        XCTAssertEqual(netdiskDeck.cardCountForTesting, 11)

        // 2. Custom Source Group Persistence, Pan-Search Isolation & Dedicated PanSearchViewController
        let syntheticJson = """
        {"sites":[
          {"key":"sim26_demo","name":"分组回归片源","type":1,"api":"https://cms.marco.test/api.php/provide/vod/","searchable":1},
          {"key":"sim26_quanpan","name":"搜索|全盘","type":3,"api":"csp_PanSou","searchable":1}
        ]}
        """
        let importedSub = try await store.addSubscriptionFromRawInput(
            syntheticJson,
            name: "Sim26分组测试源",
            group: "自建4K分组",
            isPrivate: false
        )
        defer {
            store.storage.removeSubscription(id: importedSub.id)
            store.reloadConfig()
        }
        XCTAssertEqual(importedSub.group, "自建4K分组", "Imported subscription must persist custom group instead of forcing 默认分组")
        XCTAssertTrue(
            store.suggestedSubscriptionGroups().contains("自建4K分组"),
            "suggestedSubscriptionGroups() must surface existing custom subscription groups"
        )

        store.updateSubscriptionGroup("极速网盘组", for: importedSub.id)
        store.updateSubscriptionName("我的主用4K订阅", for: importedSub.id)
        let updatedSub = store.storage.subscriptions().first(where: { $0.id == importedSub.id })
        XCTAssertEqual(updatedSub?.group, "极速网盘组", "updateSubscriptionGroup must persist updated group")
        XCTAssertEqual(updatedSub?.name, "我的主用4K订阅", "updateSubscriptionName must persist updated subscription remark")

        // Verify pan-search line isolation when real config is active (`isSimulatorDemoMode = false`)
        store.isSimulatorDemoMode = false
        let regularVodPool = SearchViewController.eligibleSearchableSites(store: store)
        let panOnlyPool = PanSearchViewController.eligiblePanSearchSites(store: store)
        XCTAssertTrue(
            regularVodPool.contains(where: { $0.rawKey == "sim26_demo" }),
            "Regular VOD search must retain supported movie/TV VOD sites"
        )
        XCTAssertFalse(
            regularVodPool.contains(where: { $0.rawKey == "sim26_quanpan" }),
            "Regular VOD search must exclude dedicated pan-search lines (`搜索|全盘`)"
        )
        XCTAssertTrue(
            panOnlyPool.contains(where: { $0.rawKey == "sim26_quanpan" }),
            "PanSearchViewController must surface dedicated pan-search lines (`搜索|全盘`)"
        )
        XCTAssertFalse(
            panOnlyPool.contains(where: { $0.rawKey == "sim26_demo" }),
            "PanSearchViewController must exclude regular movie/TV VOD sites"
        )
        store.isSimulatorDemoMode = true

        // Verify SearchViewController `盘搜` quick-entry pill & dedicated PanSearchViewController 11-drive filtering
        let searchVC = SearchViewController(store: store)
        let searchNav = UINavigationController(rootViewController: searchVC)
        _ = await mountInWindow(searchNav, window: window, scene: scene, isPad: isPad, wantLandscape: false)
        await settle(seconds: 0.20)
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.search.pan_search_button", in: searchVC.view),
            "SearchViewController must render high-contrast 盘搜 entry pill beside AI 找片"
        )
        let panVC = searchVC.openPanSearchForTesting()
        await settle(seconds: 0.20)
        XCTAssertNotNil(findView(accessibilityIdentifier: "marco.pan_search.root", in: searchNav.view))
        let panSite = try XCTUnwrap(PanSearchViewController.eligiblePanSearchSites(store: store).first)
        panVC.injectHitsForTesting(
            site: panSite,
            query: "青铜护卫队",
            videos: [
                CmsVideo(id: "https://pan.quark.cn/s/sim26_qk", title: "青铜护卫队 4K HDR", remarks: "夸克原盘"),
                CmsVideo(id: "https://pan.baidu.com/s/1sim26_bd", title: "青铜护卫队 1080P", remarks: "百度网盘"),
                CmsVideo(id: "https://drive.uc.cn/s/sim26_uc", title: "青铜护卫队 UC 免登", remarks: "UC 网盘"),
                CmsVideo(id: "https://www.alipan.com/s/sim26_ali", title: "青铜护卫队 臻彩", remarks: "阿里云盘"),
            ]
        )
        XCTAssertEqual(panVC.displayedItemsCountForTesting, 4)
        panVC.selectDriveFilterForTesting(.quark)
        XCTAssertEqual(panVC.displayedItemsCountForTesting, 1)
        XCTAssertEqual(panVC.displayedProvidersForTesting, [.quark])
        panVC.selectDriveFilterForTesting(nil)
        XCTAssertEqual(panVC.displayedItemsCountForTesting, 4)

        // Verify per-site remark & group editing in SitePickerViewController persists across reloadConfig and restores cleanly
        let importedSite = try XCTUnwrap(
            store.config.sites.first(where: { $0.subscriptionId == importedSub.id && $0.rawKey == "sim26_demo" }),
            "Imported synthetic site must appear in merged store.config.sites"
        )
        let pickerForRemark = SitePickerViewController(store: store)
        pickerForRemark.updateSiteRemarkForTesting(site: importedSite, name: "自建极速片源备注", group: "精选4K组")
        let renamedSite = try XCTUnwrap(
            store.config.sites.first(where: { $0.key == importedSite.key }),
            "Renamed site must remain present in merged config"
        )
        XCTAssertEqual(renamedSite.name, "自建极速片源备注", "Site remark override must apply immediately after reloadConfig")
        XCTAssertEqual(renamedSite.group, "精选4K组", "Site group override must apply immediately after reloadConfig")

        pickerForRemark.updateSiteRemarkForTesting(site: renamedSite, name: "", group: "")
        let restoredSite = try XCTUnwrap(
            store.config.sites.first(where: { $0.key == importedSite.key }),
            "Restored site must remain present in merged config"
        )
        XCTAssertEqual(restoredSite.name, "分组回归片源", "Clearing site remark override must restore original upstream site name")
        XCTAssertNil(store.storage.publicSiteOverrides()[importedSite.key], "Clearing all override fields must remove empty SiteOverride")

        let sourcesVC = SourcesSettingsViewController(store: store)
        let sourcesNav = UINavigationController(rootViewController: sourcesVC)
        _ = await mountInWindow(sourcesNav, window: window, scene: scene, isPad: isPad, wantLandscape: false)
        await settle(seconds: 0.25)

        XCTAssertTrue(sourcesNav.isNavigationBarHidden, "SourcesSettingsViewController must also hide solid UINavigationBar")
        XCTAssertEqual(sourcesVC.activeWalletTabForTesting, .subscriptions, "SourcesSettingsViewController must open on .subscriptions tab")
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.settings.sources.add_resource_library", in: sourcesVC.view),
            "Floating top bar must expose '+' add source glass pill"
        )
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.wallet.more_management_button", in: sourcesVC.view),
            "Floating top bar must expose management glass pill"
        )
        let subDeck = sourcesVC.subscriptionsWalletDeckForTesting
        let didLiftSub = subDeck.liftCard(withId: "sub_\(importedSub.id)", animated: false)
        XCTAssertTrue(didLiftSub, "Expanding imported subscription card in SourcesSettingsViewController must succeed")
        XCTAssertTrue(subDeck.isFloatingCardVisibleForTesting, "Docked subscription detail stage must be visible")
        subDeck.tapBlankSpaceToPutBackForTesting(animated: false)
        XCTAssertFalse(subDeck.isFloatingCardVisibleForTesting, "Dismissing docked card must put back subscription card")
        XCTAssertNil(subDeck.liftedCardIdForTesting)

        // Switching to 网盘 tab right from SourcesSettingsViewController must display all 11 netdisk cards seamlessly
        sourcesVC.selectWalletTabForTesting(.netdisk, animated: false)
        XCTAssertEqual(sourcesVC.netdiskWalletDeckForTesting.cardCountForTesting, 11)

        // 3. MediaBadgeRowView Extended Multi-Source Rating Badges (Douban + TMDB + RT + Popcorn + IMDb + MC + Trakt + LB)
        let ratedVideo = CmsVideo(
            id: "sim26_ratings",
            title: "多平台评分回归验证",
            doubanScore: 8.9,
            tmdbScore: 8.4,
            rtScore: 94,
            rtAudienceScore: 91,
            imdbScore: 8.6,
            metacriticScore: 87,
            traktScore: 8.5,
            letterboxdScore: 4.3
        )
        let badgeRow = MediaBadgeRowView(layoutMode: .wrappingFlow)
        badgeRow.frame = CGRect(x: 0, y: 0, width: 360, height: 64)
        badgeRow.configure(video: ratedVideo, maxBadges: 10, compact: false)
        badgeRow.layoutIfNeeded()
        let renderedTexts = findAllSubviews(ofType: UILabel.self, in: badgeRow)
            .compactMap(\.text)
            .joined(separator: " | ")
        for expected in ["豆瓣 8.9", "TMDB 8.4", "烂番茄 94%", "爆米花 91%", "IMDb 8.6", "MC 87", "Trakt 8.5", "LB 4.3"] {
            XCTAssertTrue(
                renderedTexts.contains(expected),
                "MediaBadgeRowView must render extended score badge '\(expected)', got: \(renderedTexts)"
            )
        }
    }

    func testSim27_ResourceMiniCardsWalletStarLiveToggleNetdiskOriginAndVisualSettings() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let store = AppStateStore.shared
        let origDemo = store.isSimulatorDemoMode
        let origSubs = store.storage.subscriptions()
        let origPrefs = store.storage.preferences()
        let origDanmu = store.storage.danmuSettings()

        defer {
            store.storage.saveSubscriptions(origSubs)
            store.storage.updatePreferences { $0 = origPrefs }
            store.storage.saveDanmuSettings(origDanmu)
            store.isSimulatorDemoMode = origDemo
            store.reloadConfig()
            if let originalRoot = originalRoot {
                window.rootViewController = originalRoot
                window.makeKeyAndVisible()
            }
        }

        // 1. AddResourceLibraryViewController: ONLY 媒体服务器 + 网络存储 in Mini-Card layout (NO 网盘 / 订阅与本地)
        let addVC = AddResourceLibraryViewController(store: store)
        let addNav = UINavigationController(rootViewController: addVC)
        _ = await mountInWindow(addNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.2)
        window.layoutIfNeeded()
        XCTAssertEqual(addVC.sectionTitlesForTesting, ["媒体服务器", "网络存储"])
        let addCollection = try XCTUnwrap(findSubview(ofType: UICollectionView.self, in: addVC.view))
        XCTAssertEqual(addCollection.numberOfSections, 2)
        XCTAssertEqual(addCollection.numberOfItems(inSection: 0), 3)
        XCTAssertEqual(addCollection.numberOfItems(inSection: 1), 3)
        let expectedCards: [(IndexPath, String)] = [
            (IndexPath(item: 0, section: 0), "emby"),
            (IndexPath(item: 1, section: 0), "jellyfin"),
            (IndexPath(item: 2, section: 0), "plex"),
            (IndexPath(item: 0, section: 1), "webdav"),
            (IndexPath(item: 1, section: 1), "smb"),
            (IndexPath(item: 2, section: 1), "alist"),
        ]
        for (ip, key) in expectedCards {
            addCollection.scrollToItem(at: ip, at: .centeredVertically, animated: false)
            addVC.view.layoutIfNeeded()
            let card = try XCTUnwrap(findView(accessibilityIdentifier: "marco.add_resource.card.\(key)", in: addVC.view))
            XCTAssertGreaterThanOrEqual(card.bounds.height, 108.0)
            XCTAssertGreaterThanOrEqual(card.bounds.width, 130.0)
        }
        let addLabels = findAllSubviews(ofType: UILabel.self, in: addVC.view).compactMap(\.text).joined(separator: "|")
        XCTAssertFalse(addLabels.contains("个人网盘"))
        XCTAssertFalse(addLabels.contains("订阅与本地"))
        XCTAssertFalse(addLabels.contains("本地文件夹"))

        // 2. Netdisk card tap lift origin (NEVER top-left (0,0)) & mid-flight Z-ordered stacked return (no full-card flash)
        let cfgVC = ConfigCenterViewController(store: store, initialTab: .netdisk)
        let cfgNav = UINavigationController(rootViewController: cfgVC)
        _ = await mountInWindow(cfgNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.2)
        window.layoutIfNeeded()

        let deck = cfgVC.netdiskWalletDeckForTesting
        XCTAssertTrue(deck.liftCard(withId: "quark", animated: true), "Lifting Netdisk card 'quark' animated must succeed")
        let initialHeroCenter = try XCTUnwrap(deck.lastPopupInitialHeroCenterForTesting)
        XCTAssertGreaterThan(
            initialHeroCenter.x,
            80.0,
            "Netdisk popup hero must originate from tapped card's actual X center, NEVER top-left (0, 0) — got \(initialHeroCenter)"
        )
        XCTAssertGreaterThan(
            initialHeroCenter.y,
            100.0,
            "Netdisk popup hero must originate from tapped card's actual Y center, NEVER top-left (0, 0) — got \(initialHeroCenter)"
        )
        XCTAssertTrue(deck.isLiftedSourceCardHiddenForTesting, "While lifted, deck sourceCard stays hidden")

        await settle(seconds: 0.15)
        deck.putBackLiftedCard(animated: true)
        if !UIAccessibility.isReduceMotionEnabled {
            // Mid-flight immediately after starting putBackLiftedCard:
            // sourceCard inside Z-ordered canvasView MUST ALREADY be unhidden (tucked behind foreground neighbors > idx),
            // and the unoccluded overlay.hero target alpha MUST be 0 so it dissolves mid-flight instead of landing as a full card!
            XCTAssertFalse(
                deck.isLiftedSourceCardHiddenForTesting,
                "putBackLiftedCard must unhide Z-ordered deck sourceCard at start of return flight to prevent post-settle stack pop"
            )
            XCTAssertEqual(
                Double(deck.overlayHeroAlphaForTesting ?? 0),
                0.0,
                accuracy: 0.01,
                "Unoccluded overlay hero must dissolve to alpha 0 during flight rather than landing uncovered on top of foreground cards"
            )
        }
        await settle(seconds: 0.42)
        XCTAssertFalse(deck.isFloatingCardVisibleForTesting)
        XCTAssertNil(deck.liftedCardIdForTesting)

        // 3. Subscription deduplication + Active subscription auto-floats to index 0 with Star (★ 当前) + Bundled Live enable/disable
        store.isSimulatorDemoMode = false
        let rawSubAlpha = #"""
        {"sites":[{"key":"s27_alpha","name":"甲源站","type":1,"api":"https://alpha.marco.test/api.php/provide/vod/"}],"lives":[{"name":"甲直播","url":"https://alpha.marco.test/live.m3u"}]}
        """#
        let rawSubBeta = #"""
        {"sites":[{"key":"s27_beta","name":"乙源站","type":1,"api":"https://beta.marco.test/api.php/provide/vod/"}],"lives":[{"name":"乙内置一","url":"https://beta.marco.test/live1.m3u"},{"name":"乙内置二","url":"https://beta.marco.test/live2.m3u"}]}
        """#
        let subAlpha = try store.storage.upsertSubscription(
            id: "sim27_sub_alpha",
            name: "甲订阅",
            url: "https://alpha.marco.test/sub.json",
            rawContent: rawSubAlpha
        ).entry
        let subBeta = try store.storage.upsertSubscription(
            id: "sim27_sub_beta",
            name: "乙当前订阅",
            url: "https://beta.marco.test/sub.json",
            rawContent: rawSubBeta
        ).entry
        store.reloadConfig()

        let betaSite = try XCTUnwrap(store.config.sites.first(where: { $0.subscriptionId == subBeta.id }))
        store.selectSite(betaSite, postStateNotification: false)

        // Adversarial duplicate injection (simulating legacy duplicate record with trailing slash in snapshot)
        var dupBeta = subBeta
        dupBeta.id = "sim27_sub_beta_dup"
        dupBeta.url = "https://beta.marco.test/sub.json/"

        let walletVC = ConfigCenterViewController(store: store, initialTab: .subscriptions)
        walletVC.readWalletSources = { st in
            (
                [subAlpha, dupBeta, subBeta],
                [],
                st.config.publicSupportedLives
            )
        }
        let walletNav = UINavigationController(rootViewController: walletVC)
        _ = await mountInWindow(walletNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.2)
        window.layoutIfNeeded()

        let subDeck = walletVC.subscriptionsWalletDeckForTesting
        XCTAssertEqual(subDeck.cardCountForTesting, 2, "Duplicate subscription card sharing canonical URL must collapse to 1 card")
        XCTAssertEqual(
            subDeck.cardIdsForTesting,
            ["sub_\(subBeta.id)", "sub_\(subAlpha.id)"],
            "Currently selected subscription must automatically float to index 0 (topmost card)"
        )
        XCTAssertEqual(
            subDeck.starredCardIdsForTesting,
            ["sub_\(subBeta.id)"],
            "Only the currently selected subscription at index 0 must carry the Star badge"
        )
        let topCardView = try XCTUnwrap(findView(accessibilityIdentifier: "marco.settings.sources.sub_card.0", in: subDeck))
        let starBadgeView = try XCTUnwrap(findView(accessibilityIdentifier: "marco.wallet.card.star_badge", in: topCardView))
        XCTAssertFalse(starBadgeView.isHidden, "Top active subscription card must display visible ★ 当前 star badge")

        // Verify SitePickerViewController also floats active site to section 0 row 0 with ★ 当前 and zero duplication
        let pickerVC = SitePickerViewController(store: store)
        pickerVC.loadViewIfNeeded()
        pickerVC.view.frame = window.bounds
        pickerVC.view.layoutIfNeeded()
        let enabledKeys = pickerVC.visibleEnabledSiteKeysForTesting
        XCTAssertEqual(enabledKeys.first, betaSite.key, "Active site must float to the very first slot in SitePickerViewController")
        XCTAssertEqual(enabledKeys.filter { $0 == betaSite.key }.count, 1, "Active site must NEVER appear twice in SitePickerViewController")

        // Verify Bundled Live source independent enable/disable toggle filters visibleLiveSources while staying manageable in 直播源 deck
        let betaLive1 = try XCTUnwrap(store.config.publicSupportedLives.first(where: { $0.name == "乙内置一" }))
        defer { store.storage.setBundledLiveSourceEnabled(true, for: betaLive1, isPrivate: false) }
        XCTAssertTrue(store.visibleLiveSources().contains(where: { $0.name == "乙内置一" }))

        store.storage.setBundledLiveSourceEnabled(false, for: betaLive1, isPrivate: false)
        XCTAssertFalse(
            store.visibleLiveSources().contains(where: { $0.name == "乙内置一" }),
            "Disabling bundled live source must exclude it from store.visibleLiveSources()"
        )
        XCTAssertTrue(
            store.visibleLiveSources().contains(where: { $0.name == "乙内置二" }),
            "Other bundled live sources in the same subscription must remain enabled"
        )

        walletVC.selectWalletTabForTesting(.live, animated: false)
        window.layoutIfNeeded()
        let liveSpecs = walletVC.buildLiveSourceCardSpecs()
        let disabledSpec = try XCTUnwrap(liveSpecs.first(where: { $0.title == "乙内置一" }))
        XCTAssertEqual(disabledSpec.statusText, "已停用")
        XCTAssertTrue(disabledSpec.quickActions.contains(where: { $0.title == "启用" }))
        let detailBody = try XCTUnwrap(disabledSpec.expandedBodyBuilder?())
        let bundledSwitch = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.settings.sources.bundled_live.enable_switch", in: detailBody) as? UISwitch
        )
        XCTAssertFalse(bundledSwitch.isOn)

        // 4. Visual Card & Graphic Dashboards across all 7 Settings subpages (Zero overflow & interactive card mutation)
        let visualPages: [(MarcoBaseSettingsTableController, String)] = [
            (MediaLibrarySettingsViewController(store: store), "marco.settings.media.visual_dashboard"),
            (PlaybackSettingsViewController(store: store), "marco.settings.playback.visual_dashboard"),
            (DanmuSettingsViewController(store: store), "marco.settings.danmu.visual_dashboard"),
            (CloudSyncAndLanSettingsViewController(store: store), "marco.settings.cloud.visual_dashboard"),
            (AppearanceSettingsViewController(store: store), "marco.settings.appearance.visual_dashboard"),
            (HeroRatingsSettingsViewController(store: store), "marco.settings.hero.visual_dashboard"),
            (PrivacySpaceSettingsViewController(store: store), "marco.settings.privacy.visual_dashboard"),
        ]
        for (vc, dashId) in visualPages {
            let nav = UINavigationController(rootViewController: vc)
            _ = await mountInWindow(nav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
            await settle(seconds: 0.08)
            window.layoutIfNeeded()
            let header = try XCTUnwrap(vc.tableView.tableHeaderView, "\(type(of: vc)) must mount visual card tableHeaderView")
            XCTAssertEqual(header.accessibilityIdentifier, dashId)
            XCTAssertGreaterThanOrEqual(header.frame.height, 140.0, "\(dashId) visual dashboard height collapsed: \(header.frame)")
            XCTAssertLessThanOrEqual(
                header.frame.width,
                vc.tableView.bounds.width + 1.0,
                "\(dashId) must never overflow tableView width"
            )
        }

        // Verify tapping an interactive visual card mutates the underlying preference immediately
        let appearanceVC = AppearanceSettingsViewController(store: store)
        appearanceVC.loadViewIfNeeded()
        appearanceVC.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        appearanceVC.view.layoutIfNeeded()
        let compactCard = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.settings.appearance.density_card.compact", in: appearanceVC.view) as? UIControl
        )
        compactCard.sendActions(for: .touchUpInside)
        XCTAssertEqual(store.storage.preferences().gridDensity, "compact")
    }

    func testSim28_NetdiskTypeGroupingDanmuApiGatewayAndActorProfileLibrary() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let store = AppStateStore.shared
        let origDanmu = store.storage.danmuSettings()

        defer {
            store.storage.saveDanmuSettings(origDanmu)
            if let originalRoot = originalRoot {
                window.rootViewController = originalRoot
                window.makeKeyAndVisible()
            }
        }

        // 1. Netdisk Browser: NO idle customView spinner in rightBarButtonItems (fixes Liquid Glass left empty gap),
        //    root breadcrumb bar hidden (no duplicate blue "阿里云盘" pill below `<`), and file-type grouping & sorting!
        let netdiskVC = NetdiskAndMediaBrowserViewController(
            mode: .personalNetdisk(provider: .ali, folderId: "root", driveId: "drv_sim28", title: "阿里云盘")
        )
        let netdiskNav = UINavigationController(rootViewController: netdiskVC)
        _ = await mountInWindow(netdiskNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.12)
        window.layoutIfNeeded()

        XCTAssertFalse(
            netdiskVC.hasCustomSpinnerBarButtonForTesting,
            "Netdisk browser rightBarButtonItems must NOT contain an idle customView spinner that leaves a 44pt blank gap in the Liquid Glass capsule"
        )
        XCTAssertTrue(
            netdiskVC.isBreadcrumbBarHiddenForTesting,
            "Root Netdisk browser must hide the breadcrumb bar so the duplicate blue drive name pill never repeats below the back button"
        )

        netdiskVC.injectCloudFilesForTesting([
            PersonalCloudFile(id: "d1", provider: .ali, name: "剧集收藏夹", isDir: true),
            PersonalCloudFile(id: "v1", provider: .ali, name: "Dune.Part.Two.2160p.DV.HDR.mkv", isDir: false, size: 18_500_000_000),
            PersonalCloudFile(id: "v2", provider: .ali, name: "Episode.01.1080p.mp4", isDir: false, size: 2_400_000_000),
            PersonalCloudFile(id: "s1", provider: .ali, name: "Dune.Part.Two.chs&eng.ass", isDir: false, size: 145_000),
            PersonalCloudFile(id: "a1", provider: .ali, name: "Original.Soundtrack.flac", isDir: false, size: 48_000_000),
            PersonalCloudFile(id: "o1", provider: .ali, name: "movie.nfo", isDir: false, size: 4_096),
        ])
        window.layoutIfNeeded()

        XCTAssertEqual(
            netdiskVC.displayedSectionTitlesForTesting,
            ["文件夹", "视频文件", "外挂字幕", "音频文件", "其他文件"],
            "Grouped-by-type mode must partition cloud files into 文件夹 / 视频文件 / 外挂字幕 / 音频文件 / 其他文件 sections"
        )

        netdiskVC.selectFileCategoryForTesting(.subtitle)
        XCTAssertEqual(netdiskVC.displayedItemTitlesForTesting, ["Dune.Part.Two.chs&eng.ass"])

        netdiskVC.selectFileCategoryForTesting(.video)
        netdiskVC.applySortModeForTesting(.sizeDesc)
        XCTAssertEqual(
            netdiskVC.displayedItemTitlesForTesting,
            ["Dune.Part.Two.2160p.DV.HDR.mkv", "Episode.01.1080p.mp4"]
        )
        netdiskVC.applySortModeForTesting(.groupedByType)
        netdiskVC.selectFileCategoryForTesting(.all)

        // 2. Danmu Settings & `huangxd-/danmu_api` Gateway Config Subpage
        let danmuVC = DanmuSettingsViewController(store: store)
        let danmuNav = UINavigationController(rootViewController: danmuVC)
        _ = await mountInWindow(danmuNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.1)
        window.layoutIfNeeded()

        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.settings.danmu.danmu_api_card", in: danmuVC.view),
            "DanmuVisualDashboardView must render the interactive danmu_api gateway card"
        )

        let gatewayVC = DanmuApiGatewayConfigViewController(store: store)
        danmuNav.pushViewController(gatewayVC, animated: false)
        await settle(seconds: 0.1)
        window.layoutIfNeeded()

        gatewayVC.applyDraftForTesting(
            enabled: true,
            baseUrl: "https://danmu-gateway.marco.test/api/v2",
            token: "sim28_token"
        )
        gatewayVC.saveConfiguration()
        XCTAssertEqual(
            DanmuService.resolvedDanmuApiOrigin(from: store.storage.danmuSettings()),
            "https://danmu-gateway.marco.test/sim28_token"
        )

        // 3. Actor Profile Library (`ActorProfileViewController`):
        //    - Mainland Chinese Pinyin order (`Ruoyun Zhang` -> `Zhang Ruoyun`, `Kun Yang` -> `Yang Kun`)
        //    - Chinese-only work subtitles (`Fan Xian` -> `主演`, `演员 (饰 范闲)` -> `饰 范闲`)
        //    - Extended attributes (`身高` / `体重` / `三围` / `血型` / `星座` / `MBTI` / `毕业院校`) + multi-paragraph expand button
        //    - Single top-left back button (system nav bar hidden), NO "全网搜TA" button, and top-right avatar+name badge on scroll!
        let actorVC = ActorProfileViewController(
            store: store,
            member: CastMember(name: "张若昀", role: "饰 范闲", doubanCelebrityId: "1274567"),
            autoLoadOnMount: false
        )
        let actorNav = UINavigationController(rootViewController: actorVC)
        _ = await mountInWindow(actorNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.12)
        window.layoutIfNeeded()

        XCTAssertTrue(
            actorVC.hasSingleBackButtonForTesting,
            "ActorProfileViewController must keep system UINavigationBar & system back button hidden so two back buttons never stack"
        )
        XCTAssertNil(
            findView(accessibilityIdentifier: "marco.actor_profile.search_all_button", in: actorVC.view),
            "全网搜TA button must be completely removed from ActorProfileViewController"
        )

        let heroViewport = actorVC.heroViewportSizeForTesting
        let isLandscapeHero = (heroViewport.width / max(1, heroViewport.height)) >= 1.08

        let multiParagraphBio = [
            "张若昀，1988年8月24日出生于北京市，中国内地影视男演员，毕业于北京电影学院表演系。",
            "2010年参演《雪豹》受到关注。",
            "2019年主演古装剧《庆余年》饰演范闲获白玉兰奖最佳男主角提名。",
            "2022年主演市井警情剧《警察荣誉》饰演李大为。",
            "2024年领衔主演《庆余年第二季》刷新平台热度纪录，持续深耕现实题材与类型剧创作。",
        ].joined(separator: "\n\n")

        let syntheticDetail = ActorProfileDetail(
            actorName: "张若昀",
            foreignName: "Ruoyun Zhang",
            profession: "演员",
            birthday: "1988-08-24",
            birthplace: "中国北京",
            constellation: "处女座",
            height: "181 cm",
            weight: "70 kg",
            measurements: "96-74-94 cm",
            bloodType: "A型",
            mbti: "INTP",
            almaMater: "北京电影学院",
            biography: multiParagraphBio,
            heroPhotos: [
                ActorHeroPhoto(url: "https://image.tmdb.org/t/p/original/sim28_portrait.jpg", width: 1000, height: 1500, source: "tmdb-profile"),
                ActorHeroPhoto(url: "https://image.tmdb.org/t/p/original/sim28_landscape.jpg", width: 1920, height: 1080, source: "tmdb-tagged"),
            ],
            works: [
                ActorFilmographyItem(id: "ak1", title: "警察荣誉", subtitleRole: "演员 (饰 李大为)", year: "2022", releaseDate: "2022-05-28", popularity: 120, rating: 8.5, mediaType: "tv"),
                ActorFilmographyItem(id: "ak2", title: "庆余年第二季", subtitleRole: "饰 范闲 / Fan Xian", year: "2024", releaseDate: "2024-05-16", popularity: 380, rating: 7.3, mediaType: "tv"),
                ActorFilmographyItem(id: "ak3", title: "庆余年第一季", subtitleRole: "饰 范闲", year: "2019", releaseDate: "2019-11-26", popularity: 310, rating: 7.9, mediaType: "tv"),
                ActorFilmographyItem(id: "ak4", title: "待映新作", subtitleRole: "Fan Xian", year: "2026", releaseDate: "2026-12-01", popularity: 85, rating: 0.0, mediaType: "movie"),
            ]
        )
        actorVC.injectProfileForTesting(syntheticDetail)
        window.layoutIfNeeded()

        XCTAssertEqual(
            actorVC.displayedHeroSubtitleForTesting,
            "Zhang Ruoyun",
            "Mainland Chinese actor subtitle must render Chinese-order Hanyu Pinyin ('Zhang Ruoyun') rather than inverted 'Ruoyun Zhang'"
        )
        XCTAssertEqual(
            actorVC.displayedMetricPillLabelsForTesting,
            ["身高", "体重", "三围", "血型", "星座", "MBTI"],
            "Personal profile card must display 身高 / 体重 / 三围 / 血型 / 星座 / MBTI metric badges when available"
        )
        XCTAssertTrue(
            actorVC.displayedFullRowLabelsForTesting.contains("毕业院校"),
            "Personal profile card must display 毕业院校 row when available"
        )
        XCTAssertTrue(
            actorVC.isExpandBioButtonVisibleForTesting,
            "Multi-paragraph biography overflowing 4 visual lines must always show the expand button"
        )
        XCTAssertEqual(
            actorVC.displayedWorkSubtitlesForTesting,
            ["剧集 · 饰 范闲", "剧集 · 饰 范闲", "剧集 · 饰 李大为", "电影 · 主演"],
            "Work card subtitles must render unified '电影/剧集/综艺 · 饰 xxx / 本人' format and never render Pinyin ('Fan Xian')"
        )
        XCTAssertEqual(
            ActorFilmographyItem(
                id: "ak_var",
                title: "明星大侦探",
                subtitleRole: "常驻嘉宾",
                year: "2023",
                mediaType: "tv",
                workCategory: .variety
            ).formattedCardSubtitle,
            "综艺 · 本人",
            "Variety works must always display '综艺 · 本人'"
        )

        // Verify downward scroll reveals top-right floating actor photo avatar badge + name (instead of centered text bar)
        actorVC.simulateScrollOffsetYForTesting(0)
        XCTAssertEqual(actorVC.floatingActorBadgeAlphaForTesting, 0, accuracy: 0.01)
        actorVC.simulateScrollOffsetYForTesting(520)
        XCTAssertEqual(actorVC.floatingActorBadgeAlphaForTesting, 1.0, accuracy: 0.01)
        XCTAssertTrue(
            actorVC.isFloatingActorBadgeTopRightAlignedForTesting,
            "Scrolled actor badge must be aligned in the top-right corner rather than centered"
        )
        XCTAssertNotNil(
            findView(accessibilityIdentifier: "marco.actor_profile.floating_actor_avatar", in: actorVC.view),
            "Top-right floating actor badge must include the circular actor avatar view"
        )

        XCTAssertEqual(
            actorVC.currentHeroPhotoUrlForTesting,
            isLandscapeHero
                ? "https://image.tmdb.org/t/p/original/sim28_landscape.jpg"
                : "https://image.tmdb.org/t/p/original/sim28_portrait.jpg",
            "ActorProfileViewController must select portrait vs widescreen HD photo matching the device's hero display viewport aspect ratio"
        )
        XCTAssertEqual(actorVC.worksGridColumnCountForTesting, 3, "Works poster wall must render 3 columns per row (一行三个)")

        XCTAssertEqual(
            actorVC.displayedWorkTitlesForTesting,
            ["庆余年第二季", "庆余年第一季", "警察荣誉", "待映新作"],
            "Default popularity sort order mismatch"
        )
        actorVC.selectSortOrderForTesting(.releaseDate)
        XCTAssertEqual(
            actorVC.displayedWorkTitlesForTesting,
            ["待映新作", "庆余年第二季", "警察荣誉", "庆余年第一季"],
            "Time (时间) sort order mismatch"
        )
        actorVC.selectSortOrderForTesting(.rating)
        XCTAssertEqual(
            actorVC.displayedWorkTitlesForTesting,
            ["警察荣誉", "庆余年第一季", "庆余年第二季", "待映新作"],
            "Rating (评分) sort order mismatch"
        )

        // Verify narrative prefix cleanup (`饰 演女主角窦缕美` -> `剧集 · 饰 窦缕美`) & 2-line long title (`显微镜下的大明之丝绢案`) non-clipping!
        XCTAssertEqual(
            ActorFilmographyItem(
                id: "ak_beethoven",
                title: "贝多芬病毒",
                subtitleRole: "演女主角窦缕美",
                year: "2008",
                mediaType: "tv",
                workCategory: .series
            ).formattedCardSubtitle,
            "剧集 · 饰 窦缕美",
            "Narrative rank prefix '演女主角' must never leak into formattedCardSubtitle"
        )

        let longTitleDetail = ActorProfileDetail(
            actorName: "王阳",
            foreignName: "Wang Yang",
            profession: "演员",
            birthday: "1978-03-13",
            birthplace: "中国黑龙江哈尔滨",
            biography: multiParagraphBio,
            heroPhotos: syntheticDetail.heroPhotos,
            works: [
                ActorFilmographyItem(
                    id: "ak_long_daming",
                    title: "显微镜下的大明之丝绢案",
                    subtitleRole: "饰 程仁清",
                    year: "2023",
                    releaseDate: "2023-02-09",
                    popularity: 500,
                    rating: 7.9,
                    mediaType: "tv",
                    workCategory: .series
                ),
                ActorFilmographyItem(
                    id: "ak_short_neighbor",
                    title: "庆余年",
                    subtitleRole: "饰 滕梓荆",
                    year: "2019",
                    releaseDate: "2019-11-26",
                    popularity: 480,
                    rating: 7.9,
                    mediaType: "tv",
                    workCategory: .series
                ),
            ]
        )
        actorVC.selectSortOrderForTesting(.popularity)
        actorVC.injectProfileForTesting(longTitleDetail)
        window.layoutIfNeeded()

        let liveLongCell = try XCTUnwrap(
            actorVC.workPosterCellForTesting(at: 0),
            "Live 3-column PosterCardCell for '显微镜下的大明之丝绢案' must mount in ActorProfileViewController"
        )
        let liveShortCell = try XCTUnwrap(
            actorVC.workPosterCellForTesting(at: 1),
            "Live 3-column neighbor PosterCardCell for '庆余年' must mount in ActorProfileViewController"
        )
        XCTAssertLessThan(
            abs(liveLongCell.zoomSourceView.bounds.height - liveShortCell.zoomSourceView.bounds.height),
            1.5,
            "2-line title card and 1-line neighbor in ActorProfileViewController must preserve uniform 2:3 poster heights"
        )
        XCTAssertGreaterThanOrEqual(
            liveLongCell.subtitleFrameForTesting.height,
            14.0,
            "Live ActorProfileViewController subtitle ('剧集 · 饰 程仁清') must never be vertically compressed (got \(liveLongCell.subtitleFrameForTesting))"
        )
        XCTAssertGreaterThanOrEqual(
            liveLongCell.subtitleFrameForTesting.minY,
            liveLongCell.titleFrameForTesting.maxY + 1.0,
            "Subtitle must sit cleanly below 2-line title without overlap (title=\(liveLongCell.titleFrameForTesting), subtitle=\(liveLongCell.subtitleFrameForTesting))"
        )
        XCTAssertLessThanOrEqual(
            liveLongCell.subtitleFrameForTesting.maxY,
            liveLongCell.contentView.bounds.height + 0.5,
            "Subtitle ('剧集 · 饰 程仁清') must fit completely inside card bounds without bottom clipping (subtitle.maxY=\(liveLongCell.subtitleFrameForTesting.maxY), cardH=\(liveLongCell.contentView.bounds.height))"
        )

        // Guaranteed narrow 3-column width probe (`109pt` on iPhone, `132pt` on iPad) so 2-line CJK wrapping is verified on both idioms
        let isPadIdiomNow = UIDevice.current.userInterfaceIdiom == .pad
        let narrowCardW: CGFloat = isPadIdiomNow ? 132.0 : 109.0
        let narrowFooterH = PosterCardCell.recommendedFooterHeight(isPad: isPadIdiomNow)
        XCTAssertGreaterThanOrEqual(narrowFooterH, isPadIdiomNow ? 82.0 : 70.0)
        let narrowCardH = ceil(narrowCardW * 1.50 + narrowFooterH)
        let compactLongProbe = PosterCardCell(frame: CGRect(x: 0, y: 0, width: narrowCardW, height: narrowCardH))
        window.addSubview(compactLongProbe)
        compactLongProbe.configure(with: PosterCardModel(
            id: "sim28_compact_2line_probe",
            title: "显微镜下的大明之丝绢案",
            subtitle: "剧集 · 饰 程仁清",
            badge: "2023",
            rating: "7.9"
        ))
        compactLongProbe.setNeedsLayout()
        compactLongProbe.layoutIfNeeded()
        XCTAssertGreaterThanOrEqual(
            compactLongProbe.titleFrameForTesting.height,
            30.0,
            "11-CJK title '显微镜下的大明之丝绢案' at narrow 3-column width must wrap cleanly to 2 lines (got \(compactLongProbe.titleFrameForTesting))"
        )
        XCTAssertGreaterThanOrEqual(
            compactLongProbe.subtitleFrameForTesting.height,
            14.0,
            "2-line narrow PosterCardCell subtitle must maintain full line height without compression"
        )
        XCTAssertGreaterThanOrEqual(
            compactLongProbe.subtitleFrameForTesting.minY,
            compactLongProbe.titleFrameForTesting.maxY + 1.0,
            "2-line narrow PosterCardCell subtitle must sit below 2nd title line without overlap"
        )
        XCTAssertLessThanOrEqual(
            compactLongProbe.subtitleFrameForTesting.maxY,
            compactLongProbe.contentView.bounds.height + 0.5,
            "2-line narrow PosterCardCell subtitle must not clip at card bottom"
        )
        compactLongProbe.removeFromSuperview()

        // 4. CinemaPlayerViewController: Full 4-CJK Error Button Sizing ("重试播放" & "切换线路", never truncated to "重"/"切")
        //    + Background Switch-Out / Foreground Return Silent Auto-Recovery (no "播放暂时遇到问题 · 无法连接服务器。" popup!)
        let retryProbeBtn = MarcoPrimaryButton(title: "重试播放", symbolName: "arrow.clockwise", appearance: .heroWhite)
        let switchProbeBtn = MarcoSecondaryGlassButton(title: "切换线路", symbolName: "square.3.stack.3d", tone: .onDarkBackdrop)
        XCTAssertGreaterThanOrEqual(
            retryProbeBtn.intrinsicContentSize.width,
            120,
            "MarcoPrimaryButton('重试播放') intrinsic width must accommodate icon + 4 CJK characters without clipping"
        )
        XCTAssertGreaterThanOrEqual(
            switchProbeBtn.intrinsicContentSize.width,
            116,
            "MarcoSecondaryGlassButton('切换线路') intrinsic width must accommodate icon + 4 CJK characters without clipping"
        )

        let playerCtx = CinemaPlayerLaunchContext(
            video: CmsVideo(
                id: "sim28_bg_resume",
                title: "顶楼第三季",
                lines: [
                    CmsLine(id: "l1", name: "咕噜", episodes: [CmsEpisode(name: "06", url: "http://127.0.0.1:9/ep06.mp4")]),
                    CmsLine(id: "l2", name: "备用", episodes: [CmsEpisode(name: "06", url: "http://127.0.0.1:9/ep06_b.mp4")]),
                ]
            ),
            isLive: false,
            demoPreviewMode: false
        )
        let playerVC = CinemaPlayerViewController(
            context: playerCtx,
            cmsClient: store.cmsClient,
            storage: store.storage,
            danmuService: store.danmuService,
            castService: store.castService
        )
        _ = await mountInWindow(playerVC, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        window.layoutIfNeeded()

        playerVC.showPlaybackErrorForTesting("无法连接服务器。")
        window.layoutIfNeeded()
        XCTAssertTrue(playerVC.isErrorOverlayVisibleForTesting)
        XCTAssertGreaterThanOrEqual(
            playerVC.errorOverlayWidthForTesting,
            300,
            "Error recovery card must be wide enough (>= 300pt) to display both full action pills side-by-side"
        )
        XCTAssertGreaterThanOrEqual(
            playerVC.errorRetryButtonWidthForTesting,
            120,
            "Retry button must render >= 120pt wide so '↻ 重试播放' never clips to '↻ 重'"
        )
        XCTAssertGreaterThanOrEqual(
            playerVC.errorSwitchLineButtonWidthForTesting,
            120,
            "Switch-line button must render >= 120pt wide so '切换线路' never clips to '切'"
        )

        let intercepted = playerVC.simulateBackgroundAutoPauseAndForegroundSocketDropForTesting(positionMs: 450_000)
        XCTAssertTrue(
            intercepted,
            "Transient '无法连接服务器。' socket drop after app background/foreground switch must be silently intercepted and auto-recovered"
        )
        XCTAssertTrue(
            playerVC.wasPlayingBeforeBackgroundForTesting,
            "willResignActive must snapshot playing=true BEFORE iOS AVPlayer auto-pauses on resign-active"
        )
        XCTAssertEqual(
            playerVC.preservedBackgroundResumePositionMsForTesting,
            450_000,
            "Background switch-out at 07:30 (450,000ms) must preserve exact playback timestamp across auto-recovery"
        )
        XCTAssertFalse(
            playerVC.isErrorOverlayVisibleForTesting,
            "Error overlay must remain hidden during automatic post-background stream recovery"
        )
    }

    func testSim29_All11NetdiskPopupInlineQrAppAuthAndXunleiMobileScroll() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let store = AppStateStore.shared
        let origDemo = store.isSimulatorDemoMode
        store.isSimulatorDemoMode = false

        var savedNetdiskCredentials: [String: String] = [:]
        for provider in NetdiskProvider.allCases {
            savedNetdiskCredentials[provider.rawValue] = store.storage.netdiskCredential(for: provider.rawValue)
            try? store.storage.setNetdiskCredential("", for: provider.rawValue)
        }

        defer {
            store.lanServer.stop()
            for (driveKey, cred) in savedNetdiskCredentials {
                try? store.storage.setNetdiskCredential(cred, for: driveKey)
            }
            store.isSimulatorDemoMode = origDemo
            if let originalRoot = originalRoot {
                window.rootViewController = originalRoot
                window.makeKeyAndVisible()
            }
        }

        // 1. Mount ConfigCenterViewController on Netdisk tab and verify lifting EVERY ONE of the 11 netdisk cards:
        //    - Exposes "打开 App 授权" button (`isDriveOpenAppButtonVisibleForTesting == true`)
        //    - Exposes "扫码登录" button (`isDriveQrAuthButtonVisibleForTesting == true`)
        //    - Exposes "网页登录" button (`isDriveWebAuthButtonVisibleForTesting == true`)
        //    - Automatically displays the inline QR login panel inside the popup (`isDriveQrContainerVisibleForTesting == true`)
        //      and renders an immediate scannable QR image for extended portals (`xunlei`, `guangya`, `tianyi`, `yidong`, `pan123`, `pikpak`).
        let cfgVC = ConfigCenterViewController(store: store, initialTab: .netdisk)
        let cfgNav = UINavigationController(rootViewController: cfgVC)
        _ = await mountInWindow(cfgNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.12)
        window.layoutIfNeeded()

        let deck = cfgVC.netdiskWalletDeckForTesting
        XCTAssertGreaterThanOrEqual(deck.cardCountForTesting, 11, "Netdisk wallet deck must render all 11 netdisk cards")

        for provider in NetdiskProvider.allCases {
            let lifted = deck.liftCard(withId: provider.rawValue, animated: false)
            XCTAssertTrue(lifted, "Lifting netdisk card '\(provider.rawValue)' must succeed")
            window.layoutIfNeeded()

            XCTAssertTrue(
                cfgVC.isDriveOpenAppButtonVisibleForTesting(provider),
                "Netdisk '\(provider.rawValue)' popup must display '打开 App 授权' button"
            )
            XCTAssertTrue(
                cfgVC.isDriveQrAuthButtonVisibleForTesting(provider),
                "Netdisk '\(provider.rawValue)' popup must display '扫码登录' button"
            )
            XCTAssertTrue(
                cfgVC.isDriveWebAuthButtonVisibleForTesting(provider),
                "Netdisk '\(provider.rawValue)' popup must display '网页登录' button"
            )
            XCTAssertTrue(
                cfgVC.isDriveQrContainerVisibleForTesting(provider),
                "Netdisk '\(provider.rawValue)' popup must automatically show inline QR login container upon opening"
            )
            if !NetdiskService.hasDirectRestQrProtocol(driveKey: provider.rawValue) {
                XCTAssertNotNil(
                    cfgVC.currentDriveQrImageForTesting(provider),
                    "Extended netdisk '\(provider.rawValue)' popup must render an immediate scannable QR image inside the modal"
                )
            }

            deck.putBackLiftedCard(animated: false)
            window.layoutIfNeeded()
            XCTAssertFalse(
                cfgVC.isDriveQrContainerVisibleForTesting(provider),
                "Putting netdisk '\(provider.rawValue)' card back must cleanly cancel active QR session"
            )
        }

        // 2. Xunlei (& desktop-layout portals) Web Auth modal:
        //    - Xunlei uses mobile Safari User-Agent (`prefersMobileUserAgent == true`) so `pan.xunlei.com` serves responsive H5 login
        //    - WKWebView scrollView has vertical/horizontal scrolling unlocked + responsive scroll-unlock user script injected
        //    - Top-right native App launch button is mounted across all netdisk Web Auth modals
        XCTAssertEqual(NetdiskDriveKind.allCases.count, 11)
        XCTAssertTrue(
            NetdiskDriveKind.xunlei.prefersMobileUserAgent,
            "Xunlei Web Auth must prefer mobile Safari UA to prevent chopped unscrollable 1180px desktop layout"
        )

        let xunleiWebVC = NetdiskWebAuthViewController(drive: .xunlei)
        xunleiWebVC.loadViewIfNeeded()
        XCTAssertTrue(xunleiWebVC.isScrollEnabledForTesting, "Xunlei Web Auth WKWebView scrollView must be scrollable")
        XCTAssertTrue(xunleiWebVC.hasOpenAppBarButtonForTesting, "Xunlei Web Auth must mount top-right App launch bar button")
        XCTAssertTrue(
            xunleiWebVC.hasResponsiveScrollUnlockScriptForTesting,
            "Xunlei Web Auth must inject responsive scroll & viewport unlock WKUserScript"
        )
        XCTAssertTrue(
            xunleiWebVC.customUserAgentForTesting.contains("iPhone"),
            "Xunlei Web Auth WKWebView must apply mobile iPhone Safari User-Agent (got \(xunleiWebVC.customUserAgentForTesting))"
        )

        let tianyiWebVC = NetdiskWebAuthViewController(drive: .tianyi)
        tianyiWebVC.loadViewIfNeeded()
        XCTAssertTrue(tianyiWebVC.isScrollEnabledForTesting, "Tianyi Web Auth WKWebView scrollView must be scrollable")
        XCTAssertTrue(tianyiWebVC.hasOpenAppBarButtonForTesting, "Tianyi Web Auth must mount top-right App launch bar button")
        XCTAssertTrue(
            tianyiWebVC.hasResponsiveScrollUnlockScriptForTesting,
            "Tianyi Web Auth must inject responsive scroll & viewport unlock WKUserScript"
        )
    }

    func testSim30_LiquidGlassBrandHubBubbleWebDavNetdiskSyncToggleAndAiWalletDeckReorder() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let store = AppStateStore.shared
        let origDemo = store.isSimulatorDemoMode
        let origDockStyle = store.storage.preferences().iosBottomDockStyle
        let origWebDav = store.storage.loadWebDavConfig()
        let origAiConfig = store.storage.aiConfig()
        let origAiInstances = store.storage.aiProviderInstances()
        let origAiPubKey = store.aiService.labPasscodePublicKeyHex

        store.isSimulatorDemoMode = false
        store.storage.updatePreferences { $0.iosBottomDockStyle = .dynamicPill }

        defer {
            store.clearAiLabPasscode()
            store.aiService.labPasscodePublicKeyHex = origAiPubKey
            store.storage.saveAiProviderInstances(origAiInstances)
            store.storage.saveAiConfig(origAiConfig)
            try? store.storage.saveWebDavConfig(origWebDav)
            store.storage.updatePreferences { $0.iosBottomDockStyle = origDockStyle }
            store.isSimulatorDemoMode = origDemo
            if let originalRoot = originalRoot {
                window.rootViewController = originalRoot
                window.makeKeyAndVisible()
            }
        }

        // 1. Verify Home Top-Right Brand Hub Popover Liquid Glass capsule styling (zero scrim dimming, 26pt radius, zero chevrons)
        let bubble = MarcoEditorialBrandHubMenuOverlayView(
            activeSiteName: "测试主力源",
            activeDepotName: "精选多仓",
            availableSiteCount: 18,
            loggedInNetdiskCount: 3,
            overDarkHero: true,
            isPrivacySpace: false,
            onSelectAction: { _ in },
            onDismissed: {}
        )
        XCTAssertEqual(
            bubble.backdropColorForTesting,
            .clear,
            "Brand Hub Liquid Glass popover must NOT dim the full screen with a gray backdrop"
        )
        XCTAssertGreaterThanOrEqual(
            bubble.bubbleCornerRadiusForTesting,
            24.0,
            "Brand Hub Liquid Glass popover must use continuous >= 24pt capsule corner radius"
        )
        XCTAssertEqual(bubble.statusSiteTextForTesting, "测试主力源")
        XCTAssertFalse(
            bubble.hasChevronAccessoriesForTesting,
            "Brand Hub Liquid Glass popover must not render UITableView-style chevron.right disclosures"
        )

        let coordinator = RootNavigationCoordinator()
        _ = await mountInWindow(coordinator, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.10)
        coordinator.presentEditorialBrandHubMenuForTesting()
        window.layoutIfNeeded()
        XCTAssertTrue(coordinator.isEditorialBrandHubMenuVisibleForTesting)
        XCTAssertNil(coordinator.presentedViewController)
        coordinator.triggerEditorialBrandHubActionForTesting(.refreshHome)
        await settle(seconds: 0.20)
        XCTAssertFalse(coordinator.isEditorialBrandHubMenuVisibleForTesting)

        // 2. Verify CloudSyncAndLanSettingsViewController exposes WebDAV `.netdisk.json` encrypted cookie sync toggle
        let cloudVC = CloudSyncAndLanSettingsViewController(store: store)
        let cloudNav = UINavigationController(rootViewController: cloudVC)
        _ = await mountInWindow(cloudNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        window.layoutIfNeeded()
        XCTAssertTrue(store.storage.loadWebDavConfig().syncNetdiskCookies)
        let netdiskSyncCell = cloudVC.tableView(cloudVC.tableView, cellForRowAt: IndexPath(row: 5, section: 0))
        XCTAssertEqual(netdiskSyncCell.accessibilityIdentifier, "marco.settings.cloud.sync_netdisk_cookies")

        // 3. Unlock AI Lab with ephemeral Ed25519 key and verify Multi-Account AI Wallet Card Deck + Custom Ordering
        let privKey = Curve25519.Signing.PrivateKey()
        let pubHex = privKey.publicKey.rawRepresentation.map { String(format: "%02x", $0) }.joined()
        store.aiService.labPasscodePublicKeyHex = pubHex
        let token = try AiLabPasscodeVerifier.signForTesting(
            payload: ["v": 1, "tag": "sim30", "plat": "ios"],
            privateKey: privKey
        )
        switch store.unlockAiLab(passcode: token) {
        case .success:
            break
        case .failure(let err):
            XCTFail("Expected ephemeral AI Lab unlock to succeed: \(err)")
        }

        let inst1 = AiProviderInstance(
            id: "ai_sim_1",
            name: "DeepSeek 主力",
            presetId: "deepseek",
            protocolType: .openaiCompatible,
            authMode: .apiKey,
            baseUrl: "https://ai1.marco.test/v1",
            model: "deepseek-chat"
        )
        let inst2 = AiProviderInstance(
            id: "ai_sim_2",
            name: "OpenRouter 订阅",
            presetId: "openrouter",
            protocolType: .openaiCompatible,
            authMode: .openRouterOAuth,
            baseUrl: "https://ai2.marco.test/v1",
            model: "claude-3.7-sonnet",
            oauthProviderId: "openrouter"
        )
        let inst3 = AiProviderInstance(
            id: "ai_sim_3",
            name: "Ollama 本地",
            presetId: "ollama",
            protocolType: .openaiCompatible,
            authMode: .localNoAuth,
            baseUrl: "http://127.0.0.1:11434/v1",
            model: "qwen2.5:14b"
        )
        store.storage.saveAiProviderInstances([inst1, inst2, inst3])
        var aiCfg = store.storage.aiConfig()
        aiCfg.activeProfileId = inst1.id
        store.storage.saveAiConfig(aiCfg)

        let aiVC = AiConfigurationSubpageViewController(store: store)
        let aiNav = UINavigationController(rootViewController: aiVC)
        _ = await mountInWindow(aiNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.12)
        window.layoutIfNeeded()

        let aiDeck = aiVC.walletDeckForTesting
        XCTAssertEqual(aiDeck.cardCountForTesting, 3, "AI Wallet Deck must mount all 3 configured AI account cards")
        XCTAssertEqual(aiVC.orderedInstanceIdsForTesting, ["ai_sim_1", "ai_sim_2", "ai_sim_3"])
        XCTAssertEqual(aiDeck.starredCardIdsForTesting, ["ai_sim_1"])

        // Lift card #2 into floating visual bento popup and put it back
        XCTAssertTrue(aiDeck.liftCard(withId: "ai_sim_2", animated: false))
        window.layoutIfNeeded()
        XCTAssertTrue(aiDeck.isFloatingCardVisibleForTesting)
        aiDeck.putBackLiftedCard(animated: false)
        window.layoutIfNeeded()
        XCTAssertFalse(aiDeck.isFloatingCardVisibleForTesting)

        // Custom reorder: move card #3 (`ai_sim_3`) to #1 slot while preserving `ai_sim_1` as starred primary
        aiVC.reorderInstancesForTesting(from: 2, to: 0)
        window.layoutIfNeeded()
        XCTAssertEqual(aiVC.orderedInstanceIdsForTesting, ["ai_sim_3", "ai_sim_1", "ai_sim_2"])
        XCTAssertEqual(aiDeck.cardIdsForTesting, ["ai_sim_3", "ai_sim_1", "ai_sim_2"])
        XCTAssertEqual(aiDeck.starredCardIdsForTesting, ["ai_sim_1"], "Custom ordering must not clobber user's designated primary star")

        // Disable `ai_sim_1` -> primary automatically promotes to first enabled card (`ai_sim_3`)
        aiVC.setInstanceEnabledForTesting(id: "ai_sim_1", isEnabled: false)
        window.layoutIfNeeded()
        XCTAssertEqual(store.storage.aiConfig().activeProfileId, "ai_sim_3")
    }

    // MARK: - Sim Test 31: Pure Textless HD Poster Vision OCR Gate, Cache Schema V5 Migration & Douban Multi-Candidate Extraction

    func testSim31_PureTextlessHdPosterOcrGateCacheSchemaV5AndDoubanMultiCandidates() async throws {
        // 1. Key-art cache schema v5 key + disk prefix backward compatibility
        XCTAssertEqual(
            PosterImageLoader.keyArtCacheSchemaV5UserDefaultsKey,
            "marco.poster.keyart_cache_schema_v5"
        )
        XCTAssertTrue(
            PosterImageLoader.textlessDiskCacheKeyForTesting("庆余年|2024|P").hasPrefix("textless_v3|"),
            "Disk cache key prefix must stay textless_v3| while v5 schema flag triggers one-time stale titled-cache purge"
        )
        _ = PosterImageLoader.shared
        XCTAssertTrue(
            UserDefaults.standard.bool(forKey: PosterImageLoader.keyArtCacheSchemaV5UserDefaultsKey),
            "PosterImageLoader initialization must mark keyArtCacheSchemaV5UserDefaultsKey == true after one-time migration"
        )

        // 2. Douban Rexxar portrait extraction: legacy mode keeps index 0 only, while pure-textless mode scans multiple candidates
        let rexxarPhotosPayload: [String: Any] = [
            "photos": [
                [
                    "image": [
                        "large": [
                            "url": "https://img1.doubanio.com/view/photo/l/public/p10001.jpg",
                            "width": 1000,
                            "height": 1500,
                        ],
                    ],
                ],
                [
                    "image": [
                        "large": [
                            "url": "https://img1.doubanio.com/view/photo/l/public/p10002.jpg",
                            "width": 1200,
                            "height": 1800,
                        ],
                    ],
                ],
                [
                    "image": [
                        "large": [
                            "url": "https://img1.doubanio.com/view/photo/l/public/p10003_landscape.jpg",
                            "width": 1920,
                            "height": 1080,
                        ],
                    ],
                ],
            ],
        ]
        let singleLegacy = PosterImageLoader.extractDoubanRexxarPhotoUrlsForTesting(
            from: rexxarPhotosPayload,
            preferPortrait: true,
            allowMultiplePortraitCandidates: false
        )
        XCTAssertEqual(singleLegacy.count, 1, "Legacy default must still inspect index 0 only")
        let multiCandidates = PosterImageLoader.extractDoubanRexxarPhotoUrlsForTesting(
            from: rexxarPhotosPayload,
            preferPortrait: true,
            allowMultiplePortraitCandidates: true
        )
        XCTAssertEqual(
            multiCandidates.count,
            2,
            "Pure-textless multi-candidate Douban scan must collect all vertical portrait posters/wallpapers while excluding horizontal items"
        )

        // 3. Live UIGraphicsImageRenderer + Apple Vision OCR verification on Simulator:
        //    (a) Clean pure-textless 1000x1500 cinematic key-art poster MUST PASS
        let posterSize = CGSize(width: 1000, height: 1500)
        let rendererFormat = UIGraphicsImageRendererFormat()
        rendererFormat.scale = 1.0
        rendererFormat.opaque = true

        let cleanTextlessPoster = UIGraphicsImageRenderer(size: posterSize, format: rendererFormat).image { ctx in
            let cg = ctx.cgContext
            let colors = [
                UIColor(red: 0.08, green: 0.11, blue: 0.19, alpha: 1.0).cgColor,
                UIColor(red: 0.18, green: 0.24, blue: 0.36, alpha: 1.0).cgColor,
                UIColor(red: 0.05, green: 0.06, blue: 0.10, alpha: 1.0).cgColor,
            ] as CFArray
            if let grad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0.0, 0.52, 1.0]) {
                cg.drawLinearGradient(
                    grad,
                    start: CGPoint(x: 0, y: 0),
                    end: CGPoint(x: posterSize.width, y: posterSize.height),
                    options: []
                )
            }
            // Draw clean textless silhouette / sun-disc key-art geometry (zero typography)
            cg.setFillColor(UIColor(red: 0.86, green: 0.58, blue: 0.24, alpha: 0.85).cgColor)
            cg.fillEllipse(in: CGRect(x: 260, y: 260, width: 480, height: 480))
            cg.setFillColor(UIColor(red: 0.10, green: 0.12, blue: 0.16, alpha: 1.0).cgColor)
            cg.fill(CGRect(x: 0, y: 980, width: 1000, height: 520))
        }
        let cleanPassed = await PosterImageLoader.isTextlessKeyArtVerifiedForTesting(
            cleanTextlessPoster,
            preferPortrait: true,
            targetTitle: "沙丘2",
            originalTitle: "Dune: Part Two"
        )
        XCTAssertTrue(cleanPassed, "Pure textless 1000x1500 HD key-art poster must pass Vision textless verification")

        //    (b) Titled poster with burned-in title + billing in the ClearLogo zone MUST BE REJECTED
        let titledPoster = UIGraphicsImageRenderer(size: posterSize, format: rendererFormat).image { ctx in
            cleanTextlessPoster.draw(in: CGRect(origin: .zero, size: posterSize))
            let paragraph = NSMutableParagraphStyle()
            paragraph.alignment = .center
            let titleAttrs: [NSAttributedString.Key: Any] = [
                .font: UIFont.systemFont(ofSize: 112, weight: .heavy),
                .foregroundColor: UIColor.white,
                .paragraphStyle: paragraph,
            ]
            let subAttrs: [NSAttributedString.Key: Any] = [
                .font: UIFont.systemFont(ofSize: 48, weight: .bold),
                .foregroundColor: UIColor.white,
                .paragraphStyle: paragraph,
            ]
            NSString(string: "DUNE: PART TWO").draw(
                in: CGRect(x: 60, y: 1020, width: 880, height: 150),
                withAttributes: titleAttrs
            )
            NSString(string: "DIRECTED BY DENIS VILLENEUVE").draw(
                in: CGRect(x: 60, y: 1200, width: 880, height: 80),
                withAttributes: subAttrs
            )
            _ = ctx
        }
        let titledPassed = await PosterImageLoader.isTextlessKeyArtVerifiedForTesting(
            titledPoster,
            preferPortrait: true,
            targetTitle: "沙丘2",
            originalTitle: "Dune: Part Two"
        )
        XCTAssertFalse(
            titledPassed,
            "Poster carrying burned-in work title and billing typography in ClearLogo zone MUST be rejected by Vision textless gate"
        )
    }

    // MARK: - Sim Test 32: Stage 2 SplitMiniPlayerViewController Download Button Placed Right of Sort Order ("正序")

    func testSim32_Stage2MiniPlayerDownloadButtonPlacedRightOfSortOrderButton() async throws {
        MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        defer {
            MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        }

        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.makeKeyAndVisible()
        }

        AppStateStore.shared.isSimulatorDemoMode = true

        let splitVC = SplitMiniPlayerViewController(
            store: AppStateStore.shared,
            site: SimulatorDemoFixtures.demoSite,
            video: SimulatorDemoFixtures.featuredVideo
        )
        let nav = UINavigationController(rootViewController: splitVC)
        _ = await mountInWindow(
            nav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.25)
        window.setNeedsLayout()
        window.layoutIfNeeded()
        splitVC.view.setNeedsLayout()
        splitVC.view.layoutIfNeeded()

        let headerSection = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.stage2.section.header", in: splitVC.view),
            "Stage 2 header section missing"
        )
        let episodesSection = try XCTUnwrap(
            findView(accessibilityIdentifier: "marco.stage2.section.episodes", in: splitVC.view),
            "Stage 2 episodes section missing"
        )
        XCTAssertFalse(episodesSection.isHidden, "Stage 2 episodes section must be visible for VOD series")

        let sortBtn = splitVC.sortOrderButtonForTesting
        let dlBtn = splitVC.episodeDownloadButtonForTesting
        if sortBtn.title(for: .normal) == "倒序" {
            sortBtn.sendActions(for: .touchUpInside)
            splitVC.view.setNeedsLayout()
            splitVC.view.layoutIfNeeded()
        }
        defer {
            if sortBtn.title(for: .normal) == "倒序" {
                sortBtn.sendActions(for: .touchUpInside)
            }
        }

        XCTAssertEqual(sortBtn.accessibilityIdentifier, "marco.stage2.sort_order_button")
        XCTAssertEqual(dlBtn.accessibilityIdentifier, "marco.stage2.download_button")
        XCTAssertEqual(sortBtn.title(for: .normal), "正序")
        XCTAssertEqual(dlBtn.title(for: .normal), "下载")
        XCTAssertFalse(sortBtn.isHidden)
        XCTAssertFalse(dlBtn.isHidden)

        XCTAssertTrue(
            dlBtn.isDescendant(of: episodesSection),
            "Stage 2 download button must live inside episodesSection controlsRow"
        )
        XCTAssertFalse(
            dlBtn.isDescendant(of: headerSection),
            "Stage 2 download button must no longer occupy a separate row inside compactHeaderSection"
        )

        let sortFrame = sortBtn.convert(sortBtn.bounds, to: splitVC.view)
        let dlFrame = dlBtn.convert(dlBtn.bounds, to: splitVC.view)

        XCTAssertGreaterThan(sortFrame.width, 44.0)
        XCTAssertGreaterThan(dlFrame.width, 44.0)
        XCTAssertGreaterThanOrEqual(
            dlFrame.minX,
            sortFrame.maxX + 4.0,
            "Download button ('下载') must sit strictly to the right of sort button ('正序') without overlap (sort=\(sortFrame), download=\(dlFrame))"
        )
        XCTAssertEqual(
            dlFrame.midY,
            sortFrame.midY,
            accuracy: 1.5,
            "Download button and sort button must align vertically on the same episode header row"
        )
        XCTAssertEqual(
            dlFrame.height,
            sortFrame.height,
            accuracy: 1.5,
            "Download button and sort button must share uniform capsule pill height"
        )
        XCTAssertLessThanOrEqual(
            dlFrame.maxX,
            splitVC.view.bounds.maxX + 0.5,
            "Download button must fit within SplitMiniPlayerViewController trailing edge without clipping"
        )

        // Toggling sort order ('正序' -> '倒序') keeps download button anchored cleanly on the right
        sortBtn.sendActions(for: .touchUpInside)
        splitVC.view.setNeedsLayout()
        splitVC.view.layoutIfNeeded()
        XCTAssertEqual(sortBtn.title(for: .normal), "倒序")
        let sortFrameDesc = sortBtn.convert(sortBtn.bounds, to: splitVC.view)
        let dlFrameDesc = dlBtn.convert(dlBtn.bounds, to: splitVC.view)
        XCTAssertGreaterThanOrEqual(dlFrameDesc.minX, sortFrameDesc.maxX + 4.0)
    }

    // MARK: - Sim Test 33: Adversarial Player Touch Responsiveness, Adjust-Panel Races & Orphaned Modal Safe Back Dismissal

    func testSim33_AdversarialPlayerTouchResponsivenessAdjustPanelsAndSafeBackDismissal() async throws {
        MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        defer {
            MarcoFormFactorPostureCoordinator.shared.clearSimulatedOverride()
        }

        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)

        let prevDemoMode = AppStateStore.shared.isSimulatorDemoMode
        let prevRoot = window.rootViewController
        let prevFrame = window.frame
        defer {
            AppStateStore.shared.isSimulatorDemoMode = prevDemoMode
            window.rootViewController = prevRoot
            window.frame = prevFrame
            window.makeKeyAndVisible()
        }

        AppStateStore.shared.isSimulatorDemoMode = true

        let splitVC = SplitMiniPlayerViewController(
            store: AppStateStore.shared,
            site: SimulatorDemoFixtures.demoSite,
            video: SimulatorDemoFixtures.featuredVideo
        )
        let nav = UINavigationController(rootViewController: splitVC)
        let host = await mountInWindow(
            nav,
            window: window,
            scene: scene,
            isPad: isPad,
            wantLandscape: wantLandscape
        )
        await settle(seconds: 0.35)

        let originalSessionId = splitVC.sharedPlaybackSessionIdentifierForTesting
        splitVC.openFullscreenPlayer(mode: .landscapeCinema)
        await settle(seconds: 0.55)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let playerVC = try XCTUnwrap(
            findDescendant(ofType: CinemaPlayerViewController.self, in: nav)
                ?? findDescendant(ofType: CinemaPlayerViewController.self, in: host)
                ?? (host.presentedViewController as? CinemaPlayerViewController),
            "CinemaPlayerViewController missing after openFullscreenPlayer"
        )
        playerVC.view.setNeedsLayout()
        playerVC.view.layoutIfNeeded()
        playerVC.setHudVisibleForTesting(true)
        await settle(seconds: 0.15)

        // Attack 1: Toolbar scroll views allow both immediate taps (delaysContentTouches == false)
        // AND horizontal drag scrolling starting on a UIButton (touchesShouldCancel(in: UIButton) == true).
        let probeButton = UIButton(type: .system)
        let bottomScroll = playerVC.bottomActionsScrollViewForTesting
        let specScroll = playerVC.specBadgeScrollViewForTesting
        XCTAssertFalse(bottomScroll.delaysContentTouches, "bottomActionsScroll must not delay button taps")
        XCTAssertFalse(specScroll.delaysContentTouches, "specBadgeScrollView must not delay badge taps")
        XCTAssertTrue(
            bottomScroll.touchesShouldCancel(in: probeButton),
            "bottomActionsScroll must allow horizontal scrolling initiated on a UIButton"
        )
        XCTAssertTrue(
            specScroll.touchesShouldCancel(in: probeButton),
            "specBadgeScrollView must allow horizontal scrolling initiated on a UIButton"
        )

        // Attack 2: Rapid interleaved animated open/close across all 3 inline adjust panels must NEVER
        // leave hudContainerView.isUserInteractionEnabled trapped at false.
        playerVC.openSpeedAdjustPanelForTesting()
        playerVC.closeSpeedAdjustPanelForTesting(animated: true)
        playerVC.openSubtitleAdjustPanelForTesting()
        playerVC.closeSubtitleAdjustPanelForTesting(animated: true)
        playerVC.openClearLogoAdjustPanelForTesting()
        playerVC.closeClearLogoAdjustPanelForTesting(animated: true)
        playerVC.openSpeedAdjustPanelForTesting()
        playerVC.closeSpeedAdjustPanelForTesting(animated: true)
        await settle(seconds: 0.45)

        XCTAssertTrue(
            playerVC.hudContainerViewForTesting.isUserInteractionEnabled,
            "HUD container must remain interactive after rapid interleaved adjust-panel animations"
        )
        XCTAssertFalse(
            playerVC.hudContainerViewForTesting.isHidden,
            "HUD container must remain visible after closing inline adjust panels"
        )

        // Attack 3: Control Center / App Switcher resign-active -> become-active cycle keeps HUD interactive.
        NotificationCenter.default.post(name: UIApplication.willResignActiveNotification, object: nil)
        NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        await settle(seconds: 0.2)
        XCTAssertTrue(
            playerVC.hudContainerViewForTesting.isUserInteractionEnabled,
            "HUD container must self-heal interactivity after resign/become-active transition"
        )

        // Attack 4 & 5: Present an anchored child modal via MarcoModalPresenter on top of
        // CinemaPlayerViewController:
        // - On compact-height landscape iPhone, it must NOT choose an overflowing 540x520 .popover.
        // - Rapid double Back tap with that orphaned child modal open must cleanly dismiss BOTH
        //   child modal AND CinemaPlayerViewController without stranding the player on screen.
        let orphanModal = UIViewController()
        orphanModal.view.backgroundColor = .darkGray
        let presentedOrphan = MarcoModalPresenter.present(
            orphanModal,
            from: playerVC,
            options: MarcoModalOptions(
                preferredFormSheetSize: CGSize(width: 540, height: 520),
                sourceView: bottomScroll
            ),
            animated: false
        )
        await settle(seconds: 0.2)
        if !isPad && wantLandscape {
            XCTAssertNotEqual(
                presentedOrphan.modalPresentationStyle,
                .popover,
                "Compact-height landscape iPhone must not present an overflowing 540x520 popover from bottomActionsScroll"
            )
        }
        XCTAssertTrue(playerVC.presentedViewController === presentedOrphan)

        playerVC.triggerBackButtonForTesting()
        playerVC.triggerBackButtonForTesting()
        await settle(seconds: 0.65)
        window.setNeedsLayout()
        window.layoutIfNeeded()

        XCTAssertNil(
            host.presentedViewController,
            "dismissPlayerSafely must dismiss both orphaned child modal and CinemaPlayerViewController cleanly"
        )
        XCTAssertNil(
            nav.presentedViewController,
            "nav.presentedViewController must be nil after safe player dismissal"
        )
        XCTAssertNil(
            findDescendant(ofType: CinemaPlayerViewController.self, in: host),
            "CinemaPlayerViewController must not remain stranded after Back tap with orphaned child modal"
        )
        XCTAssertNotNil(splitVC.view.window, "Stage 2 SplitMiniPlayerViewController must remain visible after return")
        XCTAssertEqual(splitVC.sharedPlaybackSessionIdentifierForTesting, originalSessionId)
        XCTAssertTrue(splitVC.isMiniPlayerStageAttachedForTesting)
    }

    func testSim34_V28UniversalPipLightModeHomeRefreshAndFloatingAiCompanion() async throws {
        let (_, isPad, wantLandscape) = simEnvironment()
        let scene = try activeWindowScene()
        let window = activeSimulatorWindow(in: scene)
        let originalRoot = window.rootViewController
        let originalStyle = window.overrideUserInterfaceStyle
        let store = AppStateStore.shared
        let origDemo = store.isSimulatorDemoMode
        store.isSimulatorDemoMode = true

        defer {
            window.overrideUserInterfaceStyle = originalStyle
            store.isSimulatorDemoMode = origDemo
            if let originalRoot = originalRoot {
                window.rootViewController = originalRoot
                window.makeKeyAndVisible()
            }
        }

        // 1. Universal 4-Tier PiP SampleBuffer Engine & Shared Session Layer Mounting
        let pipTestVideo = CmsVideo(
            id: "v28_pip_demo",
            title: "PiP Test",
            poster: "",
            lines: [CmsLine(name: "主线路", episodes: [CmsEpisode(name: "正片", url: "demo://cinema_4k_dv.m3u8")])]
        )
        let pipTestContext = CinemaPlayerLaunchContext(
            video: pipTestVideo,
            site: CmsSite(key: "demo_pip", name: "Demo", type: 1, api: "https://api.example/vod"),
            lines: pipTestVideo.lines,
            isLive: false,
            demoPreviewMode: true
        )
        let sharedSession = MarcoSharedPlaybackSession(
            context: pipTestContext,
            headerProxy: store.headerProxy,
            rangeProxy: store.rangeProxy
        )
        defer { sharedSession.teardown() }
        let episodeKey = MarcoSharedPlaybackSession.makeStreamKey(
            site: pipTestContext.site, lineIndex: 0, episodeIndex: 0, episodeUrl: "opaque"
        )
        sharedSession.prepareSubtitles(for: episodeKey)
        let originalTrack = MarcoMediaTrack(id: "1", title: "中文", language: "zh")
        sharedSession.subtitleChoice = .embedded(originalTrack, .mpv)
        sharedSession.prepareSubtitles(for: episodeKey)
        XCTAssertNil(sharedSession.matchingSubtitle(in: []))
        let avTracks = [
            MarcoMediaTrack(id: "1", title: "English", language: "en"),
            MarcoMediaTrack(id: "2", title: "中文", language: "zh")
        ]
        XCTAssertEqual(sharedSession.matchingSubtitle(in: avTracks)?.id, "2")
        // The same engine can renumber tracks after a playlist discontinuity.
        sharedSession.activeEngineMode = .mpv
        XCTAssertEqual(sharedSession.matchingSubtitle(in: avTracks)?.id, "2")
        XCTAssertNil(sharedSession.matchingSubtitle(in: [avTracks[0]]))
        sharedSession.activeEngineMode = .avplayer
        sharedSession.subtitleChoice = .off
        sharedSession.prepareSubtitles(for: episodeKey)
        if case .off = sharedSession.subtitleChoice {} else { XCTFail("Reload must preserve off") }
        var otherDepot = try XCTUnwrap(pipTestContext.site)
        otherDepot.api = "https://other.test/vod"
        sharedSession.prepareSubtitles(for: MarcoSharedPlaybackSession.makeStreamKey(
            site: otherDepot, lineIndex: 0, episodeIndex: 0, episodeUrl: "opaque"
        ))
        if case .automatic = sharedSession.subtitleChoice {} else { XCTFail("New source must not inherit off") }
        XCTAssertFalse(MarcoMpvMetalView.detectDolbyVisionProfile5(
            dolbyVisionProfile: 8, colormatrix: "dolbyvision", trackVideoCodec: "dvhe", videoCodec: "hevc",
            gamma: "pq", primaries: "bt.2020", probeResult: DolbyVisionProbeResult(
                isDolbyVision: true, profile: 5, blSignalCompatibilityId: 0, source: .mp4DvcC,
                rpuDetected: false, rpuDmDataExtracted: false)))
        XCTAssertNotNil(
            sharedSession.mpvPipCoordinator.displayView.sampleBufferLayer.controlTimebase,
            "MarcoMpvPiPCoordinator displayView must configure CMTimebase on AVSampleBufferDisplayLayer"
        )
        var testPixelBuffer: CVPixelBuffer?
        let cvStatus = CVPixelBufferCreate(
            kCFAllocatorDefault,
            320,
            180,
            kCVPixelFormatType_32BGRA,
            [
                kCVPixelBufferCGImageCompatibilityKey as String: true,
                kCVPixelBufferCGBitmapContextCompatibilityKey as String: true,
            ] as CFDictionary,
            &testPixelBuffer
        )
        XCTAssertEqual(cvStatus, kCVReturnSuccess)
        if let pb = testPixelBuffer {
            sharedSession.mpvPipCoordinator.setActiveEngineMode(.mpv)
            sharedSession.mpvPipCoordinator.setSubtitleOverlayText("双语精译测试\nBilingual PiP Test")
            sharedSession.mpvPipCoordinator.ingestMpvPixelBuffer(
                pb,
                isSoftwarePiPFrame: true,
                isDolbyVisionProfile5: false
            )
        }

        // 2. iPad Light Mode ("日间模式") Hero Favorite Button & Glass Action Capsule Contrast + Seamless Home Refresh
        window.overrideUserInterfaceStyle = .light
        let homeVC = HomeViewController(store: store)
        _ = await mountInWindow(homeVC, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        await settle(seconds: 0.35)
        window.layoutIfNeeded()

        if isPad, let padFavBtn = findView(accessibilityIdentifier: "marco.home.pad_hero.favorite_cta", in: homeVC.view) as? UIButton {
            XCTAssertEqual(
                padFavBtn.overrideUserInterfaceStyle,
                .dark,
                "iPad Hero favorite button must lock dark interface style in Light Mode so it never washes out to white"
            )
            if #available(iOS 15.0, *) {
                XCTAssertFalse(
                    padFavBtn.automaticallyUpdatesConfiguration,
                    "iPad Hero favorite button must disable automaticallyUpdatesConfiguration so UIKit never paints white selected fill"
                )
            }
            var cursor = padFavBtn.superview
            var foundFavGlass: MarcoGlassSurfaceView?
            while let v = cursor {
                if let glass = v as? MarcoGlassSurfaceView {
                    foundFavGlass = glass
                    break
                }
                cursor = v.superview
            }
            XCTAssertNotNil(foundFavGlass, "iPad Hero favorite button must reside inside a MarcoGlassSurfaceView")
            if let favGlass = foundFavGlass {
                var r: CGFloat = 1, g: CGFloat = 1, b: CGFloat = 1, a: CGFloat = 0
                if let bg = favGlass.contentView.backgroundColor, bg.getRed(&r, green: &g, blue: &b, alpha: &a) {
                    XCTAssertLessThan(
                        (r + g + b) / 3.0,
                        0.45,
                        "Unselected iPad Hero favorite glass capsule must maintain dark smoked contrast in Light Mode, got rgb=(\(r),\(g),\(b))"
                    )
                    XCTAssertGreaterThan(a, 0.55)
                }
            }
        }

        // Verify CinemaDepthTitleView preserves cached ClearLogo across pull-to-refresh without plain-title flash
        let heroTestVideo = CmsVideo(
            id: "v28_hero_logo_test",
            title: "Marco Seamless Hero Test",
            poster: "",
            remarks: "4K",
            year: "2026"
        )
        let depthTitle = CinemaDepthTitleView()
        depthTitle.frame = CGRect(x: 0, y: 0, width: 320, height: 84)
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: 240, height: 70))
        let syntheticLogoPng = renderer.pngData { ctx in
            UIColor.clear.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 240, height: 70))
            let attrs: [NSAttributedString.Key: Any] = [
                .font: UIFont.boldSystemFont(ofSize: 34),
                .foregroundColor: UIColor.white,
            ]
            NSString(string: "MARCO").draw(at: CGPoint(x: 18, y: 14), withAttributes: attrs)
        }
        await CinemaDepthTitleView.prewarmDecodedLogo(
            for: heroTestVideo,
            override: nil,
            resolved: StylizedLogoResolved(
                imageData: syntheticLogoPng,
                sourceUrl: "https://cdn.example/logo.png",
                tier: 1,
                pixelWidth: 240,
                pixelHeight: 70
            ),
            isPrivate: false
        )
        depthTitle.configure(video: heroTestVideo)
        XCTAssertNotNil(depthTitle.displayedLogoImageForTesting, "Initial configure must render prewarmed ClearLogo immediately")
        // Simulate Home pull-to-refresh (`forceRetryWithEnrichedMetadata: true, ignoreMissCache: true` / `false`)
        depthTitle.configure(
            video: heroTestVideo,
            forceRetryWithEnrichedMetadata: true,
            ignoreMissCache: true
        )
        XCTAssertNotNil(
            depthTitle.displayedLogoImageForTesting,
            "Pull-to-refresh must keep already-displayed ClearLogo locked on screen without flashing plain text title"
        )

        // 3. Draggable, Expandable, Collapsible Non-Modal CinemaFloatingAiWindowView & Touch Passthrough
        let demoVideo = CmsVideo(
            id: "v28_floating_ai_demo",
            title: "星际穿越",
            poster: "",
            remarks: "4K HDR",
            year: "2014",
            area: "美国",
            actor: "Matthew McConaughey",
            director: "Christopher Nolan",
            description: "深空探索科幻史诗",
            lines: [CmsLine(name: "主线路", episodes: [CmsEpisode(name: "正片", url: "demo://cinema_4k_dv.m3u8")])]
        )
        let playerCtx = CinemaPlayerLaunchContext(
            video: demoVideo,
            site: CmsSite(key: "demo_v28", name: "Demo", type: 1, api: "https://api.example/vod"),
            lines: demoVideo.lines,
            isLive: false,
            demoPreviewMode: true
        )
        let playerVC = CinemaPlayerViewController(
            context: playerCtx,
            cmsClient: store.cmsClient,
            storage: store.storage,
            danmuService: store.danmuService,
            castService: store.castService
        )
        _ = await mountInWindow(playerVC, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        window.layoutIfNeeded()

        playerVC.openFloatingAiWindowForTesting(mode: "compactWindow", tabIndex: 0)
        window.layoutIfNeeded()
        XCTAssertTrue(playerVC.isFloatingAiWindowVisibleForTesting)
        XCTAssertEqual(playerVC.floatingAiWindowModeForTesting, "compactWindow")
        XCTAssertNil(
            playerVC.presentedViewController,
            "Floating AI companion MUST NOT present a modal view controller over fullscreen video playback"
        )

        let compactFrame = playerVC.floatingAiWindowCardFrameForTesting
        let viewBounds = playerVC.view.bounds
        XCTAssertLessThan(
            (compactFrame.width * compactFrame.height) / max(1.0, viewBounds.width * viewBounds.height),
            0.55,
            "Compact floating AI window must not cover fullscreen video: card=\(compactFrame), screen=\(viewBounds)"
        )

        // Verify touch passthrough: inside card hits floating window; outside card passes straight through to video!
        let insidePoint = CGPoint(x: compactFrame.midX, y: compactFrame.midY)
        let outsidePoint = CGPoint(
            x: compactFrame.minX > 40 ? 16 : max(16, viewBounds.width - 16),
            y: compactFrame.minY > 40 ? 16 : max(16, viewBounds.height - 16)
        )
        XCTAssertTrue(playerVC.floatingAiWindowPointInsideForTesting(insidePoint))
        if !compactFrame.insetBy(dx: -8, dy: -8).contains(outsidePoint) {
            XCTAssertFalse(
                playerVC.floatingAiWindowPointInsideForTesting(outsidePoint),
                "Touches outside floating AI card must pass straight through to playback controls"
            )
        }

        // Expand -> Collapse to Edge Pill
        playerVC.expandFloatingAiWindowForTesting()
        window.layoutIfNeeded()
        XCTAssertEqual(playerVC.floatingAiWindowModeForTesting, "expandedWindow")
        XCTAssertGreaterThanOrEqual(playerVC.floatingAiWindowCardFrameForTesting.height, compactFrame.height)

        playerVC.collapseFloatingAiWindowForTesting()
        window.layoutIfNeeded()
        XCTAssertEqual(playerVC.floatingAiWindowModeForTesting, "collapsedPill")
        XCTAssertEqual(playerVC.floatingAiWindowCardFrameForTesting.height, 40.0, accuracy: 1.0)

        // 4. On-Demand Module Management Center UI & Settings Integration (Light + Dark Mode)
        defer {
            MarcoModuleManager.shared.resetAllModulesToDefaults()
        }
        MarcoModuleManager.shared.resetAllModulesToDefaults()

        let settingsSplit = SettingsSplitViewController(store: store)
        let settingsNav = UINavigationController(rootViewController: settingsSplit)
        _ = await mountInWindow(settingsNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        window.layoutIfNeeded()
        settingsSplit.openCategory(.modules)
        await settle(seconds: 0.15)
        window.layoutIfNeeded()

        let moduleVC = ModuleManagerViewController(store: store)
        moduleVC.overrideUserInterfaceStyle = .light
        let moduleNav = UINavigationController(rootViewController: moduleVC)
        _ = await mountInWindow(moduleNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
        window.layoutIfNeeded()

        XCTAssertEqual(
            moduleVC.displayedModuleIdsForTesting.count,
            15,
            "ModuleManagerViewController must render 3 core engines + 12 on-demand expansion modules"
        )
        XCTAssertNotNil(findView(accessibilityIdentifier: "marco.modules.summary_card", in: moduleVC.view))
        XCTAssertNotNil(findView(accessibilityIdentifier: "marco.modules.install_recommended_button", in: moduleVC.view))

        _ = try await MarcoModuleManager.shared.installModule(id: MarcoModuleManager.mpvCinemaShaderPackId)
        moduleVC.reloadCatalogAndHeader()
        window.layoutIfNeeded()
        XCTAssertEqual(MarcoModuleManager.shared.enabledExpansionCount, 1)

        // 5. Software Update Full Changelog Subpage (Pushes Subpage Instead of Alert Popup + Light/Dark WCAG Contrast)
        let sampleReleaseMarkdown = """
        # Marco Movie iOS / iPadOS 0.9.3（构建号 131）

        发布日期：2026-12-25。

        ## 主要修复与优化

        - **全内核通用画中画（`4-Tier PiP`）与后台秒恢复**：
          - 新增 `MarcoSampleBufferPiPEngine` 纯 CPU 帧缩放与双语精译烧录，杜绝后台 GPU `0xdeadfa11` 强杀。
          - 无画中画切后台回前台 `<0.25s` 原流极速快重连。
        - **按需「模块管理」中心**：支持 MPV / Python / JS 等 12 项扩展模块一键安装与热生效。

        ## 包信息与下载

        - iOS 15.0 及以上选择 `MarcoMovie-0.9.3-ios-iphone-ipad-unsigned.ipa`。

        ## 验证范围

        <!-- publish-after: 2026-12-28T08:00:00Z -->

        - CI 构建记录：[Run #51793765403](https://github.com/Pilipala9919/MarcoMovie/actions)

        ## 文件校验（SHA-256）

        | 文件 | 大小 / 说明 | SHA-256 |
        |---|---|---|
        | `MarcoMovie-0.9.3-ios-iphone-ipad-unsigned.ipa` | 67591933（iOS 15.0+ 主包，推荐） | `0f775c56525a4b7bf2552b83cf0a4f31e75822f8e39435421ad4534ead315219` |
        """

        let sampleRelease = AppUpdateRelease(
            version: "0.9.3",
            buildNumber: 131,
            releaseNotes: sampleReleaseMarkdown,
            downloadUrl: "https://github.com/Pilipala9919/MarcoMovie/releases/download/ios-v0.9.3/MarcoMovie-0.9.3-ios-unsigned.ipa",
            sha256: "0f775c56525a4b7bf2552b83cf0a4f31e75822f8e39435421ad4534ead315219",
            publishedAt: "2026-12-25T16:00:00Z"
        )

        func relativeLuminance(_ color: UIColor) -> CGFloat {
            var r: CGFloat = 0
            var g: CGFloat = 0
            var b: CGFloat = 0
            var a: CGFloat = 0
            color.getRed(&r, green: &g, blue: &b, alpha: &a)
            func lin(_ c: CGFloat) -> CGFloat {
                c <= 0.03928 ? (c / 12.92) : pow((c + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
        }
        func contrastRatio(_ fg: UIColor, _ bg: UIColor) -> CGFloat {
            let l1 = relativeLuminance(fg)
            let l2 = relativeLuminance(bg)
            return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
        }

        for style in [UIUserInterfaceStyle.light, .dark] {
            let updateVC = AboutAndUpdateSettingsViewController(store: store)
            let updateNav = UINavigationController(rootViewController: updateVC)
            updateNav.overrideUserInterfaceStyle = style
            _ = await mountInWindow(updateNav, window: window, scene: scene, isPad: isPad, wantLandscape: wantLandscape)
            updateVC.injectFetchedReleaseForTesting(sampleRelease, relation: .updateAvailable)
            window.layoutIfNeeded()

            XCTAssertNotNil(
                findView(accessibilityIdentifier: "marco.settings.software_update.view_full_notes", in: updateVC.view),
                "Update summary card must display '完整日志 ▸' subpage button"
            )
            updateVC.triggerViewFullChangelogForTesting(animated: false)
            window.layoutIfNeeded()

            XCTAssertNil(
                updateNav.presentedViewController,
                "Tapping '完整日志 ▸' must NOT present an alert popup"
            )
            let changelogVC = try XCTUnwrap(
                updateNav.topViewController as? ReleaseChangelogViewController,
                "Tapping '完整日志 ▸' must push ReleaseChangelogViewController onto navigation stack"
            )
            changelogVC.loadViewIfNeeded()
            changelogVC.view.layoutIfNeeded()

            XCTAssertEqual(
                changelogVC.renderedSectionTitlesForTesting,
                ["主要修复与优化", "包信息与下载", "验证范围", "文件校验（SHA-256）"]
            )
            let allVisible = changelogVC.allRenderedVisibleTextsForTesting.joined(separator: "\n")
            XCTAssertFalse(allVisible.contains("publish-after"), "HTML comments must never leak into rendered changelog")
            XCTAssertFalse(allVisible.contains("|---|"), "Raw Markdown pipe separators must never appear in changelog UI")
            XCTAssertFalse(allVisible.contains("**"), "Raw Markdown bold delimiters must never leak into changelog UI")
            XCTAssertTrue(allVisible.contains("64.5 MB"), "Byte counts in checksum table must render humanized MB size")

            let bodyContrast = contrastRatio(
                changelogVC.primaryBodyInkResolvedForTesting,
                changelogVC.cardSurfaceResolvedForTesting
            )
            let headingContrast = contrastRatio(
                changelogVC.primaryHeadingInkResolvedForTesting,
                changelogVC.cardSurfaceResolvedForTesting
            )
            XCTAssertGreaterThanOrEqual(
                bodyContrast,
                10.0,
                "Changelog body text must maintain >= 10:1 WCAG AAA contrast in \(style == .light ? "Light" : "Dark") mode (got \(bodyContrast))"
            )
            XCTAssertGreaterThanOrEqual(
                headingContrast,
                14.0,
                "Changelog heading text must maintain >= 14:1 WCAG AAA contrast in \(style == .light ? "Light" : "Dark") mode (got \(headingContrast))"
            )
        }
    }
}
#endif



