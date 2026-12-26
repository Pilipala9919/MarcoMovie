// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only
// Marco Movie iOS — Shared Dual-Engine Playback Session Kernel for Zero-Black-Screen
// Mini-Player <-> Portrait Cinema <-> Landscape Fullscreen Handoff

import Foundation
import MarcoIOSCore
import QuartzCore
import UIKit

/// Reference-counted screen awake guard controlling `UIApplication.shared.isIdleTimerDisabled`
/// across Fullscreen Cinema Player, Stage 2 Split Mini-Player, and Live TV playback so the device
/// never auto-locks during active playback or buffering, and cleanly restores auto-lock when paused/exited.
@MainActor
public final class MarcoScreenAwakeGuard {
    public static let shared = MarcoScreenAwakeGuard()

    private var activeOwners: Set<String> = []

    public var isKeepingScreenAwake: Bool {
        !activeOwners.isEmpty
    }

    public func setAwake(_ awake: Bool, owner: String) {
        if awake {
            let inserted = activeOwners.insert(owner).inserted
            if inserted || !UIApplication.shared.isIdleTimerDisabled {
                UIApplication.shared.isIdleTimerDisabled = true
            }
        } else {
            activeOwners.remove(owner)
            if activeOwners.isEmpty && UIApplication.shared.isIdleTimerDisabled {
                UIApplication.shared.isIdleTimerDisabled = false
            }
        }
    }

    public func release(owner: String) {
        setAwake(false, owner: owner)
    }
}

/// Single-instance active playback kernel shared seamlessly across `VideoDetailViewController`
/// (upper half-screen mini-player) and `CinemaPlayerViewController` (portrait & landscape cinema).
///
/// Reparenting `stageContainerView` into any destination host view inside a non-animated
/// `CATransaction` transfers live `AVPlayerLayer` / `CAMetalLayer` video output with zero black
/// frame, zero audio interruption, and zero stream reload.
@MainActor
public final class MarcoSharedPlaybackSession {
    /// Lightweight weak reference to the most recently active session for cross-screen coordination.
    public static weak var currentActiveSession: MarcoSharedPlaybackSession?

    // MARK: - Single Active Playback Kernel Instances

    public let avEngine = MarcoAvPlayerEngine()
    public let avLayerView = MarcoAvPlayerLayerView()
    public let mpvMetalView = MarcoMpvMetalView()
    public let mpvPipCoordinator = MarcoMpvPiPCoordinator()
    public let stageContainerView = UIView()

    public var isAnyPipActive: Bool {
        avEngine.state.isPipActive || mpvPipCoordinator.isPipActive
    }

    public var isAnyPipActiveOrStarting: Bool {
        avEngine.isPipActiveOrStarting || mpvPipCoordinator.isPipActiveOrStarting
    }

    public let headerProxy: LocalHeaderProxyServer
    public let rangeProxy: NetdiskRangeProxyServer

    // MARK: - Live Playback & Routing State

    public var currentContext: CinemaPlayerLaunchContext
    public var activeDecoderTier: IosDecoderTier = .avPlayerHardware
    public var activeEngineMode: IosPlaybackEngineMode = .avplayer
    public var activeAdaptivePlan: AdaptivePlaybackPlan?

    public var currentLineIndex: Int
    public var currentEpisodeIndex: Int
    public var currentPositionMs: Int64 = 0
    public var currentDurationMs: Int64 = 0
    public var currentBufferedMs: Int64 = 0
    public var isPlaying: Bool = false {
        didSet {
            if isPlaying != oldValue {
                syncScreenAwakeState()
            }
        }
    }
    public var isBuffering: Bool = false {
        didSet {
            if isBuffering != oldValue {
                syncScreenAwakeState()
            }
        }
    }
    public var isMuted: Bool = false
    public var dramaSpeedState: DramaPlaybackSpeedState

    public var currentPlaybackRate: Float {
        dramaSpeedState.rate
    }

    @discardableResult
    public func setDramaPlaybackRate(_ rate: Float) -> Float {
        dramaSpeedState.setRate(rate)
    }

    public func resetPlaybackRateForNewDrama(scopeKey: String = "") {
        dramaSpeedState.resetToDefault(scopeKey: scopeKey)
    }

