// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import 'dart:async';
import 'dart:convert';
import 'dart:io';

class RemoteNotice {
  const RemoteNotice({
    required this.id,
    this.enabled = true,
    this.blocking = false,
    this.kind = '',
    this.platforms = const <String>[],
    this.minSupportedVersion = '',
    this.minSupportedBuild = 0,
    this.maxAffectedVersion = '',
    this.maxAffectedBuild = 0,
    this.affectedVersions = const <String>[],
    this.excludeVersions = const <String>[],
    this.expiresAt = '',
    this.title = '',
    this.message = '',
    this.primaryActionLabel = '',
    this.primaryActionType = RemoteNoticeService.actionNone,
    this.primaryActionUrl = '',
    this.secondaryActionLabel = '',
    this.secondaryActionUrl = '',
    this.dismissLabel = '我知道了',
    this.allowRetryCheck = true,
    this.cacheOffline = true,
  });

  final String id;
  final bool enabled;
  final bool blocking;
  final String kind;
  final List<String> platforms;
  final String minSupportedVersion;
  final int minSupportedBuild;
  final String maxAffectedVersion;
  final int maxAffectedBuild;
  final List<String> affectedVersions;
  final List<String> excludeVersions;
  final String expiresAt;
  final String title;
  final String message;
  final String primaryActionLabel;
  final String primaryActionType;
  final String primaryActionUrl;
  final String secondaryActionLabel;
  final String secondaryActionUrl;
  final String dismissLabel;
  final bool allowRetryCheck;
  final bool cacheOffline;

  bool get hasVersionConstraint =>
      minSupportedVersion.isNotEmpty ||
      minSupportedBuild > 0 ||
      maxAffectedVersion.isNotEmpty ||
      maxAffectedBuild > 0 ||
      affectedVersions.isNotEmpty;

  String get effectiveTitle {
    if (title.isNotEmpty) return title;
    return blocking ? '版本升级提醒' : '系统公告';
  }

  String get effectivePrimaryUrl {
    if (primaryActionUrl.isNotEmpty) return primaryActionUrl;
    if (secondaryActionUrl.isNotEmpty) return secondaryActionUrl;
    return RemoteNoticeService.defaultOfficialUrl;
  }

  bool matches({
    required String platform,
    required String currentVersion,
    required int currentBuild,
    DateTime? now,
  }) {
    if (!enabled || id.isEmpty) return false;
    if (title.isEmpty && message.isEmpty) return false;
    if (!RemoteNoticeService.matchesPlatform(platforms, platform)) return false;
    if (RemoteNoticeService.isExpired(expiresAt, now: now ?? DateTime.now().toUtc())) {
      return false;
    }
    return matchesVersion(currentVersion: currentVersion, currentBuild: currentBuild);
  }

  bool matchesVersion({
    required String currentVersion,
    required int currentBuild,
  }) {
    final cleanCur = RemoteNoticeService.stripVersion(currentVersion);
    for (final excluded in excludeVersions) {
      final cleanEx = RemoteNoticeService.stripVersion(excluded);
      if (cleanEx.isNotEmpty &&
          cleanCur.isNotEmpty &&
          RemoteNoticeService.compareSemver(cleanCur, cleanEx) == 0) {
        return false;
      }
    }
    if (!hasVersionConstraint) return true;
    for (final affected in affectedVersions) {
      final cleanAf = RemoteNoticeService.stripVersion(affected);
      if (cleanAf.isNotEmpty &&
          cleanCur.isNotEmpty &&
          RemoteNoticeService.compareSemver(cleanCur, cleanAf) == 0) {
        return true;
      }
    }
    if (minSupportedVersion.isNotEmpty) {
      if (cleanCur.isNotEmpty) {
        final cmp = RemoteNoticeService.compareSemver(cleanCur, minSupportedVersion);
        if (cmp < 0) return true;
        if (cmp == 0 &&
            minSupportedBuild > 0 &&
            currentBuild > 0 &&
            currentBuild < minSupportedBuild) {
          return true;
        }
      }
    } else if (minSupportedBuild > 0 &&
        currentBuild > 0 &&
        currentBuild < minSupportedBuild) {
      return true;
    }

    if (maxAffectedVersion.isNotEmpty) {
      if (cleanCur.isNotEmpty) {
        final cmp = RemoteNoticeService.compareSemver(cleanCur, maxAffectedVersion);
        if (cmp < 0) return true;
        if (cmp == 0 &&
            (maxAffectedBuild <= 0 ||
                currentBuild <= 0 ||
                currentBuild <= maxAffectedBuild)) {
          return true;
        }
      }
    } else if (maxAffectedBuild > 0 &&
        currentBuild > 0 &&
        currentBuild <= maxAffectedBuild) {
      return true;
    }
    return false;
  }

