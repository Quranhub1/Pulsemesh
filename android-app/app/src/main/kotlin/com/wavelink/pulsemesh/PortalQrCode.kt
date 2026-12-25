package com.wavelink.pulsemesh

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

@Composable
fun PortalQrCode(value: String, modifier: Modifier = Modifier) {
    val bitmap = remember(value) {
        val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 640, 640)
        val pixels = IntArray(640 * 640) { index ->
            if (matrix.get(index % 640, index / 640)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
        Bitmap.createBitmap(pixels, 640, 640, Bitmap.Config.ARGB_8888)
    }
    Box(modifier.fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally)
        .background(Color.White, RoundedCornerShape(14.dp)).padding(10.dp)) {
        Image(bitmap.asImageBitmap(), "QR code for the Pulsemesh local browser portal", Modifier.size(220.dp))
    }
}