    public var currentResolvedPlayback: ResolvedPlayback?
    public var currentResolvedURL: URL?
    public var currentOriginalStreamURL: String = ""
    public var currentResolvedHeaders: [String: String] = [:]
    public var currentStreamHeaders: [String: String] {
        get { currentResolvedHeaders }
        set { currentResolvedHeaders = newValue }
    }
    public var currentResolutionBadge: String = ""

    public var activeTrackSpec: MediaTrackSpec = MediaTrackSpec()
    public var naturalVideoSize: CGSize = .zero
    public var isStreamLoaded: Bool = false
    struct StreamKey: Equatable {
        let site: CmsSite?
        let lineIndex: Int
        let episodeIndex: Int
        let episodeUrl: String
    }
    var loadedStreamKey: StreamKey?
    public var fallbackEscalator: SilentFallbackEscalator?

    public var audioTracks: [MarcoMediaTrack] = []
    public var subtitleTracks: [MarcoMediaTrack] = []

    // An empty engine snapshot is normal during reload and while UIKit owns
    // external text cues. Keep the user's choice independent of that snapshot.
    enum SubtitleChoice {
        case automatic
        case off
        case embedded(MarcoMediaTrack, IosPlaybackEngineMode)
        case external(ExternalSubtitleTrack, String, [SubtitleCueItem])
    }
    var subtitleChoice: SubtitleChoice = .automatic
    private var subtitleStreamKey: StreamKey?

    func matchingSubtitle(in tracks: [MarcoMediaTrack]) -> MarcoMediaTrack? {
        guard case let .embedded(saved, mode) = subtitleChoice else { return nil }
        // A stream restart can reuse the same numeric ID for a different
        // language. Prefer a semantic match and never cross engines by ID.
        let language = saved.language.lowercased()
        let exact = tracks.filter { $0.title == saved.title && $0.language.lowercased() == language }
        if mode == activeEngineMode, let same = exact.first(where: { $0.id == saved.id }) {
            return same
        }
        if !saved.title.isEmpty, let same = exact.first { return same }
        if !language.isEmpty {
            return tracks.first { $0.language.lowercased() == language }
        }
        return tracks.first { mode == activeEngineMode && $0.id == saved.id && $0.language.isEmpty }
    }

    func prepareSubtitles(for streamKey: StreamKey) {
        if subtitleStreamKey != streamKey {
            subtitleChoice = .automatic
            subtitleStreamKey = streamKey
        }
    }

    public var activeHeaderProxySessionId: String?
    public var activeRangeProxyResourceId: String?
    public var activeOfflineHlsLease: OfflineHlsLease?
    public var embyPlaybackReporter: EmbyPlaybackReporter?

    // Bidirectional route sync state (Stage 2 <-> Fullscreen Cinema Player)
    public var syncedSite: CmsSite?
    public var syncedVideo: CmsVideo?
    public var syncedAggregatedSources: [WorkSourceRef] = []
    public var syncedActiveDepotIdentifier: String = ""

    public private(set) weak var currentHostView: UIView?
    private var stageConstraints: [NSLayoutConstraint] = []
    private var isTornDown: Bool = false
    private let screenAwakeOwnerId = "MarcoSharedPlaybackSession.\(UUID().uuidString)"

    private func syncScreenAwakeState() {
        let shouldKeepAwake = !isTornDown && (isPlaying || isBuffering)
        MarcoScreenAwakeGuard.shared.setAwake(shouldKeepAwake, owner: screenAwakeOwnerId)
    }

    deinit {
        let ownerId = screenAwakeOwnerId
        Task { @MainActor in
            MarcoScreenAwakeGuard.shared.release(owner: ownerId)
        }
    }

    // MARK: - Init

