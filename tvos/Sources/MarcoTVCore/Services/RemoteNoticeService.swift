// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import Darwin
import Foundation

public struct RemoteNotice: Codable, Equatable, Sendable {
    public let id: String
    public let enabled: Bool
    public let blocking: Bool
    public let kind: String
    public let platforms: [String]
    public let minSupportedVersion: String
    public let minSupportedBuild: Int
    public let maxAffectedVersion: String
    public let maxAffectedBuild: Int
    public let affectedVersions: [String]
    public let excludeVersions: [String]
    public let expiresAt: String
    public let title: String
    public let message: String
    public let primaryActionLabel: String
    public let primaryActionType: String
    public let primaryActionUrl: String
    public let secondaryActionLabel: String
    public let secondaryActionUrl: String
    public let dismissLabel: String
    public let allowRetryCheck: Bool
    public let cacheOffline: Bool

    public init(
        id: String,
        enabled: Bool = true,
        blocking: Bool = false,
        kind: String = "",
        platforms: [String] = [],
        minSupportedVersion: String = "",
        minSupportedBuild: Int = 0,
        maxAffectedVersion: String = "",
        maxAffectedBuild: Int = 0,
        affectedVersions: [String] = [],
        excludeVersions: [String] = [],
        expiresAt: String = "",
        title: String = "",
        message: String = "",
        primaryActionLabel: String = "",
        primaryActionType: String = "",
        primaryActionUrl: String = "",
        secondaryActionLabel: String = "",
        secondaryActionUrl: String = "",
        dismissLabel: String = "我知道了",
        allowRetryCheck: Bool = true,
        cacheOffline: Bool = true
    ) {
        self.id = id.trimmingCharacters(in: .whitespacesAndNewlines)
        self.enabled = enabled
        self.blocking = blocking
        self.kind = kind.trimmingCharacters(in: .whitespacesAndNewlines)
        self.platforms = platforms.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        self.minSupportedVersion = minSupportedVersion.trimmingCharacters(in: .whitespacesAndNewlines)
        self.minSupportedBuild = max(0, minSupportedBuild)
        self.maxAffectedVersion = maxAffectedVersion.trimmingCharacters(in: .whitespacesAndNewlines)
        self.maxAffectedBuild = max(0, maxAffectedBuild)
        self.affectedVersions = affectedVersions.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        self.excludeVersions = excludeVersions.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        self.expiresAt = expiresAt.trimmingCharacters(in: .whitespacesAndNewlines)
        self.title = title.trimmingCharacters(in: .whitespacesAndNewlines)
        self.message = message.trimmingCharacters(in: .whitespacesAndNewlines)
        self.primaryActionLabel = primaryActionLabel.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanPrimaryUrl = RemoteNoticeService.sanitizeActionUrl(primaryActionUrl)
        self.primaryActionUrl = cleanPrimaryUrl
        self.primaryActionType = RemoteNoticeService.normalizeActionType(primaryActionType, sanitizedUrl: cleanPrimaryUrl)
        self.secondaryActionLabel = secondaryActionLabel.trimmingCharacters(in: .whitespacesAndNewlines)
        self.secondaryActionUrl = RemoteNoticeService.sanitizeActionUrl(secondaryActionUrl)
        let cleanDismiss = dismissLabel.trimmingCharacters(in: .whitespacesAndNewlines)
        self.dismissLabel = cleanDismiss.isEmpty ? "我知道了" : cleanDismiss
        self.allowRetryCheck = allowRetryCheck
        self.cacheOffline = cacheOffline
    }

    public var hasVersionConstraint: Bool {
        !minSupportedVersion.isEmpty
            || minSupportedBuild > 0
            || !maxAffectedVersion.isEmpty
            || maxAffectedBuild > 0
            || !affectedVersions.isEmpty
    }

    public var effectiveTitle: String {
        if !title.isEmpty { return title }
        return blocking ? "版本升级提醒" : "系统公告"
    }

