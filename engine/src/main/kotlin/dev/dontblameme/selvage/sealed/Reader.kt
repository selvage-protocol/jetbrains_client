package dev.dontblameme.selvage.sealed

import dev.dontblameme.selvage.crdt.DecodeException
import dev.dontblameme.selvage.crdt.Sync
import dev.dontblameme.selvage.crdt.SyncMessage

/** §6.1's local report for a refused frame, in the table's order. */
enum class DropReason(
    val wire: String,
) {
    BAD_ENVELOPE("bad_envelope"),
    UNKNOWN_KIND("unknown_kind"),
    UNKNOWN_EPOCH("unknown_epoch"),
    UNCOMMITTED_KEY("uncommitted_key"),
    REPLAYED_COUNTER("replayed_counter"),
    BAD_SIGNATURE("bad_signature"),
    BAD_AEAD("bad_aead"),
    BAD_PAYLOAD("bad_payload"),
    STALE_ISSUED("stale_issued"),
    UNAUTHORISED_CONTENT("unauthorised_content"),
}

/** A reader's verdict on one frame; [sender] is the key id in hex once the envelope parsed. */
class Verdict(
    val reason: DropReason?,
    val sender: String? = null,
    val kind: Long? = null,
    val counter: Long? = null,
    val plaintext: ByteArray = ByteArray(0),
    val payload: Payload? = null,
    /**
     * The committed public key whose signature actually verified, when the frame carried content.
     *
     * Additive: [sender] stays the envelope's key id, and this is the full key behind it, so a
     * caller that must attribute an accepted frame (the reciprocal census) never reads an id or
     * the first candidate of a colliding id. Null on a refusal, which nothing accepted.
     */
    val verified: ByteArray? = null,
    /** Neither applied nor refused: a closing before any verified state. It moves no mark. */
    val ignored: Boolean = false,
) {
    val ok: Boolean get() = reason == null && !ignored
}

/** A key a state commits: the key, its id, its spelling, and what the state says of it. */
class Committed(
    val key: ByteArray,
    val id: String,
    val spelling: String,
    val role: Role,
    val peerId: String,
)

/** The two receiver checks a conformance run can switch off to show the vectors catch them. */
enum class ReaderGuard(
    val wire: String,
) {
    IGNORE_ISSUED("ignore-issued"),
    IGNORE_ROLES("ignore-roles"),
}

/**
 * A receiver of one room's sealed frames (`CANONICAL.md` §6.1, `PROTOCOL.md` §13.2–§13.3): the
 * frame key and host key the invite carries, the keys the applied state commits, and the marks.
 */