  Map<String, dynamic> toJson() => <String, dynamic>{
        'id': id,
        'enabled': enabled,
        'blocking': blocking,
        'kind': kind,
        'platforms': platforms,
        'minSupportedVersion': minSupportedVersion,
        'minSupportedBuild': minSupportedBuild,
        'maxAffectedVersion': maxAffectedVersion,
        'maxAffectedBuild': maxAffectedBuild,
        'affectedVersions': affectedVersions,
        'excludeVersions': excludeVersions,
        'expiresAt': expiresAt,
        'title': title,
        'message': message,
        'primaryActionLabel': primaryActionLabel,
        'primaryActionType': primaryActionType,
        'primaryActionUrl': primaryActionUrl,
        'secondaryActionLabel': secondaryActionLabel,
        'secondaryActionUrl': secondaryActionUrl,
        'dismissLabel': dismissLabel,
        'allowRetryCheck': allowRetryCheck,
        'cacheOffline': cacheOffline,
      };

  static RemoteNotice? fromJson(Map<String, dynamic> obj) {
    final id = _cleanString(obj['id']);
    if (id.isEmpty) return null;
    final title = _cleanString(obj['title']);
    final message = _cleanString(obj['message']);
    if (title.isEmpty && message.isEmpty) return null;

    final enabled = obj['enabled'] is bool ? obj['enabled'] as bool : true;
    final blocking = obj['blocking'] is bool ? obj['blocking'] as bool : false;
    final kind = _cleanString(obj['kind']);
    final platforms = _readStringList(obj['platforms'], singleFallback: obj['platform']);
    final minVer = _firstNonEmpty(
      _cleanString(obj['minSupportedVersion']),
      _cleanString(obj['minVersion']),
    );
    final minBuild = _firstPositive(
      _readPositiveInt(obj['minSupportedBuild']),
      _readPositiveInt(obj['minBuild']),
    );
    final maxVer = _firstNonEmpty(
      _cleanString(obj['maxAffectedVersion']),
      _cleanString(obj['maxVersion']),
    );
    final maxBuild = _firstPositive(
      _readPositiveInt(obj['maxAffectedBuild']),
      _readPositiveInt(obj['maxBuild']),
    );
    final affected = _readStringList(obj['affectedVersions']);
    final excluded = _readStringList(obj['excludeVersions']);
    final expiresAt = _cleanString(obj['expiresAt']);
    final primaryLabel = _cleanString(obj['primaryActionLabel']);
    final primaryUrl = RemoteNoticeService.sanitizeActionUrl(_cleanString(obj['primaryActionUrl']));
    final primaryType = RemoteNoticeService.normalizeActionType(
      _cleanString(obj['primaryActionType']),
      primaryUrl,
    );
    final secondaryLabel = _cleanString(obj['secondaryActionLabel']);
    final secondaryUrl =
        RemoteNoticeService.sanitizeActionUrl(_cleanString(obj['secondaryActionUrl']));
    final rawDismiss = _cleanString(obj['dismissLabel']);
    final dismissLabel = rawDismiss.isEmpty ? '我知道了' : rawDismiss;
    final allowRetry = obj['allowRetryCheck'] is bool ? obj['allowRetryCheck'] as bool : true;
    final cacheOffline = obj['cacheOffline'] is bool ? obj['cacheOffline'] as bool : true;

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
      cacheOffline: cacheOffline,
    );
  }

  static String _cleanString(dynamic v) => v is String ? v.trim() : '';

  static int _readPositiveInt(dynamic v) {
    if (v is int && v > 0) return v;
    if (v is num && v.toInt() > 0 && v == v.toInt()) return v.toInt();
    return 0;
  }

  static int _firstPositive(int a, int b) => a > 0 ? a : (b > 0 ? b : 0);

  static String _firstNonEmpty(String a, String b) => a.isNotEmpty ? a : b;

  static List<String> _readStringList(dynamic raw, {dynamic singleFallback}) {
    final out = <String>[];
    if (raw is List) {
      for (final item in raw) {
        if (item is String) {
          final clean = item.trim();
          if (clean.isNotEmpty) out.add(clean);
        }
      }
    } else if (raw is String) {
      final clean = raw.trim();
      if (clean.isNotEmpty) out.add(clean);
    }
    if (out.isEmpty && singleFallback is String) {
      final clean = singleFallback.trim();
      if (clean.isNotEmpty) out.add(clean);
    }
    return List<String>.unmodifiable(out);
  }
}

