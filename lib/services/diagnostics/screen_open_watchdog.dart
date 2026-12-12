import 'dart:async';

/// The page a native screen was asked to show, and the link URL it came from.
typedef ScreenOpen = ({String loadedUrl, String linkUrl});

/// Follows one open of the native (Android) screen until the activity says it
/// is up.
///
/// Android drops an activity start from the background without a word, and
/// the Dart side would then believe forever that the screen is shown. When the
/// activity has not reported itself within [timeout], the native side is asked
/// whether the activity exists at all: one that does (created, just not in
/// front yet: a sleeping TV, a slow boot) is left alone; only an open that
/// never produced an activity is given up on, so a later trigger can try
/// again. An activity that comes up after being given up on is handed back by
/// [opened] for the caller to track again.
class ScreenOpenWatchdog {
  ScreenOpenWatchdog({
    required this.timeout,
    required this.isNativeScreenAlive,
    required this.isStillPending,
    required this.onSlow,
    required this.onAbandoned,
  });

  final Duration timeout;

  /// Whether the native screen activity exists (even if not resumed).
  final Future<bool> Function() isNativeScreenAlive;

  /// Whether the caller still believes the screen is being shown.
  final bool Function() isStillPending;

  /// The activity exists but has not come to the front in time.
  final void Function(ScreenOpen open) onSlow;

  /// No activity came of the open: the caller forgets it.
  final void Function(ScreenOpen open) onAbandoned;

  Timer? _timer;
  ScreenOpen? _armed;
  ScreenOpen? _abandoned;

  bool get isArmed => _armed != null;

  void arm(ScreenOpen open) {
    cancel();
    _abandoned = null;
    _armed = open;
    _timer = Timer(timeout, () => _expired(open));
  }

  Future<void> _expired(ScreenOpen open) async {
    _timer = null;
    if (!identical(_armed, open) || !isStillPending()) return;
    var alive = false;
    try {
      alive = await isNativeScreenAlive();
    } catch (_) {
      alive = false;
    }
    if (!identical(_armed, open) || !isStillPending()) return;
    _armed = null;
    if (alive) {
      onSlow(open);
      return;
    }
    _abandoned = open;
    onAbandoned(open);
  }

  /// The native screen reported itself up. Returns the open given up on
  /// earlier when this is that late activity.
  ScreenOpen? opened() {
    cancel();
    final lateOpen = _abandoned;
    _abandoned = null;
    return lateOpen;
  }

  /// Stops waiting; an open already given up on can still be handed back.
  void cancel() {
    _timer?.cancel();
    _timer = null;
    _armed = null;
  }

  /// The native screen is gone: nothing to wait for or hand back.
  void forget() {
    cancel();
    _abandoned = null;
  }
}
