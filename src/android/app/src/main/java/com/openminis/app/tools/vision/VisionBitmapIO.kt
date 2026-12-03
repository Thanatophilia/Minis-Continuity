package com.openminis.app.tools.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream

/** Bounded snapshots prevent header/decode races and full-resolution decoder bombs. */
internal object VisionBitmapIO {
    fun decode(file: File, scope: VisionPathScope): Bitmap {
        scope.recheck(file)
        val fd = Os.open(file.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        val bytes = FileInputStream(fd).use { input ->
            val stat = Os.fstat(fd)
            require(OsConstants.S_ISREG(stat.st_mode)) { "Image must be a regular file" }
            require(stat.st_size in 1..VisionImageCore.MAX_FILE_BYTES) { "Image compressed size exceeds limit" }
            scope.recheck(file)
            val current = Os.lstat(file.absolutePath)
            require(current.st_dev == stat.st_dev && current.st_ino == stat.st_ino) { "Image changed during secure open" }
            val buffer = ByteArray(32 * 1024)
            val out = ByteArrayOutputStream(stat.st_size.toInt())
            var total = 0L
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Image read cancelled")
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                require(total <= VisionImageCore.MAX_FILE_BYTES) { "Image grew past compressed size limit" }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inScaled = false }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val size = VisionImageCore.size(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        options.inMutable = false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IllegalArgumentException("Unsupported or corrupt raster image")
        if (bitmap.width != size.width || bitmap.height != size.height) {
            bitmap.recycle()
            throw IllegalArgumentException("Decoded dimensions differ from validated bounds")
        }
        return bitmap
    }

    /** Exclusive creation, no user-selected filenames, no partial output on failure. */
    fun write(file: File, scope: VisionPathScope, limit: Long, body: (OutputStream) -> Unit) {
        scope.recheck(file)
        val fd = Os.open(file.absolutePath,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW, 384)
        try {
            FileOutputStream(fd).use { raw ->
                scope.recheck(file)
                val opened = Os.fstat(fd)
                val current = Os.lstat(file.absolutePath)
                require(opened.st_dev == current.st_dev && opened.st_ino == current.st_ino) { "Artifact changed during secure open" }
                val bounded = object : FilterOutputStream(raw) {
                    var count = 0L
                    override fun write(b: Int) {
                        require(++count <= limit) { "Artifact exceeds byte limit" }
                        out.write(b)
                    }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        count += len
                        require(count <= limit) { "Artifact exceeds byte limit" }
                        out.write(b, off, len)
                    }
                }
                body(bounded)
                bounded.flush()
            }
            scope.recheck(file)
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    fun png(bitmap: Bitmap, file: File, scope: VisionPathScope) = write(file, scope, VisionImageCore.MAX_OUTPUT_BYTES) {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "PNG compression failed" }
    }
}
