package io.github.sy220284.codexandroid

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AccountLoginControllerTest {
    private fun receipt(id: String) = JSONObject().put("type", "chatgptDeviceCode")
        .put("loginId", id).put("verificationUrl", "https://example.com/device").put("userCode", "CODE")
    private fun completion(id: String, success: Boolean) =
        JSONObject().put("loginId", id).put("success", success).put("error", "授权失败")

    @Test fun pendingAuthorizationRemainsProtectedAndCompletionIsAtomic() = runTest {
        val response = CompletableDeferred<JSONObject>()
        val calls = mutableListOf<String>()
        val controller = AccountLoginController(this, { false },
            { AccountLoginRequest({ true }, { calls += "account/login/start"; response.await() }, { _, _ -> error("unexpected cancellation") }) },
            {}, {})
        controller.start("chatgptDeviceCode")
        controller.start("chatgptDeviceCode")
        runCurrent()
        assertEquals(listOf("account/login/start"), calls)
        response.complete(receipt("first"))
        runCurrent()
        assertEquals(AccountLoginState(id = "first", deviceUrl = "https://example.com/device", deviceCode = "CODE"),
            controller.state.value)
        assertTrue(controller.state.value.protected)
        controller.completed(completion("stale", true))
        assertEquals("first", controller.state.value.id)
        controller.completed(completion("first", true))
        assertEquals(AccountLoginState(), controller.state.value)
    }

    @Test fun matchingEarlyFailureIsNotLostBeforeReceipt() = runTest {
        val response = CompletableDeferred<JSONObject>()
        var error: String? = null
        var refreshes = 0
        val controller = AccountLoginController(this, { false },
            { AccountLoginRequest({ true }, { response.await() }, { _, _ -> error("unexpected cancellation") }) },
            { error = it }, { refreshes++ })
        controller.start("chatgptDeviceCode")
        runCurrent()
        controller.completed(completion("stale", false))
        controller.completed(completion("first", false))
        response.complete(receipt("first"))
        runCurrent()
        assertEquals(AccountLoginState(), controller.state.value)
        assertEquals("授权失败", error)
        assertEquals(1, refreshes)
    }

    @Test fun retiredConnectionCannotPublishOrClearNewLogin() = runTest {
        val first = CompletableDeferred<JSONObject>()
        val second = CompletableDeferred<JSONObject>()
        var n = 0
        val controller = AccountLoginController(this, { false }, {
            val response = if (n++ == 0) first else second
            AccountLoginRequest({ true }, { response.await() }, { _, _ -> error("unexpected cancellation") })
        }, {}, {})
        controller.start("chatgptDeviceCode")
        runCurrent()
        controller.connectionLost()
        controller.start("chatgptDeviceCode")
        runCurrent()
        first.complete(receipt("old"))
        runCurrent()
        assertTrue(controller.state.value.busy)
        assertEquals("", controller.state.value.id)
        second.complete(receipt("new"))
        runCurrent()
        assertEquals("new", controller.state.value.id)
    }

    @Test fun cancelAndDataMaintenanceRespectOwner() = runTest {
        var blocked = true
        val calls = mutableListOf<String>()
        val controller = AccountLoginController(this, { blocked },
            { AccountLoginRequest({ true }, {
                calls += "account/login/start"
                receipt("first")
            }, { params, owns ->
                calls += "account/login/cancel"
                assertEquals("first", params.getString("loginId"))
                assertTrue(owns())
                JSONObject().put("status", "canceled")
            }) }, {}, {})
        controller.start("chatgptDeviceCode")
        assertFalse(controller.state.value.protected)
        blocked = false
        controller.start("chatgptDeviceCode")
        runCurrent()
        controller.cancel()
        runCurrent()
        assertEquals(listOf("account/login/start", "account/login/cancel"), calls)
        assertEquals(AccountLoginState(), controller.state.value)
    }

    @Test fun cancelUsesTheAdmittedRequestAndValidatesItsNativeOutcome() = runTest {
        var acquisitions = 0
        var refreshes = 0
        var error: String? = null
        var status = "invalid"
        val admitted = AccountLoginRequest({ true }, { receipt("first") }, { params, owns ->
            assertEquals("first", params.getString("loginId"))
            assertTrue(owns())
            JSONObject().put("status", status)
        })
        val controller = AccountLoginController(this, { false }, {
            acquisitions++
            check(acquisitions == 1) { "cancel must use admitted login" }
            admitted
        }, { error = it }, { refreshes++ })
        controller.start("chatgptDeviceCode")
        runCurrent()
        controller.cancel()
        runCurrent()
        assertEquals("first", controller.state.value.id)
        assertTrue(controller.state.value.protected)
        assertFalse(controller.state.value.busy)
        assertNotNull(error)
        status = "notFound"
        controller.cancel()
        runCurrent()
        assertEquals(AccountLoginState(), controller.state.value)
        assertEquals(1, acquisitions)
        assertEquals(1, refreshes)
        assertNull(error)
    }

    @Test fun completedLoginRevokesQueuedCancellationAndRetiredCoreCannotBeReacquired() = runTest {
        var current = true
        var acquisitions = 0
        val release = CompletableDeferred<Unit>()
        var permit: (() -> Boolean)? = null
        val controller = AccountLoginController(this, { false }, {
            acquisitions++
            AccountLoginRequest({ current }, { receipt("first") }, { _, owns ->
                permit = owns
                release.await()
                JSONObject().put("status", "notFound")
            })
        }, {}, {})
        controller.start("chatgptDeviceCode")
        runCurrent()
        controller.cancel()
        runCurrent()
        assertTrue(permit!!.invoke())
        controller.completed(completion("first", true))
        // Evaluate from the writer dispatcher rather than the controller's Main lane.
        assertFalse(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { checkNotNull(permit).invoke() })
        release.complete(Unit)
        runCurrent()
        assertEquals(AccountLoginState(), controller.state.value)
        controller.start("chatgptDeviceCode")
        runCurrent()
        current = false
        controller.cancel()
        runCurrent()
        assertEquals(2, acquisitions)
        assertEquals(AccountLoginState(), controller.state.value)
    }

    @Test fun connectionRetirementRevokesOldWriterPermitBeforeNextAuthorization() = runTest {
        var serial = 0
        val firstCancel = CompletableDeferred<JSONObject>()
        var permit: (() -> Boolean)? = null
        val controller = AccountLoginController(this, { false }, {
            val id = "login-${++serial}"
            AccountLoginRequest({ true }, { receipt(id) }, { _, owns ->
                permit = owns
                firstCancel.await()
            })
        }, {}, {})
        controller.start("chatgptDeviceCode")
        runCurrent()
        controller.cancel()
        runCurrent()
        assertTrue(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { checkNotNull(permit).invoke() })
        controller.connectionLost()
        controller.start("chatgptDeviceCode")
        runCurrent()
        assertEquals("login-2", controller.state.value.id)
        assertFalse(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { checkNotNull(permit).invoke() })
        firstCancel.complete(JSONObject().put("status", "canceled"))
        runCurrent()
        assertEquals("login-2", controller.state.value.id)
        assertTrue(controller.state.value.protected)
    }
}
