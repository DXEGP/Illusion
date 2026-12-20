package io.github.dxegp.d3d12.shader

import com.mojang.renderpearl.api.pipeline.BlendFactor
import com.mojang.renderpearl.api.pipeline.BlendOp
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import io.github.dxegp.d3d12.backend.D3D12BindGroupEntry

data class D3D12RasterMotionProgram(
    val vertex: String,
    val fragment: String,
    val parameterBinding: Int,
    val historyBinding: Int,
)

enum class D3D12RasterMotionSource {
    VERTEX_HISTORY, CELESTIAL_TRANSFORM, CAMERA_REPROJECTION, CONTRIBUTION_ONLY, OIT_COMPOSITE,
}

enum class D3D12RasterComposition { REPLACE, SOURCE_OVER, PREMULTIPLIED_OVER, ADD_ALPHA, ADD_COLOR, ADD }

data class D3D12RasterMotionContract(
    val source: D3D12RasterMotionSource,
    val composition: D3D12RasterComposition,
)

object D3D12RasterMotionTuple {
    const val CELESTIAL_VALID = -1.0f
    const val SURFACE_INVALID = -2.0f
    const val CELESTIAL_INVALID = -3.0f
    const val OIT_SURFACE = -4.0f
    const val CAMERA_SURFACE = -5.0f
}

object D3D12RasterMotionShader {
    fun composition(pipeline: RenderPipeline): D3D12RasterComposition? {
        val target = pipeline.colorTargetStates.singleOrNull() ?: return null
        if (target.writeMask() and 7 != 7) return null
        val blend = target.blendFunction().orElse(null) ?: return D3D12RasterComposition.REPLACE
        val color = blend.color()
        if (color.op() != BlendOp.ADD) return null
        return when (color.sourceFactor() to color.destFactor()) {
            BlendFactor.SRC_ALPHA to BlendFactor.ONE_MINUS_SRC_ALPHA -> D3D12RasterComposition.SOURCE_OVER
            BlendFactor.ONE to BlendFactor.ONE_MINUS_SRC_ALPHA -> D3D12RasterComposition.PREMULTIPLIED_OVER
            BlendFactor.SRC_ALPHA to BlendFactor.ONE -> D3D12RasterComposition.ADD_ALPHA
            BlendFactor.SRC_COLOR to BlendFactor.ONE -> D3D12RasterComposition.ADD_COLOR
            BlendFactor.ONE to BlendFactor.ONE -> D3D12RasterComposition.ADD
            else -> null
        }
    }

    private val comments = Regex("/\\*.*?\\*/|//[^\\r\\n]*", RegexOption.DOT_MATCHES_ALL)
    private val tokens = Regex("[A-Za-z_][A-Za-z_0-9]*|[0-9]+(?:\\.[0-9]*)?|[^\\s]")
    private val exactEntityMain = D3D12ShaderSourceFiles.read("motion/entity_main.glsl")
    private val exactItemMain = D3D12ShaderSourceFiles.read("motion/item_main.glsl")
    private val exactParticleMain = D3D12ShaderSourceFiles.read("motion/particle_main.glsl")
    private val supportedMains = listOf(exactEntityMain, exactItemMain, exactParticleMain)
    private val supportedMainTokens = supportedMains.map { main -> tokens.findAll(main).map { it.value }.toList() }
    private val protectedIdentifiers = Regex("[A-Za-z_][A-Za-z_0-9]*")
        .findAll(supportedMains.joinToString("\n").replace(Regex("(?m)^\\s*#.*$"), ""))
        .map { it.value }.toSet()

    fun supportsVertexSource(source: String): Boolean {
        val clean = comments.replace(source, "")
        if (clean.contains("##") || Regex("\\bgl_Position\\b").findAll(clean).count() != 1) return false
        val main = Regex("\\bvoid\\s+main\\s*\\(\\s*\\)\\s*\\{[^{}]*}")
            .findAll(clean).toList().singleOrNull() ?: return false
        if (tokens.findAll(main.value).map { it.value }.toList() !in supportedMainTokens) return false
        val directives = Regex("(?m)^\\s*#\\s*(?:define|undef)\\s+([A-Za-z_][A-Za-z_0-9]*)")
        if (directives.findAll(clean).any { it.groupValues[1] in protectedIdentifiers }) return false
        if (!Regex("\\buniform\\s+Projection\\s*\\{\\s*mat4\\s+ProjMat\\s*;\\s*}\\s*;")
                .containsMatchIn(clean)) return false
        return Regex("\\buniform\\s+DynamicTransforms\\s*\\{\\s*mat4\\s+ModelViewMat\\s*;\\s*mat4\\s+TextureMat\\s*;\\s*vec4\\s+ColorModulator\\s*;\\s*vec3\\s+ModelOffset\\s*;\\s*}\\s*;")
            .containsMatchIn(clean)
    }

