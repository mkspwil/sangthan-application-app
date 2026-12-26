package org.vaishnav.samiti

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/** PhonePe ki share ki hui receipt (image ya PDF) se text padhna. Sab kuch phone par hi hota hai, internet nahi chahiye. */
object Ocr {
    private val main = Handler(Looper.getMainLooper())

    fun read(ctx: Context, uri: Uri, mime: String, cb: (String?) -> Unit) {
        Thread {
            var out: String? = null
            try {
                val bmp = load(ctx, uri, mime)
                if (bmp != null) {
                    val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    out = Tasks.await(rec.process(InputImage.fromBitmap(bmp, 0))).text
                }
            } catch (e: Throwable) {
                out = null
            }
            main.post { cb(out) }
        }.start()
    }

    private fun load(ctx: Context, uri: Uri, mime: String): Bitmap? {
        val isPdf = mime.contains("pdf", true) || (ctx.contentResolver.getType(uri) ?: "").contains("pdf", true)
        if (isPdf) {
            val fd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: return null
            fd.use {
                PdfRenderer(it).use { r ->
                    if (r.pageCount == 0) return null
                    r.openPage(0).use { p ->
                        val w = 1600
                        val h = (p.height * (w.toFloat() / p.width)).toInt()
                        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        b.eraseColor(Color.WHITE)
                        p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        return b
                    }
                }
            }
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1
        while (o.outWidth / s > 2400 || o.outHeight / s > 2400) s *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = s }
        return ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) }
    }
}
