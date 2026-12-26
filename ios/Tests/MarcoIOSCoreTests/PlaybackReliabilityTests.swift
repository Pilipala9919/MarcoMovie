// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import Foundation
import XCTest
@testable import MarcoIOSCore

final class PlaybackReliabilityTests: XCTestCase {
    func testResumeOffsetAndFileLoadAreNotPlayback() {
        var progress = PlaybackProgress(now: 0)
        let resumeMs: Int64 = 1_137_000
        progress.observe(positionMs: 0, now: 0.5)
        progress.observe(positionMs: resumeMs, now: 1)
        XCTAssertEqual(progress.state(now: 1, outputReady: true), .waiting)
        progress.observe(positionMs: resumeMs, now: 5)
        XCTAssertEqual(progress.state(now: 5, outputReady: true), .waiting)
        XCTAssertEqual(progress.state(now: 15, outputReady: true), .timedOut)
        progress = PlaybackProgress(now: 16)
        progress.observe(positionMs: resumeMs, now: 16)
        progress.observe(positionMs: resumeMs + 100, now: 17)
        XCTAssertEqual(progress.state(now: 17, outputReady: false), .waiting)
        XCTAssertEqual(progress.state(now: 17, outputReady: true), .playing)
        XCTAssertEqual(progress.state(now: 20, outputReady: true), .waiting)
        progress.observe(positionMs: resumeMs + 200, now: 21)
        XCTAssertEqual(progress.state(now: 21, outputReady: true), .playing)
        XCTAssertEqual(progress.state(now: 33, outputReady: true), .timedOut)
    }

    func testRunningClockWithoutFrameStillTimesOut() {
        var progress = PlaybackProgress(now: 10)
        for second in 10...25 {
            progress.observe(positionMs: Int64(second * 1000), now: Double(second))
        }
        XCTAssertEqual(progress.state(now: 25, outputReady: false), .timedOut)
    }

    func testNestedPlayerContentHeadersAndSubtitles() {
        let stream = JsSourceHost.parsePlayerContentResponse(#"""
        {"user-agent":"Player/1","headers":{"X-Outer":"1"},"data":{
          "header":"{\"Referer\":\"https://player.test/\",\"Bad\":\"one\\ntwo\"}",
          "url":["失效","null","原画","https://cdn.test/a.mkv"],"jx":"1",
          "subs":[{"src":"en.vtt"},{"link":"zh.srt","isDefault":true}],
          "subt":"zh.srt","subtitles":["more.ass"]}}
        """#, fallbackUrl: "fallback")
        XCTAssertEqual(stream.url, "https://cdn.test/a.mkv")
        XCTAssertEqual(stream.qualities.map(\.label), ["原画"])
        XCTAssertEqual(stream.parse, 1)
        XCTAssertEqual(stream.headers, ["User-Agent": "Player/1", "X-Outer": "1", "Referer": "https://player.test/"])
        XCTAssertEqual(stream.subs.compactMap { $0["url"] }, ["zh.srt", "en.vtt", "more.ass"])
    }

    func testPlayUrlArrayFormsDoNotLoseFirstCandidate() {
        let links = ["https://cdn.test/1", "https://cdn.test/2"]
        XCTAssertEqual(CmsClient.extractPlayUrl(from: ["url": links]), links[0])
        let items = [["label": "4K", "url": links[0]], ["name": "HD", "url": links[1]]]
        XCTAssertEqual(SpiderPlaybackPayload.qualities(items).map(\.label), ["4K", "HD"])
        XCTAssertEqual(SpiderPlaybackPayload.subtitles(["subt": "zh.vtt"]).first?["url"], "zh.vtt")
    }

    func testUntaggedUHDIsInspectedButNotAssumedToBeProfileFive() {
        let unknown = DolbyVisionProbeResult(isDolbyVision: true, profile: 0, blSignalCompatibilityId: 0,
                                             source: .hevcRpuNal, rpuDetected: true, rpuDmDataExtracted: false)
        XCTAssertFalse(unknown.isProfile5)
        XCTAssertTrue(DolbyVisionStreamProbe.shouldInspectUntaggedHevc(
            codec: "hevc", pixelFormat: "videotoolbox", width: 3840, height: 2160,
            gamma: "bt.1886", primaries: "bt.709"))
        XCTAssertFalse(DolbyVisionStreamProbe.shouldInspectUntaggedHevc(
            codec: "hevc", pixelFormat: "p010", width: 3840, height: 2160, gamma: "pq", primaries: "bt.2020"))
        for (format, title) in [("p010", "4K HEVC"), ("videotoolbox", "movie.DV.mkv"), ("p010", "movie.DV.HDR.mkv")] {
            XCTAssertFalse(DolbyVisionStreamProbe.shouldPreActivateHeuristicProfile5(
                videoCodec: "hevc", videoFormat: format, colormatrix: "bt.709", gamma: "bt.1886",
                primaries: "bt.709", title: title, originalUrl: "", remarks: ""))
        }
    }

    func testGatewayExclusionsAlsoApplyToScopedKeys() {
        let config = SpiderGatewayConfig(enabled: true, baseUrl: "https://gateway.test")
        var site = CmsSite(key: "demo", name: "demo", type: 3, api: "csp_Remote")
        XCTAssertTrue(SpiderPluginRegistry.canForward(site, using: config))
        XCTAssertFalse(SpiderPluginRegistry.canForward(site, using: SpiderGatewayConfig()))
        for api in ["csp_Emby", "csp_LocalScript.js", "csp_WebDAV", "https://cms.test"] {
            site.api = api
            XCTAssertFalse(SpiderPluginRegistry.canForward(site, using: config))
        }
        let drive = CmsSite(key: "sub::A::mydrive", name: "本地", type: 3, api: "csp_Remote")
        XCTAssertFalse(SpiderPluginRegistry.canForward(drive, using: config))
    }
}
