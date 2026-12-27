package app.zerodb.player

import kotlin.math.abs

/** What is known about a song, here or in a catalog. [durationMs] is 0 when it is unknown. */
internal data class SongName(val title: String, val artist: String, val durationMs: Long = 0, val isrc: String = "")

// The rules are those of the desktop (`crates/metadata/src/matching.rs`): title .45, artist .35, length .20.
private const val SURE = .85f
/** Without a length on one of the sides a perfect match gets .80. */
private const val SURE_WITHOUT_LENGTH = .75f
private const val OTHER_VERSION = .45f
private const val SAME_LENGTH_MS = 2_000f
private const val OTHER_LENGTH_MS = 15_000f

/** Kinds of versions told by brackets or after a dash. A remaster is the same recording. */
private val versionWords = listOf(
    listOf("live"), listOf("remix", "rmx"), listOf("acoustic"), listOf("radio edit", "radio version", "radio mix"),
    listOf("instrumental"), listOf("extended"), listOf("demo"), listOf("karaoke"), listOf("cover"),
)
private val remasterWords = listOf("remaster", "remastered", "remastering")

private const val ACCENTED = "àáâãäåçèéêëìíîïñòóôõöøùúûüýÿ"
private const val PLAIN = "aaaaaaceeeeiiiinoooooouuuuyy"
private val guest = Regex("(?<![a-z0-9])(?:featuring |feat\\.|feat |ft\\.|ft )")

/** Small letters without accents, punctuation and guests. */
internal fun plainName(text: String): String {
    val lower = text.lowercase()
    val base = guest.find(lower)?.let { lower.take(it.range.first).trimEnd(' ', '(', '[', '-') } ?: lower
    return buildString {
        for (letter in base) when {
            letter == 'ß' -> append("ss")
            letter in "'’`" -> Unit
            letter in ACCENTED -> append(PLAIN[ACCENTED.indexOf(letter)])
            letter.isLetterOrDigit() -> append(letter)
            else -> append(' ')
        }
    }.split(' ').filter(String::isNotEmpty).joinToString(" ")
}

private fun String.hasPhrase(phrase: String) = " $phrase " in " $this "

private val brackets = Regex("\\(([^)]*)\\)|\\[([^]]*)]")

/** The kinds of version in the brackets and after the dashes of a title: "Live and Let Die" is none. */
internal fun versions(title: String): Set<Int> {
    val parts = brackets.findAll(title).map { it.value.substring(1, it.value.length - 1) } + title.split(" - ").drop(1)
    return parts.map(::plainName).flatMapTo(HashSet()) { part ->
        versionWords.indices.filter { kind -> versionWords[kind].any(part::hasPhrase) }
    }
}

/** The title without what only names a version. */
internal fun withoutVersion(title: String): String {
    fun names(part: String) = plainName(part).let { name -> (versionWords.flatten() + remasterWords).any(name::hasPhrase) }
    val pieces = brackets.replace(title) { if (names(it.value.substring(1, it.value.length - 1))) "" else it.value }.split(" - ")
    return (pieces.take(1) + pieces.drop(1).filterNot(::names)).joinToString(" - ").trim()
}

/** 1 for the same text, 0 for nothing in common: the share of letters that need no edit. */
internal fun similarity(a: String, b: String): Float {
    if (a.isEmpty() || b.isEmpty()) return 0f
    var row = IntArray(b.length + 1) { it }
    for (i in a.indices) {
        val next = IntArray(b.length + 1)
        next[0] = i + 1
        for (j in b.indices) next[j + 1] = minOf(row[j + 1] + 1, next[j] + 1, row[j] + if (a[i] == b[j]) 0 else 1)
        row = next
    }
    return 1f - row[b.length].toFloat() / maxOf(a.length, b.length)
}

/** How much two names look like the same recording, 0..1. */
internal fun matchScore(song: SongName, found: SongName): Float {
    val title = similarity(plainName(withoutVersion(song.title)), plainName(withoutVersion(found.title)))
    val artist = similarity(plainName(song.artist), plainName(found.artist))
    val length = if (song.durationMs <= 0 || found.durationMs <= 0) 0f
        else ((OTHER_LENGTH_MS - abs(song.durationMs - found.durationMs)) / (OTHER_LENGTH_MS - SAME_LENGTH_MS)).coerceIn(0f, 1f)
    val score = .45f * title + .35f * artist + .20f * length
    return (if (versions(song.title) == versions(found.title)) score else score - OTHER_VERSION).coerceIn(0f, 1f)
}

