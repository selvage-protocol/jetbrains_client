package dev.dontblameme.selvage.crdt

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.fail

/**
 * A Node driver process behind one JSON line per request and reply: the reply
 * is awaited for at most [REPLY_TIMEOUT_S] seconds, every line it writes to
 * stderr is kept for the failure message, and [close] ends the process within
 * [EXIT_TIMEOUT_S] seconds, forcibly if it has to. [name] opens the failure
 * messages, as the driver it names.
 */
abstract class NodeLineDriver(
    private val name: String,
    script: File,
    argument: String,
) : AutoCloseable {
    protected val process: Process =
        ProcessBuilder(TestPaths.node, script.absolutePath, argument)
            .directory(TestPaths.workspaceRoot)
            .start()
    protected val stdin: OutputStreamWriter = OutputStreamWriter(process.outputStream, Charsets.UTF_8)
    private val replies = LinkedBlockingQueue<String>()
    private val stderr = StringBuffer()

    init {
        pump("$name-stdout", process.inputStream) { replies.put(it) }
        pump("$name-stderr", process.errorStream) { stderr.append(it).append('\n') }
    }

    private fun pump(
        threadName: String,
        stream: java.io.InputStream,
        sink: (String) -> Unit,
    ) {
        Thread({
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines -> lines.forEach(sink) }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    /** Sends one request object and returns its reply, failing the test on a refusal or a timeout. */
    protected fun callRaw(
        op: String,
        request: YAny.Obj,
    ): YAny.Obj {
        val line = Json.stringify(request) ?: fail("cannot write $request")
        try {
            stdin.write(line)
            stdin.write("\n")
            stdin.flush()
        } catch (e: java.io.IOException) {
            fail("$name took no $op (alive: ${process.isAlive}): $e; stderr:\n$stderr")
        }
        val reply =
            replies.poll(REPLY_TIMEOUT_S, TimeUnit.SECONDS)
                ?: fail(
                    "$name gave no reply to $op in ${REPLY_TIMEOUT_S}s " +
                        "(alive: ${process.isAlive}); stderr:\n$stderr",
                )
        val parsed = Json.parse(reply) as? YAny.Obj ?: fail("$name answered $op with $reply")
        if (parsed["ok"] != YAny.Bool(true)) {
            fail("$name refused $op: ${(parsed["error"] as? YAny.Str)?.value}\nrequest: $line\nstderr:\n$stderr")
        }
        return parsed
    }

    override fun close() {
        runCatching { stdin.close() }
        if (!process.waitFor(EXIT_TIMEOUT_S, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(EXIT_TIMEOUT_S, TimeUnit.SECONDS)
        }
    }

    companion object {
        const val REPLY_TIMEOUT_S = 30L
        const val EXIT_TIMEOUT_S = 10L
    }
}
