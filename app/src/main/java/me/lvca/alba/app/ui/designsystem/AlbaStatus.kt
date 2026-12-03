package me.lvca.alba.app.ui.designsystem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.ui.designsystem.theme.AlbaIconSize
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.viewer.reduceGalleryMotion

/**
 * How a status reads at a glance, so every status surface colours it the same way: [GOOD] is done and healthy, [ACTIVE]
 * is under way, [WAITING] holds for something outside Alba (Wi-Fi, a charger), [PROBLEM] needs the user, and [NEUTRAL]
 * says nothing either way.
 */
internal enum class AlbaTone { NEUTRAL, ACTIVE, GOOD, WAITING, PROBLEM }

/** The tone's ink: rings, dots, bars and icons on a plain surface. */
@Composable
internal fun AlbaTone.color(): Color = when (this) {
    AlbaTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
    AlbaTone.ACTIVE -> MaterialTheme.colorScheme.primary
    AlbaTone.GOOD -> AlbaTheme.colors.success
    AlbaTone.WAITING -> MaterialTheme.colorScheme.tertiary
    AlbaTone.PROBLEM -> MaterialTheme.colorScheme.error
}

/** The tone's soft fill, behind a chip's label. Success has no container role, so it is tinted from the green. */
@Composable
internal fun AlbaTone.containerColor(): Color = when (this) {
    AlbaTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceContainerHighest
    AlbaTone.ACTIVE -> MaterialTheme.colorScheme.primaryContainer
    AlbaTone.GOOD -> AlbaTheme.colors.success.copy(alpha = SUCCESS_TINT).compositeOver(MaterialTheme.colorScheme.surfaceContainerHigh)
    AlbaTone.WAITING -> MaterialTheme.colorScheme.tertiaryContainer
    AlbaTone.PROBLEM -> MaterialTheme.colorScheme.errorContainer
}

/** Text and icons on [containerColor]. */
@Composable
internal fun AlbaTone.onContainerColor(): Color = when (this) {
    AlbaTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
    AlbaTone.ACTIVE -> MaterialTheme.colorScheme.onPrimaryContainer
    AlbaTone.GOOD -> AlbaTheme.colors.success
    AlbaTone.WAITING -> MaterialTheme.colorScheme.onTertiaryContainer
    AlbaTone.PROBLEM -> MaterialTheme.colorScheme.onErrorContainer
}

private const val SUCCESS_TINT = .16f

/**
 * A status in one or two words on a tonal pill: "Backed up", "Waiting for Wi-Fi", "Storage full". It is a label, not a
 * button: the action that fixes a status sits next to it. [labelModifier] goes on the text, so a test can read it.
 */