class RemoteNoticeEvaluation {
  const RemoteNoticeEvaluation({
    required this.blockingNotice,
    required this.dismissibleNotice,
  });

  final RemoteNotice? blockingNotice;
  final RemoteNotice? dismissibleNotice;
}

typedef RemoteNoticeFetcher = Future<String> Function(String url);

class RemoteNoticeService {
  RemoteNoticeService({
    List<String>? manifestUrls,
    RemoteNoticeFetcher? fetcher,
  })  : _manifestUrls = manifestUrls ??
            const <String>[primaryManifestUrl, fallbackManifestUrl],
        _fetcher = fetcher ?? _defaultFetchHttps;

  static const int schemaVersion = 1;
  static const int maxManifestBytes = 256 * 1024;
  static const int maxDismissedIds = 64;
  static const Duration foregroundRecheckInterval = Duration(minutes: 5);

  static const String primaryManifestUrl =
      'https://marcotv.wlj9919.top/movie/updates/notice.json';
  static const String fallbackManifestUrl =
      'https://raw.githubusercontent.com/Pilipala9919/mtv/main/movie/updates/notice.json';
  static const String defaultOfficialUrl = 'https://marcotv.wlj9919.top/movie/';

  static const String actionUpdate = 'update';
  static const String actionUrl = 'url';
  static const String actionNone = 'none';

  final List<String> _manifestUrls;
  final RemoteNoticeFetcher _fetcher;

  Future<RemoteNoticeEvaluation> fetchAndEvaluate({
    required String platform,
    required String currentVersion,
    required int currentBuild,
    Set<String> dismissedIds = const <String>{},
    DateTime? now,
  }) async {
    Object lastError = StateError('暂时无法连接服务器检查公告状态');
    for (final rawUrl in _manifestUrls) {
      final safeUrl = sanitizeActionUrl(rawUrl);
      if (safeUrl.isEmpty) {
        lastError = FormatException('远程公告地址无效');
        continue;
      }
      try {
        final rawJson = await _fetcher(safeUrl);
        return evaluateManifest(
          rawJson: rawJson,
          platform: platform,
          currentVersion: currentVersion,
          currentBuild: currentBuild,
          dismissedIds: dismissedIds,
          now: now,
        );
      } catch (e) {
        lastError = e;
      }
    }
    throw lastError;
  }

  static RemoteNoticeEvaluation evaluateManifest({
    required String rawJson,
    required String platform,
    required String currentVersion,
    required int currentBuild,
    Set<String> dismissedIds = const <String>{},
    DateTime? now,
  }) {
    final trimmed = rawJson.trim();
    if (trimmed.isEmpty || utf8.encode(rawJson).length > maxManifestBytes) {
      throw const FormatException('远程公告清单为空或超出大小限制');
    }
    final dynamic decoded = jsonDecode(trimmed);
    if (decoded is! Map) {
      throw const FormatException('远程公告清单不是 JSON 对象');
    }
    final root = Map<String, dynamic>.from(decoded);
    final schema = root['schema'];
    if (schema is! int || schema != schemaVersion) {
      throw FormatException('不支持的远程公告协议版本: $schema');
    }
    if (root['enabled'] is bool && !(root['enabled'] as bool)) {
      return const RemoteNoticeEvaluation(
        blockingNotice: null,
        dismissibleNotice: null,
      );
    }
    final rawNotices = root['notices'];
    if (rawNotices == null) {
      return const RemoteNoticeEvaluation(
        blockingNotice: null,
        dismissibleNotice: null,
      );
    }
    if (rawNotices is! List) {
      throw const FormatException('远程公告 notices 必须为数组');
    }

    final checkNow = now ?? DateTime.now().toUtc();
    RemoteNotice? blocking;
    RemoteNotice? dismissible;
    for (final entry in rawNotices) {
      if (entry is! Map) continue;
      final notice = RemoteNotice.fromJson(Map<String, dynamic>.from(entry));
      if (notice == null) continue;
      if (!notice.matches(
        platform: platform,
        currentVersion: currentVersion,
        currentBuild: currentBuild,
        now: checkNow,
      )) {
        continue;
      }
      if (notice.blocking) {
        blocking ??= notice;
      } else if (dismissible == null && !dismissedIds.contains(notice.id)) {
        dismissible = notice;
      }
    }
    return RemoteNoticeEvaluation(
      blockingNotice: blocking,
      dismissibleNotice: dismissible,
    );
  }

