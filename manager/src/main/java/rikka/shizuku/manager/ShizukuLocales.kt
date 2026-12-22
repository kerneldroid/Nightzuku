package rikka.shizuku.manager

internal object ShizukuLocales {
    const val SYSTEM = "SYSTEM"

    // Only advertise translations shipped by the manager, not dependency resources.
    val languages = listOf("en", "ru", "uk", "zh-CN", "zh-HK", "zh-TW")

    fun selection(savedTag: String?): String = languages.firstOrNull {
        it.equals(savedTag, ignoreCase = true)
    } ?: SYSTEM
}
