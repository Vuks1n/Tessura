package com.tessura.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tessura.mobile.ui.theme.EaseDrawer
import com.tessura.mobile.ui.theme.EaseOut
import com.tessura.mobile.ui.theme.Ice
import com.tessura.mobile.ui.theme.Line
import com.tessura.mobile.ui.theme.Ok
import com.tessura.mobile.ui.theme.Paper
import com.tessura.mobile.ui.theme.PaperInk
import com.tessura.mobile.ui.theme.SheetBg
import com.tessura.mobile.ui.theme.TextMuted
import com.tessura.mobile.ui.theme.TextPrimary
import com.tessura.mobile.ui.theme.TextSecondary
import com.tessura.mobile.ui.theme.Type
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// Glass. Used for the few things you press to make something happen.
// Bottom to top: a tinted pane, a sheen across two corners, a thin edge, a lip of light on top,
// and one light that sits on the rim and runs once around it when pressed. No blur, no halo.
// ---------------------------------------------------------------------------

/** Where the rim light rests, in degrees clockwise from the top. */
private const val REST = 300f

fun Modifier.glass(radius: Dp, primary: Boolean = false, angle: () -> Float = { REST }): Modifier = drawWithCache {
    val corner = CornerRadius(radius.toPx())
    val stroke = 1.dp.toPx()
    val pane = Brush.verticalGradient(
        if (primary) listOf(Color(0x75789FFF), Color(0x474876F0)) else listOf(Color(0x26A9CBFF), Color(0x0DA9CBFF))
    )
    val sheen = Brush.linearGradient(
        0f to Color.White.copy(alpha = if (primary) 0.22f else 0.16f),
        0.24f to Color.Transparent,
        0.76f to Color.Transparent,
        1f to Color.White.copy(alpha = 0.09f),
        start = Offset.Zero,
        end = Offset(size.width, size.height)
    )
    val edge = Color(0xFFBED7FF).copy(alpha = if (primary) 0.3f else 0.14f)
    val lip = Brush.verticalGradient(0f to Color.White.copy(alpha = if (primary) 0.42f else 0.3f), 0.5f to Color.Transparent)
    // Two lights opposite each other on the rim: a bright one and a dimmer blue one.
    val shader = android.graphics.SweepGradient(
        size.width / 2f, size.height / 2f,
        intArrayOf(
            Color.Transparent.toArgb(), Color.White.toArgb(), Color.Transparent.toArgb(),
            Color.Transparent.toArgb(), Color(0x99BED7FF).toArgb(), Color.Transparent.toArgb(), Color.Transparent.toArgb()
        ),
        floatArrayOf(0f, 22f / 360f, 50f / 360f, 180f / 360f, 202f / 360f, 230f / 360f, 1f)
    )
    val turn = android.graphics.Matrix()
    val light = ShaderBrush(shader)
    val inset = Offset(stroke / 2f, stroke / 2f)
    val rim = Size(size.width - stroke, size.height - stroke)
    onDrawBehind {
        drawRoundRect(pane, cornerRadius = corner)
        drawRoundRect(sheen, cornerRadius = corner)
        drawRoundRect(edge, topLeft = inset, size = rim, cornerRadius = corner, style = Stroke(stroke))
        drawRoundRect(lip, topLeft = inset, size = rim, cornerRadius = corner, style = Stroke(stroke))
        // A sweep gradient starts at 3 o'clock; ours is measured from the top.
        turn.setRotate(angle() - 90f, size.width / 2f, size.height / 2f)
        shader.setLocalMatrix(turn)
        drawRoundRect(light, topLeft = inset, size = rim, cornerRadius = corner, style = Stroke(stroke))
    }
}