  static String encodeCachedBlocking({
    required RemoteNotice notice,
    required String cachedVersion,
    required int cachedBuild,
    DateTime? now,
  }) {
    if (!notice.blocking || !notice.cacheOffline) return '';
    return jsonEncode(<String, dynamic>{
      'schema': schemaVersion,
      'cachedVersion': cachedVersion.trim(),
      'cachedBuild': cachedBuild < 0 ? 0 : cachedBuild,
      'cachedAtMs': (now ?? DateTime.now().toUtc()).millisecondsSinceEpoch,
      'notice': notice.toJson(),
    });
  }

  static RemoteNotice? resolveCachedBlocking({
    required String? rawCachedJson,
    required String platform,
    required String currentVersion,
    required int currentBuild,
    DateTime? now,
  }) {
    if (rawCachedJson == null || rawCachedJson.trim().isEmpty) return null;
    try {
      final dynamic decoded = jsonDecode(rawCachedJson);
      if (decoded is! Map) return null;
      final wrap = Map<String, dynamic>.from(decoded);
      if (wrap['schema'] != schemaVersion) return null;
      final rawNotice = wrap['notice'];
      if (rawNotice is! Map) return null;
      final notice = RemoteNotice.fromJson(Map<String, dynamic>.from(rawNotice));
      if (notice == null || !notice.blocking || !notice.cacheOffline) return null;
      if (!notice.matches(
        platform: platform,
        currentVersion: currentVersion,
        currentBuild: currentBuild,
        now: now ?? DateTime.now().toUtc(),
      )) {
        return null;
      }
      if (!notice.hasVersionConstraint) {
        final cachedVer =
            wrap['cachedVersion'] is String ? (wrap['cachedVersion'] as String).trim() : '';
        final cachedBuild = wrap['cachedBuild'] is int ? (wrap['cachedBuild'] as int) : 0;
        if (isNewerInstalled(
          previousVersion: cachedVer,
          previousBuild: cachedBuild,
          currentVersion: currentVersion,
          currentBuild: currentBuild,
        )) {
          return null;
        }
      }
      return notice;
    } catch (_) {
      return null;
    }
  }

  static Set<String> decodeDismissedIds(List<String>? raw) {
    if (raw == null) return <String>{};
    return raw.map((e) => e.trim()).where((e) => e.isNotEmpty).toSet();
  }

  static List<String> appendDismissedId(String id, List<String>? existing) {
    final ordered = <String>[
      for (final item in existing ?? const <String>[])
        if (item.trim().isNotEmpty) item.trim(),
    ];
    final fresh = id.trim();
    if (fresh.isNotEmpty) {
      ordered.remove(fresh);
      ordered.add(fresh);
    }
    if (ordered.length > maxDismissedIds) {
      return ordered.sublist(ordered.length - maxDismissedIds);
    }
    return ordered;
  }

  static String normalizePlatform(String raw) {
    final s = raw.trim().toLowerCase();
    if (s == 'tvos') return 'appletv';
    if (s == 'lite') return 'android-lite';
    if (s == 'ohos') return 'harmonyos';
    return s;
  }

