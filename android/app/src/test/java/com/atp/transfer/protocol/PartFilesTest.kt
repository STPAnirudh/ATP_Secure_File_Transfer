package com.atp.transfer.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PartFilesTest {

    @Test
    fun partFileName_sameFilenameDifferentTransfersDoNotCollide() {
        val a = PartFiles.partFileName("11111111-1111-1111-1111-111111111111", "photo.jpg")
        val b = PartFiles.partFileName("22222222-2222-2222-2222-222222222222", "photo.jpg")
        assertNotEquals(a, b)
        assertTrue(a.endsWith(".part"))
        assertTrue(b.endsWith(".part"))
    }

    @Test
    fun partFileName_deterministicForResume() {
        val id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        assertEquals(
            PartFiles.partFileName(id, "report.pdf"),
            PartFiles.partFileName(id, "report.pdf")
        )
    }

    @Test
    fun partFileName_hostileTransferIdCannotEscapeVault() {
        val name = PartFiles.partFileName("../../etc/passwd", "photo.jpg")
        assertFalse(name.contains("/"))
        assertFalse(name.contains(".."))
        assertTrue(name.endsWith("__photo.jpg.part"))
        // Deterministic even for hashed keys, so resume still works.
        assertEquals(name, PartFiles.partFileName("../../etc/passwd", "photo.jpg"))
        assertNotEquals(name, PartFiles.partFileName("../other", "photo.jpg"))
    }

    @Test
    fun partFileName_longFilenameIsTrimmedButKeepsExtension() {
        val longName = "a".repeat(300) + ".mp4"
        val name = PartFiles.partFileName(
            "11111111-1111-1111-1111-111111111111", longName
        )
        assertTrue(name.length <= 200)
        assertTrue(name.endsWith(".mp4.part"))
    }

    @Test
    fun isPartFileFor_matchesLegacyAndPerTransferNamesOnly() {
        assertTrue(PartFiles.isPartFileFor("photo.jpg.part", "photo.jpg"))
        assertTrue(
            PartFiles.isPartFileFor(
                PartFiles.partFileName("abc123", "photo.jpg"), "photo.jpg"
            )
        )
        assertFalse(PartFiles.isPartFileFor("photo.jpg", "photo.jpg"))
        assertFalse(
            PartFiles.isPartFileFor(
                PartFiles.partFileName("abc123", "other.jpg"), "photo.jpg"
            )
        )
        assertTrue(PartFiles.isPartFile("x.part"))
        assertFalse(PartFiles.isPartFile("x.part.jpg"))
    }
}
