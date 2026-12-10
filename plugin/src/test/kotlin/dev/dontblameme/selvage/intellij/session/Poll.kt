package dev.dontblameme.selvage.intellij.session

import com.intellij.testFramework.PlatformTestUtil
import org.junit.Assert.fail
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * Waits for [condition], pumping the IDE event queue between checks so the
 * adapter's listeners run. On timeout the failure names what was waited for
 * and, when [observed] has state to report, that too.
 */
fun eventually(
    what: String,
    timeoutMs: Long = 10_000,
    observed: () -> String = { "" },
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        if (condition()) return
        if (System.nanoTime() > deadline) {
            val state = observed()
            fail("not within $timeoutMs ms: $what" + if (state.isEmpty()) "" else "; $state")
        }
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10))
    }
}
