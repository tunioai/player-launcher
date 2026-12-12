import 'dart:async';
import 'dart:convert';
import 'dart:io';

import '../../models/failover_event.dart';
import '../../utils/logger.dart';
import '../../utils/platform_info.dart';
import '../api_service.dart';
import '../failover_reporting_service.dart';
import '../storage_service.dart';
import 'device_facts.dart';
import 'log_bundle.dart';

/// Spot's field diagnostics: lifecycle events to `/v1/spot-debug` (direction
/// "info"), device facts for the hello frame and the `device_info` event, the
/// previous run's crash, and log uploads to `/v1/spot-logs`.
///
/// Everything is best effort: no method throws, nothing blocks the UI or
/// audio, and the network goes through the batched spot-debug queue.
class SpotDiagnostics {
  SpotDiagnostics._();

  static final SpotDiagnostics instance = SpotDiagnostics._();

  static const String _tag = 'Diagnostics';
  static const String dartCrashFile = 'crash_dart.txt';
  static const String nativeCrashFile = 'crash_native.txt';
  static const String nativeLogFile = 'native.log';
  static const Duration autoUploadInterval = Duration(hours: 6);
  static const Duration autoUploadDelay = Duration(seconds: 60);
  static const Duration factsRefreshInterval = Duration(hours: 6);
  static const int _maxCrashMarkerBytes = 64 * 1024;
  static const Duration crashWriteInterval = Duration(seconds: 30);
  static DateTime? _lastCrashWrite;
  static const int _crashExcerptChars = 8 * 1024;
  static const int _maxHelloDiagnosticsChars = 4000;

  StorageService? _storage;
  FailoverReportingService? _reporting;
  ApiService? _api;
  final List<FailoverEvent> _early = <FailoverEvent>[];
  final Map<String, DateTime> _throttled = <String, DateTime>{};

  Map<String, dynamic>? _facts;
  Map<String, dynamic>? _compact;
  bool? _linkHasStream;
  bool? _linkHasScreen;
  bool _deviceInfoSentThisRun = false;
  Timer? _factsTimer;
  Future<void>? _factsRefresh;
  Future<String?>? _upload;
  Timer? _autoUploadTimer;
  bool _started = false;

  /// The compact facts for the hello frame, or null before they are known.
  Map<String, dynamic>? get helloDiagnostics => _compact;

  bool get _ready => _reporting != null;

  void attach({
    required StorageService storage,
    required FailoverReportingService reporting,
    required ApiService api,
  }) {
    _storage = storage;
    _reporting = reporting;
    _api = api;
    final early = List<FailoverEvent>.from(_early);
    _early.clear();
    for (final event in early) {
      _queue(event);
    }
  }

  String? get _pin {
    try {
      final token = _storage?.getToken();
      return token == null || token.isEmpty ? null : token;
    } catch (_) {
      return null;
    }
  }

  /// Records a diagnostic event. With [throttle], events sharing
  /// [throttleKey] (default: the reason) go out at most once per window.
  void report(
    String reason, [
    Map<String, dynamic>? extra,
    String? throttleKey,
    Duration? throttle,
  ]) {
    try {
      if (throttle != null) {
        final key = throttleKey ?? reason;
        final now = DateTime.now();
        final last = _throttled[key];
        if (last != null && now.difference(last) < throttle) {
          Logger.debug('diag $reason throttled', _tag);
          return;
        }
        _throttled[key] = now;
      }
      final clean = extra == null ? null : _jsonSafe(extra);
      Logger.info(
          'diag event $reason ${clean == null ? '' : jsonEncode(clean)}', _tag);
      final event = FailoverEvent.create(
        direction: FailoverEventDirection.info,
        reason: reason,
        extra: clean,
      );
      if (_ready) {
        _queue(event);
      } else {
        _early.add(event);
        if (_early.length > 50) _early.removeAt(0);
      }
    } catch (e) {
      Logger.warning('diag $reason not recorded: $e', _tag);
    }
  }

  void _queue(FailoverEvent event) {
    final reporting = _reporting;
    if (reporting == null) return;
    reporting.logDiagnostic(event, pin: _pin).catchError((Object e) {
      Logger.warning('diag queue failed: $e', _tag);
    });
  }

