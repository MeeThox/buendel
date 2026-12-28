package de.buendel.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/** Die Fotos des Handys: fertige Bilder kommen hinein, Vorlagen heraus. */
object Photos {
    private const val ALBUM = "Buendel"

    /** Mehr Kantenlänge braucht eine Vorlage nicht. Die Oberfläche verkleinert sie noch einmal. */
    private const val SIDE = 1280

    /** Fotos haben heute bis zu 200 Megapixel oder das Format HEIC. Daran scheitert die Oberfläche, Android nicht. */
    fun shrink(context: Context, photo: Uri, target: File): File {
        val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, photo)) { decoder, info, _ ->
            val (width, height) = info.size.width to info.size.height
            val scale = minOf(1f, SIDE.toFloat() / maxOf(width, height))
            decoder.setTargetSize(maxOf(1, (width * scale).toInt()), maxOf(1, (height * scale).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        target.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        return target
    }

    /** Legt ein Bild ins Fotoalbum „Buendel". */
    fun add(context: Context, picture: File, name: String) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val target = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Das Fotoalbum nimmt nichts an.")
        try {
            (resolver.openOutputStream(target) ?: throw IOException("Das Fotoalbum nimmt nichts an.")).use { out -> picture.inputStream().use { it.copyTo(out) } }
            // Erst jetzt taucht das Bild in der Galerie auf.
            if (Build.VERSION.SDK_INT >= 29) resolver.update(target, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(target, null, null)
            throw e
        }
    }
}
