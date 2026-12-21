import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';

import 'core/dependency_injection.dart';
import 'core/service_locator.dart';
import 'services/diagnostics/spot_diagnostics.dart';
import 'services/now_playing.dart';
import 'services/stream_type.dart';
import 'services/desktop_lifecycle_service.dart';
import 'services/screen_rotation.dart';
import 'services/storage_service.dart';
import 'utils/platform_info.dart';

import 'screens/home_screen.dart';
import 'utils/cli_args.dart';
import 'utils/logger.dart';
import 'utils/insecure_http_overrides.dart';
import 'widgets/rotated_app.dart';

void main(List<String> arguments) {
  // Run everything inside a guarded zone so uncaught async errors land in the
  // on-disk log instead of vanishing. Native crashes (e.g. WebView2) still kill
  // the process, but the log keeps the last lines written right before them.
  runZonedGuarded(() async {
    WidgetsFlutterBinding.ensureInitialized();
    HttpOverrides.global = InsecureHttpOverrides();

    await _initializeCrashLogging();

    // Framework (build/layout/paint) errors.
    FlutterError.onError = (details) {
      Logger.error('Flutter error', 'crash', details.exception, details.stack);
      // Layout overflows are cosmetic; anything else is worth a report on the
      // next start.
      if (!details.toString().contains('overflowed')) {
        SpotDiagnostics.recordCrash(
            'FlutterError', details.exception, details.stack);
      }
      FlutterError.presentError(details);
    };
    // Uncaught errors bubbling up to the engine (async gaps, platform channels).
    WidgetsBinding.instance.platformDispatcher.onError = (error, stack) {
      Logger.error('Uncaught async error', 'crash', error, stack);
      SpotDiagnostics.recordCrash('PlatformDispatcher', error, stack);
      return true;
    };

    final cliArgs = CliArgs.parse(arguments);

    if (DesktopLifecycleService.isSupported) {
      await DesktopLifecycleService.instance.initialize(
        startHidden: cliArgs.startMinimized,
      );
    }

    await PlatformInfo.initialize();

    try {
      await StreamTypePreference.restore();
      // TUNIO_STREAM_TYPE=hls|aac|auto pins the stream for this run, for support.
      final pinnedStream = Platform.environment['TUNIO_STREAM_TYPE'];
      if (pinnedStream != null) {
        StreamTypePreference.selected.value = StreamType.parse(pinnedStream);
      }
    } catch (e) {
      Logger.error('Failed to restore the stream type: $e', 'startup');
    }

    try {
      await ServiceLocator.initialize(cliArgs: cliArgs);
      Logger.info('Application services initialized successfully');
      SpotDiagnostics.instance.attach(
        storage: di.storageService,
        reporting: di.failoverReportingService,
        api: di.apiService,
      );
      SpotDiagnostics.instance.onAppStart().ignore();
    } catch (e, stackTrace) {
      Logger.error('Failed to initialize services', 'startup', e, stackTrace);
      rethrow;
    }

    await NowPlaying.start(
      radioService: di.radioService,
      cachedTrack: di.failoverService.cachedTrack,
    );

    runApp(const TunioApp());
  }, (error, stack) {
    if (_isJustAudioDisposeRace(error)) {
      Logger.warning('just_audio: platform switch outlived a disposed player '
          '(harmless, the player is replaced): $error');
      return;
    }
    Logger.error('Uncaught zone error', 'crash', error, stack);
    SpotDiagnostics.recordCrash('Zone', error, stack);
  });
}

/// just_audio 0.9 returns its own pending platform future when the player is
/// disposed mid-switch (`if (_disposed) return _platform;` inside the future
/// that becomes `_platform`). It surfaces here on every WinRT player reset
/// during a load, after the old player is already gone.
bool _isJustAudioDisposeRace(Object error) =>
    error is ArgumentError &&
    error.toString().contains('Cannot complete a future with itself') &&
    error.toString().contains('AudioPlayerPlatform');

/// Opens the persistent log file under the platform app-support directory
/// (Windows: %APPDATA%\Tunio AI\Tunio Spot\logs\tunio.log; Android:
/// files/logs/tunio.log, next to the native log). Every level is kept, in
/// 4 rotating files of 1 MB. Never throws.
Future<void> _initializeCrashLogging() async {
  try {
    final supportDir = await getApplicationSupportDirectory();
    await Logger.initializeFileLogging(
        '${supportDir.path}${Platform.pathSeparator}logs');
    Logger.info('Log: ${Logger.logFilePath}', 'startup');
  } catch (e) {
    // ignore: avoid_print
    print('Failed to initialize crash logging: $e');
  }
}

class TunioApp extends StatefulWidget {
  const TunioApp({super.key});

  @override
  State<TunioApp> createState() => _TunioAppState();
}

