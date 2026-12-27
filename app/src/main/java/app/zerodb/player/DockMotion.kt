package app.zerodb.player

import androidx.compose.ui.util.lerp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/*
 * Motion of the dock: the selection rises into a lens under a press, follows a drag, gets longer and thinner with
 * speed and lands on a tab. Each piece of glass swells under its own press and stretches after a finger that leaves it.
 * Everything is in dp and seconds, nothing is drawn here.
 *
 * Port of glass-tab-bar-motion.ts from github.com/bilalgursen/liquid-glass, whose laws and numbers come from
 * github.com/unzoid/liquid-glass (MIT, notice in res/raw/liquid_glass_mit.txt).
 */

private class Period(val response: Float, val damping: Float)

private val Settle = Period(.4f, .85f)
private val Follow = Period(.2f, .85f)
private val Width = Period(.25f, 1f)
private val Rise = Period(.25f, 1f)
private val Fade = Period(.4f, 1f)
/** One piece of the dock folds, the other unfolds. */
private val Spread = Period(.45f, 1f)

/** The lens is this much wider and taller than the resting pill. */
private const val Lift = 16f
/** A short tap still keeps the lens up for this long, seconds. */
private const val Hang = .22f
/** After release the lens stays up until it is this close to its tab. */
private const val Near = 8f
private const val MaxPull = 32f
/** The same for a piece folded into a round button, and how far from it a finger may lift and still press it. */
private const val ButtonPull = 6f
private const val ButtonReach = 24f

private class Spring(var x: Float = 0f) {
    var v = 0f

    /** Exact damped spring. [unit] is how many dp one unit of the value takes on the screen. */
    fun step(target: Float, period: Period, dt: Float, unit: Float = 1f): Boolean {
        val omega = 2 * PI.toFloat() / period.response
        val zeta = period.damping
        val d = x - target
        if (zeta > .9995f) {
            val b = v + omega * d
            val e = exp(-omega * dt)
            x = target + (d + b * dt) * e
            v = (v - omega * b * dt) * e
        } else {
            val wd = omega * sqrt(1 - zeta * zeta)
            val b = (v + zeta * omega * d) / wd
            val e = exp(-zeta * omega * dt)
            val c = cos(wd * dt)
            val s = sin(wd * dt)
            val moved = (d * c + b * s) * e
            x = target + moved
            v = e * wd * (b * c - d * s) - zeta * omega * moved
        }
        if (abs(x - target) * unit >= .01f || abs(v) * unit >= .2f) return true
        x = target
        v = 0f
        return false
    }
}

/** Swell and pull of the bar by its size: longer bars swell less, taller ones are heavier. */
private class Weight(w: Float, h: Float) {
    private val long = max(w, h)
    private val small = long < 120
    private val t = if (small) 0f else ((min(w, h) - 44) / 116).coerceIn(0f, 1f)
    private val s = if (small) 0f else ((long - 44) / 116).coerceIn(0f, 1f)
    // A round button swells less than in the original, or it would touch the other piece.
    val scale = if (long <= 0) 1f else if (small) 1 + 10 / long else 1 + (16 - 12 * t) / long
    val farthest = if (small) ButtonPull else MaxPull
    val threshold = if (small) 2000f else 6000 + 18000 * t
    val hold = Period(.262f + .052f * s, .625f)
    val release = Period(.4f - .04f * s, .375f + .225f * s)
}

/** Swell and pull of one piece of the glass. */
private class Body {
    private val grow = Spring(1f)
    private val pullX = Spring()
    private val pullY = Spring()
    private val strain = Spring()
    private var toGrow = 1f
    private var toX = 0f
    private var toY = 0f
    private var toStrain = 0f
    private var weight = Weight(0f, 0f)
    private var held = false

    /** The finger went from one point to another, both from the corner of the piece. */
    fun pull(fromX: Float, fromY: Float, px: Float, py: Float, width: Float, height: Float) {
        weight = Weight(width, height)
        // Inside the piece only a quarter of the way counts, past its edge all of it.
        fun along(now: Float, start: Float, length: Float): Float {
            val way = now - start
            val inside = now.coerceIn(0f, length) - start.coerceIn(0f, length)
            return sign(way) * min(weight.farthest / max(1f, length), (abs(way) - .75f * abs(inside)) / weight.threshold)
        }
        val dx = along(px, fromX, width)
        val dy = along(py, fromY, height)
        held = true
        toGrow = weight.scale
        toX = dx * width
        toY = dy * height
        toStrain = abs(dx) - abs(dy)
    }

