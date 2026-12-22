package rikka.shizuku.server

import android.os.Build
import android.system.Os
import java.io.FileDescriptor
import java.io.IOException

/** fcntlInt existed before it entered the public SDK at API 30. Fail closed if unavailable. */
internal object PipeFlags {
    private val legacyFcntl by lazy {
        Os::class.java.getMethod("fcntlInt", FileDescriptor::class.java, Integer.TYPE, Integer.TYPE)
    }

    fun apply(fd: FileDescriptor, command: Int, value: Int): Int {
        if (Build.VERSION.SDK_INT >= 30) return Os.fcntlInt(fd, command, value)
        return try {
            legacyFcntl.invoke(null, fd, command, value) as Int
        } catch (e: ReflectiveOperationException) {
            throw IOException("Unable to configure pipe descriptor", e)
        }
    }
}
