package moe.shizuku.manager.shell

import moe.shizuku.manager.settings.SecurityPolicyState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellBinderRequestHandlerTest {

    @Test
    fun shouldBlockBinderRequest_failsClosedWhenBinderPresentAndPolicyNull() {
        assertTrue(ShellBinderRequestHandler.shouldBlockBinderRequest(hasBinder = true, policy = null))
    }

    @Test
    fun shouldBlockBinderRequest_doesNotBlockWhenNoBinderPresent() {
        assertFalse(ShellBinderRequestHandler.shouldBlockBinderRequest(hasBinder = false, policy = null))
        assertFalse(
            ShellBinderRequestHandler.shouldBlockBinderRequest(
                hasBinder = false,
                policy = SecurityPolicyState(accessPaused = true)
            )
        )
    }

    @Test
    fun shouldBlockBinderRequest_blocksWhenAccessPaused() {
        val policy = SecurityPolicyState(
            accessPaused = true,
            allowLegacyWire = true,
            binderDeliveryMode = SecurityPolicyState.BINDER_DELIVERY_ALL_DECLARED
        )
        assertTrue(ShellBinderRequestHandler.shouldBlockBinderRequest(hasBinder = true, policy = policy))
    }

    @Test
    fun shouldBlockBinderRequest_blocksWhenLegacyWireDisabled() {
        val policy = SecurityPolicyState(
            accessPaused = false,
            allowLegacyWire = false,
            binderDeliveryMode = SecurityPolicyState.BINDER_DELIVERY_ALL_DECLARED
        )
        assertTrue(ShellBinderRequestHandler.shouldBlockBinderRequest(hasBinder = true, policy = policy))
    }

    @Test
    fun shouldBlockBinderRequest_blocksWhenAuthorizedOnlyDeliveryMode() {
        val policy = SecurityPolicyState(
            accessPaused = false,
            allowLegacyWire = true,
            binderDeliveryMode = SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
        )
        assertTrue(ShellBinderRequestHandler.shouldBlockBinderRequest(hasBinder = true, policy = policy))
    }

    @Test
    fun shouldBlockBinderRequest_allowsWhenPolicyPermitsDelivery() {
        val policy = SecurityPolicyState(
            accessPaused = false,
            allowLegacyWire = true,
            binderDeliveryMode = SecurityPolicyState.BINDER_DELIVERY_ALL_DECLARED
        )
        assertFalse(ShellBinderRequestHandler.shouldBlockBinderRequest(hasBinder = true, policy = policy))
    }

    @Test
    fun isSupportedAction_matchesNightAndLegacyActionsOnly() {
        assertTrue(ShellBinderRequestHandler.isSupportedAction(ShellBinderRequestHandler.ACTION_REQUEST_BINDER_NIGHT))
        assertTrue(ShellBinderRequestHandler.isSupportedAction(ShellBinderRequestHandler.ACTION_REQUEST_BINDER_LEGACY))
        assertFalse(ShellBinderRequestHandler.isSupportedAction("com.example.OTHER"))
        assertFalse(ShellBinderRequestHandler.isSupportedAction(null))
    }
}
