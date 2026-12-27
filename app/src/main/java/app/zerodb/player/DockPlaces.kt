package app.zerodb.player

import androidx.compose.ui.util.lerp

/** Items in each half of the dock; the first of a half is also what is left of it when it is folded into a circle. */
internal const val DockHalf = 3

/**
 * Where the items of the dock stand, in dp. The dock is two pieces of glass with a gap between them. With [slots] at 0
 * the first holds the tabs and the second is the round account button, at 1 the first is a round "Home" and the second
 * holds the pages of the account. In between the gap travels, and the row of the second piece slides in after it.
 */
internal class DockPlaces(
    val width: Float, val height: Float,
    private val gap: Float,
    /** The row starts this far from the ends of its piece. */
    private val rowInset: Float,
    /** Between the resting pill and the edge of the glass; the pill also reaches this far past its item. */
    val pillInset: Float,
    private val rtl: Boolean = false,
) {
    /** Width of one item in an unfolded piece. */
    val slot = (width - height - gap - 2 * rowInset) / DockHalf
    private val firstCentre = rowInset + slot / 2

    /** End of the first piece and start of the second one, not mirrored. */
    fun cut(spread: Float) = lerp(width - height - gap, height, spread)
    fun start(spread: Float) = cut(spread) + gap

    /** Ends of a piece on the screen: the tabs are half 0, the pages of the account are half 1. */
    fun left(half: Int, spread: Float) = if (rtl) width - end(half, spread) else begin(half, spread)
    fun right(half: Int, spread: Float) = if (rtl) width - begin(half, spread) else end(half, spread)
    private fun begin(half: Int, spread: Float) = if (half == 0) 0f else start(spread)
    private fun end(half: Int, spread: Float) = if (half == 0) cut(spread) else width

    /** How far a selection at [x] has crossed from the last item of the first piece to the first one of the second. */
    fun across(x: Float, spread: Float): Float {
        // A dragged pill goes this little past the outer items and is still on its piece.
        val from = cut(spread) - lerp(firstCentre, height / 2, spread) + pillInset
        val to = start(spread) + lerp(height / 2, firstCentre, spread) - pillInset
        return (((if (rtl) width - x else x) - from) / (to - from)).coerceIn(0f, 1f)
    }

    fun slots(spread: Float): List<DockSlot> = List(2 * DockHalf) { item ->
        val second = item >= DockHalf
        val place = item % DockHalf
        val origin = if (second) start(spread) else 0f
        val folded = if (second) 1f - spread else spread
        val round = if (place == 0) folded else 0f
        val x = origin + lerp(firstCentre + slot * place, height / 2, round)
        // An item goes out before the edge of its piece passes over it.
        val room = (if (second) width else cut(spread)) - x
        val shown = if (place == 0) 1f else MenuMotion.smooth(.65f, 1f, room / firstCentre)
        DockSlot(if (rtl) width - x else x, lerp(slot, height - 4 * pillInset, round) + 2 * pillInset, shown)
    }
}
