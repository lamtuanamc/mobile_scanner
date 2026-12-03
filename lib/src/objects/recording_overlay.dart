/// Text burned into every recorded video frame, in the top-left corner:
/// an optional [title] line followed by the frame's date and time
/// (`dd-MM-yyyy HH:mm:ss`), taken from the device clock while recording.
///
/// The preview and barcode scanning are not affected.
class RecordingOverlay {
  /// Create a new [RecordingOverlay].
  const RecordingOverlay({this.title, this.utcOffset = Duration.zero});

  /// The first line, for example an order code. Skipped when null or empty.
  final String? title;

  /// The offset from UTC used to print the date and time.
  final Duration utcOffset;

  /// The arguments sent to the platform.
  Map<String, Object?> toMap() => {
    'title': title,
    'utcOffsetSeconds': utcOffset.inSeconds,
  };
}
