import 'package:flutter_test/flutter_test.dart';
import 'package:tunio_radio_player/services/diagnostics/screen_open_watchdog.dart';

void main() {
  const open = (loadedUrl: 'https://s.tunio.ai/x?embedded=1', linkUrl: 'u');
  const timeout = Duration(milliseconds: 20);
  Future<void> afterTimeout() =>
      Future<void>.delayed(timeout + const Duration(milliseconds: 30));

  late bool alive;
  late bool pending;
  late List<String> calls;
  late ScreenOpenWatchdog watchdog;

  setUp(() {
    alive = false;
    pending = true;
    calls = [];
    watchdog = ScreenOpenWatchdog(
      timeout: timeout,
      isNativeScreenAlive: () async => alive,
      isStillPending: () => pending,
      onSlow: (_) => calls.add('slow'),
      onAbandoned: (_) => calls.add('abandoned'),
    );
  });

  tearDown(() => watchdog.forget());

  test('gives up on an open that produced no activity', () async {
    watchdog.arm(open);
    await afterTimeout();
    expect(calls, ['abandoned']);
    expect(watchdog.isArmed, isFalse);
  });

  test('leaves an existing activity that is not in front yet alone', () async {
    alive = true;
    watchdog.arm(open);
    await afterTimeout();
    expect(calls, ['slow']);
    expect(watchdog.opened(), isNull);
  });

  test('a native check that fails counts as no activity', () async {
    watchdog = ScreenOpenWatchdog(
      timeout: timeout,
      isNativeScreenAlive: () async => throw StateError('no channel'),
      isStillPending: () => pending,
      onSlow: (_) => calls.add('slow'),
      onAbandoned: (_) => calls.add('abandoned'),
    );
    watchdog.arm(open);
    await afterTimeout();
    expect(calls, ['abandoned']);
  });

  test('a screen reported in time cancels the watchdog', () async {
    watchdog.arm(open);
    expect(watchdog.opened(), isNull);
    await afterTimeout();
    expect(calls, isEmpty);
  });

  test('a screen closed meanwhile is not given up on', () async {
    watchdog.arm(open);
    pending = false;
    await afterTimeout();
    expect(calls, isEmpty);
  });

  test('hands back a late activity once, for the caller to track again',
      () async {
    watchdog.arm(open);
    await afterTimeout();
    expect(calls, ['abandoned']);
    expect(watchdog.opened(), open);
    expect(watchdog.opened(), isNull);
  });

  test('a closed native screen is not handed back later', () async {
    watchdog.arm(open);
    await afterTimeout();
    watchdog.forget();
    expect(watchdog.opened(), isNull);
  });

  test('re-arming replaces the pending open', () async {
    const next = (loadedUrl: 'https://s.tunio.ai/y?embedded=1', linkUrl: 'v');
    watchdog.arm(open);
    watchdog.arm(next);
    await afterTimeout();
    expect(calls, ['abandoned']);
    expect(watchdog.opened(), next);
  });
}
