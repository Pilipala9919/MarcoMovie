// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import Foundation
import XCTest
@testable import MarcoIOSCore

final class PlaybackAdversarialTests: XCTestCase {
    func testLateTimelineResetDoesNotTriggerInstantFallback() {
        var clock = PlaybackProgress(now: 0)
        for t in 0...90 {
            clock.observe(positionMs: Int64(t * 1_000), now: Double(t))
        }
        XCTAssertEqual(clock.state(now: 90, outputReady: true), .playing)
        clock.observe(positionMs: 0, now: 90.2)
        XCTAssertEqual(clock.state(now: 90.5, outputReady: true), .waiting)
        clock.observe(positionMs: 100, now: 90.6)
        XCTAssertEqual(clock.state(now: 90.6, outputReady: true), .playing)
    }

    func testOscillatingPositionDoesNotKeepFrozenPlayerAlive() {
        var clock = PlaybackProgress(now: 0)
        for tick in 0...201 {
            clock.observe(positionMs: 1_137_000 + Int64(tick % 2) * 80, now: Double(tick) / 10)
        }
        XCTAssertEqual(clock.state(now: 20.1, outputReady: true), .timedOut)
    }

    func testSlowPlaybackAndDuplicateEventsAreNotAStall() {
        var clock = PlaybackProgress(now: 0)
        for tick in 0...600 {
            let time = Double(tick) / 10
            let position = Int64(tick / 2) * 50
            clock.observe(positionMs: position, now: time)
            if tick > 4 { XCTAssertEqual(clock.state(now: time, outputReady: true), .playing) }
        }
        XCTAssertEqual(clock.state(now: 73, outputReady: true), .timedOut)
    }

    func testNestedFallbackOverridesOuterHeadersAndEmptyArray() {
        let url = "https://media.test/video.m3u8"
        let payload: [String: Any] = [
            "url": [String](), "ua": "outer", "headers": ["X-Test": "1"],
            "data": ["url": url, "header": ["User-Agent": "inner", "Cookie": "bad\r\nvalue"]]
        ]
        let parsed = SpiderPlaybackPayload.unpack(payload)
        XCTAssertEqual(CmsClient.extractPlayUrl(from: parsed), url)
        XCTAssertEqual(LiveCatalogParser.headers(from: parsed), ["User-Agent": "inner", "X-Test": "1"])
    }

    func testIncompleteQualityPairsNeverPlayTheirLabels() {
        let url = "https://media.test/a.mp4"
        let values: [[Any]] = [
            ["4K", url, "1080P"],
            ["高清", NSNull(), "原画", url, "标清"],
            ["4K", url, ["name": "空", "url": "null"]],
            [NSNull(), ["name": "蓝光", "url": url]]
        ]
        for row in values {
            XCTAssertEqual(SpiderPlaybackPayload.qualities(row).map(\.url), [url])
        }
        XCTAssertNil(CmsClient.extractPlayUrl(from: ["url": "  undefined  "]))
    }

    func testAdditionalMetadataForDuplicateSubtitleSurvives() throws {
        let subtitles = SpiderPlaybackPayload.subtitles([
            "subs": ["en.vtt", "zh.vtt"],
            "subtitles": [["src": " zh.vtt ", "lang": "zh", "default": true]],
            "subt": "zh.vtt"
        ])
        XCTAssertEqual(subtitles.compactMap { $0["url"] }, ["zh.vtt", "en.vtt"])
        XCTAssertEqual(subtitles.first?["lang"], "zh")
    }

    func testTruncatedMediaPrefixesNeverInferProfileFive() {
        let prefix = Data([0x1a, 0x45, 0xdf, 0xa3, 0x81, 0x00, 0x41, 0xe4, 0x9b, 0x41, 0xed, 0x98]
            + [1, 0, 10, 0x15, 0] + Array(repeating: UInt8(0), count: 19))
        for size in 0..<prefix.count {
            XCTAssertFalse(DolbyVisionStreamProbe.probeData(Data(prefix.prefix(size))).isProfile5)
        }
    }
}