    private data class Field(val declaration: String, val type: String, val name: String,
        val semantic: String)
    private data class Argument(val declaration: String, val type: String, val name: String,
        val semantic: String?)
    private data class Entry(val match: MatchResult, val result: String, val arguments: List<Argument>,
        val semantic: String?)
    private val entryPattern = Regex("(?m)^[\\t ]*([A-Za-z_][A-Za-z_0-9]*) main\\(([^)]*)\\)\\s*(?::\\s*([A-Za-z_][A-Za-z_0-9]*))?\\s*\\{")
    private val argumentPattern = Regex("^([A-Za-z_][A-Za-z_0-9]*)\\s+([A-Za-z_][A-Za-z_0-9]*)(?:\\s*:\\s*([A-Za-z_][A-Za-z_0-9]*))?$")
    private val fieldPattern = Regex("^((?:(?:nointerpolation|linear|noperspective|centroid|sample)\\s+)*)([A-Za-z_][A-Za-z_0-9]*)\\s+([A-Za-z_][A-Za-z_0-9]*)\\s*:\\s*([A-Za-z_][A-Za-z_0-9]*)$")

    fun buildTerrainFragment(shader: D3D12CompiledShader, motionTarget: Int,
        contract: D3D12RasterMotionContract): String? {
        require(contract.source == D3D12RasterMotionSource.CAMERA_REPROJECTION ||
            contract.source == D3D12RasterMotionSource.CONTRIBUTION_ONLY)
        if (motionTarget !in 1..7 || shader.fragmentHlsl.contains("DXRMRaster")) return null
        val fragmentEntry = entry(shader.fragmentHlsl) ?: return null
        val fragmentFields = if (fragmentEntry.semantic != null) {
            listOf(Field("${fragmentEntry.result} original : ${fragmentEntry.semantic}",
                fragmentEntry.result, "original", fragmentEntry.semantic))
        } else fields(shader.fragmentHlsl, fragmentEntry.result) ?: return null
        val targets = fragmentFields.filter { it.semantic.startsWith("SV_Target", true) }
        if (targets.isEmpty() || targets.any {
                it.semantic.substring(9).toIntOrNull()?.let { index -> index >= motionTarget } ?: true
            }) return null
        val positions = fragmentEntry.arguments.flatMap { argument ->
            if (argument.semantic != null) {
                if (argument.semantic.equals("SV_Position", true) && argument.type == "float4")
                    listOf(argument.name) else emptyList()
            } else fields(shader.fragmentHlsl, argument.type)?.filter {
                it.semantic.equals("SV_Position", true) && it.type == "float4"
            }?.map { "${argument.name}.${it.name}" } ?: return null
        }
        if (positions.size > 1) return null
        val arguments = fragmentEntry.arguments.map { it.declaration }.toMutableList()
        val pixelPosition = positions.singleOrNull() ?: "DXRMRasterPosition".also {
            arguments.add(D3D12ShaderSourceFiles.read("motion/position_argument.hlsli").trimEnd())
        }
        val depth = fragmentFields.singleOrNull {
            it.semantic.equals("SV_Depth", true) || it.semantic.equals("SV_DepthGreaterEqual", true) ||
                it.semantic.equals("SV_DepthLessEqual", true)
        }
        if (depth != null && depth.type != "float") return null
        val originalDepth = when {
            depth == null -> "$pixelPosition.z"
            fragmentEntry.semantic != null -> "original"
            else -> "original.${depth.name}"
        }
        val color = targets.singleOrNull { it.semantic.equals("SV_Target0", true) && it.type == "float4" }
            ?: return null
        val value = if (fragmentEntry.semantic != null) "original" else "original.${color.name}"
        val copies = copyOutputs(fragmentFields, fragmentEntry.semantic)
        val surfaceMotion = surfaceMotion(contract, value, originalDepth)
        return renamed(shader.fragmentHlsl, fragmentEntry) + "\n" + D3D12ShaderSourceFiles.template(
                "motion/terrain_fragment.hlsli",
                "FIELDS" to fragmentFields.joinToString("\n") { it.declaration + ";" },
                "MOTION_TARGET" to motionTarget,
                "ARGUMENTS" to arguments.joinToString(", "),
                "RESULT_TYPE" to fragmentEntry.result,
                "CALL_ARGUMENTS" to fragmentEntry.arguments.joinToString(", ") { it.name },
                "COPIES" to copies,
                "SURFACE_MOTION" to surfaceMotion,
            )
    }

