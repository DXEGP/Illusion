package io.github.dxegp.diagnostics

import java.io.FileWriter
import kotlin.collections.iterator

/**
 * 退出卡死看守：只在**见过一次** `Render thread` 之后才判退出，否则慢启动会被误判成关停卡死。
 * 判定成立时必须 `System.exit(1)`，否则启动器作为父进程会一直等下去。
 */
object D3D12ExitWatchdog {
    private const val GRACE_MS = 15_000L

    @Volatile
    private var started = false

    @JvmStatic
    fun start(renderThread: Thread) {
        if (started) return
        started = true

        val watchdog = Thread({
            try {
                renderThread.join()
                Thread.sleep(GRACE_MS)
                dumpAndExit()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "backend-exit-watchdog")
        watchdog.isDaemon = true
        watchdog.start()
    }

    private fun dumpAndExit() {
        val msg = buildString {
            append("WATCHDOG: render thread exited more than ${GRACE_MS / 1000}s ago\n")
            for ((t, stack) in Thread.getAllStackTraces()) {
                append("Thread ").append(t.name)
                    .append(" [").append(t.state).append("] daemon=")
                    .append(t.isDaemon).append('\n')
                for (el in stack) {
                    append("    at ").append(el).append('\n')
                }
            }
        }
        System.err.println(msg)
        System.err.flush()
        try {
            val path = System.getProperty("java.io.tmpdir") ?: "."
            FileWriter("${path}\\backend-java.log", true).use { it.write("${msg}\n") }
        } catch (ignored: Exception) {
        }
        System.err.println("WATCHDOG: System.exit(1)")
        System.exit(1)
    }
}
