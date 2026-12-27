package app.zerodb.player

enum class ThemeMode {
    System, Light, Dark;

    fun isDark(systemDark: Boolean) = when (this) {
        System -> systemDark
        Light -> false
        Dark -> true
    }

    companion object {
        fun restore(saved: String?) = entries.firstOrNull { it.name == saved } ?: System
    }
}
