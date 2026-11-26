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
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.rohan.foyer.FoyerModel
import dev.rohan.foyer.R
import dev.rohan.foyer.data.App

private const val TRAY_COLUMNS = 6
private val OrderTileW = 116.dp
private val OrderTileH = 65.dp

private enum class TrayZone { Order, Picker, Hidden }

/**
 * Dedicated tray editor: reorder your current tray tiles with OK + Left/Right, toggle any app
 * into or out of the tray with a single OK press, and unhide hidden apps.
 */
@Composable
fun EditTraySheet(
    model: FoyerModel,
    backdrop: Backdrop?,
    shown: () -> Float,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    val shelf = model.shelf
    val picker = model.pickerApps
    val hidden = model.hiddenApps
    val onShelfPkgs = remember(shelf) { shelf.mapTo(HashSet()) { it.pkg } }

    val orderReqs = remember { HashMap<String, FocusRequester>() }
    val pickReqs = remember { HashMap<String, FocusRequester>() }
    val hiddenReqs = remember { HashMap<String, FocusRequester>() }
    fun orderReq(pkg: String) = orderReqs.getOrPut(pkg) { FocusRequester() }
    fun pickReq(pkg: String) = pickReqs.getOrPut(pkg) { FocusRequester() }
    fun hiddenReq(pkg: String) = hiddenReqs.getOrPut(pkg) { FocusRequester() }

    var zone by remember { mutableStateOf(TrayZone.Order) }
    var focusedPkg by remember { mutableStateOf<String?>(null) }
    var focusedIdx by remember { mutableIntStateOf(0) }

    // Initial focus when opened.
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        withFrameNanos { }
        when {
            shelf.isNotEmpty() -> { zone = TrayZone.Order; orderReq(shelf.first().pkg).tryFocus() }
            picker.isNotEmpty() -> { zone = TrayZone.Picker; pickReq(picker.first().pkg).tryFocus() }
            hidden.isNotEmpty() -> { zone = TrayZone.Hidden; hiddenReq(hidden.first().pkg).tryFocus() }
        }
    }

    // Keep focus valid if the focused app leaves its section (removed from tray, hidden, or unhidden).
    LaunchedEffect(shelf.map { it.pkg }, picker.map { it.pkg }, hidden.map { it.pkg }) {
        if (!active) return@LaunchedEffect
        val pkg = focusedPkg ?: return@LaunchedEffect
        when (zone) {
            TrayZone.Order -> if (shelf.none { it.pkg == pkg }) {
                withFrameNanos { }
                val target = shelf.getOrNull(focusedIdx.coerceAtMost((shelf.size - 1).coerceAtLeast(0)))
                if (target != null) orderReq(target.pkg).tryFocus()
                else if (picker.isNotEmpty()) { zone = TrayZone.Picker; pickReq(picker.first().pkg).tryFocus() }
            }
            TrayZone.Picker -> if (picker.none { it.pkg == pkg }) {
                withFrameNanos { }
                val target = picker.getOrNull(focusedIdx.coerceAtMost((picker.size - 1).coerceAtLeast(0)))
                if (target != null) pickReq(target.pkg).tryFocus()
                else if (hidden.isNotEmpty()) { zone = TrayZone.Hidden; hiddenReq(hidden.first().pkg).tryFocus() }
            }
            TrayZone.Hidden -> if (hidden.none { it.pkg == pkg }) {
                withFrameNanos { }
                val target = hidden.getOrNull(focusedIdx.coerceAtMost((hidden.size - 1).coerceAtLeast(0)))
                if (target != null) hiddenReq(target.pkg).tryFocus()
                else if (picker.isNotEmpty()) { zone = TrayZone.Picker; pickReq(picker.last().pkg).tryFocus() }
            }
        }
    }

    val movingPkg = model.trayMoving
    val curPkg = focusedPkg
    val hint = when {
        movingPkg != null -> "Left / Right to move · OK to drop"
        zone == TrayZone.Order -> "OK to reorder · Menu to remove"
        zone == TrayZone.Picker && curPkg != null && curPkg in onShelfPkgs -> "In tray · OK to remove · Menu to hide"
        zone == TrayZone.Picker -> "OK to add to tray · Menu to hide"
        else -> "Hidden · OK to unhide"
    }

    Sheet(null, backdrop, shown, modifier, maxHeight = 452.dp) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 24.dp, start = Dims.Margin, end = Dims.Margin, bottom = 20.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText("Edit tray", style = Type.SheetTitle.copy(color = Ink.Paper))
                BasicText(
                    hint,
                    style = Type.RowNote.copy(color = if (movingPkg != null) Ink.Ember else Ink.Mist),
                    modifier = Modifier.testTag("tray:hint"),
                )
            }

            Spacer(Modifier.height(14.dp))
            RowTitle("On your tray (${shelf.size})")
            if (shelf.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(OrderTileH)
                        .drawBehind {
                            drawRoundRect(
                                Ink.Paper.copy(alpha = 0.16f),
                                cornerRadius = CornerRadius(Dims.MiniRadius.toPx()),
                                style = Stroke(1.dp.toPx()),
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText("No apps in your tray yet — select any app below to add it", style = Type.RowNote)
                }
            } else {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    shelf.forEachIndexed { i, app ->
                        key(app.pkg) {
                            TrayOrderTile(
                                app = app,
                                slot = i + 1,
                                model = model,
                                enabled = active,
                                isMoving = movingPkg == app.pkg,
                                dimmed = movingPkg != null && movingPkg != app.pkg,
                                modifier = Modifier.focusRequester(orderReq(app.pkg)),
                                onFocused = { zone = TrayZone.Order; focusedPkg = app.pkg; focusedIdx = i },
                                onDpad = { d ->
                                    if (model.trayMoving == app.pkg) {
                                        when (d) {
                                            Dpad.Left -> model.moveTrayBy(app.pkg, -1)
                                            Dpad.Right -> model.moveTrayBy(app.pkg, 1)
                                            Dpad.Up, Dpad.Down -> Unit
                                        }
                                    } else {
                                        when (d) {
                                            Dpad.Left -> if (i > 0) orderReq(shelf[i - 1].pkg).tryFocus()
                                            Dpad.Right -> if (i < shelf.lastIndex) orderReq(shelf[i + 1].pkg).tryFocus()
                                            Dpad.Down -> picker.getOrNull(i.coerceAtMost(picker.lastIndex))?.let { pickReq(it.pkg).tryFocus() }
                                            Dpad.Up -> Unit
                                        }
                                    }
                                    true
                                },
                            )
                        }
                    }
                }
            }

            if (picker.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                RowTitle("All apps — OK to add or remove")
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val lastRow = (picker.size - 1) / TRAY_COLUMNS
                    picker.chunked(TRAY_COLUMNS).forEachIndexed { r, row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(Dims.MiniGapX)) {
                            row.forEachIndexed { c, app ->
                                val idx = r * TRAY_COLUMNS + c
                                key(app.pkg) {
                                    TrayPickerTile(
                                        app = app,
                                        onTray = app.pkg in onShelfPkgs,
                                        model = model,
                                        enabled = active,
                                        modifier = Modifier.focusRequester(pickReq(app.pkg)),
                                        onFocused = { zone = TrayZone.Picker; focusedPkg = app.pkg; focusedIdx = idx },
                                        onDpad = { d ->
                                            when (d) {
                                                Dpad.Left -> if (c > 0) pickReq(picker[idx - 1].pkg).tryFocus()
                                                Dpad.Right -> if (c < TRAY_COLUMNS - 1 && idx + 1 < picker.size) pickReq(picker[idx + 1].pkg).tryFocus()
                                                Dpad.Up -> when {
                                                    r > 0 -> pickReq(picker[idx - TRAY_COLUMNS].pkg).tryFocus()
                                                    shelf.isNotEmpty() -> orderReq(shelf[c.coerceAtMost(shelf.lastIndex)].pkg).tryFocus()
                                                }
                                                Dpad.Down -> when {
                                                    idx + TRAY_COLUMNS < picker.size -> pickReq(picker[idx + TRAY_COLUMNS].pkg).tryFocus()
                                                    r < lastRow -> pickReq(picker.last().pkg).tryFocus()
                                                    hidden.isNotEmpty() -> hiddenReq(hidden[c.coerceAtMost(hidden.lastIndex)].pkg).tryFocus()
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

            if (hidden.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                RowTitle("Hidden apps (${hidden.size}) — OK to unhide")
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val lastRowStart = ((picker.size - 1) / TRAY_COLUMNS) * TRAY_COLUMNS
                    hidden.forEachIndexed { i, app ->
                        key(app.pkg) {
                            HiddenApp(
                                app = app,
                                model = model,
                                enabled = active,
                                tag = "tray:hidden:${app.pkg}",
                                modifier = Modifier.focusRequester(hiddenReq(app.pkg)),
                                onFocused = { zone = TrayZone.Hidden; focusedPkg = app.pkg; focusedIdx = i },
                                onDpad = { d ->
                                    when (d) {
                                        Dpad.Left -> if (i > 0) hiddenReq(hidden[i - 1].pkg).tryFocus()
                                        Dpad.Right -> if (i < hidden.lastIndex) hiddenReq(hidden[i + 1].pkg).tryFocus()
                                        Dpad.Up -> if (picker.isNotEmpty()) {
                                            val target = (lastRowStart + i).coerceAtMost(picker.lastIndex)
                                            pickReq(picker[target].pkg).tryFocus()
                                        }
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
    }
}

@Composable
private fun TrayOrderTile(
    app: App,
    slot: Int,
    model: FoyerModel,
    enabled: Boolean,
    isMoving: Boolean,
    dimmed: Boolean,
    modifier: Modifier,
    onFocused: () -> Unit,
    onDpad: (Dpad) -> Boolean,
) {
    var focused by remember { mutableStateOf(false) }
    val f = remember { Animatable(0f) }
    LaunchedEffect(focused || isMoving) { f.animateTo(if (focused || isMoving) 1f else 0f, tween(240, easing = Motion.Lift)) }
    val clipShape = RoundedCornerShape(Dims.MiniRadius)

    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(OrderTileW)) {
        Box(
            modifier
                .size(OrderTileW, OrderTileH)
                .graphicsLayer {
                    val p = f.value
                    val s = 1f + (if (isMoving) 0.10f else 0.07f) * p
                    scaleX = s
                    scaleY = s
                    alpha = if (dimmed) 0.45f else (0.88f + 0.12f * p).coerceIn(0f, 1f)
                    shape = clipShape
                    clip = true
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }
                .focusProperties { canFocus = enabled }
                .onFocusChanged {
                    focused = it.isFocused
                    if (it.isFocused) onFocused()
                }
                .remoteKeys(
                    onClick = { model.toggleTrayMove(app.pkg) },
                    onLongClick = { model.removeFromTray(app.pkg) },
                    onMenu = { model.removeFromTray(app.pkg) },
                    onDpad = onDpad,
                )
                .testTag("tray:order:${app.pkg}")
                .focusable()
        ) {
            ArtFace(model.art[app.pkg], app.label, Dims.MiniRadius, focus = { f.value })
            Spacer(Modifier.fillMaxSize().drawBehind { drawFocusRing(f.value.coerceIn(0f, 1f), Dims.MiniRadius) })
            // Position badge (1, 2, 3...)
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .size(18.dp)
                    .drawBehind { drawCircle(if (isMoving) Ink.Ember else Ink.Paper) },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    slot.toString(),
                    style = Type.Caption.copy(color = Ink.Shadow),
                    maxLines = 1,
                )
            }
            if (isMoving) {
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 5.dp)
                        .drawBehind {
                            drawRoundRect(Ink.Shadow.copy(alpha = 0.78f), cornerRadius = CornerRadius(size.height / 2f))
                        }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(painterResource(R.drawable.ic_chevron_left), null, colorFilter = ColorFilter.tint(Ink.Ember), modifier = Modifier.size(12.dp))
                    Image(painterResource(R.drawable.ic_chevron_right), null, colorFilter = ColorFilter.tint(Ink.Ember), modifier = Modifier.size(12.dp))
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        BasicText(
            app.label,
            style = Type.Caption.copy(color = if (focused || isMoving) Ink.Paper else Ink.Mist, textAlign = TextAlign.Center),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun TrayPickerTile(
    app: App,
    onTray: Boolean,
    model: FoyerModel,
    enabled: Boolean,
    modifier: Modifier,
    onFocused: () -> Unit,
    onDpad: (Dpad) -> Boolean,
) {
    var focused by remember { mutableStateOf(false) }
    val f = remember { Animatable(0f) }
    LaunchedEffect(focused) { f.animateTo(if (focused) 1f else 0f, tween(240, easing = Motion.Lift)) }
    val onA = remember { Animatable(if (onTray) 1f else 0f) }
    LaunchedEffect(onTray) { onA.animateTo(if (onTray) 1f else 0f, tween(180)) }
    val clipShape = RoundedCornerShape(Dims.MiniRadius)

    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(Dims.MiniW)) {
        Box(
            modifier
                .size(Dims.MiniW, Dims.MiniH)
                .graphicsLayer {
                    val p = f.value
                    scaleX = 1f + 0.08f * p
                    scaleY = 1f + 0.08f * p
                    val restAlpha = 0.58f + 0.42f * onA.value
                    alpha = (restAlpha + (1f - restAlpha) * p).coerceIn(0f, 1f)
                    shape = clipShape
                    clip = true
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }
                .focusProperties { canFocus = enabled }
                .onFocusChanged {
                    focused = it.isFocused
                    if (it.isFocused) onFocused()
                }
                .remoteKeys(
                    onClick = { model.toggleTray(app.pkg) },
                    onLongClick = { model.hideApp(app.pkg) },
                    onMenu = { model.hideApp(app.pkg) },
                    onDpad = onDpad,
                )
                .testTag("tray:pick:${app.pkg}")
                .focusable()
        ) {
            ArtFace(model.art[app.pkg], app.label, Dims.MiniRadius, focus = { f.value })
            Spacer(Modifier.fillMaxSize().drawBehind { drawFocusRing(f.value.coerceIn(0f, 1f), Dims.MiniRadius) })
            // Selection indicator: solid checkmark when in tray, subtle hollow ring when not.
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(18.dp)
                    .drawBehind {
                        if (onA.value > 0.01f) {
                            drawCircle(Ink.Paper, alpha = onA.value)
                        }
                        if (onA.value < 0.99f) {
                            val sw = 1.4.dp.toPx()
                            drawCircle(Ink.Shadow.copy(alpha = 0.45f * (1f - onA.value)))
                            drawCircle(
                                color = Ink.Paper.copy(alpha = 0.55f * (1f - onA.value)),
                                radius = size.minDimension / 2f - sw / 2f,
                                style = Stroke(sw),
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (onTray) {
                    Image(
                        painterResource(R.drawable.ic_check), null,
                        colorFilter = ColorFilter.tint(Ink.Shadow),
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        BasicText(
            app.label,
            style = Type.Caption.copy(color = if (focused) Ink.Paper else if (onTray) Ink.Mist else Ink.Whisper, textAlign = TextAlign.Center),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
