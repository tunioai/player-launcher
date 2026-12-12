import 'dart:ffi';
import 'dart:io';

import 'package:device_info_plus/device_info_plus.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:webview_windows/webview_windows.dart' as ww;

import '../../utils/logger.dart';
import '../../utils/platform_info.dart';

/// What the device is: collected once per start (and refreshed rarely) for
/// the hello frame and the `device_info` event. Best effort throughout.
class DeviceFacts {
  static const MethodChannel _channel = MethodChannel('ai.tunio/diagnostics');
  static const String flavor =
      String.fromEnvironment('APP_FLAVOR', defaultValue: 'play');

  /// Full native facts (Android), or the Windows equivalents.
  static Future<Map<String, dynamic>> collect() async {
    final facts = <String, dynamic>{};
    try {
      if (Platform.isAndroid) {
        final native = await _channel
            .invokeMapMethod<String, dynamic>('getDeviceFacts')
            .timeout(const Duration(seconds: 10));
        if (native != null) facts.addAll(_plain(native));
      } else if (Platform.isWindows) {
        facts.addAll(await _windowsFacts());
      } else {
        facts['os'] = Platform.operatingSystem;
        facts['os_version'] = Platform.operatingSystemVersion;
      }
    } catch (e) {
      facts['facts_error'] = e.toString();
      Logger.warning('Device facts incomplete: $e', 'Diagnostics');
    }
    facts['screen'] = _flutterDisplay();
    return facts;
  }

  /// How and when this process started (Android: launch source and the
  /// reasons previous processes ended).
  static Future<Map<String, dynamic>> startInfo() async {
    try {
      if (Platform.isAndroid) {
        final native = await _channel
            .invokeMapMethod<String, dynamic>('getStartInfo')
            .timeout(const Duration(seconds: 10));
        return native == null ? <String, dynamic>{} : _plain(native);
      }
      if (Platform.isWindows) {
        final uptime = _windowsUptimeSeconds();
        return {if (uptime != null) 'uptime_s': uptime};
      }
    } catch (e) {
      return {'start_info_error': e.toString()};
    }
    return <String, dynamic>{};
  }

  static Future<String?> captureLogcat() async {
    if (!Platform.isAndroid) return null;
    try {
      return await _channel
          .invokeMethod<String>('captureLogcat')
          .timeout(const Duration(seconds: 15));
    } catch (e) {
      return 'logcat capture failed: $e';
    }
  }

  /// The compact, slow-changing summary the server keeps per device: no
  /// clocks, sizes rounded, under 4 KB.
  static Map<String, dynamic> compact(
    Map<String, dynamic> facts, {
    required bool? linkHasStream,
    required bool? linkHasScreen,
  }) {
    final version = PlatformInfo.appVersion.split('+');
    final webview = _map(facts['webview']);
    final chrome = _map(facts['chrome']);
    final storage = _map(facts['storage']);
    final memory = _map(facts['memory']);
    final home = _map(facts['default_home']);
    final boot = _map(facts['boot_autostart']);
    final display = _map(facts['display']);
    final screen = _map(facts['screen']);
    final result = <String, dynamic>{
      'app_version': version.first,
      'app_build': version.length > 1 ? version[1] : null,
      'flavor': flavor,
      'os': facts['os'] ?? Platform.operatingSystem,
      'os_version': facts['os_version'],
      'os_build': facts['os_build'] ?? facts['build_id'],
      'sdk_int': facts['sdk_int'],
      'manufacturer': facts['manufacturer'],
      'model': facts['model'] ?? PlatformInfo.deviceModel,
      'board': facts['board'],
      'hardware': facts['hardware'],
      'is_tv': PlatformInfo.isTv,
      'webview_package': webview?['package'],
      'webview_version': webview?['version'],
      'webview_ok': facts['webview_can_create'],
      'webview_error': facts['webview_error'],
      'chrome_version': chrome?['version'],
      'webview2_version': facts['webview2_version'],
      'storage_free_mb': _roundMb(storage?['free_bytes'], 100),
      'storage_total_mb': _roundMb(storage?['total_bytes'], 1),
      'disk_free_mb': facts['disk_free_mb'] == null
          ? null
          : ((facts['disk_free_mb'] as num) / 100).round() * 100,
      'ram_total_mb': _roundMb(memory?['total_bytes'], 1) ?? facts['ram_mb'],
      'low_ram': memory?['low_ram_device'],
      'is_default_home': home?['is_spot'],
      'boot_autostart': boot == null
          ? null
          : (boot['enabled_setting'] == true &&
              boot['receiver_enabled'] == true),
      'battery_opt_whitelisted': facts['battery_optimization_ignored'],
      'screen_w': display?['width_px'] ?? screen?['width_px'],
      'screen_h': display?['height_px'] ?? screen?['height_px'],
      'density': display?['density'] ?? screen?['pixel_ratio'],
      'rotation': display?['rotation'],
      'auto_rotate': display?['auto_rotate'],
      'link_has_stream': linkHasStream,
      'link_has_screen': linkHasScreen,
      'link_screen_only': linkHasStream == null || linkHasScreen == null
          ? null
          : (linkHasScreen && !linkHasStream),
    };
    result.removeWhere((_, value) => value == null);
    return result;
  }

