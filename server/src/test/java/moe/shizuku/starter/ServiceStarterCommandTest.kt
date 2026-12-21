package moe.shizuku.starter

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServiceStarterCommandTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun captureArgv(
        className: String,
        processSuffix: String,
        signers: Set<String> = setOf("aa11", "bb22"),
        debug: Boolean = false,
        managerPackage: String = "kerneldroid.nightzuku"
    ): List<String> {
        val argvFile = File(tempFolder.root, "captured_argv.bin")
        val fakeAppProcess = File(tempFolder.root, "fake_app_process").apply {
            writeText("#!/bin/sh\nprintf '%s\\0' \"\$@\" > '${argvFile.absolutePath}'\n")
            setExecutable(true)
        }

        val cmd = ServiceStarter.commandForUserService(
            appProcess = fakeAppProcess.absolutePath,
            managerApkPath = "/data/app/kerneldroid.nightzuku/base.apk",
            token = "tok-123",
            packageName = "com.example.client",
            classname = className,
            processNameSuffix = processSuffix,
            callingUid = 10234,
            debug = debug,
            expectedSigners = signers,
            managerPackage = managerPackage
        )

        val proc = ProcessBuilder("/bin/sh", "-c", "$cmd wait")
            .directory(tempFolder.root)
            .start()
        proc.waitFor(10, TimeUnit.SECONDS)
        return argvFile.readText().split('\u0000').dropLast(1)
    }

    @Test
    fun `commandForUserService passes expected arguments and signer digests`() {
        val argv = captureArgv("com.example.client.MyUserService", "daemon")

        assertEquals(
            listOf(
                "/system/bin",
                "--nice-name=com.example.client:daemon",
                "moe.shizuku.starter.ServiceStarter",
                "--token=tok-123",
                "--package=com.example.client",
                "--class=com.example.client.MyUserService",
                "--uid=10234",
                "--signers=aa11,bb22",
                "--manager=kerneldroid.nightzuku"
            ),
            argv
        )
    }

    @Test
    fun `commandForUserService passes stealth manager package via --manager`() {
        val argv = captureArgv(
            className = "com.example.client.MyUserService",
            processSuffix = "daemon",
            managerPackage = "com.stealth.randompkg"
        )

        assertEquals(
            "--manager=com.stealth.randompkg",
            argv.single { it.startsWith("--manager=") }
        )
    }

    @Test
    fun `commandForUserService escapes hostile shell metacharacters in className and suffix`() {
        val marker = File(tempFolder.root, "injected_marker")
        val maliciousClass = "Svc'; touch '${marker.absolutePath}'; '"
        val maliciousSuffix = "proc \$(touch ${marker.absolutePath}) `id`"

        val argv = captureArgv(maliciousClass, maliciousSuffix, debug = true)

        assertFalse("Shell injection must never execute", marker.exists())
        assertEquals("--class=$maliciousClass", argv.single { it.startsWith("--class=") })
        assertEquals(
            "--nice-name=com.example.client:$maliciousSuffix",
            argv.single { it.startsWith("--nice-name=") }
        )
        assertEquals(
            "--debug-name=com.example.client:$maliciousSuffix",
            argv.single { it.startsWith("--debug-name=") }
        )
    }

    @Test
    fun `compact UserService launch keeps app_process argv under 200 bytes and passes args via NIGHTZUKU_ARGV_FILE`() {
        val argvFile = File(tempFolder.root, "captured_argv_compact.bin")
        val envFile = File(tempFolder.root, "captured_env_compact.txt")
        val fakeAppProcess = File(tempFolder.root, "fake_app_process_compact").apply {
            writeText(
                "#!/bin/sh\n" +
                    "printf '%s\\0' \"\$@\" > '${argvFile.absolutePath}'\n" +
                    "printf '%s\\n%s\\n' \"\$CLASSPATH\" \"\$${ArgvTrampoline.ARG_FILE_ENV}\" > '${envFile.absolutePath}'\n"
            )
            setExecutable(true)
        }

        val longSigner = "a".repeat(64)
        val payloadFile = File(tempFolder.root, "userservice_payload.bin")
        val serviceArgs = ServiceStarter.userServiceArgs(
            token = "12345678-1234-1234-1234-1234567890ab",
            packageName = "com.example.client",
            classname = "com.example.client.media.ScreenCaptureUserService",
            processNameSuffix = "daemon",
            callingUid = 10234,
            debug = false,
            expectedSigners = setOf(longSigner),
            managerPackage = "kerneldroid.nightzuku",
            includeDebugName = true
        )
        ArgvPayloadCodec.write(payloadFile, ServiceStarter::class.java.name, serviceArgs)

        val cmd = ServiceStarter.commandForUserService(
            appProcess = fakeAppProcess.absolutePath,
            managerApkPath = "/data/app/~~rand==/kerneldroid.nightzuku-rand==/base.apk",
            token = "12345678-1234-1234-1234-1234567890ab",
            packageName = "com.example.client",
            classname = "com.example.client.media.ScreenCaptureUserService",
            processNameSuffix = "daemon",
            callingUid = 10234,
            debug = false,
            expectedSigners = setOf(longSigner),
            managerPackage = "kerneldroid.nightzuku",
            argvFilePath = payloadFile.absolutePath
        )

        val proc = ProcessBuilder("/bin/sh", "-c", "$cmd wait")
            .directory(tempFolder.root)
            .start()
        proc.waitFor(10, TimeUnit.SECONDS)

        val argv = argvFile.readText().split('\u0000').dropLast(1)
        assertEquals(
            listOf(
                "/system/bin",
                "--nice-name=com.example.client:daemon",
                ServiceStarter::class.java.name
            ),
            argv
        )
        val realCmdlineBytes = (listOf("/system/bin/app_process") + argv)
            .sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }
        assertEquals(true, realCmdlineBytes <= ServiceStarter.COMPACT_APP_PROCESS_ARGV_BYTES)

        val envLines = envFile.readLines()
        assertEquals("/data/app/~~rand==/kerneldroid.nightzuku-rand==/base.apk", envLines[0])
        assertEquals(payloadFile.absolutePath, envLines[1])

        val decoded = ArgvPayloadCodec.readAndDelete(envLines[1])
        assertEquals(ServiceStarter::class.java.name, decoded.targetClass)
        assertEquals(serviceArgs.toList(), decoded.args.toList())
        assertFalse(payloadFile.exists())
    }

    @Test
    fun `compact UserService launch omits --nice-name when debug args would exceed budget and cleans up on exec failure`() {
        val payloadFile = File(tempFolder.root, "failing_payload.bin").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val cmd = ServiceStarter.commandForUserService(
            appProcess = "/nonexistent/app_process",
            managerApkPath = "/data/app/kerneldroid.nightzuku/base.apk",
            token = "tok-123",
            packageName = "com.example.very.long.package.name.for.testing",
            classname = "com.example.Svc",
            processNameSuffix = "screen_encoder_daemon",
            callingUid = 10234,
            debug = true,
            expectedSigners = setOf("a".repeat(64)),
            managerPackage = "kerneldroid.nightzuku",
            argvFilePath = payloadFile.absolutePath
        )

        assertFalse("Long debug compact command must omit --nice-name to stay within budget", cmd.contains("--nice-name="))

        val proc = ProcessBuilder("/bin/sh", "-c", "$cmd wait")
            .directory(tempFolder.root)
            .start()
        proc.waitFor(10, TimeUnit.SECONDS)
        assertFalse("Payload file must be deleted if app_process fails to start", payloadFile.exists())
    }
}
