import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:tunio_radio_player/models/api_error.dart';
import 'package:tunio_radio_player/models/failover_event.dart';
import 'package:tunio_radio_player/services/api_endpoint.dart';
import 'package:tunio_radio_player/services/api_service.dart';
import 'package:tunio_radio_player/services/device_channel/device_channel_protocol.dart';
import 'package:tunio_radio_player/services/diagnostics/device_facts.dart';
import 'package:tunio_radio_player/services/diagnostics/log_bundle.dart';
import 'package:tunio_radio_player/services/diagnostics/spot_diagnostics.dart';
import 'package:tunio_radio_player/services/failover_reporting_service.dart';
import 'package:tunio_radio_player/services/storage_service.dart';
import 'package:tunio_radio_player/utils/logger.dart';

class _RecordingApi extends ApiService {
  final List<List<FailoverEvent>> batches = [];
  Object? failWith;

  _RecordingApi({required super.storageService})
      : super(endpoint: ApiEndpoint(hosts: const ['https://api.tunio.ai']));

  @override
  Future<void> sendFailoverReport(
      String pin, List<FailoverEvent> events) async {
    batches.add(List.of(events));
    final error = failWith;
    if (error != null) throw error;
  }
}

FailoverEvent _event(FailoverEventDirection direction, String reason) =>
    FailoverEvent.create(direction: direction, reason: reason);

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('Logger file sink', () {
    test('keeps every level and rotates into four files of about 1 MB',
        () async {
      final dir = await Directory.systemTemp.createTemp('spot_log_test');
      addTearDown(() => dir.delete(recursive: true));
      await Logger.initializeFileLogging(dir.path);

      Logger.debug('a debug line');
      Logger.info('an info line');
      Logger.flush();
      final first = File('${dir.path}/tunio.log').readAsStringSync();
      expect(first, contains('a debug line'));
      expect(first, contains('an info line'));

      final line = 'x' * 1000;
      for (var i = 0; i < 6000; i++) {
        Logger.info(line);
      }
      Logger.flush();

      final names = dir.listSync().map((e) => e.uri.pathSegments.last).toSet();
      expect(
          names,
          containsAll(
              ['tunio.log', 'tunio.log.1', 'tunio.log.2', 'tunio.log.3']));
      expect(names, isNot(contains('tunio.log.4')));
      for (final file in Logger.logFiles) {
        expect(file.lengthSync(), lessThan(Logger.maxFileBytes + 80 * 1024));
      }
      expect(Logger.logFiles.last.path, endsWith('tunio.log'));
    });

    test('rotates by bytes on disk, not by characters', () async {
      final dir = await Directory.systemTemp.createTemp('spot_log_test');
      addTearDown(() => dir.delete(recursive: true));
      await Logger.initializeFileLogging(dir.path);
      final line = 'ж' * 1000;
      for (var i = 0; i < 3000; i++) {
        Logger.info(line);
      }
      Logger.flush();
      for (final file in Logger.logFiles) {
        expect(file.lengthSync(), lessThan(Logger.maxFileBytes + 160 * 1024));
      }
    });

    test('a burst of crashes writes the marker once', () async {
      final dir = await Directory.systemTemp.createTemp('spot_log_test');
      addTearDown(() => dir.delete(recursive: true));
      await Logger.initializeFileLogging(dir.path);
      for (var i = 0; i < 50; i++) {
        SpotDiagnostics.recordCrash('FlutterError', 'boom $i', null);
      }
      final marker = File('${dir.path}/${SpotDiagnostics.dartCrashFile}');
      final text = marker.readAsStringSync();
      expect(text, contains('boom 0'));
      expect(text, isNot(contains('boom 1')));
    });

    test('masks credentials before they reach the file', () {
      expect(
          Logger.redact(
              '{"config":{"admin_key":"a4bab959aca3","offline_mode":false'),
          '{"config":{"admin_key":"***","offline_mode":false');
      expect(
          Logger.redact(
              '{config: {admin_key: a4bab959aca3, is_plan_expired: false'),
          '{config: {admin_key: ***, is_plan_expired: false');
      expect(Logger.redact('GET /x?api_key=abc123&pin=1'),
          'GET /x?api_key=***&pin=1');
      expect(Logger.redact('stream_url: https://r.tunio.ai/a.aac'),
          'stream_url: https://r.tunio.ai/a.aac');
    });

    test('cuts very long lines', () async {
      final dir = await Directory.systemTemp.createTemp('spot_log_test');
      addTearDown(() => dir.delete(recursive: true));
      await Logger.initializeFileLogging(dir.path);
      Logger.warning('y' * 20000);
      final text = File('${dir.path}/tunio.log').readAsStringSync();
      expect(text, contains('chars cut'));
      expect(text.length, lessThan(12000));
    });
  });

  group('log bundle', () {
    test('concatenates sections in order and gzips them', () async {
      final dir = await Directory.systemTemp.createTemp('spot_bundle_test');
      addTearDown(() => dir.delete(recursive: true));
      final older = File('${dir.path}/tunio.log.1')..writeAsStringSync('old\n');
      final current = File('${dir.path}/tunio.log')..writeAsStringSync('new\n');
      final bytes = buildLogBundleSync([
        const LogSection.text('spot', 'header'),
        LogSection.file('tunio.log.1', older.path),
        LogSection.file('tunio.log', current.path),
        LogSection.file('missing', '${dir.path}/nope'),
        const LogSection.text('logcat', 'cat'),
      ], 1024 * 1024);
      expect(bytes.take(2), [0x1f, 0x8b]);
      final text = utf8.decode(gzip.decode(bytes));
      expect(text.indexOf('===== spot'), lessThan(text.indexOf('old')));
      expect(text.indexOf('old'), lessThan(text.indexOf('new')));
      expect(text, isNot(contains('missing')));
      expect(text, contains('===== logcat =====\ncat'));
    });

    test('drops the oldest files first to fit the size cap', () async {
      final dir = await Directory.systemTemp.createTemp('spot_bundle_test');
      addTearDown(() => dir.delete(recursive: true));
      String noise(int seed) {
        final random = Random(seed);
        return String.fromCharCodes(
            List.generate(200000, (_) => 33 + random.nextInt(90)));
      }

      final oldest = File('${dir.path}/a')..writeAsStringSync(noise(3));
      final newest = File('${dir.path}/b')..writeAsStringSync('keep me\n');
      final bytes = buildLogBundleSync([
        LogSection.file('a', oldest.path),
        LogSection.file('b', newest.path),
      ], 4096);
      final text = utf8.decode(gzip.decode(bytes));
      expect(text, contains('keep me'));
      expect(text, isNot(contains('===== a =====')));
    });
  });

  group('FailoverReportingService with diagnostics', () {
    late StorageService storage;
    late _RecordingApi api;
    late FailoverReportingService reporting;

    setUp(() async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      storage = await StorageService.getInstance();
      await storage.clear();
      api = _RecordingApi(storageService: storage);
      reporting =
          FailoverReportingService(storageService: storage, apiService: api);
    });

    tearDown(() => reporting.dispose());

    test('sends failover events first and diagnostics in the same batch',
        () async {
      await reporting
          .logDiagnostic(_event(FailoverEventDirection.info, 'screen_opened'));
      await reporting.logEvent(_event(FailoverEventDirection.failover, 'stall'),
          pin: '123456');

      expect(api.batches, hasLength(1));
      expect(
          api.batches.single.map((e) => e.reason), ['stall', 'screen_opened']);
      expect(api.batches.single.last.toJson()['direction'], 'info');
      expect(storage.getDiagnosticEvents(), isEmpty);
      expect(storage.getFailoverEvents(includeSent: false), isEmpty);
    });

    test('keeps everything queued on 429', () async {
      api.failWith = const ApiError(message: 'busy', statusCode: 429);
      await reporting
          .logDiagnostic(_event(FailoverEventDirection.info, 'device_info'));
      await reporting.logEvent(_event(FailoverEventDirection.failover, 'stall'),
          pin: '123456');
      expect(storage.getDiagnosticEvents(), hasLength(1));
      expect(storage.getFailoverEvents(includeSent: false), hasLength(1));
    });

    test('a rejected batch drops the diagnostics, never the failover events',
        () async {
      api.failWith = const ApiError(message: 'bad', statusCode: 400);
      await reporting.logDiagnostic(
          _event(FailoverEventDirection.info, 'screen_page_error'));
      await reporting.logEvent(_event(FailoverEventDirection.failover, 'stall'),
          pin: '123456');
      expect(storage.getDiagnosticEvents(), isEmpty);
      expect(storage.getFailoverEvents(includeSent: false), hasLength(1));
    });

    test('the queue stays small in prefs even with large events', () async {
      for (var i = 0; i < 300; i++) {
        await storage.appendDiagnosticEvent(FailoverEvent.create(
          direction: FailoverEventDirection.info,
          reason: 'app_crash_previous',
          extra: {'last_lines': 'x' * 8000, 'i': i},
        ));
      }
      final events = storage.getDiagnosticEvents();
      expect(events.length, lessThan(40));
      expect(events.last.extra?['i'], 299);
    });

    test('caps a request at 100 events', () async {
      for (var i = 0; i < 120; i++) {
        await storage.appendDiagnosticEvent(
            _event(FailoverEventDirection.info, 'media_error'));
      }
      await reporting.flush(pin: '123456');
      expect(api.batches.single, hasLength(100));
      expect(storage.getDiagnosticEvents(), hasLength(20));
    });
  });

  group('device channel frames', () {
    test('hello carries the diagnostics object', () {
      final frame = DeviceChannelFrame.decode(helloFrame(
        deviceId: 'abc',
        version: '1.14.1+51',
        capabilities: const ['playback', 'volume', 'upload_logs'],
        diagnostics: const {'model': 'W2', 'webview_ok': true},
      ))!;
      expect(frame.data?['diagnostics'], {'model': 'W2', 'webview_ok': true});
      expect(frame.data?['capabilities'], contains('upload_logs'));
    });

    test('upload_logs_result echoes the request and trims the error', () {
      final frame = DeviceChannelFrame.decode(uploadLogsResultFrame(
          requestId: 'r-1', ok: false, error: 'e' * 5000))!;
      expect(frame.type, 'upload_logs_result');
      expect(frame.id, 'r-1');
      expect(frame.data?['request_id'], 'r-1');
      expect(frame.data?['ok'], false);
      expect((frame.data?['error'] as String).length, 1000);
    });
  });

  test('compact facts are small, rounded and describe the link', () {
    final compact = DeviceFacts.compact({
      'os': 'android',
      'os_version': '11',
      'sdk_int': 30,
      'model': 'W2',
      'webview': {'package': 'com.google.android.webview', 'version': '83.0'},
      'webview_can_create': true,
      'storage': {'free_bytes': 1234567890, 'total_bytes': 8000000000},
      'memory': {'total_bytes': 2000000000, 'low_ram_device': false},
      'boot_autostart': {'enabled_setting': true, 'receiver_enabled': true},
    }, linkHasStream: false, linkHasScreen: true);
    expect(compact['webview_version'], '83.0');
    expect(compact['storage_free_mb'] % 100, 0);
    expect(compact['link_screen_only'], true);
    expect(compact['boot_autostart'], true);
    expect(jsonEncode(compact).length, lessThan(4000));
  });
}
