// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:package_info_plus/package_info_plus.dart';
import 'package:qr/qr.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../core/app_update.dart';
import '../core/ohos_runtime.dart';
import '../core/remote_notice.dart';
import '../core/storage_service.dart';
import 'apple_theme.dart';
import 'official_channel_notice.dart';
import 'windows_update_sheet.dart';

/// Coordinates system-back interception from an outer [WidgetsBindingObserver]
/// registered before [MaterialApp] so back presses reach an active remote notice
/// or update overlay before [Navigator.maybePop] pops an underlying route.
class RemoteNoticeGateController {
  Future<bool> Function()? _onPopRoute;

  Future<bool> handlePopRoute() async {
    final handler = _onPopRoute;
    if (handler == null) return false;
    return handler();
  }
}

/// Root-level gate for Windows and HarmonyOS (Phone, Tablet, 2-in-1, Smart Screen TV)
/// that enforces cached and online blocking notices (`blocking: true`) and renders
/// one-time dismissible announcements (`blocking: false`).
class RemoteNoticeGate extends StatefulWidget {
  const RemoteNoticeGate({
    super.key,
    required this.storage,
    required this.child,
    this.navigatorKey,
    this.controller,
    this.service,
  });

  final StorageService storage;
  final Widget child;
  final GlobalKey<NavigatorState>? navigatorKey;
  final RemoteNoticeGateController? controller;
  final RemoteNoticeService? service;

  @override
  State<RemoteNoticeGate> createState() => _RemoteNoticeGateState();
}