@Composable
fun GlassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
    radius: Dp = 14.dp,
    height: Dp = 40.dp,
    padding: Dp = 14.dp,
    label: String? = null,
    content: @Composable RowScope.() -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(130, easing = EaseOut), label = "press")
    val angle = remember { Animatable(REST) }
    val scope = rememberCoroutineScope()
    Row(
        modifier = modifier
            .height(height)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.45f
            }
            .glass(radius, primary) { angle.value }
            .clip(RoundedCornerShape(radius))
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button) {
                // the light runs once around the edge and parks where it started
                scope.launch {
                    angle.snapTo(REST)
                    angle.animateTo(REST + 360f, tween(760, easing = EaseOut))
                }
                onClick()
            }
            .semantics { if (label != null) contentDescription = label }
            .padding(horizontal = padding),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CompositionLocalProvider(LocalContentColor provides if (primary) Color.White else TextPrimary) {
            ProvideTextStyle(Type.button.copy(color = LocalContentColor.current)) { content() }
        }
    }
}

/** A square glass button holding one icon. */
@Composable
fun GlassIcon(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 40.dp, primary: Boolean = false) {
    GlassButton(onClick, modifier.width(size), primary = primary, radius = if (size > 48.dp) 18.dp else 12.dp, height = size, padding = 0.dp, label = label) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(if (size > 48.dp) 24.dp else 20.dp))
    }
}

/** A plain icon button: for looking around (search, back, close), not for acting. */
@Composable
fun IconBtn(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, on: Boolean = false, tint: Color = TextSecondary) {
    Box(
        modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (on) Paper else Color.Transparent)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = label, tint = if (on) PaperInk else tint, modifier = Modifier.size(20.dp))
    }
}

/** A word you can press: Edit, Undo, Paste. */
@Composable
fun TextBtn(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color = Ice) {
    Box(
        modifier
            .defaultMinSize(minHeight = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, style = Type.button.copy(color = color))
    }
}

@Composable
fun Toggle(checked: Boolean, onChange: (Boolean) -> Unit, label: String, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val knob by animateFloatAsState(if (checked) 1f else 0f, tween(280, easing = EaseOut), label = "knob")
    Box(
        modifier
            .size(width = 52.dp, height = 32.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
            .clip(CircleShape)
            .background(if (checked) Ice else Color(0x1AFFFFFF))
            .toggleable(
                value = checked, interactionSource = remember { MutableInteractionSource() }, indication = null,
                enabled = enabled, role = Role.Switch, onValueChange = onChange
            )
            .semantics { contentDescription = label }
    ) {
        Box(
            Modifier
                .padding(6.dp)
                .graphicsLayer { translationX = knob * 20.dp.toPx() }
                .size(20.dp)
                .clip(CircleShape)
                .background(if (checked) PaperInk else TextSecondary)
        )
    }
}

/** A few choices in one bordered strip; the chosen one is lit. */
@Composable
fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.border(1.dp, Line, RoundedCornerShape(11.dp)).padding(3.dp)) {
        options.forEachIndexed { i, text ->
            Box(
                Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (i == selected) Color(0x1FFFFFFF) else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(i) }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(text, style = Type.button.copy(color = if (i == selected) TextPrimary else TextSecondary), maxLines = 1)
            }
        }
    }
}

@Composable
fun Stepper(value: Int, range: IntRange, onChange: (Int) -> Unit, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassButton({ onChange((value - 1).coerceIn(range)) }, Modifier.width(40.dp), padding = 0.dp, radius = 12.dp, enabled = value > range.first, label = "Less: $label") {
            Text("−", style = Type.name)
        }
        Text(value.toString(), style = Type.name.copy(fontFeatureSettings = "tnum"))
        GlassButton({ onChange((value + 1).coerceIn(range)) }, Modifier.width(40.dp), padding = 0.dp, radius = 12.dp, enabled = value < range.last, label = "More: $label") {
            Text("+", style = Type.name)
        }
    }
}

/** One line of a settings-style list: what it is on the left, the control on the right. */
@Composable
fun SettingRow(title: String, hint: String = "", first: Boolean = false, onClick: (() -> Unit)? = null, control: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind { if (!first) drawLine(Line, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx()) }
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = 60.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.label)
            if (hint.isNotEmpty()) Text(hint, style = Type.meta)
        }
        control()
    }
}

@Composable
fun GroupTitle(text: String) {
    Text(text, style = Type.group, modifier = Modifier.padding(top = 22.dp, bottom = 2.dp))
}

