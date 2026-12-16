package io.github.dxegp.d3d12.backend

import com.mojang.renderpearl.backend.api.BackendRenderPipeline
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import io.github.dxegp.d3d12.ffi.MCDR_ABI

internal data class D3D12TerrainVisibilityUniform(val binding: String, val layout: String, val member: String)

internal data class D3D12TerrainVisibilityProgram(
    val uniforms: List<D3D12TerrainVisibilityUniform>,
    val backfaceCull: Boolean,
    val depthPyramid: Boolean,
) {
    val bindings = uniforms.map { it.binding }.distinct()
}

internal class D3D12TerrainProgram(val location: String, val handle: Long, val pageLimit: Int, val bindings: MCDR_ABI.TerrainGraphBindings,
    val visibility: D3D12TerrainVisibilityProgram?, val candidateLayout: MCDR_ABI.TerrainCandidateLayout)
class D3D12CompiledRenderPipeline(
    private val info: RenderPipeline,
    private var handle: Long,
    bindings: List<D3D12BindGroupEntry> = emptyList(),
    val rootConstants: io.github.dxegp.d3d12.shader.D3D12RootConstantLayout? = null,
    val cameraReprojectable: Boolean = false,
) : BackendRenderPipeline {
    internal val bindingLayout = D3D12BindingLayout(bindings)
    internal val uniformBindings = bindingLayout.entries.filter { it.type == D3D12BindGroupEntry.Type.UNIFORM_BUFFER }
    private val motionBindingLayouts = HashMap<String, D3D12BindingLayout>()
    private val additionalBindingLayouts = HashMap<String, D3D12BindingLayout>()
    @Volatile
    private var closed = false
    private var retainedPasses = 0

    @Synchronized
    internal fun motionBindingLayout(parameterName: String, historyName: String,
        additionalParameterName: String? = null): D3D12BindingLayout {
        val key = "$parameterName\u0000$historyName\u0000${additionalParameterName ?: ""}"
        return motionBindingLayouts.getOrPut(key) {
            val additional = additionalParameterName?.let {
                D3D12BindGroupEntry(D3D12BindGroupEntry.Type.UNIFORM_BUFFER, it, null)
            }
            val motionSlot = bindingLayout.entries.size + if (additional == null) 0 else 1
            D3D12BindingLayout(bindingLayout.entries + listOfNotNull(additional) + listOf(
                D3D12BindGroupEntry(D3D12BindGroupEntry.Type.UNIFORM_BUFFER, parameterName, null),
                D3D12BindGroupEntry(D3D12BindGroupEntry.Type.TEXEL_BUFFER, historyName,
                    com.mojang.renderpearl.api.GpuFormat.RGBA32_FLOAT)),
                intArrayOf(motionSlot, motionSlot + 1))
        }
    }

    @Synchronized
    internal fun additionalBindingLayout(parameterName: String): D3D12BindingLayout =
        additionalBindingLayouts.getOrPut(parameterName) {
            D3D12BindingLayout(bindingLayout.entries + D3D12BindGroupEntry(
                D3D12BindGroupEntry.Type.UNIFORM_BUFFER, parameterName, null))
        }

    internal var rasterMotionPso: Long = 0L
        private set
    internal var rasterMotionLineQuadPso: Long = 0L
        private set
    internal var rasterMotionExact: Boolean = false
        private set

    internal fun attachRasterMotionVariant(pso: Long, exact: Boolean, lineQuadPso: Long = 0L) {
        check(pso != 0L && rasterMotionPso == 0L && rasterMotionLineQuadPso == 0L)
        rasterMotionPso = pso
        rasterMotionLineQuadPso = lineQuadPso
        rasterMotionExact = exact
    }

    /** meshlet 版地形的 PSO（`D3D12MeshletShader` 的 MS + 同一条 PS）：每线程组 16 quad。 */
    var meshletPso: Long = 0L
        private set

    private var meshletCullPso: Long = 0L
    private val meshletSizes = mutableMapOf<Int, Pair<Long, Long>>()
    private var terrainSizes: MutableMap<Int, Long> = mutableMapOf()
    private var terrainMotionSizes: MutableMap<Int, Long> = mutableMapOf()
    val terrainProgram: Long get() = terrainGraph?.handle ?: 0L
    internal var terrainGraph: D3D12TerrainProgram? = null
        private set

    fun terrainPipeline(quads: Int): Long = terrainSizes[quads] ?: 0L
    internal val hasTerrainRasterMotionVariant: Boolean get() = terrainMotionSizes.isNotEmpty()

    internal fun terrainRasterMotionPipeline(quads: Int): Long = terrainMotionSizes[quads] ?: 0L

    internal fun attachTerrainVariants(program: D3D12TerrainProgram, pipelines: Map<Int, Long>,
        motionPipelines: Map<Int, Long>) {
        check(terrainProgram == 0L && (motionPipelines.isEmpty() || motionPipelines.keys == pipelines.keys))
        terrainSizes = pipelines.toMutableMap()
        terrainMotionSizes = motionPipelines.toMutableMap()
        terrainGraph = program
    }

    fun attachMeshletSize(quads: Int, pso: Long, cullPso: Long) {
        if (quads == 16) attachMeshletVariants(pso, cullPso)
        else {
            meshletSizes.put(quads, pso to cullPso)?.let { previous ->
                if (previous.first != 0L) MCDR_ABI.D3D12DestroyPipeline(previous.first)
                if (previous.second != 0L) MCDR_ABI.D3D12DestroyPipeline(previous.second)
            }
        }
    }

    fun attachMeshletVariants(pso: Long, cullPso: Long) {
        if (this.meshletPso != 0L && this.meshletPso != pso) {
            MCDR_ABI.D3D12DestroyPipeline(this.meshletPso)
        }
        if (this.meshletCullPso != 0L && this.meshletCullPso != cullPso) {
            MCDR_ABI.D3D12DestroyPipeline(this.meshletCullPso)
        }
        this.meshletPso = pso
        this.meshletCullPso = cullPso
    }

    fun hasMeshletVariant(cull: Boolean, quads: Int = 16): Boolean = meshletPipeline(cull, quads) != 0L

    fun meshletPipeline(cull: Boolean, quads: Int = 16): Long =
        if (quads == 16) { if (cull) this.meshletCullPso else this.meshletPso }
        else meshletSizes[quads]?.let { if (cull) it.second else it.first } ?: 0L

    /**
     * 线管线的 **TRIANGLES 拓扑变体** PSO：同一套着色器/顶点/索引，只换 `PrimitiveTopologyType`。
     * D3D12 没有宽线（`LINELIST` 恒 1px），线宽必须摊成两个三角形才是一条带子。
     */
    private var lineQuadPso: Long = 0L

    /** 挂上三角形变体（重复挂会先释放旧的）。 */
    @Synchronized
    fun attachLineQuadVariant(pso: Long) {
        check(!closed && retainedPasses == 0)
        if (this.lineQuadPso != 0L && this.lineQuadPso != pso) {
            MCDR_ABI.D3D12DestroyPipeline(this.lineQuadPso)
        }
        this.lineQuadPso = pso
    }

    fun hasLineQuadVariant(): Boolean = this.lineQuadPso != 0L

    fun lineQuadPipeline(): Long = this.lineQuadPso

    fun info(): RenderPipeline {
        return this.info
    }

    fun handle(): Long {
        return this.handle
    }

    fun buildBindings(): List<D3D12BindGroupEntry> = bindingLayout.entries

    /** 本实现自己的有效性判据（26.3 的基类只剩 [isClosed]/[close]）。 */
    fun isValid(): Boolean {
        return !closed && this.handle != 0L
    }

    /**
     * uniform 名列表必须原样存：前端回调 `setUniform(index, …)` 的下标是 CreateInfo.uniforms 的位置
     * （按 SPIR-V 描述符出现顺序编号），**不是** flattenUniforms 的顺序，不能自己从 layouts 推。
     */
    @Volatile
    private var uniformNameList: List<String> = emptyList()

    fun setUniformNames(names: List<String>) {
        this.uniformNameList = names
    }

    fun uniformNamesSnapshot(): List<String> {
        return this.uniformNameList
    }

    override fun isClosed(): Boolean {
        return closed || this.handle == 0L
    }

    @Synchronized
    internal fun retainPass() {
        check(isValid()) { "Cannot record a closed graphics pipeline" }
        retainedPasses++
    }

    @Synchronized
    internal fun releasePass() {
        check(retainedPasses > 0)
        retainedPasses--
        if (retainedPasses == 0 && closed) destroyHandles()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        if (retainedPasses == 0) destroyHandles()
    }

    private fun destroyHandles() {
        if (rasterMotionPso != 0L) MCDR_ABI.D3D12DestroyPipeline(rasterMotionPso)
        rasterMotionPso = 0L
        if (rasterMotionLineQuadPso != 0L) MCDR_ABI.D3D12DestroyPipeline(rasterMotionLineQuadPso)
        rasterMotionLineQuadPso = 0L
        for (pipeline in terrainSizes.values + terrainMotionSizes.values)
            MCDR_ABI.D3D12DestroyPipeline(pipeline)
        terrainSizes.clear()
        terrainMotionSizes.clear()
        if (terrainProgram != 0L) MCDR_ABI.D3D12DestroyTerrainWorkGraph(terrainProgram)
        terrainGraph = null
        val meshlets = meshletSizes.entries.iterator()
        while (meshlets.hasNext()) {
            val entry = meshlets.next()
            val variant = entry.value
            if (variant.first != 0L) {
                MCDR_ABI.D3D12DestroyPipeline(variant.first)
                entry.setValue(0L to variant.second)
            }
            if (variant.second != 0L) MCDR_ABI.D3D12DestroyPipeline(variant.second)
            meshlets.remove()
        }
        if (this.meshletPso != 0L) {
            MCDR_ABI.D3D12DestroyPipeline(this.meshletPso)
            this.meshletPso = 0L
        }
        if (this.meshletCullPso != 0L) {
            MCDR_ABI.D3D12DestroyPipeline(this.meshletCullPso)
            this.meshletCullPso = 0L
        }
        if (lineQuadPso != 0L) {
            MCDR_ABI.D3D12DestroyPipeline(lineQuadPso)
            lineQuadPso = 0L
        }
        val pipeline = this.handle
        if (pipeline != 0L) {
            MCDR_ABI.D3D12DestroyPipeline(pipeline)
            this.handle = 0L
        }
    }
}
