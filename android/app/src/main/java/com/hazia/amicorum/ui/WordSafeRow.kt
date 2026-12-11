package com.hazia.amicorum.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp

/**
 * Buttons side by side, sharing the width by [weights], or stacked full width once any one's
 * longest word would not fit its share (SPEC §7 "font scale"). A narrow button in a row breaks a
 * long label mid-word at large font sizes ("Plan somethin / g"); stacking keeps every word
 * whole. Side by side, all take the tallest one's height, as a Row of weighted buttons did.
 */
@Composable
fun WordSafeRow(weights: List<Float>, gap: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { items, constraints ->
        require(items.size == weights.size) { "one weight per item" }
        val gapPx = gap.roundToPx()
        val width = constraints.maxWidth
        val free = (width - gapPx * (items.size - 1)).coerceAtLeast(0)
        val total = weights.sum()
        val shares = weights.map { (free * it / total).toInt() }
        // A button's min intrinsic width is its longest word plus its padding.
        val fits = items.indices.all { items[it].minIntrinsicWidth(Constraints.Infinity) <= shares[it] }
        if (fits) {
            val height = items.indices.maxOf { items[it].maxIntrinsicHeight(shares[it]) }
            val placed = items.mapIndexed { i, m -> m.measure(Constraints.fixed(shares[i], height)) }
            layout(width, height) {
                var x = 0
                for (p in placed) { p.placeRelative(x, 0); x += p.width + gapPx }
            }
        } else {
            val placed = items.map { it.measure(Constraints(minWidth = width, maxWidth = width)) }
            layout(width, placed.sumOf { it.height } + gapPx * (placed.size - 1)) {
                var y = 0
                for (p in placed) { p.placeRelative(0, y); y += p.height + gapPx }
            }
        }
    }
}
