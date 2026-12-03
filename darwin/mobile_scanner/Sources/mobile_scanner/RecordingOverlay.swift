import CoreGraphics
import CoreImage
import CoreText
import CoreVideo
import Foundation

/// Burns a title line and the date/time of each frame into recorded video,
/// in the top-left corner on a translucent dark box.
final class RecordingOverlay {
    private let title: String?
    private let formatter = DateFormatter()
    // Camera frames are already in the output color space; skip color management.
    private let context = CIContext(options: [.workingColorSpace: NSNull()])
    private var cachedText: String?
    private var cachedImage: CIImage?
    private var cachedFontSize: CGFloat = 0

    init(title: String?, utcOffsetSeconds: Int) {
        let trimmed = title?.trimmingCharacters(in: .whitespacesAndNewlines)
        self.title = trimmed?.isEmpty == false ? trimmed : nil
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "dd-MM-yyyy HH:mm:ss"
        formatter.timeZone = TimeZone(secondsFromGMT: utcOffsetSeconds) ?? TimeZone.current
    }

    /// Parses the `overlay` argument of `startRecording`, or nil when absent.
    convenience init?(arguments: Any?) {
        guard let arguments = arguments as? [String: Any] else { return nil }
        self.init(title: arguments["title"] as? String,
                  utcOffsetSeconds: (arguments["utcOffsetSeconds"] as? NSNumber)?.intValue ?? 0)
    }

    func lines(at date: Date) -> [String] {
        return [title, formatter.string(from: date)].compactMap { $0 }
    }

    /// Scales `source` to fill `output` like `AVVideoScalingModeResizeAspectFill`,
    /// then draws the overlay text for `date` on top.
    func render(_ source: CVPixelBuffer, into output: CVPixelBuffer, at date: Date) -> Bool {
        let outputWidth = CGFloat(CVPixelBufferGetWidth(output))
        let outputHeight = CGFloat(CVPixelBufferGetHeight(output))
        let sourceWidth = CGFloat(CVPixelBufferGetWidth(source))
        let sourceHeight = CGFloat(CVPixelBufferGetHeight(source))
        guard outputWidth > 0, outputHeight > 0, sourceWidth > 0, sourceHeight > 0 else { return false }

        let scale = max(outputWidth / sourceWidth, outputHeight / sourceHeight)
        let offsetX = (sourceWidth * scale - outputWidth) / 2
        let offsetY = (sourceHeight * scale - outputHeight) / 2
        let frame = CIImage(cvPixelBuffer: source)
            .transformed(by: CGAffineTransform(scaleX: scale, y: scale)
                .concatenating(CGAffineTransform(translationX: -offsetX, y: -offsetY)))

        let fontSize = (min(outputWidth, outputHeight) * 0.037).rounded()
        var image = frame
        if let text = textImage(lines: lines(at: date), fontSize: fontSize) {
            // Core Image puts the origin at the bottom-left corner.
            let margin = (fontSize * 0.6).rounded()
            let y = outputHeight - margin - text.extent.height
            image = text.transformed(by: CGAffineTransform(translationX: margin, y: y))
                .composited(over: frame)
        }

        let destination = CIRenderDestination(pixelBuffer: output)
        do {
            try context.startTask(toRender: image.cropped(to: CGRect(x: 0, y: 0, width: outputWidth, height: outputHeight)),
                                  to: destination).waitUntilCompleted()
            return true
        } catch {
            return false
        }
    }

    // The text only changes once a second, so the rendered box is reused until then.
    private func textImage(lines: [String], fontSize: CGFloat) -> CIImage? {
        let text = lines.joined(separator: "\n")
        if text == cachedText && fontSize == cachedFontSize { return cachedImage }

        let font = CTFontCreateUIFontForLanguage(.emphasizedSystem, fontSize, nil)
            ?? CTFontCreateWithName("Helvetica-Bold" as CFString, fontSize, nil)
        let white = CGColor(colorSpace: CGColorSpaceCreateDeviceRGB(), components: [1, 1, 1, 1])!
        let attributes: [NSAttributedString.Key: Any] = [
            NSAttributedString.Key(kCTFontAttributeName as String): font,
            NSAttributedString.Key(kCTForegroundColorAttributeName as String): white,
        ]
        let ctLines = lines.map { CTLineCreateWithAttributedString(NSAttributedString(string: $0, attributes: attributes)) }

        let ascent = CTFontGetAscent(font)
        let descent = CTFontGetDescent(font)
        let lineHeight = ceil(ascent + descent)
        let lineSpacing = (fontSize * 0.2).rounded()
        let padding = (fontSize * 0.35).rounded()
        let textWidth = ctLines.map { CGFloat(CTLineGetTypographicBounds($0, nil, nil, nil)) }.max() ?? 0
        let width = Int(ceil(textWidth + padding * 2))
        let height = Int(lineHeight * CGFloat(ctLines.count) + lineSpacing * CGFloat(max(ctLines.count - 1, 0)) + padding * 2)

        guard width > 0, height > 0,
              let bitmap = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                     space: CGColorSpaceCreateDeviceRGB(),
                                     bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        let box = CGRect(x: 0, y: 0, width: width, height: height)
        let radius = (fontSize * 0.25).rounded()
        bitmap.addPath(CGPath(roundedRect: box, cornerWidth: radius, cornerHeight: radius, transform: nil))
        bitmap.setFillColor(CGColor(colorSpace: CGColorSpaceCreateDeviceRGB(), components: [0, 0, 0, 0.45])!)
        bitmap.fillPath()

        for (index, line) in ctLines.enumerated() {
            let top = padding + CGFloat(index) * (lineHeight + lineSpacing)
            bitmap.textPosition = CGPoint(x: padding, y: CGFloat(height) - top - ascent)
            CTLineDraw(line, bitmap)
        }
        guard let cgImage = bitmap.makeImage() else { return nil }

        cachedText = text
        cachedFontSize = fontSize
        cachedImage = CIImage(cgImage: cgImage)
        return cachedImage
    }
}
