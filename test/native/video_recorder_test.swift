import AVFoundation

// Run on macOS, without a camera or Flutter engine:
// swiftc darwin/mobile_scanner/Sources/mobile_scanner/VideoRecorder.swift \
//   darwin/mobile_scanner/Sources/mobile_scanner/RecordingOverlay.swift \
//   test/native/video_recorder_test.swift -o /tmp/video_recorder_test
// /tmp/video_recorder_test
@main
struct VideoRecorderTests {
    static let video: [String: Any] = [
        AVVideoCodecKey: AVVideoCodecType.h264,
        AVVideoWidthKey: 64,
        AVVideoHeightKey: 64
    ]
    static let audio: [String: Any] = [
        AVFormatIDKey: kAudioFormatMPEG4AAC,
        AVNumberOfChannelsKey: 1,
        AVSampleRateKey: 44100,
        AVEncoderBitRateKey: 64000
    ]

    static func check(_ condition: @autoclosure () -> Bool, _ message: String) {
        precondition(condition(), message)
    }

    static func wait(_ condition: () -> Bool) {
        let deadline = Date().addingTimeInterval(10)
        while !condition() && Date() < deadline {
            RunLoop.main.run(until: Date().addingTimeInterval(0.01))
        }
        check(condition(), "Timed out waiting for recorder completion")
    }

    static func frame(_ index: Int64, width: Int = 64, height: Int = 64) -> CMSampleBuffer {
        var pixelBuffer: CVPixelBuffer?
        check(CVPixelBufferCreate(kCFAllocatorDefault, width, height, kCVPixelFormatType_32BGRA,
                                 nil, &pixelBuffer) == kCVReturnSuccess, "Create pixel buffer")
        let buffer = pixelBuffer!
        CVPixelBufferLockBaseAddress(buffer, [])
        memset(CVPixelBufferGetBaseAddress(buffer), 128, CVPixelBufferGetDataSize(buffer))
        CVPixelBufferUnlockBaseAddress(buffer, [])
        var format: CMVideoFormatDescription?
        check(CMVideoFormatDescriptionCreateForImageBuffer(allocator: kCFAllocatorDefault,
                                                          imageBuffer: buffer,
                                                          formatDescriptionOut: &format) == noErr,
              "Create video format")
        var timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                        presentationTimeStamp: CMTime(value: index, timescale: 30),
                                        decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        check(CMSampleBufferCreateReadyWithImageBuffer(allocator: kCFAllocatorDefault,
                                                      imageBuffer: buffer,
                                                      formatDescription: format!,
                                                      sampleTiming: &timing,
                                                      sampleBufferOut: &sample) == noErr,
              "Create sample buffer")
        return sample!
    }

