package dev.rohan.foyer

import android.os.Environment
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import dev.rohan.foyer.data.Images
import dev.rohan.foyer.data.Layout
import dev.rohan.foyer.data.LayoutStore
import dev.rohan.foyer.data.PhotoBrightness
import dev.rohan.foyer.data.PhotoPosition
import dev.rohan.foyer.data.Rotation
import dev.rohan.foyer.data.WallStyle
import dev.rohan.foyer.ui.FoyerScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * Renders every state of the home screen at the TV's 1920x1080 and walks the focus map with the
 * D-pad. PNGs land in app/build/outputs/roborazzi/ (run recordRoborazziDebug).
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30], qualifiers = "w960dp-h540dp-land-television-xhdpi-notouch-dpad")
class HomeScreenTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var fake: FakePlatform
    private lateinit var model: FoyerModel

    @Before fun setUp() {
        Images.hardware = false
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
    }

    private fun at(hour: Int, minute: Int): Long = Calendar.getInstance().apply {
        set(2026, Calendar.OCTOBER, 11, hour, minute, 0)
    }.timeInMillis

    private fun launch(hour: Int = 19, minute: Int = 42, before: (FoyerModel) -> Unit = {}) {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        fake = FakePlatform(ctx)
        val t = at(hour, minute)
        // Upstream's tests walk Rohan's shelf; seed it, so they still check focus, scrolling and the drawer.
        LayoutStore(ctx).saveLayout(Layout(UPSTREAM_SHELF, setOf("com.tailscale.ipn", "com.esaba.downloader")))
        model = FoyerModel(ctx, fake, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, clock = { t })
        before(model)
        model.start()
        compose.mainClock.autoAdvance = false
        compose.setContent { FoyerScreen(model, isDev = true) }
        settle(2_000) // photo fade-in (no drift in Sean's fork)
    }

    /** With autoAdvance off, state written in a key handler is only picked up by waitForIdle. */
    private fun settle(ms: Long = 1_300) {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun press(keys: List<Key>, ms: Long = 1_300) {
        keys.forEach { k ->
            compose.onRoot().performKeyInput { pressKey(k) }
            settle(120)
        }
        settle(ms)
    }

    private fun shot(name: String) = compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")

    @Suppress("DEPRECATION")
    private val photoDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Foyer")

    @Suppress("DEPRECATION")
    private val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    /** Writes a generated gradient JPEG into [dir]. */
    private fun writeGradientJpeg(dir: File, name: String, color: Int) {
        dir.mkdirs()
        val b = android.graphics.Bitmap.createBitmap(640, 360, android.graphics.Bitmap.Config.ARGB_8888)
        val dark = android.graphics.Color.rgb(
            android.graphics.Color.red(color) / 4, android.graphics.Color.green(color) / 4, android.graphics.Color.blue(color) / 4,
        )
        android.graphics.Canvas(b).drawPaint(android.graphics.Paint().apply {
            shader = android.graphics.LinearGradient(0f, 0f, 0f, 360f, dark, color, android.graphics.Shader.TileMode.CLAMP)
        })
        File(dir, name).outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
    }

    /** Writes generated photos (a soft vertical gradient each) into the folder Foyer reads. */
    private fun photos(vararg named: Pair<String, Int>) {
        for ((name, color) in named) writeGradientJpeg(photoDir, name, color)
    }

    @org.junit.After fun clearPhotos() {
        photoDir.deleteRecursively()
        downloadsDir.deleteRecursively()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        File(ctx.filesDir, "photos").deleteRecursively()
    }

    private fun tag(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true)

    @Test fun restingHome() {
        launch()
        tag("tile:com.netflix.ninja").assertIsFocused()
        tag("devTag").assertExists()
        tag("top:settings").assertExists()
        shot("home_rest")
    }

    @Test fun focusMovesAlongTheShelfAndScrolls() {
        launch()
        press(listOf(Key.DirectionRight, Key.DirectionRight))
        tag("tile:in.startv.hotstar").assertIsFocused()
        shot("home_focus_jiohotstar")
        press(listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionRight))
        tag("tile:com.spotify.tv.android").assertIsFocused()
        shot("home_focus_spotify_scrolled")
    }

    @Test fun rightPastTheLastFavouriteOpensTheDrawer() {
        launch()
        tag("drawerHint").assertExists()
        press(listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight))
        tag("tile:com.spotify.tv.android").assertIsFocused()
        shot("home_last_favourite")
        press(listOf(Key.DirectionRight))
        // The drawer opens on the first app after the favourites.
        tag("app:" + model.allApps[model.shelf.size].pkg).assertIsFocused()
        shot("allapps_from_right")
    }

    @Test fun upGoesToTheTopBarWithFireTvSettingsAndDownComesBack() {
        launch()
        press(listOf(Key.DirectionRight, Key.DirectionUp))
        tag("top:tray").assertIsFocused()
        tag("top:inputs").assertDoesNotExist()
        shot("topbar")
        press(listOf(Key.DirectionRight))
        tag("top:photo").assertIsFocused()
        press(listOf(Key.DirectionRight))
        tag("top:customize").assertIsFocused()
        press(listOf(Key.DirectionRight, Key.DirectionRight)) // clamped on rightmost Fire TV Settings button
        tag("top:settings").assertIsFocused()
        shot("topbar_firetv_settings")
        press(listOf(Key.DirectionCenter))
        assertEquals(1, fake.settingsOpened)
        press(listOf(Key.DirectionDown))
        tag("tile:com.amazon.firebat").assertIsFocused()
    }

    @Test fun editTraySheetReordersAndTogglesAppsWithOneClick() {
        launch()
        press(listOf(Key.DirectionUp, Key.DirectionCenter))
        tag("tray:order:com.netflix.ninja").assertIsFocused()
        shot("edit_tray")

        // OK starts reordering Netflix; Right moves it past Prime Video; OK drops it.
        press(listOf(Key.DirectionCenter, Key.DirectionRight, Key.DirectionCenter))
        assertEquals(
            listOf("com.amazon.firebat", "com.netflix.ninja"),
            model.shelf.take(2).map { it.pkg },
        )
        assertEquals(null, model.trayMoving)

        // Down lands in the alphabetical picker grid at column 1 ("discovery+", not yet in tray).
        press(listOf(Key.DirectionDown))
        tag("tray:pick:com.discoveryplus.tv.fire").assertIsFocused()
        assertFalse(model.shelf.any { it.pkg == "com.discoveryplus.tv.fire" })

        // Single OK press adds it to the tray; pressing OK again removes it.
        press(listOf(Key.DirectionCenter))
        assertTrue(model.shelf.any { it.pkg == "com.discoveryplus.tv.fire" })
        press(listOf(Key.DirectionCenter))
        assertFalse(model.shelf.any { it.pkg == "com.discoveryplus.tv.fire" })

        press(listOf(Key.Back))
        tag("top:tray").assertIsFocused()
    }

    @Test fun mainPhotoSheetSelectsMainPhotoAndEditsFramingLive() {
        launch(before = { photos("Dawn.jpg" to 0xFFB07A5A.toInt(), "Fjord.jpg" to 0xFF4A7AA6.toInt()) })
        press(listOf(Key.DirectionUp, Key.DirectionRight, Key.DirectionCenter))
        tag("photo:b:home").assertIsFocused()
        tag("photo:main_badge:b:home").assertExists()
        shot("photo_sheet")

        // Moving right previews Dawn live; pressing OK sets Dawn as the active main photo.
        press(listOf(Key.DirectionRight), ms = 200)
        Thread.sleep(450)
        settle(1_500)
        assertEquals("u:Dawn.jpg", model.wall?.photo?.id)
        assertEquals("b:home", model.activePhotoId)

        press(listOf(Key.DirectionCenter))
        assertEquals("u:Dawn.jpg", model.activePhotoId)
        tag("photo:main_badge:u:Dawn.jpg").assertExists()

        // Down lands on Position: Center; select Top, Zoom 1.15x, and Bright.
        press(listOf(Key.DirectionDown, Key.DirectionLeft, Key.DirectionCenter))
        assertEquals(PhotoPosition.Top, model.wallStyle.position)
        press(listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionCenter))
        assertEquals(115, model.wallStyle.zoom)
        press(listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionCenter))
        assertEquals(PhotoBrightness.Bright, model.wallStyle.brightness)
        assertEquals(WallStyle(PhotoPosition.Top, 115, PhotoBrightness.Bright), model.wall?.style)
        shot("photo_sheet_edited")

        press(listOf(Key.Back), ms = 1_500)
        tag("top:photo").assertIsFocused()
        assertEquals("u:Dawn.jpg", model.wall?.photo?.id)
    }

    @Test fun mainPhotoSheetImportsFromFireTvDownloads() {
        launch(before = { writeGradientJpeg(downloadsDir, "CouchPoppy.jpg", 0xFF8A6542.toInt()) })
        press(listOf(Key.DirectionUp, Key.DirectionRight, Key.DirectionCenter))
        tag("photo:b:home").assertIsFocused()

        // Move right onto "Add from Fire TV" and open the browser.
        press(listOf(Key.DirectionRight))
        tag("photo:browse").assertIsFocused()
        press(listOf(Key.DirectionCenter))
        tag("device_photo:CouchPoppy").assertIsFocused()
        shot("photo_browser")

        // Press OK to import and set as the main photo immediately.
        press(listOf(Key.DirectionCenter), ms = 1_500)
        assertFalse(model.browsingDevicePhotos)
        assertTrue(model.activePhotoId.startsWith("i:CouchPoppy"))
        assertEquals(model.activePhotoId, model.wall?.photo?.id)
    }

    @Test fun allAppsOpensOnTheSameAppAndClosesBack() {
        launch()
        press(listOf(Key.DirectionRight, Key.DirectionDown))
        tag("app:com.amazon.firebat").assertIsFocused()
        shot("allapps")
        press(listOf(Key.DirectionDown, Key.DirectionRight))
        shot("allapps_row2")
        tag("app:com.onemainstream.sonyliv.android").assertIsFocused()
        press(listOf(Key.DirectionUp))
        tag("app:in.startv.hotstar").assertIsFocused()
        press(listOf(Key.DirectionUp)) // Up from the top row closes the sheet, focus on that app's tile.
        tag("tile:in.startv.hotstar").assertIsFocused()
        press(listOf(Key.DirectionDown, Key.DirectionRight, Key.Back))
        tag("tile:com.amazon.firetv.youtube").assertIsFocused()
    }

    @Test fun okLaunchesAndFailureShowsANote() {
        launch()
        press(listOf(Key.DirectionCenter))
        assertEquals(listOf("com.netflix.ninja"), fake.launched)
        fake.failLaunch = true
        press(listOf(Key.DirectionRight, Key.DirectionCenter), ms = 400)
        tag("toast").assertExists()
        shot("toast")
    }

    @Test fun clockIsCentredWithSeconds() {
        launch(hour = 21, minute = 7)
        tag("clock").assertTextEquals("21:07:00")
        tag("date").assertDoesNotExist()
        shot("clock_night")
    }

    @Test fun customizeSheetControlsClockAndRotation() {
        launch()
        press(listOf(Key.DirectionUp, Key.DirectionRight, Key.DirectionRight, Key.DirectionCenter))
        tag("clock_seconds:on").assertIsFocused()
        shot("customize")

        // Turn clock seconds off and date on right from the TV.
        press(listOf(Key.DirectionRight, Key.DirectionCenter))
        assertFalse(model.clockSeconds)
        tag("clock").assertTextEquals("19:42")
        press(listOf(Key.DirectionRight, Key.DirectionCenter))
        assertTrue(model.clockDate)
        tag("date").assertExists()

        // Down to Auto-change photo and select Every 5 minutes.
        press(listOf(Key.DirectionDown))
        press(listOf(Key.DirectionLeft, Key.DirectionLeft, Key.DirectionLeft, Key.DirectionRight, Key.DirectionCenter))
        assertEquals(Rotation.FiveMinutes, model.rotation)
        shot("customize_five_minutes")

        press(listOf(Key.Back))
        tag("top:customize").assertIsFocused()
    }

    @Test fun menuMoveRearrangesTheShelf() {
        launch()
        press(listOf(Key.DirectionRight, Key.Menu))
        tag("menu:move").assertIsFocused()
        shot("menu")
        press(listOf(Key.DirectionCenter))
        assertEquals("com.amazon.firebat", model.moving)
        press(listOf(Key.DirectionRight))
        shot("moving")
        press(listOf(Key.DirectionCenter))
        assertEquals(null, model.moving)
        assertEquals(
            listOf("com.netflix.ninja", "in.startv.hotstar", "com.amazon.firebat"),
            model.shelf.take(3).map { it.pkg },
        )
        tag("tile:com.amazon.firebat").assertIsFocused()
    }

    @Test fun longPressOkOpensTheMenuAndHideWorks() {
        launch()
        compose.onRoot().performKeyInput {
            keyDown(Key.DirectionCenter); advanceEventTime(700); keyUp(Key.DirectionCenter)
        }
        settle()
        assertTrue(fake.launched.isEmpty())
        tag("menu:hide").assertExists()
        press(listOf(Key.DirectionDown, Key.DirectionDown, Key.DirectionCenter))
        tag("tile:com.netflix.ninja").assertDoesNotExist()
        assertTrue("com.netflix.ninja" in model.layout.hidden)
        tag("tile:com.amazon.firebat").assertIsFocused()
    }

    @Test fun addToHomeFromAllApps() {
        launch()
        press(listOf(Key.DirectionDown, Key.DirectionDown, Key.Menu)) // discovery+, first of row 2
        tag("menu:add").assertIsFocused()
        shot("menu_allapps")
        press(listOf(Key.DirectionCenter))
        assertEquals("com.discoveryplus.tv.fire", model.shelf.last().pkg)
    }

    @Test fun ownPhotosJoinTheBuiltInWhichStaysOnScreen() {
        launch(before = { photos("IMG_2041.jpg" to 0xFF5A3A2E.toInt(), "Pangong Tso, Ladakh.jpg" to 0xFF2E5A88.toInt()) })
        assertEquals(listOf("b:home", "u:IMG_2041.jpg", "u:Pangong Tso, Ladakh.jpg"), model.photos.map { it.id })
        assertEquals(setOf("b:home", "u:IMG_2041.jpg", "u:Pangong Tso, Ladakh.jpg"), model.photosOn)
        assertEquals("b:home", model.wall?.photo?.id) // the cat stays until Main photo or `homectl photo`
        assertEquals(null, model.photos[1].caption)
        assertEquals("Pangong Tso, Ladakh", model.photos[2].caption)
    }

    @Test fun photosPushedLaterJoinOnTheNextTickAndDeletedOnesLeave() {
        launch(before = { photos("Dawn.jpg" to 0xFFB07A5A.toInt()) })
        assertEquals(listOf("b:home", "u:Dawn.jpg"), model.photos.map { it.id })
        model.tick() // nothing changed: the scan answers from memory
        assertEquals(listOf("b:home", "u:Dawn.jpg"), model.photos.map { it.id })
        photos("Fjord.jpg" to 0xFF4A7AA6.toInt())
        model.tick()
        assertEquals(listOf("b:home", "u:Dawn.jpg", "u:Fjord.jpg"), model.photos.map { it.id })
        assertTrue("u:Fjord.jpg" in model.photosOn)
        File(photoDir, "Dawn.jpg").delete()
        model.tick()
        assertEquals(listOf("b:home", "u:Fjord.jpg"), model.photos.map { it.id })
    }

    @Test fun nightWarmth() {
        launch(hour = 21, minute = 47)
        assertTrue(model.nightOn)
        shot("home_night")
    }

    private companion object {
        val UPSTREAM_SHELF = listOf(
            "com.netflix.ninja", "com.amazon.firebat", "in.startv.hotstar",
            "com.amazon.firetv.youtube", "com.apple.atve.amazon.appletv", "com.spotify.tv.android",
        )
    }
}
