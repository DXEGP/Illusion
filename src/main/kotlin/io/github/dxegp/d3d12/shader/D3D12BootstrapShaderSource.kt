package io.github.dxegp.d3d12.shader

import com.mojang.renderpearl.api.pipeline.ShaderSource
import com.mojang.renderpearl.api.pipeline.ShaderType
import net.minecraft.resources.Identifier

internal object D3D12BootstrapShaderSource {
    private val CORE_GUI_VSH = D3D12ShaderSourceFiles.read("bootstrap/gui.vsh")

    private val CORE_GUI_FSH = D3D12ShaderSourceFiles.read("bootstrap/gui.fsh")

    private val CORE_POSITION_TEX_COLOR_VSH = D3D12ShaderSourceFiles.read("bootstrap/position_tex_color.vsh")

    private val CORE_POSITION_TEX_COLOR_FSH = D3D12ShaderSourceFiles.read("bootstrap/position_tex_color.fsh")

    val shaderSource: ShaderSource = object : ShaderSource {
        override fun getShader(id: Identifier, type: ShaderType): String? {
            if (!id.path.startsWith("core/")) {
                return null
            }
            return when (id.path) {
                "core/gui" -> if (type == ShaderType.VERTEX) CORE_GUI_VSH else CORE_GUI_FSH
                "core/position_tex_color" -> if (type == ShaderType.VERTEX) {
                    CORE_POSITION_TEX_COLOR_VSH
                } else {
                    CORE_POSITION_TEX_COLOR_FSH
                }
                else -> null
            }
        }

        override fun getInclude(id: Identifier): ShaderSource.CachedIncludeSource? = null

        override fun close() {}
    }

}
