package app.submarine.ui

import android.graphics.Bitmap
import app.submarine.core.compactInvitationLink
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.journeyapps.barcodescanner.BarcodeEncoder

internal fun invitationQrBitmap(link:String,postQuantum:Boolean):Bitmap {
    val encoder=BarcodeEncoder()
    if(!postQuantum) return encoder.encodeBitmap(link,BarcodeFormat.QR_CODE,1024,1024)
    val compact=compactInvitationLink(link)
    return try {
        encoder.encodeBitmap(compact,BarcodeFormat.QR_CODE,1024,1024,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    } catch(_:WriterException) {
        encoder.encodeBitmap(compact,BarcodeFormat.QR_CODE,1024,1024)
    }
}
