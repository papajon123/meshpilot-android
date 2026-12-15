package ru.papajon.meshcentralmobile.mesh

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import okhttp3.WebSocket
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal val desktopTestSize = ByteString.of(0, 7, 0, 8, 0, 16, 0, 16)

internal val desktopTestTile by lazy {
    val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    val png = ByteArrayOutputStream()
    try {
        bitmap.eraseColor(Color.MAGENTA)
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, png))
    } finally {
        bitmap.recycle()
    }
    val size = 8 + png.size()
    (byteArrayOf(0, 3, (size shr 8).toByte(), size.toByte(), 0, 0, 0, 0) + png.toByteArray()).toByteString()
}

internal fun WebSocket.sendDesktopFrame() {
    check(send(desktopTestSize))
    check(send(desktopTestTile))
}
