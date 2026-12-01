package com.openrs.dash

import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.style.TextOverflow

/**
 * What the screenshot tests check on every screenful besides its pixels: that no text is laid out badly at the font size
 * under test (360 dp, font 1.0 / 1.3 / 2.0). Each fault is found from the text's own layout in Compose's semantics tree,
 * so a failure names the text; the whole page is checked, including what lies below the screenful:
 * - **a word broken across lines** ("ENGIN / E", "CANCE / L"): a line ends between two characters that are not a space,
 *   a hyphen, a slash or punctuation;
 * - **clipped**: a letter cut by the box it is drawn in or by a parent's ("NORM." for NORMAL), or lines dropped. An
 *   ellipsis is a layout's own choice ("TEMPS READY within…"), and a row half under a scrolling page's edge is not a fault;
 * - **off the screen**: the text's box lies partly left or right of the window;
 * - **overlap / run together**: two texts drawn over each other, or side by side on a line with under 3 dp between them
 *   ("2140 psi728 ft"). A reading and its short unit set close on purpose ("234" "°F") are not a fault, nor a page's text
 *   scrolled under a fixed bar.
 *
 * [allowed] lists texts that may break inside a word: a token longer than any line can hold, checked by prefix.
 */
internal object TextFitAudit {

    /** Texts that may break inside a word, by prefix: long tokens no line at 360 dp can hold at font 2.0. */
    private val allowed = listOf(
        // Settings' ABOUT label: "nightly.20261123" alone is wider than the label's column beside UPDATES at font 2.0
        "openRS_ v",
    )

    /** Characters a line may end on, or start with, inside a run of non-spaces: a normal wrap point. */
    private const val BREAKABLE = "-/·,.:;)(–—…"

    /** [skip]: subtrees left out, such as a page covered by another (its texts are in the unmerged tree but not shown). */
    fun audit(windows: List<View>, skip: (SemanticsNode) -> Boolean = { false }): List<String> {
        val out = mutableListOf<String>()
        for (window in windows) {
            val root = composeRoot(window) ?: continue
            val width = window.width
            val inks = mutableListOf<Triple<String, SemanticsNode, Rect>>()
            fun walk(n: SemanticsNode) {
                val text = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                val getLayout = n.config.getOrNull(SemanticsActions.GetTextLayoutResult)
                // Measured-only copies (the header's worst-case pills) are never placed: nothing on screen
                if (!n.layoutInfo.isPlaced || skip(n)) return
                if (text != null && text.isNotBlank() && getLayout != null) {
                    val results = mutableListOf<TextLayoutResult>()
                    getLayout.action?.invoke(results)
                    results.firstOrNull()?.let { r -> check(text, r, n, width, out)?.let { inks += Triple(text, n, it) } }
                }
                n.children.forEach { walk(it) }
            }
            walk(root.semanticsOwner.unmergedRootSemanticsNode)
            // Two texts drawn over each other, or run together with no gap on one line ("2140 psi728 ft")
            val gap = 3f * window.resources.displayMetrics.density
            for (i in inks.indices) for (j in i + 1 until inks.size) {
                val (ta, na, a) = inks[i]; val (tb, nb, b) = inks[j]
                // Content scrolled under a fixed bar (the tab bar, a dialog's buttons) is drawn under it by design
                if (scrollerOf(na)?.id != scrollerOf(nb)?.id) continue
                if (generateSequence(na.parent) { it.parent }.any { it.id == nb.id } ||
                    generateSequence(nb.parent) { it.parent }.any { it.id == na.id }) continue
                val vOverlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
                val hOverlap = minOf(a.right, b.right) - maxOf(a.left, b.left)
                if (vOverlap > 2f && hOverlap > 2f) out += "\"$ta\" and \"$tb\" overlap"
                else if (vOverlap > 0.5f * minOf(a.height, b.height) && hOverlap > -gap && hOverlap <= 2f) {
                    // A text that brings its own space at the join ("  ›  ", " — v2.2.7") is not run together
                    val (l, r) = if (a.left <= b.left) ta to tb else tb to ta
                    // A reading and its unit set close on purpose ("234" "°F", "2.6" "s", "11.64" ":1")
                    val unitPair = l.last().isDigit() && r.length <= 3 && !r.first().isDigit()
                    if (!unitPair && !l.last().isWhitespace() && !r.first().isWhitespace()) out += "\"$l\" and \"$r\" run together"
                }
            }
        }
        return out.distinct()
    }