    public init(
        context: CinemaPlayerLaunchContext,
        headerProxy: LocalHeaderProxyServer? = nil,
        rangeProxy: NetdiskRangeProxyServer? = nil
    ) {
        self.currentContext = context
        self.dramaSpeedState = DramaPlaybackSpeedState(
            scopeKey: DramaPlaybackSpeedState.makeScopeKey(
                videoTitle: context.video.title,
                videoId: context.video.id,
                siteKey: context.site?.key
            ),
            rate: DramaPlaybackSpeedState.defaultRate
        )
        self.headerProxy = headerProxy ?? AppStateStore.shared.headerProxy
        self.rangeProxy = rangeProxy ?? AppStateStore.shared.rangeProxy
        self.currentLineIndex = context.initialLineIndex
        self.currentEpisodeIndex = context.initialEpisodeIndex
        self.currentPositionMs = context.startPositionMs
        self.syncedSite = context.site
        self.syncedVideo = context.video
        self.syncedAggregatedSources = context.aggregatedSources
        self.syncedActiveDepotIdentifier = context.activeDepotIdentifier

        mpvMetalView.rangeProxy = self.rangeProxy
        setupStageContainer()
        Self.currentActiveSession = self
    }

    private func setupStageContainer() {
        stageContainerView.translatesAutoresizingMaskIntoConstraints = false
        stageContainerView.backgroundColor = .black
        stageContainerView.clipsToBounds = true

        avLayerView.translatesAutoresizingMaskIntoConstraints = false
        avLayerView.backgroundColor = .black
        let pipDisplayView = mpvPipCoordinator.displayView
        pipDisplayView.translatesAutoresizingMaskIntoConstraints = false
        mpvMetalView.translatesAutoresizingMaskIntoConstraints = false
        mpvMetalView.backgroundColor = .black

        stageContainerView.addSubview(avLayerView)
        stageContainerView.addSubview(pipDisplayView)
        stageContainerView.addSubview(mpvMetalView)

        NSLayoutConstraint.activate([
            avLayerView.topAnchor.constraint(equalTo: stageContainerView.topAnchor),
            avLayerView.leadingAnchor.constraint(equalTo: stageContainerView.leadingAnchor),
            avLayerView.trailingAnchor.constraint(equalTo: stageContainerView.trailingAnchor),
            avLayerView.bottomAnchor.constraint(equalTo: stageContainerView.bottomAnchor),

            pipDisplayView.topAnchor.constraint(equalTo: stageContainerView.topAnchor),
            pipDisplayView.leadingAnchor.constraint(equalTo: stageContainerView.leadingAnchor),
            pipDisplayView.trailingAnchor.constraint(equalTo: stageContainerView.trailingAnchor),
            pipDisplayView.bottomAnchor.constraint(equalTo: stageContainerView.bottomAnchor),

            mpvMetalView.topAnchor.constraint(equalTo: stageContainerView.topAnchor),
            mpvMetalView.leadingAnchor.constraint(equalTo: stageContainerView.leadingAnchor),
            mpvMetalView.trailingAnchor.constraint(equalTo: stageContainerView.trailingAnchor),
            mpvMetalView.bottomAnchor.constraint(equalTo: stageContainerView.bottomAnchor),
        ])

        pipDisplayView.isHidden = true
        mpvMetalView.isHidden = true
        avLayerView.isHidden = false
        avEngine.attach(to: avLayerView)

        mpvMetalView.onPiPFrameOutput = { [weak self] pixelBuffer, isSwPiP, isDv5, onReleaseSource in
            guard let self = self else {
                onReleaseSource()
                return
            }
            self.mpvPipCoordinator.ingestMpvPixelBuffer(
                pixelBuffer,
                isSoftwarePiPFrame: isSwPiP,
                isDolbyVisionProfile5: isDv5,
                onReleaseSource: onReleaseSource
            )
        }
        mpvPipCoordinator.onSessionStateTransition = { [weak self] isActive, phase in
            guard let self = self, self.activeEngineMode == .mpv else { return }
            if isActive || phase == "will_start" {
                if UIApplication.shared.applicationState != .active {
                    self.mpvMetalView.enterSoftwarePiPModeIfNeeded(
                        allowGLContextAccess: UIApplication.shared.applicationState != .background
                    )
                }
            } else if phase == "stopped" || phase == "failed" {
                if UIApplication.shared.applicationState == .background {
                    self.mpvMetalView.pauseForBackgroundPiPDismissal()
                } else {
                    self.mpvMetalView.setMetalOnlyPausedForPiP(false)
                    self.mpvMetalView.requestRender()
                }
            }
        }
        mpvMetalView.shouldContinueInBackgroundForPiP = { [weak self] in
            guard let self = self else { return false }
            return self.activeEngineMode == .mpv && self.mpvPipCoordinator.isPipActiveOrStarting
        }
        mpvMetalView.canAutoEnterBackgroundPiP = { [weak self] in
            guard let self = self else { return false }
            return self.activeEngineMode == .mpv && self.mpvPipCoordinator.canAutoStartInlinePiP
        }
    }

