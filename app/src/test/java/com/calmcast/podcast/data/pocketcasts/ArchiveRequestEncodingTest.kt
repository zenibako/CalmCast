package com.calmcast.podcast.data.pocketcasts

import org.junit.Assert.assertEquals
import org.junit.Test

class ArchiveRequestEncodingTest {

    private fun hex(bytes: ByteArray) = bytes.joinToString(" ") { "%02x".format(it) }

    @Test
    fun varintsUseSevenBitGroups() {
        assertEquals("08 01", hex(ProtoWriter().int64(1, 1).toByteArray()))
        assertEquals("08 ac 02", hex(ProtoWriter().int64(1, 300).toByteArray()))
        // A millisecond timestamp needs six bytes after the tag.
        assertEquals("08 80 a0 94 a5 8d 1d", hex(ProtoWriter().int64(1, 1_000_000_000_000).toByteArray()))
    }

    @Test
    fun archiveChangeIsEncodedAsSyncUpdateRequest() {
        val body = PocketCastsApi.encodeArchiveRequest(
            deviceId = "d",
            changes = listOf(PocketCastsApi.ArchiveChange("e", "p", archived = true, modifiedAt = 300)),
            now = 1
        )
        val episode = "0a 01 65 12 01 70 1a 02 08 01 22 03 08 ac 02"
        val record = "12 0f $episode"
        assertEquals("08 01 10 01 22 01 64 2a 11 $record", hex(body))
    }

    @Test
    fun unarchiveSendsExplicitFalse() {
        val body = PocketCastsApi.encodeArchiveRequest(
            deviceId = "d",
            changes = listOf(PocketCastsApi.ArchiveChange("e", "p", archived = false, modifiedAt = 1)),
            now = 1
        )
        assertEquals(true, hex(body).contains("1a 02 08 00"))
    }
}