  static int? _roundMb(Object? bytes, int step) {
    if (bytes is! num) return null;
    final mb = bytes / (1024 * 1024);
    return (mb / step).round() * step;
  }

  static Map<String, dynamic>? _map(Object? value) =>
      value is Map ? value.cast<String, dynamic>() : null;

  static Map<String, dynamic> _plain(Map<Object?, Object?> map) {
    return map
        .map((key, value) => MapEntry(key.toString(), _plainValue(value)));
  }

  static Object? _plainValue(Object? value) {
    if (value is Map) return _plain(value.cast<Object?, Object?>());
    if (value is List) return value.map(_plainValue).toList();
    return value;
  }

  static Map<String, dynamic>? _flutterDisplay() {
    try {
      final displays = WidgetsBinding.instance.platformDispatcher.displays;
      if (displays.isEmpty) return null;
      final display = displays.first;
      return {
        'width_px': display.size.width.round(),
        'height_px': display.size.height.round(),
        'pixel_ratio': display.devicePixelRatio,
        'refresh_rate': display.refreshRate.round(),
      };
    } catch (_) {
      return null;
    }
  }

  static Future<Map<String, dynamic>> _windowsFacts() async {
    final facts = <String, dynamic>{'os': 'windows'};
    try {
      final info = await DeviceInfoPlugin().windowsInfo;
      facts['os_version'] = '${info.productName} ${info.displayVersion}'.trim();
      facts['os_build'] = info.buildNumber.toString();
      facts['build_lab'] = info.buildLabEx;
      facts['ram_mb'] = info.systemMemoryInMegabytes;
      facts['cpu_cores'] = info.numberOfCores;
      facts['edition'] = info.editionId;
    } catch (e) {
      facts['windows_info_error'] = e.toString();
    }
    try {
      facts['webview2_version'] = await ww.WebviewController.getWebViewVersion()
          .timeout(const Duration(seconds: 10));
    } catch (e) {
      facts['webview2_error'] = e.toString();
    }
    final free = _windowsDiskFreeMb();
    if (free != null) facts['disk_free_mb'] = free;
    return facts;
  }

  static int? _windowsUptimeSeconds() {
    try {
      final kernel = DynamicLibrary.open('kernel32.dll');
      final tick = kernel
          .lookupFunction<Uint64 Function(), int Function()>('GetTickCount64');
      return tick() ~/ 1000;
    } catch (_) {
      return null;
    }
  }

  // Free space of the disk Spot runs from (GetDiskFreeSpaceExW on the
  // current directory). Through FFI rather than a child process, which would
  // flash a console window over a venue's screen.
  static int? _windowsDiskFreeMb() {
    try {
      final kernel = DynamicLibrary.open('kernel32.dll');
      final localAlloc = kernel.lookupFunction<
          Pointer<Uint64> Function(Uint32, IntPtr),
          Pointer<Uint64> Function(int, int)>('LocalAlloc');
      final localFree = kernel.lookupFunction<IntPtr Function(Pointer<Uint64>),
          int Function(Pointer<Uint64>)>('LocalFree');
      final getFree = kernel.lookupFunction<
          Int32 Function(
              Pointer<Void>, Pointer<Uint64>, Pointer<Uint64>, Pointer<Uint64>),
          int Function(Pointer<Void>, Pointer<Uint64>, Pointer<Uint64>,
              Pointer<Uint64>)>('GetDiskFreeSpaceExW');
      final buffer = localAlloc(0x40, 24);
      if (buffer.address == 0) return null;
      try {
        final ok = getFree(nullptr, buffer, buffer + 1, buffer + 2);
        if (ok == 0) return null;
        return buffer.value ~/ (1024 * 1024);
      } finally {
        localFree(buffer);
      }
    } catch (_) {
      return null;
    }
  }
}
