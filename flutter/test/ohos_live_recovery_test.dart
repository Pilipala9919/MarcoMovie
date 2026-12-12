// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:marco_movie/core/models.dart';
import 'package:marco_movie/core/ohos_runtime.dart';
import 'package:marco_movie/core/storage_service.dart';
import 'package:marco_movie/core/video_kernel.dart';
import 'package:marco_movie/ui/player_screen.dart';
import 'package:media_kit/media_kit.dart';
import 'package:shared_preferences/shared_preferences.dart';

const _av = MethodChannel('com.pilipala.marcomovie/ohos_avplayer');

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  late OhosPlatformPlayer native;
  late List<Map> opens;
  Completer<bool>? slowPause;

  setUp(() {
    SharedPreferences.setMockInitialValues({});
    OhosRuntime.debugIsOhosOverride = true;
    OhosRuntime.debugDeviceTypeOverride = 'tv';
    native = OhosPlatformPlayer();
    opens = [];
    messenger.setMockMethodCallHandler(_av, (call) async {
      if (call.method == 'create') return {'playerId': 91, 'textureId': 901};
      if (call.method == 'getTracks') return [];
      if (call.method == 'open') opens.add(call.arguments as Map);
      if (call.method == 'pause' && slowPause != null) return slowPause!.future;
      return true;
    });
  });
  tearDown(() async {
    await native.dispose();
    messenger.setMockMethodCallHandler(_av, null);
    OhosRuntime.resetForTesting();
    slowPause = null;
  });

  void send(String type, Map<String, Object> fields, {int? from}) {
    native.handleNativeEvent({
      'type': type,
      'mediaGeneration': from ?? native.mediaGeneration,
      ...fields,
    });
  }

  test(
    'Reopening the same URL isolates events and delayed pause acknowledgements',
    () async {
      final media = Media('https://localhost/live.m3u8');
      final errors = <String>[];
      final sub = native.stream.error.listen(errors.add);
      await native.open(media);
      final old = native.mediaGeneration;
      send('position', {'positionMs': 11000, 'bufferedMs': 18000});
      slowPause = Completer<bool>();
      final pause = native.pause();
      await Future<void>.delayed(Duration.zero);
      await native.open(media);
      send('state', {'playing': true, 'buffering': false});
      send('state', {
        'playing': false,
        'buffering': true,
        'completed': true,
      }, from: old);
      send('position', {'positionMs': 12000, 'bufferedMs': 19000}, from: old);
      send('bufferingPercent', {'percent': 99}, from: old);
      send('error', {'message': 'stale failure'}, from: old);
      slowPause!.complete(true);
      await pause;
      await Future<void>.delayed(Duration.zero);
      expect(native.state.position, Duration.zero);
      expect(native.state.buffer, Duration.zero);
      expect(native.state.playing, isTrue);
      expect(native.state.buffering, isFalse);
      expect(native.state.completed, isFalse);
      expect(native.bufferingPercent, 0);
      expect(errors, isEmpty);
      await sub.cancel();
    },
  );

  Future<void> enter(WidgetTester tester, {bool single = false}) async {
    final storage = await StorageService.init();
    final channel = LiveChannel(
      name: '本地测试',
      group: '测试',
      urls: [
        'http://127.0.0.1:18080/a.m3u8',
        if (!single) 'http://127.0.0.1:18080/b.m3u8',
      ],
    );
    await tester.pumpWidget(
      MaterialApp(
        home: PlayerScreen(
          site: const CmsSite(key: 'live', name: '直播', type: 0, api: ''),
          video: CmsVideo(
            id: channel.name,
            title: channel.name,
            lines: [CmsLine(name: channel.group, episodes: channel.episodes)],
          ),
          initialLineIndex: 0,
          initialEpisodeIndex: 0,
          storage: storage,
          isLive: true,
          initialLiveChannel: channel,
          liveGroups: [
            LiveGroup(name: '测试', channels: [channel]),
          ],
          debugPlayer: Player(platformPlayer: native),
          debugVideoSurface: const SizedBox.expand(),
        ),
      ),
    );
    await tester.pump(const Duration(milliseconds: 250));
    expect(opens.single['url'], endsWith('/a.m3u8'));
  }

  Future<void> render(WidgetTester tester) async {
    send('state', {'playing': true, 'buffering': false});
    send('firstFrame', {'width': 1920, 'height': 1080});
    await tester.pump();
    await tester.pump(const Duration(seconds: 5));
  }

  Future<void> buffer(WidgetTester tester, int seconds) async {
    send('state', {'playing': true, 'buffering': true});
    await tester.pump();
    await tester.pump(Duration(seconds: seconds));
    await tester.pump(const Duration(milliseconds: 250));
  }

  testWidgets(
    'Sustained rebuffer after first frame advances only within the same channel',
    (tester) async {
      await enter(tester);
      await render(tester);
      final old = native.mediaGeneration;
      await buffer(tester, 8);
      send('position', {'positionMs': 1000});
      await tester.pump();
      await buffer(tester, 8);
      expect(opens, hasLength(1), reason: 'progress postpones the deadline');
      await buffer(tester, 5);
      expect(
        opens,
        hasLength(2),
        reason: 'duplicate buffering events do not postpone it',
      );
      expect(opens.last['url'], endsWith('/b.m3u8'));
      send('error', {'message': 'late failure'}, from: old);
      await render(tester);
      await buffer(tester, 13);
      expect(opens, hasLength(2), reason: 'do not loop between failed routes');
      expect(find.text('重试播放'), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(milliseconds: 500));
    },
  );

  testWidgets(
    'Transient rebuffer, stationary live clock and user pause do not change routes',
    (tester) async {
      await enter(tester);
      await render(tester);
      await buffer(tester, 3);
      send('state', {'playing': true, 'buffering': false});
      await tester.pump();
      await tester.pump(const Duration(seconds: 20));
      await buffer(tester, 4);
      await tester.sendKeyEvent(LogicalKeyboardKey.space);
      await tester.pump();
      await tester.pump(const Duration(seconds: 20));
      expect(opens, hasLength(1));
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(milliseconds: 500));
    },
  );

  testWidgets(
    'One-line live interruption retries once and then waits for the viewer',
    (tester) async {
      await enter(tester, single: true);
      await render(tester);
      await buffer(tester, 13);
      expect(opens, hasLength(2));
      expect(opens.last['url'], opens.first['url']);
      await render(tester);
      send('error', {'message': 'terminal AVPlayer error'});
      await tester.pump();
      await tester.pump(const Duration(seconds: 15));
      expect(opens, hasLength(2));
      expect(find.text('重试播放'), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(milliseconds: 500));
    },
  );
}
