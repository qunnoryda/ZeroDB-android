package app.zerodb.player

import kotlinx.serialization.json.*
import org.snakeyaml.engine.v2.api.ConstructNode
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import org.snakeyaml.engine.v2.nodes.Tag
import org.snakeyaml.engine.v2.schema.FailsafeSchema

/*
 * Words of a song by time, as on the desktop (`crates/metadata/src/words.rs`). Inside the app such a text is extended
 * LRC: `[00:27.395]<00:27.395>I <00:27.549>been <00:27.740>`. A tag before a word is its start, a tag without a word is
 * the end of the previous one. The formats of the services are turned into it: Lyricsfile (LRCLIB) and YRC (NetEase).
 */

/** A word or a syllable with the space after it. Without [endMs] it sounds until the next one. */
data class LrcWord(val startMs: Long, val endMs: Long?, val text: String)

/** Splits a line by its `<mm:ss.xxx>` tags; a line without them has no words and stays as it is. */
internal fun parseLrcWords(content: String, lineMs: Long): Pair<String, List<LrcWord>> {
    val words = ArrayList<LrcWord>()
    val chunk = StringBuilder()
    var start = lineMs
    var tagged = false
    var at = 0
    while (true) {
        val open = content.indexOf('<', at)
        if (open < 0) break
        val close = content.indexOf('>', open)
        val stamp = if (close < 0) null else parseLrcTimestamp(content.substring(open + 1, close))
        if (stamp == null) {
            // Just a "<" in the text.
            chunk.append(content, at, open + 1)
            at = open + 1
            continue
        }
        chunk.append(content, at, open)
        words.addWord(start, stamp, chunk.toString())
        chunk.clear()
        tagged = true
        start = stamp
        at = close + 1
    }
    chunk.append(content, at, content.length)
    if (!tagged) return content to emptyList()
    words.addWord(start, null, chunk.toString())
    return words.joinToString("") { it.text }.trim() to words
}

private fun MutableList<LrcWord>.addWord(startMs: Long, endMs: Long?, text: String) {
    if (text.isNotBlank()) add(LrcWord(startMs, endMs?.coerceAtLeast(startMs), text))
    // A separate space belongs to the word before it.
    else if (isNotEmpty()) this[lastIndex] = last().let { it.copy(text = it.text + text) }
}

/** At least one line is timed inside, not only as a whole. */
internal fun List<LrcLine>.haveWords() = any { it.words.size > 1 }

internal fun List<LrcLine>.toLrc(): String = buildString {
    fun stamp(ms: Long) {
        append((ms / 60_000).toString().padStart(2, '0')).append(':')
        append((ms / 1_000 % 60).toString().padStart(2, '0')).append('.')
        append((ms % 1_000).toString().padStart(3, '0'))
    }
    for (line in this@toLrc) {
        append('[')
        stamp(line.timeMs)
        append(']')
        if (line.words.isEmpty()) append(line.text)
        line.words.forEachIndexed { index, word ->
            append('<')
            stamp(word.startMs)
            append('>').append(word.text)
            if (word.endMs != null && line.words.getOrNull(index + 1)?.startMs != word.endMs) {
                append('<')
                stamp(word.endMs)
                append('>')
            }
        }
        append('\n')
    }
}

// Every scalar stays text: a sung "no" or "1.10" must not become a boolean or a number.
private val lyricsfileSettings by lazy {
    // The schema knows no null, and an empty file is one.
    LoadSettings.builder().setSchema(FailsafeSchema()).setTagConstructors(mapOf(Tag.NULL to ConstructNode { null })).build()
}

