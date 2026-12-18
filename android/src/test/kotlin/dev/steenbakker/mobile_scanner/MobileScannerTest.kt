package dev.steenbakker.mobile_scanner

import android.app.Activity
import android.graphics.Rect
import android.media.Image
import androidx.camera.camera2.Camera2Config
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.camera.core.UseCase
import com.google.android.gms.tasks.OnCanceledListener
import com.google.android.gms.tasks.OnFailureListener
import com.google.android.gms.tasks.OnSuccessListener
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.mockito.MockedStatic
import io.flutter.view.TextureRegistry
import kotlin.test.expect

/*
 * This demonstrates a simple unit test of the Kotlin portion of this plugin's implementation.
 *
 * Once you have built the plugin's example app, you can run these tests from the command
 * line by running `./gradlew testDebugUnitTest` in the `example/android/` directory, or
 * you can run them directly from IDEs that support JUnit such as Android Studio.
 */

internal class MobileScannerTest {
    private lateinit var cameraConfig: MockedStatic<Camera2Config>

    @BeforeTest
    fun skipDeviceCameraConfiguration() {
        cameraConfig = Mockito.mockStatic(Camera2Config::class.java)
        cameraConfig.`when`<Any> { Camera2Config.defaultConfig() }
            .thenThrow(IllegalStateException("Camera provider already configured"))
    }

    @AfterTest
    fun restoreDeviceCameraConfiguration() {
        cameraConfig.close()
    }

    @Test
    fun isBarcodeInScanWindow_canHandleNaNValues() {
        val barcodeScannerMock = Mockito.mock(BarcodeScanner::class.java)

        val mobileScanner = MobileScanner(
            Mockito.mock(Activity::class.java),
            Mockito.mock(TextureRegistry::class.java),
            { _: List<Map<String, Any?>>, _: ByteArray?, _: Int?, _: Int? -> },
            { _: String  -> },
            Mockito.mock(DeviceOrientationListener::class.java),
            { _: Int -> },
            { _: BarcodeScannerOptions? -> barcodeScannerMock }
        )

        // Intentional suppression for the mock value in the test,
        // since there is no NaN constant.
        @Suppress("DIVISION_BY_ZERO")
        val notANumber = 0.0f / 0.0f

        val barcodeMock: Barcode = Mockito.mock(Barcode::class.java)
        val imageMock: ImageProxy = Mockito.mock(ImageProxy::class.java)

        // TODO: use corner points instead of bounding box

        // Bounding box that is 100 pixels offset from the left and top,
        // and is 100 pixels in width and height.
        Mockito.`when`(barcodeMock.boundingBox).thenReturn(
            Mockito.mock(Rect::class.java))
        Mockito.`when`(imageMock.height).thenReturn(400)
        Mockito.`when`(imageMock.width).thenReturn(400)

        // Use a scan window that has an invalid value, but otherwise uses the entire image.
        val scanWindow: List<Float> = listOf(0f, notANumber, 100f, 100f)

        expect(false) {
            mobileScanner.isBarcodeInScanWindow(scanWindow, barcodeMock, imageMock)
        }
    }

    private fun createMobileScanner(barcodeScanner: BarcodeScanner, inputImage: InputImage): MobileScanner {
        return MobileScanner(
            Mockito.mock(Activity::class.java),
            Mockito.mock(TextureRegistry::class.java),
            { _: List<Map<String, Any?>>, _: ByteArray?, _: Int?, _: Int? -> },
            { _: String -> },
            Mockito.mock(DeviceOrientationListener::class.java),
            { _: Int -> },
            { _: BarcodeScannerOptions? -> barcodeScanner },
            { _: Image, _: Int -> inputImage },
        ).also { it.scanner = barcodeScanner }
    }

    @Test
    fun buildUseCases_scanOnlyDoesNotCreateVideoCapture() {
        val mobileScanner = createMobileScanner(
            Mockito.mock(BarcodeScanner::class.java),
            Mockito.mock(InputImage::class.java),
        )
        val preview = Mockito.mock(UseCase::class.java)
        val analysis = Mockito.mock(UseCase::class.java)

        expect(listOf(preview, analysis)) {
            mobileScanner.buildUseCases(preview, analysis, enableVideoRecording = false)
        }
    }

