package io.github.dxegp.bootstrap.earlywindow.service

import net.neoforged.fml.ModLoadingIssue
import net.neoforged.fml.earlydisplay.render.backend.ELSRenderBackend
import net.neoforged.fml.earlydisplay.render.backend.ELSTexture
import net.neoforged.fml.earlydisplay.render.backend.TextureFormat
import net.neoforged.fml.earlydisplay.theme.ThemeColor
import net.neoforged.fml.loading.EarlyLoadingScreenController.WindowState
import net.neoforged.fml.loading.ProgramArgs
import net.neoforged.neoforgespi.earlywindow.ImmediateWindowProvider
import org.lwjgl.sdl.*
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.slf4j.LoggerFactory
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.function.Supplier
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.text.iterator

/**
 * 建 Minecraft 随后接管的那个 SDL 窗口，并把加载屏画进去。加载屏用 AWT 合成、经 surface → texture 上屏，
 * 不自带字体/图像编解码依赖。必须待在独立的 early-service jar 里。
 */
class DxrmcEarlyWindowProvider : ImmediateWindowProvider {
    private var lease: EarlyWindowLease? = null
    private var gameBackend: ELSRenderBackend? = null
    private var gameTexture: ELSTexture? = null
    private var stopped = false
    private var closed = false
    private var handedOver = false
    private var gameRenderThread: Thread? = null
    private var earlyWindowThread: Thread? = null

    private var window: Long = 0
    private var renderer: Long = 0
    private var logo: BufferedImage? = null
    private var mojangles: BufferedImage? = null
    private var textureFailureLogged = false
    private var progressTicks = 0

    override fun name(): String {
        return "dxrmc"
    }

    @Synchronized
    override fun initialize(args: ProgramArgs?) {
        check(!(lease != null || closed)) { "Early window provider is already initialized or closed" }
        earlyWindowThread = Thread.currentThread()
        if (!SDLInit.SDL_Init(SDLInit.SDL_INIT_VIDEO)) {
            LOGGER.error("SDL_Init failed: {}", SDLError.SDL_GetError())
            return
        }
        window = SDLVideo.SDL_CreateWindow(
            "Minecraft* NeoForge", INITIAL_WIDTH, INITIAL_HEIGHT,
            SDLVideo.SDL_WINDOW_RESIZABLE
        )
        if (window == 0L) {
            LOGGER.error("SDL_CreateWindow failed: {}", SDLError.SDL_GetError())
            return
        }
        lease = EarlyWindowLease(window)
        try {
            SDLVideo.SDL_SetWindowPosition(window, SDLVideo.SDL_WINDOWPOS_CENTERED, SDLVideo.SDL_WINDOWPOS_CENTERED)
            renderer = SDLRender.SDL_CreateRenderer(window, "software")
            if (renderer == 0L) LOGGER.warn("software renderer unavailable (${SDLError.SDL_GetError()}); loading image disabled")

            SDLVideo.SDL_ShowWindow(window)
            logo = loadLogo()
            mojangles = loadImage(MOJANGLES_RESOURCE)
            LOGGER.info("early window created handle=$window renderer=$renderer (single-window mode)")
            LOGGER.info(
                "loading screen: logo={} bar=purple caption='{}' (Mojangles glyphs={})",
                if (logo != null) logo!!.width.toString() + "x" + logo!!.height else "missing",
                CAPTION,
                if (mojangles != null) mojangles!!.width.toString() + "x" + mojangles!!.height else "missing"
            )
            redraw()
        } catch (failure: RuntimeException) {
            close()
            throw failure
        } catch (failure: Error) {
            close()
            throw failure
        }
    }

    private fun loadLogo(): BufferedImage? {
        try {
            DxrmcEarlyWindowProvider::class.java.getResourceAsStream(LOGO_RESOURCE).use { `in` ->
                if (`in` == null) {
                    LOGGER.warn("logo resource {} is missing from the early-window jar", LOGO_RESOURCE)
                    return null
                }
                return ImageIO.read(`in`)
            }
        } catch (t: Throwable) {
            LOGGER.warn("cannot decode the loading screen logo: {}", t.toString())
            return null
        }
    }

    private fun redraw() {
        if ((renderer == 0L && gameBackend == null) || stopped) {
            return
        }
        val state = snapshot()
        val width = max(1, state.width())
        val height = max(1, state.height())

        val frame = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = frame.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR
            )
            g.setRenderingHint(
                RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_OFF
            )
            g.color = BACKGROUND
            g.fillRect(0, 0, width, height)