    private fun surfaceMotion(contract: D3D12RasterMotionContract, value: String, originalDepth: String): String {
        val invalidDepth = when (contract.source) {
            D3D12RasterMotionSource.CELESTIAL_TRANSFORM -> D3D12RasterMotionTuple.CELESTIAL_INVALID
            D3D12RasterMotionSource.OIT_COMPOSITE -> D3D12RasterMotionTuple.OIT_SURFACE
            else -> D3D12RasterMotionTuple.SURFACE_INVALID
        }
        return D3D12ShaderSourceFiles.template(
            "motion/surface_motion.hlsli",
            "ORIGINAL_DEPTH" to originalDepth,
            "COLOR" to value,
            "REPLACE" to if (contract.composition == D3D12RasterComposition.REPLACE) 1 else 0,
            "SOURCE_OVER" to if (contract.composition == D3D12RasterComposition.SOURCE_OVER) 1 else 0,
            "PREMULTIPLIED_OVER" to if (contract.composition == D3D12RasterComposition.PREMULTIPLIED_OVER) 1 else 0,
            "ADD_ALPHA" to if (contract.composition == D3D12RasterComposition.ADD_ALPHA) 1 else 0,
            "INVALID_DEPTH" to invalidDepth,
            "CAMERA_REPROJECTION" to if (contract.source == D3D12RasterMotionSource.CAMERA_REPROJECTION) 1 else 0,
            "CONSERVATIVE_TRANSPARENT" to if (contract.source == D3D12RasterMotionSource.OIT_COMPOSITE) 1 else 0,
            "SURFACE_INVALID" to D3D12RasterMotionTuple.SURFACE_INVALID,
            "CAMERA_SURFACE" to D3D12RasterMotionTuple.CAMERA_SURFACE,
        )
    }

