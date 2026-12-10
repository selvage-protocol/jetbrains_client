package dev.dontblameme.selvage.bench

import dev.dontblameme.selvage.crdt.Doc
import dev.dontblameme.selvage.crdt.Updates
import kotlin.system.measureTimeMillis

private var sink: Any? = null

private fun bench(
    name: String,
    warmupRuns: Int,
    runs: Int,
    work: () -> Unit,
) {
    repeat(warmupRuns) { work() }
    val times = ArrayList<Long>()
    repeat(runs) {
        var t = 0L
        t = measureTimeMillis { work() }
        times.add(t)
    }
    times.sort()
    println("$name medianMs=${times[times.size / 2]} minMs=${times.first()} all=$times")
}

/** A fragmented document: one large insert, then many scattered single char edits by two clients. */
private fun fragmentedDoc(
    path: String,
    baseChars: Int,
    edits: Int,
): Doc {
    val doc = Doc(1)
    val text = doc.getText(path)
    text.insert(0, "x".repeat(baseChars))
    val peer = Doc(2)
    Updates.applyUpdate(peer, Updates.encodeStateAsUpdate(doc))
    val rnd = kotlin.random.Random(42)
    repeat(edits) { i ->
        if (i % 2 == 0) {
            text.insert(rnd.nextInt(text.length), "y")
        } else {
            val p = peer.getText(path)
            p.insert(rnd.nextInt(p.length), "z")
            Updates.applyUpdate(doc, Updates.encodeStateAsUpdate(peer, Updates.encodeStateVector(doc)))
        }
    }
    return doc
}

fun main(args: Array<String>) {
    val only = args.toSet()
    if (only.isEmpty() || "typing" in only) {
        val path = "a.txt"
        val doc = fragmentedDoc(path, 120_000, 4000)
        val text = doc.getText(path)
        var observed = 0L
        text.observe { observed += it.delta.size }
        bench("ytextInsertDeleteEndObserved", 5, 5) {
            repeat(200) {
                text.insert(text.length, "q")
                text.delete(text.length - 1, 1)
            }
        }
        println("observed=$observed")
        bench("ytextToString120k4k", 1, 7) {
            sink = text.toString().length
        }
    }
    println("sink=$sink")
}
