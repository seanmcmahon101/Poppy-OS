package dev.rohan.foyer

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.rohan.foyer.data.App
import dev.rohan.foyer.data.AppRules
import dev.rohan.foyer.data.Art
import dev.rohan.foyer.data.DeviceImage
import dev.rohan.foyer.data.Images
import dev.rohan.foyer.data.Layout
import dev.rohan.foyer.data.LayoutStore
import dev.rohan.foyer.data.NightMode
import dev.rohan.foyer.data.Photo
import dev.rohan.foyer.data.PhotoBrightness
import dev.rohan.foyer.data.PhotoPosition
import dev.rohan.foyer.data.PhotoRepository
import dev.rohan.foyer.data.Platform
import dev.rohan.foyer.data.Rotation
import dev.rohan.foyer.data.WallStyle
import dev.rohan.foyer.ui.frostedCopy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar

sealed interface Overlay {
    data object None : Overlay
    data object AllApps : Overlay
    data object EditTray : Overlay
    data object Photo : Overlay
    data object Customize : Overlay
    data class Menu(val pkg: String, val fromShelf: Boolean) : Overlay
}

/** The photo on screen. [full] is null right after a trim; the frosted copy stands in until it decodes. */
class Wall(
    val photo: Photo,
    val full: ImageBitmap?,
    val frost: ImageBitmap,
    val fadeMs: Int,
    val style: WallStyle = WallStyle(),
)

/**
 * All of Foyer's state and behaviour, independent of the UI. Plain snapshot state, owned by
 * MainActivity (singleTask, never recreated). Tests drive it with a fake [Platform] and
 * [Dispatchers.Unconfined], which makes every load synchronous.
 */
