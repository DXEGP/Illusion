package io.github.dxegp

import io.github.dxegp.config.IllusionConfig

import com.mojang.logging.LogUtils
import io.github.dxegp.config.D3D12Settings
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.diagnostics.D3D12VrsDebugEntry
import io.github.dxegp.render.vrs.D3D12VariableShadingRate
import io.github.dxegp.diagnostics.IllusionLogger
import net.neoforged.bus.api.IEventBus
import net.neoforged.fml.ModContainer
import net.neoforged.fml.common.Mod
import net.neoforged.fml.config.ModConfig
import net.neoforged.fml.event.config.ModConfigEvent

@Mod(Illusion.MODID)
class Illusion(modEventBus: IEventBus, modContainer: ModContainer) {
    companion object {
        const val MODID = "dxr_mc"
        const val CLASSPATH = "io.github.dxegp"
        const val NATIVE_NAME = "MCDR"
        const val MOD_NAME = "Illusion"

        @JvmField
        val LOGGER = LogUtils.getLogger()
    }

    init {
        modContainer.registerConfig(ModConfig.Type.CLIENT, IllusionConfig.SPEC)
        D3D12VrsDebugEntry.register(modEventBus)
        D3D12VariableShadingRate.register()
        IllusionLogger.applyDefaults()
        modEventBus.addListener<ModConfigEvent.Loading> {
            IllusionLogger.applyFromConfig()
            D3D12Settings.reload()
            if (isD3D12BackendActive()) D3D12Settings.pushToNative()
        }
        modEventBus.addListener<ModConfigEvent.Reloading> {
            IllusionLogger.applyFromConfig()
            D3D12Settings.reload()
            if (isD3D12BackendActive()) D3D12Settings.pushToNative()
        }
    }
}
