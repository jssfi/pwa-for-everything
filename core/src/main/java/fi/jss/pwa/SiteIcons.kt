package fi.jss.pwa

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Site icons: the best icon seen for each site is cached as a PNG in filesDir/icons/<id>.png. */
object SiteIcons {
    private fun file(context: Context, id: String) = File(context.filesDir, "icons/$id.png")

    fun load(context: Context, id: String): Bitmap? =
        file(context, id).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }

    /** Stores [bitmap] unless an icon at least as large is already cached. Returns true when stored. */
    @Synchronized
    fun saveIfBetter(context: Context, id: String, bitmap: Bitmap): Boolean {
        val f = file(context, id)
        if (f.exists()) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, opts)
            if (opts.outWidth >= bitmap.width) return false
        }
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
        return true
    }

    /** True when the cached icon was fetched or refreshed within [maxAgeMs]. */
    fun isFresh(context: Context, id: String, maxAgeMs: Long): Boolean {
        val f = file(context, id)
        return f.exists() && System.currentTimeMillis() - f.lastModified() < maxAgeMs
    }

    /**
     * Stores an icon the site itself declares (link tag or manifest), replacing the cached one even when
     * it has the same size, so a site that changes its icon is picked up. A clearly smaller icon never
     * replaces a good cached one. Returns true when the cached icon actually changed.
     */
    @Synchronized
    fun saveRefreshed(context: Context, id: String, bitmap: Bitmap): Boolean {
        val f = file(context, id)
        if (f.exists()) {
            val existing = BitmapFactory.decodeFile(f.path)
            if (existing != null) {
                if (bitmap.width < minOf(existing.width, 192)) {
                    f.setLastModified(System.currentTimeMillis())
                    return false
                }
                if (existing.width == bitmap.width && existing.height == bitmap.height && existing.sameAs(bitmap)) {
                    f.setLastModified(System.currentTimeMillis()) // checked, unchanged: don't re-download for a while
                    return false
                }
            }
        }
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
        return true
    }

    fun delete(context: Context, id: String) {
        file(context, id).delete()
    }

    /** Downloads an image. Call off the main thread. */
    fun download(url: String, userAgent: String?, cookies: String?): Bitmap? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        userAgent?.let { conn.setRequestProperty("User-Agent", it) }
        cookies?.let { conn.setRequestProperty("Cookie", it) }
        conn.inputStream.use { BitmapFactory.decodeStream(it) }.also { conn.disconnect() }
    } catch (e: Exception) {
        null
    }

    /** The icon shown in the app list: the cached site icon, or a letter tile. */
    fun display(context: Context, site: Site, sizePx: Int): Bitmap {
        val icon = load(context, site.id) ?: return letterTile(site, sizePx)
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(icon, null, Rect(0, 0, sizePx, sizePx), Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** An adaptive icon for home screen shortcuts. */
    fun adaptive(context: Context, site: Site): Icon = Icon.createWithAdaptiveBitmap(adaptiveBitmap(context, site))

    /**
     * A full-bleed 432px (108dp at xxxhdpi) adaptive icon layer, or a letter tile when the site has no icon.
     * Only the inner 66dp of an adaptive icon is always visible, so the artwork is kept inside that area.
     *
     * - Transparent icon (a logo): drawn on a white plate at 58%.
     * - Opaque icon with a uniform edge colour (a full-bleed app icon): that colour fills the layer and the
     *   icon is drawn at 70%, so no white border shows and the artwork is not cropped by the mask.
     * - Opaque icon with a gradient or photo edge: drawn full-bleed.
     */
    fun adaptiveBitmap(context: Context, site: Site): Bitmap {
        val size = 432
        val icon = load(context, site.id)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        if (icon == null) {
            canvas.drawColor(colorFor(site))
            drawLetter(canvas, site, size / 2f, size / 2f, size * 0.30f)
            return bmp
        }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        when (val edge = analyzeEdge(icon)) {
            is Edge.Uniform -> {
                canvas.drawColor(edge.color)
                drawCentered(canvas, icon, size * 0.70f, paint)
            }
            Edge.Opaque -> canvas.drawBitmap(icon, null, RectF(0f, 0f, size.toFloat(), size.toFloat()), paint)
            Edge.Transparent -> {
                canvas.drawColor(Color.WHITE)
                drawCentered(canvas, icon, size * 0.58f, paint)
            }
        }
        return bmp
    }

    private fun drawCentered(canvas: Canvas, icon: Bitmap, inner: Float, paint: Paint) {
        val off = (canvas.width - inner) / 2
        canvas.drawBitmap(icon, null, RectF(off, off, off + inner, off + inner), paint)
    }

    private sealed class Edge {
        data class Uniform(val color: Int) : Edge()
        data object Opaque : Edge()
        data object Transparent : Edge()
    }

    /** Looks at the outer border of [icon]: transparent, opaque in one colour, or opaque but varying. */
    private fun analyzeEdge(icon: Bitmap): Edge {
        val w = icon.width
        val h = icon.height
        if (w < 2 || h < 2) return Edge.Transparent
        val samples = ArrayList<Int>()
        val n = 16
        // Sample just inside the border so anti-aliased outer pixels don't skew the result.
        val inset = (minOf(w, h) * 0.01f).toInt().coerceAtLeast(1)
        for (i in 0..n) {
            val x = inset + (w - 1 - 2 * inset) * i / n
            val y = inset + (h - 1 - 2 * inset) * i / n
            samples += icon.getPixel(x, inset)
            samples += icon.getPixel(x, h - 1 - inset)
            samples += icon.getPixel(inset, y)
            samples += icon.getPixel(w - 1 - inset, y)
        }
        // Rounded-corner icons are transparent only in the very corners: judge by the sides, not the corners.
        val transparent = samples.count { Color.alpha(it) < 245 }
        if (transparent > samples.size * 0.15) return Edge.Transparent
        val opaque = samples.filter { Color.alpha(it) >= 245 }
        val r = opaque.map { Color.red(it) }
        val g = opaque.map { Color.green(it) }
        val b = opaque.map { Color.blue(it) }
        val avg = Color.rgb(r.sorted()[r.size / 2], g.sorted()[g.size / 2], b.sorted()[b.size / 2])
        val close = opaque.count {
            Math.abs(Color.red(it) - Color.red(avg)) <= 12 &&
                Math.abs(Color.green(it) - Color.green(avg)) <= 12 &&
                Math.abs(Color.blue(it) - Color.blue(avg)) <= 12
        }
        return if (close >= opaque.size * 0.9) Edge.Uniform(avg) else Edge.Opaque
    }

    /** Small plain bitmap for ActivityManager.TaskDescription. */
    fun taskIcon(context: Context, site: Site): Bitmap = display(context, site, 192)

    private fun letterTile(site: Site, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colorFor(site) }
        canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), size * 0.22f, size * 0.22f, paint)
        drawLetter(canvas, site, size / 2f, size / 2f, size * 0.5f)
        return bmp
    }

    private fun drawLetter(canvas: Canvas, site: Site, cx: Float, cy: Float, textSize: Float) {
        val letter = (site.name.firstOrNull { it.isLetterOrDigit() } ?: site.host.firstOrNull() ?: '?').uppercase()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            this.textSize = textSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val bounds = Rect().also { paint.getTextBounds(letter, 0, letter.length, it) }
        canvas.drawText(letter, cx, cy + bounds.height() / 2f, paint)
    }

    private val palette = intArrayOf(
        0xFF059669.toInt(), 0xFF2563EB.toInt(), 0xFF7C3AED.toInt(), 0xFFDB2777.toInt(),
        0xFFEA580C.toInt(), 0xFF0891B2.toInt(), 0xFF4F46E5.toInt(), 0xFFB45309.toInt(),
    )

    private fun colorFor(site: Site) = palette[Math.floorMod(site.host.ifEmpty { site.name }.hashCode(), palette.size)]
}
