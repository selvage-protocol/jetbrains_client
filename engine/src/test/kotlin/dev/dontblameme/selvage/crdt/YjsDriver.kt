package dev.dontblameme.selvage.crdt

import java.io.File
import kotlin.test.fail

/**
 * Real yjs behind `engine/src/test/node/yjs-driver.mjs`, one JSON line per request and reply.
 * Every reply is awaited for at most [REPLY_TIMEOUT_S] seconds, and [close] ends the process
 * within [EXIT_TIMEOUT_S] seconds, forcibly if it has to.
 */
class YjsDriver :
    NodeLineDriver(
        "yjs driver",
        File(TestPaths.workspaceRoot, "engine/src/test/node/yjs-driver.mjs")
            .also { check(it.isFile) { "the yjs driver is missing: $it" } },
        TestPaths.yjsNodeModules.absolutePath,
    ) {
    init {
        val versions = call("versions")
        val yjs = (versions["yjs"] as YAny.Str).value
        check(
            yjs.startsWith("13."),
        ) { "the differential test needs yjs 13.x, found $yjs in ${TestPaths.yjsNodeModules}" }
    }

    val versions: YAny.Obj by lazy { call("versions") }

    /** Sends one request and returns the reply; fails the test on an error or a timeout. */
    fun call(
        op: String,
        vararg args: Pair<String, Any?>,
    ): YAny.Obj {
        val request = YAny.Obj.of(listOf("op" to YAny.Str(op)) + args.map { (k, v) -> k to toAny(v) })
        return callRaw(op, request)
    }

    fun hex(
        op: String,
        key: String,
        vararg args: Pair<String, Any?>,
    ): ByteArray = (call(op, *args)[key] as YAny.Str).value.hexToBytes()

    companion object {
        fun toAny(v: Any?): YAny =
            when (v) {
                null -> YAny.Null
                is YAny -> v
                is String -> YAny.Str(v)
                is Boolean -> YAny.Bool(v)
                is Number -> YAny.Num(v.toDouble())
                is ByteArray -> YAny.Str(v.toHex())
                is List<*> -> YAny.Arr(v.map { toAny(it) })
                else -> throw IllegalArgumentException("cannot send $v")
            }
    }
}

/** Where the differential tests find the workspace, Node, yjs and the specification. */
object TestPaths {
    val workspaceRoot: File by lazy {
        File(
            System.getProperty("selvage.workspaceRoot")
                ?: fail("selvage.workspaceRoot is not set: run the tests through Gradle"),
        )
    }

    val node: String by lazy { System.getProperty("selvage.node") ?: "node" }

    /** The parents of the workspace root: the Selvage checkout that holds the sibling repositories. */
    private fun ancestors(): Sequence<File> = generateSequence(workspaceRoot.absoluteFile) { it.parentFile }

    val yjsNodeModules: File by lazy {
        System.getProperty("selvage.yjsNodeModules")?.let { explicit ->
            val dir = File(explicit)
            if (!File(dir, "yjs/package.json").isFile || !File(dir, "y-protocols/package.json").isFile) {
                fail("selvage.yjsNodeModules / SELVAGE_YJS_NODE_MODULES is $dir, which holds no yjs and y-protocols")
            }
            return@lazy dir
        }
        // The pinned install beside the driver (`npm ci` in `engine/src/test/node`), then a sibling client's.
        val candidates =
            listOf(File(workspaceRoot, "engine/src/test/node/node_modules")) +
                ancestors()
                    .flatMap { sequenceOf(File(it, "vscode_client/node_modules"), File(it, "web_client/node_modules")) }
                    .toList()
        candidates.firstOrNull { File(it, "yjs/package.json").isFile && File(it, "y-protocols/package.json").isFile }
            ?: fail(
                "no yjs for the differential test: set SELVAGE_YJS_NODE_MODULES (or -Pselvage.yjsNodeModules) " +
                    "to a node_modules holding yjs 13.x and y-protocols; looked in ${candidates.joinToString()}",
            )
    }

    /** Resolved by the build, which tracks the vectors as an input: the named checkout, else the sibling one. */
    val specification: File by lazy {
        System.getProperty("selvage.specification")?.let { File(it) }
            ?: fail("no specification checkout: set SELVAGE_SPECIFICATION (or -Pselvage.specification)")
    }
}
