package io.github.dxegp.render.terrain.mesh

/**
 * 地形顶点解码代码生成（纯函数、不碰 GPU）：按 `VertexFormat` 把 28 B 顶点解成 mesh 入口字段。
 */
object D3D12MeshVertexDecode {

    data class Field(val type: String, val name: String)

    private val channels = Regex("(R|RG|RGB|RGBA)(8|16|32)_(FLOAT|UNORM|SNORM|SINT|UINT)")

    /** 生成 `vin.<name> = ...;`：按 GpuFormat 的分量数 / 位宽 / 种类选择读取函数再按字段类型截断。 */
    internal fun decodeField(field: Field, gpuFormat: String, offset: Int, stride: Int): String {
        val layout = requireNotNull(channels.matchEntire(gpuFormat)) { "Unsupported terrain input $gpuFormat" }
        val count = layout.groupValues[1].length
        val bits = layout.groupValues[2].toInt()
        val kind = layout.groupValues[3]
        require(stride % 4 == 0 && offset >= 0 && offset % 4 == 0 &&
            offset.toLong() + ((count * bits + 31) / 32) * 4 <= stride) {
            "Invalid terrain input $gpuFormat at $offset, stride $stride"
        }
        val read = when (kind) {
            "FLOAT" -> if (bits == 32) "meshReadF32" else null
            "UNORM" -> when (bits) { 8 -> "meshReadUNorm8"; 16 -> "meshReadUNorm16"; else -> null }
            "SNORM" -> when (bits) { 8 -> "meshReadSNorm8"; 16 -> "meshReadSNorm16"; else -> null }
            "SINT" -> when (bits) { 8 -> "meshReadSInt8"; 16 -> "meshReadSInt16"; else -> "meshReadSInt32" }
            "UINT" -> when (bits) { 8 -> "meshReadUInt8"; 16 -> "meshReadUInt16"; else -> "meshReadUInt32" }
            else -> null
        } ?: throw IllegalArgumentException("Unsupported terrain input $gpuFormat")

        val convert = when {
            field.type.startsWith("uint") -> "uint4"
            field.type.startsWith("int") -> "int4"
            else -> "float4"
        }
        val swizzle = buildString {
            for (i in 0 until count) {
                if (i > 0) append(", ")
                append("t.").append("xyzw"[i])
            }
        }
        val addr = "vertexIndex * ${stride}u + ${offset}u"
        return "        { ${convert} t = ${convert}($read($addr, ${count}u)); " +
            "vin.${field.name} = ${field.type}($swizzle); }\n"
    }
}
