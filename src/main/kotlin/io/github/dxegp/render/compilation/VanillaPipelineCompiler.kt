package io.github.dxegp.render.compilation

import com.mojang.jtracy.TracyClient
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.DepthStencilState
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.CompareOp
import com.mojang.renderpearl.api.pipeline.ShaderSource
import com.mojang.renderpearl.api.pipeline.ShaderType
import com.mojang.renderpearl.backend.api.BackendRenderPipeline
import com.mojang.renderpearl.util.ShaderCompileException
import io.github.dxegp.diagnostics.IllusionLogger
import io.github.dxegp.diagnostics.ShaderDumps
import io.github.dxegp.d3d12.backend.D3D12BindGroupEntry
import io.github.dxegp.d3d12.backend.D3D12CompiledRenderPipeline
import io.github.dxegp.d3d12.backend.D3D12PipelineBridge
import io.github.dxegp.d3d12.command.D3D12CommandEncoderBackend
import io.github.dxegp.d3d12.ffi.MCDRPipelineDesc
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.shader.CompilationRevokedException
import io.github.dxegp.d3d12.shader.D3D12CompiledShader
import io.github.dxegp.d3d12.shader.D3D12FallbackShaderSource
import io.github.dxegp.d3d12.shader.D3D12IntermediaryShaderModule
import io.github.dxegp.d3d12.shader.D3D12PipelineCompilation
import io.github.dxegp.d3d12.shader.D3D12PipelineCompiler
import io.github.dxegp.d3d12.shader.D3D12PipelineOrientation
import io.github.dxegp.d3d12.shader.D3D12PipelineReload
import io.github.dxegp.d3d12.shader.D3D12PipelineReloadRequest
import io.github.dxegp.d3d12.shader.D3D12PipelineVariants
import io.github.dxegp.d3d12.shader.D3D12ShaderIo
import io.github.dxegp.d3d12.shader.D3D12ShaderCompiler
import io.github.dxegp.d3d12.shader.FrontendReloadInstall
import io.github.dxegp.d3d12.shader.injectShaderDefines
import io.github.dxegp.render.frameprep.FramePrepPrograms
import io.github.dxegp.render.presentation.D3D12GUISplit
import io.github.dxegp.render.presentation.D3D12SceneDisplay
import io.github.dxegp.render.transparency.D3D12OitShaders
import net.minecraft.client.CloudStatus
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.ShaderDefines
import net.minecraft.client.renderer.oit.OitStage
import net.minecraft.resources.Identifier
import org.lwjgl.system.MemoryUtil
import org.lwjgl.util.shaderc.ShadercIncludeResult
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class VanillaPipelineCompiler(
    private val defaultShaderSource: ShaderSource?,
    private val pipelineVariants: D3D12PipelineVariants,
) : D3D12PipelineCompiler {
    private var pipelineCache: MutableMap<PipelineKey, D3D12CompiledRenderPipeline> = HashMap()
    private var pipelineSources = IdentityHashMap<RenderPipeline, ShaderSource?>()
    private val pendingPipelines = HashMap<PipelineKey, CompletableFuture<Unit>>()
    private val shaderSourceReaders = IdentityHashMap<ShaderSource, ShaderSourceReaders>()
    private val retiredShaderSources = WeakHashMap<ShaderSource, Unit>()
    private val shaderCache: MutableMap<ShaderCompilationKey, D3D12IntermediaryShaderModule> = LinkedHashMap()
    private var shaderCacheBytes = 0L
    private val pipelinePrewarm = VersionedPipelinePrewarm<RenderPipeline, ReloadPipelinePair>()
    private var glslCompiler: D3D12ShaderCompiler? = null
    @Volatile private var pipelineReload: PipelineReload? = null
    @Volatile private var publishedShaderSource: ShaderSource? = null
    @Volatile private var closed = false
    private var reloadRequest = 0L
    private var warmup: PipelineWarmup? = null
    private val preparedFrontends = IdentityHashMap<RenderPipeline, CompletableFuture<CompiledRenderPipeline.Pending>>()
    private val frontendJobs = mutableSetOf<CompletableFuture<CompiledRenderPipeline.Pending>>()
    private var frontendStopped = false
    private val reloadSources = WeakHashMap<ShaderSource, ReloadSource>()
    private val preparationExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "illusion-pipeline-prewarm").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    /** GLSL 转换并行执行，DXC 和 PSO 创建通过 [nativeCreation] 串行调用。 */
    private val preparationWorkers: ExecutorService = Executors.newFixedThreadPool(PREWARM_WORKERS) { runnable ->
        Thread(runnable, "illusion-pipeline-prewarm-worker").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val demandWorkers: ExecutorService = Executors.newFixedThreadPool(PREWARM_WORKERS) { runnable ->
        Thread(runnable, "illusion-pipeline-compile").apply { isDaemon = true }
    }

    /**
     * native PSO 创建（含 DXC 编译与磁盘缓存）没有并发契约：预热与按需编译的 worker 都经过这把锁，
     * 预热阶段仍可并行完成 shader 转换。见 docs/shaders/README.md §7。
     */
    private val nativeCreation = ReentrantLock(true)

    private class ReloadPipelinePair(
        val normal: D3D12CompiledRenderPipeline? = null,
        val flipped: D3D12CompiledRenderPipeline? = null,
    ) : AutoCloseable {
        override fun close() {
            var failure: Throwable? = null
            for (pipeline in listOfNotNull(normal, flipped)) {
                try { D3D12PipelineBridge.release(pipeline) } catch (cleanup: Throwable) {
                    if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
                }
            }
            failure?.let { throw it }
        }
    }

    private class PipelineReload(
        val owner: VanillaPipelineCompiler,
        val generation: Long,
        val prewarmGeneration: Long,
        val source: ShaderSource,
        val request: Long,
        val backgroundPipelines: List<RenderPipeline>,
    ) : D3D12PipelineReload {
        val sourceState = ReloadSource(generation)
        val preparation = CompletableFuture<Void>()
        var finished = false
        var published = false
        var preparationFinished = false
        var frontendFinished = false
        var framePrograms: FramePrepPrograms.Prepared? = null
        var frontendResults = ArrayList<CompiledRenderPipeline>()
    }

    private class ReloadSource(val generation: Long, var published: Boolean = false, var closed: Boolean = false)

    private class PipelineWarmup(val source: ShaderSource, val generation: Long, val worldPipelineCount: Int) {
        @Volatile var worldRequested = false
        @Volatile var completed = 0
    }

    private var reloadPrepared: VersionedPipelinePrewarm.Prepared<RenderPipeline, ReloadPipelinePair>? = null
    private var reloadPairs: Map<RenderPipeline, ReloadPipelinePair> = emptyMap()

    @Synchronized
    override fun requestPipelineReload(): Long {
        check(!closed) { "Pipeline compiler is closed" }
        warmup?.let(::clearWarmup)
        reloadRequest = Math.incrementExact(reloadRequest)
        return reloadRequest
    }

    private class PipelineKey(val pipeline: RenderPipeline, val orientation: D3D12PipelineOrientation,
        val source: ShaderSource?) {
        override fun equals(other: Any?): Boolean = other is PipelineKey && pipeline === other.pipeline &&
            orientation == other.orientation && source === other.source

        override fun hashCode(): Int = Objects.hash(System.identityHashCode(pipeline), orientation,
            System.identityHashCode(source))
    }

    private class ShaderSourceReaders(var count: Int = 0, var retiring: Boolean = false)

    @Synchronized
    private fun beginPipelineReload(): Long {
        check(!closed) { "Pipeline compiler is closed" }
        warmup?.let(::clearWarmup)
        pipelineReload?.let(::abortPipelineReload)
        preparedFrontends.clear()
        val generation = this.getOrCreateCompiler().invalidate()
        pipelinePrewarm.invalidate()
        pendingPipelines.values.forEach { it.completeExceptionally(CompilationRevokedException()) }
        pendingPipelines.clear()
        synchronized(shaderCache) {
            shaderCache.values.forEach { it.close() }
            shaderCache.clear()
            shaderCacheBytes = 0L
        }
        return generation
    }

    /** Called once, after Configs is loaded and before either vanilla inventory is compiled. */
    @Synchronized
    override fun beginPipelineReload(request: D3D12PipelineReloadRequest): D3D12PipelineReload {
        check(request.request == reloadRequest) { "Shader reload request was superseded" }
        val source = request.source
        val generation = beginPipelineReload()
        val inventory = Collections.newSetFromMap(IdentityHashMap<RenderPipeline, Boolean>())
        inventory.addAll(request.required)
        inventory.addAll(request.optional)
        val startup = Collections.newSetFromMap(IdentityHashMap<RenderPipeline, Boolean>())
        inventory.filterTo(startup, ::isStartupPipeline)
        inventory.addAll(D3D12SceneDisplay.pipelines)
        inventory.add(D3D12GUISplit.compositePipeline)
        inventory.addAll(D3D12PipelineBridge.inventory())
        inventory.addAll(pipelineCache.keys.map { it.pipeline })
        val reload = PipelineReload(this, generation, pipelinePrewarm.generation, source, request.request,
            inventory.filterNot { it in startup })
        pipelineReload = reload
        try {
            D3D12PipelineBridge.stage(source)
            reloadSources[source] = reload.sourceState
        } catch (failure: Throwable) {
            try { abortPipelineReload(reload) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        try {
            preparationExecutor.execute { prepareReload(reload, source, startup) }
        } catch (rejected: RejectedExecutionException) {
            D3D12PipelineBridge.discard(source)
            try { abortPipelineReload(reload) } catch (cleanup: Throwable) { rejected.addSuppressed(cleanup) }
            throw IllegalStateException("Pipeline compiler is closed", rejected)
        }
        return reload
    }

    /**
     * 后台准备 GUI 和标题界面的 normal/flipY 管线。完成前渲染线程继续使用已发布缓存；发布仍由
     * [publishPipelineReload] 在渲染线程完成。
     */
    private fun prepareReload(reload: PipelineReload, source: ShaderSource, inventory: Set<RenderPipeline>) {
        var failure: Throwable? = null
        try {
            val pairs = Collections.synchronizedMap(IdentityHashMap<RenderPipeline, ReloadPipelinePair>())
            val prepared = pipelinePrewarm.prepare(reload.prewarmGeneration, inventory, preparationWorkers,
                compile = { pipeline ->
                    compileReloadPair(pipeline, source, reload.generation).also { pair ->
                        pairs[pipeline] = pair
                        pair.normal?.let { compiled ->
                            D3D12PipelineBridge.observeFrontends(compiled) { recordReloadFrontend(reload, it) }
                        }
                    }
                },
                validate = { true })
            synchronized(this) {
                if (closed || reload.finished || pipelineReload !== reload) {
                    prepared.close()
                    throw CompilationRevokedException()
                }
                reloadPairs = pairs
                reloadPrepared = prepared
            }
        } catch (error: Throwable) {
            failure = error
        }
        try {
            synchronized(this) {
                reload.preparationFinished = true
                closeAbandonedReload(reload)
            }
        } catch (cleanup: Throwable) {
            if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
        }
        if (failure == null) reload.preparation.complete(null) else reload.preparation.completeExceptionally(failure)
    }

    override fun awaitPipelineReload(reload: D3D12PipelineReload): CompletableFuture<Void> {
        val transaction = requireNotNull(reload as? PipelineReload) { "Unknown pipeline reload token" }
        require(transaction.owner === this) { "Pipeline reload belongs to another compiler" }
        return transaction.preparation
    }

    private fun compileReloadPair(pipeline: RenderPipeline, source: ShaderSource,
        generation: Long): ReloadPipelinePair {
        var normal: D3D12CompiledRenderPipeline? = null
        var flipped: D3D12CompiledRenderPipeline? = null
        try {
            normal = compilePipeline(pipeline, source, false, generation)
            pipelineVariants.validate(normal)
            flipped = compilePipeline(pipeline, source, true, generation)
            pipelineVariants.validate(flipped)
            return ReloadPipelinePair(normal, flipped)
        } catch (failure: Throwable) {
            listOfNotNull(normal, flipped).forEach {
                try { releaseCompiledPipeline(it) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            }
            if (failure !is Exception || getOrCreateCompiler().generation != generation || closed) throw failure
            LOGGER.warn("Pipeline pair {} failed during reload", pipeline.location, failure)
            return ReloadPipelinePair()
        }
    }

    @Synchronized
    override fun abortPipelineReload(reload: D3D12PipelineReload) {
        val transaction = requireNotNull(reload as? PipelineReload) { "Unknown pipeline reload token" }
        require(transaction.owner === this) { "Pipeline reload belongs to another compiler" }
        if (pipelineReload !== transaction || transaction.finished) return
        transaction.finished = true
        pipelinePrewarm.invalidate()
        pipelineReload = null
        val abandoned = reloadPrepared
        reloadPrepared = null
        reloadPairs = emptyMap()
        val programs = transaction.framePrograms
        transaction.framePrograms = null
        var failure: Throwable? = null
        for (resource in listOfNotNull(programs, abandoned, AutoCloseable { closeAbandonedReload(transaction) })) {
            try { resource.close() } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        failure?.let { throw it }
    }

    @Synchronized
    override fun completePipelineReload(reload: D3D12PipelineReload) {
        val transaction = requireNotNull(reload as? PipelineReload) { "Unknown pipeline reload token" }
        require(transaction.owner === this) { "Pipeline reload belongs to another compiler" }
        transaction.frontendFinished = true
        closeAbandonedReload(transaction)
    }

    @Synchronized
    private fun recordReloadFrontend(reload: PipelineReload, compiled: CompiledRenderPipeline?) {
        if (compiled == null) return
        if (reload.finished && !reload.published) compiled.close()
        else reload.frontendResults += compiled
    }

    private fun closeAbandonedReload(reload: PipelineReload) {
        if (!reload.finished || reload.published) return
        var failure: Throwable? = null
        reload.frontendResults.forEach {
            try { it.close() } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        reload.frontendResults.clear()
        if (reload.preparationFinished && reload.frontendFinished && !reload.sourceState.closed) {
            reload.sourceState.closed = true
            try { retireShaderSource(reload.source) } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        failure?.let { throw it }
    }

    @Synchronized
    override fun abortPipelineReloadRequest(request: Long) {
        if (reloadRequest == request) reloadRequest = Math.incrementExact(reloadRequest)
        pipelineReload?.takeIf { it.request == request }?.let(::abortPipelineReload)
    }

    @Synchronized
    override fun validatePipelineReload(source: ShaderSource) {
        val reload = checkNotNull(pipelineReload) { "No shader reload to publish" }
        check(reload.source === source && !reload.finished && reload.request == reloadRequest &&
            reload.generation == getOrCreateCompiler().generation) { "Shader reload was revoked" }
    }

    @Synchronized
    override fun hasPublishedPipelineCache(): Boolean = !closed && publishedShaderSource != null

    @Synchronized
    override fun preparePipelineReloadPrograms(source: ShaderSource, encoder: D3D12CommandEncoderBackend) {
        validatePipelineReload(source)
        val reload = checkNotNull(pipelineReload)
        if (reload.framePrograms != null) return
        reload.framePrograms = FramePrepPrograms.prepare(encoder, reload.generation)
    }

    private class PreparedPublication(
        val pipelines: MutableMap<PipelineKey, D3D12CompiledRenderPipeline>,
        val sources: IdentityHashMap<RenderPipeline, ShaderSource?>,
        val candidates: List<D3D12CompiledRenderPipeline>,
        val retired: List<AutoCloseable>,
        val emptyFrontends: ArrayList<CompiledRenderPipeline> = ArrayList(),
        val emptyPairs: Map<RenderPipeline, ReloadPipelinePair> = emptyMap(),
    )

    @Synchronized
    override fun publishPipelineReload(source: ShaderSource, frontendInventory: Set<RenderPipeline>,
        frontend: FrontendReloadInstall) {
        validatePipelineReload(source)
        val reload = checkNotNull(pipelineReload)
        val prepared = checkNotNull(reloadPrepared)
        val programs = checkNotNull(reload.framePrograms) { "Frame programs were not prepared before publication" }
        check(programs.generation == reload.generation) { "Frame program generation was revoked" }
        val pipelines = HashMap<PipelineKey, D3D12CompiledRenderPipeline>()
        val sources = IdentityHashMap<RenderPipeline, ShaderSource?>()
        val candidates = ArrayList<D3D12CompiledRenderPipeline>()
        val retired = ArrayList<AutoCloseable>()
        retired += AutoCloseable { frontend.closeRetired() }
        retired += AutoCloseable { programs.releaseRegistration() }
        retired += AutoCloseable { D3D12FallbackShaderSource.clearProvider() }
        reloadPairs.forEach { (pipeline, pair) ->
            pair.normal?.let(candidates::add)
            if (pipeline !in frontendInventory) {
                retired += pair
            } else if (pair.normal != null && pair.flipped != null) {
                pipelines[PipelineKey(pipeline, D3D12PipelineOrientation.ORIGINAL, source)] = pair.normal
                pipelines[PipelineKey(pipeline, D3D12PipelineOrientation.FLIPPED_Y, source)] = pair.flipped
                sources[pipeline] = source
            }
        }
        val retiredPipelines = Collections.newSetFromMap(IdentityHashMap<D3D12CompiledRenderPipeline, Boolean>())
        retiredPipelines.addAll(pipelineCache.values)
        retiredPipelines.forEach { retired += AutoCloseable { D3D12PipelineBridge.release(it) } }
        val publication = PreparedPublication(pipelines, sources, candidates, retired)
        try {
            pipelinePrewarm.withPrepared(prepared) {
                D3D12PipelineBridge.publishRegistrations(source, publication.sources.keys, publication.candidates) { registrations ->
                    try {
                        frontend.install()
                        validatePipelineReload(source)
                        programs.commitNative()
                    } catch (failure: Throwable) {
                        try { frontend.restore() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                        throw failure
                    }
                    programs.publish()
                    reload.framePrograms = null
                    pendingPipelines.values.forEach { it.completeExceptionally(CompilationRevokedException()) }
                    pendingPipelines.clear()
                    pipelineCache = publication.pipelines
                    pipelineSources = publication.sources
                    registrations.publish()
                    publishedShaderSource = source
                    reload.sourceState.published = true
                    reload.published = true
                    reload.finished = true
                    reload.frontendResults = publication.emptyFrontends
                    pipelineReload = null
                    reloadPrepared = null
                    reloadPairs = publication.emptyPairs
                    prepared.transferOwnership()
                }
            }
        } catch (failure: Throwable) {
            try { abortPipelineReload(reload) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        publication.retired.forEach { resource ->
            try { resource.close() } catch (cleanup: Throwable) {
                LOGGER.error("Could not close retired shader reload resource", cleanup)
            }
        }
        startWarmup(reload, frontend.device)
    }

    private fun startWarmup(reload: PipelineReload, device: GpuDevice) {
        if (frontendStopped || reload.backgroundPipelines.isEmpty()) return
        val remaining = Collections.newSetFromMap(IdentityHashMap<RenderPipeline, Boolean>())
        remaining.addAll(reload.backgroundPipelines)
        val minecraft = Minecraft.getInstance()
        val world = worldEntryPipelines(minecraft, device).filter(remaining::remove)
        val inventory = world + remaining.sortedBy { it.location.toString() }
        val work = PipelineWarmup(reload.source, reload.generation, world.size)
        work.worldRequested = minecraft.level != null
        warmup = work
        activeWarmup.set(work)
        try {
            preparationExecutor.execute {
                try {
                    // Both workers can convert shaders while native PSO creation stays serialized.
                    for (batch in inventory.chunked(PREWARM_WORKERS)) {
                        val scheduled = synchronized(this) {
                            if (warmup !== work || (work.worldRequested && work.completed == world.size)) return@execute
                            val requests = batch.map { pipeline ->
                                val key = PipelineKey(pipeline, D3D12PipelineOrientation.ORIGINAL, work.source)
                                pipeline to schedulePipeline(key, work.generation, preparationWorkers)
                            }
                            for (pipeline in batch) {
                                if (pipeline !in world || pipeline in pipelineSources) continue
                                val job = device.compilePipeline(pipeline, work.source, preparationWorkers)
                                preparedFrontends[pipeline] = job
                                frontendJobs.add(job)
                                job.whenComplete { _, failure ->
                                    synchronized(this) {
                                        frontendJobs.remove(job)
                                        if (failure != null) preparedFrontends.remove(pipeline, job)
                                    }
                                    if (failure != null && failure.cause !is CompilationRevokedException) {
                                        IllusionLogger.debugMessage("Frontend warmup failed (${pipeline.location})")
                                    }
                                }
                            }
                            requests
                        }
                        for ([pipeline, ready] in scheduled) {
                            try {
                                awaitPipeline(ready)
                            } catch (_: CompilationRevokedException) {
                                return@execute
                            } catch (interrupted: InterruptedException) {
                                throw interrupted
                            } catch (failure: Exception) {
                                synchronized(this) {
                                    if (warmup === work) preparedFrontends.remove(pipeline)
                                }
                                IllusionLogger.warnMessage("Pipeline warmup failed (${pipeline.location})")
                                IllusionLogger.debugMessage(failure.toString())
                            }
                            if (work.completed < work.worldPipelineCount) work.completed++
                        }
                    }
                } finally {
                    synchronized(this) { clearWarmup(work) }
                }
            }
        } catch (rejected: RejectedExecutionException) {
            clearWarmup(work)
            IllusionLogger.warnMessage("Pipeline warmup executor rejected work")
        }
    }

    private fun clearWarmup(work: PipelineWarmup) {
        if (warmup === work) warmup = null
        activeWarmup.compareAndSet(work, null)
    }

    override fun getOrCompilePipeline(pipeline: RenderPipeline,
        orientation: D3D12PipelineOrientation): D3D12CompiledRenderPipeline {
        val [key, ready] = synchronized(this) {
            val key = PipelineKey(pipeline, orientation, resolveShaderSource(pipeline))
            pipelineCache[key]?.let { return it }
            key to schedulePipeline(key, getOrCreateCompiler().generation)
        }
        awaitPipeline(ready)
        return synchronized(this) { pipelineCache[key] } ?: D3D12CompiledRenderPipeline(pipeline, 0L)
    }

    @Synchronized
    override fun prewarmPipelines(source: ShaderSource, inventory: List<RenderPipeline>) {
        val generation = getOrCreateCompiler().generation
        for (orientation in D3D12PipelineOrientation.entries) {
            for (pipeline in inventory) schedulePipeline(PipelineKey(pipeline, orientation, source), generation)
        }
    }

    @Synchronized
    override fun requestFrontendPipeline(source: ShaderSource,
        pipeline: RenderPipeline): CompletableFuture<CompiledRenderPipeline.Pending>? {
        if (closed || frontendStopped || source !== publishedShaderSource) return null
        // Only finishCompile acquires a frontend lease. Each prepared Pending can be consumed once.
        preparedFrontends.remove(pipeline)?.let { return it }
        val key = PipelineKey(pipeline, D3D12PipelineOrientation.ORIGINAL, source)
        schedulePipeline(key, getOrCreateCompiler().generation)
        return null
    }

    override fun stopFrontendWarmup() {
        val pending = synchronized(this) {
            frontendStopped = true
            warmup?.let(::clearWarmup)
            preparedFrontends.clear()
            CompletableFuture.allOf(*frontendJobs.toTypedArray())
        }
        // FrontendGpuDevice closes the shared GLSL compiler before its backend. Jobs report failures individually.
        pending.handle { _, _ -> Unit }.join()
    }

    private fun schedulePipeline(key: PipelineKey, generation: Long,
        executor: Executor = demandWorkers): CompletableFuture<Unit>? {
        check(!closed) { "Pipeline compiler is closed" }
        if (pipelineCache[key]?.isValid() == true) return null
        pendingPipelines[key]?.let { return it }
        val sourceRead = key.source?.let(::retainShaderSource)
        val ready = CompletableFuture<Unit>()
        pendingPipelines[key] = ready
        try {
            executor.execute {
                try {
                    if (ready.isDone) return@execute
                    val compiled = compilePipeline(key.pipeline, key.source,
                        key.orientation == D3D12PipelineOrientation.FLIPPED_Y, generation)
                    val cached = synchronized(this) {
                        if (compiled.isValid() && pendingPipelines[key] === ready && !closed) {
                            pipelineCache[key] = compiled
                            true
                        } else false
                    }
                    if (!cached) releaseCompiledPipeline(compiled)
                    ready.complete(Unit)
                } catch (failure: Throwable) {
                    ready.completeExceptionally(failure)
                } finally {
                    synchronized(this) { pendingPipelines.remove(key, ready) }
                    try { sourceRead?.close() } catch (cleanup: Throwable) {
                        LOGGER.error("Shader source retirement failed", cleanup)
                    }
                }
            }
        } catch (rejected: RejectedExecutionException) {
            pendingPipelines.remove(key, ready)
            sourceRead?.close()
            ready.completeExceptionally(rejected)
        }
        return ready
    }

    private fun awaitPipeline(ready: CompletableFuture<Unit>?) {
        try {
            ready?.get()
        } catch (failed: ExecutionException) {
            throw failed.cause ?: failed
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }

    @Synchronized
    override fun retainShaderSource(source: ShaderSource): AutoCloseable {
        if (closed || retiredShaderSources.containsKey(source)) throw CompilationRevokedException()
        val readers = shaderSourceReaders.getOrPut(source) { ShaderSourceReaders() }
        readers.count++
        val released = AtomicBoolean()
        return AutoCloseable { if (released.compareAndSet(false, true)) releaseShaderSource(source) }
    }

    private fun releaseShaderSource(source: ShaderSource) {
        val retire = synchronized(this) {
            val readers = checkNotNull(shaderSourceReaders[source])
            if (--readers.count != 0) return
            shaderSourceReaders.remove(source)
            readers.retiring
        }
        if (retire) source.close()
    }

    @Synchronized
    override fun closeShaderSource(source: ShaderSource) {
        val reloadSource = reloadSources[source]
        if (reloadSource != null && !reloadSource.published) return
        retireShaderSource(source)
    }

    private fun retireShaderSource(source: ShaderSource) {
        if (retiredShaderSources.put(source, Unit) != null) return
        warmup?.takeIf { it.source === source }?.let(::clearWarmup)
        val released = ArrayList<D3D12CompiledRenderPipeline>()
        if (publishedShaderSource === source) {
            publishedShaderSource = null
            preparedFrontends.clear()
        }
        pipelineSources.entries.removeIf { it.value === source }
        pipelineCache.entries.removeIf { entry ->
            if (entry.key.source !== source) false else released.add(entry.value)
        }
        D3D12PipelineBridge.discard(source)
        pendingPipelines.entries.removeIf { entry ->
            if (entry.key.source !== source) return@removeIf false
            entry.value.completeExceptionally(CompilationRevokedException())
            true
        }
        synchronized(shaderCache) {
            shaderCache.entries.removeIf { entry ->
                if (entry.key.source !== source) return@removeIf false
                shaderCacheBytes -= shaderCacheSize(entry.value)
                entry.value.close()
                true
            }
        }
        val readers = shaderSourceReaders[source]
        if (readers != null) readers.retiring = true
        var failure: Throwable? = null
        for (pipeline in released) {
            try { D3D12PipelineBridge.release(pipeline) } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        if (readers == null) {
            try { source.close() } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        failure?.let { throw it }
    }

    /**
     * Resolve the published source for lazy variants without consulting registrations from a reload that is
     * still being prepared. Dynamic frontend sources remain pipeline-specific.
     */
    private fun resolveShaderSource(pipeline: RenderPipeline): ShaderSource? {
        if (pipelineSources.containsKey(pipeline)) return pipelineSources[pipeline]
        return publishedShaderSource ?: D3D12PipelineBridge.lookupSource(pipeline.location.toString()) ?: this.defaultShaderSource
    }

    /**
     * backend 编译入口只收到 [BackendRenderPipeline.CreateInfo]，拿不到 vanilla RenderPipeline，而 GLSL→HLSL 链、
     * shaderDefines、mesh 变体判定都依赖后者 —— 按 `CreateInfo.name()` 从 [D3D12PipelineBridge] 查回。
     */
    @Synchronized
    override fun compilePipeline(
        info: BackendRenderPipeline.CreateInfo
    ): BackendRenderPipeline.Pending {
        val pipeline = D3D12PipelineBridge.lookup(info.name())
        if (pipeline == null) {
            LOGGER.error("compilePipeline({}) has no registered RenderPipeline "
                + "({} shaders); returning NULL pending", info.name(), info.shaders().size)
            return BackendRenderPipeline.Pending.NULL
        }
        return compilePipeline(info, pipeline, resolveShaderSource(pipeline))
    }

    /** PipelineBuilder supplies the exact source captured by this asynchronous frontend job. */
    @Synchronized
    override fun compilePipeline(info: BackendRenderPipeline.CreateInfo, pipeline: RenderPipeline,
        source: ShaderSource?): BackendRenderPipeline.Pending {
        check(!closed) { "Pipeline compiler is closed" }
        val uniformNames = info.uniforms().map { it.name() }
        if (info.name().contains("terrain")) {
            val detail = info.uniforms().joinToString(", ") { "${it.name()}:${it.type()}" }
            IllusionLogger.debugMessage("uniforms ${info.name()}: [$detail]")
        }
        val reloadSource = reloadSources[source]
        val expectedGeneration = if (source != null && source !== publishedShaderSource)
            reloadSource?.generation ?: getOrCreateCompiler().generation else getOrCreateCompiler().generation
        val reload = pipelineReload?.takeIf { it.source === source }
        if (source != null && source !== publishedShaderSource && reloadSource != null && reload == null)
            return BackendRenderPipeline.Pending.NULL
        val key = PipelineKey(pipeline, D3D12PipelineOrientation.ORIGINAL, source)
        val ready = if (reload == null) schedulePipeline(key, expectedGeneration) else null
        return object : BackendRenderPipeline.Pending {
            override fun finishCompile(): BackendRenderPipeline? {
                try {
                    awaitPipeline(ready)
                } catch (_: CompilationRevokedException) {
                    return null
                }
                return synchronized(this@VanillaPipelineCompiler) {
                    if (closed || getOrCreateCompiler().generation != expectedGeneration) return@synchronized null
                    val compiled = if (reload != null) {
                        if (pipelineReload !== reload || reload.finished) return@synchronized null
                        reloadPairs[pipeline]?.normal ?: return@synchronized null
                    } else {
                        val cached = pipelineCache[key] ?: return@synchronized null
                        pipelineSources[pipeline] = source
                        cached
                    }
                    compiled.setUniformNames(uniformNames)
                    check(D3D12PipelineBridge.retain(compiled)) { "Pipeline lost its cache lease" }
                    compiled
                }
            }
        }
    }

    @Synchronized
    private fun clearPipelineCache() {
        val cached = pipelineCache.values.iterator()
        while (cached.hasNext()) {
            D3D12PipelineBridge.release(cached.next())
            cached.remove()
        }
        pipelineSources.clear()
        synchronized(shaderCache) {
            this.shaderCache.values.forEach { s -> s.close() }
            this.shaderCache.clear()
            this.shaderCacheBytes = 0L
        }
        D3D12PipelineBridge.clear()
        publishedShaderSource = null
    }

    override fun close() {
        synchronized(this) {
            if (!closed) {
                beginPipelineReload()
                closed = true
                preparationExecutor.shutdown()
                preparationWorkers.shutdown()
                demandWorkers.shutdown()
            }
        }
        try {
            for (executor in listOf(preparationExecutor, preparationWorkers, demandWorkers)) {
                check(executor.awaitTermination(10, TimeUnit.SECONDS)) { "Pipeline compiler workers are still active" }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        }
        closeResources()
    }

    @Synchronized
    private fun closeResources() {
        clearPipelineCache()
        pipelineVariants.close()
        pipelinePrewarm.close()
        val compiler = this.glslCompiler
        if (compiler != null) {
            compiler.close()
            this.glslCompiler = null
        }
        D3D12FallbackShaderSource.clearProvider()
    }

    /**
     * 编译一条管线：取 shader（缓存）→ GLSL 编译 → HLSL → 打包 desc → native D3DCompile + root signature。
     * 任何失败都返回 handle=0 的无效管线（isValid()==false）。@param flipY 注入 Y-flip 并关闭背面剔除。
     */
    private fun compilePipeline(pipeline: RenderPipeline,
        shaderSource: ShaderSource?, flipY: Boolean,
        expectedGeneration: Long): D3D12CompiledRenderPipeline {
        val compiler = getOrCreateCompiler()
        if (closed || compiler.generation != expectedGeneration) throw CompilationRevokedException()
        require(pipeline.pushConstantSize() in 0..128 && pipeline.pushConstantSize() % 4 == 0)
        val pipeName = pipeline.location.toString()
        val vertexId = pipeline.shaders[ShaderType.VERTEX] ?: pipeline.location
        val fragmentId = pipeline.shaders[ShaderType.FRAGMENT] ?: pipeline.location
        val vertexShader = this.getOrCompileShader(
            vertexId, ShaderType.VERTEX, pipeline.shaderDefines, shaderSource, expectedGeneration)
        val fragmentShader = this.getOrCompileShader(
            fragmentId, ShaderType.FRAGMENT, pipeline.shaderDefines, shaderSource, expectedGeneration)
        if (vertexShader === D3D12IntermediaryShaderModule.INVALID) {
            LOGGER.error("{} COMPILE FAILED (vertex): shader {} invalid",
                pipeName, vertexId)
            return D3D12CompiledRenderPipeline(pipeline, 0L)
        }
        if (fragmentShader === D3D12IntermediaryShaderModule.INVALID) {
            LOGGER.error("{} COMPILE FAILED (fragment): shader {} invalid",
                pipeName, fragmentId)
            return D3D12CompiledRenderPipeline(pipeline, 0L)
        }
        try {
            val compiled = compiler.compile(pipeline, vertexShader, fragmentShader, flipY)
            if (closed || compiler.generation != expectedGeneration) throw CompilationRevokedException()
            val desc = buildNativeDesc(compiled, pipeline, flipY)
            val handle = nativeCreation.withLock {
                if (closed || compiler.generation != expectedGeneration) throw CompilationRevokedException()
                val created = MCDR_ABI.D3D12CreateGraphicsPipeline(desc, pipeline.pushConstantSize())
                if (created != 0L && compiler.generation != expectedGeneration) {
                    MCDR_ABI.D3D12DestroyPipeline(created)
                    throw CompilationRevokedException()
                }
                created
            }
            if (handle == 0L) {
                LOGGER.error("{} COMPILE FAILED (native): pipeline creation returned 0",
                    pipeName)
                return D3D12CompiledRenderPipeline(pipeline, 0L)
            }
            LOGGER.debug("{}: pipeline compiled", pipeName)
            val result = D3D12CompiledRenderPipeline(
                pipeline, handle,
                compiled.entries, compiled.rootConstants,
                cameraReprojectable = !flipY && CameraReprojectionSources.supports(pipeline,
                    vertexShader.source, fragmentShader.source, compiler.globalDefines),
            )
            try {
                val variants = pipelineVariants.prepare(D3D12PipelineCompilation(
                    result, compiled, vertexShader.source,
                    if (flipY) D3D12PipelineOrientation.FLIPPED_Y else D3D12PipelineOrientation.ORIGINAL,
                    desc,
                    { buildNativeDesc(compiled, pipeline, flipY) },
                    celestialMotionExact = !flipY && CameraReprojectionSources.supportsCelestial(pipeline,
                        vertexShader.source, fragmentShader.source, compiler.globalDefines),
                ))
                if (variants != null) nativeCreation.withLock {
                    if (closed || compiler.generation != expectedGeneration) throw CompilationRevokedException()
                    variants()
                }
                if (closed || compiler.generation != expectedGeneration) throw CompilationRevokedException()
            } catch (failure: Throwable) {
                result.close()
                throw failure
            }
            D3D12PipelineBridge.own(result)
            return result
        } catch (e: ShaderCompileException) {
            LOGGER.error("{} COMPILE FAILED (compile): {}", pipeName, e.message)
            return D3D12CompiledRenderPipeline(pipeline, 0L)
        }
    }

    private fun releaseCompiledPipeline(pipeline: D3D12CompiledRenderPipeline) {
        if (pipeline.isValid()) D3D12PipelineBridge.release(pipeline) else pipeline.close()
    }

    private fun getOrCompileShader(id: Identifier, type: ShaderType,
        defines: ShaderDefines, shaderSource: ShaderSource?, generation: Long): D3D12IntermediaryShaderModule {
        val compiler = getOrCreateCompiler()
        if (closed || compiler.generation != generation) throw CompilationRevokedException()
        val key = ShaderCompilationKey(id, type, defines, generation, shaderSource)
        // 转换/展开是主要 CPU 成本，必须放在 shaderCache 锁外，否则多 worker 仍然串行。
        synchronized(shaderCache) { shaderCache[key] }?.let { return it }
        val compiled = this.compileShader(key, shaderSource)
        if (compiled === D3D12IntermediaryShaderModule.INVALID) return compiled
        val bytes = shaderCacheSize(compiled)
        synchronized(this) {
            if (closed || compiler.generation != generation) throw CompilationRevokedException()
            if (shaderSource != null && retiredShaderSources.containsKey(shaderSource)) throw CompilationRevokedException()
            synchronized(shaderCache) {
                shaderCache[key]?.let { return it }
                while (shaderCache.size >= MAX_INTERMEDIARY_SHADERS ||
                    shaderCacheBytes > MAX_INTERMEDIARY_SOURCE_BYTES - bytes) {
                    val oldest = shaderCache.entries.iterator()
                    if (!oldest.hasNext()) break
                    val removed = oldest.next().value
                    shaderCacheBytes -= shaderCacheSize(removed)
                    oldest.remove()
                    removed.close()
                }
                if (bytes <= MAX_INTERMEDIARY_SOURCE_BYTES) {
                    shaderCache[key] = compiled
                    shaderCacheBytes += bytes
                }
            }
        }
        return compiled
    }

    private fun shaderCacheSize(module: D3D12IntermediaryShaderModule): Long =
        module.source.length * 2L + module.filename.length * 2L + 128L

    private fun compileShader(key: ShaderCompilationKey,
        shaderSource: ShaderSource?): D3D12IntermediaryShaderModule {
        val allowFallback = publishedShaderSource == null && pipelineReload == null
        val oit = key.type == ShaderType.FRAGMENT && "OIT" in key.defines.flags()
        val source = (if (oit) D3D12OitShaders.fragment(key.id) else null) ?: (if (shaderSource != null) {
            shaderSource.getShader(key.id, key.type)
        } else {
            D3D12FallbackShaderSource.get(key.id, key.type)
        }) ?: if (allowFallback)
            D3D12FallbackShaderSource.get(key.id, key.type) else null
        if (source == null) {
            LOGGER.error("Couldn't find source for {} shader ({})", key.type, key.id)
            return D3D12IntermediaryShaderModule.INVALID
        }
        val sourceWithDefines = injectShaderDefines(source, key.defines)
        val includeResolver: (Identifier) -> String? = { id ->
            (if (oit) D3D12OitShaders.include(id) else null) ?:
                shaderSource?.let { readShaderInclude(it, id) } ?:
                if (shaderSource == null || allowFallback) D3D12FallbackShaderSource.getInclude(id) else null
        }
        try {
            return this.getOrCreateCompiler().createIntermediary(
                key.id.toDebugFileName(), sourceWithDefines, key.type, includeResolver)
        } catch (e: ShaderCompileException) {
            LOGGER.error("Couldn't compile {} shader {}: {}", key.type, key.id, e.message)
            return D3D12IntermediaryShaderModule.INVALID
        }
    }

    /**
     * 读一条 `#include`（`shaders/include/` 下）。资源重载的 ShaderSource 是当前事务的快照，必须优先使用它；
     * 快照缺失时返回 null，让本次编译明确失败，而不是拼入旧资源。
     */
    private fun readShaderInclude(shaderSource: ShaderSource, id: Identifier): String? {
        val cached = shaderSource.getInclude(id) ?: return null
        val result = ShadercIncludeResult.create(cached.includeResultPtr())
        val content = MemoryUtil.memGetAddress(result.address() + ShadercIncludeResult.CONTENT)
        return MemoryUtil.memUTF8(content, Math.toIntExact(result.content_length()))
    }

    @Synchronized
    private fun getOrCreateCompiler(): D3D12ShaderCompiler {
        var compiler = this.glslCompiler
        if (compiler == null) {
            compiler = D3D12ShaderCompiler(ShaderDumps)
            this.glslCompiler = compiler
        }
        return compiler
    }
    private fun buildVertexInputElements(pipeline: RenderPipeline,
        vertexShaderInputs: List<D3D12ShaderIo>): MutableList<IntArray> {
        val elements = ArrayList<IntArray>()
        val inputsByName = vertexShaderInputs.associateBy { it.name }
        val bindings = pipeline.vertexFormatBindings
        if (bindings.isEmpty()) {
            LOGGER.warn("{}: formatBindings is empty, inputs={}", pipeline.location, vertexShaderInputs)
        }
        for (i in bindings.indices) {
            val format = bindings[i] ?: continue
            val stride = format.vertexSize
            val stepRate = format.stepRate
            for (element in format.elements) {
                val input = inputsByName[element.name()] ?: continue
                val fmtOrd = element.format().ordinal
                elements.add(intArrayOf(
                    input.location, i, fmtOrd,
                    element.offset(), stride, stepRate
                ))
            }
        }
        if (pipeline.location.toString().contains("terrain")) {
            val slots = bindings.indices.joinToString(", ") { i ->
                val fmt = bindings[i]
                if (fmt == null) "s$i=null" else "s$i(stride=${fmt.vertexSize},step=${fmt.stepRate}," +
                    "elems=${fmt.elements.joinToString("|") { e -> e.name() }})"
            }
            IllusionLogger.debugMessage("${pipeline.location}: inputs=$vertexShaderInputs slots=[$slots]")
        }
        return elements
    }

    /**
     * 构建 `mcdr_dx12CreateGraphicsPipeline` 的 desc。FFM 下用 [MCDRPipelineDesc] 与 native 的
     * `mcdr_pipeline_desc` 共享字段定义，布局漂移会在边界处失败。
     */
    private fun buildNativeDesc(compiled: D3D12CompiledShader,
                                pipeline: RenderPipeline, flipY: Boolean): MCDRPipelineDesc {
        val colorTargets = pipeline.colorTargetStates
        val colorCount = colorTargets.size
        val hasDepth = pipeline.depthStencilState != null
        val inputElements = buildVertexInputElements(pipeline, compiled.vertexInputs)
        val entries = compiled.entries

        val desc = MCDRPipelineDesc()
            .shaders(compiled.vertexHlsl, compiled.fragmentHlsl)

        for (i in 0 until colorCount) {
            val target = colorTargets[i] ?: continue
            desc.addColorTarget(toColorTarget(target))
        }

        val loc = pipeline.location.toString()
        if (hasDepth) {
            var dss = pipeline.depthStencilState!!
            if (flipY && loc.contains("/item_cutout") && dss.depthTest() == CompareOp.NEVER_PASS) {
                dss = DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, dss.writeDepth())
            }
            if (loc.contains("pipeline/crosshair")) {
                dss = DepthStencilState(CompareOp.ALWAYS_PASS, false)
            }
            desc.depth(GpuFormat.D32_FLOAT.ordinal, dss.writeDepth(), dss.depthTest().ordinal)
        }

        var cull = pipeline.isCull
        if (loc.contains("animate_sprite") || flipY) {
            cull = false
        }
        desc.topology(pipeline.primitiveTopology.ordinal, cull,
            pipeline.polygonMode.ordinal)

        for (i in 0 until inputElements.size) {
            val element = inputElements[i]
            desc.addInputElement(
                MCDRPipelineDesc.InputElement(
                element[0],
                element[1],
                element[2],
                element[3],
                element[4],
                element[5],
                "LOC${element[0]}"))
        }

        for (i in 0 until entries.size) {
            val type = when (entries[i].type) {
                D3D12BindGroupEntry.Type.UNIFORM_BUFFER -> 0
                D3D12BindGroupEntry.Type.SAMPLED_IMAGE -> 1
                D3D12BindGroupEntry.Type.TEXEL_BUFFER -> 2
            }
            desc.addBinding(type, i)
        }
        return desc
    }

    /** `null`（withUnusedColorTargetState）= 槽位未使用：format=-1（DXGI_FORMAT_UNKNOWN）、无混合、无写入。 */
    private fun toColorTarget(state: ColorTargetState?): MCDRPipelineDesc.ColorTarget {
        val target = MCDRPipelineDesc.ColorTarget()
        if (state == null) {
            return target.format(-1)
        }
        target.format(state.format().ordinal).writeMask(state.writeMask())
        if (state.blendFunction().isPresent) {
            val blend = state.blendFunction().get()
            target.blend(blend.color().sourceFactor().ordinal, blend.color().destFactor().ordinal,
                blend.color().op().ordinal, blend.alpha().sourceFactor().ordinal,
                blend.alpha().destFactor().ordinal, blend.alpha().op().ordinal)
        }
        return target
    }

    private data class ShaderCompilationKey(
        val id: Identifier,
        val type: ShaderType,
        val defines: ShaderDefines,
        val generation: Long,
        val source: ShaderSource?,
    ) {
        override fun equals(other: Any?): Boolean = other is ShaderCompilationKey &&
            id == other.id && type == other.type && generation == other.generation && source === other.source &&
            defines.toString() == other.defines.toString()

        override fun hashCode(): Int = Objects.hash(id, type, generation, System.identityHashCode(source), defines.toString())

        override fun toString(): String {
            val s = "${this.id.toString()} (${this.type})"
            return if (this.defines.isEmpty) s else "${s} with ${this.defines}"
        }
    }

    companion object {
        private const val PREWARM_WORKERS = 2
        private const val MAX_INTERMEDIARY_SHADERS = 512
        private const val MAX_INTERMEDIARY_SOURCE_BYTES = 32L * 1024 * 1024
        private val LOGGER: Logger = LoggerFactory.getLogger("dxrmc")
        private val activeWarmup = AtomicReference<PipelineWarmup>()

        // Capture the same settings as LevelExtractor and LevelRenderer on the render thread.
        private fun worldEntryPipelines(minecraft: Minecraft, device: GpuDevice): List<RenderPipeline> = buildList {
            val info = device.deviceInfo
            val multiDraw = minecraft.multiDrawIndirect && info.limits().maxDrawIndirectDrawCount() > 0 &&
                info.features().nonZeroFirstInstance() && !info.hintsAndWorkarounds().multiDrawIndirectHasKnownIssues()
            val clouds = minecraft.options.cloudStatus
            add(D3D12GUISplit.compositePipeline)
            addAll(D3D12SceneDisplay.pipelines)
            add(RenderPipelines.LIGHTMAP)
            add(if (multiDraw) RenderPipelines.SOLID_TERRAIN_MULTIDRAW else RenderPipelines.SOLID_TERRAIN)
            add(if (multiDraw) RenderPipelines.CUTOUT_TERRAIN_MULTIDRAW else RenderPipelines.CUTOUT_TERRAIN)
            val terrain = if (multiDraw) RenderPipelines.OIT_TERRAIN_MULTIDRAW else RenderPipelines.OIT_TERRAIN
            addAll(OitStage.entries.map(terrain::getPipeline))
            addAll(listOf(RenderPipelines.BLIT_DEPTH_BOUNDS, RenderPipelines.OIT_DEPTH_BOUNDS_CULL,
                RenderPipelines.BLIT_DEPTH_DURING_DEPTH_BOUNDS, RenderPipelines.OIT_COMPOSITE, RenderPipelines.OIT_WATER_MASK))
            if (clouds != CloudStatus.OFF) {
                val cloud = if (clouds == CloudStatus.FAST) RenderPipelines.OIT_FLAT_CLOUDS else RenderPipelines.OIT_CLOUDS
                addAll(OitStage.entries.map(cloud::getPipeline))
            }
            for (material in listOf(RenderPipelines.OIT_ENTITY, RenderPipelines.OIT_ENTITY_CULL,
                RenderPipelines.OIT_ENTITY_EMISSIVE, RenderPipelines.OIT_ENTITY_SHADOW, RenderPipelines.OIT_EYES,
                RenderPipelines.OIT_ITEM, RenderPipelines.OIT_TRANSLUCENT_BLOCK, RenderPipelines.OIT_PARTICLE,
                RenderPipelines.OIT_WEATHER, RenderPipelines.OIT_WORLD_BORDER, RenderPipelines.OIT_CRUMBLING)) {
                addAll(OitStage.entries.map(material::getPipeline))
            }
            addAll(listOf(
                RenderPipelines.SKY, RenderPipelines.END_SKY, RenderPipelines.CELESTIAL, RenderPipelines.STARS,
                RenderPipelines.SUNRISE_SUNSET, RenderPipelines.BLIT_DEPTH, RenderPipelines.INTEGRATE_DEPTH,
                RenderPipelines.ENTITY_SOLID, RenderPipelines.ENTITY_CUTOUT, RenderPipelines.ENTITY_CUTOUT_CULL,
                RenderPipelines.OPAQUE_PARTICLE, RenderPipelines.SOLID_BLOCK, RenderPipelines.CUTOUT_BLOCK,
                RenderPipelines.ITEM_CUTOUT, RenderPipelines.CROSSHAIR, RenderPipelines.VIGNETTE,
                RenderPipelines.LINES, RenderPipelines.SECONDARY_BLOCK_OUTLINE,
            ))
        }

        fun requestWorldPipelines(): Boolean {
            val work = activeWarmup.get() ?: return false
            work.worldRequested = true
            return work.completed < work.worldPipelineCount
        }

        fun warmupProgress(): Pair<Int, Int>? = activeWarmup.get()?.let {
            val done = it.completed
            if (done < it.worldPipelineCount) done to it.worldPipelineCount else null
        }

        fun isStartupPipeline(pipeline: RenderPipeline): Boolean = when (pipeline) {
            RenderPipelines.GUI, RenderPipelines.GUI_TEXTURED, RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA,
            RenderPipelines.GUI_TEXT, RenderPipelines.GUI_TEXT_GRAYSCALE, RenderPipelines.PANORAMA,
            RenderPipelines.MOJANG_LOGO, RenderPipelines.ANIMATE_SPRITE_BLIT,
            RenderPipelines.ANIMATE_SPRITE_INTERPOLATE -> true
            RenderPipelines.TRACY_BLIT -> TracyClient.isAvailable()
            else -> false
        }
    }
}