class _RemoteNoticeGateState extends State<RemoteNoticeGate>
    with WidgetsBindingObserver {
  static const String _keyCachedBlocking =
      'marco_flutter_remote_notice_cached_blocking_v1';
  static const String _keyDismissedIds =
      'marco_flutter_remote_notice_dismissed_ids_v1';

  late final RemoteNoticeService _service;
  final FocusNode _modalFocusNode = FocusNode(debugLabel: 'RemoteNoticeGate');
  final FocusNode _updateOverlayFocusNode = FocusNode(
    debugLabel: 'RemoteNoticeWindowsUpdate',
  );
  final ValueNotifier<int> _overlayRevision = ValueNotifier<int>(0);

  RemoteNotice? _blockingNotice;
  RemoteNotice? _dismissibleNotice;
  String _inlineStatus = '';
  bool _inlineStatusIsError = false;
  bool _checking = false;
  bool _showingUpdateSheet = false;
  DateTime? _lastSuccessfulFetch;
  bool _initialFetchStarted = false;

  String _installedVersion = '';
  int _installedBuild = 0;

  String get _platformId => OhosRuntime.isOhos ? 'harmonyos' : 'windows';

  void _updateState(VoidCallback fn) {
    if (!mounted) {
      fn();
      return;
    }
    setState(fn);
    _overlayRevision.value++;
  }

  @override
  void initState() {
    super.initState();
    _service = widget.service ?? RemoteNoticeService();
    widget.controller?._onPopRoute = _handleBackPopRoute;
    WidgetsBinding.instance.addObserver(this);
    unawaited(_bootstrap());
  }

  @override
  void didUpdateWidget(covariant RemoteNoticeGate oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.controller != widget.controller) {
      if (oldWidget.controller?._onPopRoute == _handleBackPopRoute) {
        oldWidget.controller?._onPopRoute = null;
      }
      widget.controller?._onPopRoute = _handleBackPopRoute;
    }
  }

  @override
  void dispose() {
    if (widget.controller?._onPopRoute == _handleBackPopRoute) {
      widget.controller?._onPopRoute = null;
    }
    WidgetsBinding.instance.removeObserver(this);
    _modalFocusNode.dispose();
    _updateOverlayFocusNode.dispose();
    _overlayRevision.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      unawaited(_onForegroundResume());
    }
  }

  Future<bool> _handleBackPopRoute() async {
    if (_showingUpdateSheet) {
      _updateState(() => _showingUpdateSheet = false);
      return true;
    }
    if (_blockingNotice != null) {
      return true;
    }
    if (_dismissibleNotice != null) {
      unawaited(_dismissAnnouncement());
      return true;
    }
    return false;
  }

  @override
  Future<bool> didPopRoute() async {
    if (widget.controller != null) {
      // Handled first by the outer observer registered before MaterialApp.
      return false;
    }
    return _handleBackPopRoute();
  }

  void _popUnderlyingRoutesForBlock() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _blockingNotice == null) return;
      try {
        widget.navigatorKey?.currentState?.popUntil((route) => route.isFirst);
      } catch (_) {
        // Ignore navigator state errors during startup or teardown.
      }
    });
  }

  Future<void> _resolveInstalledVersion() async {
    if (_installedVersion.isNotEmpty) return;
    if (OhosRuntime.isOhos) {
      try {
        final info = await OhosRuntime.getPackageInfo();
        if (info != null) {
          final ver = info.version.trim();
          final code = int.tryParse(info.buildNumber.trim()) ?? 0;
          if (ver.isNotEmpty) {
            _installedVersion = ver;
            _installedBuild = code < 0 ? 0 : code;
            return;
          }
        }
      } catch (_) {
        // fall through to PackageInfo
      }
    }
    try {
      final info = await PackageInfo.fromPlatform();
      _installedVersion = info.version.trim();
      _installedBuild = int.tryParse(info.buildNumber.trim()) ?? 0;
    } catch (_) {
      // keep empty fallback
    }
  }

  Future<void> _bootstrap() async {
    await _resolveInstalledVersion();
    await _restoreCachedBlocking();
    _initialFetchStarted = true;
    await _refresh(manualRetry: false);
  }

  Future<void> _onForegroundResume() async {
    await _resolveInstalledVersion();
    await _restoreCachedBlocking();
    final shouldFetch = !_initialFetchStarted ||
        _lastSuccessfulFetch == null ||
        DateTime.now().difference(_lastSuccessfulFetch!) >=
            RemoteNoticeService.foregroundRecheckInterval;
    if (shouldFetch) {
      _initialFetchStarted = true;
      await _refresh(manualRetry: false);
    }
  }

  Future<void> _restoreCachedBlocking() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      final raw = prefs.getString(_keyCachedBlocking);
      if (raw == null || raw.trim().isEmpty) return;
      final resolved = RemoteNoticeService.resolveCachedBlocking(
        rawCachedJson: raw,
        platform: _platformId,
        currentVersion: _installedVersion,
        currentBuild: _installedBuild,
      );
      if (resolved == null) {
        await prefs.remove(_keyCachedBlocking);
        if (mounted &&
            _blockingNotice != null &&
            _blockingNotice!.cacheOffline) {
          _updateState(() {
            _blockingNotice = null;
            _showingUpdateSheet = false;
            _inlineStatus = '';
          });
        }
      } else if (mounted) {
        _updateState(() {
          _blockingNotice = resolved;
          _dismissibleNotice = null;
        });
        _popUnderlyingRoutesForBlock();
      }
    } catch (_) {
      // ignore storage read error
    }
  }

  Future<void> _refresh({required bool manualRetry}) async {
    if (_checking) return;
    if (mounted && manualRetry) {
      _updateState(() {
        _checking = true;
        _inlineStatus = '正在连接服务器重新检查状态…';
        _inlineStatusIsError = false;
      });
    } else {
      _checking = true;
    }

    try {
      final prefs = await SharedPreferences.getInstance();
      final dismissed = RemoteNoticeService.decodeDismissedIds(
        prefs.getStringList(_keyDismissedIds),
      );
      final eval = await _service.fetchAndEvaluate(
        platform: _platformId,
        currentVersion: _installedVersion,
        currentBuild: _installedBuild,
        dismissedIds: dismissed,
      );
      _lastSuccessfulFetch = DateTime.now();

      if (eval.blockingNotice != null) {
        final blocking = eval.blockingNotice!;
        if (blocking.cacheOffline) {
          final encoded = RemoteNoticeService.encodeCachedBlocking(
            notice: blocking,
            cachedVersion: _installedVersion,
            cachedBuild: _installedBuild,
          );
          await prefs.setString(_keyCachedBlocking, encoded);
        } else {
          await prefs.remove(_keyCachedBlocking);
        }
        if (mounted) {
          _updateState(() {
            _blockingNotice = blocking;
            _dismissibleNotice = null;
            _inlineStatus = manualRetry ? '当前版本仍受限，请按提示更新后再试。' : '';
            _inlineStatusIsError = manualRetry;
          });
          _popUnderlyingRoutesForBlock();
        }
      } else {
        await prefs.remove(_keyCachedBlocking);
        if (mounted) {
          _updateState(() {
            _blockingNotice = null;
            _showingUpdateSheet = false;
            _inlineStatus = '';
            _inlineStatusIsError = false;
            if (eval.dismissibleNotice != null) {
              _dismissibleNotice = eval.dismissibleNotice;
            }
          });
        }
      }
    } catch (_) {
      if (mounted && manualRetry) {
        _updateState(() {
          _inlineStatus = '暂时无法连接服务器，请检查网络后重试。';
          _inlineStatusIsError = true;
        });
      }
    } finally {
      if (mounted) {
        _updateState(() => _checking = false);
      } else {
        _checking = false;
      }
    }
  }

  Future<void> _dismissAnnouncement() async {
    final current = _dismissibleNotice;
    if (current == null || current.blocking) return;
    try {
      final prefs = await SharedPreferences.getInstance();
      final updated = RemoteNoticeService.appendDismissedId(
        current.id,
        prefs.getStringList(_keyDismissedIds),
      );
      await prefs.setStringList(_keyDismissedIds, updated);
    } catch (_) {
      // ignore
    }
    if (mounted) {
      _updateState(() {
        _dismissibleNotice = null;
        _inlineStatus = '';
      });
    }
  }

  Future<void> _handlePrimaryAction(RemoteNotice notice) async {
    if (!notice.blocking) {
      await _dismissAnnouncement();
    }
    if (notice.primaryActionType == RemoteNoticeService.actionUpdate) {
      await _openInAppUpdate(notice);
      return;
    }
    await _openSanitizedUrl(notice.effectivePrimaryUrl);
  }

  Future<void> _openInAppUpdate(RemoteNotice notice) async {
    if (!OhosRuntime.isOhos && Platform.isWindows) {
      if (!mounted) return;
      _updateState(() => _showingUpdateSheet = true);
      return;
    }

    // HarmonyOS: check OTA feed for release URL, falling back to official download page.
    try {
      if (mounted) {
        _updateState(() {
          _inlineStatus = '正在检查鸿蒙新版本下载入口…';
          _inlineStatusIsError = false;
        });
      }
      final update = await AppUpdate.check(platform: 'harmonyos');
      final rawCandidate = update.releaseUrl?.toString() ?? '';
      final safeCandidate = RemoteNoticeService.sanitizeActionUrl(rawCandidate);
      await _openSanitizedUrl(
        safeCandidate.isNotEmpty ? safeCandidate : notice.effectivePrimaryUrl,
      );
    } catch (_) {
      await _openSanitizedUrl(notice.effectivePrimaryUrl);
    }
  }

  Future<void> _openSanitizedUrl(String rawUrl) async {
    final safe = RemoteNoticeService.sanitizeActionUrl(rawUrl);
    if (safe.isEmpty) return;
    final uri = Uri.tryParse(safe);
    if (uri == null) return;

    if (OhosRuntime.isOhos) {
      try {
        final ok = await OhosRuntime.openExternalUrl(safe);
        if (ok) return;
      } catch (_) {
        // fall through to clipboard fallback
      }
      try {
        await Clipboard.setData(ClipboardData(text: safe));
      } catch (_) {
        // ignore
      }
      if (mounted) {
        _updateState(() {
          _inlineStatus = '请手机扫码或在浏览器访问（已复制链接）：$safe';
          _inlineStatusIsError = false;
        });
      }
      return;
    }

    final status = await openOfficialChannelUrl(uri);
    if (mounted && status != OfficialLinkOpenStatus.opened) {
      _updateState(() {
        _inlineStatus = status == OfficialLinkOpenStatus.copiedFallback
            ? '未能自动打开浏览器，已复制链接：$safe'
            : '请手动访问官网下载：$safe';
        _inlineStatusIsError = false;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final activeNotice = _blockingNotice ?? _dismissibleNotice;
    final hasModal = activeNotice != null || _showingUpdateSheet;

    return Stack(
      children: [
        IgnorePointer(
          ignoring: hasModal,
          child: ExcludeFocus(
            excluding: hasModal,
            child: widget.child,
          ),
        ),
        if (hasModal)
          Positioned.fill(
            child: _LocalOverlayHost(
              listenable: _overlayRevision,
              builder: (overlayContext) => _buildModalLayers(overlayContext),
            ),
          ),
      ],
    );
  }

  Widget _buildModalLayers(BuildContext context) {
    final activeNotice = _blockingNotice ?? _dismissibleNotice;
    return Stack(
      children: [
        if (activeNotice != null)
          Positioned.fill(
            child: IgnorePointer(
              ignoring: _showingUpdateSheet,
              child: ExcludeFocus(
                excluding: _showingUpdateSheet,
                child: _buildOverlay(context, activeNotice),
              ),
            ),
          ),
        if (_showingUpdateSheet)
          Positioned.fill(
            child: _buildWindowsUpdateOverlay(context),
          ),
      ],
    );
  }

  Widget _buildWindowsUpdateOverlay(BuildContext context) {
    final palette = ApplePalette.of(context);
    return KeyboardListener(
      focusNode: _updateOverlayFocusNode,
      autofocus: true,
      onKeyEvent: (event) {
        if (event is KeyDownEvent &&
            event.logicalKey == LogicalKeyboardKey.escape) {
          _updateState(() => _showingUpdateSheet = false);
        }
      },
      child: FocusScope(
        autofocus: true,
        child: Material(
          color: Colors.black.withValues(alpha: palette.isDark ? 0.72 : 0.48),
          child: SafeArea(
            child: Stack(
              children: [
                Positioned.fill(
                  child: GestureDetector(
                    behavior: HitTestBehavior.opaque,
                    onTap: () => _updateState(() => _showingUpdateSheet = false),
                    child: const SizedBox.expand(),
                  ),
                ),
                Center(
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(
                      maxWidth: 560,
                      maxHeight: 700,
                    ),
                    child: Container(
                      margin: const EdgeInsets.all(24),
                      decoration: BoxDecoration(
                        color: palette.groupedPrimary,
                        borderRadius: BorderRadius.circular(20),
                        border: Border.all(
                          color: palette.glassBorder,
                        ),
                        boxShadow: const [
                          BoxShadow(
                            color: Color(0x66000000),
                            blurRadius: 32,
                            offset: Offset(0, 14),
                          ),
                        ],
                      ),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Padding(
                            padding: const EdgeInsets.fromLTRB(20, 14, 12, 6),
                            child: Row(
                              children: [
                                Expanded(
                                  child: Text(
                                    '软件更新',
                                    style: TextStyle(
                                      color: palette.labelPrimary,
                                      fontSize: 16,
                                      fontWeight: FontWeight.w700,
                                    ),
                                  ),
                                ),
                                IconButton(
                                  tooltip: '返回通知',
                                  onPressed: () => _updateState(
                                    () => _showingUpdateSheet = false,
                                  ),
                                  icon: Icon(
                                    Icons.close_rounded,
                                    color: palette.labelSecondary,
                                  ),
                                ),
                              ],
                            ),
                          ),
                          Divider(height: 1, color: palette.separator),
                          Flexible(
                            child: SingleChildScrollView(
                              child: WindowsUpdateSheet(
                                installedVersion: _installedVersion,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildOverlay(BuildContext context, RemoteNotice notice) {
    final isTvMode = OhosRuntime.shouldUseTvUi(widget.storage.tvUiMode);
    final hasPrimary =
        notice.primaryActionType != RemoteNoticeService.actionNone;
    final primaryLabel = notice.primaryActionLabel.isNotEmpty
        ? notice.primaryActionLabel
        : (notice.primaryActionType == RemoteNoticeService.actionUpdate
            ? '立即更新'
            : '前往下载');
    final hasSecondary = notice.secondaryActionLabel.isNotEmpty &&
        notice.secondaryActionUrl.isNotEmpty;
    final qrUrl = notice.primaryActionUrl.isNotEmpty
        ? notice.primaryActionUrl
        : (notice.secondaryActionUrl.isNotEmpty
            ? notice.secondaryActionUrl
            : (notice.primaryActionType == RemoteNoticeService.actionUpdate
                ? RemoteNoticeService.defaultOfficialUrl
                : ''));
    final isUpgrade = notice.kind.toLowerCase() == 'force_upgrade' ||
        notice.primaryActionType == RemoteNoticeService.actionUpdate;

    return KeyboardListener(
      focusNode: _modalFocusNode,
      autofocus: true,
      onKeyEvent: (event) {
        if (!notice.blocking &&
            event is KeyDownEvent &&
            (event.logicalKey == LogicalKeyboardKey.escape ||
                event.logicalKey == LogicalKeyboardKey.goBack)) {
          unawaited(_dismissAnnouncement());
        }
      },
      child: FocusScope(
        autofocus: true,
        child: Material(
          color: Colors.black.withValues(alpha: notice.blocking ? 0.82 : 0.62),
          child: SafeArea(
            child: Center(
              child: ConstrainedBox(
                constraints: BoxConstraints(
                  maxWidth: isTvMode && qrUrl.isNotEmpty ? 760 : 480,
                ),
                child: Container(
                  margin: const EdgeInsets.all(24),
                  padding: const EdgeInsets.all(24),
                  decoration: BoxDecoration(
                    color: const Color(0xFF1A1C22),
                    borderRadius: BorderRadius.circular(22),
                    border: Border.all(
                      color: Colors.white.withValues(alpha: 0.14),
                    ),
                    boxShadow: const [
                      BoxShadow(
                        color: Color(0x88000000),
                        blurRadius: 32,
                        offset: Offset(0, 14),
                      ),
                    ],
                  ),
                  child: SingleChildScrollView(
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        if (notice.blocking)
                          Container(
                            margin: const EdgeInsets.only(bottom: 12),
                            padding: const EdgeInsets.symmetric(
                              horizontal: 12,
                              vertical: 4,
                            ),
                            decoration: BoxDecoration(
                              color: const Color(0x44D94B3D),
                              borderRadius: BorderRadius.circular(999),
                            ),
                            child: Text(
                              notice.kind.toLowerCase() == 'force_upgrade'
                                  ? '强制版本更新'
                                  : '重要系统通知',
                              style: const TextStyle(
                                color: Color(0xFFFFD4CC),
                                fontSize: 12,
                                fontWeight: FontWeight.w600,
                              ),
                            ),
                          ),
                        Text(
                          notice.effectiveTitle,
                          style: const TextStyle(
                            color: Colors.white,
                            fontSize: 21,
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                        if (notice.message.isNotEmpty) ...[
                          const SizedBox(height: 12),
                          if (isTvMode)
                            Text(
                              notice.message,
                              style: TextStyle(
                                color: Colors.white.withValues(alpha: 0.88),
                                fontSize: 15,
                                height: 1.5,
                              ),
                            )
                          else
                            SelectableText(
                              notice.message,
                              style: TextStyle(
                                color: Colors.white.withValues(alpha: 0.88),
                                fontSize: 15,
                                height: 1.5,
                              ),
                            ),
                        ],
                        if (isTvMode && qrUrl.isNotEmpty) ...[
                          const SizedBox(height: 16),
                          Row(
                            children: [
                              Container(
                                padding: const EdgeInsets.all(8),
                                decoration: BoxDecoration(
                                  color: Colors.white,
                                  borderRadius: BorderRadius.circular(12),
                                ),
                                child: CustomPaint(
                                  size: const Size(128, 128),
                                  painter: _SimpleQrPainter(qrUrl),
                                ),
                              ),
                              const SizedBox(width: 16),
                              Expanded(
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Text(
                                      isUpgrade
                                          ? '手机扫码直接前往官网下载'
                                          : '手机扫码查看详情',
                                      style: const TextStyle(
                                        color: Colors.white,
                                        fontSize: 14,
                                        fontWeight: FontWeight.w600,
                                      ),
                                    ),
                                    const SizedBox(height: 6),
                                    Text(
                                      qrUrl,
                                      style: const TextStyle(
                                        color: Color(0xFF9CCAFF),
                                        fontSize: 12,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            ],
                          ),
                        ],
                        if (_inlineStatus.isNotEmpty) ...[
                          const SizedBox(height: 12),
                          Text(
                            _inlineStatus,
                            style: TextStyle(
                              color: _inlineStatusIsError
                                  ? const Color(0xFFFFB4A9)
                                  : const Color(0xFF9BD1FF),
                              fontSize: 13,
                              fontWeight: FontWeight.w500,
                            ),
                          ),
                        ],
                        const SizedBox(height: 20),
                        Wrap(
                          spacing: 10,
                          runSpacing: 10,
                          alignment: WrapAlignment.end,
                          children: [
                            if (hasPrimary)
                              FilledButton(
                                autofocus: true,
                                onPressed: () =>
                                    unawaited(_handlePrimaryAction(notice)),
                                child: Text(primaryLabel),
                              ),
                            if (hasSecondary)
                              OutlinedButton(
                                onPressed: () => unawaited(
                                  _openSanitizedUrl(notice.secondaryActionUrl),
                                ),
                                child: Text(notice.secondaryActionLabel),
                              ),
                            if (notice.blocking && notice.allowRetryCheck)
                              OutlinedButton(
                                autofocus: !hasPrimary,
                                onPressed: _checking
                                    ? null
                                    : () => unawaited(_refresh(manualRetry: true)),
                                child: Text(_checking ? '检查中…' : '重新检查状态'),
                              ),
                            if (!notice.blocking)
                              TextButton(
                                autofocus: !hasPrimary,
                                onPressed: () =>
                                    unawaited(_dismissAnnouncement()),
                                child: Text(notice.dismissLabel),
                              ),
                            if (notice.blocking && !OhosRuntime.isOhos && Platform.isWindows)
                              TextButton(
                                onPressed: () => exit(0),
                                child: const Text('退出应用'),
                              ),
                          ],
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// Hosts a local [Overlay] ancestor above [MaterialApp]'s [Navigator] so
/// widgets such as [SelectableText] and [Tooltip] never throw
/// `No Overlay widget found`, while rebuilding in lockstep with [listenable].
class _LocalOverlayHost extends StatefulWidget {
  const _LocalOverlayHost({
    required this.listenable,
    required this.builder,
  });

  final Listenable listenable;
  final WidgetBuilder builder;

  @override
  State<_LocalOverlayHost> createState() => _LocalOverlayHostState();
}

class _LocalOverlayHostState extends State<_LocalOverlayHost> {
  late final OverlayEntry _entry;

  @override
  void initState() {
    super.initState();
    _entry = OverlayEntry(
      builder: (overlayContext) => ListenableBuilder(
        listenable: widget.listenable,
        builder: (ctx, _) => widget.builder(ctx),
      ),
    );
  }

  @override
  void dispose() {
    _entry
      ..remove()
      ..dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Overlay(initialEntries: <OverlayEntry>[_entry]);
  }
}

class _SimpleQrPainter extends CustomPainter {
  _SimpleQrPainter(this.data);

  final String data;

  @override
  void paint(Canvas canvas, Size size) {
    try {
      final qr = QrCode.fromData(
        data: data,
        errorCorrectLevel: QrErrorCorrectLevel.M,
      );
      final qrImage = QrImage(qr);
      final count = qrImage.moduleCount;
      final cell = size.width / count;
      final paint = Paint()..color = Colors.black;
      for (var y = 0; y < count; y++) {
        for (var x = 0; x < count; x++) {
          if (qrImage.isDark(y, x)) {
            canvas.drawRect(
              Rect.fromLTWH(x * cell, y * cell, cell + 0.3, cell + 0.3),
              paint,
            );
          }
        }
      }
    } catch (_) {
      // ignore invalid QR data
    }
  }

  @override
  bool shouldRepaint(covariant _SimpleQrPainter oldDelegate) =>
      oldDelegate.data != data;
}
