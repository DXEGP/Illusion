package io.github.dxegp.render.frame.vanilla

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

internal data class VanillaPerspective(
    val nearPlane: Float,
    val farPlane: Float,
    val verticalFovRadians: Float,
)

internal class VanillaCamera(
    val originX: Double,
    val originY: Double,
    val originZ: Double,
    val yaw: Float,
    val pitch: Float,
    val panoramic: Boolean,
    val jitterX: Double,
    val jitterY: Double,
    val perspective: VanillaPerspective?,
    projection: FloatArray,
    rasterProjection: FloatArray,
    viewRotation: FloatArray,
) {
    private val matrices = FloatArray(3 * MATRIX_SIZE)

    init {
        require(originX.isFinite() && originY.isFinite() && originZ.isFinite())
        require(yaw.isFinite() && pitch.isFinite() && jitterX.isFinite() && jitterY.isFinite())
        require(projection.size == MATRIX_SIZE && rasterProjection.size == MATRIX_SIZE && viewRotation.size == MATRIX_SIZE)
        projection.copyInto(matrices)
        rasterProjection.copyInto(matrices, MATRIX_SIZE)
        viewRotation.copyInto(matrices, 2 * MATRIX_SIZE)
        require(matrices.all(Float::isFinite))
    }

    fun projection() = matrices.copyOfRange(0, MATRIX_SIZE)
    fun rasterProjection() = matrices.copyOfRange(MATRIX_SIZE, 2 * MATRIX_SIZE)
    fun viewRotation() = matrices.copyOfRange(2 * MATRIX_SIZE, matrices.size)

    fun writeMatricesTo(target: MemorySegment, offset: Long) {
        MemorySegment.copy(matrices, 0, target, ValueLayout.JAVA_FLOAT, offset, matrices.size)
    }

    companion object {
        const val MATRIX_SIZE = 16
    }
}

internal data class VanillaFrameSettings(
    val antiAliasing: Int,
    val reconstructionBackend: Int,
    val renderScalePercent: Int,
    val jitterEnabled: Boolean,
    val jitterSamples: Int,
    val providerSharpness: Float,
    val providerMasks: Boolean,
    val dlssQuality: Int,
    val dlssPreset: Int,
    val frameGenerationBackend: Int,
    val frameGenerationMode: Int,
    val frameGenerationFrames: Int,
    val taaBlend: Float,
    val taaSharpness: Float,
    val dlssPostSharpness: Float,
)

internal class VanillaFrameInputs(
    val identity: VanillaFrameIdentity,
    val world: Any,
    val frameTimeNanos: Long,
    val historyGeneration: Long,
    val jitterPhaseIndex: Long,
    val displayWidth: Int,
    val displayHeight: Int,
    val frameDeltaMs: Float,
    val settings: VanillaFrameSettings,
    val current: VanillaCamera,
    val previous: VanillaCamera?,
)