class _TunioAppState extends State<TunioApp> with WidgetsBindingObserver {
  ThemeMode _themeMode = ThemeMode.system;
  late StorageService _storageService;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _setupSystemUI();
    _loadThemePreference();
    ScreenRotation.restore();
  }

  void _loadThemePreference() async {
    try {
      _storageService = await StorageService.getInstance();
      final isDarkModeEnabled = _storageService.isDarkModeEnabled();

      if (isDarkModeEnabled != null) {
        setState(() {
          _themeMode = isDarkModeEnabled ? ThemeMode.dark : ThemeMode.light;
        });
        Logger.info('Theme loaded: ${isDarkModeEnabled ? "Dark" : "Light"}');
      } else {
        Logger.info('No theme preference found, using system default');
      }
    } catch (e) {
      Logger.error('Failed to load theme preference: $e');
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  void _setupSystemUI() {
    SystemChrome.setSystemUIOverlayStyle(const SystemUiOverlayStyle(
      statusBarColor: Colors.transparent,
      statusBarIconBrightness: Brightness.light,
      systemNavigationBarColor: Colors.transparent,
    ));
  }

  void _toggleTheme() async {
    final newThemeMode =
        _themeMode == ThemeMode.dark ? ThemeMode.light : ThemeMode.dark;

    setState(() {
      _themeMode = newThemeMode;
    });

    // Save theme preference
    try {
      await _storageService.setDarkModeEnabled(newThemeMode == ThemeMode.dark);
      Logger.info(
          'Theme saved: ${newThemeMode == ThemeMode.dark ? "Dark" : "Light"}');
    } catch (e) {
      Logger.error('Failed to save theme preference: $e');
    }
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Tunio Radio',
      debugShowCheckedModeBanner: false,
      themeMode: _themeMode,
      theme: _buildLightTheme(),
      darkTheme: _buildDarkTheme(),
      // On Android TV switch to D-pad (directional) navigation for the whole
      // app. Without it MediaQuery.navigationMode stays "traditional", so the
      // PIN field never autofocuses and the on-screen keyboard is never forced
      // open — leaving remote-only users unable to enter their code.
      builder: (context, child) {
        if (child == null) return const SizedBox.shrink();
        if (!PlatformInfo.isTv) return RotatedApp(child: child);
        final media = MediaQuery.of(context);
        return MediaQuery(
          data: media.copyWith(navigationMode: NavigationMode.directional),
          child: RotatedApp(child: child),
        );
      },
      home: HomeScreen(
        onThemeToggle: _toggleTheme,
        themeMode: _themeMode,
      ),
    );
  }

  ThemeData _buildLightTheme() {
    return ThemeData(
      useMaterial3: true,
      brightness: Brightness.light,
      colorScheme: const ColorScheme.light(
        primary: TunioColors.primary,
        secondary: TunioColors.secondary,
        surface: Colors.white,
        onSurface: Colors.black87,
      ),
      scaffoldBackgroundColor: Colors.grey[50],
      appBarTheme: const AppBarTheme(
        backgroundColor: TunioColors.primary,
        elevation: 0,
        foregroundColor: Colors.white,
        titleTextStyle: TextStyle(
          color: Colors.white,
          fontSize: 20,
          fontWeight: FontWeight.w600,
        ),
        iconTheme: IconThemeData(color: Colors.white),
        systemOverlayStyle: SystemUiOverlayStyle.light,
      ),
      elevatedButtonTheme: ElevatedButtonThemeData(
        style: ElevatedButton.styleFrom(
          backgroundColor: TunioColors.primary,
          foregroundColor: Colors.white,
          elevation: 2,
          padding: const EdgeInsets.symmetric(horizontal: 32, vertical: 16),
          shape:
              RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
        ),
      ),
      inputDecorationTheme: InputDecorationTheme(
        filled: true,
        fillColor: Colors.grey[100],
        border: OutlineInputBorder(
          borderRadius: BorderRadius.circular(12),
          borderSide: BorderSide.none,
        ),
        focusedBorder: OutlineInputBorder(
          borderRadius: BorderRadius.circular(12),
          borderSide: const BorderSide(color: TunioColors.primary, width: 2),
        ),
      ),
    );
  }

  ThemeData _buildDarkTheme() {
    return ThemeData(
      useMaterial3: true,
      brightness: Brightness.dark,
      colorScheme: const ColorScheme.dark(
        primary: TunioColors.primary,
        secondary: TunioColors.secondary,
        surface: Color(0xFF1E1E1E),
        onSurface: Colors.white,
      ),
      scaffoldBackgroundColor: const Color(0xFF121212),
      appBarTheme: const AppBarTheme(
        backgroundColor: TunioColors.primary,
        elevation: 0,
        foregroundColor: Colors.white,
        titleTextStyle: TextStyle(
          color: Colors.white,
          fontSize: 20,
          fontWeight: FontWeight.w600,
        ),
        iconTheme: IconThemeData(color: Colors.white),
        systemOverlayStyle: SystemUiOverlayStyle.light,
      ),
      elevatedButtonTheme: ElevatedButtonThemeData(
        style: ElevatedButton.styleFrom(
          backgroundColor: TunioColors.primary,
          foregroundColor: Colors.white,
          elevation: 2,
          padding: const EdgeInsets.symmetric(horizontal: 32, vertical: 16),
          shape:
              RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
        ),
      ),
      inputDecorationTheme: InputDecorationTheme(
        filled: true,
        fillColor: Colors.grey[850],
        border: OutlineInputBorder(
          borderRadius: BorderRadius.circular(12),
          borderSide: BorderSide.none,
        ),
        focusedBorder: OutlineInputBorder(
          borderRadius: BorderRadius.circular(12),
          borderSide: const BorderSide(color: TunioColors.primary, width: 2),
        ),
      ),
    );
  }
}

/// App color constants
class TunioColors {
  static const Color primary = Color(0xFF48525C);
  static const Color primaryDark = Color(0xFF3A444E);
  static const Color secondary = Color(0xFF5A6670);
  static const Color accent = Color(0xFF06B6D4);
  static const Color success = Color(0xFF10B981);
  static const Color warning = Color(0xFFF59E0B);
  static const Color error = Color(0xFFEF4444);
}