/** Lyricsfile (YAML) of LRCLIB; null when it cannot be read or has no words. */
internal fun parseLyricsfile(yaml: String): List<LrcLine>? {
    val file = try {
        Load(lyricsfileSettings).loadFromString(yaml) as? Map<*, *>
    } catch (_: YamlEngineException) {
        null
    } ?: return null
    fun Map<*, *>.string(name: String) = (this[name] as? String).orEmpty().replace('\r', ' ').replace('\n', ' ')
    fun Map<*, *>.time(name: String) = (this[name] as? String)?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
    fun Map<*, *>.items(name: String) = (this[name] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
    return file.items("lines").mapNotNull { line ->
        val sung = line.items("words")
        val time = line.time("start_ms") ?: sung.firstOrNull()?.time("start_ms") ?: return@mapNotNull null
        val text = line.string("text").trim()
        val end = line.time("end_ms")
        val words = sung.mapNotNull { word ->
            val start = word.time("start_ms") ?: return@mapNotNull null
            LrcWord(start, word.time("end_ms"), word.string("text")).takeIf { it.text.isNotBlank() }
        }
        LrcLine(time, text, when {
            words.isNotEmpty() -> restoreSpaces(text, words)
            // The end of the line is known, so the whole line is one "word".
            end != null && text.isNotEmpty() -> listOf(LrcWord(time, end, text))
            else -> emptyList()
        })
    }.sortedBy { it.timeMs }.takeIf { it.haveWords() }
}

/** Words may come without spaces ("I", "been"): take them from the whole line, or put them if the letters differ. */
private fun restoreSpaces(line: String, words: List<LrcWord>): List<LrcWord> {
    val joined = words.joinToString("") { it.text }
    if (joined.filterNot(Char::isWhitespace) == line.filterNot(Char::isWhitespace)) {
        var at = 0
        return words.map { word ->
            val from = at
            var left = letters(word.text)
            while (at < line.length && (left > 0 || line[at].isWhitespace())) {
                if (!line[at].isWhitespace()) left--
                at++
            }
            word.copy(text = line.substring(from, at))
        }
    }
    return if (words.size > 1 && joined.trim().none(Char::isWhitespace)) words.map { it.copy(text = it.text + " ") } else words
}

private val yrcTag = Regex("""\((\d{1,12}),(\d{1,12}),[^)]*\)""")
private val yrcLine = Regex("""\[(\d{1,12})(?:,[^\]]*)?](.*)""")

/** YRC of NetEase: `[start,length](start,length,0)word(…)word`; the JSON lines about the authors are skipped. */
internal fun parseYrc(yrc: String): List<LrcLine>? = yrc.lineSequence().mapNotNull { raw ->
    val (start, rest) = yrcLine.matchEntire(raw.trim())?.destructured ?: return@mapNotNull null
    val tags = yrcTag.findAll(rest).toList()
    val words = ArrayList<LrcWord>(tags.size)
    tags.forEachIndexed { index, tag ->
        val from = tag.groupValues[1].toLong()
        val end = tags.getOrNull(index + 1)?.range?.first ?: rest.length
        words.addWord(from, from + tag.groupValues[2].toLong(), rest.substring(tag.range.last + 1, end))
    }
    if (words.isEmpty()) null else LrcLine(start.toLong(), words.joinToString("") { it.text }.trim(), words)
}.sortedBy { it.timeMs }.toList().withoutCredits().takeIf { it.haveWords() }

/** The opening lines of NetEase name the authors ("作词 : …"); a text without them is left alone. */
internal fun List<LrcLine>.withoutCredits(): List<LrcLine> {
    val sung = indexOfFirst { it.text.isNotBlank() && !isCredit(it.text) }.let { if (it < 0) size else it }
    return if (take(sung).any { it.text.isNotBlank() }) drop(sung) else this
}

/** Two or more hieroglyphs before a colon; a single one ("男：") marks the part of a singer. */
private fun isCredit(text: String): Boolean {
    val colon = text.indexOfFirst { it == ':' || it == '：' }
    val role = if (colon < 0) return false else text.substring(0, colon).trim()
    return role.length in 2..12 && role.all { it in '\u4E00'..'\u9FFF' || it == '/' || it == ' ' }
}
