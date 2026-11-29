package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class RequestStateProjectionTest {
    @Test fun unrelatedReceiptsDoNotInvalidateSelectedControls() {
        val selected = setOf("account", "accountLogout", "accountSessionSwitch", "accountVoice")
        val first = setOf("account", "queue:old", "mcp")
        val second = setOf("account", "queue:new", "timeline", "models")
        assertEquals(setOf("account"), requestKeys(first, selected))
        assertEquals(requestKeys(first, selected), requestKeys(second, selected))
        assertNotEquals(requestKeys(second, selected), requestKeys(second + "accountVoice", selected))
    }

    @Test fun dynamicFamilyRetainsOtherRegistrationInSameConnectionOnly() {
        val active = setOf("envStatus:7:local", "envInfo:7:remote", "environmentAdd:7:remote",
            "environmentAdd:8:remote", "environmentAdd:70:remote", "account")
        assertEquals(setOf("envStatus:7:local", "environmentAdd:7:remote"),
            requestKeys(active, setOf("envStatus:7:local"), "environmentAdd:7:"))
        assertEquals(setOf("environmentAdd:8:remote"), requestKeys(active, emptySet(), "environmentAdd:8:"))
        assertTrue(requestKeys(active, setOf("unknown")).isEmpty())
    }
}
