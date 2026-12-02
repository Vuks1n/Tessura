package com.tessura.mobile.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tessura.mobile.engine.DownloadStatus
import com.tessura.mobile.ui.theme.Bad
import com.tessura.mobile.ui.theme.Ink
import com.tessura.mobile.ui.theme.LineStrong
import com.tessura.mobile.ui.theme.Ok
import com.tessura.mobile.ui.theme.TextSecondary
import com.tessura.mobile.ui.theme.TileBottom
import com.tessura.mobile.ui.theme.TileTop
import com.tessura.mobile.ui.theme.Warn
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

// The picture: light falls from the PC at the top; the tiles are this game's parts on the phone.
// A tile is full while its part is on the phone, shows a check once the PC has verified it, and
// turns into a green outline when the phone has let go of it.

enum class TileKind { EMPTY, PLAIN, LIVE, SENDING, OK, FREED, EXPIRED, BAD }
data class TileUi(val label: String, val fill: Float, val kind: TileKind, val corner: String = "")
enum class PcVis { OK, LOST, NONE }
enum class BeamVis { ON, OFF, BROKEN }

fun tilesOf(g: GroupUi): List<TileUi> = g.parts.map { p ->
    val label = p.number.toString().padStart(2, '0')
    val s = g.send
    val done = p.status == DownloadStatus.COMPLETED
    val frac = when {
        done -> 1f
        p.total > 0 -> (p.downloaded.toFloat() / p.total).coerceIn(0f, 1f)
        else -> 0f
    }
    val pct = "${(frac * 100).toInt()}%"
    when {
        p.status == DownloadStatus.LINK_EXPIRED -> TileUi(label, frac, TileKind.EXPIRED, pct)
        p.status == DownloadStatus.FAILED -> TileUi(label, frac, TileKind.BAD)
        p.status == DownloadStatus.DOWNLOADING -> TileUi(label, frac, TileKind.LIVE, pct)
        !done -> TileUi(label, frac, if (frac == 0f) TileKind.EMPTY else TileKind.PLAIN)
        s != null && g.stage == Stage.PART_FAILED && p.name in s.corrupt -> TileUi(label, 0f, TileKind.BAD)
        !p.onPhone -> TileUi(label, 0f, TileKind.FREED)
        g.stage == Stage.DONE || (s != null && p.name in s.verified) -> TileUi(label, 1f, TileKind.OK)
        s != null && g.stage == Stage.SENDING && s.current == p.name ->
            TileUi(label, 1f, TileKind.SENDING, "${percent(s.currentSent, s.currentTotal)}%")
        else -> TileUi(label, 1f, TileKind.PLAIN)
    }
}

private fun Modifier.dashedBorder(color: Color, radius: Dp) = drawBehind {
    val dash = 4.dp.toPx()
    drawRoundRect(
        color = color,
        cornerRadius = CornerRadius(radius.toPx()),
        style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash)))
    )
}

@Composable
fun Tile(t: TileUi, side: Dp) {
    val radius = side * 0.2f
    val shape = RoundedCornerShape(radius)
    val fill by animateFloatAsState(
        targetValue = if (t.kind == TileKind.FREED || t.kind == TileKind.BAD) 0f else t.fill,
        animationSpec = tween(500),
        label = "fill"
    )
    val scale = remember { Animatable(1f) }
    val shake = remember { Animatable(0f) }
    var prev by remember { mutableStateOf(t.kind) }
    // Animate only changes that happen while watching, not everything that is already true.
    LaunchedEffect(t.kind) {
        if (prev != t.kind) {
            if (t.kind == TileKind.OK || t.kind == TileKind.FREED) {
                scale.snapTo(1.13f)
                scale.animateTo(1f, spring(dampingRatio = 0.4f, stiffness = Spring.StiffnessMediumLow))
            }
            if (t.kind == TileKind.BAD) for (x in listOf(-5f, 5f, -3f, 3f, 0f)) shake.animateTo(x, tween(80))
            prev = t.kind
        }
    }
    val stroke = when (t.kind) {
        TileKind.BAD -> Bad
        TileKind.FREED -> Ok.copy(alpha = 0.55f)
        TileKind.EXPIRED -> Warn
        TileKind.LIVE, TileKind.SENDING -> Color.White.copy(alpha = 0.5f)
        else -> LineStrong
    }
    val bg = when (t.kind) {
        TileKind.BAD -> Bad.copy(alpha = 0.12f)
        TileKind.FREED -> Ok.copy(alpha = 0.06f)
        else -> Color.White.copy(alpha = 0.03f)
    }
    val ink = when {
        t.kind == TileKind.BAD -> Bad
        t.kind == TileKind.FREED -> Ok
        t.kind == TileKind.EXPIRED && fill < 0.45f -> Warn
        fill >= 0.45f -> Ink
        else -> TextSecondary
    }
    Box(
        Modifier
            .size(side)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                translationX = shake.value * density
            }
            .clip(shape)
            .background(bg)
            .then(if (t.kind == TileKind.EMPTY) Modifier.dashedBorder(LineStrong, radius) else Modifier.border(1.dp, stroke, shape))
    ) {
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(fill)
                .background(Brush.verticalGradient(listOf(TileTop, TileBottom)))
        )
        if (t.kind == TileKind.SENDING) ClimbingLight()
        if (side >= 44.dp) {
            Text(
                t.label, color = ink, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = 5.dp)
            )
            if (t.kind == TileKind.OK || t.kind == TileKind.FREED) {
                Icon(
                    Icons.Rounded.Check, contentDescription = null, tint = if (t.kind == TileKind.FREED) Ok else Ink.copy(alpha = 0.8f),
                    modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(15.dp)
                )
            } else if (t.corner.isNotEmpty()) {
                Text(
                    t.corner, color = ink.copy(alpha = 0.7f), fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 6.dp)
                )
            }
        }
    }
}

