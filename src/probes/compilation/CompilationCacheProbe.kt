package io.github.dxegp.probes.compilation

import io.github.dxegp.d3d12.shader.CompilationRevokedException
import io.github.dxegp.d3d12.shader.CompletedCompilationCache
import io.github.dxegp.render.compilation.ShaderSourceHandoff
import io.github.dxegp.render.compilation.VersionedPipelinePrewarm
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

fun main() {
    failedCompilationIsRetryable()
    generationRevocationRejectsInFlightResults()
    stagedPrewarmKeepsOwnershipUntilCloseOrTransfer()
    rejectedDispatchClosesPreparedPipeline()
    revocationAfterLastWorkerClosesPreparedPipeline()
    rejectedReloadReleasesUnclaimedSource()
    abandonedReloadLeavesClaimedSourceWithItsOwner()
    println("PASS: compilation generation and prewarm ownership")
}

private fun failedCompilationIsRetryable() {
    var attempts = 0
    val cache = CompletedCompilationCache<String> { it.length.toLong() }
    try {
        val generation = cache.generation
        check(runCatching {
            cache.getOrCompile(generation, "shader") {
                attempts++
                error("expected transient failure")
            }
        }.isFailure)
        check(cache.getOrCompile(generation, "shader") { attempts++; "compiled" } == "compiled")
        check(cache.getOrCompile(generation, "shader") { error("cached value was not reused") } == "compiled")
        check(attempts == 2)
    } finally {
        cache.close()
    }
}

private fun generationRevocationRejectsInFlightResults() {
    val cache = CompletedCompilationCache<String> { it.length.toLong() }
    try {
        val generation = cache.generation
        val revoked = runCatching {
            cache.getOrCompile(generation, "reload") {
                cache.invalidate()
                "stale"
            }
        }.exceptionOrNull()
        check(revoked is CompilationRevokedException)
    } finally {
        cache.close()
    }
}

private class Value : AutoCloseable {
    var closed = false
    override fun close() {
        check(!closed)
        closed = true
    }
}

private fun stagedPrewarmKeepsOwnershipUntilCloseOrTransfer() {
    val executor = Executor(Runnable::run)
    val owner = VersionedPipelinePrewarm<String, Value>()
    val value = Value()
    val prepared = owner.prepare(owner.generation, listOf("raster"), executor, { value }, { true })
    owner.invalidate()
    check(runCatching { owner.withPrepared(prepared) {} }.exceptionOrNull() is CompilationRevokedException)
    check(!value.closed)
    prepared.close()
    check(value.closed)

    val published = Value()
    owner.prepare(owner.generation, listOf("raster"), executor, { published }, { true }).use { ready ->
        owner.withPrepared(ready) { snapshot ->
            check(snapshot["raster"] === published)
            ready.transferOwnership()
        }
    }
    check(!published.closed)
    published.close()
    owner.close()
}

private fun rejectedDispatchClosesPreparedPipeline() {
    VersionedPipelinePrewarm<String, Value>().use { owner ->
        val compiled = Value()
        var submitted = 0
        val executor = Executor { task ->
            if (++submitted == 2) throw RejectedExecutionException("executor shutting down")
            task.run()
        }
        val failure = runCatching {
            owner.prepare(owner.generation, listOf("raster", "flipped"), executor, { compiled }, { true })
        }.exceptionOrNull()
        check(failure is RejectedExecutionException)
        check(compiled.closed)
    }
}

private fun revocationAfterLastWorkerClosesPreparedPipeline() {
    VersionedPipelinePrewarm<String, Value>().use { owner ->
        val compiled = Value()
        val executor = Executor { task ->
            task.run()
            owner.invalidate()
        }
        val failure = runCatching {
            owner.prepare(owner.generation, listOf("raster"), executor, { compiled }, { true })
        }.exceptionOrNull()
        check(failure is CompilationRevokedException)
        check(compiled.closed)
    }
}

private fun rejectedReloadReleasesUnclaimedSource() {
    val source = Value()
    val loaded = CompletableFuture<Value>()
    val handoff = ShaderSourceHandoff(loaded)
    val rejected = RejectedExecutionException("reload executor stopped")
    handoff.releaseUnclaimed(rejected)
    loaded.complete(source)
    handoff.releaseUnclaimed(rejected)
    check(source.closed)
    check(rejected.suppressed.isEmpty())
    check(!handoff.claim())
}

private fun abandonedReloadLeavesClaimedSourceWithItsOwner() {
    val source = Value()
    val handoff = ShaderSourceHandoff(CompletableFuture.completedFuture(source))
    check(handoff.claim())
    handoff.releaseUnclaimed(IllegalStateException("reload aborted after staging"))
    check(!source.closed)
    source.close()
}