    fun build(shader: D3D12CompiledShader, motionTarget: Int,
        contract: D3D12RasterMotionContract): D3D12RasterMotionProgram? {
        val source = contract.source
        if (motionTarget !in 1..7 || shader.vertexHlsl.contains("DXRMRaster") ||
            shader.fragmentHlsl.contains("DXRMRaster")) return null
        val vertexEntry = entry(shader.vertexHlsl) ?: return null
        val fragmentEntry = entry(shader.fragmentHlsl) ?: return null
        val vertexFields = fields(shader.vertexHlsl, vertexEntry.result) ?: return null
        if (vertexFields.singleOrNull { it.semantic.equals("SV_Position", true) && it.type == "float4" } == null) return null
        val fragmentFields = if (fragmentEntry.semantic != null) {
            listOf(Field("${fragmentEntry.result} original : ${fragmentEntry.semantic}",
                fragmentEntry.result, "original", fragmentEntry.semantic))
        } else fields(shader.fragmentHlsl, fragmentEntry.result) ?: return null
        val targets = fragmentFields.filter { it.semantic.startsWith("SV_Target", true) }
        if (targets.isEmpty() || targets.any {
                it.semantic.removePrefix("SV_Target").toIntOrNull()?.let { index -> index >= motionTarget } ?: true
            }) return null
        val usedLocations = Regex("\\bLOC([0-9]+)\\b").findAll(shader.vertexHlsl + "\n" + shader.fragmentHlsl)
            .map { it.groupValues[1].toInt() }.toList()
        val previousLocation = (usedLocations.maxOrNull() ?: -1) + 1
        if (previousLocation > 29) return null
        val parameterBinding = shader.entries.size
        val historyBinding = parameterBinding + 1
        val parameters = parameters(parameterBinding)
        val vertexId = vertexEntry.arguments.singleOrNull { it.semantic.equals("SV_VertexID", true) }
        if (vertexId != null && vertexId.type != "uint") return null
        val vertexArguments = vertexEntry.arguments.map { it.declaration }.toMutableList()
        if (vertexId == null) {
            vertexArguments.add(D3D12ShaderSourceFiles.read("motion/vertex_id_argument.hlsli").trimEnd())
        }
        val vertexIdName = vertexId?.name ?: "DXRMRasterVertexId"
        val vertexCalls = vertexEntry.arguments.joinToString(", ") { it.name }
        val vertexMotion = when (source) {
            D3D12RasterMotionSource.VERTEX_HISTORY -> D3D12ShaderSourceFiles.template(
                "motion/vertex_history.hlsli",
                "VERTEX_ID" to vertexIdName,
            )
            D3D12RasterMotionSource.CELESTIAL_TRANSFORM -> {
                val positions = vertexEntry.arguments.flatMap { argument ->
                    if (argument.semantic != null) {
                        if (argument.semantic == "LOC0" && argument.type == "float3") listOf(argument.name)
                        else emptyList()
                    } else fields(shader.vertexHlsl, argument.type)?.filter {
                        it.semantic == "LOC0" && it.type == "float3"
                    }?.map { "${argument.name}.${it.name}" } ?: emptyList()
                }
                val position = positions.singleOrNull() ?: return null
                D3D12ShaderSourceFiles.template(
                    "motion/celestial_transform.hlsli",
                    "POSITION" to position,
                )
            }
            D3D12RasterMotionSource.CAMERA_REPROJECTION,
            D3D12RasterMotionSource.CONTRIBUTION_ONLY,
            D3D12RasterMotionSource.OIT_COMPOSITE -> ""
        }
        val vertex = renamed(shader.vertexHlsl, vertexEntry) + "\n" + parameters + "\n" + D3D12ShaderSourceFiles.template(
                "motion/vertex.hlsli",
                "HISTORY_BINDING" to historyBinding,
                "FIELDS" to vertexFields.joinToString("\n") { it.declaration + ";" },
                "VALID_LOCATION" to previousLocation + 1,
                "PREVIOUS_LOCATION" to previousLocation,
                "ARGUMENTS" to vertexArguments.joinToString(", "),
                "RESULT_TYPE" to vertexEntry.result,
                "CALL_ARGUMENTS" to vertexCalls,
                "COPIES" to copyOutputs(vertexFields, null),
                "VERTEX_MOTION" to vertexMotion,
            )
        val canonical = vertexFields.mapIndexed { index, field ->
            Field(field.declaration.replace(Regex("\\b${Regex.escape(field.name)}\\s*:"), "DXRMRasterInput$index :"),
                field.type, "DXRMRasterInput$index", field.semantic)
        }
        val originalInputs = LinkedHashMap<String, Field>()
        val initialization = ArrayList<String>()
        val fragmentArguments = mutableListOf("DXRMRasterFragmentInput DXRMRasterInput")
        val callArguments = ArrayList<String>()
        fun sourceFor(field: Field): String? {
            originalInputs[field.semantic] = field
            val matching = canonical.singleOrNull { it.semantic.equals(field.semantic, true) }
            if (matching != null) {
                if (matching.type != field.type) return null
                return "DXRMRasterInput.${matching.name}"
            }
            if (!field.semantic.startsWith("SV_", true)) return null
            val name = "DXRMRasterBuiltin${fragmentArguments.size}"
            fragmentArguments.add("${field.type} $name : ${field.semantic}")
            return name
        }
        for (argument in fragmentEntry.arguments) {
            if (argument.semantic != null) {
                val source = sourceFor(Field(argument.declaration, argument.type, argument.name, argument.semantic))
                    ?: return null
                callArguments.add(source)
            } else {
                val members = fields(shader.fragmentHlsl, argument.type) ?: return null
                initialization.add(D3D12ShaderSourceFiles.template(
                    "motion/initialize_argument.hlsli", "TYPE" to argument.type, "NAME" to argument.name,
                ))
                for (field in members) {
                    val source = sourceFor(field) ?: return null
                    initialization.add(assignment("${argument.name}.${field.name}", source))
                }
                callArguments.add(argument.name)
            }
        }
        val pixelPosition = "DXRMRasterInput.${canonical.single { it.semantic.equals("SV_Position", true) }.name}"
        val fragmentMotionInput = "DXRMRasterInput.DXRMRasterPreviousClip"
        val missingInputs = canonical.filter { it.semantic.startsWith("LOC") && it.semantic !in originalInputs }
        if (missingInputs.any { !it.type.startsWith("float") }) return null
        val retainInputs = missingInputs.joinToString(" && ") {
            D3D12ShaderSourceFiles.template("motion/retain_input.hlsli", "FIELD" to it.name)
        }.ifEmpty { "true" }
        val depth = fragmentFields.singleOrNull {
            it.semantic.equals("SV_Depth", true) || it.semantic.equals("SV_DepthGreaterEqual", true) ||
                it.semantic.equals("SV_DepthLessEqual", true)
        }
        if (depth != null && depth.type != "float") return null
        val originalDepth = when {
            depth == null -> "$pixelPosition.z"
            fragmentEntry.semantic != null -> "original"
            else -> "original.${depth.name}"
        }
        val fragmentCopies = copyOutputs(fragmentFields, fragmentEntry.semantic)
        val color = targets.singleOrNull { it.semantic.equals("SV_Target0", true) && it.type == "float4" }
            ?: return null
        val value = if (fragmentEntry.semantic != null) "original" else "original.${color.name}"
        val surfaceMotion = surfaceMotion(contract, value, originalDepth)
        val validDepth = if (source == D3D12RasterMotionSource.CELESTIAL_TRANSFORM)
            "${D3D12RasterMotionTuple.CELESTIAL_VALID}" else "depth"
        val fragment = renamed(shader.fragmentHlsl, fragmentEntry) + "\n" + parameters + "\n" + D3D12ShaderSourceFiles.template(
                "motion/fragment.hlsli",
                "INPUT_FIELDS" to canonical.joinToString("\n") { it.declaration + ";" },
                "VALID_LOCATION" to previousLocation + 1,
                "PREVIOUS_LOCATION" to previousLocation,
                "OUTPUT_FIELDS" to fragmentFields.joinToString("\n") { it.declaration + ";" },
                "MOTION_TARGET" to motionTarget,
                "ARGUMENTS" to fragmentArguments.joinToString(", "),
                "INITIALIZATION" to initialization.joinToString("\n"),
                "RESULT_TYPE" to fragmentEntry.result,
                "CALL_ARGUMENTS" to callArguments.joinToString(", "),
                "COPIES" to fragmentCopies,
                "SURFACE_MOTION" to surfaceMotion,
                "RETAIN_INPUTS" to retainInputs,
                "MOTION_INPUT" to fragmentMotionInput,
                "PIXEL_POSITION" to pixelPosition,
                "VALID_DEPTH" to validDepth,
            )
        return D3D12RasterMotionProgram(vertex, fragment, parameterBinding, historyBinding)
    }

