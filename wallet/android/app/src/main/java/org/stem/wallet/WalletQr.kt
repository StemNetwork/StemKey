package org.stem.wallet

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import androidx.annotation.StringRes
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer

internal class WalletQrImageError(@get:StringRes val label: Int) : IllegalArgumentException()

internal object WalletQr {
    fun bitmap(text: String, size: Int = 512): Bitmap {
        val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 4))
        val pixels = IntArray(code.width * code.height) { index ->
            if (code[index % code.width, index / code.width]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, code.width, code.height, Bitmap.Config.ARGB_8888)
    }

    fun fromImage(input: InputStream): String {
        val limit = 8 * 1024 * 1024
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) throw WalletQrImageError(R.string.qr_image_error)
            if (bytes.size() + count > limit) throw WalletQrImageError(R.string.qr_image_too_large)
            bytes.write(buffer, 0, count)
        }
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes.toByteArray()))
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, image, _ ->
            val width = image.size.width
            val height = image.size.height
            if (width !in 1..20_000 || height !in 1..20_000) throw WalletQrImageError(R.string.qr_image_too_large)
            val largest = maxOf(width, height)
            if (largest > 2048) decoder.setTargetSize(maxOf(1, width * 2048 / largest), maxOf(1, height * 2048 / largest))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return decode(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))
                ?: throw WalletQrImageError(R.string.qr_image_no_code)
        } finally {
            bitmap.recycle()
        }
    }

    fun fromCamera(bytes: ByteArray, width: Int, height: Int): String? =
        decode(PlanarYUVLuminanceSource(bytes, width, height, 0, 0, width, height, false))

    private fun decode(source: LuminanceSource): String? {
        val hints = mapOf(DecodeHintType.TRY_HARDER to true)
        fun read(input: LuminanceSource): String? = try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(input)), hints).text
        } catch (_: ReaderException) {
            null
        }
        return (read(source) ?: read(source.invert()))?.trim()?.takeIf { it.isNotEmpty() && it.length <= PaymentRequest.MAX_INPUT }
    }
}
