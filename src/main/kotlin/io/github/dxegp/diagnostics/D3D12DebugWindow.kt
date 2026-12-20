package io.github.dxegp.diagnostics

import com.mojang.blaze3d.platform.InputConstants
import io.github.dxegp.Illusion.Companion.MODID
import io.github.dxegp.config.D3D12Settings
import io.github.dxegp.d3d12.device.D3D12AdapterInfo
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.d3d12.ffi.DebugPanelStatus
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.resources.Identifier
import net.neoforged.bus.api.IEventBus
import net.neoforged.neoforge.client.event.InputEvent
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.GameShuttingDownEvent
import java.util.Locale
import kotlin.math.roundToInt
import org.lwjgl.sdl.SDLVideo

internal val D3D12_DEBUG_KEY_CATEGORY = KeyMapping.Category(Identifier.fromNamespaceAndPath(MODID, "debug"))

internal object D3D12DebugWindow {
    private const val UPDATE_INTERVAL_NS = 250_000_000L
    private const val SAMPLE_MAX_AGE_NS = 2_000_000_000L
    private const val UNSAMPLED = "Not measured"
    private const val MIB = 1_048_576L
    private const val WIDTH_AT_DEFAULT_DPI = 600
    private const val PREFERRED_GUI_WIDTH = 420
    private const val MAX_TEXTURE_WIDTH = 4096
    private const val GUI_MARGIN = 6
    private const val GUI_TOP = 38
    private val toggleKey = KeyMapping("key.dxr_mc.debug_window", InputConstants.Type.KEYBOARD,
        InputConstants.KEY_F10, D3D12_DEBUG_KEY_CATEGORY)

    private var appliedConfig: Boolean? = null
    @Volatile
    private var requested = false
    private var stopping = false
    private var togglePending = false
    private var texture: DynamicTexture? = null
    private var lastUpdateNanos: Long? = null
    private var displayScale = 1f
    private var world: Any? = null
    private var sampleStartNanos = 0L
    private var commandWaitNanos = 0L
    private var commandWaitAtNanos = 0L
    private var presentWaitNanos = 0L
    private var presentWaitAtNanos = 0L

    val sampling: Boolean get() = requested

    fun recordCommandWait(startNanos: Long, endNanos: Long) {
        commandWaitNanos = endNanos - startNanos
        commandWaitAtNanos = endNanos
    }

    fun recordPresentWait(startNanos: Long, endNanos: Long) {
        presentWaitNanos = endNanos - startNanos
        presentWaitAtNanos = endNanos
    }

    fun register(modEventBus: IEventBus) {
        modEventBus.addListener<RegisterKeyMappingsEvent> { it.register(toggleKey) }
        NeoForge.EVENT_BUS.addListener<InputEvent.MouseButton.Pre> { event ->
            if (event.action == InputConstants.PRESS) {
                onInputPressed(InputConstants.Type.MOUSE.getOrCreate(event.button))
            }
        }
        NeoForge.EVENT_BUS.addListener<GameShuttingDownEvent> { shutdown() }
    }

    @Synchronized
    fun onInputPressed(key: InputConstants.Key) {
        if (stopping || !toggleKey.isActiveAndMatches(key)) return
        val screen = Minecraft.getInstance().gui.screen()
        if (screen is KeyBindsScreen && screen.selectedKey != null) return
        togglePending = !togglePending
    }

