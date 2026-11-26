package dev.rohan.foyer.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.rohan.foyer.FoyerModel
import dev.rohan.foyer.R
import dev.rohan.foyer.data.DeviceImage
import dev.rohan.foyer.data.Photo
import dev.rohan.foyer.data.PhotoBrightness
import dev.rohan.foyer.data.PhotoPosition
import dev.rohan.foyer.data.Rotation

private val PhotoThumbW = 120.dp
private val PhotoThumbH = 67.5.dp
private const val BROWSER_COLUMNS = 6

/**
 * Compact Main Photo editor rising from the bottom so the photo above remains clearly visible live:
 * - Pick any photo as the main wallpaper with one OK press (focus live-previews)
 * - Browse and import photos directly from the Fire TV's Downloads, Pictures & DCIM folders
 * - Adjust Position (Top / Center / Bottom), Zoom (1x / 1.15x / 1.3x / 1.5x), and Brightness live
 */
@Composable
fun PhotoSheet(
    model: FoyerModel,
    backdrop: Backdrop?,
    shown: () -> Float,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    if (model.browsingDevicePhotos) {
        DevicePhotoBrowserSheet(model, backdrop, shown, active, modifier)
    } else {
        MainPhotoEditorSheet(model, backdrop, shown, active, modifier)
    }
}

private fun photoDisplayName(p: Photo): String {
    p.caption?.let { return it }
    return if (p is Photo.Builtin) "Poppy"
    else p.id.removePrefix("u:").removePrefix("i:").substringBeforeLast('.')
}

