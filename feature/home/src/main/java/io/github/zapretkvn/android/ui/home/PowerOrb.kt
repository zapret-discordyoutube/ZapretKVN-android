package io.github.zapretkvn.android.ui.home

import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.zapretkvn.core.designsystem.Motion
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.ZapretColors
import io.github.zapretkvn.core.designsystem.ZapretIcons
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/**
 * The main button (owner 2026-12-19: «more beautiful, more interesting, iridescent, a pentagon, a rhombus…, but fast and not eating
 * much CPU»).
 *
 * Off: a calm pentagon with an iridescent rim. Connecting, reconnecting, stopping: the shape flows pentagon → rhombus → hexagon →
 * triangle and turns, its rim shimmers. Connected: it opens into an eight-petal flower filled with the iridescent colours, one glint
 * runs across it and it settles. Error: a rhombus that shakes once.
 *
 * Cost: every animated value is read in the draw phase only (no recomposition), the outline is one 120-point path, and the window's
 * frame clock stops with the app in the background. Since 0.6.128 (owner 2026-12-21) the button at rest also leans towards a point that circles round it and rocks a little,
 * forever, as a transform of its layer ([IdleMotion]): only while the window is resumed, never with system animations off or in battery saver. With
 * system animations off the button only changes shape, never loops.
 */
