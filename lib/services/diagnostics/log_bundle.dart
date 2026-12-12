import 'dart:convert';
import 'dart:io';
import 'dart:isolate';

/// One section of an uploaded log: a file read from disk, or text in hand.
class LogSection {
  final String title;
  final String? path;
  final String? text;

  const LogSection.file(this.title, String this.path) : text = null;

  const LogSection.text(this.title, String this.text) : path = null;
}

/// Builds the gzip body of a log upload off the UI isolate: the sections
/// concatenated in order, each under a `===== title =====` header. When the
/// result is over [maxGzipBytes] the oldest file sections go first, then the
/// head of the oldest remaining one, until it fits.
Future<List<int>> buildLogBundle(
  List<LogSection> sections, {
  int maxGzipBytes = 5 * 1024 * 1024 - 64 * 1024,
}) {
  return Isolate.run(() => buildLogBundleSync(sections, maxGzipBytes));
}

List<int> buildLogBundleSync(List<LogSection> sections, int maxGzipBytes) {
  final parts = <({String title, String body, bool fromFile})>[];
  for (final section in sections) {
    String body;
    if (section.path != null) {
      try {
        final file = File(section.path!);
        if (!file.existsSync()) continue;
        body = utf8.decode(file.readAsBytesSync(), allowMalformed: true);
      } catch (e) {
        body = 'unreadable: $e\n';
      }
    } else {
      body = section.text ?? '';
    }
    parts.add(
        (title: section.title, body: body, fromFile: section.path != null));
  }

  List<int> encode() {
    final buffer = StringBuffer();
    for (final part in parts) {
      buffer
        ..write('\n===== ${part.title} =====\n')
        ..write(part.body);
      if (!part.body.endsWith('\n')) buffer.write('\n');
    }
    return gzip.encode(utf8.encode(buffer.toString()));
  }

  var bytes = encode();
  while (bytes.length > maxGzipBytes) {
    final index = parts.indexWhere((part) => part.fromFile);
    if (index < 0) break;
    final part = parts[index];
    final remaining = parts.where((p) => p.fromFile).length;
    if (remaining > 1) {
      parts.removeAt(index);
    } else {
      final keep = part.body.length ~/ 2;
      if (keep < 1024) break;
      parts[index] = (
        title: '${part.title} (head cut)',
        body: part.body.substring(part.body.length - keep),
        fromFile: true,
      );
    }
    bytes = encode();
  }
  return bytes;
}
