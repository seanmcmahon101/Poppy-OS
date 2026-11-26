package dev.rohan.foyer.data

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Every bitmap decode in Foyer goes through here, so every bitmap is decoded at the size it's drawn.
 * On the TV, display bitmaps are HARDWARE: pixels live in graphics memory only, no Java-heap copy.
 * Robolectric can't make HARDWARE bitmaps, so tests flip [hardware] off.
 */
object Images {
    @Volatile var hardware: Boolean = true

    const val WALL_W = 1920
    const val WALL_H = 1080
    /** A focused tile is 152 x 85.5 dp at scale 1.13, on a 2 px/dp screen. */
    const val ART_W = 344
    const val ART_H = 194
    const val THUMB_W = 256
    const val THUMB_H = 144

    fun resource(res: Resources, @DrawableRes id: Int, w: Int, h: Int): Bitmap? = runCatching {
        if (hardware) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(res, id)) { d, _, _ ->
                d.setTargetSize(w, h)
                d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            }
        } else {
            val o = BitmapFactory.Options().apply { inSampleSize = sampleSize(res, id, w, h) }
            BitmapFactory.decodeResource(res, id, o)?.let { scaleTo(it, w, h) }
        }
    }.getOrNull()

    fun file(f: File, w: Int, h: Int): Bitmap? = runCatching {
        if (hardware) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, _, _ ->
                d.setTargetSize(w, h)
                d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            }
        } else {
            BitmapFactory.decodeFile(f.path)?.let { scaleTo(it, w, h) }
        }
    }.getOrNull()

    /**
     * Tile art from a file of any size or shape (`homectl art`): scaled to cover a focused tile and
     * centre-cropped, decoded straight to that size, so a 4000 px photo costs what a banner does.
     */
    fun artFile(f: File): Bitmap? = runCatching {
        if (hardware) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, info, _ ->
                val (sw, sh, x, y) = cover(info.size.width, info.size.height, ART_W, ART_H)
                d.setTargetSize(sw, sh)
                d.crop = android.graphics.Rect(x, y, x + ART_W, y + ART_H)
                d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            }
        } else {
            BitmapFactory.decodeFile(f.path)?.let { src ->
                val (sw, sh, x, y) = cover(src.width, src.height, ART_W, ART_H)
                val scaled = Bitmap.createScaledBitmap(src, sw, sh, true).also { if (it !== src) src.recycle() }
                Bitmap.createBitmap(scaled, x, y, ART_W, ART_H).also { if (it !== scaled) scaled.recycle() }
            }
        }
    }.getOrNull()

    /**
     * How to make a [w] x [h] image exactly cover [tw] x [th]: the size to scale it to, then the
     * centred crop's left and top, as (scaledW, scaledH, left, top).
     */
    fun cover(w: Int, h: Int, tw: Int, th: Int): IntArray {
        val s = max(tw / w.toFloat(), th / h.toFloat())
        val sw = max(tw, ceil(w * s).toInt())
        val sh = max(th, ceil(h * s).toInt())
        return intArrayOf(sw, sh, (sw - tw) / 2, (sh - th) / 2)
    }

    /**
     * A wallpaper for the screen: decoded once in software at 1920x1080, framed/zoomed if needed,
     * the scrims painted in, then moved to graphics memory. On screen that's one full-screen pass
     * instead of four, which is what this GPU can afford. Transient cost: one 8 MB software bitmap.
     */
    fun wallResource(res: Resources, @DrawableRes id: Int, style: WallStyle = WallStyle()): Bitmap? = bakeWall(style.brightness) {
        val raw = if (hardware) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(res, id)) { d, _, _ ->
                if (style.zoom == 100 && style.position == PhotoPosition.Center) d.setTargetSize(WALL_W, WALL_H)
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                d.isMutableRequired = true
            }
        } else {
            BitmapFactory.decodeResource(res, id, BitmapFactory.Options().apply { inScaled = false; inMutable = true })
        } ?: return@bakeWall null
        if (style.zoom == 100 && style.position == PhotoPosition.Center) {
            scaleTo(raw, WALL_W, WALL_H)
        } else {
            cropToWall(raw, style.position.alignY, style.zoom).also { if (it !== raw) raw.recycle() }
        }
    }

    fun wallFile(f: File, brightness: PhotoBrightness = PhotoBrightness.Normal): Bitmap? = bakeWall(brightness) {
        if (hardware) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, _, _ ->
                d.setTargetSize(WALL_W, WALL_H)
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                d.isMutableRequired = true
            }
        } else {
            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inMutable = true })?.let { scaleTo(it, WALL_W, WALL_H) }
        }
    }

    private inline fun bakeWall(brightness: PhotoBrightness, decode: () -> Bitmap?): Bitmap? = runCatching {
        val src = decode() ?: return null
        val b = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) src
        else src.copy(Bitmap.Config.ARGB_8888, true).also { if (it !== src) src.recycle() }
        bakeScrims(b, brightness)
        toDisplay(b)
    }.getOrNull()

    /** The scrims in 1920-wide px: optional dim veil, top fade (behind the centred clock), bottom fade (behind the shelf). */
    fun bakeScrims(b: Bitmap, brightness: PhotoBrightness = PhotoBrightness.Normal) {
        val c = android.graphics.Canvas(b)
        val w = b.width.toFloat()
        val h = b.height.toFloat()
        fun shade(a: Float) = (Math.round(a * 255) shl 24) or 0x05070B
        val p = android.graphics.Paint(android.graphics.Paint.DITHER_FLAG)
        if (brightness.dim > 0f) {
            p.color = shade(brightness.dim)
            c.drawRect(0f, 0f, w, h, p)
        }
        val clamp = android.graphics.Shader.TileMode.CLAMP
        p.shader = android.graphics.LinearGradient(0f, 0f, 0f, h * 0.24f, shade(brightness.topScrim), shade(0f), clamp)
        c.drawRect(0f, 0f, w, h * 0.24f, p)
        p.shader = android.graphics.LinearGradient(
            0f, h * 0.44f, 0f, h,
            intArrayOf(shade(0f), shade(brightness.bottomMid), shade(brightness.bottomEnd)),
            floatArrayOf(0f, 0.26f / 0.56f, 1f),
            clamp,
        )
        c.drawRect(0f, h * 0.44f, w, h, p)
    }

    /** A small software decode (1/8 size) for the frosted-glass copy and thumbnails. */
    fun smallResource(res: Resources, @DrawableRes id: Int): Bitmap? = runCatching {
        BitmapFactory.decodeResource(res, id, BitmapFactory.Options().apply { inSampleSize = 8; inScaled = false })
    }.getOrNull()

    fun smallFile(f: File): Bitmap? = runCatching {
        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 8 })
    }.getOrNull()

    /** Thumbnail of an arbitrary image file on the Fire TV, centre-cropped to [THUMB_W] x [THUMB_H]. */
    fun thumbFile(f: File): Bitmap? = runCatching {
        if (hardware) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, info, _ ->
                val (sw, sh, x, y) = cover(info.size.width, info.size.height, THUMB_W, THUMB_H)
                d.setTargetSize(sw, sh)
                d.crop = android.graphics.Rect(x, y, x + THUMB_W, y + THUMB_H)
                d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            var s = 1
            while (bounds.outWidth / (s * 2) >= THUMB_W && bounds.outHeight / (s * 2) >= THUMB_H) s *= 2
            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })?.let { src ->
                val (sw, sh, x, y) = cover(src.width, src.height, THUMB_W, THUMB_H)
                val scaled = Bitmap.createScaledBitmap(src, sw, sh, true).also { if (it !== src) src.recycle() }
                Bitmap.createBitmap(scaled, x, y, THUMB_W, THUMB_H).also { if (it !== scaled) scaled.recycle() }
            }
        }
    }.getOrNull()

    /** Draws an app banner (or any drawable) to fill a tile, centre-cropped. */
    fun fromDrawable(d: Drawable, w: Int, h: Int): Bitmap {
        val soft = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(soft)
        val iw = d.intrinsicWidth.takeIf { it > 0 } ?: w
        val ih = d.intrinsicHeight.takeIf { it > 0 } ?: h
        val s = max(w / iw.toFloat(), h / ih.toFloat())
        val dw = (iw * s).toInt()
        val dh = (ih * s).toInt()
        d.setBounds((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2)
        d.draw(c)
        return toDisplay(soft)
    }

    /** Moves a software bitmap into graphics memory on the TV. */
    fun toDisplay(soft: Bitmap): Bitmap {
        if (!hardware) return soft
        val hw = soft.copy(Bitmap.Config.HARDWARE, false) ?: return soft
        soft.recycle()
        return hw
    }

    private fun scaleTo(b: Bitmap, w: Int, h: Int): Bitmap {
        if (b.width == w && b.height == h) return b
        val out = Bitmap.createScaledBitmap(b, w, h, true)
        if (out !== b) b.recycle()
        return out
    }

    private fun sampleSize(res: Resources, id: Int, w: Int, h: Int): Int {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true; inScaled = false }
        BitmapFactory.decodeResource(res, id, o)
        var s = 1
        while (o.outWidth / (s * 2) >= w && o.outHeight / (s * 2) >= h) s *= 2
        return s
    }

    /**
     * 16:9 crop rectangle inside a [w] x [h] image with vertical alignment [alignY] (0 = top,
     * 0.5 = centre, 1 = bottom) and [zoom] percent (100 = fill, 150 = 1.5x zoom), as
     * (left, top, cropW, cropH). Pure math, so it's JVM-testable.
     */
    fun wallCrop(w: Int, h: Int, alignY: Float = 0.5f, zoom: Int = 100): IntArray {
        val target = WALL_W / WALL_H.toFloat()
        val (baseW, baseH) = if (w / h.toFloat() > target) {
            (h * target) to h.toFloat()
        } else {
            w.toFloat() to (w / target)
        }
        val z = (zoom / 100f).coerceAtLeast(1f)
        val cw = (baseW / z).roundToInt().coerceIn(1, w)
        val ch = (baseH / z).roundToInt().coerceIn(1, h)
        val left = ((w - cw) / 2).coerceIn(0, w - cw)
        val top = ((h - ch) * alignY.coerceIn(0f, 1f)).roundToInt().coerceIn(0, h - ch)
        return intArrayOf(left, top, cw, ch)
    }

    /** Crop to 16:9 with [alignY] and [zoom], then scale to 1920x1080. */
    fun cropToWall(src: Bitmap, alignY: Float = 0.5f, zoom: Int = 100): Bitmap {
        val (left, top, cw, ch) = wallCrop(src.width, src.height, alignY, zoom)
        val cropped = if (left == 0 && top == 0 && cw == src.width && ch == src.height) src
        else Bitmap.createBitmap(src, left, top, cw, ch)
        val out = if (cropped.width == WALL_W && cropped.height == WALL_H) cropped
        else Bitmap.createScaledBitmap(cropped, WALL_W, WALL_H, true)
        if (cropped !== src && cropped !== out) cropped.recycle()
        return out
    }

    /**
     * Decodes an arbitrary user photo (JPEG, PNG, WebP, HEIC) at roughly wall size without loading
     * it full-res. ImageDecoder honours EXIF rotation; BitmapFactory is the fallback.
     */
    fun decodeUserPhoto(f: File): Bitmap? = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, info, _ ->
            var s = 1
            while (info.size.width / (s * 2) >= WALL_W && info.size.height / (s * 2) >= WALL_H) s *= 2
            d.setTargetSampleSize(s)
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.getOrNull() ?: decodeUserPhotoCompat(f)

    private fun decodeUserPhotoCompat(f: File): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var s = 1
        while (bounds.outWidth / (s * 2) >= WALL_W && bounds.outHeight / (s * 2) >= WALL_H) s *= 2
        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
    }.getOrNull()
}