    @Synchronized
    fun extractRenderState(minecraft: Minecraft, graphics: GuiGraphicsExtractor) {
        val toggle = togglePending
        togglePending = false
        if (stopping) return
        val configured = D3D12Settings.debugWindow
        if (!requested && !configured && !toggle) {
            appliedConfig = false
            return
        }
        if (!isD3D12BackendActive()) {
            closeWindow()
            appliedConfig = null
            return
        }
        val now = System.nanoTime()
        if (appliedConfig != configured) {
            appliedConfig = configured
            if (configured) requested = true else closeWindow()
        }
        if (toggle) {
            if (requested) closeWindow() else requested = true
        }
        if (!requested) return
        val lastUpdate = lastUpdateNanos
        val worldChanged = world !== minecraft.level
        if (lastUpdate == null || worldChanged) {
            world = minecraft.level
            sampleStartNanos = now
        }
        val refresh = lastUpdate == null || worldChanged || now - lastUpdate >= UPDATE_INTERVAL_NS
        val window = minecraft.window
        if (refresh) {
            displayScale = SDLVideo.SDL_GetWindowDisplayScale(window.handle()).takeIf { it.isFinite() && it > 0f } ?: 1f
        }
        val guiScale = window.guiScale.coerceAtLeast(1)
        val availableHeight = graphics.guiHeight() - GUI_TOP - GUI_MARGIN
        val preferredWidth = maxOf(PREFERRED_GUI_WIDTH, (WIDTH_AT_DEFAULT_DPI * displayScale / guiScale).roundToInt())
        val width = minOf(preferredWidth, graphics.guiWidth() / 2 - GUI_MARGIN,
            availableHeight * 5 / 2, MAX_TEXTURE_WIDTH / guiScale)
        val height = width * 2 / 5
        if (height <= 0) return
        val pixelWidth = width * guiScale
        val pixelHeight = height * guiScale
        val previous = texture
        val resized = previous == null || previous.pixels.width != pixelWidth || previous.pixels.height != pixelHeight
        if (refresh || resized) {
            val panel = if (previous == null || resized) {
                DynamicTexture("D3D12 diagnostics", pixelWidth, pixelHeight, false).also {
                    texture = it
                    previous?.close()
                }
            } else previous
            updateWindow(minecraft, now, panel)
        }
        val panel = texture ?: return
        val right = graphics.guiWidth() - GUI_MARGIN
        graphics.nextStratum()
        graphics.blit(panel.textureView, panel.sampler, right - width, GUI_TOP, right, GUI_TOP + height,
            0f, 1f, 0f, 1f)
    }

    private fun updateWindow(minecraft: Minecraft, now: Long, panel: DynamicTexture) {
        lastUpdateNanos = now
        val pixels = panel.pixels
        when (val status = MCDR_ABI.renderDebugPanel(report(minecraft, now), pixels.pointer, pixels.width, pixels.height)) {
            DebugPanelStatus.READY -> panel.upload()
            DebugPanelStatus.FAILED, DebugPanelStatus.UNAVAILABLE -> {
                IllusionLogger.warnMessage("Diagnostics panel unavailable ($status)")
                if (status == DebugPanelStatus.FAILED) IllusionLogger.debugMessage(MCDR_ABI.D3D12LastError())
                closeWindow()
            }
        }
    }

    @Synchronized
    private fun shutdown() {
        stopping = true
        closeWindow()
    }

    private fun closeWindow() {
        val panel = texture
        texture = null
        requested = false
        lastUpdateNanos = null
        world = null
        panel?.close()
    }

    private fun report(minecraft: Minecraft, now: Long): String {
        val outputFps = D3D12FrameStats.outputFpsSince(sampleStartNanos, now)
        val runtime = Runtime.getRuntime()
        val heapUsed = (runtime.totalMemory() - runtime.freeMemory()) / MIB
        val heapLimit = runtime.maxMemory() / MIB
        val adapter = D3D12AdapterInfo.current
        return buildString {
            appendLine("Backend: Direct3D 12")
            appendLine("Rendered FPS: ${minecraft.fps.takeIf { it > 0 } ?: UNSAMPLED}")
            appendLine("Presented FPS (including generated): ${outputFps ?: UNSAMPLED}")
            appendLine("CPU frame (update, extract, draw, blit): ${minecraft.frameTimeNs.takeIf { it > 0L }?.let(::milliseconds) ?: UNSAMPLED}")
            appendLine("Command submission wait: ${waitSample(commandWaitNanos, commandWaitAtNanos, now)}")
            appendLine("Present receipt wait: ${waitSample(presentWaitNanos, presentWaitAtNanos, now)}")
            appendLine("GPU frame time: $UNSAMPLED")
            appendLine("Dedicated VRAM: ${adapter?.vramMiB()?.let { "$it MiB total" } ?: UNSAMPLED}")
            appendLine("VRAM usage and budget: $UNSAMPLED")
            append("JVM heap used / max: $heapUsed / $heapLimit MiB")
        }
    }

    private fun waitSample(nanos: Long, measuredAt: Long, now: Long): String =
        if (measuredAt != 0L && measuredAt - sampleStartNanos >= 0L && now - measuredAt in 0L..SAMPLE_MAX_AGE_NS) {
            milliseconds(nanos)
        } else UNSAMPLED

    private fun milliseconds(nanos: Long): String = "%.3f ms".format(Locale.ROOT, nanos / 1_000_000.0)
}