    fun relax() {
        held = false
        toGrow = 1f
        toX = 0f
        toY = 0f
        toStrain = 0f
    }

    fun step(dt: Float, width: Float): Boolean {
        val by = if (held) weight.hold else weight.release
        val a = grow.step(toGrow, by, dt, width)
        val b = pullX.step(toX, by, dt)
        val c = pullY.step(toY, by, dt)
        val d = strain.step(toStrain, by, dt, width)
        return a || b || c || d
    }

    fun plate(left: Float, right: Float, height: Float): DockPlate {
        val scaleX = max(.01f, grow.x + strain.x)
        val scaleY = max(.01f, grow.x - strain.x)
        val rest = (left + right) / 2
        return DockPlate(rest, rest + pullX.x * scaleX, height / 2 + pullY.x * scaleY,
            (right - left) * scaleX, height * scaleY, scaleX, scaleY)
    }
}

/** Past [low] and [high] a value goes on only a little further. */
private fun soft(x: Float, low: Float, high: Float): Float {
    val edge = x.coerceIn(low, high)
    val tail = (high - low) / 3
    return if (tail > 0) edge + tail * tanh(.55f * (x - edge) / tail) else edge
}

/** Speeding up the lens lengthens and thins, slowing down it gathers. */
private class Flex {
    val width = Spring(1f)
    val height = Spring(1f)
    val drift = Spring()
    private var at: Float? = null
    private var speed = 0f
    private var change = 0f
    private var sampled = false
    private var since = 0f
    private var toWidth = 1f
    private var toHeight = 1f
    private var toDrift = 0f
    private var by = Period(.444f, .56f)

    fun reset() {
        at = null
        sampled = false
        speed = 0f
        change = 0f
        since = 0f
        for ((spring, rest) in listOf(width to 1f, height to 1f, drift to 0f)) {
            spring.x = rest
            spring.v = 0f
        }
        toWidth = 1f
        toHeight = 1f
        toDrift = 0f
    }

    fun step(dt: Float, x: Float, w: Float, h: Float): Boolean {
        since += dt
        val drawn = x + drift.x * width.x
        val last = at
        if (last == null || since > .05f) {
            sampled = false
            at = drawn
            speed = 0f
            change = 0f
            since = 0f
        } else if (since >= .4f / 120) {
            val next = last + .3f * (drawn - last)
            val weight = if (sampled) .3f else 1f
            val now = speed + weight * ((next - last) / since - speed)
            change += weight * ((abs(now) - abs(speed)) / since - change)
            speed = now
            at = next
            sampled = true
            since = 0f
        }
        val a = width.step(toWidth, by, dt, w)
        val b = height.step(toHeight, by, dt, h)
        val c = drift.step(toDrift, by, dt)
        val t = ((min(w, h) - 37) / 33).coerceIn(0f, 1f)
        val room = 10 + 90 * t
        val low = .9f - .15f * t
        val high = 1.1f + .05f * t
        val push = if (abs(change) < .001f) 0f else change / (2000 + 500 * t)
        val widest = min(high, 1 + room / w)
        val thinnest = max(low, 1 - room / h)
        toWidth = soft(1 + push * (widest - 1), max(low, 1 - room / w), widest)
        toHeight = soft(1 + push * (thinnest - 1), thinnest, min(high, 1 + room / h))
        toDrift = (1 - toWidth) * w / 2 * if (speed < -.001f) -1 else 1
        by = Period(.444f + .056f * t, .56f + .34f * t)
        return a || b || c || abs(toWidth - width.x) > 1e-4f || abs(toHeight - height.x) > 1e-4f
    }
}

/** Resting pill of a tab along the bar, and how visible the tab is: a finger only finds visible ones. */
internal data class DockSlot(val x: Float, val width: Float, val shown: Float = 1f)