  Map<String, dynamic> _jsonSafe(Map<String, dynamic> extra) {
    try {
      return (jsonDecode(jsonEncode(extra, toEncodable: (o) => o.toString()))
              as Map)
          .cast<String, dynamic>();
    } catch (_) {
      return {'unencodable': extra.toString()};
    }
  }

  /// Once per process, after services are up: `app_start`, the previous
  /// run's crash, device facts.
  Future<void> onAppStart() async {
    if (_started) return;
    _started = true;
    try {
      final start = await DeviceFacts.startInfo();
      final uptime = start['uptime_s'];
      final source = start['launch_source'];
      report('app_start', {
        'cold': true,
        'from_boot':
            source == 'boot' || (uptime is num && uptime < 300) ? true : false,
        'uptime_s': uptime,
        'launch_source': source,
        'app_version': PlatformInfo.appVersion,
        'flavor': DeviceFacts.flavor,
        if (start['previous_exits'] != null)
          'previous_exits': start['previous_exits'],
        if (start['start_info_error'] != null)
          'start_info_error': start['start_info_error'],
      });
      _reportPreviousCrash();
      unawaited(refreshDeviceFacts());
      // The native WebView probe lands a few seconds into the run; the facts
      // are taken again once it has.
      Timer(const Duration(seconds: 20), () => unawaited(refreshDeviceFacts()));
      _factsTimer?.cancel();
      _factsTimer = Timer.periodic(
          factsRefreshInterval, (_) => unawaited(refreshDeviceFacts()));
    } catch (e) {
      Logger.warning('app start diagnostics failed: $e', _tag);
    }
  }

  /// The link's shape changed (stream / screen present). Sends a new
  /// `device_info` when the summary changes.
  void updateLink({required bool hasStream, required bool hasScreen}) {
    if (_linkHasStream == hasStream && _linkHasScreen == hasScreen) return;
    _linkHasStream = hasStream;
    _linkHasScreen = hasScreen;
    if (_facts != null) _publishFacts();
  }

  Future<void> refreshDeviceFacts() {
    return _factsRefresh ??= () async {
      try {
        _facts = await DeviceFacts.collect();
        Logger.info('device facts: ${jsonEncode(_facts)}', _tag);
        _publishFacts();
      } catch (e) {
        Logger.warning('device facts failed: $e', _tag);
      } finally {
        _factsRefresh = null;
      }
    }();
  }

  void _publishFacts() {
    final facts = _facts;
    if (facts == null) return;
    var compact = DeviceFacts.compact(facts,
        linkHasStream: _linkHasStream, linkHasScreen: _linkHasScreen);
    if (jsonEncode(compact).length > _maxHelloDiagnosticsChars) {
      compact = Map<String, dynamic>.from(compact)
        ..removeWhere((_, value) => value is String && value.length > 120);
    }
    _compact = compact;
    final encoded = jsonEncode(compact);
    final storage = _storage;
    final previous = storage?.getDiagnosticsState('device_info_last');
    if (_deviceInfoSentThisRun && previous == encoded) return;
    _deviceInfoSentThisRun = true;
    report('device_info', compact);
    storage
        ?.setDiagnosticsState('device_info_last', encoded)
        .catchError((Object _) {});
  }

  // ---------------------------------------------------------------- crashes

  static String? _logDir() => Logger.logDirectory;

  /// Records an uncaught Dart error so the next start can report it. Sync:
  /// the process may be about to die.
  static void recordCrash(String kind, Object error, StackTrace? stack) {
    final dir = _logDir();
    if (dir == null) return;
    // An error repeating every frame must not fsync on the UI thread every
    // frame; the first one of a burst is what the next start reports.
    final now = DateTime.now();
    final last = _lastCrashWrite;
    if (last != null && now.difference(last) < crashWriteInterval) return;
    _lastCrashWrite = now;
    try {
      final file = File('$dir${Platform.pathSeparator}$dartCrashFile');
      if (file.existsSync() && file.lengthSync() > _maxCrashMarkerBytes) {
        file.deleteSync();
      }
      final stackText = stack?.toString() ?? '';
      final trimmedStack =
          stackText.length > 6000 ? stackText.substring(0, 6000) : stackText;
      file.writeAsStringSync(
        '${DateTime.now().toIso8601String()} $kind: $error\n$trimmedStack\n',
        mode: FileMode.append,
        flush: true,
      );
    } catch (_) {}
  }

