package moe.shizuku.manager.control

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import moe.shizuku.manager.ShizukuSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ControlSystemTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private class FakeCipher : SecretCipher {
        override fun encrypt(plaintext: String): String =
            "test_enc:" + Base64.encodeToString(plaintext.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        override fun decrypt(ciphertext: String): String? {
            if (!ciphertext.startsWith("test_enc:")) return null
            return String(
                Base64.decode(ciphertext.removePrefix("test_enc:"), Base64.NO_WRAP),
                Charsets.UTF_8
            )
        }
    }

    private class FakeRuntime : ControlRuntime {
        var parked = false
        override fun offlinePhase() = if (parked) "standby" else "idle"
        override fun cancelPendingRevive() {
            parked = false
        }

        var running = false
        var uid = 2000
        var version = 13
        var rooted = false
        var nightDogEnabled = false
        var lastStartMode: String? = null
        var startCount = 0
        var stopCount = 0
        var restartCount = 0
        var lastStopPausedNightDog: Boolean? = null

        override fun isServerRunning(): Boolean = running
        override fun getServerUid(): Int = if (running) uid else -1
        override fun getServerVersion(): Int = if (running) version else -1
        override fun isRooted(): Boolean = rooted
        override fun isNightDogEnabled(): Boolean = nightDogEnabled
        override fun setNightDogEnabled(enabled: Boolean): Boolean {
            nightDogEnabled = enabled
            return true
        }

        override fun startServer(context: Context, mode: String): Boolean {
            startCount++
            lastStartMode = mode
            running = true
            return true
        }

        override fun stopServer(pauseNightDog: Boolean): Boolean {
            if (!running) return false
            stopCount++
            lastStopPausedNightDog = pauseNightDog
            if (pauseNightDog && nightDogEnabled) {
                nightDogEnabled = false
            }
            running = false
            return true
        }

        override fun restartServer(context: Context, mode: String, pauseNightDog: Boolean): Boolean {
            restartCount++
            lastStartMode = mode
            if (pauseNightDog && nightDogEnabled) {
                nightDogEnabled = false
            }
            running = true
            return true
        }
    }

    private lateinit var fakeRuntime: FakeRuntime

    @Before
    fun setUp() {
        ShizukuSettings.initialize(context)
        ControlCrypto.setCipherForTesting(FakeCipher())
        fakeRuntime = FakeRuntime()
        ControlCommandExecutor.setRuntimeForTesting(fakeRuntime)
        ControlPolicyStore.resetForTesting(context)
    }

    @After
    fun tearDown() {
        ControlCommandExecutor.setRuntimeForTesting(null)
        ControlCrypto.setCipherForTesting(null)
        ControlSecurityEngine.resetTransientState(clearReplayNonces = true)
    }

    @Test
    fun `HMAC verification succeeds for canonical payload and rejects tampering`() {
        val secret = ControlCrypto.generateSecretKey()
        val ts = 1_750_000_000L
        val nonce = ControlCrypto.generateNonce()
        val payload = ControlCrypto.canonicalPayload("start", ts, nonce, "adb")
        val sig = ControlCrypto.hmacSha256Hex(secret, payload)

        assertTrue(ControlCrypto.verifyHmac(secret, "start", ts, nonce, "adb", sig))
        assertTrue(ControlCrypto.verifyHmac(secret, "START", ts, nonce, "ADB", sig.uppercase()))
        assertFalse(ControlCrypto.verifyHmac(secret, "stop", ts, nonce, "adb", sig))
        assertFalse(ControlCrypto.verifyHmac(secret, "start", ts + 1, nonce, "adb", sig))
        assertFalse(ControlCrypto.verifyHmac(secret, "start", ts, nonce + "0", "adb", sig))
        assertFalse(ControlCrypto.verifyHmac(secret, "start", ts, nonce, "root", sig))
        assertFalse(ControlCrypto.verifyHmac(secret + "x", "start", ts, nonce, "adb", sig))
    }

    @Test
    fun `policy store encrypts secrets at rest and supports rotation and revocation`() {
        val issued = ControlPolicyStore.createClient(
            context = context,
            label = "Tasker",
            scopes = setOf(ControlProtocol.SCOPE_START, ControlProtocol.SCOPE_STATUS),
            issueSecret = true,
            hmacOnly = true
        )
        val rawSecret = issued.rawSecret
        assertNotNull(rawSecret)
        assertTrue(issued.client.encryptedSecret!!.startsWith("test_enc:"))
        assertFalse(issued.client.encryptedSecret!!.contains(rawSecret!!))
        assertEquals(rawSecret, ControlCrypto.decryptSecret(issued.client.encryptedSecret!!))

        val rotated = ControlPolicyStore.rotateClientKey(context, issued.client.keyId)
        assertNotNull(rotated)
        assertNotEquals(rawSecret, rotated!!.rawSecret)
        assertEquals(ControlCrypto.sha256Hex(rotated.rawSecret!!), rotated.client.secretHash)

        assertTrue(ControlPolicyStore.removeClient(context, issued.client.keyId))
        assertEquals(0, ControlPolicyStore.currentClients.size)
    }

    @Test
    fun `enable toggle and reload synchronize NightControlReceiver component state`() {
        val component = ComponentName(context.packageName, NightControlReceiver::class.java.name)

        ControlPolicyStore.updateConfig(context) { it.copy(enabled = false) }
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(component)
        )

        ControlPolicyStore.updateConfig(context) { it.copy(enabled = true, allowBroadcastIntents = true) }
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            context.packageManager.getComponentEnabledSetting(component)
        )

        ControlPolicyStore.updateConfig(context) { it.copy(allowBroadcastIntents = false) }
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(component)
        )

        val beforeGen = ControlPolicyStore.snapshot.value.reloadGeneration
        val reloaded = ControlPolicyStore.reload(context)
        assertEquals(beforeGen + 1, reloaded.reloadGeneration)
    }

    @Test
    fun `HMAC intent auth enforces replay protection, timestamp window, and scopes`() {
        ControlPolicyStore.updateConfig(context) {
            it.copy(enabled = true, allowBroadcastIntents = true, requireHmacForIntents = true)
        }
        val issued = ControlPolicyStore.createClient(
            context = context,
            label = "MacroDroid",
            scopes = setOf(ControlProtocol.SCOPE_START, ControlProtocol.SCOPE_STATUS),
            issueSecret = true,
            hmacOnly = true
        )
        val secret = issued.rawSecret!!
        val config = ControlPolicyStore.currentConfig
        val clients = ControlPolicyStore.currentClients
        val nowMs = 1_750_000_000_000L
        val nowSec = nowMs / 1000L
        val nonce = ControlCrypto.generateNonce()

        // 1. Raw key rejected when HMAC is required
        val rawDenied = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = clients,
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_START,
            mode = ControlProtocol.MODE_AUTO,
            keyId = issued.client.keyId,
            rawKey = secret,
            timestampSec = null,
            nonce = null,
            signatureHex = null,
            nowMs = nowMs
        )
        assertTrue(rawDenied is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_HMAC_REQUIRED, (rawDenied as AuthDecision.Denied).code)

        // 2. Valid HMAC accepted
        val sig = ControlCrypto.hmacSha256Hex(
            secret,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_START, nowSec, nonce, ControlProtocol.MODE_AUTO)
        )
        val allowed = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = clients,
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_START,
            mode = ControlProtocol.MODE_AUTO,
            keyId = issued.client.keyId,
            rawKey = null,
            timestampSec = nowSec,
            nonce = nonce,
            signatureHex = sig,
            nowMs = nowMs
        )
        assertTrue(allowed is AuthDecision.Allowed)

        // 3. Exact replay rejected even after the policy is reloaded
        ControlPolicyStore.reload(context)
        val replay = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = clients,
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_START,
            mode = ControlProtocol.MODE_AUTO,
            keyId = issued.client.keyId,
            rawKey = null,
            timestampSec = nowSec,
            nonce = nonce,
            signatureHex = sig,
            nowMs = nowMs + 1000L
        )
        assertTrue(replay is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_REPLAY_DETECTED, (replay as AuthDecision.Denied).code)

        // 4. Stale timestamp rejected
        val staleNonce = ControlCrypto.generateNonce()
        val staleTs = nowSec - 120L
        val staleSig = ControlCrypto.hmacSha256Hex(
            secret,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_START, staleTs, staleNonce, ControlProtocol.MODE_AUTO)
        )
        val stale = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = clients,
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_START,
            mode = ControlProtocol.MODE_AUTO,
            keyId = issued.client.keyId,
            rawKey = null,
            timestampSec = staleTs,
            nonce = staleNonce,
            signatureHex = staleSig,
            nowMs = nowMs
        )
        assertTrue(stale is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_TIMESTAMP_SKEW, (stale as AuthDecision.Denied).code)

        // 5. Scope enforcement: start-only key cannot stop
        val stopNonce = ControlCrypto.generateNonce()
        val stopSig = ControlCrypto.hmacSha256Hex(
            secret,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_STOP, nowSec, stopNonce, ControlProtocol.MODE_AUTO)
        )
        val scopeDenied = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = clients,
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_STOP,
            mode = ControlProtocol.MODE_AUTO,
            keyId = issued.client.keyId,
            rawKey = null,
            timestampSec = nowSec,
            nonce = stopNonce,
            signatureHex = stopSig,
            nowMs = nowMs
        )
        assertTrue(scopeDenied is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_SCOPE_DENIED, (scopeDenied as AuthDecision.Denied).code)
    }

    @Test
    fun `brute-force failures trigger lockout and reload clears lockout`() {
        ControlPolicyStore.updateConfig(context) {
            it.copy(enabled = true, allowBroadcastIntents = true, requireHmacForIntents = false)
        }
        val issued = ControlPolicyStore.createClient(
            context = context,
            label = "Tasker",
            scopes = setOf(ControlProtocol.SCOPE_STATUS),
            issueSecret = true,
            hmacOnly = false
        )
        val config = ControlPolicyStore.currentConfig
        val clients = ControlPolicyStore.currentClients
        val nowMs = 1_750_000_000_000L

        repeat(ControlSecurityEngine.FAILURE_THRESHOLD) {
            val res = ControlSecurityEngine.verifyIntentCall(
                config = config,
                clients = clients,
                sentFromPackage = null,
                sentFromCertSha256 = null,
                command = ControlProtocol.CMD_STATUS,
                mode = ControlProtocol.MODE_AUTO,
                keyId = issued.client.keyId,
                rawKey = "wrong_key_$it",
                timestampSec = null,
                nonce = null,
                signatureHex = null,
                nowMs = nowMs + it * 100L
            )
            assertTrue(res is AuthDecision.Denied)
        }

        // Now even the valid key is rate-limited
        val locked = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = clients,
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_STATUS,
            mode = ControlProtocol.MODE_AUTO,
            keyId = issued.client.keyId,
            rawKey = issued.rawSecret,
            timestampSec = null,
            nonce = null,
            signatureHex = null,
            nowMs = nowMs + 2000L
        )
        assertTrue(locked is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_RATE_LIMITED, (locked as AuthDecision.Denied).code)

        // Reload clears transient lockout state
        ControlPolicyStore.reload(context)
        val afterReload = ControlSecurityEngine.verifyIntentCall(
            config = ControlPolicyStore.currentConfig,
            clients = ControlPolicyStore.currentClients,
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_STATUS,
            mode = ControlProtocol.MODE_AUTO,
            keyId = issued.client.keyId,
            rawKey = issued.rawSecret,
            timestampSec = null,
            nonce = null,
            signatureHex = null,
            nowMs = nowMs + 3000L
        )
        assertTrue(afterReload is AuthDecision.Allowed)
    }

    @Test
    fun `provider auth enforces APK signing cert pinning and single-use challenge-response`() {
        ControlPolicyStore.updateConfig(context) { it.copy(enabled = true) }
        val expectedCert = ControlCrypto.sha256Hex("legit-signing-cert")
        val evilCert = ControlCrypto.sha256Hex("cloned-app-cert")

        val issued = ControlPolicyStore.createClient(
            context = context,
            label = "CallRecorder",
            packageName = "com.example.recorder",
            certSha256 = expectedCert,
            scopes = setOf(ControlProtocol.SCOPE_START, ControlProtocol.SCOPE_STATUS),
            issueSecret = true,
            hmacOnly = true
        )
        val config = ControlPolicyStore.currentConfig
        val clients = ControlPolicyStore.currentClients
        val nowMs = 1_750_000_000_000L

        // 1. Cloned package with mismatched cert is denied
        val badCert = ControlSecurityEngine.verifyProviderCall(
            config = config,
            clients = clients,
            callingUid = 10123,
            callingPackage = "com.example.recorder",
            callerCertSha256 = evilCert,
            command = ControlProtocol.CMD_STATUS,
            mode = ControlProtocol.MODE_AUTO,
            keyId = null,
            nonce = null,
            timestampSec = null,
            signatureHex = null,
            nowMs = nowMs
        )
        assertTrue(badCert is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_SIGNATURE_MISMATCH, (badCert as AuthDecision.Denied).code)

        // 2. Legit package + matching cert is allowed directly via Provider
        val directAllowed = ControlSecurityEngine.verifyProviderCall(
            config = config,
            clients = clients,
            callingUid = 10123,
            callingPackage = "com.example.recorder",
            callerCertSha256 = expectedCert,
            command = ControlProtocol.CMD_STATUS,
            mode = ControlProtocol.MODE_AUTO,
            keyId = null,
            nonce = null,
            timestampSec = null,
            signatureHex = null,
            nowMs = nowMs
        )
        assertTrue(directAllowed is AuthDecision.Allowed)

        // 3. Challenge-response HMAC succeeds once, then rejects reuse
        val challenge = requireNotNull(ControlSecurityEngine.issueChallenge("com.example.recorder", nowMs))
        assertFalse(ControlSecurityEngine.consumeChallenge("com.example.other", challenge.nonce, nowMs))
        val ts = nowMs / 1000L
        val sig = ControlCrypto.hmacSha256Hex(
            issued.rawSecret!!,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_START, ts, challenge.nonce, ControlProtocol.MODE_ADB)
        )
        val first = ControlSecurityEngine.verifyProviderCall(
            config = config,
            clients = clients,
            callingUid = 10123,
            callingPackage = "com.example.recorder",
            callerCertSha256 = expectedCert,
            command = ControlProtocol.CMD_START,
            mode = ControlProtocol.MODE_ADB,
            keyId = issued.client.keyId,
            nonce = challenge.nonce,
            timestampSec = ts,
            signatureHex = sig,
            nowMs = nowMs + 1000L
        )
        assertTrue(first is AuthDecision.Allowed)

        val second = ControlSecurityEngine.verifyProviderCall(
            config = config,
            clients = clients,
            callingUid = 10123,
            callingPackage = "com.example.recorder",
            callerCertSha256 = expectedCert,
            command = ControlProtocol.CMD_START,
            mode = ControlProtocol.MODE_ADB,
            keyId = issued.client.keyId,
            nonce = challenge.nonce,
            timestampSec = ts,
            signatureHex = sig,
            nowMs = nowMs + 2000L
        )
        assertTrue(second is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_INVALID_CHALLENGE, (second as AuthDecision.Denied).code)
    }

    @Test
    fun stopReleasesParkedSessionWithoutTryingAnotherLaunch() {
        val config = ControlConfig(enabled = true)
        fakeRuntime.parked = true
        val status = ControlCommandExecutor.execute(context, config, ControlProtocol.CMD_STATUS)
        assertFalse(status.getBoolean(ControlProtocol.RESP_RUNNING))
        assertEquals("standby", status.getString(ControlProtocol.RESP_OFFLINE_PHASE))
        val result = ControlCommandExecutor.execute(context, config, ControlProtocol.CMD_STOP)
        assertEquals(ControlProtocol.CODE_OK, result.getString(ControlProtocol.RESP_CODE))
        assertEquals("idle", result.getString(ControlProtocol.RESP_OFFLINE_PHASE))
        assertEquals(0, fakeRuntime.startCount)
        assertEquals(0, fakeRuntime.stopCount)
    }

    @Test
    fun `command executor handles start, stop with nightdog pause, toggle, restart, and nightdog controls`() {
        val config = ControlConfig(enabled = true, allowRootModeOverride = true)

        val startRes = ControlCommandExecutor.execute(context, config, ControlProtocol.CMD_START, ControlProtocol.MODE_ADB)
        assertTrue(startRes.getBoolean(ControlProtocol.RESP_OK))
        assertEquals(ControlProtocol.CODE_STARTING, startRes.getString(ControlProtocol.RESP_CODE))
        assertEquals(1, fakeRuntime.startCount)
        assertEquals(ControlProtocol.MODE_ADB, fakeRuntime.lastStartMode)

        val alreadyRes = ControlCommandExecutor.execute(context, config, ControlProtocol.CMD_START)
        assertTrue(alreadyRes.getBoolean(ControlProtocol.RESP_OK))
        assertEquals(ControlProtocol.CODE_ALREADY_RUNNING, alreadyRes.getString(ControlProtocol.RESP_CODE))

        ControlCommandExecutor.execute(context, config, ControlProtocol.CMD_NIGHTDOG_ENABLE)
        assertTrue(fakeRuntime.nightDogEnabled)

        val stopRes = ControlCommandExecutor.execute(
            context,
            config,
            ControlProtocol.CMD_STOP,
            pauseNightDog = true
        )
        assertTrue(stopRes.getBoolean(ControlProtocol.RESP_OK))
        assertFalse(fakeRuntime.running)
        assertFalse(fakeRuntime.nightDogEnabled)
        assertEquals(true, fakeRuntime.lastStopPausedNightDog)

        val toggleOn = ControlCommandExecutor.execute(context, config, ControlProtocol.CMD_TOGGLE)
        assertTrue(toggleOn.getBoolean(ControlProtocol.RESP_OK))
        assertTrue(fakeRuntime.running)

        val restartRes = ControlCommandExecutor.execute(context, config, ControlProtocol.CMD_RESTART)
        assertTrue(restartRes.getBoolean(ControlProtocol.RESP_OK))
        assertEquals(1, fakeRuntime.restartCount)

        // Root mode rejected when device is not rooted
        fakeRuntime.running = false
        fakeRuntime.rooted = false
        val rootDenied = ControlCommandExecutor.execute(context, config, ControlProtocol.CMD_START, ControlProtocol.MODE_ROOT)
        assertFalse(rootDenied.getBoolean(ControlProtocol.RESP_OK))
        assertEquals(ControlProtocol.CODE_ROOT_UNAVAILABLE, rootDenied.getString(ControlProtocol.RESP_CODE))
    }

    @Test
    fun `NightControlReceiver executes valid HMAC intent and records audit log`() {
        ControlPolicyStore.updateConfig(context) {
            it.copy(enabled = true, allowBroadcastIntents = true, requireHmacForIntents = true)
        }
        val issued = ControlPolicyStore.createClient(
            context = context,
            label = "Automate",
            scopes = setOf(ControlProtocol.SCOPE_START),
            issueSecret = true,
            hmacOnly = true
        )
        val nowSec = System.currentTimeMillis() / 1000L
        val nonce = ControlCrypto.generateNonce()
        val sig = ControlCrypto.hmacSha256Hex(
            issued.rawSecret!!,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_START, nowSec, nonce, ControlProtocol.MODE_AUTO)
        )

        val intent = Intent(ControlProtocol.ACTION_CONTROL).apply {
            putExtra(ControlProtocol.EXTRA_COMMAND, ControlProtocol.CMD_START)
            putExtra(ControlProtocol.EXTRA_KEY_ID, issued.client.keyId)
            putExtra(ControlProtocol.EXTRA_TIMESTAMP, nowSec)
            putExtra(ControlProtocol.EXTRA_NONCE, nonce)
            putExtra(ControlProtocol.EXTRA_SIGNATURE, sig)
        }

        NightControlReceiver().onReceive(context, intent)

        assertTrue(fakeRuntime.running)
        assertEquals(1, fakeRuntime.startCount)
        val audit = ControlPolicyStore.currentAuditLog
        assertEquals(1, audit.size)
        assertTrue(audit[0].ok)
        assertEquals(ControlProtocol.TRANSPORT_INTENT, audit[0].transport)
        assertEquals(ControlProtocol.CMD_START, audit[0].command)
    }

    @Test
    fun `signed stop binds pause flag and only nightdog grants can persistently disable it`() {
        ControlPolicyStore.updateConfig(context) {
            it.copy(enabled = true, allowBroadcastIntents = true, requireHmacForIntents = true)
        }
        fun send(scopes: Set<String>, signedPause: Boolean, requestedPause: Boolean) {
            val issued = ControlPolicyStore.createClient(
                context = context, label = "Stop", scopes = scopes, issueSecret = true, hmacOnly = true
            )
            val now = System.currentTimeMillis() / 1000L
            val nonce = ControlCrypto.generateNonce()
            val payload = ControlCrypto.canonicalPayload("stop", now, nonce, "auto", signedPause)
            assertEquals("stop|$now|$nonce|auto" + if (signedPause) "" else "|pause_nightdog=false", payload)
            val intent = Intent(ControlProtocol.ACTION_CONTROL).apply {
                putExtra(ControlProtocol.EXTRA_COMMAND, "stop")
                putExtra(ControlProtocol.EXTRA_KEY_ID, issued.client.keyId)
                putExtra(ControlProtocol.EXTRA_TIMESTAMP, now)
                putExtra(ControlProtocol.EXTRA_NONCE, nonce)
                putExtra(ControlProtocol.EXTRA_SIGNATURE, ControlCrypto.hmacSha256Hex(issued.rawSecret!!, payload))
                putExtra(ControlProtocol.EXTRA_PAUSE_NIGHTDOG, requestedPause)
            }
            fakeRuntime.running = true
            fakeRuntime.nightDogEnabled = true
            NightControlReceiver().onReceive(context, intent)
        }
        val both = setOf(ControlProtocol.SCOPE_STOP, ControlProtocol.SCOPE_NIGHTDOG)
        send(both, signedPause = true, requestedPause = false)
        send(both, signedPause = false, requestedPause = true)
        assertEquals(0, fakeRuntime.stopCount)
        send(both, signedPause = false, requestedPause = false)
        assertEquals(1, fakeRuntime.stopCount)
        assertTrue(fakeRuntime.nightDogEnabled)
        send(setOf(ControlProtocol.SCOPE_STOP), signedPause = true, requestedPause = true)
        assertEquals(2, fakeRuntime.stopCount)
        assertTrue(fakeRuntime.nightDogEnabled)
        send(both, signedPause = true, requestedPause = true)
        assertEquals(3, fakeRuntime.stopCount)
        assertFalse(fakeRuntime.nightDogEnabled)
    }

    @Test
    fun `signed provider restart verifies the pause flag against its challenge`() {
        val issued = ControlPolicyStore.createClient(
            context = context, label = "Restart", scopes = setOf(ControlProtocol.SCOPE_RESTART),
            issueSecret = true, hmacOnly = true
        )
        fun verify(pause: Boolean): AuthDecision {
            val challenge = ControlSecurityEngine.issueChallenge("com.example.runner", 100_000L)!!
            val payload = "restart|100|${challenge.nonce}|adb|pause_nightdog=false"
            return ControlSecurityEngine.verifyProviderCall(
                config = ControlConfig(enabled = true),
                clients = listOf(issued.client.copy(providerAllowed = true)),
                callingUid = 10123, callingPackage = "com.example.runner", callerCertSha256 = null,
                command = "restart", mode = "adb", keyId = issued.client.keyId,
                nonce = challenge.nonce, timestampSec = 100L,
                signatureHex = ControlCrypto.hmacSha256Hex(issued.rawSecret!!, payload),
                nowMs = 100_000L, pauseNightDog = pause
            )
        }
        assertEquals(ControlProtocol.CODE_INVALID_SIGNATURE, (verify(true) as AuthDecision.Denied).code)
        assertTrue(verify(false) is AuthDecision.Allowed)
    }

    @Test
    fun `signed nonces cannot contain field separators`() {
        val issued = ControlPolicyStore.createClient(
            context = context, label = "Signed", scopes = setOf(ControlProtocol.SCOPE_STATUS),
            issueSecret = true, hmacOnly = true
        )
        val nonce = "too|many|fields"
        val signature = ControlCrypto.hmacSha256Hex(issued.rawSecret!!, "status|100|$nonce|auto")
        val result = ControlSecurityEngine.verifyIntentCall(
            ControlConfig(enabled = true, allowBroadcastIntents = true), listOf(issued.client),
            null, null, "status", "auto", issued.client.keyId, null, 100L, nonce, signature, 100_000L
        )
        assertEquals(ControlProtocol.CODE_REPLAY_DETECTED, (result as AuthDecision.Denied).code)
    }

    @Test
    fun `timestamp freshness rejects Long MIN_VALUE overflow without bypass`() {
        val config = ControlConfig(enabled = true, allowBroadcastIntents = true, requireHmacForIntents = true)
        val issued = ControlPolicyStore.createClient(
            context = context,
            label = "OverflowTest",
            scopes = setOf(ControlProtocol.SCOPE_STATUS),
            issueSecret = true,
            hmacOnly = true
        )
        val nowMs = 1_700_000_000_000L
        val nowSec = nowMs / 1000L
        // nowSec - overflowTs == Long.MIN_VALUE, where abs(Long.MIN_VALUE) would stay negative.
        val overflowTs = nowSec - Long.MIN_VALUE
        val nonce = ControlCrypto.generateNonce()
        val sig = ControlCrypto.hmacSha256Hex(
            issued.rawSecret!!,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_STATUS, overflowTs, nonce, null)
        )

        val decision = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = listOf(issued.client),
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_STATUS,
            mode = null,
            keyId = issued.client.keyId,
            rawKey = null,
            timestampSec = overflowTs,
            nonce = nonce,
            signatureHex = sig,
            nowMs = nowMs
        )
        assertTrue(decision is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_TIMESTAMP_SKEW, (decision as AuthDecision.Denied).code)
    }

    @Test
    fun `provider requires a signing pin on existing package-bound grants`() {
        val client = ControlClient(
            keyId = "test-key",
            label = "Existing grant",
            packageName = "com.example.client",
            scopes = setOf(ControlProtocol.SCOPE_STATUS)
        )
        val result = ControlSecurityEngine.verifyProviderCall(
            config = ControlConfig(enabled = true),
            clients = listOf(client),
            callingUid = 10123,
            callingPackage = client.packageName,
            callerCertSha256 = "a".repeat(64),
            command = ControlProtocol.CMD_STATUS,
            mode = null,
            keyId = null,
            nonce = null,
            timestampSec = null,
            signatureHex = null
        )
        assertEquals(ControlProtocol.CODE_SIGNATURE_MISMATCH, (result as AuthDecision.Denied).code)
    }

    @Test
    fun `signed intent limit preserves consumed nonces until they expire`() {
        val config = ControlConfig(enabled = true)
        val issued = ControlPolicyStore.createClient(
            context = context,
            label = "Automation client",
            scopes = setOf(ControlProtocol.SCOPE_STATUS),
            issueSecret = true
        )
        val nowMs = 1_750_000_000_500L
        fun verify(index: Int, timestampSec: Long, receivedAt: Long = nowMs): AuthDecision {
            val nonce = "request-$index"
            val signature = ControlCrypto.hmacSha256Hex(
                requireNotNull(issued.rawSecret),
                ControlCrypto.canonicalPayload(ControlProtocol.CMD_STATUS, timestampSec, nonce)
            )
            return ControlSecurityEngine.verifyIntentCall(
                config, listOf(issued.client), null, null, ControlProtocol.CMD_STATUS, null,
                issued.client.keyId, null, timestampSec, nonce, signature, nowMs = receivedAt
            )
        }
        val timestampSec = nowMs / 1000L + ControlSecurityEngine.TIMESTAMP_WINDOW_SEC
        repeat(512) { assertTrue(verify(it, timestampSec) is AuthDecision.Allowed) }
        assertEquals(ControlProtocol.CODE_RATE_LIMITED, (verify(512, timestampSec) as AuthDecision.Denied).code)
        val lastValidMs = (timestampSec + ControlSecurityEngine.TIMESTAMP_WINDOW_SEC + 1) * 1000L - 1
        assertEquals(ControlProtocol.CODE_REPLAY_DETECTED, (verify(0, timestampSec, lastValidMs) as AuthDecision.Denied).code)
        val expiredAt = lastValidMs + 1
        assertTrue(verify(512, expiredAt / 1000L, expiredAt) is AuthDecision.Allowed)
    }

    @Test
    fun `locked keyId cannot bypass lockout by omitting keyId with rawKey`() {
        val config = ControlConfig(enabled = true, allowBroadcastIntents = true, requireHmacForIntents = false)
        val issued = ControlPolicyStore.createClient(
            context = context,
            label = "LockoutBypassTest",
            scopes = setOf(ControlProtocol.SCOPE_STATUS),
            issueSecret = true,
            hmacOnly = false
        )
        val nowMs = 1_700_000_000_000L
        repeat(ControlSecurityEngine.FAILURE_THRESHOLD) {
            ControlSecurityEngine.verifyIntentCall(
                config = config,
                clients = listOf(issued.client),
                sentFromPackage = null,
                sentFromCertSha256 = null,
                command = ControlProtocol.CMD_STATUS,
                mode = null,
                keyId = issued.client.keyId,
                rawKey = "wrong-secret",
                timestampSec = null,
                nonce = null,
                signatureHex = null,
                nowMs = nowMs
            )
        }
        assertTrue(ControlSecurityEngine.isBucketLocked(issued.client.keyId, nowMs))

        val bypassAttempt = ControlSecurityEngine.verifyIntentCall(
            config = config,
            clients = listOf(issued.client),
            sentFromPackage = null,
            sentFromCertSha256 = null,
            command = ControlProtocol.CMD_STATUS,
            mode = null,
            keyId = null,
            rawKey = issued.rawSecret,
            timestampSec = null,
            nonce = null,
            signatureHex = null,
            nowMs = nowMs
        )
        assertTrue(bypassAttempt is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_RATE_LIMITED, (bypassAttempt as AuthDecision.Denied).code)
    }

    @Test
    fun issueChallengeIsolatesPerCallerQuotaAndPreventsCrossCallerEviction() {
        val nowMs = 1_700_000_000_000L
        val victim = requireNotNull(ControlSecurityEngine.issueChallenge("com.example.victim", nowMs))
        // Flood from a single noisy caller; its own oldest nonces rotate, but victim stays intact.
        repeat(100) {
            requireNotNull(ControlSecurityEngine.issueChallenge("com.example.attacker", nowMs))
        }
        assertTrue(ControlSecurityEngine.consumeChallenge("com.example.victim", victim.nonce, nowMs))
    }

    @Test
    fun `per-caller challenge quota evicts only own oldest nonces and respects global pool cap`() {
        val nowMs = 1_750_000_000_000L
        val callerA = "com.example.callerA"
        val issuedA = (1..6).map { requireNotNull(ControlSecurityEngine.issueChallenge(callerA, nowMs)) }

        // Only the 4 newest challenges for callerA remain valid; the oldest 2 were evicted.
        assertFalse(ControlSecurityEngine.consumeChallenge(callerA, issuedA[0].nonce, nowMs))
        assertFalse(ControlSecurityEngine.consumeChallenge(callerA, issuedA[1].nonce, nowMs))
        for (i in 2..5) {
            assertTrue(ControlSecurityEngine.consumeChallenge(callerA, issuedA[i].nonce, nowMs))
        }

        // Fill the global 64-challenge pool across 16 distinct callers (4 each).
        for (callerIdx in 0 until 16) {
            repeat(4) {
                assertNotNull(ControlSecurityEngine.issueChallenge("com.example.pool.$callerIdx", nowMs))
            }
        }
        // Pool is saturated: a 17th caller receives null until entries expire.
        assertEquals(null, ControlSecurityEngine.issueChallenge("com.example.overflow", nowMs))

        // After TTL passes, expired entries are pruned and issuing succeeds again.
        val afterExpiryMs = nowMs + ControlSecurityEngine.CHALLENGE_TTL_MS + 1L
        assertNotNull(ControlSecurityEngine.issueChallenge("com.example.overflow", afterExpiryMs))
    }

    @Test
    fun `challenge expiration boundary accepts exact expiresAtMs and rejects one millisecond later`() {
        val nowMs = 1_750_000_000_000L
        val c1 = requireNotNull(ControlSecurityEngine.issueChallenge("com.example.edge", nowMs))
        val c2 = requireNotNull(ControlSecurityEngine.issueChallenge("com.example.edge", nowMs))

        // Exact boundary (nowMs == expiresAtMs) is still valid.
        assertTrue(ControlSecurityEngine.consumeChallenge("com.example.edge", c1.nonce, c1.expiresAtMs))
        // Single-use: second consume of c1 is rejected even at the same timestamp.
        assertFalse(ControlSecurityEngine.consumeChallenge("com.example.edge", c1.nonce, c1.expiresAtMs))
        // Blank nonces are always rejected.
        assertFalse(ControlSecurityEngine.consumeChallenge("com.example.edge", "   ", nowMs))
        // One millisecond past expiration is rejected.
        assertFalse(ControlSecurityEngine.consumeChallenge("com.example.edge", c2.nonce, c2.expiresAtMs + 1L))
    }

    @Test
    fun `intent replay nonces are isolated per keyId and enforce length bounds`() {
        val config = ControlConfig(enabled = true, allowBroadcastIntents = true, requireHmacForIntents = true)
        val clientA = ControlPolicyStore.createClient(
            context = context,
            label = "ClientA",
            scopes = setOf(ControlProtocol.SCOPE_STATUS),
            issueSecret = true,
            hmacOnly = true
        )
        val clientB = ControlPolicyStore.createClient(
            context = context,
            label = "ClientB",
            scopes = setOf(ControlProtocol.SCOPE_STATUS),
            issueSecret = true,
            hmacOnly = true
        )
        val clients = listOf(clientA.client, clientB.client)
        val nowMs = 1_750_000_000_000L
        val nowSec = nowMs / 1000L
        val sharedNonce = "shared-nonce-123456"

        val sigA = ControlCrypto.hmacSha256Hex(
            clientA.rawSecret!!,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_STATUS, nowSec, sharedNonce, null)
        )
        val sigB = ControlCrypto.hmacSha256Hex(
            clientB.rawSecret!!,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_STATUS, nowSec, sharedNonce, null)
        )

        // Client A succeeds first, then replay for Client A is rejected.
        assertTrue(
            ControlSecurityEngine.verifyIntentCall(
                config, clients, null, null, ControlProtocol.CMD_STATUS, null,
                clientA.client.keyId, null, nowSec, sharedNonce, sigA, nowMs = nowMs
            ) is AuthDecision.Allowed
        )
        val replayA = ControlSecurityEngine.verifyIntentCall(
            config, clients, null, null, ControlProtocol.CMD_STATUS, null,
            clientA.client.keyId, null, nowSec, sharedNonce, sigA, nowMs = nowMs + 500L
        )
        assertEquals(ControlProtocol.CODE_REPLAY_DETECTED, (replayA as AuthDecision.Denied).code)

        // Client B with the same nonce string is still allowed because replay cache is scoped per keyId.
        assertTrue(
            ControlSecurityEngine.verifyIntentCall(
                config, clients, null, null, ControlProtocol.CMD_STATUS, null,
                clientB.client.keyId, null, nowSec, sharedNonce, sigB, nowMs = nowMs + 500L
            ) is AuthDecision.Allowed
        )

        // Too-short (< 8 chars) and too-long (> 128 chars) nonces are rejected.
        val shortNonce = "short77"
        val shortSig = ControlCrypto.hmacSha256Hex(
            clientB.rawSecret!!,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_STATUS, nowSec, shortNonce, null)
        )
        val shortRes = ControlSecurityEngine.verifyIntentCall(
            config, clients, null, null, ControlProtocol.CMD_STATUS, null,
            clientB.client.keyId, null, nowSec, shortNonce, shortSig, nowMs = nowMs
        )
        assertEquals(ControlProtocol.CODE_REPLAY_DETECTED, (shortRes as AuthDecision.Denied).code)

        val longNonce = "n".repeat(129)
        val longSig = ControlCrypto.hmacSha256Hex(
            clientB.rawSecret!!,
            ControlCrypto.canonicalPayload(ControlProtocol.CMD_STATUS, nowSec, longNonce, null)
        )
        val longRes = ControlSecurityEngine.verifyIntentCall(
            config, clients, null, null, ControlProtocol.CMD_STATUS, null,
            clientB.client.keyId, null, nowSec, longNonce, longSig, nowMs = nowMs
        )
        assertEquals(ControlProtocol.CODE_REPLAY_DETECTED, (longRes as AuthDecision.Denied).code)
    }

    @Test
    fun `NightzukuControlRuntime startServer and restartServer fall back to AdbBootStartScheduler`() {
        try {
            val scheduledCalls = mutableListOf<Triple<Int, Boolean, Long>>()
            var fgsAttempts = 0
            var exitCalls = 0

            NightzukuControlRuntime.startDirectBoot = { _, _ ->
                fgsAttempts++
                false
            }
            NightzukuControlRuntime.scheduleAdbJob = { _, bootCount, manual, minLatencyMs ->
                scheduledCalls.add(Triple(bootCount, manual, minLatencyMs))
                true
            }
            NightzukuControlRuntime.pingServer = { false }

            assertTrue(NightzukuControlRuntime.startServer(context, ControlProtocol.MODE_ADB))
            assertEquals(1, fgsAttempts)
            assertEquals(listOf(Triple(-1, true, 0L)), scheduledCalls)

            scheduledCalls.clear()
            NightzukuControlRuntime.pingServer = { true }
            NightzukuControlRuntime.exitServer = { exitCalls++ }

            assertTrue(NightzukuControlRuntime.restartServer(context, ControlProtocol.MODE_ADB, pauseNightDog = false))
            assertEquals(1, exitCalls)
            assertEquals(
                listOf(Triple(-1, true, NightzukuControlRuntime.RESTART_DELAY_MS)),
                scheduledCalls
            )
        } finally {
            NightzukuControlRuntime.resetHooksForTesting()
        }
    }

    @Test
    fun `NightDogClient startAdbRevive falls back to AdbBootStartScheduler when FGS start fails`() {
        try {
            val scheduled = mutableListOf<Long>()
            moe.shizuku.manager.nightdog.NightDogClient.startDirectBootForRevive = { _, _ -> false }
            moe.shizuku.manager.nightdog.NightDogClient.scheduleAdbJobForRevive = { _, ticket ->
                scheduled.add(ticket)
                true
            }

            assertTrue(moe.shizuku.manager.nightdog.NightDogClient.startAdbRevive(context, 42L))
            assertEquals(listOf(42L), scheduled)
        } finally {
            moe.shizuku.manager.nightdog.NightDogClient.resetReviveHooksForTesting()
        }
    }

    @Test
    fun `ControlAccessRequestActivity sanitizeRequestReason strips bidi, newlines, and caps length`() {
        val malicious = "\u202EAutomate\u0007 tasks\nFake second line claiming system prompt"
        val sanitized = ControlAccessRequestActivity.sanitizeRequestReason(malicious)
        assertEquals("Automate tasks", sanitized)

        val huge = "x".repeat(500)
        assertEquals(200, ControlAccessRequestActivity.sanitizeRequestReason(huge).length)
        assertEquals("", ControlAccessRequestActivity.sanitizeRequestReason("   \n\u202E  "))
        assertEquals("", ControlAccessRequestActivity.sanitizeRequestReason(null))
    }

    @Test
    fun `verifyProviderCall denies unauthenticated ADB shell UID 2000 including root start and nightdog disable`() {
        val config = ControlConfig(enabled = true)
        val rootStart = ControlSecurityEngine.verifyProviderCall(
            config = config,
            clients = emptyList(),
            callingUid = 2000,
            callingPackage = "com.android.shell",
            callerCertSha256 = null,
            command = ControlProtocol.CMD_START,
            mode = ControlProtocol.MODE_ROOT,
            keyId = null,
            nonce = null,
            timestampSec = null,
            signatureHex = null
        )
        assertTrue(rootStart is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_UNAUTHORIZED, (rootStart as AuthDecision.Denied).code)

        val disableNightDog = ControlSecurityEngine.verifyProviderCall(
            config = config,
            clients = emptyList(),
            callingUid = 2000,
            callingPackage = "com.android.shell",
            callerCertSha256 = null,
            command = ControlProtocol.CMD_NIGHTDOG_DISABLE,
            mode = ControlProtocol.MODE_AUTO,
            keyId = null,
            nonce = null,
            timestampSec = null,
            signatureHex = null
        )
        assertTrue(disableNightDog is AuthDecision.Denied)
        assertEquals(ControlProtocol.CODE_UNAUTHORIZED, (disableNightDog as AuthDecision.Denied).code)
    }

    @Test
    fun `ControlProtocol readTimestamp parses Long, Int, and numeric String without deprecated untyped get`() {
        val longBundle = Bundle().apply { putLong(ControlProtocol.EXTRA_TIMESTAMP, 1_700_000_000L) }
        val intBundle = Bundle().apply { putInt(ControlProtocol.EXTRA_TIMESTAMP, 42) }
        val strBundle = Bundle().apply { putString(ControlProtocol.EXTRA_TIMESTAMP, " 1700000005 ") }
        val badBundle = Bundle().apply { putString(ControlProtocol.EXTRA_TIMESTAMP, "invalid") }

        assertEquals(1_700_000_000L, ControlProtocol.readTimestamp(longBundle))
        assertEquals(42L, ControlProtocol.readTimestamp(intBundle))
        assertEquals(1_700_000_005L, ControlProtocol.readTimestamp(strBundle))
        assertNull(ControlProtocol.readTimestamp(badBundle))
        assertNull(ControlProtocol.readTimestamp(Bundle()))
        assertNull(ControlProtocol.readTimestamp(null))
    }
}
