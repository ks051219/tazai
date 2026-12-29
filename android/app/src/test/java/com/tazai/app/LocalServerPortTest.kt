package com.tazai.app

import com.tazai.app.core.FORMAL_LOCAL_SERVER_PORT
import com.tazai.app.core.TEST_LOCAL_SERVER_PORT
import com.tazai.app.core.localServerPortCandidates
import com.tazai.app.core.localServerPortForPackage
import com.tazai.app.core.tryStartLocalServer
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalServerPortTest {

    @Test
    fun packageNameSelectsSeparatePorts() {
        assertEquals(FORMAL_LOCAL_SERVER_PORT, localServerPortForPackage("com.tazai.app"))
        assertEquals(TEST_LOCAL_SERVER_PORT, localServerPortForPackage("com.tazai.app.test"))
        assertEquals(FORMAL_LOCAL_SERVER_PORT, localServerPortForPackage("com.example.other"))
    }

    @Test
    fun candidatesAdvanceFromPreferredPort() {
        assertEquals(listOf(18766, 18767, 18768), localServerPortCandidates(18766, attempts = 3))
        assertEquals(listOf(65535), localServerPortCandidates(65535, attempts = 3))
    }

    @Test
    fun startRetriesAdjacentPortsOnBindFailure() {
        val tried = mutableListOf<Int>()
        val result = tryStartLocalServer(TEST_LOCAL_SERVER_PORT) { candidate ->
            tried += candidate
            if (candidate < TEST_LOCAL_SERVER_PORT + 2) -3 else 0
        }
        assertEquals(0 to TEST_LOCAL_SERVER_PORT + 2, result)
        assertEquals(listOf(18766, 18767, 18768), tried)
    }

    @Test
    fun startDoesNotRetryNonBindErrors() {
        var calls = 0
        val result = tryStartLocalServer(FORMAL_LOCAL_SERVER_PORT) {
            calls += 1
            -2
        }
        assertEquals(-2 to FORMAL_LOCAL_SERVER_PORT, result)
        assertEquals(1, calls)
    }

    @Test
    fun startReportsFailureAfterAllCandidates() {
        var calls = 0
        val result = tryStartLocalServer(FORMAL_LOCAL_SERVER_PORT) {
            calls += 1
            -3
        }
        assertEquals(-3 to FORMAL_LOCAL_SERVER_PORT, result)
        assertEquals(10, calls)
    }
}
