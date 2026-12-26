// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import Foundation

/// Only decoder clock samples count. A resume offset, a duration notification and
/// a seek target are not evidence that the decoder is running.
public struct PlaybackProgress: Sendable {
    public enum State: Equatable, Sendable {
        case waiting, playing, timedOut
    }

    private var baselineMs: Int64?
    private var lastAdvance: TimeInterval?
    private var awaitingTick = true
    private let started: TimeInterval

    public init(now: TimeInterval) {
        started = now
    }

    public mutating func observe(positionMs: Int64, now: TimeInterval) {
        // mpv can first report zero and then jump to the requested resume
        // position. Rebase on discontinuities and wait for another real tick.
        guard positionMs >= 0 else { return }
        guard let baseline = baselineMs else {
            baselineMs = positionMs
            return
        }
        let delta = positionMs - baseline
        if delta < -250 || delta > 5_000 {
            // Keep the last real advance as the stall deadline. Resetting it
            // to the original start would immediately time out a long stream.
            baselineMs = positionMs
            awaitingTick = true
            return
        }
        // Ignore small backwards jitter without lowering the high-water mark.
        guard delta >= 60 else { return }
        baselineMs = positionMs
        lastAdvance = now
        awaitingTick = false
    }

    public func state(now: TimeInterval, outputReady: Bool) -> State {
        guard outputReady, let lastAdvance else {
            return now - started >= 15 ? .timedOut : .waiting
        }
        let idle = now - lastAdvance
        if idle >= 12 { return .timedOut }
        return awaitingTick || idle >= 2.5 ? .waiting : .playing
    }
}
