package dev.rohan.foyer.data

import android.content.Context
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.DrawableRes
import dev.rohan.foyer.R
import java.io.File
import java.security.MessageDigest

/** A wallpaper: the built-in backdrop, or one of your photos (cached at 1920x1080). */
sealed interface Photo {
    val id: String
    val caption: String?

    data class Builtin(override val id: String, @DrawableRes val res: Int, override val caption: String?) : Photo
    data class Own(
        override val id: String,
        val source: File,
        val cached: File,
        override val caption: String?,
        val imported: Boolean = false,
    ) : Photo
}

/** An image file found elsewhere on the Fire TV (Downloads, Pictures, DCIM) ready to import. */
data class DeviceImage(val path: String, val name: String, val modified: Long)

/**
 * Your photos, from /sdcard/Pictures/Foyer/ (pushed over adb via `homectl wall`) and from Foyer's
 * own imported photos folder (picked right on the TV from Downloads, Pictures or DCIM).
 * The caption is the file name ("Pangong Tso, Ladakh.jpg"), unless it looks like a camera name.
 * With no user photos, Foyer shows one built-in backdrop (Poppy) so it's never blank.
 */
class PhotoRepository(private val context: Context) {

    /** Sean's cat (DSC02102, cropped 16:9 from the top, 1920x1080). Always there, no permission needed. */
    val builtins: List<Photo.Builtin> = listOf(Photo.Builtin("b:home", R.drawable.wall_default, null))

    val folder: File? get() = PhotoRepository.folder()
    private val importedDir: File get() = File(context.filesDir, "photos")
    private val cacheDir: File get() = File(context.cacheDir, "walls")
    private val framedCacheDir: File get() = File(context.cacheDir, "walls-framed")

    private var lastListing: String? = null
    private var lastScan: List<Photo.Own> = emptyList()

    /**
     * Blocking: scans /sdcard/Pictures/Foyer and Foyer's imported folder, caching any new photo.
     * Corrupt files are skipped silently.
     *
     * Runs every minute, so when nothing in either folder has changed (names, sizes and times of
     * every entry, .txt captions included) and the cached copies are still there, it answers from
     * memory. One scan at a time: two at once could both write the same cache file.
     */
    @Synchronized
    fun scanOwn(): List<Photo.Own> {
        val sources = listOfNotNull(
            folder?.takeIf { it.isDirectory }?.let { Triple(it, "u:", false) },
            importedDir.takeIf { it.isDirectory }?.let { Triple(it, "i:", true) },
        )
        if (sources.isEmpty()) {
            lastListing = ""
            lastScan = emptyList()
            return emptyList()
        }
        val listed = sources.map { (dir, prefix, imported) ->
            val entries = dir.listFiles().orEmpty().sortedBy { it.name }
            Triple(Triple(dir, prefix, imported), entries, entries.joinToString("\n") { "$prefix${it.name}|${it.length()}|${it.lastModified()}" })
        }
        val listing = listed.joinToString("\n--\n") { it.third }
        if (listing == lastListing && lastScan.all { it.cached.isFile }) return lastScan

        cacheDir.mkdirs()
        val keep = HashSet<String>()
        val out = ArrayList<Photo.Own>()
        for ((meta, entries, _) in listed) {
            val (dir, prefix, imported) = meta
            val names = entries.mapTo(HashSet()) { it.name }
            val files = entries
                .filter { it.isFile && it.extension.lowercase() in IMAGE_EXT }
                .sortedBy { it.name.lowercase() }
            for (f in files) {
                val key = hash("$prefix${f.name}|${f.length()}|${f.lastModified()}")
                val cached = File(cacheDir, "$key.jpg")
                if (!cached.exists() && !cache(f, cached, 0.5f, 100)) continue
                keep += cached.name
                // A <name>.txt sidecar wins when Foyer can see it; otherwise the file name.
                val caption = "${f.nameWithoutExtension}.txt".takeIf { it in names }
                    ?.let { runCatching { File(dir, it).useLines { l -> l.firstOrNull() } }.getOrNull() }
                    ?.trim()?.takeIf { it.isNotEmpty() }
                    ?: captionFromName(f.nameWithoutExtension)
                out += Photo.Own("$prefix${f.name}", f, cached, caption, imported)
            }
        }
        cacheDir.listFiles().orEmpty().filter { it.name !in keep }.forEach { it.delete() }
        lastListing = listing
        lastScan = out
        return out
    }

    /**
     * Scans common Fire TV folders (Downloads, Pictures, DCIM) and MediaStore for images not
     * already in Foyer's folders, newest first, so the user can pick a main photo right on the TV.
     */
    fun scanDeviceImages(): List<DeviceImage> {
        val foyerPath = runCatching { folder?.canonicalPath }.getOrNull()
        val seen = HashSet<String>()
        val found = ArrayList<DeviceImage>()

        fun consider(f: File) {
            if (!f.isFile || !f.canRead() || f.length() <= 0L) return
            if (f.extension.lowercase() !in IMAGE_EXT) return
            val canonical = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
            if (foyerPath != null && canonical.startsWith(foyerPath + File.separator)) return
            if (seen.add(canonical)) {
                found += DeviceImage(f.absolutePath, f.nameWithoutExtension, f.lastModified())
            }
        }

        fun walk(dir: File, depth: Int) {
            if (depth < 0 || !dir.isDirectory) return
            val canonical = runCatching { dir.canonicalPath }.getOrNull()
            if (foyerPath != null && canonical == foyerPath) return
            for (child in dir.listFiles().orEmpty()) {
                if (child.name.startsWith(".")) continue
                if (child.isFile) consider(child)
                else if (child.isDirectory && depth > 0) walk(child, depth - 1)
            }
        }

        @Suppress("DEPRECATION")
        val roots = listOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
        )
        roots.forEach { runCatching { walk(it, depth = 2) } }

