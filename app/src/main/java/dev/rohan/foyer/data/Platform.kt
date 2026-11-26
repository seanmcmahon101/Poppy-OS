package dev.rohan.foyer.data

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AColor
import android.provider.Settings
import android.util.Log
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toBitmap
import java.io.File

/** What a tile shows. */
sealed interface Art {
    data class Picture(val bitmap: ImageBitmap) : Art
    /** No art or banner: the app icon on a dark colour taken from it, with the name. */
    data class Generated(val icon: ImageBitmap?, val color: Color) : Art
}

/** Everything Foyer needs from the system. Faked in tests. (A stick has no HDMI inputs: upstream's Inputs are gone.) */
interface Platform {
    /** Blocking. Every launchable app that isn't blocklisted, one per package. */
    fun scanApps(): List<App>
    /** Blocking. */
    fun art(app: App): Art
    fun launch(pkg: String): Boolean
    fun openSettings(): Boolean
}

/** Pending hop from the Settings-app screen to Amazon's main grid (see AndroidPlatform.openSettings). */
object SettingsHandoff {
    @Volatile var armedAt = 0L
    /** Foyer must stop within this long of the press for the hop to happen at all. */
    const val WINDOW_MS = 1_400L
    /**
     * When to hop, after the press. Late enough that Amazon's Settings screen has drawn (measured
     * 350-640 ms) so Home on Fire has seen it; early enough to stay inside its 2 s "recent OK" window.
     */
    const val HOP_AT_MS = 1_050L

    /** Delay until the hop, or -1 if none is due. */
    fun take(): Long {
        val since = android.os.SystemClock.uptimeMillis() - armedAt
        armedAt = 0L
        return if (since < WINDOW_MS) (HOP_AT_MS - since).coerceAtLeast(150L) else -1L
    }
}

class AndroidPlatform(private val context: Context) : Platform {
    private val pm: PackageManager = context.packageManager

    override fun scanApps(): List<App> {
        val byPkg = LinkedHashMap<String, ResolveInfo>()
        fun query(category: String) =
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
        query(Intent.CATEGORY_LEANBACK_LAUNCHER).forEach { byPkg.putIfAbsent(it.activityInfo.packageName, it) }
        query(Intent.CATEGORY_LAUNCHER).forEach { byPkg.putIfAbsent(it.activityInfo.packageName, it) }
        return byPkg.values
            .filter { !AppRules.isBlocked(it.activityInfo.packageName) }
            .map { ri ->
                val pkg = ri.activityInfo.packageName
                App(pkg, AppRules.label(pkg) { runCatching { ri.loadLabel(pm).toString() }.getOrNull() })
            }
    }

    /** Pushed art (`homectl art`), then bundled art, then the app's banner, then its icon on a colour. */
    override fun art(app: App): Art {
        customArt(app.pkg)?.let { f -> Images.artFile(f)?.let { return Art.Picture(it.asImageBitmap()) } }
        bundledArt(context, app.pkg)?.let { id ->
            Images.resource(context.resources, id, Images.ART_W, Images.ART_H)?.let { return Art.Picture(it.asImageBitmap()) }
        }
        val banner = runCatching {
            val launch = pm.getLeanbackLaunchIntentForPackage(app.pkg)
            launch?.component?.let { pm.getActivityBanner(it) } ?: pm.getApplicationBanner(app.pkg)
        }.getOrNull()
        if (banner != null) return Art.Picture(Images.fromDrawable(banner, Images.ART_W, Images.ART_H).asImageBitmap())
        val icon = runCatching { pm.getApplicationIcon(app.pkg).toBitmap(80, 80, Bitmap.Config.ARGB_8888) }.getOrNull()
        val color = icon?.let { darkTone(it) } ?: Color(0xFF1A1D24)
        return Art.Generated(icon?.let { Images.toDisplay(it).asImageBitmap() }, color)
    }

    /** The icon's average colour, darkened to about 25% luminance. */
    private fun darkTone(icon: Bitmap): Color {
        val one = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        Canvas(one).drawBitmap(Bitmap.createScaledBitmap(icon, 1, 1, true), 0f, 0f, null)
        val avg = one.getPixel(0, 0)
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(avg or (0xFF shl 24), hsl)
        hsl[2] = 0.18f
        hsl[1] = hsl[1].coerceAtMost(0.55f)
        return Color(ColorUtils.HSLToColor(hsl) or AColor.BLACK)
    }

