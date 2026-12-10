package dev.dontblameme.selvage.engine

import dev.dontblameme.selvage.crdt.NodeLineDriver
import dev.dontblameme.selvage.crdt.TestPaths
import dev.dontblameme.selvage.crdt.YAny
import java.io.File
import kotlin.test.fail

/**
 * The TypeScript engine `vscode_client`, `nvim_client` and `web_client` share, behind
 * `engine/src/test/node/ts-peer.mjs`: one JSON line per request and reply. Every reply is awaited
 * for at most [REPLY_TIMEOUT_S] seconds, and [close] ends the process within [EXIT_TIMEOUT_S]
 * seconds, forcibly if it has to.
 */
class TsPeer :
    NodeLineDriver(
        "the TypeScript peer",
        File(TestPaths.workspaceRoot, "engine/src/test/node/ts-peer.mjs")
            .also { check(it.isFile) { "the TypeScript driver is missing: $it" } },
        vscodeClient.absolutePath,
    ) {
    /** Sends one request and returns the reply; fails the test on a refusal or a timeout. */
    fun call(
        op: String,
        vararg args: Pair<String, YAny>,
    ): YAny.Obj = callRaw(op, YAny.Obj.of(listOf("op" to YAny.Str(op)) + args))

    override fun close() {
        if (process.isAlive) {
            runCatching {
                stdin.write("{\"op\":\"quit\"}\n")
                stdin.flush()
            }
        }
        super.close()
    }

    companion object {
        /** What the driver imports from the checkout's `node_modules`. */
        private val PACKAGES = listOf("ws", "yjs", "y-protocols", "lib0")

        /**
         * The `vscode_client` checkout whose engine the driver loads: SELVAGE_VSCODE_CLIENT (or
         * -Pselvage.vscodeClient), else the sibling checkout found by walking up. Its packages must
         * be installed; this says how when they are not.
         */
        val vscodeClient: File by lazy {
            val named = System.getProperty("selvage.vscodeClient")
            val candidates =
                if (named != null) {
                    listOf(File(named))
                } else {
                    generateSequence(TestPaths.workspaceRoot.absoluteFile) { it.parentFile }
                        .map { File(it, "vscode_client") }
                        .toList()
                }
            val dir =
                candidates.firstOrNull { File(it, "src/engine/relay.ts").isFile }
                    ?: fail(
                        "no vscode_client checkout for the cross-implementation test: set SELVAGE_VSCODE_CLIENT " +
                            "(or -Pselvage.vscodeClient) to one; looked in ${candidates.joinToString()}",
                    )
            val missing = PACKAGES.filterNot { File(dir, "node_modules/$it/package.json").isFile }
            if (missing.isNotEmpty()) {
                fail("$dir has no node_modules for ${missing.joinToString()}: run `npm ci` there")
            }
            dir
        }
    }
}

fun YAny.Obj.str(key: String): String? = (this[key] as? YAny.Str)?.value

fun YAny.Obj.num(key: String): Long? = (this[key] as? YAny.Num)?.value?.toLong()

fun YAny.Obj.obj(key: String): YAny.Obj? = this[key] as? YAny.Obj

fun YAny.Obj.arr(key: String): List<YAny> = (this[key] as? YAny.Arr)?.items ?: emptyList()

fun YAny.Obj.strings(key: String): List<String> = arr(key).mapNotNull { (it as? YAny.Str)?.value }
