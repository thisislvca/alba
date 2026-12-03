package me.lvca.alba.app.uichecks

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.LAST_APPLICATION_WINDOW
import android.view.WindowManager.LayoutParams.TYPE_APPLICATION
import android.view.WindowManager.LayoutParams.TYPE_BASE_APPLICATION
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.toSize
import androidx.core.graphics.withTranslation
import org.junit.Assert.fail

/**
 * Checks that ask "is this screen broken?" rather than "did a pixel change?", run on the semantics tree of whatever is on
 * screen. Accessibility Test Framework is the usual tool for most of these, but Compose's integration builds nothing under
 * Robolectric (b/332778271: ATF sees only the host view, so every check passes), so this walks the tree itself:
 *
 * - **Touch targets** too small to hit, and clickable items with nothing to read out (no text or description).
 * - **Overlapping controls**: two clickable items that cover each other, such as a floating bar over a button that can't
 *   be scrolled out from under it. A control placed wholly on a larger one in the same layer (a button in its row) is
 *   fine, as is content under a fixed bar while its list can still scroll it clear.
 * - **Clipped text and controls**: text that doesn't fit and has no ellipsis, text that breaks a word across lines (a
 *   squeezed column), and text or controls cut off by their container or the window outside a scrolling list.
 * - **Text contrast** under WCAG AA (4.5:1, or 3:1 for large text), against the background actually drawn under it.
 *
 * [assertUiSound] runs every check, scrolls each vertical list to its end, runs them again, and fails with one line per
 * problem. [allowed] takes known exceptions, each with its reason.
 */
internal class UiChecks(private val compose: ComposeTestRule, private val allowed: List<Allowed> = emptyList()) {
    /** Accepts [check]'s findings on nodes whose tag or text (as the report prints them) contain [node], for [reason]. */
    data class Allowed(val check: String, val node: String, val reason: String)

    fun assertUiSound(screen: String) {
        val problems = problems()
        if (problems.isNotEmpty()) fail("$screen has ${problems.size} UI problem(s):\n" + problems.joinToString("\n") { "  - $it" })
    }

    /** Every problem on screen as it is and with each list scrolled to its end, one line each. */
    fun problems(): List<String> {
        compose.waitForIdle()
        val problems = linkedSetOf<String>()
        problems += findProblems()
        if (scrollListsToEnd()) problems += findProblems().map { "$it (scrolled to the end)" }
        return problems.toList()
    }

    private fun findProblems(): List<String> {
        val screen = Screenshot.take(compose, roots(merged = false))
        return roots(merged = true).flatMap { clickProblems(it) } + roots(merged = false).flatMap { textProblems(it, screen) }
    }

    private fun roots(merged: Boolean) = compose.onAllNodes(isRoot(), useUnmergedTree = !merged).fetchSemanticsNodes()

    private fun report(check: String, node: SemanticsNode, detail: String, other: SemanticsNode? = null): String? {
        val names = listOfNotNull(node, other).map { describe(it) }
        return if (allowed.any { allow -> allow.check == check && names.any { allow.node in it } }) null else "$check: ${names[0]} $detail"
    }

    // Touch targets, labels and overlaps, on the merged tree: what TalkBack and a finger see.

    private fun clickProblems(root: SemanticsNode): List<String> {
        val clickables = root.descendants().filter { it.isClickable && it.isVisible }.toList()
        val problems = mutableListOf<String?>()
        clickables.forEach { node ->
            problems += touchTargetProblem(node, clickables)
            if (node.speakable.isEmpty()) problems += report(NO_LABEL, node, "can be tapped but has no text or description")
            if (node.isCutOff) problems += report(CUT_OFF, node, node.cutOffDetail)
        }
        clickables.forEachIndexed { index, a ->
            clickables.drop(index + 1).filter { b -> a.boundsInRoot.overlapsBy(b.boundsInRoot) && !overlapAllowed(root, a, b) }
                .forEach { b -> problems += report(OVERLAP, a, "overlaps ${describe(b)} by ${a.boundsInRoot.intersect(b.boundsInRoot).short}", b) }
        }
        return problems.filterNotNull()
    }