    override fun launch(pkg: String): Boolean {
        val intent = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: return false
        return start(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /**
     * Lands on Amazon's main Settings grid, even with Home on Fire redirecting Home.
     *
     * The grid lives inside Amazon's home app: ACTION_SETTINGS resolves to
     * com.amazon.tv.launcher/.ui.SettingsActivity, a NoDisplay trampoline into HomeActivity_vNext.
     * Started straight from Foyer, Home on Fire reads that as a Home press and bounces back.
     * Home on Fire leaves Amazon's home alone when it arrives from one of Amazon's own shell
     * screens within 2 s of an OK/Back press (HijackService.handleAmazonHomeArrival: "deliberate
     * move inside the Amazon shell"). So: open a Settings-app screen first (the OK on Foyer's
     * button is the recent key), and once it's in front (MainActivity.onStop) hop to the grid.
     * Without Home on Fire the same two steps just land on the grid.
     */
    override fun openSettings(): Boolean {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
        for (action in SETTINGS_ACTIONS) {
            val ri = pm.resolveActivity(Intent(action), PackageManager.MATCH_DEFAULT_ONLY) ?: continue
            val pkg = ri.activityInfo.packageName
            if (pkg == AMAZON_LAUNCHER || pkg == "android") continue // trampoline or chooser
            val intent = Intent(action).setClassName(pkg, ri.activityInfo.name).addFlags(flags)
            if (start(intent)) {
                armSettingsHandoff()
                return true
            }
        }
        // Fallback when implicit resolution doesn't match a direct Fire TV Settings screen.
        for ((pkg, cls) in DIRECT_SETTINGS_ACTIVITIES) {
            if (start(Intent().setClassName(pkg, cls).addFlags(flags))) {
                armSettingsHandoff()
                return true
            }
        }
        return openSettingsGrid()
    }

    private fun armSettingsHandoff() {
        // The hop needs the background-launch exemption; without it the user stays on
        // this Settings screen, which still reaches Network, Storage, About and so on.
        if (Settings.canDrawOverlays(context)) SettingsHandoff.armedAt = android.os.SystemClock.uptimeMillis()
    }

    /**
     * Second step of [openSettings]: the main grid. Named explicitly: from an app, the implicit
     * ACTION_SETTINGS can resolve to Amazon's do-nothing CTSDummySettingsHandler instead.
     */
    fun openSettingsGrid(): Boolean {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
        return start(Intent(Settings.ACTION_SETTINGS).setClassName(AMAZON_LAUNCHER, "$AMAZON_LAUNCHER.ui.SettingsActivity").addFlags(flags)) ||
            start(Intent(Settings.ACTION_SETTINGS).addFlags(flags))
    }

    private fun start(intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "start $intent", e)
        false
    }

    companion object {
        private const val TAG = "Foyer"
        private const val AMAZON_LAUNCHER = "com.amazon.tv.launcher"
        /** Ordered by how close to the top of Settings each lands ("My Fire TV" first). */
        private val SETTINGS_ACTIONS = listOf(
            Settings.ACTION_DEVICE_INFO_SETTINGS,
            Settings.ACTION_WIFI_SETTINGS,
            Settings.ACTION_APPLICATION_SETTINGS,
            Settings.ACTION_DISPLAY_SETTINGS,
            Settings.ACTION_DATE_SETTINGS,
        )
        /** Known Fire OS 8 settings screens, tried directly if implicit actions don't resolve. */
        private val DIRECT_SETTINGS_ACTIVITIES = listOf(
            "com.amazon.tv.settings.v2" to "com.amazon.tv.settings.v2.tv.device.DeviceActivity",
            "com.amazon.tv.settings.v2" to "com.amazon.tv.settings.v2.tv.network.NetworkActivity",
            "com.amazon.tv.settings.v2" to "com.amazon.tv.settings.v2.tv.applications.ApplicationsActivity",
            "com.amazon.tv.settings.v2" to "com.amazon.tv.settings.v2.tv.display_sounds.DisplayAndSoundsActivity",
        )
        private val artIds = java.util.concurrent.ConcurrentHashMap<String, Int>()

        /**
         * Optional brand art: an art_<key> drawable from app/local/res (see [AppRules.artKey]), which
         * stays out of git because the logos belong to their owners. Found by name, since a checkout
         * may have none of it; res/raw/keep.xml stops the resource shrinker from dropping it. Null
         * means "use the banner".
         */
        @android.annotation.SuppressLint("DiscouragedApi")
        fun bundledArt(context: Context, pkg: String): Int? {
            val key = AppRules.artKey(pkg)
            return artIds.getOrPut(key) { context.resources.getIdentifier("art_$key", "drawable", context.packageName) }
                .takeIf { it != 0 }
        }

        private val ART_EXT = setOf("jpg", "jpeg", "png", "webp")
        private var artStamp = -1L
        private var artFiles: Map<String, File> = emptyMap()

        /**
         * Tile art pushed over adb: /sdcard/Pictures/Foyer/art/<package>.jpg (or .png, .webp), read
         * with the photo permission Foyer already has. The folder is listed once and again only when
         * its modified time moves, so asking for every app on a cold start costs one listing.
         */
        @Synchronized
        fun customArt(pkg: String): File? {
            val dir = PhotoRepository.artFolder()
            val stamp = dir.lastModified() // 0 while the folder doesn't exist
            if (stamp != artStamp) {
                artFiles = dir.listFiles().orEmpty()
                    .filter { it.isFile && it.extension.lowercase() in ART_EXT }
                    .associateBy { it.nameWithoutExtension }
                artStamp = stamp
            }
            return artFiles[pkg]
        }

        /** `homectl art` just changed the folder: list it again next time, whatever its time says. */
        @Synchronized
        fun forgetCustomArt() { artStamp = -1L }
    }
}
