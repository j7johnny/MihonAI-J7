package mihonai.translation.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import mihonai.translation.ocr.Pixels
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** 補好的背景存成檔案：幾塊、每一塊的位置和 WebP 圖片。 */
internal object PatchFile {

    private const val QUALITY = 90

    fun write(file: File, patches: List<Patch>) {
        val temporary = File(file.path + ".tmp")
        DataOutputStream(temporary.outputStream().buffered()).use { out ->
            out.writeInt(patches.size)
            for (patch in patches) {
                val pixels = patch.pixels
                val bitmap = Bitmap.createBitmap(pixels.argb, pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
                val image = ByteArrayOutputStream()
                @Suppress("DEPRECATION") // 分成有損和無損的新常數要 Android 11
                bitmap.compress(Bitmap.CompressFormat.WEBP, QUALITY, image)
                bitmap.recycle()
                out.writeInt(patch.left)
                out.writeInt(patch.top)
                out.writeInt(image.size())
                image.writeTo(out)
            }
        }
        temporary.renameTo(file)
    }

    /** 還沒補過回傳 null。 */
    fun read(file: File): List<Patch>? {
        if (!file.exists()) return null
        return DataInputStream(file.inputStream().buffered()).use { input ->
            List(input.readInt()) {
                val left = input.readInt()
                val top = input.readInt()
                val image = ByteArray(input.readInt()).also(input::readFully)
                val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size) ?: return null
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                Patch(left, top, Pixels(bitmap.width, bitmap.height, pixels)).also { bitmap.recycle() }
            }
        }
    }
}