    private fun copyOutputs(fields: List<Field>, semantic: String?): String =
        if (semantic != null) assignment("output.original", "original")
        else fields.joinToString("\n") { assignment("output.${it.name}", "original.${it.name}") }

    private fun assignment(destination: String, source: String): String =
        D3D12ShaderSourceFiles.template("motion/assignment.hlsli", "DESTINATION" to destination, "SOURCE" to source)

    private fun entry(source: String): Entry? {
        val match = entryPattern.find(source) ?: return null
        val arguments = ArrayList<Argument>()
        val declaration = match.groupValues[2].trim()
        if (declaration.isNotEmpty()) {
            for (part in declaration.split(',')) {
                val argument = part.trim()
                val parsed = argumentPattern.matchEntire(argument) ?: return null
                arguments.add(Argument(argument, parsed.groupValues[1], parsed.groupValues[2],
                    parsed.groupValues[3].ifEmpty { null }))
            }
        }
        return Entry(match, match.groupValues[1], arguments, match.groupValues[3].ifEmpty { null })
    }

    private fun fields(source: String, type: String): List<Field>? {
        val structure = Regex("\\bstruct ${Regex.escape(type)}\\s*\\{([^}]*)}\\s*;", RegexOption.DOT_MATCHES_ALL)
            .find(source) ?: return null
        val result = ArrayList<Field>()
        for (member in structure.groupValues[1].split(';')) {
            val declaration = member.trim()
            if (declaration.isEmpty()) continue
            val field = fieldPattern.matchEntire(declaration) ?: return null
            result.add(Field(declaration, field.groupValues[2], field.groupValues[3], field.groupValues[4]))
        }
        return result.takeIf { it.isNotEmpty() }
    }

    private fun renamed(source: String, entry: Entry): String {
        val signature = entry.match.value.replaceFirst(" main(", " DXRMRasterOriginalMain(")
        return source.replaceRange(entry.match.range, signature)
    }

    private fun parameters(binding: Int): String = D3D12ShaderSourceFiles.template(
                "motion/parameters.hlsli",
                "BINDING" to binding,
            )
}