    private fun createFrame(): ImageProxy {
        val imageProxy = Mockito.mock(ImageProxy::class.java)
        val imageInfo = Mockito.mock(ImageInfo::class.java)

        Mockito.`when`(imageProxy.image).thenReturn(Mockito.mock(Image::class.java))
        Mockito.`when`(imageProxy.imageInfo).thenReturn(imageInfo)
        Mockito.`when`(imageInfo.rotationDegrees).thenReturn(0)

        return imageProxy
    }

    @Suppress("UNCHECKED_CAST")
    private fun createProcessingTask(barcodeScanner: BarcodeScanner, inputImage: InputImage): Task<List<Barcode>> {
        val task = Mockito.mock(Task::class.java) as Task<List<Barcode>>

        Mockito.`when`(barcodeScanner.process(inputImage)).thenReturn(task)
        Mockito.`when`(task.addOnSuccessListener(Mockito.any())).thenReturn(task)
        Mockito.`when`(task.addOnFailureListener(Mockito.any())).thenReturn(task)
        Mockito.`when`(task.addOnCanceledListener(Mockito.any())).thenReturn(task)

        return task
    }

    @Test
    fun captureOutput_closesFrameWhenMediaImageIsNull() {
        val mobileScanner = createMobileScanner(
            Mockito.mock(BarcodeScanner::class.java),
            Mockito.mock(InputImage::class.java),
        )
        val imageProxy = Mockito.mock(ImageProxy::class.java)

        Mockito.`when`(imageProxy.image).thenReturn(null)

        mobileScanner.captureOutput.analyze(imageProxy)

        Mockito.verify(imageProxy).close()
    }

    @Test
    fun captureOutput_closesFrameWhenScannerIsReleased() {
        val mobileScanner = createMobileScanner(
            Mockito.mock(BarcodeScanner::class.java),
            Mockito.mock(InputImage::class.java),
        )
        mobileScanner.scanner = null
        val imageProxy = createFrame()

        mobileScanner.captureOutput.analyze(imageProxy)

        Mockito.verify(imageProxy).close()
    }

    @Test
    fun captureOutput_closesFrameOnceWhenProcessingFails() {
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val task = createProcessingTask(barcodeScanner, inputImage)
        val imageProxy = createFrame()

        createMobileScanner(barcodeScanner, inputImage).captureOutput.analyze(imageProxy)

        val failureListener = ArgumentCaptor.forClass(OnFailureListener::class.java)
        Mockito.verify(task).addOnFailureListener(failureListener.capture())
        failureListener.value.onFailure(IllegalStateException("processing failed"))
        failureListener.value.onFailure(IllegalStateException("processing failed again"))

        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }

    @Test
    fun captureOutput_closesFrameWhenProcessingIsCanceled() {
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val task = createProcessingTask(barcodeScanner, inputImage)
        val imageProxy = createFrame()

        createMobileScanner(barcodeScanner, inputImage).captureOutput.analyze(imageProxy)

        val canceledListener = ArgumentCaptor.forClass(OnCanceledListener::class.java)
        Mockito.verify(task).addOnCanceledListener(canceledListener.capture())
        canceledListener.value.onCanceled()

        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }

    @Test
    fun captureOutput_closesFrameWhenNoBarcodeIsFound() {
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val task = createProcessingTask(barcodeScanner, inputImage)
        val imageProxy = createFrame()

        createMobileScanner(barcodeScanner, inputImage).captureOutput.analyze(imageProxy)

        @Suppress("UNCHECKED_CAST")
        val successListener = ArgumentCaptor.forClass(OnSuccessListener::class.java)
            as ArgumentCaptor<OnSuccessListener<List<Barcode>>>
        Mockito.verify(task).addOnSuccessListener(successListener.capture())
        successListener.value.onSuccess(emptyList())

        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }

    @Test
    fun captureOutput_closesFrameWhenProcessingThrows() {
        val barcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        val inputImage = Mockito.mock(InputImage::class.java)
        val imageProxy = createFrame()

        Mockito.`when`(barcodeScanner.process(inputImage))
            .thenThrow(IllegalStateException("processing threw"))

        createMobileScanner(barcodeScanner, inputImage).captureOutput.analyze(imageProxy)

        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }
}
