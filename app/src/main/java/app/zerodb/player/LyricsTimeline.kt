package app.zerodb.player

import kotlin.math.abs

/** An instrumental break: three dots that fill one after another until the next line. */
internal const val BREAK_TEXT = "• • •"

/** Shorter than this is just a pause between lines. */
private const val BREAK_MIN_MS = 5_000L

/** The same when the end of singing is only estimated. */
private const val BREAK_MIN_GUESS_MS = 7_000L

/** While the song goes from [startMs] to [endMs], the letters [from]..[to] of the line are filled, spaces not counted. */
internal data class FillSpan(val startMs: Long, val endMs: Long, val from: Int, val to: Int)

/** A line on the screen: a sung one or the dots of a break. */
internal data class ShownLine(val startMs: Long, val text: String, val spans: List<FillSpan>) {
    /** How far the line is filled at the song time [atMs]; [place] tells where its first n letters end. */
    fun fill(atMs: Long, place: (Int) -> Float): Float {
        val span = spans.lastOrNull { it.startMs <= atMs } ?: return 0f
        val from = place(span.from)
        val part = if (atMs >= span.endMs) 1f else (atMs - span.startMs).toFloat() / (span.endMs - span.startMs)
        return from + (place(span.to) - from) * part
    }
}

/** Half of the time over which the fill is averaged. */
private const val FILL_BLEND_MS = 60L
private const val FILL_SAMPLES = 8

/** [ShownLine.fill] without sudden starts and stops: words differ in pace, and some have no length at all. */
internal fun ShownLine.smoothFill(atMs: Long, place: (Int) -> Float): Float {
    var sum = 0f
    for (sample in 0..FILL_SAMPLES) sum += fill(atMs - FILL_BLEND_MS + 2 * FILL_BLEND_MS * sample / FILL_SAMPLES, place)
    return sum / (FILL_SAMPLES + 1)
}

/** Further off than this is a jump in the song, not an error of the clock. */
private const val CLOCK_JUMP_MS = 400.0
private const val CLOCK_CATCH_UP_MS = 500.0

/**
 * The song time between the reports of the player. They come from another thread with an error of tens of
 * milliseconds that changes every few seconds, so the clock runs by itself and only leans towards them.
 */
internal class LyricsClock(start: Long) {
    private var at = start.toDouble()
    val now get() = at.toLong()

    fun advance(elapsedMs: Double, speed: Float, reportedMs: Long) {
        val next = at + elapsedMs * speed
        val error = reportedMs - next
        if (abs(error) >= CLOCK_JUMP_MS) at = reportedMs.toDouble()
        else at = maxOf(at, next + error * minOf(1.0, elapsedMs / CLOCK_CATCH_UP_MS))
    }
}

internal fun letters(text: String) = text.count { !it.isWhitespace() }

/** The song time by which lines are chosen and filled; a positive offset shows the lyrics earlier. */
internal fun lyricsTime(positionMs: Long, offsetMs: Long) = (positionMs + offsetMs).coerceAtLeast(0L)

/** The position in the track where the line sounds, for a tap on it. */
internal fun lyricSeekPosition(line: ShownLine, offsetMs: Long, durationMs: Long) =
    (line.startMs - offsetMs).coerceIn(0L, if (durationMs > 0) durationMs else Long.MAX_VALUE)

/** The last line that has started by [timeMs]; -1 before the first one. */
internal fun activeLyricIndex(lines: List<ShownLine>, timeMs: Long): Int {
    val found = lines.binarySearch { if (it.startMs <= timeMs) -1 else 1 }
    return -found - 2
}

private fun breakLine(startMs: Long, endMs: Long): ShownLine {
    fun at(dot: Int) = startMs + (endMs - startMs) * dot / 3
    return ShownLine(startMs, BREAK_TEXT, List(3) { FillSpan(at(it), at(it + 1), it, it + 1) })
}

private fun sungLine(line: LrcLine, sungUntilMs: Long): ShownLine {
    val end = sungUntilMs.coerceAtLeast(line.timeMs + 1)
    val text = line.text.trim()
    if (line.words.isEmpty()) return ShownLine(line.timeMs, text, listOf(FillSpan(line.timeMs, end, 0, letters(text))))
    var clock = line.timeMs
    var from = 0
    return ShownLine(line.timeMs, text, line.words.mapIndexed { index, word ->
        // Time only goes forward and stays inside the line, whatever the tags say.
        val start = word.startMs.coerceIn(clock, end)
        clock = (word.endMs ?: line.words.getOrNull(index + 1)?.startMs ?: end).coerceIn(start, end)
        val to = from + letters(word.text)
        FillSpan(start, clock, from, to).also { from = to }
    })
}

/**
 * Lines to show, as on the desktop (`timeline` in `crates/app-slint/src/lyrics.rs`): the sung ones and, between them,
 * dots for the breaks, the intro and the outro. A break is marked by an empty line, seen from the end of the last word
 * or estimated from the pace of the song.
 */
internal fun lyricsTimeline(lines: List<LrcLine>, durationMs: Long): List<ShownLine> {
    val first = lines.firstOrNull { it.text.isNotBlank() } ?: return emptyList()
    // Usual time of one letter: the median over the lines that are followed by another one at once.
    val paces = lines.zipWithNext().filter { (line, next) -> line.text.isNotBlank() && next.text.isNotBlank() }
        .map { (line, next) -> (next.timeMs - line.timeMs) / letters(line.text) }.sorted()
    val pace = (paces.getOrNull(paces.size / 2) ?: 100L).coerceIn(40L, 200L)

    val out = ArrayList<ShownLine>(lines.size + 4)
    if (first.timeMs >= BREAK_MIN_MS) out += breakLine(0L, first.timeMs)
    lines.forEachIndexed { index, line ->
        if (line.text.isBlank()) return@forEachIndexed
        val rest = lines.subList(index + 1, lines.size)
        // The next sung line, or the end of the track after the last one.
        val next = rest.firstOrNull { it.text.isNotBlank() }?.timeMs ?: durationMs.takeIf { it > line.timeMs }
        val last = line.words.lastOrNull()
        val known = last?.endMs ?: rest.firstOrNull()?.takeIf { it.text.isBlank() }?.timeMs
        val guess = maxOf(last?.startMs ?: 0L, line.timeMs) + letters(last?.text ?: line.text) * pace * 5 / 4 + 400L
        val end = (known ?: guess).coerceIn(line.timeMs, next ?: Long.MAX_VALUE)
        out += sungLine(line, end)
        if (next != null && next - end >= if (known != null) BREAK_MIN_MS else BREAK_MIN_GUESS_MS) out += breakLine(end, next)
    }
    return out
}
