package dev.dontblameme.selvage.crdt

import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdatesTest {
    private val path = "src/main.rs"

    private class Recorder(
        doc: Doc,
    ) {
        val updates = ArrayList<ByteArray>()
        val origins = ArrayList<Any?>()
        val locals = ArrayList<Boolean>()

        init {
            doc.onUpdate { update, origin, local ->
                updates.add(update)
                origins.add(origin)
                locals.add(local)
            }
        }
    }

    @Test
    fun a_state_update_rebuilds_the_replica() {
        val doc = Doc(7)
        doc.getText(path).insert(0, "hello world")
        doc.getText(path).delete(0, 6)
        doc.getText("other").insert(0, "x")
        val copy = Doc(8)
        Updates.applyUpdate(copy, Updates.encodeStateAsUpdate(doc))
        assertEquals("world", copy.getText(path).toString())
        assertEquals("x", copy.getText("other").toString())
        assertEquals(doc.store.stateVector(), copy.store.stateVector())
        assertContentEquals(Updates.encodeStateAsUpdate(doc), Updates.encodeStateAsUpdate(copy))
    }

    @Test
    fun the_fixture_update_decodes_to_its_parts() {
        val update = "0101050004010b7372632f6d61696e2e72730361626300".hexToBytes()
        val decoded = Updates.decodeUpdate(update)
        assertEquals(1, decoded.structs.size)
        assertEquals(ID(5, 0), decoded.structs[0].id)
        assertEquals(3, decoded.structs[0].length)
        assertTrue(decoded.deleteSet.clients.isEmpty())
        assertEquals(mapOf(5L to 3L), Updates.decodeStateVector(Updates.encodeStateVector(mapOf(5L to 3L))))
    }

    @Test
    fun update_listeners_get_one_update_per_transaction_with_its_origin() {
        val doc = Doc(1)
        val recorder = Recorder(doc)
        doc.getText(path).insert(0, "ab", origin = "me")
        doc.transact("both") {
            doc.getText(path).insert(2, "c")
            doc.getText(path).delete(0, 1)
        }
        assertEquals(2, recorder.updates.size)
        assertEquals(listOf<Any?>("me", "both"), recorder.origins)
        assertEquals(listOf(true, true), recorder.locals)

        val peer = Doc(2)
        val peerRecorder = Recorder(peer)
        recorder.updates.forEach { Updates.applyUpdate(peer, it, "remote") }
        assertEquals("bc", peer.getText(path).toString())
        assertEquals(listOf(false, false), peerRecorder.locals)
        // Re-applying what the replica already has changes nothing and emits nothing.
        recorder.updates.forEach { Updates.applyUpdate(peer, it, "remote") }
        assertEquals(2, peerRecorder.updates.size)
    }

    @Test
    fun an_update_that_arrives_early_waits_for_the_one_before_it() {
        val doc = Doc(1)
        val recorder = Recorder(doc)
        doc.getText(path).insert(0, "a")
        doc.getText(path).insert(1, "b")
        doc.getText(path).insert(2, "c")
        val (u1, u2, u3) = recorder.updates

        val peer = Doc(2)
        Updates.applyUpdate(peer, u3)
        Updates.applyUpdate(peer, u2)
        assertEquals("", peer.getText(path).toString())
        assertNotNull(peer.store.pendingStructs)
        assertEquals(emptyMap<Long, Long>(), peer.store.stateVector())
        Updates.applyUpdate(peer, u1)
        assertEquals("abc", peer.getText(path).toString())
        assertNull(peer.store.pendingStructs)
    }

    @Test
    fun a_delete_of_unknown_content_waits_for_the_content() {
        val doc = Doc(1)
        val recorder = Recorder(doc)
        doc.getText(path).insert(0, "abc")
        doc.getText(path).delete(1, 1)
        val (insert, delete) = recorder.updates

        val peer = Doc(2)
        Updates.applyUpdate(peer, delete)
        assertNotNull(peer.store.pendingDs)
        Updates.applyUpdate(peer, insert)
        assertEquals("ac", peer.getText(path).toString())
        assertNull(peer.store.pendingDs)
    }

    @Test
    fun a_state_update_against_a_state_vector_carries_only_what_is_missing() {
        val doc = Doc(1)
        doc.getText(path).insert(0, "abc")
        val peer = Doc(2)
        Updates.applyUpdate(peer, Updates.encodeStateAsUpdate(doc))
        val sv = Updates.encodeStateVector(peer)
        doc.getText(path).insert(3, "d")
        peer.getText(path).insert(0, ">")
        val missing = Updates.encodeStateAsUpdate(doc, sv)
        assertEquals(listOf(ID(1, 3)), Updates.decodeUpdate(missing).structs.map { it.id })
        Updates.applyUpdate(peer, missing)
        assertEquals(">abcd", peer.getText(path).toString())
        assertContentEquals(missing, Updates.diffUpdate(Updates.encodeStateAsUpdate(doc), sv))
    }

    @Test
    fun merged_updates_apply_as_their_parts() {
        val doc = Doc(1)
        val recorder = Recorder(doc)
        doc.getText(path).insert(0, "abc")
        doc.getText(path).delete(0, 1)
        doc.getText(path).insert(2, "d")
        val merged = Updates.mergeUpdates(recorder.updates)
        val peer = Doc(2)
        Updates.applyUpdate(peer, merged)
        assertEquals("bcd", peer.getText(path).toString())
        assertContentEquals(Updates.mergeUpdates(listOf(merged)), merged)
    }

    @Test
    fun malformed_updates_are_refused() {
        val doc = Doc(1)
        for (bad in listOf("", "01", "0101", "01010500", "0101050004010b7372632f6d61696e2e7273036162")) {
            assertFailsWith<DecodeException>(bad) { Updates.applyUpdate(doc, bad.hexToBytes()) }
        }
        assertEquals("", doc.getText(path).toString())
        assertEquals(emptyMap<Long, Long>(), doc.store.stateVector())
    }

    /**
     * Client 9's "ok" at the root, then client 5's item 5:0 whose [dependency] names its own client
     * at its own clock or later. yjs integrates client 9 first and then throws a TypeError, with
     * "ok" left applied.
     */
    private fun ownClientDependency(dependency: String): ByteArray =
        Lib0Encoder()
            .apply {
                writeVarUint(2)
                writeVarUint(1)
                writeVarUint(9)
                writeVarUint(0)
                writeUint8(Content.STRING)
                writeVarUint(1)
                writeVarString("t")
                writeVarString("ok")
                writeVarUint(1)
                writeVarUint(5)
                writeVarUint(0)
                when (dependency) {
                    "origin" -> {
                        writeUint8(Struct.BIT8 or Content.STRING)
                        writeVarUint(5)
                        writeVarUint(3)
                    }

                    "rightOrigin" -> {
                        writeUint8(Struct.BIT7 or Content.STRING)
                        writeVarUint(5)
                        writeVarUint(0)
                    }

                    else -> {
                        writeUint8(Content.STRING)
                        writeVarUint(0)
                        writeVarUint(5)
                        writeVarUint(0)
                    }
                }
                writeVarString("x")
                writeVarUint(0)
            }.toByteArray()

    @Test
    fun a_dependency_on_the_items_own_client_at_or_after_it_is_refused_before_anything_integrates() {
        for (dependency in listOf("origin", "rightOrigin", "parentID")) {
            val doc = Doc(1)
            val recorder = Recorder(doc)
            assertFailsWith<DecodeException>(dependency) { Updates.applyUpdate(doc, ownClientDependency(dependency)) }
            assertEquals("", doc.getText("t").toString(), dependency)
            assertEquals(emptyMap<Long, Long>(), doc.store.stateVector(), dependency)
            assertTrue(recorder.updates.isEmpty(), dependency)
        }
    }

    /** Client [client]'s structs from [clock], each a string at the root "t" or a GC of that length. */
    private fun structsAt(
        client: Long,
        clock: Long,
        vararg structs: Any,
    ): ByteArray =
        Lib0Encoder()
            .apply {
                writeVarUint(1)
                writeVarUint(structs.size)
                writeVarUint(client)
                writeVarUint(clock)
                for (struct in structs) {
                    if (struct is String) {
                        writeUint8(Content.STRING)
                        writeVarUint(1)
                        writeVarString("t")
                        writeVarString(struct)
                    } else {
                        writeUint8(Struct.GC_REF)
                        writeVarUint((struct as Int).toLong())
                    }
                }
                writeVarUint(0)
            }.toByteArray()

    // The merge this guards must not loop for ever on a truncated skip length.
    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun a_clock_past_what_an_int_length_spans_is_refused_before_anything_integrates() {
        val doc = Doc(1)
        Updates.applyUpdate(doc, structsAt(5, 5, "a"))
        val pending = assertNotNull(doc.store.pendingStructs).update
        val recorder = Recorder(doc)
        // Merged into the pending update, the gap from clock 6 to 2^40 would be a skip.
        val far = structsAt(5, 1L shl 40, "b")
        assertFailsWith<DecodeException> { Updates.applyUpdate(doc, far) }
        assertContentEquals(pending, assertNotNull(doc.store.pendingStructs).update)
        assertFailsWith<DecodeException> { Updates.mergeUpdates(listOf(pending, far)) }
        // Two runs of deleted clocks whose merged length is past an Int.
        assertFailsWith<DecodeException> { Updates.applyUpdate(doc, structsAt(9, 0, Int.MAX_VALUE, 1, "c")) }
        assertEquals(emptyMap<Long, Long>(), doc.store.stateVector())
        assertTrue(recorder.updates.isEmpty())
        // The last clock a struct can end at is still accepted.
        Updates.applyUpdate(doc, structsAt(5, Int.MAX_VALUE - 1L, "d"))
        Updates.applyUpdate(doc, structsAt(9, 0, Int.MAX_VALUE - 1, "e"))
        assertEquals(mapOf(9L to Int.MAX_VALUE.toLong()), doc.store.stateVector())
    }

    /** Client 5's one item at the root "t", whose content is [ref] followed by [content]. */
    private fun itemWith(
        ref: Int,
        content: Lib0Encoder.() -> Unit,
    ): ByteArray =
        Lib0Encoder()
            .apply {
                writeVarUint(1)
                writeVarUint(1)
                writeVarUint(5)
                writeVarUint(0)
                writeUint8(ref)
                writeVarUint(1)
                writeVarString("t")
                content()
                writeVarUint(0)
            }.toByteArray()

    @Test
    fun a_count_past_the_bytes_left_is_refused_before_anything_is_allocated() {
        val count = Int.MAX_VALUE.toLong()
        val updates =
            mapOf(
                "json" to itemWith(Content.JSON) { writeVarUint(count) },
                "any" to itemWith(Content.ANY) { writeVarUint(count) },
                "array" to
                    itemWith(Content.ANY) {
                        writeVarUint(1)
                        writeUint8(117)
                        writeVarUint(count)
                    },
                "object" to
                    itemWith(Content.ANY) {
                        writeVarUint(1)
                        writeUint8(118)
                        writeVarUint(count)
                    },
            )
        for ((name, update) in updates) {
            val doc = Doc(1)
            assertFailsWith<DecodeException>(name) { Updates.applyUpdate(doc, update) }
            assertEquals(emptyMap<Long, Long>(), doc.store.stateVector(), name)
        }
        // A count the bytes left can hold is read as before.
        val doc = Doc(1)
        Updates.applyUpdate(
            doc,
            itemWith(Content.ANY) {
                writeVarUint(1)
                writeUint8(117)
                writeVarUint(1)
                writeUint8(120)
            },
        )
        assertEquals(mapOf(5L to 1L), doc.store.stateVector())
    }

    @Test
    fun generated_counts_past_the_bytes_left_are_refused_before_allocating() {
        val random = Random(20261003)

        // Shapes 0 to 3 build the four counted reads: a JSON list, an Any list, and the Any array
        // and object inside an Any list. Each element present takes the bytes in `perElement`
        // below, and itemWith adds one trailing byte after the content.
        fun update(
            shape: Int,
            claimed: Int,
            present: Int,
        ): ByteArray {
            fun Lib0Encoder.elements(count: Int) {
                repeat(count) {
                    when (shape) {
                        0 -> {
                            writeVarString("1")
                        }

                        3 -> {
                            writeVarString("")
                            writeUint8(120)
                        }

                        else -> {
                            writeUint8(120)
                        }
                    }
                }
            }
            return when (shape) {
                0 -> {
                    itemWith(Content.JSON) {
                        writeVarUint(claimed)
                        elements(present)
                    }
                }

                1 -> {
                    itemWith(Content.ANY) {
                        writeVarUint(claimed)
                        elements(present)
                    }
                }

                else -> {
                    itemWith(Content.ANY) {
                        writeVarUint(1)
                        writeUint8(if (shape == 2) 117 else 118)
                        writeVarUint(claimed)
                        elements(present)
                    }
                }
            }
        }
        repeat(48) { case ->
            val shape = case % 4
            val present = 1 + random.nextInt(3)
            val perElement = if (shape == 0 || shape == 3) 2 else 1
            val claimed =
                if (case < 4 || case % 3 == 2) {
                    Int.MAX_VALUE - random.nextInt(1024)
                } else {
                    present * perElement + 2 + random.nextInt(64)
                }
            val doc = Doc(1)
            assertFailsWith<DecodeException>("shape $shape claimed $claimed present $present") {
                Updates.applyUpdate(doc, update(shape, claimed, present))
            }
            assertEquals(emptyMap<Long, Long>(), doc.store.stateVector(), "shape $shape claimed $claimed")
        }
        for (shape in 0..3) {
            val present = 1 + random.nextInt(3)
            val doc = Doc(1)
            Updates.applyUpdate(doc, update(shape, present, present))
            val length = if (shape < 2) present.toLong() else 1L
            assertEquals(mapOf(5L to length), doc.store.stateVector(), "shape $shape present $present")
        }
    }

    @Test
    fun the_delete_set_merges_adjacent_and_overlapping_ranges() {
        val ds = DeleteSet()
        ds.add(1, 5, 2)
        ds.add(1, 0, 2)
        ds.add(1, 2, 3)
        ds.add(1, 10, 1)
        ds.add(2, 0, 1)
        ds.sortAndMerge()
        assertEquals(listOf(DeleteItem(0L, 7L), DeleteItem(10L, 1L)), ds.clients.getValue(1L).toList())
        assertTrue(ds.isDeleted(ID(1, 6)))
        assertFalse(ds.isDeleted(ID(1, 7)))
        assertTrue(ds.isDeleted(ID(1, 10)))
        assertFalse(ds.isDeleted(ID(3, 0)))
    }
}