  static bool matchesPlatform(List<String> declaredPlatforms, String currentPlatform) {
    if (declaredPlatforms.isEmpty) return true;
    final target = normalizePlatform(currentPlatform);
    var sawNonEmpty = false;
    for (final raw in declaredPlatforms) {
      final norm = normalizePlatform(raw);
      if (norm.isEmpty) continue;
      sawNonEmpty = true;
      if (norm == 'all' || norm == '*') return true;
      if (target.isNotEmpty && norm == target) return true;
    }
    return !sawNonEmpty;
  }

  static String stripVersion(String raw) {
    var clean = raw.trim();
    if (clean.startsWith('v') || clean.startsWith('V')) {
      clean = clean.substring(1).trim();
    }
    final cut = clean.indexOf(RegExp(r'[-+ ]'));
    if (cut >= 0) clean = clean.substring(0, cut);
    return clean;
  }

  static int compareSemver(String a, String b) {
    final pa = _parseSemverParts(a);
    final pb = _parseSemverParts(b);
    final len = pa.length > pb.length ? pa.length : pb.length;
    for (var i = 0; i < len; i++) {
      final va = i < pa.length ? pa[i] : 0;
      final vb = i < pb.length ? pb[i] : 0;
      if (va < vb) return -1;
      if (va > vb) return 1;
    }
    return 0;
  }

  static bool isNewerInstalled({
    required String previousVersion,
    required int previousBuild,
    required String currentVersion,
    required int currentBuild,
  }) {
    final prev = stripVersion(previousVersion);
    final cur = stripVersion(currentVersion);
    if (prev.isNotEmpty && cur.isNotEmpty) {
      final cmp = compareSemver(cur, prev);
      if (cmp > 0) return true;
      if (cmp < 0) return false;
    }
    return previousBuild > 0 && currentBuild > 0 && currentBuild > previousBuild;
  }

  static String normalizeActionType(String rawType, String sanitizedUrl) {
    final t = rawType.trim().toLowerCase();
    if (t == actionUpdate) return actionUpdate;
    if (t == actionUrl) return actionUrl;
    if (t == actionNone) return actionNone;
    return sanitizedUrl.isEmpty ? actionNone : actionUrl;
  }

  static String sanitizeActionUrl(String raw) {
    final trimmed = raw.trim();
    if (trimmed.isEmpty) return '';
    for (final code in trimmed.codeUnits) {
      if (code <= 0x20 || code == 0x7F) return '';
    }
    final uri = Uri.tryParse(trimmed);
    if (uri == null || uri.scheme.toLowerCase() != 'https') return '';
    if (uri.userInfo.isNotEmpty) return '';
    if (uri.hasPort && uri.port != 443) return '';
    var host = uri.host.trim().toLowerCase();
    while (host.endsWith('.')) {
      host = host.substring(0, host.length - 1);
    }
    if (host.isEmpty || isPrivateOrLoopbackHost(host)) return '';
    return trimmed;
  }

  static bool isPrivateOrLoopbackHost(String rawHost) {
    var h = rawHost.trim().toLowerCase();
    if (h.startsWith('[') && h.endsWith(']')) {
      h = h.substring(1, h.length - 1);
    }
    if (h.isEmpty) return true;
    if (h == 'localhost' ||
        h.endsWith('.localhost') ||
        h.endsWith('.local') ||
        h.endsWith('.internal')) {
      return true;
    }
    if (h.contains(':')) return true;
    final ipv4 = _parseIpv4Numeric(h);
    if (ipv4 != null) {
      final b0 = (ipv4 >> 24) & 0xFF;
      final b1 = (ipv4 >> 16) & 0xFF;
      if (b0 == 0 || b0 == 10 || b0 == 127) return true;
      if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
      if (b0 == 169 && b1 == 254) return true;
      if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
      if (b0 == 192 && b1 == 168) return true;
      if (b0 >= 224) return true;
      return false;
    }
    return !h.contains('.');
  }

  static bool isExpired(String rawIso, {required DateTime now}) {
    final s = rawIso.trim();
    if (s.isEmpty) return false;
    final dateOnly = RegExp(r'^(\d{4})-(\d{2})-(\d{2})$').firstMatch(s);
    if (dateOnly != null) {
      final y = int.parse(dateOnly.group(1)!);
      final m = int.parse(dateOnly.group(2)!);
      final d = int.parse(dateOnly.group(3)!);
      final dt = DateTime.utc(y, m, d);
      if (dt.year != y || dt.month != m || dt.day != d) return false;
      return now.toUtc().isAfter(dt);
    }
    final parsed = DateTime.tryParse(s);
    if (parsed == null) return false;
    return now.toUtc().isAfter(parsed.toUtc());
  }

