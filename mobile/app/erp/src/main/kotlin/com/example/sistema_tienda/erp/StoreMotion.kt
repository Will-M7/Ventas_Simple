package com.example.sistema_tienda.erp

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import kotlin.math.roundToLong

internal object StoreMotion {
    val Ease = CubicBezierEasing(.22f, 1f, .36f, 1f)
    const val Micro = 160
    const val Panel = 300
    const val Data = 400
    fun stagger(index: Int) = index.coerceIn(0, 5) * 40
}

internal val LocalReducedMotion = staticCompositionLocalOf { false }

@Composable
private fun reduced(): Boolean {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    return LocalReducedMotion.current || scale?.scaleFactor == 0f
}

@Composable
private fun motion(duration: Int): FiniteAnimationSpec<Float> =
    if (reduced()) snap() else tween(duration, easing = StoreMotion.Ease)

// Only the new view is composed. Outgoing screens never keep scanners or requests alive.
@Composable
internal fun Modifier.enter(index: Int = 0, screen: Boolean = false, modal: Boolean = false, key: Any? = Unit): Modifier {
    val still = reduced()
    var finished by remember(key) { mutableStateOf(still) }
    if (still || finished) return this
    val progress = remember(key) { Animatable(0f) }
    LaunchedEffect(progress) {
        progress.animateTo(1f, tween(
            if (screen || modal) StoreMotion.Panel else StoreMotion.Data,
            StoreMotion.stagger(index), StoreMotion.Ease,
        ))
        finished = true
    }
    return graphicsLayer {
        alpha = progress.value
        if (modal) {
            scaleX = .98f + progress.value * .02f
            scaleY = scaleX
        } else translationY = (1f - progress.value) * 12.dp.toPx()
    }
}

@Composable
internal fun LoadingRows(compact: Boolean = false) {
    val still = reduced()
    val sweep = if (still) null else rememberInfiniteTransition().animateFloat(
        -1f, 1f, infiniteRepeatable(tween(1650, easing = LinearEasing)),
    )
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().semantics { contentDescription = "Cargando datos" },
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        repeat(if (compact) 1 else 2) {
            Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(colors.surface)) {
                Column(Modifier.padding(if (compact) 8.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.fillMaxWidth(.48f).height(12.dp).background(colors.outlineVariant, MaterialTheme.shapes.small))
                    if (!compact) Box(Modifier.fillMaxWidth(.78f).height(10.dp).background(colors.outlineVariant, MaterialTheme.shapes.small))
                }
                if (sweep != null) Box(Modifier.matchParentSize().graphicsLayer {
                    translationX = size.width * sweep.value
                }.background(Brush.horizontalGradient(listOf(Color.Transparent, colors.surface.copy(alpha = .58f), Color.Transparent))))
            }
        }
    }
}

// Interpolation is display-only. Never convert the target amount itself to Float.
internal fun displayStep(from: Long, to: Long, progress: Float): Long = when {
    progress <= 0f -> from
    progress >= 1f -> to
    else -> (from.toDouble() * (1.0 - progress) + to.toDouble() * progress).roundToLong()
        .coerceIn(minOf(from, to), maxOf(from, to))
}

@Composable
internal fun StoreNumber(
    value: Long,
    prefix: String = "",
    money: Boolean = true,
    style: TextStyle = LocalTextStyle.current,
    countIn: Boolean = false,
) {
    fun render(amount: Long) = prefix + if (money) "S/ ${formatCents(amount)}" else amount.toString()
    val still = reduced()
    var shown by remember { mutableLongStateOf(if (countIn && !still) 0L else value) }
    LaunchedEffect(value, still) {
        val from = shown
        if (!still && from != value) {
            animate(0f, 1f, animationSpec = tween(StoreMotion.Data, easing = StoreMotion.Ease)) { t, _ ->
                shown = displayStep(from, value, t)
            }
        }
        shown = value
    }
    Text(render(if (still) value else shown), style = style,
        modifier = Modifier.clearAndSetSemantics { contentDescription = render(value) })
}

