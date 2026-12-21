import 'package:flutter_test/flutter_test.dart';
import 'package:tunio_radio_player/utils/connection_error_text.dart';

void main() {
  const timeout = 'Connection failed: Exception: Failed to start audio: '
      'TimeoutException: setAudioSource operation timed out';

  test('a load timeout on Windows points at the audio output', () {
    expect(connectionErrorText(timeout, isWindows: true),
        contains('Windows could not start audio playback'));
  });

  test('a load timeout elsewhere says Spot keeps trying', () {
    expect(connectionErrorText(timeout, isWindows: false),
        'The stream did not start in time. Spot keeps trying.');
  });

  test('other errors pass through', () {
    expect(connectionErrorText('Invalid PIN', isWindows: true), 'Invalid PIN');
  });
}