    // MARK: - Stream Identity Matching

    static func makeStreamKey(
        site: CmsSite?,
        lineIndex: Int,
        episodeIndex: Int,
        episodeUrl: String
    ) -> StreamKey {
        StreamKey(site: site, lineIndex: lineIndex, episodeIndex: episodeIndex,
                  episodeUrl: episodeUrl.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    public func matchesLoadedStream(
        site: CmsSite?,
        lineIndex: Int,
        episodeIndex: Int,
        episodeUrl: String
    ) -> Bool {
        guard isStreamLoaded, let loadedStreamKey else { return false }
        let candidate = Self.makeStreamKey(
            site: site,
            lineIndex: lineIndex,
            episodeIndex: episodeIndex,
            episodeUrl: episodeUrl
        )
        return candidate == loadedStreamKey
    }

    // MARK: - Zero-Black-Screen Stage Reparenting

    /// Moves `stageContainerView` into `hostView` inside a disabled-actions `CATransaction`
    /// with edge-to-edge Auto Layout constraints, re-attaching `avEngine` if AVPlayer is active
    /// with zero playback pause and zero stream reload.
    public func attachStage(to hostView: UIView) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        defer { CATransaction.commit() }

        if stageContainerView.superview !== hostView {
            NSLayoutConstraint.deactivate(stageConstraints)
            stageConstraints.removeAll()
            stageContainerView.removeFromSuperview()
            stageContainerView.translatesAutoresizingMaskIntoConstraints = false
            hostView.addSubview(stageContainerView)
            let constraints = [
                stageContainerView.topAnchor.constraint(equalTo: hostView.topAnchor),
                stageContainerView.leadingAnchor.constraint(equalTo: hostView.leadingAnchor),
                stageContainerView.trailingAnchor.constraint(equalTo: hostView.trailingAnchor),
                stageContainerView.bottomAnchor.constraint(equalTo: hostView.bottomAnchor),
            ]
            NSLayoutConstraint.activate(constraints)
            stageConstraints = constraints
        }

        currentHostView = hostView
        configureActiveEngineVisibility(activeEngineMode)

        if activeEngineMode == .avplayer {
            avEngine.attach(to: avLayerView)
        }
        hostView.layoutIfNeeded()
        if activeEngineMode == .mpv {
            mpvMetalView.requestRender()
        }
    }

    // MARK: - Emby / Jellyfin Bidirectional Playback Progress Reporting

    public func configureEmbyReporter(for metadata: EmbyPlaybackSessionMetadata?, startPositionMs: Int64) {
        let previous = embyPlaybackReporter
        let prevPos = currentPositionMs
        if let prev = previous {
            Task.detached(priority: .utility) {
                await prev.reportStop(positionMs: prevPos)
            }
        }
        guard let meta = metadata else {
            embyPlaybackReporter = nil
            return
        }
        let next = EmbyPlaybackReporter(metadata: meta)
        embyPlaybackReporter = next
        let pos = max(0, startPositionMs)
        Task.detached(priority: .utility) {
            await next.reportStart(positionMs: pos, isPaused: false)
        }
    }

    public func reportEmbyProgress(positionMs: Int64, isPaused: Bool, eventName: String = "TimeUpdate", force: Bool = false) {
        guard let reporter = embyPlaybackReporter else { return }
        let pos = max(0, positionMs)
        Task.detached(priority: .utility) {
            await reporter.reportProgress(positionMs: pos, isPaused: isPaused, eventName: eventName, force: force)
        }
    }

    public func stopEmbyReporter(positionMs: Int64? = nil) {
        guard let reporter = embyPlaybackReporter else { return }
        embyPlaybackReporter = nil
        let finalPos = max(0, positionMs ?? currentPositionMs)
        Task.detached(priority: .utility) {
            await reporter.reportStop(positionMs: finalPos)
        }
    }

    // MARK: - Unified Controls

    public func setMuted(_ muted: Bool) {
        isMuted = muted
        avEngine.isMuted = muted
        mpvMetalView.setVolume(muted ? 0.0 : 1.0)
    }

    public func play() {
        if activeEngineMode == .avplayer {
            avEngine.play()
        } else {
            mpvMetalView.play()
        }
        reportEmbyProgress(positionMs: currentPositionMs, isPaused: false, eventName: "Unpause", force: true)
    }

    public func pause() {
        isPlaying = false
        if activeEngineMode == .avplayer {
            avEngine.pause()
        } else {
            mpvMetalView.pause()
        }
        reportEmbyProgress(positionMs: currentPositionMs, isPaused: true, eventName: "Pause", force: true)
    }

    public func togglePlayPause() {
        if isPlaying {
            pause()
        } else {
            play()
        }
    }

    public func configureActiveEngineVisibility(_ mode: IosPlaybackEngineMode) {
        activeEngineMode = mode
        avLayerView.isHidden = (mode != .avplayer)
        mpvMetalView.isHidden = (mode != .mpv)
        mpvPipCoordinator.setActiveEngineMode(mode)
    }

    public func prewarmMpvEngineIfNeeded() {
        guard !isTornDown else { return }
        mpvMetalView.prewarmBridgeIfNeeded()
    }

    @discardableResult
    public func refreshNaturalVideoSize() -> CGSize {
        let candidate: CGSize
        if activeEngineMode == .avplayer {
            candidate = avEngine.currentNaturalVideoSize()
        } else {
            candidate = mpvMetalView.videoSize
        }
        if candidate.width.isFinite, candidate.height.isFinite,
           candidate.width > 1, candidate.height > 1
        {
            naturalVideoSize = candidate
            return candidate
        }
        if activeTrackSpec.width > 0 && activeTrackSpec.height > 0 {
            let specSize = CGSize(
                width: CGFloat(activeTrackSpec.width),
                height: CGFloat(activeTrackSpec.height)
            )
            naturalVideoSize = specSize
            return specSize
        }
        return naturalVideoSize
    }

    // MARK: - Proxy Lease & Full Teardown

    public func revokeActiveProxyLeases() {
        activeOfflineHlsLease?.close()
        activeOfflineHlsLease = nil

        if let sid = activeHeaderProxySessionId {
            headerProxy.revokeSession(sid)
            activeHeaderProxySessionId = nil
        }

        if let rid = activeRangeProxyResourceId {
            activeRangeProxyResourceId = nil
            let proxy = rangeProxy
            Task {
                await proxy.revokeResource(rid)
            }
        }
    }

    public func teardown() {
        guard !isTornDown else { return }
        isTornDown = true

        stopEmbyReporter(positionMs: currentPositionMs)
        avEngine.delegate = nil
        mpvMetalView.delegate = nil
        mpvPipCoordinator.delegate = nil
        mpvPipCoordinator.onSessionStateTransition = nil
        mpvPipCoordinator.stopPictureInPicture()
        mpvPipCoordinator.resetForStop()
        mpvMetalView.onPiPFrameOutput = nil
        mpvMetalView.shouldContinueInBackgroundForPiP = nil
        mpvMetalView.canAutoEnterBackgroundPiP = nil
        avEngine.stop()
        mpvMetalView.stop()
        mpvMetalView.destroy()
        revokeActiveProxyLeases()

        isPlaying = false
        isBuffering = false
        MarcoScreenAwakeGuard.shared.release(owner: screenAwakeOwnerId)
        isStreamLoaded = false
        loadedStreamKey = nil
        subtitleStreamKey = nil
        subtitleChoice = .automatic
        currentResolvedPlayback = nil
        currentResolvedURL = nil
        currentOriginalStreamURL = ""
        currentResolvedHeaders = [:]
        currentResolutionBadge = ""
        fallbackEscalator = nil
        syncedSite = nil
        syncedVideo = nil
        syncedAggregatedSources = []
        syncedActiveDepotIdentifier = ""

        NSLayoutConstraint.deactivate(stageConstraints)
        stageConstraints.removeAll()
        stageContainerView.removeFromSuperview()
        currentHostView = nil

        if Self.currentActiveSession === self {
            Self.currentActiveSession = nil
        }
    }
}