    static func audioSample(_ index: Int64) -> CMSampleBuffer {
        let sampleCount = 1470
        var description = AudioStreamBasicDescription(
            mSampleRate: 44100,
            mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
            mBytesPerPacket: 2,
            mFramesPerPacket: 1,
            mBytesPerFrame: 2,
            mChannelsPerFrame: 1,
            mBitsPerChannel: 16,
            mReserved: 0
        )
        var format: CMAudioFormatDescription?
        check(CMAudioFormatDescriptionCreate(allocator: kCFAllocatorDefault,
                                             asbd: &description,
                                             layoutSize: 0, layout: nil,
                                             magicCookieSize: 0, magicCookie: nil,
                                             extensions: nil,
                                             formatDescriptionOut: &format) == noErr,
              "Create audio format")
        var blockBuffer: CMBlockBuffer?
        check(CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault,
                                                memoryBlock: nil,
                                                blockLength: sampleCount * 2,
                                                blockAllocator: kCFAllocatorDefault,
                                                customBlockSource: nil,
                                                offsetToData: 0,
                                                dataLength: sampleCount * 2,
                                                flags: 0,
                                                blockBufferOut: &blockBuffer) == noErr,
              "Create audio buffer")
        check(CMBlockBufferFillDataBytes(with: 0, blockBuffer: blockBuffer!,
                                         offsetIntoDestination: 0,
                                         dataLength: sampleCount * 2) == noErr,
              "Fill audio buffer")
        var sample: CMSampleBuffer?
        check(CMAudioSampleBufferCreateReadyWithPacketDescriptions(
            allocator: kCFAllocatorDefault,
            dataBuffer: blockBuffer!,
            formatDescription: format!,
            sampleCount: sampleCount,
            presentationTimeStamp: CMTime(value: index * Int64(sampleCount), timescale: 44100),
            packetDescriptions: nil,
            sampleBufferOut: &sample
        ) == noErr, "Create audio sample")
        return sample!
    }

    static func main() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let recorder = VideoRecorder()
        let first = directory.appendingPathComponent("empty.mp4")
        var events: [String] = []
        try recorder.startRecording(to: first, videoSettings: video, audioSettings: audio) { url, _ in
            check(Thread.isMainThread, "File callback must run on main")
            check(url == nil, "No frames must not report a successful video")
            events.append("file")
        }
        do {
            try recorder.startRecording(to: directory.appendingPathComponent("rejected.mp4"),
                                        videoSettings: video, audioSettings: audio) { _, _ in
                preconditionFailure("Rejected start must not replace the first completion")
            }
            preconditionFailure("Duplicate start must fail")
        } catch VideoRecorder.RecordingError.alreadyRecording {}
        recorder.stopRecording { events.append("stop1") }
        recorder.stopRecording { events.append("stop2") }
        wait { events.count == 3 }
        check(events == ["file", "stop1", "stop2"], "Publish exactly one file before replying to both stops")
        check(!FileManager.default.fileExists(atPath: first.path), "Remove empty output")
        recorder.stopRecording { events.append("idleStop") }
        wait { events.count == 4 }
        check(events.filter { $0 == "file" }.count == 1, "Idle stop must not emit a second result")
        print("PASS: duplicate start, repeated/idle stop, empty output cleanup and main-thread callbacks")

        // Reuse the same recorder after its previous completion and create real footage.
        let second = directory.appendingPathComponent("video.mp4")
        var saved: URL?
        var finished = false
        var reply = false
        try recorder.startRecording(to: second, videoSettings: video, audioSettings: audio) { url, overlaid in
            check(Thread.isMainThread, "Successful file callback must run on main")
            check(!overlaid, "A recording without an overlay is not reported as overlaid")
            saved = url
            finished = true
        }
        for index in 0..<15 {
            recorder.append(sampleBuffer: frame(Int64(index)))
            recorder.append(sampleBuffer: audioSample(Int64(index)))
            RunLoop.main.run(until: Date().addingTimeInterval(0.01))
        }
        recorder.stopRecording {
            check(finished, "File result must precede stop reply")
            reply = true
        }
        wait { reply }
        check(saved == second, "Successful finalize must return its own output URL")
        let asset = AVURLAsset(url: second)
        check(!asset.tracks(withMediaType: .video).isEmpty, "Finalized output must contain a readable video track")
        check(asset.duration.seconds > 0, "Finalized video must have positive duration")
        check(asset.tracks(withMediaType: .audio).count == 1, "Authorized recording must retain its audio track")
        print("PASS: recorder reuse, real audio/video frames, playable output and callback order")

        let silent = directory.appendingPathComponent("silent.mp4")
        var silentSaved: URL?
        var silentFinished = false
        try recorder.startRecording(to: silent, videoSettings: video, audioSettings: nil) { url, _ in
            check(Thread.isMainThread, "Silent file callback must run on main")
            silentSaved = url
            silentFinished = true
        }
        // Stray audio buffers must not create an audio track in a video-only recording.
        for index in 0..<15 {
            recorder.append(sampleBuffer: frame(Int64(index)))
            recorder.append(sampleBuffer: audioSample(Int64(index)))
            RunLoop.main.run(until: Date().addingTimeInterval(0.01))
        }
        var silentStopped = false
        recorder.stopRecording {
            check(silentFinished, "Silent file result must precede stop reply")
            silentStopped = true
        }
        wait { silentStopped }
        check(silentSaved == silent, "Video-only recording must finalize successfully")
        let silentAsset = AVURLAsset(url: silent)
        check(silentAsset.tracks(withMediaType: .video).count == 1, "Silent output must contain video")
        check(silentAsset.tracks(withMediaType: .audio).isEmpty, "Silent output must not contain an audio track")
        check(silentAsset.duration.seconds > 0, "Silent output must have positive duration")
        print("PASS: video-only recording produces playable MP4 without an audio track")

        let silentEmpty = directory.appendingPathComponent("silent-empty.mp4")
        var silentEmptyFinished = false
        try recorder.startRecording(to: silentEmpty, videoSettings: video, audioSettings: nil) { url, _ in
            check(url == nil, "Video-only recording without frames must not report success")
            silentEmptyFinished = true
        }
        recorder.stopRecording {}
        wait { silentEmptyFinished }
        check(!FileManager.default.fileExists(atPath: silentEmpty.path), "Remove empty video-only output")
        print("PASS: video-only empty output cleanup and reuse after audio recording")

        // AVAssetWriter must not overwrite an existing file or leave stale state on failure.
        do {
            try recorder.startRecording(to: second, videoSettings: video, audioSettings: audio) { _, _ in
                preconditionFailure("Failed writer initialization must not register a completion")
            }
            preconditionFailure("Existing output must fail writer initialization")
        } catch {}
        let third = directory.appendingPathComponent("after-failed-start.mp4")
        var recovered = false
        try recorder.startRecording(to: third, videoSettings: video, audioSettings: audio) { _, _ in recovered = true }
        recorder.stopRecording {}
        wait { recovered }
        check(FileManager.default.fileExists(atPath: second.path), "Failed start must preserve earlier video")
        print("PASS: existing output rejection preserves footage and permits retry")

        try checkOverlay(in: directory, recorder: recorder)
    }

    /// Reads the red channel at (x, y), with the origin at the top-left corner.
    static func red(_ image: CGImage, _ x: Int, _ y: Int) -> Int {
        let bitmap = CGContext(data: nil, width: image.width, height: image.height, bitsPerComponent: 8,
                               bytesPerRow: image.width * 4, space: CGColorSpaceCreateDeviceRGB(),
                               bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        bitmap.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        let pixels = bitmap.data!.assumingMemoryBound(to: UInt8.self)
        return Int(pixels[(y * image.width + x) * 4])
    }

    static func checkOverlay(in directory: URL, recorder: VideoRecorder) throws {
        let utc = RecordingOverlay(title: "  17606.260517.HV.VN ", utcOffsetSeconds: 7 * 3600)
        check(utc.lines(at: Date(timeIntervalSince1970: 0)) == ["17606.260517.HV.VN", "01-01-1970 07:00:00"],
              "Overlay prints the trimmed title and the time in the given offset")
        check(RecordingOverlay(title: " ", utcOffsetSeconds: 0).lines(at: Date(timeIntervalSince1970: 59)) ==
              ["01-01-1970 00:00:59"], "Blank title is skipped")
        check(RecordingOverlay(arguments: nil) == nil, "No overlay argument means no overlay")
        let parsed = RecordingOverlay(arguments: ["title": "A", "utcOffsetSeconds": NSNumber(value: -3600)])
        check(parsed?.lines(at: Date(timeIntervalSince1970: 3600)) == ["A", "01-01-1970 00:00:00"],
              "Parses the method channel arguments")

        // A 3:4 source filled into a 9:16 output, like the camera frames.
        let output = directory.appendingPathComponent("overlay.mp4")
        let settings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: 360,
            AVVideoHeightKey: 640,
            AVVideoScalingModeKey: AVVideoScalingModeResizeAspectFill,
        ]
        var saved: URL?
        var overlaid = false
        try recorder.startRecording(to: output, videoSettings: settings, audioSettings: nil, overlay: utc) {
            saved = $0
            overlaid = $1
        }
        for index in 0..<30 {
            recorder.append(sampleBuffer: frame(Int64(index), width: 480, height: 640))
            RunLoop.main.run(until: Date().addingTimeInterval(0.005))
        }
        var stopped = false
        recorder.stopRecording { stopped = true }
        wait { stopped }
        check(saved == output, "Overlay recording must finalize successfully")
        check(overlaid, "Every frame carried the overlay, so the recording is reported as overlaid")

        let asset = AVURLAsset(url: output)
        let track = asset.tracks(withMediaType: .video).first!
        check(track.naturalSize == CGSize(width: 360, height: 640), "Overlay frames are rendered at the output size")
        let generator = AVAssetImageGenerator(asset: asset)
        generator.requestedTimeToleranceBefore = .zero
        generator.requestedTimeToleranceAfter = .zero
        let image = try generator.copyCGImage(at: CMTime(value: 15, timescale: 30), actualTime: nil)
        // Font 13 (360 * 0.037), margin 8, padding 5: the box starts at (8, 8).
        check(red(image, 10, 10) < 100, "Top-left corner shows the dark box over the gray frame")
        check(abs(red(image, 180, 400) - 128) < 12, "The rest of the frame keeps the camera image")
        var brightest = 0
        for y in 12..<44 { for x in 12..<140 { brightest = max(brightest, red(image, x, y)) } }
        check(brightest > 200, "White overlay text is drawn inside the box")
        print("PASS: overlay renders the title and date/time box at the top-left of the output size")
    }
}