    /**
     * Compose widens a target smaller than 48 dp to 48 dp for touch, and TalkBack reports it at that size, but only where
     * no other target is in the way. So a target is too small under 24 dp (WCAG 2.2's minimum), or under 48 dp with
     * another target inside the 48 dp around it. A container it sits in, such as its row, doesn't count.
     */
    private fun touchTargetProblem(node: SemanticsNode, clickables: List<SemanticsNode>): String? {
        // Material's minimum interactive size pads the layout around the clickable, so measure the whole layout.
        val size = Size(maxOf(node.size.width, node.layoutInfo.width).toFloat(), maxOf(node.size.height, node.layoutInfo.height).toFloat())
        val (smallest, comfortable) = with(compose.density) { MIN_TARGET_DP.dp.toPx() - 1 to TOUCH_TARGET_DP.dp.toPx() - 1 }
        val label = with(compose.density) { "${size.width.toDp().value.toInt()}×${size.height.toDp().value.toInt()} dp" }
        if (size.width < smallest || size.height < smallest) return report(TOUCH_TARGET, node, "is $label, under $MIN_TARGET_DP dp")
        if (size.width >= comfortable && size.height >= comfortable) return null
        val reachSize = Size(maxOf(size.width, comfortable), maxOf(size.height, comfortable))
        val reach = Rect(node.boundsInRoot.center - Offset(reachSize.width / 2, reachSize.height / 2), reachSize)
        val neighbour = clickables.firstOrNull {
            it.id != node.id && !it.boundsInRoot.covers(node.boundsInRoot) && it.boundsInRoot.overlapsBy(reach)
        } ?: return null
        return report(TOUCH_TARGET, node, "is $label with ${describe(neighbour)} inside the $TOUCH_TARGET_DP dp around it")
    }

    private fun overlapAllowed(root: SemanticsNode, a: SemanticsNode, b: SemanticsNode): Boolean {
        // A scrim or backdrop fills its window behind a sheet or dialog.
        if (a.boundsInRoot.covers(root.boundsInRoot) || b.boundsInRoot.covers(root.boundsInRoot)) return true
        val aLists = a.scrollers().associateBy { it.id }
        val bLists = b.scrollers().associateBy { it.id }
        // In the same layer, a control placed wholly on a larger one is a deliberate overlay; identical bounds are not.
        if (aLists.keys == bLists.keys) {
            return a.boundsInRoot != b.boundsInRoot && (a.boundsInRoot.covers(b.boundsInRoot) || b.boundsInRoot.covers(a.boundsInRoot))
        }
        // Content under a fixed bar is fine while its list can still scroll it out from underneath.
        return aLists.filterKeys { it !in bLists }.values.any { it.canScrollAwayFrom(b) } ||
            bLists.filterKeys { it !in aLists }.values.any { it.canScrollAwayFrom(a) }
    }

    // Overflow, squeezed and clipped text, and contrast, on the unmerged tree where each Text has its own layout.

    private fun textProblems(root: SemanticsNode, screen: Screenshot?): List<String> = root.descendants().filter { it.isVisible }.flatMap { node ->
        val layouts = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        layouts.flatMap { layout -> textProblems(node, layout, screen) }
    }.toList()

    private fun textProblems(node: SemanticsNode, layout: TextLayoutResult, screen: Screenshot?): List<String> {
        val input = layout.layoutInput
        val text = input.text.text
        if (text.isBlank()) return emptyList()
        val ellipsized = input.overflow == TextOverflow.Ellipsis || input.overflow == TextOverflow.StartEllipsis ||
            input.overflow == TextOverflow.MiddleEllipsis
        // The semantics layout of a plain string isn't laid out at the width the text was given, so lay it out again there.
        val shown = TextMeasurer(input.fontFamilyResolver, input.density, input.layoutDirection, cacheSize = 0)
            .measure(input.text, input.style, TextOverflow.Clip, input.softWrap, input.maxLines, constraints = Constraints(maxWidth = layout.size.width))
        val truncated = shown.hasVisualOverflow || shown.size.height > layout.size.height + 1
        val splitWord = (0 until shown.lineCount - 1).map { shown.getLineEnd(it) }
            .firstOrNull { end -> end in 1 until text.length && text[end - 1].isLetterOrDigit() && text[end].isLetterOrDigit() }
        return listOfNotNull(
            if (truncated && !ellipsized) report(OVERFLOW, node, "doesn't fit and is cut off with no ellipsis") else null,
            splitWord?.let { report(SQUEEZED, node, "breaks a word across lines: \"${text.take(it)}|${text.drop(it)}\"") },
            if (node.isCutOff) report(CUT_OFF, node, node.cutOffDetail) else null,
            screen?.let { contrastProblem(node, layout, it) },
        )
    }

