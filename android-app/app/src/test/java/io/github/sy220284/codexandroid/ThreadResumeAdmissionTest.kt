package io.github.sy220284.codexandroid

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThreadResumeAdmissionTest {
    @Test fun loadedIdleAndActiveUseIdentityOnly() = runBlocking {
        val calls = mutableListOf<String?>()
        assertTrue(ThreadResumeAdmission.isLoaded("selected") { cursor ->
            calls.add(cursor)
            if (cursor == null) JSONObject("""{"data":["other"],"nextCursor":"next"}""")
            else JSONObject("""{"data":["selected"],"nextCursor":null}""")
        })
        assertEquals(listOf(null, "next"), calls)
        val params = ThreadResumeAdmission.params("selected", "/workspace", true, true)
        assertEquals(setOf("threadId", "excludeTurns"), params.keys().asSequence().toSet())
    }

    @Test fun unloadedRestoresIsolatedRootAndRejectsInvalidPagination() = runBlocking {
        assertFalse(ThreadResumeAdmission.isLoaded("selected") {
            JSONObject("""{"data":["other"],"nextCursor":null}""")
        })
        val params = ThreadResumeAdmission.params("selected", "/workspace", true, false)
        assertEquals("/workspace", params.getString("cwd"))
        assertEquals("/workspace", params.getJSONArray("runtimeWorkspaceRoots").getString(0))
        val failure = runCatching {
            ThreadResumeAdmission.isLoaded("selected") {
                JSONObject("""{"data":[],"nextCursor":"repeat"}""")
            }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }
}