  void _reportPreviousCrash() {
    final dir = _logDir();
    if (dir == null) return;
    for (final entry in {
      dartCrashFile: 'dart',
      nativeCrashFile: 'native',
    }.entries) {
      try {
        final file = File('$dir${Platform.pathSeparator}${entry.key}');
        if (!file.existsSync()) continue;
        final text = file.readAsStringSync();
        final excerpt = text.length > _crashExcerptChars
            ? text.substring(text.length - _crashExcerptChars)
            : text;
        report('app_crash_previous', {
          'source': entry.value,
          'last_lines': excerpt,
        });
        file.renameSync('${file.path}.sent');
        scheduleAutoUpload('crash');
      } catch (e) {
        Logger.warning('crash marker ${entry.key} unreadable: $e', _tag);
      }
    }
  }

  // ------------------------------------------------------------ log uploads

  /// After a screen failure or a crash: one upload per [autoUploadInterval]
  /// per device, a minute later so the log holds what followed.
  void scheduleAutoUpload(String reason) {
    try {
      final storage = _storage;
      if (storage == null || _autoUploadTimer != null) return;
      final last = DateTime.tryParse(
          storage.getDiagnosticsState('auto_upload_at') ?? '');
      if (last != null &&
          DateTime.now().difference(last) < autoUploadInterval) {
        Logger.debug('auto log upload ($reason) throttled', _tag);
        return;
      }
      unawaited(storage
          .setDiagnosticsState(
              'auto_upload_at', DateTime.now().toIso8601String())
          .catchError((Object _) {}));
      Logger.info(
          'auto log upload ($reason) in ${autoUploadDelay.inSeconds}s', _tag);
      _autoUploadTimer = Timer(autoUploadDelay, () {
        _autoUploadTimer = null;
        unawaited(uploadLogs(reason: reason));
      });
    } catch (e) {
      Logger.warning('auto log upload not scheduled: $e', _tag);
    }
  }

  /// Uploads the logs. Resolves to null on success or the error text.
  Future<String?> uploadLogs({required String reason, String? requestId}) {
    final running = _upload;
    if (running != null) return running;
    final upload = _doUpload(reason, requestId);
    _upload = upload;
    upload.whenComplete(() => _upload = null);
    return upload;
  }

  Future<String?> _doUpload(String reason, String? requestId) async {
    try {
      final api = _api;
      final pin = _pin;
      if (api == null || pin == null) return 'not paired';
      Logger.info('uploading logs (reason=$reason request=$requestId)', _tag);
      Logger.flush();
      final dir = _logDir();
      final sections = <LogSection>[
        LogSection.text('spot', _header(reason, requestId)),
        for (final file in Logger.logFiles)
          LogSection.file(file.uri.pathSegments.last, file.path),
        if (dir != null) ...[
          LogSection.file('$nativeLogFile.1',
              '$dir${Platform.pathSeparator}$nativeLogFile.1'),
          LogSection.file(
              nativeLogFile, '$dir${Platform.pathSeparator}$nativeLogFile'),
          for (final name in [
            dartCrashFile,
            '$dartCrashFile.sent',
            nativeCrashFile,
            '$nativeCrashFile.sent',
          ])
            LogSection.file(name, '$dir${Platform.pathSeparator}$name'),
        ],
      ];
      final logcat = await DeviceFacts.captureLogcat();
      if (logcat != null) sections.add(LogSection.text('logcat', logcat));
      final bytes = await buildLogBundle(sections);
      final key = await api.uploadLogs(pin,
          gzipBytes: bytes, reason: reason, requestId: requestId);
      Logger.info('logs uploaded (${bytes.length} bytes gz) key=$key', _tag);
      return null;
    } catch (e) {
      Logger.warning('log upload failed: $e', _tag);
      return e.toString();
    }
  }

  String _header(String reason, String? requestId) {
    final encoder = const JsonEncoder.withIndent('  ');
    return [
      'time: ${DateTime.now().toIso8601String()}',
      'app: ${PlatformInfo.appVersion} flavor=${DeviceFacts.flavor}',
      'platform: ${PlatformInfo.platform}',
      'device_uuid: ${PlatformInfo.deviceUuid}',
      'reason: $reason request_id: ${requestId ?? '-'}',
      'link: has_stream=$_linkHasStream has_screen=$_linkHasScreen',
      'facts: ${encoder.convert(_facts ?? const {})}',
    ].join('\n');
  }
}