/** One piece of the glass as it is drawn: its centre, size and stretch. [rest] is where its centre would be untouched. */
internal data class DockPlate(
    val rest: Float = 0f, val x: Float = 0f, val y: Float = 0f, val width: Float = 0f, val height: Float = 0f,
    val scaleX: Float = 1f, val scaleY: Float = 1f,
) {
    /** Where something at [at] of the resting piece is drawn. */
    fun map(at: Float) = x + (at - rest) * scaleX
}

internal data class DockFrame(
    /** The glass with the tabs and the one with the pages of the account. */
    val first: DockPlate = DockPlate(), val second: DockPlate = DockPlate(),
    /** Centre of the selection, from the corner of the dock, and its size. */
    val x: Float = 0f, val y: Float = 0f, val width: Float = 0f, val height: Float = 0f,
    /** How far the selection has crossed from the first piece to the second, 0–1. */
    val across: Float = 0f,
    /** How far the lens is up, 0–1, and its size with it. */
    val up: Float = 0f, val size: Float = 0f,
    /** How far the pages of the account have unfolded, 0–1. */
    val spread: Float = 0f,
    val moving: Boolean = false,
)

internal class DockMotion(private var index: Int, private var places: DockPlaces) {
    /** [index] is the pressed item; the finger never leaves its half. */
    private class Hold(val index: Int, val x: Float, val y: Float) {
        val half = index / DockHalf
        var over = index
        var dragged = false
        var away = false
    }

    private var slots = places.slots(0f)
    private val spread = Spring()
    private var toSpread = 0f

    private val x = Spring()
    private val w = Spring()
    private var goal = 0f
    private var wide = 0f
    private var how = Settle

    private val lift = Spring()
    private val clear = Spring()
    private var raised = false
    private var raisedFor = 0f
    private var lowering = false
    private var arriving = false
    private val flex = Flex()
    private var bending = false

    private val bodies = List(2) { Body() }
    private var hold: Hold? = null
    var moving = false
        private set

    val selected get() = index
    /** The tab under the finger, or the chosen one. */
    val over get() = hold?.over ?: index
    /** The finger has left a round button: lifting it there presses nothing. */
    val away get() = hold?.away == true
    /** The item the pill is on. It leaves its half only once an item of the other one is chosen. */
    private val under get() = hold?.takeIf { it.half == index / DockHalf }?.over ?: index

    init { rest(index) }

    /** The nearest visible item, of one half if it is given. The chosen one keeps what it shares with its neighbours. */
    private fun tabAt(px: Float, half: Int? = null): Int {
        fun inside(i: Int) = abs(px - slots[i].x) < slots[i].width / 2
        val visible = slots.indices.filter { slots[it].shown >= .5f && (half == null || it / DockHalf == half) }
        if (index in visible && inside(index)) return index
        return visible.firstOrNull(::inside) ?: visible.minByOrNull { abs(slots[it].x - px) - slots[it].width / 2 } ?: index
    }

    private fun travel(i: Int, target: Float, by: Period) {
        goal = target
        wide = slots[i].width
        how = by
    }

    private fun left(half: Int) = places.left(half, spread.x)
    private fun right(half: Int) = places.right(half, spread.x)

    private fun pull(px: Float, py: Float, from: Hold) {
        val left = left(from.half)
        bodies[from.half].pull(from.x - left, from.y, px - left, py, right(from.half) - left, places.height)
    }

    fun layout(places: DockPlaces) {
        this.places = places
        slots = places.slots(spread.x)
        if (!moving) rest(index) else if (hold == null) travel(index, slots[index].x, Settle)
    }

    /** Unfolds the pages of the account or folds them back. */
    fun unfold(open: Boolean, atOnce: Boolean = false) {
        toSpread = if (open) 1f else 0f
        if (!atOnce) return
        spread.x = toSpread
        spread.v = 0f
        slots = places.slots(toSpread)
    }

    /** The selection rides on its tab while the pieces fold; its own way to that tab goes on as before. */
    private fun spread(dt: Float): Boolean {
        if (spread.x == toSpread && spread.v == 0f) return false
        val before = slots[under]
        val moving = spread.step(toSpread, Spread, dt, places.width)
        slots = places.slots(spread.x)
        val after = slots[under]
        x.x += after.x - before.x
        goal += after.x - before.x
        w.x += after.width - before.width
        wide += after.width - before.width
        return moving
    }

