import 'dart:async';

import '../core/dependency_injection.dart';
import '../models/api_error.dart';
import '../models/failover_event.dart';
import '../utils/logger.dart';
import 'api_service.dart';
import 'storage_service.dart';

/// Delivers spot-debug events: failover/restore/stream switches as they
/// happen, and diagnostic ("info") events batched behind a short delay. The
/// server accepts one batch per link every 50 s, so both kinds travel in the
/// same request, failover events first.
class FailoverReportingService implements Disposable {
  static const Duration _retryDelay = Duration(minutes: 5);
  static const Duration _cooldownRetryDelay = Duration(seconds: 60);
  static const Duration diagnosticBatchDelay = Duration(seconds: 20);
  static const int maxEventsPerRequest = 100;

  final StorageService _storageService;
  final ApiService _apiService;

  Timer? _retryTimer;
  Timer? _diagnosticTimer;
  bool _isSending = false;
  String? _lastPin;

  FailoverReportingService({
    required StorageService storageService,
    required ApiService apiService,
  })  : _storageService = storageService,
        _apiService = apiService;

  Future<void> logEvent(FailoverEvent event, {String? pin}) async {
    await _storageService.appendFailoverEvent(event);

    if (pin != null && pin.isNotEmpty) {
      _lastPin = pin;
      await flush(pin: pin);
    }
  }

  /// Queues a diagnostic event; it goes out with the next batch, at most
  /// [diagnosticBatchDelay] later.
  Future<void> logDiagnostic(FailoverEvent event, {String? pin}) async {
    await _storageService.appendDiagnosticEvent(event);
    if (pin != null && pin.isNotEmpty) _lastPin = pin;
    if (_diagnosticTimer?.isActive ?? false) return;
    _diagnosticTimer = Timer(diagnosticBatchDelay, () {
      _diagnosticTimer = null;
      flush().catchError((Object error, StackTrace stackTrace) {
        Logger.warning('Diagnostic report flush failed: $error',
            'FailoverReportingService');
      });
    });
  }

  Future<void> flush({String? pin}) async {
    final targetPin = pin ?? _lastPin;
    if (targetPin == null || targetPin.isEmpty) {
      return;
    }

    if (_isSending) {
      Logger.debug(
          'Failover report already in progress', 'FailoverReportingService');
      return;
    }

    final failoverEvents = _storageService
        .getFailoverEvents(includeSent: false)
        .take(maxEventsPerRequest)
        .toList();
    final diagnosticEvents = _storageService
        .getDiagnosticEvents()
        .take(maxEventsPerRequest - failoverEvents.length)
        .toList();
    final events = [...failoverEvents, ...diagnosticEvents];
    if (events.isEmpty) {
      Logger.debug('No failover events to report', 'FailoverReportingService');
      return;
    }

    _isSending = true;

    try {
      Logger.info(
          'Reporting ${failoverEvents.length} failover and '
              '${diagnosticEvents.length} diagnostic events',
          'FailoverReportingService');
      await _apiService.sendFailoverReport(targetPin, events);
      await _storageService.markFailoverEventsAsSent(
          failoverEvents.map((event) => event.id).toList());
      await _storageService.clearSentFailoverEvents();
      await _storageService
          .removeDiagnosticEvents(diagnosticEvents.map((event) => event.id));
      _retryTimer?.cancel();
      final more = _storageService.getFailoverEvents(includeSent: false);
      if (more.isNotEmpty || _storageService.getDiagnosticEvents().isNotEmpty) {
        _scheduleRetry(targetPin, _cooldownRetryDelay);
      }
    } catch (e) {
      final status = e is ApiError ? e.statusCode : null;
      if (status == 429) {
        Logger.info('Report throttled by the server, retrying in a minute',
            'FailoverReportingService');
        _scheduleRetry(targetPin, _cooldownRetryDelay);
      } else if (status != null &&
          status >= 400 &&
          status < 500 &&
          diagnosticEvents.isNotEmpty) {
        // A server that does not take a diagnostic event must not hold the
        // failover events back: drop this diagnostic batch, keep the rest.
        Logger.warning(
            'Server rejected a batch with diagnostics ($status); dropping '
                '${diagnosticEvents.length} diagnostic events',
            'FailoverReportingService');
        await _storageService
            .removeDiagnosticEvents(diagnosticEvents.map((event) => event.id));
        _scheduleRetry(targetPin, _cooldownRetryDelay);
      } else {
        Logger.error('Failover report failed', 'FailoverReportingService', e);
        _scheduleRetry(targetPin, _retryDelay);
      }
    } finally {
      _isSending = false;
    }
  }

  void scheduleFlush(String pin) {
    _lastPin = pin;
    _scheduleRetry(pin, _retryDelay);
  }

  void _scheduleRetry(String pin, Duration delay) {
    _retryTimer?.cancel();
    _retryTimer = Timer(delay, () {
      flush(pin: pin).catchError((error, stackTrace) {
        Logger.error('Deferred failover report failed',
            'FailoverReportingService', error, stackTrace);
      });
    });
  }

  @override
  Future<void> dispose() async {
    _retryTimer?.cancel();
    _diagnosticTimer?.cancel();
  }
}
