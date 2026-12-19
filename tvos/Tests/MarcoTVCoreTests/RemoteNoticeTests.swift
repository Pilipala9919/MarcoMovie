// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import Foundation
import XCTest
@testable import MarcoTVCore

final class RemoteNoticeTests: XCTestCase {
    private let fixedNow = Date(timeIntervalSince1970: 1_767_225_600)

    func testAppleTvPlatformAliasAndVersionBlocking() throws {
        let json = """
        {
          "schema": 1,
          "enabled": true,
          "notices": [
            {
              "id": "tvos-force-0.3.0",
              "blocking": true,
              "kind": "force_upgrade",
              "platforms": ["tvos"],
              "minSupportedVersion": "0.3.0",
              "title": "请升级 Apple TV 版本",
              "message": "请扫码前往官网获取新版 IPA",
              "primaryActionUrl": "https://marcotv.wlj9919.top/movie/"
            }
          ]
        }
        """
        let oldTv = try RemoteNoticeService.evaluateManifest(
            data: Data(json.utf8),
            platform: "appletv",
            currentVersion: "0.2.0",
            currentBuild: 6,
            now: fixedNow
        )
        XCTAssertEqual(oldTv.blockingNotice?.id, "tvos-force-0.3.0")

        let newTv = try RemoteNoticeService.evaluateManifest(
            data: Data(json.utf8),
            platform: "appletv",
            currentVersion: "0.3.0",
            currentBuild: 7,
            now: fixedNow
        )
        XCTAssertNil(newTv.blockingNotice)

        let encoded = RemoteNoticeService.encodeCachedBlocking(
            oldTv.blockingNotice!,
            cachedVersion: "0.2.0",
            cachedBuild: 6,
            now: fixedNow
        )
        XCTAssertNotNil(
            RemoteNoticeService.resolveCachedBlocking(
                data: encoded,
                platform: "appletv",
                currentVersion: "0.2.0",
                currentBuild: 6,
                now: fixedNow
            )
        )
        XCTAssertNil(
            RemoteNoticeService.resolveCachedBlocking(
                data: encoded,
                platform: "appletv",
                currentVersion: "0.3.0",
                currentBuild: 7,
                now: fixedNow
            )
        )
    }

    func testSanitizeActionUrlRejectsUnsafeHosts() {
        XCTAssertEqual(
            RemoteNoticeService.sanitizeActionUrl("https://marcotv.wlj9919.top/movie/"),
            "https://marcotv.wlj9919.top/movie/"
        )
        XCTAssertEqual(RemoteNoticeService.sanitizeActionUrl("http://marcotv.wlj9919.top/movie/"), "")
        XCTAssertEqual(RemoteNoticeService.sanitizeActionUrl("https://localhost/"), "")
        let loopback = ["127", "0", "0", "1"].joined(separator: ".")
        XCTAssertEqual(RemoteNoticeService.sanitizeActionUrl("https://\(loopback)/"), "")
        let ipv6Loopback = "https://" + "[::1]/"
        XCTAssertEqual(RemoteNoticeService.sanitizeActionUrl(ipv6Loopback), "")
    }

    func testLenientNoticesArraySkipsNonObjectEntries() throws {
        let json = """
        {
          "schema": 1,
          "enabled": true,
          "notices": [
            null,
            42,
            {
              "id": "tv-valid",
              "blocking": true,
              "platforms": ["appletv"],
              "title": "维护中",
              "message": "请稍后"
            }
          ]
        }
        """
        let eval = try RemoteNoticeService.evaluateManifest(
            data: Data(json.utf8),
            platform: "appletv",
            currentVersion: "0.2.0",
            currentBuild: 6,
            now: fixedNow
        )
        XCTAssertEqual(eval.blockingNotice?.id, "tv-valid")
    }
}
