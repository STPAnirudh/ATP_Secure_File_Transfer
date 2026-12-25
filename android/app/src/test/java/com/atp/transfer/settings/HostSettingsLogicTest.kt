package com.atp.transfer.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class HostSettingsLogicTest {

    @Test
    fun sanitize_defaultsWhenNothingStored() {
        val values = HostSettingsLogic.sanitize(null, null, null)
        assertEquals(64 * 1024, values.chunkSize)
        assertEquals(16, values.maxClients)
        assertEquals(30, values.socketTimeoutSeconds)
    }

    @Test
    fun sanitize_repairsOutOfRangeStoredValues() {
        val values = HostSettingsLogic.sanitize(12345, 0, 9999)
        assertEquals(HostSettingsLogic.DEFAULT_CHUNK_SIZE, values.chunkSize)
        assertEquals(HostSettingsLogic.DEFAULT_MAX_CLIENTS, values.maxClients)
        assertEquals(
            HostSettingsLogic.DEFAULT_SOCKET_TIMEOUT_SECONDS,
            values.socketTimeoutSeconds
        )
    }

    @Test
    fun applyUpdate_persistsValidFieldsAndIgnoresInvalidOnes() {
        val current = HostSettingsValues()
        val updated = HostSettingsLogic.applyUpdate(
            current,
            chunkSize = 128 * 1024,
            maxClients = 4,
            socketTimeoutSeconds = 60
        )
        assertEquals(128 * 1024, updated.chunkSize)
        assertEquals(4, updated.maxClients)
        assertEquals(60, updated.socketTimeoutSeconds)

        // Invalid / absent fields leave the effective values untouched,
        // so a settings POST can never store something unusable.
        val unchanged = HostSettingsLogic.applyUpdate(
            updated,
            chunkSize = 999,
            maxClients = null,
            socketTimeoutSeconds = -5
        )
        assertEquals(updated, unchanged)
    }

    @Test
    fun applyUpdate_acceptsEveryChunkSizeTheSettingsPageOffers() {
        for (size in listOf(16 * 1024, 64 * 1024, 128 * 1024, 256 * 1024)) {
            val updated = HostSettingsLogic.applyUpdate(
                HostSettingsValues(), size, null, null
            )
            assertEquals(size, updated.chunkSize)
        }
    }
}
