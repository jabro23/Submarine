package app.submarine

import android.os.Bundle
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory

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
    }
}