class Reader(
    val roomId: String,
    roomKey: ByteArray,
    val hostKey: ByteArray,
) {
    val frameKey: ByteArray = Frames.frameKey(roomId, roomKey)
    private val hostId: String = Bytes.hex(SessionKey.keyId(hostKey))

    /** The applied state's keys, by spelling, ordered by spelling. */
    var committed: Map<String, Committed> = emptyMap()
        private set
    private var byId: Map<String, List<Committed>> = emptyMap()

    /** Insertion-ordered: `advance` reinserts, so iteration is least-to-most-recent. */
    val marks = LinkedHashMap<String, Long>()

    /** Key ids an applied state has committed, whose marks are kept while the room's keys are. */
    private val everCommitted = HashSet<String>()

    /** Key ids announced since the last state; for those no state has committed, that state decides the mark. */
    private val announcedOnly = HashSet<String>()
    var listing: List<String> = emptyList()
        private set
    val holds = HashMap<String, List<String>>()
    var issued = 0L
    var ended = false
    val guards = HashSet<ReaderGuard>()

    val entries: Collection<Committed> get() = committed.values

    fun byKeyId(id: String): List<Committed> = byId[id].orEmpty()

    fun spellingOf(id: String): String? = byId[id]?.firstOrNull()?.spelling

    fun roleOfKey(key: ByteArray): Role? = committedOf(key)?.role

    /** The committed entry whose key is [key], whatever its id collides with. */
    fun committedOf(key: ByteArray): Committed? = committed.values.firstOrNull { it.key.contentEquals(key) }

    fun read(frame: ByteArray): Verdict {
        val envelope = Envelope.parse(frame) ?: return Verdict(DropReason.BAD_ENVELOPE)
        if (envelope.kind > 4) return refused(DropReason.UNKNOWN_KIND, envelope)
        if (envelope.epoch != 0L) return refused(DropReason.UNKNOWN_EPOCH, envelope)
        return if (envelope.kind == 4L) readAnnouncement(envelope) else readOrdinary(envelope)
    }

    /** The host applies the state it publishes to its own reader. */
    fun applyOwn(state: RoomState) = applyState(state)

    private fun readOrdinary(envelope: Envelope): Verdict {
        val id = Bytes.hex(envelope.keyId)
        val kind = envelope.kind
        val candidates =
            if (kind == 1L || kind == 2L) {
                if (id == hostId) listOf(hostKey) else emptyList()
            } else {
                byKeyId(id).map { it.key }
            }
        if (candidates.isEmpty()) return refused(DropReason.UNCOMMITTED_KEY, envelope)
        if ((kind == 0L || kind == 3L) &&
            replayed(id, envelope.counter)
        ) {
            return refused(DropReason.REPLAYED_COUNTER, envelope)
        }
        val sender =
            candidates.firstOrNull { Frames.authentic(roomId, envelope, it) }
                ?: return refused(DropReason.BAD_SIGNATURE, envelope)
        val plaintext = Frames.opens(roomId, frameKey, envelope) ?: return refused(DropReason.BAD_AEAD, envelope)
        val payload = Payload.read(kind, plaintext) ?: return refused(DropReason.BAD_PAYLOAD, envelope)
        // A closing before any verified state is ignored, neither applied nor refused: it
        // moves neither mark, so the state below it still applies when it arrives.
        if (kind == 2L && payload is Payload.Closing && issued == 0L) {
            return Verdict(null, id, kind, envelope.counter, plaintext, payload, null, ignored = true)
        }
        val stated = payload.stated
        if (stated != null && stated <= issued && ReaderGuard.IGNORE_ISSUED !in guards) {
            return refused(DropReason.STALE_ISSUED, envelope)
        }
        if (kind == 0L && ReaderGuard.IGNORE_ROLES !in guards && isContent(plaintext) &&
            roleOfKey(sender) == Role.VIEWER
        ) {
            return refused(DropReason.UNAUTHORISED_CONTENT, envelope)
        }
        if (kind == 0L || kind == 3L) advance(id, envelope.counter)
        val attributed = if (kind == 0L) sender else null
        when (payload) {
            is Payload.State -> {
                applyState(payload.state)
            }

            is Payload.Closing -> {
                issued = payload.issued
                ended = true
            }

            is Payload.Holds -> {
                holds[id] = boundedHolds(payload.holds)
            }

            else -> {}
        }
        return Verdict(null, id, kind, envelope.counter, plaintext, payload, attributed)
    }

    private fun readAnnouncement(envelope: Envelope): Verdict {
        val plaintext = Frames.opens(roomId, frameKey, envelope) ?: return refused(DropReason.BAD_AEAD, envelope)
        val announcement = Payload.readAnnouncement(plaintext) ?: return refused(DropReason.BAD_PAYLOAD, envelope)
        val key = KeyCodec.decode(announcement.key) ?: return refused(DropReason.BAD_PAYLOAD, envelope)
        val id = Bytes.hex(SessionKey.keyId(key))
        if (id != Bytes.hex(envelope.keyId)) return refused(DropReason.UNCOMMITTED_KEY, envelope)
        if (!Frames.authentic(roomId, envelope, key)) return refused(DropReason.BAD_SIGNATURE, envelope)
        if (replayed(id, envelope.counter)) return refused(DropReason.REPLAYED_COUNTER, envelope)
        advance(id, envelope.counter)
        announcedOnly.add(id)
        return Verdict(null, id, envelope.kind, envelope.counter, plaintext, announcement)
    }

    private fun applyState(state: RoomState) {
        val next = ArrayList<Committed>()
        for ((spelling, entry) in state.peers) {
            val key = KeyCodec.decode(spelling) ?: continue
            next.add(Committed(key, Bytes.hex(SessionKey.keyId(key)), spelling, entry.role, entry.peerId))
        }
        next.sortBy { it.spelling }
        committed = next.associateByTo(LinkedHashMap()) { it.spelling }
        byId = next.groupBy { it.id }
        // CANONICAL §6.1: an announced key's mark is held until the state that does not commit it.
        everCommitted.addAll(byId.keys)
        for (id in announcedOnly) if (id !in everCommitted) marks.remove(id)
        announcedOnly.clear()
        listing = state.listing.filter(Payload::usablePath)
        issued = state.issued
    }

    private fun replayed(
        id: String,
        counter: Long,
    ) = counter <= (marks[id] ?: 0L)

    private fun advance(
        id: String,
        counter: Long,
    ) {
        val mark = maxOf(marks[id] ?: 0L, counter)
        // Reinsertion keeps the map in least-to-most-recently-advanced order, which is the
        // order the cap prunes in.
        marks.remove(id)
        marks[id] = mark
        if (marks.size > MAX_MARKS) pruneMarks()
    }

    /** Drops the oldest marks no applied state commits, until the cap holds again. */
    private fun pruneMarks() {
        val committedIds = byId.keys
        val iterator = marks.keys.iterator()
        while (marks.size > MAX_MARKS && iterator.hasNext()) {
            val id = iterator.next()
            if (id !in committedIds) iterator.remove()
        }
    }

    /**
     * A hold set cut to the listing ceiling, the unusable paths already dropped.
     *
     * The ceiling binds the host's seal; a receiver that kept a whole hold set a sender wrote
     * past it would rebuild the open set from it after every frame. The cut is the listing
     * walk's own rule: stop where the seal stops.
     */
    private fun boundedHolds(paths: List<String>): List<String> {
        val kept = ArrayList<String>()
        var bytes = 0L
        for (path in paths) {
            if (!Payload.usablePath(path)) continue
            val size = path.toByteArray(Charsets.UTF_8).size.toLong()
            if (kept.size >= MAX_HOLDS_PATHS || bytes + size > MAX_HOLDS_BYTES) break
            kept.add(path)
            bytes += size
        }
        return kept
    }

    private fun refused(
        reason: DropReason,
        envelope: Envelope,
    ) = Verdict(reason, Bytes.hex(envelope.keyId), envelope.kind, envelope.counter)

    companion object {
        /** The most replay marks kept for keys no applied state commits (`PROTOCOL.md` §13.3's sanctioned cap). */
        const val MAX_MARKS = 1024

        /** The listing ceiling a hold set is cut to: `listing_paths` and `listing_path_bytes_total` in `limits.json`. */
        const val MAX_HOLDS_PATHS = Payload.MAX_LISTING_PATHS
        const val MAX_HOLDS_BYTES = Payload.MAX_LISTING_BYTES

        /**
         * Whether a `kind = 0` plaintext carries document content: a SyncStep2 or an Update
         * anywhere in its stream, not only in its first message (§6.1 step 10). The walk is
         * [Sync.read], the one the applier reads the frame with; where it stops at a truncated
         * message, what it has already seen is what the frame carries.
         */
        fun isContent(plaintext: ByteArray): Boolean {
            var content = false
            try {
                Sync.read(plaintext) { if (it is SyncMessage.Step2 || it is SyncMessage.Update) content = true }
            } catch (e: DecodeException) {
                return content
            }
            return content
        }
    }
}
