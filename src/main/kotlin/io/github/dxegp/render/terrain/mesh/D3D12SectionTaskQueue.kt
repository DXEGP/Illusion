package io.github.dxegp.render.terrain.mesh

import net.minecraft.client.renderer.SectionBufferBuilderPool
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask
import net.minecraft.client.renderer.chunk.SectionTaskDynamicQueue
import net.minecraft.world.phys.Vec3
import java.util.concurrent.Executor

/** Workers own the vanilla distance scan. Producers only append or hand off an entire list. */
internal class D3D12SectionTaskQueue(private val builders: SectionBufferBuilderPool) : SectionTaskDynamicQueue() {
    private val incomingLock = Any()
    private var incoming = ArrayList<SectionTask>()
    private var draining = ArrayList<SectionTask>()
    private var closed = false
    @Volatile private var scheduled = 0

    private val workerLimit = minOf(builders.freeBufferCount, (Runtime.getRuntime().availableProcessors() / 3).coerceAtLeast(2))
    val limitsWorkers = workerLimit >= 2
    private var workers = 0
    private var worker: Worker? = null

    // Only this dispatcher consumes the pool. An earlier world can still be returning builders.
    fun schedule(executor: Executor, runTask: Runnable) {
        val next = synchronized(incomingLock) {
            if (closed || workers >= workerLimit || incoming.isEmpty() && scheduled == 0) return
            val turn = worker ?: Worker(executor, runTask).also { worker = it }
            workers++
            turn
        }
        next.submit()
    }

    private inner class Worker(private val executor: Executor, private val runTask: Runnable) : Runnable {
        fun submit() {
            try {
                executor.execute(this)
            } catch (failure: Throwable) {
                synchronized(incomingLock) { workers-- }
                throw failure
            }
        }

        override fun run() {
            var completed = false
            try {
                runTask.run()
                completed = true
            } finally {
                // A cancelled task may exit before vanilla schedules its continuation.
                val available = completed && !builders.isEmpty
                val more = synchronized(incomingLock) {
                    val resume = available && !closed && (incoming.isNotEmpty() || scheduled > 0)
                    if (!resume) workers--
                    resume
                }
                if (more) submit()
            }
        }
    }

    override fun add(task: SectionTask) {
        synchronized(incomingLock) {
            if (!closed) {
                incoming.add(task)
                return
            }
        }
        task.cancel()
    }

    override fun size(): Int = synchronized(incomingLock) { incoming.size + scheduled }

    @Synchronized
    override fun poll(cameraPos: Vec3): SectionTask? {
        drainIncoming()
        val task = super.poll(cameraPos)
        scheduled = super.size()
        return task
    }

    @Synchronized
    override fun clear() {
        drainIncoming()
        super.clear()
        scheduled = 0
    }

    fun stopAccepting() {
        synchronized(incomingLock) { closed = true }
    }

    private fun drainIncoming() {
        synchronized(incomingLock) {
            if (incoming.isEmpty()) return
            val empty = draining
            draining = incoming
            incoming = empty
            scheduled += draining.size
        }
        for (index in draining.indices) super.add(draining[index])
        draining.clear()
    }
}