@Composable
internal fun PowerOrb(
    stage: HomeStage,
    action: HomeAction,
    onClick: () -> Unit,
) {
    val accent = ZapretColors.accent
    val scheme = MaterialTheme.colorScheme
    val busy = stage == HomeStage.Starting || stage == HomeStage.Reconnecting || stage == HomeStage.Stopping
    val on = stage == HomeStage.Connected
    val error = stage == HomeStage.Error
    val context = LocalContext.current
    val animationsOff = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }

    val fillStart by animateColorAsState(
        when {
            busy -> accent.connecting.copy(alpha = 0.30f)
            error -> scheme.errorContainer
            else -> scheme.surfaceContainerHighest
        },
        tween(Motion.EMPHASIS),
        label = "orbStart",
    )
    val fillEnd by animateColorAsState(
        when {
            busy -> accent.connecting.copy(alpha = 0.14f)
            error -> scheme.errorContainer
            else -> scheme.surfaceContainerHigh
        },
        tween(Motion.EMPHASIS),
        label = "orbEnd",
    )
    val iconTint by animateColorAsState(
        when {
            on -> Color.White
            busy -> accent.connecting
            error -> scheme.onErrorContainer
            else -> scheme.primary
        },
        tween(Motion.EMPHASIS),
        label = "orbIcon",
    )
    val halo by animateColorAsState(
        when {
            on -> accent.heroEnd
            busy -> accent.connecting
            error -> scheme.error
            else -> accent.heroStart
        },
        tween(Motion.EMPHASIS),
        label = "orbHalo",
    )
    // The iridescent fill fades in when connected; the iridescent rim shows while off or busy.
    val irisFill by animateFloatAsState(if (on) 1f else 0f, tween(Motion.EMPHASIS * 2), label = "orbIris")
    val rim by animateFloatAsState(if (on || error) 0f else 1f, tween(Motion.EMPHASIS), label = "orbRim")
    val iris = remember(accent) {
        listOf(accent.heroStart, IRIS_VIOLET, IRIS_PINK, IRIS_CYAN, accent.heroEnd, accent.heroStart)
    }

    val shape = remember { OrbMorph(restShape(stage)) }
    val spin = remember { Animatable(0f) }
    val hue = remember { Animatable(0f) }
    val glint = remember { Animatable(GLINT_OFF) }
    val pulse = remember { Animatable(1f) }
    val shake = remember { Animatable(0f) }
    // The calm loop at rest: a phase (degrees) that moves in steps of [IdleMotion.FRAME_MILLIS] and an amplitude (0..1) that fades the lean in and out;
    // the layer turns them into a slow circling tilt, the drawing is never redone.
    var idlePhase by remember { mutableFloatStateOf(0f) }
    val calm = remember { Animatable(0f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) foreground = true else if (event == Lifecycle.Event.ON_PAUSE) foreground = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val idleLoops = IdleMotion.loops(foreground, animationsOff, busy)
    LaunchedEffect(idleLoops) {
        if (idleLoops) {
            coroutineScope {
                launch { calm.animateTo(1f, tween(IdleMotion.FADE_IN_MS)) }
                // Frames come every vsync (90 or 120 times a second on a modern phone); the state is written only every FRAME_MILLIS, so the
                // layer is updated and the render thread works at that slower rate. The phase continues from where it stopped.
                var last = Long.MIN_VALUE
                var origin = Long.MIN_VALUE
                val from = idlePhase
                while (true) {
                    withFrameNanos { now ->
                        if (origin == Long.MIN_VALUE) origin = now
                        if (last == Long.MIN_VALUE || now - last >= IdleMotion.FRAME_MILLIS * 1_000_000L) {
                            last = now
                            idlePhase = IdleMotion.phaseAt(from, (now - origin) / 1_000_000L)
                        }
                    }
                }
            }
        } else {
            calm.animateTo(0f, tween(IdleMotion.FADE_OUT_MS))
        }
    }

    LaunchedEffect(stage) {
        if (busy && !animationsOff) {
            coroutineScope {
                launch { while (true) spin.animateTo(spin.value + 360f, tween(BUSY_TURN_MS, easing = LinearEasing)) }
                launch { while (true) hue.animateTo(hue.value + 360f, tween(BUSY_HUE_MS, easing = LinearEasing)) }
                var next = 1
                while (true) {
                    // The short hold on each shape is the tween's own start delay: one animation, no timer in the code.
                    shape.morphTo(
                        OrbShape.busyCycle[next % OrbShape.busyCycle.size],
                        tween(BUSY_MORPH_MS, delayMillis = BUSY_HOLD_MS, easing = FastOutSlowInEasing),
                    )
                    next++
                }
            }
        } else {
            val rest = restShape(stage)
            coroutineScope {
                launch { shape.morphTo(rest, spring(dampingRatio = 0.55f, stiffness = 260f)) }
                // Turn on to the nearest angle where the resting shape looks upright, then forget the full turns.
                launch {
                    val step = 360f / rest.symmetry
                    spin.animateTo(ceil(spin.value / step) * step, spring(dampingRatio = 0.7f, stiffness = 180f))
                    spin.snapTo(spin.value % 360f)
                }
                if (on && !animationsOff) {
                    launch { hue.animateTo(hue.value + 200f, tween(1_400, easing = FastOutSlowInEasing)) }
                    launch {
                        glint.snapTo(-1f)
                        glint.animateTo(1f, tween(900, delayMillis = 250, easing = FastOutSlowInEasing))
                        glint.snapTo(GLINT_OFF)
                    }
                    launch {
                        pulse.animateTo(1.08f, spring(stiffness = 500f))
                        pulse.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 260f))
                    }
                }
                if (error && !animationsOff) {
                    launch {
                        shake.animateTo(0f, keyframes {
                            durationMillis = 420
                            -10f at 60
                            9f at 140
                            -6f at 220
                            4f at 300
                        })
                    }
                }
            }
        }
    }

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val focusRing = MaterialTheme.colorScheme.onSurface
    val press by animateFloatAsState(if (pressed) 0.92f else 1f, spring(dampingRatio = 0.5f, stiffness = 700f), label = "orbPress")

    val icon: ImageVector = when (action) {
        HomeAction.AddProfile -> ZapretIcons.Add
        HomeAction.SelectApps, HomeAction.SelectDirectApps -> ZapretIcons.Apps
        else -> ZapretIcons.Power
    }
    Column(
        modifier = Modifier
            // No rectangle ripple: the shape itself answers the finger (it squeezes); a remote control sees a ring on focus.
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(Spacing.s)
            .semantics(mergeDescendants = true) { role = Role.Button },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Box(
            modifier = Modifier
                .size(184.dp)
                .then(if (busy && !animationsOff) Modifier.breathingHalo(halo) else Modifier.staticHalo(halo, if (on) 0.38f else 0.16f))
                // The place of a remote control or a keyboard (never of a finger): seen from the sofa, whatever the state and the colours of the rim are.
                .drawBehind { if (focused) drawCircle(focusRing, radius = size.minDimension / 2 - 2.dp.toPx(), style = Stroke(3.dp.toPx())) },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(150.dp)
                    .graphicsLayer {
                        val s = pulse.value * press
                        scaleX = s
                        scaleY = s
                        translationX = shake.value * density
                        // The calm loop: the button leans towards a point that circles round it (3D tilt) and rocks a little. GPU only: the
                        // layer's transform changes, its picture is not redrawn.
                        val amount = calm.value
                        if (amount > 0f) {
                            // A texture of the button is drawn once and only turned afterwards (without this the render thread replays every drawing
                            // operation of the button at each step).
                            compositingStrategy = CompositingStrategy.Offscreen
                            val phase = idlePhase * (PI / 180.0)
                            cameraDistance = 14f * density
                            rotationX = (amount * IdleMotion.TILT_DEGREES * sin(phase)).toFloat()
                            rotationY = (amount * IdleMotion.TILT_DEGREES * cos(phase)).toFloat()
                            rotationZ = (amount * IdleMotion.ROCK_DEGREES * sin(2 * phase)).toFloat()
                        }
                    }
                    .drawWithCache {
                        val path = OrbPath()
                        val irisBrush = Brush.sweepGradient(iris, Offset(size.width / 2, size.height / 2))
                        // The connected fill is a soft «mesh» of three colour fields, not the sweep: a sweep gradient has a seam where its
                        // ends meet, and the emulator drew it as a thin line across the button. Turning the scope moves the fields round.
                        val meshBase = Brush.linearGradient(
                            listOf(accent.heroStart, IRIS_VIOLET),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height),
                        )
                        val meshCyan = Brush.radialGradient(
                            listOf(IRIS_CYAN, IRIS_CYAN.copy(alpha = 0f)),
                            center = Offset(size.width * 0.22f, size.height * 0.82f),
                            radius = size.minDimension * 0.62f,
                        )
                        val meshPink = Brush.radialGradient(
                            listOf(IRIS_PINK, IRIS_PINK.copy(alpha = 0f)),
                            center = Offset(size.width * 0.90f, size.height * 0.48f),
                            radius = size.minDimension * 0.52f,
                        )
                        val meshTeal = Brush.radialGradient(
                            listOf(accent.heroEnd, accent.heroEnd.copy(alpha = 0f)),
                            center = Offset(size.width * 0.55f, size.height * 1.0f),
                            radius = size.minDimension * 0.45f,
                        )
                        val rimWidth = 3.dp.toPx()
                        val focusWidth = 5.dp.toPx()
                        val radius = size.minDimension / 2
                        onDrawBehind {
                            val h = hue.value
                            // The path is turned back by the hue so that the whole scope can turn by it: the sweep colours flow while the
                            // shape keeps its own angle.
                            path.build(shape.current(), center, radius, spin.value - h)
                            rotate(h, center) {
                                drawPath(path.path, Brush.linearGradient(listOf(fillStart, fillEnd)))
                                if (irisFill > 0f) {
                                    drawPath(path.path, meshBase, alpha = irisFill)
                                    drawPath(path.path, meshCyan, alpha = irisFill)
                                    drawPath(path.path, meshTeal, alpha = irisFill)
                                    drawPath(path.path, meshPink, alpha = irisFill * 0.9f)
                                    // A soft light from the upper left, fixed on the screen however the colours turn.
                                    drawPath(
                                        path.path,
                                        Brush.radialGradient(
                                            listOf(Color.White.copy(alpha = 0.34f), Color.Transparent),
                                            center = rotated(Offset(size.width * 0.32f, size.height * 0.26f), center, -h),
                                            radius = radius * 1.1f,
                                        ),
                                        alpha = irisFill,
                                    )
                                }
                                val g = glint.value
                                if (g > GLINT_OFF) {
                                    val across = radius * 2.6f * g
                                    drawPath(
                                        path.path,
                                        Brush.linearGradient(
                                            0f to Color.Transparent,
                                            0.5f to Color.White.copy(alpha = 0.55f),
                                            1f to Color.Transparent,
                                            start = rotated(center + Offset(across - radius * 0.5f, across - radius * 0.5f), center, -h),
                                            end = rotated(center + Offset(across + radius * 0.5f, across + radius * 0.5f), center, -h),
                                        ),
                                    )
                                }
                                if (rim > 0f || focused) {
                                    drawPath(
                                        path.path,
                                        irisBrush,
                                        alpha = if (focused) 1f else rim,
                                        style = Stroke(if (focused) focusWidth else rimWidth),
                                    )
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(52.dp))
            }
        }
        if (action != HomeAction.None) {
            Text(
                action.label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun restShape(stage: HomeStage): OrbShape = when (stage) {
    HomeStage.Connected -> OrbShape.Flower
    HomeStage.Error -> OrbShape.Diamond
    else -> OrbShape.Pentagon
}

/** How many turns map a shape onto itself: the button may stop at any of them and still look upright. */
private val OrbShape.symmetry: Int
    get() = when (this) {
        OrbShape.Pentagon -> 5
        OrbShape.Diamond -> 4
        OrbShape.Hexagon -> 6
        OrbShape.Triangle -> 3
        OrbShape.Flower -> 8
    }

/** The shape on screen: a blend of two sample arrays by an animated share. Only the share is snapshot state, so a draw reads it. */
private class OrbMorph(start: OrbShape) {
    private var from: FloatArray = start.samples
    private var to: FloatArray = start.samples
    private val progress = Animatable(1f)
    private val out = FloatArray(OrbGeometry.SAMPLES)

    /** The current outline; reading it in a draw block subscribes the draw to the morph. */
    fun current(): FloatArray {
        OrbGeometry.blend(from, to, progress.value, out)
        return out
    }

    /** Starts from exactly what is on screen, so an interrupted morph never jumps. */
    suspend fun morphTo(target: OrbShape, spec: androidx.compose.animation.core.AnimationSpec<Float>) {
        if (to === target.samples && progress.value == 1f) return
        from = current().copyOf()
        to = target.samples
        progress.snapTo(0f)
        progress.animateTo(1f, spec)
    }
}

/** One reusable path: rebuilt in place from the radii (no allocation per frame), smoothed with quadratic curves through midpoints. */
private class OrbPath {
    val path = Path()
    private val cosT = FloatArray(OrbGeometry.SAMPLES) { cos(OrbGeometry.angle(it)).toFloat() }
    private val sinT = FloatArray(OrbGeometry.SAMPLES) { sin(OrbGeometry.angle(it)).toFloat() }
    private val xs = FloatArray(OrbGeometry.SAMPLES)
    private val ys = FloatArray(OrbGeometry.SAMPLES)

    fun build(radii: FloatArray, center: Offset, radius: Float, degrees: Float) {
        val a = degrees * (PI / 180.0)
        val c = cos(a).toFloat()
        val s = sin(a).toFloat()
        val n = radii.size
        for (i in 0 until n) {
            val dx = cosT[i] * radii[i] * radius
            val dy = sinT[i] * radii[i] * radius
            xs[i] = center.x + dx * c - dy * s
            ys[i] = center.y + dx * s + dy * c
        }
        path.rewind()
        path.moveTo((xs[0] + xs[1]) / 2, (ys[0] + ys[1]) / 2)
        for (i in 1..n) {
            val j = i % n
            val k = (i + 1) % n
            path.quadraticTo(xs[j], ys[j], (xs[j] + xs[k]) / 2, (ys[j] + ys[k]) / 2)
        }
        path.close()
    }
}

private fun rotated(point: Offset, center: Offset, degrees: Float): Offset {
    val a = degrees * (PI / 180.0)
    val c = cos(a).toFloat()
    val s = sin(a).toFloat()
    val dx = point.x - center.x
    val dy = point.y - center.y
    return Offset(center.x + dx * c - dy * s, center.y + dx * s + dy * c)
}

private fun Modifier.staticHalo(color: Color, alpha: Float): Modifier = drawBehind {
    drawCircle(
        Brush.radialGradient(listOf(color.copy(alpha = alpha), Color.Transparent)),
        radius = size.minDimension / 2,
    )
}

@Composable
private fun Modifier.breathingHalo(color: Color): Modifier {
    val transition = rememberInfiniteTransition(label = "halo")
    val alpha by transition.animateFloat(
        initialValue = 0.12f,
        targetValue = 0.42f,
        animationSpec = infiniteRepeatable(tween(1_100), RepeatMode.Reverse),
        label = "haloAlpha",
    )
    return drawBehind {
        drawCircle(
            Brush.radialGradient(listOf(color.copy(alpha = alpha), Color.Transparent)),
            radius = size.minDimension / 2,
        )
    }
}

private val IRIS_VIOLET = Color(0xFF8B5CF6)
private val IRIS_PINK = Color(0xFFE879F9)
private val IRIS_CYAN = Color(0xFF22D3EE)
private const val GLINT_OFF = -2f
private const val BUSY_TURN_MS = 2_600
private const val BUSY_HUE_MS = 1_900
private const val BUSY_MORPH_MS = 650
private const val BUSY_HOLD_MS = 180