    private fun contrastProblem(node: SemanticsNode, layout: TextLayoutResult, screen: Screenshot): String? {
        val style = layout.layoutInput.style
        // WCAG exempts disabled controls.
        if (!style.color.isSpecified || node.isDisabled) return null
        val background = dominantColor(screen.pixels, screen.bounds(node) ?: return null, style.color) ?: return null
        val alpha = if (style.alpha.isNaN()) 1f else style.alpha
        val ratio = contrast(style.color.copy(alpha = style.color.alpha * alpha).compositeOver(background), background)
        val size = if (style.fontSize.isSpecified) style.fontSize.value else 0f
        val large = size >= LARGE_TEXT_SP || (size >= LARGE_BOLD_TEXT_SP && (style.fontWeight ?: FontWeight.Normal) >= FontWeight.Bold)
        val needed = if (large) LARGE_TEXT_CONTRAST else TEXT_CONTRAST
        return if (ratio < needed) report(CONTRAST, node, "has contrast %.2f:1 on %s, under %.1f:1".format(ratio, background.hex, needed)) else null
    }

    /**
     * The colour most of [area] is painted apart from the text's own [foreground]: the background around its glyphs.
     * Colours are bucketed so a gradient counts as a few colours rather than one per row; the answer is the commonest
     * exact colour in the commonest bucket.
     */
    private fun dominantColor(pixels: Bitmap, area: Rect, foreground: Color): Color? {
        val left = area.left.toInt().coerceIn(0, pixels.width)
        val top = area.top.toInt().coerceIn(0, pixels.height)
        val right = area.right.toInt().coerceIn(left, pixels.width)
        val bottom = area.bottom.toInt().coerceIn(top, pixels.height)
        if (right - left < 2 || bottom - top < 2) return null
        val row = IntArray(right - left)
        val counts = HashMap<Int, Int>()
        for (y in top until bottom) {
            pixels.getPixels(row, 0, row.size, left, y, row.size, 1)
            row.filter { contrast(Color(it), foreground) > SAME_COLOR }.forEach { counts[it] = (counts[it] ?: 0) + 1 }
        }
        val bucket = counts.entries.groupBy { it.key and BUCKET_MASK }.maxByOrNull { (_, colors) -> colors.sumOf { it.value } } ?: return null
        return Color(bucket.value.maxBy { it.value }.key)
    }

    /** Scrolls every vertical list on screen to its end; true if any moved. */
    private fun scrollListsToEnd(): Boolean {
        var moved = false
        repeat(MAX_SCROLLS) {
            val list = roots(merged = false).flatMap { it.descendants() }.firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.let { it.value() < it.maxValue() - 1 } == true &&
                    SemanticsActions.ScrollBy in node.config
            } ?: return moved
            // Lazy lists know their length only as they go, so this repeats until none has further to go.
            compose.onNode(byId(list.id), useUnmergedTree = true).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, list.size.height * 10f) }
            compose.waitForIdle()
            moved = true
        }
        return moved
    }

    companion object {
        const val TOUCH_TARGET = "touch target"
        const val NO_LABEL = "no label"
        const val OVERLAP = "overlap"
        const val CUT_OFF = "cut off"
        const val OVERFLOW = "overflow"
        const val SQUEEZED = "squeezed"
        const val CONTRAST = "contrast"

        private const val MIN_TARGET_DP = 24
        private const val TOUCH_TARGET_DP = 48
        private const val TEXT_CONTRAST = 4.5f
        private const val LARGE_TEXT_CONTRAST = 3f
        private const val LARGE_TEXT_SP = 18f
        private const val LARGE_BOLD_TEXT_SP = 14f
        private const val MAX_SCROLLS = 40

        /** Pixels this close to the text colour are its glyphs or their antialiased edges, not background. */
        private const val SAME_COLOR = 1.5f
        private const val BUCKET_MASK = 0xFFF0F0F0.toInt()
    }
}

private fun byId(id: Int) = SemanticsMatcher("node $id") { it.id == id }

private fun SemanticsNode.descendants(): Sequence<SemanticsNode> = sequence {
    for (child in children) {
        yield(child)
        yieldAll(child.descendants())
    }
}

private fun SemanticsNode.ancestors() = generateSequence(parent) { it.parent }

private val SemanticsNode.isClickable get() = SemanticsActions.OnClick in config

private val SemanticsNode.isDisabled get() = (sequenceOf(this) + ancestors()).any { SemanticsProperties.Disabled in it.config }

/** On screen: placed (a lazy list keeps items it scrolled away from, unplaced), with some area, and not hidden. */
private val SemanticsNode.isVisible get() = layoutInfo.isPlaced && !layoutInfo.isDeactivated && boundsInRoot.width > 1 &&
    boundsInRoot.height > 1 && (sequenceOf(this) + ancestors()).none { SemanticsProperties.HideFromAccessibility in it.config }