    public var effectivePrimaryUrl: String {
        if !primaryActionUrl.isEmpty { return primaryActionUrl }
        if !secondaryActionUrl.isEmpty { return secondaryActionUrl }
        return RemoteNoticeService.defaultOfficialUrl
    }

    public func matches(
        platform: String,
        currentVersion: String,
        currentBuild: Int,
        now: Date = Date()
    ) -> Bool {
        guard enabled, !id.isEmpty, (!title.isEmpty || !message.isEmpty) else { return false }
        guard RemoteNoticeService.matchesPlatform(platforms, currentPlatform: platform) else { return false }
        if RemoteNoticeService.isExpired(expiresAt, now: now) { return false }
        return matchesVersion(currentVersion: currentVersion, currentBuild: currentBuild)
    }

    public func matchesVersion(currentVersion: String, currentBuild: Int) -> Bool {
        let cleanCur = RemoteNoticeService.stripVersion(currentVersion)
        for excluded in excludeVersions {
            let cleanEx = RemoteNoticeService.stripVersion(excluded)
            if !cleanEx.isEmpty && !cleanCur.isEmpty && RemoteNoticeService.compareSemver(cleanCur, cleanEx) == 0 {
                return false
            }
        }
        guard hasVersionConstraint else { return true }
        for affected in affectedVersions {
            let cleanAf = RemoteNoticeService.stripVersion(affected)
            if !cleanAf.isEmpty && !cleanCur.isEmpty && RemoteNoticeService.compareSemver(cleanCur, cleanAf) == 0 {
                return true
            }
        }
        if !minSupportedVersion.isEmpty {
            if !cleanCur.isEmpty {
                let cmp = RemoteNoticeService.compareSemver(cleanCur, minSupportedVersion)
                if cmp < 0 { return true }
                if cmp == 0 && minSupportedBuild > 0 && currentBuild > 0 && currentBuild < minSupportedBuild {
                    return true
                }
            }
        } else if minSupportedBuild > 0 && currentBuild > 0 && currentBuild < minSupportedBuild {
            return true
        }

        if !maxAffectedVersion.isEmpty {
            if !cleanCur.isEmpty {
                let cmp = RemoteNoticeService.compareSemver(cleanCur, maxAffectedVersion)
                if cmp < 0 { return true }
                if cmp == 0 {
                    if maxAffectedBuild <= 0 || currentBuild <= 0 || currentBuild <= maxAffectedBuild {
                        return true
                    }
                }
            }
        } else if maxAffectedBuild > 0 && currentBuild > 0 && currentBuild <= maxAffectedBuild {
            return true
        }
        return false
    }
}

public struct RemoteNoticeEvaluation: Equatable, Sendable {
    public let blockingNotice: RemoteNotice?
    public let dismissibleNotice: RemoteNotice?

    public init(blockingNotice: RemoteNotice?, dismissibleNotice: RemoteNotice?) {
        self.blockingNotice = blockingNotice
        self.dismissibleNotice = dismissibleNotice
    }
}

private final class TvRemoteNoticeFetchDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private final class CallState: @unchecked Sendable {
        var finished = false
        var cancelled = false
        var overflowed = false
        var hopCount = 0
        var buffer = Data()
        var response: URLResponse?
        var continuation: CheckedContinuation<(Data, URLResponse), Error>?
    }

    private let lock = NSLock()
    private var states: [Int: CallState] = [:]
    private let maxRedirects = 3
    private let maxBytes = RemoteNoticeService.maxManifestBytes

    func run(task: URLSessionDataTask) async throws -> (Data, URLResponse) {
        let taskId = task.taskIdentifier
        let state = CallState()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { cont in
                lock.lock()
                if state.cancelled || Task.isCancelled {
                    state.finished = true
                    states.removeValue(forKey: taskId)
                    lock.unlock()
                    task.cancel()
                    cont.resume(throwing: CancellationError())
                    return
                }
                state.continuation = cont
                states[taskId] = state
                lock.unlock()
                task.resume()
            }
        } onCancel: {
            lock.lock()
            if state.finished {
                lock.unlock()
                return
            }
            state.cancelled = true
            let cont = state.continuation
            state.continuation = nil
            if cont != nil {
                state.finished = true
                states.removeValue(forKey: taskId)
            }
            lock.unlock()
            task.cancel()
            cont?.resume(throwing: CancellationError())
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        lock.lock()
        let nextCount: Int
        if let state = states[task.taskIdentifier] {
            state.hopCount += 1
            nextCount = state.hopCount
        } else {
            nextCount = maxRedirects + 1
        }
        lock.unlock()

        guard nextCount <= maxRedirects,
              let target = request.url?.absoluteString,
              !RemoteNoticeService.sanitizeActionUrl(target).isEmpty
        else {
            completionHandler(nil)
            return
        }
        var sanitized = request
        sanitized.cachePolicy = .reloadIgnoringLocalCacheData
        completionHandler(sanitized)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let taskId = dataTask.taskIdentifier
        if response.expectedContentLength > Int64(maxBytes) {
            lock.lock()
            states[taskId]?.overflowed = true
            lock.unlock()
            completionHandler(.cancel)
            return
        }
        lock.lock()
        states[taskId]?.response = response
        lock.unlock()
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let taskId = dataTask.taskIdentifier
        var exceeded = false
        lock.lock()
        if let state = states[taskId], !state.overflowed, !state.finished {
            if state.buffer.count + data.count > maxBytes {
                state.overflowed = true
                state.buffer = Data()
                exceeded = true
            } else {
                state.buffer.append(data)
            }
        }
        lock.unlock()
        if exceeded {
            dataTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let taskId = task.taskIdentifier
        lock.lock()
        guard let state = states.removeValue(forKey: taskId) else {
            lock.unlock()
            return
        }
        state.finished = true
        let cont = state.continuation
        state.continuation = nil
        let overflowed = state.overflowed
        let data = state.buffer
        let response = state.response ?? task.response
        lock.unlock()

        guard let cont = cont else { return }
        if overflowed {
            cont.resume(throwing: MarcoError.invalidFormat("远程公告清单超出大小上限"))
        } else if let error = error {
            let nsErr = error as NSError
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
                cont.resume(throwing: CancellationError())
            } else {
                cont.resume(throwing: error)
            }
        } else if let response = response {
            cont.resume(returning: (data, response))
        } else {
            cont.resume(throwing: MarcoError.networkFailure("远程公告响应无效"))
        }
    }
}

public final class RemoteNoticeService: @unchecked Sendable {
    public static let schemaVersion = 1
    public static let maxManifestBytes = 256 * 1024
    public static let maxDismissedIds = 64
    public static let foregroundRecheckInterval: TimeInterval = 300

    public static let primaryManifestUrl = "https://marcotv.wlj9919.top/movie/updates/notice.json"
    public static let fallbackManifestUrl = "https://raw.githubusercontent.com/Pilipala9919/mtv/main/movie/updates/notice.json"
    public static let defaultOfficialUrl = "https://marcotv.wlj9919.top/movie/"

    public static let actionUpdate = "update"
    public static let actionUrl = "url"
    public static let actionNone = "none"

    private let session: URLSession
    private let fetchDelegate: TvRemoteNoticeFetchDelegate?
    private let ownsSession: Bool
    private let manifestUrls: [String]

    public init(
        manifestUrls: [String] = [RemoteNoticeService.primaryManifestUrl, RemoteNoticeService.fallbackManifestUrl],
        session: URLSession? = nil
    ) {
        self.manifestUrls = manifestUrls
        if let session = session {
            self.session = session
            self.fetchDelegate = nil
            self.ownsSession = false
        } else {
            let cfg = URLSessionConfiguration.ephemeral
            cfg.timeoutIntervalForRequest = 8
            cfg.timeoutIntervalForResource = 12
            cfg.httpShouldSetCookies = false
            cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
            let delegate = TvRemoteNoticeFetchDelegate()
            self.fetchDelegate = delegate
            self.session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
            self.ownsSession = true
        }
    }

    deinit {
        if ownsSession {
            session.invalidateAndCancel()
        }
    }