@Stable
class FoyerModel(
    context: Context,
    private val platform: Platform,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val store = LayoutStore(context)
    private val photoRepo = PhotoRepository(context)

    // ---- apps -------------------------------------------------------------------------------
    /** Every launchable, non-blocklisted app (hidden ones included). */
    var installed by mutableStateOf(store.cachedApps())
        private set
    var layout by mutableStateOf(store.layout() ?: Layout(emptyList(), AppRules.defaultHidden))
        private set
    private var layoutStored = store.layout() != null

    val installedPkgs: Set<String> by derivedStateOf { installed.mapTo(HashSet()) { it.pkg } }
    val shelf: List<App> by derivedStateOf {
        val byPkg = installed.associateBy { it.pkg }
        layout.visibleShelf(byPkg.keys).mapNotNull { byPkg[it] }
    }
    val allApps: List<App> by derivedStateOf {
        AppRules.allAppsOrder(installed.filter { it.pkg !in layout.hidden }, layout.shelf)
    }
    /** Visible apps in alphabetical order, for easy scanning inside Edit Tray. */
    val pickerApps: List<App> by derivedStateOf {
        AppRules.alphabetical(installed.filter { it.pkg !in layout.hidden })
    }
    val hiddenApps: List<App> by derivedStateOf { AppRules.alphabetical(installed.filter { it.pkg in layout.hidden }) }

    val art = mutableStateMapOf<String, Art>()
    /** Packages whose art is decoding right now, so overlapping requests never decode one twice. */
    private val artLoading = HashSet<String>()
    /** A few art decodes at once: quicker than one by one, without taking every core from the UI. */
    private val artLanes = Semaphore(ART_PARALLELISM)
    private var appsJob: Job? = null
    private var rescanJob: Job? = null

    // ---- UI state ---------------------------------------------------------------------------
    var overlay by mutableStateOf<Overlay>(Overlay.None)
        private set
    /** Package currently being reordered directly on the home shelf. */
    var moving by mutableStateOf<String?>(null)
        private set
    /** Package currently being reordered inside the Edit Tray sheet. */
    var trayMoving by mutableStateOf<String?>(null)
        private set
    /** Focused shelf index (also the one focus returns to). */
    var shelfIndex by mutableIntStateOf(0)
    /** Last-focused top-bar button: 0 Edit tray, 1 Main photo, 2 Customize, 3 Fire TV Settings. */
    var topIndex by mutableIntStateOf(0)
    /** Focus zone on the home layer: true while a top-bar button has focus. */
    var inTopBar by mutableStateOf(false)
    /** Bumped whenever focus must be re-placed (overlay closed, returned to Foyer). */
    var focusEpoch by mutableIntStateOf(0)
        private set
    var toast by mutableStateOf<String?>(null)
        private set
    private var toastJob: Job? = null

    // ---- time, night, clock -----------------------------------------------------------------
    var now by mutableLongStateOf(clock())
        private set
    /** True between onStart and onStop: the seconds clock only ticks while it can be seen. */
    var visible by mutableStateOf(false)
    var night by mutableStateOf(store.night)
        private set
    var nightFrom by mutableIntStateOf(store.nightFrom)
        private set
    var nightTo by mutableIntStateOf(store.nightTo)
        private set
    var clockSeconds by mutableStateOf(store.clockSeconds)
        private set
    var clockDate by mutableStateOf(store.clockDate)
        private set
    val nightOn: Boolean
        get() = when (night) {
            NightMode.Always -> true
            NightMode.Off -> false
            NightMode.Auto -> Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY).let { h ->
                if (nightFrom > nightTo) h >= nightFrom || h < nightTo else h in nightFrom until nightTo
            }
        }

    init { AppRules.userLabels = store.labels }

    // ---- photos -----------------------------------------------------------------------------
    var photos by mutableStateOf<List<Photo>>(photoRepo.builtins)
        private set
    var photosOn by mutableStateOf(store.photosOn() ?: photoRepo.builtins.mapTo(HashSet()) { it.id })
        private set
    var rotation by mutableStateOf(store.rotation)
        private set
    var wallStyle by mutableStateOf(store.wallStyle)
        private set
    var wall by mutableStateOf<Wall?>(null)
        private set
    /** Photo thumbnails, decoded while the Photo sheet is open. */
    val thumbs = mutableStateMapOf<String, ImageBitmap>()
    /** The photo being previewed in the Photo sheet, if any. */
    var previewId by mutableStateOf<String?>(null)
        private set
    /** True while picking an image from Fire TV storage (Downloads / Pictures / DCIM). */
    var browsingDevicePhotos by mutableStateOf(false)
        private set
    var devicePhotosLoading by mutableStateOf(false)
        private set
    var devicePhotos by mutableStateOf<List<DeviceImage>>(emptyList())
        private set
    val deviceThumbs = mutableStateMapOf<String, ImageBitmap>()
    private var currentId: String = store.currentPhoto ?: photoRepo.builtins.first().id
    /** Observable id of the active main photo, so the Photo sheet's "Main" badge updates live. */
    var activePhotoId by mutableStateOf(currentId)
        private set
    private var wallJob: Job? = null
    private var previewJob: Job? = null
    private var devicePhotosJob: Job? = null
    /** The last few frosted copies; the least recently shown goes first. */
    private val frostCache = object : LinkedHashMap<String, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > FROST_CACHE
    }

    // =========================================================================================
    // Lifecycle

    /** Called once. Shows whatever is cached immediately, then refreshes. */
    fun start() {
        // Pushed/imported photos are known only after a scan; built-ins can show right away.
        if (photo(currentId) != null) showPhoto(currentId, fadeMs = FADE_PHOTO)
        loadArt(shelf + allApps)
        refreshApps()
        refreshPhotos()
    }

    /**
     * Settings changed underneath us (ControlReceiver wrote LayoutStore from adb): re-read them all.
     * Apps are rescanned so new labels apply; the photo folder is rescanned too.
     */
    fun reload() {
        val stored = store.layout()
        if (stored != null) { layout = stored; layoutStored = true }
        else { layout = Layout(emptyList(), AppRules.defaultHidden); layoutStored = false } // reset: refreshApps re-seeds
        rotation = store.rotation
        val nextStyle = store.wallStyle
        val styleChanged = nextStyle != wallStyle
        wallStyle = nextStyle
        store.currentPhoto?.let {
            currentId = it
            activePhotoId = it
        }
        night = store.night
        nightFrom = store.nightFrom
        nightTo = store.nightTo
        clockSeconds = store.clockSeconds
        clockDate = store.clockDate
        AppRules.userLabels = store.labels
        now = clock()
        shelfIndex = shelfIndex.coerceIn(0, (shelf.size - 1).coerceAtLeast(0))
        refreshApps(force = true)
        refreshPhotos(forceShow = styleChanged)
        focusEpoch++
    }

    /** `homectl photo next`: the next switched-on photo, now. */
    fun nextPhoto() {
        val next = nextOn(currentId)
        setActivePhoto(next, FADE_PHOTO)
    }

    /** `homectl photo <name>`: a photo by id, file name, or caption. False if none matches. */
    fun showPhotoNamed(q: String): Boolean {
        val p = matchPhoto(photos, q) ?: return false
        setActivePhoto(p.id, FADE_PHOTO)
        return true
    }

    /** For `homectl get`: which photos exist, which are on, which is shown. */
    fun photoState(): Triple<List<Photo>, Set<String>, String> = Triple(photos, photosOn, currentId)

    /** `homectl ui <where>`, for driving and testing from adb. */
    fun showUi(where: String): Boolean {
        when (where) {
            "home" -> closeEverything()
            "apps" -> { closeEverything(); openAllApps() }
            "tray" -> { closeEverything(); topIndex = 0; inTopBar = true; openEditTray() }
            "photo" -> { closeEverything(); topIndex = 1; inTopBar = true; openPhoto() }
            "customize" -> { closeEverything(); topIndex = 2; inTopBar = true; openCustomize() }
            "settings" -> openSettings()
            else -> return false
        }
        return true
    }

    /** Back in front (onStart): put back what a trim released, then refresh in the background. */
    fun resume() {
        now = clock()
        closeEverything()
        val w = wall
        if (w != null && w.full == null) {
            wallJob?.cancel()
            val style = wallStyle
            wallJob = scope.launch {
                val p = w.photo
                val bmp = withContext(io) { photoRepo.full(p, style) }?.asImageBitmap() ?: return@launch
                if (wall?.photo?.id == p.id) publish(Wall(p, bmp, w.frost, FADE_SHARPEN, style)) else bmp.asAndroidBitmap().recycle()
            }
        }
        restoreShelfArt()
        loadArt(allApps)
        rotateIfDue(visible = false)
        // Package changes arrive as broadcasts and adb changes call reload(), so these rescans are
        // only a backstop: they wait until the return to Foyer has had the CPU to itself.
        rescanJob?.cancel()
        rescanJob = scope.launch {
            delay(RESCAN_AFTER_RESUME_MS)
            refreshApps()
            refreshPhotos()
        }
    }

    /** onTrimMemory(UI_HIDDEN): keep only the tiny frosted copy. */
    fun releaseImages() {
        wallJob?.cancel()
        previewJob?.cancel()
        devicePhotosJob?.cancel()
        wall?.let { publish(Wall(it.photo, null, it.frost, 0, it.style)) }
        // Art and thumbnails: nothing is drawn while hidden, so free them once this frame is done.
        val oldArt = art.values.toList()
        val oldThumbs = thumbs.values.toList() + deviceThumbs.values.toList()
        art.clear()
        thumbs.clear()
        deviceThumbs.clear()
        scope.launch {
            delay(RETIRE_AFTER_MS)
            oldArt.forEach { a -> if (art.values.none { it === a }) a.recycle() }
            oldThumbs.forEach { t ->
                if (thumbs.values.none { it === t } && deviceThumbs.values.none { it === t }) {
                    runCatching { t.asAndroidBitmap().recycle() }
                }
            }
        }
    }

    /** The window just got focus: put focus back where Foyer wants it (Android may have moved it). */
    fun onWindowFocused() {
        if (overlay == Overlay.None && moving == null) focusEpoch++
    }

    /** Home pressed while Foyer is in front, or returned via Home on Fire. */
    fun onHomeIntent() = closeEverything()

    /** Called on ACTION_TIME_TICK and on resume. */
    fun tick() {
        now = clock()
        rotateIfDue(visible = true)
        // Photos pushed with `homectl wall` show up within a minute, even while Foyer stays in front.
        refreshPhotos()
    }

    // =========================================================================================
    // Apps

    fun refreshApps(force: Boolean = false) {
        scope.launch {
            val scanned = withContext(io) { runCatching { platform.scanApps() }.getOrNull() } ?: return@launch
            val sorted = AppRules.alphabetical(scanned)
            if (force || sorted != installed) {
                installed = sorted
                store.saveApps(sorted)
            }
            if (!layoutStored) {
                layout = Layout.firstRun(sorted.mapTo(HashSet()) { it.pkg })
                store.saveLayout(layout)
                layoutStored = true
            }
            shelfIndex = shelfIndex.coerceIn(0, (shelf.size - 1).coerceAtLeast(0))
            loadArt(shelf + allApps)
        }
    }

    /**
     * Decodes art for [apps] that has none yet, in order (the shelf first), a few at a time. A
     * package already decoding is skipped: the first app scan lands while start()'s load is still
     * going, and used to decode every tile a second time.
     */
    private fun loadArt(apps: List<App>) {
        for (app in apps) {
            val pkg = app.pkg
            if (pkg in art || !artLoading.add(pkg)) continue
            scope.launch {
                try {
                    val a = artLanes.withPermit { decodeArt(app) } ?: return@launch
                    if (pkg in art) a.recycle() else art[pkg] = a
                } finally {
                    artLoading -= pkg
                }
            }
        }
    }

    private suspend fun decodeArt(app: App): Art? = withContext(io) { runCatching { platform.art(app) }.getOrNull() }

    /**
     * Decodes shelf art in parallel and waits briefly, so a warm return shows complete tiles. The
     * decodes belong to [scope], not to the wait, so [ART_WAIT_MS] really bounds the main thread
     * (as children of the timeout they kept it blocked until the last one finished), and art that
     * takes longer still lands the moment it's ready.
     */
    private fun restoreShelfArt() {
        val missing = shelf.filter { it.pkg !in art && it.pkg !in artLoading }
        if (missing.isEmpty()) return
        val pending = missing.map { app ->
            artLoading += app.pkg
            app.pkg to scope.async(io) { runCatching { platform.art(app) }.getOrNull() }
        }
        runBlocking { withTimeoutOrNull(ART_WAIT_MS) { pending.forEach { it.second.join() } } }
        for ((pkg, decoding) in pending) {
            // Main.immediate: art that's already decoded is in place before this returns.
            scope.launch {
                try {
                    decoding.await()?.let { a -> if (pkg in art) a.recycle() else art[pkg] = a }
                } finally {
                    artLoading -= pkg
                }
            }
        }
    }

    /**
     * Decodes tile art again after it changed underneath: `homectl art`, an app update with a new
     * banner. [pkg] null means every app. The old art stays up until the new art is ready.
     */
    fun reloadArt(pkg: String? = null) {
        val apps = (shelf + allApps + hiddenApps).distinctBy { it.pkg }.filter { pkg == null || it.pkg == pkg }
        for (app in apps) {
            scope.launch {
                val a = artLanes.withPermit { decodeArt(app) } ?: return@launch
                val old = art.put(app.pkg, a)
                if (old != null && old !== a) retireArt(old)
            }
        }
    }

    /**
     * MainActivity's package broadcast. One app update sends several (removed, added, replaced),
     * so the app scan waits a moment and covers them all.
     */
    fun onPackageEvent(pkg: String?, removed: Boolean, updated: Boolean) {
        if (pkg != null) {
            if (removed) art.remove(pkg)?.let(::retireArt)
            else if (updated && pkg in art) reloadArt(pkg)
        }
        appsJob?.cancel()
        appsJob = scope.launch {
            delay(PACKAGE_SCAN_DEBOUNCE_MS)
            refreshApps()
        }
    }

    /** Frees art once nothing can still be drawing it (see [retire]). */
    private fun retireArt(old: Art) {
        scope.launch {
            delay(RETIRE_AFTER_MS)
            if (art.values.none { it === old }) old.recycle()
        }
    }

    /** Frees an Art's graphics memory. Only for art that isn't, or never was, on screen. */
    private fun Art.recycle() {
        when (this) {
            is Art.Picture -> runCatching { bitmap.asAndroidBitmap().recycle() }
            is Art.Generated -> icon?.let { runCatching { it.asAndroidBitmap().recycle() } }
        }
    }

    fun launch(app: App) {
        if (moving != null) return
        val i = shelf.indexOfFirst { it.pkg == app.pkg }
        if (i >= 0) shelfIndex = i
        if (!platform.launch(app.pkg)) showToast("Couldn't open ${app.label}")
    }

    // ---- rearranging & tray editor ----------------------------------------------------------

    fun openMenu(app: App, fromShelf: Boolean) {
        if (moving != null) return
        overlay = Overlay.Menu(app.pkg, fromShelf)
    }

    fun menuItems(menu: Overlay.Menu): List<MenuItem> = buildList {
        if (menu.fromShelf) add(MenuItem.Move)
        add(if (shelf.any { it.pkg == menu.pkg }) MenuItem.Remove else MenuItem.Add)
        add(MenuItem.Hide)
        add(MenuItem.EditTray)
    }

    fun menuAction(menu: Overlay.Menu, item: MenuItem) {
        when (item) {
            MenuItem.Move -> {
                overlay = Overlay.None
                moving = menu.pkg
                return
            }
            MenuItem.Add -> applyLayout(layout.addToShelf(menu.pkg))
            MenuItem.Remove -> applyLayout(layout.removeFromShelf(menu.pkg))
            MenuItem.Hide -> applyLayout(layout.hide(menu.pkg))
            MenuItem.EditTray -> {
                openEditTray()
                return
            }
        }
        overlay = if (menu.fromShelf) Overlay.None else Overlay.AllApps
        shelfIndex = shelfIndex.coerceIn(0, (shelf.size - 1).coerceAtLeast(0))
        if (menu.fromShelf) focusEpoch++
    }

    fun closeMenu() {
        val m = overlay as? Overlay.Menu ?: return
        overlay = if (m.fromShelf) Overlay.None else Overlay.AllApps
    }

    /** Move mode on the home shelf: Left/Right swaps with the neighbour. */
    fun moveBy(delta: Int) {
        val pkg = moving ?: return
        val next = layout.move(pkg, delta, installedPkgs)
        if (next != layout) applyLayout(next)
        shelfIndex = shelf.indexOfFirst { it.pkg == pkg }.coerceAtLeast(0)
    }

    fun endMove() {
        moving = null
        focusEpoch++
    }

    /** Edit Tray: toggles [pkg] on or off the home tray with one OK press. */
    fun toggleTray(pkg: String) {
        val onTray = shelf.any { it.pkg == pkg }
        val next = if (onTray) layout.removeFromShelf(pkg) else layout.addToShelf(pkg)
        if (trayMoving == pkg && onTray) trayMoving = null
        applyLayout(next)
        shelfIndex = shelfIndex.coerceIn(0, (shelf.size - 1).coerceAtLeast(0))
    }

    /** Edit Tray: starts or stops reordering [pkg] along the tray row. */
    fun toggleTrayMove(pkg: String) {
        trayMoving = if (trayMoving == pkg) null else pkg
    }

    fun endTrayMove() {
        trayMoving = null
    }

    /** Edit Tray: swaps [pkg] left (-1) or right (+1) along the tray. */
    fun moveTrayBy(pkg: String, delta: Int) {
        val next = layout.move(pkg, delta, installedPkgs)
        if (next != layout) applyLayout(next)
        shelfIndex = shelf.indexOfFirst { it.pkg == pkg }.coerceIn(0, (shelf.size - 1).coerceAtLeast(0))
    }

    /** Edit Tray: removes [pkg] from the tray (keeps it in All apps). */
    fun removeFromTray(pkg: String) {
        if (trayMoving == pkg) trayMoving = null
        applyLayout(layout.removeFromShelf(pkg))
        shelfIndex = shelfIndex.coerceIn(0, (shelf.size - 1).coerceAtLeast(0))
    }

    /** Edit Tray: hides [pkg] from All apps and the tray. */
    fun hideApp(pkg: String) {
        if (trayMoving == pkg) trayMoving = null
        applyLayout(layout.hide(pkg))
        shelfIndex = shelfIndex.coerceIn(0, (shelf.size - 1).coerceAtLeast(0))
    }

    fun unhide(app: App) {
        applyLayout(layout.unhide(app.pkg))
        loadArt(listOf(app))
    }

    private fun applyLayout(l: Layout) {
        layout = l
        layoutStored = true
        store.saveLayout(l)
    }

    // =========================================================================================
    // Overlays

    fun openAllApps() { if (moving == null) overlay = Overlay.AllApps }

    fun openEditTray() {
        if (moving != null) return
        trayMoving = null
        loadArt(shelf + pickerApps + hiddenApps)
        overlay = Overlay.EditTray
    }

    fun openPhoto() {
        if (moving != null) return
        refreshPhotos()
        loadThumbs()
        previewId = null
        browsingDevicePhotos = false
        overlay = Overlay.Photo
    }

    fun openCustomize() {
        if (moving != null) return
        loadArt(hiddenApps)
        overlay = Overlay.Customize
    }

    fun openSettings() {
        if (!platform.openSettings()) showToast("Couldn't open Fire TV Settings")
    }

    /** Back from any overlay: returns to the home layer (or steps out of an inner mode). */
    fun closeOverlay() {
        when (overlay) {
            is Overlay.Menu -> closeMenu()
            Overlay.EditTray -> {
                if (trayMoving != null) {
                    trayMoving = null
                } else {
                    overlay = Overlay.None
                    focusEpoch++
                }
            }
            Overlay.Photo -> {
                if (browsingDevicePhotos) {
                    closeDevicePhotoBrowser()
                } else {
                    commitPreview()
                    dropThumbs()
                    overlay = Overlay.None
                    focusEpoch++
                }
            }
            Overlay.Customize -> {
                overlay = Overlay.None
                focusEpoch++
            }
            Overlay.None -> Unit
            Overlay.AllApps -> {
                overlay = Overlay.None
                focusEpoch++
            }
        }
    }

    /** Closes All apps, putting focus on [pkg]'s shelf tile if it has one. */
    fun closeAllApps(pkg: String?) {
        val i = shelf.indexOfFirst { it.pkg == pkg }
        if (i >= 0) shelfIndex = i
        inTopBar = false
        overlay = Overlay.None
        focusEpoch++
    }

    private fun closeEverything() {
        if (overlay == Overlay.Photo) { commitPreview(); dropThumbs(); browsingDevicePhotos = false }
        trayMoving = null
        overlay = Overlay.None
        if (moving != null) moving = null
        inTopBar = false
        focusEpoch++
    }

    private fun showToast(text: String) {
        toastJob?.cancel()
        toast = text
        toastJob = scope.launch { delay(3000); toast = null }
    }

    // =========================================================================================
    // Photos & clock/night preferences

    private fun refreshPhotos(forceShow: Boolean = false) {
        scope.launch {
            val own = withContext(io) { runCatching { photoRepo.scanOwn() }.getOrDefault(emptyList()) }
            // Sean's fork: the built-in photo (his cat) always stays; pushed and imported photos join it.
            val all: List<Photo> = photoRepo.builtins + own
            // New own photos start switched on.
            val seen = store.photosSeen()
            val fresh = own.map { it.id }.filter { it !in seen }
            if (fresh.isNotEmpty()) {
                photosOn = photosOn + fresh
                store.savePhotosOn(photosOn)
            }
            val nowSeen = seen + all.map { it.id }
            if (nowSeen != seen) store.savePhotosSeen(nowSeen)
            val ids = all.mapTo(HashSet()) { it.id }
            val on = photosOn.filterTo(HashSet()) { it in ids }
            if (on.isEmpty()) on += all.first().id
            if (on != photosOn) { photosOn = on; store.savePhotosOn(on) }
            if (all != photos) photos = all
            if (overlay == Overlay.Photo) loadThumbs()
            if (currentId !in ids) {
                currentId = nextOn(currentId)
                activePhotoId = currentId
                store.currentPhoto = currentId
            }
            val needShow = forceShow ||
                (wall?.photo?.id != currentId && overlay != Overlay.Photo && wallJob?.isActive != true) ||
                (wall?.style != wallStyle && wallJob?.isActive != true)
            if (needShow) {
                showPhoto(currentId, if (forceShow) FADE_ADJUST else FADE_PHOTO)
            }
        }
    }

    private fun photo(id: String): Photo? = photos.firstOrNull { it.id == id }

    /** Decodes [id] (small copy first for the glass, then full) and publishes it as the wall. */
    private fun showPhoto(id: String, fadeMs: Int, onPreview: Boolean = false) {
        val p = photo(id) ?: photos.first()
        val style = wallStyle
        val job = scope.launch {
            // The full photo and the frosted copy decode side by side: on a cold start, that's the
            // wait before the first photo. A full decode that's no longer wanted is freed at once
            // (8 MB of graphics memory) instead of waiting for the garbage collector.
            val full = async(io) { photoRepo.full(p, style).let { b -> if (isActive) b else { b?.recycle(); null } } }
            val frost = frostCache[p.id] ?: withContext(io) {
                photoRepo.small(p)?.let { small -> frostedCopy(small).also { small.recycle() }.asImageBitmap() }
            }?.also { remember(p.id, it) }
            val bmp = full.await()
            if (frost == null) { bmp?.recycle(); return@launch }
            publish(Wall(p, bmp?.asImageBitmap(), frost, fadeMs, style))
        }
        if (onPreview) { previewJob?.cancel(); previewJob = job } else { wallJob?.cancel(); wallJob = job }
    }

    /**
     * Swaps in a new wall and frees the old full-size photo (8 MB of graphics memory) once nothing
     * can still be drawing it: after the longest crossfade. Hardware bitmaps are otherwise only freed
     * when the Java object is collected, and this app's tiny heap means that can take a long time.
     */
    private fun publish(next: Wall) {
        val old = wall?.full
        wall = next
        if (old != null && old !== next.full) retire(old)
    }

    private fun retire(bitmap: ImageBitmap) {
        scope.launch {
            delay(RETIRE_AFTER_MS)
            if (wall?.full !== bitmap) runCatching { bitmap.asAndroidBitmap().recycle() }
        }
    }

    private fun remember(id: String, frost: ImageBitmap) {
        frostCache[id] = frost
    }

    private fun nextOn(fromId: String): String {
        val order = photos.map { it.id }
        val on = order.filter { it in photosOn }
        if (on.isEmpty()) return order.first()
        val i = order.indexOf(fromId)
        for (k in 1..order.size) {
            val c = order[(i + k).mod(order.size)]
            if (c in photosOn) return c
        }
        return on.first()
    }

    private fun rotateIfDue(visible: Boolean) {
        val r = rotation
        if (r == Rotation.Never || overlay == Overlay.Photo) return
        val since = store.photoSince
        val t = clock()
        if (since == 0L) { store.photoSince = t; return }
        if (t - since < r.millis) return
        val next = nextOn(currentId)
        store.photoSince = t
        if (next == currentId) return
        currentId = next
        activePhotoId = next
        store.currentPhoto = next
        showPhoto(next, if (visible) FADE_PHOTO else 0)
    }

    private fun loadThumbs() {
        val missing = photos.filter { it.id !in thumbs }
        if (missing.isEmpty()) return
        scope.launch {
            for (p in missing) {
                val b = withContext(io) { photoRepo.small(p) } ?: continue
                thumbs[p.id] = Images.toDisplay(b).asImageBitmap()
            }
        }
    }

    private fun dropThumbs() {
        devicePhotosJob?.cancel()
        val old = thumbs.values.toList() + deviceThumbs.values.toList()
        thumbs.clear()
        deviceThumbs.clear()
        scope.launch { delay(RETIRE_AFTER_MS); old.forEach { runCatching { it.asAndroidBitmap().recycle() } } }
    }

    /** Main Photo sheet: focus landed on a thumbnail. Previews it live after a short debounce. */
    fun preview(id: String) {
        if (previewId == id || (previewId == null && id == wall?.photo?.id)) { previewId = id; previewJob?.cancel(); return }
        previewId = id
        previewJob?.cancel()
        previewJob = scope.launch {
            delay(PREVIEW_DEBOUNCE_MS)
            showPhoto(id, FADE_PREVIEW, onPreview = true)
        }
    }

    /** Main Photo sheet: pressing OK immediately makes [id] the main wallpaper. */
    fun selectMainPhoto(id: String) {
        if (photo(id) == null) return
        if (id !in photosOn) {
            photosOn = photosOn + id
            store.savePhotosOn(photosOn)
        }
        previewJob?.cancel()
        previewId = id
        setActivePhoto(id, FADE_PREVIEW)
    }

    private fun setActivePhoto(id: String, fadeMs: Int) {
        currentId = id
        activePhotoId = id
        store.currentPhoto = id
        store.photoSince = clock()
        if (wall?.photo?.id != id || wall?.style != wallStyle) {
            showPhoto(id, fadeMs)
        }
    }

    /** Toggles whether [id] is included when photo rotation is enabled. Never leaves zero photos on. */
    fun togglePhoto(id: String) {
        val on = photosOn
        photosOn = if (id in on) { if (on.size == 1) return; on - id } else on + id
        store.savePhotosOn(photosOn)
    }

    fun changePhotoPosition(pos: PhotoPosition) {
        if (wallStyle.position == pos) return
        wallStyle = wallStyle.copy(position = pos)
        store.photoPosition = pos
        showPhoto(previewId ?: currentId, FADE_ADJUST)
    }

    fun changePhotoZoom(zoom: Int) {
        if (zoom !in WallStyle.ZOOM_OPTIONS || wallStyle.zoom == zoom) return
        wallStyle = wallStyle.copy(zoom = zoom)
        store.photoZoom = zoom
        showPhoto(previewId ?: currentId, FADE_ADJUST)
    }

    fun changePhotoBrightness(brightness: PhotoBrightness) {
        if (wallStyle.brightness == brightness) return
        wallStyle = wallStyle.copy(brightness = brightness)
        store.photoBrightness = brightness
        showPhoto(previewId ?: currentId, FADE_ADJUST)
    }

    fun openDevicePhotoBrowser() {
        browsingDevicePhotos = true
        devicePhotosLoading = true
        devicePhotosJob?.cancel()
        devicePhotosJob = scope.launch {
            val found = withContext(io) { runCatching { photoRepo.scanDeviceImages() }.getOrDefault(emptyList()) }
            devicePhotos = found
            devicePhotosLoading = false
            for (img in found) {
                if (img.path in deviceThumbs) continue
                val b = withContext(io) { photoRepo.deviceThumb(img.path) } ?: continue
                deviceThumbs[img.path] = b.asImageBitmap()
            }
        }
    }

    fun closeDevicePhotoBrowser() {
        devicePhotosJob?.cancel()
        browsingDevicePhotos = false
    }

    fun importAndSelectPhoto(img: DeviceImage) {
        scope.launch {
            val imported = withContext(io) { photoRepo.importPhoto(img.path) }
            if (imported == null) {
                showToast("Couldn't read ${img.name}")
                return@launch
            }
            val own = withContext(io) { runCatching { photoRepo.scanOwn() }.getOrDefault(emptyList()) }
            val all = photoRepo.builtins + own
            photos = all
            photosOn = photosOn + imported.id
            store.savePhotosOn(photosOn)
            store.savePhotosSeen(store.photosSeen() + imported.id)
            browsingDevicePhotos = false
            loadThumbs()
            selectMainPhoto(imported.id)
            showToast("Main photo updated")
        }
    }

    fun deleteImportedPhoto(photo: Photo.Own) {
        if (!photo.imported) return
        scope.launch {
            val deleted = withContext(io) { photoRepo.deleteImported(photo) }
            if (!deleted) return@launch
            val own = withContext(io) { runCatching { photoRepo.scanOwn() }.getOrDefault(emptyList()) }
            val all = photoRepo.builtins + own
            photos = all
            val ids = all.mapTo(HashSet()) { it.id }
            val on = photosOn.filterTo(HashSet()) { it in ids }.ifEmpty { hashSetOf(all.first().id) }
            photosOn = on
            store.savePhotosOn(on)
            thumbs.remove(photo.id)?.let { old ->
                scope.launch { delay(RETIRE_AFTER_MS); runCatching { old.asAndroidBitmap().recycle() } }
            }
            if (currentId == photo.id || currentId !in ids) {
                setActivePhoto(nextOn(photo.id), FADE_PREVIEW)
            } else if (previewId == photo.id) {
                previewId = currentId
                showPhoto(currentId, FADE_PREVIEW)
            }
            showToast("Photo removed")
        }
    }

    fun changeRotation(r: Rotation) { rotation = r; store.rotation = r }
    fun changeNight(n: NightMode) { night = n; store.night = n }
    fun changeClockSeconds(on: Boolean) { clockSeconds = on; store.clockSeconds = on }
    fun changeClockDate(on: Boolean) { clockDate = on; store.clockDate = on }

    /** Leaving the Photo sheet: keep the active main photo (reverts any un-clicked hover preview). */
    private fun commitPreview() {
        val shown = wall?.photo?.id ?: currentId
        val target = when {
            currentId in photosOn -> currentId
            else -> nextOn(currentId)
        }
        previewId = null
        previewJob?.cancel()
        if (target != currentId) {
            currentId = target
            activePhotoId = target
            store.currentPhoto = target
            store.photoSince = clock()
        }
        if (target != shown || wall?.style != wallStyle) showPhoto(target, FADE_PREVIEW)
    }

    enum class MenuItem(val text: String) {
        Move("Move"),
        Add("Add to Home"),
        Remove("Remove from Home"),
        Hide("Hide"),
        EditTray("Edit tray"),
    }

    companion object {
        /** The model on screen, if MainActivity exists. Main thread only; ControlReceiver pokes it. */
        var live: FoyerModel? = null

        fun matchPhoto(photos: List<Photo>, q: String): Photo? = photos.firstOrNull {
            val bare = it.id.removePrefix("u:").removePrefix("i:")
            it.id.equals(q, true) ||
                bare.equals(q, true) ||
                bare.substringBeforeLast('.').equals(q, true) ||
                it.caption.equals(q, true) ||
                (it is Photo.Builtin && (q.equals("poppy", true) || q.equals("default", true) || q.equals("home", true)))
        }

        const val FADE_PHOTO = 1800
        const val FADE_PREVIEW = 700
        const val FADE_ADJUST = 220
        const val FADE_SHARPEN = 320
        const val PREVIEW_DEBOUNCE_MS = 180L
        const val ART_WAIT_MS = 150L
        const val ART_PARALLELISM = 2
        const val FROST_CACHE = 8
        /** After a return to Foyer, the backstop app and photo rescans wait this long. */
        const val RESCAN_AFTER_RESUME_MS = 1_500L
        const val PACKAGE_SCAN_DEBOUNCE_MS = 400L
        /** Longer than any crossfade (1.8 s), so a retired bitmap is never drawn again. */
        const val RETIRE_AFTER_MS = 2_600L
    }
}
