package moe.shizuku.manager

import moe.shizuku.manager.utils.MultiLocaleEntity

object Helps {

    const val GITHUB_REPO_URL = "https://github.com/kerneldroid/Nightzuku"
    const val GITHUB_ISSUES_URL = "https://github.com/kerneldroid/Nightzuku/issues"
    const val GITHUB_WIKI_URL = "https://github.com/kerneldroid/Nightzuku/wiki"

    @JvmField
    val ADB = MultiLocaleEntity()

    @JvmField
    val ADB_ANDROID11 = MultiLocaleEntity()

    @JvmField
    val APPS = MultiLocaleEntity()

    @JvmField
    val HOME = MultiLocaleEntity()

    @JvmField
    val DOWNLOAD = MultiLocaleEntity()

    @JvmField
    val SUI = MultiLocaleEntity()

    @JvmField
    val RISH = MultiLocaleEntity()

    @JvmField
    val ADB_PERMISSION = MultiLocaleEntity()

    init {
        ADB.put("en", "$GITHUB_WIKI_URL/Getting-Started#adb-from-a-computer")
        ADB_ANDROID11.put("en", "$GITHUB_WIKI_URL/Getting-Started#wireless-debugging-on-android-11-or-later")
        APPS.put("en", "$GITHUB_WIKI_URL/App-Access")
        HOME.put("en", GITHUB_WIKI_URL)
        DOWNLOAD.put("en", "$GITHUB_REPO_URL/releases")
        ADB_PERMISSION.put("en", "$GITHUB_WIKI_URL/Troubleshooting")
        SUI.put("en", "https://github.com/RikkaApps/Sui")
        RISH.put("en", "$GITHUB_WIKI_URL/App-Access")
    }
}
