package dev.feiniumusicgo.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AppUpdatesTest {
    private val installed = AppVersion(9L, "1.9")

    @Test fun disabledSkipsTheApi() = runBlocking {
        val result = checkForUpdate(false, installed) { error("Unexpected update request") }
        assertEquals(UpdateResult.Disabled, result)
    }

    @Test fun missingApiDoesNotClaimTheAppIsCurrent() = runBlocking {
        assertEquals(UpdateResult.NotConfigured, checkForUpdate(true, installed, null))
    }

    @Test fun comparesVersionCodesAndPassesInstalledVersion() = runBlocking {
        val newer = AppVersion(10L, "1.10")
        val result = checkForUpdate(true, installed) { current ->
            assertEquals(installed, current)
            newer
        }
        assertEquals(UpdateResult.Available(newer), result)
        assertEquals(UpdateResult.UpToDate, checkForUpdate(true, installed) { installed })
        assertEquals(UpdateResult.UpToDate, checkForUpdate(true, installed) { AppVersion(8L, "2.0") })
    }
}
