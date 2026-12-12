// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:marco_movie/core/emby_library.dart';
import 'package:marco_movie/core/ohos_runtime.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  setUp(() {
    SharedPreferences.setMockInitialValues({});
    OhosRuntime.debugIsOhosOverride = true;
  });
  tearDown(OhosRuntime.resetForTesting);

  test(
    'HarmonyOS Emby login through a fixed-length proxy, including a 307 replay',
    () async {
      final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      addTearDown(() => server.close(force: true));
      final paths = <String>[];
      server.listen((request) async {
        paths.add(request.uri.path);
        final out = request.response;
        if (request.method == 'POST') {
          final bytes = await request.fold<List<int>>(
            [],
            (all, bytes) => all..addAll(bytes),
          );
          if (request.contentLength != bytes.length ||
              request.headers.chunkedTransferEncoding) {
            out.statusCode = 400;
          } else {
            expect(jsonDecode(utf8.decode(bytes)), {
              'Username': '影迷',
              'Pw': '演示🧪',
            });
            expect(request.headers.value('X-Emby-Authorization'), isNotEmpty);
            if (paths.length == 1) {
              out.statusCode = 307;
              out.headers.set(
                HttpHeaders.locationHeader,
                '/proxy/emby/Users/AuthenticateByName',
              );
            } else {
              out.write('{"User":{"Id":"u1"},"AccessToken":"fixture-token"}');
            }
          }
        } else {
          expect(request.headers.value('X-Emby-Token'), 'fixture-token');
          out.write('{"Items":[]}');
        }
        await out.close();
      });
      final account = await EmbyLibrary.login(
        'http://127.0.0.1:${server.port}/proxy',
        '影迷',
        '演示🧪',
        group: '',
        isPrivate: true,
        label: 'fixture',
      );
      expect(paths, [
        '/proxy/emby/Users/AuthenticateByName',
        '/proxy/emby/Users/AuthenticateByName',
        '/proxy/emby/Users/u1/Views',
      ]);
      expect(account.rawContent, isNot(contains('fixture-token')));
      expect(account.rawContent, isNot(contains('演示🧪')));
    },
  );

  test('HarmonyOS Emby does not retry credentials on arbitrary 400', () async {
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(() => server.close(force: true));
    var posts = 0;
    server.listen((request) async {
      posts++;
      await request.drain<void>();
      request.response.statusCode = 400;
      await request.response.close();
    });
    await expectLater(
      EmbyLibrary.login(
        'http://127.0.0.1:${server.port}',
        'demo',
        'demo',
        group: '',
        isPrivate: true,
      ),
      throwsA(
        isA<HttpException>().having(
          (e) => e.message,
          'message',
          contains('400'),
        ),
      ),
    );
    expect(posts, 1);
    final prefs = await SharedPreferences.getInstance();
    expect(
      prefs.getKeys().where((key) => key.startsWith('emby.account.')),
      isEmpty,
    );
  });

  test('HarmonyOS Emby never replays login to another HTTP port', () async {
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(() => server.close(force: true));
    final other = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(() => other.close(force: true));
    var forwarded = 0;
    other.listen((request) async {
      forwarded++;
      await request.drain<void>();
      await request.response.close();
    });
    server.listen((request) async {
      await request.drain<void>();
      request.response.statusCode = 307;
      request.response.headers.set(
        HttpHeaders.locationHeader,
        'http://127.0.0.1:${other.port}/emby/Users/AuthenticateByName',
      );
      await request.response.close();
    });
    await expectLater(
      EmbyLibrary.login(
        'http://127.0.0.1:${server.port}',
        'demo',
        'demo',
        group: '',
        isPrivate: true,
      ),
      throwsStateError,
    );
    expect(forwarded, 0);
  });
}