/** What TalkBack reads for this node. */
private val SemanticsNode.speakable: String get() = listOfNotNull(
    config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" "),
    config.getOrNull(SemanticsProperties.Text)?.joinToString(" "),
    config.getOrNull(SemanticsProperties.EditableText)?.text,
    config.getOrNull(SemanticsProperties.StateDescription),
).joinToString(" ").trim()

/** The lists this node sits in, innermost first. */
private fun SemanticsNode.scrollers() = ancestors().filter {
    SemanticsProperties.VerticalScrollAxisRange in it.config || SemanticsProperties.HorizontalScrollAxisRange in it.config
}.toList()

/** This list can scroll its content out from under [cover]: it has room to scroll toward the side [cover] sits on. */
private fun SemanticsNode.canScrollAwayFrom(cover: SemanticsNode): Boolean {
    fun canScroll(value: Float, max: Float, forward: Boolean) = if (forward) value < max - 1 else value > 1
    val vertical = config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
    val horizontal = config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)
    val coverCenter = cover.boundsInRoot.center
    return vertical?.let { canScroll(it.value(), it.maxValue(), forward = coverCenter.y >= boundsInRoot.center.y) } == true ||
        horizontal?.let { canScroll(it.value(), it.maxValue(), forward = coverCenter.x >= boundsInRoot.center.x) } == true
}

private val SemanticsNode.laidOut get() = Rect(positionInRoot, size.toSize())

/** Laid out larger than it is drawn, outside any list that scrolls it into view: its container or the window cuts it off. */
private val SemanticsNode.isCutOff get() = !boundsInRoot.covers(laidOut.deflate(1f)) && scrollers().isEmpty()

private val SemanticsNode.cutOffDetail get() = "is cut off: laid out at ${laidOut.short}, shown at ${boundsInRoot.short}"

private val Rect.short get() = "(${left.toInt()}, ${top.toInt()})–(${right.toInt()}, ${bottom.toInt()}) px"

private fun Rect.covers(other: Rect) = left <= other.left + 1 && top <= other.top + 1 && right >= other.right - 1 && bottom >= other.bottom - 1

private fun Rect.overlapsBy(other: Rect) = intersect(other).let { it.width > 1 && it.height > 1 }

private val Color.hex get() = "#%06X".format(0xFFFFFF and toArgb())

private fun describe(node: SemanticsNode): String {
    val tag = (sequenceOf(node) + node.ancestors()).firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.TestTag) }
    val text = node.speakable.ifEmpty { node.children.joinToString(" ") { it.speakable } }.take(60)
    return "[${tag ?: "untagged"}] \"$text\""
}

private fun contrast(a: Color, b: Color): Float {
    val (light, dark) = listOf(a.luminance(), b.luminance()).sortedDescending()
    return (light + 0.05f) / (dark + 0.05f)
}

/**
 * The screen as drawn: the activity's window, with each dialog, sheet or popup window drawn over it where it sits.
 * Under Robolectric, captureToImage of a dialog's root returns the activity's window instead.
 */
private class Screenshot(val pixels: Bitmap, private val origins: Map<View, Offset>) {
    /** [node]'s bounds in [pixels], or null if a dialog or sheet covers its window: text under a scrim isn't for reading. */
    fun bounds(node: SemanticsNode) = origins[node.root as? View]?.let { node.boundsInRoot.translate(it) }

    companion object {
        /** Null if the screen can't be drawn, which skips the contrast check rather than failing the test. */
        fun take(compose: ComposeTestRule, roots: List<SemanticsNode>): Screenshot? = runCatching {
            val views = roots.map { it.root as View }.distinct()
            val main = roots.first { it.root === views.single { view -> view.windowType == TYPE_BASE_APPLICATION } }
            val pixels = compose.onNode(byId(main.id), useUnmergedTree = true).captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, true)
            val origin = (main.root as View).screenOffset
            val canvas = Canvas(pixels)
            // Dialogs and sheets are application windows over the activity; popups such as menus are sub-windows.
            val dialog = views.any { view -> view.windowType?.let { it in TYPE_APPLICATION..LAST_APPLICATION_WINDOW } == true }
            val origins = views.associateWith { view ->
                val at = view.screenOffset - origin
                if (view !== main.root) canvas.withTranslation(at.x, at.y) { view.draw(this) }
                at
            }.filterKeys { !dialog || it.windowType != TYPE_BASE_APPLICATION }
            Screenshot(pixels, origins)
        }.getOrNull()

        private val View.screenOffset get() = IntArray(2).also { getLocationOnScreen(it) }.let { Offset(it[0].toFloat(), it[1].toFloat()) }

        private val View.windowType get() = (rootView.layoutParams as? WindowManager.LayoutParams)?.type
    }
}