/** While a part is being sent, a band of light climbs its tile. */
@Composable
private fun BoxScope.ClimbingLight() {
    val phase by rememberInfiniteTransition(label = "climb")
        .animateFloat(1f, -1f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "y")
    Box(
        Modifier.matchParentSize().drawBehind {
            val y = phase * size.height
            drawRect(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color(0x8CA0AFD7), Color.Transparent), startY = y, endY = y + size.height
                )
            )
        }
    )
}

@Composable
fun Mosaic(tiles: List<TileUi>, modifier: Modifier = Modifier) {
    val shown = if (tiles.size > 24) tiles.take(23) else tiles
    val more = tiles.size - shown.size
    val count = shown.size + if (more > 0) 1 else 0
    val cols = when {
        count <= 1 -> 1
        count == 2 -> 2
        count <= 6 -> 3
        count <= 12 -> 4
        else -> 6
    }
    val side = when (cols) {
        6 -> 34.dp
        4 -> 46.dp
        else -> 60.dp
    }
    val rows = shown.chunked(cols)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        rows.forEachIndexed { i, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { Tile(it, side) }
                if (more > 0 && i == rows.lastIndex && row.size < cols) {
                    Box(Modifier.size(side).dashedBorder(LineStrong, side * 0.2f), contentAlignment = Alignment.Center) {
                        Text("+$more", color = TextSecondary, fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

/** Light falling from above. [level]: 1 normal, below 1 dimmed (PC lost), above 1 a swell (win). */
@Composable
fun Rays(level: Float, modifier: Modifier = Modifier) {
    val a by animateFloatAsState(level, tween(600), label = "rays")
    Canvas(modifier.fillMaxSize()) {
        val src = Offset(size.width / 2f, -size.height * 0.1f)
        drawRect(
            Brush.radialGradient(
                listOf(Color(0xFFE6ECFF).copy(alpha = (0.2f * a).coerceIn(0f, 0.5f)), Color.Transparent),
                center = src, radius = size.width * 0.95f
            )
        )
        val len = size.height * 1.3f
        // (angle from straight down, beam width, strength), in degrees
        for ((angle, width, alpha) in listOf(Triple(-15f, 5f, 0.045f), Triple(-4f, 7f, 0.07f), Triple(7f, 5f, 0.05f), Triple(17f, 4f, 0.035f))) {
            val a0 = Math.toRadians((angle - width / 2).toDouble())
            val a1 = Math.toRadians((angle + width / 2).toDouble())
            val path = Path().apply {
                moveTo(src.x, src.y)
                lineTo(src.x + sin(a0).toFloat() * len, src.y + cos(a0).toFloat() * len)
                lineTo(src.x + sin(a1).toFloat() * len, src.y + cos(a1).toFloat() * len)
                close()
            }
            drawPath(path, Color.White.copy(alpha = (alpha * a).coerceIn(0f, 0.2f)))
        }
    }
}

private class Spark(val angle: Float, val dist: Float, val size: Float, val green: Boolean)

/**
 * PC at the top, the link of light, the mosaic of parts. When [launchAt] changes to a recent time
 * the parts' light gathers into a rocket above the mosaic, rumbles, and flies into the PC;
 * [onImpact] fires as it lands.
 */
@Composable
fun Scene(
    tiles: List<TileUi>,
    pcName: String,
    pc: PcVis,
    beam: BeamVis,
    moving: Boolean,
    launchAt: Long,
    onImpact: () -> Unit,
    modifier: Modifier = Modifier
) {
    val rocket = remember { Animatable(0f) } // 0 = no rocket; 0..1 = build, rumble, fly
    val burst = remember { Animatable(1f) }
    val pcPop = remember { Animatable(1f) }
    var hits by remember { mutableIntStateOf(0) }
    val sparks = remember(hits) {
        List(18) { Spark(Random.nextFloat() * 6.283f, 24f + Random.nextFloat() * 46f, 3f + Random.nextFloat() * 4f, Random.nextFloat() < 0.3f) }
    }
    LaunchedEffect(launchAt) {
        if (launchAt > 0 && System.currentTimeMillis() - launchAt < 4000) {
            rocket.snapTo(0.001f)
            rocket.animateTo(1f, tween(1900, easing = LinearEasing))
            rocket.snapTo(0f)
            hits++
            onImpact()
        }
    }
    LaunchedEffect(hits) {
        if (hits > 0) {
            launch {
                pcPop.snapTo(1.16f)
                pcPop.animateTo(1f, spring(dampingRatio = 0.4f, stiffness = Spring.StiffnessMediumLow))
            }
            burst.snapTo(0f)
            burst.animateTo(1f, tween(900, easing = FastOutSlowInEasing))
        }
    }

    val gap by animateFloatAsState(if (beam == BeamVis.BROKEN) 1f else 0f, tween(600), label = "gap")
    val beamAlpha by animateFloatAsState(if (beam == BeamVis.OFF) 0.2f else 1f, tween(500), label = "beam")
    val infinite = rememberInfiniteTransition(label = "scene")
    val travel by infinite.animateFloat(0f, 1f, infiniteRepeatable(tween(1300, easing = LinearEasing)), label = "travel")
    val search by infinite.animateFloat(0f, 1f, infiniteRepeatable(tween(1600)), label = "search")

    Box(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            // PC outline, its name, and the link of light: fixed 150 dp so the overlay below can aim at them.
            Box(Modifier.fillMaxWidth().height(TOP)) {
                Canvas(Modifier.fillMaxSize()) {
                    val cx = size.width / 2f
                    val w = 92.dp.toPx()
                    val h = 58.dp.toPx()
                    val top = 4.dp.toPx()
                    val sw = 1.5.dp.toPx()
                    val s = pcPop.value
                    val body = Size(w * s, h * s)
                    val origin = Offset(cx - body.width / 2, top + (h - body.height) / 2)
                    val color = when {
                        pc == PcVis.LOST -> Warn
                        pcPop.value > 1.01f -> Color.White.copy(alpha = 0.8f)
                        else -> LineStrong
                    }
                    val dashed = if (pc == PcVis.OK) null else PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))
                    drawRoundRect(Color.White.copy(alpha = 0.03f), origin, body, CornerRadius(10.dp.toPx()))
                    drawRoundRect(color, origin, body, CornerRadius(10.dp.toPx()), style = Stroke(sw, pathEffect = dashed))
                    drawLine(color, Offset(cx - 17.dp.toPx(), top + h + 8.dp.toPx()), Offset(cx + 17.dp.toPx(), top + h + 8.dp.toPx()), sw)
                    if (pc == PcVis.LOST) {
                        // a ring pulses outward while Tessura looks for the PC
                        val grow = 1f + 0.35f * search
                        val ring = Size(w * grow, h * grow)
                        drawRoundRect(
                            Warn.copy(alpha = 0.7f * (1f - search)), Offset(cx - ring.width / 2, top + (h - ring.height) / 2), ring,
                            CornerRadius(14.dp.toPx()), style = Stroke(1.dp.toPx())
                        )
                    }
                    // the link: one soft bar of light; when the PC drops it snaps into two halves that pull apart
                    val bw = 22.dp.toPx()
                    val bTop = 100.dp.toPx()
                    val bH = 44.dp.toPx()
                    val r = CornerRadius(bw / 2)
                    if (gap < 0.02f) {
                        drawRoundRect(
                            Brush.verticalGradient(
                                listOf(Color(0xFFEBF0FF).copy(alpha = 0.2f * beamAlpha), Color(0xFFEBF0FF).copy(alpha = 0.03f * beamAlpha)),
                                startY = bTop, endY = bTop + bH
                            ),
                            Offset(cx - bw / 2, bTop), Size(bw, bH), r
                        )
                    } else {
                        val half = bH / 2 * (1f - 0.45f * gap)
                        val drift = 5.dp.toPx() * gap
                        val c = Warn.copy(alpha = 0.22f)
                        drawRoundRect(c, Offset(cx - bw / 2, bTop - drift), Size(bw, half), r)
                        drawRoundRect(c, Offset(cx - bw / 2, bTop + bH - half + drift), Size(bw, half), r)
                    }
                }
                Text(
                    pcName, color = TextSecondary, fontSize = 12.sp, maxLines = 1,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 76.dp)
                )
            }
            Mosaic(tiles)
        }

        // Overlay: parts rising up the light, the rocket, the burst where it lands.
        Canvas(Modifier.matchParentSize()) {
            val cx = size.width / 2f
            val pcY = 33.dp.toPx()
            if (moving && rocket.value == 0f) {
                for (k in 0..1) {
                    val t = (travel + k * 0.5f) % 1f
                    val y = 142.dp.toPx() - 46.dp.toPx() * t
                    val alpha = when {
                        t < 0.15f -> t / 0.15f
                        t > 0.85f -> (1f - t) / 0.15f
                        else -> 1f
                    }
                    val sz = 14.dp.toPx() * (if (t > 0.85f) 1f - (t - 0.85f) * 3f else 1f)
                    drawRoundRect(
                        Brush.verticalGradient(listOf(TileTop, TileBottom), startY = y, endY = y + sz),
                        Offset(cx - sz / 2, y), Size(sz, sz), CornerRadius(4.dp.toPx()), alpha = alpha
                    )
                }
            }
            val p = rocket.value
            if (p > 0f) {
                val startY = TOP.toPx() - 30.dp.toPx()
                when {
                    p < 0.2f -> drawRocket(Offset(cx, startY), 0.4f + 0.6f * (p / 0.2f), p / 0.2f, flame = false, p)
                    p < 0.55f -> drawRocket(Offset(cx + sin(p * 220f) * 1.2.dp.toPx(), startY), 1f, 1f, flame = true, p)
                    else -> {
                        val f = (p - 0.55f) / 0.45f
                        drawRocket(Offset(cx, startY + (pcY - startY) * f * f), 1f - 0.55f * f, 1f - f * f * f, flame = true, p)
                    }
                }
            }
            if (burst.value < 1f) {
                val v = burst.value
                for (s in sparks) {
                    val d = s.dist.dp.toPx() * v
                    val sz = s.size.dp.toPx() * (1f - 0.6f * v)
                    drawRect(
                        (if (s.green) Ok else TileTop).copy(alpha = 1f - v),
                        Offset(cx + cos(s.angle) * d - sz / 2, pcY + sin(s.angle) * d - sz / 2), Size(sz, sz)
                    )
                }
            }
        }
    }
}

private val TOP = 150.dp

/** Nose, two segments (the parts' light), fins and a flickering flame; [center] is the nose base. */
private fun DrawScope.drawRocket(center: Offset, scale: Float, alpha: Float, flame: Boolean, t: Float) {
    val u = 1.dp.toPx() * scale
    val x = center.x
    var y = center.y
    val body = TileTop.copy(alpha = alpha)
    drawPath(Path().apply { moveTo(x, y - 14 * u); lineTo(x - 9 * u, y); lineTo(x + 9 * u, y); close() }, body)
    repeat(2) {
        y += 2 * u
        drawRoundRect(
            Brush.verticalGradient(listOf(TileTop, TileBottom), startY = y, endY = y + 14 * u),
            Offset(x - 9 * u, y), Size(18 * u, 14 * u), CornerRadius(4 * u), alpha = alpha
        )
        y += 14 * u
    }
    val fin = Color(0xFFC9D0E0).copy(alpha = alpha)
    drawPath(Path().apply { moveTo(x - 9 * u, y - 12 * u); lineTo(x - 16 * u, y); lineTo(x - 9 * u, y); close() }, fin)
    drawPath(Path().apply { moveTo(x + 9 * u, y - 12 * u); lineTo(x + 16 * u, y); lineTo(x + 9 * u, y); close() }, fin)
    if (flame) {
        val len = 22 * u * (0.75f + 0.5f * (0.5f + 0.5f * sin(t * 400f)))
        drawRoundRect(
            Brush.verticalGradient(listOf(Color.White, Color(0xB3BECDFF), Color.Transparent), startY = y + 2 * u, endY = y + 2 * u + len),
            Offset(x - 5 * u, y + 2 * u), Size(10 * u, len), CornerRadius(5 * u), alpha = alpha
        )
    }
}
