package io.github.dxegp.mixin.options

import io.github.dxegp.render.antialiasing.D3D12AntiAliasing
import io.github.dxegp.render.config.RenderConfiguration
import io.github.dxegp.render.presentation.D3D12HdrPresentation
import io.github.dxegp.render.presentation.framegen.FrameGeneration
import io.github.dxegp.render.presentation.latency.NvidiaReflex
import io.github.dxegp.render.reconstruction.SuperResolution
import io.github.dxegp.render.reconstruction.dlss.DeepLearningSuperSampling
import io.github.dxegp.render.resolution.D3D12RenderScale
import io.github.dxegp.render.vrs.D3D12VariableShadingRate
import java.io.File
import java.io.BufferedReader
import java.util.stream.Stream
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Share
import com.llamalad7.mixinextras.sugar.ref.LocalRef
import net.minecraft.client.Options
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

@Mixin(Options::class)
abstract class OptionsRenderOptionsMixin {
    @Shadow
    abstract fun getFile(): File

    @WrapOperation(method = ["load"], at = [At(value = "INVOKE", target = "Ljava/io/BufferedReader;lines()Ljava/util/stream/Stream;")])
    private fun illusionReadOptions(reader: BufferedReader, original: Operation<Stream<String>>,
                                    @Share("renderOptionLines") captured: LocalRef<List<String>?>): Stream<String> {
        val lines = mutableListOf<String>()
        captured.set(lines)
        return original.call(reader).peek { if (it.startsWith("dxrMc")) lines.add(it) }
    }

    @Inject(method = ["load"], at = [At("TAIL")])
    private fun illusionLoadRenderOptions(callback: CallbackInfo, @Share("renderOptionLines") captured: LocalRef<List<String>?>) {
        val lines = captured.get() ?: return
        val file = getFile()
        RenderConfiguration.loadSavedSettings {
            D3D12AntiAliasing.load(file, lines)
            D3D12RenderScale.load(file, lines)
            D3D12VariableShadingRate.load(file, lines)
            DeepLearningSuperSampling.load(file, lines)
            NvidiaReflex.load(file, lines)
            D3D12HdrPresentation.load(file, lines)
            FrameGeneration.load(file, lines)
            SuperResolution.load(file, lines)
        }
    }

    @Inject(method = ["save"], at = [At("TAIL")])
    private fun illusionSaveRenderOptions(callback: CallbackInfo) {
        val file = getFile()
        D3D12AntiAliasing.save(file)
        D3D12RenderScale.save(file)
        D3D12VariableShadingRate.save(file)
        DeepLearningSuperSampling.save(file)
        NvidiaReflex.save(file)
        D3D12HdrPresentation.save(file)
        FrameGeneration.save(file)
        SuperResolution.save(file)
    }

    @Inject(method = ["isRestartRequiredToApplyVideoSettings"], at = [At("RETURN")], cancellable = true)
    private fun illusionRestartRequiredForHdr(callback: CallbackInfoReturnable<Boolean>) {
        if (D3D12HdrPresentation.isRestartPending()) callback.returnValue = true
    }
}