/** A one-line text box with a faint outline. */
@Composable
fun Field(
    value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier,
    singleLine: Boolean = true, minHeight: Dp = 44.dp, style: TextStyle = Type.label, password: Boolean = false
) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = singleLine,
        textStyle = style,
        cursorBrush = SolidColor(Ice),
        keyboardOptions = if (password) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .border(1.dp, Line, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        decorationBox = { inner ->
            Box(contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart) {
                if (value.isEmpty()) Text(placeholder, style = style.copy(color = TextMuted), maxLines = 2, overflow = TextOverflow.Ellipsis)
                inner()
            }
        }
    )
}

// ---------------------------------------------------------------------------
// Progress
// ---------------------------------------------------------------------------

/**
 * The line under a row. A plain hairline normally; a growing bar while a single file moves
 * ([fraction]); a travelling piece while something is happening that has no percentage ([busy]).
 */
@Composable
fun Underline(fraction: Float?, busy: Boolean, modifier: Modifier = Modifier, color: Color = Paper) {
    val shown by animateFloatAsState(fraction ?: 0f, tween(700, easing = LinearEasing), label = "progress")
    val sweep = if (busy) {
        rememberInfiniteTransition(label = "busy").animateFloat(
            0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart), label = "sweep"
        )
    } else {
        null
    }
    Canvas(modifier.fillMaxWidth().height(2.dp)) {
        val hair = 1.dp.toPx()
        drawRect(Line, topLeft = Offset(0f, size.height - hair), size = Size(size.width, hair))
        if (sweep != null) {
            val piece = size.width * 0.4f
            val x = -piece + (size.width + piece) * sweep.value
            val from = x.coerceAtLeast(0f)
            val to = (x + piece).coerceAtMost(size.width)
            if (to > from) drawRect(color, topLeft = Offset(from, 0f), size = Size(to - from, size.height))
        } else if (fraction != null) {
            drawRect(color, size = Size(size.width * shown, size.height))
        }
    }
}

/** How full one part's tile is, and in which colour. A null colour is an empty outline. */
data class Tile(val fill: Float, val color: Color?)

/** One small square per part of a game, the same picture the PC app draws. */
@Composable
fun Tiles(tiles: List<Tile>, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        tiles.take(24).forEach { tile ->
            val fill by animateFloatAsState(tile.fill, tween(700, easing = LinearEasing), label = "tile")
            Canvas(Modifier.size(16.dp).clip(RoundedCornerShape(4.dp))) {
                if (tile.color == null || fill < 1f) {
                    drawRoundRect(Color(0x33FFFFFF), cornerRadius = CornerRadius(4.dp.toPx()), style = Stroke(1.dp.toPx()))
                }
                if (tile.color != null && fill > 0f) {
                    val h = size.height * fill
                    drawRect(tile.color, topLeft = Offset(0f, size.height - h), size = Size(size.width, h))
                }
            }
        }
        if (tiles.size > 24) Text("+${tiles.size - 24}", style = Type.meta)
    }
}

val TileOnPhone = Paper
val TileOnPc = Ok

// ---------------------------------------------------------------------------
// Sheet
// ---------------------------------------------------------------------------

/** A panel that comes up from the bottom. Tap outside it, or go back, to close. */
@Composable
fun Sheet(visible: Boolean, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(enabled = visible, onBack = onDismiss)
    AnimatedVisibility(visible, enter = fadeIn(tween(200)), exit = fadeOut(tween(150))) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x9E02040A))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
        )
    }
    AnimatedVisibility(
        visible,
        enter = slideInVertically(tween(300, easing = EaseDrawer)) { it },
        exit = slideOutVertically(tween(200, easing = EaseOut)) { it }
    ) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * 0.92f)
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(SheetBg)
                    // taps on the panel itself must not fall through to the scrim
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {})
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 20.dp)
            ) {
                Box(Modifier.align(Alignment.CenterHorizontally).size(width = 32.dp, height = 4.dp).clip(CircleShape).background(Color(0x3DFFFFFF)))
                Spacer(Modifier.height(14.dp))
                content()
            }
        }
    }
}
