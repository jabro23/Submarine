package app.submarine

import android.os.Bundle
import android.hardware.Camera
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import android.os.Handler
import android.os.Looper
import kotlin.math.roundToInt

/** Tune camera focus and decoding for dense signed invitations displayed on another phone. */
class SubmarineQrActivity : CaptureActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scanner = findViewById<DecoratedBarcodeView>(com.google.zxing.client.android.R.id.zxing_barcode_scanner)
        scanner.cameraSettings = scanner.cameraSettings.apply {
            isAutoFocusEnabled = true
            isContinuousFocusEnabled = true
        }
        scanner.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE),mapOf(DecodeHintType.TRY_HARDER to true),"UTF-8",2)
        val preview=scanner.barcodeView
        val handler=Handler(Looper.getMainLooper())
        val exposureTargets=floatArrayOf(-1.5f,-2f,-.7f,0f)
        var exposureIndex=0
        val exposure=object:Runnable {
            override fun run() {
                if(!preview.isPreviewActive) return
                val target=exposureTargets[exposureIndex]
                preview.changeCameraParameters { parameters ->
                    val step=parameters.exposureCompensationStep
                    if(Camera.Parameters.ANTIBANDING_AUTO in parameters.supportedAntibanding.orEmpty())
                        parameters.antibanding=Camera.Parameters.ANTIBANDING_AUTO
                    if(step>0f && parameters.minExposureCompensation<0) {
                        parameters.exposureCompensation=(target/step).roundToInt()
                            .coerceIn(parameters.minExposureCompensation,parameters.maxExposureCompensation)
                    }
                    parameters
                }
                exposureIndex=(exposureIndex+1)%exposureTargets.size
                handler.postDelayed(this,1_800)
            }
        }
        preview.addStateListener(object:CameraPreview.StateListener {
            override fun previewStarted() {
                handler.removeCallbacks(exposure)
                exposureIndex=0
                exposure.run()
            }
            override fun previewStopped() { handler.removeCallbacks(exposure) }
            override fun cameraClosed() { handler.removeCallbacks(exposure) }
            override fun cameraError(error:Exception) { handler.removeCallbacks(exposure) }
            override fun previewSized() = Unit
        })
    }
}
