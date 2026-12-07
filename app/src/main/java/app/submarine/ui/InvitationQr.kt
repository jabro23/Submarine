package app.submarine.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.submarine.core.compactInvitationLink
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import kotlin.math.roundToInt

internal fun invitationQrBitmap(link:String,postQuantum:Boolean):Bitmap {
    val payload=if(postQuantum) compactInvitationLink(link) else link
    // Let ZXing return one pixel per module, including the four-module quiet zone.
    return BarcodeEncoder().encodeBitmap(payload,BarcodeFormat.QR_CODE,0,0)
}

internal fun invitationQrSize(modules:Int,availablePixels:Int):Int =
    if(availablePixels<modules) availablePixels else availablePixels/modules*modules

@Composable internal fun InvitationQrImage(image:ImageBitmap,description:String,modifier:Modifier=Modifier) {
    Canvas(modifier.semantics { contentDescription=description; role=Role.Image }) {
        val width=size.width.roundToInt()
        val height=size.height.roundToInt()
        val side=invitationQrSize(image.width,minOf(width,height))
        if(side>0) drawImage(
            image,
            dstOffset=IntOffset((width-side)/2,(height-side)/2),
            dstSize=IntSize(side,side),
            filterQuality=FilterQuality.None
        )
    }
}
