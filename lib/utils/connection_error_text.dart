/// What a person at the point reads when a connection fails. The raw error
/// stays in the log; on screen it says what went wrong and what to check.
String connectionErrorText(String raw, {required bool isWindows}) {
  if (raw.contains('setAudioSource operation timed out')) {
    return isWindows
        ? 'Windows could not start audio playback. Check that a speaker or '
            'audio output is connected and enabled in Sound settings.'
        : 'The stream did not start in time. Spot keeps trying.';
  }
  return raw;
}