    public static func installedAppVersionAndBuild(bundle: Bundle = .main) -> (version: String, build: Int) {
        let ver = (bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let rawBuild = (bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return (ver, max(0, Int(rawBuild) ?? 0))
    }

    public func fetchAndEvaluate(
        platform: String = "appletv",
        currentVersion: String,
        currentBuild: Int,
        dismissedIds: Set<String> = [],
        now: Date = Date()
    ) async throws -> RemoteNoticeEvaluation {
        var lastError: Error = MarcoError.networkFailure("暂时无法连接服务器检查公告状态")
        for rawUrl in manifestUrls {
            try Task.checkCancellation()
            let cleanUrl = Self.sanitizeActionUrl(rawUrl)
            guard !cleanUrl.isEmpty, let url = URL(string: cleanUrl) else {
                lastError = MarcoError.invalidFormat("远程公告地址无效")
                continue
            }
            var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
            req.httpMethod = "GET"
            req.httpShouldHandleCookies = false
            req.setValue("application/json", forHTTPHeaderField: "Accept")
            req.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
            req.setValue("MarcoMovieTV-RemoteNotice", forHTTPHeaderField: "User-Agent")

            do {
                let (data, response): (Data, URLResponse)
                if let delegate = fetchDelegate {
                    let task = session.dataTask(with: req)
                    (data, response) = try await delegate.run(task: task)
                } else {
                    (data, response) = try await session.data(for: req)
                }
                guard let http = response as? HTTPURLResponse else {
                    lastError = MarcoError.networkFailure("远程公告响应无效")
                    continue
                }
                if let finalUrl = http.url?.absoluteString, Self.sanitizeActionUrl(finalUrl).isEmpty {
                    lastError = MarcoError.invalidFormat("远程公告重定向地址不安全")
                    continue
                }
                guard http.statusCode == 200 else {
                    lastError = MarcoError.networkFailure("远程公告请求失败 (HTTP \(http.statusCode))")
                    continue
                }
                guard data.count <= Self.maxManifestBytes else {
                    lastError = MarcoError.invalidFormat("远程公告清单超出大小上限")
                    continue
                }
                return try Self.evaluateManifest(
                    data: data,
                    platform: platform,
                    currentVersion: currentVersion,
                    currentBuild: currentBuild,
                    dismissedIds: dismissedIds,
                    now: now
                )
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                lastError = error
            }
        }
        throw lastError
    }

    public static func evaluateManifest(
        data: Data,
        platform: String,
        currentVersion: String,
        currentBuild: Int,
        dismissedIds: Set<String> = [],
        now: Date = Date()
    ) throws -> RemoteNoticeEvaluation {
        guard !data.isEmpty, data.count <= maxManifestBytes else {
            throw MarcoError.invalidFormat("远程公告清单为空或超出大小限制")
        }
        guard let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw MarcoError.invalidFormat("远程公告清单不是有效的 JSON 对象")
        }
        guard let schema = parseIntStrict(root["schema"]), schema == schemaVersion else {
            throw MarcoError.invalidFormat("不支持的远程公告协议版本")
        }
        if let rootEnabled = root["enabled"] as? Bool, !rootEnabled {
            return RemoteNoticeEvaluation(blockingNotice: nil, dismissibleNotice: nil)
        }
        guard let rawNotices = root["notices"] else {
            return RemoteNoticeEvaluation(blockingNotice: nil, dismissibleNotice: nil)
        }
        if rawNotices is NSNull {
            return RemoteNoticeEvaluation(blockingNotice: nil, dismissibleNotice: nil)
        }
        guard let arr = rawNotices as? [Any] else {
            throw MarcoError.invalidFormat("远程公告 notices 字段必须为数组")
        }

        var blocking: RemoteNotice?
        var dismissible: RemoteNotice?
        for rawItem in arr {
            guard let item = rawItem as? [String: Any],
                  let notice = parseNotice(item)
            else { continue }
            guard notice.matches(
                platform: platform,
                currentVersion: currentVersion,
                currentBuild: currentBuild,
                now: now
            ) else { continue }
            if notice.blocking {
                if blocking == nil { blocking = notice }
            } else if dismissible == nil && !dismissedIds.contains(notice.id) {
                dismissible = notice
            }
        }
        return RemoteNoticeEvaluation(blockingNotice: blocking, dismissibleNotice: dismissible)
    }

    private struct CachedBlockingEnvelope: Codable {
        let schema: Int
        let cachedVersion: String
        let cachedBuild: Int
        let cachedAtMs: Int64
        let notice: RemoteNotice
    }

    public static func encodeCachedBlocking(
        _ notice: RemoteNotice,
        cachedVersion: String,
        cachedBuild: Int,
        now: Date = Date()
    ) -> Data? {
        guard notice.blocking, notice.cacheOffline else { return nil }
        let env = CachedBlockingEnvelope(
            schema: schemaVersion,
            cachedVersion: cachedVersion.trimmingCharacters(in: .whitespacesAndNewlines),
            cachedBuild: max(0, cachedBuild),
            cachedAtMs: Int64(now.timeIntervalSince1970 * 1000),
            notice: notice
        )
        return try? JSONEncoder().encode(env)
    }

    public static func resolveCachedBlocking(
        data: Data?,
        platform: String,
        currentVersion: String,
        currentBuild: Int,
        now: Date = Date()
    ) -> RemoteNotice? {
        guard let data = data, !data.isEmpty,
              let env = try? JSONDecoder().decode(CachedBlockingEnvelope.self, from: data),
              env.schema == schemaVersion,
              env.notice.blocking,
              env.notice.cacheOffline
        else {
            return nil
        }
        guard env.notice.matches(
            platform: platform,
            currentVersion: currentVersion,
            currentBuild: currentBuild,
            now: now
        ) else {
            return nil
        }
        if !env.notice.hasVersionConstraint {
            if isNewerInstalled(
                previousVersion: env.cachedVersion,
                previousBuild: env.cachedBuild,
                currentVersion: currentVersion,
                currentBuild: currentBuild
            ) {
                return nil
            }
        }
        return env.notice
    }

    public static func decodeDismissedIds(from array: [String]?) -> Set<String> {
        guard let array = array else { return [] }
        return Set(array.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty })
    }

