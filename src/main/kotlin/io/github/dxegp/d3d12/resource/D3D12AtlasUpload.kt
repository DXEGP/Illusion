package io.github.dxegp.d3d12.resource

import com.mojang.renderpearl.api.commands.CommandEncoder
import com.mojang.renderpearl.api.textures.GpuTexture
import net.minecraft.client.renderer.texture.SpriteContents
import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer

internal object D3D12AtlasUpload {
    internal data class Sprite(val contents: SpriteContents, val left: Int, val top: Int, val padding: Int)

    fun upload(encoder: CommandEncoder, atlas: GpuTexture, sprites: List<Sprite>) {
        if (sprites.isEmpty()) return
        for (level in 0 until atlas.mipLevels) {
            val width = atlas.getWidth(level)
            val height = atlas.getHeight(level)
            val pixels = MemoryUtil.memCalloc(width * height * Int.SIZE_BYTES)
            try {
                for (sprite in sprites) {
                    copySprite(pixels, width, sprite, level)
                }
                encoder.writeToTexture(atlas, pixels, level, 0, 0, 0, width, height)
            } finally {
                MemoryUtil.memFree(pixels)
            }
        }
    }

    private fun copySprite(destination: ByteBuffer, atlasWidth: Int, sprite: Sprite, level: Int) {
        val image = sprite.contents.byMipLevel[level]
        val width = image.width
        val height = image.height
        val padding = sprite.padding shr level
        val source = image.pixelBytes
        val rowBytes = width * Int.SIZE_BYTES
        val atlasRowBytes = atlasWidth * Int.SIZE_BYTES
        val paddedRowBytes = (width + padding * 2) * Int.SIZE_BYTES
        val start = (sprite.top shr level) * atlasRowBytes + (sprite.left shr level) * Int.SIZE_BYTES
        val firstRow = start + padding * atlasRowBytes

        for (row in 0 until height) {
            val sourceRow = row * rowBytes
            val paddedRow = firstRow + row * atlasRowBytes
            val innerRow = paddedRow + padding * Int.SIZE_BYTES
            destination.put(innerRow, source, sourceRow, rowBytes)
            val left = source.getInt(sourceRow)
            val right = source.getInt(sourceRow + rowBytes - Int.SIZE_BYTES)
            for (column in 0 until padding) {
                destination.putInt(paddedRow + column * Int.SIZE_BYTES, left)
                destination.putInt(innerRow + rowBytes + column * Int.SIZE_BYTES, right)
            }
        }

        val lastRow = firstRow + (height - 1) * atlasRowBytes
        for (row in 1..padding) {
            val offset = row * atlasRowBytes
            destination.put(firstRow - offset, destination, firstRow, paddedRowBytes)
            destination.put(lastRow + offset, destination, lastRow, paddedRowBytes)
        }
    }
}
