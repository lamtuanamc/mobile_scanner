import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_scanner/mobile_scanner.dart';
import 'package:mobile_scanner/src/method_channel/mobile_scanner_method_channel.dart';

class _CameraPlatform extends MethodChannelMobileScanner {
  final starts = <StartOptions>[];

  @override
  Stream<Map<Object?, Object?>> get eventsStream => const Stream.empty();

  @override
  Stream<DeviceOrientation> get deviceOrientationChangedStream =>
      const Stream.empty();

  @override
  Future<MobileScannerViewAttributes> start(StartOptions options) async {
    starts.add(options);
    return MobileScannerViewAttributes(
      cameraDirection: options.cameraDirection,
      numberOfCameras: 2,
      currentTorchMode: TorchState.off,
      size: const Size(640, 480),
    );
  }

  @override
  Future<void> stop({bool force = false}) async {}

  @override
  Future<void> dispose() async {}
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  late _CameraPlatform native;
  late MobileScannerController controller;

  setUp(() {
    native = _CameraPlatform();
    MobileScannerPlatform.instance = native;
    controller = MobileScannerController(autoStart: false)..attach();
  });

  tearDown(() async {
    await controller.dispose();
  });

  test('existing callers keep video capture enabled', () async {
    await controller.start();
    expect(native.starts.single.enableVideoRecording, isTrue);
    expect(native.starts.single.toMap()['enableVideoRecording'], isTrue);
  });

  test(
    'scan-only setting reaches the platform and survives restart and camera switch',
    () async {
      await controller.start(enableVideoRecording: false);
      await controller.stop();
      await controller.start();
      await controller.switchCamera();
      expect(native.starts.map((options) => options.enableVideoRecording), [
        false,
        false,
        false,
      ]);
      expect(native.starts.last.cameraDirection, CameraFacing.front);
      expect(native.starts.last.toMap()['enableVideoRecording'], isFalse);
    },
  );

  test('recording can be enabled again after stopping', () async {
    await controller.start(enableVideoRecording: false);
    await controller.stop();
    await controller.start(enableVideoRecording: true);
    expect(native.starts.map((options) => options.enableVideoRecording), [
      false,
      true,
    ]);
  });

  test(
    'changing a start option does not silently reconfigure a running camera',
    () async {
      await controller.start(enableVideoRecording: false);
      await controller.start(enableVideoRecording: true);
      expect(native.starts, hasLength(1));
      expect(controller.enableVideoRecording, isFalse);
    },
  );

  test('constructor supports scan-only automatic starts', () async {
    await controller.dispose();
    controller = MobileScannerController(
      autoStart: false,
      enableVideoRecording: false,
    )..attach();
    await controller.start();
    expect(native.starts.single.enableVideoRecording, isFalse);
  });
}