/** The best of [found] that is surely the same song. */
internal fun <T> surest(song: SongName, found: List<T>, name: (T) -> SongName): T? {
    fun code(isrc: String) = isrc.filter(Char::isLetterOrDigit).uppercase()
    return found.map { row ->
        val other = name(row)
        val lengths = song.durationMs > 0 && other.durationMs > 0
        val same = lengths && code(song.isrc).let { it.isNotEmpty() && it == code(other.isrc) } &&
            abs(song.durationMs - other.durationMs) <= OTHER_LENGTH_MS
        // Rounding must not turn away a score that is exactly at the limit.
        Triple(row, if (same) 1f else matchScore(song, other), if (lengths) SURE else SURE_WITHOUT_LENGTH)
    }.filter { (_, score, limit) -> score >= limit - 1e-4f }.maxByOrNull { it.second }?.first
}

/** Brackets with one of these say nothing about the song itself. */
private val noise = listOf(
    "official video", "official music video", "official audio", "official lyric video", "lyric video", "lyrics", "lyric",
    "audio", "visualizer", "visualiser", "original version", "original mix", "remastered", "remaster", "hd", "hq",
    "explicit", "feat", "ft", "featuring", "prod", "free download", "free dl", "out now", "premiere", "official",
    "music video", "mv", "4k",
    // Remakes of uploaders: the cover is the one of the original.
    "slowed", "sped up", "speed up", "reverb", "bass boosted", "8d", "nightcore", "unreleased", "leak", "snippet",
)
private val notLetters = Regex("[^\\p{L}\\p{N}]+")
private val dash = Regex(" [-–—] ")
private val withGuest = Regex(" (?:feat\\.|feat |ft\\.|ft |featuring |w/ )", RegexOption.IGNORE_CASE)
private val accountSuffix = Regex("(?i)(?<=.)(?:\\(official\\)|\\[official]|official|vevo)$")
private val nameless = setOf("<unknown>", "unknown artist", "неизвестный исполнитель")

private fun cleanPiece(text: String): String {
    val head = withGuest.find(text)?.let { text.take(it.range.first) } ?: text
    return head.split(Regex("\\s+")).filter(String::isNotEmpty).joinToString(" ")
        .trim { it.isWhitespace() || it in "\"'`“”„«»‘’" || (!it.isLetterOrDigit() && it.code > 127 && it !in "¡¿") }
}

private fun cleanArtist(artist: String): String {
    val name = artist.trim()
    if (name.lowercase() in nameless) return ""
    val account = name.removeSuffix(" - Topic").removeSuffix(" – Topic").replace('_', ' ').trim()
    val short = accountSuffix.replace(account, "").trimEnd(' ', '.', '-', '|')
    return cleanPiece(short.ifEmpty { account })
}

/**
 * Pairs to ask the catalogs about, as `title_artist_variants` on the desktop: uploads are called "Artist - Title
 * (Official Video)" by an account that is not the artist. Nothing without an artist.
 */
internal fun SongName.variants(): List<SongName> {
    val base = brackets.replace(title.substringBefore('|')) { group ->
        val words = " " + group.value.lowercase().split(notLetters).filter(String::isNotEmpty).joinToString(" ") + " "
        if (noise.any { " $it " in words }) "" else group.value
    }.trim()
    val author = cleanArtist(artist)
    val parts = dash.find(base)?.let { cleanPiece(base.take(it.range.first)) to cleanPiece(base.substring(it.range.last + 1)) }
        ?.takeIf { it.first.isNotEmpty() && it.second.isNotEmpty() }
    val pairs = buildList {
        if (parts != null) {
            if (author.isEmpty()) {
                add(parts.second to parts.first)
                add(parts)
            } else {
                add(parts)
                add(parts.second to parts.first)
            }
        }
        if (author.isNotEmpty()) add(cleanPiece(base).ifEmpty { title.trim() } to author)
    }
    return pairs.filter { it.first.isNotEmpty() }.distinct().map { (title, artist) -> copy(title = title, artist = artist) }
}
