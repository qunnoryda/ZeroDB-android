package app.zerodb.player

internal class CompletedDownloads(initial: Map<String, Set<String>>) {
    private val byRoot = initial.toMutableMap()
    val tracks: Map<String, Set<String>> get() = byRoot
    private val references = mutableMapOf<String, Int>()

    init {
        byRoot.values.forEach(::addReferences)
    }

    val protectedParts: Set<String> get() = references.keys

    private fun addReferences(parts: Set<String>) {
        for (part in parts) references[part] = (references[part] ?: 0) + 1
    }

    fun replace(root: String, parts: Set<String>): Set<String> {
        val previous = byRoot.put(root, parts).orEmpty()
        addReferences(parts - previous)
        return removeReferences(previous - parts)
    }

    fun remove(root: String): Set<String> = removeReferences(byRoot.remove(root).orEmpty())

    private fun removeReferences(parts: Set<String>): Set<String> = buildSet {
        for (part in parts) {
            val count = references.getValue(part)
            if (count == 1) {
                references.remove(part)
                add(part)
            } else {
                references[part] = count - 1
            }
        }
    }
}
