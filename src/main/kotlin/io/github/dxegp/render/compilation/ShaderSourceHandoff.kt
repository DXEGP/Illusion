package io.github.dxegp.render.compilation

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

internal class ShaderSourceHandoff<Source : AutoCloseable>(private val loaded: CompletableFuture<Source>) {
    private val owned = AtomicBoolean()

    fun claim(): Boolean = owned.compareAndSet(false, true)

    fun releaseUnclaimed(failure: Throwable) {
        loaded.thenAccept { source ->
            if (claim()) {
                try { source.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            }
        }
    }
}
