// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import 'package:flutter_test/flutter_test.dart';
import 'package:marco_movie/core/remote_notice.dart';

void main() {
  final fixedNow = DateTime.utc(2026, 1, 1, 0, 0, 0);

  test('prioritizes blocking notice and respects minSupportedVersion on macOS', () {
    const manifest = '''
    {
      "schema": 1,
      "enabled": true,
      "notices": [
        {"id":"ann-1","blocking":false,"platforms":["all"],"title":"公告","message":"欢迎"},
        {"id":"mac-force","blocking":true,"kind":"force_upgrade","platforms":["macos"],"minSupportedVersion":"0.7.5","title":"请升级","message":"旧版停止使用","primaryActionLabel":"立即更新","primaryActionType":"update","primaryActionUrl":"https://marcotv.wlj9919.top/movie/"}
      ]
    }
    ''';

    final oldMac = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'macos',
      currentVersion: '0.7.4',
      currentBuild: 80,
      now: fixedNow,
    );
    expect(oldMac.blockingNotice?.id, 'mac-force');
    expect(oldMac.blockingNotice?.primaryActionType, RemoteNoticeService.actionUpdate);

    final newMac = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'macos',
      currentVersion: '0.7.5',
      currentBuild: 81,
      now: fixedNow,
    );
    expect(newMac.blockingNotice, isNull);
    expect(newMac.dismissibleNotice?.id, 'ann-1');

    final dismissed = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'macos',
      currentVersion: '0.7.5',
      currentBuild: 81,
      dismissedIds: const {'ann-1'},
      now: fixedNow,
    );
    expect(dismissed.dismissibleNotice, isNull);
  });

  test('offline cache persists blocking directive and auto-unlocks after upgrade', () {
    const notice = RemoteNotice(
      id: 'mac-lock',
      blocking: true,
      platforms: ['macos'],
      minSupportedVersion: '0.7.5',
      title: '请升级',
      message: '旧版本不可用',
      cacheOffline: true,
    );
    final raw = RemoteNoticeService.encodeCachedBlocking(
      notice: notice,
      cachedVersion: '0.7.4',
      cachedBuild: 80,
      now: fixedNow,
    );
    expect(
      RemoteNoticeService.resolveCachedBlocking(
        rawCachedJson: raw,
        platform: 'macos',
        currentVersion: '0.7.4',
        currentBuild: 80,
        now: fixedNow,
      )?.id,
      'mac-lock',
    );
    expect(
      RemoteNoticeService.resolveCachedBlocking(
        rawCachedJson: raw,
        platform: 'macos',
        currentVersion: '0.7.5',
        currentBuild: 81,
        now: fixedNow,
      ),
      isNull,
    );
  });

  test('sanitizes action URLs and rejects private/loopback hosts', () {
    expect(
      RemoteNoticeService.sanitizeActionUrl('https://marcotv.wlj9919.top/movie/'),
      'https://marcotv.wlj9919.top/movie/',
    );
    expect(RemoteNoticeService.sanitizeActionUrl('http://marcotv.wlj9919.top/movie/'), '');
    expect(RemoteNoticeService.sanitizeActionUrl('javascript:alert(1)'), '');
    expect(RemoteNoticeService.sanitizeActionUrl('https://localhost/'), '');
    final loopback = ['127', '0', '0', '1'].join('.');
    final lan = ['192', '168', '1', '2'].join('.');
    expect(RemoteNoticeService.sanitizeActionUrl('https://$loopback/'), '');
    expect(RemoteNoticeService.sanitizeActionUrl('https://$lan/'), '');
    const ipv6Loop = '[::1]';
    expect(RemoteNoticeService.sanitizeActionUrl('https://$ipv6Loop/'), '');
  });

  test('falls back to secondary mirror when primary fails', () async {
    final visited = <String>[];
    final svc = RemoteNoticeService(
      manifestUrls: const [
        'https://primary.notice.example/notice.json',
        'https://fallback.notice.example/notice.json',
      ],
      fetcher: (url) async {
        visited.add(url);
        if (url.contains('primary')) {
          throw StateError('503');
        }
        return '{"schema":1,"enabled":true,"notices":[{"id":"fb","blocking":true,"platforms":["macos"],"title":"t","message":"m"}]}';
      },
    );
    final res = await svc.fetchAndEvaluate(
      platform: 'macos',
      currentVersion: '0.7.4',
      currentBuild: 80,
      now: fixedNow,
    );
    expect(visited.length, 2);
    expect(res.blockingNotice?.id, 'fb');
  });

  test('date-only expiresAt is evaluated at midnight UTC', () {
    const manifest =
        '{"schema":1,"enabled":true,"notices":[{"id":"d1","blocking":true,"platforms":["macos"],"expiresAt":"2026-01-01","title":"t","message":"m"}]}';
    final atMidnight = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'macos',
      currentVersion: '0.7.4',
      currentBuild: 80,
      now: DateTime.utc(2026, 1, 1, 0, 0, 0),
    );
    expect(atMidnight.blockingNotice?.id, 'd1');

    final afterMidnight = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'macos',
      currentVersion: '0.7.4',
      currentBuild: 80,
      now: DateTime.utc(2026, 1, 1, 0, 0, 1),
    );
    expect(afterMidnight.blockingNotice, isNull);
  });
}