    /** Puts the pill on a tab without any motion. */
    fun rest(i: Int) {
        index = i
        travel(i, slots[i].x, Settle)
        x.x = goal
        x.v = 0f
        w.x = wide
        w.v = 0f
    }

    private fun raise() {
        raised = true
        raisedFor = 0f
    }

    fun press(px: Float, py: Float) {
        hold?.let { bodies[it.half].relax() }
        val from = Hold(tabAt(px), px, py)
        hold = from
        pull(px, py, from)
        // A press on the other piece only presses that piece: the pill waits for the finger to lift.
        if (from.half != index / DockHalf) return
        arriving = false
        lowering = false
        travel(from.index, slots[from.index].x, Settle)
        raise()
    }

    fun move(px: Float, py: Float) {
        val from = hold ?: return
        val way = px - from.x
        from.over = tabAt(px, from.half)
        pull(px, py, from)
        val left = left(from.half)
        val right = right(from.half)
        from.away = slots.indices.count { it / DockHalf == from.half && slots[it].shown >= .5f } == 1 &&
            max(max(left - px, px - right), max(-py, py - places.height)) > ButtonReach
        if (from.half != index / DockHalf || way == 0f && !from.dragged) return
        from.dragged = true
        val half = slots[from.over].width / 2
        travel(from.over, (slots[from.index].x + way).coerceIn(left + half, max(left + half, right - half)), Follow)
    }

    /** Lands on the tab under the finger, or goes back when [choose] is false. Returns the tab it lands on. */
    fun release(choose: Boolean): Int {
        val from = hold ?: return index
        hold = null
        bodies[from.half].relax()
        val crossing = from.half != index / DockHalf
        if (choose && !from.away) index = from.over else if (crossing) return index
        if (crossing) raise()
        travel(index, slots[index].x, Settle)
        arriving = abs(x.x - goal) >= Near
        lowering = !arriving
        return index
    }

    /** Chosen elsewhere: the pill slides there and stays a pill. */
    fun select(i: Int) {
        if (hold != null || i == index) return
        index = i
        travel(i, slots[i].x, Settle)
    }

    fun step(dt: Float): DockFrame {
        val folding = spread(dt)
        val a = x.step(goal, how, dt)
        val b = w.step(wide, Width, dt)
        if (arriving && abs(x.x - goal) < Near) {
            arriving = false
            lowering = true
        }
        raisedFor += dt
        if (lowering && raisedFor >= Hang) {
            raised = false
            lowering = false
        }
        val target = if (raised) 1f else 0f
        val c = lift.step(target, Rise, dt, Lift)
        val d = clear.step(target, if (raised) Rise else Fade, dt, 2f)
        var stretching = false
        val (first, second) = bodies.mapIndexed { half, body ->
            stretching = body.step(dt, right(half) - left(half)) || stretching
            body.plate(left(half), right(half), places.height)
        }
        // The selection moves and stretches with the glass it is on, and passes from one piece to the other smoothly.
        val across = places.across(x.x, spread.x)
        val at = lerp(first.map(x.x), second.map(x.x), across)
        val scaleX = lerp(first.scaleX, second.scaleX, across)
        val scaleY = lerp(first.scaleY, second.scaleY, across)
        val pill = places.height - 2 * places.pillInset
        // Goes on until the lens has its own shape back, or it would snap to it.
        if (raised || c || d || bending) {
            val lifted = if (raised) Lift else 0f
            bending = flex.step(dt, at, max(1f, wide + lifted), max(1f, pill + lifted))
        } else flex.reset()
        moving = folding || a || b || c || d || stretching || bending || arriving || lowering || hold != null
        return DockFrame(
            first, second,
            at + flex.drift.x * flex.width.x * scaleX, lerp(first.y, second.y, across),
            (w.x + Lift * lift.x) * flex.width.x * scaleX, (pill + Lift * lift.x) * flex.height.x * scaleY,
            across, clear.x.coerceIn(0f, 1f), lift.x, spread.x, moving,
        )
    }
}
