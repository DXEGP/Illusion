package io.github.dxegp.mixin.backend

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Local
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import io.github.dxegp.d3d12.device.D3D12Device
import io.github.dxegp.d3d12.resource.D3D12AtlasUpload
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.resources.Identifier
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor
import org.spongepowered.asm.mixin.gen.Invoker
import org.spongepowered.asm.mixin.injection.At

@Mixin(TextureAtlasSprite::class)
interface TextureAtlasSpritePaddingAccessor {
    @Accessor("padding")
    fun illusionPadding(): Int
}

@Mixin(TextureAtlas::class)
abstract class TextureAtlasUploadMixin {
    @Invoker("uploadAnimationFrames")
    abstract fun illusionUploadAnimationFrames()

    @WrapOperation(method = ["upload"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/texture/TextureAtlas;uploadInitialContents()V")])
    private fun illusionUploadStaticSprites(atlas: TextureAtlas, original: Operation<Unit>,
        @Local(argsOnly = true) preparations: SpriteLoader.Preparations) {
        val device = RenderSystem.getDevice()
        val backend = (device as? FrontendGpuDeviceBackendAccessor)?.illusionBackend()
        if (backend !is D3D12Device || atlas.javaClass != TextureAtlas::class.java || !usesVanillaSpriteBlit()) {
            original.call(atlas)
            return
        }

        val staticSprites = preparations.regions().values.filterNot(TextureAtlasSprite::isAnimated)
        if (staticSprites.any { sprite ->
                sprite.javaClass != TextureAtlasSprite::class.java ||
                    sprite.contents().javaClass != SpriteContents::class.java ||
                    sprite.contents().byMipLevel.any { it.format() != NativeImage.Format.RGBA }
            }) {
            original.call(atlas)
            return
        }

        try {
            val uploads = staticSprites.map { sprite ->
                D3D12AtlasUpload.Sprite(sprite.contents(), sprite.x, sprite.y,
                    (sprite as TextureAtlasSpritePaddingAccessor).illusionPadding())
            }
            D3D12AtlasUpload.upload(device.createCommandEncoder(), atlas.texture, uploads)
            illusionUploadAnimationFrames()
        } catch (failure: Throwable) {
            try { atlas.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun usesVanillaSpriteBlit(): Boolean {
        val resources = Minecraft.getInstance().resourceManager
        return listOf("shaders/core/animate_sprite.vsh", "shaders/core/animate_sprite_blit.fsh",
            "shaders/include/animation_sprite.glsl").all { path ->
            resources.getResource(Identifier.withDefaultNamespace(path)).orElse(null)?.sourcePackId() == "vanilla"
        }
    }
}
