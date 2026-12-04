package moe.shizuku.manager.starter

import moe.shizuku.manager.application
import moe.shizuku.manager.utils.UserHandleCompat
import java.io.File

object Starter {

    private val starterFile = File(application.applicationInfo.nativeLibraryDir, "libshizuku.so")

    private val userId = UserHandleCompat.myUserId()
    val userCommand: String = starterFile.absolutePath +
        if (userId == 0) "" else " --manager-user=$userId"

    val adbCommand = "adb shell $userCommand"

    val internalCommand = "$userCommand --apk=${application.applicationInfo.sourceDir}"
}
