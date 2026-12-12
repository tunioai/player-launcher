import 'dart:async';
import 'dart:developer' as developer;
import 'dart:io';
import 'package:flutter/foundation.dart';

enum LogLevel {
  debug,
  info,
  warning,
  error,
}

class Logger {
  // Persistent on-disk sink so a packaged build (no visible stdout) still
  // leaves a log the user can hand over or upload after an incident. Every
  // level reaches the file. Debug/info lines are buffered and written in
  // batches; a warning or an error flushes the buffer at once, so the lines
  // right before a crash reach the OS file cache, which outlives the process.
  static RandomAccessFile? _logHandle;
  static String? _logFilePath;
  static int _currentFileBytes = 0;
  static final List<String> _pending = <String>[];
  static int _pendingBytes = 0;
  static Timer? _flushTimer;

  static const String logFileName = 'tunio.log';
  static const int maxFileBytes = 1024 * 1024;

  /// Rotated copies kept besides the live file: tunio.log.1 … tunio.log.3.
  static const int rotatedFiles = 3;
  static const int _maxLineChars = 8 * 1024;
  static const int _maxPendingBytes = 64 * 1024;
  static const Duration _flushDelay = Duration(seconds: 2);

  /// Absolute path of the current log file, or null before file logging is
  /// initialized. Surface this so the user knows what to send.
  static String? get logFilePath => _logFilePath;

  /// Directory holding the log files, or null before initialization.
  static String? get logDirectory =>
      _logFilePath == null ? null : File(_logFilePath!).parent.path;

  /// The log files that exist, oldest first.
  static List<File> get logFiles {
    final path = _logFilePath;
    if (path == null) return const <File>[];
    final files = <File>[];
    for (var index = rotatedFiles; index >= 1; index--) {
      final file = File('$path.$index');
      if (file.existsSync()) files.add(file);
    }
    final current = File(path);
    if (current.existsSync()) files.add(current);
    return files;
  }

  /// Opens (and size-rotates) the log file under [directoryPath]. Safe to
  /// call once at startup; never throws — logging must not break app launch.
  static Future<void> initializeFileLogging(String directoryPath) async {
    try {
      final dir = Directory(directoryPath);
      if (!dir.existsSync()) {
        dir.createSync(recursive: true);
      }
      final path = '${dir.path}${Platform.pathSeparator}$logFileName';
      _logFilePath = path;
      final file = File(path);
      if (file.existsSync() && file.lengthSync() > maxFileBytes) {
        _rotateFiles(path);
      }
      _openHandle(path);
      _writeLine(
          '===== session start ${DateTime.now().toIso8601String()} =====');
      flush();
    } catch (e) {
      // ignore: avoid_print
      print('Logger: failed to initialize file logging: $e');
    }
  }

  static void _openHandle(String path) {
    final handle = File(path).openSync(mode: FileMode.append);
    _logHandle = handle;
    _currentFileBytes = handle.lengthSync();
  }

  static void _rotateFiles(String path) {
    final oldest = File('$path.$rotatedFiles');
    if (oldest.existsSync()) oldest.deleteSync();
    for (var index = rotatedFiles - 1; index >= 1; index--) {
      final file = File('$path.$index');
      if (file.existsSync()) file.renameSync('$path.${index + 1}');
    }
    final current = File(path);
    if (current.existsSync()) current.renameSync('$path.1');
  }

  // The file is uploaded on request: credentials in API dumps (the link's
  // admin key, API keys, tokens) stay on the device.
  static final RegExp _secret = RegExp(
      r'''((?:admin_key|adminKey|api_key|apiKey|secret|password|access_token|refresh_token)["']?\s*[:=]\s*["']?)[^\s,;"'}&)]+''');

  /// [line] with credential values masked.
  static String redact(String line) =>
      line.replaceAllMapped(_secret, (match) => '${match[1]}***');

  static void _writeLine(String line) {
    if (_logFilePath == null) return;
    final cut = line.length > _maxLineChars
        ? '${line.substring(0, _maxLineChars)} …[${line.length - _maxLineChars} chars cut]'
        : line;
    final text = redact(cut);
    _pending.add(text);
    _pendingBytes += text.length + 1;
    if (_pendingBytes >= _maxPendingBytes) {
      flush();
      return;
    }
    _flushTimer ??= Timer(_flushDelay, flush);
  }

