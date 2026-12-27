package app.zerodb.player

/** Kinds of recordings that only some listeners want in place of the song itself. */
internal enum class TrackVersion(private val inside: Regex?, private val anywhere: Regex? = null) {
    Karaoke(null, Regex("karaoke|カラオケ|歌っちゃ王|原曲歌手|originally performed|in the style of|made famous|tribute to|backing track")),
    Speed(Regex("sped up|speed up|slowed|reverb|nightcore|daycore|8d audio|\\b8d\\b"), Regex("\\b(super|ultra)? ?slowed\\b|\\bsped up\\b|nightcore")),
    Cover(Regex("\\bcover\\b|歌ってみた|cover version")),
    Live(Regex("\\blive\\b|concert|unplugged|\\bliveshow\\b")),
    Remix(Regex("\\bremix\\b|\\bbootleg\\b|\\bflip\\b|\\bmashup\\b|\\bvip\\b")),
    Instrumental(Regex("instrumental|off vocal|inst\\.")),
    Medley(Regex("medley|megamix|full album|\\bmix\\b"));

    fun matches(notes: String, all: String) = inside?.containsMatchIn(notes) == true || anywhere?.containsMatchIn(all) == true
}

private val brackets = Regex("[(\\[（【][^)\\]）】]*[)\\]）】]?")

/** Only notes to a title count, so "Cover Me" and "Live Forever" stay songs. */
internal fun trackVersions(title: String, artist: String): Set<TrackVersion> {
    val all = "$title $artist".lowercase()
    val notes = (brackets.findAll(title).map { it.value } + title.split(" - ").drop(1)).joinToString(" ").lowercase()
    return TrackVersion.entries.filterTo(HashSet()) { it.matches(notes, all) }
}

/** The song behind all its versions, so that a slowed copy does not follow the original. */
internal fun baseSong(title: String, artist: String): SongKey {
    val bare = title.replace(brackets, " ").trim().ifEmpty { title }
    return songKey(bare.split(" - ").first().trim().ifEmpty { bare }, artist)
}

/** YouTube Music writes Japanese and Korean titles as "original - romanized": either half names the song. */
internal fun songForms(title: String, artist: String): Set<SongKey> {
    val bare = title.replace(brackets, " ").trim().ifEmpty { title }
    return (listOf(title, bare) + bare.split(" - ")).filter { it.isNotBlank() }.mapTo(HashSet()) { songKey(it, artist) }
}

/** Not a sketch, an intro or an hour long set. An unknown length passes. */
internal fun Track.hasSongLength() = duration <= 0 || duration in 60_000L..900_000L