    private fun check(text: String, layout: TextLayoutResult, n: SemanticsNode, windowWidth: Int, out: MutableList<String>): Rect? {
        val s = layout.layoutInput.text.text
        val q = "\"${text.replace('\n', ' ')}\""
        if (allowed.none { text.startsWith(it) }) {
            for (line in 0 until layout.lineCount - 1) {
                val end = layout.getLineEnd(line)
                if (end <= 0 || end >= s.length) continue
                val a = s[end - 1]; val b = s[end]
                if (!a.isWhitespace() && !b.isWhitespace() && a !in BREAKABLE && b !in BREAKABLE) {
                    out += "$q breaks inside a word: \"${s.substring(0, end).takeLast(12)}|${s.substring(end).take(12)}\""
                    break
                }
            }
        }
        // The glyphs of each line (cap height above the baseline, descenders below it, the line's own width) against
        // what of the text's box shows (its box cut by each parent's): an empty line-height band cut off is not a
        // fault, a cut letter is. Above the nearest vertical scroller only the sides count: a scrolling page shows a
        // row half under its edge by design.
        val coords = n.layoutInfo.coordinates
        if (!coords.isAttached) return null
        // Window positions through every transform on the way (a label drawn smaller by a layer, FitLabel)
        fun androidx.compose.ui.layout.LayoutCoordinates.at(x: Float, y: Float) = localToWindow(Offset(x, y))
        fun androidx.compose.ui.layout.LayoutCoordinates.box() =
            Rect(at(0f, 0f), at(size.width.toFloat(), size.height.toFloat()))
        val box = coords.box()
        val origin = box.topLeft
        val scroller = scrollerOf(n)?.layoutInfo?.coordinates
        var shown = box
        var sidesOnly = false
        var p = coords.parentLayoutCoordinates
        while (p != null) {
            if (scroller != null && p == scroller) sidesOnly = true
            val pr = p.box()
            shown = if (sidesOnly) Rect(maxOf(shown.left, pr.left), shown.top, minOf(shown.right, pr.right), shown.bottom)
                else shown.intersect(pr)
            p = p.parentLayoutCoordinates
        }
        // Drawn smaller by a layer to fit its room (FitLabel, shrinkToFit): the whole text is inside the box by
        // construction, and the layout's own line positions are not the drawn ones
        val scaled = box.width < coords.size.width - 0.5f
        val em = with(layout.layoutInput.density) { layout.layoutInput.style.fontSize.toPx() }
        var cut: String? = null
        var ink: Rect? = null
        for (line in 0 until layout.lineCount) {
            if (layout.getLineEnd(line) == layout.getLineStart(line)) continue
            val base = layout.getLineBaseline(line)
            var l = layout.getLineLeft(line); var r = layout.getLineRight(line)
            // A centred line can report its place in a wider paragraph than the box: centre it in the box
            if (r > layout.size.width + 1f || l < -1f) { val w = r - l; l = (layout.size.width - w) / 2f; r = l + w }
            val g = Rect(coords.at(l, base - 0.6f * em), coords.at(r, base + 0.1f * em))
            ink = ink?.let { Rect(minOf(it.left, g.left), minOf(it.top, g.top), maxOf(it.right, g.right), maxOf(it.bottom, g.bottom)) } ?: g
            // The cap-height estimate is the font's, not the glyph's: allow 3 % of the type size besides a pixel and a half
            val slack = 1.5f + 0.03f * em * (g.height / (0.7f * em))
            if (g.top < shown.top - slack || g.bottom > shown.bottom + slack) {
                cut = "cut top or bottom by ${maxOf(shown.top - g.top, g.bottom - shown.bottom).toInt()} px"; break
            }
            if (!scaled && g.width > shown.width + 1.5f) { cut = "cut at a side"; break }
        }
        // Lines past maxLines dropped (a one-line text with wrapping off is judged by its width above)
        if (cut == null && layout.layoutInput.softWrap && layout.layoutInput.overflow != TextOverflow.Ellipsis &&
            layout.multiParagraph.didExceedMaxLines) cut = "lines cut"
        // Wholly off screen (scrolled out, under the bars' clip) is not a layout fault: only a partly shown text counts
        val visible = shown.width > 0f && shown.height > 0f && n.boundsInWindow.height > 0f
        // A text field's floating label sits across the field's top edge by design (Material's outlined field)
        val inField = generateSequence(n.parent) { it.parent }.any { it.config.getOrNull(SemanticsProperties.EditableText) != null }
        if (cut != null && visible && !inField) out += "$q is clipped ($cut)"
        val right = box.right
        // A turned glyph (a section's ▾ chevron at -90°) is placed by its turned box: not a layout fault
        val turned = kotlin.math.abs(coords.at(coords.size.width.toFloat(), 0f).y - origin.y) > 0.5f
        if (!turned && (origin.x < -1f || right > windowWidth + 1f)) out += "$q runs off the screen (x ${origin.x.toInt()}..${right.toInt()} px of $windowWidth)"
        return if (visible) ink?.intersect(shown)?.takeIf { it.width > 0f && it.height > 0f } else null
    }

    private fun scrollerOf(n: SemanticsNode): SemanticsNode? = generateSequence(n.parent) { it.parent }
        .firstOrNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }

    /** Every attached window's root view: the activity's, and each dialog's (a dialog is a window of its own). */
    fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>)
            .filter { it.isAttachedToWindow }
    }

    /** Fails with every fault [audit] found on a screen's images, each line naming the image it was seen on. */
    fun assertNone(screen: String, fontScale: Float, faults: List<String>) {
        check(faults.isEmpty()) {
            "$screen at font $fontScale: ${faults.size} text layout fault(s)\n" + faults.joinToString("\n") { "  $it" }
        }
    }

    private fun composeRoot(v: View): ViewRootForTest? = v as? ViewRootForTest
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { composeRoot(g.getChildAt(it)) } }
}