  /// Writes the buffered lines to disk. Never throws.
  static void flush() {
    _flushTimer?.cancel();
    _flushTimer = null;
    if (_pending.isEmpty) return;
    final chunk = '${_pending.join('\n')}\n';
    _pending.clear();
    _pendingBytes = 0;
    try {
      final handle = _logHandle;
      if (handle == null) return;
      handle.writeStringSync(chunk);
      _currentFileBytes = handle.positionSync();
      if (_currentFileBytes > maxFileBytes) {
        handle.closeSync();
        _logHandle = null;
        final path = _logFilePath!;
        _rotateFiles(path);
        _openHandle(path);
      }
    } catch (_) {
      // Never let a logging failure propagate.
    }
  }

  // Stdout is the only reliably visible channel in `flutter run --release`.
  // Keep it low-noise: always print warnings/errors; print debug/info only in
  // debug builds.
  static bool _shouldPrint(LogLevel level) {
    if (kDebugMode) return true;
    return level == LogLevel.warning || level == LogLevel.error;
  }

  static void debug(String message, [String? tag]) {
    _log(LogLevel.debug, message, tag);
  }

  static void info(String message, [String? tag]) {
    _log(LogLevel.info, message, tag);
  }

  static void warning(String message, [String? tag]) {
    _log(LogLevel.warning, message, tag);
  }

  static void error(String message,
      [String? tag, Object? error, StackTrace? stackTrace]) {
    _log(LogLevel.error, message, tag);
    if (error != null) {
      _log(LogLevel.error, 'Error details: $error', tag);
    }
    // Always persist the stack trace (file + stdout); it is the whole point of
    // having a crash log to hand over.
    if (stackTrace != null) {
      _log(LogLevel.error, 'Stack trace: $stackTrace', tag);
    }
  }

  static void _log(LogLevel level, String message, String? tag) {
    final timestamp = DateTime.now().toIso8601String();
    final levelStr = level.name.toUpperCase().padRight(7);
    final tagStr = tag != null ? '[$tag] ' : '';
    final formattedMessage = '$timestamp $levelStr $tagStr$message';

    _writeLine(formattedMessage);
    if (level == LogLevel.warning || level == LogLevel.error) {
      flush();
    }

    // Output to both developer.log and print for Flutter debug console
    switch (level) {
      case LogLevel.debug:
        developer.log(formattedMessage, name: 'DEBUG');
        // ignore: avoid_print
        if (_shouldPrint(level)) print('🔍 DEBUG: $tagStr$message');
        break;
      case LogLevel.info:
        developer.log(formattedMessage, name: 'INFO');
        // ignore: avoid_print
        if (_shouldPrint(level)) print('ℹ️ INFO: $tagStr$message');
        break;
      case LogLevel.warning:
        developer.log(formattedMessage, name: 'WARNING', level: 900);
        // ignore: avoid_print
        if (_shouldPrint(level)) print('⚠️ WARNING: $tagStr$message');
        break;
      case LogLevel.error:
        developer.log(formattedMessage, name: 'ERROR', level: 1000);
        // ignore: avoid_print
        if (_shouldPrint(level)) print('❌ ERROR: $tagStr$message');
        break;
    }
  }

  static void logDiagnosticInfo(
    String context, {
    String? audioState,
    String? networkState,
    String? controllerState,
    int? bufferSeconds,
    int? pingMs,
    bool? isRetrying,
    String? currentToken,
    String? streamUrl,
  }) {
    info('🩺 DIAGNOSTIC_$context: === SYSTEM STATE DUMP ===');
    info(
        '🩺 DIAGNOSTIC_$context: Timestamp: ${DateTime.now().toIso8601String()}');

    if (audioState != null) {
      info('🩺 DIAGNOSTIC_$context: Audio State: $audioState');
    }

    if (networkState != null) {
      info('🩺 DIAGNOSTIC_$context: Network State: $networkState');
    }

    if (controllerState != null) {
      info('🩺 DIAGNOSTIC_$context: Controller State: $controllerState');
    }

    if (bufferSeconds != null) {
      info('🩺 DIAGNOSTIC_$context: Buffer: ${bufferSeconds}s');
    }

    if (pingMs != null) {
      info('🩺 DIAGNOSTIC_$context: Ping: ${pingMs}ms');
    }

    if (isRetrying != null) {
      info('🩺 DIAGNOSTIC_$context: Is Retrying: $isRetrying');
    }

    if (currentToken != null) {
      info('🩺 DIAGNOSTIC_$context: Has Token: ${currentToken.isNotEmpty}');
    }

    if (streamUrl != null) {
      info(
          '🩺 DIAGNOSTIC_$context: Stream URL: ${streamUrl.isNotEmpty ? '[SET]' : '[EMPTY]'}');
    }

    info('🩺 DIAGNOSTIC_$context: === END SYSTEM STATE ===');
  }
}
