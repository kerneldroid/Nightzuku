package rikka.shizuku.server

import java.io.File
import moe.shizuku.starter.ArgvPayloadCodec
import moe.shizuku.starter.ArgvTrampoline
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LargeCommandTransportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `small commands bypass transport with zero I_O`() {
        val cmd = arrayOf(
            "/system/bin/app_process",
            "-Djava.class.path=/data/app/client.apk",
            "/system/bin",
            "--nice-name=test",
            "com.example.Tool",
            "--flag=short"
        )
        val prepared = LargeCommandTransport.prepare(
            cmd = cmd,
            env = null,
            managerApkPath = "/data/app/kerneldroid.nightzuku/base.apk",
            spoolDirOverride = tempFolder.root
        )
        assertArrayEquals(cmd, prepared.cmd)
        assertNull(prepared.cleanupFile)
    }

    @Test
    fun `oversized app_process command is rewritten to ArgvTrampoline and preserves full payload`() {
        val largePayload = "A".repeat(150 * 1024) // > 128 KiB Linux MAX_ARG_STRLEN
        val cmd = arrayOf(
            "/system/bin/app_process64",
            "-Djava.class.path=/data/app/client/base.apk",
            "-Xcompiler-option",
            "--debuggable",
            "/system/bin",
            "--nice-name=client:worker",
            "com.example.ClientMain",
            "--payload=$largePayload",
            "--tail=ok"
        )

        val managerApk = "/data/app/kerneldroid.nightzuku/base.apk"
        val prepared = LargeCommandTransport.prepare(
            cmd = cmd,
            env = null,
            managerApkPath = managerApk,
            spoolDirOverride = tempFolder.root
        )

        assertNotNull(prepared.cleanupFile)
        assertTrue(prepared.cleanupFile!!.exists())
        assertTrue(
            "Rewritten argv must stay tiny (< 1 KiB)",
            LargeCommandTransport.totalArgvBytes(prepared.cmd) < 1024
        )
        assertTrue(
            prepared.cmd.contains("-Djava.class.path=/data/app/client/base.apk:$managerApk")
        )
        assertTrue(prepared.cmd.contains("--nice-name=client:worker"))
        assertTrue(prepared.cmd.contains(ArgvTrampoline::class.java.name))

        val argFileOpt = prepared.cmd.single { it.startsWith(ArgvTrampoline.ARG_FILE_PREFIX) }
        val payloadPath = argFileOpt.removePrefix(ArgvTrampoline.ARG_FILE_PREFIX)

        val decoded = ArgvPayloadCodec.readAndDelete(payloadPath)
        assertEquals("com.example.ClientMain", decoded.targetClass)
        assertArrayEquals(arrayOf("--payload=$largePayload", "--tail=ok"), decoded.args)
        assertFalse("Payload file must be unlinked immediately on read", File(payloadPath).exists())
    }

    @Test
    fun `oversized sh -c script is materialized to temp script file`() {
        val hugeScript = "echo " + "x".repeat(140 * 1024)
        val cmd = arrayOf("/system/bin/sh", "-c", hugeScript)

        val prepared = LargeCommandTransport.prepare(
            cmd = cmd,
            env = null,
            managerApkPath = "/data/app/kerneldroid.nightzuku/base.apk",
            spoolDirOverride = tempFolder.root
        )

        assertNotNull(prepared.cleanupFile)
        val scriptPath = prepared.cleanupFile!!.absolutePath
        assertEquals("/system/bin/sh", prepared.cmd[0])
        assertEquals(scriptPath, prepared.cmd[1])
        val escapedPath = scriptPath.replace("'", "'\\''")
        val expectedHeader = "rm -f -- '$escapedPath' >/dev/null 2>&1 || true\n"
        val content = prepared.cleanupFile!!.readText()
        assertTrue("Script must start with self-unlink header", content.startsWith(expectedHeader))
        assertEquals(expectedHeader + hugeScript, content)

        prepared.cleanup()
        assertFalse(prepared.cleanupFile!!.exists())
    }

    @Test
    fun `oversized sh -c with positional args preserves arg0 and positional parameters`() {
        val hugeScript = "echo \"\$0:\$1:\$2\" #" + "y".repeat(140 * 1024)
        val cmd = arrayOf("/system/bin/sh", "-c", hugeScript, "my-script", "first-arg", "second-arg")

        val prepared = LargeCommandTransport.prepare(
            cmd = cmd,
            env = null,
            managerApkPath = "/data/app/kerneldroid.nightzuku/base.apk",
            spoolDirOverride = tempFolder.root
        )

        assertNotNull(prepared.cleanupFile)
        val scriptPath = prepared.cleanupFile!!.absolutePath
        assertArrayEquals(
            arrayOf(
                "/system/bin/sh",
                "-c",
                "__nz_s=\$1; shift; . \"\$__nz_s\"",
                "my-script",
                scriptPath,
                "first-arg",
                "second-arg"
            ),
            prepared.cmd
        )
        val escapedPath = scriptPath.replace("'", "'\\''")
        val expectedHeader = "unset __nz_s; rm -f -- '$escapedPath' >/dev/null 2>&1 || true\n"
        assertEquals(expectedHeader + hugeScript, prepared.cleanupFile!!.readText())

        prepared.cleanup()
        assertFalse(prepared.cleanupFile!!.exists())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `payload exceeding MAX_EXTENDED_CMD_BYTES is rejected`() {
        val tooBig = "Z".repeat(LargeCommandTransport.MAX_EXTENDED_CMD_BYTES + 1024)
        LargeCommandTransport.prepare(
            cmd = arrayOf("/system/bin/app_process", "/system/bin", "com.example.Main", tooBig),
            env = null,
            managerApkPath = "/data/app/kerneldroid.nightzuku/base.apk",
            spoolDirOverride = tempFolder.root
        )
    }

    @Test
    fun `isOneUiProps detects Samsung One UI framework properties without false positives`() {
        assertFalse(LargeCommandTransport.isOneUiProps(null, null, null))
        assertFalse(LargeCommandTransport.isOneUiProps("", "0", "invalid"))
        assertTrue(LargeCommandTransport.isOneUiProps("60100", null, null))
        assertTrue(LargeCommandTransport.isOneUiProps(null, "120100", null))
        assertTrue(LargeCommandTransport.isOneUiProps(null, null, "3001"))
    }

    @Test
    fun `scrcpy-length app_process command stays untouched on non-One UI and compacts under 200 bytes on One UI`() {
        val scrcpyCmd = arrayOf(
            "app_process",
            "/",
            "com.genymobile.scrcpy.Server",
            "5.0.1",
            "scid=1ca3fe48",
            "log_level=debug",
            "video_bit_rate=40000000",
            "max_fps=15",
            "video_codec=h264",
            "stay_awake=false",
            "power_off_on_close=false",
            "tunnel_forward=true",
            "send_device_meta=true",
            "send_stream_meta=true",
            "send_frame_meta=true",
            "send_dummy_byte=true",
            "display_id=0",
            "clipboard_autosync=false",
            "cleanup=false",
            "video_encoder=OMX.Exynos.AVC.Encoder",
            "audio=false"
        )
        val env = arrayOf("CLASSPATH=/data/local/tmp/scrcpy-server.jar")
        val managerApk = "/data/app/~~abc==/kerneldroid.nightzuku-xyz==/base.apk"
        assertTrue("Fixture must exceed Samsung 256-byte threshold", LargeCommandTransport.totalArgvBytes(scrcpyCmd) > 256)

        val nonOneUi = LargeCommandTransport.prepare(
            cmd = scrcpyCmd,
            env = env,
            managerApkPath = managerApk,
            spoolDirOverride = tempFolder.root,
            compactAppProcessArgv = false
        )
        assertArrayEquals(scrcpyCmd, nonOneUi.cmd)
        assertArrayEquals(env, nonOneUi.env)
        assertNull(nonOneUi.cleanupFile)

        val oneUi = LargeCommandTransport.prepare(
            cmd = scrcpyCmd,
            env = env,
            managerApkPath = managerApk,
            spoolDirOverride = tempFolder.root,
            compactAppProcessArgv = true
        )
        assertNotNull(oneUi.cleanupFile)
        assertTrue(
            "Compact One UI argv must stay well under 256 bytes (got ${LargeCommandTransport.totalArgvBytes(oneUi.cmd)})",
            LargeCommandTransport.totalArgvBytes(oneUi.cmd) <= LargeCommandTransport.ONEUI_SAFE_APP_PROCESS_ARGV_BYTES
        )
        assertArrayEquals(
            arrayOf("app_process", "/", ArgvTrampoline::class.java.name),
            oneUi.cmd
        )

        val envMap = oneUi.env!!.associate { entry ->
            val eq = entry.indexOf('=')
            entry.substring(0, eq) to entry.substring(eq + 1)
        }
        assertEquals("/data/local/tmp/scrcpy-server.jar:$managerApk", envMap["CLASSPATH"])
        val payloadPath = envMap[ArgvTrampoline.ARG_FILE_ENV]
        assertNotNull(payloadPath)

        val decoded = ArgvPayloadCodec.readAndDelete(payloadPath!!)
        assertEquals("com.genymobile.scrcpy.Server", decoded.targetClass)
        assertArrayEquals(scrcpyCmd.copyOfRange(3, scrcpyCmd.size), decoded.args)
        assertFalse(File(payloadPath).exists())
    }

    @Test
    fun `One UI moves -Djava_class_path to CLASSPATH without trampoline when resulting argv fits`() {
        val longApk = "/data/app/~~abcdefghijklmnopqrstuvwxyz==/com.example.client-1234567890abcdef==/base.apk"
        val cmd = arrayOf(
            "/system/bin/app_process",
            "-Djava.class.path=$longApk",
            "/system/bin",
            "--nice-name=client:tool",
            "com.example.client.Tool",
            "--mode=fast"
        )
        assertTrue(LargeCommandTransport.totalArgvBytes(cmd) > LargeCommandTransport.ONEUI_SAFE_APP_PROCESS_ARGV_BYTES)

        val prepared = LargeCommandTransport.prepare(
            cmd = cmd,
            env = arrayOf("EXISTING=1"),
            managerApkPath = "/data/app/kerneldroid.nightzuku/base.apk",
            spoolDirOverride = tempFolder.root,
            compactAppProcessArgv = true
        )

        assertNull("No spool file needed when moving CLASSPATH alone fits", prepared.cleanupFile)
        assertTrue(
            LargeCommandTransport.totalArgvBytes(prepared.cmd) <= LargeCommandTransport.ONEUI_SAFE_APP_PROCESS_ARGV_BYTES
        )
        assertArrayEquals(
            arrayOf("/system/bin/app_process", "/system/bin", "--nice-name=client:tool", "com.example.client.Tool", "--mode=fast"),
            prepared.cmd
        )
        val preparedEnv = requireNotNull(prepared.env)
        assertTrue(preparedEnv.contains("EXISTING=1"))
        assertTrue(preparedEnv.contains("CLASSPATH=$longApk"))
    }

    @Test
    fun `One UI compact mode does not rewrite short shell commands`() {
        val cmd = arrayOf("/system/bin/sh", "-c", "echo " + "x".repeat(300))
        val prepared = LargeCommandTransport.prepare(
            cmd = cmd,
            env = null,
            managerApkPath = "/data/app/kerneldroid.nightzuku/base.apk",
            spoolDirOverride = tempFolder.root,
            compactAppProcessArgv = true
        )
        assertArrayEquals(cmd, prepared.cmd)
        assertNull(prepared.cleanupFile)
    }
}