    public static func appendDismissedId(_ id: String, existing: [String]?) -> [String] {
        var ordered = (existing ?? [])
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        let fresh = id.trimmingCharacters(in: .whitespacesAndNewlines)
        if !fresh.isEmpty {
            ordered.removeAll { $0 == fresh }
            ordered.append(fresh)
        }
        if ordered.count > maxDismissedIds {
            ordered.removeFirst(ordered.count - maxDismissedIds)
        }
        return ordered
    }

    public static func normalizePlatform(_ raw: String) -> String {
        let s = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        switch s {
        case "tvos": return "appletv"
        case "lite": return "android-lite"
        case "ohos": return "harmonyos"
        default: return s
        }
    }

    public static func matchesPlatform(_ declaredPlatforms: [String], currentPlatform: String) -> Bool {
        if declaredPlatforms.isEmpty { return true }
        let target = normalizePlatform(currentPlatform)
        var sawNonEmpty = false
        for raw in declaredPlatforms {
            let norm = normalizePlatform(raw)
            if norm.isEmpty { continue }
            sawNonEmpty = true
            if norm == "all" || norm == "*" { return true }
            if !target.isEmpty && norm == target { return true }
        }
        return !sawNonEmpty
    }

    public static func stripVersion(_ raw: String) -> String {
        var clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.hasPrefix("v") || clean.hasPrefix("V") {
            clean.removeFirst()
            clean = clean.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if let idx = clean.firstIndex(where: { $0 == "-" || $0 == "+" || $0 == " " }) {
            clean = String(clean[..<idx])
        }
        return clean
    }

    public static func compareSemver(_ a: String, _ b: String) -> Int {
        let pa = parseSemverParts(a)
        let pb = parseSemverParts(b)
        let len = max(pa.count, pb.count)
        for i in 0..<len {
            let va = i < pa.count ? pa[i] : 0
            let vb = i < pb.count ? pb[i] : 0
            if va < vb { return -1 }
            if va > vb { return 1 }
        }
        return 0
    }

    public static func isNewerInstalled(
        previousVersion: String,
        previousBuild: Int,
        currentVersion: String,
        currentBuild: Int
    ) -> Bool {
        let prev = stripVersion(previousVersion)
        let cur = stripVersion(currentVersion)
        if !prev.isEmpty && !cur.isEmpty {
            let cmp = compareSemver(cur, prev)
            if cmp > 0 { return true }
            if cmp < 0 { return false }
        }
        return previousBuild > 0 && currentBuild > 0 && currentBuild > previousBuild
    }

    public static func normalizeActionType(_ rawType: String, sanitizedUrl: String) -> String {
        let t = rawType.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if t == actionUpdate { return actionUpdate }
        if t == actionUrl { return actionUrl }
        if t == actionNone { return actionNone }
        return sanitizedUrl.isEmpty ? actionNone : actionUrl
    }

    public static func sanitizeActionUrl(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        for scalar in trimmed.unicodeScalars {
            if scalar.value <= 0x20 || scalar.value == 0x7F {
                return ""
            }
        }
        guard let comps = URLComponents(string: trimmed),
              let scheme = comps.scheme?.lowercased(), scheme == "https",
              comps.user == nil, comps.password == nil,
              (comps.port == nil || comps.port == 443),
              var host = comps.host?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              !host.isEmpty
        else {
            return ""
        }
        while host.hasSuffix(".") {
            host.removeLast()
        }
        guard !host.isEmpty, !isPrivateOrLoopbackHost(host) else {
            return ""
        }
        return trimmed
    }

    public static func isPrivateOrLoopbackHost(_ rawHost: String) -> Bool {
        var h = rawHost.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if h.hasPrefix("[") && h.hasSuffix("]") {
            h.removeFirst()
            h.removeLast()
        }
        if h.isEmpty { return true }
        if h == "localhost"
            || h.hasSuffix(".localhost")
            || h.hasSuffix(".local")
            || h.hasSuffix(".internal")
        {
            return true
        }
        if h.contains(":") { return true }
        var addr4 = in_addr()
        if inet_aton(h, &addr4) == 1 {
            let ip = UInt32(bigEndian: addr4.s_addr)
            let b0 = (ip >> 24) & 0xFF
            let b1 = (ip >> 16) & 0xFF
            if b0 == 0 || b0 == 10 || b0 == 127 { return true }
            if b0 == 100 && b1 >= 64 && b1 <= 127 { return true }
            if b0 == 169 && b1 == 254 { return true }
            if b0 == 172 && b1 >= 16 && b1 <= 31 { return true }
            if b0 == 192 && b1 == 168 { return true }
            if b0 >= 224 { return true }
            return false
        }
        return !h.contains(".")
    }

    public static func isExpired(_ rawIso: String, now: Date = Date()) -> Bool {
        let s = rawIso.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !s.isEmpty, let expiry = parseIsoDate(s) else { return false }
        return now > expiry
    }

    private static func parseIsoDate(_ raw: String) -> Date? {
        let f1 = ISO8601DateFormatter()
        f1.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let d = f1.date(from: raw) { return d }
        let f2 = ISO8601DateFormatter()
        f2.formatOptions = [.withInternetDateTime]
        if let d = f2.date(from: raw) { return d }
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.timeZone = TimeZone(secondsFromGMT: 0)
        df.dateFormat = "yyyy-MM-dd"
        return df.date(from: raw)
    }

    private static func parseNotice(_ obj: [String: Any]) -> RemoteNotice? {
        let id = cleanString(obj["id"])
        guard !id.isEmpty else { return nil }
        let title = cleanString(obj["title"])
        let message = cleanString(obj["message"])
        guard !title.isEmpty || !message.isEmpty else { return nil }

        let enabled = (obj["enabled"] as? Bool) ?? true
        let blocking = (obj["blocking"] as? Bool) ?? false
        let kind = cleanString(obj["kind"])
        let platforms = readStringList(obj["platforms"], singleFallback: obj["platform"])
        let minVer = firstNonEmpty(cleanString(obj["minSupportedVersion"]), cleanString(obj["minVersion"]))
        let minBuild = firstPositive(parseIntStrict(obj["minSupportedBuild"]), parseIntStrict(obj["minBuild"]))
        let maxVer = firstNonEmpty(cleanString(obj["maxAffectedVersion"]), cleanString(obj["maxVersion"]))
        let maxBuild = firstPositive(parseIntStrict(obj["maxAffectedBuild"]), parseIntStrict(obj["maxBuild"]))
        let affected = readStringList(obj["affectedVersions"], singleFallback: nil)
        let excluded = readStringList(obj["excludeVersions"], singleFallback: nil)
        let expiresAt = cleanString(obj["expiresAt"])
        let primaryLabel = cleanString(obj["primaryActionLabel"])
        let primaryType = cleanString(obj["primaryActionType"])
        let primaryUrl = cleanString(obj["primaryActionUrl"])
        let secondaryLabel = cleanString(obj["secondaryActionLabel"])
        let secondaryUrl = cleanString(obj["secondaryActionUrl"])
        let dismissLabel = cleanString(obj["dismissLabel"])
        let allowRetry = (obj["allowRetryCheck"] as? Bool) ?? true
        let cacheOffline = (obj["cacheOffline"] as? Bool) ?? true

        return RemoteNotice(
            id: id,
            enabled: enabled,
            blocking: blocking,
            kind: kind,
            platforms: platforms,
            minSupportedVersion: minVer,
            minSupportedBuild: minBuild,
            maxAffectedVersion: maxVer,
            maxAffectedBuild: maxBuild,
            affectedVersions: affected,
            excludeVersions: excluded,
            expiresAt: expiresAt,
            title: title,
            message: message,
            primaryActionLabel: primaryLabel,
            primaryActionType: primaryType,
            primaryActionUrl: primaryUrl,
            secondaryActionLabel: secondaryLabel,
            secondaryActionUrl: secondaryUrl,
            dismissLabel: dismissLabel,
            allowRetryCheck: allowRetry,
            cacheOffline: cacheOffline
        )
    }

    private static func parseSemverParts(_ raw: String) -> [Int] {
        let clean = stripVersion(raw)
        guard !clean.isEmpty else { return [0] }
        return clean.split(separator: ".").map { seg in
            var value = 0
            for ch in seg.trimmingCharacters(in: .whitespaces) {
                guard let d = ch.wholeNumberValue, ch.isASCII else { break }
                if value > (Int.max - d) / 10 { return Int.max }
                value = value * 10 + d
            }
            return value
        }
    }

    private static func cleanString(_ value: Any?) -> String {
        guard let str = value as? String else { return "" }
        return str.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func parseIntStrict(_ value: Any?) -> Int? {
        guard let num = value as? NSNumber else { return nil }
        if CFGetTypeID(num) == CFBooleanGetTypeID() { return nil }
        return num.intValue
    }

    private static func readStringList(_ value: Any?, singleFallback: Any?) -> [String] {
        var out: [String] = []
        if let arr = value as? [Any] {
            for item in arr {
                if let s = item as? String {
                    let clean = s.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !clean.isEmpty { out.append(clean) }
                }
            }
        } else if let s = value as? String {
            let clean = s.trimmingCharacters(in: .whitespacesAndNewlines)
            if !clean.isEmpty { out.append(clean) }
        }
        if out.isEmpty, let fb = singleFallback as? String {
            let clean = fb.trimmingCharacters(in: .whitespacesAndNewlines)
            if !clean.isEmpty { out.append(clean) }
        }
        return out
    }

    private static func firstNonEmpty(_ a: String, _ b: String) -> String {
        a.isEmpty ? b : a
    }

    private static func firstPositive(_ a: Int?, _ b: Int?) -> Int {
        if let a = a, a > 0 { return a }
        if let b = b, b > 0 { return b }
        return 0
    }
}