            val margin = (width * 0.10f).roundToInt()
            val contentWidth = width - margin * 2

            if (logo != null) {
                val maxLogoHeight = height * 0.34f
                val scale = min(contentWidth.toFloat() / logo!!.width, maxLogoHeight / logo!!.height)
                val logoWidth = (logo!!.width * scale).roundToInt()
                val logoHeight = (logo!!.height * scale).roundToInt()
                g.drawImage(
                    logo, (width - logoWidth) / 2, (height * 0.08f).roundToInt(), logoWidth, logoHeight,
                    null
                )
            }

            val barHeight = max(8, (height * 0.022f).roundToInt())
            val barY = (height * 0.62f).roundToInt()
            g.color = BAR_TRACK
            g.fillRoundRect(margin, barY, contentWidth, barHeight, barHeight, barHeight)

            val fraction = min(1.0f, 0.05f + progressTicks * 0.02f)
            val filled = max(barHeight, (contentWidth * fraction).roundToInt())
            g.color = BAR_FILL
            g.fillRoundRect(margin, barY, filled, barHeight, barHeight, barHeight)

            val captionScale = max(2, (height * 0.036f).roundToInt() / 8)
            drawMojangles(g, CAPTION, width, barY + barHeight + (18 * captionScale / 2f).roundToInt(), captionScale)
        } finally {
            g.dispose()
        }

        presentFrame(frame)
    }

    private fun loadImage(resource: String): BufferedImage? {
        try {
            DxrmcEarlyWindowProvider::class.java.getResourceAsStream(resource).use { `in` ->
                if (`in` == null) {
                    LOGGER.warn("{} is missing from the early-window jar", resource)
                    return null
                }
                return ImageIO.read(`in`)
            }
        } catch (t: Throwable) {
            LOGGER.warn("cannot decode {}: {}", resource, t.toString())
            return null
        }
    }

    /** 用原版 Mojangles 字形表画说明文字；字宽取最后一个非空列 +1。  */
    private fun drawMojangles(g: Graphics2D, text: String, canvasWidth: Int, baselineY: Int, scale: Int) {
        if (mojangles == null) {
            return
        }
        var totalWidth = 0
        for (element in text) {
            totalWidth += glyphAdvance(element) * scale
        }
        var x = (canvasWidth - totalWidth) / 2
        val top = baselineY - 8 * scale
        for (element in text) {
            val advance = glyphAdvance(element)
            drawGlyph(g, element, x, top, scale)
            x += advance * scale
        }
        g.color = CAPTION_COLOR
    }

    private fun glyphAdvance(c: Char): Int {
        val cellX = (c.code and 0x0F) * 8
        val cellY = ((c.code shr 4) and 0x0F) * 8
        var lastColumn = 1
        for (column in 0..7) {
            for (row in 0..7) {
                if ((mojangles!!.getRGB(cellX + column, cellY + row) ushr 24) != 0) {
                    lastColumn = max(lastColumn, column + 1)
                }
            }
        }
        return lastColumn + 1
    }

    private fun drawGlyph(g: Graphics2D, c: Char, x: Int, top: Int, scale: Int) {
        val cellX = (c.code and 0x0F) * 8
        val cellY = ((c.code shr 4) and 0x0F) * 8
        g.color = Color(0x3F, 0x3F, 0x3F)
        for (row in 0..7) {
            for (column in 0..7) {
                if ((mojangles!!.getRGB(cellX + column, cellY + row) ushr 24) != 0) {
                    g.fillRect(x + column * scale + scale, top + row * scale + scale, scale, scale)
                }
            }
        }
        g.color = CAPTION_COLOR
        for (row in 0..7) {
            for (column in 0..7) {
                if ((mojangles!!.getRGB(cellX + column, cellY + row) ushr 24) != 0) {
                    g.fillRect(x + column * scale, top + row * scale, scale, scale)
                }
            }
        }
    }

    /** 必须走 surface → texture：软件 renderer 会**静默忽略**流式纹理上传（不报错、也不显示）。  */
    private fun presentFrame(frame: BufferedImage) {
        if (gameBackend != null) {
            presentGameFrame(frame)
            return
        }
        val width = frame.width
        val height = frame.height
        val argb = frame.getRGB(0, 0, width, height, null, 0, width)
        val pixels = MemoryUtil.memAlloc(width * height * 4)
        try {
            pixels.asIntBuffer().put(argb)
            val surface = SDLSurface.nSDL_CreateSurfaceFrom(
                width, height, SDLPixels.SDL_PIXELFORMAT_ARGB8888,
                MemoryUtil.memAddress(pixels), width * 4
            )
            if (surface == 0L) {
                logTextureFailure("SDL_CreateSurfaceFrom")
                return
            }
            val texture = SDLRender.nSDL_CreateTextureFromSurface(renderer, surface)
            if (texture == 0L) {
                logTextureFailure("SDL_CreateTextureFromSurface")
                SDLSurface.nSDL_DestroySurface(surface)
                return
            }
            SDLRender.nSDL_RenderTexture(renderer, texture, 0L, 0L)
            SDLRender.nSDL_DestroyTexture(texture)
            SDLSurface.nSDL_DestroySurface(surface)
        } finally {
            MemoryUtil.memFree(pixels)
        }
        SDLRender.SDL_RenderPresent(renderer)
    }

    private fun logTextureFailure(what: String) {
        if (!textureFailureLogged) {
            textureFailureLogged = true
            LOGGER.warn("{} failed: {}", what, SDLError.SDL_GetError())
        }
    }

    override fun setMinecraftVersion(version: String?) {
        LOGGER.info("minecraftVersion={}", version)
    }

    override fun setNeoForgeVersion(version: String?) {
        LOGGER.info("neoForgeVersion={}", version)
    }

    override fun crash(message: String?) {
        LOGGER.error("crash: {}", message)
    }

    override fun displayFatalErrorAndExit(
        issues: MutableList<ModLoadingIssue?>, modsFolder: Path?,
        logFile: Path?, crashReportFile: Path?
    ) {
        LOGGER.error("fatal loading error, {} issue(s)", issues.size)
        Runtime.getRuntime().halt(1)
    }

    @Synchronized
    override fun stopEventPolling() {
        stopped = true
    }

    @Synchronized
    fun claimWindow(): Long {
        check(!(lease != null && lease!!.isClaimed())) { "Early window has already been claimed by Minecraft" }
        if (closed || lease == null) {
            return 0L
        }
        stopped = true
        releaseRenderer()
        return lease!!.claim()
    }

    @Synchronized
    override fun handOverToMinecraft(renderBackend: Supplier<Any?>): WindowState {
        check(!(closed || handedOver)) { "Early window handoff is already complete or closed" }
        val state = snapshot()
        handedOver = true
        if (lease == null || !lease!!.isClaimed()) {
            LOGGER.info("graphics backend is not D3D12 - dropping the early window, vanilla creates its own")
            close()
            return state
        }
        LOGGER.info("handing the early window over to Minecraft (same window, no recreate)")
        releaseRenderer()
        try {
            gameBackend = renderBackend.get() as ELSRenderBackend?
            gameRenderThread = Thread.currentThread()
            check(gameBackend!!.windowHandle == window) { "Loading backend changed the adopted SDL window" }
            stopped = false
            redraw()
            return state
        } catch (failure: RuntimeException) {
            close()
            throw failure
        } catch (failure: Error) {
            close()
            throw failure
        }
    }

    @Synchronized
    override fun periodicTick() {
        if (stopped) {
            return
        }
        if (gameBackend != null && Thread.currentThread() !== gameRenderThread) {
            return
        }
        if (!handedOver && window != 0L) {
            if (Thread.currentThread() !== earlyWindowThread) {
                return
            }
            pollEarlyEvents()
        }
        progressTicks++
        if (progressTicks % 4 == 0) {
            redraw()
        }
    }

    override fun updateProgress(label: String?) {
    }

    @Synchronized
    override fun completeProgress() {
        progressTicks = 50
        if (if (gameBackend == null)
                Thread.currentThread() === earlyWindowThread
            else
                Thread.currentThread() === gameRenderThread
        ) {
            redraw()
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        stopped = true
        if (gameBackend != null) {
            val backend = gameBackend!!
            val texture = gameTexture
            gameBackend = null
            gameTexture = null
            backend.guardResourceCleanup { backend.use { backend -> texture?.close() } }
        }
        releaseRenderer()
        if (lease != null) lease!!.closeUnclaimed()

        window = 0L
    }

    private fun releaseRenderer() {
        if (renderer != 0L) {
            SDLRender.SDL_SetRenderDrawColor(renderer, 0.toByte(), 0.toByte(), 0.toByte(), 255.toByte())
            SDLRender.SDL_RenderClear(renderer)
            SDLRender.SDL_RenderPresent(renderer)
            SDLRender.SDL_DestroyRenderer(renderer)
            renderer = 0L
        }
    }

    private fun pollEarlyEvents() {
        SDL_Event.malloc().use { event ->
            while (SDLEvents.SDL_PollEvent(event)) {
                if (event.type() == SDLEvents.SDL_EVENT_QUIT
                    || event.type() == SDLEvents.SDL_EVENT_WINDOW_CLOSE_REQUESTED
                    && SDLEvents.SDL_GetWindowFromEvent(event) == window
                ) {
                    close()
                    throw CancellationException("Early loading window was closed")
                }
            }
        }
    }

    private fun snapshot(): WindowState {
        if (window == 0L) return WindowState(0, 0, INITIAL_WIDTH, INITIAL_HEIGHT, false, false, false, false)
        MemoryStack.stackPush().use { stack ->
            val x = stack.callocInt(1)
            val y = stack.callocInt(1)
            val width = stack.ints(INITIAL_WIDTH)
            val height = stack.ints(INITIAL_HEIGHT)
            val position = SDLVideo.SDL_GetWindowPosition(window, x, y)
            SDLVideo.SDL_GetWindowSize(window, width, height)
            val flags = SDLVideo.SDL_GetWindowFlags(window)
            return WindowState(
                x.get(0), y.get(0), width.get(0), height.get(0), position,
                (flags and SDLVideo.SDL_WINDOW_MINIMIZED) != 0L,
                (flags and SDLVideo.SDL_WINDOW_MAXIMIZED) != 0L,
                (flags and SDLVideo.SDL_WINDOW_FULLSCREEN) != 0L
            )
        }
    }

    private fun presentGameFrame(frame: BufferedImage) {
        if (!gameBackend!!.startFrame { width: Int, height: Int -> }) return
        if (gameTexture != null && (gameTexture!!.width() != frame.width || gameTexture!!.height() != frame.height)) {
            gameTexture!!.close()
            gameTexture = null
        }
        if (gameTexture == null) {
            gameTexture = gameBackend!!.createTexture(
                "Illusion loading screen", frame.width, frame.height,
                TextureFormat.RGBA8_UNORM, true
            )
        }
        val pixels = MemoryUtil.memAlloc(frame.width * frame.height * 4)
        try {
            MemoryStack.stackPush().use { stack ->
                for (pixel in frame.getRGB(0, 0, frame.width, frame.height, null, 0, frame.width)) {
                    pixels.put((pixel ushr 16).toByte()).put((pixel ushr 8).toByte()).put(pixel.toByte())
                        .put((pixel ushr 24).toByte())
                }
                pixels.flip()
                gameBackend!!.writeToTexture(gameTexture, pixels)
                val width = stack.mallocInt(1)
                val height = stack.mallocInt(1)
                SDLVideo.SDL_GetWindowSizeInPixels(window, width, height)
                gameBackend!!.presentTexture(gameTexture, ThemeColor.ofRgb(0), width.get(0), height.get(0))
            }
        } finally {
            MemoryUtil.memFree(pixels)
        }
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger("dxrmc/earlywindow")

        private const val INITIAL_WIDTH = 854
        private const val INITIAL_HEIGHT = 480

        private const val LOGO_RESOURCE = "/assets/dxrmc/logo_flat_dark.jpg"

        /** 原版默认字形表（Mojangles）：16×16 格、每格 8×8，覆盖 U+0000..U+00FF。  */
        private const val MOJANGLES_RESOURCE = "/assets/dxrmc/mojangles_ascii.png"
        private const val CAPTION = "Initializing DirectX 12 backend..."

        private val BAR_FILL = Color(0xC4, 0x6B, 0xFF)
        private val BAR_TRACK = Color(0x2E, 0x32, 0x38)
        private val BACKGROUND = Color(0x00, 0x00, 0x00)
        private val CAPTION_COLOR = Color(0xD8, 0xDC, 0xE2)
    }
}