@Composable
internal fun AlbaStatusChip(
    label: String,
    tone: AlbaTone,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    labelModifier: Modifier = Modifier,
) {
    Surface(modifier, shape = CircleShape, color = tone.containerColor(), contentColor = tone.onContainerColor()) {
        Row(
            Modifier.heightIn(min = 32.dp).padding(start = if (icon != null) AlbaSpacing.sm else AlbaSpacing.md, end = AlbaSpacing.md,
                top = AlbaSpacing.xs, bottom = AlbaSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            icon?.let { Icon(it, null, Modifier.size(AlbaIconSize.inline)) }
            Text(label, labelModifier, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** A small dot in the tone's colour, ahead of a one-word state such as "Allowed". */
@Composable
internal fun AlbaStatusDot(tone: AlbaTone, modifier: Modifier = Modifier, size: Dp = 10.dp) {
    Box(modifier.size(size).background(tone.color(), CircleShape))
}

/**
 * A determinate ring in the tone's colour with [content] in its middle, such as "412 / 980". The ring eases to a new
 * value on the theme's slow spatial spring, and jumps there under reduced motion.
 */
@Composable
internal fun AlbaProgressRing(
    progress: Float,
    tone: AlbaTone,
    modifier: Modifier = Modifier,
    size: Dp = 96.dp,
    strokeWidth: Dp = 8.dp,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val reduce = reduceGalleryMotion()
    val shown by animateFloatAsState(progress.coerceIn(0f, 1f),
        if (reduce) snap() else MaterialTheme.motionScheme.slowSpatialSpec(), label = "progress-ring")
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(
            progress = { shown },
            modifier = Modifier.matchParentSize(),
            color = tone.color(),
            strokeWidth = strokeWidth,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            strokeCap = StrokeCap.Round,
        )
        content()
    }
}

/** One part of an [AlbaMeter]: its share of the whole, from 0 to 1, and its colour. */
@Immutable
internal data class AlbaMeterSegment(val fraction: Float, val color: Color)

/**
 * A thick rounded bar that fills with [segments] in order over a quiet track, for storage and progress. [description]
 * is what TalkBack reads for it, such as "180 GB of 200 GB used", followed by how full the bar is.
 */
@Composable
internal fun AlbaMeter(segments: List<AlbaMeterSegment>, description: String, modifier: Modifier = Modifier, height: Dp = 10.dp) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val filled = segments.sumOf { it.fraction.coerceIn(0f, 1f).toDouble() }.toFloat().coerceIn(0f, 1f)
    Canvas(modifier.fillMaxWidth().height(height).clip(CircleShape).semantics {
        contentDescription = description
        progressBarRangeInfo = ProgressBarRangeInfo(filled, 0f..1f)
    }) {
        drawRect(track)
        var start = 0f
        segments.forEach { segment ->
            val width = (size.width * segment.fraction.coerceIn(0f, 1f)).coerceAtMost(size.width - start)
            if (width > 0f) drawRect(segment.color, Offset(start, 0f), Size(width, size.height))
            start += width
        }
    }
}

/**
 * A figure that is the point of the card, large, with what it counts under it: "1,284" over "photos kept on this
 * phone". [valueModifier] goes on the figure, so a test can read it.
 */
@Composable
internal fun AlbaBigNumber(value: String, label: String, modifier: Modifier = Modifier, valueModifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AlbaSpacing.xxs)) {
        Text(value, valueModifier, style = MaterialTheme.typography.headlineMedium, color = color)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** One stop on an [AlbaStepStrip]: a glyph and a word or two under it. */
@Immutable
internal data class AlbaStep(val icon: ImageVector, val label: String)

/**
 * A short process drawn left to right, each step a tonal circle with its glyph and a few words under it, joined by a
 * line: "On your phone", "In iCloud", "Safe to free up". When large text leaves a step too narrow for its longest word,
 * which would break the word across lines, the steps go one under another instead, each circle beside its words.
 */
@Composable
internal fun AlbaStepStrip(steps: List<AlbaStep>, modifier: Modifier = Modifier) {
    val style = MaterialTheme.typography.labelMedium
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val labelWidth = constraints.maxWidth / steps.size.coerceAtLeast(1) - 2 * with(LocalDensity.current) { AlbaSpacing.xs.roundToPx() }
        val longestWord = remember(steps, style, labelWidth) {
            steps.flatMap { it.label.split(' ') }.maxOfOrNull { measurer.measure(it, style, softWrap = false).size.width } ?: 0
        }
        if (longestWord > labelWidth) StackedSteps(steps) else StepRow(steps)
    }
}

@Composable
private fun StepRow(steps: List<AlbaStep>) {
    val line = MaterialTheme.colorScheme.outlineVariant
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        steps.forEachIndexed { index, step ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
                Box(Modifier.fillMaxWidth().height(StepCircle), contentAlignment = Alignment.Center) {
                    // The joining line runs behind the circles, from each step's centre to the next one's.
                    Canvas(Modifier.matchParentSize()) {
                        val y = size.height / 2
                        val stroke = 2.dp.toPx()
                        if (index > 0) drawLine(line, Offset(0f, y), Offset(size.width / 2, y), stroke)
                        if (index < steps.lastIndex) drawLine(line, Offset(size.width / 2, y), Offset(size.width, y), stroke)
                    }
                    StepGlyph(step)
                }
                Text(step.label, Modifier.padding(horizontal = AlbaSpacing.xs), style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun StackedSteps(steps: List<AlbaStep>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
        steps.forEach { step ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
                StepGlyph(step)
                Text(step.label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun StepGlyph(step: AlbaStep) {
    Surface(Modifier.size(StepCircle), shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
        Box(contentAlignment = Alignment.Center) { Icon(step.icon, null) }
    }
}

private val StepCircle = 48.dp

/** Steps the user follows elsewhere (on iCloud.com, in Settings), numbered in tonal circles, one short line each. */
@Composable
internal fun AlbaNumberedSteps(steps: List<String>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
        steps.forEachIndexed { index, step ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
                Surface(Modifier.size(28.dp), shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
                    Box(contentAlignment = Alignment.Center) { Text("${index + 1}", style = MaterialTheme.typography.labelLarge) }
                }
                Text(step, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** A glyph and one short line: a checklist entry or a fact, with no paragraph under it. */
@Composable
internal fun AlbaIconLine(icon: ImageVector, text: String, modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.primary) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
        Icon(icon, null, Modifier.size(AlbaIconSize.compact), tint = tint)
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * The info icon that shows or hides the detail behind a status. It is a stock toggle, so TalkBack reads it as on or
 * off; [label] names what it reveals.
 */
@Composable
internal fun AlbaInfoToggle(expanded: Boolean, onToggle: (Boolean) -> Unit, label: String, modifier: Modifier = Modifier) {
    IconToggleButton(expanded, onToggle, modifier) {
        Icon(AlbaIcons.Info, label, tint = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Detail that unfolds under its row or info icon on the theme's default spatial spring, and only fades under reduced
 * motion, as the invite form in Manage shared album does.
 */
@Composable
internal fun AlbaReveal(visible: Boolean, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val reduce = reduceGalleryMotion()
    val motion = MaterialTheme.motionScheme
    val unfold = motion.defaultSpatialSpec<IntSize>()
    val fade = motion.defaultEffectsSpec<Float>()
    AnimatedVisibility(visible, modifier,
        enter = if (reduce) fadeIn(fade) else fadeIn(fade) + expandVertically(unfold, expandFrom = Alignment.Top),
        exit = if (reduce) fadeOut(fade) else fadeOut(fade) + shrinkVertically(unfold, shrinkTowards = Alignment.Top)) {
        Column(content = content)
    }
}