  static int? _parseIpv4Numeric(String host) {
    final parts = host.split('.');
    if (parts.isEmpty || parts.length > 4) return null;
    final vals = <int>[];
    for (final p in parts) {
      if (p.isEmpty) return null;
      final parsed = _parseIpPart(p);
      if (parsed == null || parsed < 0) return null;
      vals.add(parsed);
    }
    if (vals.length == 1) {
      return vals[0] <= 0xFFFFFFFF ? vals[0] : null;
    }
    if (vals.length == 2) {
      if (vals[0] > 0xFF || vals[1] > 0xFFFFFF) return null;
      return (vals[0] << 24) | vals[1];
    }
    if (vals.length == 3) {
      if (vals[0] > 0xFF || vals[1] > 0xFF || vals[2] > 0xFFFF) return null;
      return (vals[0] << 24) | (vals[1] << 16) | vals[2];
    }
    if (vals[0] > 0xFF || vals[1] > 0xFF || vals[2] > 0xFF || vals[3] > 0xFF) {
      return null;
    }
    return (vals[0] << 24) | (vals[1] << 16) | (vals[2] << 8) | vals[3];
  }

  static int? _parseIpPart(String part) {
    if (part.startsWith('0x') || part.startsWith('0X')) {
      if (part.length <= 2) return null;
      return int.tryParse(part.substring(2), radix: 16);
    }
    if (part.length > 1 && part.startsWith('0')) {
      return int.tryParse(part, radix: 8);
    }
    return int.tryParse(part, radix: 10);
  }

  static List<int> _parseSemverParts(String raw) {
    final clean = stripVersion(raw);
    if (clean.isEmpty) return const <int>[0];
    return clean.split('.').map((seg) {
      final m = RegExp(r'^\d+').firstMatch(seg.trim());
      if (m == null) return 0;
      return int.tryParse(m.group(0)!) ?? 0;
    }).toList(growable: false);
  }

  static Future<String> _defaultFetchHttps(String initialUrl) async {
    final client = HttpClient();
    client.connectionTimeout = const Duration(seconds: 8);
    try {
      var currentUrl = initialUrl;
      for (var hop = 0; hop <= 3; hop++) {
        final safe = sanitizeActionUrl(currentUrl);
        if (safe.isEmpty) {
          throw const FormatException('unsafe remote notice URL');
        }
        final req = await client.getUrl(Uri.parse(safe)).timeout(const Duration(seconds: 8));
        req.followRedirects = false;
        req.headers.set(HttpHeaders.acceptHeader, 'application/json');
        req.headers.set(HttpHeaders.cacheControlHeader, 'no-cache');
        req.headers.set(HttpHeaders.userAgentHeader, 'MarcoMovie-RemoteNotice');
        final resp = await req.close().timeout(const Duration(seconds: 10));
        if (resp.statusCode == 301 ||
            resp.statusCode == 302 ||
            resp.statusCode == 303 ||
            resp.statusCode == 307 ||
            resp.statusCode == 308) {
          await resp.drain<void>();
          final loc = resp.headers.value(HttpHeaders.locationHeader);
          if (loc == null || loc.trim().isEmpty) {
            throw const HttpException('empty redirect');
          }
          currentUrl = Uri.parse(safe).resolve(loc.trim()).toString();
          continue;
        }
        if (resp.statusCode != 200) {
          await resp.drain<void>();
          throw HttpException('HTTP ${resp.statusCode}');
        }
        final bytes = <int>[];
        await for (final chunk in resp.timeout(const Duration(seconds: 10))) {
          bytes.addAll(chunk);
          if (bytes.length > maxManifestBytes) {
            throw const FormatException('manifest exceeds 256 KiB limit');
          }
        }
        return utf8.decode(bytes);
      }
      throw const HttpException('too many redirects');
    } finally {
      client.close(force: true);
    }
  }
}