        // MediaStore catches images placed elsewhere on external storage (e.g. Send Files to TV).
        runCatching {
            @Suppress("DEPRECATION")
            val cols = arrayOf(MediaStore.Images.Media.DATA)
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                cols,
                null,
                null,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC",
            )?.use { c ->
                val dataCol = c.getColumnIndex(MediaStore.Images.Media.DATA)
                if (dataCol >= 0) {
                    var n = 0
                    while (c.moveToNext() && n < MAX_DEVICE_IMAGES * 2) {
                        val path = c.getString(dataCol) ?: continue
                        consider(File(path))
                        n++
                    }
                }
            }
        }

        return found.sortedByDescending { it.modified }.take(MAX_DEVICE_IMAGES)
    }

    /** Copies [path] into Foyer's private photos folder so it stays available and can be managed on TV. */
    @Synchronized
    fun importPhoto(path: String): Photo.Own? {
        val src = File(path)
        if (!src.isFile || !src.canRead()) return null
        val check = Images.decodeUserPhoto(src) ?: return null
        check.recycle()
        importedDir.mkdirs()
        val ext = src.extension.lowercase().takeIf { it in IMAGE_EXT } ?: "jpg"
        val base = src.nameWithoutExtension.ifBlank { "photo" }
        var dst = File(importedDir, "$base.$ext")
        var n = 2
        while (dst.exists()) {
            dst = File(importedDir, "$base-$n.$ext")
            n++
        }
        val copied = runCatching { src.copyTo(dst, overwrite = true); true }.getOrDefault(false)
        if (!copied) { dst.delete(); return null }
        lastListing = null
        return scanOwn().firstOrNull { it.imported && it.source.name == dst.name }
    }

    /** Removes a photo that was imported on the TV (files pushed over adb stay owned by adb). */
    @Synchronized
    fun deleteImported(photo: Photo.Own): Boolean {
        if (!photo.imported) return false
        val ok = runCatching { photo.source.delete() }.getOrDefault(false)
        lastListing = null
        return ok
    }

    fun deviceThumb(path: String): Bitmap? = Images.thumbFile(File(path))

    private fun cache(src: File, dst: File, alignY: Float, zoom: Int): Boolean {
        val decoded = Images.decodeUserPhoto(src) ?: return false
        val wall = Images.cropToWall(decoded, alignY, zoom)
        if (wall !== decoded) decoded.recycle()
        val tmp = File(dst.path + ".tmp")
        val ok = runCatching { tmp.outputStream().use { wall.compress(Bitmap.CompressFormat.JPEG, 90, it) } }.getOrDefault(false)
        wall.recycle()
        return ok && tmp.renameTo(dst)
    }

    /** Returns a cached 1920x1080 framed copy of [p] for non-default position/zoom, or [p.cached] at default. */
    @Synchronized
    private fun framedFile(p: Photo.Own, style: WallStyle): File {
        if (style.position == PhotoPosition.Center && style.zoom == 100) return p.cached
        if (!p.source.isFile) return p.cached
        framedCacheDir.mkdirs()
        val key = hash("${p.id}|${p.source.length()}|${p.source.lastModified()}|${style.position.name}|${style.zoom}")
        val dst = File(framedCacheDir, "$key.jpg")
        if (dst.isFile) {
            dst.setLastModified(System.currentTimeMillis())
            return dst
        }
        if (!cache(p.source, dst, style.position.alignY, style.zoom)) return p.cached
        val all = framedCacheDir.listFiles().orEmpty().filter { it.isFile && it.extension == "jpg" }
        if (all.size > MAX_FRAMED_CACHE) {
            all.sortedByDescending { it.lastModified() }.drop(MAX_FRAMED_CACHE).forEach { it.delete() }
        }
        return dst
    }

    fun full(p: Photo, style: WallStyle = WallStyle()): Bitmap? = when (p) {
        is Photo.Builtin -> Images.wallResource(context.resources, p.res, style)
        is Photo.Own -> Images.wallFile(framedFile(p, style), style.brightness)
    }

    /** Small software decode (240x135), source for the frosted copy and thumbnails. */
    fun small(p: Photo): Bitmap? = when (p) {
        is Photo.Builtin -> Images.smallResource(context.resources, p.res)
        is Photo.Own -> Images.smallFile(p.cached)
    }

    private fun hash(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX_DEVICE_IMAGES = 60
        private const val MAX_FRAMED_CACHE = 12

        /** Where photos are pushed (`homectl wall`). */
        @Suppress("DEPRECATION")
        fun folder(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Foyer")

        /** Where tile art is pushed (`homectl art`): <package>.jpg. Not a photo: the scan skips folders. */
        fun artFolder(): File = File(folder(), "art")

        private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")
        private val CAMERA = Regex("^(img|pxl|dsc|dscn|dscf|dji|gopr|mvimg|vid|screenshot|screen shot|photo|image|pic|wp|whatsapp image|signal|sam|p)[ \\-]?\\d")
        private val HASHY = Regex("^[0-9a-f\\- ]{12,}$")

        /** "Pangong Tso, Ladakh" -> itself; "IMG_2041", "PXL_20260412_0931", "1699999999" -> none. */
        fun captionFromName(base: String): String? {
            val s = base.replace('_', ' ').replace(Regex("\\s+"), " ").trim()
            val lower = s.lowercase()
            return when {
                s.count { it.isLetter() } < 3 -> null
                CAMERA.containsMatchIn(lower) -> null
                HASHY.matches(lower) -> null
                else -> s
            }
        }
    }
}