@Composable
private fun MainPhotoEditorSheet(
    model: FoyerModel,
    backdrop: Backdrop?,
    shown: () -> Float,
    active: Boolean,
    modifier: Modifier,
) {
    val photos = model.photos
    val style = model.wallStyle
    val thumbReqs = remember { HashMap<String, FocusRequester>() }
    fun thumbReq(id: String) = thumbReqs.getOrPut(id) { FocusRequester() }
    val browseReq = remember { FocusRequester() }

    // Flat row of 10 adjustment pills: 3 Position + 4 Zoom + 3 Brightness
    val adjustReqs = remember { List(10) { FocusRequester() } }
    var lastThumbIndex by remember { mutableIntStateOf(0) }
    var lastAdjustIndex by remember { mutableIntStateOf(style.position.ordinal) }
    var focusedPhoto by remember { mutableStateOf<Photo?>(null) }
    var onBrowse by remember { mutableStateOf(false) }
    var onAdjust by remember { mutableStateOf(false) }

    LaunchedEffect(active, model.browsingDevicePhotos) {
        if (!active || model.browsingDevicePhotos) return@LaunchedEffect
        withFrameNanos { }
        val targetId = model.activePhotoId
        val target = photos.firstOrNull { it.id == targetId } ?: photos.firstOrNull()
        if (target != null) thumbReq(target.id).tryFocus() else browseReq.tryFocus()
    }

    // If an imported photo is deleted while focused, move focus cleanly to the active main photo.
    LaunchedEffect(photos.map { it.id }) {
        if (!active || model.browsingDevicePhotos) return@LaunchedEffect
        val cur = focusedPhoto ?: return@LaunchedEffect
        if (photos.none { it.id == cur.id }) {
            withFrameNanos { }
            val next = photos.firstOrNull { it.id == model.activePhotoId } ?: photos.firstOrNull()
            if (next != null) thumbReq(next.id).tryFocus() else browseReq.tryFocus()
        }
    }

    val fp = focusedPhoto
    val titleSuffix = when {
        onBrowse -> "Add from Fire TV"
        fp != null -> photoDisplayName(fp)
        else -> null
    }
    val hint = when {
        onBrowse -> "OK to browse Downloads, Pictures & DCIM"
        onAdjust -> "Adjustments preview live above"
        fp != null -> {
            val isMain = fp.id == model.activePhotoId
            val base = if (isMain) "Current main photo" else "OK to set as main photo"
            val extra = when {
                model.rotation != Rotation.Never -> " · Menu: rotation"
                fp is Photo.Own && fp.imported -> " · Menu: remove"
                else -> ""
            }
            base + extra
        }
        else -> "OK to set as main photo"
    }

    fun focusThumbAt(i: Int) {
        if (i < photos.size) thumbReq(photos[i].id).tryFocus() else browseReq.tryFocus()
    }

    Sheet(null, backdrop, shown, modifier, maxHeight = 290.dp) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 22.dp, start = Dims.Margin, end = Dims.Margin, bottom = 18.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText("Main photo", style = Type.SheetTitle.copy(color = Ink.Paper))
                    if (titleSuffix != null) {
                        BasicText("·  $titleSuffix", style = Type.RowNote.copy(color = Ink.Mist), maxLines = 1)
                    }
                }
                BasicText(hint, style = Type.RowNote.copy(color = Ink.Mist), modifier = Modifier.testTag("photo:hint"))
            }

            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                photos.forEachIndexed { i, p ->
                    key(p.id) {
                        MainPhotoThumb(
                            photo = p,
                            isMain = p.id == model.activePhotoId,
                            inRotation = model.rotation != Rotation.Never && p.id in model.photosOn,
                            model = model,
                            enabled = active,
                            modifier = Modifier.focusRequester(thumbReq(p.id)),
                            onFocused = {
                                lastThumbIndex = i
                                focusedPhoto = p
                                onBrowse = false
                                onAdjust = false
                                model.preview(p.id)
                            },
                            onDpad = { d ->
                                when (d) {
                                    Dpad.Left -> if (i > 0) focusThumbAt(i - 1)
                                    Dpad.Right -> focusThumbAt(i + 1) // goes to browse tile after last photo
                                    Dpad.Down -> adjustReqs[lastAdjustIndex.coerceIn(0, adjustReqs.lastIndex)].tryFocus()
                                    Dpad.Up -> Unit
                                }
                                true
                            },
                        )
                    }
                }
                BrowseFireTvTile(
                    enabled = active,
                    modifier = Modifier.focusRequester(browseReq),
                    onFocused = {
                        lastThumbIndex = photos.size
                        focusedPhoto = null
                        onBrowse = true
                        onAdjust = false
                    },
                    onClick = { model.openDevicePhotoBrowser() },
                    onDpad = { d ->
                        when (d) {
                            Dpad.Left -> if (photos.isNotEmpty()) focusThumbAt(photos.lastIndex)
                            Dpad.Down -> adjustReqs[lastAdjustIndex.coerceIn(0, adjustReqs.lastIndex)].tryFocus()
                            Dpad.Right, Dpad.Up -> Unit
                        }
                        true
                    },
                )
            }

            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Column {
                    RowTitle("Position")
                    Segmented(
                        options = listOf(
                            PhotoPosition.Top to "Top",
                            PhotoPosition.Center to "Center",
                            PhotoPosition.Bottom to "Bottom",
                        ),
                        selected = style.position,
                        tag = "position",
                        onSelect = model::changePhotoPosition,
                        enabled = active,
                        requesters = adjustReqs.subList(0, 3),
                        onFocused = { idx -> lastAdjustIndex = idx; onAdjust = true; onBrowse = false },
                        onDpad = { idx, d ->
                            val flat = idx
                            when (d) {
                                Dpad.Left -> if (flat > 0) adjustReqs[flat - 1].tryFocus()
                                Dpad.Right -> if (flat < adjustReqs.lastIndex) adjustReqs[flat + 1].tryFocus()
                                Dpad.Up -> focusThumbAt(lastThumbIndex.coerceAtMost(photos.size))
                                Dpad.Down -> Unit
                            }
                            true
                        },
                    )
                }
                Column {
                    RowTitle("Zoom")
                    Segmented(
                        options = listOf(100 to "1×", 115 to "1.15×", 130 to "1.3×", 150 to "1.5×"),
                        selected = style.zoom,
                        tag = "zoom",
                        onSelect = model::changePhotoZoom,
                        enabled = active,
                        requesters = adjustReqs.subList(3, 7),
                        onFocused = { idx -> lastAdjustIndex = 3 + idx; onAdjust = true; onBrowse = false },
                        onDpad = { idx, d ->
                            val flat = 3 + idx
                            when (d) {
                                Dpad.Left -> if (flat > 0) adjustReqs[flat - 1].tryFocus()
                                Dpad.Right -> if (flat < adjustReqs.lastIndex) adjustReqs[flat + 1].tryFocus()
                                Dpad.Up -> focusThumbAt(lastThumbIndex.coerceAtMost(photos.size))
                                Dpad.Down -> Unit
                            }
                            true
                        },
                    )
                }
                Column {
                    RowTitle("Brightness")
                    Segmented(
                        options = listOf(
                            PhotoBrightness.Bright to "Bright",
                            PhotoBrightness.Normal to "Normal",
                            PhotoBrightness.Dim to "Dim",
                        ),
                        selected = style.brightness,
                        tag = "brightness",
                        onSelect = model::changePhotoBrightness,
                        enabled = active,
                        requesters = adjustReqs.subList(7, 10),
                        onFocused = { idx -> lastAdjustIndex = 7 + idx; onAdjust = true; onBrowse = false },
                        onDpad = { idx, d ->
                            val flat = 7 + idx
                            when (d) {
                                Dpad.Left -> if (flat > 0) adjustReqs[flat - 1].tryFocus()
                                Dpad.Right -> if (flat < adjustReqs.lastIndex) adjustReqs[flat + 1].tryFocus()
                                Dpad.Up -> focusThumbAt(lastThumbIndex.coerceAtMost(photos.size))
                                Dpad.Down -> Unit
                            }
                            true
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MainPhotoThumb(
    photo: Photo,
    isMain: Boolean,
    inRotation: Boolean,
    model: FoyerModel,
    enabled: Boolean,
    modifier: Modifier,
    onFocused: () -> Unit,
    onDpad: (Dpad) -> Boolean,
) {
    var focused by remember { mutableStateOf(false) }
    val f = remember { Animatable(0f) }
    LaunchedEffect(focused) { f.animateTo(if (focused) 1f else 0f, tween(240, easing = Motion.Lift)) }
    val clipShape = RoundedCornerShape(8.dp)
    val img = model.thumbs[photo.id]
    val dimmed = model.rotation != Rotation.Never && !inRotation && !isMain

    Box(
        modifier
            .size(PhotoThumbW, PhotoThumbH)
            .graphicsLayer {
                val p = f.value
                scaleX = 1f + 0.08f * p
                scaleY = 1f + 0.08f * p
                shadowElevation = (2.dp + 14.dp * p.coerceIn(0f, 1f)).toPx()
                shape = clipShape
                clip = true
            }
            .focusProperties { canFocus = enabled }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .remoteKeys(
                onClick = { model.selectMainPhoto(photo.id) },
                onMenu = {
                    when {
                        model.rotation != Rotation.Never -> model.togglePhoto(photo.id)
                        photo is Photo.Own && photo.imported -> model.deleteImportedPhoto(photo)
                    }
                },
                onLongClick = {
                    when {
                        model.rotation != Rotation.Never -> model.togglePhoto(photo.id)
                        photo is Photo.Own && photo.imported -> model.deleteImportedPhoto(photo)
                    }
                },
                onDpad = onDpad,
            )
            .testTag("photo:${photo.id}")
            .focusable()
            .drawBehind {
                if (img == null) {
                    drawRect(Ink.Shadow.copy(alpha = 0.6f))
                } else {
                    drawImage(
                        img, srcOffset = IntOffset.Zero, srcSize = IntSize(img.width, img.height),
                        dstOffset = IntOffset.Zero, dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                        alpha = if (dimmed && !focused) 0.45f else 1f,
                        filterQuality = FilterQuality.Low,
                    )
                }
                drawFocusRing(f.value.coerceIn(0f, 1f), 8.dp)
            }
    ) {
        if (isMain) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(5.dp)
                    .drawBehind {
                        drawRoundRect(Ink.Paper, cornerRadius = CornerRadius(size.height / 2f))
                    }
                    .padding(horizontal = 7.dp, vertical = 2.dp)
                    .testTag("photo:main_badge:${photo.id}"),
            ) {
                BasicText("Main", style = Type.Caption.copy(color = Ink.Shadow), maxLines = 1)
            }
        }
        if (isMain || inRotation) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(18.dp)
                    .drawBehind { drawCircle(Ink.Paper) },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painterResource(R.drawable.ic_check), null,
                    colorFilter = ColorFilter.tint(Ink.Shadow),
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

@Composable
private fun BrowseFireTvTile(
    enabled: Boolean,
    modifier: Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    onDpad: (Dpad) -> Boolean,
) {
    var focused by remember { mutableStateOf(false) }
    val f = remember { Animatable(0f) }
    LaunchedEffect(focused) { f.animateTo(if (focused) 1f else 0f, tween(200, easing = Motion.Lift)) }
    val ink = if (focused) Ink.Shadow else Ink.Paper
    Box(
        modifier
            .size(width = 132.dp, height = PhotoThumbH)
            .graphicsLayer {
                val p = f.value
                scaleX = 1f + 0.06f * p
                scaleY = 1f + 0.06f * p
            }
            .focusProperties { canFocus = enabled }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .remoteKeys(onClick = onClick, onDpad = onDpad)
            .testTag("photo:browse")
            .focusable()
            .drawBehind {
                val r = CornerRadius(8.dp.toPx())
                drawRoundRect(Ink.Paper.copy(alpha = 0.08f), cornerRadius = r)
                if (f.value > 0f) drawRoundRect(Ink.Paper, cornerRadius = r, alpha = f.value)
                drawRoundRect(
                    Ink.Paper.copy(alpha = 0.28f * (1f - f.value)),
                    cornerRadius = r,
                    style = Stroke(1.dp.toPx()),
                )
            }
            .padding(horizontal = 12.dp, vertical = 9.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Image(
                painterResource(R.drawable.ic_add_photo_alternate), null,
                colorFilter = ColorFilter.tint(ink),
                modifier = Modifier.size(18.dp),
            )
            BasicText(
                "Add from Fire TV",
                style = Type.RowNote.copy(color = ink),
                maxLines = 2,
            )
        }
    }
}

@Composable
private fun DevicePhotoBrowserSheet(
    model: FoyerModel,
    backdrop: Backdrop?,
    shown: () -> Float,
    active: Boolean,
    modifier: Modifier,
) {
    val images = model.devicePhotos
    val loading = model.devicePhotosLoading
    val backReq = remember { FocusRequester() }
    val itemReqs = remember { HashMap<String, FocusRequester>() }
    fun itemReq(path: String) = itemReqs.getOrPut(path) { FocusRequester() }

    LaunchedEffect(active, loading, images.size) {
        if (!active || loading) return@LaunchedEffect
        withFrameNanos { }
        if (images.isNotEmpty()) itemReq(images.first().path).tryFocus() else backReq.tryFocus()
    }

    Sheet(null, backdrop, shown, modifier, maxHeight = 420.dp) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 22.dp, start = Dims.Margin, end = Dims.Margin, bottom = 20.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    BackPill(
                        enabled = active,
                        modifier = Modifier.focusRequester(backReq),
                        onClick = { model.closeDevicePhotoBrowser() },
                        onDpad = { d ->
                            if (d == Dpad.Down && images.isNotEmpty()) itemReq(images.first().path).tryFocus()
                            true
                        },
                    )
                    BasicText("Photos on this Fire TV", style = Type.SheetTitle.copy(color = Ink.Paper))
                }
                BasicText("OK to set as main photo", style = Type.RowNote.copy(color = Ink.Mist))
            }

            Spacer(Modifier.height(14.dp))
            when {
                loading -> BasicText("Scanning Downloads, Pictures and DCIM…", style = Type.RowNote)
                images.isEmpty() -> Column(
                    Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            drawRoundRect(
                                Ink.Paper.copy(alpha = 0.16f),
                                cornerRadius = CornerRadius(10.dp.toPx()),
                                style = Stroke(1.dp.toPx()),
                            )
                        }
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BasicText("No extra photos found on this Fire TV yet.", style = Type.Row)
                    BasicText(
                        "Save any image into Downloads, Pictures or DCIM (e.g. Downloader or Send Files to TV), or push from a computer with: homectl wall <photo>",
                        style = Type.RowNote.copy(color = Ink.Mist),
                    )
                }
                else -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val lastRow = (images.size - 1) / BROWSER_COLUMNS
                    images.chunked(BROWSER_COLUMNS).forEachIndexed { r, row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(Dims.MiniGapX)) {
                            row.forEachIndexed { c, img ->
                                val idx = r * BROWSER_COLUMNS + c
                                key(img.path) {
                                    DevicePhotoTile(
                                        image = img,
                                        model = model,
                                        enabled = active,
                                        modifier = Modifier.focusRequester(itemReq(img.path)),
                                        onDpad = { d ->
                                            when (d) {
                                                Dpad.Left -> if (c > 0) itemReq(images[idx - 1].path).tryFocus()
                                                Dpad.Right -> if (c < BROWSER_COLUMNS - 1 && idx + 1 < images.size) itemReq(images[idx + 1].path).tryFocus()
                                                Dpad.Up -> if (r > 0) itemReq(images[idx - BROWSER_COLUMNS].path).tryFocus() else backReq.tryFocus()
                                                Dpad.Down -> when {
                                                    idx + BROWSER_COLUMNS < images.size -> itemReq(images[idx + BROWSER_COLUMNS].path).tryFocus()
                                                    r < lastRow -> itemReq(images.last().path).tryFocus()
                                                }
                                            }
                                            true
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackPill(enabled: Boolean, modifier: Modifier, onClick: () -> Unit, onDpad: (Dpad) -> Boolean) {
    var focused by remember { mutableStateOf(false) }
    val f = remember { Animatable(0f) }
    LaunchedEffect(focused) { f.animateTo(if (focused) 1f else 0f, tween(160)) }
    val ink = if (focused) Ink.Shadow else Ink.Paper
    Row(
        modifier
            .height(32.dp)
            .focusProperties { canFocus = enabled }
            .onFocusChanged { focused = it.isFocused }
            .remoteKeys(onClick = onClick, onDpad = onDpad)
            .testTag("photo:browse_back")
            .focusable()
            .drawBehind {
                val r = CornerRadius(size.height / 2f)
                drawRoundRect(Ink.Paper.copy(alpha = 0.12f), cornerRadius = r)
                if (f.value > 0f) drawRoundRect(Ink.Paper, cornerRadius = r, alpha = f.value)
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Image(painterResource(R.drawable.ic_chevron_left), null, colorFilter = ColorFilter.tint(ink), modifier = Modifier.size(16.dp))
        BasicText("Back", style = Type.RowNote.copy(color = ink))
    }
}

@Composable
private fun DevicePhotoTile(
    image: DeviceImage,
    model: FoyerModel,
    enabled: Boolean,
    modifier: Modifier,
    onDpad: (Dpad) -> Boolean,
) {
    var focused by remember { mutableStateOf(false) }
    val f = remember { Animatable(0f) }
    LaunchedEffect(focused) { f.animateTo(if (focused) 1f else 0f, tween(240, easing = Motion.Lift)) }
    val clipShape = RoundedCornerShape(Dims.MiniRadius)
    val thumb = model.deviceThumbs[image.path]

    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(Dims.MiniW)) {
        Box(
            modifier
                .size(Dims.MiniW, Dims.MiniH)
                .graphicsLayer {
                    val p = f.value
                    scaleX = 1f + 0.08f * p
                    scaleY = 1f + 0.08f * p
                    shape = clipShape
                    clip = true
                }
                .focusProperties { canFocus = enabled }
                .onFocusChanged { focused = it.isFocused }
                .remoteKeys(
                    onClick = { model.importAndSelectPhoto(image) },
                    onDpad = onDpad,
                )
                .testTag("device_photo:${image.name}")
                .focusable()
                .drawBehind {
                    if (thumb == null) {
                        drawRect(Ink.Shadow.copy(alpha = 0.6f))
                    } else {
                        drawImage(
                            thumb, srcOffset = IntOffset.Zero, srcSize = IntSize(thumb.width, thumb.height),
                            dstOffset = IntOffset.Zero, dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                            filterQuality = FilterQuality.Low,
                        )
                    }
                    drawFocusRing(f.value.coerceIn(0f, 1f), Dims.MiniRadius)
                }
        )
        Spacer(Modifier.height(4.dp))
        BasicText(
            image.name,
            style = Type.Caption.copy(color = if (focused) Ink.Paper else Ink.Mist, textAlign = TextAlign.Center),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
