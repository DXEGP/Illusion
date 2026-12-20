package io.github.dxegp.render.transparency

import net.minecraft.resources.Identifier

internal object D3D12OitShaders {
    private const val RESOURCE_ROOT = "/assets/illusion/shaders/oit/"

    private val fragments by lazy {
        mapOf(
            Identifier.withDefaultNamespace("core/oit_depth_bounds_cull") to readResource("d3d12_depth_cull.fsh"),
            Identifier.withDefaultNamespace("core/oit_composite") to readResource("d3d12_composite.fsh"),
        )
    }

    private val includes by lazy {
        val bins = readResource("d3d12_bins.glsl")
        val depth = readResource("d3d12_depth.glsl")
        mapOf(
            Identifier.withDefaultNamespace("oit.glsl") to bins,
            Identifier.fromNamespaceAndPath("illusion", "d3d12_oit_bins.glsl") to bins,
            Identifier.fromNamespaceAndPath("illusion", "d3d12_oit_depth.glsl") to depth,
        )
    }

    fun fragment(id: Identifier): String? = fragments[id]

    fun include(id: Identifier): String? = includes[id]

    private fun readResource(name: String): String {
        val stream = checkNotNull(javaClass.getResourceAsStream(RESOURCE_ROOT + name)) {
            "D3D12 OIT shader missing ($name)"
        }
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
