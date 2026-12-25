package com.atp.transfer.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingLogicTest {

    @Test
    fun sha256Hex_matchesKnownVector() {
        // Well-known SHA-256("abc") test vector.
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PairingLogic.sha256Hex("abc")
        )
        assertTrue(PairingLogic.isSha256Hex(PairingLogic.sha256Hex("token")))
        assertFalse(PairingLogic.isSha256Hex("not-a-hash"))
        assertFalse(PairingLogic.isSha256Hex(null))
    }

    @Test
    fun generateToken_isPrefixedAndUnique() {
        val a = PairingLogic.generateToken()
        val b = PairingLogic.generateToken()
        assertTrue(a.startsWith("atp_"))
        // 32 random bytes -> 43 chars of unpadded URL-safe base64.
        assertEquals(4 + 43, a.length)
        assertNotEquals(a, b)
    }

    @Test
    fun hashesEqual_requiresExactMatch() {
        val hash = PairingLogic.sha256Hex("secret")
        assertTrue(PairingLogic.hashesEqual(hash, PairingLogic.sha256Hex("secret")))
        assertFalse(PairingLogic.hashesEqual(hash, PairingLogic.sha256Hex("other")))
        assertFalse(PairingLogic.hashesEqual(hash, null))
        assertFalse(PairingLogic.hashesEqual("", ""))
    }

    @Test
    fun isLoopbackAddress_onlyLoopback() {
        assertTrue(PairingLogic.isLoopbackAddress("127.0.0.1"))
        assertTrue(PairingLogic.isLoopbackAddress("::1"))
        assertTrue(PairingLogic.isLoopbackAddress("0:0:0:0:0:0:0:1"))
        assertFalse(PairingLogic.isLoopbackAddress("192.168.1.5"))
        assertFalse(PairingLogic.isLoopbackAddress("100.87.126.74"))
        assertFalse(PairingLogic.isLoopbackAddress(null))
    }

    @Test
    fun isParty_senderAndSnapshotRecipientsOnly() {
        val recipients = mapOf("bob" to false, "carol" to true)
        assertTrue(PairingLogic.isParty("alice", "alice", false, recipients))
        assertTrue(PairingLogic.isParty("bob", "alice", false, recipients))
        // Carol deleted it from her history; Dave was never a party
        // (e.g. joined after the broadcast snapshot was taken).
        assertFalse(PairingLogic.isParty("carol", "alice", false, recipients))
        assertFalse(PairingLogic.isParty("dave", "alice", false, recipients))
        // Sender who deleted their copy is no longer a party either,
        // unless they are also a recipient who has not deleted.
        assertFalse(PairingLogic.isParty("alice", "alice", true, recipients))
        assertTrue(
            PairingLogic.isParty("alice", "alice", true, mapOf("alice" to false))
        )
    }

    @Test
    fun shouldPurge_onlyWhenEveryPartyDeleted() {
        assertTrue(PairingLogic.shouldPurge(true, emptyList()))
        assertTrue(PairingLogic.shouldPurge(true, listOf(true, true)))
        assertFalse(PairingLogic.shouldPurge(true, listOf(true, false)))
        assertFalse(PairingLogic.shouldPurge(false, listOf(true)))
        assertFalse(PairingLogic.shouldPurge(false, emptyList()))
    }

    @Test
    fun selectBroadcastRecipients_activeApprovedExcludingSender() {
        val devices = listOf(
            PairingLogic.DeviceSnapshot("host", "Host", PairingLogic.STATUS_APPROVED, true),
            PairingLogic.DeviceSnapshot("bob", "Bob", PairingLogic.STATUS_APPROVED, true),
            PairingLogic.DeviceSnapshot("carol", "Carol", PairingLogic.STATUS_APPROVED, false),
            PairingLogic.DeviceSnapshot("dave", "Dave", PairingLogic.STATUS_PENDING, true),
            PairingLogic.DeviceSnapshot("erin", "Erin", PairingLogic.STATUS_REVOKED, true)
        )
        val snapshot = PairingLogic.selectBroadcastRecipients(devices, senderDeviceId = "host")
        assertEquals(listOf("bob"), snapshot.map { it.deviceId })
    }

    @Test
    fun deliveryStatusFor_recipientOwnAndSenderAggregate() {
        val statuses = mapOf(
            "bob" to PairingLogic.RECIPIENT_DELIVERED,
            "carol" to PairingLogic.RECIPIENT_PENDING
        )
        assertEquals("delivered", PairingLogic.deliveryStatusFor("bob", "alice", statuses))
        assertEquals("pending", PairingLogic.deliveryStatusFor("carol", "alice", statuses))
        assertEquals(
            "partially_delivered",
            PairingLogic.deliveryStatusFor("alice", "alice", statuses)
        )
        assertEquals(
            "delivered",
            PairingLogic.deliveryStatusFor(
                "alice", "alice",
                mapOf("bob" to PairingLogic.RECIPIENT_DELIVERED)
            )
        )
        assertEquals(
            "pending",
            PairingLogic.deliveryStatusFor("alice", "alice", emptyMap())
        )
    }
}
