package app.resound.feedback

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.util.Base64

/** 解码时限尺寸并按照片方向旋转。重新编码只保留像素，不携带 EXIF。 */
internal fun feedbackImage(resolver: ContentResolver, uri: Uri): String = feedbackImage(ImageDecoder.createSource(resolver, uri))

internal fun feedbackImage(source: ImageDecoder.Source): String {
    var bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val w = info.size.width
        val h = info.size.height
        val scale = 1600.0 / maxOf(w, h)
        if (scale < 1) decoder.setTargetSize(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()))
    }
    try {
        val buffer = ByteArrayOutputStream()
        while (true) {
            for (quality in 90 downTo 20 step 10) {
                buffer.reset()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer))
                if (buffer.size() <= 500_000) return Base64.getEncoder().encodeToString(buffer.toByteArray())
            }
            val smaller = Bitmap.createScaledBitmap(bitmap, maxOf(1, bitmap.width / 2), maxOf(1, bitmap.height / 2), true)
            bitmap.recycle()
            bitmap = smaller
        }
    } finally { bitmap.recycle() }
}
