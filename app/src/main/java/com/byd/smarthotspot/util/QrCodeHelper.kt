package com.byd.smarthotspot.util

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

object QrCodeHelper {
    @Volatile
    private var cachedKey: String = ""
    @Volatile
    private var cachedBitmap: Bitmap? = null

    fun generateBitmap(content: String, sizePx: Int = 300): Bitmap? {
        val key = "$sizePx|$content"
        if (key == cachedKey && cachedBitmap != null && !cachedBitmap!!.isRecycled) {
            return cachedBitmap
        }
        val bmp = runCatching {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.CHARACTER_SET to "UTF-8"
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            var offset = 0
            for (y in 0 until sizePx) {
                for (x in 0 until sizePx) {
                    pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
                offset += sizePx
            }
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565).apply {
                setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            }
        }.getOrNull()

        if (bmp != null) {
            cachedKey = key
            cachedBitmap = bmp
        }
        return bmp
    }
}
