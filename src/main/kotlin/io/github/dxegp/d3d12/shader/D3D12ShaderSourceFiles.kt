package io.github.dxegp.d3d12.shader

import java.util.concurrent.ConcurrentHashMap

internal object D3D12ShaderSourceFiles {
    private val placeholder = Regex("@([A-Z][A-Z0-9_]*)@")
    private val sources = ConcurrentHashMap<String, String>()

    fun read(name: String): String = sources.computeIfAbsent(name) { file ->
        checkNotNull(javaClass.getResourceAsStream("/assets/illusion/shaders/$file")) {
            "Missing shader resource $file"
        }.bufferedReader().use { it.readText() }
    }

    fun template(name: String, vararg parameters: Pair<String, Any>): String {
        val values = mapOf(*parameters)
        return placeholder.replace(read(name)) { match ->
            checkNotNull(values[match.groupValues[1]]) {
                "Missing shader parameter ${match.groupValues[1]} in $name"
            }.toString()
        }.trimEnd()
    }
}
