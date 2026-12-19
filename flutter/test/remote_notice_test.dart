// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:marco_movie/core/remote_notice.dart';
import 'package:marco_movie/core/storage_service.dart';
import 'package:marco_movie/ui/remote_notice_gate.dart';
import 'package:package_info_plus/package_info_plus.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  final fixedNow = DateTime.utc(2026, 1, 1, 0, 0, 0);

  test('supports Windows and HarmonyOS (ohos alias) blocking and announcements', () {
    const manifest = '''
    {
      "schema": 1,
      "enabled": true,
      "notices": [
        {"id":"ohos-force","blocking":true,"kind":"force_upgrade","platforms":["ohos"],"minSupportedVersion":"0.2.1","title":"鸿蒙升级","message":"请更新"},
        {"id":"win-force","blocking":true,"kind":"force_upgrade","platforms":["windows"],"maxAffectedVersion":"0.7.7","title":"Windows升级","message":"请更新","primaryActionType":"update","primaryActionUrl":"https://marcotv.wlj9919.top/movie/"}
      ]
    }
    ''';

    final oldOhos = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'harmonyos',
      currentVersion: '0.2.0',
      currentBuild: 1000006,
      now: fixedNow,
    );
    expect(oldOhos.blockingNotice?.id, 'ohos-force');

    final newOhos = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'harmonyos',
      currentVersion: '0.2.1',
      currentBuild: 1000007,
      now: fixedNow,
    );
    expect(newOhos.blockingNotice, isNull);

    final oldWin = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'windows',
      currentVersion: '0.7.7',
      currentBuild: 84,
      now: fixedNow,
    );
    expect(oldWin.blockingNotice?.id, 'win-force');

    final newWin = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'windows',
      currentVersion: '0.7.8',
      currentBuild: 85,
      now: fixedNow,
    );
    expect(newWin.blockingNotice, isNull);
  });

  test('universal blocking cache stays locked offline on same version and unlocks on upgrade', () {
    const notice = RemoteNotice(
      id: 'global-lock',
      blocking: true,
      platforms: ['all'],
      title: '维护通知',
      message: '请前往官网查看',
      cacheOffline: true,
    );
    final raw = RemoteNoticeService.encodeCachedBlocking(
      notice: notice,
      cachedVersion: '0.7.7',
      cachedBuild: 84,
      now: fixedNow,
    );
    expect(
      RemoteNoticeService.resolveCachedBlocking(
        rawCachedJson: raw,
        platform: 'windows',
        currentVersion: '0.7.7',
        currentBuild: 84,
        now: fixedNow,
      )?.id,
      'global-lock',
    );
    expect(
      RemoteNoticeService.resolveCachedBlocking(
        rawCachedJson: raw,
        platform: 'windows',
        currentVersion: '0.7.8',
        currentBuild: 85,
        now: fixedNow,
      ),
      isNull,
    );
  });

  test('rejects invalid schema, expired notices, and unsafe URLs', () {
    expect(
      () => RemoteNoticeService.evaluateManifest(
        rawJson: '{"schema":99,"notices":[]}',
        platform: 'windows',
        currentVersion: '0.7.7',
        currentBuild: 84,
        now: fixedNow,
      ),
      throwsFormatException,
    );

    final expEval = RemoteNoticeService.evaluateManifest(
      rawJson:
          '{"schema":1,"enabled":true,"notices":[{"id":"e1","blocking":true,"expiresAt":"2025-12-31T23:59:59Z","title":"old","message":"old"}]}',
      platform: 'windows',
      currentVersion: '0.7.7',
      currentBuild: 84,
      now: fixedNow,
    );
    expect(expEval.blockingNotice, isNull);

    final loopback = ['127', '0', '0', '1'].join('.');
    expect(RemoteNoticeService.sanitizeActionUrl('https://$loopback/a'), '');
    expect(RemoteNoticeService.sanitizeActionUrl('http://marcotv.wlj9919.top/movie/'), '');
    expect(
      RemoteNoticeService.sanitizeActionUrl('https://marcotv.wlj9919.top/movie/'),
      'https://marcotv.wlj9919.top/movie/',
    );
  });

  test('date-only expiresAt is evaluated at midnight UTC without calendar rollover', () {
    const manifest =
        '{"schema":1,"enabled":true,"notices":[{"id":"d1","blocking":true,"platforms":["windows"],"expiresAt":"2026-01-01","title":"t","message":"m"}]}';
    final atMidnight = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'windows',
      currentVersion: '0.7.7',
      currentBuild: 84,
      now: DateTime.utc(2026, 1, 1, 0, 0, 0),
    );
    expect(atMidnight.blockingNotice?.id, 'd1');

    final afterMidnight = RemoteNoticeService.evaluateManifest(
      rawJson: manifest,
      platform: 'windows',
      currentVersion: '0.7.7',
      currentBuild: 84,
      now: DateTime.utc(2026, 1, 1, 0, 0, 1),
    );
    expect(afterMidnight.blockingNotice, isNull);

    // Impossible date must not roll over into March
    expect(
      RemoteNoticeService.isExpired(
        '2026-02-31',
        now: DateTime.utc(2026, 4, 1),
      ),
      isFalse,
    );
  });

  testWidgets(
    'RemoteNoticeGate inside MaterialApp.builder provides Overlay for SelectableText and intercepts Back via controller',
    (WidgetTester tester) async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      PackageInfo.setMockInitialValues(
        appName: 'Marco Movie',
        packageName: 'com.pilipala.marcomovie',
        version: '0.7.7',
        buildNumber: '84',
        buildSignature: '',
      );
      final prefs = await SharedPreferences.getInstance();
      final tmpDir = Directory.systemTemp.createTempSync('remote_notice_gate_');
      addTearDown(() {
        if (tmpDir.existsSync()) tmpDir.deleteSync(recursive: true);
      });
      final storage = StorageService(prefs, dataDirectory: tmpDir);
      final navKey = GlobalKey<NavigatorState>();
      final controller = RemoteNoticeGateController();
      final service = RemoteNoticeService(
        manifestUrls: const ['https://example.invalid/notice.json'],
        fetcher: (_) async =>
            '{"schema":1,"enabled":true,"notices":[{"id":"blk-1","blocking":true,"platforms":["all"],"title":"强制升级","message":"请前往官网下载最新版本。","primaryActionType":"none"}]}',
      );

      await tester.pumpWidget(
        MaterialApp(
          navigatorKey: navKey,
          builder: (context, child) => RemoteNoticeGate(
            storage: storage,
            navigatorKey: navKey,
            controller: controller,
            service: service,
            child: child ?? const SizedBox.shrink(),
          ),
          home: const Scaffold(body: Text('HOME_ROOT')),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('强制升级'), findsOneWidget);
      expect(find.byType(SelectableText), findsOneWidget);

      // Tapping and long-pressing SelectableText above Navigator must not throw No Overlay widget found.
      await tester.tap(find.byType(SelectableText));
      await tester.pump();
      await tester.longPress(find.byType(SelectableText));
      await tester.pump();
      expect(tester.takeException(), isNull);

      // Outer back controller consumes Back while blocking notice is active.
      expect(await controller.handlePopRoute(), isTrue);
      expect(find.text('强制升级'), findsOneWidget);
    },
  );

  testWidgets(
    'RemoteNoticeGateController dismisses announcement on Back before Navigator pops underlying route',
    (WidgetTester tester) async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      PackageInfo.setMockInitialValues(
        appName: 'Marco Movie',
        packageName: 'com.pilipala.marcomovie',
        version: '0.7.8',
        buildNumber: '85',
        buildSignature: '',
      );
      final prefs = await SharedPreferences.getInstance();
      final tmpDir = Directory.systemTemp.createTempSync('remote_notice_ann_');
      addTearDown(() {
        if (tmpDir.existsSync()) tmpDir.deleteSync(recursive: true);
      });
      final storage = StorageService(prefs, dataDirectory: tmpDir);
      final navKey = GlobalKey<NavigatorState>();
      final controller = RemoteNoticeGateController();
      final service = RemoteNoticeService(
        manifestUrls: const ['https://example.invalid/notice.json'],
        fetcher: (_) async =>
            '{"schema":1,"enabled":true,"notices":[{"id":"ann-back-1","blocking":false,"platforms":["all"],"title":"系统公告","message":"新版本已发布"}]}',
      );

      await tester.pumpWidget(
        MaterialApp(
          navigatorKey: navKey,
          builder: (context, child) => RemoteNoticeGate(
            storage: storage,
            navigatorKey: navKey,
            controller: controller,
            service: service,
            child: child ?? const SizedBox.shrink(),
          ),
          home: const Scaffold(body: Text('HOME_ROOT')),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('系统公告'), findsOneWidget);

      // Push a detail route underneath, then simulate outer Back observer firing first.
      navKey.currentState!.push(
        MaterialPageRoute<void>(
          builder: (_) => const Scaffold(body: Text('DETAIL_ROUTE')),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('DETAIL_ROUTE'), findsOneWidget);

      expect(await controller.handlePopRoute(), isTrue);
      await tester.pumpAndSettle();
      expect(find.text('系统公告'), findsNothing);
      // Underlying detail route remains mounted (was NOT popped behind the announcement).
      expect(find.text('DETAIL_ROUTE'), findsOneWidget);
      // Subsequent Back is not consumed by RemoteNoticeGateController.
      expect(await controller.handlePopRoute(), isFalse);
    },
  );
}
