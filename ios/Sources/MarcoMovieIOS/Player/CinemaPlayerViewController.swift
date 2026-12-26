// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only
// Marco Movie iOS — Dual-Engine Cinema Player View Controller
// Orchestrates AVPlayer (low-power PiP/AirPlay/Now Playing) + libmpv Metal (Anime4K/ASS/HDR/lavfi),
// 120Hz DanmakuMetalLayerView, Apple TV+ / Infuse 8 Liquid Glass HUD, Gesture State Machine,
// 3s Cancellable Skip Intro/Outro, Sleep Timer (30s Warning), DLNA Cast, and Magic Keyboard Shortcuts.

import AVFoundation
import AVKit
import Darwin
import Foundation
import MarcoIOSCore
import MediaPlayer
import UIKit
import UniformTypeIdentifiers

#if canImport(MarcoNativeBridges)
import MarcoNativeBridges
#endif

// MARK: - Presentation Mode Contract

public enum CinemaPresentationMode: String, Sendable {
    case landscapeCinema
    case portraitCinema
}

// MARK: - Public Launch Context Contract

public struct CinemaPlayerLaunchContext {
    public let video: CmsVideo
    public let site: CmsSite?
    public let lines: [CmsLine]
    public let initialLineIndex: Int
    public let initialEpisodeIndex: Int
    public let startPositionMs: Int64
    public let isLive: Bool
    public let isPrivate: Bool
    public let liveChannelName: String?
    public let directStreamURL: String?
    public let directHeaders: [String: String]
    public let demoPreviewMode: Bool
    public let liveFlatChannels: [LiveChannel]
    public let liveChannelIndex: Int
    public let liveEpgUrls: [String]
    public let initialPresentationMode: CinemaPresentationMode
    public var aggregatedSources: [WorkSourceRef]
    public var activeDepotIdentifier: String

    public init(
        video: CmsVideo,
        site: CmsSite? = nil,
        lines: [CmsLine] = [],
        initialLineIndex: Int = 0,
        initialEpisodeIndex: Int = 0,
        startPositionMs: Int64 = 0,
        isLive: Bool = false,
        isPrivate: Bool = false,
        liveChannelName: String? = nil,
        directStreamURL: String? = nil,
        directHeaders: [String: String] = [:],
        demoPreviewMode: Bool = false,
        liveFlatChannels: [LiveChannel] = [],
        liveChannelIndex: Int = 0,
        liveEpgUrls: [String] = [],
        initialPresentationMode: CinemaPresentationMode = .landscapeCinema,
        aggregatedSources: [WorkSourceRef] = [],
        activeDepotIdentifier: String = ""
    ) {
        self.video = video
        self.site = site
        self.lines = lines
        self.initialLineIndex = max(0, initialLineIndex)
        self.initialEpisodeIndex = max(0, initialEpisodeIndex)
        self.startPositionMs = max(0, startPositionMs)
        self.isLive = isLive
        self.isPrivate = isPrivate
        self.liveChannelName = liveChannelName
        self.directStreamURL = directStreamURL
        self.directHeaders = directHeaders
        self.demoPreviewMode = demoPreviewMode
        self.liveFlatChannels = liveFlatChannels
        self.liveChannelIndex = max(0, liveChannelIndex)
        self.liveEpgUrls = liveEpgUrls
        self.initialPresentationMode = initialPresentationMode
        self.aggregatedSources = aggregatedSources
        self.activeDepotIdentifier = activeDepotIdentifier
    }
}

// MARK: - Sleep Timer Mode

private enum CinemaSleepTimerMode: Equatable {
    case off
    case countdown(remainingSeconds: Int)
    case endOfEpisode

    var isActive: Bool {
        if case .off = self { return false }
        return true
    }
}

// MARK: - Cinema Player View Controller

public final class CinemaPlayerViewController: UIViewController,
    MarcoAvPlayerEngineDelegate,
    MarcoMpvMetalViewDelegate,
    MarcoMpvPiPCoordinatorDelegate,
    UIGestureRecognizerDelegate,
    UIPopoverPresentationControllerDelegate,
    UIDocumentPickerDelegate
{
    // MARK: Dependencies & Context

    private var context: CinemaPlayerLaunchContext
    private let cmsClient: CmsClient
    private let storage: IOSStorageManager
    private let danmuService: DanmuService
    private let castService: CastService
    private let onPlaybackStateChanged: ((Int, Int, Int64, Int64) -> Void)?
    private let onReturnToMiniDetail: ((MarcoSharedPlaybackSession) -> Void)?

    private let playbackSession: MarcoSharedPlaybackSession
    private let receivedExternalSharedSession: Bool
    private var shouldPreserveSharedSessionOnDismiss = false

    public private(set) var presentationMode: CinemaPresentationMode

    private var lines: [CmsLine]
    private var currentLineIndex: Int
    private var currentEpisodeIndex: Int
    private var liveFlatChannels: [LiveChannel]
    private var currentLiveChannelIndex: Int
    private var liveEpgUrls: [String]
    private var currentLiveChannelName: String?
    private var currentLiveEpgSchedule: EpgChannelSchedule?
    private var liveEpgTask: Task<Void, Never>?
    private var liveEpgTimer: Timer?

    // MARK: Shared Dual Engines & Proxies

    private var avLayerView: MarcoAvPlayerLayerView { playbackSession.avLayerView }
    private var avEngine: MarcoAvPlayerEngine { playbackSession.avEngine }
    private var mpvMetalView: MarcoMpvMetalView { playbackSession.mpvMetalView }
    private var mpvPipCoordinator: MarcoMpvPiPCoordinator { playbackSession.mpvPipCoordinator }
    private var headerProxy: LocalHeaderProxyServer { playbackSession.headerProxy }
    private var rangeProxy: NetdiskRangeProxyServer { playbackSession.rangeProxy }

    private var activeOfflineHlsLease: OfflineHlsLease? {
        get { playbackSession.activeOfflineHlsLease }
        set { playbackSession.activeOfflineHlsLease = newValue }
    }
    private var activeHeaderProxySessionId: String? {
        get { playbackSession.activeHeaderProxySessionId }
        set { playbackSession.activeHeaderProxySessionId = newValue }
    }
    private var activeRangeProxyResourceId: String? {
        get { playbackSession.activeRangeProxyResourceId }
        set { playbackSession.activeRangeProxyResourceId = newValue }
    }
    private var activeDecoderTier: IosDecoderTier {
        get { playbackSession.activeDecoderTier }
        set { playbackSession.activeDecoderTier = newValue }
    }
    private var fallbackEscalator: SilentFallbackEscalator? {
        get { playbackSession.fallbackEscalator }
        set { playbackSession.fallbackEscalator = newValue }
    }

    private let danmakuView = DanmakuMetalLayerView()
    private var danmakuConstraints: [NSLayoutConstraint] = []
    private var danmakuTopConstraint: NSLayoutConstraint?
    private var subtitleConstraints: [NSLayoutConstraint] = []
    private let demoBackdropView = CinemaDemoBackdropView()

    private var activeEngineMode: IosPlaybackEngineMode = .avplayer
    private var activeAdaptivePlan: AdaptivePlaybackPlan?
    private var currentTrackSpec: MediaTrackSpec = MediaTrackSpec()
    private var currentResolvedURL: URL?
    private var currentOriginalStreamURL: String = ""
    private var currentResolvedHeaders: [String: String] = [:]
    private var currentResolvedDanmakuUrls: [String] = []
    private var currentResolutionBadge: String = ""
    private var hasSniffedFallbackForCurrentLoad = false
    private var hasRetriedNetdiskTranscodeForCurrentLoad = false
    private var hasSeenUnknownFormatForCurrentLoad = false
    private var lastProxyUpstreamFailureForCurrentLoad: String?
    private var isEscalatingSilently = false

    // MARK: Playback & Settings State

    private var isPlaying = false {
        didSet {
            if isPlaying != oldValue {
                syncPlayerScreenAwakeGuard()
            }
        }
    }
    private var isBuffering = false {
        didSet {
            if isBuffering != oldValue {
                syncPlayerScreenAwakeGuard()
            }
        }
    }
    private var isViewCurrentlyVisible = false
    private let screenAwakeOwnerId = "CinemaPlayerViewController.\(UUID().uuidString)"
    private var isScrubbing = false
    private var scrubStartPositionMs: Int64 = 0
    private var currentPositionMs: Int64 = 0
    private var currentDurationMs: Int64 = 0
    private var currentBufferedMs: Int64 = 0
    private var currentRate: Float = 1.0
    private var aspectMode: MarcoVideoAspectMode = .fit
    private var anime4kEnabled = false
    private var vocalLoudness: VocalLoudnessPreset = .off
    private var hdrToneMapping: IosHdrToneMappingMode = .auto
    private var experimentalHdr10NativeEdr = false
    private var showRemainingTime = false
    private var alwaysShowClock = true
    private var lastAlwaysClockProgressKey: String = ""
    private var lastAlwaysClockWallTimeText: String = ""
    private var lastAlwaysClockTotalText: String = ""
    private var cachedAlwaysClockTotalSuffixAttr: NSAttributedString?
    private var lastAlwaysClockLayoutShapeKey: String = ""
    private var cachedAlwaysClockOverlaySize: CGSize = .zero
    private var alwaysClockLiveAttributes: [NSAttributedString.Key: Any] = [:]
    private var alwaysClockElapsedAttributes: [NSAttributedString.Key: Any] = [:]
    private var alwaysClockTotalAttributes: [NSAttributedString.Key: Any] = [:]
    private var alwaysClockSoloElapsedAttributes: [NSAttributedString.Key: Any] = [:]
    private var danmuSettings = DanmuSettings()
    private var cachedFongmiDanmuCandidates: [DanmuFongmiCandidate] = []
    private var activeFongmiCandidateUrl: String?
    private var audioTracks: [MarcoMediaTrack] = []
    private var subtitleTracks: [MarcoMediaTrack] = []
    private var availableExternalSubtitles: [ExternalSubtitleTrack] = []
    private var locallyImportedExternalSubtitles: [ExternalSubtitleTrack] = []
    private var parsedExternalCuesByKey: [String: [SubtitleCueItem]] = [:]
    private var rawExternalTextByKey: [String: String] = [:]
    private var localUtf8FileUrlByKey: [String: URL] = [:]
    private var activeExternalSubtitleKey: String?
    private var activeMpvSubText: String = ""
    private var isSubtitleVisible = true
    private var pendingEmbeddedRestore = false
    private var pendingExternalKey: String?
    private var lastSelectedSubtitleTrackId: String?
    private lazy var aiSubtitleRefiner = AiSubtitleRefinementService(aiService: AppStateStore.shared.aiService)
    private lazy var realtimeSubtitleTranslator: RealtimeAiSubtitleTranslator = {
        let translator = RealtimeAiSubtitleTranslator(aiService: AppStateStore.shared.aiService)
        translator.onTranscriptUpdated = { [weak self] entries, totalCount in
            Task { @MainActor [weak self] in
                guard let self = self, !self.isDismissing else { return }
                self.floatingAiWindowView.updateTranscript(entries, totalTranslatedCount: totalCount)
            }
        }
        return translator
    }()
    private var floatingAiWindowStatusHint: String = ""
    private var lastPlaybackErrorSummary: String = ""
    private var lastFloatingAiTelemetrySyncAt: CFTimeInterval = 0
    private var curatedSwitchTask: Task<Void, Never>?
    private var originalExternalSubtitleRaw: String = ""
    private var originalSubtitleCues: [SubtitleCueItem] = [] {
        didSet { invalidateSubtitleCueRenderCache() }
    }
    private var aiRefinedSubtitleCues: [SubtitleCueItem] = [] {
        didSet { invalidateSubtitleCueRenderCache() }
    }
    private var activeSubtitleReport: SubtitleCompletenessReport?
    private var isUsingAiRefinedSubtitle: Bool = false {
        didSet {
            if isUsingAiRefinedSubtitle != oldValue {
                invalidateSubtitleCueRenderCache()
            }
        }
    }
    private var isAiSubtitleOverwritingIncomplete: Bool = false
    private var isRefiningSubtitles: Bool = false
    private var aiSubtitleDisplayStyle: AiSubtitleDisplayStyle = .bilingualZhTop {
        didSet {
            if aiSubtitleDisplayStyle != oldValue {
                invalidateSubtitleCueRenderCache()
            }
        }
    }
    private var recentLiveSubtitleLines: [String] = []
    private var activeLiveCueRawKey: String = ""
    private var lastRenderedSubtitleText: String?
    private var cachedSubtitleSourceTag: Int = 0
    private var cachedSubtitleCueIndex: Int = -1
    private var cachedSubtitleCueStartMs: Int64 = -1
    private var cachedSubtitleCueEndMs: Int64 = -1
    private var cachedSubtitleCueIsEmptyGap: Bool = false
    private var cachedSubtitleRenderedText: String?
    private var clearLogoSubtitleLayoutRefreshScheduled: Bool = false
    private var hasSuppressedAvNativeSubtitles: Bool = false
    private var lastAvNativeAllowNonText: Bool = false
    private var lastScrubberElapsedText: String = ""
    private var lastScrubberRemainingText: String = ""
    private var lastScrubberProgress: Float = -1
    private var lastScrubberBufferedProgress: Float = -1
    private var hudVisibilityAnimationGeneration: Int = 0
    private var consecutiveLiveAiSubtitleErrors: Int = 0
    private var lastLiveAiSubtitleErrorToastAt: CFTimeInterval = 0
    private var externalSubtitleFetchTask: Task<Void, Never>?
    private var aiSubtitleTask: Task<Void, Never>?
    private var aiDanmuHuntTask: Task<Void, Never>?
    private var aiSubtitleHuntTask: Task<Void, Never>?
    private var liveCueRefineTask: Task<Void, Never>?
    private var activeAiRefinedSrtTempUrl: URL?
    private var posterImageToken: PosterImageLoadToken?
    private var loadedPosterImage: UIImage?
    private var playerClearLogoPosition: PlayerClearLogoPosition = .topLeft
    private var playerClearLogoVisibilityMode: PlayerClearLogoVisibilityMode = .fadeWithHud
    private var playerClearLogoScale: Double = 1.0
    private var playerClearLogoOffsetX: Double = 0.0
    private var playerClearLogoOffsetY: Double = 0.0
    private var resolvedPlayerClearLogoImage: UIImage?
    private var playerClearLogoFetchTask: Task<Void, Never>?
    private var clearLogoAutoFadeWorkItem: DispatchWorkItem?
    private var isClearLogoTemporarilyFadedOut: Bool = false

    private var resolveTask: Task<Void, Never>?
    private var danmuTask: Task<Void, Never>?
    private var danmuLoadGeneration: UInt64 = 0

    @discardableResult
    private func invalidateInFlightDanmuTasks() -> UInt64 {
        danmuLoadGeneration &+= 1
        danmuTask?.cancel()
        danmuTask = nil
        aiDanmuHuntTask?.cancel()
        aiDanmuHuntTask = nil
        return danmuLoadGeneration
    }
    private var lastHistoryPersistTime: CFTimeInterval = 0
    private var isDismissing = false
    private var isReturningToMiniPortrait = false
    private var pendingPortraitReturnCompletion: (() -> Void)?
    private var pendingPortraitReturnFallbackWorkItem: DispatchWorkItem?
    private var thermalPowerObservers: [NSObjectProtocol] = []
    private var preResignPlayingSnapshot: Bool?
    private var preResignPositionSnapshotMs: Int64 = 0
    private var isAppCurrentlyInBackground: Bool = false
    private var foregroundRecoveryGraceUntil: CFTimeInterval = 0
    private var backgroundAutoReconnectAttempts: Int = 0
    private var lastAutoRecoveryStartedAt: CFTimeInterval = 0
    private var wasPlayingBeforeBackground: Bool = false
    private var backgroundEnteredPositionMs: Int64 = 0
    private var needsFreshReopenOnNextPlay: Bool = false
    private var hasAttemptedFastDirectReopenAfterBackground: Bool = false
    private var foregroundStallWatchdogWorkItem: DispatchWorkItem?
    private var postFirstFrameDeferredWorkItem: DispatchWorkItem?
    private var hasTriggeredFirstFrameDeferredLoads: Bool = false
    private var pendingDeferredDanmakuLoad: Bool = false
    private var lastFetchedExternalSubtitleSignature: String = ""

    // Demo preview simulation
    private var demoTimer: Timer?
    private var demoSimulatedPosMs: Int64 = 504_000 // 08:24
    private let demoSimulatedDurationMs: Int64 = 2_520_000 // 42:00

    // MARK: HUD, Gesture & Overlay State

    private var isHudVisible = true
    private var isScreenLocked = false
    private var isClearLogoAdjustPanelVisible = false
    private var isSubtitleAdjustPanelVisible = false
    private var isSpeedAdjustPanelVisible = false
    private var inlineAdjustPanelGeneration: Int = 0
    private var isAnyInlineAdjustPanelVisible: Bool {
        isClearLogoAdjustPanelVisible || isSubtitleAdjustPanelVisible || isSpeedAdjustPanelVisible
    }
    private var subtitleFontSize: Double = PlaybackPreferences.subtitleDefaultFontSize
    private var subtitleBottomOffsetPt: Double = 0.0
    private var lastAppliedSubtitleStyleKey: String = ""
    private var hudAutoHideWorkItem: DispatchWorkItem?
    private var activePresentedMenuCount: Int = 0
    private var isHudAutoHideSuspended: Bool {
        presentedViewController != nil || activePresentedMenuCount > 0 || isAnyInlineAdjustPanelVisible
    }
    private var hasBoundStaticLazyMenus: Bool = false

    private struct LegacyMenuCategory: OptionSet {
        let rawValue: Int
        static let cast = LegacyMenuCategory(rawValue: 1 << 0)
        static let decoderTier = LegacyMenuCategory(rawValue: 1 << 1)
        static let speed = LegacyMenuCategory(rawValue: 1 << 2)
        static let lines = LegacyMenuCategory(rawValue: 1 << 3)
        static let danmuSubtitle = LegacyMenuCategory(rawValue: 1 << 4)
        static let aspect = LegacyMenuCategory(rawValue: 1 << 5)
        static let audio = LegacyMenuCategory(rawValue: 1 << 6)
        static let skip = LegacyMenuCategory(rawValue: 1 << 7)
        static let loudness = LegacyMenuCategory(rawValue: 1 << 8)
        static let sleep = LegacyMenuCategory(rawValue: 1 << 9)
        static let more = LegacyMenuCategory(rawValue: 1 << 10)
        static let aiFloating = LegacyMenuCategory(rawValue: 1 << 11)
        static let all: LegacyMenuCategory = [
            .cast, .decoderTier, .speed, .lines, .danmuSubtitle,
            .aspect, .audio, .skip, .loudness, .sleep, .more, .aiFloating,
        ]
    }
    private var pendingLegacyMenuCategories: LegacyMenuCategory = []
    private var legacyMenuRebuildScheduled: Bool = false
    private var toastHideWorkItem: DispatchWorkItem?
    public private(set) var preferredOrientationMask: UIInterfaceOrientationMask = .landscape

    private enum PanGestureAxis {
        case undecided
        case horizontalSeek
        case verticalBrightness
        case verticalVolume
    }

    private var panAxis: PanGestureAxis = .undecided
    private var panStartPositionMs: Int64 = 0
    private var panTargetPositionMs: Int64 = 0
    private var panStartBrightness: CGFloat = 0.5
    private var panStartVolume: Float = 0.5
    private var rateBeforeLongPress: Float?
    private var longPressOriginPoint: CGPoint = .zero
    private var longPressActiveRate: Float = Float(PlayerSpeedGestureMath.defaultLongPressBoostSpeed)
    private var longPressLockArmed: Bool = false
    private var longPressLastNotch: Double?
    private var longPressDismissWorkItem: DispatchWorkItem?
    private var speedSliderLastNotch: Double?

    // Skip Intro / Outro State
    private var privateMemorySkipRecord: VideoSkipRecord?
    private var introHandledForEpisode = false
    private var outroHandledForEpisode = false
    private var skipCountdownTimer: Timer?
    private var skipCountdownRemainingSec = 0
    private var skipBannerKind: SkipBannerKind?

    private enum SkipBannerKind {
        case intro(targetMs: Int64)
        case outro
    }

    // Sleep Timer State
    private var sleepTimerMode: CinemaSleepTimerMode = .off
    private var sleepTickTimer: Timer?
    private var clockUpdateTimer: Timer?

    // MARK: UI Hierarchy

    private let portraitAmbientGlowView = AmbientGlowView()
    private let stageContainer = UIView()
    private let videoSurfaceHostView = UIView()
    private var stageTopConstraint: NSLayoutConstraint?
    private var stageHeightConstraint: NSLayoutConstraint?
    private let portraitSubtitleDanmakuDeck = UIView()
    private var portraitDeckConstraints: [NSLayoutConstraint] = []
    private let portraitToLandscapeButton = CinemaHudPillButton(
        title: "横屏全屏",
        symbolName: "arrow.up.left.and.arrow.down.right",
        isEmbeddedInGlassSurface: false
    )
    private var portraitBelowStageButtonConstraints: [NSLayoutConstraint] = []
    private var portraitOverlayButtonConstraints: [NSLayoutConstraint] = []
    private var lastAppliedPortraitStageSignature: String = ""
    private var isUsingPortraitHorizontalDeck = false
    private var pendingPortraitOrientationRequestUntil: CFTimeInterval = 0
    private var activePostureSnapshot: MarcoPostureSnapshot?
    private var lastLayoutBoundsSize: CGSize = .zero
    private var lastLayoutSafeAreaInsets: UIEdgeInsets = .zero
    private var lastSubtitleFrameForClearLogo: CGRect = .zero
    private var lastAlwaysClockFrameForClearLogo: CGRect = .zero
    public private(set) var viewDidLayoutCountForTesting: Int = 0

    private let gestureOverlayView = UIView()
    private let clearLogoOverlayImageView = UIImageView()
    private let subtitleBackdropView = UIView()
    private let subtitleLabel = MarcoOutlinedSubtitleLabel()
    private var subtitleBottomConstraint: NSLayoutConstraint?

    private let topScrimLayer = CAGradientLayer()
    private let bottomScrimLayer = CAGradientLayer()

    private let hudContainerView = CinemaHudPassthroughView()
    private let topHudContainer = UIView()
    private var topHudTopConstraint: NSLayoutConstraint?
    private var topHudLeadingConstraint: NSLayoutConstraint?
    private var topHudTrailingConstraint: NSLayoutConstraint?
    private var topHudPhysicalTopConstraint: NSLayoutConstraint?
    private var topHudPhysicalLeadingConstraint: NSLayoutConstraint?
    private var topHudPhysicalTrailingConstraint: NSLayoutConstraint?
    private var specBadgeTopConstraint: NSLayoutConstraint?
    private var topTitleBookMaxTrailingConstraint: NSLayoutConstraint?
    private var specBadgeBookMaxTrailingConstraint: NSLayoutConstraint?
    private var backInTopRowLeadingConstraint: NSLayoutConstraint?
    private var backInTopRowCenterYConstraint: NSLayoutConstraint?
    private var backDetachedLeadingConstraint: NSLayoutConstraint?
    private var backDetachedCenterYConstraint: NSLayoutConstraint?
    private var backWidthConstraint: NSLayoutConstraint?
    private var backHeightConstraint: NSLayoutConstraint?
    private var topTitleAttachedLeadingConstraint: NSLayoutConstraint?
    private var topTitleDetachedLeadingConstraint: NSLayoutConstraint?
    private var topTitleTrailingToCapsuleConstraint: NSLayoutConstraint?
    private var topTitleTrailingToRowConstraint: NSLayoutConstraint?
    private var topRightHorizontalConstraints: [NSLayoutConstraint] = []
    private var topRightVerticalConstraints: [NSLayoutConstraint] = []
    private var topRightVerticalCenterXConstraint: NSLayoutConstraint?
    private var topRightVerticalTopConstraint: NSLayoutConstraint?
    private var topRightVerticalWidthConstraint: NSLayoutConstraint?
    private var centerTransportDefaultCenterYConstraint: NSLayoutConstraint?
    private var centerTransportTabletopCenterYConstraint: NSLayoutConstraint?
    private var lockSafeLeadingConstraint: NSLayoutConstraint?
    private var lockPhysicalLeadingConstraint: NSLayoutConstraint?
    private var lockDefaultCenterYConstraint: NSLayoutConstraint?
    private var lockTabletopCenterYConstraint: NSLayoutConstraint?
    private var lockSymmetricPairCenterYConstraint: NSLayoutConstraint?
    private var aiSafeTrailingConstraint: NSLayoutConstraint?
    private var aiPhysicalTrailingConstraint: NSLayoutConstraint?
    private var aiRightVerticalAxisCenterXConstraint: NSLayoutConstraint?
    private var aiDefaultCenterYToLockConstraint: NSLayoutConstraint?
    private var aiBelowRightVerticalCapsuleTopConstraint: NSLayoutConstraint?
    private var mergedTopRightTrailingConstraint: NSLayoutConstraint?
    private var mergedTopRightCenterYConstraint: NSLayoutConstraint?
    private var activeDuoHudMode: DuoPostureLayoutMath.DuoPlayerHudLayoutMode = .standard
    private var gestureHudDefaultCenterYConstraint: NSLayoutConstraint?
    private var gestureHudTabletopCenterYConstraint: NSLayoutConstraint?
    private let bottomBarSurface: UIView = {
        let v = UIView()
        v.backgroundColor = .clear
        v.isOpaque = false
        return v
    }()
    private var bottomBarLeadingConstraint: NSLayoutConstraint?
    private var bottomBarTrailingConstraint: NSLayoutConstraint?
    private var bottomBarBottomConstraint: NSLayoutConstraint?
    private var bottomBarPhysicalLeadingConstraint: NSLayoutConstraint?
    private var bottomBarPhysicalTrailingConstraint: NSLayoutConstraint?
    private var bottomBarPhysicalBottomConstraint: NSLayoutConstraint?
    private var bottomBarTabletopMinTopConstraint: NSLayoutConstraint?

    // ClearLogo Live Fine-Tuning Floating Panel (Req #2: size slider + manual X/Y offset fine-tuning)
    private let clearLogoAdjustPanel = MarcoGlassSurfaceView(style: .chrome, cornerRadius: 20, isInteractive: true)
    private let clearLogoScaleSlider = UISlider()
    private let clearLogoScaleValueLabel = UILabel()
    private let clearLogoOffsetXSlider = UISlider()
    private let clearLogoOffsetXValueLabel = UILabel()
    private let clearLogoOffsetYSlider = UISlider()
    private let clearLogoOffsetYValueLabel = UILabel()

    // Subtitle Pure-Text Live Fine-Tuning Floating Panel (font size + vertical position)
    private let subtitleAdjustPanel = MarcoGlassSurfaceView(style: .chrome, cornerRadius: 20, isInteractive: true)
    private let subtitleFontSizeSlider = UISlider()
    private let subtitleFontSizeValueLabel = UILabel()
    private let subtitlePositionSlider = UISlider()
    private let subtitlePositionValueLabel = UILabel()

    // Continuous 0.5x–5.0x Playback Speed Slider Track Panel
    private let speedAdjustPanel = MarcoGlassSurfaceView(style: .chrome, cornerRadius: 20, isInteractive: true)
    private let speedAdjustSlider = UISlider()
    private let speedAdjustValueLabel = UILabel()
    private let speedAdjustResetButton = UIButton(type: .system)

    // Duo Tabletop Inline Compact Cascading Route & Episode Selector Deck (strictly inside bottomDeckPaneRect)
    private let duoTabletopDeckAccessoryBar = MarcoGlassSurfaceView(style: .chrome, cornerRadius: 18, isInteractive: true)
    private let tabletopDeckScrollView = CinemaHudActionScrollView()
    private let tabletopDeckStackView = UIStackView()
    private let tabletopBackButton = UIButton(type: .system)
    private let tabletopRouteButton = UIButton(type: .system)
    private let tabletopPrevEpisodeButton = UIButton(type: .system)
    private let tabletopEpisodesSheetButton = UIButton(type: .system)
    private let tabletopEpisodeChipsStack = UIStackView()
    private let tabletopNextEpisodeButton = UIButton(type: .system)
    private var tabletopDeckTopConstraint: NSLayoutConstraint?
    private var tabletopDeckLeadingConstraint: NSLayoutConstraint?
    private var tabletopDeckTrailingConstraint: NSLayoutConstraint?

    // Top bar floating borderless 2-row layout
    private let topPrimaryRow = UIView()
    private let backButtonGlass = MarcoGlassSurfaceView(style: .capsule, cornerRadius: 20, isInteractive: true)
    private let closeButton = CinemaHudButton(symbolName: "chevron.backward", pointSize: 16, diameter: 40)
    private let topTitleRowStack = UIStackView()
    private let liveStationBadgeView = LiveStationBadgeView(cornerRadius: 7)
    private let titleLabel = UILabel()

    // Top-right Liquid Glass Capsule — STRICTLY 3 buttons (Download / Favorite / Unified Cast)
    private let topRightGlassCapsule = MarcoGlassSurfaceView(style: .capsule, cornerRadius: 20, isInteractive: true)
    private let topRightControlsStack = UIStackView()
    private let topDownloadButton = CinemaHudButton(symbolName: "arrow.down.circle", pointSize: 15, diameter: 34)
    private let topFavoriteButton = CinemaHudButton(symbolName: "heart", pointSize: 15, diameter: 34)
    private let topCastButton = CinemaHudButton(symbolName: "tv.and.hifispeaker.fill", pointSize: 15, diameter: 34)
    // Req #5: Folded outer landscape top-left camera merged right-edge More button (fuses Download / Favorite / Cast)
    private let mergedTopRightMoreButton = CinemaHudButton(symbolName: "ellipsis", pointSize: 16, diameter: 44)

    // Row 2: Borderless Monochrome Studio Decoded Spec Badge Bar (Android `mono_160` parity)
    private let specBadgeScrollView = CinemaHudActionScrollView()
    private let specBadgeStackView = UIStackView()
    private let livePulseBadgeView = CinemaLivePulseBadgeView()
    private let resolutionBadgePill = CinemaSpecBadgePill()
    private let dolbyBadgePill = CinemaSpecBadgePill()
    private let audioSpecBadgePill = CinemaSpecBadgePill()
    private let audioChannelsBadgePill = CinemaSpecBadgePill()
    private let codecSpecBadgePill = CinemaSpecBadgePill()
    private let sourceSpecBadgePill = CinemaSpecBadgePill()
    private let containerSpecBadgePill = CinemaSpecBadgePill()
    private let fpsSpecBadgePill = CinemaSpecBadgePill()
    private let strategyBadgeButton = CinemaStrategyBadgeButton()
    private let liveEpgInlinePill = CinemaSpecBadgePill()

    private var lastCompactHudLayout: Bool?

    // Center transport controls
    private let centerTransportStack = UIStackView()
    private let skipBackwardButton = CinemaHudButton(symbolName: "gobackward.15", pointSize: 19, diameter: 42)
    private let centerPlayPauseButton = CinemaCenterPlayButton()
    private let skipForwardButton = CinemaHudButton(symbolName: "goforward.15", pointSize: 19, diameter: 42)
    private let lockToggleButton = CinemaHudButton(symbolName: "lock.open", pointSize: 16, diameter: 44)
    private let aiFloatingButton = CinemaHudButton(symbolName: "sparkles", pointSize: 16, diameter: 44)
    private enum PendingAiQuickAction: Equatable {
        case startSubtitleRefinement(AiSubtitleRefinementMode)
        case huntAndMountDanmu
        case huntAndRefineSubtitle
        case openCompanionPanel
        case openFloatingAiWindow(CinemaFloatingAiWindowView.Tab, Bool)
        case openLabSettings
        case openAiConfigSubpage
        case openAiFeaturesSubpage
        case openAiSourceWorkshop

        var isLabNavigationAction: Bool {
            switch self {
            case .openLabSettings, .openAiConfigSubpage, .openAiFeaturesSubpage, .openAiSourceWorkshop:
                return true
            case .startSubtitleRefinement, .huntAndMountDanmu, .huntAndRefineSubtitle, .openCompanionPanel, .openFloatingAiWindow:
                return false
            }
        }
    }
    private var pendingAiQuickAction: PendingAiQuickAction?
    private let bufferingContainer = MarcoGlassSurfaceView(style: .capsule, cornerRadius: 20)
    private let bufferingIndicator = UIActivityIndicatorView(style: .medium)
    private let bufferingLabel = UILabel()

    // Bottom bar controls (Precision VOD scrubber + Live EPG deck)
    private let scrubberContainer = UIView()
    private let elapsedTimeLabel = UILabel()
    private let remainingTimeLabel = UILabel()
    private let bufferedProgressView = UIProgressView(progressViewStyle: .default)
    private let scrubberBaseTrackView = UIView()
    private let scrubberBufferedFillView = UIView()
    private let scrubberPlayedFillView = UIView()
    private var scrubberTrackHeightConstraint: NSLayoutConstraint?
    private var scrubberBufferedWidthConstraint: NSLayoutConstraint?
    private var scrubberPlayedWidthConstraint: NSLayoutConstraint?
    private let progressSlider = UISlider()
    private let scrubThumbHaloView = UIView()
    private var scrubThumbHaloCenterXConstraint: NSLayoutConstraint?
    private let scrubPreviewBubble = MarcoGlassSurfaceView(style: .capsule, cornerRadius: 14)
    private let scrubPreviewLabel = UILabel()
    private var scrubPreviewCenterXConstraint: NSLayoutConstraint?

    private let liveEpgDeckView = UIView()
    private let liveEpgTitleLabel = UILabel()
    private let liveEpgTimeLabel = UILabel()
    private let epgProgressBar = UIProgressView(progressViewStyle: .default)

    private let bottomActionsScroll = CinemaHudActionScrollView()
    private var lastBottomActionsScrollBoundsWidth: CGFloat = 0
    private let bottomActionsStack = UIStackView()
    private let bottomPlayPauseButton = CinemaHudButton(symbolName: "play.fill", pointSize: 13, diameter: 34)
    private let nextEpisodeButton = CinemaHudPillButton(title: "下一集", symbolName: "forward.end.fill")

    // Dynamic 14-item VOD toolbar buttons keyed by descriptor ID
    private var vodToolbarButtonsById: [String: CinemaHudPillButton] = [:]
    private var renderedVodToolbarItemIds: [String] = []

    // Live TV specific action controls
    private let linesButton = CinemaHudPillButton(title: "线路", symbolName: "square.3.stack.3d")
    private let prevChannelButton = CinemaHudPillButton(title: "上一台", symbolName: "backward.end.fill")
    private let nextChannelButton = CinemaHudPillButton(title: "下一台", symbolName: "forward.end.fill")
    private let channelListButton = CinemaHudPillButton(title: "频道列表", symbolName: "list.bullet")
    private let liveEpgSheetButton = CinemaHudPillButton(title: "节目单", symbolName: "calendar")
    private let liveAspectButton = CinemaHudPillButton(title: "适应屏幕", symbolName: "slider.horizontal.3")
    private let orientationButton = CinemaHudButton(symbolName: "rotate.right", pointSize: 14, diameter: 34)

    // Floating Pills & Banners
    private let gestureHudSurface = MarcoGlassSurfaceView(style: .capsule, cornerRadius: 20)
    private let gestureHudIconView = UIImageView()
    private let gestureHudLabel = UILabel()
    private let gestureHudBarTrack = UIView()
    private let gestureHudBarFill = UIView()
    private var gestureHudBarFillWidthConstraint: NSLayoutConstraint?

    private let longPressPill = MarcoGlassSurfaceView(style: .chrome, cornerRadius: 20)
    private let longPressChevronViews: [UIImageView] = (0..<3).map { _ in UIImageView() }
    private let longPressLockBadge = UIView()
    private let longPressLockIconView = UIImageView()
    private let longPressLabel = UILabel()
    private let longPressGaugeTrack = UIView()
    private let longPressGaugeFill = UIView()
    private var longPressGaugeFillWidthConstraint: NSLayoutConstraint?
    private let longPressHintLabel = UILabel()

    private let toastPill = MarcoGlassSurfaceView(style: .capsule, cornerRadius: 18)
    private let toastLabel = UILabel()

    // TV-style frameless top-right playback progress + vertical divider + current clock overlay
    // Laid out purely with manual frames (no AutoLayout constraints) so per-second timecode updates
    // never invalidate CinemaPlayerViewController.view's layout engine or trigger viewDidLayoutSubviews().
    private let alwaysClockSurface = UIView()
    private let alwaysLiveDotView = UIView()
    private let alwaysProgressLabel = UILabel()
    private let alwaysClockDivider = UIView()
    private let alwaysClockLabel = UILabel()

    private let skipBannerSurface = MarcoGlassSurfaceView(style: .chrome, cornerRadius: 18, isInteractive: true)
    private let skipBannerLabel = UILabel()
    private let skipNowButton = UIButton(type: .system)
    private let skipCancelButton = UIButton(type: .system)

    private let sleepBannerSurface = MarcoGlassSurfaceView(style: .chrome, cornerRadius: 18, isInteractive: true)
    private let sleepBannerLabel = UILabel()
    private let sleepExtendButton = UIButton(type: .system)
    private let sleepCancelButton = UIButton(type: .system)

    private let errorOverlaySurface = MarcoGlassSurfaceView(style: .chrome, cornerRadius: 20, isInteractive: true)
    private let errorTitleLabel = UILabel()
    private let errorDetailLabel = UILabel()
    private let errorAuthActionButton = MarcoPrimaryButton(title: "扫码 / 授权登录", symbolName: "qrcode.viewfinder", appearance: .heroWhite)
    private let errorRetryButton = MarcoPrimaryButton(title: "重试播放", symbolName: "arrow.clockwise", appearance: .heroWhite)
    private let errorSwitchLineButton = MarcoSecondaryGlassButton(title: "切换线路", symbolName: "square.3.stack.3d", tone: .onDarkBackdrop)
    private let errorAiDiagnoseButton = MarcoSecondaryGlassButton(title: "AI 排障修复", symbolName: "sparkles", tone: .onDarkBackdrop)
    private let errorOpenModulesButton = MarcoSecondaryGlassButton(title: "模块适配中心", symbolName: "puzzlepiece.extension.fill", tone: .onDarkBackdrop)
    private var errorOverlayCenterXConstraint: NSLayoutConstraint?
    private var errorOverlayCenterYConstraint: NSLayoutConstraint?
    private var errorOverlayMaxWidthConstraint: NSLayoutConstraint?
    private var pendingNetdiskAuthIssue: (driveKey: String, isExpired: Bool, message: String)?
    private var pendingNetdiskAuthPriorCredential: String = ""
    private lazy var floatingAiWindowView: CinemaFloatingAiWindowView = makeFloatingAiWindowView()

    // MARK: - Testing / QA Inspection Hooks

    public var isFloatingAiWindowVisibleForTesting: Bool {
        !floatingAiWindowView.isHidden
    }

    public var floatingAiWindowModeForTesting: String {
        floatingAiWindowView.displayMode.rawValue
    }

    public var floatingAiWindowCardFrameForTesting: CGRect {
        floatingAiWindowView.floatingCardSurface.frame
    }

    public func openFloatingAiWindowForTesting(mode: String = "compactWindow", tabIndex: Int = 0) {
        loadViewIfNeeded()
        view.layoutIfNeeded()
        let parsedMode = CinemaFloatingAiWindowView.DisplayMode(rawValue: mode) ?? .compactWindow
        let parsedTab = CinemaFloatingAiWindowView.Tab(rawValue: tabIndex) ?? .liveTranslate
        syncFloatingAiWindowTelemetry(force: true)
        floatingAiWindowView.presentFloating(mode: parsedMode, tab: parsedTab, autoRunInitialTabAction: false, animated: false)
    }

    public func collapseFloatingAiWindowForTesting() {
        floatingAiWindowView.collapseToEdgePill(animated: false)
    }

    public func expandFloatingAiWindowForTesting() {
        floatingAiWindowView.presentFloating(mode: .expandedWindow, animated: false)
    }

    public func floatingAiWindowPointInsideForTesting(_ point: CGPoint) -> Bool {
        floatingAiWindowView.point(inside: point, with: nil)
    }

    public var currentPlayerPostureForTesting: MarcoDevicePosture {
        activePostureSnapshot?.posture ?? MarcoFormFactorPostureCoordinator.shared.snapshot(for: self).posture
    }

    public var subtitleBackdropFrameForTesting: CGRect {
        subtitleBackdropView.frame
    }

    public var stageContainerFrameForTesting: CGRect {
        stageContainer.frame
    }

    public var duoTabletopDeckAccessoryBarForTesting: UIView? {
        duoTabletopDeckAccessoryBar
    }

    public var topRightActionIdentifiersForTesting: [String] {
        topRightControlsStack.arrangedSubviews
            .filter { !$0.isHidden }
            .compactMap(\.accessibilityIdentifier)
    }

    public var renderedToolbarItemIdsForTesting: [String] {
        renderedVodToolbarItemIds
    }

    public var isPortraitCinemaModeForTesting: Bool {
        presentationMode == .portraitCinema
    }

    public var portraitVideoStageFrameForTesting: CGRect {
        stageContainer.frame
    }

    public struct PlayerAiHudInspectionForTesting: Equatable {
        public let aiButtonFrame: CGRect
        public let lockButtonFrame: CGRect
        public let aiButtonHidden: Bool
        public let showsMenuAsPrimaryAction: Bool
        public let hasMenuMounted: Bool
        public let centerYDelta: CGFloat
    }

    public func inspectAiFloatingHudForTesting() -> PlayerAiHudInspectionForTesting {
        view.layoutIfNeeded()
        let aiFrame = aiFloatingButton.frame
        let lockFrame = lockToggleButton.frame
        let effectivelyHidden = aiFloatingButton.isHidden || aiFloatingButton.alpha < 0.01
        return PlayerAiHudInspectionForTesting(
            aiButtonFrame: aiFrame,
            lockButtonFrame: lockFrame,
            aiButtonHidden: effectivelyHidden,
            showsMenuAsPrimaryAction: aiFloatingButton.showsMenuAsPrimaryAction,
            hasMenuMounted: aiFloatingButton.menu != nil,
            centerYDelta: abs(aiFrame.midY - lockFrame.midY)
        )
    }

    public var sharedPlaybackSessionIdentifierForTesting: ObjectIdentifier {
        ObjectIdentifier(playbackSession)
    }

    public func triggerBackButtonForTesting() {
        handleCloseTapped()
    }

    public var isScreenLockedForTesting: Bool {
        isScreenLocked
    }

    public var aspectModeForTesting: MarcoVideoAspectMode {
        aspectMode
    }

    public var isUsingPortraitHorizontalDeckForTesting: Bool {
        isUsingPortraitHorizontalDeck
    }

    public func applyAspectModeForTesting(_ mode: MarcoVideoAspectMode) {
        applyAspectMode(mode, showBannerToast: false)
    }

    public var isDanmakuEnabledForTesting: Bool {
        danmakuView.isDanmakuEnabled
    }

    public var isSubtitleVisibleForTesting: Bool {
        isSubtitleVisible
    }

    public var isPlayingForTesting: Bool {
        isPlaying
    }

    public var currentPositionMsForTesting: Int64 {
        currentPositionMs
    }

    public var lastGesturePillTextForTesting: String {
        gestureHudLabel.text ?? ""
    }

    public func doubleTapZoneMenuForTesting() -> UIMenu {
        makeDoubleTapZoneMenu()
    }

    public var clearLogoOverlayImageViewForTesting: UIImageView {
        clearLogoOverlayImageView
    }

    public var clearLogoAdjustPanelForTesting: UIView {
        clearLogoAdjustPanel
    }

    public func openClearLogoAdjustPanelForTesting() {
        presentClearLogoAdjustPanel()
    }

    public func closeClearLogoAdjustPanelForTesting(animated: Bool = true) {
        dismissClearLogoAdjustPanel(animated: animated)
    }

    public func openSpeedAdjustPanelForTesting() {
        presentSpeedAdjustPanel()
    }

    public func closeSpeedAdjustPanelForTesting(animated: Bool = true) {
        dismissSpeedAdjustPanel(animated: animated)
    }

    public func openSubtitleAdjustPanelForTesting() {
        presentSubtitleAdjustPanel()
    }

    public func closeSubtitleAdjustPanelForTesting(animated: Bool = true) {
        dismissSubtitleAdjustPanel(animated: animated)
    }

    public var hudContainerViewForTesting: UIView {
        hudContainerView
    }

    public var bottomActionsScrollViewForTesting: UIScrollView {
        bottomActionsScroll
    }

    public var specBadgeScrollViewForTesting: UIScrollView {
        specBadgeScrollView
    }

    public var mergedTopRightMoreButtonForTesting: UIButton {
        mergedTopRightMoreButton
    }

    public var backButtonGlassForTesting: UIView {
        backButtonGlass
    }

    public var topRightGlassCapsuleForTesting: UIView {
        topRightGlassCapsule
    }

    public var bottomBarSurfaceForTesting: UIView {
        bottomBarSurface
    }

    public var progressSliderForTesting: UISlider {
        progressSlider
    }

    public var scrubberBaseTrackViewForTesting: UIView {
        scrubberBaseTrackView
    }

    public var longPressPillForTesting: UIView {
        longPressPill
    }

    public var activeDuoHudModeForTesting: DuoPostureLayoutMath.DuoPlayerHudLayoutMode {
        activeDuoHudMode
    }

    public func playerClearLogoMenuForTesting() -> UIMenu {
        makePlayerClearLogoMenu()
    }

    public func aiFloatingMenuForTesting() -> UIMenu {
        makeAiFloatingMenu()
    }

    @discardableResult
    public func presentCascadingRouteSheetForTesting() -> UIViewController {
        openCascadingRouteSheet(animated: false)
    }

    public var currentSiteKeyForTesting: String {
        context.site?.key ?? ""
    }

    public var currentDepotIdentifierForTesting: String {
        context.activeDepotIdentifier
    }

    public var isHudAutoHideSuspendedForTesting: Bool {
        isHudAutoHideSuspended
    }

    // MARK: - Initializer

    public init(
        context: CinemaPlayerLaunchContext,
        cmsClient: CmsClient,
        storage: IOSStorageManager,
        danmuService: DanmuService,
        castService: CastService,
        onPlaybackStateChanged: ((Int, Int, Int64, Int64) -> Void)? = nil,
        sharedSession: MarcoSharedPlaybackSession? = nil,
        initialPresentationMode: CinemaPresentationMode? = nil,
        onReturnToMiniDetail: ((MarcoSharedPlaybackSession) -> Void)? = nil
    ) {
        var resolvedContext = context
        if resolvedContext.aggregatedSources.isEmpty,
           let inheritedSources = sharedSession?.syncedAggregatedSources,
           !inheritedSources.isEmpty
        {
            resolvedContext.aggregatedSources = inheritedSources
        }
        if resolvedContext.activeDepotIdentifier.isEmpty,
           let inheritedDepot = sharedSession?.syncedActiveDepotIdentifier,
           !inheritedDepot.isEmpty
        {
            resolvedContext.activeDepotIdentifier = inheritedDepot
        }
        self.context = resolvedContext
        self.cmsClient = cmsClient
        self.storage = storage
        self.danmuService = danmuService
        self.castService = castService
        self.onPlaybackStateChanged = onPlaybackStateChanged
        self.onReturnToMiniDetail = onReturnToMiniDetail

        let resolvedLines = context.lines.isEmpty ? context.video.lines : context.lines
        self.lines = resolvedLines
        self.currentLineIndex = resolvedLines.isEmpty ? 0 : min(max(0, context.initialLineIndex), resolvedLines.count - 1)
        if !resolvedLines.isEmpty {
            let eps = resolvedLines[self.currentLineIndex].episodes
            self.currentEpisodeIndex = eps.isEmpty ? 0 : min(max(0, context.initialEpisodeIndex), eps.count - 1)
        } else {
            self.currentEpisodeIndex = 0
        }
        let resolvedLiveChannels = context.liveFlatChannels.isEmpty
            ? (sharedSession?.currentContext.liveFlatChannels ?? [])
            : context.liveFlatChannels
        let resolvedLiveChannelIndex = context.liveFlatChannels.isEmpty
            ? (sharedSession?.currentContext.liveChannelIndex ?? 0)
            : context.liveChannelIndex
        let resolvedLiveEpgUrls = context.liveEpgUrls.isEmpty
            ? (sharedSession?.currentContext.liveEpgUrls ?? [])
            : context.liveEpgUrls

        self.liveFlatChannels = resolvedLiveChannels
        self.currentLiveChannelIndex = resolvedLiveChannels.isEmpty
            ? 0
            : min(max(0, resolvedLiveChannelIndex), resolvedLiveChannels.count - 1)
        self.liveEpgUrls = resolvedLiveEpgUrls
        self.currentLiveChannelName = context.liveChannelName

        if let existing = sharedSession {
            self.playbackSession = existing
            self.receivedExternalSharedSession = true
        } else {
            self.playbackSession = MarcoSharedPlaybackSession(context: context)
            self.receivedExternalSharedSession = false
        }

        let resolvedMode = initialPresentationMode ?? context.initialPresentationMode
        self.presentationMode = resolvedMode
        let initialPosture = MarcoFormFactorPostureCoordinator.shared.effectiveOverride
        let isDuoUnfoldedOrTabletop = (
            initialPosture == .duoBookFolded
                || initialPosture == .duoTabletop
                || initialPosture == .duoInnerLandscape
                || initialPosture == .duoInnerPortrait
                || initialPosture == .duoOuterCompact
                || initialPosture == .duoOuterLandscape
        )
        if UIDevice.current.userInterfaceIdiom == .pad || isDuoUnfoldedOrTabletop {
            self.preferredOrientationMask = .all
        } else {
            self.preferredOrientationMask = (resolvedMode == .portraitCinema) ? .portrait : .landscape
        }

        super.init(nibName: nil, bundle: nil)
        modalPresentationStyle = .fullScreen
        modalPresentationCapturesStatusBarAppearance = true

        let liveInitialSnapshot = resolvedPostureSnapshot()
        if liveInitialSnapshot.isAnyDuoPosture {
            self.preferredOrientationMask = .all
        }
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    deinit {
        resolveTask?.cancel()
        danmuTask?.cancel()
        liveEpgTask?.cancel()
        playerClearLogoFetchTask?.cancel()
        aiDanmuHuntTask?.cancel()
        aiSubtitleHuntTask?.cancel()
        posterImageToken?.cancel()
        demoTimer?.invalidate()
        skipCountdownTimer?.invalidate()
        sleepTickTimer?.invalidate()
        clockUpdateTimer?.invalidate()
        liveEpgTimer?.invalidate()
        hudAutoHideWorkItem?.cancel()
        clearLogoAutoFadeWorkItem?.cancel()
        toastHideWorkItem?.cancel()
        longPressDismissWorkItem?.cancel()
        pendingPortraitReturnFallbackWorkItem?.cancel()
        pendingPortraitReturnCompletion = nil
        for token in thermalPowerObservers {
            NotificationCenter.default.removeObserver(token)
        }
        NotificationCenter.default.removeObserver(self, name: .marcoDevicePostureDidChange, object: nil)
        let ownerId = screenAwakeOwnerId
        Task { @MainActor in
            MarcoScreenAwakeGuard.shared.release(owner: ownerId)
        }
        if !shouldPreserveSharedSessionOnDismiss {
            let session = playbackSession
            Task { @MainActor in
                session.teardown()
            }
        }
    }

    private func syncPlayerScreenAwakeGuard() {
        let shouldKeepAwake = isViewCurrentlyVisible && (isPlaying || isBuffering)
        MarcoScreenAwakeGuard.shared.setAwake(shouldKeepAwake, owner: screenAwakeOwnerId)
    }

    public var isClearLogoVisuallyHiddenForTesting: Bool {
        clearLogoOverlayImageView.isHidden || clearLogoOverlayImageView.alpha < 0.01
    }

    public var alwaysClockDisplayTextForTesting: String {
        let progress = alwaysProgressLabel.text ?? ""
        let clock = alwaysClockLabel.text ?? ""
        if progress.isEmpty { return clock }
        return "\(progress) | \(clock)"
    }

    public func simulatePlaybackPositionTickForTesting(positionMs: Int64, durationMs: Int64) {
        handleUnifiedPositionUpdate(positionMs: positionMs, durationMs: durationMs, bufferedMs: durationMs)
    }

    public func setHudVisibleForTesting(_ visible: Bool) {
        setHudVisible(visible, animated: false)
    }

    // MARK: - View Controller Overrides

    public override var prefersStatusBarHidden: Bool {
        true
    }

    public override var prefersHomeIndicatorAutoHidden: Bool {
        !isHudVisible
    }

    public override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        preferredOrientationMask
    }

    public override var preferredInterfaceOrientationForPresentation: UIInterfaceOrientation {
        preferredOrientationMask == .portrait ? .portrait : .landscapeRight
    }

    public override var shouldAutorotate: Bool {
        true
    }

    public override var canBecomeFirstResponder: Bool {
        true
    }

    public override var keyCommands: [UIKeyCommand]? {
        let specs: [(input: String, title: String, selector: Selector)] = [
            (" ", "播放 / 暂停", #selector(handleKeyTogglePlayPause)),
            (UIKeyCommand.inputLeftArrow, "快退 10 秒", #selector(handleKeySeekBackward)),
            (UIKeyCommand.inputRightArrow, "快进 10 秒", #selector(handleKeySeekForward)),
            (UIKeyCommand.inputUpArrow, "增大音量", #selector(handleKeyVolumeUp)),
            (UIKeyCommand.inputDownArrow, "减小音量", #selector(handleKeyVolumeDown)),
            (UIKeyCommand.inputEscape, "退出播放", #selector(handleKeyClose)),
            ("d", "开关弹幕", #selector(handleKeyToggleDanmaku)),
            ("e", "打开选集", #selector(handleKeyOpenEpisodes)),
        ]
        return specs.map { spec in
            let cmd = UIKeyCommand(input: spec.input, modifierFlags: [], action: spec.selector)
            cmd.discoverabilityTitle = spec.title
            if #available(iOS 15.0, *) {
                cmd.wantsPriorityOverSystemBehavior = true
            }
            return cmd
        }
    }

    public override func viewDidLoad() {
        super.viewDidLoad()
        overrideUserInterfaceStyle = .dark
        view.backgroundColor = .black

        loadPreferencesSnapshot()
        buildHierarchy()
        installGestures()
        configureDelegates()
        installThermalAndPowerObservers()
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleDevicePostureDidChangeNotification(_:)),
            name: .marcoDevicePostureDidChange,
            object: nil
        )
        _ = resolvedPostureSnapshot()
        refreshFavoriteButtonAppearance()
        refreshMetadataLabels()
        bindLazyMenusOnceIfSupported(rebindVodToolbar: !context.isLive)
        refreshHudButtonLabelsOnly()
        updateResponsiveHudMetrics(force: true)
        applyPresentationModeAppearance(animated: false)
        loadPosterArtworkForNowPlaying()
        updatePlayerClearLogoPresentation(animated: false)
        startClockTimerIfNeeded()

        if context.isLive {
            refreshLiveEpgForCurrentChannel()
            startLiveEpgTimer()
        }

        if adoptSharedSessionIfPossible() {
            loadPlayerClearLogoIfNeeded()
            scheduleHudAutoHide()
        } else {
            if context.demoPreviewMode {
                loadPlayerClearLogoIfNeeded()
            } else {
                DispatchQueue.main.async { [weak self] in
                    self?.playbackSession.prewarmMpvEngineIfNeeded()
                }
            }
            openCurrentEpisode(startPositionMs: context.startPositionMs)
            scheduleHudAutoHide()
        }
    }

    private func schedulePostFirstFrameNonCriticalLoads() {
        postFirstFrameDeferredWorkItem?.cancel()
        postFirstFrameDeferredWorkItem = nil
        if context.demoPreviewMode {
            triggerPostFirstFrameNonCriticalLoadsIfNeeded()
            return
        }
        let work = DispatchWorkItem { [weak self] in
            self?.triggerPostFirstFrameNonCriticalLoadsIfNeeded()
        }
        postFirstFrameDeferredWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.90, execute: work)
    }

    private func triggerPostFirstFrameNonCriticalLoadsIfNeeded() {
        postFirstFrameDeferredWorkItem?.cancel()
        postFirstFrameDeferredWorkItem = nil
        guard !isDismissing else { return }
        if !hasTriggeredFirstFrameDeferredLoads {
            hasTriggeredFirstFrameDeferredLoads = true
            loadPlayerClearLogoIfNeeded()
        }
        if pendingDeferredDanmakuLoad {
            pendingDeferredDanmakuLoad = false
            if !context.isLive && danmuSettings.enabled {
                fetchDanmakuForCurrentEpisode()
            }
        }
    }

    public override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        isViewCurrentlyVisible = true
        syncPlayerScreenAwakeGuard()
        becomeFirstResponder()
        if UIDevice.current.userInterfaceIdiom == .phone && !context.demoPreviewMode {
            requestDeviceOrientation(preferredOrientationMask)
        }
        if isHudVisible && !isHudAutoHideSuspended {
            scheduleHudAutoHide()
        }
    }

    public override func dismiss(animated flag: Bool, completion: (() -> Void)? = nil) {
        let hadPresentedModal = (presentedViewController != nil)
        super.dismiss(animated: flag) { [weak self] in
            completion?()
            if hadPresentedModal {
                self?.handlePresentedModalDidDismiss()
            }
        }
    }

    public func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        handlePresentedModalDidDismiss()
    }

    public override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
        super.traitCollectionDidChange(previousTraitCollection)
        guard isViewLoaded else { return }
        if previousTraitCollection?.horizontalSizeClass != traitCollection.horizontalSizeClass
            || previousTraitCollection?.verticalSizeClass != traitCollection.verticalSizeClass
        {
            updateResponsiveHudMetrics()
            updateStageLayoutForPresentationMode()
        }
        if previousTraitCollection?.preferredContentSizeCategory != traitCollection.preferredContentSizeCategory {
            rebuildAlwaysClockFontCache()
            lastAlwaysClockProgressKey = ""
            lastAlwaysClockTotalText = ""
            cachedAlwaysClockTotalSuffixAttr = nil
            updateAlwaysClockPlaybackTime(force: true)
            updateAlwaysClockLayoutIfNeeded(forceMeasure: true)
        }
    }

    public override func viewWillTransition(
        to size: CGSize,
        with coordinator: UIViewControllerTransitionCoordinator
    ) {
        super.viewWillTransition(to: size, with: coordinator)
        guard isViewLoaded else { return }
        if isReturningToMiniPortrait {
            let isNowPortrait = size.height >= size.width
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            portraitAmbientGlowView.isHidden = true
            portraitAmbientGlowView.alpha = 0
            clearLogoOverlayImageView.isHidden = true
            clearLogoOverlayImageView.alpha = 0
            hudContainerView.isHidden = true
            hudContainerView.alpha = 0
            hudContainerView.isUserInteractionEnabled = false
            lockToggleButton.isHidden = true
            lockToggleButton.alpha = 0
            aiFloatingButton.isHidden = true
            aiFloatingButton.alpha = 0
            topScrimLayer.isHidden = true
            bottomScrimLayer.isHidden = true
            view.backgroundColor = .black
            CATransaction.commit()
            coordinator.animate(alongsideTransition: { [weak self] _ in
                guard let self = self else { return }
                if isNowPortrait {
                    let safeTop = self.view.safeAreaInsets.top
                    let miniHeight = floor(size.width * 9.0 / 16.0)
                    self.stageTopConstraint?.constant = safeTop
                    self.stageHeightConstraint?.constant = miniHeight
                    self.view.backgroundColor = .black
                    self.portraitAmbientGlowView.isHidden = true
                    self.portraitAmbientGlowView.alpha = 0
                    self.clearLogoOverlayImageView.isHidden = true
                    self.clearLogoOverlayImageView.alpha = 0
                    self.hudContainerView.isHidden = true
                    self.hudContainerView.alpha = 0
                    self.hudContainerView.isUserInteractionEnabled = false
                    self.lockToggleButton.isHidden = true
                    self.lockToggleButton.alpha = 0
                    self.aiFloatingButton.isHidden = true
                    self.aiFloatingButton.alpha = 0
                    self.topScrimLayer.isHidden = true
                    self.bottomScrimLayer.isHidden = true
                    self.view.layoutIfNeeded()
                }
            }, completion: { [weak self] _ in
                // Defer dismissal to the next main runloop turn so UIKit finishes tearing down
                // its rotation transition coordinator before modal dismissal runs (prevents 90-degree
                // rotated half-black UITransitionView corruption on iOS 16-26).
                DispatchQueue.main.async {
                    guard let self = self else { return }
                    if self.isReturningToMiniPortrait && isNowPortrait {
                        self.completePendingPortraitMiniReturnIfNeeded()
                    }
                }
            })
            return
        }
        resetTransientInteractionState(keepActiveSpeedRate: false, resetMenuCount: false)
        let transitionSnapshot = resolvedPostureSnapshot(overrideSize: size)
        if !transitionSnapshot.isDuoTabletop && size.width > size.height && presentationMode == .portraitCinema {
            normalizePresentationModeToLandscapeFullscreen(snapshot: transitionSnapshot)
        }
        coordinator.animate(alongsideTransition: { [weak self] _ in
            guard let self = self else { return }
            self.updateStageLayoutForPresentationMode(force: true, overrideSize: size)
            self.applyHudVisibilityStateForCurrentPosture()
            self.updateScrimFramesForCurrentPosture()
            self.view.layoutIfNeeded()
            self.positionAlwaysClockSurfaceFrame()
            self.updatePlayerClearLogoLayout()
        })
    }

    public override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        viewDidLayoutCountForTesting += 1
        let boundsSize = view.bounds.size
        let safeInsets = view.safeAreaInsets
        let geometryChanged = (boundsSize != lastLayoutBoundsSize || safeInsets != lastLayoutSafeAreaInsets)

        if abs(bottomActionsScroll.bounds.width - lastBottomActionsScrollBoundsWidth) > 1.0 {
            lastBottomActionsScrollBoundsWidth = bottomActionsScroll.bounds.width
            resetBottomActionsScrollOriginIfNeeded()
        }

        if geometryChanged {
            lastLayoutBoundsSize = boundsSize
            lastLayoutSafeAreaInsets = safeInsets
            if !isReturningToMiniPortrait {
                if boundsSize.width > 1, boundsSize.height > 1, boundsSize.width > boundsSize.height {
                    let snapshot = resolvedPostureSnapshot(overrideSize: boundsSize)
                    let allowLandscapeNormalization = !context.demoPreviewMode
                        && (snapshot.isPad || CACurrentMediaTime() >= pendingPortraitOrientationRequestUntil)
                    if !snapshot.isDuoTabletop && presentationMode == .portraitCinema && allowLandscapeNormalization {
                        normalizePresentationModeToLandscapeFullscreen(snapshot: snapshot)
                    }
                }
            }
            updateResponsiveHudMetrics()
            updateStageLayoutForPresentationMode()
            updateScrimFramesForCurrentPosture()
            positionAlwaysClockSurfaceFrame()
            updatePlayerClearLogoLayout()
        } else if subtitleBackdropView.frame != lastSubtitleFrameForClearLogo
            || alwaysClockSurface.frame != lastAlwaysClockFrameForClearLogo
        {
            updatePlayerClearLogoLayout()
        }
    }

    public override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        isViewCurrentlyVisible = false
        syncPlayerScreenAwakeGuard()
        clearLogoAutoFadeWorkItem?.cancel()
        if isBeingDismissed || isMovingFromParent {
            persistWatchHistoryIfAllowed(force: true)
            if shouldPreserveSharedSessionOnDismiss {
                cleanupLocalChromeWithoutStoppingSession()
            } else {
                teardownAllResources()
            }
        }
    }

    // MARK: - Preferences, Shared Session Handoff & Presentation Mode

    private func loadPreferencesSnapshot() {
        let prefs = storage.preferences()
        currentRate = playbackSession.currentPlaybackRate
        aspectMode = MarcoVideoAspectMode.fromPreference(prefs.defaultAspectMode)
        anime4kEnabled = prefs.anime4kLightweight
        vocalLoudness = prefs.vocalLoudness
        hdrToneMapping = prefs.hdrToneMapping
        experimentalHdr10NativeEdr = prefs.experimentalHdr10NativeEdr
        activeEngineMode = prefs.preferredDecoderTier?.engineMode ?? prefs.iosEngineMode
        alwaysShowClock = prefs.playerAlwaysShowClock
        playerClearLogoPosition = prefs.playerClearLogoPosition
        playerClearLogoVisibilityMode = prefs.playerClearLogoVisibilityMode
        playerClearLogoScale = PlaybackPreferences.clampPlayerClearLogoScale(prefs.playerClearLogoScale)
        playerClearLogoOffsetX = PlaybackPreferences.clampPlayerClearLogoOffset(prefs.playerClearLogoOffsetX)
        playerClearLogoOffsetY = PlaybackPreferences.clampPlayerClearLogoOffset(prefs.playerClearLogoOffsetY)
        subtitleFontSize = PlaybackPreferences.clampSubtitleFontSize(prefs.subtitleFontSize)
        subtitleBottomOffsetPt = PlaybackPreferences.clampSubtitleBottomOffset(prefs.subtitleBottomOffsetPt)

        danmuSettings = storage.danmuSettings()
        danmakuView.applySettings(danmuSettings)
        danmakuView.isDanmakuEnabled = context.isLive ? false : (context.demoPreviewMode ? true : danmuSettings.enabled)

        avLayerView.setAspectMode(aspectMode)
        avEngine.setRate(currentRate)
        avEngine.setVocalLoudness(vocalLoudness)

        mpvMetalView.setAspectMode(aspectMode)
        mpvMetalView.setRate(currentRate)
        mpvMetalView.setVocalLoudness(vocalLoudness)
        mpvMetalView.setHdrToneMapping(hdrToneMapping)
        mpvMetalView.setExperimentalHdr10NativeEdr(experimentalHdr10NativeEdr)
        mpvMetalView.setAnime4kEnabled(anime4kEnabled)
    }

    private func configureDelegates() {
        avEngine.delegate = self
        avEngine.attach(to: avLayerView)
        avEngine.setSuppressNativeSubtitleRendering(true, allowNonText: true)
        mpvMetalView.delegate = self
        mpvPipCoordinator.delegate = self
        mpvPipCoordinator.setAspectMode(aspectMode)
    }

    private func syncMpvPipPlaybackSnapshot() {
        guard activeEngineMode == .mpv else { return }
        mpvPipCoordinator.updatePlaybackSnapshot(
            isPlaying: isPlaying,
            isBuffering: isBuffering,
            isLive: context.isLive,
            positionMs: currentPositionMs,
            durationMs: currentDurationMs,
            rate: currentRate,
            videoSize: playbackSession.naturalVideoSize
        )
    }

    /// Zero-black-screen, zero-reload handoff when expanding directly from Stage 2
    /// (`SplitMiniPlayerViewController`) or `LiveTvViewController`'s upper-half mini-player.
    private func adoptSharedSessionIfPossible() -> Bool {
        guard !context.demoPreviewMode, receivedExternalSharedSession else {
            return false
        }
        let targetEpUrl = currentEpisode()?.url ?? context.directStreamURL ?? ""
        guard playbackSession.matchesLoadedStream(
            site: context.site,
            lineIndex: currentLineIndex,
            episodeIndex: currentEpisodeIndex,
            episodeUrl: targetEpUrl
        ) else {
            return false
        }

        playbackSession.attachStage(to: videoSurfaceHostView)
        if playbackSession.isMuted {
            playbackSession.setMuted(false)
        }

        currentRate = playbackSession.currentPlaybackRate
        vodToolbarButtonsById["speed"]?.setContent(title: Self.formatRate(currentRate), symbolName: "speedometer")
        activeDecoderTier = playbackSession.activeDecoderTier
        activeHeaderProxySessionId = playbackSession.activeHeaderProxySessionId
        activeRangeProxyResourceId = playbackSession.activeRangeProxyResourceId
        activeOfflineHlsLease = playbackSession.activeOfflineHlsLease
        activeEngineMode = playbackSession.activeEngineMode
        activeAdaptivePlan = playbackSession.activeAdaptivePlan
        currentTrackSpec = playbackSession.activeTrackSpec
        currentResolvedURL = playbackSession.currentResolvedURL
        currentOriginalStreamURL = playbackSession.currentOriginalStreamURL
        currentResolvedHeaders = playbackSession.currentStreamHeaders
        currentResolvedDanmakuUrls = playbackSession.currentResolvedPlayback?.danmakuUrls ?? []
        currentResolutionBadge = playbackSession.currentResolutionBadge
        currentPositionMs = playbackSession.currentPositionMs
        currentDurationMs = playbackSession.currentDurationMs
        currentBufferedMs = playbackSession.currentBufferedMs
        isPlaying = playbackSession.isPlaying
        audioTracks = playbackSession.audioTracks
        subtitleTracks = playbackSession.subtitleTracks
        if let activeSub = subtitleTracks.first(where: { $0.isSelected }) {
            lastSelectedSubtitleTrackId = activeSub.id
            isSubtitleVisible = true
        }

        if fallbackEscalator == nil {
            fallbackEscalator = SilentFallbackEscalator(initialTier: activeDecoderTier)
        }

        let engineActuallyPlaying: Bool = (activeEngineMode == .avplayer)
            ? (avEngine.hasRenderedFirstFrameForDisplay && avEngine.state.isPlaying && !avEngine.state.isBuffering)
            : mpvMetalView.isPlaying
        let engineActuallyBuffering: Bool = (activeEngineMode == .avplayer)
            ? avEngine.state.isBuffering
            : mpvMetalView.isBuffering
        isPlaying = engineActuallyPlaying
        playbackSession.isPlaying = isPlaying
        let liveBuffering = engineActuallyBuffering && !isPlaying
        playbackSession.isBuffering = liveBuffering
        mpvPipCoordinator.setActiveEngineMode(activeEngineMode)
        syncMpvPipPlaybackSnapshot()

        demoBackdropView.isHidden = true
        subtitleBackdropView.alpha = 1.0
        portraitSubtitleDanmakuDeck.alpha = 1.0
        setBufferingOverlay(
            visible: liveBuffering,
            text: liveBuffering ? (activeEngineMode == .mpv ? "libmpv 正在缓冲..." : "正在缓冲...") : nil
        )
        syncPlayPauseButtons(playing: isPlaying)
        updateScrubberUI()
        refreshMetadataLabels()
        updateSpecBadgesUI()
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded(.all)
        _ = playbackSession.refreshNaturalVideoSize()
        updateStageLayoutForPresentationMode(force: true)
        if activeEngineMode == .mpv {
            mpvMetalView.requestRender()
        }

        if !context.isLive && !context.demoPreviewMode {
            restoreSubtitleChoice()
            fetchEpisodeExternalSubtitlesIfNeeded()
        }
        if !context.isLive && danmuSettings.enabled {
            fetchDanmakuForCurrentEpisode()
        }
        return true
    }

    private func syncStateToSharedSession() {
        playbackSession.currentContext = context
        playbackSession.syncedSite = context.site
        playbackSession.syncedVideo = context.video
        playbackSession.syncedAggregatedSources = context.aggregatedSources
        playbackSession.syncedActiveDepotIdentifier = context.activeDepotIdentifier
        playbackSession.activeDecoderTier = activeDecoderTier
        playbackSession.activeEngineMode = activeEngineMode
        playbackSession.activeAdaptivePlan = activeAdaptivePlan
        playbackSession.currentLineIndex = currentLineIndex
        playbackSession.currentEpisodeIndex = currentEpisodeIndex
        playbackSession.currentPositionMs = currentPositionMs
        playbackSession.currentDurationMs = currentDurationMs
        playbackSession.currentBufferedMs = currentBufferedMs
        playbackSession.isPlaying = isPlaying
        playbackSession.isBuffering = isBuffering
        playbackSession.currentResolvedURL = currentResolvedURL
        playbackSession.currentOriginalStreamURL = currentOriginalStreamURL
        playbackSession.currentResolvedHeaders = currentResolvedHeaders
        playbackSession.currentResolutionBadge = currentResolutionBadge
        playbackSession.activeTrackSpec = currentTrackSpec
        playbackSession.audioTracks = audioTracks
        playbackSession.subtitleTracks = subtitleTracks
        _ = playbackSession.refreshNaturalVideoSize()
    }

    public func setPresentationMode(_ mode: CinemaPresentationMode, animated: Bool) {
        presentationMode = mode

        let idiom = UIDevice.current.userInterfaceIdiom
        let posture = activePostureSnapshot ?? resolvedPostureSnapshot()
        let allowsFreePostureOrientation = idiom == .pad || posture.isAnyDuoPosture
        if allowsFreePostureOrientation {
            preferredOrientationMask = .all
        } else {
            preferredOrientationMask = (mode == .portraitCinema) ? .portrait : .landscape
        }

        if mode == .portraitCinema && idiom == .phone && !allowsFreePostureOrientation && !context.demoPreviewMode {
            pendingPortraitOrientationRequestUntil = CACurrentMediaTime() + 0.6
        } else {
            pendingPortraitOrientationRequestUntil = 0
        }

        applyPresentationModeAppearance(animated: animated)

        if idiom == .phone && !allowsFreePostureOrientation && !context.demoPreviewMode {
            requestDeviceOrientation(preferredOrientationMask)
        }
    }

    private func normalizePresentationModeToLandscapeFullscreen(snapshot: MarcoPostureSnapshot) {
        presentationMode = .landscapeCinema
        pendingPortraitOrientationRequestUntil = 0

        let idiom = UIDevice.current.userInterfaceIdiom
        let allowsFreePostureOrientation = idiom == .pad || snapshot.isPad || snapshot.isAnyDuoPosture
        preferredOrientationMask = allowsFreePostureOrientation ? .all : .landscape

        portraitAmbientGlowView.isHidden = true
        portraitAmbientGlowView.alpha = 0
        portraitToLandscapeButton.isHidden = true
        portraitToLandscapeButton.alpha = 0
        if context.isLive {
            orientationButton.accessibilityLabel = "切换竖屏播放"
        }
        if let fsBtn = vodToolbarButtonsById["fullscreen"] {
            fsBtn.setContent(title: "竖屏影院", symbolName: "rectangle.portrait")
        }
    }

    private func shouldUsePortraitHorizontalDeck(
        snapshot: MarcoPostureSnapshot,
        effectiveSize: CGSize
    ) -> Bool {
        let resolvedSize = (effectiveSize.width > 1 && effectiveSize.height > 1)
            ? effectiveSize
            : snapshot.bounds.size
        let isViewportLandscape = resolvedSize.width > resolvedSize.height
        let isPortraitMode = (presentationMode == .portraitCinema)
        let verticalVideo = isVerticalSourceVideo()
        return !snapshot.isDuoTabletop
            && isPortraitMode
            && !verticalVideo
            && aspectMode == .fit
            && !isViewportLandscape
            && !snapshot.isPad
    }

    private func resolvedPostureSnapshot(overrideSize: CGSize? = nil) -> MarcoPostureSnapshot {
        let snapshot = MarcoFormFactorPostureCoordinator.shared.snapshot(
            for: self,
            overrideSize: overrideSize
        )
        activePostureSnapshot = snapshot
        return snapshot
    }

    @objc private func handleDevicePostureDidChangeNotification(_ notification: Notification) {
        guard !isDismissing, isViewLoaded, view.window != nil else { return }
        if Thread.isMainThread {
            applyPostureUpdate(overrideSize: nil, force: true, animated: true)
        } else {
            DispatchQueue.main.async { [weak self] in
                guard let self = self, !self.isDismissing, self.isViewLoaded, self.view.window != nil else { return }
                self.applyPostureUpdate(overrideSize: nil, force: true, animated: true)
            }
        }
    }

    /// Zero-black-screen, zero-audio-drop posture layout refresh: ONLY adjusts Auto Layout constraints
    /// inside `layoutIfNeeded()`, NEVER re-opening `avEngine` or `mpvMetalView`.
    private func applyPostureUpdate(overrideSize: CGSize?, force: Bool, animated: Bool) {
        let applyChanges = {
            self.updateResponsiveHudMetrics(force: force)
            self.updateStageLayoutForPresentationMode(force: force, overrideSize: overrideSize)
            self.applyHudVisibilityStateForCurrentPosture()
            self.updateScrimFramesForCurrentPosture()
            self.view.layoutIfNeeded()
            self.positionAlwaysClockSurfaceFrame()
            self.updatePlayerClearLogoLayout()
        }
        if animated && !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(
                withDuration: 0.24,
                delay: 0,
                options: [.curveEaseInOut, .allowUserInteraction, .beginFromCurrentState],
                animations: applyChanges
            )
        } else {
            applyChanges()
        }
    }

    private func updateScrimFramesForCurrentPosture() {
        if isReturningToMiniPortrait {
            if !topScrimLayer.isHidden || !bottomScrimLayer.isHidden {
                CATransaction.begin()
                CATransaction.setDisableActions(true)
                topScrimLayer.isHidden = true
                bottomScrimLayer.isHidden = true
                CATransaction.commit()
            }
            return
        }
        let bounds = view.bounds
        guard bounds.width > 0, bounds.height > 0 else { return }
        let snapshot = activePostureSnapshot ?? resolvedPostureSnapshot()
        let targetTopFrame: CGRect
        let targetBottomFrame: CGRect
        if snapshot.isDuoTabletop {
            let topHeight = min(104.0, snapshot.topCinemaPaneRect.height * 0.42)
            targetTopFrame = CGRect(x: 0, y: 0, width: bounds.width, height: max(0.0, topHeight))
            targetBottomFrame = .zero
        } else {
            let topHeight = min(124.0, bounds.height * 0.24)
            let bottomHeight = min(128.0, bounds.height * 0.27)
            targetTopFrame = CGRect(x: 0, y: 0, width: bounds.width, height: topHeight)
            targetBottomFrame = CGRect(
                x: 0,
                y: bounds.height - bottomHeight,
                width: bounds.width,
                height: bottomHeight
            )
        }
        if topScrimLayer.frame != targetTopFrame || bottomScrimLayer.frame != targetBottomFrame {
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            topScrimLayer.frame = targetTopFrame
            bottomScrimLayer.frame = targetBottomFrame
            CATransaction.commit()
        }
        if !hudContainerView.isHidden || snapshot.isDuoTabletop {
            updateScrubberVisualTracks()
        }
    }

    private func applyPresentationModeAppearance(animated: Bool) {
        let isPortrait = (presentationMode == .portraitCinema)
        let isTabletop = (activePostureSnapshot ?? resolvedPostureSnapshot()).isDuoTabletop
        portraitAmbientGlowView.isHidden = !isPortrait || isTabletop
        portraitToLandscapeButton.isHidden = !isPortrait || isTabletop

        if context.isLive {
            topDownloadButton.isHidden = true
            topFavoriteButton.isHidden = true
            orientationButton.accessibilityLabel = isPortrait ? "切换横屏全屏" : "切换竖屏播放"
        }

        if let fsBtn = vodToolbarButtonsById["fullscreen"] {
            fsBtn.setContent(
                title: isPortrait ? "横屏全屏" : "竖屏影院",
                symbolName: isPortrait ? "arrow.up.left.and.arrow.down.right" : "rectangle.portrait"
            )
        }

        let applyLayout = {
            self.portraitAmbientGlowView.alpha = (isPortrait && !isTabletop) ? 1.0 : 0.0
            self.portraitToLandscapeButton.alpha = (isPortrait && !isTabletop) ? 1.0 : 0.0
            self.updateStageLayoutForPresentationMode(force: true)
            self.applyHudVisibilityStateForCurrentPosture()
            self.updateScrimFramesForCurrentPosture()
            self.view.layoutIfNeeded()
            self.updatePlayerClearLogoLayout()
        }

        if animated && !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(
                withDuration: 0.28,
                delay: 0,
                options: [.curveEaseInOut, .allowUserInteraction, .beginFromCurrentState],
                animations: applyLayout
            )
        } else {
            applyLayout()
        }
    }

    private static func interfaceOrientation(
        _ orientation: UIInterfaceOrientation,
        matches mask: UIInterfaceOrientationMask
    ) -> Bool {
        switch orientation {
        case .portrait:
            return mask.contains(.portrait)
        case .portraitUpsideDown:
            return mask.contains(.portraitUpsideDown)
        case .landscapeLeft:
            return mask.contains(.landscapeLeft)
        case .landscapeRight:
            return mask.contains(.landscapeRight)
        default:
            return false
        }
    }

    private func requestDeviceOrientation(_ targetMask: UIInterfaceOrientationMask) {
        let processInfo = ProcessInfo.processInfo
        if processInfo.isiOSAppOnMac || processInfo.isMacCatalystApp {
            return
        }
        if #available(iOS 16.0, *) {
            setNeedsUpdateOfSupportedInterfaceOrientations()
            if isDismissing || isReturningToMiniPortrait {
                presentingViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
                view.window?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
            }

            let windowScene = view.window?.windowScene
                ?? presentingViewController?.view.window?.windowScene
                ?? UIApplication.shared.connectedScenes
                    .compactMap { $0 as? UIWindowScene }
                    .first(where: { $0.activationState == .foregroundActive })
                ?? UIApplication.shared.connectedScenes
                    .compactMap { $0 as? UIWindowScene }
                    .first

            if let windowScene = windowScene,
               !Self.interfaceOrientation(windowScene.interfaceOrientation, matches: targetMask)
            {
                let prefs = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: targetMask)
                windowScene.requestGeometryUpdate(prefs) { [weak self] _ in
                    DispatchQueue.main.async {
                        guard let self = self else { return }
                        self.setNeedsUpdateOfSupportedInterfaceOrientations()
                        if self.isDismissing || self.isReturningToMiniPortrait {
                            self.view.window?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
                        }
                    }
                }
            }
        } else {
            let value: Int
            if targetMask == .portrait {
                value = UIInterfaceOrientation.portrait.rawValue
            } else if targetMask == .landscapeLeft {
                value = UIInterfaceOrientation.landscapeLeft.rawValue
            } else {
                value = UIInterfaceOrientation.landscapeRight.rawValue
            }
            UIDevice.current.setValue(value, forKey: "orientation")
            UIViewController.attemptRotationToDeviceOrientation()
        }
    }

    private func isVerticalSourceVideo() -> Bool {
        let natural = playbackSession.refreshNaturalVideoSize()
        if natural.width > 1 && natural.height > 1 {
            return natural.height > natural.width * 1.15
        }
        if currentTrackSpec.width > 0 && currentTrackSpec.height > 0 {
            return Double(currentTrackSpec.height) > Double(currentTrackSpec.width) * 1.15
        }
        return false
    }

    private func updateStageLayoutForPresentationMode(
        force: Bool = false,
        overrideSize: CGSize? = nil
    ) {
        let effectiveSize: CGSize = {
            if let overrideSize, overrideSize.width > 1, overrideSize.height > 1 {
                return overrideSize
            }
            return view.bounds.size
        }()
        guard effectiveSize.width > 1, effectiveSize.height > 1 else {
            _ = resolvedPostureSnapshot(overrideSize: overrideSize)
            return
        }

        if isReturningToMiniPortrait {
            let safeTop = view.safeAreaInsets.top
            let miniHeight = floor(effectiveSize.width * 9.0 / 16.0)
            isUsingPortraitHorizontalDeck = false
            stageTopConstraint?.constant = safeTop
            stageHeightConstraint?.constant = miniHeight
            bottomBarTabletopMinTopConstraint?.isActive = false
            duoTabletopDeckAccessoryBar.isHidden = true
            portraitSubtitleDanmakuDeck.isHidden = true
            portraitToLandscapeButton.isHidden = true
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            portraitAmbientGlowView.isHidden = true
            portraitAmbientGlowView.alpha = 0
            clearLogoOverlayImageView.isHidden = true
            clearLogoOverlayImageView.alpha = 0
            hudContainerView.isHidden = true
            hudContainerView.alpha = 0
            lockToggleButton.isHidden = true
            lockToggleButton.alpha = 0
            aiFloatingButton.isHidden = true
            aiFloatingButton.alpha = 0
            topScrimLayer.isHidden = true
            bottomScrimLayer.isHidden = true
            view.backgroundColor = .black
            CATransaction.commit()
            stageContainer.layer.borderWidth = 0
            stageContainer.layer.borderColor = nil
            return
        }

        let snapshot = resolvedPostureSnapshot(overrideSize: effectiveSize)
        let safeTop = view.safeAreaInsets.top
        let safeBottom = view.safeAreaInsets.bottom
        let isDuoTabletop = snapshot.isDuoTabletop
        let isDuoDualCabin = snapshot.isDuoBook
        let isPortraitMode = (presentationMode == .portraitCinema)
        let verticalVideo = isVerticalSourceVideo()
        let isViewportLandscape = effectiveSize.width > effectiveSize.height
        let usePortraitHorizontalDeck = !isDuoTabletop
            && isPortraitMode
            && !verticalVideo
            && aspectMode == .fit
            && !isViewportLandscape
            && !snapshot.isPad

        let cameraCorner = DuoPostureLayoutMath.outerLandscapeCameraCorner(for: snapshot.metrics)
        let naturalVideoSize = playbackSession.refreshNaturalVideoSize()
        let naturalAspectKey = (naturalVideoSize.width > 1 && naturalVideoSize.height > 1)
            ? Int((naturalVideoSize.width / naturalVideoSize.height * 100.0).rounded())
            : 178
        // Exclude transient HUD/lock visibility flags so pulling up or hiding HUD never tears down
        // and reactivates stage/HUD constraints on the main thread during live video playback.
        let signature = "\(Int(effectiveSize.width))x\(Int(effectiveSize.height))|\(Int(safeTop))|\(Int(safeBottom))|\(snapshot.posture.rawValue)|\(snapshot.partialFoldMode.rawValue)|\(snapshot.statusHeaderGeometry.verticalRailEdge.rawValue)|\(cameraCorner.rawValue)|\(isPortraitMode)|\(verticalVideo)|\(aspectMode.rawValue)|\(naturalAspectKey)"
        if !force && signature == lastAppliedPortraitStageSignature {
            return
        }
        lastAppliedPortraitStageSignature = signature
        isUsingPortraitHorizontalDeck = usePortraitHorizontalDeck

        if isDuoTabletop {
            // V22 Tabletop Cinema Mode (`y = 0..455pt`): pure unobstructed 16:9 stage centered strictly inside
            // `snapshot.topCinemaPaneRect` (NEVER touching the 40pt horizontal crease `455..495pt`).
            NSLayoutConstraint.deactivate(portraitDeckConstraints)
            NSLayoutConstraint.deactivate(portraitBelowStageButtonConstraints)
            NSLayoutConstraint.activate(portraitOverlayButtonConstraints)
            let topPaneY = snapshot.topCinemaPaneRect.minY
            let topPaneH = max(1.0, snapshot.topCinemaPaneRect.height)
            let ideal16x9H = min(topPaneH, round(effectiveSize.width * 9.0 / 16.0))
            let centeredStageTop = topPaneY + max(0.0, floor((topPaneH - ideal16x9H) * 0.5))
            stageTopConstraint?.constant = centeredStageTop
            stageHeightConstraint?.constant = max(1.0, ideal16x9H)
            portraitAmbientGlowView.isHidden = true
            portraitAmbientGlowView.alpha = 0
            portraitSubtitleDanmakuDeck.isHidden = true
            portraitToLandscapeButton.isHidden = true
            portraitToLandscapeButton.alpha = 0
            stageContainer.layer.borderWidth = 0
            stageContainer.layer.borderColor = nil
        } else if usePortraitHorizontalDeck {
            let videoAspect: CGFloat = {
                guard naturalVideoSize.width > 1, naturalVideoSize.height > 1 else {
                    return 16.0 / 9.0
                }
                return min(max(naturalVideoSize.width / naturalVideoSize.height, 1.25), 2.55)
            }()
            let idealHeight = round(effectiveSize.width / videoAspect)
            let stageHeight = max(168.0, min(idealHeight, round(effectiveSize.height * 0.48)))
            let minTop = safeTop + 84.0
            let maxTop = max(minTop, effectiveSize.height - safeBottom - 236.0 - stageHeight)
            let goldenCenterTop = round(effectiveSize.height * 0.40 - stageHeight * 0.5)
            let clampedTop = min(max(goldenCenterTop, minTop), maxTop)

            stageTopConstraint?.constant = clampedTop
            stageHeightConstraint?.constant = stageHeight
            NSLayoutConstraint.deactivate(portraitOverlayButtonConstraints)
            NSLayoutConstraint.activate(portraitDeckConstraints)
            NSLayoutConstraint.activate(portraitBelowStageButtonConstraints)
            portraitAmbientGlowView.isHidden = false
            portraitAmbientGlowView.alpha = 1.0
            portraitSubtitleDanmakuDeck.isHidden = false
            portraitSubtitleDanmakuDeck.alpha = 1.0
            portraitToLandscapeButton.isHidden = false
            portraitToLandscapeButton.alpha = 1.0
            stageContainer.layer.borderWidth = 0
            stageContainer.layer.borderColor = nil
        } else {
            NSLayoutConstraint.deactivate(portraitDeckConstraints)
            NSLayoutConstraint.deactivate(portraitBelowStageButtonConstraints)
            NSLayoutConstraint.activate(portraitOverlayButtonConstraints)
            stageTopConstraint?.constant = 0
            stageHeightConstraint?.constant = effectiveSize.height
            portraitAmbientGlowView.isHidden = !isPortraitMode
            portraitAmbientGlowView.alpha = isPortraitMode ? 1.0 : 0.0
            portraitSubtitleDanmakuDeck.isHidden = true
            portraitToLandscapeButton.isHidden = !isPortraitMode
            portraitToLandscapeButton.alpha = isPortraitMode ? 1.0 : 0.0
            stageContainer.layer.borderWidth = 0
            stageContainer.layer.borderColor = nil
        }

        // HUD horizontal margins & compact top chrome adaptation across Duo Book / Inner / Outer / Tabletop / Compact.
        let horizontalMargin: CGFloat = (isDuoDualCabin || isDuoTabletop)
            ? max(14.0, snapshot.horizontalContentMargin)
            : 14.0
        tabletopDeckLeadingConstraint?.constant = horizontalMargin
        tabletopDeckTrailingConstraint?.constant = -horizontalMargin
        specBadgeTopConstraint?.constant = isDuoTabletop ? 3.0 : 6.0

        // V22 Book mode (`x = 455..495pt`): keep top-left title & spec badges strictly inside left pane (`<= 443pt`)
        // while top-right glass capsule stays inside right pane (`>= 495pt`) so top HUD never spans the vertical crease.
        if isDuoDualCabin && snapshot.leadingPaneRect.maxX > 1 {
            let maxLeftX = max(120.0, snapshot.leadingPaneRect.maxX - 12.0)
            if let tMax = topTitleBookMaxTrailingConstraint {
                if abs(tMax.constant - maxLeftX) > 0.5 { tMax.constant = maxLeftX }
                tMax.isActive = true
            }
            if let sMax = specBadgeBookMaxTrailingConstraint {
                if abs(sMax.constant - maxLeftX) > 0.5 { sMax.constant = maxLeftX }
                sMax.isActive = true
            }
        } else {
            topTitleBookMaxTrailingConstraint?.isActive = false
            specBadgeBookMaxTrailingConstraint?.isActive = false
        }

        var tabletopLowerDeckCenterY: CGFloat = 620.0
        // Dedicated bottom touch control console in Tabletop Mode (`top >= hingeOcclusionRect.maxY + 12`, ZERO controls in 455..495pt).
        if isDuoTabletop {
            let deckMinTop = max(snapshot.hingeOcclusionRect.maxY, snapshot.bottomDeckPaneRect.minY) + 12.0
            let accessoryBarHeight: CGFloat = 52.0
            tabletopDeckTopConstraint?.constant = deckMinTop
            duoTabletopDeckAccessoryBar.isHidden = false
            refreshDuoTabletopDeckAccessoryBar()

            let belowAccessoryMinTop = deckMinTop + accessoryBarHeight + 8.0
            bottomBarTabletopMinTopConstraint?.constant = belowAccessoryMinTop
            bottomBarTabletopMinTopConstraint?.isActive = true

            let deckBottom = effectiveSize.height - safeBottom - 12.0
            let estimatedBottomBarH: CGFloat = 104.0
            let transportZoneTop = belowAccessoryMinTop + 4.0
            let transportZoneBottom = deckBottom - estimatedBottomBarH
            let transportZoneHeight = max(0.0, transportZoneBottom - transportZoneTop)
            let lowerDeckCenterY = transportZoneHeight >= 58.0
                ? (transportZoneTop + transportZoneHeight * 0.5)
                : (transportZoneTop + 28.0)
            tabletopLowerDeckCenterY = lowerDeckCenterY

            centerTransportDefaultCenterYConstraint?.isActive = false
            centerTransportTabletopCenterYConstraint?.constant = lowerDeckCenterY
            centerTransportTabletopCenterYConstraint?.isActive = true
            centerTransportStack.isHidden = transportZoneHeight < 58.0

            // Keep gestureHudSurface centered on upper 16:9 stage (strictly <= 455pt, never overlapping crease).
            gestureHudDefaultCenterYConstraint?.isActive = false
            gestureHudTabletopCenterYConstraint?.isActive = true
        } else {
            duoTabletopDeckAccessoryBar.isHidden = true
            bottomBarTabletopMinTopConstraint?.isActive = false
            centerTransportTabletopCenterYConstraint?.isActive = false
            centerTransportDefaultCenterYConstraint?.isActive = true
            centerTransportStack.isHidden = false

            gestureHudTabletopCenterYConstraint?.isActive = false
            gestureHudDefaultCenterYConstraint?.isActive = true
        }

        let hudSpec = DuoPostureLayoutMath.duoPlayerHudLayout(
            for: snapshot.metrics,
            boundsWidth: Double(effectiveSize.width),
            boundsHeight: Double(effectiveSize.height),
            safeAreaBottom: Double(safeBottom)
        )
        applyDuoPlayerHudLayout(
            hudSpec,
            isDuoTabletop: isDuoTabletop,
            horizontalMargin: horizontalMargin,
            tabletopLowerDeckCenterY: tabletopLowerDeckCenterY
        )

        // Hinge-safe error recovery card positioning in Duo Dual-Cabin (trailing pane) and Duo Tabletop (bottom deck).
        if isDuoDualCabin {
            let modalRect = snapshot.singlePaneModalRect
            errorOverlayCenterXConstraint?.constant = modalRect.midX - (effectiveSize.width * 0.5)
            errorOverlayCenterYConstraint?.constant = 0
            errorOverlayMaxWidthConstraint?.constant = min(360.0, max(200.0, modalRect.width - 16.0))
        } else if isDuoTabletop && snapshot.bottomDeckPaneRect.height >= 260.0 {
            let modalRect = snapshot.singlePaneModalRect
            errorOverlayCenterXConstraint?.constant = 0
            errorOverlayCenterYConstraint?.constant = modalRect.midY - (effectiveSize.height * 0.5)
            errorOverlayMaxWidthConstraint?.constant = min(360.0, max(240.0, modalRect.width))
        } else {
            errorOverlayCenterXConstraint?.constant = 0
            errorOverlayCenterYConstraint?.constant = 0
            errorOverlayMaxWidthConstraint?.constant = 360.0
        }

        reparentSubtitleAndDanmakuForPresentationMode(
            isPortraitHorizontalStage: usePortraitHorizontalDeck,
            snapshot: snapshot
        )
        applyHudVisibilityStateForCurrentPosture()
        updatePlayerClearLogoLayout()
    }

    private func applyDuoPlayerHudLayout(
        _ spec: DuoPostureLayoutMath.DuoPlayerHudLayoutSpec,
        isDuoTabletop: Bool,
        horizontalMargin: CGFloat,
        tabletopLowerDeckCenterY: CGFloat
    ) {
        let effectiveMode: DuoPostureLayoutMath.DuoPlayerHudLayoutMode = isDuoTabletop ? .standard : spec.mode
        activeDuoHudMode = effectiveMode

        // 1. Deactivate mutually exclusive constraint sets before activating the active mode set
        topHudTopConstraint?.isActive = false
        topHudLeadingConstraint?.isActive = false
        topHudTrailingConstraint?.isActive = false
        topHudPhysicalTopConstraint?.isActive = false
        topHudPhysicalLeadingConstraint?.isActive = false
        topHudPhysicalTrailingConstraint?.isActive = false

        backInTopRowLeadingConstraint?.isActive = false
        backInTopRowCenterYConstraint?.isActive = false
        backDetachedLeadingConstraint?.isActive = false
        backDetachedCenterYConstraint?.isActive = false

        topTitleAttachedLeadingConstraint?.isActive = false
        topTitleDetachedLeadingConstraint?.isActive = false
        topTitleTrailingToCapsuleConstraint?.isActive = false
        topTitleTrailingToRowConstraint?.isActive = false

        NSLayoutConstraint.deactivate(topRightHorizontalConstraints)
        NSLayoutConstraint.deactivate(topRightVerticalConstraints)

        lockSafeLeadingConstraint?.isActive = false
        lockPhysicalLeadingConstraint?.isActive = false
        lockDefaultCenterYConstraint?.isActive = false
        lockTabletopCenterYConstraint?.isActive = false
        lockSymmetricPairCenterYConstraint?.isActive = false

        aiSafeTrailingConstraint?.isActive = false
        aiPhysicalTrailingConstraint?.isActive = false
        aiRightVerticalAxisCenterXConstraint?.isActive = false
        aiDefaultCenterYToLockConstraint?.isActive = false
        aiBelowRightVerticalCapsuleTopConstraint?.isActive = false

        bottomBarLeadingConstraint?.isActive = false
        bottomBarTrailingConstraint?.isActive = false
        bottomBarBottomConstraint?.isActive = false
        bottomBarPhysicalLeadingConstraint?.isActive = false
        bottomBarPhysicalTrailingConstraint?.isActive = false
        bottomBarPhysicalBottomConstraint?.isActive = false

        switch effectiveMode {
        case .standard:
            topHudTopConstraint?.constant = isDuoTabletop ? 4.0 : 8.0
            topHudLeadingConstraint?.constant = horizontalMargin
            topHudTrailingConstraint?.constant = -horizontalMargin
            topHudTopConstraint?.isActive = true
            topHudLeadingConstraint?.isActive = true
            topHudTrailingConstraint?.isActive = true

            backWidthConstraint?.constant = 40.0
            backHeightConstraint?.constant = 40.0
            backButtonGlass.cornerRadius = 20.0
            backInTopRowLeadingConstraint?.isActive = true
            backInTopRowCenterYConstraint?.isActive = true

            topTitleAttachedLeadingConstraint?.isActive = true
            topTitleTrailingToCapsuleConstraint?.isActive = true

            topRightControlsStack.axis = .horizontal
            topRightControlsStack.spacing = isCompactHudWidth ? 3.0 : 6.0
            topRightGlassCapsule.cornerRadius = 20.0
            NSLayoutConstraint.activate(topRightHorizontalConstraints)

            lockSafeLeadingConstraint?.isActive = true
            if isDuoTabletop {
                lockTabletopCenterYConstraint?.constant = tabletopLowerDeckCenterY
                lockTabletopCenterYConstraint?.isActive = true
            } else {
                lockDefaultCenterYConstraint?.isActive = true
            }

            aiSafeTrailingConstraint?.isActive = true
            aiDefaultCenterYToLockConstraint?.isActive = true

            bottomBarLeadingConstraint?.constant = horizontalMargin
            bottomBarTrailingConstraint?.constant = -horizontalMargin
            bottomBarBottomConstraint?.constant = isDuoTabletop ? -12.0 : -10.0
            bottomBarLeadingConstraint?.isActive = true
            bottomBarTrailingConstraint?.isActive = true
            bottomBarBottomConstraint?.isActive = true

        case .duoRightVerticalAxis:
            // Req #3 (Unfolded Inner Landscape) & Req #4a (Folded Outer Portrait):
            // - Top-left back + title aligned with 48pt system time (`topPrimaryRow.centerY == spec.topPrimaryRowCenterY`)
            // - Top-right 3-button capsule switched to vertical along right 48pt Wi-Fi/time axis + AI stacked directly below
            // - Bottom progress bar elongated with equal physical left & right margins (`20pt / 20pt`)
            topHudPhysicalTopConstraint?.constant = CGFloat(max(8.0, spec.topPrimaryRowCenterY - 20.0))
            topHudPhysicalLeadingConstraint?.constant = CGFloat(spec.topHudLeading)
            topHudPhysicalTrailingConstraint?.constant = -CGFloat(spec.topHudTrailing)
            topHudPhysicalTopConstraint?.isActive = true
            topHudPhysicalLeadingConstraint?.isActive = true
            topHudPhysicalTrailingConstraint?.isActive = true

            backWidthConstraint?.constant = 40.0
            backHeightConstraint?.constant = 40.0
            backButtonGlass.cornerRadius = 20.0
            backInTopRowLeadingConstraint?.isActive = true
            backInTopRowCenterYConstraint?.isActive = true

            topTitleAttachedLeadingConstraint?.isActive = true
            topTitleTrailingToRowConstraint?.isActive = true

            topRightControlsStack.axis = .vertical
            topRightControlsStack.spacing = 8.0
            topRightGlassCapsule.cornerRadius = CGFloat(spec.rightVerticalCapsuleWidth * 0.5)
            topRightVerticalCenterXConstraint?.constant = -CGFloat(spec.rightVerticalAxisFromTrailing)
            topRightVerticalTopConstraint?.constant = CGFloat(spec.rightVerticalTopClearance)
            topRightVerticalWidthConstraint?.constant = CGFloat(spec.rightVerticalCapsuleWidth)
            NSLayoutConstraint.activate(topRightVerticalConstraints)

            lockPhysicalLeadingConstraint?.constant = CGFloat(spec.leftEdgeButtonLeading)
            lockPhysicalLeadingConstraint?.isActive = true
            lockDefaultCenterYConstraint?.isActive = true

            aiRightVerticalAxisCenterXConstraint?.constant = -CGFloat(spec.rightVerticalAxisFromTrailing)
            aiRightVerticalAxisCenterXConstraint?.isActive = true
            aiBelowRightVerticalCapsuleTopConstraint?.isActive = true

            bottomBarPhysicalLeadingConstraint?.constant = CGFloat(spec.bottomBarLeading)
            bottomBarPhysicalTrailingConstraint?.constant = -CGFloat(spec.bottomBarTrailing)
            bottomBarPhysicalBottomConstraint?.constant = -CGFloat(spec.bottomBarBottom)
            bottomBarPhysicalLeadingConstraint?.isActive = true
            bottomBarPhysicalTrailingConstraint?.isActive = true
            bottomBarPhysicalBottomConstraint?.isActive = true

        case .duoOuterLandscapeBottomRightCamera:
            // Req #4b (Folded Outer Landscape, camera bottom-right):
            // - Progress bar shortened slightly to clear bottom-right camera with EQUAL left & right margins
            // - Top-right 3-button capsule & AI shifted RIGHT (`20pt`) flush & symmetric with left Back & Lock (`20pt`)
            topHudPhysicalTopConstraint?.constant = CGFloat(max(8.0, spec.topPrimaryRowCenterY - 20.0))
            topHudPhysicalLeadingConstraint?.constant = CGFloat(spec.topHudLeading)
            topHudPhysicalTrailingConstraint?.constant = -CGFloat(spec.topHudTrailing)
            topHudPhysicalTopConstraint?.isActive = true
            topHudPhysicalLeadingConstraint?.isActive = true
            topHudPhysicalTrailingConstraint?.isActive = true

            backWidthConstraint?.constant = 40.0
            backHeightConstraint?.constant = 40.0
            backButtonGlass.cornerRadius = 20.0
            backInTopRowLeadingConstraint?.isActive = true
            backInTopRowCenterYConstraint?.isActive = true

            topTitleAttachedLeadingConstraint?.isActive = true
            topTitleTrailingToCapsuleConstraint?.isActive = true

            topRightControlsStack.axis = .horizontal
            topRightControlsStack.spacing = isCompactHudWidth ? 3.0 : 6.0
            topRightGlassCapsule.cornerRadius = 20.0
            NSLayoutConstraint.activate(topRightHorizontalConstraints)

            lockPhysicalLeadingConstraint?.constant = CGFloat(spec.leftEdgeButtonLeading)
            lockPhysicalLeadingConstraint?.isActive = true
            lockDefaultCenterYConstraint?.isActive = true

            aiPhysicalTrailingConstraint?.constant = -CGFloat(spec.rightEdgeButtonTrailing)
            aiPhysicalTrailingConstraint?.isActive = true
            aiDefaultCenterYToLockConstraint?.isActive = true

            bottomBarPhysicalLeadingConstraint?.constant = CGFloat(spec.bottomBarLeading)
            bottomBarPhysicalTrailingConstraint?.constant = -CGFloat(spec.bottomBarTrailing)
            bottomBarPhysicalBottomConstraint?.constant = -CGFloat(spec.bottomBarBottom)
            bottomBarPhysicalLeadingConstraint?.isActive = true
            bottomBarPhysicalTrailingConstraint?.isActive = true
            bottomBarPhysicalBottomConstraint?.isActive = true

        case .duoOuterLandscapeTopLeftCamera:
            // Req #5 (Folded Outer Landscape, camera top-left):
            // - Back button detached & stacked vertically above Lock hugging left edge (`16pt`)
            // - Top-right 3 buttons fused into 1 circular More button stacked vertically above AI hugging right edge (`16pt`)
            //   at identical Y coordinates (symmetric left/right pairs)
            // - Bottom progress bar elongated with EQUAL physical left & right margins (`20pt / 20pt`)
            topHudPhysicalTopConstraint?.constant = CGFloat(max(8.0, spec.topPrimaryRowCenterY - 20.0))
            topHudPhysicalLeadingConstraint?.constant = CGFloat(spec.topHudLeading)
            topHudPhysicalTrailingConstraint?.constant = -CGFloat(spec.topHudTrailing)
            topHudPhysicalTopConstraint?.isActive = true
            topHudPhysicalLeadingConstraint?.isActive = true
            topHudPhysicalTrailingConstraint?.isActive = true

            backWidthConstraint?.constant = 44.0
            backHeightConstraint?.constant = 44.0
            backButtonGlass.cornerRadius = 22.0
            backDetachedLeadingConstraint?.constant = CGFloat(spec.leftEdgeButtonLeading)
            backDetachedCenterYConstraint?.constant = CGFloat(spec.symmetricSidePairTopCenterY)
            backDetachedLeadingConstraint?.isActive = true
            backDetachedCenterYConstraint?.isActive = true

            topTitleDetachedLeadingConstraint?.isActive = true
            topTitleTrailingToRowConstraint?.isActive = true

            // Keep hidden topRightGlassCapsule safely constrained in horizontal form to avoid layout ambiguity
            topRightControlsStack.axis = .horizontal
            topRightGlassCapsule.cornerRadius = 20.0
            NSLayoutConstraint.activate(topRightHorizontalConstraints)

            mergedTopRightTrailingConstraint?.constant = -CGFloat(spec.rightEdgeButtonTrailing)
            mergedTopRightCenterYConstraint?.constant = CGFloat(spec.symmetricSidePairTopCenterY)

            lockPhysicalLeadingConstraint?.constant = CGFloat(spec.leftEdgeButtonLeading)
            lockPhysicalLeadingConstraint?.isActive = true
            lockSymmetricPairCenterYConstraint?.constant = CGFloat(spec.symmetricSidePairBottomCenterY)
            lockSymmetricPairCenterYConstraint?.isActive = true

            aiPhysicalTrailingConstraint?.constant = -CGFloat(spec.rightEdgeButtonTrailing)
            aiPhysicalTrailingConstraint?.isActive = true
            aiDefaultCenterYToLockConstraint?.isActive = true

            bottomBarPhysicalLeadingConstraint?.constant = CGFloat(spec.bottomBarLeading)
            bottomBarPhysicalTrailingConstraint?.constant = -CGFloat(spec.bottomBarTrailing)
            bottomBarPhysicalBottomConstraint?.constant = -CGFloat(spec.bottomBarBottom)
            bottomBarPhysicalLeadingConstraint?.isActive = true
            bottomBarPhysicalTrailingConstraint?.isActive = true
            bottomBarPhysicalBottomConstraint?.isActive = true
        }
        resetBottomActionsScrollOriginIfNeeded()
    }

    private func reparentSubtitleAndDanmakuForPresentationMode(
        isPortraitHorizontalStage: Bool,
        snapshot: MarcoPostureSnapshot? = nil
    ) {
        let resolvedSnapshot = snapshot ?? activePostureSnapshot ?? resolvedPostureSnapshot()

        // 1. Danmaku view placement: strictly below 16:9 stage in Portrait Cinema,
        //    and strictly bounded inside `stageContainer` (`topCinemaPaneRect`) in Tabletop / Landscape.
        let targetDanmakuHost: UIView = isPortraitHorizontalStage ? portraitSubtitleDanmakuDeck : stageContainer
        let targetDanmakuTop: CGFloat = isHudVisible ? (resolvedSnapshot.isDuoTabletop ? 58 : 88) : 12
        if danmakuView.superview !== targetDanmakuHost || danmakuConstraints.isEmpty {
            NSLayoutConstraint.deactivate(danmakuConstraints)
            danmakuConstraints.removeAll()
            danmakuTopConstraint = nil
            danmakuView.removeFromSuperview()
            danmakuView.translatesAutoresizingMaskIntoConstraints = false
            targetDanmakuHost.addSubview(danmakuView)

            if isPortraitHorizontalStage {
                let c = [
                    danmakuView.topAnchor.constraint(equalTo: portraitSubtitleDanmakuDeck.topAnchor, constant: 4),
                    danmakuView.leadingAnchor.constraint(equalTo: portraitSubtitleDanmakuDeck.leadingAnchor),
                    danmakuView.trailingAnchor.constraint(equalTo: portraitSubtitleDanmakuDeck.trailingAnchor),
                    danmakuView.bottomAnchor.constraint(equalTo: portraitSubtitleDanmakuDeck.bottomAnchor, constant: -4),
                ]
                danmakuConstraints = c
                NSLayoutConstraint.activate(c)
            } else {
                let topC = danmakuView.topAnchor.constraint(
                    equalTo: view.safeAreaLayoutGuide.topAnchor,
                    constant: targetDanmakuTop
                )
                topC.priority = UILayoutPriority(999)
                danmakuTopConstraint = topC
                let c = [
                    topC,
                    danmakuView.leadingAnchor.constraint(equalTo: stageContainer.leadingAnchor),
                    danmakuView.trailingAnchor.constraint(equalTo: stageContainer.trailingAnchor),
                    danmakuView.bottomAnchor.constraint(equalTo: stageContainer.bottomAnchor, constant: -8),
                ]
                danmakuConstraints = c
                NSLayoutConstraint.activate(c)
            }
        } else if !isPortraitHorizontalStage {
            danmakuTopConstraint?.constant = targetDanmakuTop
        }

        // 2. Subtitle placement: inside dedicated lower deck in Portrait Cinema;
        //    in Tabletop / Book / Landscape anchored strictly via `DuoPostureLayoutMath.subtitleSafeBottomOffset`
        //    plus the user's vertical offset preference.
        let targetSubHost: UIView = isPortraitHorizontalStage ? portraitSubtitleDanmakuDeck : view
        let safeBottomOffset = CGFloat(
            DuoPostureLayoutMath.subtitleSafeBottomOffset(
                for: resolvedSnapshot.metrics,
                safeAreaBottom: Double(view.safeAreaInsets.bottom),
                isHudVisible: isHudVisible
            )
        )
        let targetSubBottomConstant = effectiveSubtitleBottomConstant(
            baseSafeOffset: safeBottomOffset,
            isPortraitDeck: isPortraitHorizontalStage
        )
        if subtitleBackdropView.superview !== targetSubHost || subtitleConstraints.isEmpty {
            NSLayoutConstraint.deactivate(subtitleConstraints)
            subtitleConstraints.removeAll()
            subtitleBottomConstraint = nil
            subtitleBackdropView.removeFromSuperview()
            subtitleBackdropView.translatesAutoresizingMaskIntoConstraints = false
            if isPortraitHorizontalStage {
                portraitSubtitleDanmakuDeck.addSubview(subtitleBackdropView)
                let subBottom = subtitleBackdropView.bottomAnchor.constraint(
                    equalTo: portraitSubtitleDanmakuDeck.bottomAnchor,
                    constant: targetSubBottomConstant
                )
                subtitleBottomConstraint = subBottom
                let c = [
                    subtitleBackdropView.centerXAnchor.constraint(equalTo: portraitSubtitleDanmakuDeck.centerXAnchor),
                    subtitleBackdropView.widthAnchor.constraint(
                        lessThanOrEqualTo: portraitSubtitleDanmakuDeck.widthAnchor,
                        constant: -28
                    ),
                    subBottom,
                ]
                subtitleConstraints = c
                NSLayoutConstraint.activate(c)
            } else {
                view.insertSubview(subtitleBackdropView, belowSubview: hudContainerView)
                let subBottom = subtitleBackdropView.bottomAnchor.constraint(
                    equalTo: view.safeAreaLayoutGuide.bottomAnchor,
                    constant: targetSubBottomConstant
                )
                subtitleBottomConstraint = subBottom
                let c = [
                    subtitleBackdropView.centerXAnchor.constraint(equalTo: view.centerXAnchor),
                    subtitleBackdropView.widthAnchor.constraint(
                        lessThanOrEqualTo: view.safeAreaLayoutGuide.widthAnchor,
                        constant: -48
                    ),
                    subBottom,
                ]
                subtitleConstraints = c
                NSLayoutConstraint.activate(c)
            }
        } else {
            subtitleBottomConstraint?.constant = targetSubBottomConstant
        }
        subtitleBackdropView.alpha = 1.0
        if isPortraitHorizontalStage {
            portraitSubtitleDanmakuDeck.alpha = 1.0
        }
    }

    private func effectiveSubtitleBottomConstant(
        baseSafeOffset: CGFloat,
        isPortraitDeck: Bool
    ) -> CGFloat {
        let userOffset = CGFloat(PlaybackPreferences.clampSubtitleBottomOffset(subtitleBottomOffsetPt))
        if abs(userOffset) < 0.01 {
            return isPortraitDeck ? -10.0 : -baseSafeOffset
        }
        if isPortraitDeck {
            let maxLift = max(160.0, view.bounds.height * 0.65)
            let clamped = min(max(10.0 + userOffset, -24.0), maxLift)
            return -clamped
        }
        let usableHeight = max(
            baseSafeOffset + 120.0,
            view.bounds.height - view.safeAreaInsets.top - view.safeAreaInsets.bottom - 56.0
        )
        let clamped = min(max(baseSafeOffset + userOffset, 4.0), usableHeight)
        return -clamped
    }

    // MARK: - UI Hierarchy Construction

    private func buildHierarchy() {
        // 0. Portrait Cinema Ambient Glow Layer (visible in `.portraitCinema`)
        portraitAmbientGlowView.translatesAutoresizingMaskIntoConstraints = false
        portraitAmbientGlowView.configureStudioRadialBackdrop(animated: false)
        portraitAmbientGlowView.isHidden = (presentationMode != .portraitCinema)
        view.addSubview(portraitAmbientGlowView)
        NSLayoutConstraint.activate([
            portraitAmbientGlowView.topAnchor.constraint(equalTo: view.topAnchor),
            portraitAmbientGlowView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            portraitAmbientGlowView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            portraitAmbientGlowView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])

        // 1. Video stage container (Shared Session AVPlayerLayer + Metal libmpv + Demo Preview Stage)
        stageContainer.translatesAutoresizingMaskIntoConstraints = false
        stageContainer.backgroundColor = .black
        stageContainer.clipsToBounds = true
        view.addSubview(stageContainer)

        let initialHeight = max(220.0, view.bounds.height > 0 ? view.bounds.height : UIScreen.main.bounds.height)
        let sTop = stageContainer.topAnchor.constraint(equalTo: view.topAnchor, constant: 0)
        let sHeight = stageContainer.heightAnchor.constraint(equalToConstant: initialHeight)
        stageTopConstraint = sTop
        stageHeightConstraint = sHeight

        NSLayoutConstraint.activate([
            sTop,
            stageContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            stageContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            sHeight,
        ])

        videoSurfaceHostView.translatesAutoresizingMaskIntoConstraints = false
        videoSurfaceHostView.backgroundColor = .black
        stageContainer.addSubview(videoSurfaceHostView)
        NSLayoutConstraint.activate([
            videoSurfaceHostView.topAnchor.constraint(equalTo: stageContainer.topAnchor),
            videoSurfaceHostView.leadingAnchor.constraint(equalTo: stageContainer.leadingAnchor),
            videoSurfaceHostView.trailingAnchor.constraint(equalTo: stageContainer.trailingAnchor),
            videoSurfaceHostView.bottomAnchor.constraint(equalTo: stageContainer.bottomAnchor),
        ])
        playbackSession.attachStage(to: videoSurfaceHostView)

        demoBackdropView.translatesAutoresizingMaskIntoConstraints = false
        demoBackdropView.isHidden = !context.demoPreviewMode
        stageContainer.addSubview(demoBackdropView)
        NSLayoutConstraint.activate([
            demoBackdropView.topAnchor.constraint(equalTo: stageContainer.topAnchor),
            demoBackdropView.leadingAnchor.constraint(equalTo: stageContainer.leadingAnchor),
            demoBackdropView.trailingAnchor.constraint(equalTo: stageContainer.trailingAnchor),
            demoBackdropView.bottomAnchor.constraint(equalTo: stageContainer.bottomAnchor),
        ])

        // 2. Gesture capture overlay above video and beneath interactive HUD
        gestureOverlayView.translatesAutoresizingMaskIntoConstraints = false
        gestureOverlayView.backgroundColor = .clear
        view.addSubview(gestureOverlayView)
        NSLayoutConstraint.activate([
            gestureOverlayView.topAnchor.constraint(equalTo: view.topAnchor),
            gestureOverlayView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            gestureOverlayView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            gestureOverlayView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])

        // 3. Dedicated Non-Overlapping Portrait Subtitle & Danmaku Deck (strictly below 16:9 stage)
        portraitSubtitleDanmakuDeck.translatesAutoresizingMaskIntoConstraints = false
        portraitSubtitleDanmakuDeck.backgroundColor = .clear
        portraitSubtitleDanmakuDeck.clipsToBounds = false
        portraitSubtitleDanmakuDeck.isUserInteractionEnabled = false
        portraitSubtitleDanmakuDeck.isHidden = true
        portraitSubtitleDanmakuDeck.accessibilityIdentifier = "marco.player.portrait_subtitle_danmaku_deck"
        view.addSubview(portraitSubtitleDanmakuDeck)

        // 4. Cinema pure-text borderless subtitle overlay (transparent container, no backdrop box)
        subtitleBackdropView.translatesAutoresizingMaskIntoConstraints = false
        subtitleBackdropView.backgroundColor = .clear
        subtitleBackdropView.layer.cornerRadius = 0
        subtitleBackdropView.isHidden = true
        subtitleBackdropView.isUserInteractionEnabled = false

        subtitleLabel.translatesAutoresizingMaskIntoConstraints = false
        subtitleLabel.backgroundColor = .clear
        subtitleLabel.font = UIFont.systemFont(
            ofSize: CGFloat(PlaybackPreferences.clampSubtitleFontSize(subtitleFontSize)),
            weight: .semibold
        )
        subtitleLabel.textColor = .white
        subtitleLabel.textAlignment = .center
        subtitleLabel.numberOfLines = 4
        subtitleLabel.shadowColor = nil
        subtitleBackdropView.addSubview(subtitleLabel)
        NSLayoutConstraint.activate([
            subtitleLabel.topAnchor.constraint(equalTo: subtitleBackdropView.topAnchor, constant: 2),
            subtitleLabel.bottomAnchor.constraint(equalTo: subtitleBackdropView.bottomAnchor, constant: -2),
            subtitleLabel.leadingAnchor.constraint(equalTo: subtitleBackdropView.leadingAnchor, constant: 6),
            subtitleLabel.trailingAnchor.constraint(equalTo: subtitleBackdropView.trailingAnchor, constant: -6),
        ])

        // 4.5. Touch-passthrough Transparent ClearLogo Title Overlay (strictly above stage & gestureOverlay, below HUD)
        clearLogoOverlayImageView.isUserInteractionEnabled = false
        clearLogoOverlayImageView.contentMode = .scaleAspectFit
        clearLogoOverlayImageView.clipsToBounds = false
        clearLogoOverlayImageView.isHidden = true
        clearLogoOverlayImageView.alpha = 0.0
        clearLogoOverlayImageView.accessibilityIdentifier = "marco.player.clear_logo_overlay"
        clearLogoOverlayImageView.layer.shadowColor = UIColor.black.cgColor
        clearLogoOverlayImageView.layer.shadowOpacity = 0.55
        clearLogoOverlayImageView.layer.shadowRadius = 6
        clearLogoOverlayImageView.layer.shadowOffset = CGSize(width: 0, height: 2)
        view.addSubview(clearLogoOverlayImageView)

        // 5. Airy Borderless Gradient Scrims & HUD Container (爱优腾 low-obstruction cinema style)
        topScrimLayer.colors = [
            UIColor.black.withAlphaComponent(0.62).cgColor,
            UIColor.black.withAlphaComponent(0.24).cgColor,
            UIColor.clear.cgColor,
        ]
        topScrimLayer.locations = [0.0, 0.54, 1.0]
        bottomScrimLayer.colors = [
            UIColor.clear.cgColor,
            UIColor.black.withAlphaComponent(0.26).cgColor,
            UIColor.black.withAlphaComponent(0.68).cgColor,
        ]
        bottomScrimLayer.locations = [0.0, 0.46, 1.0]

        hudContainerView.translatesAutoresizingMaskIntoConstraints = false
        hudContainerView.backgroundColor = .clear
        hudContainerView.layer.allowsGroupOpacity = false
        hudContainerView.layer.addSublayer(topScrimLayer)
        hudContainerView.layer.addSublayer(bottomScrimLayer)
        view.addSubview(hudContainerView)
        NSLayoutConstraint.activate([
            hudContainerView.topAnchor.constraint(equalTo: view.topAnchor),
            hudContainerView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            hudContainerView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            hudContainerView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])

        buildTopHudBar()
        buildCenterTransportControls()
        buildBottomHudBar()
        buildFloatingOverlays()

        // Portrait Subtitle/Danmaku Deck sits strictly between stage bottom and bottom HUD bar
        // (activated ONLY in Portrait Cinema horizontal-video mode so Landscape Cinema bottomBarSurface is never pushed off-screen)
        let deckBottomEqual = portraitSubtitleDanmakuDeck.bottomAnchor.constraint(
            equalTo: bottomBarSurface.topAnchor,
            constant: -8
        )
        deckBottomEqual.priority = .defaultHigh
        portraitDeckConstraints = [
            portraitSubtitleDanmakuDeck.topAnchor.constraint(equalTo: stageContainer.bottomAnchor, constant: 46),
            portraitSubtitleDanmakuDeck.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor),
            portraitSubtitleDanmakuDeck.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor),
            deckBottomEqual,
            portraitSubtitleDanmakuDeck.bottomAnchor.constraint(lessThanOrEqualTo: bottomBarSurface.topAnchor, constant: -8),
        ]

        // Prominent "横屏全屏" Liquid Glass button docked cleanly below 16:9 stage in Portrait Cinema
        portraitToLandscapeButton.translatesAutoresizingMaskIntoConstraints = false
        portraitToLandscapeButton.accessibilityIdentifier = "marco.player.portrait_to_landscape_button"
        portraitToLandscapeButton.accessibilityLabel = "横屏全屏"
        portraitToLandscapeButton.isHidden = (presentationMode != .portraitCinema)
        portraitToLandscapeButton.addTarget(self, action: #selector(handlePortraitToLandscapeTapped), for: .touchUpInside)
        hudContainerView.addSubview(portraitToLandscapeButton)
        portraitBelowStageButtonConstraints = [
            portraitToLandscapeButton.topAnchor.constraint(equalTo: stageContainer.bottomAnchor, constant: 10),
            portraitToLandscapeButton.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
        ]
        portraitOverlayButtonConstraints = [
            portraitToLandscapeButton.bottomAnchor.constraint(equalTo: bottomBarSurface.topAnchor, constant: -12),
            portraitToLandscapeButton.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
        ]
        NSLayoutConstraint.activate(portraitOverlayButtonConstraints)

        danmakuView.isHidden = context.isLive || !danmakuView.isDanmakuEnabled
        reparentSubtitleAndDanmakuForPresentationMode(isPortraitHorizontalStage: false)
    }

    private var isCompactHudWidth: Bool {
        if traitCollection.horizontalSizeClass == .compact {
            return true
        }
        if traitCollection.horizontalSizeClass == .regular {
            return false
        }
        let width = view.bounds.width > 0 ? view.bounds.width : UIScreen.main.bounds.width
        return width < 520
    }

    private func buildTopHudBar() {
        topHudContainer.translatesAutoresizingMaskIntoConstraints = false
        topHudContainer.backgroundColor = .clear
        hudContainerView.addSubview(topHudContainer)

        topPrimaryRow.translatesAutoresizingMaskIntoConstraints = false
        topPrimaryRow.backgroundColor = .clear
        topHudContainer.addSubview(topPrimaryRow)

        // Row 1 Left: standalone circular Liquid Glass Back button (hosted in `hudContainerView` so Req #5 can
        // detach and stack it vertically above `lockToggleButton` hugging the left edge without clipping).
        backButtonGlass.translatesAutoresizingMaskIntoConstraints = false
        hudContainerView.addSubview(backButtonGlass)

        closeButton.backgroundColor = .clear
        closeButton.accessibilityIdentifier = "marco.player.back_button"
        closeButton.accessibilityLabel = "返回"
        closeButton.addTarget(self, action: #selector(handleCloseTapped), for: .touchUpInside)
        backButtonGlass.contentView.addSubview(closeButton)

        // Row 1 Center: optional 28x28 LiveStationBadgeView + prominent 18.5pt bold title
        liveStationBadgeView.translatesAutoresizingMaskIntoConstraints = false
        liveStationBadgeView.isHidden = !context.isLive

        titleLabel.font = UIFont.systemFont(ofSize: 18.5, weight: .bold)
        titleLabel.textColor = .white
        titleLabel.numberOfLines = 1
        titleLabel.lineBreakMode = .byTruncatingTail
        titleLabel.shadowColor = UIColor.black.withAlphaComponent(0.75)
        titleLabel.shadowOffset = CGSize(width: 0, height: 1)
        titleLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        titleLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)

        topTitleRowStack.translatesAutoresizingMaskIntoConstraints = false
        topTitleRowStack.axis = .horizontal
        topTitleRowStack.alignment = .center
        topTitleRowStack.spacing = 8
        topTitleRowStack.addArrangedSubview(liveStationBadgeView)
        topTitleRowStack.addArrangedSubview(titleLabel)
        topTitleRowStack.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        topTitleRowStack.setContentHuggingPriority(.defaultLow, for: .horizontal)
        topPrimaryRow.addSubview(topTitleRowStack)

        // Row 1 Right: Liquid Glass Capsule with STRICTLY 3 buttons (Download / Favorite / Unified Cast)
        // Hosted directly in `hudContainerView` so Req #3 & #4a can orient it vertically along the right 48pt axis.
        topRightGlassCapsule.translatesAutoresizingMaskIntoConstraints = false
        topRightGlassCapsule.accessibilityIdentifier = "marco.player.top_right_capsule"
        hudContainerView.addSubview(topRightGlassCapsule)

        // Req #5: Merged right-edge circular More button (fuses Download / Favorite / Cast) when camera is top-left on Duo Outer Landscape.
        mergedTopRightMoreButton.translatesAutoresizingMaskIntoConstraints = false
        mergedTopRightMoreButton.accessibilityIdentifier = "marco.player.merged_top_right_more_button"
        mergedTopRightMoreButton.accessibilityLabel = "更多快捷操作"
        mergedTopRightMoreButton.applyLiquidGlassCircleAppearance(isAccent: false)
        mergedTopRightMoreButton.showsMenuAsPrimaryAction = true
        mergedTopRightMoreButton.onMenuWillDisplay = { [weak self] in self?.handleHudMenuWillDisplay() }
        mergedTopRightMoreButton.onMenuWillEnd = { [weak self] in self?.handleHudMenuWillEnd() }
        mergedTopRightMoreButton.isHidden = true
        mergedTopRightMoreButton.alpha = 0.0
        hudContainerView.addSubview(mergedTopRightMoreButton)

        topDownloadButton.backgroundColor = .clear
        topDownloadButton.accessibilityIdentifier = "marco.player.top.download"
        topDownloadButton.accessibilityLabel = "离线下载"
        topDownloadButton.addTarget(self, action: #selector(handleTopDownloadTapped), for: .touchUpInside)
        topDownloadButton.isHidden = context.isLive

        topFavoriteButton.backgroundColor = .clear
        topFavoriteButton.accessibilityIdentifier = "marco.player.top.favorite"
        topFavoriteButton.accessibilityLabel = "收藏"
        topFavoriteButton.addTarget(self, action: #selector(handleTopFavoriteTapped), for: .touchUpInside)
        topFavoriteButton.isHidden = context.isLive

        topCastButton.backgroundColor = .clear
        topCastButton.accessibilityIdentifier = "marco.player.top.cast"
        topCastButton.accessibilityLabel = "投屏"
        topCastButton.showsMenuAsPrimaryAction = true
        topCastButton.onMenuWillDisplay = { [weak self] in self?.handleHudMenuWillDisplay() }
        topCastButton.onMenuWillEnd = { [weak self] in self?.handleHudMenuWillEnd() }

        topRightControlsStack.translatesAutoresizingMaskIntoConstraints = false
        topRightControlsStack.axis = .horizontal
        topRightControlsStack.alignment = .center
        topRightControlsStack.distribution = .fill
        topRightControlsStack.spacing = 4
        topRightControlsStack.setContentCompressionResistancePriority(.required, for: .horizontal)
        topRightControlsStack.setContentHuggingPriority(.required, for: .horizontal)
        for item in [topDownloadButton, topFavoriteButton, topCastButton] {
            item.setContentCompressionResistancePriority(.required, for: .horizontal)
            item.setContentHuggingPriority(.required, for: .horizontal)
            topRightControlsStack.addArrangedSubview(item)
        }
        topRightGlassCapsule.contentView.addSubview(topRightControlsStack)

        // Row 2: High-contrast Decoded Spec Badge Bar directly beneath title
        specBadgeScrollView.translatesAutoresizingMaskIntoConstraints = false
        specBadgeScrollView.accessibilityIdentifier = "marco.player.spec_bar"
        specBadgeScrollView.showsHorizontalScrollIndicator = false
        specBadgeScrollView.alwaysBounceHorizontal = false
        specBadgeScrollView.contentInsetAdjustmentBehavior = .never
        specBadgeScrollView.delaysContentTouches = false
        specBadgeScrollView.clipsToBounds = true
        topHudContainer.addSubview(specBadgeScrollView)

        specBadgeStackView.translatesAutoresizingMaskIntoConstraints = false
        specBadgeStackView.axis = .horizontal
        specBadgeStackView.alignment = .center
        specBadgeStackView.spacing = 9
        specBadgeScrollView.addSubview(specBadgeStackView)

        resolutionBadgePill.accessibilityIdentifier = "marco.player.resolution_badge"
        dolbyBadgePill.accessibilityIdentifier = "marco.player.dolby_badge"
        audioSpecBadgePill.accessibilityIdentifier = "marco.player.audio_badge"
        audioChannelsBadgePill.accessibilityIdentifier = "marco.player.audio_channels_badge"
        codecSpecBadgePill.accessibilityIdentifier = "marco.player.codec_badge"
        sourceSpecBadgePill.accessibilityIdentifier = "marco.player.source_badge"
        containerSpecBadgePill.accessibilityIdentifier = "marco.player.container_badge"
        fpsSpecBadgePill.accessibilityIdentifier = "marco.player.fps_badge"
        strategyBadgeButton.accessibilityIdentifier = "marco.player.strategy_badge"
        strategyBadgeButton.showsMenuAsPrimaryAction = true
        strategyBadgeButton.onMenuWillDisplay = { [weak self] in self?.handleHudMenuWillDisplay() }
        strategyBadgeButton.onMenuWillEnd = { [weak self] in self?.handleHudMenuWillEnd() }

        livePulseBadgeView.isHidden = !context.isLive
        resolutionBadgePill.isHidden = true
        dolbyBadgePill.isHidden = true
        audioSpecBadgePill.isHidden = true
        audioChannelsBadgePill.isHidden = true
        codecSpecBadgePill.isHidden = true
        sourceSpecBadgePill.isHidden = true
        containerSpecBadgePill.isHidden = true
        fpsSpecBadgePill.isHidden = true
        liveEpgInlinePill.isHidden = true

        for badge in [
            livePulseBadgeView,
            resolutionBadgePill,
            dolbyBadgePill,
            audioSpecBadgePill,
            audioChannelsBadgePill,
            codecSpecBadgePill,
            sourceSpecBadgePill,
            containerSpecBadgePill,
            fpsSpecBadgePill,
            strategyBadgeButton,
            liveEpgInlinePill,
        ] {
            badge.translatesAutoresizingMaskIntoConstraints = false
            badge.setContentCompressionResistancePriority(.required, for: .horizontal)
            badge.setContentHuggingPriority(.required, for: .horizontal)
            specBadgeStackView.addArrangedSubview(badge)
        }

        let topHudTop = topHudContainer.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 8)
        let topHudLeading = topHudContainer.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 14)
        let topHudTrailing = topHudContainer.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -14)
        let topHudPhysTop = topHudContainer.topAnchor.constraint(equalTo: view.topAnchor, constant: 28)
        let topHudPhysLeading = topHudContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 20)
        let topHudPhysTrailing = topHudContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -88)
        let specTop = specBadgeScrollView.topAnchor.constraint(equalTo: topPrimaryRow.bottomAnchor, constant: 6)
        topHudTopConstraint = topHudTop
        topHudLeadingConstraint = topHudLeading
        topHudTrailingConstraint = topHudTrailing
        topHudPhysicalTopConstraint = topHudPhysTop
        topHudPhysicalLeadingConstraint = topHudPhysLeading
        topHudPhysicalTrailingConstraint = topHudPhysTrailing
        specBadgeTopConstraint = specTop

        let backInRowLead = backButtonGlass.leadingAnchor.constraint(equalTo: topPrimaryRow.leadingAnchor)
        let backInRowCY = backButtonGlass.centerYAnchor.constraint(equalTo: topPrimaryRow.centerYAnchor)
        let backDetachedLead = backButtonGlass.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16)
        let backDetachedCY = backButtonGlass.centerYAnchor.constraint(equalTo: view.topAnchor, constant: 160)
        let backW = backButtonGlass.widthAnchor.constraint(equalToConstant: 40)
        let backH = backButtonGlass.heightAnchor.constraint(equalToConstant: 40)
        backInTopRowLeadingConstraint = backInRowLead
        backInTopRowCenterYConstraint = backInRowCY
        backDetachedLeadingConstraint = backDetachedLead
        backDetachedCenterYConstraint = backDetachedCY
        backWidthConstraint = backW
        backHeightConstraint = backH

        let titleAttachedLead = topTitleRowStack.leadingAnchor.constraint(equalTo: topPrimaryRow.leadingAnchor, constant: 50)
        let titleDetachedLead = topTitleRowStack.leadingAnchor.constraint(equalTo: topPrimaryRow.leadingAnchor)
        let titleTrailCapsule = topTitleRowStack.trailingAnchor.constraint(lessThanOrEqualTo: topRightGlassCapsule.leadingAnchor, constant: -10)
        let titleTrailRow = topTitleRowStack.trailingAnchor.constraint(lessThanOrEqualTo: topPrimaryRow.trailingAnchor)
        topTitleAttachedLeadingConstraint = titleAttachedLead
        topTitleDetachedLeadingConstraint = titleDetachedLead
        topTitleTrailingToCapsuleConstraint = titleTrailCapsule
        topTitleTrailingToRowConstraint = titleTrailRow

        let topRightHorizConstraints: [NSLayoutConstraint] = [
            topRightGlassCapsule.trailingAnchor.constraint(equalTo: topPrimaryRow.trailingAnchor),
            topRightGlassCapsule.centerYAnchor.constraint(equalTo: topPrimaryRow.centerYAnchor),
            topRightGlassCapsule.heightAnchor.constraint(equalToConstant: 40),
            topRightControlsStack.leadingAnchor.constraint(equalTo: topRightGlassCapsule.contentView.leadingAnchor, constant: 6),
            topRightControlsStack.trailingAnchor.constraint(equalTo: topRightGlassCapsule.contentView.trailingAnchor, constant: -6),
            topRightControlsStack.centerYAnchor.constraint(equalTo: topRightGlassCapsule.contentView.centerYAnchor),
        ]
        topRightHorizontalConstraints = topRightHorizConstraints

        let verticalCenterX = topRightGlassCapsule.centerXAnchor.constraint(equalTo: view.trailingAnchor, constant: -48)
        let verticalTop = topRightGlassCapsule.topAnchor.constraint(equalTo: view.topAnchor, constant: 136)
        let verticalWidth = topRightGlassCapsule.widthAnchor.constraint(equalToConstant: 52)
        topRightVerticalCenterXConstraint = verticalCenterX
        topRightVerticalTopConstraint = verticalTop
        topRightVerticalWidthConstraint = verticalWidth
        topRightVerticalConstraints = [
            verticalCenterX,
            verticalTop,
            verticalWidth,
            topRightControlsStack.topAnchor.constraint(equalTo: topRightGlassCapsule.contentView.topAnchor, constant: 8),
            topRightControlsStack.bottomAnchor.constraint(equalTo: topRightGlassCapsule.contentView.bottomAnchor, constant: -8),
            topRightControlsStack.centerXAnchor.constraint(equalTo: topRightGlassCapsule.contentView.centerXAnchor),
        ]

        let mergedTrailing = mergedTopRightMoreButton.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16)
        let mergedCenterY = mergedTopRightMoreButton.centerYAnchor.constraint(equalTo: view.topAnchor, constant: 160)
        mergedTopRightTrailingConstraint = mergedTrailing
        mergedTopRightCenterYConstraint = mergedCenterY

        let titleBookMax = topTitleRowStack.trailingAnchor.constraint(lessThanOrEqualTo: view.leadingAnchor, constant: 443.0)
        titleBookMax.priority = .required
        let specBookMax = specBadgeScrollView.trailingAnchor.constraint(lessThanOrEqualTo: view.leadingAnchor, constant: 443.0)
        specBookMax.priority = .required
        topTitleBookMaxTrailingConstraint = titleBookMax
        specBadgeBookMaxTrailingConstraint = specBookMax

        let specDefaultTrailing = specBadgeScrollView.trailingAnchor.constraint(equalTo: topHudContainer.trailingAnchor)
        specDefaultTrailing.priority = .defaultHigh

        NSLayoutConstraint.activate([
            topHudTop,
            topHudLeading,
            topHudTrailing,

            topPrimaryRow.topAnchor.constraint(equalTo: topHudContainer.topAnchor),
            topPrimaryRow.leadingAnchor.constraint(equalTo: topHudContainer.leadingAnchor),
            topPrimaryRow.trailingAnchor.constraint(equalTo: topHudContainer.trailingAnchor),
            topPrimaryRow.heightAnchor.constraint(equalToConstant: 40),

            backInRowLead,
            backInRowCY,
            backW,
            backH,

            closeButton.centerXAnchor.constraint(equalTo: backButtonGlass.contentView.centerXAnchor),
            closeButton.centerYAnchor.constraint(equalTo: backButtonGlass.contentView.centerYAnchor),

            liveStationBadgeView.widthAnchor.constraint(equalToConstant: 28),
            liveStationBadgeView.heightAnchor.constraint(equalToConstant: 28),

            titleAttachedLead,
            titleTrailCapsule,
            topTitleRowStack.centerYAnchor.constraint(equalTo: topPrimaryRow.centerYAnchor),

            mergedTrailing,
            mergedCenterY,

            specTop,
            specBadgeScrollView.leadingAnchor.constraint(equalTo: topTitleRowStack.leadingAnchor),
            specDefaultTrailing,
            specBadgeScrollView.heightAnchor.constraint(equalToConstant: 24),
            specBadgeScrollView.bottomAnchor.constraint(equalTo: topHudContainer.bottomAnchor),

            specBadgeStackView.topAnchor.constraint(equalTo: specBadgeScrollView.contentLayoutGuide.topAnchor),
            specBadgeStackView.bottomAnchor.constraint(equalTo: specBadgeScrollView.contentLayoutGuide.bottomAnchor),
            specBadgeStackView.leadingAnchor.constraint(equalTo: specBadgeScrollView.contentLayoutGuide.leadingAnchor),
            specBadgeStackView.trailingAnchor.constraint(equalTo: specBadgeScrollView.contentLayoutGuide.trailingAnchor),
            specBadgeStackView.heightAnchor.constraint(equalTo: specBadgeScrollView.frameLayoutGuide.heightAnchor),
        ] + topRightHorizConstraints)

        updateSpecBadgesUI()
    }

    private func updateResponsiveHudMetrics(force: Bool = false) {
        let isCompact = isCompactHudWidth
        if !force && lastCompactHudLayout == isCompact {
            return
        }
        lastCompactHudLayout = isCompact
        if activeDuoHudMode == .duoRightVerticalAxis {
            topRightControlsStack.spacing = 8
        } else {
            topRightControlsStack.spacing = isCompact ? 3 : 6
        }
        bottomActionsStack.spacing = isCompact ? 6 : 10

        for pill in vodToolbarButtonsById.values {
            pill.setCompactMode(isCompact)
        }
        for pill in [
            nextEpisodeButton,
            linesButton,
            prevChannelButton,
            nextChannelButton,
            channelListButton,
            liveEpgSheetButton,
            liveAspectButton,
            portraitToLandscapeButton,
        ] {
            pill.setCompactMode(isCompact)
        }
        updateEngineBadge(animated: false)
    }

    private func buildCenterTransportControls() {
        skipBackwardButton.addTarget(self, action: #selector(handleSkipBackward15), for: .touchUpInside)
        centerPlayPauseButton.addTarget(self, action: #selector(handlePlayPauseTapped), for: .touchUpInside)
        skipForwardButton.addTarget(self, action: #selector(handleSkipForward15), for: .touchUpInside)

        skipBackwardButton.isHidden = context.isLive
        skipForwardButton.isHidden = context.isLive

        centerTransportStack.translatesAutoresizingMaskIntoConstraints = false
        centerTransportStack.axis = .horizontal
        centerTransportStack.alignment = .center
        centerTransportStack.spacing = 28
        centerTransportStack.addArrangedSubview(skipBackwardButton)
        centerTransportStack.addArrangedSubview(centerPlayPauseButton)
        centerTransportStack.addArrangedSubview(skipForwardButton)
        hudContainerView.addSubview(centerTransportStack)

        let defaultCenterY = centerTransportStack.centerYAnchor.constraint(equalTo: stageContainer.centerYAnchor)
        let tabletopCenterY = centerTransportStack.centerYAnchor.constraint(equalTo: view.topAnchor, constant: 0)
        tabletopCenterY.priority = UILayoutPriority(999)
        centerTransportDefaultCenterYConstraint = defaultCenterY
        centerTransportTabletopCenterYConstraint = tabletopCenterY

        NSLayoutConstraint.activate([
            centerTransportStack.centerXAnchor.constraint(equalTo: stageContainer.centerXAnchor),
            defaultCenterY,
        ])

        // Lock button stays in `view` directly so it stays accessible even when `hudContainerView` is locked/hidden.
        lockToggleButton.translatesAutoresizingMaskIntoConstraints = false
        lockToggleButton.accessibilityIdentifier = "marco.player.lock_toggle_button"
        lockToggleButton.applyLiquidGlassCircleAppearance(isAccent: false)
        lockToggleButton.addTarget(self, action: #selector(handleLockToggleTapped), for: .touchUpInside)
        view.addSubview(lockToggleButton)
        let lockSafeLead = lockToggleButton.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16)
        let lockPhysLead = lockToggleButton.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 20)
        let lockDefaultCY = lockToggleButton.centerYAnchor.constraint(equalTo: stageContainer.centerYAnchor)
        let lockTabletopCY = lockToggleButton.centerYAnchor.constraint(equalTo: view.topAnchor, constant: 620.0)
        lockTabletopCY.priority = UILayoutPriority(999)
        let lockSymPairCY = lockToggleButton.centerYAnchor.constraint(equalTo: view.topAnchor, constant: 218.0)
        lockSafeLeadingConstraint = lockSafeLead
        lockPhysicalLeadingConstraint = lockPhysLead
        lockDefaultCenterYConstraint = lockDefaultCY
        lockTabletopCenterYConstraint = lockTabletopCY
        lockSymmetricPairCenterYConstraint = lockSymPairCY
        NSLayoutConstraint.activate([
            lockSafeLead,
            lockDefaultCY,
        ])

        // Right-side floating AI button: same 44pt circular liquid glass style, strictly aligned horizontally with lockToggleButton
        // on standard iPhone/iPad/Duo Outer Landscape, or coaxially beneath the vertical 3-button capsule on Duo Right Vertical Axis.
        aiFloatingButton.translatesAutoresizingMaskIntoConstraints = false
        aiFloatingButton.accessibilityIdentifier = "marco.player.ai_floating_button"
        aiFloatingButton.accessibilityLabel = "AI 观影与字幕精译"
        aiFloatingButton.configureCompactVerticalBadge(
            symbolName: "sparkles",
            symbolPointSize: 13,
            caption: "AI",
            captionFontSize: 9.5
        )
        aiFloatingButton.showsMenuAsPrimaryAction = true
        aiFloatingButton.onMenuWillDisplay = { [weak self] in
            self?.handleHudMenuWillDisplay()
        }
        aiFloatingButton.onMenuWillEnd = { [weak self] in
            self?.handleHudMenuWillEnd()
        }
        aiFloatingButton.isHidden = context.isLive
        view.addSubview(aiFloatingButton)
        let aiSafeTrail = aiFloatingButton.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16)
        let aiPhysTrail = aiFloatingButton.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -20)
        let aiVertAxisCX = aiFloatingButton.centerXAnchor.constraint(equalTo: view.trailingAnchor, constant: -48)
        let aiDefaultCYToLock = aiFloatingButton.centerYAnchor.constraint(equalTo: lockToggleButton.centerYAnchor)
        let aiBelowVertTop = aiFloatingButton.topAnchor.constraint(equalTo: topRightGlassCapsule.bottomAnchor, constant: 12)
        aiSafeTrailingConstraint = aiSafeTrail
        aiPhysicalTrailingConstraint = aiPhysTrail
        aiRightVerticalAxisCenterXConstraint = aiVertAxisCX
        aiDefaultCenterYToLockConstraint = aiDefaultCYToLock
        aiBelowRightVerticalCapsuleTopConstraint = aiBelowVertTop
        NSLayoutConstraint.activate([
            aiSafeTrail,
            aiDefaultCYToLock,
        ])
        refreshAiFloatingButtonAppearance()

        // Buffering glass pill
        bufferingContainer.translatesAutoresizingMaskIntoConstraints = false
        bufferingContainer.isHidden = true
        bufferingContainer.isUserInteractionEnabled = false
        view.addSubview(bufferingContainer)

        bufferingIndicator.color = .white
        bufferingLabel.font = MarcoTypography.caption
        bufferingLabel.textColor = .white
        bufferingLabel.text = "正在加载..."

        let bufStack = UIStackView(arrangedSubviews: [bufferingIndicator, bufferingLabel])
        bufStack.translatesAutoresizingMaskIntoConstraints = false
        bufStack.axis = .horizontal
        bufStack.alignment = .center
        bufStack.spacing = 8
        bufferingContainer.contentView.addSubview(bufStack)
        NSLayoutConstraint.activate([
            bufStack.topAnchor.constraint(equalTo: bufferingContainer.contentView.topAnchor, constant: 8),
            bufStack.bottomAnchor.constraint(equalTo: bufferingContainer.contentView.bottomAnchor, constant: -8),
            bufStack.leadingAnchor.constraint(equalTo: bufferingContainer.contentView.leadingAnchor, constant: 14),
            bufStack.trailingAnchor.constraint(equalTo: bufferingContainer.contentView.trailingAnchor, constant: -14),
            bufferingContainer.centerXAnchor.constraint(equalTo: stageContainer.centerXAnchor),
            bufferingContainer.centerYAnchor.constraint(equalTo: stageContainer.centerYAnchor, constant: 60),
        ])
    }

    private func buildBottomHudBar() {
        bottomBarSurface.translatesAutoresizingMaskIntoConstraints = false
        hudContainerView.addSubview(bottomBarSurface)

        let applyHudShadow: (UILabel) -> Void = { label in
            label.layer.shadowColor = UIColor.black.cgColor
            label.layer.shadowOpacity = 0.65
            label.layer.shadowRadius = 2.5
            label.layer.shadowOffset = CGSize(width: 0, height: 1)
        }

        // Row 1 (VOD): Always-Visible 3.5pt Cinema Progress Track + Buffered/Played Fill + Native Thumb & Tap-to-Seek
        scrubberContainer.translatesAutoresizingMaskIntoConstraints = false
        elapsedTimeLabel.translatesAutoresizingMaskIntoConstraints = false
        elapsedTimeLabel.font = MarcoTypography.monospacedDigits(size: 11.5, weight: .semibold)
        elapsedTimeLabel.textColor = UIColor.white.withAlphaComponent(0.95)
        elapsedTimeLabel.text = "00:00"
        elapsedTimeLabel.textAlignment = .left
        elapsedTimeLabel.setContentHuggingPriority(.required, for: .horizontal)
        elapsedTimeLabel.setContentCompressionResistancePriority(.required, for: .horizontal)
        applyHudShadow(elapsedTimeLabel)

        remainingTimeLabel.translatesAutoresizingMaskIntoConstraints = false
        remainingTimeLabel.font = MarcoTypography.monospacedDigits(size: 11.5, weight: .semibold)
        remainingTimeLabel.textColor = UIColor.white.withAlphaComponent(0.84)
        remainingTimeLabel.text = "00:00"
        remainingTimeLabel.textAlignment = .right
        remainingTimeLabel.setContentHuggingPriority(.required, for: .horizontal)
        remainingTimeLabel.setContentCompressionResistancePriority(.required, for: .horizontal)
        remainingTimeLabel.isUserInteractionEnabled = true
        remainingTimeLabel.addGestureRecognizer(
            UITapGestureRecognizer(target: self, action: #selector(handleToggleRemainingTimeDisplay))
        )
        applyHudShadow(remainingTimeLabel)

        // Retain bufferedProgressView hidden for state parity; draw deterministic 3-layer track above
        // so iOS 26/27 Liquid Glass UISlider/UIProgressView track styling can NEVER hide the progress bar.
        bufferedProgressView.translatesAutoresizingMaskIntoConstraints = false
        bufferedProgressView.isHidden = true

        scrubberBaseTrackView.translatesAutoresizingMaskIntoConstraints = false
        scrubberBaseTrackView.backgroundColor = UIColor.white.withAlphaComponent(0.34)
        scrubberBaseTrackView.layer.cornerRadius = 1.75
        scrubberBaseTrackView.layer.cornerCurve = .continuous
        scrubberBaseTrackView.isUserInteractionEnabled = false

        scrubberBufferedFillView.translatesAutoresizingMaskIntoConstraints = false
        scrubberBufferedFillView.backgroundColor = UIColor.white.withAlphaComponent(0.56)
        scrubberBufferedFillView.layer.cornerRadius = 1.75
        scrubberBufferedFillView.layer.cornerCurve = .continuous
        scrubberBufferedFillView.clipsToBounds = true
        scrubberBufferedFillView.isUserInteractionEnabled = false

        scrubberPlayedFillView.translatesAutoresizingMaskIntoConstraints = false
        scrubberPlayedFillView.backgroundColor = .white
        scrubberPlayedFillView.layer.cornerRadius = 1.75
        scrubberPlayedFillView.layer.cornerCurve = .continuous
        scrubberPlayedFillView.clipsToBounds = true
        scrubberPlayedFillView.isUserInteractionEnabled = false

        progressSlider.translatesAutoresizingMaskIntoConstraints = false
        progressSlider.minimumValue = 0
        progressSlider.maximumValue = 1
        progressSlider.minimumTrackTintColor = .clear
        progressSlider.maximumTrackTintColor = .clear
        let clearTrack = Self.makeTransparentSliderTrackImage()
        for state: UIControl.State in [.normal, .highlighted, .disabled] {
            progressSlider.setMinimumTrackImage(clearTrack, for: state)
            progressSlider.setMaximumTrackImage(clearTrack, for: state)
        }
        progressSlider.setThumbImage(Self.makeScrubberThumbImage(diameter: 12), for: .normal)
        progressSlider.setThumbImage(Self.makeScrubberThumbImage(diameter: 16), for: .highlighted)
        progressSlider.setContentHuggingPriority(.defaultLow, for: .horizontal)
        progressSlider.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        progressSlider.addTarget(self, action: #selector(handleScrubberTouchDown), for: .touchDown)
        progressSlider.addTarget(self, action: #selector(handleScrubberValueChanged), for: .valueChanged)
        progressSlider.addTarget(self, action: #selector(handleScrubberTouchUp), for: [.touchUpInside, .touchUpOutside, .touchCancel])
        let scrubberTap = UITapGestureRecognizer(target: self, action: #selector(handleScrubberTapped(_:)))
        scrubberTap.cancelsTouchesInView = false
        progressSlider.addGestureRecognizer(scrubberTap)

        scrubThumbHaloView.translatesAutoresizingMaskIntoConstraints = false
        scrubThumbHaloView.backgroundColor = UIColor.white.withAlphaComponent(0.24)
        scrubThumbHaloView.layer.borderColor = UIColor.white.withAlphaComponent(0.84).cgColor
        scrubThumbHaloView.layer.borderWidth = 1.15
        scrubThumbHaloView.layer.cornerRadius = 12
        scrubThumbHaloView.isUserInteractionEnabled = false
        scrubThumbHaloView.isHidden = true
        scrubThumbHaloView.alpha = 0

        scrubberContainer.addSubview(elapsedTimeLabel)
        scrubberContainer.addSubview(bufferedProgressView)
        scrubberContainer.addSubview(scrubberBaseTrackView)
        scrubberContainer.addSubview(scrubberBufferedFillView)
        scrubberContainer.addSubview(scrubberPlayedFillView)
        scrubberContainer.addSubview(scrubThumbHaloView)
        scrubberContainer.addSubview(progressSlider)
        scrubberContainer.addSubview(remainingTimeLabel)

        let haloCenterX = scrubThumbHaloView.centerXAnchor.constraint(equalTo: progressSlider.leadingAnchor, constant: 10)
        scrubThumbHaloCenterXConstraint = haloCenterX
        let trackHeightC = scrubberBaseTrackView.heightAnchor.constraint(equalToConstant: 3.5)
        let bufferedWidthC = scrubberBufferedFillView.widthAnchor.constraint(equalToConstant: 0)
        let playedWidthC = scrubberPlayedFillView.widthAnchor.constraint(equalToConstant: 0)
        scrubberTrackHeightConstraint = trackHeightC
        scrubberBufferedWidthConstraint = bufferedWidthC
        scrubberPlayedWidthConstraint = playedWidthC

        NSLayoutConstraint.activate([
            scrubberContainer.heightAnchor.constraint(equalToConstant: 32),

            elapsedTimeLabel.leadingAnchor.constraint(equalTo: scrubberContainer.leadingAnchor),
            elapsedTimeLabel.centerYAnchor.constraint(equalTo: scrubberContainer.centerYAnchor),
            elapsedTimeLabel.widthAnchor.constraint(greaterThanOrEqualToConstant: 42),

            remainingTimeLabel.trailingAnchor.constraint(equalTo: scrubberContainer.trailingAnchor),
            remainingTimeLabel.centerYAnchor.constraint(equalTo: scrubberContainer.centerYAnchor),
            remainingTimeLabel.widthAnchor.constraint(greaterThanOrEqualToConstant: 44),

            progressSlider.leadingAnchor.constraint(equalTo: elapsedTimeLabel.trailingAnchor, constant: 10),
            progressSlider.trailingAnchor.constraint(equalTo: remainingTimeLabel.leadingAnchor, constant: -10),
            progressSlider.topAnchor.constraint(equalTo: scrubberContainer.topAnchor),
            progressSlider.bottomAnchor.constraint(equalTo: scrubberContainer.bottomAnchor),

            bufferedProgressView.leadingAnchor.constraint(equalTo: progressSlider.leadingAnchor, constant: 2),
            bufferedProgressView.trailingAnchor.constraint(equalTo: progressSlider.trailingAnchor, constant: -2),
            bufferedProgressView.centerYAnchor.constraint(equalTo: progressSlider.centerYAnchor),
            bufferedProgressView.heightAnchor.constraint(equalToConstant: 2.5),

            scrubberBaseTrackView.leadingAnchor.constraint(equalTo: progressSlider.leadingAnchor, constant: 2),
            scrubberBaseTrackView.trailingAnchor.constraint(equalTo: progressSlider.trailingAnchor, constant: -2),
            scrubberBaseTrackView.centerYAnchor.constraint(equalTo: progressSlider.centerYAnchor),
            trackHeightC,

            scrubberBufferedFillView.leadingAnchor.constraint(equalTo: scrubberBaseTrackView.leadingAnchor),
            scrubberBufferedFillView.topAnchor.constraint(equalTo: scrubberBaseTrackView.topAnchor),
            scrubberBufferedFillView.bottomAnchor.constraint(equalTo: scrubberBaseTrackView.bottomAnchor),
            bufferedWidthC,

            scrubberPlayedFillView.leadingAnchor.constraint(equalTo: scrubberBaseTrackView.leadingAnchor),
            scrubberPlayedFillView.topAnchor.constraint(equalTo: scrubberBaseTrackView.topAnchor),
            scrubberPlayedFillView.bottomAnchor.constraint(equalTo: scrubberBaseTrackView.bottomAnchor),
            playedWidthC,

            haloCenterX,
            scrubThumbHaloView.centerYAnchor.constraint(equalTo: progressSlider.centerYAnchor),
            scrubThumbHaloView.widthAnchor.constraint(equalToConstant: 24),
            scrubThumbHaloView.heightAnchor.constraint(equalToConstant: 24),
        ])

        // Floating Time Preview Bubble pinned cleanly above the active scrubber thumb
        scrubPreviewBubble.translatesAutoresizingMaskIntoConstraints = false
        scrubPreviewBubble.isUserInteractionEnabled = false
        scrubPreviewBubble.isHidden = true
        scrubPreviewBubble.alpha = 0
        scrubPreviewLabel.translatesAutoresizingMaskIntoConstraints = false
        scrubPreviewLabel.font = MarcoTypography.monospacedDigits(size: 13, weight: .bold)
        scrubPreviewLabel.textColor = .white
        scrubPreviewLabel.textAlignment = .center
        scrubPreviewBubble.contentView.addSubview(scrubPreviewLabel)
        hudContainerView.addSubview(scrubPreviewBubble)

        NSLayoutConstraint.activate([
            scrubPreviewLabel.topAnchor.constraint(equalTo: scrubPreviewBubble.contentView.topAnchor, constant: 6),
            scrubPreviewLabel.bottomAnchor.constraint(equalTo: scrubPreviewBubble.contentView.bottomAnchor, constant: -6),
            scrubPreviewLabel.leadingAnchor.constraint(equalTo: scrubPreviewBubble.contentView.leadingAnchor, constant: 12),
            scrubPreviewLabel.trailingAnchor.constraint(equalTo: scrubPreviewBubble.contentView.trailingAnchor, constant: -12),
        ])

        // Row 1 (Live): EPG Current Program Name + Slim Live Program Progress Bar
        liveEpgDeckView.translatesAutoresizingMaskIntoConstraints = false
        liveEpgTitleLabel.translatesAutoresizingMaskIntoConstraints = false
        liveEpgTitleLabel.font = UIFont.systemFont(ofSize: 12.0, weight: .semibold)
        liveEpgTitleLabel.textColor = .white
        liveEpgTitleLabel.numberOfLines = 1
        liveEpgTitleLabel.lineBreakMode = .byTruncatingTail
        liveEpgTitleLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        applyHudShadow(liveEpgTitleLabel)

        liveEpgTimeLabel.translatesAutoresizingMaskIntoConstraints = false
        liveEpgTimeLabel.font = MarcoTypography.monospacedDigits(size: 11.0, weight: .medium)
        liveEpgTimeLabel.textColor = UIColor.white.withAlphaComponent(0.78)
        liveEpgTimeLabel.textAlignment = .right
        liveEpgTimeLabel.setContentCompressionResistancePriority(.required, for: .horizontal)
        liveEpgTimeLabel.setContentHuggingPriority(.required, for: .horizontal)
        applyHudShadow(liveEpgTimeLabel)

        epgProgressBar.translatesAutoresizingMaskIntoConstraints = false
        epgProgressBar.progressTintColor = MarcoColors.accentTint
        epgProgressBar.trackTintColor = UIColor.white.withAlphaComponent(0.20)
        epgProgressBar.layer.cornerRadius = 1.25
        epgProgressBar.clipsToBounds = true

        liveEpgDeckView.addSubview(liveEpgTitleLabel)
        liveEpgDeckView.addSubview(liveEpgTimeLabel)
        liveEpgDeckView.addSubview(epgProgressBar)
        NSLayoutConstraint.activate([
            liveEpgTitleLabel.topAnchor.constraint(equalTo: liveEpgDeckView.topAnchor),
            liveEpgTitleLabel.leadingAnchor.constraint(equalTo: liveEpgDeckView.leadingAnchor),
            liveEpgTitleLabel.trailingAnchor.constraint(lessThanOrEqualTo: liveEpgTimeLabel.leadingAnchor, constant: -8),

            liveEpgTimeLabel.centerYAnchor.constraint(equalTo: liveEpgTitleLabel.centerYAnchor),
            liveEpgTimeLabel.trailingAnchor.constraint(equalTo: liveEpgDeckView.trailingAnchor),

            epgProgressBar.topAnchor.constraint(equalTo: liveEpgTitleLabel.bottomAnchor, constant: 5),
            epgProgressBar.leadingAnchor.constraint(equalTo: liveEpgDeckView.leadingAnchor),
            epgProgressBar.trailingAnchor.constraint(equalTo: liveEpgDeckView.trailingAnchor),
            epgProgressBar.heightAnchor.constraint(equalToConstant: 2.5),
            epgProgressBar.bottomAnchor.constraint(equalTo: liveEpgDeckView.bottomAnchor),
        ])

        scrubberContainer.isHidden = context.isLive
        liveEpgDeckView.isHidden = true

        // Row 2: Borderless Action Controls (Live deck vs Dynamic 14-item customizable VOD deck)
        bottomPlayPauseButton.addTarget(self, action: #selector(handlePlayPauseTapped), for: .touchUpInside)
        nextEpisodeButton.addTarget(self, action: #selector(handleNextEpisodeTapped), for: .touchUpInside)

        linesButton.showsMenuAsPrimaryAction = true
        linesButton.onMenuWillDisplay = { [weak self] in self?.handleHudMenuWillDisplay() }
        linesButton.onMenuWillEnd = { [weak self] in self?.handleHudMenuWillEnd() }
        prevChannelButton.addTarget(self, action: #selector(handlePrevLiveChannelTapped), for: .touchUpInside)
        nextChannelButton.addTarget(self, action: #selector(handleNextLiveChannelTapped), for: .touchUpInside)
        channelListButton.addTarget(self, action: #selector(handleOpenLiveChannelPickerTapped), for: .touchUpInside)
        liveEpgSheetButton.addTarget(self, action: #selector(handleOpenLiveEpgSheetTapped), for: .touchUpInside)
        liveAspectButton.showsMenuAsPrimaryAction = true
        liveAspectButton.onMenuWillDisplay = { [weak self] in self?.handleHudMenuWillDisplay() }
        liveAspectButton.onMenuWillEnd = { [weak self] in self?.handleHudMenuWillEnd() }
        orientationButton.addTarget(self, action: #selector(handleOrientationToggleTapped), for: .touchUpInside)

        bottomActionsScroll.translatesAutoresizingMaskIntoConstraints = false
        bottomActionsScroll.showsHorizontalScrollIndicator = false
        bottomActionsScroll.alwaysBounceHorizontal = true
        bottomActionsScroll.contentInsetAdjustmentBehavior = .never
        bottomActionsScroll.delaysContentTouches = false
        bottomActionsScroll.clipsToBounds = true
        bottomActionsScroll.contentInset = UIEdgeInsets(top: 0, left: 0, bottom: 0, right: 4)

        bottomActionsStack.translatesAutoresizingMaskIntoConstraints = false
        bottomActionsStack.axis = .horizontal
        bottomActionsStack.alignment = .center
        bottomActionsStack.distribution = .fill
        bottomActionsStack.spacing = isCompactHudWidth ? 6 : 10
        bottomActionsScroll.addSubview(bottomActionsStack)

        NSLayoutConstraint.activate([
            bottomActionsStack.topAnchor.constraint(equalTo: bottomActionsScroll.contentLayoutGuide.topAnchor),
            bottomActionsStack.bottomAnchor.constraint(equalTo: bottomActionsScroll.contentLayoutGuide.bottomAnchor),
            bottomActionsStack.leadingAnchor.constraint(equalTo: bottomActionsScroll.contentLayoutGuide.leadingAnchor),
            bottomActionsStack.trailingAnchor.constraint(equalTo: bottomActionsScroll.contentLayoutGuide.trailingAnchor),
            bottomActionsStack.heightAnchor.constraint(equalTo: bottomActionsScroll.frameLayoutGuide.heightAnchor),
            bottomActionsScroll.heightAnchor.constraint(equalToConstant: 32),
        ])

        if context.isLive {
            configureLiveBottomActions()
        } else {
            rebuildCustomizableBottomToolbar()
        }

        let bottomVStack = UIStackView(arrangedSubviews: [scrubberContainer, liveEpgDeckView, bottomActionsScroll])
        bottomVStack.translatesAutoresizingMaskIntoConstraints = false
        bottomVStack.axis = .vertical
        bottomVStack.spacing = 4
        bottomBarSurface.addSubview(bottomVStack)

        let previewCenterX = scrubPreviewBubble.centerXAnchor.constraint(equalTo: progressSlider.leadingAnchor, constant: 40)
        previewCenterX.priority = .defaultHigh
        scrubPreviewCenterXConstraint = previewCenterX

        let bottomLeading = bottomBarSurface.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 14)
        let bottomTrailing = bottomBarSurface.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -14)
        let bottomBottom = bottomBarSurface.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -6)
        bottomBottom.priority = UILayoutPriority(999)
        let bottomPhysLeading = bottomBarSurface.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 18)
        let bottomPhysTrailing = bottomBarSurface.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -18)
        let bottomPhysBottom = bottomBarSurface.bottomAnchor.constraint(equalTo: view.bottomAnchor, constant: -8)
        bottomPhysBottom.priority = UILayoutPriority(999)
        let tabletopMinTop = bottomBarSurface.topAnchor.constraint(greaterThanOrEqualTo: view.topAnchor, constant: 0)
        bottomBarLeadingConstraint = bottomLeading
        bottomBarTrailingConstraint = bottomTrailing
        bottomBarBottomConstraint = bottomBottom
        bottomBarPhysicalLeadingConstraint = bottomPhysLeading
        bottomBarPhysicalTrailingConstraint = bottomPhysTrailing
        bottomBarPhysicalBottomConstraint = bottomPhysBottom
        bottomBarTabletopMinTopConstraint = tabletopMinTop

        NSLayoutConstraint.activate([
            bottomVStack.topAnchor.constraint(equalTo: bottomBarSurface.topAnchor, constant: 2),
            bottomVStack.bottomAnchor.constraint(equalTo: bottomBarSurface.bottomAnchor, constant: -2),
            bottomVStack.leadingAnchor.constraint(equalTo: bottomBarSurface.leadingAnchor, constant: 2),
            bottomVStack.trailingAnchor.constraint(equalTo: bottomBarSurface.trailingAnchor, constant: -2),

            bottomLeading,
            bottomTrailing,
            bottomBottom,

            previewCenterX,
            scrubPreviewBubble.bottomAnchor.constraint(equalTo: bottomBarSurface.topAnchor, constant: -8),
            scrubPreviewBubble.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 14),
            scrubPreviewBubble.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -14),
        ])

        buildDuoTabletopDeckAccessoryBar()

        refreshDanmakuButtonAppearance()
        refreshEpisodeNavigationVisibility()
        refreshLiveChannelControlsAvailability()
    }

    private func buildDuoTabletopDeckAccessoryBar() {
        duoTabletopDeckAccessoryBar.translatesAutoresizingMaskIntoConstraints = false
        duoTabletopDeckAccessoryBar.accessibilityIdentifier = "marco.player.tabletop_deck_accessory_bar"
        duoTabletopDeckAccessoryBar.overrideUserInterfaceStyle = .dark
        duoTabletopDeckAccessoryBar.isHidden = true
        duoTabletopDeckAccessoryBar.alpha = 0.0
        hudContainerView.addSubview(duoTabletopDeckAccessoryBar)

        tabletopDeckScrollView.translatesAutoresizingMaskIntoConstraints = false
        tabletopDeckScrollView.showsHorizontalScrollIndicator = false
        tabletopDeckScrollView.alwaysBounceHorizontal = true
        tabletopDeckScrollView.contentInsetAdjustmentBehavior = .never
        tabletopDeckScrollView.delaysContentTouches = false
        tabletopDeckScrollView.clipsToBounds = true
        duoTabletopDeckAccessoryBar.contentView.addSubview(tabletopDeckScrollView)

        tabletopDeckStackView.translatesAutoresizingMaskIntoConstraints = false
        tabletopDeckStackView.axis = .horizontal
        tabletopDeckStackView.alignment = .center
        tabletopDeckStackView.spacing = 8
        tabletopDeckScrollView.addSubview(tabletopDeckStackView)

        styleTabletopDeckPillButton(
            tabletopBackButton,
            title: "退出",
            symbolName: "chevron.backward",
            accessibilityId: "marco.player.tabletop_back_button",
            accented: false
        )
        tabletopBackButton.addTarget(self, action: #selector(handleCloseTapped), for: .touchUpInside)

        styleTabletopDeckPillButton(
            tabletopRouteButton,
            title: "级联换源",
            symbolName: "slider.horizontal.3",
            accessibilityId: "marco.player.tabletop_route_pill",
            accented: true
        )
        tabletopRouteButton.addTarget(self, action: #selector(handleOpenCascadingRouteSheetTapped), for: .touchUpInside)

        styleTabletopDeckPillButton(
            tabletopPrevEpisodeButton,
            title: "上一集",
            symbolName: "backward.end.fill",
            accessibilityId: "marco.player.tabletop_prev_episode",
            accented: false
        )
        tabletopPrevEpisodeButton.addTarget(self, action: #selector(handlePreviousEpisodeTapped), for: .touchUpInside)

        styleTabletopDeckPillButton(
            tabletopEpisodesSheetButton,
            title: context.isLive ? "频道列表" : "选集",
            symbolName: context.isLive ? "tv" : "list.bullet",
            accessibilityId: "marco.player.tabletop_episodes_button",
            accented: false
        )
        if context.isLive {
            tabletopEpisodesSheetButton.addTarget(self, action: #selector(handleOpenLiveChannelPickerTapped), for: .touchUpInside)
        } else {
            tabletopEpisodesSheetButton.addTarget(self, action: #selector(handleEpisodesTapped), for: .touchUpInside)
        }

        tabletopEpisodeChipsStack.translatesAutoresizingMaskIntoConstraints = false
        tabletopEpisodeChipsStack.axis = .horizontal
        tabletopEpisodeChipsStack.alignment = .center
        tabletopEpisodeChipsStack.spacing = 6

        styleTabletopDeckPillButton(
            tabletopNextEpisodeButton,
            title: "下一集",
            symbolName: "forward.end.fill",
            accessibilityId: "marco.player.tabletop_next_episode",
            accented: false
        )
        tabletopNextEpisodeButton.addTarget(self, action: #selector(handleNextEpisodeTapped), for: .touchUpInside)

        tabletopDeckStackView.addArrangedSubview(tabletopBackButton)
        tabletopDeckStackView.addArrangedSubview(tabletopRouteButton)
        if !context.isLive {
            tabletopDeckStackView.addArrangedSubview(tabletopPrevEpisodeButton)
            tabletopDeckStackView.addArrangedSubview(tabletopEpisodesSheetButton)
            tabletopDeckStackView.addArrangedSubview(tabletopEpisodeChipsStack)
            tabletopDeckStackView.addArrangedSubview(tabletopNextEpisodeButton)
        } else {
            tabletopDeckStackView.addArrangedSubview(tabletopEpisodesSheetButton)
        }

        let deckTop = duoTabletopDeckAccessoryBar.topAnchor.constraint(equalTo: view.topAnchor, constant: 432.0)
        deckTop.priority = UILayoutPriority(999)
        let deckLeading = duoTabletopDeckAccessoryBar.leadingAnchor.constraint(
            equalTo: view.safeAreaLayoutGuide.leadingAnchor,
            constant: 14.0
        )
        let deckTrailing = duoTabletopDeckAccessoryBar.trailingAnchor.constraint(
            equalTo: view.safeAreaLayoutGuide.trailingAnchor,
            constant: -14.0
        )
        tabletopDeckTopConstraint = deckTop
        tabletopDeckLeadingConstraint = deckLeading
        tabletopDeckTrailingConstraint = deckTrailing

        NSLayoutConstraint.activate([
            deckTop,
            deckLeading,
            deckTrailing,
            duoTabletopDeckAccessoryBar.heightAnchor.constraint(equalToConstant: 52.0),

            tabletopDeckScrollView.topAnchor.constraint(equalTo: duoTabletopDeckAccessoryBar.contentView.topAnchor, constant: 8),
            tabletopDeckScrollView.bottomAnchor.constraint(equalTo: duoTabletopDeckAccessoryBar.contentView.bottomAnchor, constant: -8),
            tabletopDeckScrollView.leadingAnchor.constraint(equalTo: duoTabletopDeckAccessoryBar.contentView.leadingAnchor, constant: 12),
            tabletopDeckScrollView.trailingAnchor.constraint(equalTo: duoTabletopDeckAccessoryBar.contentView.trailingAnchor, constant: -12),

            tabletopDeckStackView.topAnchor.constraint(equalTo: tabletopDeckScrollView.contentLayoutGuide.topAnchor),
            tabletopDeckStackView.bottomAnchor.constraint(equalTo: tabletopDeckScrollView.contentLayoutGuide.bottomAnchor),
            tabletopDeckStackView.leadingAnchor.constraint(equalTo: tabletopDeckScrollView.contentLayoutGuide.leadingAnchor),
            tabletopDeckStackView.trailingAnchor.constraint(equalTo: tabletopDeckScrollView.contentLayoutGuide.trailingAnchor),
            tabletopDeckStackView.heightAnchor.constraint(equalTo: tabletopDeckScrollView.frameLayoutGuide.heightAnchor),
        ])

        refreshDuoTabletopDeckAccessoryBar()
    }

    private func styleTabletopDeckPillButton(
        _ button: UIButton,
        title: String,
        symbolName: String,
        accessibilityId: String,
        accented: Bool
    ) {
        button.translatesAutoresizingMaskIntoConstraints = false
        button.accessibilityIdentifier = accessibilityId
        button.setTitle(title, for: .normal)
        button.setImage(
            MarcoSymbols.image(symbolName, pointSize: 12, weight: .semibold)?.withRenderingMode(.alwaysTemplate),
            for: .normal
        )
        button.titleLabel?.font = UIFont.systemFont(ofSize: 12.5, weight: .semibold)
        button.tintColor = .white
        button.setTitleColor(.white, for: .normal)
        button.setTitleColor(UIColor.white.withAlphaComponent(0.45), for: .disabled)
        button.backgroundColor = accented
            ? MarcoColors.accentTint.withAlphaComponent(0.88)
            : UIColor.white.withAlphaComponent(0.14)
        button.layer.cornerCurve = .continuous
        button.layer.cornerRadius = 15.0
        button.layer.borderWidth = accented ? 0.0 : 0.5
        button.layer.borderColor = UIColor.white.withAlphaComponent(0.22).cgColor
        button.clipsToBounds = true
        button.contentEdgeInsets = UIEdgeInsets(top: 0, left: 11, bottom: 0, right: 11)
        button.imageEdgeInsets = UIEdgeInsets(top: 0, left: -2, bottom: 0, right: 3)
        button.titleEdgeInsets = UIEdgeInsets(top: 0, left: 3, bottom: 0, right: -2)
        button.setContentHuggingPriority(.required, for: .horizontal)
        button.setContentCompressionResistancePriority(.required, for: .horizontal)
        button.heightAnchor.constraint(equalToConstant: 32.0).isActive = true
    }

    private func refreshDuoTabletopDeckAccessoryBar() {
        let lineName = currentLine()?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let siteName = context.site?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let routeSummary: String = {
            if !lineName.isEmpty {
                let capped = lineName.count > 10 ? String(lineName.prefix(10)) + "…" : lineName
                return "换源 · \(capped)"
            }
            if !siteName.isEmpty {
                let capped = siteName.count > 10 ? String(siteName.prefix(10)) + "…" : siteName
                return "换源 · \(capped)"
            }
            return "级联换源"
        }()
        tabletopRouteButton.setTitle(routeSummary, for: .normal)

        guard !context.isLive else {
            tabletopEpisodesSheetButton.setTitle("频道列表", for: .normal)
            return
        }

        let episodes = currentLine()?.episodes ?? []
        let total = episodes.count
        let canPrev = hasPreviousEpisode()
        let canNext = hasNextEpisode()
        tabletopPrevEpisodeButton.isEnabled = canPrev
        tabletopPrevEpisodeButton.alpha = canPrev ? 1.0 : 0.45
        tabletopNextEpisodeButton.isEnabled = canNext
        tabletopNextEpisodeButton.alpha = canNext ? 1.0 : 0.45
        tabletopEpisodesSheetButton.isEnabled = total > 0
        tabletopEpisodesSheetButton.alpha = total > 0 ? 1.0 : 0.45
        tabletopEpisodesSheetButton.setTitle(
            total > 0 ? "选集 \(min(currentEpisodeIndex + 1, total))/\(total)" : "选集",
            for: .normal
        )

        for sub in tabletopEpisodeChipsStack.arrangedSubviews {
            tabletopEpisodeChipsStack.removeArrangedSubview(sub)
            sub.removeFromSuperview()
        }

        guard total > 1 else {
            tabletopEpisodeChipsStack.isHidden = true
            return
        }
        tabletopEpisodeChipsStack.isHidden = false

        let windowSize = min(total, 6)
        let half = windowSize / 2
        let rawStart = max(0, currentEpisodeIndex - half)
        let start = min(rawStart, max(0, total - windowSize))
        let end = min(total, start + windowSize)

        for epIdx in start..<end {
            let isCurrent = epIdx == currentEpisodeIndex
            let ep = episodes[epIdx]
            let trimmedName = ep.name.trimmingCharacters(in: .whitespacesAndNewlines)
            let labelText: String = (!trimmedName.isEmpty && trimmedName.count <= 6)
                ? trimmedName
                : "第\(epIdx + 1)集"

            let chip = UIButton(type: .system)
            chip.translatesAutoresizingMaskIntoConstraints = false
            chip.accessibilityIdentifier = "marco.player.tabletop_episode_chip_\(epIdx)"
            chip.setTitle(labelText, for: .normal)
            chip.titleLabel?.font = MarcoTypography.monospacedDigits(size: 12.0, weight: isCurrent ? .bold : .semibold)
            chip.setTitleColor(.white, for: .normal)
            chip.backgroundColor = isCurrent
                ? MarcoColors.accentTint
                : UIColor.white.withAlphaComponent(0.12)
            chip.layer.cornerCurve = .continuous
            chip.layer.cornerRadius = 15.0
            chip.layer.borderWidth = isCurrent ? 0.0 : 0.5
            chip.layer.borderColor = UIColor.white.withAlphaComponent(0.20).cgColor
            chip.clipsToBounds = true
            chip.contentEdgeInsets = UIEdgeInsets(top: 0, left: 11, bottom: 0, right: 11)
            chip.setContentHuggingPriority(.required, for: .horizontal)
            chip.setContentCompressionResistancePriority(.required, for: .horizontal)
            chip.heightAnchor.constraint(equalToConstant: 30.0).isActive = true
            chip.widthAnchor.constraint(greaterThanOrEqualToConstant: 44.0).isActive = true
            chip.addAction(UIAction { [weak self] _ in
                guard let self = self, epIdx != self.currentEpisodeIndex else { return }
                MarcoHaptics.selection()
                self.switchToEpisode(index: epIdx, startPositionMs: 0)
            }, for: .touchUpInside)
            tabletopEpisodeChipsStack.addArrangedSubview(chip)
        }
    }

    private func resetBottomActionsScrollOriginIfNeeded() {
        if !bottomActionsScroll.isDragging && !bottomActionsScroll.isTracking && !bottomActionsScroll.isDecelerating {
            if abs(bottomActionsScroll.contentOffset.x) > 0.5 || abs(bottomActionsScroll.contentOffset.y) > 0.5 {
                bottomActionsScroll.setContentOffset(.zero, animated: false)
            }
        }
        if !specBadgeScrollView.isDragging && !specBadgeScrollView.isTracking && !specBadgeScrollView.isDecelerating {
            if abs(specBadgeScrollView.contentOffset.x) > 0.5 || abs(specBadgeScrollView.contentOffset.y) > 0.5 {
                specBadgeScrollView.setContentOffset(.zero, animated: false)
            }
        }
    }

    private func configureLiveBottomActions() {
        for sub in bottomActionsStack.arrangedSubviews {
            bottomActionsStack.removeArrangedSubview(sub)
            sub.removeFromSuperview()
        }
        let controls: [UIView] = [
            prevChannelButton,
            nextChannelButton,
            channelListButton,
            linesButton,
            liveEpgSheetButton,
            liveAspectButton,
            orientationButton,
        ]
        for control in controls {
            control.isHidden = false
            control.setContentCompressionResistancePriority(.required, for: .horizontal)
            control.setContentHuggingPriority(.required, for: .horizontal)
            bottomActionsStack.addArrangedSubview(control)
        }
        resetBottomActionsScrollOriginIfNeeded()
    }

    private func rebuildCustomizableBottomToolbar() {
        guard !context.isLive else { return }
        for sub in bottomActionsStack.arrangedSubviews {
            bottomActionsStack.removeArrangedSubview(sub)
            sub.removeFromSuperview()
        }
        vodToolbarButtonsById.removeAll()

        let normalizedIds = PlaybackPreferences.normalizeToolbarItems(storage.preferences().iosPlayerToolbarItems)
        renderedVodToolbarItemIds = normalizedIds

        bottomPlayPauseButton.isHidden = false
        bottomPlayPauseButton.setContentCompressionResistancePriority(.required, for: .horizontal)
        bottomPlayPauseButton.setContentHuggingPriority(.required, for: .horizontal)
        bottomActionsStack.addArrangedSubview(bottomPlayPauseButton)

        nextEpisodeButton.setContentCompressionResistancePriority(.required, for: .horizontal)
        nextEpisodeButton.setContentHuggingPriority(.required, for: .horizontal)
        bottomActionsStack.addArrangedSubview(nextEpisodeButton)

        let compact = isCompactHudWidth
        for id in normalizedIds {
            let btn = makeVodToolbarButton(for: id, compact: compact)
            vodToolbarButtonsById[id] = btn
            bottomActionsStack.addArrangedSubview(btn)
        }

        refreshEpisodeNavigationVisibility()
        refreshDanmakuButtonAppearance()
        bindLazyMenusOnceIfSupported(rebindVodToolbar: true)
        refreshHudButtonLabelsOnly()
        resetBottomActionsScrollOriginIfNeeded()
    }

    private func makeVodToolbarButton(for id: String, compact: Bool) -> CinemaHudPillButton {
        let meta = PlayerToolbarItemDescriptor.descriptor(for: id)
        let initialTitle: String
        let initialSymbol: String
        switch id {
        case "episodes":
            initialTitle = "选集"
            initialSymbol = "square.grid.2x2.fill"
        case "lines":
            initialTitle = currentLine()?.name ?? "线路"
            initialSymbol = "square.3.stack.3d"
        case "speed":
            initialTitle = Self.formatRate(currentRate)
            initialSymbol = "speedometer"
        case "engine":
            initialTitle = activeDecoderTier.shortLabel
            initialSymbol = "play.rectangle.fill"
        case "danmu_subtitle":
            initialTitle = "字幕/弹幕"
            initialSymbol = "captions.bubble.fill"
        case "aspect":
            initialTitle = aspectMode.displayTitle
            initialSymbol = "slider.horizontal.3"
        case "fullscreen":
            initialTitle = (presentationMode == .portraitCinema) ? "横屏全屏" : "竖屏影院"
            initialSymbol = (presentationMode == .portraitCinema) ? "arrow.up.left.and.arrow.down.right" : "rectangle.portrait"
        case "audio":
            initialTitle = "音轨"
            initialSymbol = "speaker.wave.2.fill"
        case "skip_intro_outro":
            initialTitle = "片头片尾"
            initialSymbol = "forward.end.alt.fill"
        case "loudness":
            initialTitle = vocalLoudness == .off ? "人声响度" : vocalLoudness.labelZh
            initialSymbol = "waveform.path.ecg"
        case "anime4k":
            initialTitle = anime4kEnabled ? "超分 开" : "超分画质"
            initialSymbol = "wand.and.stars"
        case "sleep_timer":
            initialTitle = sleepTimerMode.isActive ? "定时 开" : "定时关闭"
            initialSymbol = "moon.zzz.fill"
        case "pip":
            let isPip = playbackSession.isAnyPipActive
            initialTitle = isPip ? "退出画中画" : "画中画"
            initialSymbol = isPip ? "pip.exit" : "pip"
        default:
            initialTitle = meta.title
            initialSymbol = meta.symbolName
        }

        let button = CinemaHudPillButton(title: initialTitle, symbolName: initialSymbol)
        button.accessibilityIdentifier = "marco.player.toolbar.\(id)"
        button.setCompactMode(compact)
        button.setContentCompressionResistancePriority(.required, for: .horizontal)
        button.setContentHuggingPriority(.required, for: .horizontal)
        button.onMenuWillDisplay = { [weak self] in self?.handleHudMenuWillDisplay() }
        button.onMenuWillEnd = { [weak self] in self?.handleHudMenuWillEnd() }

        switch id {
        case "episodes":
            button.addTarget(self, action: #selector(handleEpisodesTapped), for: .touchUpInside)
        case "lines":
            button.showsMenuAsPrimaryAction = false
            button.addTarget(self, action: #selector(handleOpenCascadingRouteSheetTapped), for: .touchUpInside)
        case "fullscreen":
            button.addTarget(self, action: #selector(handleTogglePresentationModeTapped), for: .touchUpInside)
        case "anime4k":
            button.addTarget(self, action: #selector(handleToolbarAnime4kTapped), for: .touchUpInside)
        case "pip":
            button.addTarget(self, action: #selector(handlePipTapped), for: .touchUpInside)
        case "speed":
            button.showsMenuAsPrimaryAction = false
            button.addTarget(self, action: #selector(handleSpeedButtonTapped), for: .touchUpInside)
        case "engine", "danmu_subtitle", "aspect", "audio", "skip_intro_outro", "loudness", "sleep_timer", "more":
            button.showsMenuAsPrimaryAction = true
        default:
            button.showsMenuAsPrimaryAction = true
        }
        return button
    }

    private func buildFloatingOverlays() {
        // 1. Gesture HUD Pill (Brightness / Volume / Seek Preview)
        gestureHudSurface.translatesAutoresizingMaskIntoConstraints = false
        gestureHudSurface.isHidden = true
        gestureHudSurface.isUserInteractionEnabled = false
        view.addSubview(gestureHudSurface)

        gestureHudIconView.translatesAutoresizingMaskIntoConstraints = false
        gestureHudIconView.tintColor = .white
        gestureHudIconView.contentMode = .scaleAspectFit

        gestureHudLabel.translatesAutoresizingMaskIntoConstraints = false
        gestureHudLabel.font = MarcoTypography.monospacedDigits(size: 14, weight: .semibold)
        gestureHudLabel.textColor = .white

        gestureHudBarTrack.translatesAutoresizingMaskIntoConstraints = false
        gestureHudBarTrack.backgroundColor = UIColor.white.withAlphaComponent(0.24)
        gestureHudBarTrack.layer.cornerRadius = 2.5
        gestureHudBarTrack.clipsToBounds = true

        gestureHudBarFill.translatesAutoresizingMaskIntoConstraints = false
        gestureHudBarFill.backgroundColor = .white
        gestureHudBarFill.layer.cornerRadius = 2.5
        gestureHudBarTrack.addSubview(gestureHudBarFill)

        let fillWidth = gestureHudBarFill.widthAnchor.constraint(equalToConstant: 60)
        gestureHudBarFillWidthConstraint = fillWidth
        NSLayoutConstraint.activate([
            gestureHudBarFill.leadingAnchor.constraint(equalTo: gestureHudBarTrack.leadingAnchor),
            gestureHudBarFill.topAnchor.constraint(equalTo: gestureHudBarTrack.topAnchor),
            gestureHudBarFill.bottomAnchor.constraint(equalTo: gestureHudBarTrack.bottomAnchor),
            fillWidth,
            gestureHudBarTrack.widthAnchor.constraint(equalToConstant: 112),
            gestureHudBarTrack.heightAnchor.constraint(equalToConstant: 5),
            gestureHudIconView.widthAnchor.constraint(equalToConstant: 20),
            gestureHudIconView.heightAnchor.constraint(equalToConstant: 20),
        ])

        let gestureStack = UIStackView(arrangedSubviews: [gestureHudIconView, gestureHudLabel, gestureHudBarTrack])
        gestureStack.translatesAutoresizingMaskIntoConstraints = false
        gestureStack.axis = .horizontal
        gestureStack.alignment = .center
        gestureStack.spacing = 10
        gestureHudSurface.contentView.addSubview(gestureStack)
        let gestureDefaultCY = gestureHudSurface.centerYAnchor.constraint(equalTo: view.centerYAnchor, constant: -72)
        let gestureTabletopCY = gestureHudSurface.centerYAnchor.constraint(equalTo: stageContainer.centerYAnchor)
        gestureHudDefaultCenterYConstraint = gestureDefaultCY
        gestureHudTabletopCenterYConstraint = gestureTabletopCY
        NSLayoutConstraint.activate([
            gestureStack.topAnchor.constraint(equalTo: gestureHudSurface.contentView.topAnchor, constant: 10),
            gestureStack.bottomAnchor.constraint(equalTo: gestureHudSurface.contentView.bottomAnchor, constant: -10),
            gestureStack.leadingAnchor.constraint(equalTo: gestureHudSurface.contentView.leadingAnchor, constant: 16),
            gestureStack.trailingAnchor.constraint(equalTo: gestureHudSurface.contentView.trailingAnchor, constant: -16),
            gestureHudSurface.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            gestureDefaultCY,
        ])

        // 2. Long-Press 0.5x–5.0x Continuous Scrub & Swipe-Up Lock Capsule
        longPressPill.translatesAutoresizingMaskIntoConstraints = false
        longPressPill.accessibilityIdentifier = "marco.player.long_press_speed_pill"
        longPressPill.overrideUserInterfaceStyle = .dark
        longPressPill.isHidden = true
        longPressPill.isUserInteractionEnabled = false

        let chevronStack = UIStackView()
        chevronStack.axis = .horizontal
        chevronStack.alignment = .center
        chevronStack.spacing = -3
        for iv in longPressChevronViews {
            iv.translatesAutoresizingMaskIntoConstraints = false
            iv.image = MarcoSymbols.image("chevron.right", pointSize: 11, weight: .bold)?
                .withRenderingMode(.alwaysTemplate)
            iv.tintColor = UIColor.white.withAlphaComponent(0.92)
            iv.contentMode = .scaleAspectFit
            NSLayoutConstraint.activate([
                iv.widthAnchor.constraint(equalToConstant: 10),
                iv.heightAnchor.constraint(equalToConstant: 12),
            ])
            chevronStack.addArrangedSubview(iv)
        }

        longPressLockBadge.translatesAutoresizingMaskIntoConstraints = false
        longPressLockBadge.backgroundColor = UIColor.white.withAlphaComponent(0.14)
        longPressLockBadge.layer.cornerCurve = .continuous
        longPressLockBadge.layer.cornerRadius = 10
        longPressLockBadge.clipsToBounds = true

        longPressLockIconView.translatesAutoresizingMaskIntoConstraints = false
        longPressLockIconView.image = MarcoSymbols.image("lock.open.fill", pointSize: 11, weight: .semibold)?
            .withRenderingMode(.alwaysTemplate)
        longPressLockIconView.tintColor = UIColor.white.withAlphaComponent(0.76)
        longPressLockIconView.contentMode = .scaleAspectFit
        longPressLockBadge.addSubview(longPressLockIconView)

        longPressLabel.translatesAutoresizingMaskIntoConstraints = false
        longPressLabel.font = MarcoTypography.monospacedDigits(size: 16, weight: .bold)
        longPressLabel.textColor = .white
        longPressLabel.text = "2.0x"

        let lpTopRow = UIStackView(arrangedSubviews: [chevronStack, longPressLabel, longPressLockBadge])
        lpTopRow.axis = .horizontal
        lpTopRow.alignment = .center
        lpTopRow.spacing = 8

        longPressGaugeTrack.translatesAutoresizingMaskIntoConstraints = false
        longPressGaugeTrack.backgroundColor = UIColor.white.withAlphaComponent(0.20)
        longPressGaugeTrack.layer.cornerRadius = 2.0
        longPressGaugeTrack.clipsToBounds = true

        longPressGaugeFill.translatesAutoresizingMaskIntoConstraints = false
        longPressGaugeFill.backgroundColor = MarcoColors.accentTint
        longPressGaugeFill.layer.cornerRadius = 2.0
        longPressGaugeTrack.addSubview(longPressGaugeFill)

        let lpGaugeW = longPressGaugeFill.widthAnchor.constraint(equalToConstant: 48)
        longPressGaugeFillWidthConstraint = lpGaugeW

        longPressHintLabel.translatesAutoresizingMaskIntoConstraints = false
        longPressHintLabel.font = UIFont.systemFont(ofSize: 10.5, weight: .medium)
        longPressHintLabel.textColor = UIColor.white.withAlphaComponent(0.76)
        longPressHintLabel.textAlignment = .center
        longPressHintLabel.text = "← 左右滑调速 · ↑ 上滑锁定"

        let lpStack = UIStackView(arrangedSubviews: [lpTopRow, longPressGaugeTrack, longPressHintLabel])
        lpStack.translatesAutoresizingMaskIntoConstraints = false
        lpStack.axis = .vertical
        lpStack.alignment = .center
        lpStack.spacing = 6
        longPressPill.contentView.addSubview(lpStack)
        view.addSubview(longPressPill)
        NSLayoutConstraint.activate([
            longPressLockBadge.widthAnchor.constraint(equalToConstant: 20),
            longPressLockBadge.heightAnchor.constraint(equalToConstant: 20),
            longPressLockIconView.centerXAnchor.constraint(equalTo: longPressLockBadge.centerXAnchor),
            longPressLockIconView.centerYAnchor.constraint(equalTo: longPressLockBadge.centerYAnchor),
            longPressLockIconView.widthAnchor.constraint(equalToConstant: 12),
            longPressLockIconView.heightAnchor.constraint(equalToConstant: 12),

            longPressGaugeTrack.widthAnchor.constraint(equalToConstant: 144),
            longPressGaugeTrack.heightAnchor.constraint(equalToConstant: 4),
            longPressGaugeFill.leadingAnchor.constraint(equalTo: longPressGaugeTrack.leadingAnchor),
            longPressGaugeFill.topAnchor.constraint(equalTo: longPressGaugeTrack.topAnchor),
            longPressGaugeFill.bottomAnchor.constraint(equalTo: longPressGaugeTrack.bottomAnchor),
            lpGaugeW,

            lpStack.topAnchor.constraint(equalTo: longPressPill.contentView.topAnchor, constant: 10),
            lpStack.bottomAnchor.constraint(equalTo: longPressPill.contentView.bottomAnchor, constant: -9),
            lpStack.leadingAnchor.constraint(equalTo: longPressPill.contentView.leadingAnchor, constant: 16),
            lpStack.trailingAnchor.constraint(equalTo: longPressPill.contentView.trailingAnchor, constant: -16),
            longPressPill.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            longPressPill.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 22),
        ])

        // 3. Toast Pill
        toastPill.translatesAutoresizingMaskIntoConstraints = false
        toastPill.isHidden = true
        toastPill.isUserInteractionEnabled = false
        toastLabel.translatesAutoresizingMaskIntoConstraints = false
        toastLabel.font = MarcoTypography.caption
        toastLabel.textColor = .white
        toastLabel.numberOfLines = 2
        toastLabel.textAlignment = .center
        toastPill.contentView.addSubview(toastLabel)
        view.addSubview(toastPill)
        NSLayoutConstraint.activate([
            toastLabel.topAnchor.constraint(equalTo: toastPill.contentView.topAnchor, constant: 8),
            toastLabel.bottomAnchor.constraint(equalTo: toastPill.contentView.bottomAnchor, constant: -8),
            toastLabel.leadingAnchor.constraint(equalTo: toastPill.contentView.leadingAnchor, constant: 16),
            toastLabel.trailingAnchor.constraint(equalTo: toastPill.contentView.trailingAnchor, constant: -16),
            toastPill.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            toastPill.widthAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.widthAnchor, constant: -48),
            toastPill.topAnchor.constraint(equalTo: topHudContainer.bottomAnchor, constant: 12),
        ])

        // 4. 3s Cancellable Skip Intro / Outro Banner
        skipBannerSurface.translatesAutoresizingMaskIntoConstraints = false
        skipBannerSurface.isHidden = true
        skipBannerLabel.font = MarcoTypography.cardTitle
        skipBannerLabel.textColor = .white

        configureInlineBannerButton(skipNowButton, title: "立即跳过", primary: true)
        skipNowButton.addTarget(self, action: #selector(handleSkipBannerExecute), for: .touchUpInside)
        configureInlineBannerButton(skipCancelButton, title: "取消", primary: false)
        skipCancelButton.addTarget(self, action: #selector(handleSkipBannerCancel), for: .touchUpInside)

        let skipStack = UIStackView(arrangedSubviews: [skipBannerLabel, skipNowButton, skipCancelButton])
        skipStack.translatesAutoresizingMaskIntoConstraints = false
        skipStack.axis = .horizontal
        skipStack.alignment = .center
        skipStack.spacing = 10
        skipBannerSurface.contentView.addSubview(skipStack)
        view.addSubview(skipBannerSurface)
        NSLayoutConstraint.activate([
            skipStack.topAnchor.constraint(equalTo: skipBannerSurface.contentView.topAnchor, constant: 10),
            skipStack.bottomAnchor.constraint(equalTo: skipBannerSurface.contentView.bottomAnchor, constant: -10),
            skipStack.leadingAnchor.constraint(equalTo: skipBannerSurface.contentView.leadingAnchor, constant: 14),
            skipStack.trailingAnchor.constraint(equalTo: skipBannerSurface.contentView.trailingAnchor, constant: -12),
            skipBannerSurface.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -18),
            skipBannerSurface.bottomAnchor.constraint(equalTo: bottomBarSurface.topAnchor, constant: -14),
        ])

        // 5. Sleep Timer 30s Pre-Expiry Warning Banner
        sleepBannerSurface.translatesAutoresizingMaskIntoConstraints = false
        sleepBannerSurface.isHidden = true
        sleepBannerLabel.font = MarcoTypography.cardTitle
        sleepBannerLabel.textColor = .white

        configureInlineBannerButton(sleepExtendButton, title: "+15分钟", primary: true)
        sleepExtendButton.addTarget(self, action: #selector(handleSleepTimerExtend15), for: .touchUpInside)
        configureInlineBannerButton(sleepCancelButton, title: "取消", primary: false)
        sleepCancelButton.addTarget(self, action: #selector(handleSleepTimerCancel), for: .touchUpInside)

        let sleepStack = UIStackView(arrangedSubviews: [sleepBannerLabel, sleepExtendButton, sleepCancelButton])
        sleepStack.translatesAutoresizingMaskIntoConstraints = false
        sleepStack.axis = .horizontal
        sleepStack.alignment = .center
        sleepStack.spacing = 10
        sleepBannerSurface.contentView.addSubview(sleepStack)
        view.addSubview(sleepBannerSurface)
        NSLayoutConstraint.activate([
            sleepStack.topAnchor.constraint(equalTo: sleepBannerSurface.contentView.topAnchor, constant: 10),
            sleepStack.bottomAnchor.constraint(equalTo: sleepBannerSurface.contentView.bottomAnchor, constant: -10),
            sleepStack.leadingAnchor.constraint(equalTo: sleepBannerSurface.contentView.leadingAnchor, constant: 14),
            sleepStack.trailingAnchor.constraint(equalTo: sleepBannerSurface.contentView.trailingAnchor, constant: -12),
            sleepBannerSurface.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            sleepBannerSurface.topAnchor.constraint(equalTo: topHudContainer.bottomAnchor, constant: 12),
        ])

        // 6. Error Recovery Surface
        errorOverlaySurface.translatesAutoresizingMaskIntoConstraints = false
        errorOverlaySurface.accessibilityIdentifier = "marco.player.error_overlay_surface"
        errorOverlaySurface.isHidden = true
        errorTitleLabel.font = MarcoTypography.sectionHeader
        errorTitleLabel.textColor = .white
        errorTitleLabel.textAlignment = .center
        errorTitleLabel.text = "播放暂时遇到问题"

        errorDetailLabel.font = MarcoTypography.cardSubtitle
        errorDetailLabel.textColor = UIColor.white.withAlphaComponent(0.75)
        errorDetailLabel.textAlignment = .center
        errorDetailLabel.numberOfLines = 3

        errorAuthActionButton.accessibilityIdentifier = "marco.player.netdisk_auth_button"
        errorAuthActionButton.isHidden = true
        errorAuthActionButton.addTarget(self, action: #selector(handleErrorAuthActionTapped), for: .touchUpInside)

        errorRetryButton.accessibilityIdentifier = "marco.player.error_retry_button"
        errorRetryButton.addTarget(self, action: #selector(handleErrorRetryTapped), for: .touchUpInside)
        errorSwitchLineButton.accessibilityIdentifier = "marco.player.error_switch_line_button"
        errorSwitchLineButton.addTarget(self, action: #selector(handleErrorSwitchLineTapped), for: .touchUpInside)
        errorAiDiagnoseButton.accessibilityIdentifier = "marco.player.error_ai_diagnose_button"
        errorAiDiagnoseButton.isHidden = context.isPrivate || context.isLive
        errorAiDiagnoseButton.addTarget(self, action: #selector(handleErrorAiDiagnoseTapped), for: .touchUpInside)
        errorOpenModulesButton.accessibilityIdentifier = "marco.player.error_open_modules_button"
        errorOpenModulesButton.addTarget(self, action: #selector(handleErrorOpenModulesTapped), for: .touchUpInside)

        let retryMinW = errorRetryButton.widthAnchor.constraint(greaterThanOrEqualToConstant: 126)
        retryMinW.priority = UILayoutPriority(999)
        let switchMinW = errorSwitchLineButton.widthAnchor.constraint(greaterThanOrEqualToConstant: 126)
        switchMinW.priority = UILayoutPriority(999)

        let errActions = UIStackView(arrangedSubviews: [errorRetryButton, errorSwitchLineButton])
        errActions.axis = .horizontal
        errActions.spacing = 12
        errActions.distribution = .fillEqually

        let errSecondaryActions = UIStackView(arrangedSubviews: [errorAiDiagnoseButton, errorOpenModulesButton])
        errSecondaryActions.axis = .horizontal
        errSecondaryActions.spacing = 10
        errSecondaryActions.distribution = .fillEqually

        let errStack = UIStackView(arrangedSubviews: [
            errorTitleLabel,
            errorDetailLabel,
            errorAuthActionButton,
            errActions,
            errSecondaryActions,
        ])
        errStack.translatesAutoresizingMaskIntoConstraints = false
        errStack.axis = .vertical
        errStack.spacing = 12
        errorOverlaySurface.contentView.addSubview(errStack)
        view.addSubview(errorOverlaySurface)

        let errCenterX = errorOverlaySurface.centerXAnchor.constraint(equalTo: view.centerXAnchor, constant: 0)
        errCenterX.priority = UILayoutPriority(999)
        let errCenterY = errorOverlaySurface.centerYAnchor.constraint(equalTo: view.centerYAnchor, constant: 0)
        errCenterY.priority = UILayoutPriority(999)
        let errMinWidth = errorOverlaySurface.widthAnchor.constraint(greaterThanOrEqualToConstant: 316)
        errMinWidth.priority = UILayoutPriority(998)
        let errMaxWidth = errorOverlaySurface.widthAnchor.constraint(lessThanOrEqualToConstant: 388)
        let errStackWidth = errStack.widthAnchor.constraint(equalTo: errorOverlaySurface.widthAnchor, constant: -40)
        errStackWidth.priority = UILayoutPriority(999)
        errorOverlayCenterXConstraint = errCenterX
        errorOverlayCenterYConstraint = errCenterY
        errorOverlayMaxWidthConstraint = errMaxWidth

        NSLayoutConstraint.activate([
            retryMinW,
            switchMinW,
            errStackWidth,
            errStack.topAnchor.constraint(equalTo: errorOverlaySurface.contentView.topAnchor, constant: 20),
            errStack.bottomAnchor.constraint(equalTo: errorOverlaySurface.contentView.bottomAnchor, constant: -20),
            errStack.leadingAnchor.constraint(equalTo: errorOverlaySurface.contentView.leadingAnchor, constant: 20),
            errStack.trailingAnchor.constraint(equalTo: errorOverlaySurface.contentView.trailingAnchor, constant: -20),
            errCenterX,
            errCenterY,
            errMinWidth,
            errMaxWidth,
            errorOverlaySurface.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16),
            errorOverlaySurface.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
        ])

        // 7. TV-Style Frameless Floating Playback Time & Current Clock Overlay (top-right when HUD is hidden)
        // Uses pure manual frame layout (translatesAutoresizingMaskIntoConstraints = true, zero AutoLayout constraints)
        // so 1Hz playback progress updates never dirty CinemaPlayerViewController.view or trigger viewDidLayoutSubviews().
        rebuildAlwaysClockFontCache()

        alwaysClockSurface.translatesAutoresizingMaskIntoConstraints = true
        alwaysClockSurface.autoresizingMask = []
        alwaysClockSurface.backgroundColor = .clear
        alwaysClockSurface.isOpaque = false
        alwaysClockSurface.isUserInteractionEnabled = false
        alwaysClockSurface.accessibilityIdentifier = "marco.player.tv_time_clock_overlay"
        alwaysClockSurface.isHidden = !(alwaysShowClock && !isHudVisible)
        alwaysClockSurface.alpha = (alwaysShowClock && !isHudVisible) ? 1.0 : 0.0

        alwaysLiveDotView.translatesAutoresizingMaskIntoConstraints = true
        alwaysLiveDotView.backgroundColor = UIColor(red: 1.0, green: 0.27, blue: 0.23, alpha: 1.0)
        alwaysLiveDotView.layer.cornerRadius = 3.0
        alwaysLiveDotView.isHidden = !context.isLive

        alwaysProgressLabel.translatesAutoresizingMaskIntoConstraints = true
        alwaysProgressLabel.textColor = UIColor.white.withAlphaComponent(0.92)
        alwaysProgressLabel.textAlignment = .right
        alwaysProgressLabel.lineBreakMode = .byClipping
        alwaysProgressLabel.shadowColor = UIColor.black.withAlphaComponent(0.85)
        alwaysProgressLabel.shadowOffset = CGSize(width: 0, height: 1)

        alwaysClockDivider.translatesAutoresizingMaskIntoConstraints = true
        alwaysClockDivider.backgroundColor = UIColor.white.withAlphaComponent(0.36)
        alwaysClockDivider.layer.cornerRadius = 0.5

        alwaysClockLabel.translatesAutoresizingMaskIntoConstraints = true
        alwaysClockLabel.textColor = UIColor.white.withAlphaComponent(0.96)
        alwaysClockLabel.textAlignment = .right
        alwaysClockLabel.lineBreakMode = .byClipping
        alwaysClockLabel.shadowColor = UIColor.black.withAlphaComponent(0.85)
        alwaysClockLabel.shadowOffset = CGSize(width: 0, height: 1)

        alwaysClockSurface.addSubview(alwaysLiveDotView)
        alwaysClockSurface.addSubview(alwaysProgressLabel)
        alwaysClockSurface.addSubview(alwaysClockDivider)
        alwaysClockSurface.addSubview(alwaysClockLabel)
        view.addSubview(alwaysClockSurface)
        updateAlwaysClockLayoutIfNeeded(forceMeasure: true)

        buildClearLogoAdjustPanel()
        buildSubtitleAdjustPanel()
        buildSpeedAdjustPanel()

        // 8. Draggable, Expandable, Collapsible Non-Modal Floating AI Companion Window
        floatingAiWindowView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(floatingAiWindowView)
        NSLayoutConstraint.activate([
            floatingAiWindowView.topAnchor.constraint(equalTo: view.topAnchor),
            floatingAiWindowView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            floatingAiWindowView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            floatingAiWindowView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
    }

    private func configureInlineBannerButton(_ button: UIButton, title: String, primary: Bool) {
        button.setTitle(title, for: .normal)
        button.titleLabel?.font = MarcoTypography.badge
        button.applyContinuousCorners(12)
        if primary {
            button.backgroundColor = .white
            button.setTitleColor(UIColor(red: 0.05, green: 0.06, blue: 0.08, alpha: 1.0), for: .normal)
        } else {
            button.backgroundColor = UIColor.white.withAlphaComponent(0.16)
            button.setTitleColor(.white, for: .normal)
        }
        if #available(iOS 15.0, *) {
            var attr = AttributedString(title)
            attr.font = MarcoTypography.badge
            var cfg = UIButton.Configuration.plain()
            cfg.attributedTitle = attr
            cfg.baseForegroundColor = primary ? UIColor(red: 0.05, green: 0.06, blue: 0.08, alpha: 1.0) : .white
            cfg.contentInsets = NSDirectionalEdgeInsets(top: 6, leading: 12, bottom: 6, trailing: 12)
            button.configuration = cfg
        } else {
            button.contentEdgeInsets = UIEdgeInsets(top: 6, left: 12, bottom: 6, right: 12)
        }
    }

    // MARK: - Gesture State Machine

    private func installGestures() {
        let doubleTap = UITapGestureRecognizer(target: self, action: #selector(handleDoubleTap(_:)))
        doubleTap.numberOfTapsRequired = 2
        doubleTap.delegate = self

        let singleTap = UITapGestureRecognizer(target: self, action: #selector(handleSingleTap(_:)))
        singleTap.numberOfTapsRequired = 1
        singleTap.require(toFail: doubleTap)
        singleTap.delegate = self

        let longPress = UILongPressGestureRecognizer(target: self, action: #selector(handleLongPress(_:)))
        longPress.minimumPressDuration = 0.36
        longPress.allowableMovement = 14
        longPress.delegate = self

        let pan = UIPanGestureRecognizer(target: self, action: #selector(handlePanGesture(_:)))
        pan.maximumNumberOfTouches = 1
        pan.delegate = self

        gestureOverlayView.addGestureRecognizer(singleTap)
        gestureOverlayView.addGestureRecognizer(doubleTap)
        gestureOverlayView.addGestureRecognizer(longPress)
        gestureOverlayView.addGestureRecognizer(pan)
    }

    private func resetTransientInteractionState(
        keepActiveSpeedRate: Bool = false,
        resetMenuCount: Bool = true
    ) {
        if let originalRate = rateBeforeLongPress {
            rateBeforeLongPress = nil
            longPressLockArmed = false
            longPressLastNotch = nil
            stopLongPressChevronWaveAnimation()
            longPressDismissWorkItem?.cancel()
            longPressDismissWorkItem = nil
            longPressPill.alpha = 0
            longPressPill.isHidden = true
            longPressPill.transform = .identity
            if !keepActiveSpeedRate {
                applyPlaybackRate(originalRate, persist: false)
            }
        }
        if panAxis != .undecided {
            panAxis = .undecided
            hideGestureHud()
        }
        if resetMenuCount && activePresentedMenuCount > 0 {
            activePresentedMenuCount = 0
        }
    }

    public func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        if isDismissing || isReturningToMiniPortrait {
            return false
        }
        if let touchedView = touch.view {
            if !floatingAiWindowView.isHidden && touchedView.isDescendant(of: floatingAiWindowView) {
                return false
            }
            var cursor: UIView? = touchedView
            while let current = cursor {
                if current is UIControl || current is AVRoutePickerView {
                    return false
                }
                if current === gestureOverlayView || current === view {
                    break
                }
                cursor = current.superview
            }
            if touchedView.isDescendant(of: topHudContainer)
                || touchedView.isDescendant(of: backButtonGlass)
                || touchedView.isDescendant(of: topRightGlassCapsule)
                || touchedView.isDescendant(of: mergedTopRightMoreButton)
                || touchedView.isDescendant(of: centerTransportStack)
                || touchedView.isDescendant(of: lockToggleButton)
                || touchedView.isDescendant(of: aiFloatingButton)
                || touchedView.isDescendant(of: bottomBarSurface)
                || touchedView.isDescendant(of: clearLogoAdjustPanel)
                || touchedView.isDescendant(of: subtitleAdjustPanel)
                || touchedView.isDescendant(of: speedAdjustPanel)
                || touchedView.isDescendant(of: duoTabletopDeckAccessoryBar)
                || touchedView.isDescendant(of: portraitToLandscapeButton)
                || touchedView.isDescendant(of: skipBannerSurface)
                || touchedView.isDescendant(of: sleepBannerSurface)
                || touchedView.isDescendant(of: errorOverlaySurface)
            {
                return false
            }
        }
        return true
    }

    @objc private func handleSingleTap(_ recognizer: UITapGestureRecognizer) {
        guard !isDismissing, !isReturningToMiniPortrait else { return }
        if isClearLogoAdjustPanelVisible {
            dismissClearLogoAdjustPanel(animated: true)
            return
        }
        if isSpeedAdjustPanelVisible {
            dismissSpeedAdjustPanel(animated: true)
            return
        }
        if isSubtitleAdjustPanelVisible {
            dismissSubtitleAdjustPanel(animated: true)
            return
        }
        if isScreenLocked {
            flashLockButton()
            return
        }
        setHudVisible(!isHudVisible, animated: true)
    }

    @objc private func handleDoubleTap(_ recognizer: UITapGestureRecognizer) {
        guard !isDismissing, !isReturningToMiniPortrait else { return }
        let location = recognizer.location(in: view)
        let width = max(1, view.bounds.width)
        let ratio = location.x / width
        let prefs = storage.preferences()
        let action: DoubleTapZoneAction
        if ratio < (1.0 / 3.0) {
            action = prefs.doubleTapLeftAction
        } else if ratio <= (2.0 / 3.0) {
            action = prefs.doubleTapCenterAction
        } else {
            action = prefs.doubleTapRightAction
        }

        if isScreenLocked {
            if action == .toggleScreenLock {
                performDoubleTapAction(action)
            } else {
                flashLockButton()
            }
            return
        }

        performDoubleTapAction(action)
    }

    public func performDoubleTapAction(_ action: DoubleTapZoneAction) {
        switch action {
        case .seekBackward10:
            guard !context.isLive else { return }
            seekRelative(deltaMs: -10_000)
            showTemporaryGesturePill(symbol: "gobackward.10", text: "-10秒", progress: nil)
            MarcoHaptics.light()

        case .seekBackward15:
            guard !context.isLive else { return }
            seekRelative(deltaMs: -15_000)
            showTemporaryGesturePill(symbol: "gobackward.15", text: "-15秒", progress: nil)
            MarcoHaptics.light()

        case .togglePlayPause:
            togglePlayPause()
            showTemporaryGesturePill(
                symbol: isPlaying ? "play.fill" : "pause.fill",
                text: isPlaying ? "播放" : "已暂停",
                progress: nil
            )
            MarcoHaptics.medium()

        case .seekForward10:
            guard !context.isLive else { return }
            seekRelative(deltaMs: 10_000)
            showTemporaryGesturePill(symbol: "goforward.10", text: "+10秒", progress: nil)
            MarcoHaptics.light()

        case .seekForward15:
            guard !context.isLive else { return }
            seekRelative(deltaMs: 15_000)
            showTemporaryGesturePill(symbol: "goforward.15", text: "+15秒", progress: nil)
            MarcoHaptics.light()

        case .cycleAspectRatio:
            let modes = MarcoVideoAspectMode.allCases
            let currentIdx = modes.firstIndex(of: aspectMode) ?? 0
            let nextMode = modes[(currentIdx + 1) % max(1, modes.count)]
            applyAspectMode(nextMode, showBannerToast: false)
            showTemporaryGesturePill(symbol: nextMode.symbolName, text: nextMode.displayTitle, progress: nil)
            MarcoHaptics.selection()

        case .toggleDanmu:
            guard !context.isLive else { return }
            let nextEnabled = !danmakuView.isDanmakuEnabled
            danmakuView.isDanmakuEnabled = nextEnabled
            danmuSettings.enabled = nextEnabled
            storage.saveDanmuSettings(danmuSettings)
            refreshDanmakuButtonAppearance()
            scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
            if nextEnabled && !context.demoPreviewMode {
                if danmakuView.loadedCommentCount > 0 {
                    danmakuView.setPaused(!isPlaying)
                    danmakuView.updatePlaybackTime(ms: currentPositionMs, isPlaying: isPlaying)
                } else {
                    fetchDanmakuForCurrentEpisode(userInitiated: true)
                }
            } else if !nextEnabled {
                invalidateInFlightDanmuTasks()
            }
            showTemporaryGesturePill(
                symbol: nextEnabled ? "captions.bubble.fill" : "captions.bubble",
                text: nextEnabled ? "弹幕已开启" : "弹幕已关闭",
                progress: nil
            )
            MarcoHaptics.selection()

        case .toggleSubtitle:
            if !isSubtitleVisible {
                if let extKey = activeExternalSubtitleKey,
                   let idx = availableExternalSubtitles.firstIndex(where: { Self.externalSubtitleKey(for: $0) == extKey })
                {
                    selectExternalSubtitleTrack(availableExternalSubtitles[idx], displayIndex: idx, showBannerToast: false)
                } else if !subtitleTracks.isEmpty {
                    let targetId = lastSelectedSubtitleTrackId.flatMap { savedId in
                        subtitleTracks.first(where: { $0.id == savedId })?.id
                    } ?? subtitleTracks.first?.id
                    selectSubtitleTrack(targetId, showBannerToast: false)
                } else if let firstExt = availableExternalSubtitles.first {
                    selectExternalSubtitleTrack(firstExt, displayIndex: 0, showBannerToast: false)
                } else {
                    isSubtitleVisible = true
                    renderTimeSyncedExternalOrAiSubtitle(at: currentPositionMs)
                }
            } else {
                if let currentSelected = subtitleTracks.first(where: { $0.isSelected }) {
                    lastSelectedSubtitleTrackId = currentSelected.id
                }
                selectSubtitleTrack(nil, showBannerToast: false)
            }
            showTemporaryGesturePill(
                symbol: isSubtitleVisible ? "captions.bubble.fill" : "captions.bubble",
                text: isSubtitleVisible ? "字幕已开启" : "字幕已关闭",
                progress: nil
            )
            MarcoHaptics.selection()

        case .nextEpisode:
            if !context.isLive {
                advanceToNextEpisode(autoTriggered: false)
                showTemporaryGesturePill(symbol: "forward.end.fill", text: "下一集", progress: nil)
                MarcoHaptics.light()
            } else {
                handleNextLiveChannelTapped()
                if liveFlatChannels.count > 1 {
                    showTemporaryGesturePill(symbol: "forward.end.fill", text: "下一台", progress: nil)
                }
            }

        case .toggleScreenLock:
            isScreenLocked.toggle()
            let symbol = isScreenLocked ? "lock.fill" : "lock.open"
            lockToggleButton.setSymbol(symbol, pointSize: 16)
            setHudVisible(!isScreenLocked, animated: true)
            showTemporaryGesturePill(
                symbol: symbol,
                text: isScreenLocked ? "已锁屏" : "已解锁",
                progress: nil
            )
            MarcoHaptics.medium()

        case .none:
            break
        }
    }

    private func startLongPressChevronWaveAnimation() {
        stopLongPressChevronWaveAnimation()
        guard !UIAccessibility.isReduceMotionEnabled else { return }
        for (idx, iv) in longPressChevronViews.enumerated() {
            iv.alpha = 0.28
            let anim = CAKeyframeAnimation(keyPath: "opacity")
            anim.values = [0.25, 1.0, 0.25, 0.25]
            anim.keyTimes = [0.0, 0.30, 0.65, 1.0]
            anim.duration = 0.72
            anim.beginTime = CACurrentMediaTime() + Double(idx) * 0.14
            anim.repeatCount = .infinity
            iv.layer.add(anim, forKey: "marco.longpress.chevron.wave")
        }
    }

    private func stopLongPressChevronWaveAnimation() {
        for iv in longPressChevronViews {
            iv.layer.removeAnimation(forKey: "marco.longpress.chevron.wave")
            iv.alpha = 0.92
        }
    }

    private func updateLongPressPillVisuals(
        speed: Double,
        isLockArmed: Bool,
        lockPullProgress: Double,
        lockedConfirmed: Bool = false
    ) {
        let formatted = PlayerSpeedGestureMath.formatSpeed(speed)
        longPressLabel.text = formatted
        let gaugeWidth = max(6.0, 144.0 * CGFloat(PlayerSpeedGestureMath.normalizedProgress(for: speed)))
        longPressGaugeFillWidthConstraint?.constant = gaugeWidth

        if lockedConfirmed {
            stopLongPressChevronWaveAnimation()
            longPressLockIconView.image = MarcoSymbols.image("lock.fill", pointSize: 11, weight: .bold)?
                .withRenderingMode(.alwaysTemplate)
            longPressLockIconView.tintColor = UIColor(red: 0.20, green: 0.90, blue: 0.56, alpha: 1.0)
            longPressLockBadge.backgroundColor = UIColor(red: 0.20, green: 0.90, blue: 0.56, alpha: 0.28)
            longPressLockBadge.transform = CGAffineTransform(scaleX: 1.14, y: 1.14)
            longPressGaugeFill.backgroundColor = UIColor(red: 0.20, green: 0.90, blue: 0.56, alpha: 1.0)
            longPressHintLabel.text = "已锁定 \(formatted) 倍速播放"
            longPressHintLabel.textColor = UIColor(red: 0.55, green: 0.98, blue: 0.76, alpha: 1.0)
        } else if isLockArmed {
            longPressLockIconView.image = MarcoSymbols.image("lock.fill", pointSize: 11, weight: .bold)?
                .withRenderingMode(.alwaysTemplate)
            longPressLockIconView.tintColor = MarcoColors.ratingGold
            longPressLockBadge.backgroundColor = MarcoColors.ratingGold.withAlphaComponent(0.32)
            longPressGaugeFill.backgroundColor = MarcoColors.ratingGold
            longPressHintLabel.text = "↑ 松手锁定 \(formatted)"
            longPressHintLabel.textColor = MarcoColors.ratingGold
        } else {
            longPressLockIconView.image = MarcoSymbols.image("lock.open.fill", pointSize: 11, weight: .semibold)?
                .withRenderingMode(.alwaysTemplate)
            longPressLockIconView.tintColor = UIColor.white.withAlphaComponent(0.74)
            longPressLockBadge.backgroundColor = UIColor.white.withAlphaComponent(0.14)
            longPressGaugeFill.backgroundColor = MarcoColors.accentTint
            longPressHintLabel.text = lockPullProgress > 0.22
                ? "↑ 继续上滑锁定 \(formatted)"
                : "← 左右滑调速 · ↑ 上滑锁定"
            longPressHintLabel.textColor = UIColor.white.withAlphaComponent(0.78)
        }
        // Never draw a border on `longPressPill.layer` directly (`MarcoGlassSurfaceView` rounds its inner
        // `effectView`, not its outer host layer, which would otherwise paint a harsh rectangular frame).
        longPressPill.layer.borderWidth = 0
        longPressPill.layer.borderColor = nil

        let liftY = lockedConfirmed ? 0.0 : (-CGFloat(lockPullProgress) * 11.0)
        let scale: CGFloat = lockedConfirmed ? 1.04 : (1.0 + CGFloat(lockPullProgress) * 0.035)
        longPressPill.transform = CGAffineTransform(translationX: 0, y: liftY).scaledBy(x: scale, y: scale)
        longPressPill.layoutIfNeeded()
    }

    @objc private func handleLongPress(_ recognizer: UILongPressGestureRecognizer) {
        guard !isDismissing, !isReturningToMiniPortrait, !isScreenLocked, !context.isLive else { return }
        switch recognizer.state {
        case .began:
            guard rateBeforeLongPress == nil, !isHudVisible, !isAnyInlineAdjustPanelVisible else { return }
            longPressDismissWorkItem?.cancel()
            longPressDismissWorkItem = nil
            rateBeforeLongPress = currentRate
            longPressOriginPoint = recognizer.location(in: view)
            let initialBoost = PlayerSpeedGestureMath.defaultLongPressBoostSpeed
            longPressActiveRate = Float(initialBoost)
            longPressLockArmed = false
            longPressLastNotch = initialBoost
            applyPlaybackRate(longPressActiveRate, persist: false)

            longPressPill.isHidden = false
            longPressPill.alpha = 0
            longPressLockBadge.transform = .identity
            updateLongPressPillVisuals(speed: initialBoost, isLockArmed: false, lockPullProgress: 0)
            longPressPill.transform = CGAffineTransform(translationX: 0, y: -8).scaledBy(x: 0.90, y: 0.90)
            startLongPressChevronWaveAnimation()
            UIView.animate(
                withDuration: 0.26,
                delay: 0,
                usingSpringWithDamping: 0.78,
                initialSpringVelocity: 0.35,
                options: [.allowUserInteraction, .beginFromCurrentState]
            ) {
                self.longPressPill.alpha = 1
                self.longPressPill.transform = .identity
            }
            MarcoHaptics.medium()

        case .changed:
            guard rateBeforeLongPress != nil else { return }
            let loc = recognizer.location(in: view)
            let dx = Double(loc.x - longPressOriginPoint.x)
            let dy = Double(loc.y - longPressOriginPoint.y)
            let sample = PlayerSpeedGestureMath.evaluateLongPressDrag(
                dx: dx,
                dy: dy,
                containerWidthPt: Double(max(240.0, view.bounds.width)),
                previousSpeed: Double(longPressActiveRate),
                currentlyArmedForLock: longPressLockArmed
            )

            let prevLockArmed = longPressLockArmed
            let prevSpeed = Double(longPressActiveRate)
            longPressLockArmed = sample.isLockArmed

            if abs(sample.speed - prevSpeed) >= 0.01 {
                longPressActiveRate = Float(sample.speed)
                applyPlaybackRate(longPressActiveRate, persist: false)
                if let notch = sample.snappedNotch, longPressLastNotch != notch {
                    longPressLastNotch = notch
                    MarcoHaptics.selection()
                    if !UIAccessibility.isReduceMotionEnabled {
                        UIView.animate(withDuration: 0.09, animations: {
                            self.longPressLabel.transform = CGAffineTransform(scaleX: 1.12, y: 1.12)
                        }) { _ in
                            UIView.animate(withDuration: 0.14) {
                                self.longPressLabel.transform = .identity
                            }
                        }
                    }
                } else if sample.snappedNotch == nil {
                    longPressLastNotch = nil
                }
            }

            if prevLockArmed != sample.isLockArmed {
                MarcoHaptics.medium()
                let armed = sample.isLockArmed
                if !UIAccessibility.isReduceMotionEnabled {
                    UIView.animate(
                        withDuration: 0.22,
                        delay: 0,
                        usingSpringWithDamping: 0.62,
                        initialSpringVelocity: 0.5,
                        options: [.allowUserInteraction, .beginFromCurrentState]
                    ) {
                        self.longPressLockBadge.transform = armed
                            ? CGAffineTransform(scaleX: 1.24, y: 1.24)
                            : .identity
                    } completion: { _ in
                        if armed && self.longPressLockArmed {
                            UIView.animate(withDuration: 0.16, delay: 0, options: [.allowUserInteraction, .beginFromCurrentState]) {
                                self.longPressLockBadge.transform = CGAffineTransform(scaleX: 1.12, y: 1.12)
                            }
                        }
                    }
                } else {
                    longPressLockBadge.transform = armed ? CGAffineTransform(scaleX: 1.12, y: 1.12) : .identity
                }
            }

            updateLongPressPillVisuals(
                speed: sample.speed,
                isLockArmed: sample.isLockArmed,
                lockPullProgress: sample.lockPullProgress
            )

        case .ended:
            guard let original = rateBeforeLongPress else { return }
            rateBeforeLongPress = nil
            let shouldLock = longPressLockArmed
            let finalSpeed = Double(longPressActiveRate)
            longPressLockArmed = false

            if shouldLock {
                applyPlaybackRate(Float(finalSpeed), persist: true)
                updateLongPressPillVisuals(
                    speed: finalSpeed,
                    isLockArmed: true,
                    lockPullProgress: 0,
                    lockedConfirmed: true
                )
                MarcoHaptics.success()
                if !UIAccessibility.isReduceMotionEnabled {
                    UIView.animate(
                        withDuration: 0.28,
                        delay: 0,
                        usingSpringWithDamping: 0.66,
                        initialSpringVelocity: 0.4,
                        options: [.allowUserInteraction, .beginFromCurrentState]
                    ) {
                        self.longPressPill.transform = CGAffineTransform(scaleX: 1.05, y: 1.05)
                    } completion: { _ in
                        UIView.animate(withDuration: 0.18) {
                            self.longPressPill.transform = .identity
                        }
                    }
                }
                let hideWork = DispatchWorkItem { [weak self] in
                    guard let self = self, self.rateBeforeLongPress == nil else { return }
                    UIView.animate(withDuration: 0.22, animations: {
                        self.longPressPill.alpha = 0
                        self.longPressPill.transform = CGAffineTransform(translationX: 0, y: -6).scaledBy(x: 0.94, y: 0.94)
                    }) { _ in
                        guard self.rateBeforeLongPress == nil else { return }
                        self.longPressPill.isHidden = true
                        self.longPressPill.transform = .identity
                    }
                }
                longPressDismissWorkItem = hideWork
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.92, execute: hideWork)
            } else {
                stopLongPressChevronWaveAnimation()
                applyPlaybackRate(original, persist: false)
                UIView.animate(withDuration: 0.18, animations: {
                    self.longPressPill.alpha = 0
                    self.longPressPill.transform = CGAffineTransform(translationX: 0, y: -6).scaledBy(x: 0.92, y: 0.92)
                }) { _ in
                    guard self.rateBeforeLongPress == nil else { return }
                    self.longPressPill.isHidden = true
                    self.longPressPill.transform = .identity
                }
            }

        case .cancelled, .failed:
            stopLongPressChevronWaveAnimation()
            longPressLockArmed = false
            if let original = rateBeforeLongPress {
                rateBeforeLongPress = nil
                applyPlaybackRate(original, persist: false)
            }
            UIView.animate(withDuration: 0.16, animations: {
                self.longPressPill.alpha = 0
            }) { _ in
                self.longPressPill.isHidden = true
                self.longPressPill.transform = .identity
            }
        default:
            break
        }
    }

    @objc private func handlePanGesture(_ recognizer: UIPanGestureRecognizer) {
        guard !isDismissing, !isReturningToMiniPortrait, !isScreenLocked, rateBeforeLongPress == nil else { return }
        let translation = recognizer.translation(in: view)
        let location = recognizer.location(in: view)

        switch recognizer.state {
        case .began:
            panAxis = .undecided
            panStartPositionMs = currentPositionMs
            panTargetPositionMs = currentPositionMs
            panStartBrightness = UIScreen.main.brightness
            panStartVolume = avEngine.currentSystemVolume()

        case .changed:
            if panAxis == .undecided {
                let absX = abs(translation.x)
                let absY = abs(translation.y)
                guard max(absX, absY) >= 10 else { return }
                if absX > absY && !context.isLive && currentDurationMs > 0 {
                    panAxis = .horizontalSeek
                } else if absY >= absX {
                    panAxis = location.x < view.bounds.width * 0.5 ? .verticalBrightness : .verticalVolume
                } else {
                    return
                }
            }

            switch panAxis {
            case .horizontalSeek:
                let width = max(240.0, view.bounds.width)
                let maxSpanMs = min(Double(currentDurationMs), 180_000.0)
                let deltaMs = Int64((Double(translation.x / width) * maxSpanMs).rounded())
                panTargetPositionMs = min(max(0, panStartPositionMs + deltaMs), currentDurationMs)
                let sign = deltaMs >= 0 ? "+" : "-"
                let label = "\(Self.formatTime(ms: panTargetPositionMs))  (\(sign)\(Self.formatTime(ms: abs(deltaMs))))"
                let progress = currentDurationMs > 0 ? Float(panTargetPositionMs) / Float(currentDurationMs) : 0
                showGestureHud(
                    symbol: deltaMs >= 0 ? "goforward" : "gobackward",
                    text: label,
                    progress: progress
                )

            case .verticalBrightness:
                let height = max(220.0, view.bounds.height * 0.65)
                let nextBrightness = min(max(0.0, panStartBrightness - (translation.y / height)), 1.0)
                UIScreen.main.brightness = nextBrightness
                showGestureHud(
                    symbol: nextBrightness < 0.3 ? "sun.min.fill" : "sun.max.fill",
                    text: "\(Int((nextBrightness * 100).rounded()))%",
                    progress: Float(nextBrightness)
                )

            case .verticalVolume:
                let height = max(220.0, view.bounds.height * 0.65)
                let nextVol = Float(min(max(0.0, Double(panStartVolume) - Double(translation.y / height)), 1.0))
                let applied = avEngine.setSystemVolume(nextVol)
                showGestureHud(
                    symbol: applied <= 0.01 ? "speaker.slash.fill" : "speaker.wave.2.fill",
                    text: "\(Int((applied * 100).rounded()))%",
                    progress: applied
                )

            case .undecided:
                break
            }

        case .ended, .cancelled, .failed:
            if panAxis == .horizontalSeek {
                seekToPosition(ms: panTargetPositionMs)
            }
            panAxis = .undecided
            hideGestureHud()

        default:
            break
        }
    }

    private func showGestureHud(symbol: String, text: String, progress: Float?) {
        gestureHudIconView.image = MarcoSymbols.image(symbol, pointSize: 18, weight: .semibold)
        gestureHudLabel.text = text
        if let progress = progress {
            gestureHudBarTrack.isHidden = false
            gestureHudBarFillWidthConstraint?.constant = CGFloat(min(max(progress, 0), 1)) * 112.0
        } else {
            gestureHudBarTrack.isHidden = true
        }
        gestureHudSurface.isHidden = false
        gestureHudSurface.alpha = 1
    }

    private func showTemporaryGesturePill(symbol: String, text: String, progress: Float?) {
        showGestureHud(symbol: symbol, text: text, progress: progress)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.75) { [weak self] in
            guard let self = self, self.panAxis == .undecided else { return }
            self.hideGestureHud()
        }
    }

    private func hideGestureHud() {
        UIView.animate(withDuration: 0.18, animations: {
            self.gestureHudSurface.alpha = 0
        }) { _ in
            if self.gestureHudSurface.alpha == 0 {
                self.gestureHudSurface.isHidden = true
            }
        }
    }

    // MARK: - Episode Loading & Dual-Engine Orchestration

    private func currentLine() -> CmsLine? {
        guard lines.indices.contains(currentLineIndex) else { return nil }
        return lines[currentLineIndex]
    }

    private func currentEpisode() -> CmsEpisode? {
        guard let line = currentLine(), line.episodes.indices.contains(currentEpisodeIndex) else { return nil }
        return line.episodes[currentEpisodeIndex]
    }

    private func openCurrentEpisode(
        startPositionMs: Int64,
        bypassPrewarmer: Bool = false,
        ensureProxiesHealthy: Bool = false,
        qualityPreferenceOverride: String? = nil
    ) {
        foregroundStallWatchdogWorkItem?.cancel()
        foregroundStallWatchdogWorkItem = nil
        needsFreshReopenOnNextPlay = false
        resolveTask?.cancel()
        invalidateInFlightDanmuTasks()
        cancelPendingSubtitleSelection()
        realtimeSubtitleTranslator.resetForEpisodeChange()
        floatingAiWindowStatusHint = ""
        lastPlaybackErrorSummary = ""
        cleanupExternalSubtitleTempFiles()
        playbackSession.prepareSubtitles(for: MarcoSharedPlaybackSession.makeStreamKey(
            site: context.site, lineIndex: currentLineIndex,
            episodeIndex: currentEpisodeIndex, episodeUrl: currentEpisode()?.url ?? context.directStreamURL ?? ""
        ))
        dismissSkipBanner()
        errorOverlaySurface.isHidden = true
        errorAuthActionButton.isHidden = true
        pendingNetdiskAuthIssue = nil
        pendingNetdiskAuthPriorCredential = ""
        introHandledForEpisode = false
        outroHandledForEpisode = false
        hasSniffedFallbackForCurrentLoad = false
        hasRetriedNetdiskTranscodeForCurrentLoad = (qualityPreferenceOverride?.lowercased() == "transcode")
        hasSeenUnknownFormatForCurrentLoad = false
        lastProxyUpstreamFailureForCurrentLoad = nil
        isEscalatingSilently = false
        fallbackEscalator = nil
        playbackSession.isStreamLoaded = false
        playbackSession.loadedStreamKey = nil
        playbackSession.currentResolvedPlayback = nil
        playbackSession.currentResolvedHeaders = [:]
        playbackSession.audioTracks = []
        playbackSession.subtitleTracks = []
        currentResolvedHeaders = [:]
        currentOriginalStreamURL = ""
        currentResolvedDanmakuUrls = []
        cachedFongmiDanmuCandidates = []
        activeFongmiCandidateUrl = nil
        danmakuView.clear()
        currentTrackSpec = MediaTrackSpec()
        audioTracks = []
        subtitleTracks = []
        availableExternalSubtitles = []
        locallyImportedExternalSubtitles = []
        parsedExternalCuesByKey = [:]
        rawExternalTextByKey = [:]
        localUtf8FileUrlByKey = [:]
        activeExternalSubtitleKey = nil
        activeMpvSubText = ""
        lastSelectedSubtitleTrackId = nil
        isSubtitleVisible = true
        originalExternalSubtitleRaw = ""
        originalSubtitleCues = []
        aiRefinedSubtitleCues = []
        activeSubtitleReport = nil
        isUsingAiRefinedSubtitle = false
        isAiSubtitleOverwritingIncomplete = false
        isRefiningSubtitles = false
        clearActiveAiRefinedTempSrt()
        recentLiveSubtitleLines = []
        activeLiveCueRawKey = ""
        let aiCfg = storage.aiConfig()
        aiSubtitleDisplayStyle = aiCfg.subtitleDisplayStyle
        if aiCfg.enabled && aiCfg.subtitleTranslateEnabled && aiCfg.subtitleRefinementMode == .alwaysRefine && !context.isPrivate {
            isUsingAiRefinedSubtitle = true
        }
        subtitleBackdropView.alpha = 1.0
        portraitSubtitleDanmakuDeck.alpha = 1.0
        invalidateSubtitleCueRenderCache()
        applyRenderedSubtitleText(nil)
        hasSuppressedAvNativeSubtitles = false
        hasAttemptedFastDirectReopenAfterBackground = false
        pendingDeferredDanmakuLoad = false
        lastFetchedExternalSubtitleSignature = ""
        currentPositionMs = max(0, startPositionMs)
        currentDurationMs = 0
        currentBufferedMs = 0

        refreshMetadataLabels()
        updateSpecBadgesUI()
        refreshEpisodeNavigationVisibility()
        refreshLiveChannelControlsAvailability()
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.lines, .audio, .danmuSubtitle, .skip, .more])
        schedulePostFirstFrameNonCriticalLoads()

        if context.demoPreviewMode {
            startDemoPreviewPlayback(startPositionMs: startPositionMs)
            return
        }

        if !context.isLive {
            restoreSubtitleChoice()
            fetchEpisodeExternalSubtitlesIfNeeded()
        }

        setBufferingOverlay(visible: true, text: "正在解析片源...")

        // Capture previous proxy leases WITHOUT revoking yet so takeOrAwaitPrewarmed liveness checks
        // never revoke a live lease out from under a same-episode handoff.
        let previousHeaderSid = activeHeaderProxySessionId
        let previousRangeRid = activeRangeProxyResourceId
        let previousOfflineLease = activeOfflineHlsLease
        activeHeaderProxySessionId = nil
        activeRangeProxyResourceId = nil
        activeOfflineHlsLease = nil

        let line = currentLine()
        let episode = currentEpisode()
        let directUrl = context.directStreamURL?.trimmingCharacters(in: .whitespacesAndNewlines)

        resolveTask = Task { [weak self] in
            guard let self = self else { return }
            var didRevokePreviousLeases = false
            do {
                if ensureProxiesHealthy {
                    await AppStateStore.shared.ensurePlaybackProxiesHealthyForReload(rotatePools: bypassPrewarmer)
                    try Task.checkCancellation()
                }
                var resolvedURL: URL
                var resolvedHeaders: [String: String]
                var originalUrlStr: String
                var badge: String
                var resolvedPlaybackObj: ResolvedPlayback?

                if let rawDirect = directUrl, !rawDirect.isEmpty {
                    let (url, hdrs) = try await self.prepareDirectStreamURL(rawDirect, headers: self.context.directHeaders)
                    resolvedURL = url
                    resolvedHeaders = hdrs
                    originalUrlStr = url.absoluteString
                    badge = self.context.isLive ? "LIVE" : ""
                } else if let site = self.context.site, let ep = episode {
                    let prewarmed: ResolvedPlayback?
                    let configParses = AppStateStore.shared.config.parses
                    if !bypassPrewarmer, qualityPreferenceOverride == nil, let line {
                        prewarmed = await PlaybackStreamPrewarmer.shared.takeOrAwaitPrewarmed(
                            site: site, line: line, episode: ep, parses: configParses,
                            timeoutSeconds: 2.5,
                            headerProxy: self.headerProxy,
                            rangeProxy: self.rangeProxy
                        )
                    } else {
                        prewarmed = nil
                    }
                    let resolved: ResolvedPlayback
                    let wasPrewarmerHit: Bool
                    if let hit = prewarmed {
                        resolved = hit
                        wasPrewarmerHit = true
                    } else {
                        try Task.checkCancellation()
                        wasPrewarmerHit = false
                        resolved = try await self.cmsClient.resolvePlayableStream(
                            site: site,
                            lineName: line?.name ?? "",
                            episode: ep,
                            parses: configParses,
                            storage: self.storage,
                            headerProxy: self.headerProxy,
                            rangeProxy: self.rangeProxy,
                            qualityPreferenceOverride: qualityPreferenceOverride
                        )
                    }
                    if Task.isCancelled {
                        // Resolution may have handed us a proxy just as the screen closed.
                        self.revokePreviousProxyLeases(
                            headerSid: resolved.headerProxySessionId,
                            rangeRid: resolved.rangeProxyResourceId,
                            offlineLease: nil,
                            keepingHeaderSid: self.activeHeaderProxySessionId,
                            keepingRangeRid: self.activeRangeProxyResourceId
                        )
                        throw CancellationError()
                    }
                    resolvedPlaybackObj = resolved
                    self.activeHeaderProxySessionId = resolved.headerProxySessionId
                    self.activeRangeProxyResourceId = resolved.rangeProxyResourceId
                    if !wasPrewarmerHit,
                       let sid = resolved.headerProxySessionId,
                       !sid.isEmpty
                    {
                        let proxy = self.headerProxy
                        Task.detached(priority: .userInitiated) {
                            await proxy.prewarmSession(sid)
                        }
                    }
                    resolvedURL = try await self.wrapOfflineHlsIfNeeded(url: resolved.playableUrl)
                    resolvedHeaders = resolved.headers
                    originalUrlStr = resolved.originalUrl
                    badge = resolved.resolutionBadge
                } else if let ep = episode, !ep.url.isEmpty {
                    let (url, hdrs) = try await self.prepareDirectStreamURL(ep.url, headers: ep.headers)
                    resolvedURL = url
                    resolvedHeaders = hdrs
                    originalUrlStr = url.absoluteString
                    badge = ""
                } else {
                    throw MarcoError.invalidFormat("当前剧集缺少可播放地址")
                }

                // Revoke ONLY previous leases whose IDs differ from the newly adopted ones.
                didRevokePreviousLeases = true
                self.revokePreviousProxyLeases(
                    headerSid: previousHeaderSid,
                    rangeRid: previousRangeRid,
                    offlineLease: previousOfflineLease,
                    keepingHeaderSid: self.activeHeaderProxySessionId,
                    keepingRangeRid: self.activeRangeProxyResourceId,
                    keepingOfflineLease: self.activeOfflineHlsLease
                )

                // Automatic headless WKWebView sniff when stream resolution yields a non-direct HTML/web page URL.
                if Self.isLikelyWebPageURL(originalUrlStr) {
                    self.hasSniffedFallbackForCurrentLoad = true
                    let candidates = self.buildWebSniffCandidates(
                        primaryUrl: originalUrlStr,
                        primaryHeaders: resolvedHeaders,
                        site: self.context.site,
                        episode: episode
                    )
                    if let sniffed = try await self.attemptHeadlessWebSniffFallback(candidates: candidates) {
                        resolvedURL = sniffed.url
                        resolvedHeaders = sniffed.headers
                        originalUrlStr = sniffed.originalUrl
                        if badge.isEmpty {
                            badge = NetdiskShareResolver.inferResolutionBadge(from: originalUrlStr, fallbackQuality: "auto")
                        }
                    } else if Self.isExplicitHtmlDocumentURL(originalUrlStr) {
                        throw MarcoError.invalidFormat("网页嗅探未发现可播放的视频流")
                    }
                }

                try Task.checkCancellation()
                await self.routeAndStartResolvedStream(
                    resolvedURL: resolvedURL,
                    originalUrlStr: originalUrlStr,
                    headers: resolvedHeaders,
                    badge: badge,
                    resolvedPlayback: resolvedPlaybackObj,
                    startPositionMs: startPositionMs
                )

                if !self.context.isLive && self.danmuSettings.enabled {
                    await MainActor.run {
                        if self.hasTriggeredFirstFrameDeferredLoads {
                            self.fetchDanmakuForCurrentEpisode()
                        } else {
                            self.pendingDeferredDanmakuLoad = true
                        }
                    }
                }
            } catch is CancellationError {
                if !didRevokePreviousLeases {
                    self.revokePreviousProxyLeases(
                        headerSid: previousHeaderSid,
                        rangeRid: previousRangeRid,
                        offlineLease: previousOfflineLease,
                        keepingHeaderSid: self.activeHeaderProxySessionId,
                        keepingRangeRid: self.activeRangeProxyResourceId,
                        keepingOfflineLease: self.activeOfflineHlsLease
                    )
                }
                return
            } catch {
                if !didRevokePreviousLeases {
                    didRevokePreviousLeases = true
                    self.revokePreviousProxyLeases(
                        headerSid: previousHeaderSid,
                        rangeRid: previousRangeRid,
                        offlineLease: previousOfflineLease,
                        keepingHeaderSid: self.activeHeaderProxySessionId,
                        keepingRangeRid: self.activeRangeProxyResourceId,
                        keepingOfflineLease: self.activeOfflineHlsLease
                    )
                }
                if let authIssue = error.marcoNetdiskAuthIssue {
                    if Task.isCancelled { return }
                    await MainActor.run {
                        self.setBufferingOverlay(visible: false, text: nil)
                        self.showNetdiskAuthError(authIssue)
                    }
                    return
                }
                // Automatic headless web sniffer fallback when resolvePlayableStream fails on a web-wrapped URL.
                if !self.hasSniffedFallbackForCurrentLoad {
                    let fallbackCandidates = self.buildWebSniffCandidates(
                        primaryUrl: directUrl ?? episode?.url ?? "",
                        primaryHeaders: LiveCatalogParser.mergeHeaders([
                            self.context.site?.headers ?? [:],
                            episode?.headers ?? [:],
                            self.context.directHeaders,
                        ]),
                        site: self.context.site,
                        episode: episode
                    )
                    if !fallbackCandidates.isEmpty {
                        self.hasSniffedFallbackForCurrentLoad = true
                        if let sniffed = try? await self.attemptHeadlessWebSniffFallback(candidates: fallbackCandidates),
                           !Task.isCancelled
                        {
                            let sniffBadge = self.context.isLive
                                ? "LIVE"
                                : NetdiskShareResolver.inferResolutionBadge(from: sniffed.originalUrl, fallbackQuality: "auto")
                            await self.routeAndStartResolvedStream(
                                resolvedURL: sniffed.url,
                                originalUrlStr: sniffed.originalUrl,
                                headers: sniffed.headers,
                                badge: sniffBadge,
                                resolvedPlayback: nil,
                                startPositionMs: startPositionMs
                            )
                            if !self.context.isLive && self.danmuSettings.enabled {
                                await MainActor.run {
                                    if self.hasTriggeredFirstFrameDeferredLoads {
                                        self.fetchDanmakuForCurrentEpisode()
                                    } else {
                                        self.pendingDeferredDanmakuLoad = true
                                    }
                                }
                            }
                            return
                        }
                    }
                }
                if Task.isCancelled { return }
                await MainActor.run {
                    self.setBufferingOverlay(visible: false, text: nil)
                    self.showPlaybackError(error.localizedDescription)
                }
            }
        }
    }

    private func revokePreviousProxyLeases(
        headerSid: String?,
        rangeRid: String?,
        offlineLease: OfflineHlsLease?,
        keepingHeaderSid: String? = nil,
        keepingRangeRid: String? = nil,
        keepingOfflineLease: OfflineHlsLease? = nil
    ) {
        if let prevLease = offlineLease, prevLease !== keepingOfflineLease {
            prevLease.close()
        }
        if let prevSid = headerSid, !prevSid.isEmpty, prevSid != keepingHeaderSid {
            headerProxy.revokeSession(prevSid)
        }
        if let prevRid = rangeRid, !prevRid.isEmpty, prevRid != keepingRangeRid {
            let proxy = rangeProxy
            Task {
                await proxy.revokeResource(prevRid)
            }
        }
    }

    private static func isLoopbackHost(_ host: String?) -> Bool {
        guard let h = host?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(), !h.isEmpty else {
            return false
        }
        return h == "127.0.0.1" || h == "localhost" || h == "::1"
    }

    private static let explicitNonHlsProbeBypassContainers: Set<String> = [
        "mp4", "mkv", "mov", "avi", "flv", "webm", "m4v", "wmv", "mpg", "mpeg",
        "rmvb", "vob", "ogv", "3gp", "divx", "asf", "iso", "mp3", "m4a", "aac", "flac",
    ]

    /// Skips the blocking 200ms pre-flight HTTP magic-byte probe when the container is already
    /// unambiguously identified as a direct media file (or explicit `.m3u8` bound for `libmpv`),
    /// eliminating an extra DNS/TLS/HTTP round-trip before `loadfile` / `AVURLAsset` startup.
    internal static func shouldRunPreFlightFirstPacketProbe(
        originalUrlString: String,
        containerHint: String,
        prefersMpvEngine: Bool
    ) -> Bool {
        let lowerHint = containerHint.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if explicitNonHlsProbeBypassContainers.contains(lowerHint) {
            return false
        }
        let ext = (URL(string: CmsParser.normalizeUrl(originalUrlString))?.pathExtension ?? "").lowercased()
        if explicitNonHlsProbeBypassContainers.contains(ext) {
            return false
        }
        if prefersMpvEngine && (ext == "m3u8" || ext == "m3u" || lowerHint == "m3u8" || lowerHint == "m3u" || lowerHint == "hls") {
            return false
        }
        return true
    }

    /// Returns `true` when the active `LocalHeaderProxyServer` session belongs to a netdisk stream
    /// (e.g. Quark transcoded HLS `.m3u8`) that relies on origin-isolated `NetdiskHeaderPolicy`
    /// segment rewriting and must NOT be unwrapped to raw upstream URLs when routing to `libmpv`.
    private var isActiveNetdiskHeaderProxySession: Bool {
        guard activeHeaderProxySessionId != nil else { return false }
        let lineName = currentLine()?.name ?? ""
        if currentLine()?.isNetdiskLine == true { return true }
        if let epUrl = currentEpisode()?.url,
           NetdiskShareResolver.shouldInterceptForNativeNetdisk(rawUrl: epUrl, lineName: lineName)
        {
            return true
        }
        if NetdiskShareResolver.shouldInterceptForNativeNetdisk(rawUrl: currentOriginalStreamURL, lineName: lineName) {
            return true
        }
        return false
    }

    private var shouldRetainActiveHeaderProxySession: Bool {
        guard activeHeaderProxySessionId != nil else { return false }
        let hint = playbackSession.currentResolvedPlayback?.containerHint ?? currentEpisode()?.containerHint ?? ""
        let allowCert = playbackSession.currentResolvedPlayback?.allowInvalidCert ?? currentEpisode()?.allowInvalidCert ?? false
        return CmsClient.shouldRetainHeaderProxyForDirectOrMpv(
            originalUrlString: currentOriginalStreamURL,
            containerHint: hint,
            allowInvalidCert: allowCert,
            headers: currentResolvedHeaders
        )
    }

    /// Unified unwrap helper for Tier 1 (AVPlayer direct), Tier 3 (libmpv Metal hardware),
    /// and Tier 4 (libmpv multi-core software): preserves active netdisk range proxy, offline
    /// HLS leases, netdisk header-proxied HLS sessions, and Tier-3 HLS/disguised-TS header-proxy sessions;
    /// unwraps direct media containers natively to `libmpv` (`http-header-fields` + `tls-verify=no`)
    /// and allows Tier 4 direct FFmpeg transport fallback after proxied Tier 3 fails to load.
    private func unwrappedTargetForDirectOrMpv(
        allowTier4DirectBypass: Bool = false,
        forMpvEngine: Bool = false
    ) -> (url: URL, headers: [String: String])? {
        let allowCert = playbackSession.currentResolvedPlayback?.allowInvalidCert ?? currentEpisode()?.allowInvalidCert ?? false
        let hint = playbackSession.currentResolvedPlayback?.containerHint ?? currentEpisode()?.containerHint ?? ""
        let canUnwrapDirectForMpv = forMpvEngine
            && activeHeaderProxySessionId != nil
            && activeRangeProxyResourceId == nil
            && activeOfflineHlsLease == nil
            && CmsClient.canUnwrapDirectFileForMpv(
                originalUrlString: currentOriginalStreamURL,
                containerHint: hint,
                isNetdisk: isActiveNetdiskHeaderProxySession,
                isOffline: activeOfflineHlsLease != nil,
                hasUnknownFormat: hasSeenUnknownFormatForCurrentLoad
            )
        let canBypassForTier4 = allowTier4DirectBypass
            && activeHeaderProxySessionId != nil
            && activeRangeProxyResourceId == nil
            && activeOfflineHlsLease == nil
            && CmsClient.canBypassHeaderProxyForTier4DirectMpv(
                originalUrlString: currentOriginalStreamURL,
                allowInvalidCert: allowCert,
                headers: currentResolvedHeaders,
                isNetdisk: isActiveNetdiskHeaderProxySession,
                isOffline: activeOfflineHlsLease != nil,
                hasUnknownFormat: hasSeenUnknownFormatForCurrentLoad
            )
        if activeRangeProxyResourceId != nil
            || activeOfflineHlsLease != nil
            || isActiveNetdiskHeaderProxySession
            || (!canBypassForTier4 && !canUnwrapDirectForMpv && shouldRetainActiveHeaderProxySession)
        {
            guard let retained = currentResolvedURL else { return nil }
            return (retained, currentResolvedHeaders)
        }
        if let sid = activeHeaderProxySessionId {
            if let cachedErr = headerProxy.lastUpstreamFailureReason(forSessionId: sid), !cachedErr.isEmpty {
                lastProxyUpstreamFailureForCurrentLoad = cachedErr
            }
            headerProxy.revokeSession(sid)
            activeHeaderProxySessionId = nil
        }
        let trimmedOriginal = currentOriginalStreamURL.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedOriginal.isEmpty, let directUrl = URL(string: CmsParser.normalizeUrl(trimmedOriginal)) {
            return (directUrl, currentResolvedHeaders)
        }
        guard let fallback = currentResolvedURL else { return nil }
        return (fallback, currentResolvedHeaders)
    }

    /// Registers a fresh active `<SID>` on `headerProxy` from the original upstream HTTP(S) URL
    /// using cached `AppStateStore.shared.config.ads`, revoking any previous header-proxy session first.
    private func registerFreshProxyWashURL(
        from rawUrl: URL,
        headers: [String: String],
        allowInvalidCert: Bool = false
    ) async -> URL? {
        guard let scheme = rawUrl.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              !Self.isLoopbackHost(rawUrl.host)
        else {
            return nil
        }
        if let oldSid = activeHeaderProxySessionId {
            headerProxy.revokeSession(oldSid)
            activeHeaderProxySessionId = nil
        }
        let prefs = storage.preferences()
        let adHosts = AppStateStore.shared.config.ads
        if let (sid, proxied) = try? await headerProxy.registerStreamWithId(
            url: rawUrl,
            headers: headers,
            isLive: context.isLive,
            stripHlsAds: prefs.hlsAdStripEnabled,
            adHosts: adHosts,
            allowInvalidCert: allowInvalidCert
        ) {
            activeHeaderProxySessionId = sid
            let proxy = headerProxy
            Task.detached(priority: .userInitiated) {
                await proxy.prewarmSession(sid)
            }
            return proxied
        }
        return nil
    }

    /// Runs fast conditional magic-byte probe + deterministic 4-tier `StreamQualityAutoRouter`
    /// and starts playback on the optimal tier with ZERO user-facing toast.
    private func routeAndStartResolvedStream(
        resolvedURL: URL,
        originalUrlStr: String,
        headers: [String: String],
        badge: String,
        resolvedPlayback: ResolvedPlayback?,
        startPositionMs: Int64
    ) async {
        let prefs = storage.preferences()
        let effectiveOriginal = originalUrlStr.isEmpty ? resolvedURL.absoluteString : originalUrlStr
        let allowInvalidCert = resolvedPlayback?.allowInvalidCert ?? currentEpisode()?.allowInvalidCert ?? false
        let initialHint = resolvedPlayback?.containerHint ?? currentEpisode()?.containerHint ?? ""
        let prefersMpv = (prefs.preferredDecoderTier?.engineMode == .mpv) || (prefs.iosEngineMode == .mpv)
        let isProxiedNetdiskOrRange = (resolvedPlayback?.isProxied == true)
            || (resolvedPlayback?.rangeProxyResourceId != nil)
            || (activeRangeProxyResourceId != nil)
        var probeResult: StreamFirstPacketProbeResult?
        if !isProxiedNetdiskOrRange,
           Self.shouldRunPreFlightFirstPacketProbe(
               originalUrlString: effectiveOriginal,
               containerHint: initialHint,
               prefersMpvEngine: prefersMpv
           ),
           let probeUrl = URL(string: effectiveOriginal),
           let scheme = probeUrl.scheme?.lowercased(),
           (scheme == "http" || scheme == "https"),
           !Self.isLoopbackHost(probeUrl.host)
        {
            probeResult = await StreamFirstPacketProbeResult.probeHead(
                url: probeUrl,
                headers: headers,
                timeoutMs: 200,
                allowInvalidCert: allowInvalidCert
            )
        }
        if Task.isCancelled { return }

        let hardware = DeviceHardwareProfile.current(
            maxPotentialEdrHeadroom: MarcoAvPlayerEngine.potentialEdrHeadroom()
        )
        let streamProfile = makeStreamFeatureProfile(for: effectiveOriginal, resolvedPlayback: resolvedPlayback)
        let decision = StreamQualityAutoRouter.route(
            stream: streamProfile,
            headers: headers,
            probe: probeResult,
            hardware: hardware,
            preferredTierOverride: prefs.preferredDecoderTier,
            preferredMode: prefs.iosEngineMode,
            preferredToneMapping: hdrToneMapping,
            vocalLoudness: vocalLoudness,
            mpvAvailable: MarcoMpvMetalView.isRuntimeAvailable
        )

        let probedNeedsHlsWash = probeResult?.magicKind == .m3u8Playlist
            || probeResult?.magicKind == .m3u8WithDisguisedSegments
            || probeResult?.magicKind == .disguisedImageTs
            || (!context.isLive && streamProfile.isHls)
        var effectiveResolvedPlayback = resolvedPlayback
        if probedNeedsHlsWash, var updatedPlayback = effectiveResolvedPlayback, updatedPlayback.containerHint.isEmpty {
            updatedPlayback.containerHint = "m3u8"
            effectiveResolvedPlayback = updatedPlayback
        }
        let effectiveHint = probedNeedsHlsWash
            ? "m3u8"
            : (effectiveResolvedPlayback?.containerHint ?? streamProfile.containerHint)

        self.playbackSession.currentResolvedPlayback = effectiveResolvedPlayback
        self.currentOriginalStreamURL = effectiveOriginal
        self.currentResolvedHeaders = headers
        self.currentResolvedDanmakuUrls = effectiveResolvedPlayback?.danmakuUrls ?? []
        self.currentResolvedURL = resolvedURL

        var effectiveTier = decision.effectiveExecutionTier
        var effectiveEngine = decision.engineMode
        var effectivePlan = decision.adaptivePlan
        var finalPlayableURL = resolvedURL

        let isNetdiskHeaderProxy = isActiveNetdiskHeaderProxySession
            || ((resolvedPlayback?.headerProxySessionId != nil)
                && (currentLine()?.isNetdiskLine == true
                    || NetdiskShareResolver.shouldInterceptForNativeNetdisk(rawUrl: effectiveOriginal, lineName: currentLine()?.name ?? "")))
        let canUnwrapDirectMpv = (effectiveEngine == .mpv)
            && CmsClient.canUnwrapDirectFileForMpv(
                originalUrlString: effectiveOriginal,
                containerHint: effectiveHint,
                isNetdisk: isNetdiskHeaderProxy,
                isOffline: activeOfflineHlsLease != nil,
                hasUnknownFormat: hasSeenUnknownFormatForCurrentLoad
            )
        let shouldRetainResolvedHeaderProxy = !canUnwrapDirectMpv
            && CmsClient.shouldRetainHeaderProxyForDirectOrMpv(
                originalUrlString: effectiveOriginal,
                containerHint: effectiveHint,
                allowInvalidCert: allowInvalidCert,
                headers: headers
            )

        if decision.requiresProxyWash || (probedNeedsHlsWash && !Self.isLoopbackHost(resolvedURL.host)) {
            if activeRangeProxyResourceId != nil
                || activeOfflineHlsLease != nil
                || ((resolvedPlayback?.isProxied == true || activeHeaderProxySessionId != nil) && Self.isLoopbackHost(resolvedURL.host))
            {
                finalPlayableURL = resolvedURL
            } else if let rawUpstream = URL(string: effectiveOriginal) ?? (Self.isLoopbackHost(resolvedURL.host) ? nil : resolvedURL),
                      let proxied = await registerFreshProxyWashURL(from: rawUpstream, headers: headers, allowInvalidCert: allowInvalidCert)
            {
                finalPlayableURL = proxied
            } else if MarcoMpvMetalView.isRuntimeAvailable,
                      let unwrapped = unwrappedTargetForDirectOrMpv(forMpvEngine: true)
            {
                effectiveTier = .mpvMetalHardware
                effectiveEngine = .mpv
                effectivePlan = buildAdaptivePlan(for: effectiveOriginal, tierOverride: .mpvMetalHardware)
                finalPlayableURL = unwrapped.url
            } else if let unwrapped = unwrappedTargetForDirectOrMpv(forMpvEngine: effectiveEngine == .mpv) {
                // Clean fallback instead of stalling silently if proxy registration fails.
                finalPlayableURL = unwrapped.url
            }
        } else if (resolvedPlayback?.isProxied == true || activeHeaderProxySessionId != nil),
                  Self.isLoopbackHost(resolvedURL.host),
                  activeRangeProxyResourceId != nil
                      || activeOfflineHlsLease != nil
                      || isNetdiskHeaderProxy
                      || shouldRetainResolvedHeaderProxy
                      || (!canUnwrapDirectMpv && headers.isEmpty)
        {
            finalPlayableURL = resolvedURL
        } else if let unwrapped = unwrappedTargetForDirectOrMpv(forMpvEngine: effectiveEngine == .mpv) {
            // Explicit direct byte-range containers (.mp4/.mkv/.mov/etc.) unwrap directly to upstream URL.
            finalPlayableURL = unwrapped.url
        }

        if Task.isCancelled { return }

        let chosenTier = effectiveTier
        let chosenEngine = effectiveEngine
        let chosenPlan = effectivePlan
        let chosenURL = finalPlayableURL

        await MainActor.run {
            self.playbackSession.currentResolvedPlayback = effectiveResolvedPlayback
            self.currentResolvedURL = chosenURL
            self.currentOriginalStreamURL = effectiveOriginal
            self.currentResolvedHeaders = headers
            self.currentResolvedDanmakuUrls = effectiveResolvedPlayback?.danmakuUrls ?? []
            self.currentResolutionBadge = badge
            self.activeDecoderTier = chosenTier
            self.activeAdaptivePlan = chosenPlan
            self.fallbackEscalator = SilentFallbackEscalator(initialTier: chosenTier)
            self.isEscalatingSilently = false
            if !self.currentResolvedDanmakuUrls.isEmpty {
                self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
            }

            let epUrl = self.currentEpisode()?.url ?? self.context.directStreamURL ?? effectiveOriginal
            self.playbackSession.loadedStreamKey = MarcoSharedPlaybackSession.makeStreamKey(
                site: self.context.site,
                lineIndex: self.currentLineIndex,
                episodeIndex: self.currentEpisodeIndex,
                episodeUrl: epUrl
            )
            // Keep `isStreamLoaded = false` until the active engine produces output.
            self.playbackSession.isStreamLoaded = false
            self.playbackSession.configureEmbyReporter(
                for: resolvedPlayback?.embyPlaybackSession,
                startPositionMs: startPositionMs
            )

            self.refreshMetadataLabels()
            self.startPlayback(
                on: chosenEngine,
                url: chosenURL,
                headers: headers,
                startPositionMs: startPositionMs
            )
            if (resolvedPlayback.map { !$0.externalSubtitles.isEmpty || !$0.subtitleUrls.isEmpty } ?? false)
                || !self.resolvedExternalSubtitlesForCurrentEpisode().isEmpty
            {
                self.fetchEpisodeExternalSubtitlesIfNeeded()
            }
        }
    }

    private func buildWebSniffCandidates(
        primaryUrl: String,
        primaryHeaders: [String: String],
        site: CmsSite?,
        episode: CmsEpisode?
    ) -> [(url: String, headers: [String: String])] {
        var candidates: [(url: String, headers: [String: String])] = []
        var seen = Set<String>()

        func appendIfHttp(_ raw: String, headers: [String: String]) {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { return }
            let normalized = CmsParser.normalizeUrl(trimmed)
            guard let parsed = URL(string: normalized),
                  let scheme = parsed.scheme?.lowercased(),
                  scheme == "http" || scheme == "https",
                  let host = parsed.host?.lowercased(),
                  !host.isEmpty,
                  host != "127.0.0.1",
                  host != "localhost",
                  host != "::1",
                  !Self.isLikelyDirectMediaURL(normalized),
                  seen.insert(normalized).inserted
            else {
                return
            }
            candidates.append((normalized, headers))
        }

        appendIfHttp(primaryUrl, headers: primaryHeaders)
        if let ep = episode, !ep.url.isEmpty {
            let epHeaders = LiveCatalogParser.mergeHeaders([site?.headers ?? [:], ep.headers])
            appendIfHttp(ep.url, headers: epHeaders)
            if let playBase = site?.playUrl.trimmingCharacters(in: .whitespacesAndNewlines),
               !playBase.isEmpty,
               let wrapped = Self.composeWebParseURL(base: playBase, target: ep.url)
            {
                appendIfHttp(wrapped, headers: epHeaders)
            }
            if candidates.count < 2 {
                let webParses = AppStateStore.shared.config.parses.filter { $0.type == 0 || $0.type == 2 }
                for parse in webParses where candidates.count < 2 {
                    if let wrapped = Self.composeWebParseURL(base: parse.url, target: ep.url) {
                        let parseHeaders = LiveCatalogParser.mergeHeaders([epHeaders, parse.headers])
                        appendIfHttp(wrapped, headers: parseHeaders)
                    }
                }
            }
        }

        return Array(candidates.prefix(2))
    }

    private func attemptHeadlessWebSniffFallback(
        candidates: [(url: String, headers: [String: String])]
    ) async throws -> (url: URL, headers: [String: String], originalUrl: String)? {
        guard !candidates.isEmpty else { return nil }
        await MainActor.run {
            self.setBufferingOverlay(visible: true, text: "正在嗅探视频流...")
        }
        for candidate in candidates {
            try Task.checkCancellation()
            guard let sniffed = await AppStateStore.shared.sniffPlayableMedia(
                urlString: candidate.url,
                headers: candidate.headers,
                timeoutMs: 12_000
            ) else {
                continue
            }
            try Task.checkCancellation()
            let normalized = CmsParser.normalizeUrl(sniffed.url)
            guard let rawMediaURL = URL(string: normalized),
                  let scheme = rawMediaURL.scheme?.lowercased(),
                  ["http", "https", "rtmp", "rtsp"].contains(scheme)
            else {
                continue
            }

            let mergedHeaders = LiveCatalogParser.mergeHeaders([candidate.headers, sniffed.headers])
            let prefs = storage.preferences()
            let needsProxy = CmsClient.shouldRouteThroughHeaderProxy(
                url: rawMediaURL,
                headers: mergedHeaders,
                stripHlsAds: prefs.hlsAdStripEnabled,
                isLive: context.isLive
            )
            if needsProxy && (scheme == "http" || scheme == "https") {
                if let oldSid = activeHeaderProxySessionId {
                    headerProxy.revokeSession(oldSid)
                    activeHeaderProxySessionId = nil
                }
                if let (sessionId, proxiedUrl) = try? await headerProxy.registerStreamWithId(
                    url: rawMediaURL,
                    headers: mergedHeaders,
                    isLive: context.isLive,
                    stripHlsAds: prefs.hlsAdStripEnabled,
                    adHosts: AppStateStore.shared.config.ads
                ) {
                    activeHeaderProxySessionId = sessionId
                    return (proxiedUrl, mergedHeaders, rawMediaURL.absoluteString)
                }
            }
            return (rawMediaURL, mergedHeaders, rawMediaURL.absoluteString)
        }
        return nil
    }

    private func attemptLateSniffOrShowError(reason: String) {
        guard !isDismissing else { return }
        if let authIssue = MarcoError.inferNetdiskAuthIssue(from: reason) {
            setBufferingOverlay(visible: false, text: nil)
            showNetdiskAuthError(authIssue)
            return
        }
        let lowerReason = reason.lowercased()
        let isUnknownFormat = hasSeenUnknownFormatForCurrentLoad
            || lowerReason.contains("unrecognized file format")
            || lowerReason.contains("unknown format")
        let isNetdiskContext = activeRangeProxyResourceId != nil
            || currentLine()?.isNetdiskLine == true
            || (currentEpisode().flatMap { NetdiskShareResolver.detectDriveKey(for: $0.url, lineName: currentLine()?.name ?? "") } != nil)
        if isUnknownFormat,
           isNetdiskContext,
           !hasRetriedNetdiskTranscodeForCurrentLoad,
           !context.demoPreviewMode,
           !context.isLive
        {
            hasRetriedNetdiskTranscodeForCurrentLoad = true
            openCurrentEpisode(
                startPositionMs: currentPositionMs,
                bypassPrewarmer: true,
                ensureProxiesHealthy: false,
                qualityPreferenceOverride: "transcode"
            )
            return
        }
        let candidateUrl = currentOriginalStreamURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !hasSniffedFallbackForCurrentLoad,
              !context.demoPreviewMode,
              !candidateUrl.isEmpty,
              !Self.isLikelyDirectMediaURL(candidateUrl)
        else {
            setBufferingOverlay(visible: false, text: nil)
            showPlaybackError(reason)
            return
        }

        let candidates = buildWebSniffCandidates(
            primaryUrl: candidateUrl,
            primaryHeaders: currentResolvedHeaders,
            site: context.site,
            episode: currentEpisode()
        )
        guard !candidates.isEmpty else {
            setBufferingOverlay(visible: false, text: nil)
            showPlaybackError(reason)
            return
        }

        hasSniffedFallbackForCurrentLoad = true
        let carryPosMs = currentPositionMs
        resolveTask?.cancel()
        resolveTask = Task { [weak self] in
            guard let self = self else { return }
            if let sniffed = try? await self.attemptHeadlessWebSniffFallback(candidates: candidates),
               !Task.isCancelled
            {
                await self.routeAndStartResolvedStream(
                    resolvedURL: sniffed.url,
                    originalUrlStr: sniffed.originalUrl,
                    headers: sniffed.headers,
                    badge: self.currentResolutionBadge,
                    resolvedPlayback: nil,
                    startPositionMs: carryPosMs
                )
                return
            }
            if Task.isCancelled { return }
            await MainActor.run {
                self.setBufferingOverlay(visible: false, text: nil)
                self.showPlaybackError(reason)
            }
        }
    }

    private static func isLikelyDirectMediaURL(_ urlString: String) -> Bool {
        let trimmed = urlString.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { return false }
        let lower = trimmed.lowercased()
        if trimmed.hasPrefix("/")
            || lower.hasPrefix("file://")
            || lower.hasPrefix("rtmp://")
            || lower.hasPrefix("rtsp://")
            || lower.hasPrefix("demo://")
        {
            return true
        }
        if let host = URL(string: trimmed)?.host?.lowercased(),
           host == "127.0.0.1" || host == "localhost" || host == "::1"
        {
            return true
        }
        let noFragment = lower.components(separatedBy: "#").first ?? lower
        let pathOnly = noFragment.components(separatedBy: "?").first ?? noFragment
        let directExts = [
            ".m3u8", ".m3u", ".mp4", ".m4v", ".mov", ".flv", ".mkv", ".ts", ".m2ts",
            ".webm", ".mpd", ".avi", ".wmv", ".rmvb", ".rm", ".vob", ".ogv", ".3gp",
            ".mp3", ".aac", ".flac", ".m4a",
        ]
        if directExts.contains(where: { pathOnly.hasSuffix($0) }) {
            return true
        }
        if lower.range(
            of: #"[?&](?:type|format|mime)=[^&#]*(?:m3u8|mp4|flv|mpegurl|video)"#,
            options: .regularExpression
        ) != nil {
            return true
        }
        return false
    }

    private static func isExplicitHtmlDocumentURL(_ urlString: String) -> Bool {
        let lower = urlString.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let noFragment = lower.components(separatedBy: "#").first ?? lower
        let pathOnly = noFragment.components(separatedBy: "?").first ?? noFragment
        return pathOnly.hasSuffix(".html")
            || pathOnly.hasSuffix(".htm")
            || pathOnly.hasSuffix(".shtml")
            || pathOnly.hasSuffix(".xhtml")
    }

    private static func isLikelyWebPageURL(_ urlString: String) -> Bool {
        let trimmed = urlString.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !isLikelyDirectMediaURL(trimmed) else { return false }
        let lower = trimmed.lowercased()
        guard lower.hasPrefix("http://") || lower.hasPrefix("https://") else { return false }
        if !CmsEpisode(name: "", url: trimmed).isDirectPlayable {
            return true
        }
        let noFragment = lower.components(separatedBy: "#").first ?? lower
        let pathOnly = noFragment.components(separatedBy: "?").first ?? noFragment
        let webPageExts = [".html", ".htm", ".shtml", ".xhtml", ".php", ".asp", ".aspx", ".jsp", ".cfm"]
        if webPageExts.contains(where: { pathOnly.hasSuffix($0) }) {
            return true
        }
        let webPlayerSegments = ["/vodplay/", "/vod-play", "/player/", "/embed/", "/watch/", "/video/"]
        return webPlayerSegments.contains(where: { pathOnly.contains($0) })
    }

    private static func composeWebParseURL(base: String, target: String) -> String? {
        let cleanBase = base.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanTarget = target.trimmingCharacters(in: .whitespacesAndNewlines)
        let lowerBase = cleanBase.lowercased()
        guard !cleanTarget.isEmpty,
              lowerBase.hasPrefix("http://") || lowerBase.hasPrefix("https://")
        else {
            return nil
        }
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&+=?#/")
        let encoded = cleanTarget.addingPercentEncoding(withAllowedCharacters: allowed) ?? cleanTarget
        if cleanBase.contains("=") && (cleanBase.hasSuffix("=") || cleanBase.hasSuffix("&")) {
            return cleanBase + encoded
        }
        if cleanBase.contains("?") {
            return "\(cleanBase)&url=\(encoded)"
        }
        return "\(cleanBase)?url=\(encoded)"
    }

    private func prepareDirectStreamURL(_ raw: String, headers: [String: String]) async throws -> (URL, [String: String]) {
        if OfflineHlsLease.isLocalM3u8(raw) {
            let lease = try await OfflineHlsLease.open(path: raw)
            activeOfflineHlsLease = lease
            return (lease.url, [:])
        }
        if raw.hasPrefix("/") || raw.lowercased().hasPrefix("file://") {
            let fileURL = raw.lowercased().hasPrefix("file://")
                ? (URL(string: raw) ?? URL(fileURLWithPath: raw))
                : URL(fileURLWithPath: raw)
            return (fileURL, [:])
        }
        guard let url = URL(string: CmsParser.normalizeUrl(raw)) else {
            throw MarcoError.invalidFormat("无法识别视频地址")
        }
        return (url, headers)
    }

    private func wrapOfflineHlsIfNeeded(url: URL) async throws -> URL {
        if url.isFileURL && OfflineHlsLease.isLocalM3u8(url.path) {
            let lease = try await OfflineHlsLease.open(path: url.path)
            activeOfflineHlsLease = lease
            return lease.url
        }
        return url
    }

    // MARK: - Hardware & 4-Tier Stream Auto-Router / Silent Fallback Escalator

    private func installThermalAndPowerObservers() {
        let center = NotificationCenter.default
        thermalPowerObservers.append(
            center.addObserver(
                forName: ProcessInfo.thermalStateDidChangeNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                self?.handleThermalOrPowerStateChanged()
            }
        )
        thermalPowerObservers.append(
            center.addObserver(
                forName: Notification.Name.NSProcessInfoPowerStateDidChange,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                self?.handleThermalOrPowerStateChanged()
            }
        )
        thermalPowerObservers.append(
            center.addObserver(
                forName: .marcoStateDidChange,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                self?.handleExternalStateChanged()
            }
        )
        thermalPowerObservers.append(
            center.addObserver(
                forName: UIApplication.willResignActiveNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                self?.handleAppWillResignActive()
            }
        )
        thermalPowerObservers.append(
            center.addObserver(
                forName: UIApplication.didEnterBackgroundNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                self?.handleAppDidEnterBackground()
            }
        )
        thermalPowerObservers.append(
            center.addObserver(
                forName: UIApplication.willEnterForegroundNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                self?.handleAppWillEnterForeground()
            }
        )
        thermalPowerObservers.append(
            center.addObserver(
                forName: UIApplication.didBecomeActiveNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                self?.handleAppDidBecomeActive()
            }
        )
        thermalPowerObservers.append(
            center.addObserver(
                forName: .marcoAppDidRecoverFromBackground,
                object: nil,
                queue: .main
            ) { [weak self] note in
                self?.handleAppDidRecoverFromBackground(note)
            }
        )
    }

    private func handleAppWillResignActive() {
        resetTransientInteractionState(keepActiveSpeedRate: false)
        guard !isDismissing, !context.demoPreviewMode, !isAppCurrentlyInBackground else { return }
        if playbackSession.isAnyPipActiveOrStarting { return }
        // Snapshot active playing state & timestamp BEFORE iOS AVPlayer auto-pauses on resign-active!
        if preResignPlayingSnapshot == nil {
            preResignPlayingSnapshot = isPlaying || playbackSession.isPlaying || avEngine.state.isPlaying
            preResignPositionSnapshotMs = max(0, currentPositionMs)
        }
    }

    private func handleAppDidEnterBackground() {
        foregroundStallWatchdogWorkItem?.cancel()
        foregroundStallWatchdogWorkItem = nil
        resetTransientInteractionState(keepActiveSpeedRate: false)
        guard !isDismissing, !context.demoPreviewMode else { return }
        if playbackSession.isAnyPipActiveOrStarting {
            return
        }
        // When automatic inline PiP is enabled on libmpv, AVKit transitions into PiP asynchronously
        // right around didEnterBackground; avoid marking the session suspended while auto-PiP is arming.
        if activeEngineMode == .mpv && mpvPipCoordinator.canAutoStartInlinePiP && mpvPipCoordinator.isPipPossible {
            return
        }
        isAppCurrentlyInBackground = true
        backgroundAutoReconnectAttempts = 0
        hasAttemptedFastDirectReopenAfterBackground = false
        wasPlayingBeforeBackground = (preResignPlayingSnapshot ?? false) || isPlaying || playbackSession.isPlaying
        backgroundEnteredPositionMs = max(0, max(currentPositionMs, preResignPositionSnapshotMs))
        preResignPlayingSnapshot = nil
        // Proactively pause AVPlayer when PiP is inactive so mediaserverd stops reading from
        // suspended 127.0.0.1 loopback proxy sockets (`AV 洗流` / Netdisk Range Proxy) in background.
        if activeEngineMode == .avplayer {
            avEngine.pause()
        }
        persistWatchHistoryIfAllowed(force: true)
    }

    private func handleAppWillEnterForeground() {
        guard !isDismissing, !context.demoPreviewMode else { return }
        if isAppCurrentlyInBackground {
            isAppCurrentlyInBackground = false
            // Cover full pre-background RAM buffer drain (up to 30s+) before demuxer touches suspended TCP sockets.
            foregroundRecoveryGraceUntil = CACurrentMediaTime() + 35.0
            if !errorOverlaySurface.isHidden && pendingNetdiskAuthIssue == nil {
                errorOverlaySurface.isHidden = true
            }
        }
    }

    private func handleAppDidBecomeActive() {
        guard !isDismissing, !isReturningToMiniPortrait, !context.demoPreviewMode, !isAppCurrentlyInBackground else { return }
        // Self-heal any interrupted gesture/menu state or HUD interactivity desync after Control Center,
        // Notification Center, or App Switcher transitions.
        resetTransientInteractionState(keepActiveSpeedRate: true)
        if isViewLoaded && view.window != nil {
            _ = applyHudVisibilityStateForCurrentPosture(hideFullyTransparentViews: true)
            if let winBounds = view.window?.bounds,
               winBounds.width > 1, winBounds.height > 1,
               (abs(view.bounds.width - winBounds.width) > 2 || abs(view.bounds.height - winBounds.height) > 2)
            {
                view.setNeedsLayout()
                view.layoutIfNeeded()
            }
        }
        if let wasPlaying = preResignPlayingSnapshot {
            preResignPlayingSnapshot = nil
            // Brief Control Center / Notification Center pull-down without entering background:
            if wasPlaying && !isPlaying && !needsFreshReopenOnNextPlay && errorOverlaySurface.isHidden && !playbackSession.isAnyPipActiveOrStarting {
                playPlayback()
            }
        }
    }

    private func handleAppDidRecoverFromBackground(_ note: Notification) {
        foregroundStallWatchdogWorkItem?.cancel()
        foregroundStallWatchdogWorkItem = nil
        isAppCurrentlyInBackground = false
        foregroundRecoveryGraceUntil = max(foregroundRecoveryGraceUntil, CACurrentMediaTime() + 35.0)

        guard !isDismissing,
              !context.demoPreviewMode,
              !playbackSession.isAnyPipActiveOrStarting,
              isViewLoaded,
              view.window != nil
        else {
            return
        }

        let info = note.userInfo ?? [:]
        let bgDuration = (info["backgroundDuration"] as? TimeInterval) ?? 0
        let headerRebound = (info["headerProxyRebound"] as? Bool) ?? false
        let rangeRebound = (info["rangeProxyRebound"] as? Bool) ?? false
        let smbRebound = (info["smbProxyRebound"] as? Bool) ?? false
        let catpawRebound = (info["catpawRebound"] as? Bool) ?? false
        let pythonRebound = (info["pythonRebound"] as? Bool) ?? false

        let resumePosMs: Int64 = context.isLive ? 0 : max(currentPositionMs, backgroundEnteredPositionMs)
        let resolvedUrl = currentResolvedURL
        let isLocalPlainFile = (resolvedUrl?.isFileURL == true) && (activeOfflineHlsLease == nil)
        let isLoopbackUrl = resolvedUrl.map { LoopbackTcpListener.isLoopbackHostString($0.host) } ?? false

        let offlineHlsDead = (activeOfflineHlsLease != nil) && !(activeOfflineHlsLease?.verifyHealthy() ?? false)
        let headerProxyDead = (activeHeaderProxySessionId != nil) && (headerRebound || !headerProxy.isListenerHealthy)
        let rangeProxyDead = (activeRangeProxyResourceId != nil) && (rangeRebound || !rangeProxy.isListenerHealthy)
        let otherLoopbackDead = isLoopbackUrl && (
            ((resolvedUrl?.path.hasPrefix("/smb/") == true) && (smbRebound || !SmbMediaStreamProxy.shared.isListenerHealthy))
                || catpawRebound
                || pythonRebound
        )

        // With immediate upstream pool rotation (`cancelActiveRequests: true`) and FFmpeg `reconnect=1,rw_timeout=4500000`,
        // healthy RAM buffers can unpause in 0ms for short/medium app switches (`< 45s` on libmpv, `< 15s` on AVPlayer)
        // as long as no local loopback listener rebound to a different port.
        let instantRamResumeLimit: TimeInterval = (activeEngineMode == .mpv) ? 45.0 : 15.0
        let streamConnectionLikelyStale = offlineHlsDead
            || headerProxyDead
            || rangeProxyDead
            || otherLoopbackDead
            || needsFreshReopenOnNextPlay
            || (!isLocalPlainFile && bgDuration >= instantRamResumeLimit)
            || (!errorOverlaySurface.isHidden && pendingNetdiskAuthIssue == nil)

        if streamConnectionLikelyStale {
            if wasPlayingBeforeBackground || (!errorOverlaySurface.isHidden && pendingNetdiskAuthIssue == nil) {
                errorOverlaySurface.isHidden = true
                if CACurrentMediaTime() - lastAutoRecoveryStartedAt >= 0.8 {
                    recoverStreamAfterBackgroundStall(resumePositionMs: resumePosMs)
                }
            } else {
                // User had explicitly paused before backgrounding: keep error popup hidden and reopen cleanly on next Play tap.
                errorOverlaySurface.isHidden = true
                needsFreshReopenOnNextPlay = true
                backgroundEnteredPositionMs = resumePosMs
                currentPositionMs = resumePosMs
            }
            return
        }

        // Instant 0ms RAM-buffer resume with a fast 1.8s progress watchdog so any half-open TCP demuxer
        // stall immediately fast-reopens the resolved URL without spider delay.
        if wasPlayingBeforeBackground {
            if !isPlaying {
                playPlayback()
            } else if activeEngineMode == .mpv {
                mpvMetalView.requestRender()
            }
            let baselinePosMs = max(currentPositionMs, resumePosMs)
            let watchdog = DispatchWorkItem { [weak self] in
                guard let self = self,
                      !self.isDismissing,
                      self.isViewLoaded,
                      self.view.window != nil,
                      self.isPlaying,
                      !self.context.demoPreviewMode,
                      !self.playbackSession.isAnyPipActiveOrStarting
                else { return }
                let progressedMs = abs(self.currentPositionMs - baselinePosMs)
                let stillStalled = (progressedMs < 200) && (self.isBuffering || !self.playbackSession.isStreamLoaded || !self.errorOverlaySurface.isHidden)
                if stillStalled || (!self.context.isLive && progressedMs < 200) {
                    self.recoverStreamAfterBackgroundStall(resumePositionMs: max(self.currentPositionMs, baselinePosMs))
                }
            }
            foregroundStallWatchdogWorkItem = watchdog
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.8, execute: watchdog)
        }
    }

    /// Absorbs transient `mediaserverd` / loopback proxy / remote CDN socket disconnects caused by iOS
    /// background suspension so switching out and back never pops up `播放暂时遇到问题 · 无法连接服务器。`
    /// or escalates away from the user's selected decoder tier.
    private func interceptBackgroundTransientDisconnectIfNeeded(reason: String, positionMs: Int64) -> Bool {
        guard !isDismissing, !context.demoPreviewMode else { return false }
        if MarcoError.inferNetdiskAuthIssue(from: reason) != nil {
            return false
        }
        let now = CACurrentMediaTime()
        let inLifecycleWindow = isAppCurrentlyInBackground
            || (now < foregroundRecoveryGraceUntil)
            || needsFreshReopenOnNextPlay
        guard inLifecycleWindow else { return false }

        let savedPosMs: Int64 = context.isLive
            ? 0
            : max(0, max(currentPositionMs, max(positionMs, backgroundEnteredPositionMs)))
        backgroundEnteredPositionMs = max(backgroundEnteredPositionMs, savedPosMs)
        currentPositionMs = savedPosMs

        if isAppCurrentlyInBackground {
            needsFreshReopenOnNextPlay = true
            errorOverlaySurface.isHidden = true
            setBufferingOverlay(visible: false, text: nil)
            return true
        }

        if !wasPlayingBeforeBackground {
            needsFreshReopenOnNextPlay = true
            errorOverlaySurface.isHidden = true
            setBufferingOverlay(visible: false, text: nil)
            isPlaying = false
            syncPlayPauseButtons(playing: false)
            return true
        }

        guard backgroundAutoReconnectAttempts < 2 else { return false }
        backgroundAutoReconnectAttempts += 1
        errorOverlaySurface.isHidden = true
        if now - lastAutoRecoveryStartedAt >= 0.4 {
            recoverStreamAfterBackgroundStall(resumePositionMs: savedPosMs)
        }
        return true
    }

    /// Sub-0.25s direct stream reopen that reuses the already-resolved upstream URL + headers
    /// without destroying `libmpv` or re-running CMS spiders / 24s `WKWebView` sniffers.
    /// Returns `true` when a fast direct reopen was dispatched; `false` when full spider resolution is required.
    private func fastReopenCurrentResolvedStream(
        resumePositionMs: Int64,
        ignoreAttemptGuard: Bool = false
    ) -> Bool {
        guard (ignoreAttemptGuard || !hasAttemptedFastDirectReopenAfterBackground),
              pendingNetdiskAuthIssue == nil,
              !isActiveNetdiskHeaderProxySession
        else {
            return false
        }
        let safePosMs = context.isLive ? 0 : max(0, resumePositionMs)

        // Netdisk Range Proxy: reuse live `<RID>` directly if listener port is healthy.
        if let rid = activeRangeProxyResourceId, !rid.isEmpty {
            guard rangeProxy.isListenerHealthy, let resolved = currentResolvedURL else {
                return false
            }
            hasAttemptedFastDirectReopenAfterBackground = true
            startPlayback(
                on: activeEngineMode,
                url: resolved,
                headers: currentResolvedHeaders,
                startPositionMs: safePosMs
            )
            return true
        }

        // Offline local HLS lease: verify or fall back.
        if let lease = activeOfflineHlsLease {
            guard lease.verifyHealthy(), let resolved = currentResolvedURL else {
                return false
            }
            hasAttemptedFastDirectReopenAfterBackground = true
            startPlayback(
                on: activeEngineMode,
                url: resolved,
                headers: currentResolvedHeaders,
                startPositionMs: safePosMs
            )
            return true
        }

        let trimmedOrig = currentOriginalStreamURL.trimmingCharacters(in: .whitespacesAndNewlines)
        let candidateOrigUrl: URL? = {
            if !trimmedOrig.isEmpty,
               let parsed = URL(string: CmsParser.normalizeUrl(trimmedOrig)),
               !Self.isLoopbackHost(parsed.host)
            {
                return parsed
            }
            if let cur = currentResolvedURL, !Self.isLoopbackHost(cur.host) {
                return cur
            }
            return nil
        }()
        guard let upstreamUrl = candidateOrigUrl else {
            return false
        }

        if upstreamUrl.isFileURL {
            hasAttemptedFastDirectReopenAfterBackground = true
            startPlayback(
                on: activeEngineMode,
                url: upstreamUrl,
                headers: currentResolvedHeaders,
                startPositionMs: safePosMs
            )
            return true
        }

        let needsHeaderProxy = (activeHeaderProxySessionId != nil)
            || (activeDecoderTier == .avPlayerProxyWash)
        hasAttemptedFastDirectReopenAfterBackground = true

        if needsHeaderProxy {
            let headersCopy = currentResolvedHeaders
            let allowCert = playbackSession.currentResolvedPlayback?.allowInvalidCert
                ?? currentEpisode()?.allowInvalidCert
                ?? false
            let targetEngine = activeEngineMode
            setBufferingOverlay(visible: true, text: "正在极速恢复连接...")
            resolveTask?.cancel()
            resolveTask = Task { [weak self] in
                guard let self = self else { return }
                await AppStateStore.shared.ensurePlaybackProxiesHealthyForReload(rotatePools: false)
                if Task.isCancelled { return }
                if let freshProxyUrl = await self.registerFreshProxyWashURL(
                    from: upstreamUrl,
                    headers: headersCopy,
                    allowInvalidCert: allowCert
                ) {
                    await MainActor.run {
                        guard !self.isDismissing else { return }
                        self.currentResolvedURL = freshProxyUrl
                        self.startPlayback(
                            on: targetEngine,
                            url: freshProxyUrl,
                            headers: headersCopy,
                            startPositionMs: safePosMs
                        )
                    }
                } else {
                    await MainActor.run {
                        guard !self.isDismissing else { return }
                        self.openCurrentEpisode(
                            startPositionMs: safePosMs,
                            bypassPrewarmer: true,
                            ensureProxiesHealthy: true
                        )
                    }
                }
            }
            return true
        }

        // Direct HTTP/HTTPS URL on AVPlayer (Tier 1) or libmpv (Tier 3 / Tier 4): 0ms synchronous reopen!
        currentResolvedURL = upstreamUrl
        startPlayback(
            on: activeEngineMode,
            url: upstreamUrl,
            headers: currentResolvedHeaders,
            startPositionMs: safePosMs
        )
        return true
    }

    private func recoverStreamAfterBackgroundStall(resumePositionMs: Int64) {
        foregroundStallWatchdogWorkItem?.cancel()
        foregroundStallWatchdogWorkItem = nil
        needsFreshReopenOnNextPlay = false
        lastAutoRecoveryStartedAt = CACurrentMediaTime()
        errorOverlaySurface.isHidden = true
        let safePosMs = context.isLive ? 0 : max(0, resumePositionMs)
        if fastReopenCurrentResolvedStream(resumePositionMs: safePosMs) {
            return
        }
        openCurrentEpisode(
            startPositionMs: safePosMs,
            bypassPrewarmer: true,
            ensureProxiesHealthy: true
        )
    }

    private func handleExternalStateChanged() {
        let prefs = storage.preferences()
        let nextToolbar = PlaybackPreferences.normalizeToolbarItems(prefs.iosPlayerToolbarItems)
        if !context.isLive && nextToolbar != renderedVodToolbarItemIds {
            rebuildCustomizableBottomToolbar()
        } else {
            refreshHudButtonLabelsOnly()
            scheduleLegacyMenuUpdateIfNeeded([.decoderTier, .more, .aiFloating])
        }
        if hdrToneMapping != prefs.hdrToneMapping {
            hdrToneMapping = prefs.hdrToneMapping
            mpvMetalView.setHdrToneMapping(hdrToneMapping)
        }
        if experimentalHdr10NativeEdr != prefs.experimentalHdr10NativeEdr {
            experimentalHdr10NativeEdr = prefs.experimentalHdr10NativeEdr
            mpvMetalView.setExperimentalHdr10NativeEdr(experimentalHdr10NativeEdr)
        }
        if alwaysShowClock != prefs.playerAlwaysShowClock {
            startClockTimerIfNeeded()
        }
        let nextScale = PlaybackPreferences.clampPlayerClearLogoScale(prefs.playerClearLogoScale)
        let nextOffsetX = PlaybackPreferences.clampPlayerClearLogoOffset(prefs.playerClearLogoOffsetX)
        let nextOffsetY = PlaybackPreferences.clampPlayerClearLogoOffset(prefs.playerClearLogoOffsetY)
        let clearLogoChanged = (playerClearLogoPosition != prefs.playerClearLogoPosition)
            || (playerClearLogoVisibilityMode != prefs.playerClearLogoVisibilityMode)
            || abs(playerClearLogoScale - nextScale) > 0.001
            || abs(playerClearLogoOffsetX - nextOffsetX) > 0.1
            || abs(playerClearLogoOffsetY - nextOffsetY) > 0.1
        if clearLogoChanged {
            playerClearLogoPosition = prefs.playerClearLogoPosition
            playerClearLogoVisibilityMode = prefs.playerClearLogoVisibilityMode
            playerClearLogoScale = nextScale
            playerClearLogoOffsetX = nextOffsetX
            playerClearLogoOffsetY = nextOffsetY
            if isClearLogoAdjustPanelVisible {
                syncClearLogoAdjustPanelControls()
            }
            if playerClearLogoVisibilityMode != .hidden && resolvedPlayerClearLogoImage == nil {
                loadPlayerClearLogoIfNeeded()
            }
            updatePlayerClearLogoPresentation(animated: true)
            scheduleLegacyMenuUpdateIfNeeded([.more])
        }
        let nextSubFontSize = PlaybackPreferences.clampSubtitleFontSize(prefs.subtitleFontSize)
        let nextSubOffset = PlaybackPreferences.clampSubtitleBottomOffset(prefs.subtitleBottomOffsetPt)
        if abs(subtitleFontSize - nextSubFontSize) > 0.1 || abs(subtitleBottomOffsetPt - nextSubOffset) > 0.1 {
            subtitleFontSize = nextSubFontSize
            subtitleBottomOffsetPt = nextSubOffset
            if isSubtitleAdjustPanelVisible {
                syncSubtitleAdjustPanelControls()
            }
            refreshRenderedSubtitleAppearance()
        }
        aiSubtitleDisplayStyle = storage.aiConfig().subtitleDisplayStyle
        refreshFavoriteButtonAppearance()
        refreshAiFloatingButtonAppearance()
        if let pending = pendingAiQuickAction, presentedViewController == nil,
           AppStateStore.shared.isAiLabUnlocked,
           (pending.isLabNavigationAction || hasUsableAiCredentials())
        {
            pendingAiQuickAction = nil
            executePendingAiQuickAction(pending)
        }

        if let issue = pendingNetdiskAuthIssue, !errorOverlaySurface.isHidden {
            let latestCredential = storage.netdiskCredential(for: issue.driveKey)
            if !latestCredential.isEmpty,
               latestCredential != pendingNetdiskAuthPriorCredential,
               NetdiskSessionValidator.isUsable(driveKey: issue.driveKey, credential: latestCredential)
            {
                let driveName = NetdiskDriveInfo.info(for: issue.driveKey)?.providerName
                    ?? NetdiskDriveKind(identifier: issue.driveKey)?.displayName
                    ?? "网盘"
                pendingNetdiskAuthIssue = nil
                pendingNetdiskAuthPriorCredential = ""
                errorAuthActionButton.isHidden = true
                errorOverlaySurface.isHidden = true
                showToast("\(driveName)授权已更新，正在继续播放")
                openCurrentEpisode(startPositionMs: currentPositionMs)
            }
        }
    }

    private func makeStreamFeatureProfile(
        for urlString: String,
        resolvedPlayback: ResolvedPlayback? = nil
    ) -> StreamFeatureProfile {
        let ep = currentEpisode()
        let activeResolved = resolvedPlayback ?? playbackSession.currentResolvedPlayback
        let epName = ep?.name ?? ""
        let origName = ep?.originalFileName ?? ""
        let epDescriptor = origName.isEmpty ? epName : "\(epName) \(origName)"
        let mergedSubUrls = (activeResolved?.subtitleUrls.isEmpty == false)
            ? (activeResolved?.subtitleUrls ?? [])
            : (ep?.subtitleUrls ?? [])
        let containerHint = (activeResolved?.containerHint.isEmpty == false)
            ? (activeResolved?.containerHint ?? "")
            : (ep?.containerHint ?? "")
        let audioCodecHint = (activeResolved?.audioCodecHint.isEmpty == false)
            ? (activeResolved?.audioCodecHint ?? "")
            : (ep?.audioCodecHint ?? "")
        let allowInvalidCert = activeResolved?.allowInvalidCert ?? ep?.allowInvalidCert ?? false
        return StreamFeatureProfile(
            url: urlString,
            episodeName: epDescriptor,
            lineName: currentLine()?.name ?? "",
            videoTitle: effectiveDisplayTitle(),
            videoRemarks: context.video.remarks,
            subtitleUrl: mergedSubUrls.first ?? "",
            subtitleUrls: mergedSubUrls,
            isLive: context.isLive,
            allowInvalidCert: allowInvalidCert,
            containerHint: containerHint,
            audioCodecHint: audioCodecHint
        )
    }

    private func buildAdaptivePlan(
        for urlString: String,
        tierOverride: IosDecoderTier? = nil,
        preferredModeOverride: IosPlaybackEngineMode? = nil
    ) -> AdaptivePlaybackPlan {
        let prefs = storage.preferences()
        let hardware = DeviceHardwareProfile.current(
            maxPotentialEdrHeadroom: MarcoAvPlayerEngine.potentialEdrHeadroom()
        )
        let stream = makeStreamFeatureProfile(for: urlString)
        let decision = StreamQualityAutoRouter.route(
            stream: stream,
            headers: currentResolvedHeaders,
            probe: nil,
            hardware: hardware,
            preferredTierOverride: tierOverride ?? prefs.preferredDecoderTier,
            preferredMode: preferredModeOverride ?? prefs.iosEngineMode,
            preferredToneMapping: hdrToneMapping,
            vocalLoudness: vocalLoudness,
            mpvAvailable: MarcoMpvMetalView.isRuntimeAvailable
        )
        return decision.adaptivePlan
    }

    private func handleThermalOrPowerStateChanged() {
        let streamRef = currentOriginalStreamURL.isEmpty
            ? (currentResolvedURL?.absoluteString ?? (context.demoPreviewMode ? "demo://cinema_4k_dv.m3u8" : ""))
            : currentOriginalStreamURL
        let updatedPlan = buildAdaptivePlan(for: streamRef, tierOverride: activeDecoderTier)
        activeAdaptivePlan = updatedPlan
        if activeEngineMode == .mpv && !context.demoPreviewMode {
            mpvMetalView.applyAdaptivePlan(updatedPlan)
        }
        updateSpecBadgesUI()
    }

    private func resolvedExternalSubtitlesForCurrentEpisode() -> [ExternalSubtitleTrack] {
        var merged: [ExternalSubtitleTrack] = []
        var seenUrls = Set<String>()

        func appendTrack(_ track: ExternalSubtitleTrack) {
            let trimmedUrl = track.url.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmedUrl.isEmpty else { return }
            guard seenUrls.insert(trimmedUrl).inserted else { return }
            var copy = track
            copy.url = trimmedUrl
            merged.append(copy)
        }

        func appendRawUrls(
            _ urls: [String],
            headers: [String: String],
            allowInvalidCert: Bool
        ) {
            for (idx, raw) in urls.enumerated() {
                let trimmedUrl = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !trimmedUrl.isEmpty else { continue }
                guard seenUrls.insert(trimmedUrl).inserted else { continue }
                let cleanPath = trimmedUrl.components(separatedBy: "?").first ?? trimmedUrl
                let ext = (cleanPath as NSString).pathExtension.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                let title = Self.inferSubtitleTitle(from: trimmedUrl, index: merged.count + idx)
                merged.append(
                    ExternalSubtitleTrack(
                        title: title,
                        language: "",
                        format: ext,
                        url: trimmedUrl,
                        headers: headers,
                        isDefault: merged.isEmpty && idx == 0,
                        allowInvalidCert: allowInvalidCert
                    )
                )
            }
        }

        // 1. User-imported local subtitles (highest priority)
        for track in locallyImportedExternalSubtitles {
            appendTrack(track)
        }

        // 2 & 3. Resolved playback externalSubtitles + subtitleUrls
        if let resolved = playbackSession.currentResolvedPlayback {
            for track in resolved.externalSubtitles {
                appendTrack(track)
            }
            appendRawUrls(
                resolved.subtitleUrls,
                headers: resolved.headers,
                allowInvalidCert: resolved.allowInvalidCert
            )
        }

        // 4 & 5. Episode-attached externalSubtitles + subtitleUrls
        if let ep = currentEpisode() {
            for track in ep.externalSubtitles {
                appendTrack(track)
            }
            appendRawUrls(
                ep.subtitleUrls,
                headers: ep.headers,
                allowInvalidCert: ep.allowInvalidCert
            )
        }

        return merged
    }

    private func startPlayback(
        on engine: IosPlaybackEngineMode,
        url: URL,
        headers: [String: String],
        startPositionMs: Int64
    ) {
        activeEngineMode = engine
        playbackSession.attachStage(to: videoSurfaceHostView)
        playbackSession.configureActiveEngineVisibility(engine)

        let streamRef = currentOriginalStreamURL.isEmpty ? url.absoluteString : currentOriginalStreamURL
        let plan: AdaptivePlaybackPlan
        if let existing = activeAdaptivePlan, existing.engine == engine, existing.decoderTier == activeDecoderTier {
            plan = existing
        } else {
            plan = buildAdaptivePlan(for: streamRef, tierOverride: activeDecoderTier)
            activeAdaptivePlan = plan
        }
        updateEngineBadge(animated: false)
        setBufferingOverlay(visible: true, text: engine == .mpv ? "libmpv 正在缓冲..." : "正在缓冲...")
        subtitleBackdropView.alpha = 1.0
        portraitSubtitleDanmakuDeck.alpha = 1.0
        invalidateSubtitleCueRenderCache()
        applyRenderedSubtitleText(nil)
        activeMpvSubText = ""
        hasSuppressedAvNativeSubtitles = false

        isPlaying = false
        if case .embedded = playbackSession.subtitleChoice {
            pendingEmbeddedRestore = true
            subtitleTracks = []
        }
        playbackSession.isStreamLoaded = false
        syncPlayPauseButtons(playing: false)
        switch engine {
        case .avplayer:
            mpvMetalView.stop()
            avLayerView.setAspectMode(aspectMode)
            avEngine.setRate(currentRate)
            avEngine.setVocalLoudness(vocalLoudness)
            let hasActiveExternalCues = isSubtitleVisible
                && ((activeExternalSubtitleKey != nil && !originalSubtitleCues.isEmpty)
                    || (isUsingAiRefinedSubtitle && !aiRefinedSubtitleCues.isEmpty))
            avEngine.setSuppressNativeSubtitleRendering(true, allowNonText: !hasActiveExternalCues)
            avEngine.open(
                url: url,
                headers: headers,
                startPositionMs: startPositionMs,
                isLive: context.isLive,
                title: effectiveDisplayTitle(),
                subtitle: effectiveDisplaySubtitle(),
                posterImage: loadedPosterImage,
                autoPlay: true,
                preferredForwardBufferDuration: plan.avPreferredForwardBufferSeconds
            )
            if !isSubtitleVisible || hasActiveExternalCues { avEngine.selectSubtitleTrack(nil) }
            if hasActiveExternalCues {
                renderTimeSyncedExternalOrAiSubtitle(at: startPositionMs)
            }

        case .mpv:
            avEngine.stop()
            mpvMetalView.applyDecoderTier(activeDecoderTier)
            mpvMetalView.setAspectMode(aspectMode)
            mpvPipCoordinator.setAspectMode(aspectMode)
            mpvMetalView.setRate(currentRate)
            mpvMetalView.setVocalLoudness(vocalLoudness)
            mpvMetalView.setHdrToneMapping(plan.effectiveToneMapping)
            mpvMetalView.setExperimentalHdr10NativeEdr(experimentalHdr10NativeEdr)
            mpvMetalView.setAnime4kEnabled(anime4kEnabled)
            let mergedExternal = resolvedExternalSubtitlesForCurrentEpisode()
            availableExternalSubtitles = mergedExternal
            // Parsed external cues are already rendered by UIKit. Mounting them
            // again with sub-add can asynchronously replace a manual selection.
            let dvRemarksHint = [
                context.video.remarks,
                currentEpisode()?.name ?? "",
                currentEpisode()?.originalFileName ?? "",
                currentLine()?.name ?? "",
            ].filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }.joined(separator: " ")
            mpvMetalView.open(
                url: url,
                headers: headers,
                startPositionMs: startPositionMs,
                isLive: context.isLive,
                adaptivePlan: plan,
                externalSubtitles: [],
                title: effectiveDisplayTitle(),
                originalUrl: URL(string: currentOriginalStreamURL),
                videoRemarks: dvRemarksHint
            )
            if !isSubtitleVisible || activeExternalSubtitleKey != nil {
                mpvMetalView.selectSubtitleTrack(id: nil)
            }
            syncMpvPipPlaybackSnapshot()
        }
        syncStateToSharedSession()
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.decoderTier, .danmuSubtitle, .more])
    }

    /// Silent zero-toast escalation along the 4-tier ladder (< 80ms transition, NEVER emits user toast).
    private func attemptSilentTierEscalation(fromPositionMs: Int64, failureReason: String) -> Bool {
        guard !isDismissing, !context.demoPreviewMode, !isEscalatingSilently else { return false }
        let lowerEscReason = failureReason.lowercased()
        if lowerEscReason.contains("unrecognized file format") || lowerEscReason.contains("unknown format") {
            hasSeenUnknownFormatForCurrentLoad = true
        }

        if fallbackEscalator == nil {
            fallbackEscalator = SilentFallbackEscalator(initialTier: activeDecoderTier)
        }
        let originalUrlObj = URL(string: currentOriginalStreamURL) ?? currentResolvedURL
        let alreadyProxied = activeHeaderProxySessionId != nil
            || activeRangeProxyResourceId != nil
            || activeOfflineHlsLease != nil
        let allowProxyWash: Bool = {
            guard !alreadyProxied,
                  let url = originalUrlObj,
                  let scheme = url.scheme?.lowercased(),
                  scheme == "http" || scheme == "https"
            else {
                return false
            }
            return !Self.isLoopbackHost(url.host)
        }()

        guard var escalator = fallbackEscalator,
              let step = escalator.escalateAfterFailure(
                  mpvAvailable: MarcoMpvMetalView.isRuntimeAvailable,
                  allowProxyWash: allowProxyWash
              )
        else {
            return false
        }

        fallbackEscalator = escalator
        activeDecoderTier = step.nextTier
        let carryPosMs = max(currentPositionMs, fromPositionMs)
        let streamRef = currentOriginalStreamURL.isEmpty
            ? (currentResolvedURL?.absoluteString ?? "")
            : currentOriginalStreamURL
        activeAdaptivePlan = buildAdaptivePlan(for: streamRef, tierOverride: step.nextTier)

        if step.nextTier == .avPlayerProxyWash, let rawUrl = originalUrlObj {
            isEscalatingSilently = true
            let headersCopy = currentResolvedHeaders
            Task { [weak self] in
                guard let self = self else { return }
                let proxied = await self.registerFreshProxyWashURL(from: rawUrl, headers: headersCopy)
                await MainActor.run {
                    self.isEscalatingSilently = false
                    guard !self.isDismissing else { return }
                    if let proxied = proxied {
                        self.currentResolvedURL = proxied
                        self.updateEngineBadge(animated: false)
                        self.startPlayback(
                            on: .avplayer,
                            url: proxied,
                            headers: headersCopy,
                            startPositionMs: carryPosMs
                        )
                    } else if MarcoMpvMetalView.isRuntimeAvailable,
                              let unwrapped = self.unwrappedTargetForDirectOrMpv(forMpvEngine: true)
                    {
                        self.activeDecoderTier = .mpvMetalHardware
                        self.activeAdaptivePlan = self.buildAdaptivePlan(for: streamRef, tierOverride: .mpvMetalHardware)
                        self.currentResolvedURL = unwrapped.url
                        self.mpvMetalView.applyDecoderTier(.mpvMetalHardware)
                        self.updateEngineBadge(animated: false)
                        self.startPlayback(
                            on: .mpv,
                            url: unwrapped.url,
                            headers: unwrapped.headers,
                            startPositionMs: carryPosMs
                        )
                    } else if let unwrapped = self.unwrappedTargetForDirectOrMpv() {
                        self.currentResolvedURL = unwrapped.url
                        self.updateEngineBadge(animated: false)
                        self.startPlayback(
                            on: .avplayer,
                            url: unwrapped.url,
                            headers: unwrapped.headers,
                            startPositionMs: carryPosMs
                        )
                    }
                }
            }
            return true
        }

        // Immediate < 80ms silent escalation into libmpv Metal Hardware (Tier 3) or Multi-Core Software (Tier 4):
        // ALWAYS unwrap back to direct upstream URL + headers and revoke any stale Tier-2 header-proxy session.
        guard let unwrapped = unwrappedTargetForDirectOrMpv(
            allowTier4DirectBypass: step.nextTier == .mpvMultiCoreSoftware,
            forMpvEngine: step.nextTier.engineMode == .mpv
        ) else { return false }

        currentResolvedURL = unwrapped.url
        mpvMetalView.applyDecoderTier(step.nextTier)
        updateEngineBadge(animated: false)
        startPlayback(
            on: step.nextTier.engineMode,
            url: unwrapped.url,
            headers: unwrapped.headers,
            startPositionMs: carryPosMs
        )
        return true
    }

    // MARK: - 4-Tier Manual Decoder Selector & Engine Hot-Switch

    private func applyManualDecoderTier(_ selectedTier: IosDecoderTier?) {
        MarcoHaptics.selection()
        if let tier = selectedTier, tier.engineMode == .mpv && !MarcoMpvMetalView.isRuntimeAvailable {
            showToast(MarcoMpvMetalView.lightSimulatorFallbackMessage)
            return
        }

        storage.updatePreferences { prefs in
            prefs.preferredDecoderTier = selectedTier
            if let tier = selectedTier {
                prefs.iosEngineMode = tier.engineMode
            } else {
                prefs.iosEngineMode = .avplayer
            }
        }

        let streamRef = currentOriginalStreamURL.isEmpty
            ? (currentResolvedURL?.absoluteString ?? (context.demoPreviewMode ? "demo://cinema_4k_dv.m3u8" : ""))
            : currentOriginalStreamURL

        if let explicitTier = selectedTier {
            activeDecoderTier = explicitTier
            fallbackEscalator = SilentFallbackEscalator(initialTier: explicitTier)
            activeAdaptivePlan = buildAdaptivePlan(for: streamRef, tierOverride: explicitTier)
            if context.demoPreviewMode {
                activeEngineMode = explicitTier.engineMode
                updateEngineBadge(animated: true)
                refreshHudButtonLabelsOnly()
                scheduleLegacyMenuUpdateIfNeeded([.decoderTier, .more])
                return
            }
            if explicitTier == .avPlayerProxyWash {
                let carryPos = currentPositionMs
                let wasPlaying = isPlaying
                let rawUrl = URL(string: currentOriginalStreamURL) ?? currentResolvedURL
                if activeRangeProxyResourceId == nil && activeOfflineHlsLease == nil,
                   let rawUrl = rawUrl,
                   let scheme = rawUrl.scheme?.lowercased(),
                   (scheme == "http" || scheme == "https"),
                   !Self.isLoopbackHost(rawUrl.host)
                {
                    let headersCopy = currentResolvedHeaders
                    Task { [weak self] in
                        guard let self = self else { return }
                        let proxied = await self.registerFreshProxyWashURL(from: rawUrl, headers: headersCopy)
                        await MainActor.run {
                            guard !self.isDismissing else { return }
                            if let proxied = proxied {
                                self.currentResolvedURL = proxied
                                self.updateEngineBadge(animated: true)
                                self.startPlayback(on: .avplayer, url: proxied, headers: headersCopy, startPositionMs: carryPos)
                                if !wasPlaying {
                                    self.pausePlayback()
                                }
                            } else if MarcoMpvMetalView.isRuntimeAvailable,
                                      let unwrapped = self.unwrappedTargetForDirectOrMpv()
                            {
                                self.activeDecoderTier = .mpvMetalHardware
                                self.activeAdaptivePlan = self.buildAdaptivePlan(for: streamRef, tierOverride: .mpvMetalHardware)
                                self.currentResolvedURL = unwrapped.url
                                self.mpvMetalView.applyDecoderTier(.mpvMetalHardware)
                                self.updateEngineBadge(animated: true)
                                self.startPlayback(on: .mpv, url: unwrapped.url, headers: unwrapped.headers, startPositionMs: carryPos)
                                if !wasPlaying {
                                    self.pausePlayback()
                                }
                            } else if let unwrapped = self.unwrappedTargetForDirectOrMpv() {
                                self.currentResolvedURL = unwrapped.url
                                self.updateEngineBadge(animated: true)
                                self.startPlayback(on: .avplayer, url: unwrapped.url, headers: unwrapped.headers, startPositionMs: carryPos)
                                if !wasPlaying {
                                    self.pausePlayback()
                                }
                            }
                        }
                    }
                    return
                }
            }
            hotSwitchEngine(to: explicitTier.engineMode, persistPreference: false, reason: nil)
        } else {
            // Re-run intelligent automatic 4-tier routing cleanly from unwrapped target (never stale Tier-2 proxy).
            if context.demoPreviewMode {
                activeDecoderTier = .avPlayerHardware
                activeEngineMode = .avplayer
                activeAdaptivePlan = buildAdaptivePlan(for: streamRef, tierOverride: nil)
                updateEngineBadge(animated: true)
                refreshHudButtonLabelsOnly()
                scheduleLegacyMenuUpdateIfNeeded([.decoderTier, .more])
                return
            }
            guard let unwrapped = unwrappedTargetForDirectOrMpv() else { return }
            let carryPos = currentPositionMs
            let orig = currentOriginalStreamURL
            let badge = currentResolutionBadge
            resolveTask?.cancel()
            resolveTask = Task { [weak self] in
                await self?.routeAndStartResolvedStream(
                    resolvedURL: unwrapped.url,
                    originalUrlStr: orig,
                    headers: unwrapped.headers,
                    badge: badge,
                    resolvedPlayback: self?.playbackSession.currentResolvedPlayback,
                    startPositionMs: carryPos
                )
            }
        }
    }

    private func hotSwitchEngine(
        to target: IosPlaybackEngineMode,
        persistPreference: Bool,
        reason: String?
    ) {
        if target == .mpv && !MarcoMpvMetalView.isRuntimeAvailable {
            showToast(MarcoMpvMetalView.lightSimulatorFallbackMessage)
            if let iconView = strategyBadgeButton.imageView {
                MarcoSymbols.bounce(iconView)
            }
            return
        }

        if persistPreference {
            storage.updatePreferences { $0.iosEngineMode = target }
        }

        if target == .avplayer && activeDecoderTier.engineMode != .avplayer {
            activeDecoderTier = .avPlayerHardware
        } else if target == .mpv && activeDecoderTier.engineMode != .mpv {
            activeDecoderTier = .mpvMetalHardware
        }

        let streamRef = currentOriginalStreamURL.isEmpty
            ? (currentResolvedURL?.absoluteString ?? (context.demoPreviewMode ? "demo://cinema_4k_dv.m3u8" : ""))
            : currentOriginalStreamURL
        activeAdaptivePlan = buildAdaptivePlan(for: streamRef, tierOverride: activeDecoderTier)

        if context.demoPreviewMode {
            activeEngineMode = target
            updateEngineBadge(animated: true)
            refreshHudButtonLabelsOnly()
            scheduleLegacyMenuUpdateIfNeeded([.decoderTier, .more])
            return
        }

        let resolvedTarget: (url: URL, headers: [String: String])?
        if activeDecoderTier == .avPlayerProxyWash,
           let currentUrl = currentResolvedURL,
           (activeRangeProxyResourceId != nil
               || activeOfflineHlsLease != nil
               || (activeHeaderProxySessionId.map { headerProxy.hasActiveSession($0) } ?? false))
        {
            resolvedTarget = (currentUrl, currentResolvedHeaders)
        } else {
            // Tier 1 (without wash), Tier 3 (.mpvMetalHardware), and Tier 4 (.mpvMultiCoreSoftware)
            // ALWAYS unwrap back to direct upstream URL + headers and revoke stale Tier-2 proxy sessions.
            resolvedTarget = unwrappedTargetForDirectOrMpv()
        }

        guard let targetPair = resolvedTarget else {
            activeEngineMode = target
            updateEngineBadge(animated: true)
            refreshHudButtonLabelsOnly()
            scheduleLegacyMenuUpdateIfNeeded([.decoderTier, .more])
            return
        }

        let exactPositionMs = currentPositionMs
        let wasPlaying = isPlaying

        if activeEngineMode == .avplayer {
            avEngine.stop()
        } else {
            mpvMetalView.stop()
        }

        currentResolvedURL = targetPair.url
        activeEngineMode = target
        updateEngineBadge(animated: true)
        startPlayback(
            on: target,
            url: targetPair.url,
            headers: targetPair.headers,
            startPositionMs: exactPositionMs
        )
        if !wasPlaying {
            pausePlayback()
        }

        if let reason = reason, !reason.isEmpty {
            showToast(reason)
        }
    }

    private func updateEngineBadge(animated: Bool) {
        updateSpecBadgesUI()
        if let engineBtn = vodToolbarButtonsById["engine"] {
            engineBtn.setContent(title: activeDecoderTier.shortLabel, symbolName: "play.rectangle.fill")
        }
        if animated, let iconView = strategyBadgeButton.imageView {
            MarcoSymbols.bounce(iconView)
        }
    }

    // MARK: - Demo Preview Mode (CI Simulator & Offline Stage)

    private func startDemoPreviewPlayback(startPositionMs: Int64) {
        demoBackdropView.isHidden = false
        avLayerView.isHidden = true
        mpvMetalView.isHidden = true
        setBufferingOverlay(visible: false, text: nil)

        demoSimulatedPosMs = startPositionMs > 0 ? startPositionMs : 504_000
        currentPositionMs = demoSimulatedPosMs
        currentDurationMs = demoSimulatedDurationMs
        currentBufferedMs = min(demoSimulatedDurationMs, demoSimulatedPosMs + 240_000)
        isPlaying = true
        activeDecoderTier = .avPlayerHardware
        syncPlayPauseButtons(playing: true)

        // Seed verified real-spec demo MediaTrackSpec so Simulator QA verifies spec badge rendering.
        currentTrackSpec = MediaTrackSpec(
            width: 3840,
            height: 2160,
            videoCodec: "HEVC",
            isDolbyVision: true,
            isHdr10Plus: false,
            isHdr10: false,
            isHlg: false,
            isHdr: true,
            audioCodec: "EAC3",
            isAtmos: true,
            isDtsX: false,
            audioChannels: 6,
            fps: 60.0
        )
        activeAdaptivePlan = buildAdaptivePlan(
            for: "demo://cinema_4k_dv.m3u8",
            tierOverride: activeDecoderTier
        )
        updateSpecBadgesUI()
        updateStageLayoutForPresentationMode(force: true)

        demoBackdropView.configure(
            title: effectiveDisplayTitle(),
            subtitle: effectiveDisplaySubtitle(),
            engineBadge: activeAdaptivePlan?.strategyBadge ?? activeDecoderTier.shortLabel
        )
        portraitAmbientGlowView.setDominantColor(UIColor(hue: 0.60, saturation: 0.56, brightness: 0.28, alpha: 1.0), animated: false)
        updateScrubberUI()

        if !context.isLive {
            // Seed crisp sample danmaku timeline for live 120Hz verification.
            let baseMs = Int(demoSimulatedPosMs)
            let sampleComments: [DanmuComment] = [
                DanmuComment(id: "demo_1", timeMs: baseMs + 200, mode: .scroll, colorRgb: 0xFFFFFF, text: "这画质和 HDR 光影太通透了！"),
                DanmuComment(id: "demo_2", timeMs: baseMs + 500, mode: .top, colorRgb: 0xFFE066, text: "前方高能名场面预警"),
                DanmuComment(id: "demo_3", timeMs: baseMs + 900, mode: .scroll, colorRgb: 0x74C0FC, text: "120Hz ProMotion 弹幕丝滑无卡顿"),
                DanmuComment(id: "demo_4", timeMs: baseMs + 1400, mode: .scroll, colorRgb: 0xFFFFFF, text: "Apple TV+ 级别的观影质感"),
                DanmuComment(id: "demo_5", timeMs: baseMs + 2100, mode: .scroll, colorRgb: 0xB2F2BB, text: "四档解码内核静默智能匹配太稳了"),
                DanmuComment(id: "demo_6", timeMs: baseMs + 2800, mode: .bottom, colorRgb: 0xFFD8A8, text: "配乐响起的瞬间鸡皮疙瘩起来了"),
                DanmuComment(id: "demo_7", timeMs: baseMs + 3500, mode: .scroll, colorRgb: 0xFFFFFF, text: "iPad 键盘快捷键支持好评"),
            ]
            danmakuView.isDanmakuEnabled = true
            danmakuView.load(comments: sampleComments)
            danmakuView.updatePlaybackTime(ms: demoSimulatedPosMs, isPlaying: true)
            danmakuView.sendLocalPreviewDanmaku("影院模式已就绪 · 120Hz 硬件合成弹幕", colorRgb: 0xFFFFFF, mode: .scroll)
            danmakuView.sendLocalPreviewDanmaku("四档静默解码已就绪", colorRgb: 0x74C0FC, mode: .scroll)
        } else {
            danmakuView.isDanmakuEnabled = false
            danmakuView.clear()
        }

        demoTimer?.invalidate()
        demoTimer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
            guard let self = self, self.isPlaying else { return }
            self.demoSimulatedPosMs += Int64((500.0 * Double(self.currentRate)).rounded())
            if self.demoSimulatedPosMs >= self.demoSimulatedDurationMs {
                self.demoSimulatedPosMs = 0
            }
            self.handleUnifiedPositionUpdate(
                positionMs: self.demoSimulatedPosMs,
                durationMs: self.demoSimulatedDurationMs,
                bufferedMs: min(self.demoSimulatedDurationMs, self.demoSimulatedPosMs + 240_000)
            )
        }
    }

    // MARK: - Unified Playback Operations

    private func syncPlayPauseButtons(playing: Bool) {
        centerPlayPauseButton.setPlaying(playing)
        bottomPlayPauseButton.setSymbol(playing ? "pause.fill" : "play.fill", pointSize: 13)
    }

    private func playPlayback() {
        if needsFreshReopenOnNextPlay && !context.demoPreviewMode {
            let resumeMs = context.isLive ? 0 : max(currentPositionMs, backgroundEnteredPositionMs)
            recoverStreamAfterBackgroundStall(resumePositionMs: resumeMs)
            return
        }
        if context.demoPreviewMode {
            isPlaying = true
            syncPlayPauseButtons(playing: true)
            danmakuView.setPaused(false)
            danmakuView.updatePlaybackTime(ms: currentPositionMs, isPlaying: true)
        } else if activeEngineMode == .avplayer {
            avEngine.play()
        } else {
            mpvMetalView.play()
            syncMpvPipPlaybackSnapshot()
        }
        scheduleHudAutoHide()
    }

    private func pausePlayback() {
        foregroundStallWatchdogWorkItem?.cancel()
        foregroundStallWatchdogWorkItem = nil
        isPlaying = false
        syncPlayPauseButtons(playing: false)
        if context.demoPreviewMode {
            danmakuView.setPaused(true)
        } else if activeEngineMode == .avplayer {
            avEngine.pause()
        } else {
            mpvMetalView.pause()
            syncMpvPipPlaybackSnapshot()
        }
        persistWatchHistoryIfAllowed(force: true)
        cancelHudAutoHide()
    }

    private func togglePlayPause() {
        if isPlaying {
            pausePlayback()
        } else {
            playPlayback()
        }
    }

    private func seekToPosition(ms targetMs: Int64) {
        guard !context.isLive else { return }
        let clamped = currentDurationMs > 0 ? min(max(0, targetMs), currentDurationMs) : max(0, targetMs)
        currentPositionMs = clamped
        backgroundEnteredPositionMs = clamped
        if needsFreshReopenOnNextPlay && !context.demoPreviewMode {
            recoverStreamAfterBackgroundStall(resumePositionMs: clamped)
            updateScrubberUI()
            scheduleHudAutoHide()
            return
        }
        if context.demoPreviewMode {
            demoSimulatedPosMs = clamped
        } else if activeEngineMode == .avplayer {
            avEngine.seek(toMs: clamped)
        } else {
            mpvMetalView.seek(toMs: clamped)
            syncMpvPipPlaybackSnapshot()
        }
        playbackSession.reportEmbyProgress(positionMs: clamped, isPaused: !isPlaying, eventName: "Seek", force: true)
        danmakuView.updatePlaybackTime(ms: clamped, isPlaying: isPlaying)
        updateScrubberUI()
        scheduleHudAutoHide()
    }

    private func seekRelative(deltaMs: Int64) {
        seekToPosition(ms: currentPositionMs + deltaMs)
    }

    private func applyPlaybackRate(_ rate: Float, persist: Bool) {
        let clamped = Float(PlayerSpeedGestureMath.clampAndQuantizeSpeed(Double(rate)))
        currentRate = clamped
        danmakuView.setPlaybackRate(clamped)
        vodToolbarButtonsById["speed"]?.setContent(title: Self.formatRate(clamped), symbolName: "speedometer")
        if isSpeedAdjustPanelVisible {
            syncSpeedAdjustPanelControls()
        }
        if !context.demoPreviewMode {
            if activeEngineMode == .avplayer {
                avEngine.setRate(clamped)
            } else {
                mpvMetalView.setRate(clamped)
                syncMpvPipPlaybackSnapshot()
            }
        }
        if persist {
            _ = playbackSession.setDramaPlaybackRate(clamped)
        }
        refreshHudButtonLabelsOnly()
    }

    private func applyAspectMode(_ mode: MarcoVideoAspectMode, showBannerToast: Bool = true) {
        aspectMode = mode
        avLayerView.setAspectMode(mode)
        avEngine.setAspectMode(mode)
        mpvMetalView.setAspectMode(mode)
        mpvPipCoordinator.setAspectMode(mode)
        storage.updatePreferences { $0.defaultAspectMode = mode.rawValue }
        if showBannerToast {
            showToast("画面比例：\(mode.displayTitle)")
        }
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.aspect, .more])
        updateStageLayoutForPresentationMode(force: true)
        view.layoutIfNeeded()
        stageContainer.layoutIfNeeded()
        playbackSession.stageContainerView.setNeedsLayout()
        playbackSession.stageContainerView.layoutIfNeeded()
        avLayerView.setNeedsLayout()
        avLayerView.layoutIfNeeded()
        mpvMetalView.setNeedsLayout()
        mpvMetalView.layoutIfNeeded()
        if activeEngineMode == .mpv {
            mpvMetalView.requestRender()
        }
    }

    private func applyVocalLoudness(_ preset: VocalLoudnessPreset) {
        vocalLoudness = preset
        avEngine.setVocalLoudness(preset)
        mpvMetalView.setVocalLoudness(preset)
        storage.updatePreferences { $0.vocalLoudness = preset }
        showToast("人声增强：\(preset.labelZh)")
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.loudness, .more])
    }

    private func applyHdrToneMapping(_ mode: IosHdrToneMappingMode) {
        hdrToneMapping = mode
        mpvMetalView.setHdrToneMapping(mode)
        storage.updatePreferences { $0.hdrToneMapping = mode }
        showToast("HDR 色调映射：\(mode.labelZh)")
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.more])
    }

    private func toggleExperimentalHdr10NativeEdr() {
        experimentalHdr10NativeEdr.toggle()
        mpvMetalView.setExperimentalHdr10NativeEdr(experimentalHdr10NativeEdr)
        storage.updatePreferences { $0.experimentalHdr10NativeEdr = self.experimentalHdr10NativeEdr }
        NotificationCenter.default.post(name: .marcoStateDidChange, object: AppStateStore.shared)
        if experimentalHdr10NativeEdr {
            showToast("已开启 HDR10 原生 EDR 输出（实验，XDR/OLED 生效）")
        } else {
            showToast("已关闭实验性 EDR，恢复 BT.2390 色彩直通")
        }
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.more])
    }

    private func toggleAnime4k() {
        anime4kEnabled.toggle()
        mpvMetalView.setAnime4kEnabled(anime4kEnabled)
        storage.updatePreferences { $0.anime4kLightweight = self.anime4kEnabled }
        if anime4kEnabled && activeEngineMode == .avplayer {
            showToast(MarcoMpvMetalView.isRuntimeAvailable
                ? "已开启 Anime4K，切换至 libmpv 引擎后生效"
                : "已记录 Anime4K 偏好（完整版 libmpv 引擎生效）")
        } else {
            showToast(anime4kEnabled ? "Anime4K 轻量超分已开启" : "Anime4K 超分已关闭")
        }
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.more])
    }

    // MARK: - Unified Position, Skip Intro/Outro & Sleep Timer Evaluation

    private func handleUnifiedPositionUpdate(positionMs: Int64, durationMs: Int64, bufferedMs: Int64) {
        currentPositionMs = max(0, positionMs)
        if durationMs > 0 {
            currentDurationMs = durationMs
        }
        currentBufferedMs = max(0, bufferedMs)

        playbackSession.currentPositionMs = currentPositionMs
        playbackSession.currentDurationMs = currentDurationMs
        playbackSession.currentBufferedMs = currentBufferedMs
        playbackSession.reportEmbyProgress(positionMs: currentPositionMs, isPaused: !isPlaying)
        syncMpvPipPlaybackSnapshot()

        if !isScrubbing && (isHudVisible || (activePostureSnapshot?.isDuoTabletop ?? false)) {
            updateScrubberUI(force: false)
        }
        updateAlwaysClockPlaybackTime()
        danmakuView.updatePlaybackTime(ms: currentPositionMs, isPlaying: isPlaying, playbackRate: currentRate)
        if isRefiningSubtitles || isUsingAiRefinedSubtitle {
            realtimeSubtitleTranslator.updatePlayheadPosition(currentPositionMs)
        }
        renderTimeSyncedExternalOrAiSubtitle(at: currentPositionMs)
        syncFloatingAiWindowTelemetry(force: false)
        evaluateSkipIntroOutroIfNeeded()
        persistWatchHistoryIfAllowed(force: false)
        onPlaybackStateChanged?(currentLineIndex, currentEpisodeIndex, currentPositionMs, currentDurationMs)
    }

    private func videoSkipStorageKey() -> String {
        let siteKey = context.site?.key ?? "direct"
        return "\(siteKey)\n\(context.video.id)"
    }

    private func effectiveSkipSeconds() -> (intro: Int, outro: Int) {
        if context.isPrivate, let mem = privateMemorySkipRecord {
            return (mem.intro, mem.outro)
        }
        if !context.isPrivate, let rec = storage.videoSkipRecord(for: videoSkipStorageKey()) {
            return (rec.intro, rec.outro)
        }
        let prefs = storage.preferences()
        return (prefs.skipIntroSec, prefs.skipOutroSec)
    }

    private func saveSkipRecord(intro: Int?, outro: Int?) {
        let existing = effectiveSkipSeconds()
        let next = VideoSkipRecord(
            intro: intro ?? existing.intro,
            outro: outro ?? existing.outro,
            updated: Int64(Date().timeIntervalSince1970 * 1000)
        )
        if context.isPrivate {
            privateMemorySkipRecord = next
        } else {
            storage.setVideoSkipRecord(next, for: videoSkipStorageKey())
        }
    }

    private func clearSkipRecord() {
        if context.isPrivate {
            privateMemorySkipRecord = nil
        } else {
            storage.setVideoSkipRecord(nil, for: videoSkipStorageKey())
        }
    }

    private func evaluateSkipIntroOutroIfNeeded() {
        guard !context.isLive, !context.demoPreviewMode, isPlaying, currentDurationMs > 30_000 else { return }
        let skip = effectiveSkipSeconds()

        if !introHandledForEpisode, skip.intro > 0 {
            let introMs = Int64(skip.intro) * 1000
            if currentPositionMs < introMs - 1_500 && currentDurationMs > introMs + 10_000 {
                introHandledForEpisode = true
                presentSkipBanner(kind: .intro(targetMs: introMs))
                return
            }
        }

        if !outroHandledForEpisode, skip.outro > 0, hasNextEpisode() {
            let outroMs = Int64(skip.outro) * 1000
            let remainingMs = currentDurationMs - currentPositionMs
            if remainingMs > 1_000 && remainingMs <= outroMs && currentPositionMs > 30_000 {
                outroHandledForEpisode = true
                presentSkipBanner(kind: .outro)
            }
        }
    }

    private func presentSkipBanner(kind: SkipBannerKind) {
        skipCountdownTimer?.invalidate()
        skipBannerKind = kind
        skipCountdownRemainingSec = 3
        updateSkipBannerText()
        skipBannerSurface.isHidden = false
        skipBannerSurface.alpha = 0
        UIView.animate(withDuration: 0.2) {
            self.skipBannerSurface.alpha = 1
        }
        skipCountdownTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            guard let self = self else { return }
            self.skipCountdownRemainingSec -= 1
            if self.skipCountdownRemainingSec <= 0 {
                self.executeActiveSkipBanner()
            } else {
                self.updateSkipBannerText()
            }
        }
    }

    private func updateSkipBannerText() {
        guard let kind = skipBannerKind else { return }
        switch kind {
        case .intro:
            skipBannerLabel.text = "即将跳过片头 (\(skipCountdownRemainingSec)s)"
        case .outro:
            skipBannerLabel.text = "即将跳片尾进入下一集 (\(skipCountdownRemainingSec)s)"
        }
    }

    private func executeActiveSkipBanner() {
        guard let kind = skipBannerKind else { return }
        dismissSkipBanner()
        switch kind {
        case .intro(let targetMs):
            seekToPosition(ms: targetMs)
            showToast("已跳过片头")
        case .outro:
            advanceToNextEpisode(autoTriggered: true)
        }
    }

    private func dismissSkipBanner() {
        skipCountdownTimer?.invalidate()
        skipCountdownTimer = nil
        skipBannerKind = nil
        skipBannerSurface.isHidden = true
    }

    @objc private func handleSkipBannerExecute() {
        MarcoHaptics.light()
        executeActiveSkipBanner()
    }

    @objc private func handleSkipBannerCancel() {
        MarcoHaptics.selection()
        dismissSkipBanner()
    }

    // MARK: - Sleep Timer (with 30s Pre-Expiry Warning)

    private func configureSleepTimer(_ mode: CinemaSleepTimerMode) {
        sleepTickTimer?.invalidate()
        sleepTickTimer = nil
        sleepTimerMode = mode
        sleepBannerSurface.isHidden = true

        switch mode {
        case .off:
            showToast("睡眠定时已关闭")
        case .endOfEpisode:
            showToast("睡眠定时：播完本集后暂停")
        case .countdown(let seconds):
            let mins = max(1, seconds / 60)
            showToast("睡眠定时：\(mins) 分钟后自动暂停")
            sleepTickTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
                self?.tickSleepTimer()
            }
        }
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.sleep, .more])
    }

    private func tickSleepTimer() {
        guard case .countdown(let remaining) = sleepTimerMode else { return }
        let next = remaining - 1
        if next <= 0 {
            sleepTickTimer?.invalidate()
            sleepTickTimer = nil
            sleepTimerMode = .off
            sleepBannerSurface.isHidden = true
            pausePlayback()
            showToast("睡眠定时已结束，已暂停播放")
            refreshHudButtonLabelsOnly()
            scheduleLegacyMenuUpdateIfNeeded([.sleep, .more])
            return
        }
        sleepTimerMode = .countdown(remainingSeconds: next)
        if next <= 30 {
            sleepBannerLabel.text = "睡眠定时将在 \(next) 秒后暂停"
            if sleepBannerSurface.isHidden {
                sleepBannerSurface.isHidden = false
                sleepBannerSurface.alpha = 0
                UIView.animate(withDuration: 0.22) {
                    self.sleepBannerSurface.alpha = 1
                }
                MarcoHaptics.warning()
            }
        } else {
            sleepBannerSurface.isHidden = true
        }
    }

    @objc private func handleSleepTimerExtend15() {
        MarcoHaptics.light()
        if case .countdown(let remaining) = sleepTimerMode {
            configureSleepTimer(.countdown(remainingSeconds: remaining + 15 * 60))
        } else {
            configureSleepTimer(.countdown(remainingSeconds: 15 * 60))
        }
    }

    @objc private func handleSleepTimerCancel() {
        MarcoHaptics.selection()
        configureSleepTimer(.off)
    }

    // MARK: - Episode & Line Switching

    private func hasNextEpisode() -> Bool {
        guard let line = currentLine() else { return false }
        return currentEpisodeIndex + 1 < line.episodes.count
    }

    private func hasPreviousEpisode() -> Bool {
        currentEpisodeIndex > 0
    }

    private func advanceToNextEpisode(autoTriggered: Bool) {
        if autoTriggered, case .endOfEpisode = sleepTimerMode {
            sleepTimerMode = .off
            pausePlayback()
            showToast("本集已播完，睡眠定时已暂停播放")
            refreshHudButtonLabelsOnly()
            scheduleLegacyMenuUpdateIfNeeded([.sleep, .more])
            return
        }
        guard hasNextEpisode() else {
            let repeatMode = storage.preferences().repeatMode
            if repeatMode == "one" {
                seekToPosition(ms: 0)
                playPlayback()
            } else if repeatMode == "all", let line = currentLine(), !line.episodes.isEmpty {
                switchToEpisode(index: 0, startPositionMs: 0)
            } else {
                showToast("已是最后一集")
            }
            return
        }
        let nextIdx = currentEpisodeIndex + 1
        if autoTriggered,
           let line = currentLine(),
           line.episodes.indices.contains(nextIdx)
        {
            showToast("即将自动播放下一集：\(line.episodes[nextIdx].name)")
        }
        switchToEpisode(index: nextIdx, startPositionMs: 0)
    }

    private func switchToEpisode(index: Int, startPositionMs: Int64) {
        guard let line = currentLine(), line.episodes.indices.contains(index) else { return }
        persistWatchHistoryIfAllowed(force: true)
        currentEpisodeIndex = index
        openCurrentEpisode(startPositionMs: startPositionMs)
    }

    private func switchToLine(index: Int) {
        guard lines.indices.contains(index), index != currentLineIndex else { return }
        let carryPos = currentPositionMs
        let recoveringFromError = !errorOverlaySurface.isHidden || isBuffering
        if recoveringFromError && activeEngineMode == .mpv {
            mpvMetalView.resetEngineForRecovery()
        }
        currentLineIndex = index
        let epCount = lines[index].episodes.count
        if epCount > 0 {
            currentEpisodeIndex = min(currentEpisodeIndex, epCount - 1)
        } else {
            currentEpisodeIndex = 0
        }
        showToast("已切换线路：\(lines[index].name)")
        openCurrentEpisode(
            startPositionMs: carryPos,
            bypassPrewarmer: recoveringFromError,
            ensureProxiesHealthy: true
        )
    }

    // MARK: - Watch History & Danmaku

    private func persistWatchHistoryIfAllowed(force: Bool) {
        guard !context.isPrivate, !context.isLive, !context.demoPreviewMode else { return }
        guard currentDurationMs >= 30_000, currentPositionMs > 0 else { return }
        guard let site = context.site else { return }

        let now = CACurrentMediaTime()
        if !force && (now - lastHistoryPersistTime) < 10.0 {
            return
        }
        lastHistoryPersistTime = now

        let line = currentLine()
        let ep = currentEpisode()
        let item = WatchHistoryItem(
            site: site.key,
            id: context.video.id,
            title: context.video.title,
            poster: context.video.poster,
            line: line?.name ?? "",
            lineId: line?.id ?? "",
            episode: ep?.name ?? "",
            episodeMediaId: WatchHistoryItem.mediaIdentityForUrl(ep?.url ?? ""),
            subscriptionId: site.subscriptionId,
            sourceKey: site.sourceKey,
            sourceApi: site.sourceApi,
            index: currentEpisodeIndex,
            position: Int(min(currentPositionMs, Int64(Int.max))),
            duration: Int(min(currentDurationMs, Int64(Int.max))),
            updated: Int64(Date().timeIntervalSince1970 * 1000)
        )
        storage.upsertWatchHistory(item)
    }

    private func collectSourceDanmakuCandidates() -> [String] {
        var candidates: [String] = []
        var seen = Set<String>()

        func appendCandidate(_ raw: String?) {
            guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !trimmed.isEmpty,
                  seen.insert(trimmed).inserted
            else { return }
            candidates.append(trimmed)
        }

        // 1. Spider / parser / bridge play-time danmaku candidates (highest specificity)
        for item in currentResolvedDanmakuUrls {
            appendCandidate(item)
        }
        for item in playbackSession.currentResolvedPlayback?.danmakuUrls ?? [] {
            appendCandidate(item)
        }

        // 2. Site-level & subscription-level danmaku URLs/templates (Privacy Space isolated)
        let configTemplates = AppStateStore.shared.config.effectiveDanmakuUrls(
            for: context.site,
            isPrivate: context.isPrivate
        )
        if !configTemplates.isEmpty {
            var episodeUrlCandidates: [String] = []
            func appendHttpUrl(_ raw: String?) {
                guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines),
                      !trimmed.isEmpty
                else { return }
                let lower = trimmed.lowercased()
                if (lower.hasPrefix("http://") || lower.hasPrefix("https://")),
                   !episodeUrlCandidates.contains(trimmed)
                {
                    episodeUrlCandidates.append(trimmed)
                }
            }
            if let rawEpUrl = currentEpisode()?.url.trimmingCharacters(in: .whitespacesAndNewlines), !rawEpUrl.isEmpty {
                appendHttpUrl(rawEpUrl)
                if let comps = URLComponents(string: rawEpUrl), let items = comps.queryItems {
                    for key in ["url", "id"] {
                        if let val = items.first(where: { $0.name == key })?.value {
                            appendHttpUrl(val)
                        }
                    }
                }
            }
            appendHttpUrl(currentOriginalStreamURL)

            let videoTitle = context.video.title
            for template in configTemplates {
                if episodeUrlCandidates.isEmpty {
                    if let resolved = DanmuService.resolveSubscriptionDanmakuCandidate(
                        template: template,
                        episodeUrl: "",
                        videoTitle: videoTitle
                    ) {
                        appendCandidate(resolved)
                    }
                } else {
                    for epUrl in episodeUrlCandidates {
                        if let resolved = DanmuService.resolveSubscriptionDanmakuCandidate(
                            template: template,
                            episodeUrl: epUrl,
                            videoTitle: videoTitle
                        ) {
                            appendCandidate(resolved)
                        }
                    }
                }
            }
        }

        return candidates
    }

    private static func buildDanmuApiMatchFileName(
        seriesTitle: String,
        episodeName: String,
        episodeNumber: Int,
        totalEpisodeCount: Int
    ) -> String {
        let cleaned = EpisodeScraperService.cleanSeriesTitle(seriesTitle)
        let baseTitle = cleaned.isEmpty ? seriesTitle.trimmingCharacters(in: .whitespacesAndNewlines) : cleaned
        guard !baseTitle.isEmpty else { return "" }
        let badge = EpisodeScraperService.parseEpisodeBadges(name: episodeName)
        let resolvedEp = badge.episodeNumber ?? (totalEpisodeCount > 1 ? max(1, episodeNumber) : 0)
        guard resolvedEp > 0 else { return baseTitle }
        let seasonNum = max(1, badge.seasonNumber ?? 1)
        return String(format: "%@ S%02dE%02d", baseTitle, seasonNum, resolvedEp)
    }

    private func fetchDanmakuForCurrentEpisode(userInitiated: Bool = false) {
        guard !context.isLive, !context.demoPreviewMode else { return }
        self.danmuSettings = storage.danmuSettings()
        let settings = danmuSettings
        guard settings.enabled else { return }

        let sourceCandidates = collectSourceDanmakuCandidates()
        let configDanmakuUrls = AppStateStore.shared.config.effectiveDanmakuUrls(
            for: context.site,
            isPrivate: context.isPrivate
        )
        let siteSnapshot = context.site
        let videoUrl = currentOriginalStreamURL
        let rawEpisodeUrl = currentEpisode()?.url ?? ""
        let episodeLabel = currentEpisode()?.name ?? ""
        let totalEpisodes = currentLine()?.episodes.count ?? 1
        let videoHeaders = currentResolvedHeaders
        let title = context.video.title
        let badge = EpisodeScraperService.parseEpisodeBadges(name: episodeLabel)
        let epNum = badge.episodeNumber ?? (currentEpisodeIndex + 1)
        let durationSec = Int(max(0, currentDurationMs / 1000))
        let dedicatedDanmuApiOrigin = DanmuService.resolvedDanmuApiOrigin(from: settings)

        var effectiveServerOrigins = DanmuService.effectiveConfiguredOrigins(from: settings)
        var seenOrigins = Set(effectiveServerOrigins)
        for origin in DanmuService.extractSubscriptionDanmuServerOrigins(from: configDanmakuUrls) {
            if seenOrigins.insert(origin).inserted {
                effectiveServerOrigins.append(origin)
            }
        }

        guard !sourceCandidates.isEmpty || !effectiveServerOrigins.isEmpty else {
            if userInitiated {
                showToast("未配置弹幕网关，可在弹幕菜单接入 danmu_api 或开启 AI 智能找弹幕")
            }
            return
        }

        let matchFileName = Self.buildDanmuApiMatchFileName(
            seriesTitle: title,
            episodeName: episodeLabel,
            episodeNumber: epNum,
            totalEpisodeCount: totalEpisodes
        )

        let expectedDanmuGeneration = invalidateInFlightDanmuTasks()
        danmuTask = Task { [weak self] in
            guard let self = self else { return }

            // Background pre-populate FongMi multi-platform candidates whenever `danmu_api` is configured
            if let apiOrigin = dedicatedDanmuApiOrigin {
                Task { [weak self] in
                    guard let self = self else { return }
                    if let list = try? await self.danmuService.fetchFongmiDanmakuCandidates(
                        origin: apiOrigin,
                        title: title,
                        episodeLabel: episodeLabel,
                        episodeIndex: epNum,
                        settings: settings
                    ), !list.isEmpty {
                        await MainActor.run { [weak self] in
                            guard let self = self,
                                  !Task.isCancelled,
                                  !self.isDismissing,
                                  self.danmuLoadGeneration == expectedDanmuGeneration
                            else { return }
                            self.cachedFongmiDanmuCandidates = list
                            self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
                        }
                    }
                }
            }

            // Priority 1: Direct source-provided danmaku (spider / parser / site / subscription)
            if !sourceCandidates.isEmpty {
                let resolvedSourceCandidates = await self.cmsClient.resolveDanmakuProxyCandidates(
                    sourceCandidates,
                    site: siteSnapshot,
                    storage: self.storage
                )
                if Task.isCancelled { return }
                if let loaded = await self.danmuService.loadSourceDanmakuChain(
                    candidates: resolvedSourceCandidates,
                    videoUrl: videoUrl,
                    videoHeaders: videoHeaders,
                    settings: settings
                ) {
                    if Task.isCancelled { return }
                    let prepared = await Self.prepareDanmuCommentsOffMain(
                        loaded.comments,
                        blockRules: settings.blockRules
                    )
                    if Task.isCancelled { return }
                    await MainActor.run { [weak self] in
                        guard let self = self,
                              !Task.isCancelled,
                              !self.isDismissing,
                              self.danmuLoadGeneration == expectedDanmuGeneration,
                              self.danmuSettings.enabled,
                              self.danmakuView.isDanmakuEnabled
                        else { return }
                        self.danmakuView.applySettings(self.danmuSettings)
                        self.danmakuView.loadPrepared(comments: prepared)
                        self.danmakuView.setPaused(!self.isPlaying)
                        self.danmakuView.updatePlaybackTime(
                            ms: self.currentPositionMs,
                            isPlaying: self.isPlaying,
                            playbackRate: self.currentRate
                        )
                        self.showToast("已加载源自带弹幕（\(loaded.comments.count) 条）")
                    }
                    return
                }
            }

            if Task.isCancelled { return }

            // Priority 2: `danmu_api` & DandanPlay-compatible gateways
            if !effectiveServerOrigins.isEmpty {
                var effectiveSettings = settings
                effectiveSettings.serverUrls = effectiveServerOrigins.joined(separator: "\n")

                // 2A. Official VOD webpage URL direct extraction (`GET /api/v2/comment?url=...`)
                let officialCandidateUrl = [rawEpisodeUrl, videoUrl].first {
                    DanmuService.isOfficialPlatformPageUrl($0)
                }
                if let officialUrl = officialCandidateUrl {
                    for origin in effectiveServerOrigins.prefix(2) {
                        if Task.isCancelled { return }
                        if let directComments = try? await self.danmuService.fetchCommentsByVideoUrl(
                            origin: origin,
                            videoUrl: officialUrl,
                            settings: effectiveSettings
                        ), !directComments.isEmpty {
                            let prepared = await Self.prepareDanmuCommentsOffMain(
                                directComments,
                                blockRules: effectiveSettings.blockRules
                            )
                            if Task.isCancelled { return }
                            await MainActor.run { [weak self] in
                                guard let self = self,
                                      !Task.isCancelled,
                                      !self.isDismissing,
                                      self.danmuLoadGeneration == expectedDanmuGeneration,
                                      self.danmuSettings.enabled,
                                      self.danmakuView.isDanmakuEnabled
                                else { return }
                                self.danmakuView.applySettings(self.danmuSettings)
                                self.danmakuView.loadPrepared(comments: prepared)
                                self.danmakuView.setPaused(!self.isPlaying)
                                self.danmakuView.updatePlaybackTime(
                                    ms: self.currentPositionMs,
                                    isPlaying: self.isPlaying,
                                    playbackRate: self.currentRate
                                )
                                self.showToast("已通过聚合网关直解官方弹幕（\(directComments.count) 条）")
                            }
                            return
                        }
                    }
                }

                // 2B. `POST /api/v2/match` smart matching (`"Title S01E05"` / movie title)
                if !matchFileName.isEmpty,
                   let matchedList = try? await self.danmuService.matchEpisode(
                       fileName: matchFileName,
                       videoDuration: durationSec,
                       settings: effectiveSettings
                   ),
                   let bestMatch = matchedList.first,
                   let matchedComments = try? await self.danmuService.fetchComments(
                       origin: bestMatch.sourceOrigin,
                       episodeId: bestMatch.episodeId,
                       settings: effectiveSettings
                   ),
                   !matchedComments.isEmpty
                {
                    if Task.isCancelled { return }
                    let prepared = await Self.prepareDanmuCommentsOffMain(
                        matchedComments,
                        blockRules: effectiveSettings.blockRules
                    )
                    if Task.isCancelled { return }
                    await MainActor.run { [weak self] in
                        guard let self = self,
                              !Task.isCancelled,
                              !self.isDismissing,
                              self.danmuLoadGeneration == expectedDanmuGeneration,
                              self.danmuSettings.enabled,
                              self.danmakuView.isDanmakuEnabled
                        else { return }
                        self.danmakuView.applySettings(self.danmuSettings)
                        self.danmakuView.loadPrepared(comments: prepared)
                        self.danmakuView.setPaused(!self.isPlaying)
                        self.danmakuView.updatePlaybackTime(
                            ms: self.currentPositionMs,
                            isPlaying: self.isPlaying,
                            playbackRate: self.currentRate
                        )
                        let label = bestMatch.animeTitle.isEmpty ? "" : " · \(bestMatch.animeTitle)"
                        self.showToast("已匹配加载 \(matchedComments.count) 条弹幕\(label)")
                    }
                    return
                }

                // 2C. `GET /api/v2/search/episodes?anime=...&episode=...`
                do {
                    let candidates = try await self.danmuService.searchEpisodes(
                        title: title,
                        episodeIndex: epNum,
                        settings: effectiveSettings
                    )
                    if let best = candidates.first {
                        let comments = try await self.danmuService.fetchComments(
                            origin: best.sourceOrigin,
                            episodeId: best.episodeId,
                            settings: effectiveSettings
                        )
                        try Task.checkCancellation()
                        if !comments.isEmpty {
                            let prepared = await Self.prepareDanmuCommentsOffMain(
                                comments,
                                blockRules: effectiveSettings.blockRules
                            )
                            try Task.checkCancellation()
                            await MainActor.run { [weak self] in
                                guard let self = self,
                                      !Task.isCancelled,
                                      !self.isDismissing,
                                      self.danmuLoadGeneration == expectedDanmuGeneration,
                                      self.danmuSettings.enabled,
                                      self.danmakuView.isDanmakuEnabled
                                else { return }
                                self.danmakuView.applySettings(self.danmuSettings)
                                self.danmakuView.loadPrepared(comments: prepared)
                                self.danmakuView.setPaused(!self.isPlaying)
                                self.danmakuView.updatePlaybackTime(
                                    ms: self.currentPositionMs,
                                    isPlaying: self.isPlaying,
                                    playbackRate: self.currentRate
                                )
                                self.showToast("已加载 \(comments.count) 条弹幕")
                            }
                            return
                        }
                    }
                } catch is CancellationError {
                    return
                } catch {
                    // Fall through to FongMi multi-platform endpoint
                }

                // 2D. `huangxd-/danmu_api` FongMi multi-platform endpoint (`GET /danmaku?name=...&episode=...`)
                if let apiOrigin = dedicatedDanmuApiOrigin ?? effectiveServerOrigins.first,
                   let fongmiCandidates = try? await self.danmuService.fetchFongmiDanmakuCandidates(
                       origin: apiOrigin,
                       title: title,
                       episodeLabel: episodeLabel,
                       episodeIndex: epNum,
                       settings: effectiveSettings
                   ),
                   !fongmiCandidates.isEmpty
                {
                    await MainActor.run { [weak self] in
                        guard let self = self,
                              !Task.isCancelled,
                              !self.isDismissing,
                              self.danmuLoadGeneration == expectedDanmuGeneration
                        else { return }
                        self.cachedFongmiDanmuCandidates = fongmiCandidates
                        self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
                    }
                    for candidate in fongmiCandidates.prefix(3) {
                        if Task.isCancelled { return }
                        if let comments = try? await self.danmuService.fetchCommentsFromFongmiCandidate(
                            candidate,
                            settings: effectiveSettings
                        ), !comments.isEmpty {
                            let prepared = await Self.prepareDanmuCommentsOffMain(
                                comments,
                                blockRules: effectiveSettings.blockRules
                            )
                            if Task.isCancelled { return }
                            await MainActor.run { [weak self] in
                                guard let self = self,
                                      !Task.isCancelled,
                                      !self.isDismissing,
                                      self.danmuLoadGeneration == expectedDanmuGeneration,
                                      self.danmuSettings.enabled,
                                      self.danmakuView.isDanmakuEnabled
                                else { return }
                                self.activeFongmiCandidateUrl = candidate.commentUrl
                                self.danmakuView.applySettings(self.danmuSettings)
                                self.danmakuView.loadPrepared(comments: prepared)
                                self.danmakuView.setPaused(!self.isPlaying)
                                self.danmakuView.updatePlaybackTime(
                                    ms: self.currentPositionMs,
                                    isPlaying: self.isPlaying,
                                    playbackRate: self.currentRate
                                )
                                self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
                                self.showToast("已加载【\(candidate.platformTag)】弹幕（\(comments.count) 条）")
                            }
                            return
                        }
                    }
                }
            }

            if userInitiated && !Task.isCancelled {
                await MainActor.run { [weak self] in
                    guard let self = self,
                          !Task.isCancelled,
                          !self.isDismissing,
                          self.danmuLoadGeneration == expectedDanmuGeneration,
                          self.danmuSettings.enabled,
                          self.danmakuView.isDanmakuEnabled
                    else { return }
                    let message = !sourceCandidates.isEmpty
                        ? "源自带弹幕暂未返回内容，可尝试 AI 智能找弹幕"
                        : "未匹配到当前剧集弹幕，可尝试 AI 智能找弹幕"
                    self.showToast(message)
                }
            }
        }
    }

    private nonisolated static func prepareDanmuCommentsOffMain(
        _ rawComments: [DanmuComment],
        blockRules: [String]
    ) async -> [DanmuComment] {
        guard !rawComments.isEmpty else { return [] }
        return await Task.detached(priority: .userInitiated) {
            DanmuService.prepareCommentsForPlayback(rawComments, blockRules: blockRules)
        }.value
    }

    private func selectFongmiDanmuCandidate(_ candidate: DanmuFongmiCandidate) {
        if !danmakuView.isDanmakuEnabled {
            danmakuView.isDanmakuEnabled = true
            danmuSettings.enabled = true
            storage.saveDanmuSettings(danmuSettings)
            refreshDanmakuButtonAppearance()
        }
        showToast("正在切换【\(candidate.platformTag)】弹幕源…")
        let expectedDanmuGeneration = invalidateInFlightDanmuTasks()
        let snapshotSettings = danmuSettings
        danmuTask = Task { [weak self] in
            guard let self = self else { return }
            do {
                let comments = try await self.danmuService.fetchCommentsFromFongmiCandidate(
                    candidate,
                    settings: snapshotSettings
                )
                try Task.checkCancellation()
                let prepared = await Self.prepareDanmuCommentsOffMain(
                    comments,
                    blockRules: snapshotSettings.blockRules
                )
                try Task.checkCancellation()
                await MainActor.run { [weak self] in
                    guard let self = self,
                          !Task.isCancelled,
                          !self.isDismissing,
                          self.danmuLoadGeneration == expectedDanmuGeneration,
                          self.danmuSettings.enabled,
                          self.danmakuView.isDanmakuEnabled
                    else { return }
                    if comments.isEmpty {
                        self.showToast("【\(candidate.platformTag)】候选暂无弹幕数据")
                        return
                    }
                    self.activeFongmiCandidateUrl = candidate.commentUrl
                    self.danmakuView.applySettings(self.danmuSettings)
                    self.danmakuView.loadPrepared(comments: prepared)
                    self.danmakuView.setPaused(!self.isPlaying)
                    self.danmakuView.updatePlaybackTime(
                        ms: self.currentPositionMs,
                        isPlaying: self.isPlaying,
                        playbackRate: self.currentRate
                    )
                    self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
                    self.showToast("已切换【\(candidate.platformTag)】弹幕（\(comments.count) 条）")
                }
            } catch is CancellationError {
                return
            } catch {
                await MainActor.run { [weak self] in
                    guard let self = self,
                          !Task.isCancelled,
                          !self.isDismissing,
                          self.danmuLoadGeneration == expectedDanmuGeneration
                    else { return }
                    self.showToast("切换弹幕源失败：\(error.localizedDescription)")
                }
            }
        }
    }

    private func presentDanmuApiGatewayConfigInPlayer() {
        let vc = DanmuApiGatewayConfigViewController(store: .shared)
        vc.onConfigurationSaved = { [weak self] in
            guard let self = self else { return }
            self.danmuSettings = self.storage.danmuSettings()
            if !self.danmakuView.isDanmakuEnabled {
                self.danmakuView.isDanmakuEnabled = true
                self.danmuSettings.enabled = true
                self.storage.saveDanmuSettings(self.danmuSettings)
                self.refreshDanmakuButtonAppearance()
            }
            self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
            self.fetchDanmakuForCurrentEpisode(userInitiated: true)
        }
        let nav = UINavigationController(rootViewController: vc)
        nav.modalPresentationStyle = .formSheet
        present(nav, animated: true)
    }

    private func loadPosterArtworkForNowPlaying() {
        guard !context.video.poster.isEmpty else { return }
        posterImageToken = PosterImageLoader.shared.loadImage(
            urlString: context.video.poster,
            headers: context.site?.headers ?? [:],
            isPrivate: context.isPrivate
        ) { [weak self] image in
            guard let self = self, let img = image else { return }
            self.loadedPosterImage = img
            self.portraitAmbientGlowView.updateFromImage(img, animated: true)
            self.avEngine.updateNowPlayingMetadata(
                title: self.effectiveDisplayTitle(),
                subtitle: self.effectiveDisplaySubtitle(),
                posterImage: img,
                isLive: self.context.isLive
            )
        }
    }

    // MARK: - Modular HUD Actions & Menus (Lazy Deferred iOS 15+ / Coalesced Targeted iOS 14)

    @available(iOS 15.0, *)
    private func makeLazyDeferredMenu(
        title: String,
        image: UIImage? = nil,
        provider: @escaping () -> [UIMenuElement]
    ) -> UIMenu {
        let deferred = UIDeferredMenuElement.uncached { completion in
            completion(provider())
        }
        return UIMenu(title: title, image: image, children: [deferred])
    }

    private func bindLazyMenusOnceIfSupported(rebindVodToolbar: Bool = false) {
        if #available(iOS 15.0, *) {
            if !hasBoundStaticLazyMenus {
                hasBoundStaticLazyMenus = true
                // Top-right unified Cast menu (AirPlay 2 + DLNA)
                topCastButton.menu = makeLazyDeferredMenu(title: "投屏播放") { [weak self] in
                    self?.makeUnifiedCastMenu().children ?? []
                }
                // Req #5: Merged right-edge More menu (Download / Favorite / Cast) when camera is top-left on Duo Outer Landscape
                mergedTopRightMoreButton.menu = makeLazyDeferredMenu(
                    title: "更多快捷操作",
                    image: MarcoSymbols.image("ellipsis.circle", pointSize: 14)
                ) { [weak self] in
                    self?.makeMergedTopRightActionsMenu().children ?? []
                }
                // Row 2 strategy pill -> 4-tier manual decoder selector + Auto
                strategyBadgeButton.menu = makeLazyDeferredMenu(
                    title: "解码引擎（四档切换）",
                    image: MarcoSymbols.image("play.rectangle.fill", pointSize: 14)
                ) { [weak self] in
                    self?.makeDecoderTierMenu().children ?? []
                }
                // Live TV bottom bar controls
                liveAspectButton.menu = makeLazyDeferredMenu(
                    title: "画面比例",
                    image: MarcoSymbols.image("slider.horizontal.3", pointSize: 14)
                ) { [weak self] in
                    self?.makeAspectMenu().children ?? []
                }
                linesButton.menu = makeLazyDeferredMenu(title: "多线秒切") { [weak self] in
                    self?.makeLiveLinesMenu().children ?? []
                }
                // Right-side floating AI hub -> native Liquid Glass UIMenu (zero actionSheet)
                if !context.isLive {
                    aiFloatingButton.menu = makeLazyDeferredMenu(
                        title: "AI 观影与字幕精译",
                        image: MarcoSymbols.image("sparkles", pointSize: 14)
                    ) { [weak self] in
                        self?.makeAiFloatingMenu().children ?? []
                    }
                }
            }

            if rebindVodToolbar && !context.isLive {
                bindLazyVodToolbarMenus()
            }
        } else {
            // iOS 14 fallback: UIDeferredMenuElement.uncached is unavailable, so bind eager UIMenus
            // on initial setup / toolbar rebuild and coalesce incremental updates thereafter.
            applyLegacyEagerMenus(for: .all)
        }
    }

    @available(iOS 15.0, *)
    private func bindLazyVodToolbarMenus() {
        if let speedBtn = vodToolbarButtonsById["speed"] {
            speedBtn.menu = nil
            speedBtn.showsMenuAsPrimaryAction = false
        }
        if let vodLinesBtn = vodToolbarButtonsById["lines"] {
            vodLinesBtn.menu = makeLazyDeferredMenu(title: "切换播放线路") { [weak self] in
                self?.makeVodLinesMenu().children ?? []
            }
        }
        if let engineBtn = vodToolbarButtonsById["engine"] {
            engineBtn.menu = makeLazyDeferredMenu(
                title: "解码引擎（四档切换）",
                image: MarcoSymbols.image("play.rectangle.fill", pointSize: 14)
            ) { [weak self] in
                self?.makeDecoderTierMenu().children ?? []
            }
        }
        if let danmuSubBtn = vodToolbarButtonsById["danmu_subtitle"] {
            danmuSubBtn.menu = makeLazyDeferredMenu(title: "字幕/弹幕") { [weak self] in
                self?.makeDanmuSubtitleMenu().children ?? []
            }
        }
        if let aspectBtn = vodToolbarButtonsById["aspect"] {
            aspectBtn.menu = makeLazyDeferredMenu(
                title: "画面比例",
                image: MarcoSymbols.image("slider.horizontal.3", pointSize: 14)
            ) { [weak self] in
                self?.makeAspectMenu().children ?? []
            }
        }
        if let audioBtn = vodToolbarButtonsById["audio"] {
            audioBtn.menu = makeLazyDeferredMenu(
                title: "音轨选择",
                image: MarcoSymbols.image("speaker.wave.2.fill", pointSize: 14)
            ) { [weak self] in
                self?.makeAudioTrackMenu().children ?? []
            }
        }
        if let skipBtn = vodToolbarButtonsById["skip_intro_outro"] {
            skipBtn.menu = makeLazyDeferredMenu(
                title: "片头 / 片尾跳过",
                image: MarcoSymbols.image("forward.end.alt.fill", pointSize: 14)
            ) { [weak self] in
                self?.makeSkipMenu().children ?? []
            }
        }
        if let loudnessBtn = vodToolbarButtonsById["loudness"] {
            loudnessBtn.menu = makeLazyDeferredMenu(
                title: "影院人声增强",
                image: MarcoSymbols.image("waveform.path.ecg", pointSize: 14)
            ) { [weak self] in
                self?.makeLoudnessMenu().children ?? []
            }
        }
        if let sleepBtn = vodToolbarButtonsById["sleep_timer"] {
            sleepBtn.menu = makeLazyDeferredMenu(
                title: "睡眠定时",
                image: MarcoSymbols.image("moon.zzz.fill", pointSize: 14)
            ) { [weak self] in
                self?.makeSleepMenu().children ?? []
            }
        }
        if let moreBtn = vodToolbarButtonsById["more"] {
            moreBtn.menu = makeLazyDeferredMenu(title: "更多播放设置") { [weak self] in
                self?.makeMoreMenu().children ?? []
            }
        }
    }

    /// Lightweight, idempotent HUD pill label/symbol sync. Fast-exits per button via
    /// `CinemaHudPillButton.setContent` guard and NEVER reassigns `button.menu`.
    private func refreshHudButtonLabelsOnly() {
        liveAspectButton.setContent(title: aspectMode.displayTitle, symbolName: "slider.horizontal.3")

        if context.isLive {
            refreshLiveLinesButtonLabel()
            return
        }

        if let speedBtn = vodToolbarButtonsById["speed"] {
            speedBtn.setContent(title: Self.formatRate(currentRate), symbolName: "speedometer")
        }

        if let vodLinesBtn = vodToolbarButtonsById["lines"] {
            let lineTitle = currentLine()?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            vodLinesBtn.setContent(
                title: lineTitle.isEmpty ? "线路" : lineTitle,
                symbolName: "square.3.stack.3d"
            )
            vodLinesBtn.isHidden = false
        }

        if let engineBtn = vodToolbarButtonsById["engine"] {
            engineBtn.setContent(title: activeDecoderTier.shortLabel, symbolName: "play.rectangle.fill")
        }

        if let danmuSubBtn = vodToolbarButtonsById["danmu_subtitle"] {
            danmuSubBtn.setContent(
                title: "字幕/弹幕",
                symbolName: "captions.bubble.fill"
            )
        }
        refreshAiFloatingButtonAppearance()

        if let aspectBtn = vodToolbarButtonsById["aspect"] {
            aspectBtn.setContent(title: aspectMode.displayTitle, symbolName: "slider.horizontal.3")
        }

        if let fsBtn = vodToolbarButtonsById["fullscreen"] {
            let isPortrait = (presentationMode == .portraitCinema)
            fsBtn.setContent(
                title: isPortrait ? "横屏全屏" : "竖屏影院",
                symbolName: isPortrait ? "arrow.up.left.and.arrow.down.right" : "rectangle.portrait"
            )
        }

        if let loudnessBtn = vodToolbarButtonsById["loudness"] {
            loudnessBtn.setContent(
                title: vocalLoudness == .off ? "人声响度" : vocalLoudness.labelZh,
                symbolName: "waveform.path.ecg"
            )
        }

        if let animeBtn = vodToolbarButtonsById["anime4k"] {
            animeBtn.setContent(
                title: anime4kEnabled ? "超分 开" : "超分画质",
                symbolName: "wand.and.stars"
            )
        }

        if let sleepBtn = vodToolbarButtonsById["sleep_timer"] {
            sleepBtn.setContent(
                title: sleepTimerMode.isActive ? "定时 开" : "定时关闭",
                symbolName: "moon.zzz.fill"
            )
        }

        if let pipBtn = vodToolbarButtonsById["pip"] {
            let isPip = playbackSession.isAnyPipActive
            pipBtn.setContent(
                title: isPip ? "退出画中画" : "画中画",
                symbolName: isPip ? "pip.exit" : "pip"
            )
        }
    }

    /// iOS 14 fallback (where `UIDeferredMenuElement.uncached` is unavailable): coalesces targeted
    /// menu assignments onto the next main runloop tick so burst updates collapse into one pass.
    private func scheduleLegacyMenuUpdateIfNeeded(_ categories: LegacyMenuCategory) {
        if #available(iOS 15.0, *) {
            return
        }
        pendingLegacyMenuCategories.formUnion(categories)
        guard !legacyMenuRebuildScheduled else { return }
        legacyMenuRebuildScheduled = true
        DispatchQueue.main.async { [weak self] in
            guard let self = self, !self.isDismissing else { return }
            self.legacyMenuRebuildScheduled = false
            let batch = self.pendingLegacyMenuCategories
            self.pendingLegacyMenuCategories = []
            guard !batch.isEmpty else { return }
            self.applyLegacyEagerMenus(for: batch)
        }
    }

    private func applyLegacyEagerMenus(for categories: LegacyMenuCategory) {
        if categories.contains(.cast) || categories.contains(.more) {
            mergedTopRightMoreButton.menu = makeMergedTopRightActionsMenu()
        }
        if categories.contains(.cast) {
            topCastButton.menu = makeUnifiedCastMenu()
        }
        if categories.contains(.decoderTier) {
            strategyBadgeButton.menu = makeDecoderTierMenu()
        }
        if categories.contains(.aspect) {
            let aspectMenu = makeAspectMenu()
            liveAspectButton.menu = aspectMenu
            if !context.isLive, let aspectBtn = vodToolbarButtonsById["aspect"] {
                aspectBtn.menu = aspectMenu
            }
        }
        if context.isLive {
            if categories.contains(.lines) {
                linesButton.menu = makeLiveLinesMenu()
            }
            return
        }
        if categories.contains(.speed), let speedBtn = vodToolbarButtonsById["speed"] {
            speedBtn.menu = nil
            speedBtn.showsMenuAsPrimaryAction = false
        }
        if categories.contains(.lines), let vodLinesBtn = vodToolbarButtonsById["lines"] {
            vodLinesBtn.menu = makeVodLinesMenu()
        }
        if categories.contains(.decoderTier), let engineBtn = vodToolbarButtonsById["engine"] {
            engineBtn.menu = makeDecoderTierMenu()
        }
        if categories.contains(.danmuSubtitle), let danmuSubBtn = vodToolbarButtonsById["danmu_subtitle"] {
            danmuSubBtn.menu = makeDanmuSubtitleMenu()
        }
        if categories.contains(.audio), let audioBtn = vodToolbarButtonsById["audio"] {
            audioBtn.menu = makeAudioTrackMenu()
        }
        if categories.contains(.skip), let skipBtn = vodToolbarButtonsById["skip_intro_outro"] {
            skipBtn.menu = makeSkipMenu()
        }
        if categories.contains(.loudness), let loudnessBtn = vodToolbarButtonsById["loudness"] {
            loudnessBtn.menu = makeLoudnessMenu()
        }
        if categories.contains(.sleep), let sleepBtn = vodToolbarButtonsById["sleep_timer"] {
            sleepBtn.menu = makeSleepMenu()
        }
        if categories.contains(.more), let moreBtn = vodToolbarButtonsById["more"] {
            moreBtn.menu = makeMoreMenu()
        }
        if categories.contains(.aiFloating) {
            aiFloatingButton.menu = makeAiFloatingMenu()
        }
    }

    private func makeMergedTopRightActionsMenu() -> UIMenu {
        var elements: [UIMenuElement] = []
        if !context.isLive {
            let downloadAction = UIAction(
                title: "离线下载",
                image: MarcoSymbols.image("arrow.down.circle", pointSize: 14)
            ) { [weak self] _ in
                self?.handleTopDownloadTapped()
            }
            let isFav = storage.isFavorite(site: currentFavoriteSiteKey(), id: context.video.id)
            let favoriteAction = UIAction(
                title: isFav ? "取消收藏" : "收藏影片",
                image: MarcoSymbols.image(isFav ? "heart.fill" : "heart", pointSize: 14)
            ) { [weak self] _ in
                self?.handleTopFavoriteTapped()
            }
            elements.append(downloadAction)
            elements.append(favoriteAction)
        }
        let castMenu = makeUnifiedCastMenu()
        elements.append(
            UIMenu(
                title: "投屏播放",
                image: MarcoSymbols.image("tv.and.hifispeaker.fill", pointSize: 14),
                options: .displayInline,
                children: castMenu.children
            )
        )
        return UIMenu(title: "快捷操作", children: elements)
    }

    private func makeUnifiedCastMenu() -> UIMenu {
        let airplayAction = UIAction(
            title: "AirPlay 2 隔空播放",
            image: MarcoSymbols.image("airplayvideo", pointSize: 14)
        ) { [weak self] _ in
            guard let self = self else { return }
            MarcoHaptics.selection()
            self.avEngine.presentAirPlayPicker(from: self.view)
        }
        let dlnaAction = UIAction(
            title: "DLNA / 电视投屏",
            image: MarcoSymbols.image("tv.and.hifispeaker.fill", pointSize: 14)
        ) { [weak self] _ in
            self?.handleDlnaCastTapped()
        }
        return UIMenu(title: "投屏播放", children: [airplayAction, dlnaAction])
    }

    private func makeSpeedMenu() -> UIMenu {
        let rates: [Float] = [0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0]
        let actions = rates.map { rate in
            UIAction(
                title: Self.formatRate(rate),
                state: abs(currentRate - rate) < 0.01 ? .on : .off
            ) { [weak self] _ in
                self?.applyPlaybackRate(rate, persist: true)
            }
        }
        return UIMenu(title: "播放倍速", children: actions)
    }

    private func makeVodLinesMenu() -> UIMenu {
        guard !lines.isEmpty else {
            let emptyAction = UIAction(title: "当前仅有一条默认线路", attributes: .disabled) { _ in }
            return UIMenu(title: "播放线路", children: [emptyAction])
        }
        let actions = lines.enumerated().map { idx, line in
            UIAction(
                title: "\(line.name) (\(line.episodes.count))",
                state: idx == currentLineIndex ? .on : .off
            ) { [weak self] _ in
                self?.switchToLine(index: idx)
            }
        }
        return UIMenu(title: "切换播放线路", children: actions)
    }

    private func makeLiveLinesMenu() -> UIMenu {
        let multiLines = lines.count > 1
        let epStreams = lines.first?.episodes ?? []
        if multiLines {
            let lineActions = lines.enumerated().map { idx, line in
                UIAction(
                    title: line.name.isEmpty ? "线路 \(idx + 1)" : line.name,
                    state: idx == currentLineIndex ? .on : .off
                ) { [weak self] _ in
                    self?.switchToLine(index: idx)
                }
            }
            return UIMenu(title: "多线秒切", children: lineActions)
        } else if epStreams.count > 1 {
            let streamActions = epStreams.enumerated().map { idx, ep in
                let label = ep.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    ? "线路 \(idx + 1)"
                    : ep.name
                return UIAction(
                    title: label,
                    state: idx == currentEpisodeIndex ? .on : .off
                ) { [weak self] _ in
                    guard let self = self, idx != self.currentEpisodeIndex else { return }
                    self.showToast("多线秒切：\(label)")
                    self.switchToEpisode(index: idx, startPositionMs: 0)
                }
            }
            return UIMenu(title: "多线秒切", children: streamActions)
        } else {
            let emptyAction = UIAction(title: "当前仅有一条线路", attributes: .disabled) { _ in }
            return UIMenu(title: "多线秒切", children: [emptyAction])
        }
    }

    private func refreshLiveLinesButtonLabel() {
        let multiLines = lines.count > 1
        let epStreams = lines.first?.episodes ?? []
        if multiLines {
            linesButton.isHidden = false
            linesButton.setContent(
                title: "线路 \(currentLineIndex + 1)/\(lines.count)",
                symbolName: "square.3.stack.3d"
            )
        } else if epStreams.count > 1 {
            linesButton.isHidden = false
            linesButton.setContent(
                title: "线路 \(currentEpisodeIndex + 1)/\(epStreams.count)",
                symbolName: "square.3.stack.3d"
            )
        } else {
            linesButton.isHidden = true
        }
    }

    private func makeDecoderTierMenu() -> UIMenu {
        let preferredTier = storage.preferences().preferredDecoderTier
        var actions: [UIMenuElement] = [
            UIAction(
                title: "智能自动匹配（当前：\(activeDecoderTier.shortLabel)）",
                image: MarcoSymbols.image("play.rectangle.fill", pointSize: 14),
                state: preferredTier == nil ? .on : .off
            ) { [weak self] _ in
                self?.applyManualDecoderTier(nil)
            },
        ]

        let tierSpecs: [(tier: IosDecoderTier, symbol: String)] = [
            (.avPlayerHardware, "tv"),
            (.avPlayerProxyWash, "arrow.clockwise"),
            (.mpvMetalHardware, "cpu"),
            (.mpvMultiCoreSoftware, "cpu"),
        ]
        for item in tierSpecs {
            let isSelected = (preferredTier == item.tier)
            actions.append(
                UIAction(
                    title: item.tier.title,
                    image: MarcoSymbols.image(item.symbol, pointSize: 14),
                    state: isSelected ? .on : .off
                ) { [weak self] _ in
                    self?.applyManualDecoderTier(item.tier)
                }
            )
        }
        return UIMenu(
            title: "解码引擎（四档切换）",
            image: MarcoSymbols.image("play.rectangle.fill", pointSize: 14),
            children: actions
        )
    }

    private func makeAudioTrackMenu() -> UIMenu {
        if audioTracks.isEmpty {
            let defaultAction = UIAction(title: "默认音轨", state: .on) { _ in }
            return UIMenu(
                title: "音轨选择",
                image: MarcoSymbols.image("speaker.wave.2.fill", pointSize: 14),
                children: [defaultAction]
            )
        }
        let actions = audioTracks.map { track in
            UIAction(title: track.displayLabel, state: track.isSelected ? .on : .off) { [weak self] _ in
                self?.selectAudioTrack(track.id)
            }
        }
        return UIMenu(
            title: "音轨选择",
            image: MarcoSymbols.image("speaker.wave.2.fill", pointSize: 14),
            children: actions
        )
    }

    private func makeSubtitleTrackMenu() -> UIMenu {
        let mergedExternal = resolvedExternalSubtitlesForCurrentEpisode()
        if mergedExternal != availableExternalSubtitles {
            availableExternalSubtitles = mergedExternal
        }

        let managedTempPaths: Set<String> = {
            var paths = Set(localUtf8FileUrlByKey.values.map { $0.standardizedFileURL.path })
            if let aiUrl = activeAiRefinedSrtTempUrl {
                paths.insert(aiUrl.standardizedFileURL.path)
            }
            return paths
        }()

        // The mini player can already have mounted the preferred external URL.
        // Keep one menu entry for it and route manual picks through the cue loader.
        let externalKeys = Set(mergedExternal.map { Self.externalSubtitleKey(for: $0) })
        let mountedSelection = subtitleTracks.first {
            $0.isExternal && $0.isSelected && externalKeys.contains($0.externalFilename)
        }?.externalFilename
        let selectedExternalKey = activeExternalSubtitleKey ?? mountedSelection
        let visibleEmbeddedTracks = subtitleTracks.filter { track in
            guard track.isExternal, !track.externalFilename.isEmpty else { return true }
            let normPath: String
            if track.externalFilename.lowercased().hasPrefix("file://"),
               let fileUrl = URL(string: track.externalFilename)
            {
                normPath = fileUrl.standardizedFileURL.path
            } else if track.externalFilename.hasPrefix("/") {
                normPath = URL(fileURLWithPath: track.externalFilename).standardizedFileURL.path
            } else {
                normPath = track.externalFilename
            }
            return !managedTempPaths.contains(normPath) && !externalKeys.contains(track.externalFilename)
        }

        let requestedTrack = playbackSession.matchingSubtitle(in: visibleEmbeddedTracks)
        let hasActiveEmbedded = activeExternalSubtitleKey == nil
            && (requestedTrack != nil || visibleEmbeddedTracks.contains(where: { $0.isSelected }))
        let hasActiveExternal = selectedExternalKey != nil
        let isOffState = pendingExternalKey == nil && !pendingEmbeddedRestore && (
            !isSubtitleVisible || (!hasActiveEmbedded && !hasActiveExternal && !isUsingAiRefinedSubtitle
                && originalSubtitleCues.isEmpty && aiRefinedSubtitleCues.isEmpty)
        )

        var subActions: [UIMenuElement] = [
            UIAction(
                title: "关闭字幕",
                state: isOffState ? .on : .off
            ) { [weak self] _ in
                self?.selectSubtitleTrack(nil)
            },
        ]

        for track in visibleEmbeddedTracks {
            let isSelected = isSubtitleVisible
                && activeExternalSubtitleKey == nil
                && !isUsingAiRefinedSubtitle
                && (requestedTrack.map { $0.id == track.id } ?? track.isSelected)
            subActions.append(
                UIAction(title: track.displayLabel, state: isSelected ? .on : .off) { [weak self] _ in
                    self?.isUsingAiRefinedSubtitle = false
                    self?.isAiSubtitleOverwritingIncomplete = false
                    self?.selectSubtitleTrack(track.id)
                }
            )
        }

        for (idx, extTrack) in mergedExternal.enumerated() {
            let key = Self.externalSubtitleKey(for: extTrack)
            let label = Self.externalSubtitleDisplayTitle(for: extTrack, index: idx)
            let isSelected = isSubtitleVisible
                && !isUsingAiRefinedSubtitle
                && selectedExternalKey == key
            subActions.append(
                UIAction(
                    title: pendingExternalKey == key ? "加载中 · \(label)" : "外挂 · \(label)",
                    state: isSelected ? .on : .off
                ) { [weak self] _ in
                    self?.selectExternalSubtitleTrack(extTrack, displayIndex: idx, showBannerToast: true)
                }
            )
        }

        if !context.isLive {
            subActions.append(
                UIAction(
                    title: "在线搜索字幕…",
                    image: MarcoSymbols.image("magnifyingglass.circle", pointSize: 14)
                ) { [weak self] _ in
                    self?.presentOnlineSubtitleSearchSheet()
                }
            )
            subActions.append(
                UIAction(
                    title: "导入本地字幕…",
                    image: MarcoSymbols.image("doc.badge.plus", pointSize: 14)
                ) { [weak self] _ in
                    self?.presentLocalSubtitleDocumentPicker()
                }
            )
        }

        subActions.append(
            UIAction(
                title: "字幕大小与位置…",
                image: MarcoSymbols.image("textformat.size", pointSize: 14)
            ) { [weak self] _ in
                self?.presentSubtitleAdjustPanel()
            }
        )

        return UIMenu(title: "字幕轨", options: .displayInline, children: subActions)
    }

    private func makeAiSubtitleRefinementMenu() -> UIMenu {
        let replaceTitle = isRefiningSubtitles && !isAiSubtitleOverwritingIncomplete
            ? "实时 AI 双语精译中…"
            : "实时 AI 双语精译（边播边译）"
        let replaceAction = UIAction(
            title: replaceTitle,
            image: MarcoSymbols.image("wand.and.stars", pointSize: 14),
            state: (isUsingAiRefinedSubtitle && !isAiSubtitleOverwritingIncomplete) ? .on : .off
        ) { [weak self] _ in
            self?.triggerAiSubtitleRefinement(mode: .replaceMatched)
        }

        let overwriteSuffix: String = {
            if let report = activeSubtitleReport, report.isIncomplete {
                return "（检测到残缺）"
            }
            return ""
        }()
        let overwriteTitle = isRefiningSubtitles && isAiSubtitleOverwritingIncomplete
            ? "正在覆盖残缺字幕…"
            : "AI 精译覆盖残缺/机翻字幕\(overwriteSuffix)"
        let overwriteAction = UIAction(
            title: overwriteTitle,
            image: MarcoSymbols.image("doc.text.magnifyingglass", pointSize: 14),
            state: (isUsingAiRefinedSubtitle && isAiSubtitleOverwritingIncomplete) ? .on : .off
        ) { [weak self] _ in
            self?.triggerAiSubtitleRefinement(mode: .overwriteIncomplete)
        }

        let floatingStreamAction = UIAction(
            title: "悬浮双语台词流与梗解析…",
            image: MarcoSymbols.image("macwindow.on.rectangle", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openFloatingAiWindow(.liveTranslate, false))
        }

        let restoreAction = UIAction(
            title: "恢复原始匹配字幕",
            image: MarcoSymbols.image("arrow.uturn.backward", pointSize: 14),
            state: !isUsingAiRefinedSubtitle ? .on : .off
        ) { [weak self] _ in
            self?.restoreOriginalMatchedSubtitle()
        }

        let huntAction = UIAction(
            title: "无内置字幕？AI 搜挂在线字幕并精译",
            image: MarcoSymbols.image("text.magnifyingglass", pointSize: 14)
        ) { [weak self] _ in
            self?.triggerAiSmartSubtitleHunt()
        }

        let styleActions = AiSubtitleDisplayStyle.allCases.map { style in
            UIAction(
                title: style.title,
                state: aiSubtitleDisplayStyle == style ? .on : .off
            ) { [weak self] _ in
                self?.applyAiSubtitleDisplayStyle(style)
            }
        }
        let styleMenu = UIMenu(title: "精译显示样式", options: .displayInline, children: styleActions)

        return UIMenu(
            title: "AI 实时精译字幕",
            image: MarcoSymbols.image("wand.and.stars", pointSize: 14),
            children: [replaceAction, overwriteAction, floatingStreamAction, restoreAction, huntAction, styleMenu]
        )
    }

    private func makeDanmuSubtitleMenu() -> UIMenu {
        let subtitleSection = makeSubtitleTrackMenu()
        let danmuOn = danmakuView.isDanmakuEnabled
        let hasSourceDanmaku = !context.isLive && !context.demoPreviewMode && !collectSourceDanmakuCandidates().isEmpty
        let hasDanmuApi = DanmuService.resolvedDanmuApiOrigin(from: storage.danmuSettings()) != nil
        let toggleTitle: String = {
            if danmuOn { return "关闭弹幕" }
            if hasSourceDanmaku { return "开启弹幕（源自带）" }
            if hasDanmuApi { return "开启弹幕（聚合网关）" }
            return "开启弹幕"
        }()
        let toggleAction = UIAction(
            title: toggleTitle,
            image: MarcoSymbols.image("captions.bubble.fill", pointSize: 14),
            state: danmuOn ? .on : .off
        ) { [weak self] _ in
            self?.handleDanmakuToggleTapped()
        }
        var danmuChildren: [UIMenuElement] = [toggleAction]
        if !context.isLive && !context.demoPreviewMode {
            if hasSourceDanmaku || hasDanmuApi {
                let reloadAction = UIAction(
                    title: hasSourceDanmaku ? "重新匹配并加载弹幕" : "从聚合网关重新匹配弹幕",
                    image: MarcoSymbols.image("arrow.clockwise", pointSize: 14)
                ) { [weak self] _ in
                    guard let self = self else { return }
                    if !self.danmakuView.isDanmakuEnabled {
                        self.danmakuView.isDanmakuEnabled = true
                        self.danmuSettings.enabled = true
                        self.storage.saveDanmuSettings(self.danmuSettings)
                        self.refreshDanmakuButtonAppearance()
                        self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
                    }
                    self.showToast("正在匹配并拉取弹幕…")
                    self.fetchDanmakuForCurrentEpisode(userInitiated: true)
                }
                danmuChildren.append(reloadAction)
            }
            if !cachedFongmiDanmuCandidates.isEmpty {
                let platformActions = cachedFongmiDanmuCandidates.prefix(16).map { cand in
                    UIAction(
                        title: cand.name,
                        image: MarcoSymbols.image("network", pointSize: 13),
                        state: activeFongmiCandidateUrl == cand.commentUrl ? .on : .off
                    ) { [weak self] _ in
                        self?.selectFongmiDanmuCandidate(cand)
                    }
                }
                let platformMenu = UIMenu(
                    title: "切换多平台弹幕源（\(cachedFongmiDanmuCandidates.count)）",
                    image: MarcoSymbols.image("network", pointSize: 14),
                    children: platformActions
                )
                danmuChildren.append(platformMenu)
            }
            let aiDanmuAction = UIAction(
                title: "AI 智能找弹幕并挂载",
                image: MarcoSymbols.image("sparkles", pointSize: 14)
            ) { [weak self] _ in
                self?.triggerAiSmartDanmuHunt()
            }
            danmuChildren.append(aiDanmuAction)
        }
        let gatewayAction = UIAction(
            title: hasDanmuApi ? "danmu_api 聚合网关（已接入）…" : "接入 danmu_api 聚合弹幕网关…",
            image: MarcoSymbols.image("network", pointSize: 14)
        ) { [weak self] _ in
            self?.presentDanmuApiGatewayConfigInPlayer()
        }
        danmuChildren.append(gatewayAction)
        let settingsAction = UIAction(
            title: "弹幕显示设置",
            image: MarcoSymbols.image("slider.horizontal.3", pointSize: 14)
        ) { [weak self] _ in
            self?.handleDanmakuSettingsTapped()
        }
        danmuChildren.append(settingsAction)
        let danmuSection = UIMenu(title: "弹幕", options: .displayInline, children: danmuChildren)
        if context.isLive {
            return UIMenu(title: "字幕/弹幕", children: [subtitleSection, danmuSection])
        }
        let aiSubSection = makeAiSubtitleRefinementMenu()
        return UIMenu(title: "字幕/弹幕", children: [subtitleSection, danmuSection, aiSubSection])
    }

    private func makeAspectMenu() -> UIMenu {
        let aspectActions = MarcoVideoAspectMode.allCases.map { mode in
            UIAction(
                title: mode.displayTitle,
                image: MarcoSymbols.image(mode.symbolName, pointSize: 14),
                state: aspectMode == mode ? .on : .off
            ) { [weak self] _ in
                self?.applyAspectMode(mode)
            }
        }
        return UIMenu(
            title: "画面比例",
            image: MarcoSymbols.image("slider.horizontal.3", pointSize: 14),
            children: aspectActions
        )
    }

    private func makeLoudnessMenu() -> UIMenu {
        let actions = VocalLoudnessPreset.allCases.map { preset in
            UIAction(title: preset.labelZh, state: vocalLoudness == preset ? .on : .off) { [weak self] _ in
                self?.applyVocalLoudness(preset)
            }
        }
        return UIMenu(
            title: "影院人声增强",
            image: MarcoSymbols.image("waveform.path.ecg", pointSize: 14),
            children: actions
        )
    }

    private func makeHdrMenu() -> UIMenu {
        let modeActions = IosHdrToneMappingMode.allCases.map { mode in
            UIAction(title: mode.labelZh, state: hdrToneMapping == mode ? .on : .off) { [weak self] _ in
                self?.applyHdrToneMapping(mode)
            }
        }
        let modeGroup = UIMenu(title: "", options: .displayInline, children: modeActions)
        let edrToggle = UIAction(
            title: "HDR10 原生 EDR 输出（实验）",
            image: MarcoSymbols.image("sun.max.fill", pointSize: 14),
            state: experimentalHdr10NativeEdr ? .on : .off
        ) { [weak self] _ in
            self?.toggleExperimentalHdr10NativeEdr()
        }
        return UIMenu(
            title: "HDR 色调映射",
            image: MarcoSymbols.image("tv", pointSize: 14),
            children: [modeGroup, edrToggle]
        )
    }

    private func makeSleepMenu() -> UIMenu {
        let actions: [UIAction] = [
            UIAction(title: "关闭", state: sleepTimerMode == .off ? .on : .off) { [weak self] _ in
                self?.configureSleepTimer(.off)
            },
            UIAction(title: "15 分钟后") { [weak self] _ in
                self?.configureSleepTimer(.countdown(remainingSeconds: 15 * 60))
            },
            UIAction(title: "30 分钟后") { [weak self] _ in
                self?.configureSleepTimer(.countdown(remainingSeconds: 30 * 60))
            },
            UIAction(title: "60 分钟后") { [weak self] _ in
                self?.configureSleepTimer(.countdown(remainingSeconds: 60 * 60))
            },
            UIAction(title: "播完本集", state: sleepTimerMode == .endOfEpisode ? .on : .off) { [weak self] _ in
                self?.configureSleepTimer(.endOfEpisode)
            },
        ]
        return UIMenu(
            title: "睡眠定时",
            image: MarcoSymbols.image("moon.zzz.fill", pointSize: 14),
            children: actions
        )
    }

    private func makeSkipMenu() -> UIMenu {
        let skip = effectiveSkipSeconds()
        let actions: [UIAction] = [
            UIAction(title: "将当前位置设为片头（当前 \(skip.intro)s）") { [weak self] _ in
                guard let self = self else { return }
                let sec = min(600, max(0, Int(self.currentPositionMs / 1000)))
                self.saveSkipRecord(intro: sec, outro: nil)
                self.showToast("已设置跳过片头：\(sec) 秒" + (self.context.isPrivate ? "（仅本次内存生效）" : ""))
                self.refreshHudButtonLabelsOnly()
                self.scheduleLegacyMenuUpdateIfNeeded([.skip, .more])
            },
            UIAction(title: "将剩余时长设为片尾（当前 \(skip.outro)s）") { [weak self] _ in
                guard let self = self else { return }
                let rem = self.currentDurationMs > self.currentPositionMs
                    ? Int((self.currentDurationMs - self.currentPositionMs) / 1000)
                    : 0
                let sec = min(600, max(0, rem))
                self.saveSkipRecord(intro: nil, outro: sec)
                self.showToast("已设置跳过片尾：\(sec) 秒" + (self.context.isPrivate ? "（仅本次内存生效）" : ""))
                self.refreshHudButtonLabelsOnly()
                self.scheduleLegacyMenuUpdateIfNeeded([.skip, .more])
            },
            UIAction(title: "清除本片跳过设置", attributes: .destructive) { [weak self] _ in
                self?.clearSkipRecord()
                self?.showToast("已清除本片跳过设置")
                self?.refreshHudButtonLabelsOnly()
                self?.scheduleLegacyMenuUpdateIfNeeded([.skip, .more])
            },
        ]
        return UIMenu(
            title: "片头 / 片尾跳过",
            image: MarcoSymbols.image("forward.end.alt.fill", pointSize: 14),
            children: actions
        )
    }

    private enum DoubleTapZoneSlot {
        case left
        case center
        case right

        var menuTitle: String {
            switch self {
            case .left: return "左区双击 (<33%)"
            case .center: return "中区双击 (33%–67%)"
            case .right: return "右区双击 (>67%)"
            }
        }

        var symbolName: String {
            switch self {
            case .left: return "chevron.left.circle"
            case .center: return "largecircle.fill.circle"
            case .right: return "chevron.right.circle"
            }
        }
    }

    private func makeDoubleTapZoneSubmenu(
        for zone: DoubleTapZoneSlot,
        activeAction: DoubleTapZoneAction
    ) -> UIMenu {
        let actions: [UIAction] = DoubleTapZoneAction.allCases.map { action in
            UIAction(
                title: action.title,
                image: MarcoSymbols.image(action.symbolName, pointSize: 14),
                state: action == activeAction ? .on : .off
            ) { [weak self] _ in
                self?.applyDoubleTapZoneAction(action, for: zone)
            }
        }
        return UIMenu(
            title: zone.menuTitle,
            image: MarcoSymbols.image(zone.symbolName, pointSize: 14),
            children: actions
        )
    }

    private func makeDoubleTapZoneMenu() -> UIMenu {
        let prefs = storage.preferences()
        let leftMenu = makeDoubleTapZoneSubmenu(for: .left, activeAction: prefs.doubleTapLeftAction)
        let centerMenu = makeDoubleTapZoneSubmenu(for: .center, activeAction: prefs.doubleTapCenterAction)
        let rightMenu = makeDoubleTapZoneSubmenu(for: .right, activeAction: prefs.doubleTapRightAction)
        return UIMenu(
            title: "双击手势区域自定义",
            image: MarcoSymbols.image("hand.tap", pointSize: 14),
            children: [leftMenu, centerMenu, rightMenu]
        )
    }

    private func applyDoubleTapZoneAction(_ action: DoubleTapZoneAction, for zone: DoubleTapZoneSlot) {
        MarcoHaptics.selection()
        storage.updatePreferences { prefs in
            switch zone {
            case .left:
                prefs.doubleTapLeftAction = action
            case .center:
                prefs.doubleTapCenterAction = action
            case .right:
                prefs.doubleTapRightAction = action
            }
        }
        NotificationCenter.default.post(name: .marcoStateDidChange, object: AppStateStore.shared)
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.more])
        showToast("\(zone.menuTitle)：\(action.title)")
    }

    private func makeMoreMenu() -> UIMenu {
        let customizeAction = UIAction(
            title: "自定义播放器工具栏",
            image: MarcoSymbols.image("slider.horizontal.3", pointSize: 14)
        ) { [weak self] _ in
            self?.handleOpenToolbarCustomizerTapped()
        }

        let isPipActiveNow = playbackSession.isAnyPipActive
        let pipAction = UIAction(
            title: isPipActiveNow ? "退出画中画" : "画中画小窗",
            image: MarcoSymbols.image(isPipActiveNow ? "pip.exit" : "pip", pointSize: 14)
        ) { [weak self] _ in
            self?.handlePipTapped()
        }

        let anime4kAction = UIAction(
            title: anime4kEnabled ? "关闭 Anime4K 超分" : "开启 Anime4K 轻量超分",
            image: MarcoSymbols.image("wand.and.stars", pointSize: 14),
            state: anime4kEnabled ? .on : .off
        ) { [weak self] _ in
            self?.toggleAnime4k()
        }

        let danmakuSettingsAction = UIAction(
            title: "弹幕显示设置",
            image: MarcoSymbols.image("captions.bubble.fill", pointSize: 14)
        ) { [weak self] _ in
            self?.handleDanmakuSettingsTapped()
        }

        let alwaysClockAction = UIAction(
            title: alwaysShowClock ? "隐藏常驻时间与进度" : "显示常驻时间与进度",
            image: MarcoSymbols.image("clock", pointSize: 14),
            state: alwaysShowClock ? .on : .off
        ) { [weak self] _ in
            self?.toggleAlwaysShowClock()
        }

        var children: [UIMenuElement] = [
            customizeAction,
            makeDoubleTapZoneMenu(),
            pipAction,
            makeDecoderTierMenu(),
            makeAudioTrackMenu(),
            makeAspectMenu(),
            anime4kAction,
            makeLoudnessMenu(),
            makeHdrMenu(),
            makeSleepMenu(),
            alwaysClockAction,
            danmakuSettingsAction,
        ]
        if !context.isLive {
            children.append(makePlayerClearLogoMenu())
            children.append(makeSkipMenu())
        }
        return UIMenu(title: "更多播放设置", children: children)
    }

    // MARK: - Player Transparent ClearLogo Title Overlay (V26 Deliverable #5)

    private func makePlayerClearLogoMenu() -> UIMenu {
        let modeActions = PlayerClearLogoVisibilityMode.allCases.map { mode in
            UIAction(
                title: mode.labelZh,
                image: MarcoSymbols.image(mode.symbolName, pointSize: 13),
                state: playerClearLogoVisibilityMode == mode ? .on : .off
            ) { [weak self] _ in
                self?.applyPlayerClearLogoVisibilityMode(mode)
            }
        }
        let modeGroup = UIMenu(title: "显示模式", options: .displayInline, children: modeActions)

        let posActions = PlayerClearLogoPosition.allCases.map { pos in
            UIAction(
                title: pos.labelZh,
                image: MarcoSymbols.image(pos.symbolName, pointSize: 13),
                state: playerClearLogoPosition == pos ? .on : .off
            ) { [weak self] _ in
                self?.applyPlayerClearLogoPosition(pos)
            }
        }
        let posGroup = UIMenu(title: "停靠位置", options: .displayInline, children: posActions)

        let pct = Int((playerClearLogoScale * 100.0).rounded())
        let tuneAction = UIAction(
            title: "调整大小与位置…（\(pct)%）",
            image: MarcoSymbols.image("slider.horizontal.3", pointSize: 13)
        ) { [weak self] _ in
            self?.presentClearLogoAdjustPanel()
        }
        var tuneChildren: [UIMenuElement] = [tuneAction]
        let hasCustomTuning = abs(playerClearLogoScale - 1.0) > 0.005
            || abs(playerClearLogoOffsetX) > 0.5
            || abs(playerClearLogoOffsetY) > 0.5
        if hasCustomTuning {
            tuneChildren.append(
                UIAction(
                    title: "恢复默认大小与位置",
                    image: MarcoSymbols.image("arrow.counterclockwise", pointSize: 13)
                ) { [weak self] _ in
                    self?.resetPlayerClearLogoTuning(showToastNotice: true)
                }
            )
        }
        let tuneGroup = UIMenu(title: "微调", options: .displayInline, children: tuneChildren)

        return UIMenu(
            title: "剧名透明艺术字",
            image: MarcoSymbols.image("textformat.abc", pointSize: 14),
            children: [modeGroup, posGroup, tuneGroup]
        )
    }

    private func buildClearLogoAdjustPanel() {
        clearLogoAdjustPanel.translatesAutoresizingMaskIntoConstraints = false
        clearLogoAdjustPanel.accessibilityIdentifier = "marco.player.clear_logo_adjust_panel"
        clearLogoAdjustPanel.overrideUserInterfaceStyle = .dark
        clearLogoAdjustPanel.isHidden = true
        clearLogoAdjustPanel.alpha = 0.0
        view.addSubview(clearLogoAdjustPanel)

        let headerLabel = UILabel()
        headerLabel.text = "剧名艺术字大小与位置"
        headerLabel.font = UIFont.systemFont(ofSize: 14.5, weight: .bold)
        headerLabel.textColor = .white

        let resetBtn = UIButton(type: .system)
        resetBtn.setTitle("恢复默认", for: .normal)
        resetBtn.titleLabel?.font = UIFont.systemFont(ofSize: 12.5, weight: .semibold)
        resetBtn.setTitleColor(UIColor.white.withAlphaComponent(0.86), for: .normal)
        resetBtn.addTarget(self, action: #selector(handleClearLogoAdjustResetTapped), for: .touchUpInside)

        let doneBtn = UIButton(type: .system)
        doneBtn.setTitle("完成", for: .normal)
        doneBtn.titleLabel?.font = UIFont.systemFont(ofSize: 13, weight: .bold)
        doneBtn.setTitleColor(MarcoColors.accentTint, for: .normal)
        doneBtn.addTarget(self, action: #selector(handleClearLogoAdjustDoneTapped), for: .touchUpInside)

        let headerStack = UIStackView(arrangedSubviews: [headerLabel, UIView(), resetBtn, doneBtn])
        headerStack.axis = .horizontal
        headerStack.alignment = .center
        headerStack.spacing = 12

        func makeTuningRow(
            title: String,
            valueLabel: UILabel,
            slider: UISlider,
            minVal: Float,
            maxVal: Float,
            accessibilityId: String,
            stepMinusSelector: Selector?,
            stepPlusSelector: Selector?
        ) -> UIStackView {
            let nameLabel = UILabel()
            nameLabel.text = title
            nameLabel.font = UIFont.systemFont(ofSize: 12.5, weight: .semibold)
            nameLabel.textColor = UIColor.white.withAlphaComponent(0.88)

            valueLabel.font = MarcoTypography.monospacedDigits(size: 12, weight: .semibold)
            valueLabel.textColor = UIColor.white.withAlphaComponent(0.75)
            valueLabel.textAlignment = .right

            let top = UIStackView(arrangedSubviews: [nameLabel, UIView(), valueLabel])
            top.axis = .horizontal
            top.alignment = .center

            slider.minimumValue = minVal
            slider.maximumValue = maxVal
            slider.minimumTrackTintColor = MarcoColors.accentTint
            slider.maximumTrackTintColor = UIColor.white.withAlphaComponent(0.24)
            slider.accessibilityIdentifier = accessibilityId
            slider.addTarget(self, action: #selector(handleClearLogoAdjustSliderChanged), for: .valueChanged)
            slider.addTarget(self, action: #selector(handleClearLogoAdjustSliderFinished), for: [.touchUpInside, .touchUpOutside, .touchCancel])

            let controlRow = UIStackView()
            controlRow.axis = .horizontal
            controlRow.alignment = .center
            controlRow.spacing = 8

            if let minusSel = stepMinusSelector, let plusSel = stepPlusSelector {
                let minusBtn = UIButton(type: .system)
                minusBtn.setImage(MarcoSymbols.image("minus.circle.fill", pointSize: 18), for: .normal)
                minusBtn.tintColor = UIColor.white.withAlphaComponent(0.85)
                minusBtn.addTarget(self, action: minusSel, for: .touchUpInside)

                let plusBtn = UIButton(type: .system)
                plusBtn.setImage(MarcoSymbols.image("plus.circle.fill", pointSize: 18), for: .normal)
                plusBtn.tintColor = UIColor.white.withAlphaComponent(0.85)
                plusBtn.addTarget(self, action: plusSel, for: .touchUpInside)

                controlRow.addArrangedSubview(minusBtn)
                controlRow.addArrangedSubview(slider)
                controlRow.addArrangedSubview(plusBtn)
            } else {
                controlRow.addArrangedSubview(slider)
            }

            let row = UIStackView(arrangedSubviews: [top, controlRow])
            row.axis = .vertical
            row.spacing = 4
            return row
        }

        let scaleRow = makeTuningRow(
            title: "显示大小",
            valueLabel: clearLogoScaleValueLabel,
            slider: clearLogoScaleSlider,
            minVal: Float(PlaybackPreferences.playerClearLogoMinScale),
            maxVal: Float(PlaybackPreferences.playerClearLogoMaxScale),
            accessibilityId: "marco.player.clear_logo_scale_slider",
            stepMinusSelector: nil,
            stepPlusSelector: nil
        )
        let offsetXRow = makeTuningRow(
            title: "左右微调 X",
            valueLabel: clearLogoOffsetXValueLabel,
            slider: clearLogoOffsetXSlider,
            minVal: Float(-PlaybackPreferences.playerClearLogoMaxOffsetPt),
            maxVal: Float(PlaybackPreferences.playerClearLogoMaxOffsetPt),
            accessibilityId: "marco.player.clear_logo_offset_x_slider",
            stepMinusSelector: #selector(handleClearLogoStepXMinus),
            stepPlusSelector: #selector(handleClearLogoStepXPlus)
        )
        let offsetYRow = makeTuningRow(
            title: "上下微调 Y",
            valueLabel: clearLogoOffsetYValueLabel,
            slider: clearLogoOffsetYSlider,
            minVal: Float(-PlaybackPreferences.playerClearLogoMaxOffsetPt),
            maxVal: Float(PlaybackPreferences.playerClearLogoMaxOffsetPt),
            accessibilityId: "marco.player.clear_logo_offset_y_slider",
            stepMinusSelector: #selector(handleClearLogoStepYMinus),
            stepPlusSelector: #selector(handleClearLogoStepYPlus)
        )

        let panelStack = UIStackView(arrangedSubviews: [headerStack, scaleRow, offsetXRow, offsetYRow])
        panelStack.translatesAutoresizingMaskIntoConstraints = false
        panelStack.axis = .vertical
        panelStack.spacing = 10
        clearLogoAdjustPanel.contentView.addSubview(panelStack)

        let preferredWidth = clearLogoAdjustPanel.widthAnchor.constraint(equalToConstant: 324)
        preferredWidth.priority = .defaultHigh

        NSLayoutConstraint.activate([
            panelStack.topAnchor.constraint(equalTo: clearLogoAdjustPanel.contentView.topAnchor, constant: 14),
            panelStack.bottomAnchor.constraint(equalTo: clearLogoAdjustPanel.contentView.bottomAnchor, constant: -14),
            panelStack.leadingAnchor.constraint(equalTo: clearLogoAdjustPanel.contentView.leadingAnchor, constant: 16),
            panelStack.trailingAnchor.constraint(equalTo: clearLogoAdjustPanel.contentView.trailingAnchor, constant: -16),

            preferredWidth,
            clearLogoAdjustPanel.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            clearLogoAdjustPanel.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16),
            clearLogoAdjustPanel.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
            clearLogoAdjustPanel.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -16),
        ])
        syncClearLogoAdjustPanelControls()
    }

    private func syncClearLogoAdjustPanelControls() {
        clearLogoScaleSlider.value = Float(playerClearLogoScale)
        clearLogoOffsetXSlider.value = Float(playerClearLogoOffsetX)
        clearLogoOffsetYSlider.value = Float(playerClearLogoOffsetY)
        let pct = Int((playerClearLogoScale * 100.0).rounded())
        let ox = Int(playerClearLogoOffsetX.rounded())
        let oy = Int(playerClearLogoOffsetY.rounded())
        clearLogoScaleValueLabel.text = "\(pct)%"
        clearLogoOffsetXValueLabel.text = ox > 0 ? "+\(ox) pt" : "\(ox) pt"
        clearLogoOffsetYValueLabel.text = oy > 0 ? "+\(oy) pt" : "\(oy) pt"
    }

    private func presentClearLogoAdjustPanel() {
        guard !isDismissing, !isReturningToMiniPortrait, !context.isLive else { return }
        dismissSubtitleAdjustPanel(animated: false)
        dismissSpeedAdjustPanel(animated: false)
        if playerClearLogoVisibilityMode == .hidden {
            playerClearLogoVisibilityMode = .alwaysVisible
            storage.updatePreferences { $0.playerClearLogoVisibilityMode = .alwaysVisible }
            NotificationCenter.default.post(name: .marcoStateDidChange, object: nil)
        }
        if resolvedPlayerClearLogoImage == nil {
            loadPlayerClearLogoIfNeeded()
        }
        inlineAdjustPanelGeneration += 1
        isClearLogoAdjustPanelVisible = true
        isClearLogoTemporarilyFadedOut = false
        clearLogoAutoFadeWorkItem?.cancel()
        cancelHudAutoHide()
        syncClearLogoAdjustPanelControls()
        clearLogoAdjustPanel.isHidden = false
        view.bringSubviewToFront(clearLogoAdjustPanel)
        updatePlayerClearLogoPresentation(animated: false)
        UIView.animate(withDuration: 0.22, delay: 0, options: [.allowUserInteraction, .beginFromCurrentState]) {
            self.applyHudVisibilityStateForCurrentPosture()
            self.clearLogoAdjustPanel.alpha = 1.0
        }
    }

    private func dismissClearLogoAdjustPanel(animated: Bool) {
        guard isClearLogoAdjustPanelVisible || !clearLogoAdjustPanel.isHidden else { return }
        inlineAdjustPanelGeneration += 1
        let generation = inlineAdjustPanelGeneration
        isClearLogoAdjustPanelVisible = false
        persistClearLogoTuningPreferences()
        let finish = { [weak self] in
            guard let self = self else { return }
            guard !self.isClearLogoAdjustPanelVisible else { return }
            self.clearLogoAdjustPanel.alpha = 0.0
            self.clearLogoAdjustPanel.isHidden = true
            self.applyHudVisibilityStateForCurrentPosture()
            self.updatePlayerClearLogoPresentation(animated: true)
            if self.isHudVisible {
                self.scheduleHudAutoHide()
            }
        }
        if animated && !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(
                withDuration: 0.20,
                delay: 0,
                options: [.allowUserInteraction, .beginFromCurrentState],
                animations: {
                    self.clearLogoAdjustPanel.alpha = 0.0
                    self.applyHudVisibilityStateForCurrentPosture()
                },
                completion: { [weak self] _ in
                    guard let self = self, self.inlineAdjustPanelGeneration == generation else { return }
                    finish()
                }
            )
        } else {
            finish()
        }
    }

    private func persistClearLogoTuningPreferences() {
        let clampedScale = PlaybackPreferences.clampPlayerClearLogoScale(playerClearLogoScale)
        let clampedX = PlaybackPreferences.clampPlayerClearLogoOffset(playerClearLogoOffsetX)
        let clampedY = PlaybackPreferences.clampPlayerClearLogoOffset(playerClearLogoOffsetY)
        playerClearLogoScale = clampedScale
        playerClearLogoOffsetX = clampedX
        playerClearLogoOffsetY = clampedY
        storage.updatePreferences { prefs in
            prefs.playerClearLogoScale = clampedScale
            prefs.playerClearLogoOffsetX = clampedX
            prefs.playerClearLogoOffsetY = clampedY
        }
        NotificationCenter.default.post(name: .marcoStateDidChange, object: nil)
        scheduleLegacyMenuUpdateIfNeeded([.more])
    }

    private func resetPlayerClearLogoTuning(showToastNotice: Bool) {
        MarcoHaptics.selection()
        playerClearLogoScale = 1.0
        playerClearLogoOffsetX = 0.0
        playerClearLogoOffsetY = 0.0
        syncClearLogoAdjustPanelControls()
        updatePlayerClearLogoLayout()
        persistClearLogoTuningPreferences()
        if showToastNotice {
            showToast("剧名艺术字已恢复默认大小与位置")
        }
    }

    @objc private func handleClearLogoAdjustSliderChanged() {
        playerClearLogoScale = PlaybackPreferences.clampPlayerClearLogoScale(Double(clearLogoScaleSlider.value))
        playerClearLogoOffsetX = PlaybackPreferences.clampPlayerClearLogoOffset(Double(clearLogoOffsetXSlider.value))
        playerClearLogoOffsetY = PlaybackPreferences.clampPlayerClearLogoOffset(Double(clearLogoOffsetYSlider.value))
        syncClearLogoAdjustPanelControls()
        updatePlayerClearLogoLayout()
    }

    @objc private func handleClearLogoAdjustSliderFinished() {
        persistClearLogoTuningPreferences()
    }

    @objc private func handleClearLogoStepXMinus() {
        MarcoHaptics.light()
        playerClearLogoOffsetX = PlaybackPreferences.clampPlayerClearLogoOffset(playerClearLogoOffsetX - 4.0)
        syncClearLogoAdjustPanelControls()
        updatePlayerClearLogoLayout()
        persistClearLogoTuningPreferences()
    }

    @objc private func handleClearLogoStepXPlus() {
        MarcoHaptics.light()
        playerClearLogoOffsetX = PlaybackPreferences.clampPlayerClearLogoOffset(playerClearLogoOffsetX + 4.0)
        syncClearLogoAdjustPanelControls()
        updatePlayerClearLogoLayout()
        persistClearLogoTuningPreferences()
    }

    @objc private func handleClearLogoStepYMinus() {
        MarcoHaptics.light()
        playerClearLogoOffsetY = PlaybackPreferences.clampPlayerClearLogoOffset(playerClearLogoOffsetY - 4.0)
        syncClearLogoAdjustPanelControls()
        updatePlayerClearLogoLayout()
        persistClearLogoTuningPreferences()
    }

    @objc private func handleClearLogoStepYPlus() {
        MarcoHaptics.light()
        playerClearLogoOffsetY = PlaybackPreferences.clampPlayerClearLogoOffset(playerClearLogoOffsetY + 4.0)
        syncClearLogoAdjustPanelControls()
        updatePlayerClearLogoLayout()
        persistClearLogoTuningPreferences()
    }

    @objc private func handleClearLogoAdjustResetTapped() {
        resetPlayerClearLogoTuning(showToastNotice: false)
    }

    @objc private func handleClearLogoAdjustDoneTapped() {
        MarcoHaptics.selection()
        dismissClearLogoAdjustPanel(animated: true)
    }

    // MARK: - Inline Borderless Subtitle Size & Position Panel

    private func buildSubtitleAdjustPanel() {
        subtitleAdjustPanel.translatesAutoresizingMaskIntoConstraints = false
        subtitleAdjustPanel.accessibilityIdentifier = "marco.player.subtitle_adjust_panel"
        subtitleAdjustPanel.overrideUserInterfaceStyle = .dark
        subtitleAdjustPanel.isHidden = true
        subtitleAdjustPanel.alpha = 0.0
        view.addSubview(subtitleAdjustPanel)

        let headerLabel = UILabel()
        headerLabel.text = "字幕大小与位置"
        headerLabel.font = UIFont.systemFont(ofSize: 14.5, weight: .bold)
        headerLabel.textColor = .white

        let resetBtn = UIButton(type: .system)
        resetBtn.setTitle("恢复默认", for: .normal)
        resetBtn.titleLabel?.font = UIFont.systemFont(ofSize: 12.5, weight: .semibold)
        resetBtn.setTitleColor(UIColor.white.withAlphaComponent(0.86), for: .normal)
        resetBtn.addTarget(self, action: #selector(handleSubtitleAdjustResetTapped), for: .touchUpInside)

        let doneBtn = UIButton(type: .system)
        doneBtn.setTitle("完成", for: .normal)
        doneBtn.titleLabel?.font = UIFont.systemFont(ofSize: 13, weight: .bold)
        doneBtn.setTitleColor(MarcoColors.accentTint, for: .normal)
        doneBtn.addTarget(self, action: #selector(handleSubtitleAdjustDoneTapped), for: .touchUpInside)

        let headerStack = UIStackView(arrangedSubviews: [headerLabel, UIView(), resetBtn, doneBtn])
        headerStack.axis = .horizontal
        headerStack.alignment = .center
        headerStack.spacing = 12

        func makeSubtitleTuningRow(
            title: String,
            valueLabel: UILabel,
            slider: UISlider,
            minVal: Float,
            maxVal: Float,
            accessibilityId: String,
            stepMinusSelector: Selector,
            stepPlusSelector: Selector
        ) -> UIStackView {
            let nameLabel = UILabel()
            nameLabel.text = title
            nameLabel.font = UIFont.systemFont(ofSize: 12.5, weight: .semibold)
            nameLabel.textColor = UIColor.white.withAlphaComponent(0.88)

            valueLabel.font = MarcoTypography.monospacedDigits(size: 12, weight: .semibold)
            valueLabel.textColor = UIColor.white.withAlphaComponent(0.75)
            valueLabel.textAlignment = .right

            let top = UIStackView(arrangedSubviews: [nameLabel, UIView(), valueLabel])
            top.axis = .horizontal
            top.alignment = .center

            slider.minimumValue = minVal
            slider.maximumValue = maxVal
            slider.minimumTrackTintColor = MarcoColors.accentTint
            slider.maximumTrackTintColor = UIColor.white.withAlphaComponent(0.24)
            slider.accessibilityIdentifier = accessibilityId
            slider.addTarget(self, action: #selector(handleSubtitleAdjustSliderChanged), for: .valueChanged)
            slider.addTarget(self, action: #selector(handleSubtitleAdjustSliderFinished), for: [.touchUpInside, .touchUpOutside, .touchCancel])

            let minusBtn = UIButton(type: .system)
            minusBtn.setImage(MarcoSymbols.image("minus.circle.fill", pointSize: 18), for: .normal)
            minusBtn.tintColor = UIColor.white.withAlphaComponent(0.85)
            minusBtn.addTarget(self, action: stepMinusSelector, for: .touchUpInside)

            let plusBtn = UIButton(type: .system)
            plusBtn.setImage(MarcoSymbols.image("plus.circle.fill", pointSize: 18), for: .normal)
            plusBtn.tintColor = UIColor.white.withAlphaComponent(0.85)
            plusBtn.addTarget(self, action: stepPlusSelector, for: .touchUpInside)

            let controlRow = UIStackView(arrangedSubviews: [minusBtn, slider, plusBtn])
            controlRow.axis = .horizontal
            controlRow.alignment = .center
            controlRow.spacing = 8

            let row = UIStackView(arrangedSubviews: [top, controlRow])
            row.axis = .vertical
            row.spacing = 4
            return row
        }

        let sizeRow = makeSubtitleTuningRow(
            title: "字体大小",
            valueLabel: subtitleFontSizeValueLabel,
            slider: subtitleFontSizeSlider,
            minVal: Float(PlaybackPreferences.subtitleMinFontSize),
            maxVal: Float(PlaybackPreferences.subtitleMaxFontSize),
            accessibilityId: "marco.player.subtitle_font_size_slider",
            stepMinusSelector: #selector(handleSubtitleSizeStepMinus),
            stepPlusSelector: #selector(handleSubtitleSizeStepPlus)
        )
        let positionRow = makeSubtitleTuningRow(
            title: "垂直位置",
            valueLabel: subtitlePositionValueLabel,
            slider: subtitlePositionSlider,
            minVal: Float(PlaybackPreferences.subtitleMinBottomOffsetPt),
            maxVal: Float(PlaybackPreferences.subtitleMaxBottomOffsetPt),
            accessibilityId: "marco.player.subtitle_position_slider",
            stepMinusSelector: #selector(handleSubtitlePositionStepMinus),
            stepPlusSelector: #selector(handleSubtitlePositionStepPlus)
        )

        let panelStack = UIStackView(arrangedSubviews: [headerStack, sizeRow, positionRow])
        panelStack.translatesAutoresizingMaskIntoConstraints = false
        panelStack.axis = .vertical
        panelStack.spacing = 10
        subtitleAdjustPanel.contentView.addSubview(panelStack)

        let preferredWidth = subtitleAdjustPanel.widthAnchor.constraint(equalToConstant: 332)
        preferredWidth.priority = .defaultHigh

        // Anchored near the top safe area so bottom/lower-center subtitles remain 100% unobstructed during live tuning.
        NSLayoutConstraint.activate([
            panelStack.topAnchor.constraint(equalTo: subtitleAdjustPanel.contentView.topAnchor, constant: 14),
            panelStack.bottomAnchor.constraint(equalTo: subtitleAdjustPanel.contentView.bottomAnchor, constant: -14),
            panelStack.leadingAnchor.constraint(equalTo: subtitleAdjustPanel.contentView.leadingAnchor, constant: 16),
            panelStack.trailingAnchor.constraint(equalTo: subtitleAdjustPanel.contentView.trailingAnchor, constant: -16),

            preferredWidth,
            subtitleAdjustPanel.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            subtitleAdjustPanel.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16),
            subtitleAdjustPanel.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
            subtitleAdjustPanel.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 14),
        ])
        syncSubtitleAdjustPanelControls()
    }

    private func syncSubtitleAdjustPanelControls() {
        let clampedSize = PlaybackPreferences.clampSubtitleFontSize(subtitleFontSize)
        let clampedOffset = PlaybackPreferences.clampSubtitleBottomOffset(subtitleBottomOffsetPt)
        subtitleFontSizeSlider.value = Float(clampedSize)
        subtitlePositionSlider.value = Float(clampedOffset)
        let sizeInt = Int(clampedSize.rounded())
        let offsetInt = Int(clampedOffset.rounded())
        subtitleFontSizeValueLabel.text = "\(sizeInt) pt"
        if offsetInt == 0 {
            subtitlePositionValueLabel.text = "默认位置"
        } else if offsetInt > 0 {
            subtitlePositionValueLabel.text = "上移 +\(offsetInt) pt"
        } else {
            subtitlePositionValueLabel.text = "下移 \(offsetInt) pt"
        }
    }

    private func presentSubtitleAdjustPanel() {
        guard !isDismissing, !isReturningToMiniPortrait else { return }
        dismissClearLogoAdjustPanel(animated: false)
        dismissSpeedAdjustPanel(animated: false)
        inlineAdjustPanelGeneration += 1
        isSubtitleAdjustPanelVisible = true
        cancelHudAutoHide()
        syncSubtitleAdjustPanelControls()
        subtitleAdjustPanel.isHidden = false
        view.bringSubviewToFront(subtitleAdjustPanel)
        refreshRenderedSubtitleAppearance()
        UIView.animate(withDuration: 0.22, delay: 0, options: [.allowUserInteraction, .beginFromCurrentState]) {
            self.applyHudVisibilityStateForCurrentPosture()
            self.subtitleAdjustPanel.alpha = 1.0
            self.view.layoutIfNeeded()
        }
    }

    private func dismissSubtitleAdjustPanel(animated: Bool) {
        guard isSubtitleAdjustPanelVisible || !subtitleAdjustPanel.isHidden else { return }
        inlineAdjustPanelGeneration += 1
        let generation = inlineAdjustPanelGeneration
        isSubtitleAdjustPanelVisible = false
        persistSubtitleAppearancePreferences()
        refreshRenderedSubtitleAppearance()
        let finish = { [weak self] in
            guard let self = self else { return }
            guard !self.isSubtitleAdjustPanelVisible else { return }
            self.subtitleAdjustPanel.alpha = 0.0
            self.subtitleAdjustPanel.isHidden = true
            self.applyHudVisibilityStateForCurrentPosture()
            if self.isHudVisible {
                self.scheduleHudAutoHide()
            }
        }
        if animated && !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(
                withDuration: 0.20,
                delay: 0,
                options: [.allowUserInteraction, .beginFromCurrentState],
                animations: {
                    self.subtitleAdjustPanel.alpha = 0.0
                    self.applyHudVisibilityStateForCurrentPosture()
                },
                completion: { [weak self] _ in
                    guard let self = self, self.inlineAdjustPanelGeneration == generation else { return }
                    finish()
                }
            )
        } else {
            finish()
        }
    }

    private func persistSubtitleAppearancePreferences() {
        let clampedSize = PlaybackPreferences.clampSubtitleFontSize(subtitleFontSize.rounded())
        let clampedOffset = PlaybackPreferences.clampSubtitleBottomOffset(subtitleBottomOffsetPt.rounded())
        subtitleFontSize = clampedSize
        subtitleBottomOffsetPt = clampedOffset
        storage.updatePreferences { prefs in
            prefs.subtitleFontSize = clampedSize
            prefs.subtitleBottomOffsetPt = clampedOffset
        }
        NotificationCenter.default.post(name: .marcoStateDidChange, object: nil)
    }

    private func resetSubtitleAppearance(showToastNotice: Bool) {
        MarcoHaptics.selection()
        subtitleFontSize = PlaybackPreferences.subtitleDefaultFontSize
        subtitleBottomOffsetPt = 0.0
        syncSubtitleAdjustPanelControls()
        refreshRenderedSubtitleAppearance()
        persistSubtitleAppearancePreferences()
        if showToastNotice {
            showToast("字幕大小与位置已恢复默认")
        }
    }

    @objc private func handleSubtitleAdjustSliderChanged() {
        subtitleFontSize = PlaybackPreferences.clampSubtitleFontSize(Double(subtitleFontSizeSlider.value).rounded())
        subtitleBottomOffsetPt = PlaybackPreferences.clampSubtitleBottomOffset(Double(subtitlePositionSlider.value).rounded())
        syncSubtitleAdjustPanelControls()
        refreshRenderedSubtitleAppearance()
    }

    @objc private func handleSubtitleAdjustSliderFinished() {
        persistSubtitleAppearancePreferences()
    }

    @objc private func handleSubtitleSizeStepMinus() {
        MarcoHaptics.light()
        subtitleFontSize = PlaybackPreferences.clampSubtitleFontSize(subtitleFontSize - 1.0)
        syncSubtitleAdjustPanelControls()
        refreshRenderedSubtitleAppearance()
        persistSubtitleAppearancePreferences()
    }

    @objc private func handleSubtitleSizeStepPlus() {
        MarcoHaptics.light()
        subtitleFontSize = PlaybackPreferences.clampSubtitleFontSize(subtitleFontSize + 1.0)
        syncSubtitleAdjustPanelControls()
        refreshRenderedSubtitleAppearance()
        persistSubtitleAppearancePreferences()
    }

    @objc private func handleSubtitlePositionStepMinus() {
        MarcoHaptics.light()
        subtitleBottomOffsetPt = PlaybackPreferences.clampSubtitleBottomOffset(subtitleBottomOffsetPt - 6.0)
        syncSubtitleAdjustPanelControls()
        refreshRenderedSubtitleAppearance()
        persistSubtitleAppearancePreferences()
    }

    @objc private func handleSubtitlePositionStepPlus() {
        MarcoHaptics.light()
        subtitleBottomOffsetPt = PlaybackPreferences.clampSubtitleBottomOffset(subtitleBottomOffsetPt + 6.0)
        syncSubtitleAdjustPanelControls()
        refreshRenderedSubtitleAppearance()
        persistSubtitleAppearancePreferences()
    }

    @objc private func handleSubtitleAdjustResetTapped() {
        resetSubtitleAppearance(showToastNotice: false)
    }

    @objc private func handleSubtitleAdjustDoneTapped() {
        MarcoHaptics.selection()
        dismissSubtitleAdjustPanel(animated: true)
    }

    // MARK: - Inline Continuous 0.5x–5.0x Playback Speed Slider Panel

    private func buildSpeedAdjustPanel() {
        speedAdjustPanel.translatesAutoresizingMaskIntoConstraints = false
        speedAdjustPanel.accessibilityIdentifier = "marco.player.speed_adjust_panel"
        speedAdjustPanel.overrideUserInterfaceStyle = .dark
        speedAdjustPanel.isHidden = true
        speedAdjustPanel.alpha = 0.0
        view.addSubview(speedAdjustPanel)

        let titleLabel = UILabel()
        titleLabel.text = "播放倍速"
        titleLabel.font = UIFont.systemFont(ofSize: 14.5, weight: .bold)
        titleLabel.textColor = .white

        speedAdjustValueLabel.font = MarcoTypography.monospacedDigits(size: 19, weight: .bold)
        speedAdjustValueLabel.textColor = MarcoColors.accentTint
        speedAdjustValueLabel.textAlignment = .center
        speedAdjustValueLabel.accessibilityIdentifier = "marco.player.speed_value_label"

        speedAdjustResetButton.setTitle("1.0x 重置", for: .normal)
        speedAdjustResetButton.titleLabel?.font = UIFont.systemFont(ofSize: 12.0, weight: .semibold)
        speedAdjustResetButton.setTitleColor(UIColor.white.withAlphaComponent(0.86), for: .normal)
        speedAdjustResetButton.backgroundColor = UIColor.white.withAlphaComponent(0.12)
        speedAdjustResetButton.applyContinuousCorners(10)
        speedAdjustResetButton.contentEdgeInsets = UIEdgeInsets(top: 4, left: 10, bottom: 4, right: 10)
        speedAdjustResetButton.addTarget(self, action: #selector(handleSpeedResetTapped), for: .touchUpInside)

        let doneBtn = UIButton(type: .system)
        doneBtn.setTitle("完成", for: .normal)
        doneBtn.titleLabel?.font = UIFont.systemFont(ofSize: 13.0, weight: .bold)
        doneBtn.setTitleColor(MarcoColors.accentTint, for: .normal)
        doneBtn.addTarget(self, action: #selector(handleSpeedAdjustDoneTapped), for: .touchUpInside)

        let headerStack = UIStackView(arrangedSubviews: [titleLabel, speedAdjustValueLabel, UIView(), speedAdjustResetButton, doneBtn])
        headerStack.axis = .horizontal
        headerStack.alignment = .center
        headerStack.spacing = 10

        speedAdjustSlider.minimumValue = Float(PlayerSpeedGestureMath.minSpeed)
        speedAdjustSlider.maximumValue = Float(PlayerSpeedGestureMath.maxSpeed)
        speedAdjustSlider.minimumTrackTintColor = MarcoColors.accentTint
        speedAdjustSlider.maximumTrackTintColor = UIColor.white.withAlphaComponent(0.24)
        speedAdjustSlider.accessibilityIdentifier = "marco.player.speed_slider"
        speedAdjustSlider.addTarget(self, action: #selector(handleSpeedSliderChanged), for: .valueChanged)
        speedAdjustSlider.addTarget(self, action: #selector(handleSpeedSliderFinished), for: [.touchUpInside, .touchUpOutside, .touchCancel])

        let minusBtn = UIButton(type: .system)
        minusBtn.setImage(MarcoSymbols.image("minus.circle.fill", pointSize: 20), for: .normal)
        minusBtn.tintColor = UIColor.white.withAlphaComponent(0.86)
        minusBtn.accessibilityLabel = "降低倍速"
        minusBtn.addTarget(self, action: #selector(handleSpeedStepMinus), for: .touchUpInside)

        let plusBtn = UIButton(type: .system)
        plusBtn.setImage(MarcoSymbols.image("plus.circle.fill", pointSize: 20), for: .normal)
        plusBtn.tintColor = UIColor.white.withAlphaComponent(0.86)
        plusBtn.accessibilityLabel = "提高倍速"
        plusBtn.addTarget(self, action: #selector(handleSpeedStepPlus), for: .touchUpInside)

        let sliderRow = UIStackView(arrangedSubviews: [minusBtn, speedAdjustSlider, plusBtn])
        sliderRow.axis = .horizontal
        sliderRow.alignment = .center
        sliderRow.spacing = 10

        // Continuous ruler scale labels (0.5x – 5.0x) beneath track
        let scaleLabels = ["0.5x", "1x", "2x", "3x", "4x", "5x"].map { text -> UILabel in
            let l = UILabel()
            l.text = text
            l.font = MarcoTypography.monospacedDigits(size: 10.5, weight: .medium)
            l.textColor = UIColor.white.withAlphaComponent(0.60)
            l.textAlignment = .center
            return l
        }
        let scaleRow = UIStackView(arrangedSubviews: scaleLabels)
        scaleRow.axis = .horizontal
        scaleRow.distribution = .equalSpacing
        scaleRow.alignment = .center

        let scaleWrap = UIView()
        scaleWrap.translatesAutoresizingMaskIntoConstraints = false
        scaleRow.translatesAutoresizingMaskIntoConstraints = false
        scaleWrap.addSubview(scaleRow)
        NSLayoutConstraint.activate([
            scaleRow.topAnchor.constraint(equalTo: scaleWrap.topAnchor),
            scaleRow.bottomAnchor.constraint(equalTo: scaleWrap.bottomAnchor),
            scaleRow.leadingAnchor.constraint(equalTo: scaleWrap.leadingAnchor, constant: 28),
            scaleRow.trailingAnchor.constraint(equalTo: scaleWrap.trailingAnchor, constant: -28),
        ])

        let gestureTipLabel = UILabel()
        gestureTipLabel.text = "全屏隐藏控制栏时长按画面默认 2x，左右滑调速，上滑锁定"
        gestureTipLabel.font = UIFont.systemFont(ofSize: 11.0, weight: .regular)
        gestureTipLabel.textColor = UIColor.white.withAlphaComponent(0.56)
        gestureTipLabel.textAlignment = .center
        gestureTipLabel.numberOfLines = 1
        gestureTipLabel.adjustsFontSizeToFitWidth = true
        gestureTipLabel.minimumScaleFactor = 0.85

        let panelStack = UIStackView(arrangedSubviews: [headerStack, sliderRow, scaleWrap, gestureTipLabel])
        panelStack.translatesAutoresizingMaskIntoConstraints = false
        panelStack.axis = .vertical
        panelStack.spacing = 9
        speedAdjustPanel.contentView.addSubview(panelStack)

        let preferredWidth = speedAdjustPanel.widthAnchor.constraint(equalToConstant: 364)
        preferredWidth.priority = .defaultHigh

        NSLayoutConstraint.activate([
            panelStack.topAnchor.constraint(equalTo: speedAdjustPanel.contentView.topAnchor, constant: 14),
            panelStack.bottomAnchor.constraint(equalTo: speedAdjustPanel.contentView.bottomAnchor, constant: -14),
            panelStack.leadingAnchor.constraint(equalTo: speedAdjustPanel.contentView.leadingAnchor, constant: 16),
            panelStack.trailingAnchor.constraint(equalTo: speedAdjustPanel.contentView.trailingAnchor, constant: -16),

            preferredWidth,
            speedAdjustPanel.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            speedAdjustPanel.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16),
            speedAdjustPanel.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
            speedAdjustPanel.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -22),
        ])
        syncSpeedAdjustPanelControls()
    }

    private func syncSpeedAdjustPanelControls() {
        let clamped = PlayerSpeedGestureMath.clampAndQuantizeSpeed(Double(currentRate))
        if !speedAdjustSlider.isTracking {
            speedAdjustSlider.value = Float(clamped)
        }
        speedAdjustValueLabel.text = PlayerSpeedGestureMath.formatSpeed(clamped)
        let isDefault = abs(clamped - 1.0) < 0.01
        speedAdjustResetButton.alpha = isDefault ? 0.45 : 1.0
        speedAdjustResetButton.isEnabled = !isDefault
    }

    @objc private func handleSpeedButtonTapped() {
        guard !context.isLive else { return }
        MarcoHaptics.selection()
        if isSpeedAdjustPanelVisible {
            dismissSpeedAdjustPanel(animated: true)
        } else {
            presentSpeedAdjustPanel()
        }
    }

    private func presentSpeedAdjustPanel() {
        guard !isDismissing, !isReturningToMiniPortrait else { return }
        dismissClearLogoAdjustPanel(animated: false)
        dismissSubtitleAdjustPanel(animated: false)
        inlineAdjustPanelGeneration += 1
        isSpeedAdjustPanelVisible = true
        speedSliderLastNotch = PlayerSpeedGestureMath.matchingNotch(for: Double(currentRate))
        cancelHudAutoHide()
        syncSpeedAdjustPanelControls()
        speedAdjustPanel.isHidden = false
        speedAdjustPanel.transform = CGAffineTransform(translationX: 0, y: 14).scaledBy(x: 0.96, y: 0.96)
        view.bringSubviewToFront(speedAdjustPanel)
        UIView.animate(
            withDuration: 0.28,
            delay: 0,
            usingSpringWithDamping: 0.82,
            initialSpringVelocity: 0.25,
            options: [.allowUserInteraction, .beginFromCurrentState]
        ) {
            self.applyHudVisibilityStateForCurrentPosture()
            self.speedAdjustPanel.alpha = 1.0
            self.speedAdjustPanel.transform = .identity
            self.view.layoutIfNeeded()
        }
    }

    private func dismissSpeedAdjustPanel(animated: Bool) {
        guard isSpeedAdjustPanelVisible || !speedAdjustPanel.isHidden else { return }
        inlineAdjustPanelGeneration += 1
        let generation = inlineAdjustPanelGeneration
        isSpeedAdjustPanelVisible = false
        let finish = { [weak self] in
            guard let self = self else { return }
            guard !self.isSpeedAdjustPanelVisible else { return }
            self.speedAdjustPanel.alpha = 0.0
            self.speedAdjustPanel.transform = .identity
            self.speedAdjustPanel.isHidden = true
            self.applyHudVisibilityStateForCurrentPosture()
            if self.isHudVisible {
                self.scheduleHudAutoHide()
            }
        }
        if animated && !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(
                withDuration: 0.20,
                delay: 0,
                options: [.allowUserInteraction, .beginFromCurrentState],
                animations: {
                    self.speedAdjustPanel.alpha = 0.0
                    self.speedAdjustPanel.transform = CGAffineTransform(translationX: 0, y: 10).scaledBy(x: 0.96, y: 0.96)
                    self.applyHudVisibilityStateForCurrentPosture()
                },
                completion: { [weak self] _ in
                    guard let self = self, self.inlineAdjustPanelGeneration == generation else { return }
                    finish()
                }
            )
        } else {
            finish()
        }
    }

    @objc private func handleSpeedSliderChanged() {
        let quantized = PlayerSpeedGestureMath.clampAndQuantizeSpeed(Double(speedAdjustSlider.value))
        speedAdjustValueLabel.text = PlayerSpeedGestureMath.formatSpeed(quantized)
        if abs(Double(currentRate) - quantized) >= 0.01 {
            applyPlaybackRate(Float(quantized), persist: false)
            if let notch = PlayerSpeedGestureMath.matchingNotch(for: quantized), speedSliderLastNotch != notch {
                speedSliderLastNotch = notch
                MarcoHaptics.selection()
            } else if PlayerSpeedGestureMath.matchingNotch(for: quantized) == nil {
                speedSliderLastNotch = nil
            }
        }
        let isDefault = abs(quantized - 1.0) < 0.01
        speedAdjustResetButton.alpha = isDefault ? 0.45 : 1.0
        speedAdjustResetButton.isEnabled = !isDefault
    }

    @objc private func handleSpeedSliderFinished() {
        let quantized = PlayerSpeedGestureMath.clampAndQuantizeSpeed(Double(speedAdjustSlider.value))
        speedAdjustSlider.value = Float(quantized)
        applyPlaybackRate(Float(quantized), persist: true)
    }

    @objc private func handleSpeedStepMinus() {
        MarcoHaptics.light()
        let next = PlayerSpeedGestureMath.clampAndQuantizeSpeed(Double(currentRate) - 0.10)
        speedAdjustSlider.value = Float(next)
        applyPlaybackRate(Float(next), persist: true)
    }

    @objc private func handleSpeedStepPlus() {
        MarcoHaptics.light()
        let next = PlayerSpeedGestureMath.clampAndQuantizeSpeed(Double(currentRate) + 0.10)
        speedAdjustSlider.value = Float(next)
        applyPlaybackRate(Float(next), persist: true)
    }

    @objc private func handleSpeedResetTapped() {
        MarcoHaptics.selection()
        speedAdjustSlider.value = 1.0
        applyPlaybackRate(1.0, persist: true)
    }

    @objc private func handleSpeedAdjustDoneTapped() {
        MarcoHaptics.selection()
        dismissSpeedAdjustPanel(animated: true)
    }

    private func applyPlayerClearLogoVisibilityMode(_ mode: PlayerClearLogoVisibilityMode) {
        MarcoHaptics.selection()
        playerClearLogoVisibilityMode = mode
        isClearLogoTemporarilyFadedOut = false
        clearLogoAutoFadeWorkItem?.cancel()
        storage.updatePreferences { prefs in
            prefs.playerClearLogoVisibilityMode = mode
        }
        NotificationCenter.default.post(name: .marcoStateDidChange, object: nil)
        if mode != .hidden && resolvedPlayerClearLogoImage == nil {
            loadPlayerClearLogoIfNeeded()
        }
        updatePlayerClearLogoPresentation(animated: true)
        scheduleLegacyMenuUpdateIfNeeded([.more])
        showToast("剧名艺术字：\(mode.labelZh)")
    }

    private func applyPlayerClearLogoPosition(_ position: PlayerClearLogoPosition) {
        MarcoHaptics.selection()
        playerClearLogoPosition = position
        storage.updatePreferences { prefs in
            prefs.playerClearLogoPosition = position
        }
        NotificationCenter.default.post(name: .marcoStateDidChange, object: nil)
        if playerClearLogoVisibilityMode != .hidden && resolvedPlayerClearLogoImage == nil {
            loadPlayerClearLogoIfNeeded()
        }
        updatePlayerClearLogoPresentation(animated: true)
        scheduleLegacyMenuUpdateIfNeeded([.more])
        showToast("剧名艺术字位置：\(position.labelZh)")
    }

    private func loadPlayerClearLogoIfNeeded() {
        playerClearLogoFetchTask?.cancel()
        playerClearLogoFetchTask = nil

        guard !context.isLive, playerClearLogoVisibilityMode != .hidden else {
            updatePlayerClearLogoPresentation(animated: false)
            return
        }

        let video = context.video
        let isPrivate = context.isPrivate
        let override: SeriesScrapeOverride? = {
            guard let site = context.site else { return nil }
            return SeriesScrapeSheetViewController.loadSeriesOverride(
                storage: storage,
                site: site,
                video: video
            )
        }()

        if let cached = StylizedTitleLogoService.shared.cachedLogo(
            for: video,
            override: override,
            isPrivate: isPrivate
        ), let image = UIImage(data: cached.imageData) {
            resolvedPlayerClearLogoImage = image
            clearLogoOverlayImageView.image = image
            updatePlayerClearLogoPresentation(animated: false)
            return
        }

        let headers = context.site?.headers ?? context.directHeaders
        let tmdbApiKey = storage.tmdbApiKey()
        playerClearLogoFetchTask = Task { [weak self] in
            let resolved = await StylizedTitleLogoService.shared.resolveLogo(
                for: video,
                override: override,
                headers: headers,
                tmdbApiKey: tmdbApiKey,
                isPrivate: isPrivate
            )
            guard !Task.isCancelled else { return }
            let decodedImage = resolved.flatMap { UIImage(data: $0.imageData) }
            await MainActor.run { [weak self] in
                guard let self = self, !self.isDismissing else { return }
                self.resolvedPlayerClearLogoImage = decodedImage
                self.clearLogoOverlayImageView.image = decodedImage
                self.updatePlayerClearLogoPresentation(animated: true)
            }
        }
    }

    private func updatePlayerClearLogoLayout() {
        lastSubtitleFrameForClearLogo = subtitleBackdropView.frame
        lastAlwaysClockFrameForClearLogo = alwaysClockSurface.frame
        guard isViewLoaded,
              !isReturningToMiniPortrait,
              !context.isLive,
              playerClearLogoVisibilityMode != .hidden,
              let logoImage = resolvedPlayerClearLogoImage,
              view.bounds.width > 40,
              view.bounds.height > 40
        else { return }

        func toDuoRect(_ rect: CGRect) -> DuoLayoutRect {
            guard !rect.isNull, !rect.isInfinite, rect.width > 0.5, rect.height > 0.5 else {
                return .zero
            }
            return DuoLayoutRect(
                x: Double(rect.origin.x),
                y: Double(rect.origin.y),
                width: Double(rect.size.width),
                height: Double(rect.size.height)
            )
        }

        let stageFrame: CGRect = {
            if stageContainer.superview != nil && stageContainer.bounds.width > 40 && stageContainer.bounds.height > 40 {
                return stageContainer.convert(stageContainer.bounds, to: view)
            }
            return view.bounds
        }()
        let aspect = Double(logoImage.size.width / max(logoImage.size.height, 1.0))
        let subRect: DuoLayoutRect = (!subtitleBackdropView.isHidden
            && subtitleBackdropView.alpha > 0.01
            && subtitleBackdropView.superview != nil)
            ? toDuoRect(subtitleBackdropView.convert(subtitleBackdropView.bounds, to: view))
            : .zero
        let clockRect: DuoLayoutRect = (!alwaysClockSurface.isHidden
            && alwaysClockSurface.alpha > 0.01
            && alwaysClockSurface.superview != nil)
            ? toDuoRect(alwaysClockSurface.convert(alwaysClockSurface.bounds, to: view))
            : .zero
        let snapshot = activePostureSnapshot ?? resolvedPostureSnapshot()

        // Req #2: ClearLogo coordinates are 100% HUD-independent (NEVER jump on HUD show/hide),
        // respect user scale slider & manual X/Y offset fine-tuning, and avoid hardware camera / hinge / subtitles.
        let layoutRect = DuoPostureLayoutMath.playerClearLogoOverlayRect(
            position: playerClearLogoPosition,
            stageRect: toDuoRect(stageFrame),
            logoAspectRatio: aspect,
            isPad: traitCollection.userInterfaceIdiom == .pad,
            safeAreaTop: Double(view.safeAreaInsets.top),
            safeAreaBottom: Double(view.safeAreaInsets.bottom),
            safeAreaLeft: Double(view.safeAreaInsets.left),
            safeAreaRight: Double(view.safeAreaInsets.right),
            isHudVisible: false,
            topHudMaxY: 0.0,
            bottomHudMinY: Double(view.bounds.height),
            subtitleRect: subRect,
            topOcclusionRect: toDuoRect(snapshot.topEdgeOcclusionUnionRect),
            bottomOcclusionRect: toDuoRect(snapshot.bottomEdgeOcclusionUnionRect),
            hingeOcclusionRect: toDuoRect(snapshot.hingeOcclusionRect),
            alwaysClockRect: clockRect,
            scale: playerClearLogoScale,
            manualOffsetX: playerClearLogoOffsetX,
            manualOffsetY: playerClearLogoOffsetY
        )
        let targetFrame = CGRect(
            x: layoutRect.x,
            y: layoutRect.y,
            width: layoutRect.width,
            height: layoutRect.height
        )
        if !targetFrame.isEmpty && clearLogoOverlayImageView.frame != targetFrame {
            clearLogoOverlayImageView.frame = targetFrame
        }
    }

    private func resolvedClearLogoTargetAlpha(hudVisible: Bool, isTabletop: Bool) -> CGFloat {
        if isReturningToMiniPortrait
            || context.isLive
            || playerClearLogoVisibilityMode == .hidden
            || resolvedPlayerClearLogoImage == nil
        {
            return 0.0
        }
        if isClearLogoAdjustPanelVisible {
            return 0.94
        }
        // Req #2: Whenever the player HUD is pulled up (outside Tabletop where top screen has no HUD),
        // ClearLogo MUST auto-hide so HUD and stylized title art NEVER overlap and impair readability.
        if !isTabletop && hudVisible {
            return 0.0
        }
        switch playerClearLogoVisibilityMode {
        case .alwaysVisible:
            return 0.90
        case .fadeWithHud:
            return isClearLogoTemporarilyFadedOut ? 0.0 : 0.90
        case .hidden:
            return 0.0
        }
    }

    private func scheduleClearLogoAutoFadeIfNeeded() {
        clearLogoAutoFadeWorkItem?.cancel()
        clearLogoAutoFadeWorkItem = nil
        guard playerClearLogoVisibilityMode == .fadeWithHud,
              !isClearLogoAdjustPanelVisible,
              !isClearLogoTemporarilyFadedOut,
              !context.isLive,
              resolvedPlayerClearLogoImage != nil
        else { return }
        let snapshot = activePostureSnapshot ?? resolvedPostureSnapshot()
        let isTabletop = snapshot.isDuoTabletop
        guard isTabletop || !isHudVisible else { return }

        let work = DispatchWorkItem { [weak self] in
            guard let self = self,
                  self.playerClearLogoVisibilityMode == .fadeWithHud,
                  !self.isClearLogoAdjustPanelVisible
            else { return }
            let curSnap = self.activePostureSnapshot ?? self.resolvedPostureSnapshot()
            guard curSnap.isDuoTabletop || !self.isHudVisible else { return }
            self.isClearLogoTemporarilyFadedOut = true
            let fadeChanges = {
                self.clearLogoOverlayImageView.alpha = 0.0
            }
            if !UIAccessibility.isReduceMotionEnabled {
                UIView.animate(
                    withDuration: 0.45,
                    delay: 0,
                    options: [.allowUserInteraction, .beginFromCurrentState],
                    animations: fadeChanges
                )
            } else {
                fadeChanges()
            }
        }
        clearLogoAutoFadeWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 5.0, execute: work)
    }

    private func updatePlayerClearLogoPresentation(animated: Bool) {
        if isReturningToMiniPortrait
            || context.isLive
            || playerClearLogoVisibilityMode == .hidden
            || resolvedPlayerClearLogoImage == nil
        {
            clearLogoAutoFadeWorkItem?.cancel()
            clearLogoAutoFadeWorkItem = nil
            let hideChanges = {
                self.clearLogoOverlayImageView.alpha = 0.0
            }
            if animated && !UIAccessibility.isReduceMotionEnabled && !clearLogoOverlayImageView.isHidden {
                UIView.animate(
                    withDuration: 0.22,
                    delay: 0,
                    options: [.allowUserInteraction, .beginFromCurrentState],
                    animations: hideChanges,
                    completion: { [weak self] _ in
                        guard let self = self else { return }
                        if self.clearLogoOverlayImageView.alpha < 0.01 {
                            self.clearLogoOverlayImageView.isHidden = true
                        }
                    }
                )
            } else {
                hideChanges()
                clearLogoOverlayImageView.isHidden = true
            }
            return
        }

        if clearLogoOverlayImageView.image !== resolvedPlayerClearLogoImage {
            clearLogoOverlayImageView.image = resolvedPlayerClearLogoImage
        }
        clearLogoOverlayImageView.isHidden = false
        updatePlayerClearLogoLayout()

        let snapshot = activePostureSnapshot ?? resolvedPostureSnapshot()
        let targetAlpha = resolvedClearLogoTargetAlpha(hudVisible: isHudVisible, isTabletop: snapshot.isDuoTabletop)
        if targetAlpha < 0.01 {
            clearLogoAutoFadeWorkItem?.cancel()
            clearLogoAutoFadeWorkItem = nil
        }

        let changes = {
            self.clearLogoOverlayImageView.alpha = targetAlpha
        }
        if animated && !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(
                withDuration: 0.22,
                delay: 0,
                options: [.allowUserInteraction, .beginFromCurrentState],
                animations: changes
            )
        } else {
            changes()
        }
        if targetAlpha > 0.01 {
            scheduleClearLogoAutoFadeIfNeeded()
        }
    }

    private func selectAudioTrack(_ id: String?) {
        if activeEngineMode == .avplayer {
            avEngine.selectAudioTrack(id)
        } else {
            mpvMetalView.selectAudioTrack(id: id)
        }
        showToast("已切换音轨")
    }

    private func invalidateSubtitleCueRenderCache() {
        cachedSubtitleSourceTag = 0
        cachedSubtitleCueIndex = -1
        cachedSubtitleCueStartMs = -1
        cachedSubtitleCueEndMs = -1
        cachedSubtitleCueIsEmptyGap = false
        cachedSubtitleRenderedText = nil
    }

    private func scheduleDeferredClearLogoLayoutForSubtitleChange() {
        guard !clearLogoSubtitleLayoutRefreshScheduled else { return }
        clearLogoSubtitleLayoutRefreshScheduled = true
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.clearLogoSubtitleLayoutRefreshScheduled = false
            guard !self.isDismissing,
                  !self.clearLogoOverlayImageView.isHidden,
                  self.clearLogoOverlayImageView.alpha > 0.01
            else {
                return
            }
            self.updatePlayerClearLogoLayout()
        }
    }

    private func makeStyledSubtitleAttributedText(_ text: String) -> NSAttributedString {
        let fontSize = CGFloat(PlaybackPreferences.clampSubtitleFontSize(subtitleFontSize))
        let paragraph = NSMutableParagraphStyle()
        paragraph.alignment = .center
        paragraph.lineSpacing = max(2.0, fontSize * 0.14)

        // Pure fill-only attributes: `MarcoOutlinedSubtitleLabel` draws Pass 1 (rounded outer
        // black outline + soft drop shadow) strictly BEHIND Pass 2 (100% solid white fill),
        // completely preventing iOS 17–26 PingFang SC variable-font hollow/wireframe stroke artifacts.
        let attributes: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: fontSize, weight: .semibold),
            .foregroundColor: UIColor.white,
            .paragraphStyle: paragraph,
        ]
        return NSAttributedString(string: text, attributes: attributes)
    }

    public func styledSubtitleAttributedTextForTesting(_ text: String) -> NSAttributedString {
        makeStyledSubtitleAttributedText(text)
    }

    private func applySubtitleBottomOffsetLayout() {
        guard isViewLoaded else { return }
        let snapshot = activePostureSnapshot ?? resolvedPostureSnapshot()
        let isPortraitDeck = shouldUsePortraitHorizontalDeck(
            snapshot: snapshot,
            effectiveSize: view.bounds.size
        )
        let safeOffset = CGFloat(
            DuoPostureLayoutMath.subtitleSafeBottomOffset(
                for: snapshot.metrics,
                safeAreaBottom: Double(view.safeAreaInsets.bottom),
                isHudVisible: isHudVisible && !isAnyInlineAdjustPanelVisible
            )
        )
        let targetBottom = effectiveSubtitleBottomConstant(
            baseSafeOffset: safeOffset,
            isPortraitDeck: isPortraitDeck
        )
        if let subBottom = subtitleBottomConstraint, abs(subBottom.constant - targetBottom) > 0.5 {
            subBottom.constant = targetBottom
            if !subtitleBackdropView.isHidden {
                view.layoutIfNeeded()
                if !clearLogoOverlayImageView.isHidden && clearLogoOverlayImageView.alpha > 0.01 {
                    scheduleDeferredClearLogoLayoutForSubtitleChange()
                }
            }
        }
    }

    private func refreshRenderedSubtitleAppearance() {
        applySubtitleBottomOffsetLayout()
        lastAppliedSubtitleStyleKey = ""
        applyRenderedSubtitleText(lastRenderedSubtitleText)
        if !subtitleBackdropView.isHidden {
            subtitleBackdropView.setNeedsLayout()
            subtitleBackdropView.layoutIfNeeded()
            if !clearLogoOverlayImageView.isHidden && clearLogoOverlayImageView.alpha > 0.01 {
                scheduleDeferredClearLogoLayoutForSubtitleChange()
            }
        }
    }

    private func applyRenderedSubtitleText(_ text: String?) {
        let normalized = (text?.isEmpty == true) ? nil : text
        mpvPipCoordinator.setSubtitleOverlayText(isSubtitleVisible ? normalized : nil)
        let effectiveDisplayText = normalized ?? (isSubtitleAdjustPanelVisible ? "纯净无框字幕预览 · 拖动滑块调整大小与位置" : nil)
        let styleKey = "\(Int(PlaybackPreferences.clampSubtitleFontSize(subtitleFontSize).rounded()))|\(effectiveDisplayText ?? "")"
        if normalized == lastRenderedSubtitleText && styleKey == lastAppliedSubtitleStyleKey {
            if effectiveDisplayText == nil && subtitleBackdropView.isHidden {
                return
            }
            if effectiveDisplayText != nil && !subtitleBackdropView.isHidden {
                return
            }
        }
        lastRenderedSubtitleText = normalized
        lastAppliedSubtitleStyleKey = styleKey
        if let displayText = effectiveDisplayText {
            subtitleLabel.attributedText = makeStyledSubtitleAttributedText(displayText)
            if !playbackSession.isAnyPipActive {
                ensureSubtitleOverlayVisible()
            }
        } else {
            let wasVisible = !subtitleBackdropView.isHidden
            if !subtitleBackdropView.isHidden {
                subtitleBackdropView.isHidden = true
            }
            if subtitleLabel.attributedText != nil || subtitleLabel.text != nil {
                subtitleLabel.attributedText = nil
                subtitleLabel.text = nil
            }
            if wasVisible && !clearLogoOverlayImageView.isHidden && clearLogoOverlayImageView.alpha > 0.01 {
                scheduleDeferredClearLogoLayoutForSubtitleChange()
            }
        }
    }

    private func ensureSubtitleOverlayVisible() {
        let wasHidden = subtitleBackdropView.isHidden
        if subtitleBackdropView.alpha != 1.0 {
            subtitleBackdropView.alpha = 1.0
        }
        if wasHidden {
            subtitleBackdropView.isHidden = false
        }
        if isUsingPortraitHorizontalDeck || subtitleBackdropView.superview === portraitSubtitleDanmakuDeck {
            if portraitSubtitleDanmakuDeck.alpha != 1.0 {
                portraitSubtitleDanmakuDeck.alpha = 1.0
            }
            if portraitSubtitleDanmakuDeck.isHidden {
                portraitSubtitleDanmakuDeck.isHidden = false
            }
        }
        if wasHidden && !clearLogoOverlayImageView.isHidden && clearLogoOverlayImageView.alpha > 0.01 {
            scheduleDeferredClearLogoLayoutForSubtitleChange()
        }
    }

    private func cleanupExternalSubtitleTempFiles() {
        for url in localUtf8FileUrlByKey.values {
            try? FileManager.default.removeItem(at: url)
        }
        localUtf8FileUrlByKey.removeAll()
    }

    private static func externalSubtitleKey(for track: ExternalSubtitleTrack) -> String {
        track.url.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func inferSubtitleTitle(from rawUrl: String, index: Int) -> String {
        let trimmed = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let withoutQuery = trimmed.components(separatedBy: "?").first ?? trimmed
        let withoutFrag = withoutQuery.components(separatedBy: "#").first ?? withoutQuery
        let lastComp = (withoutFrag as NSString).lastPathComponent
        let decoded = lastComp.removingPercentEncoding ?? lastComp
        let clean = decoded.trimmingCharacters(in: .whitespacesAndNewlines)
        if !clean.isEmpty && clean != "/" && !clean.contains("://") {
            return clean
        }
        let ext = (withoutFrag as NSString).pathExtension.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        if !ext.isEmpty && ext.count <= 5 {
            return "外挂字幕 \(index + 1) (\(ext))"
        }
        return "外挂字幕 \(index + 1)"
    }

    private static func externalSubtitleDisplayTitle(for track: ExternalSubtitleTrack, index: Int) -> String {
        let trimmedTitle = track.title.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedLang = track.language.trimmingCharacters(in: .whitespacesAndNewlines)
        let base: String
        if !trimmedTitle.isEmpty {
            base = trimmedTitle
        } else if !trimmedLang.isEmpty {
            base = trimmedLang
        } else {
            base = inferSubtitleTitle(from: track.url, index: index)
        }
        if !trimmedLang.isEmpty && !base.lowercased().contains(trimmedLang.lowercased()) {
            return "\(base) (\(trimmedLang))"
        }
        return base
    }

    private static func inferSubtitleExtension(for track: ExternalSubtitleTrack, rawText: String = "") -> String {
        let fmt = track.format
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: ".", with: "")
        if ["srt", "ass", "ssa", "vtt", "sub", "lrc"].contains(fmt) {
            return fmt
        }
        let withoutQuery = track.url.components(separatedBy: "?").first ?? track.url
        let withoutFrag = withoutQuery.components(separatedBy: "#").first ?? withoutQuery
        let urlExt = (withoutFrag as NSString).pathExtension.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if ["srt", "ass", "ssa", "vtt", "sub", "lrc"].contains(urlExt) {
            return urlExt
        }
        let titleExt = (track.title as NSString).pathExtension.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if ["srt", "ass", "ssa", "vtt", "sub", "lrc"].contains(titleExt) {
            return titleExt
        }
        if rawText.contains("[Script Info]") || rawText.contains("[Events]") || rawText.contains("Dialogue:") {
            return "ass"
        }
        if rawText.trimmingCharacters(in: .whitespacesAndNewlines).uppercased().hasPrefix("WEBVTT") {
            return "vtt"
        }
        return "srt"
    }

    private func clearActiveAiRefinedTempSrt() {
        if let old = activeAiRefinedSrtTempUrl {
            try? FileManager.default.removeItem(at: old)
            activeAiRefinedSrtTempUrl = nil
        }
    }

    private func restoreSubtitleChoice() {
        pendingEmbeddedRestore = false
        switch playbackSession.subtitleChoice {
        case .automatic:
            break
        case .off:
            isSubtitleVisible = false
            isUsingAiRefinedSubtitle = false
        case .embedded(let track, _):
            isSubtitleVisible = true
            lastSelectedSubtitleTrackId = track.id
            pendingEmbeddedRestore = true
            restoreEmbeddedTrackIfReady()
        case .external(let track, let raw, let cues):
            let key = Self.externalSubtitleKey(for: track)
            locallyImportedExternalSubtitles = [track]
            parsedExternalCuesByKey[key] = cues
            rawExternalTextByKey[key] = raw
            activeExternalSubtitleKey = key
            isSubtitleVisible = true
            originalExternalSubtitleRaw = raw
            originalSubtitleCues = cues
            renderTimeSyncedExternalOrAiSubtitle(at: currentPositionMs)
        }
    }

    private func restoreEmbeddedTrackIfReady() {
        guard pendingEmbeddedRestore, let track = playbackSession.matchingSubtitle(in: subtitleTracks) else { return }
        pendingEmbeddedRestore = false
        lastSelectedSubtitleTrackId = track.id
        if !track.isSelected {
            if activeEngineMode == .mpv { mpvMetalView.selectSubtitleTrack(id: track.id) }
            else { avEngine.selectSubtitleTrack(track.id) }
        }
    }

    private func cancelPendingSubtitleSelection() {
        externalSubtitleFetchTask?.cancel()
        externalSubtitleFetchTask = nil
        pendingExternalKey = nil
        pendingEmbeddedRestore = false
        aiSubtitleHuntTask?.cancel()
        aiSubtitleTask?.cancel()
        liveCueRefineTask?.cancel()
        realtimeSubtitleTranslator.cancelDocumentTranslationOnly()
        isRefiningSubtitles = false
        activeLiveCueRawKey = ""
    }

    private func selectSubtitleTrack(_ id: String?, showBannerToast: Bool = true) {
        cancelPendingSubtitleSelection()
        if let id, let track = subtitleTracks.first(where: { $0.id == id }) {
            playbackSession.subtitleChoice = .embedded(track, activeEngineMode)
        } else if id == nil {
            playbackSession.subtitleChoice = .off
        }
        originalSubtitleCues = []
        originalExternalSubtitleRaw = ""
        activeSubtitleReport = nil
        invalidateSubtitleCueRenderCache()
        activeExternalSubtitleKey = nil
        isUsingAiRefinedSubtitle = false
        isAiSubtitleOverwritingIncomplete = false
        clearActiveAiRefinedTempSrt()
        activeMpvSubText = ""
        if let id = id {
            lastSelectedSubtitleTrackId = id
            isSubtitleVisible = true
            subtitleBackdropView.alpha = 1.0
            portraitSubtitleDanmakuDeck.alpha = 1.0
            applyRenderedSubtitleText(nil)
        } else {
            isSubtitleVisible = false
            applyRenderedSubtitleText(nil)
        }

        if !subtitleTracks.isEmpty {
            subtitleTracks = subtitleTracks.map { track in
                MarcoMediaTrack(
                    id: track.id,
                    title: track.title,
                    language: track.language,
                    isSelected: (id != nil && track.id == id),
                    isBitmapSubtitle: track.isBitmapSubtitle,
                    codec: track.codec,
                    isExternal: track.isExternal,
                    externalFilename: track.externalFilename
                )
            }
            playbackSession.subtitleTracks = subtitleTracks
        }

        if activeEngineMode == .avplayer {
            avEngine.setSuppressNativeSubtitleRendering(true, allowNonText: true)
            avEngine.selectSubtitleTrack(id)
        } else {
            mpvMetalView.setSubtitleVisibility(id != nil)
            mpvMetalView.selectSubtitleTrack(id: id)
        }
        refreshHudButtonLabelsOnly()
        refreshAiFloatingButtonAppearance()
        scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
        if showBannerToast {
            showToast(id == nil ? "已关闭字幕" : "已切换字幕")
        }
    }

    private func selectExternalSubtitleTrack(
        _ track: ExternalSubtitleTrack,
        displayIndex: Int,
        showBannerToast: Bool = true
    ) {
        let key = Self.externalSubtitleKey(for: track)
        guard !key.isEmpty else { return }
        // Keep the previous track live until the new document has parsed.
        cancelPendingSubtitleSelection()
        pendingExternalKey = key
        isUsingAiRefinedSubtitle = false
        isAiSubtitleOverwritingIncomplete = false
        clearActiveAiRefinedTempSrt()

        if let cachedCues = parsedExternalCuesByKey[key],
           let cachedRaw = rawExternalTextByKey[key]
        {
            activateCachedExternalSubtitle(
                track: track,
                displayIndex: displayIndex,
                key: key,
                rawText: cachedRaw,
                cues: cachedCues,
                showToastMessage: showBannerToast
            )
            return
        }

        if showBannerToast {
            showToast("正在加载字幕…")
        }
        let fallbackHeaders = playbackSession.currentResolvedHeaders.isEmpty
            ? (currentEpisode()?.headers ?? [:])
            : playbackSession.currentResolvedHeaders
        externalSubtitleFetchTask = Task { [weak self] in
            guard let self = self else { return }
            let loaded = await self.loadAndCacheExternalSubtitle(track: track, fallbackHeaders: fallbackHeaders)
            await MainActor.run {
                guard !Task.isCancelled, !self.isDismissing, self.pendingExternalKey == key else { return }
                guard let loaded = loaded else {
                    self.pendingExternalKey = nil
                    self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
                    if showBannerToast {
                        self.showToast("字幕加载失败，请重试或导入本地字幕")
                    }
                    return
                }
                self.activateCachedExternalSubtitle(
                    track: track,
                    displayIndex: displayIndex,
                    key: loaded.key,
                    rawText: loaded.rawText,
                    cues: loaded.cues,
                    showToastMessage: showBannerToast
                )
            }
        }
    }

    private func activateCachedExternalSubtitle(
        track: ExternalSubtitleTrack,
        displayIndex: Int,
        key: String,
        rawText: String,
        cues: [SubtitleCueItem],
        showToastMessage: Bool
    ) {
        pendingExternalKey = nil
        playbackSession.subtitleChoice = .external(track, rawText, cues)
        activeMpvSubText = ""
        invalidateSubtitleCueRenderCache()
        activeExternalSubtitleKey = key
        isSubtitleVisible = true
        originalExternalSubtitleRaw = rawText
        originalSubtitleCues = cues
        activeSubtitleReport = AiSubtitleRefinementService.analyzeCompleteness(
            cues: cues,
            videoDurationMs: currentDurationMs
        )
        let title = Self.externalSubtitleDisplayTitle(for: track, index: displayIndex)

        if activeEngineMode == .avplayer {
            avEngine.selectSubtitleTrack(nil)
            avEngine.setSuppressNativeSubtitleRendering(true, allowNonText: false)
            hasSuppressedAvNativeSubtitles = true
            lastAvNativeAllowNonText = false
        } else {
            // Parsed text cues are rendered directly by UIKit `subtitleBackdropView`;
            // deselect mpv's subtitle track so libass never parses/rasterizes CJK fonts unnecessarily.
            mpvMetalView.selectSubtitleTrack(id: nil)
            mpvMetalView.setSubtitleVisibility(false)
        }
        // Always render external text subtitles through native CoreText/UIKit `subtitleBackdropView`
        // across both MPV and AVPlayer (mpv text burn-in is transparent with sub-ass-override="strip").
        renderTimeSyncedExternalOrAiSubtitle(at: currentPositionMs)

        refreshHudButtonLabelsOnly()
        refreshAiFloatingButtonAppearance()
        scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
        if showToastMessage {
            showToast("已切换字幕：\(title)")
        }
    }

    private func presentOnlineSubtitleSearchSheet() {
        presentOnlineSubtitleSearchSheet(autoRefineAfterMount: false)
    }

    private func presentOnlineSubtitleSearchSheet(autoRefineAfterMount: Bool) {
        guard !context.isLive else { return }
        cancelHudAutoHide()
        let shouldAutoRefineOnMount = autoRefineAfterMount || isUsingAiRefinedSubtitle
        let modeOnMount: AiSubtitleRefinementMode = isAiSubtitleOverwritingIncomplete ? .overwriteIncomplete : .replaceMatched
        let epName = currentEpisode()?.name ?? ""
        let epBadges = EpisodeScraperService.parseEpisodeBadges(name: epName)
        let isSeries = (currentLine()?.episodes.count ?? 0) > 1
        let resolvedEpisode: Int? = epBadges.episodeNumber ?? (isSeries ? (currentEpisodeIndex + 1) : nil)
        let sheet = OnlineSubtitleSearchSheetViewController(
            store: AppStateStore.shared,
            rawTitle: context.video.title,
            year: context.video.year,
            seasonNumber: epBadges.seasonNumber,
            episodeIndex: resolvedEpisode,
            isPrivateSpace: context.isPrivate
        ) { [weak self] result in
            guard let self = self, !self.isDismissing else { return }
            let key = Self.externalSubtitleKey(for: result.track)
            self.parsedExternalCuesByKey[key] = result.cues
            self.rawExternalTextByKey[key] = result.rawUtf8Text
            self.localUtf8FileUrlByKey[key] = result.localUtf8FileUrl
            self.locallyImportedExternalSubtitles.removeAll { Self.externalSubtitleKey(for: $0) == key }
            self.locallyImportedExternalSubtitles.insert(result.track, at: 0)
            self.availableExternalSubtitles = self.resolvedExternalSubtitlesForCurrentEpisode()
            self.selectExternalSubtitleTrack(result.track, displayIndex: 0, showBannerToast: false)
            self.floatingAiWindowStatusHint = ""
            if shouldAutoRefineOnMount && self.hasUsableAiCredentials() && AppStateStore.shared.isAiLabUnlocked && !self.context.isPrivate {
                self.showToast("已挂载在线字幕，正在实时 AI 精译当前片段…")
                self.triggerAiSubtitleRefinement(mode: modeOnMount, showIntroToast: false)
            } else {
                self.showToast("已挂载在线字幕（\(result.summaryText)）")
            }
        }
        sheet.onDismiss = { [weak self] in
            self?.handlePresentedModalDidDismiss()
        }
        let options = makePostureAwareModalOptions(
            detents: [.medium, .large],
            preferredFormSheetSize: CGSize(width: 480, height: 560),
            sourceView: nil,
            wrapInNavigationController: true
        )
        MarcoModalPresenter.present(sheet, from: self, options: options)
    }

    private func presentLocalSubtitleDocumentPicker() {
        let subtitleTypes: [UTType] = [
            UTType(filenameExtension: "srt"),
            UTType(filenameExtension: "ass"),
            UTType(filenameExtension: "ssa"),
            UTType(filenameExtension: "vtt"),
            .plainText,
        ].compactMap { $0 }
        let picker = UIDocumentPickerViewController(
            forOpeningContentTypes: subtitleTypes.isEmpty ? [.plainText] : subtitleTypes,
            asCopy: false
        )
        picker.delegate = self
        picker.allowsMultipleSelection = false
        present(picker, animated: true)
    }

    public func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let pickedUrl = urls.first else { return }
        let shouldAutoRefineOnMount = isUsingAiRefinedSubtitle
        let modeOnMount: AiSubtitleRefinementMode = isAiSubtitleOverwritingIncomplete ? .overwriteIncomplete : .replaceMatched
        let secured = pickedUrl.startAccessingSecurityScopedResource()
        defer {
            if secured {
                pickedUrl.stopAccessingSecurityScopedResource()
            }
        }
        var coordinatedData: Data?
        var coordErr: NSError?
        NSFileCoordinator().coordinate(readingItemAt: pickedUrl, options: [], error: &coordErr) { coordUrl in
            coordinatedData = try? Data(contentsOf: coordUrl)
        }
        guard let rawData = coordinatedData ?? (try? Data(contentsOf: pickedUrl)), !rawData.isEmpty else {
            showToast("无法读取所选字幕文件")
            return
        }
        let decodedText = SubtitleDocumentCodec.decodeSubtitleData(rawData)
        let cues = SubtitleDocumentCodec.parse(decodedText)
        guard !cues.isEmpty else {
            showToast("字幕格式无法解析，支持 SRT / ASS / SSA / VTT")
            return
        }
        let fileName = pickedUrl.lastPathComponent.trimmingCharacters(in: .whitespacesAndNewlines)
        let displayTitle = fileName.isEmpty ? "本地字幕" : fileName
        let probeTrack = ExternalSubtitleTrack(
            title: displayTitle,
            format: pickedUrl.pathExtension.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
            url: pickedUrl.path
        )
        let ext = Self.inferSubtitleExtension(for: probeTrack, rawText: decodedText)
        let tempUrl = FileManager.default.temporaryDirectory
            .appendingPathComponent("marco_local_sub_\(UUID().uuidString.prefix(12)).\(ext)")
        do {
            try Data(decodedText.utf8).write(to: tempUrl, options: [.atomic])
        } catch {
            showToast("保存本地字幕副本失败")
            return
        }

        let importedTrack = ExternalSubtitleTrack(
            title: displayTitle,
            language: "",
            format: ext,
            url: tempUrl.absoluteString,
            headers: [:],
            isDefault: true
        )
        let key = Self.externalSubtitleKey(for: importedTrack)
        parsedExternalCuesByKey[key] = cues
        rawExternalTextByKey[key] = decodedText
        localUtf8FileUrlByKey[key] = tempUrl
        locallyImportedExternalSubtitles.removeAll { Self.externalSubtitleKey(for: $0) == key }
        locallyImportedExternalSubtitles.insert(importedTrack, at: 0)
        availableExternalSubtitles = resolvedExternalSubtitlesForCurrentEpisode()
        cancelPendingSubtitleSelection()
        isUsingAiRefinedSubtitle = false
        isAiSubtitleOverwritingIncomplete = false
        activateCachedExternalSubtitle(
            track: importedTrack,
            displayIndex: 0,
            key: key,
            rawText: decodedText,
            cues: cues,
            showToastMessage: false
        )
        floatingAiWindowStatusHint = ""
        if shouldAutoRefineOnMount && hasUsableAiCredentials() && AppStateStore.shared.isAiLabUnlocked && !context.isPrivate {
            showToast("已导入字幕：\(displayTitle)，正在启动实时 AI 精译…")
            triggerAiSubtitleRefinement(mode: modeOnMount, showIntroToast: false)
        } else {
            showToast("已导入并启用字幕：\(displayTitle)")
        }
    }

    private func loadAndCacheExternalSubtitle(
        track: ExternalSubtitleTrack,
        fallbackHeaders: [String: String]
    ) async -> (key: String, rawText: String, cues: [SubtitleCueItem])? {
        let key = Self.externalSubtitleKey(for: track)
        guard !key.isEmpty else { return nil }
        if let raw = rawExternalTextByKey[key], let cues = parsedExternalCuesByKey[key] {
            return (key, raw, cues)
        }

        guard let resolved = await cmsClient.resolveExternalSubtitleTrack(track, storage: storage) else {
            return nil
        }
        if Task.isCancelled { return nil }

        let resolvedUrlStr = resolved.url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !resolvedUrlStr.isEmpty else { return nil }

        let rawData: Data
        if resolvedUrlStr.lowercased().hasPrefix("file://"), let fileUrl = URL(string: resolvedUrlStr) {
            guard let fileData = try? Data(contentsOf: fileUrl), !fileData.isEmpty else { return nil }
            rawData = fileData
        } else if resolvedUrlStr.hasPrefix("/") {
            guard let fileData = try? Data(contentsOf: URL(fileURLWithPath: resolvedUrlStr)), !fileData.isEmpty else { return nil }
            rawData = fileData
        } else if let url = URL(string: resolvedUrlStr),
                  let scheme = url.scheme?.lowercased(),
                  scheme == "http" || scheme == "https"
        {
            let subSession = ExternalMediaLibraryDispatcher.sessionFor(allowInvalidCert: resolved.allowInvalidCert)
            var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
            req.httpMethod = "GET"
            let effectiveHeaders = resolved.headers.isEmpty ? fallbackHeaders : resolved.headers
            for (k, v) in effectiveHeaders {
                req.setValue(v, forHTTPHeaderField: k)
            }
            guard let (fetchedData, resp) = try? await subSession.marcoData(for: req),
                  let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
                  !fetchedData.isEmpty
            else { return nil }
            rawData = fetchedData
        } else {
            return nil
        }

        if Task.isCancelled { return nil }
        let decodedText = SubtitleDocumentCodec.decodeSubtitleData(rawData)
        let cues = SubtitleDocumentCodec.parse(decodedText)
        guard !cues.isEmpty else { return nil }

        // UIKit renders the parsed cues directly. Only imports need a local file.
        guard !Task.isCancelled else { return nil }
        parsedExternalCuesByKey[key] = cues
        rawExternalTextByKey[key] = decodedText
        return (key, decodedText, cues)
    }

    // MARK: - AI Precision Subtitle Refinement & Incomplete-Subtitle Direct Overwrite (AI 精译)

    public var isAiRefinedSubtitleActiveForTesting: Bool {
        isUsingAiRefinedSubtitle
    }

    public var isAiSubtitleOverwritingIncompleteForTesting: Bool {
        isAiSubtitleOverwritingIncomplete
    }

    public var subtitleMenuTitlesForTesting: [String] {
        makeDanmuSubtitleMenu().children.map(\.title)
    }

    public func applyAiRefinedSubtitlesForTesting(
        rawSrt: String,
        refinedCues: [SubtitleCueItem],
        overwriteIncomplete: Bool
    ) {
        originalExternalSubtitleRaw = rawSrt
        originalSubtitleCues = SubtitleDocumentCodec.parse(rawSrt)
        activeSubtitleReport = AiSubtitleRefinementService.analyzeCompleteness(
            cues: originalSubtitleCues,
            videoDurationMs: currentDurationMs
        )
        aiRefinedSubtitleCues = refinedCues
        isUsingAiRefinedSubtitle = true
        isAiSubtitleOverwritingIncomplete = overwriteIncomplete
        isSubtitleVisible = true
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
        renderTimeSyncedExternalOrAiSubtitle(at: currentPositionMs)
    }

    private func fetchEpisodeExternalSubtitlesIfNeeded() {
        guard !context.isLive && !context.demoPreviewMode else { return }
        let tracks = resolvedExternalSubtitlesForCurrentEpisode()
        availableExternalSubtitles = tracks
        scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
        guard !tracks.isEmpty, pendingExternalKey == nil,
              case .automatic = playbackSession.subtitleChoice else { return }

        let sig = tracks.map { "\($0.url)|\($0.isDefault ? "1" : "0")" }.joined(separator: ";;")
        if sig == lastFetchedExternalSubtitleSignature && externalSubtitleFetchTask != nil {
            return
        }
        lastFetchedExternalSubtitleSignature = sig

        let fallbackHeaders = playbackSession.currentResolvedHeaders.isEmpty
            ? (currentEpisode()?.headers ?? [:])
            : playbackSession.currentResolvedHeaders
        let prioritized: [(index: Int, track: ExternalSubtitleTrack)] = {
            let defaults = tracks.enumerated().filter { $0.element.isDefault }.map { (index: $0.offset, track: $0.element) }
            let others = tracks.enumerated().filter { !$0.element.isDefault }.map { (index: $0.offset, track: $0.element) }
            return defaults + others
        }()

        externalSubtitleFetchTask?.cancel()
        externalSubtitleFetchTask = Task { [weak self] in
            guard let self = self else { return }
            for item in prioritized {
                guard !Task.isCancelled, !self.isDismissing, self.isSubtitleVisible,
                      self.pendingExternalKey == nil, case .automatic = self.playbackSession.subtitleChoice else { return }
                if self.subtitleTracks.contains(where: {
                    $0.isSelected && $0.isExternal && $0.externalFilename == item.track.url
                }) { return }
                let hasSelectedTrack = self.subtitleTracks.contains(where: { $0.isSelected })
                guard !hasSelectedTrack || (self.activeEngineMode == .mpv && item.track.isDefault) else { return }
                guard let loaded = await self.loadAndCacheExternalSubtitle(
                    track: item.track, fallbackHeaders: fallbackHeaders
                ) else { continue }
                guard !Task.isCancelled, !self.isDismissing, self.isSubtitleVisible,
                      self.pendingExternalKey == nil, case .automatic = self.playbackSession.subtitleChoice else { return }
                if self.subtitleTracks.contains(where: { $0.isSelected }),
                   !(self.activeEngineMode == .mpv && item.track.isDefault) { return }
                self.activateCachedExternalSubtitle(
                    track: item.track, displayIndex: item.index, key: loaded.key, rawText: loaded.rawText,
                    cues: loaded.cues, showToastMessage: false
                )
                guard let report = self.activeSubtitleReport else { return }
                let aiCfg = self.storage.aiConfig()
                if AppStateStore.shared.isAiLabUnlocked
                    && aiCfg.enabled && aiCfg.subtitleTranslateEnabled && !self.context.isPrivate
                    && self.activeExternalSubtitleKey == loaded.key
                    && self.hasUsableAiCredentials()
                {
                    if report.isIncomplete && aiCfg.autoOverwriteIncompleteSubtitles {
                        self.showToast("检测到残缺字幕，已自动启动 AI 精译覆盖")
                        self.triggerAiSubtitleRefinement(mode: .overwriteIncomplete, showIntroToast: false)
                    } else if aiCfg.subtitleRefinementMode == .alwaysRefine {
                        self.triggerAiSubtitleRefinement(mode: .alwaysRefine, showIntroToast: false)
                    }
                }
                return
            }
        }
    }

    private func hasUsableAiCredentials() -> Bool {
        AppStateStore.shared.hasUsableAiCredentials()
    }

    private func ensureAiSubtitleConfigEnabledIfCredsReady() -> AiConfig {
        var cfg = storage.aiConfig()
        guard AppStateStore.shared.isAiLabUnlocked && AppStateStore.shared.hasUsableAiCredentials() else {
            return cfg
        }
        var changed = false
        if !cfg.enabled {
            cfg.enabled = true
            changed = true
        }
        if !cfg.subtitleTranslateEnabled {
            cfg.subtitleTranslateEnabled = true
            changed = true
        }
        let activeInstance = AppStateStore.shared.aiService.activeProviderInstance()
        if cfg.activeProfileId.isEmpty && !activeInstance.id.isEmpty {
            cfg.activeProfileId = activeInstance.id
            changed = true
        }
        if changed {
            storage.saveAiConfig(cfg)
            NotificationCenter.default.post(name: .marcoStateDidChange, object: AppStateStore.shared)
        }
        return cfg
    }

    private func triggerAiSubtitleRefinement(mode: AiSubtitleRefinementMode, showIntroToast: Bool = true) {
        guard !context.isLive else { return }
        if context.isPrivate {
            showToast("隐私空间已硬性禁用外部 AI 精译请求")
            return
        }
        guard AppStateStore.shared.isAiLabUnlocked else {
            pendingAiQuickAction = .startSubtitleRefinement(mode)
            promptAiLabPasscodeInPlayer(pendingAction: .startSubtitleRefinement(mode))
            return
        }
        guard hasUsableAiCredentials() else {
            showToast("请先配置 AI 模型（API Key / OAuth / 本地模型），保存后自动开始精译")
            presentAiConfigurationSubpageInPlayer(pendingAction: .startSubtitleRefinement(mode))
            return
        }
        let aiCfg = ensureAiSubtitleConfigEnabledIfCredsReady()
        consecutiveLiveAiSubtitleErrors = 0
        floatingAiWindowStatusHint = ""

        // Ensure real-time AI subtitle state is ALWAYS armed first (never abort before enabling live listening!).
        let isOverwrite = (mode == .overwriteIncomplete)
        clearActiveAiRefinedTempSrt()
        isSubtitleVisible = true
        isUsingAiRefinedSubtitle = true
        isAiSubtitleOverwritingIncomplete = isOverwrite
        aiSubtitleDisplayStyle = aiCfg.subtitleDisplayStyle
        invalidateSubtitleCueRenderCache()

        // Ensure an embedded text subtitle track or cached external track is selected if available;
        // if zero soft tracks exist right now, launch a quiet background auto-hunt WITHOUT hijacking into a modal search sheet!
        var needsBackgroundSubtitleAutoHunt = false
        if originalExternalSubtitleRaw.isEmpty || originalSubtitleCues.isEmpty {
            let textEmbeddedTracks = subtitleTracks.filter { !$0.isBitmapSubtitle }
            if !textEmbeddedTracks.isEmpty {
                if !textEmbeddedTracks.contains(where: \.isSelected),
                   let preferred = textEmbeddedTracks.first
                {
                    selectSubtitleTrack(preferred.id, showBannerToast: false)
                }
            } else if activeExternalSubtitleKey == nil,
                      let firstExternal = availableExternalSubtitles.first
            {
                selectExternalSubtitleTrack(firstExternal, displayIndex: 0, showBannerToast: false)
                // Restore armed AI state after external track selection
                isUsingAiRefinedSubtitle = true
                isAiSubtitleOverwritingIncomplete = isOverwrite
            } else if textEmbeddedTracks.isEmpty && availableExternalSubtitles.isEmpty && activeMpvSubText.isEmpty {
                needsBackgroundSubtitleAutoHunt = true
            }
        }

        // Surface unobtrusive floating AI pill (or update open floating window) so live bilingual transcript & controls stay 1-tap away
        syncFloatingAiWindowTelemetry(force: true)
        if floatingAiWindowView.isHidden {
            floatingAiWindowView.presentFloating(mode: .collapsedPill, tab: .liveTranslate, autoRunInitialTabAction: false, animated: true)
        }

        // External SRT/VTT/ASS cues: run seek-responsive playhead-anchored sliding-window AI 精译
        // (`priorityPositionMs: priorityPosMs` first urgent 6-cue window renders in ~1–2s, dynamically re-anchoring on seek!).
        if !originalExternalSubtitleRaw.isEmpty && !originalSubtitleCues.isEmpty {
            isRefiningSubtitles = true
            refreshHudButtonLabelsOnly()
            refreshAiFloatingButtonAppearance()
            scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle, .aiFloating])
            syncFloatingAiWindowTelemetry(force: true)
            if showIntroToast {
                showToast(isOverwrite ? "AI 实时精译正在优先覆盖当前片段…" : "AI 实时双语精译已启动（优先当前时间轴）…")
            }
            let rawText = originalExternalSubtitleRaw
            let workTitle = context.video.title
            let epName = currentEpisode()?.name ?? ""
            let style = aiSubtitleDisplayStyle
            let durMs = currentDurationMs
            let priorityPosMs = currentPositionMs
            let isPriv = context.isPrivate
            aiSubtitleTask?.cancel()
            startSlidingWindowDocumentRefinement(
                rawText: rawText,
                workTitle: workTitle,
                episodeName: epName,
                mode: mode,
                style: style,
                videoDurationMs: durMs,
                priorityPositionMs: priorityPosMs,
                isPrivateSpace: isPriv,
                showIntroToast: showIntroToast
            )
            return
        }

        // Embedded / live-streamed subtitle track mode: non-cancelling real-time AI cue queue is now live!
        refreshHudButtonLabelsOnly()
        refreshAiFloatingButtonAppearance()
        scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle, .aiFloating])
        if !activeMpvSubText.isEmpty {
            refineCurrentEmbeddedSubtitleImmediately(activeMpvSubText)
        } else if needsBackgroundSubtitleAutoHunt {
            floatingAiWindowStatusHint = "正在后台自动匹配外挂字幕轨并衔接实时精译…"
            syncFloatingAiWindowTelemetry(force: true)
            if showIntroToast {
                showToast("已开启 AI 实时精译，正在后台自动匹配外挂字幕轨…")
            }
            triggerAiSmartSubtitleHunt(autoTriggeredFromRealtimeToggle: true)
            return
        }
        syncFloatingAiWindowTelemetry(force: true)
        if showIntroToast {
            showToast(isOverwrite ? "已开启 AI 残缺字幕实时覆盖" : "已开启 AI 实时双语精译（边播边译）")
        }
    }

    private func startSlidingWindowDocumentRefinement(
        rawText: String,
        workTitle: String,
        episodeName: String,
        mode: AiSubtitleRefinementMode,
        style: AiSubtitleDisplayStyle,
        videoDurationMs: Int64,
        priorityPositionMs: Int64,
        isPrivateSpace: Bool,
        showIntroToast: Bool
    ) {
        realtimeSubtitleTranslator.startDocumentSlidingWindowTranslation(
            rawSubtitle: rawText,
            workTitle: workTitle,
            episodeName: episodeName,
            mode: mode,
            style: style,
            videoDurationMs: videoDurationMs,
            initialPlayheadMs: priorityPositionMs,
            polishWhenAllCjk: true,
            urgentBatchSize: 6,
            lookaheadBatchSize: 14,
            isPrivateSpace: isPrivateSpace,
            onBatchProgress: { [weak self] completedCount, totalCount, partialCues in
                Task { @MainActor [weak self] in
                    guard let self = self, self.isUsingAiRefinedSubtitle else { return }
                    self.aiRefinedSubtitleCues = partialCues
                    self.floatingAiWindowStatusHint = "实时滑窗精译中（\(completedCount)/\(totalCount) 句，拖动进度条自动跟随）"
                    self.invalidateSubtitleCueRenderCache()
                    self.renderTimeSyncedExternalOrAiSubtitle(at: self.currentPositionMs)
                    self.syncFloatingAiWindowTelemetry(force: true)
                }
            },
            onCompleted: { [weak self] result in
                Task { @MainActor [weak self] in
                    guard let self = self, self.isUsingAiRefinedSubtitle else { return }
                    self.aiRefinedSubtitleCues = result.cues
                    self.activeSubtitleReport = result.report
                    self.isRefiningSubtitles = false
                    self.floatingAiWindowStatusHint = "本集双语精译已完成（共 \(result.refinedCount) 句）"
                    self.invalidateSubtitleCueRenderCache()
                    self.refreshHudButtonLabelsOnly()
                    self.refreshAiFloatingButtonAppearance()
                    self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle, .aiFloating])
                    self.renderTimeSyncedExternalOrAiSubtitle(at: self.currentPositionMs)
                    self.syncFloatingAiWindowTelemetry(force: true)
                    if result.refinedCount > 0 && showIntroToast {
                        self.showToast("AI 实时双语精译已完成（共 \(result.refinedCount) 条）")
                    }
                }
            },
            onFailed: { [weak self] error in
                Task { @MainActor [weak self] in
                    guard let self = self else { return }
                    self.isRefiningSubtitles = false
                    if self.aiRefinedSubtitleCues.isEmpty {
                        self.isUsingAiRefinedSubtitle = false
                        self.isAiSubtitleOverwritingIncomplete = false
                    }
                    let msg = AiService.redactSecret(error.localizedDescription)
                    self.floatingAiWindowStatusHint = "精译暂停：\(msg)"
                    self.invalidateSubtitleCueRenderCache()
                    self.refreshHudButtonLabelsOnly()
                    self.refreshAiFloatingButtonAppearance()
                    self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle, .aiFloating])
                    self.syncFloatingAiWindowTelemetry(force: true)
                    self.showToast("AI 精译异常：\(msg)")
                }
            }
        )
    }

    private func refineCurrentEmbeddedSubtitleImmediately(_ cleanedText: String) {
        let normalized = RealtimeAiSubtitleTranslator.normalizeCueText(cleanedText)
        guard !normalized.isEmpty, isUsingAiRefinedSubtitle, isSubtitleVisible, !context.isPrivate else { return }

        activeLiveCueRawKey = normalized
        floatingAiWindowStatusHint = ""

        // 0ms synchronous cache hit if this dialogue line was already translated
        if let hit = realtimeSubtitleTranslator.cachedLiveDelivery(
            for: normalized,
            timestampMs: currentPositionMs,
            style: aiSubtitleDisplayStyle
        ) {
            applyRenderedSubtitleText(hit.renderedText)
            return
        }

        // Display original text immediately while non-cancelling async micro-batch translator runs
        applyRenderedSubtitleText(normalized)
        let workTitle = context.video.title
        let epName = currentEpisode()?.name ?? ""
        let mode: AiSubtitleRefinementMode = isAiSubtitleOverwritingIncomplete ? .overwriteIncomplete : .replaceMatched
        let style = aiSubtitleDisplayStyle
        let posMs = currentPositionMs
        let isPriv = context.isPrivate

        _ = realtimeSubtitleTranslator.enqueueLiveCue(
            rawText: normalized,
            timestampMs: posMs,
            workTitle: workTitle,
            episodeName: epName,
            mode: mode,
            style: style,
            polishCjkWhenOverwriteMode: true,
            isPrivateSpace: isPriv,
            onDelivered: { [weak self] delivery in
                Task { @MainActor [weak self] in
                    guard let self = self, !self.isDismissing else { return }
                    self.consecutiveLiveAiSubtitleErrors = 0
                    self.syncFloatingAiWindowTelemetry(force: false)
                    guard self.isSubtitleVisible,
                          self.isUsingAiRefinedSubtitle,
                          self.activeLiveCueRawKey == delivery.normalizedKey
                    else { return }
                    let rendered = delivery.renderedText.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !rendered.isEmpty {
                        self.applyRenderedSubtitleText(rendered)
                    }
                }
            },
            onError: { [weak self] error in
                Task { @MainActor [weak self] in
                    self?.handleLiveAiSubtitleRefinementError(
                        error,
                        fallbackOriginalText: normalized,
                        expectedRawKey: normalized
                    )
                }
            }
        )
    }

    private func handleLiveAiSubtitleRefinementError(
        _ error: Error,
        fallbackOriginalText: String,
        expectedRawKey: String
    ) {
        // Always fall back immediately to showing original subtitle text so subtitles never vanish.
        if activeLiveCueRawKey == expectedRawKey,
           isSubtitleVisible,
           !fallbackOriginalText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        {
            applyRenderedSubtitleText(fallbackOriginalText)
        }

        let redacted = AiService.redactSecret(error.localizedDescription)
        let lower = redacted.lowercased()
        let isHardAuthOrConfigError: Bool = {
            if !AppStateStore.shared.isAiLabUnlocked { return true }
            if lower.contains("401")
                || lower.contains("403")
                || lower.contains("鉴权失败")
                || lower.contains("api key")
                || lower.contains("口令")
                || lower.contains("未解锁")
                || lower.contains("未启用")
                || lower.contains("尚未启用")
                || lower.contains("未配置")
                || lower.contains("请先")
                || lower.contains("预算")
                || lower.contains("隐私空间")
                || lower.contains("过期")
                || lower.contains("unauthorized")
                || lower.contains("forbidden")
            {
                return true
            }
            return false
        }()

        if isHardAuthOrConfigError {
            consecutiveLiveAiSubtitleErrors = 0
            isUsingAiRefinedSubtitle = false
            isAiSubtitleOverwritingIncomplete = false
            isRefiningSubtitles = false
            floatingAiWindowStatusHint = "已停止：\(redacted)"
            refreshHudButtonLabelsOnly()
            refreshAiFloatingButtonAppearance()
            scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle, .aiFloating])
            syncFloatingAiWindowTelemetry(force: true)
            let detail = redacted.isEmpty ? "请检查 AI 实验室口令与模型凭据" : redacted
            showToast("已自动关闭 AI 实时精译：\(detail)")
            return
        }

        consecutiveLiveAiSubtitleErrors += 1
        let now = CACurrentMediaTime()
        if consecutiveLiveAiSubtitleErrors >= 3 {
            consecutiveLiveAiSubtitleErrors = 0
            isUsingAiRefinedSubtitle = false
            isAiSubtitleOverwritingIncomplete = false
            isRefiningSubtitles = false
            floatingAiWindowStatusHint = "连续失败 3 次已暂停：\(redacted)"
            refreshHudButtonLabelsOnly()
            refreshAiFloatingButtonAppearance()
            scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle, .aiFloating])
            syncFloatingAiWindowTelemetry(force: true)
            let detail = redacted.isEmpty ? "服务或网络持续异常" : redacted
            showToast("AI 实时精译连续失败 3 次已自动暂停：\(detail)")
            return
        }

        if now - lastLiveAiSubtitleErrorToastAt >= 8.0 {
            lastLiveAiSubtitleErrorToastAt = now
            let detail = redacted.isEmpty ? "网络波动，已保留原字幕" : redacted
            showToast("AI 字幕精译暂时异常（已保留原字幕）：\(detail)")
        }
    }

    private func restoreOriginalMatchedSubtitle() {
        aiSubtitleTask?.cancel()
        liveCueRefineTask?.cancel()
        realtimeSubtitleTranslator.cancelDocumentTranslationOnly()
        consecutiveLiveAiSubtitleErrors = 0
        floatingAiWindowStatusHint = ""
        isRefiningSubtitles = false
        isUsingAiRefinedSubtitle = false
        isAiSubtitleOverwritingIncomplete = false
        clearActiveAiRefinedTempSrt()
        isSubtitleVisible = true
        if let extKey = activeExternalSubtitleKey,
           let idx = availableExternalSubtitles.firstIndex(where: { Self.externalSubtitleKey(for: $0) == extKey }),
           let cues = parsedExternalCuesByKey[extKey],
           let rawText = rawExternalTextByKey[extKey]
        {
            activateCachedExternalSubtitle(
                track: availableExternalSubtitles[idx],
                displayIndex: idx,
                key: extKey,
                rawText: rawText,
                cues: cues,
                showToastMessage: false
            )
        } else if activeEngineMode == .mpv {
            if let savedId = lastSelectedSubtitleTrackId {
                mpvMetalView.selectSubtitleTrack(id: savedId)
            } else {
                mpvMetalView.setSubtitleVisibility(true)
            }
            if !activeMpvSubText.isEmpty {
                applyRenderedSubtitleText(activeMpvSubText)
            }
        } else if activeEngineMode == .avplayer {
            if let savedId = lastSelectedSubtitleTrackId {
                avEngine.setSuppressNativeSubtitleRendering(true, allowNonText: true)
                hasSuppressedAvNativeSubtitles = true
                lastAvNativeAllowNonText = true
                avEngine.selectSubtitleTrack(savedId)
            } else if !originalSubtitleCues.isEmpty {
                avEngine.setSuppressNativeSubtitleRendering(true, allowNonText: false)
                hasSuppressedAvNativeSubtitles = true
                lastAvNativeAllowNonText = false
            } else {
                avEngine.setSuppressNativeSubtitleRendering(true, allowNonText: true)
                hasSuppressedAvNativeSubtitles = true
                lastAvNativeAllowNonText = true
            }
        }
        invalidateSubtitleCueRenderCache()
        refreshHudButtonLabelsOnly()
        refreshAiFloatingButtonAppearance()
        scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle, .aiFloating])
        renderTimeSyncedExternalOrAiSubtitle(at: currentPositionMs)
        syncFloatingAiWindowTelemetry(force: true)
        showToast("已恢复原始匹配字幕")
    }

    private func applyAiSubtitleDisplayStyle(_ style: AiSubtitleDisplayStyle) {
        aiSubtitleDisplayStyle = style
        var next = storage.aiConfig()
        next.subtitleDisplayStyle = style
        storage.saveAiConfig(next)
        NotificationCenter.default.post(name: .marcoStateDidChange, object: AppStateStore.shared)
        invalidateSubtitleCueRenderCache()
        refreshHudButtonLabelsOnly()
        refreshAiFloatingButtonAppearance()
        scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle, .aiFloating])
        syncFloatingAiWindowTelemetry(force: true)
        if isUsingAiRefinedSubtitle && aiRefinedSubtitleCues.isEmpty && !activeMpvSubText.isEmpty {
            refineCurrentEmbeddedSubtitleImmediately(activeMpvSubText)
        } else {
            renderTimeSyncedExternalOrAiSubtitle(at: currentPositionMs)
        }
        showToast("精译样式：\(style.title)")
    }

    private func renderTimeSyncedExternalOrAiSubtitle(at positionMs: Int64) {
        guard isSubtitleVisible else {
            invalidateSubtitleCueRenderCache()
            applyRenderedSubtitleText(nil)
            return
        }
        let activeCues: [SubtitleCueItem]
        let sourceTag: Int
        if isUsingAiRefinedSubtitle && !aiRefinedSubtitleCues.isEmpty {
            activeCues = aiRefinedSubtitleCues
            sourceTag = 1
        } else if activeExternalSubtitleKey != nil && !originalSubtitleCues.isEmpty {
            activeCues = originalSubtitleCues
            sourceTag = 2
        } else {
            return
        }
        if let cue = SubtitleDocumentCodec.activeCue(in: activeCues, at: positionMs) {
            let rawRendered = isUsingAiRefinedSubtitle ? cue.renderedText(style: aiSubtitleDisplayStyle) : cue.text
            let cleaned = SubtitleDocumentCodec.stripMarkup(rawRendered)
            if cachedSubtitleSourceTag == sourceTag
                && !cachedSubtitleCueIsEmptyGap
                && cachedSubtitleCueIndex == cue.index
                && cachedSubtitleCueStartMs == cue.startMs
                && cachedSubtitleCueEndMs == cue.endMs
                && cachedSubtitleRenderedText == cleaned
            {
                return
            }
            cachedSubtitleSourceTag = sourceTag
            cachedSubtitleCueIsEmptyGap = false
            cachedSubtitleCueIndex = cue.index
            cachedSubtitleCueStartMs = cue.startMs
            cachedSubtitleCueEndMs = cue.endMs
            cachedSubtitleRenderedText = cleaned
            applyRenderedSubtitleText(cleaned.isEmpty ? nil : cleaned)
            return
        }
        if cachedSubtitleSourceTag == sourceTag && cachedSubtitleCueIsEmptyGap {
            return
        }
        cachedSubtitleSourceTag = sourceTag
        cachedSubtitleCueIsEmptyGap = true
        cachedSubtitleCueIndex = -1
        cachedSubtitleCueStartMs = -1
        cachedSubtitleCueEndMs = -1
        cachedSubtitleRenderedText = nil
        applyRenderedSubtitleText(nil)
    }

    // MARK: - Floating AI Button Hub (Liquid Glass UIMenu), Non-Modal Floating Window & Practical AI Suite

    private func refreshAiFloatingButtonAppearance() {
        let active = isUsingAiRefinedSubtitle || isRefiningSubtitles || !floatingAiWindowView.isHidden
        aiFloatingButton.applyLiquidGlassCircleAppearance(isAccent: active)
        aiFloatingButton.updateCompactVerticalBadgeTint(active ? MarcoColors.accentTint : .white)
    }

    private func makeAiFloatingMenu() -> UIMenu {
        if context.isPrivate {
            let blockedAction = UIAction(
                title: "隐私空间已硬性禁用 AI 联网请求",
                image: MarcoSymbols.image("lock.shield", pointSize: 14),
                attributes: .disabled
            ) { _ in }
            return UIMenu(
                title: "AI 观影与实时精译",
                image: MarcoSymbols.image("sparkles", pointSize: 14),
                children: [blockedAction]
            )
        }

        let isUnlocked = AppStateStore.shared.isAiLabUnlocked
        let hasCreds = hasUsableAiCredentials()

        var primaryActions: [UIMenuElement] = []

        // 1. Primary 1-Tap Non-Modal Floating AI Companion Window
        let floatingOpenTitle = floatingAiWindowView.isHidden
            ? "打开 AI 伴看悬浮窗（可拖拽/展开/收纳）"
            : (floatingAiWindowView.displayMode == .collapsedPill ? "展开 AI 伴看悬浮窗" : "收起 AI 伴看悬浮窗为胶囊")
        let floatingWindowAction = UIAction(
            title: floatingOpenTitle,
            image: MarcoSymbols.image("macwindow.on.rectangle", pointSize: 14)
        ) { [weak self] _ in
            guard let self = self else { return }
            if !self.floatingAiWindowView.isHidden && self.floatingAiWindowView.displayMode != .collapsedPill {
                self.floatingAiWindowView.collapseToEdgePill(animated: true)
                self.refreshAiFloatingButtonAppearance()
            } else {
                self.runAiGuardedAction(.openFloatingAiWindow(.liveTranslate, false))
            }
        }
        primaryActions.append(floatingWindowAction)

        // 2. Real-Time AI Bilingual Subtitle Toggle
        if isUsingAiRefinedSubtitle {
            let stopAction = UIAction(
                title: "关闭 AI 实时双语精译（恢复原字幕）",
                image: MarcoSymbols.image("arrow.uturn.backward", pointSize: 14),
                attributes: .destructive
            ) { [weak self] _ in
                self?.restoreOriginalMatchedSubtitle()
            }
            primaryActions.append(stopAction)
        } else {
            let startTitle = isRefiningSubtitles ? "实时 AI 精译运行中…" : "一键开启 AI 实时双语精译（边播边译）"
            let startAction = UIAction(
                title: startTitle,
                image: MarcoSymbols.image("wand.and.stars", pointSize: 14)
            ) { [weak self] _ in
                self?.runAiGuardedAction(.startSubtitleRefinement(.replaceMatched))
            }
            primaryActions.append(startAction)

            let overwriteTitle: String = {
                if let report = activeSubtitleReport, report.isIncomplete {
                    return "AI 精译覆盖残缺/机翻字幕（检测到残缺）"
                }
                return "AI 精译覆盖残缺/机翻字幕"
            }()
            let overwriteAction = UIAction(
                title: overwriteTitle,
                image: MarcoSymbols.image("doc.text.magnifyingglass", pointSize: 14)
            ) { [weak self] _ in
                self?.runAiGuardedAction(.startSubtitleRefinement(.overwriteIncomplete))
            }
            primaryActions.append(overwriteAction)
        }

        // 3. Direct 1-Tap Floating Companion Tabs (Never Full-Screen Modals!)
        let sceneGuideAction = UIAction(
            title: "AI 实时片段解读与无剧透前情（悬浮）",
            image: MarcoSymbols.image("sparkles.tv", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openFloatingAiWindow(.sceneGuide, true))
        }
        primaryActions.append(sceneGuideAction)

        let moodCuratorAction = UIAction(
            title: "AI 情绪策展与同款片单（悬浮即播）",
            image: MarcoSymbols.image("film.stack", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openFloatingAiWindow(.moodCurator, true))
        }
        primaryActions.append(moodCuratorAction)

        let watchQaAction = UIAction(
            title: "AI 沉浸观影问答与台词梗科普（悬浮）",
            image: MarcoSymbols.image("bubble.left.and.text.bubble.right", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openFloatingAiWindow(.watchQA, false))
        }
        primaryActions.append(watchQaAction)

        let doctorAction = UIAction(
            title: "AI 播放排障与一键修复（悬浮）",
            image: MarcoSymbols.image("stethoscope", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openFloatingAiWindow(.diagnostics, true))
        }
        primaryActions.append(doctorAction)

        // 4. Smart Danmaku / External Subtitle Hunter & Bilingual Display Style Submenus
        let styleActions = AiSubtitleDisplayStyle.allCases.map { style in
            UIAction(
                title: style.title,
                state: aiSubtitleDisplayStyle == style ? .on : .off
            ) { [weak self] _ in
                self?.applyAiSubtitleDisplayStyle(style)
            }
        }
        let styleMenu = UIMenu(
            title: "精译样式：\(aiSubtitleDisplayStyle.title)",
            image: MarcoSymbols.image("captions.bubble", pointSize: 14),
            children: styleActions
        )

        let danmuHuntAction = UIAction(
            title: "AI 智能找弹幕并挂载",
            image: MarcoSymbols.image("captions.bubble.fill", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.huntAndMountDanmu)
        }
        let subtitleHuntAction = UIAction(
            title: "无内置字幕？AI 搜挂在线字幕并精译",
            image: MarcoSymbols.image("text.magnifyingglass", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.huntAndRefineSubtitle)
        }
        let huntSubmenu = UIMenu(
            title: "AI 智能找弹幕 / 外挂字幕",
            image: MarcoSymbols.image("magnifyingglass.circle", pointSize: 14),
            children: [danmuHuntAction, subtitleHuntAction]
        )

        primaryActions.append(styleMenu)
        primaryActions.append(huntSubmenu)

        let primaryGroup = UIMenu(title: "", options: .displayInline, children: primaryActions)

        let labActionTitle: String
        let labSymbol: String
        if !isUnlocked {
            labActionTitle = "解锁 AI 实验室（需 Ed25519 口令）"
            labSymbol = "key.fill"
        } else if !hasCreds {
            labActionTitle = "配置 AI 模型 / API Key / OAuth（未配置）"
            labSymbol = "slider.horizontal.3"
        } else {
            let instanceName = AppStateStore.shared.aiService.activeProviderInstance().name
            let cleanName = instanceName.trimmingCharacters(in: .whitespacesAndNewlines)
            labActionTitle = cleanName.isEmpty ? "AI 实验室与模型配置" : "AI 实验室配置（\(cleanName)）"
            labSymbol = "sparkles"
        }

        let configSubpageAction = UIAction(
            title: "AI 模型与账号配置",
            image: MarcoSymbols.image("slider.horizontal.3", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openAiConfigSubpage)
        }
        let featuresSubpageAction = UIAction(
            title: "AI 智能功能中心",
            image: MarcoSymbols.image("wand.and.stars", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openAiFeaturesSubpage)
        }
        let sourceWorkshopAction = UIAction(
            title: "AI 多格式造源工坊",
            image: MarcoSymbols.image("wrench.and.screwdriver", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openAiSourceWorkshop)
        }
        let labPortalAction = UIAction(
            title: "AI 观影实验室门户",
            image: MarcoSymbols.image("sparkles", pointSize: 14)
        ) { [weak self] _ in
            self?.runAiGuardedAction(.openLabSettings)
        }

        let labSubmenu = UIMenu(
            title: labActionTitle,
            image: MarcoSymbols.image(labSymbol, pointSize: 14),
            children: [
                configSubpageAction,
                featuresSubpageAction,
                sourceWorkshopAction,
                labPortalAction,
            ]
        )

        return UIMenu(
            title: "AI 观影伴侣与实时精译",
            image: MarcoSymbols.image("sparkles", pointSize: 14),
            children: [primaryGroup, labSubmenu]
        )
    }

    private func runAiGuardedAction(_ action: PendingAiQuickAction) {
        guard !context.isLive else { return }
        if context.isPrivate {
            showToast("隐私空间已硬性禁用外部 AI 联网请求")
            return
        }
        // Step 1 — Strict Layer 1: Ed25519 Passcode Gate
        if !AppStateStore.shared.isAiLabUnlocked {
            pendingAiQuickAction = action
            promptAiLabPasscodeInPlayer(pendingAction: action)
            return
        }
        if action.isLabNavigationAction {
            pendingAiQuickAction = nil
            executePendingAiQuickAction(action)
            return
        }
        // Step 2 — Layer 2: Multi-instance API Key / OAuth / Local Credential Gate
        guard hasUsableAiCredentials() else {
            switch action {
            case .startSubtitleRefinement:
                showToast("请先配置 AI 模型（API Key / OAuth / 本地模型），保存后自动开始实时精译")
            case .huntAndMountDanmu:
                showToast("请先配置 AI 模型（API Key / OAuth / 本地模型），保存后自动启动智能找弹幕")
            case .huntAndRefineSubtitle:
                showToast("请先配置 AI 模型（API Key / OAuth / 本地模型），保存后自动启动智能找字幕")
            case .openCompanionPanel, .openFloatingAiWindow:
                showToast("请先配置 AI 模型（API Key / OAuth / 本地模型），保存后自动展开 AI 伴看悬浮窗")
            case .openLabSettings, .openAiConfigSubpage, .openAiFeaturesSubpage, .openAiSourceWorkshop:
                break
            }
            presentAiConfigurationSubpageInPlayer(pendingAction: action)
            return
        }
        // Step 3 — Execute action immediately
        pendingAiQuickAction = nil
        executePendingAiQuickAction(action)
    }

    private func promptAiLabPasscodeInPlayer(pendingAction: PendingAiQuickAction) {
        cancelHudAutoHide()
        let alert = UIAlertController(
            title: "解锁 AI 观影实验室（Ed25519）",
            message: "请输入官方签发的 MMAILAB1.<payload>.<signature> 离线口令。验签通过后即可配置自有 API Key 或 OAuth 订阅。",
            preferredStyle: .alert
        )
        alert.addTextField { field in
            field.placeholder = "MMAILAB1..."
            field.autocapitalizationType = .none
            field.autocorrectionType = .no
            field.clearButtonMode = .whileEditing
        }
        alert.addAction(UIAlertAction(title: "取消", style: .cancel) { [weak self] _ in
            self?.pendingAiQuickAction = nil
            self?.scheduleHudAutoHide()
        })
        alert.addAction(UIAlertAction(title: "验签解锁", style: .default) { [weak self, weak alert] _ in
            guard let self = self else { return }
            let token = alert?.textFields?.first?.text ?? ""
            switch AppStateStore.shared.unlockAiLab(passcode: token) {
            case .success(let claims):
                MarcoHaptics.success()
                self.refreshAiFloatingButtonAppearance()
                self.scheduleLegacyMenuUpdateIfNeeded([.aiFloating, .danmuSubtitle])
                self.showToast("AI 实验室已解锁（\(claims.subject)）")
                if pendingAction.isLabNavigationAction {
                    self.pendingAiQuickAction = nil
                    self.executePendingAiQuickAction(pendingAction)
                } else if self.hasUsableAiCredentials() {
                    self.pendingAiQuickAction = nil
                    self.executePendingAiQuickAction(pendingAction)
                } else {
                    self.presentAiConfigurationSubpageInPlayer(pendingAction: pendingAction)
                }
            case .failure(let err):
                MarcoHaptics.error()
                self.pendingAiQuickAction = nil
                self.showToast("口令验签失败：\(err.localizedDescription)")
                self.scheduleHudAutoHide()
            }
        })
        MarcoModalPresenter.topPresenter(from: self).present(alert, animated: true)
    }

    private func presentModalSafely(_ viewController: UIViewController, sourceView: UIView? = nil) {
        cancelHudAutoHide()
        let options = makePostureAwareModalOptions(
            detents: [.medium, .large],
            preferredFormSheetSize: CGSize(width: 500, height: 600),
            sourceView: sourceView ?? aiFloatingButton,
            wrapInNavigationController: true
        )
        MarcoModalPresenter.present(viewController, from: self, options: options)
        attachExternalModalDismissDelegateIfNeeded()
    }

    private func makeAiLabModalDismissHandler() -> (() -> Void) {
        return { [weak self] in
            guard let self = self else { return }
            self.handlePresentedModalDidDismiss()
            self.refreshAiFloatingButtonAppearance()
            self.scheduleLegacyMenuUpdateIfNeeded([.aiFloating, .danmuSubtitle])
            if let pending = self.pendingAiQuickAction,
               AppStateStore.shared.isAiLabUnlocked,
               (pending.isLabNavigationAction || self.hasUsableAiCredentials())
            {
                self.pendingAiQuickAction = nil
                self.executePendingAiQuickAction(pending)
            } else {
                self.pendingAiQuickAction = nil
            }
        }
    }

    private func presentAiLabSettingsInPlayer(pendingAction: PendingAiQuickAction?) {
        pendingAiQuickAction = pendingAction
        let vc = AiLabSettingsViewController(
            store: AppStateStore.shared,
            onDismissed: makeAiLabModalDismissHandler()
        )
        presentModalSafely(vc, sourceView: aiFloatingButton)
    }

    private func presentAiConfigurationSubpageInPlayer(pendingAction: PendingAiQuickAction?) {
        pendingAiQuickAction = pendingAction
        let vc = AiConfigurationSubpageViewController(
            store: AppStateStore.shared,
            onDismissed: makeAiLabModalDismissHandler()
        )
        presentModalSafely(vc, sourceView: aiFloatingButton)
    }

    private func presentAiFeaturesSubpageInPlayer(pendingAction: PendingAiQuickAction?) {
        pendingAiQuickAction = pendingAction
        let vc = AiFeaturesSubpageViewController(
            store: AppStateStore.shared,
            onDismissed: makeAiLabModalDismissHandler()
        )
        presentModalSafely(vc, sourceView: aiFloatingButton)
    }

    private func presentAiSourceWorkshopInPlayer(pendingAction: PendingAiQuickAction?) {
        pendingAiQuickAction = pendingAction
        let vc = AiSourceWorkshopViewController(
            store: AppStateStore.shared,
            onDismissed: makeAiLabModalDismissHandler()
        )
        presentModalSafely(vc, sourceView: aiFloatingButton)
    }

    private func executePendingAiQuickAction(_ action: PendingAiQuickAction) {
        switch action {
        case .startSubtitleRefinement(let mode):
            triggerAiSubtitleRefinement(mode: mode, showIntroToast: true)
        case .huntAndMountDanmu:
            triggerAiSmartDanmuHunt()
        case .huntAndRefineSubtitle:
            triggerAiSmartSubtitleHunt(autoTriggeredFromRealtimeToggle: false)
        case .openCompanionPanel:
            presentAiCompanionSheet()
        case .openFloatingAiWindow(let tab, let autoRun):
            openFloatingAiCompanionWindow(tab: tab, autoRunInitialAction: autoRun)
        case .openLabSettings:
            presentAiLabSettingsInPlayer(pendingAction: nil)
        case .openAiConfigSubpage:
            presentAiConfigurationSubpageInPlayer(pendingAction: nil)
        case .openAiFeaturesSubpage:
            presentAiFeaturesSubpageInPlayer(pendingAction: nil)
        case .openAiSourceWorkshop:
            presentAiSourceWorkshopInPlayer(pendingAction: nil)
        }
    }

    private func triggerAiSmartDanmuHunt() {
        guard !context.isLive else { return }
        if context.isPrivate {
            showToast("隐私空间已硬性禁用外部 AI 联网请求")
            return
        }
        guard AppStateStore.shared.isAiLabUnlocked else {
            pendingAiQuickAction = .huntAndMountDanmu
            promptAiLabPasscodeInPlayer(pendingAction: .huntAndMountDanmu)
            return
        }
        let title = context.video.title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else {
            showToast("当前影片缺少剧名，无法检索弹幕")
            return
        }

        let expectedDanmuGeneration = invalidateInFlightDanmuTasks()
        showToast("AI 智能弹幕猎手正在搜索弹幕…")

        let epName = currentEpisode()?.name ?? ""
        let epBadge = EpisodeScraperService.parseEpisodeBadges(name: epName)
        let epIndex = epBadge.episodeNumber ?? (currentEpisodeIndex + 1)
        let year = context.video.year
        self.danmuSettings = storage.danmuSettings()
        let settings = danmuSettings
        let isPrivate = context.isPrivate
        let hunter = AiSmartDanmuHunterService(
            aiService: AppStateStore.shared.aiService,
            danmuService: danmuService
        )

        aiDanmuHuntTask = Task { [weak self] in
            guard let self = self else { return }
            do {
                let result = try await hunter.huntAndMountComments(
                    rawTitle: title,
                    episodeIndex: epIndex,
                    episodeName: epName,
                    year: year,
                    settings: settings,
                    includePublicFallback: true,
                    isPrivateSpace: isPrivate
                )
                guard !Task.isCancelled else { return }
                let prepared = await Self.prepareDanmuCommentsOffMain(
                    result.comments,
                    blockRules: settings.blockRules
                )
                guard !Task.isCancelled else { return }
                await MainActor.run { [weak self] in
                    guard let self = self,
                          !Task.isCancelled,
                          !self.isDismissing,
                          self.danmuLoadGeneration == expectedDanmuGeneration
                    else { return }
                    if !result.comments.isEmpty {
                        if !self.danmakuView.isDanmakuEnabled {
                            self.danmakuView.isDanmakuEnabled = true
                            self.danmuSettings.enabled = true
                            self.storage.saveDanmuSettings(self.danmuSettings)
                            self.refreshDanmakuButtonAppearance()
                            self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
                        }
                        self.danmakuView.applySettings(self.danmuSettings)
                        self.danmakuView.loadPrepared(comments: prepared)
                        self.danmakuView.setPaused(!self.isPlaying)
                        self.danmakuView.updatePlaybackTime(
                            ms: self.currentPositionMs,
                            isPlaying: self.isPlaying,
                            playbackRate: self.currentRate
                        )
                        MarcoHaptics.success()
                        self.showToast(result.sourceSummary)
                    } else {
                        self.showToast(result.sourceSummary)
                    }
                }
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled else { return }
                await MainActor.run { [weak self] in
                    guard let self = self,
                          !Task.isCancelled,
                          !self.isDismissing,
                          self.danmuLoadGeneration == expectedDanmuGeneration
                    else { return }
                    MarcoHaptics.error()
                    self.showToast("AI 找弹幕失败：\(AiService.redactSecret(error.localizedDescription))")
                }
            }
        }
    }

    private func triggerAiSmartSubtitleHunt(autoTriggeredFromRealtimeToggle: Bool = false) {
        guard !context.isLive else { return }
        if context.isPrivate {
            showToast("隐私空间已硬性禁用外部 AI 联网请求")
            return
        }
        guard AppStateStore.shared.isAiLabUnlocked else {
            pendingAiQuickAction = .huntAndRefineSubtitle
            promptAiLabPasscodeInPlayer(pendingAction: .huntAndRefineSubtitle)
            return
        }
        let title = context.video.title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else {
            if !autoTriggeredFromRealtimeToggle {
                showToast("当前影片缺少剧名，无法检索字幕")
            }
            return
        }

        aiSubtitleHuntTask?.cancel()
        if !autoTriggeredFromRealtimeToggle {
            showToast("AI 智能字幕猎手正在检索在线字幕…")
        }

        let epName = currentEpisode()?.name ?? ""
        let epBadge = EpisodeScraperService.parseEpisodeBadges(name: epName)
        let isSeries = (currentLine()?.episodes.count ?? 0) > 1
        let epIndex: Int? = epBadge.episodeNumber ?? (isSeries ? (currentEpisodeIndex + 1) : nil)
        let seasonNumber: Int? = epBadge.seasonNumber
        let year = context.video.year
        let durationMs = currentDurationMs
        let aiCfg = storage.aiConfig()
        let displayStyle = aiCfg.subtitleDisplayStyle
        let refinementMode: AiSubtitleRefinementMode = isUsingAiRefinedSubtitle
            ? (isAiSubtitleOverwritingIncomplete ? .overwriteIncomplete : .replaceMatched)
            : (aiCfg.subtitleRefinementMode == .off ? .replaceMatched : aiCfg.subtitleRefinementMode)
        let isPrivate = context.isPrivate
        let assrtToken = storage.assrtApiToken(isPrivateSpace: isPrivate)
        let openSubtitlesApiKey = storage.openSubtitlesApiKey(isPrivateSpace: isPrivate)
        let customApiUrl = storage.customSubtitleApiUrl(isPrivateSpace: isPrivate)
        let customApiKey = storage.customSubtitleApiKey(isPrivateSpace: isPrivate)
        let hasAnySubtitleApiCreds = !assrtToken.isEmpty || !openSubtitlesApiKey.isEmpty || !customApiUrl.isEmpty
        let hunter = AiSmartSubtitleHunterService(
            aiService: AppStateStore.shared.aiService,
            refinementService: aiSubtitleRefiner
        )

        aiSubtitleHuntTask = Task { [weak self] in
            guard let self = self else { return }
            do {
                // Stage 1: Fast hunt, unpack, UTF-8 transcode & immediate mount (~1–2s, non-blocking!)
                let result = try await hunter.huntAndRefineSubtitle(
                    rawTitle: title,
                    year: year,
                    seasonNumber: seasonNumber,
                    episodeIndex: epIndex,
                    episodeName: epName,
                    videoDurationMs: durationMs,
                    enableBilingualRefinement: false,
                    displayStyle: displayStyle,
                    refinementMode: refinementMode,
                    assrtToken: assrtToken,
                    openSubtitlesApiKey: openSubtitlesApiKey,
                    customApiUrl: customApiUrl,
                    customApiKey: customApiKey,
                    isPrivateSpace: isPrivate
                )
                guard !Task.isCancelled else { return }
                let rawText = (try? String(contentsOf: result.localUtf8FileUrl, encoding: .utf8))
                    ?? SubtitleDocumentCodec.serializeSrt(result.cues, style: .chineseOnly)
                await MainActor.run { [weak self] in
                    guard let self = self, !self.isDismissing else { return }
                    let key = Self.externalSubtitleKey(for: result.track)
                    self.parsedExternalCuesByKey[key] = result.cues
                    self.rawExternalTextByKey[key] = rawText
                    self.localUtf8FileUrlByKey[key] = result.localUtf8FileUrl
                    self.locallyImportedExternalSubtitles.removeAll { Self.externalSubtitleKey(for: $0) == key }
                    self.locallyImportedExternalSubtitles.insert(result.track, at: 0)
                    self.availableExternalSubtitles = self.resolvedExternalSubtitlesForCurrentEpisode()
                    self.selectExternalSubtitleTrack(result.track, displayIndex: 0, showBannerToast: false)
                    self.floatingAiWindowStatusHint = ""
                    self.invalidateSubtitleCueRenderCache()
                    self.renderTimeSyncedExternalOrAiSubtitle(at: self.currentPositionMs)
                    MarcoHaptics.success()

                    // Stage 2: Always stream seek-responsive AI refinement starting at `currentPositionMs` (~1.5s first urgent batch!)
                    if self.hasUsableAiCredentials() {
                        self.showToast("已自动挂载字幕，正在实时 AI 精译当前片段…")
                        self.triggerAiSubtitleRefinement(mode: refinementMode, showIntroToast: false)
                        return
                    }
                    self.showToast("已挂载字幕（\(result.sourceSummary)）")
                }
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled else { return }
                await MainActor.run { [weak self] in
                    guard let self = self, !self.isDismissing else { return }
                    if autoTriggeredFromRealtimeToggle {
                        // NEVER hijack into a modal search sheet when user toggled real-time AI subtitle translation!
                        // Keep live listener armed for embedded cues and surface clear inline floating-window guidance.
                        self.floatingAiWindowStatusHint = "片源暂无软字幕轨（硬字幕无法直接提取），可点下方手动搜挂外挂字幕后实时精译"
                        self.syncFloatingAiWindowTelemetry(force: true)
                        self.floatingAiWindowView.presentFloating(
                            mode: .compactWindow,
                            tab: .liveTranslate,
                            autoRunInitialTabAction: false,
                            animated: true
                        )
                        self.refreshAiFloatingButtonAppearance()
                        return
                    }
                    MarcoHaptics.error()
                    if !hasAnySubtitleApiCreds {
                        self.showToast("公开字幕源暂未命中，可在搜索面板手动检索或配置字幕源 API")
                        self.presentOnlineSubtitleSearchSheet(autoRefineAfterMount: true)
                    } else {
                        self.showToast("AI 找字幕失败：\(AiService.redactSecret(error.localizedDescription))")
                    }
                }
            }
        }
    }

    private func presentAiCompanionSheet() {
        openFloatingAiCompanionWindow(tab: .sceneGuide, autoRunInitialAction: true)
    }

    private func openFloatingAiCompanionWindow(
        tab: CinemaFloatingAiWindowView.Tab,
        autoRunInitialAction: Bool
    ) {
        guard !context.isLive else { return }
        if context.isPrivate {
            showToast("隐私空间已硬性禁用外部 AI 联网请求")
            return
        }
        guard AppStateStore.shared.isAiLabUnlocked else {
            let pending: PendingAiQuickAction = .openFloatingAiWindow(tab, autoRunInitialAction)
            pendingAiQuickAction = pending
            promptAiLabPasscodeInPlayer(pendingAction: pending)
            return
        }
        guard hasUsableAiCredentials() else {
            showToast("请先配置 AI 模型（API Key / OAuth / 本地模型），保存后自动展开 AI 悬浮窗")
            presentAiConfigurationSubpageInPlayer(pendingAction: .openFloatingAiWindow(tab, autoRunInitialAction))
            return
        }
        _ = ensureAiSubtitleConfigEnabledIfCredsReady()
        syncFloatingAiWindowTelemetry(force: true)
        view.bringSubviewToFront(floatingAiWindowView)
        let targetMode: CinemaFloatingAiWindowView.DisplayMode =
            (floatingAiWindowView.displayMode == .expandedWindow) ? .expandedWindow : .compactWindow
        floatingAiWindowView.presentFloating(
            mode: targetMode,
            tab: tab,
            autoRunInitialTabAction: autoRunInitialAction,
            animated: true
        )
        refreshAiFloatingButtonAppearance()
        scheduleLegacyMenuUpdateIfNeeded([.aiFloating])
    }

    @objc private func handleErrorAiDiagnoseTapped() {
        MarcoHaptics.selection()
        runAiGuardedAction(.openFloatingAiWindow(.diagnostics, true))
    }

    @objc private func handleErrorOpenModulesTapped() {
        MarcoHaptics.selection()
        ModuleManagerViewController.presentModalSheet(from: self)
    }

    private func makeFloatingAiWindowView() -> CinemaFloatingAiWindowView {
        let win = CinemaFloatingAiWindowView(
            aiService: AppStateStore.shared.aiService,
            translator: realtimeSubtitleTranslator,
            initialTelemetry: buildFloatingAiTelemetrySnapshot()
        )
        win.onToggleRealtimeSubtitle = { [weak self] enable in
            guard let self = self else { return }
            if enable {
                self.runAiGuardedAction(.startSubtitleRefinement(.replaceMatched))
            } else {
                self.restoreOriginalMatchedSubtitle()
            }
        }
        win.onChangeSubtitleStyle = { [weak self] style in
            self?.applyAiSubtitleDisplayStyle(style)
        }
        win.onRequestAutoSubtitleHunt = { [weak self] in
            self?.runAiGuardedAction(.huntAndRefineSubtitle)
        }
        win.onRequestManualSubtitleSearch = { [weak self] in
            self?.presentOnlineSubtitleSearchSheet(autoRefineAfterMount: true)
        }
        win.onSeekToTimestampMs = { [weak self] targetMs in
            guard let self = self else { return }
            self.seekToPosition(ms: targetMs)
        }
        win.onPlayCuratedVideo = { [weak self] matchedVideo in
            self?.switchPlayerInlineToCuratedVideo(matchedVideo)
        }
        win.onSearchCuratedTitle = { [weak self] titleQuery in
            self?.searchAndSwitchPlayerInlineToTitle(titleQuery)
        }
        win.onExecuteDiagnosticFix = { [weak self] fix in
            self?.executeFloatingDiagnosticFix(fix)
        }
        win.onOpenAiSettings = { [weak self] in
            self?.runAiGuardedAction(.openAiConfigSubpage)
        }
        win.onVisibilityOrModeChanged = { [weak self] _, _ in
            self?.refreshAiFloatingButtonAppearance()
            self?.scheduleLegacyMenuUpdateIfNeeded([.aiFloating])
        }
        return win
    }

    private func buildFloatingAiTelemetrySnapshot() -> CinemaFloatingAiWindowView.PlaybackTelemetrySnapshot {
        let epName = currentEpisode()?.name ?? ""
        let epBadge = EpisodeScraperService.parseEpisodeBadges(name: epName)
        let epNumber = epBadge.episodeNumber ?? (currentEpisodeIndex + 1)
        let hasSoftSub = subtitleTracks.contains(where: { !$0.isBitmapSubtitle })
            || !availableExternalSubtitles.isEmpty
            || !originalSubtitleCues.isEmpty
            || !activeMpvSubText.isEmpty
        var specParts: [String] = []
        if let codec = currentTrackSpec.videoCodec, !codec.isEmpty {
            specParts.append(codec.uppercased())
        }
        if currentTrackSpec.width > 0 && currentTrackSpec.height > 0 {
            specParts.append("\(currentTrackSpec.width)×\(currentTrackSpec.height)")
        }
        if let fps = currentTrackSpec.fps, fps > 1 {
            specParts.append(String(format: "%.0ffps", fps))
        }
        let errText = !errorOverlaySurface.isHidden
            ? (errorDetailLabel.text ?? lastPlaybackErrorSummary)
            : lastPlaybackErrorSummary
        return CinemaFloatingAiWindowView.PlaybackTelemetrySnapshot(
            workTitle: context.video.title,
            year: context.video.year,
            overview: context.video.description,
            episodeName: epName,
            episodeNumber: max(1, epNumber),
            positionMs: currentPositionMs,
            durationMs: currentDurationMs,
            engineLabel: activeDecoderTier.title,
            mediaFormatLabel: specParts.joined(separator: " · "),
            isBuffering: isBuffering,
            lastErrorMessage: errText,
            hasBackupLines: lines.count > 1,
            hasSoftSubtitleTrack: hasSoftSub,
            isRealTimeSubtitleActive: isUsingAiRefinedSubtitle,
            isRefiningSubtitles: isRefiningSubtitles,
            subtitleStyle: aiSubtitleDisplayStyle,
            translatedCueCount: realtimeSubtitleTranslator.translatedCueCount(),
            statusHint: floatingAiWindowStatusHint,
            isPrivateSpace: context.isPrivate
        )
    }

    private func syncFloatingAiWindowTelemetry(force: Bool) {
        guard force || !floatingAiWindowView.isHidden else { return }
        let now = CACurrentMediaTime()
        if !force && (now - lastFloatingAiTelemetrySyncAt) < 0.85 {
            return
        }
        lastFloatingAiTelemetrySyncAt = now
        if let posture = activePostureSnapshot, !posture.hingeOcclusionRect.isEmpty {
            floatingAiWindowView.hingeAvoidanceRect = posture.hingeOcclusionRect
        } else {
            floatingAiWindowView.hingeAvoidanceRect = .zero
        }
        floatingAiWindowView.updateTelemetry(buildFloatingAiTelemetrySnapshot())
    }

    private func executeFloatingDiagnosticFix(_ fix: CinemaFloatingAiWindowView.DiagnosticQuickFixAction) {
        switch fix {
        case .switchToMpvHardware:
            errorOverlaySurface.isHidden = true
            applyManualDecoderTier(.mpvMetalHardware)
        case .switchToAvPlayer:
            errorOverlaySurface.isHidden = true
            applyManualDecoderTier(.avPlayerHardware)
        case .switchToSoftwareDecode:
            errorOverlaySurface.isHidden = true
            applyManualDecoderTier(.mpvMultiCoreSoftware)
        case .fastReconnectStream:
            errorOverlaySurface.isHidden = true
            if !fastReopenCurrentResolvedStream(resumePositionMs: currentPositionMs, ignoreAttemptGuard: true) {
                openCurrentEpisode(startPositionMs: currentPositionMs, ensureProxiesHealthy: true)
            } else {
                showToast("已极速刷新连接并续播")
            }
        case .toggleVocalBoost:
            let nextPreset: VocalLoudnessPreset = (vocalLoudness == .off) ? .cinemaVocal : .off
            applyVocalLoudness(nextPreset)
        case .switchBackupLine:
            handleErrorSwitchLineTapped()
        case .autoHuntDanmu:
            triggerAiSmartDanmuHunt()
        }
        syncFloatingAiWindowTelemetry(force: true)
    }

    private func switchPlayerInlineToCuratedVideo(_ candidate: CmsVideo) {
        guard let targetSite = context.site ?? AppStateStore.shared.activeSite else {
            showToast("当前无可用片源站，无法直接切换片源")
            return
        }
        curatedSwitchTask?.cancel()
        persistWatchHistoryIfAllowed(force: true)
        showToast("正在为您加载《\(candidate.title)》…")
        let store = AppStateStore.shared
        curatedSwitchTask = Task { [weak self] in
            guard let self = self else { return }
            do {
                let detail: CmsVideo
                if !candidate.lines.isEmpty {
                    detail = candidate
                } else {
                    detail = try await self.cmsClient.fetchDetailWithSameSiteRecovery(
                        site: targetSite,
                        video: candidate,
                        storage: store.storage
                    )
                }
                guard !Task.isCancelled, !detail.lines.isEmpty else {
                    await MainActor.run {
                        self.showToast("《\(candidate.title)》暂未解析到可播线路")
                    }
                    return
                }
                await MainActor.run { [weak self] in
                    guard let self = self, !self.isDismissing else { return }
                    self.context = CinemaPlayerLaunchContext(
                        video: detail,
                        site: targetSite,
                        lines: detail.lines,
                        initialLineIndex: 0,
                        initialEpisodeIndex: 0,
                        startPositionMs: 0,
                        isLive: false,
                        isPrivate: self.context.isPrivate,
                        initialPresentationMode: self.presentationMode
                    )
                    self.lines = detail.lines
                    self.currentLineIndex = 0
                    self.currentEpisodeIndex = 0
                    self.refreshMetadataLabels()
                    self.openCurrentEpisode(startPositionMs: 0)
                    self.syncFloatingAiWindowTelemetry(force: true)
                }
            } catch is CancellationError {
                return
            } catch {
                await MainActor.run { [weak self] in
                    self?.showToast("加载《\(candidate.title)》失败：\(error.localizedDescription)")
                }
            }
        }
    }

    private func searchAndSwitchPlayerInlineToTitle(_ titleQuery: String) {
        let trimmed = titleQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        guard let targetSite = context.site ?? AppStateStore.shared.activeSite else {
            showToast("当前无可用订阅源站点")
            return
        }
        curatedSwitchTask?.cancel()
        showToast("正在站内检索《\(trimmed)》…")
        let store = AppStateStore.shared
        curatedSwitchTask = Task { [weak self] in
            guard let self = self else { return }
            if let hit = try? await self.cmsClient.search(
                site: targetSite,
                keyword: trimmed,
                page: 1,
                storage: store.storage
            ).first {
                guard !Task.isCancelled else { return }
                await MainActor.run { [weak self] in
                    self?.switchPlayerInlineToCuratedVideo(hit)
                }
            } else {
                guard !Task.isCancelled else { return }
                await MainActor.run { [weak self] in
                    self?.showToast("当前站点暂未收录《\(trimmed)》，可切换订阅源后检索")
                }
            }
        }
    }

    // MARK: - Live TV Channel Switching & EPG Deck

    private func activeLiveChannel() -> LiveChannel? {
        guard context.isLive else { return nil }
        if liveFlatChannels.indices.contains(currentLiveChannelIndex) {
            return liveFlatChannels[currentLiveChannelIndex]
        }
        let name = currentLiveChannelName ?? context.video.title
        let eps = lines.first?.episodes ?? []
        return LiveChannel(
            name: name.isEmpty ? "电视直播" : name,
            group: context.video.remarks.isEmpty ? "电视直播" : context.video.remarks,
            urls: eps.map(\.url),
            logo: context.video.poster,
            streams: eps
        )
    }

    private func liveStreamChoiceCount() -> Int {
        if lines.count > 1 {
            return lines.count
        }
        return lines.first?.episodes.count ?? 0
    }

    private func refreshLiveChannelControlsAvailability() {
        guard context.isLive else { return }
        let hasMultiChannels = liveFlatChannels.count > 1
        prevChannelButton.isEnabled = hasMultiChannels
        prevChannelButton.alpha = hasMultiChannels ? 1.0 : 0.45
        nextChannelButton.isEnabled = hasMultiChannels
        nextChannelButton.alpha = hasMultiChannels ? 1.0 : 0.45
        channelListButton.isEnabled = !liveFlatChannels.isEmpty
        channelListButton.alpha = liveFlatChannels.isEmpty ? 0.5 : 1.0
    }

    private func switchToLiveChannel(at index: Int) {
        guard context.isLive, liveFlatChannels.indices.contains(index) else { return }
        currentLiveChannelIndex = index
        let channel = liveFlatChannels[index]
        currentLiveChannelName = channel.name
        currentLiveEpgSchedule = nil
        let newLine = CmsLine(id: channel.id, name: channel.name, episodes: channel.episodes)
        lines = [newLine]
        currentLineIndex = 0
        currentEpisodeIndex = 0

        refreshMetadataLabels()
        refreshLiveChannelControlsAvailability()
        updateLiveEpgUI()
        refreshLiveEpgForCurrentChannel()
        showToast("正在切换至 \(channel.name)")
        openCurrentEpisode(startPositionMs: 0)
    }

    @objc private func handlePrevLiveChannelTapped() {
        guard context.isLive, liveFlatChannels.count > 1 else {
            showToast("暂无其他可切换频道")
            return
        }
        MarcoHaptics.selection()
        let prevIdx = (currentLiveChannelIndex - 1 + liveFlatChannels.count) % liveFlatChannels.count
        switchToLiveChannel(at: prevIdx)
    }

    @objc private func handleNextLiveChannelTapped() {
        guard context.isLive, liveFlatChannels.count > 1 else {
            showToast("暂无其他可切换频道")
            return
        }
        MarcoHaptics.selection()
        let nextIdx = (currentLiveChannelIndex + 1) % liveFlatChannels.count
        switchToLiveChannel(at: nextIdx)
    }

    @objc private func handleOpenLiveChannelPickerTapped() {
        guard context.isLive, !liveFlatChannels.isEmpty else {
            showToast("暂无频道列表")
            return
        }
        MarcoHaptics.selection()
        cancelHudAutoHide()
        let sheet = CinemaLiveChannelPickerSheetController(
            channels: liveFlatChannels,
            selectedIndex: currentLiveChannelIndex,
            onDismiss: { [weak self] in
                self?.handlePresentedModalDidDismiss()
            }
        ) { [weak self] idx in
            self?.switchToLiveChannel(at: idx)
        }
        MarcoModalPresenter.present(
            sheet,
            from: self,
            options: makePostureAwareModalOptions(
                detents: [.medium, .large],
                preferredFormSheetSize: CGSize(width: 460, height: 560),
                sourceView: channelListButton,
                wrapInNavigationController: true
            )
        )
    }

    @objc private func handleOpenLiveEpgSheetTapped() {
        guard let ch = activeLiveChannel() else { return }
        MarcoHaptics.selection()
        cancelHudAutoHide()
        let sheet = CinemaLiveEpgSheetController(
            channel: ch,
            epgUrls: liveEpgUrls,
            initialSchedule: currentLiveEpgSchedule,
            onDismiss: { [weak self] in
                self?.handlePresentedModalDidDismiss()
            }
        )
        MarcoModalPresenter.present(
            sheet,
            from: self,
            options: makePostureAwareModalOptions(
                detents: [.medium, .large],
                preferredFormSheetSize: CGSize(width: 460, height: 560),
                sourceView: liveEpgSheetButton,
                wrapInNavigationController: true
            )
        )
    }

    private func refreshLiveEpgForCurrentChannel() {
        liveEpgTask?.cancel()
        guard context.isLive, let ch = activeLiveChannel() else { return }
        let urls = liveEpgUrls
        let targetId = ch.id
        liveEpgTask = Task { [weak self] in
            if !urls.isEmpty {
                await LiveEpgService.shared.loadEpgSources(urls)
            }
            guard !Task.isCancelled else { return }
            let sched = await LiveEpgService.shared.schedule(for: ch, epgUrls: urls)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self = self, self.activeLiveChannel()?.id == targetId else { return }
                self.currentLiveEpgSchedule = sched
                self.updateLiveEpgUI()
                self.updateSpecBadgesUI()
            }
        }
    }

    private func startLiveEpgTimer() {
        liveEpgTimer?.invalidate()
        liveEpgTimer = Timer.scheduledTimer(withTimeInterval: 30, repeats: true) { [weak self] _ in
            guard let self = self, self.context.isLive else { return }
            self.updateLiveEpgUI()
            self.updateSpecBadgesUI()
        }
    }

    private func updateLiveEpgUI() {
        guard context.isLive, let currentProg = currentLiveEpgSchedule?.currentProgramme() else {
            liveEpgDeckView.isHidden = true
            return
        }
        let nextSuffix: String = {
            if let nextProg = currentLiveEpgSchedule?.nextProgramme() {
                return "  ·  稍后：\(nextProg.title)"
            }
            return ""
        }()
        liveEpgTitleLabel.text = "正在播出：\(currentProg.title)\(nextSuffix)"
        let startStr = Self.clockFormatter.string(from: currentProg.start)
        let endStr = Self.clockFormatter.string(from: currentProg.end)
        liveEpgTimeLabel.text = "\(startStr)–\(endStr)"
        epgProgressBar.progress = Float(min(max(0.02, currentProg.progress()), 1.0))
        liveEpgDeckView.isHidden = false
    }

    // MARK: - Button Handlers

    @objc private func handleCloseTapped() {
        MarcoHaptics.light()
        closePlayer()
    }

    private func completePendingPortraitMiniReturnIfNeeded() {
        pendingPortraitReturnFallbackWorkItem?.cancel()
        pendingPortraitReturnFallbackWorkItem = nil
        guard let completion = pendingPortraitReturnCompletion else { return }
        pendingPortraitReturnCompletion = nil
        completion()
    }

    /// Safely dismisses `self` (and any child modal/alert/popover presented on top of `self`)
    /// strictly AFTER any in-flight `UIWindowScene` rotation or sheet transition completes.
    /// Calling `dismiss` on `presentingViewController` instead of `self` prevents an orphaned
    /// `presentedViewController` from stranding `CinemaPlayerViewController` half-rotated on screen.
    private func dismissPlayerSafely(
        animated: Bool,
        retriesRemaining: Int = 24,
        completion: @escaping () -> Void
    ) {
        var didInvokeCompletion = false
        let finishOnce: () -> Void = {
            guard !didInvokeCompletion else { return }
            didInvokeCompletion = true
            completion()
        }

        if retriesRemaining > 0,
           let activeCoordinator = transitionCoordinator
            ?? presentedViewController?.transitionCoordinator
            ?? presentingViewController?.transitionCoordinator
        {
            activeCoordinator.animate(alongsideTransition: nil) { [weak self] _ in
                DispatchQueue.main.async {
                    guard let self = self else {
                        finishOnce()
                        return
                    }
                    self.dismissPlayerSafely(
                        animated: animated,
                        retriesRemaining: retriesRemaining - 1,
                        completion: finishOnce
                    )
                }
            }
            return
        }

        guard let hostPresenter = presentingViewController else {
            if let nav = navigationController, nav.viewControllers.contains(self) {
                nav.popViewController(animated: animated)
            }
            finishOnce()
            return
        }

        let isMidTransition = isBeingDismissed
            || isBeingPresented
            || hostPresenter.isBeingDismissed
            || hostPresenter.isBeingPresented
            || (presentedViewController?.isBeingPresented == true)
            || (presentedViewController?.isBeingDismissed == true)
        if isMidTransition {
            if retriesRemaining > 0 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.04) { [weak self] in
                    guard let self = self else {
                        finishOnce()
                        return
                    }
                    self.dismissPlayerSafely(
                        animated: animated,
                        retriesRemaining: retriesRemaining - 1,
                        completion: finishOnce
                    )
                }
            } else {
                finishOnce()
            }
            return
        }

        hostPresenter.dismiss(animated: animated) { [weak self] in
            if let self = self,
               self.presentingViewController != nil,
               !self.isBeingDismissed,
               retriesRemaining > 0
            {
                DispatchQueue.main.async {
                    self.dismissPlayerSafely(
                        animated: false,
                        retriesRemaining: retriesRemaining - 1,
                        completion: finishOnce
                    )
                }
                return
            }
            finishOnce()
        }
    }

    private func hideAllChromeImmediatelyForPortraitReturn() {
        isReturningToMiniPortrait = true
        isClearLogoAdjustPanelVisible = false
        isSubtitleAdjustPanelVisible = false
        isSpeedAdjustPanelVisible = false
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        portraitAmbientGlowView.isHidden = true
        portraitAmbientGlowView.alpha = 0
        clearLogoOverlayImageView.isHidden = true
        clearLogoOverlayImageView.alpha = 0
        hudContainerView.isHidden = true
        hudContainerView.alpha = 0
        hudContainerView.isUserInteractionEnabled = false
        lockToggleButton.isHidden = true
        lockToggleButton.alpha = 0
        aiFloatingButton.isHidden = true
        aiFloatingButton.alpha = 0
        clearLogoAdjustPanel.isHidden = true
        clearLogoAdjustPanel.alpha = 0
        subtitleAdjustPanel.isHidden = true
        subtitleAdjustPanel.alpha = 0
        speedAdjustPanel.isHidden = true
        speedAdjustPanel.alpha = 0
        topScrimLayer.isHidden = true
        bottomScrimLayer.isHidden = true
        subtitleBackdropView.alpha = 0
        portraitSubtitleDanmakuDeck.alpha = 0
        portraitToLandscapeButton.alpha = 0
        toastPill.alpha = 0
        gestureHudSurface.alpha = 0
        skipBannerSurface.alpha = 0
        alwaysClockSurface.alpha = 0
        bufferingContainer.alpha = 0
        view.backgroundColor = .black
        CATransaction.commit()
    }

    private func closePlayer() {
        guard !isDismissing else { return }
        isDismissing = true
        resetTransientInteractionState(keepActiveSpeedRate: false, resetMenuCount: true)
        persistWatchHistoryIfAllowed(force: true)
        onPlaybackStateChanged?(currentLineIndex, currentEpisodeIndex, currentPositionMs, currentDurationMs)

        let restoreMask: UIInterfaceOrientationMask = {
            guard UIDevice.current.userInterfaceIdiom == .phone else { return preferredOrientationMask }
            let rootVC = view.window?.rootViewController ?? presentingViewController?.view.window?.rootViewController
            if let root = rootVC, !(root is RootNavigationCoordinator) {
                return root.supportedInterfaceOrientations
            }
            return .portrait
        }()

        let isPhoneIdiom = UIDevice.current.userInterfaceIdiom == .phone
        let isDemoPreview = context.demoPreviewMode
        let capturedPresenter = presentingViewController
        let capturedRootVC = view.window?.rootViewController
            ?? capturedPresenter?.view.window?.rootViewController
        let capturedWindowScene = view.window?.windowScene
            ?? capturedPresenter?.view.window?.windowScene

        let restoreRootOrientationIfNeeded: () -> Void = {
            guard isPhoneIdiom, !isDemoPreview else { return }
            if #available(iOS 16.0, *) {
                capturedPresenter?.setNeedsUpdateOfSupportedInterfaceOrientations()
                capturedRootVC?.setNeedsUpdateOfSupportedInterfaceOrientations()
                if let scene = capturedWindowScene,
                   !Self.interfaceOrientation(scene.interfaceOrientation, matches: restoreMask)
                {
                    let prefs = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: restoreMask)
                    scene.requestGeometryUpdate(prefs) { _ in }
                }
            } else {
                let targetRaw: Int = restoreMask.contains(.portrait)
                    ? UIInterfaceOrientation.portrait.rawValue
                    : UIInterfaceOrientation.landscapeRight.rawValue
                UIDevice.current.setValue(targetRaw, forKey: "orientation")
                UIViewController.attemptRotationToDeviceOrientation()
            }
        }

        let canReturnToMiniDetail = (onReturnToMiniDetail != nil) || (!context.isLive && !context.demoPreviewMode)
        if canReturnToMiniDetail {
            shouldPreserveSharedSessionOnDismiss = true

            let performSeamlessMiniReturn: () -> Void = { [weak self] in
                guard let self = self else { return }
                // Keep `isReturningToMiniPortrait = true` for the entire remainder of this
                // dismissing controller's lifetime so late layout/tap callbacks can never unhide HUD.
                self.pendingPortraitReturnFallbackWorkItem?.cancel()
                self.pendingPortraitReturnFallbackWorkItem = nil
                self.pendingPortraitReturnCompletion = nil

                self.syncStateToSharedSession()
                self.cleanupLocalChromeWithoutStoppingSession()

                let presentingVC = self.presentingViewController
                let sessionToReturn = self.playbackSession
                let returnHandler = self.onReturnToMiniDetail
                let fallbackSite = self.context.site
                let fallbackVideo = self.context.video
                let fallbackLineIdx = self.currentLineIndex
                let fallbackEpIdx = self.currentEpisodeIndex
                let fallbackPosMs = self.currentPositionMs
                let fallbackPosterImage = self.loadedPosterImage
                let isLiveStream = self.context.isLive

                if let returnHandler = returnHandler {
                    // Dismiss non-animated AFTER any rotation transition settles so
                    // SplitMiniPlayerViewController.view is reattached to the portrait UIWindow
                    // cleanly BEFORE mounting the live video stage.
                    self.dismissPlayerSafely(animated: false) {
                        restoreRootOrientationIfNeeded()
                        returnHandler(sessionToReturn)
                    }
                } else {
                    self.dismissPlayerSafely(animated: false) {
                        restoreRootOrientationIfNeeded()
                        if !isLiveStream, let presenter = presentingVC, let site = fallbackSite {
                            let nav: UINavigationController? = {
                                if let coord = presenter as? RootNavigationCoordinator {
                                    return coord.currentActiveNavigationController()
                                }
                                if let coord = presenter.marcoRootCoordinator {
                                    return coord.currentActiveNavigationController()
                                }
                                if let directNav = presenter as? UINavigationController {
                                    return directNav
                                }
                                if let tab = presenter as? UITabBarController {
                                    return tab.selectedViewController as? UINavigationController
                                }
                                return presenter.navigationController
                            }()
                            if let nav = nav {
                                let splitStage2VC = SplitMiniPlayerViewController(
                                    store: AppStateStore.shared,
                                    site: site,
                                    video: fallbackVideo,
                                    aggregatedSources: sessionToReturn.syncedAggregatedSources,
                                    selectedLineIndex: fallbackLineIdx,
                                    selectedEpisodeIndex: fallbackEpIdx,
                                    startPositionMs: fallbackPosMs,
                                    existingSharedSession: sessionToReturn,
                                    initialPosterImage: fallbackPosterImage,
                                    initialDepotOptionId: sessionToReturn.syncedActiveDepotIdentifier
                                )
                                nav.pushViewController(splitStage2VC, animated: false)
                            } else {
                                sessionToReturn.teardown()
                            }
                        } else {
                            sessionToReturn.teardown()
                        }
                    }
                }
            }

            if isPhoneIdiom && !isDemoPreview {
                // 1. Immediately hide HUD, adjust panels, ambient glow, and scrim layers with zero fade lag
                //    and keep solid black background so no double-color scrim can ever flash during return.
                hideAllChromeImmediatelyForPortraitReturn()

                // 2. If currently landscape, rotate to portrait FIRST while docking stageContainer to the
                //    exact top 16:9 mini-player frame, then dismiss & hand off on portrait completion.
                if view.bounds.width > view.bounds.height {
                    preferredOrientationMask = .portrait
                    pendingPortraitReturnCompletion = performSeamlessMiniReturn
                    requestDeviceOrientation(.portrait)

                    let fallbackWork = DispatchWorkItem { [weak self] in
                        self?.completePendingPortraitMiniReturnIfNeeded()
                    }
                    pendingPortraitReturnFallbackWorkItem = fallbackWork
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.60, execute: fallbackWork)
                    return
                }

                preferredOrientationMask = restoreMask
                requestDeviceOrientation(restoreMask)
                performSeamlessMiniReturn()
                return
            }

            if isPhoneIdiom {
                preferredOrientationMask = restoreMask
                if !isDemoPreview || restoreMask != .portrait {
                    requestDeviceOrientation(restoreMask)
                }
            }
            performSeamlessMiniReturn()
            return
        }

        // Non-mini-return dismissal (Live TV without mini return / demo preview without mini return)
        shouldPreserveSharedSessionOnDismiss = false
        let finishDirectDismissal: () -> Void = { [weak self] in
            guard let self = self else { return }
            self.pendingPortraitReturnFallbackWorkItem?.cancel()
            self.pendingPortraitReturnFallbackWorkItem = nil
            self.pendingPortraitReturnCompletion = nil
            self.teardownAllResources()
            self.dismissPlayerSafely(animated: false) {
                restoreRootOrientationIfNeeded()
            }
        }

        if isPhoneIdiom && !isDemoPreview && view.bounds.width > view.bounds.height && restoreMask.contains(.portrait) {
            // Rotate to portrait FIRST before dismissing Live TV fullscreen so UIWindowScene geometry
            // transition never collides with modal dismissal (prevents 90-degree rotated half-black view).
            hideAllChromeImmediatelyForPortraitReturn()
            preferredOrientationMask = .portrait
            pendingPortraitReturnCompletion = finishDirectDismissal
            requestDeviceOrientation(.portrait)
            let fallbackWork = DispatchWorkItem { [weak self] in
                self?.completePendingPortraitMiniReturnIfNeeded()
            }
            pendingPortraitReturnFallbackWorkItem = fallbackWork
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.60, execute: fallbackWork)
            return
        }

        if isPhoneIdiom {
            preferredOrientationMask = restoreMask
            if !isDemoPreview || restoreMask != .portrait {
                requestDeviceOrientation(restoreMask)
            }
        }
        teardownAllResources()
        dismissPlayerSafely(animated: !isDemoPreview) {
            restoreRootOrientationIfNeeded()
        }
    }

    private func currentFavoriteSiteKey() -> String {
        context.site?.key ?? "direct"
    }

    private func refreshFavoriteButtonAppearance() {
        guard !context.isLive else {
            topFavoriteButton.isHidden = true
            return
        }
        let isFav = storage.isFavorite(site: currentFavoriteSiteKey(), id: context.video.id)
        topFavoriteButton.setSymbol(isFav ? "heart.fill" : "heart", pointSize: 15)
        topFavoriteButton.tintColor = isFav ? UIColor(red: 1.0, green: 0.32, blue: 0.44, alpha: 1.0) : .white
        topFavoriteButton.accessibilityLabel = isFav ? "取消收藏" : "收藏"
    }

    @objc private func handleTopDownloadTapped() {
        guard !context.isLive else { return }
        MarcoHaptics.selection()
        if context.isPrivate || context.site?.isEffectivelyPrivate == true {
            showToast(DownloadManager.privacyBlockedMessage)
            return
        }
        if context.demoPreviewMode {
            showToast("演示模式已模拟加入离线下载队列")
            return
        }
        guard let site = context.site, let line = currentLine(), let ep = currentEpisode() else {
            showToast("当前片源暂无可离线缓存的剧集")
            return
        }
        let targetVideo = context.video
        let trimmedEpUrl = ep.url.trimmingCharacters(in: .whitespacesAndNewlines)
        let effectiveSourceUrl = trimmedEpUrl.isEmpty
            ? currentOriginalStreamURL.trimmingCharacters(in: .whitespacesAndNewlines)
            : trimmedEpUrl
        var mergedHeaders = ep.headers
        for (k, v) in currentResolvedHeaders where mergedHeaders[k] == nil {
            mergedHeaders[k] = v
        }
        let task = DownloadTask(
            id: "\(site.key)_\(targetVideo.id)_\(line.id)_\(currentEpisodeIndex)",
            siteKey: site.key,
            siteName: site.name,
            siteApi: site.api,
            siteType: site.type,
            videoId: targetVideo.id,
            title: targetVideo.title,
            poster: targetVideo.poster,
            lineName: line.name,
            episodeName: ep.name,
            episodeIndex: currentEpisodeIndex,
            sourceUrl: effectiveSourceUrl,
            headers: mergedHeaders,
            sourceSite: site,
            isPrivate: site.isEffectivelyPrivate,
            subscriptionId: site.subscriptionId
        )
        let manager = AppStateStore.shared.downloadManager
        Task { [weak self] in
            let res = await manager.enqueue(task)
            await MainActor.run {
                if res.status == .failed {
                    self?.showToast("加入离线缓存失败，请稍后重试")
                } else {
                    self?.showToast("已加入离线缓存：\(ep.name)")
                }
            }
        }
    }

    @objc private func handleTopFavoriteTapped() {
        guard !context.isLive else { return }
        MarcoHaptics.light()
        if let iv = topFavoriteButton.imageView {
            MarcoSymbols.bounce(iv)
        }
        let siteKey = currentFavoriteSiteKey()
        let nowFav = storage.toggleFavorite(
            site: siteKey,
            video: context.video,
            isPrivateSpace: context.isPrivate
        )
        if context.isPrivate {
            NotificationCenter.default.post(name: .marcoStateDidChange, object: AppStateStore.shared)
        } else {
            AppStateStore.shared.notifyMutatedPublicData()
        }
        refreshFavoriteButtonAppearance()
        if let window = view.window {
            FavoritePostcardFlightOverlay.play(
                in: window,
                video: context.video,
                posterImage: loadedPosterImage,
                isFavorite: nowFav
            )
        }
    }

    private func resolveNonLoopbackCastURL() -> URL? {
        let rawOriginal = currentOriginalStreamURL.trimmingCharacters(in: .whitespacesAndNewlines)
        if let origUrl = URL(string: rawOriginal),
           let scheme = origUrl.scheme?.lowercased(),
           (scheme == "http" || scheme == "https"),
           !Self.isLoopbackHost(origUrl.host)
        {
            return origUrl
        }
        return currentResolvedURL
    }

    @objc private func handlePlayPauseTapped() {
        MarcoHaptics.light()
        togglePlayPause()
    }

    @objc private func handleSkipBackward15() {
        MarcoHaptics.light()
        seekRelative(deltaMs: -15_000)
    }

    @objc private func handleSkipForward15() {
        MarcoHaptics.light()
        seekRelative(deltaMs: 15_000)
    }

    @objc private func handlePreviousEpisodeTapped() {
        MarcoHaptics.light()
        guard hasPreviousEpisode() else {
            showToast("已是第一集")
            return
        }
        switchToEpisode(index: currentEpisodeIndex - 1, startPositionMs: 0)
    }

    @objc private func handleNextEpisodeTapped() {
        MarcoHaptics.light()
        advanceToNextEpisode(autoTriggered: false)
    }

    @objc private func handleToolbarAnime4kTapped() {
        MarcoHaptics.selection()
        toggleAnime4k()
    }

    @objc private func handleTogglePresentationModeTapped() {
        MarcoHaptics.light()
        let nextMode: CinemaPresentationMode = (presentationMode == .portraitCinema)
            ? .landscapeCinema
            : .portraitCinema
        setPresentationMode(nextMode, animated: true)
    }

    @objc private func handlePortraitToLandscapeTapped() {
        MarcoHaptics.light()
        setPresentationMode(.landscapeCinema, animated: true)
    }

    @objc private func handleOpenToolbarCustomizerTapped() {
        MarcoHaptics.selection()
        cancelHudAutoHide()
        PlayerToolbarCustomizerViewController.presentSheet(
            from: self,
            store: AppStateStore.shared
        ) { [weak self] _ in
            self?.rebuildCustomizableBottomToolbar()
        }
        attachExternalModalDismissDelegateIfNeeded()
    }

    @objc private func handlePipTapped() {
        MarcoHaptics.selection()
        if context.demoPreviewMode {
            showToast("预览模式下不支持系统画中画")
            return
        }
        if activeEngineMode == .mpv {
            guard MarcoMpvPiPCoordinator.isSupportedOnCurrentOS else {
                showToast("当前系统版本不支持 libmpv 画中画，请升级 iOS 15+")
                return
            }
            if mpvPipCoordinator.isPipActive {
                mpvPipCoordinator.stopPictureInPicture()
                return
            }
            mpvPipCoordinator.setActiveEngineMode(.mpv)
            syncMpvPipPlaybackSnapshot()
            mpvMetalView.requestRender()
            if !mpvPipCoordinator.startPictureInPicture() {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.16) { [weak self] in
                    guard let self = self, !self.isDismissing, self.activeEngineMode == .mpv else { return }
                    if !self.mpvPipCoordinator.isPipActiveOrStarting && !self.mpvPipCoordinator.startPictureInPicture() {
                        self.showToast("请等待画面缓冲就绪后再开启画中画")
                    }
                }
            }
            return
        }
        if avEngine.state.isPipActive {
            avEngine.stopPictureInPicture()
        } else if !avEngine.startPictureInPicture() {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.16) { [weak self] in
                guard let self = self, !self.isDismissing, self.activeEngineMode == .avplayer else { return }
                if !self.avEngine.isPipActiveOrStarting && !self.avEngine.startPictureInPicture() {
                    self.showToast("请等待画面缓冲就绪后再开启画中画")
                }
            }
        }
    }

    private func makePostureAwareModalOptions(
        detents: [MarcoModalDetent] = [.medium, .large],
        preferredFormSheetSize: CGSize,
        sourceView: UIView?,
        wrapInNavigationController: Bool
    ) -> MarcoModalOptions {
        let snapshot = activePostureSnapshot ?? MarcoFormFactorPostureCoordinator.shared.snapshot(for: self)
        if snapshot.isDuoUnfoldedDualCabin {
            let modalRect = snapshot.singlePaneModalRect
            let safeSize = CGSize(
                width: min(preferredFormSheetSize.width, max(280.0, modalRect.width)),
                height: min(preferredFormSheetSize.height, max(320.0, modalRect.height))
            )
            if let anchor = sourceView, anchor.window != nil {
                let anchorFrame = anchor.convert(anchor.bounds, to: view)
                let overlapsHinge = !snapshot.hingeOcclusionRect.isEmpty
                    && anchorFrame.intersects(snapshot.hingeOcclusionRect)
                let spansBothPanes = !snapshot.hingeOcclusionRect.isEmpty
                    && anchorFrame.minX < snapshot.hingeOcclusionRect.minX
                    && anchorFrame.maxX > snapshot.hingeOcclusionRect.maxX
                if !overlapsHinge && !spansBothPanes {
                    return MarcoModalOptions(
                        detents: detents,
                        preferredFormSheetSize: safeSize,
                        sourceView: anchor,
                        sourceRect: anchor.bounds,
                        permittedArrowDirections: [.up, .down],
                        wrapInNavigationController: wrapInNavigationController,
                        presentationDelegate: self
                    )
                }
            }
            let safeAnchorRect = CGRect(
                x: modalRect.midX - 1.0,
                y: modalRect.minY + 12.0,
                width: 2.0,
                height: 2.0
            )
            return MarcoModalOptions(
                detents: detents,
                preferredFormSheetSize: safeSize,
                sourceView: view,
                sourceRect: safeAnchorRect,
                permittedArrowDirections: [],
                wrapInNavigationController: wrapInNavigationController,
                presentationDelegate: self
            )
        }

        if snapshot.isDuoTabletop {
            let modalRect = snapshot.singlePaneModalRect
            let safeHeight = max(240.0, modalRect.height)
            let safeSize = CGSize(
                width: min(preferredFormSheetSize.width, max(280.0, modalRect.width)),
                height: min(preferredFormSheetSize.height, safeHeight)
            )
            let tabletopDetents: [MarcoModalDetent] = [.fixedHeight(safeHeight), .medium]
            return MarcoModalOptions(
                detents: tabletopDetents,
                initialDetent: .fixedHeight(safeHeight),
                preferredFormSheetSize: safeSize,
                sourceView: view,
                sourceRect: modalRect,
                permittedArrowDirections: [],
                wrapInNavigationController: wrapInNavigationController,
                presentationDelegate: self
            )
        }

        return MarcoModalOptions(
            detents: detents,
            preferredFormSheetSize: preferredFormSheetSize,
            sourceView: sourceView,
            wrapInNavigationController: wrapInNavigationController,
            presentationDelegate: self
        )
    }

    @objc private func handleDlnaCastTapped() {
        MarcoHaptics.selection()
        cancelHudAutoHide()
        let sheet = CinemaDlnaCastSheetController(
            castService: castService,
            mediaURL: resolveNonLoopbackCastURL(),
            mediaTitle: effectiveDisplayTitle(),
            onDismiss: { [weak self] in
                self?.handlePresentedModalDidDismiss()
            }
        )
        MarcoModalPresenter.present(
            sheet,
            from: self,
            options: makePostureAwareModalOptions(
                detents: [.medium, .large],
                preferredFormSheetSize: CGSize(width: 460, height: 520),
                sourceView: topCastButton,
                wrapInNavigationController: true
            )
        )
    }

    @objc private func handleEpisodesTapped() {
        MarcoHaptics.selection()
        guard let line = currentLine(), !line.episodes.isEmpty else {
            showToast("当前片源暂无剧集列表")
            return
        }
        cancelHudAutoHide()
        let sheet = CinemaEpisodesSheetController(
            lineName: line.name,
            episodes: line.episodes,
            selectedIndex: currentEpisodeIndex,
            descending: storage.preferences().episodesDescending,
            onToggleOrder: { [weak self] desc in
                self?.storage.updatePreferences { $0.episodesDescending = desc }
            },
            onSelectEpisode: { [weak self] idx in
                self?.switchToEpisode(index: idx, startPositionMs: 0)
            },
            onDismiss: { [weak self] in
                self?.handlePresentedModalDidDismiss()
            }
        )
        MarcoModalPresenter.present(
            sheet,
            from: self,
            options: makePostureAwareModalOptions(
                detents: [.medium, .large],
                preferredFormSheetSize: CGSize(width: 480, height: 540),
                sourceView: vodToolbarButtonsById["episodes"] ?? bottomBarSurface,
                wrapInNavigationController: true
            )
        )
    }

    @objc private func handleOpenCascadingRouteSheetTapped() {
        MarcoHaptics.selection()
        _ = openCascadingRouteSheet(animated: true)
    }

    @discardableResult
    public func openCascadingRouteSheet(animated: Bool = true) -> CinemaCascadingRouteSheetController {
        cancelHudAutoHide()
        let sheet = CinemaCascadingRouteSheetController(
            store: AppStateStore.shared,
            cmsClient: cmsClient,
            storage: storage,
            currentVideo: context.video,
            currentSite: context.site,
            currentLines: lines,
            currentLineIndex: currentLineIndex,
            aggregatedSources: context.aggregatedSources,
            activeDepotIdentifier: context.activeDepotIdentifier,
            demoPreviewMode: context.demoPreviewMode,
            onDismiss: { [weak self] in
                self?.handlePresentedModalDidDismiss()
            }
        ) { [weak self] selection in
            self?.applyCascadingRouteSelection(selection)
        }
        sheet.overrideUserInterfaceStyle = .dark

        let presented = MarcoModalPresenter.present(
            sheet,
            from: self,
            options: makePostureAwareModalOptions(
                detents: [.medium, .large],
                preferredFormSheetSize: CGSize(width: 540, height: 520),
                sourceView: vodToolbarButtonsById["lines"] ?? bottomBarSurface,
                wrapInNavigationController: false
            ),
            animated: animated
        )
        presented.overrideUserInterfaceStyle = .dark
        sheet.overrideUserInterfaceStyle = .dark
        return sheet
    }

    private func applyCascadingRouteSelection(_ selection: CinemaCascadingRouteSelection) {
        let carryPos = currentPositionMs
        let safeLines = selection.lines.isEmpty ? selection.video.lines : selection.lines
        let safeLineIdx = safeLines.isEmpty ? 0 : min(max(0, selection.lineIndex), safeLines.count - 1)
        let nextEpCount = safeLines.indices.contains(safeLineIdx) ? safeLines[safeLineIdx].episodes.count : 0
        let safeEpIdx = nextEpCount > 0 ? min(max(0, currentEpisodeIndex), nextEpCount - 1) : 0

        context = CinemaPlayerLaunchContext(
            video: selection.video,
            site: selection.site,
            lines: safeLines,
            initialLineIndex: safeLineIdx,
            initialEpisodeIndex: safeEpIdx,
            startPositionMs: carryPos,
            isLive: context.isLive,
            isPrivate: selection.site.isEffectivelyPrivate,
            liveChannelName: context.liveChannelName,
            directStreamURL: nil,
            directHeaders: [:],
            demoPreviewMode: context.demoPreviewMode,
            liveFlatChannels: context.liveFlatChannels,
            liveChannelIndex: context.liveChannelIndex,
            liveEpgUrls: context.liveEpgUrls,
            initialPresentationMode: presentationMode,
            aggregatedSources: selection.aggregatedSources,
            activeDepotIdentifier: selection.depotOptionId
        )
        lines = safeLines
        currentLineIndex = safeLineIdx
        currentEpisodeIndex = safeEpIdx

        syncStateToSharedSession()
        refreshFavoriteButtonAppearance()
        refreshMetadataLabels()
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.lines, .audio, .danmuSubtitle, .skip, .more])
        loadPosterArtworkForNowPlaying()

        let lineName = currentLine()?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? "默认线路"
        let recoveringFromError = !errorOverlaySurface.isHidden || isBuffering
        if recoveringFromError && activeEngineMode == .mpv {
            mpvMetalView.resetEngineForRecovery()
        }
        showToast("已切换：\(selection.site.name) · \(lineName)")
        openCurrentEpisode(
            startPositionMs: carryPos,
            bypassPrewarmer: recoveringFromError,
            ensureProxiesHealthy: true
        )
    }

    @objc private func handleDanmakuToggleTapped() {
        MarcoHaptics.selection()
        let nextEnabled = !danmakuView.isDanmakuEnabled
        danmakuView.isDanmakuEnabled = nextEnabled
        danmuSettings.enabled = nextEnabled
        storage.saveDanmuSettings(danmuSettings)
        refreshDanmakuButtonAppearance()
        scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
        if nextEnabled && !context.demoPreviewMode {
            if danmakuView.loadedCommentCount > 0 {
                danmakuView.setPaused(!isPlaying)
                danmakuView.updatePlaybackTime(ms: currentPositionMs, isPlaying: isPlaying)
                showToast("弹幕已开启")
            } else {
                let hasSourceCandidates = !collectSourceDanmakuCandidates().isEmpty
                showToast(hasSourceCandidates ? "弹幕已开启 · 正在读取源自带弹幕…" : "弹幕已开启")
                fetchDanmakuForCurrentEpisode(userInitiated: true)
            }
        } else {
            if !nextEnabled {
                invalidateInFlightDanmuTasks()
            }
            showToast(nextEnabled ? "弹幕已开启" : "弹幕已关闭")
        }
    }

    @objc private func handleDanmakuSettingsTapped() {
        MarcoHaptics.selection()
        cancelHudAutoHide()
        var lastCommittedEnabled = danmuSettings.enabled
        let sheet = CinemaDanmakuSettingsSheetController(
            settings: danmuSettings,
            onChange: { [weak self] updated in
                guard let self = self else { return }
                self.danmuSettings = updated
                self.danmakuView.applySettings(updated)
                self.danmakuView.isDanmakuEnabled = updated.enabled
                if !updated.enabled {
                    self.invalidateInFlightDanmuTasks()
                }
            },
            onCommit: { [weak self] committed in
                guard let self = self else { return }
                let enabledChanged = (lastCommittedEnabled != committed.enabled)
                lastCommittedEnabled = committed.enabled
                self.danmuSettings = committed
                self.danmakuView.applySettings(committed)
                self.danmakuView.isDanmakuEnabled = committed.enabled
                self.storage.saveDanmuSettings(committed)
                if enabledChanged {
                    self.refreshDanmakuButtonAppearance()
                    self.scheduleLegacyMenuUpdateIfNeeded([.danmuSubtitle])
                    if !committed.enabled {
                        self.invalidateInFlightDanmuTasks()
                    } else if !self.context.demoPreviewMode {
                        if self.danmakuView.loadedCommentCount > 0 {
                            self.danmakuView.setPaused(!self.isPlaying)
                            self.danmakuView.updatePlaybackTime(ms: self.currentPositionMs, isPlaying: self.isPlaying)
                        } else {
                            self.fetchDanmakuForCurrentEpisode(userInitiated: true)
                        }
                    }
                }
            },
            onDismiss: { [weak self] in
                self?.handlePresentedModalDidDismiss()
            }
        )
        MarcoModalPresenter.present(
            sheet,
            from: self,
            options: makePostureAwareModalOptions(
                detents: [.medium],
                preferredFormSheetSize: CGSize(width: 420, height: 460),
                sourceView: vodToolbarButtonsById["danmu_subtitle"] ?? vodToolbarButtonsById["more"] ?? bottomBarSurface,
                wrapInNavigationController: true
            )
        )
    }

    @objc private func handleLockToggleTapped() {
        MarcoHaptics.medium()
        isScreenLocked.toggle()
        let symbol = isScreenLocked ? "lock.fill" : "lock.open"
        lockToggleButton.setSymbol(symbol, pointSize: 16)
        if isScreenLocked {
            setHudVisible(false, animated: true)
            showToast("已锁定屏幕手势")
        } else {
            setHudVisible(true, animated: true)
            showToast("已解除屏幕锁定")
        }
    }

    @objc private func handleOrientationToggleTapped() {
        MarcoHaptics.light()
        let nextMode: CinemaPresentationMode = (presentationMode == .portraitCinema)
            ? .landscapeCinema
            : .portraitCinema
        setPresentationMode(nextMode, animated: true)
    }

    @objc private func handleToggleRemainingTimeDisplay() {
        showRemainingTime.toggle()
        updateScrubberUI()
    }

    @objc private func handleErrorAuthActionTapped() {
        MarcoHaptics.selection()
        cancelHudAutoHide()
        guard let issue = pendingNetdiskAuthIssue else {
            ConfigCenterViewController.presentSheet(from: self, store: AppStateStore.shared)
            attachExternalModalDismissDelegateIfNeeded()
            return
        }
        let canonicalKey = NetdiskService.canonicalDriveKey(issue.driveKey)
        let provider = NetdiskProvider.fromKey(canonicalKey)
        guard let driveKind = NetdiskDriveKind(identifier: canonicalKey) else {
            ConfigCenterViewController.presentSheet(
                from: self,
                store: AppStateStore.shared,
                initialDriveFilter: provider
            )
            attachExternalModalDismissDelegateIfNeeded()
            return
        }
        let driveName = NetdiskDriveInfo.info(for: canonicalKey)?.providerName ?? driveKind.displayName

        NetdiskWebAuthViewController.present(
            from: self,
            drive: driveKind,
            urlString: nil,
            qrUrlString: ""
        ) { [weak self] result in
            guard let self = self else { return }
            guard let result = result else {
                self.handlePresentedModalDidDismiss()
                return
            }
            switch result {
            case .credential(let raw):
                self.handlePresentedModalDidDismiss()
                self.saveNetdiskAuthCredentialAndRetry(
                    rawCredential: raw,
                    driveKey: driveKind.providerKey,
                    driveName: driveName
                )
            case .bizExt(let biz):
                if let refreshToken = NetdiskService.extractAliRefreshTokenFromBizExt(biz) {
                    self.handlePresentedModalDidDismiss()
                    self.saveNetdiskAuthCredentialAndRetry(
                        rawCredential: "ali_token=\(refreshToken)",
                        driveKey: driveKind.providerKey,
                        driveName: driveName
                    )
                } else {
                    self.showToast("未能解析\(driveName)网页回调，请使用扫码登录")
                    self.cancelHudAutoHide()
                    ConfigCenterViewController.presentSheet(
                        from: self,
                        store: AppStateStore.shared,
                        initialDriveFilter: provider
                    )
                    self.attachExternalModalDismissDelegateIfNeeded()
                }
            case .openScanApp:
                self.cancelHudAutoHide()
                ConfigCenterViewController.presentSheet(
                    from: self,
                    store: AppStateStore.shared,
                    initialDriveFilter: provider
                )
                self.attachExternalModalDismissDelegateIfNeeded()
            }
        }
    }

    private func saveNetdiskAuthCredentialAndRetry(
        rawCredential: String,
        driveKey: String,
        driveName: String
    ) {
        let trimmed = rawCredential.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            showToast("未获取到有效的\(driveName)授权凭证")
            return
        }
        setBufferingOverlay(visible: true, text: "正在验证并保存\(driveName)授权...")
        Task { [weak self] in
            guard let self = self else { return }
            do {
                var normalized = NetdiskSessionValidator.normalizeCredential(
                    driveKey: driveKey,
                    rawCredential: trimmed
                )
                if driveKey == "quark" {
                    normalized = try await AppStateStore.shared.netdiskService.validateQuarkSessionCookie(normalized)
                } else if !NetdiskSessionValidator.isUsable(driveKey: driveKey, credential: normalized) {
                    throw MarcoError.invalidFormat("\(driveName)授权凭证无效，请重新登录")
                }
                try self.storage.setNetdiskCredential(normalized, for: driveKey)
                await MainActor.run {
                    self.pendingNetdiskAuthIssue = nil
                    self.pendingNetdiskAuthPriorCredential = ""
                    self.errorAuthActionButton.isHidden = true
                    self.errorOverlaySurface.isHidden = true
                    _ = AppStateStore.shared.syncAllNetdiskCredentials()
                    MarcoHaptics.success()
                    self.showToast("\(driveName)授权成功，正在继续播放")
                    self.openCurrentEpisode(startPositionMs: self.currentPositionMs)
                }
            } catch {
                await MainActor.run {
                    MarcoHaptics.error()
                    self.setBufferingOverlay(visible: false, text: nil)
                    self.showToast(error.localizedDescription)
                }
            }
        }
    }

    @objc private func handleErrorRetryTapped() {
        pendingNetdiskAuthIssue = nil
        pendingNetdiskAuthPriorCredential = ""
        errorAuthActionButton.isHidden = true
        errorOverlaySurface.isHidden = true
        if activeEngineMode == .mpv {
            mpvMetalView.resetEngineForRecovery()
        }
        openCurrentEpisode(
            startPositionMs: currentPositionMs,
            bypassPrewarmer: true,
            ensureProxiesHealthy: true
        )
    }

    @objc private func handleErrorSwitchLineTapped() {
        pendingNetdiskAuthIssue = nil
        pendingNetdiskAuthPriorCredential = ""
        errorAuthActionButton.isHidden = true
        if lines.count > 1 {
            errorOverlaySurface.isHidden = true
            let nextLine = (currentLineIndex + 1) % lines.count
            switchToLine(index: nextLine)
            return
        }
        if context.isLive, let epCount = lines.first?.episodes.count, epCount > 1 {
            errorOverlaySurface.isHidden = true
            let nextEp = (currentEpisodeIndex + 1) % epCount
            showToast("已切换至备用直播线路 \(nextEp + 1)")
            switchToEpisode(index: nextEp, startPositionMs: 0)
            return
        }
        if !context.isLive {
            errorOverlaySurface.isHidden = true
            _ = openCascadingRouteSheet(animated: true)
            return
        }
        showToast("暂无其他备用线路")
    }

    // MARK: - Precision Scrubber Handlers (Thumb Halo + Floating Time Preview Bubble)

    private func updateScrubberVisualTracks() {
        let trackWidth = scrubberBaseTrackView.bounds.width
        let sliderBounds = progressSlider.bounds
        guard trackWidth > 1.0, sliderBounds.width > 1.0 else { return }

        let playedFraction = min(max(progressSlider.value, 0), 1)
        let bufferedFraction = max(min(max(bufferedProgressView.progress, 0), 1), playedFraction)
        let trackRect = progressSlider.trackRect(forBounds: sliderBounds)
        let sliderMinX = progressSlider.frame.minX
        let baseMinX = scrubberBaseTrackView.frame.minX

        let targetPlayedW: CGFloat
        if playedFraction <= 0.0001 {
            targetPlayedW = 0
        } else if playedFraction >= 0.9999 {
            targetPlayedW = trackWidth
        } else {
            let thumbMidX = progressSlider.thumbRect(
                forBounds: sliderBounds,
                trackRect: trackRect,
                value: playedFraction
            ).midX
            targetPlayedW = min(trackWidth, max(0, (sliderMinX + thumbMidX) - baseMinX))
        }

        let targetBufferedW: CGFloat
        if bufferedFraction <= 0.0001 {
            targetBufferedW = 0
        } else if bufferedFraction >= 0.9999 {
            targetBufferedW = trackWidth
        } else {
            let bufMidX = progressSlider.thumbRect(
                forBounds: sliderBounds,
                trackRect: trackRect,
                value: bufferedFraction
            ).midX
            targetBufferedW = min(trackWidth, max(targetPlayedW, (sliderMinX + bufMidX) - baseMinX))
        }

        if abs((scrubberPlayedWidthConstraint?.constant ?? -1) - targetPlayedW) > 0.25 {
            scrubberPlayedWidthConstraint?.constant = targetPlayedW
        }
        if abs((scrubberBufferedWidthConstraint?.constant ?? -1) - targetBufferedW) > 0.25 {
            scrubberBufferedWidthConstraint?.constant = targetBufferedW
        }
    }

    private func setScrubberTrackExpanded(_ expanded: Bool, animated: Bool) {
        let targetH: CGFloat = expanded ? 5.5 : 3.5
        let targetR: CGFloat = targetH * 0.5
        scrubberTrackHeightConstraint?.constant = targetH
        let apply = {
            self.scrubberBaseTrackView.layer.cornerRadius = targetR
            self.scrubberBufferedFillView.layer.cornerRadius = targetR
            self.scrubberPlayedFillView.layer.cornerRadius = targetR
            self.scrubberContainer.layoutIfNeeded()
        }
        if animated && !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(withDuration: 0.16, delay: 0, options: [.curveEaseOut, .beginFromCurrentState], animations: apply)
        } else {
            apply()
        }
    }

    @objc private func handleScrubberTapped(_ tap: UITapGestureRecognizer) {
        guard !isScrubbing, !context.isLive, currentDurationMs > 0 else { return }
        let sliderBounds = progressSlider.bounds
        guard sliderBounds.width > 4.0 else { return }
        let trackRect = progressSlider.trackRect(forBounds: sliderBounds)
        let minMidX = progressSlider.thumbRect(forBounds: sliderBounds, trackRect: trackRect, value: 0).midX
        let maxMidX = progressSlider.thumbRect(forBounds: sliderBounds, trackRect: trackRect, value: 1).midX
        let span = max(1.0, maxMidX - minMidX)
        let x = tap.location(in: progressSlider).x
        let fraction = Float(min(max((x - minMidX) / span, 0), 1))
        progressSlider.setValue(fraction, animated: false)
        let targetMs = Int64((Double(fraction) * Double(currentDurationMs)).rounded())
        elapsedTimeLabel.text = Self.formatTime(ms: targetMs)
        let remMs = max(0, currentDurationMs - targetMs)
        remainingTimeLabel.text = showRemainingTime ? "-\(Self.formatTime(ms: remMs))" : Self.formatTime(ms: currentDurationMs)
        updateScrubberVisualTracks()
        MarcoHaptics.selection()
        seekToPosition(ms: targetMs)
    }

    private func updateScrubberPreviewOverlay(targetMs: Int64) {
        updateScrubberVisualTracks()
        let trackRect = progressSlider.trackRect(forBounds: progressSlider.bounds)
        let thumbRect = progressSlider.thumbRect(
            forBounds: progressSlider.bounds,
            trackRect: trackRect,
            value: progressSlider.value
        )
        let thumbMidX = thumbRect.midX
        scrubThumbHaloCenterXConstraint?.constant = thumbMidX
        scrubPreviewCenterXConstraint?.constant = thumbMidX

        let deltaMs = targetMs - scrubStartPositionMs
        let sign = deltaMs >= 0 ? "+" : "-"
        scrubPreviewLabel.text = "\(Self.formatTime(ms: targetMs)) (\(sign)\(Self.formatTime(ms: abs(deltaMs))))"
        scrubberContainer.layoutIfNeeded()
        hudContainerView.layoutIfNeeded()
    }

    @objc private func handleScrubberTouchDown() {
        isScrubbing = true
        scrubStartPositionMs = currentPositionMs
        cancelHudAutoHide()
        setScrubberTrackExpanded(true, animated: true)
        guard currentDurationMs > 0 else { return }

        let targetMs = Int64((Double(progressSlider.value) * Double(currentDurationMs)).rounded())
        updateScrubberPreviewOverlay(targetMs: targetMs)
        scrubThumbHaloView.isHidden = false
        scrubPreviewBubble.isHidden = false
        scrubThumbHaloView.transform = CGAffineTransform(scaleX: 0.72, y: 0.72)
        scrubPreviewBubble.transform = CGAffineTransform(translationX: 0, y: 6).scaledBy(x: 0.92, y: 0.92)
        UIView.animate(withDuration: 0.16, delay: 0, options: [.curveEaseOut, .beginFromCurrentState]) {
            self.scrubThumbHaloView.alpha = 1
            self.scrubThumbHaloView.transform = .identity
            self.scrubPreviewBubble.alpha = 1
            self.scrubPreviewBubble.transform = .identity
        }
    }

    @objc private func handleScrubberValueChanged() {
        updateScrubberVisualTracks()
        guard currentDurationMs > 0 else { return }
        let targetMs = Int64((Double(progressSlider.value) * Double(currentDurationMs)).rounded())
        elapsedTimeLabel.text = Self.formatTime(ms: targetMs)
        let remMs = max(0, currentDurationMs - targetMs)
        remainingTimeLabel.text = showRemainingTime ? "-\(Self.formatTime(ms: remMs))" : Self.formatTime(ms: currentDurationMs)
        updateScrubberPreviewOverlay(targetMs: targetMs)
    }

    @objc private func handleScrubberTouchUp() {
        isScrubbing = false
        setScrubberTrackExpanded(false, animated: true)
        updateScrubberVisualTracks()
        UIView.animate(withDuration: 0.18, delay: 0, options: [.curveEaseIn, .beginFromCurrentState], animations: {
            self.scrubThumbHaloView.alpha = 0
            self.scrubPreviewBubble.alpha = 0
        }) { _ in
            if !self.isScrubbing {
                self.scrubThumbHaloView.isHidden = true
                self.scrubPreviewBubble.isHidden = true
            }
        }
        guard currentDurationMs > 0 else { return }
        let targetMs = Int64((Double(progressSlider.value) * Double(currentDurationMs)).rounded())
        seekToPosition(ms: targetMs)
    }

    // MARK: - Magic Keyboard Shortcuts

    @objc private func handleKeyTogglePlayPause() { togglePlayPause() }
    @objc private func handleKeySeekBackward() { seekRelative(deltaMs: -10_000) }
    @objc private func handleKeySeekForward() { seekRelative(deltaMs: 10_000) }
    @objc private func handleKeyVolumeUp() {
        let next = avEngine.setSystemVolume(avEngine.currentSystemVolume() + 0.1)
        showTemporaryGesturePill(symbol: "speaker.wave.2.fill", text: "\(Int((next * 100).rounded()))%", progress: next)
    }
    @objc private func handleKeyVolumeDown() {
        let next = avEngine.setSystemVolume(avEngine.currentSystemVolume() - 0.1)
        showTemporaryGesturePill(
            symbol: next <= 0.01 ? "speaker.slash.fill" : "speaker.wave.1.fill",
            text: "\(Int((next * 100).rounded()))%",
            progress: next
        )
    }
    @objc private func handleKeyClose() { closePlayer() }
    @objc private func handleKeyToggleDanmaku() {
        guard !context.isLive else { return }
        handleDanmakuToggleTapped()
    }
    @objc private func handleKeyOpenEpisodes() {
        if context.isLive {
            handleOpenLiveChannelPickerTapped()
        } else {
            handleEpisodesTapped()
        }
    }

    // MARK: - HUD Visibility & Visual Updates

    @discardableResult
    private func applyHudVisibilityStateForCurrentPosture(
        hideFullyTransparentViews: Bool = true
    ) -> Bool {
        if isReturningToMiniPortrait || isDismissing {
            hudContainerView.isHidden = true
            hudContainerView.alpha = 0.0
            hudContainerView.isUserInteractionEnabled = false
            lockToggleButton.isHidden = true
            lockToggleButton.alpha = 0.0
            aiFloatingButton.isHidden = true
            aiFloatingButton.alpha = 0.0
            aiFloatingButton.isUserInteractionEnabled = false
            mergedTopRightMoreButton.isHidden = true
            mergedTopRightMoreButton.alpha = 0.0
            clearLogoAdjustPanel.isHidden = true
            clearLogoAdjustPanel.alpha = 0.0
            subtitleAdjustPanel.isHidden = true
            subtitleAdjustPanel.alpha = 0.0
            speedAdjustPanel.isHidden = true
            speedAdjustPanel.alpha = 0.0
            alwaysClockSurface.isHidden = true
            alwaysClockSurface.alpha = 0.0
            isClearLogoAdjustPanelVisible = false
            isSubtitleAdjustPanelVisible = false
            isSpeedAdjustPanelVisible = false
            return false
        }
        let snapshot = activePostureSnapshot ?? resolvedPostureSnapshot()
        let isTabletop = snapshot.isDuoTabletop
        let visible = isHudVisible
        let effectiveHudVisible = visible && !isAnyInlineAdjustPanelVisible

        var needsVisibleOverlayLayout = false
        let isPortraitHorizontalStage = shouldUsePortraitHorizontalDeck(
            snapshot: snapshot,
            effectiveSize: view.bounds.size
        )
        if !isPortraitHorizontalStage {
            let targetDanmakuTop: CGFloat = isTabletop ? 12 : (effectiveHudVisible ? 88 : 12)
            if let danmakuTop = danmakuTopConstraint, abs(danmakuTop.constant - targetDanmakuTop) > 0.5 {
                danmakuTop.constant = targetDanmakuTop
                if !danmakuView.isHidden {
                    needsVisibleOverlayLayout = true
                }
            }
            let safeOffset = CGFloat(
                DuoPostureLayoutMath.subtitleSafeBottomOffset(
                    for: snapshot.metrics,
                    safeAreaBottom: Double(view.safeAreaInsets.bottom),
                    isHudVisible: effectiveHudVisible
                )
            )
            let targetSubBottom = effectiveSubtitleBottomConstant(
                baseSafeOffset: safeOffset,
                isPortraitDeck: false
            )
            if let subBottom = subtitleBottomConstraint, abs(subBottom.constant - targetSubBottom) > 0.5 {
                subBottom.constant = targetSubBottom
                if !subtitleBackdropView.isHidden {
                    needsVisibleOverlayLayout = true
                }
            }
        } else {
            let targetSubBottom = effectiveSubtitleBottomConstant(
                baseSafeOffset: 10.0,
                isPortraitDeck: true
            )
            if let subBottom = subtitleBottomConstraint, abs(subBottom.constant - targetSubBottom) > 0.5 {
                subBottom.constant = targetSubBottom
                if !subtitleBackdropView.isHidden {
                    needsVisibleOverlayLayout = true
                }
            }
        }

        let hudTargetAlpha: CGFloat
        if isTabletop {
            // Tabletop Cinema Mode: top screen stays 100% pure unobstructed video stage (`topHudContainer` hidden),
            // while the dedicated lower touch console (`duoTabletopDeckAccessoryBar` + transport + `bottomBarSurface`)
            // remains touch-accessible strictly below the horizontal fold crease!
            hudTargetAlpha = isAnyInlineAdjustPanelVisible ? 0.0 : 1.0
            if hudTargetAlpha > 0.01 {
                hudContainerView.isHidden = false
            }
            hudContainerView.alpha = hudTargetAlpha
            hudContainerView.isUserInteractionEnabled = !isAnyInlineAdjustPanelVisible
            topHudContainer.isHidden = true
            topHudContainer.alpha = 0.0
            topHudContainer.isUserInteractionEnabled = false
            backButtonGlass.isHidden = true
            backButtonGlass.alpha = 0.0
            backButtonGlass.isUserInteractionEnabled = false
            topRightGlassCapsule.isHidden = true
            topRightGlassCapsule.alpha = 0.0
            topRightGlassCapsule.isUserInteractionEnabled = false
            mergedTopRightMoreButton.isHidden = true
            mergedTopRightMoreButton.alpha = 0.0
            mergedTopRightMoreButton.isUserInteractionEnabled = false
            topScrimLayer.opacity = 0.0
            bottomScrimLayer.opacity = 0.0
            duoTabletopDeckAccessoryBar.isHidden = false
            duoTabletopDeckAccessoryBar.alpha = isScreenLocked ? 0.45 : 1.0
            duoTabletopDeckAccessoryBar.isUserInteractionEnabled = !isScreenLocked
            bottomBarSurface.alpha = isScreenLocked ? 0.45 : 1.0
            bottomBarSurface.isUserInteractionEnabled = !isScreenLocked
            centerTransportStack.alpha = isScreenLocked ? 0.0 : 1.0
            centerTransportStack.isUserInteractionEnabled = !isScreenLocked
            portraitToLandscapeButton.alpha = 0.0
        } else {
            let usesMergedMore = (activeDuoHudMode == .duoOuterLandscapeTopLeftCamera)
            hudTargetAlpha = effectiveHudVisible ? 1.0 : 0.0
            if hudTargetAlpha > 0.01 {
                hudContainerView.isHidden = false
            }
            hudContainerView.alpha = hudTargetAlpha
            hudContainerView.isUserInteractionEnabled = effectiveHudVisible
            topHudContainer.isHidden = false
            topHudContainer.alpha = 1.0
            topHudContainer.isUserInteractionEnabled = true
            backButtonGlass.isHidden = false
            backButtonGlass.alpha = 1.0
            backButtonGlass.isUserInteractionEnabled = true
            topRightGlassCapsule.isHidden = usesMergedMore
            topRightGlassCapsule.alpha = usesMergedMore ? 0.0 : 1.0
            topRightGlassCapsule.isUserInteractionEnabled = !usesMergedMore
            mergedTopRightMoreButton.isHidden = !usesMergedMore
            mergedTopRightMoreButton.alpha = usesMergedMore ? 1.0 : 0.0
            mergedTopRightMoreButton.isUserInteractionEnabled = usesMergedMore
            topScrimLayer.opacity = 1.0
            bottomScrimLayer.opacity = 1.0
            duoTabletopDeckAccessoryBar.isHidden = true
            duoTabletopDeckAccessoryBar.alpha = 0.0
            duoTabletopDeckAccessoryBar.isUserInteractionEnabled = false
            bottomBarSurface.alpha = 1.0
            bottomBarSurface.isUserInteractionEnabled = true
            centerTransportStack.alpha = 1.0
            centerTransportStack.isUserInteractionEnabled = true
            portraitToLandscapeButton.alpha = (presentationMode == .portraitCinema) ? 1.0 : 0.0
        }

        let lockTargetAlpha: CGFloat = (!isAnyInlineAdjustPanelVisible && (visible || isScreenLocked))
            ? (isScreenLocked ? 0.65 : 1.0)
            : 0.0
        if lockTargetAlpha > 0.01 {
            lockToggleButton.isHidden = false
        }
        lockToggleButton.alpha = lockTargetAlpha

        let showAiFloating = effectiveHudVisible && !isScreenLocked && !context.isLive
        if showAiFloating {
            aiFloatingButton.isHidden = false
        } else if context.isLive {
            aiFloatingButton.isHidden = true
        }
        aiFloatingButton.alpha = showAiFloating ? 1.0 : 0.0
        aiFloatingButton.isUserInteractionEnabled = showAiFloating

        let showTvTimeClock = alwaysShowClock && !isAnyInlineAdjustPanelVisible && (isTabletop || !visible)
        let wasClockHiddenOrTransparent = alwaysClockSurface.isHidden || alwaysClockSurface.alpha < 0.01
        if showTvTimeClock && wasClockHiddenOrTransparent {
            UIView.performWithoutAnimation {
                alwaysClockSurface.isHidden = false
                updateClockText(force: true)
                updateAlwaysClockPlaybackTime(force: true)
                positionAlwaysClockSurfaceFrame()
            }
        } else if showTvTimeClock {
            alwaysClockSurface.isHidden = false
        }
        alwaysClockSurface.alpha = showTvTimeClock ? 1.0 : 0.0
        if showTvTimeClock && wasClockHiddenOrTransparent {
            UIView.performWithoutAnimation {
                updatePlayerClearLogoLayout()
            }
        }

        // Req #2: ClearLogo ALWAYS auto-hides when HUD is pulled up (never co-displayed with HUD!)
        if !context.isLive && playerClearLogoVisibilityMode != .hidden && resolvedPlayerClearLogoImage != nil {
            let clearLogoTargetAlpha = resolvedClearLogoTargetAlpha(
                hudVisible: visible,
                isTabletop: isTabletop
            )
            if clearLogoTargetAlpha > 0.01 {
                clearLogoOverlayImageView.isHidden = false
            }
            clearLogoOverlayImageView.alpha = clearLogoTargetAlpha
        }

        if hideFullyTransparentViews {
            finalizeHiddenStatesAfterHudVisibilityTransition()
        }
        return needsVisibleOverlayLayout
    }

    private func finalizeHiddenStatesAfterHudVisibilityTransition() {
        if hudContainerView.alpha < 0.01 {
            hudContainerView.isHidden = true
        }
        if lockToggleButton.alpha < 0.01 {
            lockToggleButton.isHidden = true
        }
        if aiFloatingButton.alpha < 0.01 {
            aiFloatingButton.isHidden = true
        }
        if alwaysClockSurface.alpha < 0.01 {
            alwaysClockSurface.isHidden = true
        }
    }

    private func setHudVisible(_ visible: Bool, animated: Bool) {
        guard !isDismissing, !isReturningToMiniPortrait else { return }
        let wasHudVisible = isHudVisible
        isHudVisible = visible
        hudVisibilityAnimationGeneration += 1
        let generation = hudVisibilityAnimationGeneration
        if visible {
            // Pulling up HUD hides ClearLogo immediately and cancels any pending fade timer.
            clearLogoAutoFadeWorkItem?.cancel()
            clearLogoAutoFadeWorkItem = nil
            // Sync scrubber immediately before fading in since updates are paused while HUD is hidden.
            if !isScrubbing {
                updateScrubberUI(force: true)
            }
        } else if wasHudVisible {
            // Hiding HUD gives `.fadeWithHud` ClearLogo a fresh brief unobstructed reveal window.
            isClearLogoTemporarilyFadedOut = false
        }
        if animated && !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(
                withDuration: 0.22,
                delay: 0,
                options: [.allowUserInteraction, .beginFromCurrentState],
                animations: {
                    let needsOverlayLayout = self.applyHudVisibilityStateForCurrentPosture(
                        hideFullyTransparentViews: false
                    )
                    if needsOverlayLayout {
                        self.view.layoutIfNeeded()
                    }
                },
                completion: { [weak self] _ in
                    guard let self = self, self.hudVisibilityAnimationGeneration == generation else { return }
                    self.finalizeHiddenStatesAfterHudVisibilityTransition()
                }
            )
        } else {
            let needsOverlayLayout = applyHudVisibilityStateForCurrentPosture(
                hideFullyTransparentViews: true
            )
            if needsOverlayLayout {
                view.layoutIfNeeded()
            }
        }
        setNeedsUpdateOfHomeIndicatorAutoHidden()
        if visible {
            scheduleHudAutoHide()
        } else {
            cancelHudAutoHide()
            scheduleClearLogoAutoFadeIfNeeded()
        }
    }

    private func flashLockButton() {
        lockToggleButton.isHidden = false
        lockToggleButton.alpha = 1.0
        UIView.animate(
            withDuration: 0.25,
            delay: 1.6,
            options: [.allowUserInteraction, .beginFromCurrentState],
            animations: {
                self.lockToggleButton.alpha = self.isScreenLocked ? 0.35 : 0.0
            },
            completion: { [weak self] _ in
                guard let self = self else { return }
                if self.lockToggleButton.alpha < 0.01 {
                    self.lockToggleButton.isHidden = true
                }
            }
        )
    }

    private func scheduleHudAutoHide() {
        cancelHudAutoHide()
        guard isPlaying, !isScrubbing, !context.demoPreviewMode, !isHudAutoHideSuspended else { return }
        let work = DispatchWorkItem { [weak self] in
            guard let self = self,
                  self.isPlaying,
                  !self.isScrubbing,
                  !self.context.demoPreviewMode,
                  !self.isHudAutoHideSuspended
            else {
                return
            }
            self.setHudVisible(false, animated: true)
        }
        hudAutoHideWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 4.5, execute: work)
    }

    private func cancelHudAutoHide() {
        hudAutoHideWorkItem?.cancel()
        hudAutoHideWorkItem = nil
    }

    private func handleHudMenuWillDisplay() {
        activePresentedMenuCount += 1
        cancelHudAutoHide()
        if !isHudVisible {
            setHudVisible(true, animated: false)
        }
    }

    private func handleHudMenuWillEnd() {
        activePresentedMenuCount = max(0, activePresentedMenuCount - 1)
        if !isHudAutoHideSuspended && isHudVisible {
            scheduleHudAutoHide()
        }
    }

    private func handlePresentedModalDidDismiss() {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, !self.isDismissing else { return }
            self.refreshAiFloatingButtonAppearance()
            self.scheduleLegacyMenuUpdateIfNeeded([.aiFloating, .danmuSubtitle])
            if let pending = self.pendingAiQuickAction, self.presentedViewController == nil {
                self.pendingAiQuickAction = nil
                if AppStateStore.shared.isAiLabUnlocked
                    && (pending == .openLabSettings || self.hasUsableAiCredentials())
                {
                    self.executePendingAiQuickAction(pending)
                }
            }
            if self.isHudVisible && !self.isHudAutoHideSuspended {
                self.scheduleHudAutoHide()
            }
        }
    }

    private func attachExternalModalDismissDelegateIfNeeded() {
        if let presented = presentedViewController,
           presented.presentationController?.delegate == nil
        {
            presented.presentationController?.delegate = self
        }
    }

    private func showToast(_ message: String) {
        toastHideWorkItem?.cancel()
        toastLabel.text = message
        toastPill.isHidden = false
        toastPill.alpha = 0
        UIView.animate(withDuration: 0.18) {
            self.toastPill.alpha = 1
        }
        let work = DispatchWorkItem { [weak self] in
            guard let self = self else { return }
            UIView.animate(withDuration: 0.22, animations: {
                self.toastPill.alpha = 0
            }) { _ in
                if self.toastPill.alpha == 0 {
                    self.toastPill.isHidden = true
                }
            }
        }
        toastHideWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.4, execute: work)
    }

    private func setBufferingOverlay(visible: Bool, text: String?) {
        isBuffering = visible
        playbackSession.isBuffering = visible
        if let text = text {
            bufferingLabel.text = text
        }
        bufferingContainer.isHidden = !visible
        if visible {
            bufferingIndicator.startAnimating()
        } else {
            bufferingIndicator.stopAnimating()
        }
    }

    private func showPlaybackError(_ detail: String) {
        if let authIssue = MarcoError.inferNetdiskAuthIssue(from: detail) {
            showNetdiskAuthError(authIssue)
            return
        }
        pendingNetdiskAuthIssue = nil
        pendingNetdiskAuthPriorCredential = ""
        errorTitleLabel.text = "播放暂时遇到问题"
        let effectiveDetail: String = {
            let trimmed = detail.trimmingCharacters(in: .whitespacesAndNewlines)
            let lower = trimmed.lowercased()
            if trimmed.isEmpty || lower == "loading failed" || lower.contains("loading failed") {
                if let sid = activeHeaderProxySessionId,
                   let upstream = headerProxy.lastUpstreamFailureReason(forSessionId: sid),
                   !upstream.isEmpty
                {
                    return upstream
                }
                if let cached = lastProxyUpstreamFailureForCurrentLoad, !cached.isEmpty {
                    return cached
                }
            }
            return detail
        }()
        let friendly = MarcoError.friendlyPlaybackDiagnostic(
            effectiveDetail,
            site: context.site,
            lineName: currentLine()?.name ?? ""
        )
        lastPlaybackErrorSummary = friendly
        errorDetailLabel.text = friendly
        errorAuthActionButton.isHidden = true
        errorAiDiagnoseButton.isHidden = context.isPrivate || context.isLive
        let canSwitchLine = lines.count > 1 || (context.isLive && (lines.first?.episodes.count ?? 0) > 1)
        errorSwitchLineButton.isHidden = !canSwitchLine
        errorOverlaySurface.isHidden = false
        syncFloatingAiWindowTelemetry(force: true)
        flushErrorOverlayLayout()
        setHudVisible(true, animated: true)
    }

    private func showNetdiskAuthError(_ issue: (driveKey: String, isExpired: Bool, message: String)) {
        let canonicalKey = NetdiskService.canonicalDriveKey(issue.driveKey)
        pendingNetdiskAuthIssue = (canonicalKey, issue.isExpired, issue.message)
        pendingNetdiskAuthPriorCredential = storage.netdiskCredential(for: canonicalKey)

        let driveName = NetdiskDriveInfo.info(for: canonicalKey)?.providerName
            ?? NetdiskDriveKind(identifier: canonicalKey)?.displayName
            ?? "网盘"
        errorTitleLabel.text = issue.isExpired ? "\(driveName)授权已失效" : "需要登录\(driveName)"
        errorDetailLabel.text = issue.message
        errorAuthActionButton.setContent(title: "扫码 / 授权登录", symbolName: "qrcode.viewfinder")
        errorAuthActionButton.isHidden = false

        let canSwitchLine = lines.count > 1 || (context.isLive && (lines.first?.episodes.count ?? 0) > 1)
        errorSwitchLineButton.isHidden = !canSwitchLine
        errorOverlaySurface.isHidden = false
        flushErrorOverlayLayout()
        setHudVisible(true, animated: true)
    }

    private func flushErrorOverlayLayout() {
        view.setNeedsLayout()
        view.layoutIfNeeded()
        errorOverlaySurface.setNeedsLayout()
        errorOverlaySurface.layoutIfNeeded()
        errorOverlaySurface.contentView.setNeedsLayout()
        errorOverlaySurface.contentView.layoutIfNeeded()
    }

    private func refreshMetadataLabels() {
        if context.isLive {
            titleLabel.text = effectiveDisplayTitle()
            if let ch = activeLiveChannel() {
                liveStationBadgeView.isHidden = false
                liveStationBadgeView.configure(channel: ch)
            } else {
                liveStationBadgeView.isHidden = true
            }
        } else {
            liveStationBadgeView.isHidden = true
            let baseTitle = effectiveDisplayTitle()
            if let ep = currentEpisode() {
                let epName = ep.name.trimmingCharacters(in: .whitespacesAndNewlines)
                if !epName.isEmpty && epName != baseTitle && !baseTitle.contains(epName) {
                    titleLabel.text = "\(baseTitle) · \(epName)"
                } else {
                    titleLabel.text = baseTitle
                }
            } else {
                titleLabel.text = baseTitle
            }
        }
        updateSpecBadgesUI()
        updateLiveEpgUI()
    }

    private func updateSpecBadgesUI() {
        // 1. Borderless Live pulsing indicator
        livePulseBadgeView.isHidden = !context.isLive
        if context.isLive {
            livePulseBadgeView.startPulseIfNeeded()
        } else {
            livePulseBadgeView.stopPulse()
        }

        // 2. Resolve real decoded media parameters + playback metadata into borderless monochrome studio emblems
        let activeStreamURL = currentResolvedURL ?? URL(string: currentOriginalStreamURL)
        let hintTexts: [String] = context.isLive
            ? []
            : [
                currentLine()?.name ?? "",
                currentEpisode()?.name ?? "",
                context.video.remarks,
            ].filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

        let resolved = CinemaMediaBadgeResolver.resolve(
            spec: currentTrackSpec,
            hintTexts: hintTexts,
            streamURL: context.isLive ? nil : activeStreamURL
        )

        func applyEmblem(_ view: CinemaSpecBadgePill, item: CinemaMediaBadgeItem?) {
            guard let item = item else {
                view.isHidden = true
                return
            }
            view.isHidden = false
            view.configure(item: item)
        }

        applyEmblem(resolutionBadgePill, item: resolved.resolution)
        applyEmblem(dolbyBadgePill, item: resolved.dynamicRange)
        applyEmblem(audioSpecBadgePill, item: resolved.audioCodec)
        applyEmblem(audioChannelsBadgePill, item: resolved.audioChannels)
        applyEmblem(codecSpecBadgePill, item: resolved.videoCodec)
        applyEmblem(sourceSpecBadgePill, item: resolved.source)
        applyEmblem(containerSpecBadgePill, item: resolved.container)
        applyEmblem(fpsSpecBadgePill, item: resolved.fps)

        // 3. Borderless 4-Tier Intelligent Decoder Strategy emblem (tap opens 4-tier manual selector menu)
        let isThermalDowngrade = activeAdaptivePlan?.thermalDowngradeActive ?? false
        let strategyText: String
        if let plan = activeAdaptivePlan, !plan.strategyBadge.isEmpty {
            strategyText = plan.strategyBadge
        } else {
            strategyText = isThermalDowngrade ? "温控·\(activeDecoderTier.shortLabel)" : activeDecoderTier.shortLabel
        }
        let strategySymbol = isThermalDowngrade
            ? "flame.fill"
            : (activeDecoderTier.engineMode == .mpv ? "cpu" : "tv")
        strategyBadgeButton.configure(
            title: strategyText,
            symbolName: strategySymbol,
            isThermalWarning: isThermalDowngrade
        )

        // 4. Live Mode Inline EPG Current Programme (borderless subtle white caption)
        if context.isLive, let prog = currentLiveEpgSchedule?.currentProgramme() {
            liveEpgInlinePill.isHidden = false
            liveEpgInlinePill.configureBorderlessText(
                "正在播出：\(prog.title)",
                textColor: UIColor.white.withAlphaComponent(0.88)
            )
        } else {
            liveEpgInlinePill.isHidden = true
        }
    }

    private func effectiveDisplayTitle() -> String {
        if context.isLive {
            if let ch = currentLiveChannelName, !ch.isEmpty {
                return ch
            }
            if let fallback = context.liveChannelName, !fallback.isEmpty {
                return fallback
            }
        }
        return context.video.title.isEmpty ? "Marco Cinema" : context.video.title
    }

    private func effectiveDisplaySubtitle() -> String {
        if context.isLive {
            if let prog = currentLiveEpgSchedule?.currentProgramme() {
                return "正在播出：\(prog.title)"
            }
            return activeLiveChannel()?.group ?? context.site?.name ?? "电视直播"
        }
        var parts: [String] = []
        if let ep = currentEpisode(), !ep.name.isEmpty {
            parts.append(ep.name)
        }
        if let line = currentLine(), !line.name.isEmpty {
            parts.append(line.name)
        }
        if !currentResolutionBadge.isEmpty {
            parts.append(currentResolutionBadge)
        }
        if currentTrackSpec.isDolbyVision {
            parts.append("Dolby Vision")
        } else if currentTrackSpec.isHdr || (activeEngineMode == .avplayer && avEngine.state.isHdr) {
            parts.append("HDR")
        }
        return parts.isEmpty ? (context.demoPreviewMode ? "4K Dolby Vision · 影院演示模式" : "影院播放") : parts.joined(separator: " · ")
    }

    private func refreshDanmakuButtonAppearance() {
        vodToolbarButtonsById["danmu_subtitle"]?.setContent(
            title: "字幕/弹幕",
            symbolName: "captions.bubble.fill"
        )
    }

    private func refreshEpisodeNavigationVisibility() {
        let epCount = currentLine()?.episodes.count ?? 0
        if let epBtn = vodToolbarButtonsById["episodes"] {
            epBtn.isEnabled = epCount > 0
            epBtn.alpha = epCount > 0 ? 1.0 : 0.55
        }
        nextEpisodeButton.isHidden = context.isLive || !hasNextEpisode()
        refreshDuoTabletopDeckAccessoryBar()
    }

    private func updateScrubberUI(force: Bool = false) {
        guard !context.isLive else { return }
        let elapsedText = Self.formatTime(ms: currentPositionMs)
        if force || elapsedText != lastScrubberElapsedText {
            lastScrubberElapsedText = elapsedText
            elapsedTimeLabel.text = elapsedText
        }
        if currentDurationMs > 0 {
            let fraction = Float(min(max(0, Double(currentPositionMs) / Double(currentDurationMs)), 1.0))
            if force || abs(fraction - lastScrubberProgress) >= 0.001 {
                lastScrubberProgress = fraction
                progressSlider.value = fraction
            }
            let bufFraction = Float(min(max(0, Double(currentBufferedMs) / Double(currentDurationMs)), 1.0))
            if force || abs(bufFraction - lastScrubberBufferedProgress) >= 0.002 {
                lastScrubberBufferedProgress = bufFraction
                bufferedProgressView.progress = bufFraction
            }
            let remMs = max(0, currentDurationMs - currentPositionMs)
            let remainingText = showRemainingTime
                ? "-\(Self.formatTime(ms: remMs))"
                : Self.formatTime(ms: currentDurationMs)
            if force || remainingText != lastScrubberRemainingText {
                lastScrubberRemainingText = remainingText
                remainingTimeLabel.text = remainingText
            }
        } else {
            if force || lastScrubberProgress != 0 {
                lastScrubberProgress = 0
                progressSlider.value = 0
            }
            if force || lastScrubberBufferedProgress != 0 {
                lastScrubberBufferedProgress = 0
                bufferedProgressView.progress = 0
            }
            if force || lastScrubberRemainingText != "--:--" {
                lastScrubberRemainingText = "--:--"
                remainingTimeLabel.text = "--:--"
            }
        }
        updateScrubberVisualTracks()
    }

    private static let clockFormatter: DateFormatter = {
        let fmt = DateFormatter()
        fmt.dateFormat = "HH:mm"
        return fmt
    }()

    private func rebuildAlwaysClockFontCache() {
        let progressFont = MarcoTypography.monospacedDigits(size: 13.5, weight: .semibold)
        let totalFont = MarcoTypography.monospacedDigits(size: 13.0, weight: .medium)
        let clockFont = MarcoTypography.monospacedDigits(size: 14.5, weight: .bold)
        alwaysProgressLabel.font = progressFont
        alwaysClockLabel.font = clockFont
        alwaysClockLiveAttributes = [
            .font: UIFont.systemFont(ofSize: 11.5, weight: .bold),
            .foregroundColor: UIColor(red: 1.0, green: 0.27, blue: 0.23, alpha: 1.0),
        ]
        alwaysClockElapsedAttributes = [
            .font: progressFont,
            .foregroundColor: UIColor.white.withAlphaComponent(0.95),
        ]
        alwaysClockTotalAttributes = [
            .font: totalFont,
            .foregroundColor: UIColor.white.withAlphaComponent(0.66),
        ]
        alwaysClockSoloElapsedAttributes = [
            .font: progressFont,
            .foregroundColor: UIColor.white.withAlphaComponent(0.92),
        ]
    }

    private func positionAlwaysClockSurfaceFrame() {
        guard isViewLoaded, view.bounds.width > 1, view.bounds.height > 1 else { return }
        if cachedAlwaysClockOverlaySize == .zero {
            updateAlwaysClockLayoutIfNeeded(forceMeasure: true)
            return
        }
        let size = cachedAlwaysClockOverlaySize
        let safe = view.safeAreaInsets
        let originX = max(safe.left + 12, view.bounds.width - safe.right - 18 - size.width)
        let originY = safe.top + 12
        let targetFrame = CGRect(
            x: floor(originX),
            y: floor(originY),
            width: size.width,
            height: size.height
        )
        if alwaysClockSurface.frame != targetFrame {
            alwaysClockSurface.frame = targetFrame
        }
    }

    private func updateAlwaysClockLayoutIfNeeded(forceMeasure: Bool = false) {
        let clockText = alwaysClockLabel.text ?? ""
        let clockLen = max(clockText.count, 5)
        let showDot = !alwaysLiveDotView.isHidden
        let showProgress = !alwaysProgressLabel.isHidden
        let showDivider = !alwaysClockDivider.isHidden
        let progressLen = showProgress
            ? (alwaysProgressLabel.attributedText?.length ?? alwaysProgressLabel.text?.count ?? 0)
            : 0
        let shapeKey = "\(showDot ? 1 : 0)|\(showProgress ? 1 : 0)|\(showDivider ? 1 : 0)|\(progressLen)|\(clockLen)"
        guard forceMeasure || shapeKey != lastAlwaysClockLayoutShapeKey || cachedAlwaysClockOverlaySize == .zero else {
            return
        }
        lastAlwaysClockLayoutShapeKey = shapeKey

        let clockFont = alwaysClockLabel.font ?? MarcoTypography.monospacedDigits(size: 14.5, weight: .bold)
        let clockSample = ("88:88" as NSString).size(withAttributes: [.font: clockFont])
        let clockFitted = alwaysClockLabel.sizeThatFits(CGSize(width: 240, height: 40))
        let clockW = ceil(max(clockSample.width, clockFitted.width)) + 2
        let clockH = ceil(max(clockSample.height, clockFitted.height, 16))

        var progressW: CGFloat = 0
        var progressH: CGFloat = 0
        if showProgress {
            let fitted = alwaysProgressLabel.sizeThatFits(CGSize(width: 480, height: 40))
            progressW = ceil(fitted.width) + 4
            progressH = ceil(max(fitted.height, 16))
        }

        let contentH = max(clockH, progressH, 16)
        let totalH = contentH + 4
        var cursorX: CGFloat = 2

        if showDot {
            alwaysLiveDotView.frame = CGRect(
                x: cursorX,
                y: floor((totalH - 6) * 0.5),
                width: 6,
                height: 6
            )
            cursorX += 6 + 5
        }
        if showProgress {
            alwaysProgressLabel.frame = CGRect(
                x: cursorX,
                y: floor((totalH - progressH) * 0.5),
                width: progressW,
                height: progressH
            )
            cursorX += progressW + 8
        }
        if showDivider {
            alwaysClockDivider.frame = CGRect(
                x: cursorX,
                y: floor((totalH - 12) * 0.5),
                width: 1,
                height: 12
            )
            cursorX += 1 + 8
        }
        alwaysClockLabel.frame = CGRect(
            x: cursorX,
            y: floor((totalH - clockH) * 0.5),
            width: clockW,
            height: clockH
        )
        cursorX += clockW + 2

        cachedAlwaysClockOverlaySize = CGSize(width: cursorX, height: totalH)
        positionAlwaysClockSurfaceFrame()
        if !alwaysClockSurface.isHidden
            && alwaysClockSurface.alpha > 0.01
            && alwaysClockSurface.frame != lastAlwaysClockFrameForClearLogo
        {
            updatePlayerClearLogoLayout()
        }
    }

    private func startClockTimerIfNeeded() {
        clockUpdateTimer?.invalidate()
        clockUpdateTimer = nil
        alwaysShowClock = storage.preferences().playerAlwaysShowClock
        let snapshot = activePostureSnapshot ?? resolvedPostureSnapshot()
        let showNow = alwaysShowClock && !isAnyInlineAdjustPanelVisible && (snapshot.isDuoTabletop || !isHudVisible)
        alwaysClockSurface.isHidden = !showNow
        alwaysClockSurface.alpha = showNow ? 1.0 : 0.0
        guard alwaysShowClock else {
            updatePlayerClearLogoLayout()
            return
        }
        lastAlwaysClockProgressKey = ""
        updateClockText(force: true)
        updateAlwaysClockPlaybackTime(force: true)
        updatePlayerClearLogoLayout()
        let timer = Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { [weak self] _ in
            self?.updateClockText()
        }
        timer.tolerance = 2.0
        clockUpdateTimer = timer
    }

    private func toggleAlwaysShowClock() {
        let next = !alwaysShowClock
        storage.updatePreferences { $0.playerAlwaysShowClock = next }
        startClockTimerIfNeeded()
        scheduleLegacyMenuUpdateIfNeeded([.more])
        NotificationCenter.default.post(name: .marcoStateDidChange, object: AppStateStore.shared)
        showToast(next ? "已开启常驻时间与进度" : "已关闭常驻时间与进度")
    }

    private func updateClockText(force: Bool = false) {
        guard alwaysShowClock else { return }
        guard force || (!alwaysClockSurface.isHidden && alwaysClockSurface.alpha > 0.01) else { return }
        let formatted = Self.clockFormatter.string(from: Date())
        guard force || formatted != lastAlwaysClockWallTimeText else { return }
        lastAlwaysClockWallTimeText = formatted
        alwaysClockLabel.text = formatted
        updateAlwaysClockLayoutIfNeeded(forceMeasure: force)
    }

    private func updateAlwaysClockPlaybackTime() {
        updateAlwaysClockPlaybackTime(force: false)
    }

    private func updateAlwaysClockPlaybackTime(force: Bool) {
        guard alwaysShowClock else { return }
        guard force || (!alwaysClockSurface.isHidden && alwaysClockSurface.alpha > 0.01) else { return }
        if alwaysClockElapsedAttributes.isEmpty {
            rebuildAlwaysClockFontCache()
        }
        if context.isLive {
            let liveKey = "LIVE"
            guard force || lastAlwaysClockProgressKey != liveKey else { return }
            lastAlwaysClockProgressKey = liveKey
            alwaysLiveDotView.isHidden = false
            alwaysProgressLabel.isHidden = false
            alwaysClockDivider.isHidden = false
            alwaysProgressLabel.attributedText = NSAttributedString(
                string: "LIVE",
                attributes: alwaysClockLiveAttributes
            )
            updateAlwaysClockLayoutIfNeeded(forceMeasure: false)
            return
        }

        if !alwaysLiveDotView.isHidden {
            alwaysLiveDotView.isHidden = true
        }
        let elapsedSec = max(0, currentPositionMs / 1000)
        let totalSec = max(0, currentDurationMs / 1000)
        let key = "\(elapsedSec)/\(totalSec)"
        guard force || lastAlwaysClockProgressKey != key else { return }
        lastAlwaysClockProgressKey = key

        let elapsedText = Self.formatTime(ms: currentPositionMs)
        if currentDurationMs > 0 {
            let totalText = Self.formatTime(ms: currentDurationMs)
            if totalText != lastAlwaysClockTotalText || cachedAlwaysClockTotalSuffixAttr == nil {
                lastAlwaysClockTotalText = totalText
                cachedAlwaysClockTotalSuffixAttr = NSAttributedString(
                    string: " / \(totalText)",
                    attributes: alwaysClockTotalAttributes
                )
            }
            let attr = NSMutableAttributedString(
                string: elapsedText,
                attributes: alwaysClockElapsedAttributes
            )
            if let suffixAttr = cachedAlwaysClockTotalSuffixAttr {
                attr.append(suffixAttr)
            }
            alwaysProgressLabel.attributedText = attr
            if alwaysProgressLabel.isHidden {
                alwaysProgressLabel.isHidden = false
            }
            if alwaysClockDivider.isHidden {
                alwaysClockDivider.isHidden = false
            }
        } else if currentPositionMs > 0 {
            alwaysProgressLabel.attributedText = NSAttributedString(
                string: elapsedText,
                attributes: alwaysClockSoloElapsedAttributes
            )
            if alwaysProgressLabel.isHidden {
                alwaysProgressLabel.isHidden = false
            }
            if alwaysClockDivider.isHidden {
                alwaysClockDivider.isHidden = false
            }
        } else {
            alwaysProgressLabel.attributedText = nil
            if !alwaysProgressLabel.isHidden {
                alwaysProgressLabel.isHidden = true
            }
            if !alwaysClockDivider.isHidden {
                alwaysClockDivider.isHidden = true
            }
        }
        updateAlwaysClockLayoutIfNeeded(forceMeasure: false)
    }

    // MARK: - MarcoAvPlayerEngineDelegate

    public func avPlayerEngine(
        _ engine: MarcoAvPlayerEngine,
        onPositionUpdate positionMs: Int64,
        durationMs: Int64,
        bufferedMs: Int64
    ) {
        guard activeEngineMode == .avplayer else { return }
        handleUnifiedPositionUpdate(positionMs: positionMs, durationMs: durationMs, bufferedMs: bufferedMs)
    }

    public func avPlayerEngine(_ engine: MarcoAvPlayerEngine, onBufferingChanged isBuffering: Bool) {
        guard activeEngineMode == .avplayer else { return }
        setBufferingOverlay(visible: isBuffering, text: "正在缓冲...")
    }

    public func avPlayerEngine(_ engine: MarcoAvPlayerEngine, onPlaybackStateChanged state: MarcoAvPlayerState) {
        guard activeEngineMode == .avplayer else { return }
        isPlaying = engine.hasRenderedFirstFrameForDisplay && state.isPlaying && !state.isBuffering
        playbackSession.isPlaying = isPlaying
        syncPlayPauseButtons(playing: isPlaying)
        danmakuView.setPaused(!isPlaying)
        if state.trackSpec != currentTrackSpec && (state.trackSpec.width > 0 || state.trackSpec.height > 0 || state.trackSpec.videoCodec != nil) {
            currentTrackSpec = state.trackSpec
            playbackSession.activeTrackSpec = state.trackSpec
            updateStageLayoutForPresentationMode()
        }
        updateSpecBadgesUI()
        if isPlaying {
            scheduleHudAutoHide()
        }
    }

    public func avPlayerEngine(_ engine: MarcoAvPlayerEngine, onTrackSpecUpdated spec: MediaTrackSpec) {
        guard activeEngineMode == .avplayer else { return }
        currentTrackSpec = spec
        playbackSession.activeTrackSpec = spec
        _ = playbackSession.refreshNaturalVideoSize()
        updateSpecBadgesUI()
        updateStageLayoutForPresentationMode()
    }

    public func avPlayerEngineDidBecomeReady(_ engine: MarcoAvPlayerEngine) {
        guard activeEngineMode == .avplayer else { return }
        if !isSubtitleVisible || activeExternalSubtitleKey != nil { engine.selectSubtitleTrack(nil) }
    }

    public func avPlayerEngineDidRenderFirstFrame(_ engine: MarcoAvPlayerEngine) {
        guard activeEngineMode == .avplayer else { return }
        playbackSession.isStreamLoaded = true
        avPlayerEngine(engine, onPlaybackStateChanged: engine.state)
        triggerPostFirstFrameNonCriticalLoadsIfNeeded()
    }

    public func avPlayerEngineDidRequestPipRestoreForeground(_ engine: MarcoAvPlayerEngine) {
        if isSubtitleVisible, let sub = lastRenderedSubtitleText, !sub.isEmpty {
            ensureSubtitleOverlayVisible()
        }
    }

    public func avPlayerEngine(
        _ engine: MarcoAvPlayerEngine,
        onTracksUpdated audioTracks: [MarcoMediaTrack],
        subtitleTracks: [MarcoMediaTrack]
    ) {
        guard activeEngineMode == .avplayer else { return }
        guard pendingEmbeddedRestore || self.audioTracks != audioTracks || self.subtitleTracks != subtitleTracks else { return }
        self.audioTracks = audioTracks
        self.subtitleTracks = subtitleTracks
        if case .automatic = playbackSession.subtitleChoice,
           let activeSub = subtitleTracks.first(where: { $0.isSelected }) {
            lastSelectedSubtitleTrackId = activeSub.id
        }
        playbackSession.audioTracks = audioTracks
        playbackSession.subtitleTracks = subtitleTracks
        restoreEmbeddedTrackIfReady()
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.audio, .danmuSubtitle, .more])
    }

    public func avPlayerEngine(_ engine: MarcoAvPlayerEngine, onSubtitleCue lines: [String], hasNativeSamples: Bool) {
        guard activeEngineMode == .avplayer else { return }
        // If active external or full AI-refined cues are driving the overlay, never let embedded cues overwrite or hide them.
        if activeExternalSubtitleKey != nil && !originalSubtitleCues.isEmpty {
            return
        }
        if isUsingAiRefinedSubtitle && !aiRefinedSubtitleCues.isEmpty {
            return
        }
        if hasNativeSamples && !isUsingAiRefinedSubtitle {
            activeLiveCueRawKey = ""
            applyRenderedSubtitleText(nil)
            return
        }
        if lines.isEmpty || !isSubtitleVisible {
            activeLiveCueRawKey = ""
            applyRenderedSubtitleText(nil)
            return
        }

        if !hasSuppressedAvNativeSubtitles || !lastAvNativeAllowNonText {
            avEngine.setSuppressNativeSubtitleRendering(true, allowNonText: true)
            hasSuppressedAvNativeSubtitles = true
            lastAvNativeAllowNonText = true
        }
        let rawJoined = RealtimeAiSubtitleTranslator.normalizeCueText(lines.joined(separator: "\n"))
        guard !rawJoined.isEmpty else {
            activeLiveCueRawKey = ""
            applyRenderedSubtitleText(nil)
            return
        }
        if rawJoined == activeLiveCueRawKey && !subtitleBackdropView.isHidden {
            return
        }
        activeLiveCueRawKey = rawJoined
        let shouldRefineLive: Bool
        var isExplicitPolish = isUsingAiRefinedSubtitle
        if !context.isLive && !context.isPrivate && AppStateStore.shared.isAiLabUnlocked {
            let aiCfg = storage.aiConfig()
            if aiCfg.enabled && aiCfg.subtitleTranslateEnabled {
                let isCueIncomplete = AiSubtitleRefinementService.isCueCorruptedOrIncomplete(rawJoined)
                    || !AiSubtitleRefinementService.containsCjkCharacters(rawJoined)
                shouldRefineLive = isUsingAiRefinedSubtitle
                    || (aiCfg.autoOverwriteIncompleteSubtitles && isCueIncomplete)
                if !isUsingAiRefinedSubtitle {
                    isExplicitPolish = false
                }
            } else {
                shouldRefineLive = false
            }
        } else {
            shouldRefineLive = false
        }

        if shouldRefineLive {
            if let hit = realtimeSubtitleTranslator.cachedLiveDelivery(
                for: rawJoined,
                timestampMs: currentPositionMs,
                style: aiSubtitleDisplayStyle
            ) {
                applyRenderedSubtitleText(hit.renderedText)
                return
            }
            // Show original immediately (unless corrupted/garbled) while non-cancelling async queue refines in background
            if !AiSubtitleRefinementService.isCueCorruptedOrIncomplete(rawJoined) {
                applyRenderedSubtitleText(rawJoined)
            }
            let workTitle = context.video.title
            let epName = currentEpisode()?.name ?? ""
            let mode: AiSubtitleRefinementMode = isAiSubtitleOverwritingIncomplete ? .overwriteIncomplete : .replaceMatched
            let style = aiSubtitleDisplayStyle
            let posMs = currentPositionMs
            let isPriv = context.isPrivate

            _ = realtimeSubtitleTranslator.enqueueLiveCue(
                rawText: rawJoined,
                timestampMs: posMs,
                workTitle: workTitle,
                episodeName: epName,
                mode: mode,
                style: style,
                polishCjkWhenOverwriteMode: isExplicitPolish,
                isPrivateSpace: isPriv,
                onDelivered: { [weak self] delivery in
                    Task { @MainActor [weak self] in
                        guard let self = self, !self.isDismissing else { return }
                        self.consecutiveLiveAiSubtitleErrors = 0
                        self.syncFloatingAiWindowTelemetry(force: false)
                        if self.recentLiveSubtitleLines.last != rawJoined {
                            self.recentLiveSubtitleLines.append(rawJoined)
                            if self.recentLiveSubtitleLines.count > 6 {
                                self.recentLiveSubtitleLines.removeFirst(self.recentLiveSubtitleLines.count - 6)
                            }
                        }
                        guard self.isSubtitleVisible,
                              self.activeLiveCueRawKey == delivery.normalizedKey
                        else { return }
                        let rendered = delivery.renderedText.trimmingCharacters(in: .whitespacesAndNewlines)
                        self.applyRenderedSubtitleText(rendered.isEmpty ? rawJoined : rendered)
                    }
                },
                onError: { [weak self] error in
                    Task { @MainActor [weak self] in
                        self?.handleLiveAiSubtitleRefinementError(
                            error,
                            fallbackOriginalText: rawJoined,
                            expectedRawKey: rawJoined
                        )
                    }
                }
            )
        } else {
            if !context.isLive && !context.isPrivate {
                realtimeSubtitleTranslator.observePassiveSubtitleCue(
                    rawText: rawJoined,
                    timestampMs: currentPositionMs
                )
            }
            applyRenderedSubtitleText(rawJoined)
        }
    }

    public func avPlayerEngine(
        _ engine: MarcoAvPlayerEngine,
        onPipStateChanged isActive: Bool,
        isPossible: Bool,
        phase: String,
        error: String?
    ) {
        let anyPip = playbackSession.isAnyPipActive
        vodToolbarButtonsById["pip"]?.setContent(
            title: anyPip ? "退出画中画" : "画中画",
            symbolName: anyPip ? "pip.exit" : "pip"
        )
        scheduleLegacyMenuUpdateIfNeeded([.more])
        if anyPip {
            subtitleBackdropView.isHidden = true
        } else if isSubtitleVisible, let sub = lastRenderedSubtitleText, !sub.isEmpty {
            ensureSubtitleOverlayVisible()
        }
        if let err = error, !err.isEmpty, phase == "failed" {
            showToast(err)
        }
    }

    public func avPlayerEngine(_ engine: MarcoAvPlayerEngine, onAirPlayChanged isActive: Bool, deviceName: String) {
        if isActive {
            let target = deviceName.isEmpty ? "AirPlay 设备" : deviceName
            showToast("正在通过 AirPlay 投屏至 \(target)")
        }
    }

    public func avPlayerEngineDidComplete(_ engine: MarcoAvPlayerEngine) {
        guard activeEngineMode == .avplayer else { return }
        if storage.preferences().autoNext {
            advanceToNextEpisode(autoTriggered: true)
        } else {
            showToast("本集播放完成")
            setHudVisible(true, animated: true)
        }
    }

    public func avPlayerEngine(_ engine: MarcoAvPlayerEngine, onFallbackToMpv positionMs: Int64, reason: String) {
        guard activeEngineMode == .avplayer else { return }
        if interceptBackgroundTransientDisconnectIfNeeded(reason: reason, positionMs: positionMs) {
            return
        }
        // Silent 4-tier escalation (< 80ms, ZERO user-facing toast)
        if attemptSilentTierEscalation(fromPositionMs: max(currentPositionMs, positionMs), failureReason: reason) {
            return
        }
        attemptLateSniffOrShowError(reason: reason)
    }

    public func avPlayerEngineDidRequestNextTrack(_ engine: MarcoAvPlayerEngine) {
        if context.isLive {
            handleNextLiveChannelTapped()
        } else {
            advanceToNextEpisode(autoTriggered: false)
        }
    }

    public func avPlayerEngineDidRequestPreviousTrack(_ engine: MarcoAvPlayerEngine) {
        if context.isLive {
            handlePrevLiveChannelTapped()
        } else if hasPreviousEpisode() {
            switchToEpisode(index: currentEpisodeIndex - 1, startPositionMs: 0)
        }
    }

    // MARK: - MarcoMpvMetalViewDelegate

    public func mpvMetalViewDidRenderFirstFrame(_ view: MarcoMpvMetalView) {
        guard activeEngineMode == .mpv else { return }
        playbackSession.isStreamLoaded = true
        if !view.isBuffering && isBuffering {
            setBufferingOverlay(visible: false, text: nil)
        }
        syncMpvPipPlaybackSnapshot()
        triggerPostFirstFrameNonCriticalLoadsIfNeeded()
    }

    public func mpvMetalView(
        _ view: MarcoMpvMetalView,
        onPositionUpdate positionMs: Int64,
        durationMs: Int64,
        bufferedMs: Int64
    ) {
        guard activeEngineMode == .mpv else { return }
        handleUnifiedPositionUpdate(positionMs: positionMs, durationMs: durationMs, bufferedMs: bufferedMs)
    }

    public func mpvMetalView(_ view: MarcoMpvMetalView, onBufferingChanged isBuffering: Bool) {
        guard activeEngineMode == .mpv else { return }
        setBufferingOverlay(visible: isBuffering, text: "libmpv 正在缓冲...")
        syncMpvPipPlaybackSnapshot()
    }

    public func mpvMetalView(
        _ view: MarcoMpvMetalView,
        onPlaybackStateChanged isPlaying: Bool,
        isBuffering: Bool,
        rate: Float
    ) {
        guard activeEngineMode == .mpv else { return }
        self.isPlaying = isPlaying
        if isPlaying { playbackSession.isStreamLoaded = true }
        playbackSession.isPlaying = isPlaying
        syncPlayPauseButtons(playing: isPlaying)
        danmakuView.setPaused(!isPlaying)
        syncMpvPipPlaybackSnapshot()
        if isPlaying {
            scheduleHudAutoHide()
        }
    }

    public func mpvMetalView(_ view: MarcoMpvMetalView, onTracksUpdated snapshot: MarcoMpvTracksSnapshot) {
        guard activeEngineMode == .mpv else { return }
        guard pendingEmbeddedRestore || self.audioTracks != snapshot.audioTracks || self.subtitleTracks != snapshot.subtitleTracks else { return }
        audioTracks = snapshot.audioTracks
        subtitleTracks = snapshot.subtitleTracks
        if case .automatic = playbackSession.subtitleChoice,
           let activeSub = subtitleTracks.first(where: { $0.isSelected }) {
            lastSelectedSubtitleTrackId = activeSub.id
        }
        playbackSession.audioTracks = snapshot.audioTracks
        playbackSession.subtitleTracks = snapshot.subtitleTracks
        restoreEmbeddedTrackIfReady()
        refreshHudButtonLabelsOnly()
        scheduleLegacyMenuUpdateIfNeeded([.audio, .danmuSubtitle, .more])
    }

    public func mpvMetalView(_ view: MarcoMpvMetalView, onSubtitleTextChanged text: String) {
        guard activeEngineMode == .mpv else { return }
        let cleaned = SubtitleDocumentCodec.stripMarkup(text)
        let textChanged = (cleaned != activeMpvSubText)
        activeMpvSubText = cleaned
        guard isSubtitleVisible else {
            applyRenderedSubtitleText(nil)
            return
        }
        // When a parsed external or AI batch cue document owns the screen, keep time-synced cues
        // in charge at 12.5Hz so raw mpv `sub-text` never clobbers AI-refined text or causes flicker.
        if (isUsingAiRefinedSubtitle && !aiRefinedSubtitleCues.isEmpty)
            || (activeExternalSubtitleKey != nil && !originalSubtitleCues.isEmpty)
        {
            return
        }
        if cleaned.isEmpty {
            activeLiveCueRawKey = ""
            applyRenderedSubtitleText(nil)
            return
        }
        if isUsingAiRefinedSubtitle {
            if !textChanged && !subtitleBackdropView.isHidden {
                return
            }
            if recentLiveSubtitleLines.last != cleaned {
                recentLiveSubtitleLines.append(cleaned)
                if recentLiveSubtitleLines.count > 6 {
                    recentLiveSubtitleLines.removeFirst(recentLiveSubtitleLines.count - 6)
                }
            }
            refineCurrentEmbeddedSubtitleImmediately(cleaned)
            return
        }
        if !context.isLive && !context.isPrivate {
            let aiCfg = storage.aiConfig()
            if AppStateStore.shared.isAiLabUnlocked
                && aiCfg.enabled
                && aiCfg.subtitleTranslateEnabled
                && aiCfg.autoOverwriteIncompleteSubtitles
                && hasUsableAiCredentials()
                && (AiSubtitleRefinementService.isCueCorruptedOrIncomplete(cleaned)
                    || !AiSubtitleRefinementService.containsCjkCharacters(cleaned))
            {
                activeLiveCueRawKey = RealtimeAiSubtitleTranslator.normalizeCueText(cleaned)
                applyRenderedSubtitleText(cleaned)
                _ = realtimeSubtitleTranslator.enqueueLiveCue(
                    rawText: cleaned,
                    timestampMs: currentPositionMs,
                    workTitle: context.video.title,
                    episodeName: currentEpisode()?.name ?? "",
                    mode: .overwriteIncomplete,
                    style: aiCfg.subtitleDisplayStyle,
                    polishCjkWhenOverwriteMode: false,
                    isPrivateSpace: context.isPrivate,
                    onDelivered: { [weak self] delivery in
                        Task { @MainActor [weak self] in
                            guard let self = self,
                                  !self.isDismissing,
                                  self.isSubtitleVisible,
                                  self.activeLiveCueRawKey == delivery.normalizedKey
                            else { return }
                            let rendered = delivery.renderedText.trimmingCharacters(in: .whitespacesAndNewlines)
                            if !rendered.isEmpty {
                                self.applyRenderedSubtitleText(rendered)
                            }
                        }
                    }
                )
                return
            }
            if textChanged {
                realtimeSubtitleTranslator.observePassiveSubtitleCue(
                    rawText: cleaned,
                    timestampMs: currentPositionMs
                )
            }
        }
        applyRenderedSubtitleText(cleaned)
    }

    public func mpvMetalView(_ view: MarcoMpvMetalView, onTrackSpecUpdated spec: MediaTrackSpec) {
        guard activeEngineMode == .mpv else { return }
        currentTrackSpec = spec
        playbackSession.activeTrackSpec = spec
        _ = playbackSession.refreshNaturalVideoSize()
        syncMpvPipPlaybackSnapshot()
        updateSpecBadgesUI()
        updateStageLayoutForPresentationMode()
    }

    public func mpvMetalView(_ view: MarcoMpvMetalView, onVideoSizeChanged size: CGSize) {
        guard activeEngineMode == .mpv else { return }
        if size.width.isFinite, size.height.isFinite, size.width > 1, size.height > 1 {
            playbackSession.naturalVideoSize = size
            syncMpvPipPlaybackSnapshot()
            updateStageLayoutForPresentationMode()
        }
    }

    public func mpvMetalViewDidComplete(_ view: MarcoMpvMetalView) {
        guard activeEngineMode == .mpv else { return }
        if storage.preferences().autoNext {
            advanceToNextEpisode(autoTriggered: true)
        } else {
            showToast("本集播放完成")
            setHudVisible(true, animated: true)
        }
    }

    public func mpvMetalView(_ view: MarcoMpvMetalView, onError message: String) {
        guard activeEngineMode == .mpv else { return }
        if interceptBackgroundTransientDisconnectIfNeeded(reason: message, positionMs: currentPositionMs) {
            return
        }
        // Silent Tier 3 -> Tier 4 multi-core software escalation (ZERO toast)
        if attemptSilentTierEscalation(fromPositionMs: currentPositionMs, failureReason: message) {
            return
        }
        attemptLateSniffOrShowError(reason: message)
    }

    public func mpvMetalView(_ view: MarcoMpvMetalView, onUnavailable reason: String) {
        activeDecoderTier = .avPlayerHardware
        if let unwrapped = unwrappedTargetForDirectOrMpv() {
            currentResolvedURL = unwrapped.url
            startPlayback(
                on: .avplayer,
                url: unwrapped.url,
                headers: unwrapped.headers,
                startPositionMs: currentPositionMs
            )
        }
    }

    // MARK: - MarcoMpvPiPCoordinatorDelegate

    public func mpvPiPCoordinator(
        _ coordinator: MarcoMpvPiPCoordinator,
        onStateChanged isActive: Bool,
        isPossible: Bool,
        phase: String,
        error: String?
    ) {
        let anyPip = playbackSession.isAnyPipActive
        vodToolbarButtonsById["pip"]?.setContent(
            title: anyPip ? "退出画中画" : "画中画",
            symbolName: anyPip ? "pip.exit" : "pip"
        )
        scheduleLegacyMenuUpdateIfNeeded([.more])
        if isActive {
            subtitleBackdropView.isHidden = true
        } else if phase == "stopped" || (!isActive && phase == "failed") {
            if UIApplication.shared.applicationState == .background {
                mpvMetalView.pauseForBackgroundPiPDismissal()
                pausePlayback()
            } else {
                mpvMetalView.setMetalOnlyPausedForPiP(false)
                mpvMetalView.requestRender()
                if isSubtitleVisible, let sub = lastRenderedSubtitleText, !sub.isEmpty {
                    ensureSubtitleOverlayVisible()
                }
            }
        }
        if let err = error, !err.isEmpty, phase == "failed" {
            showToast(err)
        }
    }

    public func mpvPiPCoordinator(_ coordinator: MarcoMpvPiPCoordinator, didRequestSetPlaying playing: Bool) {
        guard activeEngineMode == .mpv else { return }
        if playing {
            playPlayback()
        } else {
            pausePlayback()
        }
    }

    public func mpvPiPCoordinator(
        _ coordinator: MarcoMpvPiPCoordinator,
        didRequestSkipBySeconds deltaSeconds: Double,
        completion: @escaping () -> Void
    ) {
        guard activeEngineMode == .mpv else {
            completion()
            return
        }
        let deltaMs = Int64((deltaSeconds * 1000.0).rounded())
        seekRelative(deltaMs: deltaMs)
        completion()
    }

    public func mpvPiPCoordinatorDidRequestRestoreUserInterface(
        _ coordinator: MarcoMpvPiPCoordinator,
        completion: @escaping (Bool) -> Void
    ) {
        mpvMetalView.setMetalOnlyPausedForPiP(false)
        mpvMetalView.requestRender()
        if isSubtitleVisible, let sub = lastRenderedSubtitleText, !sub.isEmpty {
            ensureSubtitleOverlayVisible()
        }
        completion(true)
    }

    // MARK: - Cleanup & Formatters

    private func revokeActiveProxyLeases() {
        playbackSession.revokeActiveProxyLeases()
    }

    /// Cleans up local VC timers/tasks/observers without stopping the shared playback kernel,
    /// enabling zero-black-screen return to `VideoDetailViewController`'s upper mini-player.
    private func cleanupLocalChromeWithoutStoppingSession() {
        resolveTask?.cancel()
        resolveTask = nil
        invalidateInFlightDanmuTasks()
        externalSubtitleFetchTask?.cancel()
        externalSubtitleFetchTask = nil
        pendingExternalKey = nil
        aiSubtitleTask?.cancel()
        aiSubtitleTask = nil
        aiSubtitleHuntTask?.cancel()
        aiSubtitleHuntTask = nil
        aiDanmuHuntTask?.cancel()
        aiDanmuHuntTask = nil
        liveCueRefineTask?.cancel()
        liveCueRefineTask = nil
        curatedSwitchTask?.cancel()
        curatedSwitchTask = nil
        realtimeSubtitleTranslator.cancelDocumentTranslationOnly()
        floatingAiWindowView.dismissFloating(animated: false)
        liveEpgTask?.cancel()
        liveEpgTask = nil
        posterImageToken?.cancel()
        posterImageToken = nil

        demoTimer?.invalidate()
        demoTimer = nil
        skipCountdownTimer?.invalidate()
        skipCountdownTimer = nil
        sleepTickTimer?.invalidate()
        sleepTickTimer = nil
        clockUpdateTimer?.invalidate()
        clockUpdateTimer = nil
        liveEpgTimer?.invalidate()
        liveEpgTimer = nil
        activePresentedMenuCount = 0
        cancelHudAutoHide()
        toastHideWorkItem?.cancel()
        toastHideWorkItem = nil
        foregroundStallWatchdogWorkItem?.cancel()
        foregroundStallWatchdogWorkItem = nil
        postFirstFrameDeferredWorkItem?.cancel()
        postFirstFrameDeferredWorkItem = nil
        pendingPortraitReturnFallbackWorkItem?.cancel()
        pendingPortraitReturnFallbackWorkItem = nil
        pendingPortraitReturnCompletion = nil

        for token in thermalPowerObservers {
            NotificationCenter.default.removeObserver(token)
        }
        thermalPowerObservers.removeAll()
        NotificationCenter.default.removeObserver(self, name: .marcoDevicePostureDidChange, object: nil)

        livePulseBadgeView.stopPulse()
        danmakuView.clear()
        // Restore AVPlayer native subtitle rendering when returning to Stage-2 mini-player
        // so embedded subtitles are never left suppressed after fullscreen dismissal.
        avEngine.setSuppressNativeSubtitleRendering(false, allowNonText: true)

        if avEngine.delegate === self {
            avEngine.delegate = nil
        }
        if mpvMetalView.delegate === self {
            mpvMetalView.delegate = nil
        }
        if mpvPipCoordinator.delegate === self {
            mpvPipCoordinator.delegate = nil
        }
    }

    private func teardownAllResources() {
        externalSubtitleFetchTask?.cancel()
        externalSubtitleFetchTask = nil
        pendingExternalKey = nil
        aiSubtitleTask?.cancel()
        liveCueRefineTask?.cancel()
        curatedSwitchTask?.cancel()
        curatedSwitchTask = nil
        realtimeSubtitleTranslator.resetForEpisodeChange()
        if let tempUrl = activeAiRefinedSrtTempUrl {
            try? FileManager.default.removeItem(at: tempUrl)
            activeAiRefinedSrtTempUrl = nil
        }
        clearLogoAutoFadeWorkItem?.cancel()
        clearLogoAutoFadeWorkItem = nil
        MarcoScreenAwakeGuard.shared.release(owner: screenAwakeOwnerId)
        cleanupExternalSubtitleTempFiles()
        cleanupLocalChromeWithoutStoppingSession()
        playbackSession.teardown()
    }

    private static func formatTime(ms: Int64) -> String {
        let totalSec = max(0, Int(ms / 1000))
        let h = totalSec / 3600
        let m = (totalSec % 3600) / 60
        let s = totalSec % 60
        if h > 0 {
            return String(format: "%d:%02d:%02d", h, m, s)
        }
        return String(format: "%02d:%02d", m, s)
    }

    private static func formatRate(_ rate: Float) -> String {
        PlayerSpeedGestureMath.formatSpeed(Double(rate))
    }

    private static func makeScrubberThumbImage(diameter: CGFloat) -> UIImage {
        let pad: CGFloat = 3.0
        let canvasSide = diameter + pad * 2.0
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: canvasSide, height: canvasSide))
        return renderer.image { ctx in
            let rect = CGRect(x: pad, y: pad, width: diameter, height: diameter)
            ctx.cgContext.setShadow(offset: CGSize(width: 0, height: 1), blur: 3, color: UIColor.black.withAlphaComponent(0.45).cgColor)
            UIColor.white.setFill()
            UIBezierPath(ovalIn: rect).fill()
        }
    }

    private static func makeTransparentSliderTrackImage() -> UIImage {
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: 2, height: 2))
        return renderer.image { _ in }.resizableImage(withCapInsets: .zero, resizingMode: .stretch)
    }

    // MARK: - Error Card Sizing & Background Disconnect Recovery Testing Hooks

    public func showPlaybackErrorForTesting(_ detail: String) {
        loadViewIfNeeded()
        resolveTask?.cancel()
        showPlaybackError(detail)
        flushErrorOverlayLayout()
    }

    public var isErrorOverlayVisibleForTesting: Bool {
        !errorOverlaySurface.isHidden
    }

    public var errorOverlayWidthForTesting: CGFloat {
        errorOverlaySurface.bounds.width
    }

    public var errorRetryButtonWidthForTesting: CGFloat {
        errorRetryButton.bounds.width
    }

    public var errorSwitchLineButtonWidthForTesting: CGFloat {
        errorSwitchLineButton.bounds.width
    }

    public var wasPlayingBeforeBackgroundForTesting: Bool {
        wasPlayingBeforeBackground
    }

    public var preservedBackgroundResumePositionMsForTesting: Int64 {
        max(currentPositionMs, backgroundEnteredPositionMs)
    }

    /// Simulates the real-device sequence: active playback at `positionMs` -> `willResignActive` ->
    /// iOS AVPlayer auto-pauses (`isPlaying = false`) -> `didEnterBackground` -> `willEnterForeground` ->
    /// `mediaserverd` delivers `NSURLErrorCannotConnectToHost` (`"无法连接服务器。"`).
    /// Returns `true` if the transient disconnect was intercepted without showing `播放暂时遇到问题`.
    public func simulateBackgroundAutoPauseAndForegroundSocketDropForTesting(positionMs: Int64) -> Bool {
        loadViewIfNeeded()
        resolveTask?.cancel()
        errorOverlaySurface.isHidden = true
        currentPositionMs = positionMs
        isPlaying = true
        playbackSession.isPlaying = true

        // 1. User swipes out -> willResignActive fires while still playing
        handleAppWillResignActive()
        // 2. iOS AVPlayer auto-pauses BEFORE didEnterBackground
        isPlaying = false
        playbackSession.isPlaying = false
        // 3. App enters background
        handleAppDidEnterBackground()
        // 4. App returns to foreground and mediaserverd delivers stale loopback error
        handleAppWillEnterForeground()
        let intercepted = interceptBackgroundTransientDisconnectIfNeeded(
            reason: "无法连接服务器。",
            positionMs: positionMs
        )
        resolveTask?.cancel()
        return intercepted
    }
}

// MARK: - HUD Control Components

/// Transparent HUD overlay host that forwards empty-area touches straight through to `gestureOverlayView`
/// while preserving direct hit-testing on visible controls (essential in Tabletop Mode where the top video
/// pane receives tap/pan gestures while the lower deck stays permanently touch-accessible).
private final class CinemaHudPassthroughView: UIView {
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let hit = super.hitTest(point, with: event)
        return hit === self ? nil : hit
    }
}

/// Horizontal HUD action scroll view that keeps immediate tap response (`delaysContentTouches = false`)
/// while allowing horizontal drags initiated on `UIButton` pills to cancel the button touch and scroll smoothly.
private final class CinemaHudActionScrollView: UIScrollView {
    override func touchesShouldCancel(in view: UIView) -> Bool {
        if view is UIButton {
            return true
        }
        return super.touchesShouldCancel(in: view)
    }
}

private final class CinemaHudButton: UIButton, UIPointerInteractionDelegate {
    private let diameter: CGFloat
    private var currentSymbolName: String?
    private var currentPointSize: CGFloat = 0
    private var glassEffectView: UIVisualEffectView?
    private var appliedGlassAccent: Bool?
    private var appliedReduceTransparency: Bool?
    private var compactBadgeStack: UIStackView?
    private var compactBadgeIconView: UIImageView?
    private var compactBadgeCaptionLabel: UILabel?
    var onMenuWillDisplay: (() -> Void)?
    var onMenuWillEnd: (() -> Void)?

    init(symbolName: String, pointSize: CGFloat, diameter: CGFloat = 36) {
        self.diameter = diameter
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        tintColor = .white
        backgroundColor = UIColor.white.withAlphaComponent(0.10)
        layer.cornerCurve = .continuous
        layer.borderWidth = 0.5
        layer.borderColor = UIColor.white.withAlphaComponent(0.16).cgColor
        setSymbol(symbolName, pointSize: pointSize)
        setContentCompressionResistancePriority(.required, for: .horizontal)
        setContentHuggingPriority(.required, for: .horizontal)
        NSLayoutConstraint.activate([
            widthAnchor.constraint(equalToConstant: diameter),
            heightAnchor.constraint(equalToConstant: diameter),
        ])
        addInteraction(UIPointerInteraction(delegate: self))
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func setSymbol(_ name: String, pointSize: CGFloat) {
        guard currentSymbolName != name || abs(currentPointSize - pointSize) > 0.01 else {
            return
        }
        currentSymbolName = name
        currentPointSize = pointSize
        let img = MarcoSymbols.image(name, pointSize: pointSize, weight: .semibold)
        setImage(img, for: .normal)
    }

    /// Applies circular Liquid Glass on iOS 26+ (`UIGlassEffect`) and crisp translucent glass chrome on iOS 14–25.
    func applyLiquidGlassCircleAppearance(isAccent: Bool = false) {
        let reduceTransparency = UIAccessibility.isReduceTransparencyEnabled
        if appliedGlassAccent == isAccent && appliedReduceTransparency == reduceTransparency {
            return
        }
        appliedGlassAccent = isAccent
        appliedReduceTransparency = reduceTransparency
        #if compiler(>=6.2)
        if #available(iOS 26.0, *), !reduceTransparency {
            let effectView: UIVisualEffectView
            if let existing = glassEffectView {
                effectView = existing
            } else {
                let glass = UIGlassEffect(style: .regular)
                glass.isInteractive = true
                let created = UIVisualEffectView(effect: glass)
                created.translatesAutoresizingMaskIntoConstraints = false
                created.isUserInteractionEnabled = false
                insertSubview(created, at: 0)
                NSLayoutConstraint.activate([
                    created.topAnchor.constraint(equalTo: topAnchor),
                    created.leadingAnchor.constraint(equalTo: leadingAnchor),
                    created.trailingAnchor.constraint(equalTo: trailingAnchor),
                    created.bottomAnchor.constraint(equalTo: bottomAnchor),
                ])
                glassEffectView = created
                effectView = created
            }
            effectView.isHidden = false
            effectView.cornerConfiguration = .capsule()
            effectView.clipsToBounds = true
            effectView.contentView.backgroundColor = isAccent
                ? MarcoColors.accentTint.withAlphaComponent(0.24)
                : .clear
            backgroundColor = .clear
            layer.borderWidth = isAccent ? 1.0 : 0.0
            layer.borderColor = isAccent ? MarcoColors.accentTint.withAlphaComponent(0.75).cgColor : nil
            if let stack = compactBadgeStack {
                bringSubviewToFront(stack)
            }
            return
        }
        #endif

        glassEffectView?.isHidden = true
        if isAccent {
            backgroundColor = MarcoColors.accentTint.withAlphaComponent(0.24)
            layer.borderColor = MarcoColors.accentTint.withAlphaComponent(0.85).cgColor
            layer.borderWidth = 1.2
        } else {
            backgroundColor = UIColor.white.withAlphaComponent(0.12)
            layer.borderColor = UIColor.white.withAlphaComponent(0.18).cgColor
            layer.borderWidth = 0.5
        }
    }

    /// Replaces default horizontal UIButton image/title layout with a centered non-interactive 2-row micro-stack
    /// (`symbol` above `caption`) so 44pt circular buttons render crisply with zero horizontal truncation.
    func configureCompactVerticalBadge(
        symbolName: String,
        symbolPointSize: CGFloat,
        caption: String,
        captionFontSize: CGFloat
    ) {
        currentSymbolName = nil
        currentPointSize = 0
        setImage(nil, for: .normal)
        setTitle(nil, for: .normal)

        let iconView: UIImageView
        let captionLabel: UILabel
        let stack: UIStackView
        if let existingStack = compactBadgeStack,
           let existingIcon = compactBadgeIconView,
           let existingCaption = compactBadgeCaptionLabel
        {
            stack = existingStack
            iconView = existingIcon
            captionLabel = existingCaption
        } else {
            let icon = UIImageView()
            icon.translatesAutoresizingMaskIntoConstraints = false
            icon.contentMode = .scaleAspectFit
            icon.isUserInteractionEnabled = false
            icon.setContentHuggingPriority(.required, for: .vertical)
            icon.setContentCompressionResistancePriority(.required, for: .vertical)

            let label = UILabel()
            label.translatesAutoresizingMaskIntoConstraints = false
            label.textAlignment = .center
            label.numberOfLines = 1
            label.lineBreakMode = .byClipping
            label.adjustsFontSizeToFitWidth = false
            label.isUserInteractionEnabled = false
            label.setContentHuggingPriority(.required, for: .vertical)
            label.setContentCompressionResistancePriority(.required, for: .vertical)

            let vStack = UIStackView(arrangedSubviews: [icon, label])
            vStack.translatesAutoresizingMaskIntoConstraints = false
            vStack.axis = .vertical
            vStack.alignment = .center
            vStack.distribution = .fill
            vStack.spacing = 1
            vStack.isUserInteractionEnabled = false
            addSubview(vStack)
            NSLayoutConstraint.activate([
                vStack.centerXAnchor.constraint(equalTo: centerXAnchor),
                vStack.centerYAnchor.constraint(equalTo: centerYAnchor),
                vStack.leadingAnchor.constraint(greaterThanOrEqualTo: leadingAnchor, constant: 2),
                vStack.trailingAnchor.constraint(lessThanOrEqualTo: trailingAnchor, constant: -2),
            ])
            compactBadgeStack = vStack
            compactBadgeIconView = icon
            compactBadgeCaptionLabel = label
            stack = vStack
            iconView = icon
            captionLabel = label
        }

        iconView.image = MarcoSymbols.image(symbolName, pointSize: symbolPointSize, weight: .semibold)?
            .withRenderingMode(.alwaysTemplate)
        iconView.tintColor = tintColor
        captionLabel.text = caption
        captionLabel.font = UIFont.systemFont(ofSize: captionFontSize, weight: .bold)
        captionLabel.textColor = tintColor
        captionLabel.lineBreakMode = .byClipping
        bringSubviewToFront(stack)
    }

    func updateCompactVerticalBadgeTint(_ color: UIColor) {
        tintColor = color
        compactBadgeIconView?.tintColor = color
        compactBadgeCaptionLabel?.textColor = color
    }

    override func contextMenuInteraction(
        _ interaction: UIContextMenuInteraction,
        willDisplayMenuFor configuration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimating?
    ) {
        super.contextMenuInteraction(interaction, willDisplayMenuFor: configuration, animator: animator)
        onMenuWillDisplay?()
    }

    override func contextMenuInteraction(
        _ interaction: UIContextMenuInteraction,
        willEndFor configuration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimating?
    ) {
        super.contextMenuInteraction(interaction, willEndFor: configuration, animator: animator)
        onMenuWillEnd?()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        layer.cornerRadius = diameter * 0.5
        if let glassView = glassEffectView {
            #if compiler(>=6.2)
            if #available(iOS 26.0, *) {
                glassView.cornerConfiguration = .capsule()
            } else {
                glassView.layer.cornerRadius = diameter * 0.5
            }
            #else
            glassView.layer.cornerRadius = diameter * 0.5
            #endif
            glassView.contentView.layer.cornerRadius = diameter * 0.5
        }
    }

    override var isHighlighted: Bool {
        didSet {
            let targetTransform = isHighlighted
                ? CGAffineTransform(scaleX: 0.92, y: 0.92)
                : .identity
            if UIAccessibility.isReduceMotionEnabled {
                transform = targetTransform
            } else {
                UIView.animate(
                    withDuration: 0.14,
                    delay: 0,
                    options: [.allowUserInteraction, .beginFromCurrentState]
                ) {
                    self.transform = targetTransform
                }
            }
        }
    }

    func pointerInteraction(
        _ interaction: UIPointerInteraction,
        styleFor region: UIPointerRegion
    ) -> UIPointerStyle? {
        guard window != nil else { return nil }
        let params = UIPreviewParameters()
        params.backgroundColor = .clear
        params.visiblePath = UIBezierPath(ovalIn: bounds)
        let preview = UITargetedPreview(view: self, parameters: params)
        return UIPointerStyle(effect: .highlight(preview))
    }
}

private final class CinemaCenterPlayButton: UIButton, UIPointerInteractionDelegate {
    private var currentPlaying: Bool?

    init() {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = UIColor.black.withAlphaComponent(0.36)
        tintColor = .white
        layer.cornerCurve = .continuous
        layer.borderWidth = 0.75
        layer.borderColor = UIColor.white.withAlphaComponent(0.22).cgColor
        clipsToBounds = false
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowOpacity = 0.34
        layer.shadowRadius = 12
        layer.shadowOffset = CGSize(width: 0, height: 3)
        setPlaying(false)
        NSLayoutConstraint.activate([
            widthAnchor.constraint(equalToConstant: 54),
            heightAnchor.constraint(equalToConstant: 54),
        ])
        addInteraction(UIPointerInteraction(delegate: self))
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func setPlaying(_ playing: Bool) {
        guard currentPlaying != playing else { return }
        currentPlaying = playing
        let symbol = playing ? "pause.fill" : "play.fill"
        setImage(MarcoSymbols.image(symbol, pointSize: 23, weight: .bold), for: .normal)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        layer.cornerRadius = bounds.height * 0.5
        layer.shadowPath = UIBezierPath(ovalIn: bounds).cgPath
    }

    override var isHighlighted: Bool {
        didSet {
            UIView.animate(withDuration: 0.14) {
                self.transform = self.isHighlighted ? CGAffineTransform(scaleX: 0.92, y: 0.92) : .identity
                self.backgroundColor = UIColor.black.withAlphaComponent(self.isHighlighted ? 0.52 : 0.36)
            }
        }
    }

    func pointerInteraction(
        _ interaction: UIPointerInteraction,
        styleFor region: UIPointerRegion
    ) -> UIPointerStyle? {
        guard window != nil else { return nil }
        let params = UIPreviewParameters()
        params.backgroundColor = .clear
        params.visiblePath = UIBezierPath(ovalIn: bounds)
        let preview = UITargetedPreview(view: self, parameters: params)
        return UIPointerStyle(effect: .lift(preview))
    }
}

private final class CinemaHudPillButton: UIButton, UIPointerInteractionDelegate {
    private let isEmbeddedInGlassSurface: Bool
    private var currentTitleText: String
    private var currentSymbolName: String?
    private var isAccent = false
    private var isCompact = false
    var onMenuWillDisplay: (() -> Void)?
    var onMenuWillEnd: (() -> Void)?

    var iconView: UIImageView? {
        imageView
    }

    init(title: String, symbolName: String? = nil, isEmbeddedInGlassSurface: Bool = true) {
        self.isEmbeddedInGlassSurface = isEmbeddedInGlassSurface
        self.currentTitleText = title
        self.currentSymbolName = symbolName
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        layer.cornerCurve = .continuous
        titleLabel?.numberOfLines = 1
        titleLabel?.lineBreakMode = .byClipping
        setContentCompressionResistancePriority(.required, for: .horizontal)
        setContentHuggingPriority(.required, for: .horizontal)
        rebuildAppearance()
        addInteraction(UIPointerInteraction(delegate: self))
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func setContent(title: String, symbolName: String? = nil, isAccent: Bool? = nil) {
        let resolvedAccent = isAccent ?? self.isAccent
        guard currentTitleText != title
            || currentSymbolName != symbolName
            || self.isAccent != resolvedAccent
        else {
            return
        }
        currentTitleText = title
        currentSymbolName = symbolName
        self.isAccent = resolvedAccent
        rebuildAppearance()
    }

    func setAccent(_ accent: Bool) {
        guard isAccent != accent else { return }
        isAccent = accent
        rebuildAppearance()
    }

    func setCompactMode(_ compact: Bool) {
        guard isCompact != compact else { return }
        isCompact = compact
        rebuildAppearance()
    }

    override func contextMenuInteraction(
        _ interaction: UIContextMenuInteraction,
        willDisplayMenuFor configuration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimating?
    ) {
        super.contextMenuInteraction(interaction, willDisplayMenuFor: configuration, animator: animator)
        onMenuWillDisplay?()
    }

    override func contextMenuInteraction(
        _ interaction: UIContextMenuInteraction,
        willEndFor configuration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimating?
    ) {
        super.contextMenuInteraction(interaction, willEndFor: configuration, animator: animator)
        onMenuWillEnd?()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        #if compiler(>=6.2)
        if !isEmbeddedInGlassSurface, #available(iOS 26.0, *), !UIAccessibility.isReduceTransparencyEnabled {
            return
        }
        #endif
        layer.cornerRadius = bounds.height * 0.5
    }

    private func rebuildAppearance() {
        let symbol = currentSymbolName.flatMap {
            MarcoSymbols.image($0, pointSize: isEmbeddedInGlassSurface ? 13.0 : 12.5, weight: .semibold)
        }
        let horizontalInset: CGFloat = isEmbeddedInGlassSurface
            ? (isCompact ? 5.5 : 7.5)
            : (isCompact ? 8 : 11)
        let verticalInset: CGFloat = isEmbeddedInGlassSurface ? 5 : 6
        let imagePadding: CGFloat = isCompact ? 3.5 : 4.5
        let labelFont: UIFont = isCompact
            ? UIFont.systemFont(ofSize: 11.5, weight: .semibold)
            : UIFont.systemFont(ofSize: 12.5, weight: .semibold)

        // Borderless 爱优腾 bottom toolbar items (`isEmbeddedInGlassSurface == true`):
        // crisp pure-white text/icons with dark readability shadow, zero heavy pill boxes.
        if isEmbeddedInGlassSurface {
            let fgTint: UIColor = isAccent
                ? MarcoColors.accentTint
                : UIColor.white.withAlphaComponent(0.95)
            let activeBg: UIColor = isAccent
                ? MarcoColors.accentTint.withAlphaComponent(0.16)
                : .clear

            layer.borderWidth = 0
            layer.borderColor = nil
            layer.shadowColor = UIColor.black.cgColor
            layer.shadowOpacity = 0.58
            layer.shadowRadius = 2.5
            layer.shadowOffset = CGSize(width: 0, height: 1)

            if #available(iOS 15.0, *) {
                var attr = AttributedString(currentTitleText)
                attr.font = labelFont
                var cfg = UIButton.Configuration.plain()
                cfg.attributedTitle = attr
                cfg.titleLineBreakMode = .byClipping
                cfg.image = symbol
                cfg.imagePadding = imagePadding
                cfg.baseForegroundColor = fgTint
                cfg.background.backgroundColor = activeBg
                cfg.background.strokeWidth = 0
                cfg.background.cornerRadius = 14
                cfg.contentInsets = NSDirectionalEdgeInsets(
                    top: verticalInset,
                    leading: horizontalInset,
                    bottom: verticalInset,
                    trailing: horizontalInset
                )
                self.configuration = cfg
            } else {
                backgroundColor = activeBg
                tintColor = fgTint
                setTitleColor(fgTint, for: .normal)
                setTitle(currentTitleText, for: .normal)
                titleLabel?.font = labelFont
                titleLabel?.numberOfLines = 1
                titleLabel?.lineBreakMode = .byClipping
                setImage(symbol, for: .normal)
                contentEdgeInsets = UIEdgeInsets(
                    top: verticalInset,
                    left: horizontalInset,
                    bottom: verticalInset,
                    right: horizontalInset
                )
                if symbol != nil {
                    imageEdgeInsets = UIEdgeInsets(top: 0, left: -2, bottom: 0, right: 2)
                    titleEdgeInsets = UIEdgeInsets(top: 0, left: 2, bottom: 0, right: -2)
                }
            }
            return
        }

        // Standalone floating action capsules (e.g. `portraitToLandscapeButton`) retain sleek glass pill styling.
        layer.shadowOpacity = 0
        let fillTint: UIColor = isAccent
            ? MarcoColors.accentTint.withAlphaComponent(0.32)
            : UIColor.white.withAlphaComponent(0.14)
        let strokeTint: UIColor = isAccent
            ? MarcoColors.accentTint.withAlphaComponent(0.75)
            : UIColor.white.withAlphaComponent(0.16)

        if #available(iOS 15.0, *) {
            var attr = AttributedString(currentTitleText)
            attr.font = labelFont
            #if compiler(>=6.2)
            if #available(iOS 26.0, *), !UIAccessibility.isReduceTransparencyEnabled {
                layer.borderWidth = 0
                layer.borderColor = nil
                var cfg = UIButton.Configuration.glass()
                cfg.attributedTitle = attr
                cfg.titleLineBreakMode = .byClipping
                cfg.image = symbol
                cfg.imagePadding = imagePadding
                cfg.baseForegroundColor = .white
                cfg.baseBackgroundColor = fillTint
                cfg.cornerStyle = .capsule
                cfg.contentInsets = NSDirectionalEdgeInsets(
                    top: verticalInset,
                    leading: horizontalInset,
                    bottom: verticalInset,
                    trailing: horizontalInset
                )
                self.configuration = cfg
                self.cornerConfiguration = .capsule()
                return
            }
            #endif
            layer.borderWidth = 0
            layer.borderColor = nil
            var cfg = UIButton.Configuration.filled()
            cfg.attributedTitle = attr
            cfg.titleLineBreakMode = .byClipping
            cfg.image = symbol
            cfg.imagePadding = imagePadding
            cfg.baseForegroundColor = .white
            cfg.baseBackgroundColor = fillTint
            cfg.background.strokeColor = strokeTint
            cfg.background.strokeWidth = 0.5
            cfg.cornerStyle = .capsule
            cfg.contentInsets = NSDirectionalEdgeInsets(
                top: verticalInset,
                leading: horizontalInset,
                bottom: verticalInset,
                trailing: horizontalInset
            )
            self.configuration = cfg
        } else {
            backgroundColor = isAccent ? fillTint : UIColor.white.withAlphaComponent(0.16)
            layer.borderWidth = 0.5
            layer.borderColor = strokeTint.cgColor
            tintColor = .white
            setTitleColor(.white, for: .normal)
            setTitle(currentTitleText, for: .normal)
            titleLabel?.font = labelFont
            titleLabel?.numberOfLines = 1
            titleLabel?.lineBreakMode = .byClipping
            setImage(symbol, for: .normal)
            contentEdgeInsets = UIEdgeInsets(
                top: verticalInset,
                left: horizontalInset,
                bottom: verticalInset,
                right: horizontalInset
            )
            if symbol != nil {
                imageEdgeInsets = UIEdgeInsets(top: 0, left: -2, bottom: 0, right: 2)
                titleEdgeInsets = UIEdgeInsets(top: 0, left: 2, bottom: 0, right: -2)
            }
        }
    }

    func pointerInteraction(
        _ interaction: UIPointerInteraction,
        styleFor region: UIPointerRegion
    ) -> UIPointerStyle? {
        guard window != nil else { return nil }
        let params = UIPreviewParameters()
        params.backgroundColor = .clear
        params.visiblePath = UIBezierPath(roundedRect: bounds, cornerRadius: bounds.height * 0.5)
        let preview = UITargetedPreview(view: self, parameters: params)
        return UIPointerStyle(effect: .lift(preview))
    }
}

// MARK: - Demo Preview Cinema Stage (Zero Network Required)

private final class CinemaDemoBackdropView: UIView {
    private let artworkImageView = UIImageView()
    private let vignetteLayer = CAGradientLayer()
    private let badgeSurface = MarcoGlassSurfaceView(style: .capsule, cornerRadius: 14)
    private let badgeLabel = UILabel()
    private var badgeCompactTopConstraint: NSLayoutConstraint?
    private var badgeFullscreenBottomConstraint: NSLayoutConstraint?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = UIColor(red: 0.04, green: 0.05, blue: 0.08, alpha: 1.0)
        isUserInteractionEnabled = false

        artworkImageView.translatesAutoresizingMaskIntoConstraints = false
        artworkImageView.contentMode = .scaleAspectFill
        artworkImageView.clipsToBounds = true
        addSubview(artworkImageView)
        NSLayoutConstraint.activate([
            artworkImageView.topAnchor.constraint(equalTo: topAnchor),
            artworkImageView.leadingAnchor.constraint(equalTo: leadingAnchor),
            artworkImageView.trailingAnchor.constraint(equalTo: trailingAnchor),
            artworkImageView.bottomAnchor.constraint(equalTo: bottomAnchor),
        ])

        vignetteLayer.colors = [
            UIColor.black.withAlphaComponent(0.35).cgColor,
            UIColor.clear.cgColor,
            UIColor.black.withAlphaComponent(0.50).cgColor,
        ]
        layer.addSublayer(vignetteLayer)

        badgeSurface.translatesAutoresizingMaskIntoConstraints = false
        badgeLabel.translatesAutoresizingMaskIntoConstraints = false
        badgeLabel.font = MarcoTypography.badge
        badgeLabel.textColor = UIColor.white.withAlphaComponent(0.88)
        badgeSurface.contentView.addSubview(badgeLabel)
        addSubview(badgeSurface)
        let compactTop = badgeSurface.topAnchor.constraint(equalTo: topAnchor, constant: 10)
        let fullscreenBottom = badgeSurface.bottomAnchor.constraint(equalTo: safeAreaLayoutGuide.bottomAnchor, constant: -124)
        badgeCompactTopConstraint = compactTop
        badgeFullscreenBottomConstraint = fullscreenBottom
        NSLayoutConstraint.activate([
            badgeLabel.topAnchor.constraint(equalTo: badgeSurface.contentView.topAnchor, constant: 6),
            badgeLabel.bottomAnchor.constraint(equalTo: badgeSurface.contentView.bottomAnchor, constant: -6),
            badgeLabel.leadingAnchor.constraint(equalTo: badgeSurface.contentView.leadingAnchor, constant: 12),
            badgeLabel.trailingAnchor.constraint(equalTo: badgeSurface.contentView.trailingAnchor, constant: -12),
            badgeSurface.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -14),
            fullscreenBottom,
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(title: String, subtitle: String, engineBadge: String) {
        artworkImageView.image = PosterImageLoader.makeStudioPlaceholder(
            title: title,
            subtitle: subtitle,
            seed: title,
            aspectRatio: 16.0 / 9.0,
            size: CGSize(width: 960, height: 540)
        )
        badgeLabel.text = "CINEMA PREVIEW · \(engineBadge)"
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let isCompactStage = bounds.height > 1 && bounds.height < 340
        if badgeCompactTopConstraint?.isActive != isCompactStage {
            if isCompactStage {
                badgeFullscreenBottomConstraint?.isActive = false
                badgeCompactTopConstraint?.isActive = true
            } else {
                badgeCompactTopConstraint?.isActive = false
                badgeFullscreenBottomConstraint?.isActive = true
            }
        }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        vignetteLayer.frame = bounds
        CATransaction.commit()
    }
}

// MARK: - Episodes Drawer Sheet

private final class CinemaEpisodesSheetController: UIViewController,
    UICollectionViewDataSource,
    UICollectionViewDelegateFlowLayout
{
    private let lineName: String
    private let episodes: [CmsEpisode]
    private var selectedIndex: Int
    private var descending: Bool
    private let onToggleOrder: (Bool) -> Void
    private let onSelectEpisode: (Int) -> Void
    private let onDismiss: (() -> Void)?
    private var didNotifyDismiss = false

    private lazy var collectionView: UICollectionView = {
        let layout = UICollectionViewFlowLayout()
        layout.minimumInteritemSpacing = 10
        layout.minimumLineSpacing = 10
        layout.sectionInset = UIEdgeInsets(top: 14, left: 16, bottom: 20, right: 16)
        let cv = UICollectionView(frame: .zero, collectionViewLayout: layout)
        cv.translatesAutoresizingMaskIntoConstraints = false
        cv.backgroundColor = .clear
        cv.dataSource = self
        cv.delegate = self
        cv.register(EpisodePillCell.self, forCellWithReuseIdentifier: EpisodePillCell.reuseId)
        return cv
    }()

    init(
        lineName: String,
        episodes: [CmsEpisode],
        selectedIndex: Int,
        descending: Bool,
        onToggleOrder: @escaping (Bool) -> Void,
        onSelectEpisode: @escaping (Int) -> Void,
        onDismiss: (() -> Void)? = nil
    ) {
        self.lineName = lineName
        self.episodes = episodes
        self.selectedIndex = selectedIndex
        self.descending = descending
        self.onToggleOrder = onToggleOrder
        self.onSelectEpisode = onSelectEpisode
        self.onDismiss = onDismiss
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        overrideUserInterfaceStyle = .dark
        view.backgroundColor = MarcoColors.canvasBackground
        title = "选集 · \(lineName)"

        navigationItem.leftBarButtonItem = UIBarButtonItem(
            title: descending ? "倒序" : "正序",
            style: .plain,
            target: self,
            action: #selector(handleToggleOrder)
        )
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            title: "完成",
            style: .done,
            target: self,
            action: #selector(handleDismiss)
        )

        view.addSubview(collectionView)
        NSLayoutConstraint.activate([
            collectionView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            collectionView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            collectionView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            collectionView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if (isBeingDismissed || (navigationController?.isBeingDismissed ?? false)) && !didNotifyDismiss {
            didNotifyDismiss = true
            onDismiss?()
        }
    }

    private func actualIndex(for row: Int) -> Int {
        descending ? (episodes.count - 1 - row) : row
    }

    @objc private func handleToggleOrder() {
        descending.toggle()
        navigationItem.leftBarButtonItem?.title = descending ? "倒序" : "正序"
        onToggleOrder(descending)
        collectionView.reloadData()
    }

    @objc private func handleDismiss() {
        dismiss(animated: true)
    }

    func collectionView(_ collectionView: UICollectionView, numberOfItemsInSection section: Int) -> Int {
        episodes.count
    }

    func collectionView(_ collectionView: UICollectionView, cellForItemAt indexPath: IndexPath) -> UICollectionViewCell {
        let cell = collectionView.dequeueReusableCell(withReuseIdentifier: EpisodePillCell.reuseId, for: indexPath) as! EpisodePillCell
        let idx = actualIndex(for: indexPath.item)
        cell.configure(title: episodes[idx].name, isCurrent: idx == selectedIndex)
        return cell
    }

    func collectionView(_ collectionView: UICollectionView, didSelectItemAt indexPath: IndexPath) {
        let idx = actualIndex(for: indexPath.item)
        MarcoHaptics.selection()
        dismiss(animated: true) { [onSelectEpisode] in
            onSelectEpisode(idx)
        }
    }

    func collectionView(
        _ collectionView: UICollectionView,
        layout collectionViewLayout: UICollectionViewLayout,
        sizeForItemAt indexPath: IndexPath
    ) -> CGSize {
        let columns: CGFloat = collectionView.bounds.width >= 420 ? 4 : 3
        let totalSpacing = 32 + (columns - 1) * 10
        let width = floor((collectionView.bounds.width - totalSpacing) / columns)
        return CGSize(width: max(84, width), height: 42)
    }

    private final class EpisodePillCell: UICollectionViewCell {
        static let reuseId = "EpisodePillCell"
        private let label = UILabel()

        override init(frame: CGRect) {
            super.init(frame: frame)
            contentView.applyContinuousCorners(11)
            label.translatesAutoresizingMaskIntoConstraints = false
            label.font = MarcoTypography.cardSubtitle
            label.textAlignment = .center
            label.lineBreakMode = .byTruncatingMiddle
            contentView.addSubview(label)
            NSLayoutConstraint.activate([
                label.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 8),
                label.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -8),
                label.centerYAnchor.constraint(equalTo: contentView.centerYAnchor),
            ])
        }

        @available(*, unavailable)
        required init?(coder: NSCoder) {
            fatalError("init(coder:) has not been implemented")
        }

        func configure(title: String, isCurrent: Bool) {
            label.text = title
            if isCurrent {
                contentView.backgroundColor = .white
                label.textColor = UIColor(red: 0.05, green: 0.06, blue: 0.08, alpha: 1.0)
                label.font = MarcoTypography.badge
            } else {
                contentView.backgroundColor = MarcoColors.elevatedSurface
                label.textColor = .white
                label.font = MarcoTypography.cardSubtitle
            }
        }
    }
}

// MARK: - Danmaku Live Settings Sheet

private final class CinemaDanmakuSettingsSheetController: UIViewController {
    private var settings: DanmuSettings
    private var lastCommittedSettings: DanmuSettings
    private let onChange: (DanmuSettings) -> Void
    private let onCommit: ((DanmuSettings) -> Void)?
    private let onDismiss: (() -> Void)?
    private var didNotifyDismiss = false

    private let enableSwitch = UISwitch()
    private let opacitySlider = UISlider()
    private let fontSlider = UISlider()
    private let areaSlider = UISlider()
    private let speedSlider = UISlider()
    private let scrollSwitch = UISwitch()
    private let topSwitch = UISwitch()
    private let bottomSwitch = UISwitch()

    private let opacityValueLabel = UILabel()
    private let fontValueLabel = UILabel()
    private let areaValueLabel = UILabel()
    private let speedValueLabel = UILabel()

    init(
        settings: DanmuSettings,
        onChange: @escaping (DanmuSettings) -> Void,
        onCommit: ((DanmuSettings) -> Void)? = nil,
        onDismiss: (() -> Void)? = nil
    ) {
        self.settings = settings
        self.lastCommittedSettings = settings
        self.onChange = onChange
        self.onCommit = onCommit
        self.onDismiss = onDismiss
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        overrideUserInterfaceStyle = .dark
        view.backgroundColor = MarcoColors.canvasBackground
        title = "弹幕显示设置"
        navigationItem.rightBarButtonItem = UIBarButtonItem(title: "完成", style: .done, target: self, action: #selector(handleClose))

        let scroll = UIScrollView()
        scroll.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scroll)

        let stack = UIStackView()
        stack.translatesAutoresizingMaskIntoConstraints = false
        stack.axis = .vertical
        stack.spacing = 14
        scroll.addSubview(stack)

        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            stack.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 16),
            stack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -24),
            stack.leadingAnchor.constraint(equalTo: scroll.frameLayoutGuide.leadingAnchor, constant: 18),
            stack.trailingAnchor.constraint(equalTo: scroll.frameLayoutGuide.trailingAnchor, constant: -18),
        ])

        enableSwitch.isOn = settings.enabled
        enableSwitch.addTarget(self, action: #selector(handleToggleChange), for: .valueChanged)
        stack.addArrangedSubview(makeSwitchRow(title: "开启弹幕叠加", toggle: enableSwitch))

        opacitySlider.minimumValue = 0.2
        opacitySlider.maximumValue = 1.0
        opacitySlider.value = Float(settings.opacity)
        opacitySlider.addTarget(self, action: #selector(handleSliderPreviewChange), for: .valueChanged)
        opacitySlider.addTarget(self, action: #selector(handleCommitSettings), for: [.touchUpInside, .touchUpOutside, .touchCancel])
        stack.addArrangedSubview(makeSliderRow(title: "不透明度", slider: opacitySlider, valueLabel: opacityValueLabel))

        fontSlider.minimumValue = 14
        fontSlider.maximumValue = 30
        fontSlider.value = Float(settings.fontSize)
        fontSlider.addTarget(self, action: #selector(handleSliderPreviewChange), for: .valueChanged)
        fontSlider.addTarget(self, action: #selector(handleCommitSettings), for: [.touchUpInside, .touchUpOutside, .touchCancel])
        stack.addArrangedSubview(makeSliderRow(title: "字体大小", slider: fontSlider, valueLabel: fontValueLabel))

        areaSlider.minimumValue = 0.25
        areaSlider.maximumValue = 1.0
        areaSlider.value = Float(settings.displayArea)
        areaSlider.addTarget(self, action: #selector(handleSliderPreviewChange), for: .valueChanged)
        areaSlider.addTarget(self, action: #selector(handleCommitSettings), for: [.touchUpInside, .touchUpOutside, .touchCancel])
        stack.addArrangedSubview(makeSliderRow(title: "显示区域", slider: areaSlider, valueLabel: areaValueLabel))

        speedSlider.minimumValue = 0.75
        speedSlider.maximumValue = 1.5
        speedSlider.value = Float(settings.speedMultiplier)
        speedSlider.addTarget(self, action: #selector(handleSliderPreviewChange), for: .valueChanged)
        speedSlider.addTarget(self, action: #selector(handleCommitSettings), for: [.touchUpInside, .touchUpOutside, .touchCancel])
        stack.addArrangedSubview(makeSliderRow(title: "弹幕流速", slider: speedSlider, valueLabel: speedValueLabel))

        scrollSwitch.isOn = settings.showScroll
        scrollSwitch.addTarget(self, action: #selector(handleToggleChange), for: .valueChanged)
        topSwitch.isOn = settings.showTop
        topSwitch.addTarget(self, action: #selector(handleToggleChange), for: .valueChanged)
        bottomSwitch.isOn = settings.showBottom
        bottomSwitch.addTarget(self, action: #selector(handleToggleChange), for: .valueChanged)

        stack.addArrangedSubview(makeSwitchRow(title: "滚动弹幕", toggle: scrollSwitch))
        stack.addArrangedSubview(makeSwitchRow(title: "顶部固定弹幕", toggle: topSwitch))
        stack.addArrangedSubview(makeSwitchRow(title: "底部固定弹幕", toggle: bottomSwitch))

        refreshLabels()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if isBeingDismissed || (navigationController?.isBeingDismissed ?? false) {
            commitSettingsIfNeeded()
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if (isBeingDismissed || (navigationController?.isBeingDismissed ?? false)) && !didNotifyDismiss {
            didNotifyDismiss = true
            onDismiss?()
        }
    }

    private func makeSwitchRow(title: String, toggle: UISwitch) -> UIView {
        let label = UILabel()
        label.text = title
        label.font = MarcoTypography.body
        label.textColor = .white
        let row = UIStackView(arrangedSubviews: [label, toggle])
        row.axis = .horizontal
        row.alignment = .center
        return row
    }

    private func makeSliderRow(title: String, slider: UISlider, valueLabel: UILabel) -> UIView {
        let titleLbl = UILabel()
        titleLbl.text = title
        titleLbl.font = MarcoTypography.cardTitle
        titleLbl.textColor = .white

        valueLabel.font = MarcoTypography.monospacedDigits(size: 13, weight: .semibold)
        valueLabel.textColor = UIColor.white.withAlphaComponent(0.75)

        let header = UIStackView(arrangedSubviews: [titleLbl, valueLabel])
        header.axis = .horizontal

        let container = UIStackView(arrangedSubviews: [header, slider])
        container.axis = .vertical
        container.spacing = 4
        return container
    }

    private func refreshLabels() {
        opacityValueLabel.text = "\(Int((opacitySlider.value * 100).rounded()))%"
        fontValueLabel.text = "\(Int(fontSlider.value.rounded())) pt"
        areaValueLabel.text = "\(Int((areaSlider.value * 100).rounded()))%"
        speedValueLabel.text = String(format: "%.2fx", speedSlider.value)
    }

    private func captureCurrentControlValues() {
        settings.enabled = enableSwitch.isOn
        settings.opacity = Double(opacitySlider.value)
        settings.fontSize = Double(fontSlider.value.rounded())
        settings.displayArea = Double(areaSlider.value)
        settings.speedMultiplier = Double(speedSlider.value)
        settings.showScroll = scrollSwitch.isOn
        settings.showTop = topSwitch.isOn
        settings.showBottom = bottomSwitch.isOn
    }

    private func commitSettingsIfNeeded() {
        captureCurrentControlValues()
        guard settings != lastCommittedSettings else { return }
        lastCommittedSettings = settings
        onCommit?(settings)
    }

    @objc private func handleSliderPreviewChange() {
        refreshLabels()
        captureCurrentControlValues()
        onChange(settings)
    }

    @objc private func handleToggleChange() {
        refreshLabels()
        captureCurrentControlValues()
        onChange(settings)
        commitSettingsIfNeeded()
    }

    @objc private func handleCommitSettings() {
        refreshLabels()
        commitSettingsIfNeeded()
    }

    @objc private func handleClose() {
        commitSettingsIfNeeded()
        dismiss(animated: true)
    }
}

// MARK: - DLNA / UPnP Cast Sheet (SSDP LAN Discovery + AVTransport Control)

private final class CinemaDlnaCastSheetController: UIViewController, UITableViewDataSource, UITableViewDelegate {
    private let castService: CastService
    private let mediaURL: URL?
    private let mediaTitle: String
    private let onDismiss: (() -> Void)?
    private var didNotifyDismiss = false

    private var discoveredDevices: [CastDevice] = []
    private var activeDevice: CastDevice?
    private var scanTask: Task<Void, Never>?

    private let statusLabel = UILabel()
    private let tableView = UITableView(frame: .zero, style: .insetGrouped)
    private let remoteControlsStack = UIStackView()

    init(
        castService: CastService,
        mediaURL: URL?,
        mediaTitle: String,
        onDismiss: (() -> Void)? = nil
    ) {
        self.castService = castService
        self.mediaURL = mediaURL
        self.mediaTitle = mediaTitle
        self.onDismiss = onDismiss
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    deinit {
        scanTask?.cancel()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        overrideUserInterfaceStyle = .dark
        view.backgroundColor = MarcoColors.canvasBackground
        title = "DLNA / 电视投屏"

        navigationItem.leftBarButtonItem = UIBarButtonItem(
            barButtonSystemItem: .refresh,
            target: self,
            action: #selector(handleRescan)
        )
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            title: "完成",
            style: .done,
            target: self,
            action: #selector(handleDismiss)
        )

        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        statusLabel.font = MarcoTypography.cardSubtitle
        statusLabel.textColor = UIColor.white.withAlphaComponent(0.72)
        statusLabel.textAlignment = .center
        statusLabel.text = "正在扫描局域网 DLNA 投屏设备..."

        tableView.translatesAutoresizingMaskIntoConstraints = false
        tableView.backgroundColor = .clear
        tableView.dataSource = self
        tableView.delegate = self

        remoteControlsStack.translatesAutoresizingMaskIntoConstraints = false
        remoteControlsStack.axis = .horizontal
        remoteControlsStack.spacing = 12
        remoteControlsStack.distribution = .fillEqually
        remoteControlsStack.isHidden = true

        let playBtn = MarcoSecondaryGlassButton(title: "播放", symbolName: "play.fill", tone: .onDarkBackdrop)
        playBtn.addTarget(self, action: #selector(handleRemotePlay), for: .touchUpInside)
        let pauseBtn = MarcoSecondaryGlassButton(title: "暂停", symbolName: "pause.fill", tone: .onDarkBackdrop)
        pauseBtn.addTarget(self, action: #selector(handleRemotePause), for: .touchUpInside)
        let stopBtn = MarcoSecondaryGlassButton(title: "停止", symbolName: "stop.fill", tone: .onDarkBackdrop)
        stopBtn.addTarget(self, action: #selector(handleRemoteStop), for: .touchUpInside)
        remoteControlsStack.addArrangedSubview(playBtn)
        remoteControlsStack.addArrangedSubview(pauseBtn)
        remoteControlsStack.addArrangedSubview(stopBtn)

        view.addSubview(statusLabel)
        view.addSubview(tableView)
        view.addSubview(remoteControlsStack)

        NSLayoutConstraint.activate([
            statusLabel.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12),
            statusLabel.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            statusLabel.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),

            tableView.topAnchor.constraint(equalTo: statusLabel.bottomAnchor, constant: 8),
            tableView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            tableView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            tableView.bottomAnchor.constraint(equalTo: remoteControlsStack.topAnchor, constant: -12),

            remoteControlsStack.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            remoteControlsStack.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            remoteControlsStack.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -12),
            remoteControlsStack.heightAnchor.constraint(equalToConstant: 46),
        ])

        startSsdpDiscovery()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if (isBeingDismissed || (navigationController?.isBeingDismissed ?? false)) && !didNotifyDismiss {
            didNotifyDismiss = true
            onDismiss?()
        }
    }

    @objc private func handleRescan() {
        startSsdpDiscovery()
    }

    @objc private func handleDismiss() {
        dismiss(animated: true)
    }

    private func startSsdpDiscovery() {
        scanTask?.cancel()
        statusLabel.text = "正在扫描局域网 DLNA 设备（AirPlay 可点击顶栏投屏图标）..."
        scanTask = Task { [weak self] in
            guard let self = self else { return }
            let locations = await Self.discoverSsdpLocations(timeoutSec: 2.2)
            var found: [CastDevice] = []
            var seenIds = Set<String>()
            for loc in locations {
                if Task.isCancelled { return }
                if let dev = try? await self.castService.fetchDeviceDescription(from: loc),
                   seenIds.insert(dev.id).inserted
                {
                    found.append(dev)
                }
            }
            await MainActor.run {
                self.discoveredDevices = found
                self.tableView.reloadData()
                self.statusLabel.text = found.isEmpty
                    ? "未发现局域网 DLNA 设备，请确认手机与电视处于同一 Wi-Fi"
                    : "发现 \(found.count) 台可投屏设备，点击即可推送播放"
            }
        }
    }

    private static func discoverSsdpLocations(timeoutSec: TimeInterval) async -> [URL] {
        await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let fd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
                guard fd >= 0 else {
                    continuation.resume(returning: [])
                    return
                }
                defer { Darwin.close(fd) }

                var tv = timeval(tv_sec: 0, tv_usec: 350_000)
                setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                var ttl: UInt8 = 2
                setsockopt(fd, IPPROTO_IP, IP_MULTICAST_TTL, &ttl, socklen_t(MemoryLayout<UInt8>.size))

                var dest = sockaddr_in()
                dest.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                dest.sin_family = sa_family_t(AF_INET)
                dest.sin_port = CastService.ssdpPort.bigEndian
                inet_pton(AF_INET, CastService.ssdpAddress, &dest.sin_addr)

                let packet = CastService.buildSsdpSearchPacket()
                packet.withUnsafeBytes { rawBuf in
                    guard let base = rawBuf.baseAddress else { return }
                    withUnsafePointer(to: &dest) { ptr in
                        ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                            _ = sendto(fd, base, packet.count, 0, sockPtr, socklen_t(MemoryLayout<sockaddr_in>.size))
                        }
                    }
                }

                var urls: [URL] = []
                var seen = Set<String>()
                var buffer = [UInt8](repeating: 0, count: 4096)
                let deadline = Date().addingTimeInterval(timeoutSec)
                while Date() < deadline {
                    let received = recv(fd, &buffer, buffer.count, 0)
                    if received <= 0 {
                        continue
                    }
                    let text = String(decoding: buffer.prefix(received), as: UTF8.self)
                    if let url = CastService.parseSsdpLocation(from: text),
                       seen.insert(url.absoluteString).inserted
                    {
                        urls.append(url)
                    }
                }
                continuation.resume(returning: urls)
            }
        }
    }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        discoveredDevices.count
    }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "dlnaCell")
            ?? UITableViewCell(style: .subtitle, reuseIdentifier: "dlnaCell")
        let dev = discoveredDevices[indexPath.row]
        cell.textLabel?.text = dev.name
        cell.detailTextLabel?.text = dev.host
        cell.accessoryType = (activeDevice?.id == dev.id) ? .checkmark : .disclosureIndicator
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        let device = discoveredDevices[indexPath.row]
        guard let url = mediaURL else {
            statusLabel.text = "当前暂无可投屏的视频流地址"
            return
        }
        statusLabel.text = "正在投屏至 \(device.name)..."
        Task { [weak self] in
            guard let self = self else { return }
            do {
                try await self.castService.castMedia(to: device, mediaUrl: url, title: self.mediaTitle)
                await MainActor.run {
                    self.activeDevice = device
                    self.remoteControlsStack.isHidden = false
                    self.statusLabel.text = "正在投屏至 \(device.name)"
                    self.tableView.reloadData()
                }
            } catch {
                await MainActor.run {
                    self.statusLabel.text = "投屏失败：\(error.localizedDescription)"
                }
            }
        }
    }

    @objc private func handleRemotePlay() {
        guard let dev = activeDevice else { return }
        Task { try? await castService.play(on: dev) }
    }

    @objc private func handleRemotePause() {
        guard let dev = activeDevice else { return }
        Task { try? await castService.pause(on: dev) }
    }

    @objc private func handleRemoteStop() {
        guard let dev = activeDevice else { return }
        Task {
            try? await castService.stop(on: dev)
            await MainActor.run {
                self.activeDevice = nil
                self.remoteControlsStack.isHidden = true
                self.statusLabel.text = "已停止投屏"
                self.tableView.reloadData()
            }
        }
    }
}

// MARK: - Borderless Monochrome Studio Spec Badge Bar Components

private final class CinemaSpecBadgePill: UIView {
    private static let emblemImageCache: NSCache<NSString, UIImage> = {
        let cache = NSCache<NSString, UIImage>()
        cache.countLimit = 64
        return cache
    }()

    private static let badgeRowHeight: CGFloat = 22.0
    private static let emblemHeight: CGFloat = 16.5

    private let emblemImageView = UIImageView()
    private let label = UILabel()

    private var emblemConstraints: [NSLayoutConstraint] = []
    private var emblemWidthConstraint: NSLayoutConstraint?
    private var labelConstraints: [NSLayoutConstraint] = []
    private var lastAppliedKey: String = ""

    override init(frame: CGRect) {
        super.init(frame: frame)
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .clear
        layer.borderWidth = 0
        clipsToBounds = false
        isUserInteractionEnabled = false

        // Subtle dark readability drop shadow so pure-white borderless badges stay legible over bright scenes
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowOpacity = 0.62
        layer.shadowRadius = 2.4
        layer.shadowOffset = CGSize(width: 0, height: 1.0)

        emblemImageView.translatesAutoresizingMaskIntoConstraints = false
        emblemImageView.contentMode = .scaleAspectFit
        emblemImageView.tintColor = UIColor.white.withAlphaComponent(0.96)
        emblemImageView.isHidden = true
        addSubview(emblemImageView)

        label.translatesAutoresizingMaskIntoConstraints = false
        label.font = UIFont.monospacedDigitSystemFont(ofSize: 12.0, weight: .bold)
        label.textColor = UIColor.white.withAlphaComponent(0.94)
        label.numberOfLines = 1
        label.lineBreakMode = .byTruncatingTail
        label.setContentCompressionResistancePriority(.required, for: .horizontal)
        label.setContentHuggingPriority(.required, for: .horizontal)
        label.isHidden = true
        addSubview(label)

        let eWidth = emblemImageView.widthAnchor.constraint(equalToConstant: 28)
        emblemWidthConstraint = eWidth
        emblemConstraints = [
            emblemImageView.leadingAnchor.constraint(equalTo: leadingAnchor),
            emblemImageView.trailingAnchor.constraint(equalTo: trailingAnchor),
            emblemImageView.centerYAnchor.constraint(equalTo: centerYAnchor),
            emblemImageView.heightAnchor.constraint(equalToConstant: Self.emblemHeight),
            eWidth,
        ]
        labelConstraints = [
            label.leadingAnchor.constraint(equalTo: leadingAnchor),
            label.trailingAnchor.constraint(equalTo: trailingAnchor),
            label.centerYAnchor.constraint(equalTo: centerYAnchor),
        ]

        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: Self.badgeRowHeight),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private static func loadMonoEmblem(relativePath: String) -> UIImage? {
        let key = relativePath as NSString
        if let cached = emblemImageCache.object(forKey: key) {
            return cached
        }
        guard let url = CinemaMediaBadgeResolver.assetURL(forRelativePath: relativePath),
              let raw = UIImage(contentsOfFile: url.path)
        else {
            return nil
        }
        let template = raw.withRenderingMode(.alwaysTemplate)
        emblemImageCache.setObject(template, forKey: key)
        return template
    }

    func configure(item: CinemaMediaBadgeItem) {
        let cacheKey = "item|\(item.id)|\(item.label)|\(item.monoAssetRelativePath ?? "")"
        guard cacheKey != lastAppliedKey else { return }
        lastAppliedKey = cacheKey
        accessibilityLabel = item.label

        if let relPath = item.monoAssetRelativePath,
           let img = Self.loadMonoEmblem(relativePath: relPath),
           img.size.height > 0
        {
            let ratio = max(0.85, min(4.2, img.size.width / img.size.height))
            let targetWidth = ceil(Self.emblemHeight * ratio)
            emblemWidthConstraint?.constant = targetWidth
            emblemImageView.image = img
            emblemImageView.tintColor = UIColor.white.withAlphaComponent(0.96)
            emblemImageView.isHidden = false
            label.isHidden = true
            NSLayoutConstraint.deactivate(labelConstraints)
            NSLayoutConstraint.activate(emblemConstraints)
        } else {
            let tint: UIColor = item.isAccentHighlight
                ? UIColor.white.withAlphaComponent(0.98)
                : UIColor.white.withAlphaComponent(0.90)
            applyTypographicLabel(text: item.label, textColor: tint)
        }
    }

    func configureBorderlessText(_ text: String, textColor: UIColor) {
        let cacheKey = "text|\(text)"
        guard cacheKey != lastAppliedKey else { return }
        lastAppliedKey = cacheKey
        accessibilityLabel = text
        applyTypographicLabel(text: text, textColor: textColor)
    }

    private func applyTypographicLabel(text: String, textColor: UIColor) {
        emblemImageView.isHidden = true
        label.isHidden = false
        label.text = text
        label.textColor = textColor
        NSLayoutConstraint.deactivate(emblemConstraints)
        NSLayoutConstraint.activate(labelConstraints)
    }
}

private final class CinemaLivePulseBadgeView: UIView {
    private let dotView = UIView()
    private let textLabel = UILabel()
    private var isPulsing = false

    override init(frame: CGRect) {
        super.init(frame: frame)
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .clear
        layer.borderWidth = 0
        clipsToBounds = false
        isUserInteractionEnabled = false
        accessibilityLabel = "实时直播"

        layer.shadowColor = UIColor.black.cgColor
        layer.shadowOpacity = 0.62
        layer.shadowRadius = 2.4
        layer.shadowOffset = CGSize(width: 0, height: 1.0)

        dotView.translatesAutoresizingMaskIntoConstraints = false
        dotView.backgroundColor = UIColor(red: 1.0, green: 0.28, blue: 0.24, alpha: 1.0)
        dotView.layer.cornerRadius = 3.5
        dotView.layer.shadowColor = UIColor(red: 1.0, green: 0.26, blue: 0.24, alpha: 1.0).cgColor
        dotView.layer.shadowOpacity = 0.72
        dotView.layer.shadowRadius = 4.0
        dotView.layer.shadowOffset = .zero
        addSubview(dotView)

        textLabel.translatesAutoresizingMaskIntoConstraints = false
        textLabel.font = UIFont.systemFont(ofSize: 12.0, weight: .heavy)
        textLabel.textColor = UIColor.white.withAlphaComponent(0.96)
        textLabel.text = "LIVE"
        textLabel.setContentCompressionResistancePriority(.required, for: .horizontal)
        textLabel.setContentHuggingPriority(.required, for: .horizontal)
        addSubview(textLabel)

        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 22),
            dotView.leadingAnchor.constraint(equalTo: leadingAnchor),
            dotView.centerYAnchor.constraint(equalTo: centerYAnchor),
            dotView.widthAnchor.constraint(equalToConstant: 7),
            dotView.heightAnchor.constraint(equalToConstant: 7),
            textLabel.leadingAnchor.constraint(equalTo: dotView.trailingAnchor, constant: 5),
            textLabel.trailingAnchor.constraint(equalTo: trailingAnchor),
            textLabel.centerYAnchor.constraint(equalTo: centerYAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func startPulseIfNeeded() {
        guard !isPulsing, !UIAccessibility.isReduceMotionEnabled else { return }
        isPulsing = true
        let anim = CABasicAnimation(keyPath: "opacity")
        anim.fromValue = 1.0
        anim.toValue = 0.28
        anim.duration = 0.9
        anim.autoreverses = true
        anim.repeatCount = .infinity
        anim.timingFunction = CAMediaTimingFunction(name: .easeInEaseOut)
        dotView.layer.add(anim, forKey: "marco.live.pulse")
    }

    func stopPulse() {
        guard isPulsing else { return }
        isPulsing = false
        dotView.layer.removeAnimation(forKey: "marco.live.pulse")
    }
}

private final class CinemaStrategyBadgeButton: UIButton, UIPointerInteractionDelegate {
    private var currentTitleText: String = "智能·AV硬解"
    private var currentSymbolName: String = "tv"
    private var isThermalWarning: Bool = false
    var onMenuWillDisplay: (() -> Void)?
    var onMenuWillEnd: (() -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .clear
        layer.borderWidth = 0
        clipsToBounds = false
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowOpacity = 0.62
        layer.shadowRadius = 2.4
        layer.shadowOffset = CGSize(width: 0, height: 1.0)
        setContentCompressionResistancePriority(.required, for: .horizontal)
        setContentHuggingPriority(.required, for: .horizontal)
        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 22),
        ])
        addInteraction(UIPointerInteraction(delegate: self))
        applyAppearance()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(title: String, symbolName: String, isThermalWarning: Bool) {
        guard title != currentTitleText
            || symbolName != currentSymbolName
            || isThermalWarning != self.isThermalWarning
        else {
            return
        }
        currentTitleText = title
        currentSymbolName = symbolName
        self.isThermalWarning = isThermalWarning
        applyAppearance()
    }

    override func contextMenuInteraction(
        _ interaction: UIContextMenuInteraction,
        willDisplayMenuFor configuration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimating?
    ) {
        super.contextMenuInteraction(interaction, willDisplayMenuFor: configuration, animator: animator)
        onMenuWillDisplay?()
    }

    override func contextMenuInteraction(
        _ interaction: UIContextMenuInteraction,
        willEndFor configuration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimating?
    ) {
        super.contextMenuInteraction(interaction, willEndFor: configuration, animator: animator)
        onMenuWillEnd?()
    }

    override var isHighlighted: Bool {
        didSet {
            alpha = isHighlighted ? 0.62 : 1.0
        }
    }

    private func applyAppearance() {
        let fg: UIColor = isThermalWarning
            ? UIColor(red: 1.0, green: 0.86, blue: 0.46, alpha: 0.98)
            : UIColor.white.withAlphaComponent(0.92)
        let icon = MarcoSymbols.image(currentSymbolName, pointSize: 11.5, weight: .semibold, hierarchicalColor: fg)
        backgroundColor = .clear
        layer.borderWidth = 0
        tintColor = fg
        accessibilityLabel = "\(currentTitleText)，轻点切换解码内核"

        if #available(iOS 15.0, *) {
            var attr = AttributedString(currentTitleText)
            attr.font = UIFont.monospacedDigitSystemFont(ofSize: 12.0, weight: .bold)
            var cfg = UIButton.Configuration.plain()
            cfg.attributedTitle = attr
            cfg.titleLineBreakMode = .byClipping
            cfg.image = icon
            cfg.imagePadding = 4
            cfg.baseForegroundColor = fg
            cfg.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 2, bottom: 0, trailing: 2)
            self.configuration = cfg
        } else {
            setTitle(currentTitleText, for: .normal)
            setTitleColor(fg, for: .normal)
            titleLabel?.font = UIFont.monospacedDigitSystemFont(ofSize: 12.0, weight: .bold)
            titleLabel?.numberOfLines = 1
            titleLabel?.lineBreakMode = .byClipping
            setImage(icon, for: .normal)
            contentEdgeInsets = UIEdgeInsets(top: 0, left: 2, bottom: 0, right: 2)
            imageEdgeInsets = UIEdgeInsets(top: 0, left: -2, bottom: 0, right: 2)
            titleEdgeInsets = UIEdgeInsets(top: 0, left: 2, bottom: 0, right: -2)
        }
    }

    func pointerInteraction(
        _ interaction: UIPointerInteraction,
        styleFor region: UIPointerRegion
    ) -> UIPointerStyle? {
        guard window != nil else { return nil }
        let params = UIPreviewParameters()
        params.backgroundColor = .clear
        params.visiblePath = UIBezierPath(roundedRect: bounds.insetBy(dx: -4, dy: -2), cornerRadius: 6)
        let preview = UITargetedPreview(view: self, parameters: params)
        return UIPointerStyle(effect: .highlight(preview))
    }
}

// MARK: - Fullscreen Live Channel Picker Sheet

private final class CinemaLiveChannelPickerSheetController: UITableViewController {
    private let channels: [LiveChannel]
    private let selectedIndex: Int
    private let onSelect: (Int) -> Void
    private let onDismiss: (() -> Void)?
    private var didNotifyDismiss = false

    init(
        channels: [LiveChannel],
        selectedIndex: Int,
        onDismiss: (() -> Void)? = nil,
        onSelect: @escaping (Int) -> Void
    ) {
        self.channels = channels
        self.selectedIndex = selectedIndex
        self.onDismiss = onDismiss
        self.onSelect = onSelect
        super.init(style: .insetGrouped)
        title = "频道列表（\(channels.count)）"
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        overrideUserInterfaceStyle = .dark
        tableView.backgroundColor = MarcoColors.canvasBackground
        tableView.rowHeight = 58
        tableView.register(ChannelPickerCell.self, forCellReuseIdentifier: ChannelPickerCell.reuseId)
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            title: "完成",
            style: .done,
            target: self,
            action: #selector(handleClose)
        )
        if channels.indices.contains(selectedIndex) {
            DispatchQueue.main.async { [weak self] in
                guard let self = self else { return }
                self.tableView.scrollToRow(
                    at: IndexPath(row: self.selectedIndex, section: 0),
                    at: .middle,
                    animated: false
                )
            }
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if (isBeingDismissed || (navigationController?.isBeingDismissed ?? false)) && !didNotifyDismiss {
            didNotifyDismiss = true
            onDismiss?()
        }
    }

    @objc private func handleClose() {
        dismiss(animated: true)
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        channels.count
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: ChannelPickerCell.reuseId, for: indexPath) as! ChannelPickerCell
        let channel = channels[indexPath.row]
        cell.configure(channel: channel, isSelected: indexPath.row == selectedIndex)
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        let idx = indexPath.row
        MarcoHaptics.selection()
        dismiss(animated: true) { [onSelect] in
            onSelect(idx)
        }
    }

    private final class ChannelPickerCell: UITableViewCell {
        static let reuseId = "CinemaLiveChannelPickerCell"
        private let badgeView = LiveStationBadgeView(cornerRadius: 8)
        private let nameLabel = UILabel()
        private let metaLabel = UILabel()

        override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
            super.init(style: style, reuseIdentifier: reuseIdentifier)
            backgroundColor = MarcoColors.cardSurface
            badgeView.translatesAutoresizingMaskIntoConstraints = false
            contentView.addSubview(badgeView)

            nameLabel.translatesAutoresizingMaskIntoConstraints = false
            nameLabel.font = MarcoTypography.cardTitle
            nameLabel.textColor = .white
            nameLabel.numberOfLines = 1
            contentView.addSubview(nameLabel)

            metaLabel.translatesAutoresizingMaskIntoConstraints = false
            metaLabel.font = MarcoTypography.caption
            metaLabel.textColor = MarcoColors.secondaryText
            metaLabel.numberOfLines = 1
            contentView.addSubview(metaLabel)

            NSLayoutConstraint.activate([
                badgeView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 14),
                badgeView.centerYAnchor.constraint(equalTo: contentView.centerYAnchor),
                badgeView.widthAnchor.constraint(equalToConstant: 38),
                badgeView.heightAnchor.constraint(equalToConstant: 38),

                nameLabel.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 10),
                nameLabel.leadingAnchor.constraint(equalTo: badgeView.trailingAnchor, constant: 12),
                nameLabel.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -14),

                metaLabel.topAnchor.constraint(equalTo: nameLabel.bottomAnchor, constant: 2),
                metaLabel.leadingAnchor.constraint(equalTo: nameLabel.leadingAnchor),
                metaLabel.trailingAnchor.constraint(equalTo: nameLabel.trailingAnchor),
            ])
        }

        @available(*, unavailable)
        required init?(coder: NSCoder) {
            fatalError("init(coder:) has not been implemented")
        }

        override func prepareForReuse() {
            super.prepareForReuse()
            badgeView.prepareForReuse()
        }

        func configure(channel: LiveChannel, isSelected: Bool) {
            badgeView.configure(channel: channel)
            nameLabel.text = channel.name
            nameLabel.textColor = isSelected ? MarcoColors.accentTint : .white
            let lineCount = max(1, channel.episodes.count)
            metaLabel.text = "\(channel.group) · \(lineCount) 条线路"
            accessoryType = isSelected ? .checkmark : .none
            tintColor = MarcoColors.accentTint
        }
    }
}

// MARK: - Fullscreen Live EPG 24-Hour Schedule Sheet

private final class CinemaLiveEpgSheetController: UITableViewController {
    private let channel: LiveChannel
    private let epgUrls: [String]
    private var schedule: EpgChannelSchedule?
    private let onDismiss: (() -> Void)?
    private var didNotifyDismiss = false
    private var isLoading = false

    private static let timeFormatter: DateFormatter = {
        let df = DateFormatter()
        df.dateFormat = "HH:mm"
        return df
    }()

    init(
        channel: LiveChannel,
        epgUrls: [String],
        initialSchedule: EpgChannelSchedule?,
        onDismiss: (() -> Void)? = nil
    ) {
        self.channel = channel
        self.epgUrls = epgUrls
        self.schedule = initialSchedule
        self.onDismiss = onDismiss
        super.init(style: .insetGrouped)
        title = "\(channel.name) · 节目单"
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        overrideUserInterfaceStyle = .dark
        tableView.backgroundColor = MarcoColors.canvasBackground
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            title: "完成",
            style: .done,
            target: self,
            action: #selector(handleClose)
        )
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            image: MarcoSymbols.image("arrow.clockwise", pointSize: 15, weight: .medium),
            style: .plain,
            target: self,
            action: #selector(handleRefresh)
        )
        if schedule == nil {
            loadSchedule(forceRefresh: false)
        } else {
            scrollToCurrentProgramme()
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if (isBeingDismissed || (navigationController?.isBeingDismissed ?? false)) && !didNotifyDismiss {
            didNotifyDismiss = true
            onDismiss?()
        }
    }

    @objc private func handleClose() {
        dismiss(animated: true)
    }

    @objc private func handleRefresh() {
        MarcoHaptics.selection()
        loadSchedule(forceRefresh: true)
    }

    private func loadSchedule(forceRefresh: Bool) {
        guard !isLoading else { return }
        isLoading = true
        tableView.reloadData()
        Task { [weak self] in
            guard let self = self else { return }
            if forceRefresh && !self.epgUrls.isEmpty {
                await LiveEpgService.shared.loadEpgSources(self.epgUrls, forceRefresh: true)
            }
            let loaded = await LiveEpgService.shared.schedule(for: self.channel, epgUrls: self.epgUrls)
            await MainActor.run {
                self.isLoading = false
                self.schedule = loaded
                self.tableView.reloadData()
                self.scrollToCurrentProgramme()
            }
        }
    }

    private func scrollToCurrentProgramme() {
        guard let progs = schedule?.programmes,
              let curIdx = progs.firstIndex(where: { $0.isActive() })
        else { return }
        DispatchQueue.main.async { [weak self] in
            self?.tableView.scrollToRow(at: IndexPath(row: curIdx, section: 0), at: .middle, animated: false)
        }
    }

    override func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        if isLoading { return "正在加载 24 小时电子节目单…" }
        let count = schedule?.programmes.count ?? 0
        return count > 0 ? "今日节目单（共 \(count) 档）" : "电子节目单（EPG）"
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        max(schedule?.programmes.count ?? 0, 1)
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        guard let progs = schedule?.programmes, !progs.isEmpty else {
            let empty = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
            empty.backgroundColor = MarcoColors.cardSurface
            empty.selectionStyle = .none
            empty.textLabel?.font = MarcoTypography.cardTitle
            empty.textLabel?.textColor = .white
            empty.detailTextLabel?.font = MarcoTypography.caption
            empty.detailTextLabel?.textColor = MarcoColors.secondaryText
            empty.detailTextLabel?.numberOfLines = 0
            if isLoading {
                empty.textLabel?.text = "正在获取节目单…"
                empty.detailTextLabel?.text = "正在解析 XMLTV / DIYP EPG 数据源"
            } else {
                empty.textLabel?.text = "暂无该频道的节目单数据"
                empty.detailTextLabel?.text = epgUrls.isEmpty
                    ? "当前直播源未声明 EPG 节目单地址。"
                    : "EPG 数据源中暂未匹配到该频道。"
            }
            return empty
        }
        let prog = progs[indexPath.row]
        let isLive = prog.isActive()
        let startStr = Self.timeFormatter.string(from: prog.start)
        let endStr = Self.timeFormatter.string(from: prog.end)
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        cell.selectionStyle = .none
        cell.backgroundColor = isLive ? MarcoColors.accentTint.withAlphaComponent(0.14) : MarcoColors.cardSurface
        cell.textLabel?.text = isLive ? "● \(prog.title)" : prog.title
        cell.textLabel?.font = isLive ? MarcoTypography.bodySemibold : MarcoTypography.cardTitle
        cell.textLabel?.textColor = isLive ? MarcoColors.accentTint : .white
        let pctPart = isLive ? " · 正在播出 \(Int((prog.progress() * 100).rounded()))%" : ""
        let descPart = prog.description.isEmpty ? "" : "\n\(prog.description)"
        cell.detailTextLabel?.text = "\(startStr) – \(endStr)\(pctPart)\(descPart)"
        cell.detailTextLabel?.font = MarcoTypography.caption
        cell.detailTextLabel?.textColor = MarcoColors.secondaryText
        cell.detailTextLabel?.numberOfLines = 3
        return cell
    }
}

// MARK: - In-Player AI Plot Guide & Interactive Watch Q&A Sheet

private final class CinemaAiCompanionSheetViewController: UIViewController, UITextFieldDelegate {
    private let aiService: AiService
    private let video: CmsVideo
    private let episodeName: String
    private let episodeNumber: Int
    private let isPrivateSpace: Bool
    private let onOpenSettings: () -> Void
    private let onDismissed: () -> Void

    private let scrollView = UIScrollView()
    private let contentStack = UIStackView()
    private let segmentedControl = UISegmentedControl(items: ["无剧透导览", "本集伴看", "AI 观影问答"])
    private let outputTextView = UITextView()
    private let loadingIndicator = UIActivityIndicatorView(style: .medium)
    private let qaInputContainer = UIView()
    private let qaTextField = UITextField()
    private let qaSendButton = UIButton(type: .system)
    private let quickPromptStack = UIStackView()
    private var activeTask: Task<Void, Never>?

    init(
        aiService: AiService,
        video: CmsVideo,
        episodeName: String,
        episodeNumber: Int,
        isPrivateSpace: Bool,
        onOpenSettings: @escaping () -> Void,
        onDismissed: @escaping () -> Void
    ) {
        self.aiService = aiService
        self.video = video
        self.episodeName = episodeName
        self.episodeNumber = max(1, episodeNumber)
        self.isPrivateSpace = isPrivateSpace
        self.onOpenSettings = onOpenSettings
        self.onDismissed = onDismissed
        super.init(nibName: nil, bundle: nil)
        title = "AI 剧情导览与观影问答"
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    deinit {
        activeTask?.cancel()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = MarcoColors.canvasBackground

        navigationItem.leftBarButtonItem = UIBarButtonItem(
            title: "模型配置",
            style: .plain,
            target: self,
            action: #selector(handleSettingsTapped)
        )
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            title: "完成",
            style: .done,
            target: self,
            action: #selector(handleDoneTapped)
        )

        setupLayout()
        segmentedControl.selectedSegmentIndex = 0
        loadSelectedTabContent()
    }

    private func setupLayout() {
        segmentedControl.translatesAutoresizingMaskIntoConstraints = false
        segmentedControl.addTarget(self, action: #selector(handleSegmentChanged), for: .valueChanged)
        view.addSubview(segmentedControl)

        scrollView.translatesAutoresizingMaskIntoConstraints = false
        scrollView.keyboardDismissMode = .interactive
        view.addSubview(scrollView)

        contentStack.translatesAutoresizingMaskIntoConstraints = false
        contentStack.axis = .vertical
        contentStack.spacing = 12
        scrollView.addSubview(contentStack)

        let subtitleLbl = UILabel()
        subtitleLbl.font = MarcoTypography.caption
        subtitleLbl.textColor = MarcoColors.secondaryText
        let epPart = episodeName.isEmpty ? "" : " · \(episodeName)"
        subtitleLbl.text = "当前影片：《\(video.title)》\(epPart)"
        subtitleLbl.numberOfLines = 2
        contentStack.addArrangedSubview(subtitleLbl)

        loadingIndicator.color = .white
        loadingIndicator.hidesWhenStopped = true
        contentStack.addArrangedSubview(loadingIndicator)

        outputTextView.isEditable = false
        outputTextView.isScrollEnabled = false
        outputTextView.backgroundColor = MarcoColors.cardSurface
        outputTextView.textColor = .white
        outputTextView.font = MarcoTypography.body
        outputTextView.layer.cornerRadius = 14
        outputTextView.layer.cornerCurve = .continuous
        outputTextView.textContainerInset = UIEdgeInsets(top: 14, left: 14, bottom: 14, right: 14)
        outputTextView.text = "正在生成 AI 观影导览…"
        contentStack.addArrangedSubview(outputTextView)

        quickPromptStack.axis = .horizontal
        quickPromptStack.spacing = 8
        quickPromptStack.distribution = .fillEqually
        quickPromptStack.isHidden = true
        for prompt in ["梳理人物关系", "无剧透解释伏笔", "幕后看点解析"] {
            let chip = UIButton(type: .system)
            chip.setTitle(prompt, for: .normal)
            chip.setTitleColor(.white, for: .normal)
            chip.titleLabel?.font = MarcoTypography.caption
            chip.backgroundColor = UIColor.white.withAlphaComponent(0.12)
            chip.layer.cornerRadius = 10
            chip.layer.cornerCurve = .continuous
            chip.contentEdgeInsets = UIEdgeInsets(top: 8, left: 8, bottom: 8, right: 8)
            chip.addTarget(self, action: #selector(handleQuickChipTapped(_:)), for: .touchUpInside)
            quickPromptStack.addArrangedSubview(chip)
        }
        contentStack.addArrangedSubview(quickPromptStack)

        qaInputContainer.translatesAutoresizingMaskIntoConstraints = false
        qaInputContainer.backgroundColor = MarcoColors.cardSurface
        qaInputContainer.layer.cornerRadius = 14
        qaInputContainer.layer.cornerCurve = .continuous
        qaInputContainer.isHidden = true
        view.addSubview(qaInputContainer)

        qaTextField.translatesAutoresizingMaskIntoConstraints = false
        qaTextField.textColor = .white
        qaTextField.font = MarcoTypography.body
        qaTextField.attributedPlaceholder = NSAttributedString(
            string: "输入你想问的剧情、角色或设定（严禁剧透）…",
            attributes: [.foregroundColor: MarcoColors.secondaryText]
        )
        qaTextField.returnKeyType = .send
        qaTextField.delegate = self
        qaInputContainer.addSubview(qaTextField)

        qaSendButton.translatesAutoresizingMaskIntoConstraints = false
        qaSendButton.setTitle("提问", for: .normal)
        qaSendButton.setTitleColor(MarcoColors.accentTint, for: .normal)
        qaSendButton.titleLabel?.font = MarcoTypography.bodySemibold
        qaSendButton.addTarget(self, action: #selector(handleSendQuestion), for: .touchUpInside)
        qaInputContainer.addSubview(qaSendButton)

        NSLayoutConstraint.activate([
            segmentedControl.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12),
            segmentedControl.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            segmentedControl.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),

            qaInputContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            qaInputContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            qaInputContainer.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -12),
            qaInputContainer.heightAnchor.constraint(equalToConstant: 46),

            qaTextField.leadingAnchor.constraint(equalTo: qaInputContainer.leadingAnchor, constant: 12),
            qaTextField.centerYAnchor.constraint(equalTo: qaInputContainer.centerYAnchor),
            qaTextField.trailingAnchor.constraint(equalTo: qaSendButton.leadingAnchor, constant: -8),

            qaSendButton.trailingAnchor.constraint(equalTo: qaInputContainer.trailingAnchor, constant: -12),
            qaSendButton.centerYAnchor.constraint(equalTo: qaInputContainer.centerYAnchor),
            qaSendButton.widthAnchor.constraint(greaterThanOrEqualToConstant: 44),

            scrollView.topAnchor.constraint(equalTo: segmentedControl.bottomAnchor, constant: 12),
            scrollView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scrollView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scrollView.bottomAnchor.constraint(equalTo: qaInputContainer.topAnchor, constant: -10),

            contentStack.topAnchor.constraint(equalTo: scrollView.contentLayoutGuide.topAnchor, constant: 4),
            contentStack.leadingAnchor.constraint(equalTo: scrollView.frameLayoutGuide.leadingAnchor, constant: 16),
            contentStack.trailingAnchor.constraint(equalTo: scrollView.frameLayoutGuide.trailingAnchor, constant: -16),
            contentStack.bottomAnchor.constraint(equalTo: scrollView.contentLayoutGuide.bottomAnchor, constant: -16),
        ])
    }

    @objc private func handleSegmentChanged() {
        loadSelectedTabContent()
    }

    @objc private func handleDoneTapped() {
        activeTask?.cancel()
        let cb = onDismissed
        dismiss(animated: true) { cb() }
    }

    @objc private func handleSettingsTapped() {
        activeTask?.cancel()
        let openSettings = onOpenSettings
        dismiss(animated: true) { openSettings() }
    }

    @objc private func handleQuickChipTapped(_ sender: UIButton) {
        guard let prompt = sender.title(for: .normal), !prompt.isEmpty else { return }
        qaTextField.text = prompt
        handleSendQuestion()
    }

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        handleSendQuestion()
        return true
    }

    private func loadSelectedTabContent() {
        activeTask?.cancel()
        let idx = segmentedControl.selectedSegmentIndex
        let isQa = (idx == 2)
        qaInputContainer.isHidden = !isQa
        quickPromptStack.isHidden = !isQa
        if isQa {
            loadingIndicator.stopAnimating()
            outputTextView.text = "点击上方快捷问题或在底部输入你想了解的剧情、人物关系、背景设定，AI 将在不剧透后续结局的前提下为你解答。"
            return
        }

        loadingIndicator.startAnimating()
        outputTextView.text = idx == 0 ? "正在生成《\(video.title)》无剧透导览…" : "正在生成第 \(episodeNumber) 集伴看笔记…"
        let svc = aiService
        let v = video
        let epNum = episodeNumber
        let isPriv = isPrivateSpace

        activeTask = Task { [weak self] in
            do {
                let formatted: String
                if idx == 0 {
                    let brief = try await svc.generateWatchBrief(
                        title: v.title,
                        year: v.year,
                        area: v.area,
                        actors: v.actor,
                        genreOrRemarks: v.tag.isEmpty ? v.remarks : v.tag,
                        overview: v.description,
                        isPrivateSpace: isPriv
                    )
                    var lines: [String] = []
                    if !brief.oneLineHook.isEmpty { lines.append("【一句话看点】\n\(brief.oneLineHook)") }
                    if !brief.highlights.isEmpty {
                        lines.append("【核心看点】\n" + brief.highlights.map { "• \($0)" }.joined(separator: "\n"))
                    }
                    if !brief.backgroundContext.isEmpty {
                        lines.append("【背景科普】\n" + brief.backgroundContext.map { "• \($0)" }.joined(separator: "\n"))
                    }
                    if !brief.viewingNote.isEmpty { lines.append("【观赏建议】\n\(brief.viewingNote)") }
                    formatted = lines.joined(separator: "\n\n")
                } else {
                    let comp = try await svc.generateEpisodeCompanion(
                        title: v.title,
                        year: v.year,
                        currentEpisodeNumber: epNum,
                        overview: v.description,
                        includeCurrentEpisodePostWatch: false,
                        isPrivateSpace: isPriv
                    )
                    var lines: [String] = ["【防剧透边界】\n\(comp.boundaryLabel)"]
                    if !comp.recap.isEmpty { lines.append("【前情提要】\n\(comp.recap)") }
                    if !comp.characters.isEmpty {
                        let chars = comp.characters.map { "• \($0.name)（\($0.factionOrRole)）：\($0.summary)" }.joined(separator: "\n")
                        lines.append("【登场人物速览】\n\(chars)")
                    }
                    if !comp.trivia.isEmpty { lines.append("【细节彩蛋】\n\(comp.trivia)") }
                    formatted = lines.joined(separator: "\n\n")
                }
                guard !Task.isCancelled else { return }
                await MainActor.run { [weak self] in
                    self?.loadingIndicator.stopAnimating()
                    self?.outputTextView.text = formatted.isEmpty ? "暂无返回内容" : formatted
                }
            } catch {
                guard !Task.isCancelled else { return }
                await MainActor.run { [weak self] in
                    self?.loadingIndicator.stopAnimating()
                    self?.outputTextView.text = "生成失败：\(error.localizedDescription)"
                }
            }
        }
    }

    @objc private func handleSendQuestion() {
        let question = qaTextField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !question.isEmpty else { return }
        qaTextField.resignFirstResponder()
        activeTask?.cancel()
        loadingIndicator.startAnimating()
        outputTextView.text = "正在思考：「\(question)」…"

        let svc = aiService
        let v = video
        let epName = episodeName
        let epNum = episodeNumber
        let isPriv = isPrivateSpace

        activeTask = Task { [weak self] in
            do {
                let sys = "你是专业影院观影伴侣。结合影片与当前集数，用简洁、自然、零后续剧透的简体中文回答观众问题；严禁输出任何网址或推广内容。"
                let user = "影片：《\(v.title)》\(v.year.isEmpty ? "" : " (\(v.year))")\n当前进度：\(epName.isEmpty ? "第 \(epNum) 集" : epName)\n地区/类型：\(v.area) \(v.tag)\n简介：\(v.description)\n\n观众提问：\(question)"
                let res = try await svc.complete(
                    systemPrompt: sys,
                    userPrompt: user,
                    preferFastModel: false,
                    isPrivateSpace: isPriv
                )
                guard !Task.isCancelled else { return }
                let clean = res.text.trimmingCharacters(in: .whitespacesAndNewlines)
                await MainActor.run { [weak self] in
                    self?.loadingIndicator.stopAnimating()
                    self?.outputTextView.text = clean.isEmpty ? "未获得有效回答，请换个方式提问。" : clean
                }
            } catch {
                guard !Task.isCancelled else { return }
                await MainActor.run { [weak self] in
                    self?.loadingIndicator.stopAnimating()
                    self?.outputTextView.text = "问答失败：\(error.localizedDescription)"
                }
            }
        }
    }
}

// MARK: - Two-Pass Outer-Only Outlined Cinema Subtitle Label

/// Borderless cinema subtitle `UILabel` that renders a smooth rounded black outer outline
/// (+ soft drop shadow) strictly in Pass 1 and 100% opaque solid white glyph fill ON TOP in Pass 2.
/// Eliminates the CoreText single-pass negative-`.strokeWidth` bug on iOS 17–26 PingFang SC
/// variable fonts where overlapping internal CJK stroke contours render as hollow black seams.
public final class MarcoOutlinedSubtitleLabel: UILabel {
    public var outlineColor: UIColor = UIColor.black.withAlphaComponent(0.95)
    public var outlineStrokePercent: CGFloat = 14.0
    public var dropShadowColor: UIColor = UIColor.black.withAlphaComponent(0.80)
    public var dropShadowOffset: CGSize = CGSize(width: 0, height: 1.5)
    public var dropShadowBlur: CGFloat = 3.5
    public var contentEdgeInsets: UIEdgeInsets = UIEdgeInsets(top: 3, left: 6, bottom: 4, right: 6)

    public override init(frame: CGRect) {
        super.init(frame: frame)
        clipsToBounds = false
        layer.masksToBounds = false
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    public override func textRect(
        forBounds bounds: CGRect,
        limitedToNumberOfLines numberOfLines: Int
    ) -> CGRect {
        let insetBounds = bounds.inset(by: contentEdgeInsets)
        let textRect = super.textRect(forBounds: insetBounds, limitedToNumberOfLines: numberOfLines)
        return CGRect(
            x: textRect.origin.x - contentEdgeInsets.left,
            y: textRect.origin.y - contentEdgeInsets.top,
            width: ceil(textRect.width) + contentEdgeInsets.left + contentEdgeInsets.right,
            height: ceil(textRect.height) + contentEdgeInsets.top + contentEdgeInsets.bottom
        )
    }

    public override var intrinsicContentSize: CGSize {
        let base = super.intrinsicContentSize
        guard base.width > 0 || base.height > 0 else { return base }
        return CGSize(
            width: ceil(base.width) + contentEdgeInsets.left + contentEdgeInsets.right,
            height: ceil(base.height) + contentEdgeInsets.top + contentEdgeInsets.bottom
        )
    }

    public override func drawText(in rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext(),
              let sourceAttr = attributedText,
              sourceAttr.length > 0
        else {
            super.drawText(in: rect)
            return
        }

        let insetRect = rect.inset(by: contentEdgeInsets)
        guard insetRect.width > 1, insetRect.height > 1 else { return }

        let measured = sourceAttr.boundingRect(
            with: CGSize(width: insetRect.width, height: insetRect.height),
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            context: nil
        )
        let drawHeight = min(insetRect.height, ceil(measured.height) + 2.0)
        let yOffset = max(0, floor((insetRect.height - drawHeight) * 0.5))
        let drawRect = CGRect(
            x: insetRect.minX,
            y: insetRect.minY + yOffset,
            width: insetRect.width,
            height: drawHeight
        )

        let fullRange = NSRange(location: 0, length: sourceAttr.length)
        let outlineAttr = NSMutableAttributedString(attributedString: sourceAttr)
        outlineAttr.removeAttribute(.foregroundColor, range: fullRange)
        outlineAttr.removeAttribute(.shadow, range: fullRange)
        outlineAttr.addAttributes([
            .strokeColor: outlineColor,
            .strokeWidth: abs(outlineStrokePercent),
        ], range: fullRange)

        let fillAttr = NSMutableAttributedString(attributedString: sourceAttr)
        fillAttr.removeAttribute(.strokeColor, range: fullRange)
        fillAttr.removeAttribute(.strokeWidth, range: fullRange)
        fillAttr.removeAttribute(.shadow, range: fullRange)

        // Pass 1: Back — rounded outer black halo + soft drop shadow
        ctx.saveGState()
        ctx.setLineJoin(.round)
        ctx.setLineCap(.round)
        ctx.setShadow(offset: dropShadowOffset, blur: dropShadowBlur, color: dropShadowColor.cgColor)
        outlineAttr.draw(with: drawRect, options: [.usesLineFragmentOrigin, .usesFontLeading], context: nil)
        ctx.restoreGState()

        // Pass 2: Front — 100% solid opaque white fill overwriting every internal seam
        ctx.saveGState()
        fillAttr.draw(with: drawRect, options: [.usesLineFragmentOrigin, .usesFontLeading], context: nil)
        ctx.restoreGState()
    }

    /// Renders a real CoreText/UIKit snapshot for adversarial pixel-level verification in Simulator QA.
    public static func renderTwoPassSnapshotForTesting(
        text: String,
        fontSize: CGFloat = 22.0,
        maxWidth: CGFloat = 380.0,
        scale: CGFloat = 2.0
    ) -> UIImage {
        let label = MarcoOutlinedSubtitleLabel()
        label.backgroundColor = .clear
        label.numberOfLines = 4
        label.textAlignment = .center
        let paragraph = NSMutableParagraphStyle()
        paragraph.alignment = .center
        paragraph.lineSpacing = max(2.0, fontSize * 0.14)
        label.attributedText = NSAttributedString(
            string: text,
            attributes: [
                .font: UIFont.systemFont(ofSize: fontSize, weight: .semibold),
                .foregroundColor: UIColor.white,
                .paragraphStyle: paragraph,
            ]
        )
        let fitting = label.sizeThatFits(CGSize(width: maxWidth, height: 240.0))
        let canvas = CGSize(width: max(40.0, ceil(fitting.width) + 8.0), height: max(30.0, ceil(fitting.height) + 8.0))
        label.frame = CGRect(origin: .zero, size: canvas)
        let format = UIGraphicsImageRendererFormat()
        format.scale = max(1.0, scale)
        format.opaque = false
        label.contentScaleFactor = format.scale
        label.layer.contentsScale = format.scale
        return UIGraphicsImageRenderer(size: canvas, format: format).image { _ in
            label.draw(label.bounds)
        }
    }
}



