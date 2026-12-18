package dev.steenbakker.mobile_scanner

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.Image
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.annotation.VisibleForTesting
import androidx.camera.camera2.Camera2Config
import androidx.camera.core.Camera
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraXConfig
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ExperimentalLensFacing
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.TorchState
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.effects.OverlayEffect
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import dev.steenbakker.mobile_scanner.objects.DetectionSpeed
import dev.steenbakker.mobile_scanner.objects.MobileScannerErrorCodes
import dev.steenbakker.mobile_scanner.objects.MobileScannerStartParameters
import dev.steenbakker.mobile_scanner.utils.YuvToRgbConverter
import dev.steenbakker.mobile_scanner.utils.serialize
import io.flutter.view.TextureRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MobileScanner(
    private val activity: Activity,
    private val textureRegistry: TextureRegistry,
    private val mobileScannerCallback: MobileScannerCallback,
    private val mobileScannerErrorCallback: MobileScannerErrorCallback,
    private val deviceOrientationListener: DeviceOrientationListener,
    private val previewRotationCallback: PreviewRotationCallback,
    private val barcodeScannerFactory: (options: BarcodeScannerOptions?) -> BarcodeScanner = ::defaultBarcodeScannerFactory,
    private val inputImageFactory: (image: Image, rotationDegrees: Int) -> InputImage = InputImage::fromMediaImage,
) {

    init {
        configureCameraProcessProvider()
    }

    /// Internal variables
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var cameraSelector: CameraSelector? = null
    private var preview: Preview? = null
    private var surfaceProducer: TextureRegistry.SurfaceProducer? = null
    @VisibleForTesting
    internal var scanner: BarcodeScanner? = null
    private var lastScanned: List<String?>? = null
    private var scannerTimeout = false
    private var displayListener: DisplayManager.DisplayListener? = null

    /// Configurable variables
    var scanWindow: List<Float>? = null
    private var invertImage: Boolean = false
    private var detectionSpeed: DetectionSpeed = DetectionSpeed.NO_DUPLICATES
    private var detectionTimeout: Long = 250
    private var returnImage = false
    private var isPaused = false

    private var videoCapture: VideoCapture<Recorder>? = null
    private lateinit var outputDirectory: File
    private var currentRecording: Recording? = null
    private var recordingStopping = false
    private val recordingStopCallbacks = mutableListOf<() -> Unit>()
    private val recordingOverlayDrawer = RecordingOverlayDrawer()
    private var overlayEffect: OverlayEffect? = null
    private var overlayThread: HandlerThread? = null

    companion object {
        /// Error code reported when a recording could not be started at all.
        const val RECORDING_NOT_STARTED = -1

        // Configure the `ProcessCameraProvider` to only log errors.
        // This prevents the informational log spam from CameraX.
        private fun configureCameraProcessProvider() {
            try {
                val config = CameraXConfig.Builder.fromConfig(Camera2Config.defaultConfig()).apply {
                    setMinimumLoggingLevel(Log.ERROR)
                }
                ProcessCameraProvider.configureInstance(config.build())
            } catch (_: IllegalStateException) {
                // The ProcessCameraProvider was already configured.
                // Do nothing.
            }
        }

        /**
         * Create a barcode scanner from the given options.
         */
        fun defaultBarcodeScannerFactory(options: BarcodeScannerOptions?) : BarcodeScanner {
            return if (options == null) BarcodeScanning.getClient() else BarcodeScanning.getClient(options)
        }
    }

    /**
     * callback for the camera. Every frame is passed through this function.
     */
    @ExperimentalGetImage
    val captureOutput = ImageAnalysis.Analyzer { imageProxy -> // YUV_420_888 format
        // CameraX needs each frame released exactly once before delivering the next.
        val frameReleased = AtomicBoolean(false)
        fun releaseFrame() {
            if (frameReleased.compareAndSet(false, true)) {
                imageProxy.close()
            }
        }

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            releaseFrame()
            return@Analyzer
        }

        if (detectionSpeed == DetectionSpeed.NORMAL && scannerTimeout) {
            releaseFrame()
            return@Analyzer
        } else if (detectionSpeed == DetectionSpeed.NORMAL) {
            scannerTimeout = true
            Handler(Looper.getMainLooper()).postDelayed({
                scannerTimeout = false
            }, detectionTimeout)
        }

        val inputImage = try {
            if (invertImage) {
                invertInputImage(imageProxy)
            } else {
                inputImageFactory(mediaImage, imageProxy.imageInfo.rotationDegrees)
            }
        } catch (error: Exception) {
            releaseFrame()
            mobileScannerErrorCallback(error.localizedMessage ?: error.toString())
            return@Analyzer
        }

        val barcodeScanner = scanner
        if (barcodeScanner == null) {
            releaseFrame()
            return@Analyzer
        }

        try {
            barcodeScanner.process(inputImage).addOnSuccessListener { barcodes ->
                try {
                    if (detectionSpeed == DetectionSpeed.NO_DUPLICATES) {
                        val newScannedBarcodes = barcodes.mapNotNull {
                            barcode -> barcode.rawValue
                        }.sorted()

                        if (newScannedBarcodes == lastScanned) {
                            // New scanned is duplicate, returning
                            releaseFrame()
                            return@addOnSuccessListener
                        }
                        if (newScannedBarcodes.isNotEmpty()) {
                            lastScanned = newScannedBarcodes
                        }
                    }

                    val barcodeMap: MutableList<Map<String, Any?>> = mutableListOf()

                    for (barcode in barcodes) {
                        if (scanWindow == null) {
                            barcodeMap.add(barcode.data)
                            continue
                        }

                        if (isBarcodeInScanWindow(scanWindow!!, barcode, imageProxy)) {
                            barcodeMap.add(barcode.data)
                        }
                    }

                    if (barcodeMap.isEmpty()) {
                        releaseFrame()
                        return@addOnSuccessListener
                    }

                    val portrait = (camera?.cameraInfo?.sensorRotationDegrees ?: 0) % 180 == 0

                    if (!returnImage) {
                        try {
                            mobileScannerCallback(
                                barcodeMap,
                                null,
                                if (portrait) inputImage.width else inputImage.height,
                                if (portrait) inputImage.height else inputImage.width)
                        } finally {
                            releaseFrame()
                        }
                        return@addOnSuccessListener
                    }

                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            val bitmap = Bitmap.createBitmap(mediaImage.width, mediaImage.height, Bitmap.Config.ARGB_8888)
                            val imageFormat = YuvToRgbConverter(activity.applicationContext)

                            imageFormat.yuvToRgb(mediaImage, bitmap)

                            val bmResult = rotateBitmap(bitmap, camera?.cameraInfo?.sensorRotationDegrees?.toFloat() ?: 90f)

                            val stream = ByteArrayOutputStream()
                            bmResult.compress(Bitmap.CompressFormat.PNG, 100, stream)
                            val byteArray = stream.toByteArray()
                            val bmWidth = bmResult.width
                            val bmHeight = bmResult.height

                            mobileScannerCallback(
                                barcodeMap,
                                byteArray,
                                bmWidth,
                                bmHeight
                            )

                            bmResult.recycle()
                            imageFormat.release()
                        } catch (error: Exception) {
                            mobileScannerErrorCallback(error.localizedMessage ?: error.toString())
                        } finally {
                            releaseFrame()
                        }
                    }
                } catch (error: Exception) {
                    releaseFrame()
                    mobileScannerErrorCallback(error.localizedMessage ?: error.toString())
                }
            }.addOnFailureListener { e ->
                releaseFrame()
                mobileScannerErrorCallback(
                    e.localizedMessage ?: e.toString()
                )
            }.addOnCanceledListener {
                // Canceled tasks do not call the success or failure listeners.
                releaseFrame()
            }
        } catch (error: Exception) {
            releaseFrame()
            mobileScannerErrorCallback(error.localizedMessage ?: error.toString())
        }
    }

    /**
     * Create a {@link Preview.SurfaceProvider} that specifies how to provide a {@link Surface} to a
     * {@code Preview}.
     */
    @VisibleForTesting
    fun createSurfaceProvider(surfaceProducer: TextureRegistry.SurfaceProducer): Preview.SurfaceProvider {
        return Preview.SurfaceProvider {
            request: SurfaceRequest ->
            run {
                // CameraX reports the clockwise rotation (in degrees) that the
                // app must apply to display the preview buffer upright for the
                // current target rotation. This depends on the device, the
                // sensor orientation AND the resolved CameraX version (a host
                // app that also pulls a newer androidx.camera can change the
                // buffer orientation), so it must come from CameraX itself
                // rather than a fixed formula. We forward it to Dart, which
                // rotates the preview by exactly this amount.
                request.setTransformationInfoListener(
                    ContextCompat.getMainExecutor(activity)
                ) { info ->
                    previewRotationCallback(info.rotationDegrees)
                }

                // Set the callback for the surfaceProducer to invalidate Surfaces that it produces
                // when they get destroyed.
                surfaceProducer.setCallback(
                    object : TextureRegistry.SurfaceProducer.Callback {
                        override fun onSurfaceAvailable() {
                            // Do nothing. The Preview.SurfaceProvider will handle this
                            // whenever a new Surface is needed.
                        }

                        override fun onSurfaceCleanup() {
                            // Invalidate the SurfaceRequest so that CameraX knows to to make a new request
                            // for a surface.
                            request.invalidate()
                        }
                    }
                )

                // Provide the surface.
                surfaceProducer.setSize(request.resolution.width, request.resolution.height)

                val surface: Surface = surfaceProducer.surface

                // The single thread executor is only used to invoke the result callback.
                // Thus it is safe to use a new executor,
                // instead of reusing the executor that is passed to the camera process provider.
                request.provideSurface(surface, Executors.newSingleThreadExecutor()) {
                    // Handle the result of the request for a surface.
                    // See: https://developer.android.com/reference/androidx/camera/core/SurfaceRequest.Result

                    // Always attempt a release.
                    surface.release()

                    val resultCode: Int = it.resultCode

                    when(resultCode) {
                        SurfaceRequest.Result.RESULT_REQUEST_CANCELLED,
                        SurfaceRequest.Result.RESULT_WILL_NOT_PROVIDE_SURFACE,
                        SurfaceRequest.Result.RESULT_SURFACE_ALREADY_PROVIDED,
                        SurfaceRequest.Result.RESULT_SURFACE_USED_SUCCESSFULLY -> {
                            // Only need to release, do nothing.
                        }
                        SurfaceRequest.Result.RESULT_INVALID_SURFACE -> {
                            // The surface was invalid, so it is not clear how to recover from this.
                        }
                        else -> {
                            // Fallthrough, in case any result codes are added later.
                        }
                    }
                }
            }
        }
    }

    @ExperimentalLensFacing
    private fun getCameraLensFacing(camera: Camera?): Int? {
        return when(camera?.cameraInfo?.lensFacing) {
            CameraSelector.LENS_FACING_BACK -> 1
            CameraSelector.LENS_FACING_FRONT -> 0
            CameraSelector.LENS_FACING_EXTERNAL -> 2
            CameraSelector.LENS_FACING_UNKNOWN -> null
            else -> null
        }
    }

    private fun rotateBitmap(bitmap: Bitmap, degrees: Float): Bitmap {
        val matrix = Matrix()
        matrix.postRotate(degrees)
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    // Scales the scanWindow to the provided inputImage and checks if that scaled
    // scanWindow contains the barcode.
    @VisibleForTesting
    fun isBarcodeInScanWindow(
        scanWindow: List<Float>,
        barcode: Barcode,
        inputImage: ImageProxy
    ): Boolean {
        // TODO: use `cornerPoints` instead, since the bounding box is not bound to the coordinate system of the input image
        // On iOS we do this correctly, so the calculation should match that.
        val barcodeBoundingBox = barcode.boundingBox ?: return false

        try {
            val imageWidth = inputImage.height
            val imageHeight = inputImage.width

            val left = (scanWindow[0] * imageWidth).roundToInt()
            val top = (scanWindow[1] * imageHeight).roundToInt()
            val right = (scanWindow[2] * imageWidth).roundToInt()
            val bottom = (scanWindow[3] * imageHeight).roundToInt()

            val scaledScanWindow = Rect(left, top, right, bottom)

            return scaledScanWindow.contains(barcodeBoundingBox)
        } catch (exception: IllegalArgumentException) {
            // Rounding of the scan window dimensions can fail, due to encountering NaN.
            // If we get NaN, rather than give a false positive, just return false.
            return false
        }
    }

    private fun getOutputDirectory(context: Context): File {
        val mediaDir = context.getExternalFilesDir(null)?.let {
            File(it, "878").apply { mkdirs() }
        }
        return if (mediaDir != null && mediaDir.exists()) mediaDir else context.filesDir
    }

    fun startRecording(
        id: String?,
        overlay: RecordingOverlay?,
        recordStateCallback: RecordStateCallback,
        videoRecordCompletionCallback: VideoRecordCompletionCallback,
    ) {
        // Includes pending and finalizing recordings, before/after the Start event.
        if (currentRecording != null) {
            videoRecordCompletionCallback(null, id, RECORDING_NOT_STARTED, false)
            return
        }
        // Set before the first frame so the whole video carries the overlay.
        recordingOverlayDrawer.start(overlay)
        var recording: Recording? = null
        try {
            val videoFile = File(outputDirectory, "${java.util.UUID.randomUUID()}.mp4")
            val outputOptions = FileOutputOptions.Builder(videoFile).build()
            recording = videoCapture?.output?.prepareRecording(activity.applicationContext, outputOptions)?.apply {
                withAudioEnabled()
            }?.start(ContextCompat.getMainExecutor(activity.applicationContext)) { recordEvent ->
                when (recordEvent) {
                    is VideoRecordEvent.Start -> {
                        Log.d("TAG", "Video recording started")
                        recordStateCallback(1)
                    }
                    is VideoRecordEvent.Finalize -> {
                        val error = recordEvent.error
                        val isCurrent = currentRecording === recording
                        val overlaid = isCurrent && recordingOverlayDrawer.stop()
                        if (!recordEvent.hasError()) {
                            Log.d("TAG", "Video recording succeeded: ${recordEvent.outputResults.outputUri}")
                            videoRecordCompletionCallback(
                                recordEvent.outputResults.outputUri.path ?: videoFile.absolutePath, id, null, overlaid)
                        } else if (!isOutputInvalid(error) && videoFile.exists() && videoFile.length() > 0) {
                            // Preserve potentially recoverable footage, including unknown
                            // errors. The error tells consumers playback may still fail.
                            Log.w("TAG", "Video recording finalized with error $error, output kept")
                            videoRecordCompletionCallback(videoFile.absolutePath, id, error, overlaid)
                        } else {
                            Log.e("TAG", "Video recording error: $error", recordEvent.cause)
                            if (videoFile.exists()) {
                                videoFile.delete()
                            }
                            videoRecordCompletionCallback(null, id, error, false)
                        }
                        if (isCurrent) {
                            currentRecording = null
                            recordingStopping = false
                            // Match iOS: the file precedes the final state and method reply.
                            recordStateCallback(0)
                            val callbacks = recordingStopCallbacks.toList()
                            recordingStopCallbacks.clear()
                            callbacks.forEach { it() }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("TAG", "Failed to start video recording", e)
        }
        if (recording == null) {
            // The camera is not bound (or start failed), so no Finalize event will ever come.
            recordingOverlayDrawer.stop()
            videoRecordCompletionCallback(null, id, RECORDING_NOT_STARTED, false)
            recordStateCallback(0)
        } else {
            currentRecording = recording
        }
    }

    /// Only discard outputs CameraX documents as invalid, not unknown errors.
    private fun isOutputInvalid(error: Int): Boolean = when (error) {
        VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED,
        VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR,
        VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA,
        VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS -> true
        else -> false
    }

    fun stopRecording(onStopped: () -> Unit) {
        val recording = currentRecording
        if (recording == null) {
            onStopped()
            return
        }
        recordingStopCallbacks.add(onStopped)
        if (!recordingStopping) {
            recordingStopping = true
            recording.stop()
        }
    }

    /**
     * Start barcode scanning by initializing the camera and barcode scanner.
     */
    @ExperimentalLensFacing
    @ExperimentalGetImage
    fun start(
        barcodeScannerOptions: BarcodeScannerOptions?,
        returnImage: Boolean,
        cameraPosition: CameraSelector,
        torch: Boolean,
        detectionSpeed: DetectionSpeed,
        torchStateCallback: TorchStateCallback,
        zoomScaleStateCallback: ZoomScaleStateCallback,
        mobileScannerStartedCallback: MobileScannerStartedCallback,
        mobileScannerErrorCallback: (exception: Exception) -> Unit,
        detectionTimeout: Long,
        cameraResolutionWanted: Size?,
        invertImage: Boolean,
        enableVideoRecording: Boolean = true,
    ) {
        this.detectionSpeed = detectionSpeed
        this.detectionTimeout = detectionTimeout
        this.returnImage = returnImage
        this.invertImage = invertImage

        if (camera?.cameraInfo != null && preview != null && surfaceProducer != null && !isPaused) {

// TODO: resume here for seamless transition
//            if (isPaused) {
//                resumeCamera()
//                val cameraDirection = getCameraLensFacing(camera)
//                mobileScannerStartedCallback(
//                  MobileScannerStartParameters(
//                    if (portrait) width else height,
//                    if (portrait) height else width,
//                    deviceOrientationListener.getUIOrientation().serialize(),
//                    sensorRotationDegrees,
//                    surfaceProducer!!.handlesCropAndRotation(),
//                    currentTorchState,
//                    surfaceProducer!!.id(),
//                    numberOfCameras ?: 0,
//                    cameraDirection
//                  )
//                )
//                return
//            }
            mobileScannerErrorCallback(AlreadyStarted())

            return
        }

        lastScanned = null
        scanner = barcodeScannerFactory(barcodeScannerOptions)

        val cameraProviderFuture = ProcessCameraProvider.getInstance(activity)
        val executor = ContextCompat.getMainExecutor(activity)
        outputDirectory = getOutputDirectory(activity.applicationContext)
        cameraProviderFuture.addListener({
            cameraProvider = cameraProviderFuture.get()
            val numberOfCameras = cameraProvider?.availableCameraInfos?.size

            if (cameraProvider == null) {
                mobileScannerErrorCallback(CameraError())

                return@addListener
            }

            cameraProvider?.unbindAll()
            releaseOverlayEffect()
            surfaceProducer = surfaceProducer ?: textureRegistry.createSurfaceProducer()
            val surfaceProvider: Preview.SurfaceProvider = createSurfaceProvider(surfaceProducer!!)

            // Preview

            // Build the preview to be shown on the Flutter texture
            val previewBuilder = Preview.Builder()
            preview = previewBuilder.build().apply { setSurfaceProvider(surfaceProvider) }

            // Build the analyzer to be passed on to MLKit
            val analysisBuilder = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            val displayManager = activity.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

            val cameraResolution =  cameraResolutionWanted ?: Size(1920, 1080)

            val selectorBuilder = ResolutionSelector.Builder()
            selectorBuilder.setResolutionStrategy(
                ResolutionStrategy(
                    cameraResolution,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            analysisBuilder.setResolutionSelector(selectorBuilder.build()).build()

            if (displayListener == null) {
                displayListener = object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) {}

                    override fun onDisplayRemoved(displayId: Int) {}

                    override fun onDisplayChanged(displayId: Int) {
                        val selector = ResolutionSelector.Builder().setResolutionStrategy(
                            ResolutionStrategy(
                                cameraResolution,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        analysisBuilder.setResolutionSelector(selector.build()).build()
                    }
                }

                displayManager.registerDisplayListener(
                    displayListener, null,
                )
            }

            val analysis = analysisBuilder.build().apply { setAnalyzer(executor, captureOutput) }
            val useCases = buildUseCases(preview!!, analysis, enableVideoRecording)

            try {
                camera = bindUseCases(cameraPosition, useCases)
                cameraSelector = cameraPosition
            } catch(exception: Exception) {
                mobileScannerErrorCallback(NoCamera())

                return@addListener
            }

            camera?.let {
                // Register the torch listener
                it.cameraInfo.torchState.observe(activity as LifecycleOwner) { state ->
                    // TorchState.OFF = 0; TorchState.ON = 1
                    torchStateCallback(state)
                }

                // Register the zoom scale listener
                it.cameraInfo.zoomState.observe(activity) { state ->
                    zoomScaleStateCallback(state.linearZoom.toDouble())
                }

                // Enable torch if provided
                if (it.cameraInfo.hasFlashUnit()) {
                    it.cameraControl.enableTorch(torch)
                }
            }

            val resolution = analysis.resolutionInfo!!.resolution
            val width = resolution.width.toDouble()
            val height = resolution.height.toDouble()
            val sensorRotationDegrees = camera?.cameraInfo?.sensorRotationDegrees ?: 0
            val portrait = sensorRotationDegrees % 180 == 0
            val cameraDirection = getCameraLensFacing(camera)

            // Start with 'unavailable' torch state.
            var currentTorchState: Int = -1

            camera?.cameraInfo?.let {
                if (!it.hasFlashUnit()) {
                    return@let
                }

                currentTorchState = it.torchState.value ?: -1
            }

            deviceOrientationListener.start()

            mobileScannerStartedCallback(
                MobileScannerStartParameters(
                    if (portrait) width else height,
                    if (portrait) height else width,
                    deviceOrientationListener.getUIOrientation().serialize(),
                    sensorRotationDegrees,
                    surfaceProducer!!.handlesCropAndRotation(),
                    currentTorchState,
                    surfaceProducer!!.id(),
                    numberOfCameras ?: 0,
                    cameraDirection,
                )
            )
        }, executor)

    }

    @VisibleForTesting
    internal fun buildUseCases(preview: UseCase, analysis: UseCase, enableVideoRecording: Boolean): List<UseCase> {
        videoCapture = if (enableVideoRecording) {
            val recorder = Recorder.Builder()
                .setExecutor(ContextCompat.getMainExecutor(activity))
                .setTargetVideoEncodingBitRate(1300000)
                .setQualitySelector(QualitySelector.from(Quality.HD))
                .build()
            VideoCapture.withOutput(recorder)
        } else {
            null
        }
        return listOfNotNull(preview, videoCapture, analysis)
    }

    // The overlay is optional: a device that cannot bind the effect still records, without it.
    private fun bindUseCases(cameraPosition: CameraSelector, useCases: List<UseCase>): Camera? {
        val owner = activity as LifecycleOwner
        val effect = if (videoCapture != null) createOverlayEffect() else null
        if (effect != null) {
            try {
                return cameraProvider?.bindToLifecycle(owner, cameraPosition, useCaseGroup(useCases, effect))
            } catch (e: Exception) {
                Log.w("TAG", "Failed to bind the recording overlay, recording without it", e)
                cameraProvider?.unbindAll()
                releaseOverlayEffect()
            }
        }
        return cameraProvider?.bindToLifecycle(owner, cameraPosition, useCaseGroup(useCases, null))
    }

    private fun useCaseGroup(useCases: List<UseCase>, effect: CameraEffect?): UseCaseGroup {
        val builder = UseCaseGroup.Builder()
        useCases.forEach { builder.addUseCase(it) }
        effect?.let { builder.addEffect(it) }
        return builder.build()
    }

    private fun createOverlayEffect(): OverlayEffect? {
        return try {
            val thread = HandlerThread("mobile_scanner.recording_overlay").apply { start() }
            overlayThread = thread
            OverlayEffect(CameraEffect.VIDEO_CAPTURE, 0, Handler(thread.looper)) { error ->
                Log.e("TAG", "Recording overlay failed", error)
                recordingOverlayDrawer.fail()
            }.apply {
                setOnDrawListener { frame -> recordingOverlayDrawer.draw(frame) }
                overlayEffect = this
            }
        } catch (e: Exception) {
            Log.w("TAG", "Failed to create the recording overlay", e)
            releaseOverlayEffect()
            null
        }
    }

    private fun releaseOverlayEffect() {
        overlayEffect?.close()
        overlayEffect = null
        overlayThread?.quitSafely()
        overlayThread = null
    }

    /**
     * Pause barcode scanning.
     */
    fun pause(force: Boolean = false) {
        if (!force) {
            if (isPaused) {
                throw AlreadyPaused()
            } else if (isStopped()) {
                throw AlreadyStopped()
            }
        }

        deviceOrientationListener.stop()
        pauseCamera()
    }

    /**
     * Stop barcode scanning.
     */
    fun stop(force: Boolean = false) {
        if (!force) {
            if (!isPaused && isStopped()) {
                throw AlreadyStopped()
            }
        }

        deviceOrientationListener.stop()
        releaseCamera()
    }

    private fun pauseCamera() {
        // Pause camera by unbinding all use cases
        cameraProvider?.unbindAll()
        isPaused = true
    }

//    private fun resumeCamera() {
//        // Resume camera by rebinding use cases
//        cameraProvider?.let { provider ->
//            val owner = activity as LifecycleOwner
//            cameraSelector?.let { provider.bindToLifecycle(owner, it, preview) }
//        }
//        isPaused = false
//    }

    private fun releaseCamera() {
        if (displayListener != null) {
            val displayManager = activity.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

            displayManager.unregisterDisplayListener(displayListener)
            displayListener = null
        }

        val owner = activity as LifecycleOwner
        // Release the camera observers first.
        camera?.cameraInfo?.let {
            it.torchState.removeObservers(owner)
            it.zoomState.removeObservers(owner)
            it.cameraState.removeObservers(owner)
        }

        // Unbind the camera use cases, the preview is a use case.
        // The camera will be closed when the last use case is unbound.
        cameraProvider?.unbindAll()
        releaseOverlayEffect()

        // Release the surface for the preview.
        surfaceProducer?.release()
        surfaceProducer = null

        // Release the scanner.
        scanner?.close()
        scanner = null
        lastScanned = null
    }

    private fun isStopped() = camera == null && preview == null

    /**
     * Toggles the flash light on or off.
     */
    fun toggleTorch() {
        camera?.let {
            if (!it.cameraInfo.hasFlashUnit()) {
                return@let
            }

            when(it.cameraInfo.torchState.value) {
                TorchState.OFF -> it.cameraControl.enableTorch(true)
                TorchState.ON -> it.cameraControl.enableTorch(false)
            }
        }
    }

    /**
     * Inverts the image colours respecting the alpha channel
     */
    @ExperimentalGetImage
    fun invertInputImage(imageProxy: ImageProxy): InputImage {
        val image = imageProxy.image ?: throw IllegalArgumentException("Image is null")

        // Convert YUV_420_888 image to RGB Bitmap
        val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        try {
            val imageFormat = YuvToRgbConverter(activity.applicationContext)
            imageFormat.yuvToRgb(image, bitmap)

            // Create an inverted bitmap
            val invertedBitmap = invertBitmapColors(bitmap)
            imageFormat.release()

            return InputImage.fromBitmap(invertedBitmap, imageProxy.imageInfo.rotationDegrees)
        } finally {
            // The analyzer closes the ImageProxy once ML Kit is done with the frame.
            bitmap.recycle()
        }
    }

    // Efficiently invert bitmap colors using ColorMatrix
    private fun invertBitmapColors(bitmap: Bitmap): Bitmap {
        val colorMatrix = ColorMatrix().apply {
            set(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,  // Red
                0f, -1f, 0f, 0f, 255f,  // Green
                0f, 0f, -1f, 0f, 255f,  // Blue
                0f, 0f, 0f, 1f, 0f      // Alpha
            ))
        }
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(colorMatrix) }

        val invertedBitmap = Bitmap.createBitmap(bitmap.width, bitmap.height, bitmap.config!!)
        val canvas = Canvas(invertedBitmap)
        canvas.drawBitmap(bitmap, 0f, 0f, paint)

        return invertedBitmap
    }

    /**
     * Analyze a single image.
     */
    fun analyzeImage(
        image: Uri,
        scannerOptions: BarcodeScannerOptions?,
        onSuccess: AnalyzerSuccessCallback,
        onError: AnalyzerErrorCallback) {
        val inputImage: InputImage

        try {
            inputImage = InputImage.fromFilePath(activity, image)
        } catch (error: IOException) {
            onError(MobileScannerErrorCodes.ANALYZE_IMAGE_NO_VALID_IMAGE_ERROR_MESSAGE)

            return
        }

        // Use a short lived scanner instance, which is closed when the analysis is done.
        val barcodeScanner: BarcodeScanner = barcodeScannerFactory(scannerOptions)

        barcodeScanner.process(inputImage).addOnSuccessListener { barcodes ->
            val barcodeMap = barcodes.map { barcode -> barcode.data }

            onSuccess(barcodeMap)
        }.addOnFailureListener { e ->
            onError(e.localizedMessage ?: e.toString())
        }.addOnCompleteListener {
            barcodeScanner.close()
        }
    }

    /**
     * Set the zoom rate of the camera.
     */
    fun setScale(scale: Double) {
        if (scale > 1.0 || scale < 0) throw ZoomNotInRange()
        if (camera == null) throw ZoomWhenStopped()
        camera?.cameraControl?.setLinearZoom(scale.toFloat())
    }

    fun setZoomRatio(zoomRatio: Double) {
        if (camera == null) throw ZoomWhenStopped()
        camera?.cameraControl?.setZoomRatio(zoomRatio.toFloat())
    }

    /**
     * Reset the zoom rate of the camera.
     */
    fun resetScale() {
        if (camera == null) throw ZoomWhenStopped()
        camera?.cameraControl?.setZoomRatio(1f)
    }

    /**
     * Dispose of this scanner instance.
     */
    fun dispose() {
        if (isStopped()) {
            return
        }

        stop() // Defer to the stop method, which disposes all resources anyway.
    }
}
