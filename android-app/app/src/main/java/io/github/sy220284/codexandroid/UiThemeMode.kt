package io.github.sy220284.codexandroid

/** Stored user choice; the current device configuration is a separate input. */
enum class UiThemeMode(val label: String) {
    System("跟随系统"), Light("典雅白"), Dark("深色工作台");

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        System -> systemDark
        Light -> false
        Dark -> true
    }

    companion object {
        fun restore(stored: String?, legacyDark: Boolean?): UiThemeMode =
            entries.firstOrNull { it.name == stored } ?: when (legacyDark) {
                true -> Dark
                false -> Light
                null -> System
            }
    }
}
