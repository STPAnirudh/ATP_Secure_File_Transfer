package com.atp.transfer.protocol

import java.security.MessageDigest

/**
 * Naming for in-progress (".part") vault files.
 *
 * The old scheme was "<filename>.part", so two concurrent transfers of
 * same-named files (e.g. two devices both sending "photo.jpg")
 * overwrote each other's partial data. The name is now keyed
 * deterministically by transfer_id — the protocol carries one in
 * TRANSFER_INIT / RESUME_REQ and in every chunk — so a resumed
 * transfer finds its own partial file again, while different
 * transfers never collide:
 *
 *     "<transferId>__<filename>.part"
 *
 * Names still end in ".part", so vault listings that hide partial
 * files keep working unchanged.
 */
object PartFiles {

    private const val MAX_PART_NAME_LENGTH = 200
    private val SAFE_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

    fun partFileName(transferId: String?, filename: String): String {
        val cleanName = filename.substringAfterLast('/').substringAfterLast('\\')
            .ifBlank { "download.bin" }
        val key = transferKey(transferId)
        val suffix = ".part"
        val budget = MAX_PART_NAME_LENGTH - key.length - 2 - suffix.length
        val trimmedName = if (cleanName.length <= budget) {
            cleanName
        } else {
            // Keep the extension so the final rename target stays
            // recognisable; the transfer key keeps names unique.
            val dot = cleanName.lastIndexOf('.')
            val extension = if (dot > 0) cleanName.substring(dot) else ""
            val stemBudget = (budget - extension.length).coerceAtLeast(1)
            cleanName.take(stemBudget) + extension
        }
        return "${key}__$trimmedName$suffix"
    }

    /** Pre-Phase-3 name, adopted on resume so old partials still work. */
    fun legacyPartFileName(filename: String): String =
        filename.substringAfterLast('/').substringAfterLast('\\') + ".part"

    fun isPartFile(name: String): Boolean = name.endsWith(".part")

    /** True for any transfer's partial file for [filename] (purge use). */
    fun isPartFileFor(partName: String, filename: String): Boolean {
        val cleanName = filename.substringAfterLast('/').substringAfterLast('\\')
        return partName == legacyPartFileName(cleanName) ||
            (partName.endsWith("__$cleanName.part"))
    }

    /**
     * A filesystem-safe, deterministic key for a transfer. Normal
     * UUID-style IDs are used as-is; anything else (path separators,
     * very long or blank IDs from a hostile/buggy client) is hashed,
     * so the key can never escape the vault directory.
     */
    private fun transferKey(transferId: String?): String {
        val id = transferId?.trim().orEmpty()
        if (SAFE_ID.matches(id)) return id
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8))
        return "t" + digest.joinToString("") { "%02x".format(it) }.take(32)
    }
}