@Composable
internal fun StoreButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors? = null,
    busy: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val scale = animateFloatAsState(if (pressed) .98f else 1f, motion(StoreMotion.Micro))
    Button(
        onClick, modifier.graphicsLayer { scaleX = scale.value; scaleY = scale.value },
        enabled = enabled, interactionSource = interaction, shape = RoundedCornerShape(12.dp),
        colors = colors ?: ButtonDefaults.buttonColors(
            containerColor = if (hovered) Mayis.Hover else Mayis.Wine, contentColor = Color.White,
        ),
    ) {
        if (busy) {
            val pulse = if (reduced()) null else rememberInfiniteTransition().animateFloat(
                .35f, 1f, infiniteRepeatable(tween(480), RepeatMode.Reverse),
            )
            Box(Modifier.size(7.dp).graphicsLayer { alpha = pulse?.value ?: 1f }
                .background(LocalContentColor.current, RoundedCornerShape(50)))
            Spacer(Modifier.width(8.dp))
        }
        content()
    }
}

@Composable
internal fun SuccessMark() {
    Icon(Icons.Default.Check, null, Modifier.size(18.dp).enter(modal = true))
}

// A single transformed line works for both equal-width navigation and scrolling text tabs.
internal data class SelectionBounds(val left: Float, val width: Float)

@Composable
internal fun SelectionLine(bounds: SelectionBounds?, modifier: Modifier = Modifier) {
    if (bounds == null) return
    val left = animateFloatAsState(bounds.left, motion(StoreMotion.Panel))
    val width = animateFloatAsState(bounds.width, motion(StoreMotion.Panel))
    Box(modifier.width(1.dp).height(3.dp).graphicsLayer {
        translationX = left.value
        transformOrigin = TransformOrigin(0f, .5f)
        scaleX = width.value / size.width.coerceAtLeast(1f)
    }.background(MaterialTheme.colorScheme.onPrimaryContainer))
}

@Composable
internal fun <T> StoreTabs(
    options: List<Pair<T, String>>,
    selected: T,
    enabled: Boolean = true,
    onSelect: (T) -> Unit,
) {
    val positions = remember { mutableStateMapOf<T, SelectionBounds>() }
    Box(Modifier.horizontalScroll(rememberScrollState())) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { (id, label) ->
                val active = selected == id
                TextButton(
                    onClick = { onSelect(id) }, enabled = enabled,
                    modifier = Modifier.onGloballyPositioned {
                        positions[id] = SelectionBounds(it.positionInParent().x, it.size.width.toFloat())
                    }.semantics { this.selected = active },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        containerColor = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                    ),
                    shape = MaterialTheme.shapes.small,
                ) { Text(label) }
            }
        }
        SelectionLine(positions[selected], Modifier.align(Alignment.BottomStart))
    }
}

private val LocalDialogs = staticCompositionLocalOf { mutableIntStateOf(0) }

@Composable
internal fun StoreBackdrop(content: @Composable () -> Unit) {
    val count = remember { mutableIntStateOf(0) }
    val visible = count.intValue > 0
    val opacity = animateFloatAsState(if (visible) 1f else 0f, motion(StoreMotion.Panel))
    CompositionLocalProvider(LocalDialogs provides count) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            // Static blur where supported. Only the scrim's opacity is animated.
            Box(Modifier.fillMaxSize().then(if (visible) Modifier.blur(5.dp) else Modifier)) { content() }
            Box(Modifier.matchParentSize().graphicsLayer { alpha = opacity.value }.background(Color.Black.copy(alpha = .14f)))
        }
    }
}

@Composable
internal fun StoreDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    val count = LocalDialogs.current
    DisposableEffect(count) {
        count.intValue++
        onDispose { count.intValue-- }
    }
    AlertDialog(
        onDismissRequest = onDismissRequest, confirmButton = confirmButton,
        dismissButton = dismissButton, title = title, text = text,
        modifier = Modifier.enter(modal = true), containerColor = MaterialTheme.colorScheme.surface,
    )
}
