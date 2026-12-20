package io.github.dxegp.d3d12.ffi

import io.github.dxegp.diagnostics.IllusionLogger
import io.github.dxegp.d3d12.command.D3D12FenceCallback
import java.lang.foreign.*
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class FrameProgramsFailure(internal val resultCode: Int?) {
    INVALID_REQUEST(0),
    COMPILATION_FAILED(-1),
    BUSY(-2),
    STALE(-3),
    INVALID_CONTEXT(-4),
    SUBMISSION_UNKNOWN(-5),
    ABI_CONTRACT(null),
}

class FrameProgramsException(
    val failure: FrameProgramsFailure,
    val operation: String,
    val nativeResult: Int?,
    detail: String,
) : IllegalStateException("Frame programs $operation failed: $failure ($nativeResult): $detail")

internal enum class DisplaySubmissionState { NONE, QUEUED, SUBMITTED, FAILED, UNKNOWN }
internal enum class DisplayPresentOutcome { PENDING, SUCCEEDED, OCCLUDED, MODE_CHANGED, FAILED, NOT_CALLED, CANCELLED, UNKNOWN }
internal enum class DisplayPresentRetirement { PENDING, SIGNALLED, NOT_REQUIRED, UNKNOWN }
internal enum class DebugPanelStatus { READY, FAILED, UNAVAILABLE }

internal data class DisplayPresentReceipt(
    val serial: Long,
    val worldEpoch: Long,
    val realFrameId: Long,
    val configVersion: Long,
    val resourceVersion: Long,
    val providerGeneration: Long,
    val historyGeneration: Long,
    val commandFenceValue: Long,
    val submitQueueFenceValue: Long,
    val presentQueueFenceValue: Long,
    val submission: DisplaySubmissionState,
    val outcome: DisplayPresentOutcome,
    val dxgiStatus: Int,
    val flags: Int,
    val outputFrameCount: Int,
    val retirement: DisplayPresentRetirement,
) {
    val dxgiStatusValid: Boolean get() = flags and 4 != 0
}

internal sealed interface DisplayFrameSettlement {
    data object Empty : DisplayFrameSettlement
    data class Completed(val receipt: DisplayPresentReceipt) : DisplayFrameSettlement
    data class TimedOut(val receipt: DisplayPresentReceipt) : DisplayFrameSettlement
    data class SubmissionUnknown(val receipt: DisplayPresentReceipt) : DisplayFrameSettlement
}

/**
 * Java FFM binding for MCDR.
 * Handles are plain `long`, 0 = missing; every handle is linked once and must be invoked with a
 * descriptor that matches its native prototype exactly (see [MethodHandle.invokeExact]).
 */
object MCDR_ABI {
    fun D3D12ConvertShader(request: String): String = NagaLibrary.convert(request)

    /** [logging] logLevel gates every per-frame diagnostic print. */
    val LOG_VERBOSE: Boolean
        get() = IllusionLogger.debugEnabled()
    private const val LIB_NAME = "MCDR.dll"
    /** Owns the loaded library and every upcall stub; lives for the process. */
    private val ARENA: Arena = Arena.global()
    private val LINKER: Linker = Linker.nativeLinker()
    private var LIB: SymbolLookup? = null
    private var LOAD_FAILURE: Throwable? = null
    private var FENCE_STUB: MemorySegment? = null
    init {
        var lib: SymbolLookup? = null
        var failure: Throwable? = null
        try {
            val dllPath = NativeLibraryResources.awaitMcdrPath()
            lib = SymbolLookup.libraryLookup(dllPath, ARENA)
        } catch (t: Throwable) {
            failure = t
        }
        val loaded = lib
        if (loaded == null) {
            LIB = null
            LOAD_FAILURE = failure
        } else {
            LIB = loaded
            var bindFailure: Throwable? = null
            try {
                bindFenceStub()
            } catch (t: Throwable) {
                bindFailure = t
            }
            LOAD_FAILURE = bindFailure
        }
    }

    @JvmField internal val MH_abiversion = linkRequired("mcdrABIVersion", fd(MCDRLayout.I32))
    @JvmField internal val MH_abilayout = linkRequired("mcdrABILayout", fdv(MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_lasterror = linkRequired("mcdrLastError", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_setlogverbose = linkRequired("mcdrSetLogVerbose", fdv(MCDRLayout.I32))
    @JvmField internal val MH_setenvironment = skipOptional("mcdr_dx12SetEnvironment", fdv(MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_setloglevel = skipOptional("mcdrSetLogLevel", fdv(MCDRLayout.I32))
    @JvmField internal val MH_setframecallcounters = skipOptional("mcdr_dx12SetFrameCallCounters", MCDRLayout.SET_FRAME_CALL_COUNTERS)
    @JvmField internal val MH_setshutdowntrace = skipOptional("mcdrSetShutdownTraceAlways", fdv(MCDRLayout.I32))
    @JvmField internal val MH_setlogfile = skipOptional("mcdrSetLogFile", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_setpixcapture = skipOptional("mcdrSetPixCapture", fd(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_setpixdirectory = skipOptional(
        "mcdrSetPixDirectory",
        fd(MCDRLayout.I32, MCDRLayout.PTR),
    )
    @JvmField internal val MH_startpixtiming = skipOptional(
        "mcdrStartPixTimingCapture",
        fd(MCDRLayout.I32, MCDRLayout.PTR),
    )
    @JvmField internal val MH_stoppixtiming = skipOptional("mcdrStopPixTimingCapture", fd(MCDRLayout.I32))
    @JvmField internal val MH_debugpanelrender = skipOptional("mcdr_debugPanelRenderV1",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_setshadingrate = skipOptional("mcdrSetShadingRate", fd(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_setantialiasing = skipOptional("mcdrSetAntiAliasing", fd(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_setshadingratenow = skipOptional("mcdr_dx12SetShadingRateNow", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_setshadingratecombiners = skipOptional("mcdr_dx12SetShadingRateCombiners", fd(MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_querydlss = skipOptional("mcdr_dx12QueryDlss", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_srpick = skipOptional("mcdr_dx12SrPick", fd(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_fgprepare = skipOptional("mcdr_dx12FgPrepare", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_fgabort = skipOptional("mcdr_dx12FgAbort", fd(MCDRLayout.I32, MCDRLayout.I64))
    @JvmField internal val MH_commitpreparedconfiguration = skipOptional("mcdr_dx12CommitPreparedConfiguration", fd(MCDRLayout.I32, MCDRLayout.I64, MCDRLayout.I64, MCDRLayout.I32))
    @JvmField internal val MH_srprepare = skipOptional("mcdr_dx12SrPrepare", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_srcommit = skipOptional("mcdr_dx12SrCommit", fd(MCDRLayout.I32, MCDRLayout.I64))
    @JvmField internal val MH_srabort = skipOptional("mcdr_dx12SrAbort", fd(MCDRLayout.I32, MCDRLayout.I64))
    @JvmField internal val MH_srquerycaps = skipOptional("mcdr_dx12SrQueryCaps", fd(MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_srcreate = skipOptional(
        "mcdr_dx12SrCreate",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32)
    )
    @JvmField internal val MH_srresize = skipOptional(
        "mcdr_dx12SrResize",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32)
    )
    @JvmField internal val MH_srjitter = skipOptional("mcdr_dx12SrJitter", fd(MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_srdestroy = skipOptional("mcdr_dx12SrDestroy", fdv())
    @JvmField internal val MH_srjitterphase = skipOptional(
            "mcdr_dx12SrJitterPhaseCount",
            fd(MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32),
        )
    @JvmField internal val MH_srquery = skipOptional("mcdr_dx12SrQuery", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_fgpick = skipOptional("mcdr_dx12FgPick", fd(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_fgquerycaps = skipOptional(
        "mcdr_dx12FgQueryCaps",
        fd(MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.PTR)
    )
    @JvmField internal val MH_fgsetmode = skipOptional("mcdr_dx12FgSetMode", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_fgpresented = skipOptional("mcdr_dx12FgPresented", fd(MCDRLayout.I32))
    @JvmField internal val MH_fgstatus = skipOptional("mcdr_dx12FgStatus", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_fgstate = skipOptional("mcdr_dx12FgState", fd(MCDRLayout.I32))
    @JvmField internal val MH_fgsetuitexture = skipOptional("mcdr_dx12FgSetUiTexture", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_fgsetuicomposition = skipOptional("mcdr_dx12FgSetUiComposition", fdv(MCDRLayout.I32))
    @JvmField internal val MH_fguicompositionready = skipOptional("mcdr_dx12FgUiCompositionReady", fd(MCDRLayout.I32))
    @JvmField internal val MH_setdlssenabled = skipOptional("mcdr_dx12SetDlssEnabled", fd(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_snapshotdlssdepth = skipOptional("mcdr_dx12SnapshotDlssDepth",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_setdlssquality = skipOptional("mcdr_dx12SetDlssQuality", fd(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_setdlssrenderpreset = skipOptional("mcdr_dx12SetDlssRenderPreset", fd(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_reflexframebegin = skipOptional("mcdr_dx12ReflexFrameBegin", fdv())
    @JvmField internal val MH_reflexmarker = skipOptional("mcdr_dx12ReflexMarker", fdv(MCDRLayout.I32))
    @JvmField internal val MH_meshsupport = skipOptional("mcdr_dx12QueryMeshSupport", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I32
    ))
    @JvmField internal val MH_setreflexmode = skipOptional("mcdr_dx12SetReflexMode", fdv(MCDRLayout.I32))
    @JvmField internal val MH_setdlssgmode = skipOptional("mcdr_dx12SetDlssgMode", fdv(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_getdlssgpresented = skipOptional("mcdr_dx12GetDlssgPresented", fd(MCDRLayout.I32))
    @JvmField internal val MH_setreflexframelimit = skipOptional("mcdr_dx12SetReflexFrameLimit", fdv(MCDRLayout.I32))
    @JvmField internal val MH_sethdrmode = skipOptional("mcdr_dx12SetHdrMode", fdv(MCDRLayout.I32))
    @JvmField internal val MH_setraytracingmode = skipOptional("mcdr_dx12SetRaytracingMode", fdv(MCDRLayout.I32))
    @JvmField internal val MH_setswapchainoptions = skipOptional("mcdr_dx12SetSwapchainOptions", fdv(MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_gethdrappliedmode = skipOptional("mcdr_dx12GetHdrAppliedMode", fd(MCDRLayout.I32))
    @JvmField internal val MH_reflexavailable = skipOptional("mcdr_dx12ReflexAvailable", fd(MCDRLayout.I32))
    @JvmField internal val MH_dlssavailable = skipOptional("mcdr_dx12DlssAvailable", fd(MCDRLayout.I32))
    @JvmField internal val MH_setdlssoutput = skipOptional("mcdr_dx12SetDlssOutput",
        fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_createdevice = linkRequired("mcdr_dx12CreateDevice", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_destroydevice = linkRequired("mcdr_dx12DestroyDeviceChecked", fd(MCDRLayout.I32))
    @JvmField internal val MH_createtexture = linkRequired("mcdr_dx12CreateTexture", fd(
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32
    ))
    @JvmField internal val MH_createCpuInitializedVertexPage = linkRequired("mcdr_dx12CreateCpuInitializedVertexPage", fd(MCDRLayout.PTR, MCDRLayout.I64))
    @JvmField internal val MH_createbuffer = linkRequired("mcdr_dx12CreateBuffer", fd(MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I64))
    @JvmField internal val MH_createsampler = linkRequired("mcdr_dx12CreateSampler", fd(
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.F32
    ))
    @JvmField internal val MH_createsamplerbias = skipOptional("mcdr_dx12CreateSamplerWithMipBias", fd(
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.F32,
        MCDRLayout.F32
    ))
    @JvmField internal val MH_createtextureview = linkRequired("mcdr_dx12CreateTextureView", fd(
        MCDRLayout.PTR,
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.I32
    ))
    @JvmField internal val MH_destroyresource = linkRequired("mcdr_dx12DestroyResource", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_mapbuffer = linkRequired("mcdr_dx12MapBuffer", fd(
        MCDRLayout.PTR,
        MCDRLayout.PTR,
        MCDRLayout.I64,
        MCDRLayout.I64,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.PTR
    ))
    @JvmField internal val MH_unmapbuffer = linkRequired("mcdr_dx12UnmapBuffer", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_enumerateadapters = linkRequired("mcdr_dx12EnumerateAdapters", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_getadapterinfo = linkRequired("mcdr_dx12GetAdapterInfo", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_getqueuehandle = linkRequired("mcdr_dx12GetQueueHandle", fd(MCDRLayout.I64))
    @JvmField internal val MH_getdevicehandle = linkRequired("mcdr_dx12GetDeviceHandle", fd(MCDRLayout.I64))
    @JvmField internal val MH_createhiddenwindow = linkRequired("mcdr_dx12CreateHiddenWindow", fd(MCDRLayout.I64, MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_destroyhiddenwindow = linkRequired("mcdr_dx12DestroyHiddenWindow", fdv(MCDRLayout.I64))
    @JvmField internal val MH_gettimestampfrequency = linkRequired("MCDR_D3D12_get_timestamp_frequency", fd(MCDRLayout.I64))
    private val setGpuTiming = linkRequired("mcdr_dx12SetGpuTimingEnabled", MCDRLayout.SET_GPU_TIMING)
    private val markGpuTiming = linkRequired("mcdr_dx12MarkGpuTiming", MCDRLayout.MARK_GPU_TIMING)
    private val readGpuTiming = linkRequired("mcdr_dx12ReadGpuTimingNs", MCDRLayout.READ_GPU_TIMING)
    @JvmField internal val MH_createcommandencoder = linkRequired("MCDR_D3D12_create_command_encoder", fd(MCDRLayout.PTR))
    @JvmField internal val MH_destroycommandencoder = linkRequired("mcdr_dx12DestroyCommandEncoder", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_submit = linkRequired("mcdr_dx12Submit", fd(MCDRLayout.I64, MCDRLayout.PTR))
    @JvmField internal val MH_commandrecordingstatusv1 = linkRequired("mcdr_dx12CommandRecordingStatusV1", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_settlecommandsubmissionv1 = linkRequired("mcdr_dx12SettleCommandSubmissionV1",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I64, MCDRLayout.PTR))
    @JvmField internal val MH_destroycommandencodercheckedv1 = linkRequired("mcdr_dx12DestroyCommandEncoderCheckedV1",
        fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_waitforfence = linkRequired("mcdr_dx12WaitForFence", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I64, MCDRLayout.I64))
    @JvmField internal val MH_getfencevalue = linkRequired("mcdr_dx12GetFenceValue", fd(MCDRLayout.I64, MCDRLayout.PTR))
    @JvmField internal val MH_gettimestampnow = linkRequired("mcdr_dx12GetTimestampNow", fd(MCDRLayout.I64, MCDRLayout.PTR))
    @JvmField internal val MH_islistopen = linkRequired("mcdr_dx12IsListOpen", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_writetotexture = linkRequired("mcdr_dx12WriteToTextureChecked", fd(MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.PTR,
        MCDRLayout.I64,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32
    ))
    @JvmField internal val MH_copytexturetobuffer = linkRequired("mcdr_dx12CopyTextureToBuffer",
        fdv(
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I64
        ))
    @JvmField internal val MH_clearcolortexture = linkRequired("mcdr_dx12ClearColorTexture", fdv(
        MCDRLayout.PTR,
        MCDRLayout.PTR,
        MCDRLayout.F32,
        MCDRLayout.F32,
        MCDRLayout.F32,
        MCDRLayout.F32
    ))
    @JvmField internal val MH_cleardepthtexture = linkRequired("mcdr_dx12ClearDepthTexture", fdv(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.F64))
    @JvmField internal val MH_clearcolortextureregion = linkRequired("mcdr_dx12ClearColorTextureRegion",
        fdv(
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.F32,
            MCDRLayout.F32,
            MCDRLayout.F32,
            MCDRLayout.F32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        ))
    @JvmField internal val MH_cleardepthtextureregion = linkRequired("mcdr_dx12ClearDepthTextureRegion",
        fdv(
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.F64,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        ))
    @JvmField internal val MH_getactivecolortexture = linkRequired("mcdr_dx12GetActiveColorTexture", fd(MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_createquerypool = linkRequired("mcdr_dx12CreateQueryPool", fd(MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_destroyquerypool = linkRequired("mcdr_dx12DestroyQueryPool", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_writetimestamp = linkRequired("mcdr_dx12WriteTimestamp", fdv(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_readqueryvalue = linkRequired("mcdr_dx12ReadQueryValue", fd(MCDRLayout.I64, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_readqueryvalues = linkRequired("mcdr_dx12ReadQueryValues", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.PTR
    ))
    @JvmField internal val MH_initasyncrenderer = linkRequired("mcdr_dx12InitAsyncRenderer", fdv(MCDRLayout.I32))
    @JvmField internal val MH_destroyasyncrenderer = linkRequired("mcdr_dx12DestroyAsyncRenderer", fd(MCDRLayout.I32))
    @JvmField internal val MH_asyncrenderbeginframe = linkRequired("mcdr_dx12AsyncRenderBeginFrame", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_asyncrenderwaitcomplete = linkRequired("mcdr_dx12AsyncRenderWaitComplete", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I64
    ))
    @JvmField internal val MH_asyncrenderisrecordingready = linkRequired("mcdr_dx12AsyncRenderIsRecordingReady", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_asyncrenderwaitrecordingready = linkRequired("mcdr_dx12AsyncRenderWaitRecordingReady", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I64
    ))
    @JvmField internal val MH_asyncsendcommandsready = linkRequired("mcdr_dx12AsyncSendCommandsReady", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_clearasyncrenderctx = linkRequired("mcdr_dx12ClearAsyncRenderCtx", fdv())
    @JvmField internal val MH_applysmaatotexture = skipOptional("mcdr_dx12ApplySmaaToTexture",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_blittexturetotexture = skipOptional("mcdr_dx12BlitTextureToTexture",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_sharpentexturetotexture = skipOptional("mcdr_dx12SharpenTextureToTexture",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.F32))
    private val terrainCreate = fd(MCDRLayout.PTR,
        MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I64, MCDRLayout.PTR, MCDRLayout.I32)
    @JvmField internal val MH_createterrainworkgraph = linkRequired("mcdr_dx12CreateTerrainWorkGraphV3", terrainCreate)
    @JvmField internal val MH_createterrainworkgraphlayer = linkRequired("mcdr_dx12CreateTerrainWorkGraphV4", terrainCreate)
    @JvmField internal val MH_createterrainworkgraphregions = linkRequired("mcdr_dx12CreateTerrainWorkGraphV5",
        MCDRLayout.CREATE_TERRAIN_WORK_GRAPH_REGIONS)
    @JvmField internal val MH_createResidentTerrainWorkGraph = linkRequired("mcdr_dx12CreateTerrainWorkGraphV6",
        MCDRLayout.CREATE_TERRAIN_WORK_GRAPH_REGIONS)
    @JvmField internal val MH_destroyterrainworkgraph = linkRequired("mcdr_dx12DestroyTerrainWorkGraph", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_prepareterrainworkgraph = linkRequired("mcdr_dx12PrepareTerrainWorkGraphV2", fd(MCDRLayout.PTR,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR,
        MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I64))
    @JvmField internal val MH_prepareterrainworkgraphbatches = linkRequired("mcdr_dx12PrepareTerrainWorkGraphBatches",
        MCDRLayout.PREPARE_TERRAIN_WORK_GRAPH_BATCHES)
    @JvmField internal val MH_prepareterrainworkgraphlayer = linkRequired("mcdr_dx12PrepareTerrainWorkGraphLayer",
        MCDRLayout.PREPARE_TERRAIN_WORK_GRAPH_BATCHES)
    @JvmField internal val MH_terrainocclusionepoch = linkRequired("mcdr_dx12TerrainOcclusionEpoch", MCDRLayout.TERRAIN_OCCLUSION_EPOCH)
    @JvmField internal val MH_reuseTerrainLayer = linkRequired("mcdr_dx12TryReuseTerrainLayerV1", MCDRLayout.REUSE_TERRAIN_LAYER)
    @JvmField internal val MH_prepareTerrainLayer = linkRequired("mcdr_dx12PrepareTerrainWorkGraphLayerV3", MCDRLayout.PREPARE_TERRAIN_LAYER_V3)
    @JvmField internal val MH_drawterrainworkgraph = linkRequired("mcdr_dx12DrawTerrainWorkGraph", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I64))
    @JvmField internal val MH_destroyterrainbatch = linkRequired("mcdr_dx12DestroyTerrainBatch", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_vanillabegin = linkRequired("mcdr_dx12VanillaBeginFrame", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_vanillaworld = linkRequired("mcdr_dx12VanillaWorldReady", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_vanillagui = linkRequired("mcdr_dx12VanillaGuiReady", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_vanillapublish = linkRequired("mcdr_dx12VanillaPublishPreparedFrame", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_vanillaevaluate = linkRequired("mcdr_dx12VanillaEvaluateReconstruction", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_vanillaworldoutput = linkRequired("mcdr_dx12VanillaPrepareWorldOutput", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_beginIndependentDisplay = linkRequired("mcdr_dx12BeginIndependentDisplayFrame", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_begindisplay = linkRequired("mcdr_dx12BeginDisplayFrame", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_settledisplay = linkRequired("mcdr_dx12SettleDisplayFrameV1", fd(
        MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I64, MCDRLayout.PTR))
    @JvmField internal val MH_abortdisplay = linkRequired("mcdr_dx12AbortDisplayFrame", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_preparedisplay = linkRequired("mcdr_dx12PrepareDisplayFrame", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_submitdisplay = linkRequired("mcdr_dx12SubmitDisplayFrame", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_prewarmdisplay = linkRequired("mcdr_dx12PrewarmDisplayFrame", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.I64))
    @JvmField internal val MH_vanillareset = linkRequired("mcdr_dx12VanillaResetFrame", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_vanillabegindeclared = linkRequired("mcdr_dx12VanillaBeginDeclaredPass", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_vanillafinishdeclared = linkRequired("mcdr_dx12VanillaFinishDeclaredPass", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_vanillabeginraster = linkRequired("mcdr_dx12VanillaBeginRasterPass", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_invalidatereconstructioninputs = linkRequired("mcdr_dx12InvalidateReconstructionInputs", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_prewarmframeprep = linkRequired("mcdr_dx12PrewarmFrameprep", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.I64, MCDRLayout.I32))
    @JvmField internal val MH_prepareframeprograms = linkRequired("mcdr_dx12PrepareFramePrograms", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.I64, MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_commitframeprograms = linkRequired("mcdr_dx12CommitFramePrograms", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_abortframeprograms = linkRequired("mcdr_dx12AbortFramePrograms", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_producereactivemask = linkRequired("mcdr_dx12ProduceReactiveMask", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR,
        MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I64, MCDRLayout.I64, MCDRLayout.I64, MCDRLayout.I64))
    @JvmField internal val MH_produceprovidermasks = linkRequired("mcdr_dx12ProduceProviderMasks", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR,
        MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32,
        MCDRLayout.I64, MCDRLayout.I64, MCDRLayout.I64, MCDRLayout.I64))
    @JvmField internal val MH_produceprovidermasksv2 = linkRequired("mcdr_dx12ProduceProviderMasksV2", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_producevrs = linkRequired("mcdr_dx12ProduceVrs", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR,
        MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32,
        MCDRLayout.I32, MCDRLayout.I64, MCDRLayout.I64, MCDRLayout.I64, MCDRLayout.I64,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_produceexposure = linkRequired("mcdr_dx12ProduceExposure", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR,
        MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.F32))
    @JvmField internal val MH_resetframeprep = linkRequired("mcdr_dx12ResetFrameprep", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_createworkgraph = linkRequired("mcdr_dx12CreateWorkGraph", fd(MCDRLayout.PTR,
        MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR,
        MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I64))
    @JvmField internal val MH_destroyworkgraph = linkRequired("mcdr_dx12DestroyWorkGraph", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_dispatchworkgraph = linkRequired("mcdr_dx12DispatchWorkGraph", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_creategraphicspipeline = linkRequired("mcdr_dx12CreateGraphicsPipeline", fd(MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_creategraphicsconstants = linkRequired("mcdr_dx12CreateGraphicsPipelineWithConstants", fd(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_meshrootsigconstants = linkRequired("mcdr_dx12CreateMeshRootSignatureWithConstants", fd(MCDRLayout.I64, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_createmeshconstants = linkRequired("mcdr_dx12CreateMeshPipelineWithConstants", fd(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_createmeshrootconstants = linkRequired("mcdr_dx12CreateMeshPipelineWithRootConstants", fd(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I64, MCDRLayout.I32))
    @JvmField internal val MH_destroypipeline = linkRequired("mcdr_dx12DestroyPipeline", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_compileshaderdxc = linkRequired("mcdr_dx12CompileShaderDxc", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.PTR,
        MCDRLayout.PTR,
        MCDRLayout.I32
    ))
    @JvmField internal val MH_createmeshpipeline = linkRequired("mcdr_dx12CreateMeshPipeline", fd(MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_createmeshpipelineroot = linkRequired("mcdr_dx12CreateMeshPipelineWithRootSignature",
        fd(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I64))
    @JvmField internal val MH_meshrootsig = linkRequired("mcdr_dx12CreateMeshRootSignature",
        fd(MCDRLayout.I64, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_meshrootsigrelease = linkRequired("mcdr_dx12ReleaseRootSignature", fdv(MCDRLayout.I64))
    @JvmField internal val MH_createcomputepipeline = linkRequired("mcdr_dx12CreateComputePipeline", fd(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_createcomputepipelineshadingrate = linkRequired("mcdr_dx12CreateComputePipelineShadingRate",
        fd(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_createshadingrateimage = linkRequired("mcdr_dx12CreateShadingRateImage",
        fd(MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32))
    @JvmField internal val MH_setshadingrateimage = linkRequired("mcdr_dx12SetShadingRateImage",
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_createtexture3 = linkRequired("mcdr_dx12CreateComputePipelineTexture3",
        fd(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_createsurface = linkRequired("mcdr_dx12CreateSurface", fd(MCDRLayout.PTR, MCDRLayout.I64))
    @JvmField internal val MH_surfacepresentmodes = linkRequired("mcdr_dx12SurfacePresentModes", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32))
    @JvmField internal val MH_setexclusivefullscreen = linkRequired("mcdr_dx12SetExclusiveFullscreen", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I32
    ))
    @JvmField internal val MH_configuresurface = linkRequired("mcdr_dx12ConfigureSurface", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.I32,
        MCDRLayout.I32
    ))
    @JvmField internal val MH_acquiresurface = linkRequired("mcdr_dx12AcquireSurface", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_getbackbufferhandle = linkRequired("mcdr_dx12GetBackBufferHandle", fd(MCDRLayout.I64, MCDRLayout.PTR))
    @JvmField internal val MH_issurfacesuboptimal = linkRequired("mcdr_dx12IsSurfaceSuboptimal", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_readbacktexturepixels = linkRequired("mcdr_dx12ReadbackTexturePixels", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.PTR
    ))
    @JvmField internal val MH_readbacktexturepixelsin = skipOptional("mcdr_dx12ReadbackTexturePixelsIn", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I32,
        MCDRLayout.PTR
    ))
    @JvmField internal val MH_dlssoutputstate = skipOptional("mcdr_dx12DlssOutputState", fd(MCDRLayout.I32))
    @JvmField internal val MH_destroysurface = linkRequired("mcdr_dx12DestroySurfaceChecked", fd(MCDRLayout.I32, MCDRLayout.PTR))
    @JvmField internal val MH_setrastermotiontarget = linkRequired("mcdr_dx12SetRasterMotionTarget", fd(MCDRLayout.I32,
        MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR))
    @JvmField internal val MH_clearstenciltexture = linkRequired("mcdr_dx12ClearStencilTexture", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.PTR,
        MCDRLayout.I32
    ))
    @JvmField internal val MH_asyncfencecreate = linkRequired("mcdr_dx12AsyncFenceCreate", fd(MCDRLayout.PTR))
    @JvmField internal val MH_asyncfencedestroy = linkRequired("mcdr_dx12AsyncFenceDestroy", fdv(MCDRLayout.PTR))
    @JvmField internal val MH_asyncfencesignal = linkRequired("mcdr_dx12AsyncFenceSignal", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I64))
    @JvmField internal val MH_asyncfencewait = linkRequired("mcdr_dx12AsyncFenceWait", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I64,
        MCDRLayout.I64
    ))
    @JvmField internal val MH_asyncfenceiscomplete = linkRequired("mcdr_dx12AsyncFenceIsComplete", fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I64))
    @JvmField internal val MH_asyncfenceregistercallback = linkRequired("mcdr_dx12AsyncFenceRegisterCallback", fd(
        MCDRLayout.I32,
        MCDRLayout.PTR,
        MCDRLayout.I64,
        MCDRLayout.PTR,
        MCDRLayout.I64,
        MCDRLayout.I64
    ))

    @JvmField internal val MH_begincommandlist = linkRequiredDowncall("mcdr_dx12BeginCommandList") { fdv(MCDRLayout.PTR) }
    @JvmField internal val MH_begincommandlistwithwait = linkRequiredDowncall("mcdr_dx12BeginCommandListWithWait") {
        fdv(MCDRLayout.PTR, MCDRLayout.I64)
    }
    @JvmField internal val MH_endcommandlist = linkRequiredDowncall("mcdr_dx12EndCommandList") { fdv(MCDRLayout.PTR) }
    @JvmField internal val MH_submitv1 = linkRequiredDowncall("mcdr_dx12SubmitV1") {
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR)
    }
    @JvmField internal val MH_copybuffer = linkRequiredDowncall("mcdr_dx12CopyBuffer") {
        fdv(
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.I64
        )
    }
    @JvmField internal val MH_copybufferchecked = linkRequiredDowncall("mcdr_dx12CopyBufferChecked") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I64,
            MCDRLayout.PTR, MCDRLayout.I64, MCDRLayout.I64)
    }
    @JvmField internal val MH_copybufferbatchchecked = linkRequiredDowncall("mcdr_dx12CopyBufferBatchChecked") {
        MCDRLayout.COPY_BUFFER_BATCH_CHECKED
    }
    @JvmField internal val MH_copybuffertotexture = linkRequiredDowncall("mcdr_dx12CopyBufferToTextureChecked") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_copytexturetotexture = linkRequiredDowncall("mcdr_dx12CopyTextureToTextureChecked") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_beginrenderpass = linkRequiredDowncall("mcdr_dx12BeginRenderPass") {
        fdv(
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.F64,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_endrenderpass = linkRequiredDowncall("mcdr_dx12EndRenderPass") { fdv(MCDRLayout.PTR) }
    @JvmField internal val MH_replayrenderpassv1 = linkRequiredDowncall("mcdr_dx12ReplayRenderPassV1") {
        MCDRLayout.REPLAY_RENDER_PASS_V1
    }
    @JvmField internal val MH_pushgraphicsconstants = linkRequiredDowncall("mcdr_dx12PushGraphicsConstants") {
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32)
    }
    @JvmField internal val MH_ensuregraphicsstate = linkRequiredDowncall("mcdr_dx12EnsureGraphicsState") {
        fd(MCDRLayout.I32, MCDRLayout.PTR)
    }
    @JvmField internal val MH_drawterrainworkgraphv2 = linkRequiredDowncall("mcdr_dx12DrawTerrainWorkGraphV2") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I64, MCDRLayout.I64)
    }
    @JvmField internal val MH_multiDrawIndexedPacked = linkRequiredDowncall("mcdr_dx12MultiDrawIndexedPacked") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32)
    }
    @JvmField internal val MH_multiDrawIndexedSeparate = linkRequiredDowncall("mcdr_dx12MultiDrawIndexedSeparate") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR,
            MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32)
    }
    @JvmField internal val MH_multiDrawPacked = linkRequiredDowncall("mcdr_dx12MultiDrawPacked") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32)
    }
    @JvmField internal val MH_multiDrawSeparate = linkRequiredDowncall("mcdr_dx12MultiDrawSeparate") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32)
    }
    @JvmField internal val MH_multiDrawBound = linkRequiredDowncall("mcdr_dx12MultiDrawBound") {
        fd(MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.I32,
            MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.I32,
            MCDRLayout.PTR)
    }
    @JvmField internal val MH_dispatchmesh = linkRequiredDowncall("mcdr_dx12DispatchMesh") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_meshdrawmeshlets = linkRequiredDowncall("mcdr_dx12MeshDrawMeshlets") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.I64,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.I64,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_dispatchcompute = linkRequiredDowncall("mcdr_dx12DispatchCompute") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_dispatchcomputeshadingrate = linkRequiredDowncall("mcdr_dx12DispatchComputeShadingRate") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR,
            MCDRLayout.PTR, MCDRLayout.PTR,
            MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32
        )
    }
    @JvmField internal val MH_dispatchtexture3 = linkRequiredDowncall("mcdr_dx12DispatchComputeTexture3") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR,
            MCDRLayout.PTR, MCDRLayout.PTR,
            MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32, MCDRLayout.I32
        )
    }
    @JvmField internal val MH_blitsurface = linkRequiredDowncall("mcdr_dx12BlitSurface") {
        fdv(MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.PTR)
    }
    @JvmField internal val MH_presentsurface = linkRequiredDowncall("mcdr_dx12PresentSurface") { fdv(MCDRLayout.PTR) }
    @JvmField internal val MH_setpipeline = linkRequiredDowncall("mcdr_dx12SetPipeline") {
        fd(MCDRLayout.I32, MCDRLayout.PTR, MCDRLayout.PTR, MCDRLayout.I32)
    }
    @JvmField internal val MH_setscissor = linkRequiredDowncall("mcdr_dx12SetScissor") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_setviewport = linkRequiredDowncall("mcdr_dx12SetViewport") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_setvertexbufferrangev1 = linkRequiredDowncall("mcdr_dx12SetVertexBufferRangeV1") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.I64,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_setindexbuffer = linkRequiredDowncall("mcdr_dx12SetIndexBuffer") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_pushdescriptors = linkRequiredDowncall("mcdr_dx12PushDescriptors") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_drawindexed = linkRequiredDowncall("mcdr_dx12DrawIndexed") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_draw = linkRequiredDowncall("mcdr_dx12Draw") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_drawindexedindirect = linkRequiredDowncall("mcdr_dx12DrawIndexedIndirect") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.I32
        )
    }
    @JvmField internal val MH_drawindirect = linkRequiredDowncall("mcdr_dx12DrawIndirect") {
        fd(
            MCDRLayout.I32,
            MCDRLayout.PTR,
            MCDRLayout.PTR,
            MCDRLayout.I64,
            MCDRLayout.I32
        )
    }

    init {
        if (LOAD_FAILURE == null) {
            try {
                D3D12SetLogVerbose(LOG_VERBOSE)
                D3D12SetShutdownTraceAlways(true)
                verifyABI()
            } catch (t: Throwable) {
                LOAD_FAILURE = t
            }
        }
        if (LOAD_FAILURE == null) {
            IllusionLogger.infoMessage(
                "MCDR native library loaded (FFM): $LIB_NAME"
                        + ", ABI v${safeABIVersion()}"
            )
            IllusionLogger.infoMessage("struct layouts: ${MCDRLayout.describeSizes()}")
            IllusionLogger.infoMessage(
                "startup log level ${IllusionLogger.level()}"
                        + " (before the config loads; the effective level comes from [logging] logLevel in config/dxr_mc-client.toml"
                        + " and is printed again once it does; for development DX12_LOG_VERBOSE=1 forces DEBUG)"
            )
        }
    }
    private fun safeABIVersion(): Int {
        return try {
            MH_abiversion!!.invokeExact() as Int
        } catch (t: Throwable) {
            -1
        }
    }
    private fun requireLoaded() {
        if (LOAD_FAILURE != null) {
            throw IllegalStateException("MCDR native library is unavailable: ${LOAD_FAILURE}", LOAD_FAILURE)
        }
    }
    fun isAvailable(): Boolean {
        return LOAD_FAILURE == null
    }
    /** Why the library is unavailable, or null when it is fine. */
    fun unavailableReason(): String? {
        return LOAD_FAILURE?.toString()
    }
    private fun linkRequired(name: String, desc: FunctionDescriptor): MethodHandle? =
        linkRequiredDowncall(name) { desc }

    private fun skip(name: String, desc: FunctionDescriptor): MethodHandle {
        val addr = LIB!!.find(name).orElseThrow {
            IllegalStateException("MCDR export not found: ${name}")
        }
        return when (name) {
            "mcdr_dx12ReplayRenderPassV1" -> LINKER.downcallHandle(addr, desc, Linker.Option.critical(true))
            "mcdr_dx12GetFenceValue", "mcdr_dx12IsListOpen" ->
                LINKER.downcallHandle(addr, desc, Linker.Option.critical(false))
            else -> LINKER.downcallHandle(addr, desc)
        }
    }
    private inline fun linkRequiredDowncall(name: String, descriptor: () -> FunctionDescriptor): MethodHandle? {
        if (LOAD_FAILURE != null) return null
        return try {
            skip(name, descriptor())
        } catch (t: Throwable) {
            LOAD_FAILURE = t
            null
        }
    }
    /** Like [skip], but a missing export yields null instead of failing the whole bind (stale DLL = one feature degrades). */
    private fun skipOptional(name: String, desc: FunctionDescriptor): MethodHandle? {
        return try {
            val addr = LIB!!.find(name).orElse(null) ?: return null
            LINKER.downcallHandle(addr, desc)
        } catch (t: Throwable) {
            null
        }
    }
    private fun fd(ret: MemoryLayout, vararg args: MemoryLayout): FunctionDescriptor {
        return FunctionDescriptor.of(ret, *args)
    }
    private fun fdv(vararg args: MemoryLayout): FunctionDescriptor {
        return FunctionDescriptor.ofVoid(*args)
    }
    /** Cross-check every mirrored struct offset/size against the running DLL. */
    private fun verifyABI() {
        val version = MH_abiversion!!.invokeExact() as Int
        if (version != MCDR_ABI_VERSION) {
            throw IllegalStateException("MCDR ABI version mismatch: java=${MCDR_ABI_VERSION}, native=${version}")
        }
        Arena.ofConfined().use { arena ->
            val pFields = arena.allocate(MCDRLayout.PTR)
            val pCount = arena.allocate(MCDRLayout.I32)
            MH_abilayout!!.invokeExact(pFields, pCount)
            val count = pCount.get(MCDRLayout.I32, 0)
            val first = pFields.get(MCDRLayout.PTR, 0) as MemorySegment
            if (count <= 0 || first.address() == 0L) {
                throw IllegalStateException("mcdrABILayout() reported ${count} fields")
            }
            val fields = first.reinterpret(Math.multiplyExact(MCDRLayout.ABI_FIELD.byteSize(), count.toLong()))
            val nativeFields = mutableMapOf<String, LongArray>()
            val stride = MCDRLayout.ABI_FIELD.byteSize()
            for (i in 0 until count) {
                val f = fields.asSlice(i * stride, stride)
                val nameSeg = f.get(MCDRLayout.PTR, 0) as MemorySegment
                val name = nameSeg.reinterpret(Long.MAX_VALUE).getString(0)
                nativeFields[name] = longArrayOf(f.get(MCDRLayout.I64, 8), f.get(MCDRLayout.I64, 16))
            }
            MCDRLayout.verify(nativeFields)
        }
    }
    private fun unexpected(t: Throwable): RuntimeException {
        return IllegalStateException("MCDR native call failed: ${t}", t)
    }
    private fun ptr(handle: Long): MemorySegment {
        return MemorySegment.ofAddress(handle)
    }
    private fun addr(seg: MemorySegment?): Long {
        return if (seg == null) 0L else seg.address()
    }
    /**
     * `MCDR_ABI_VERSION` from `mcdr_abi.h`.
     * This constant, the Kotlin mirrors and the native `layoutTable()` must agree — [verifyABI]
     * aborts before device creation otherwise.
     */
    const val MCDR_ABI_VERSION: Int = 40
    /** `MCDR_FG_BACKEND_*`, value for value with `mcdr_abi.h`. */
    const val FG_BACKEND_NONE: Int = 0
    const val FG_BACKEND_DLSSG: Int = 1
    const val FG_BACKEND_FSRFG: Int = 2
    const val FG_BACKEND_XESSFG: Int = 3
    /** `MCDR_FG_CHAIN_*`; v1 only reaches the first two. */
    const val FG_CHAIN_APP_NATIVE: Int = 0
    const val FG_CHAIN_SL_PROXY: Int = 1
    const val FG_CHAIN_FSR_WRAP: Int = 2
    const val FG_CHAIN_XESS_WRAP: Int = 3
    /**
     * `MCDR_FG_LATENCY_*`: what this backend is *architecturally* paired with, not runtime
     * availability (read `available` / `note` for that).
     */
    const val FG_LATENCY_NONE: Int = 0
    const val FG_LATENCY_REFLEX: Int = 1
    const val FG_LATENCY_ANTILAG2: Int = 2
    const val FG_LATENCY_XELL: Int = 3
    /** `MCDR_SR_BACKEND_*`, value for value with `mcdr_abi.h`. */
    const val SR_BACKEND_NONE: Int = 0
    const val SR_BACKEND_DLSS: Int = 1
    const val SR_BACKEND_FSR: Int = 2
    const val SR_BACKEND_XESS: Int = 3
    /** `MCDR_SR_MASK_*`. */
    const val SR_MASK_REACTIVE: Int = 1
    const val SR_MASK_RESPONSIVE: Int = 2
    const val SR_MASK_TRANSPARENCY_AND_COMPOSITION: Int = 4
    /** A native `int32_t` bool as a Kotlin `Boolean`. */
    private fun ok(value: Int): Boolean {
        return value != 0
    }
    private val SCRATCH: ThreadLocal<FfmScratch> = ThreadLocal.withInitial { FfmScratch() }

    private inline fun <Result> withScratch(
        maximumBytes: Long,
        maximumAlignment: Long = 16L,
        crossinline action: (Arena?) -> Result,
    ): Result = SCRATCH.get().withScope(maximumBytes, maximumAlignment, action)

    @Suppress("NOTHING_TO_INLINE")
    private inline fun scratch(index: Int, bytes: Long, temporary: Arena?, alignment: Long = 16L): MemorySegment =
        SCRATCH.get().allocate(index, bytes, alignment, temporary)

    @Suppress("NOTHING_TO_INLINE")
    private inline fun checkedArrayBytes(count: Int, element: MemoryLayout): Long {
        require(count >= 0)
        return Math.multiplyExact(count.toLong(), element.byteSize())
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun Arena.allocateBindingPairs(bindings: List<Pair<Int, Int>>): MemorySegment {
        require(bindings.size <= MCDRPipelineDesc.MAX_BINDINGS)
        if (bindings.isEmpty()) return MemorySegment.NULL
        val pairBytes = 2
        val target = allocateFfmArray(Math.multiplyExact(bindings.size, pairBytes), MCDRLayout.I8)
        bindings.forEachIndexed { index, [type, register] ->
            require(type in 0..2 && register in 0..255)
            val base = index.toLong() * pairBytes
            target.set(MCDRLayout.I8, base, type.toByte())
            target.set(MCDRLayout.I8, base + 1L, register.toByte())
        }
        return target
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun scratchArray(index: Int, count: Int, element: MemoryLayout,
                                    temporary: Arena?, emptyPolicy: FfmEmptyAllocation = FfmEmptyAllocation.NULL): MemorySegment {
        val bytes = checkedArrayBytes(count, element)
        if (count == 0 && emptyPolicy == FfmEmptyAllocation.NULL) return MemorySegment.NULL
        return scratch(index, bytes.coerceAtLeast(1L), temporary, element.byteAlignment())
    }

    private inline fun <Result> withComputeConstants(constants: IntArray,
        crossinline dispatch: (MemorySegment, Int) -> Result): Result {
        val count = constants.size
        require(count in 0..8) { "Compute constants require 0..8 dwords, got $count" }
        return withScratch(checkedArrayBytes(count, MCDRLayout.I32), MCDRLayout.I32.byteAlignment()) { temporary ->
            val encoded = scratchArray(0, count, MCDRLayout.I32, temporary)
            if (count != 0) MemorySegment.copy(constants, 0, encoded, MCDRLayout.I32, 0L, count)
            dispatch(encoded, count)
        }
    }
    /** Last error this thread recorded; "" when none. */
    fun D3D12LastError(): String {
        requireLoaded()
        Arena.ofConfined().use { arena ->
            val need = MH_lasterror!!.invokeExact(MemorySegment.NULL, 0) as Int
            if (need <= 0) {
                return ""
            }
            val buf = arena.allocate(need.toLong())
            val written = MH_lasterror.invokeExact(buf, need) as Int
            return if (written > 0) buf.getString(0) else ""
        }
    }
    /** Route native log output through `DEBUG` (1) or `verbose` (0). */
    fun D3D12SetLogVerbose(enabled: Boolean) {
        if (LOAD_FAILURE != null) {
            return
        }
        try {
            MH_setlogverbose!!.invokeExact(if (enabled) 1 else 0)
        } catch (ignored: Throwable) {
        }
    }
    fun D3D12SetFrameCallCounters(enabled: Boolean) {
        val handle = MH_setframecallcounters ?: return
        try {
            handle.invokeExact(if (enabled) 1 else 0)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("Frame call counters: ${t.message}")
        }
    }

    /** 0=error 1=warning 2=info 3=debug; a DLL predating `mcdrSetLogLevel` falls back to [D3D12SetLogVerbose]. Must run before the device is created. */
    fun D3D12SetLogLevel(level: Int) {
        if (LOAD_FAILURE != null) {
            return
        }
        val clamped = level.coerceIn(0, 3)
        try {
            val handle = MH_setloglevel
            if (handle != null) {
                handle.invokeExact(clamped)
            } else {
                D3D12SetLogVerbose(clamped >= 2)
            }
        } catch (ignored: Throwable) {
        }
    }
    /** Push/clear one env var — only for native `getenv()` read points that already exist, never as a new switch. */
    fun D3D12SetEnvironment(name: String, value: String?) {
        if (LOAD_FAILURE != null) {
            return
        }
        val handle = MH_setenvironment ?: return
        try {
            Arena.ofConfined().use { arena ->
                val key = cstringUtf8(arena, name)
                val valSeg = if (value == null) MemorySegment.NULL else cstringUtf8(arena, value)
                handle.invokeExact(key, valSeg)
                Unit
            }
        } catch (ignored: Throwable) {
        }
    }
    /**
     * Whether shutdown-path progress markers bypass logLevel; config `[logging] shutdownTrace`.
     * A DLL without this export keeps the built-in always-on behaviour.
     */
    fun D3D12SetShutdownTraceAlways(always: Boolean) {
        if (LOAD_FAILURE != null) {
            return
        }
        val handle = MH_setshutdowntrace ?: return
        try {
            handle.invokeExact(if (always) 1 else 0)
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Mirror every native line into `path` (UTF-8, appended, relative = game dir); "" disables it.
     * Config `[logging] nativeLogFile` — launchers like Prism only persist log4j, not the child's stderr.
     * @return false when the loaded DLL has no such export.
     */
    fun D3D12SetLogFile(path: String): Boolean {
        if (LOAD_FAILURE != null) {
            return false
        }
        val handle = MH_setlogfile ?: return false
        return try {
            Arena.ofConfined().use { arena ->
                val status = handle.invokeExact(cstringUtf8(arena, path)) as Int
                status != 0
            }
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetLogFile failed: $t")
            false
        }
    }

    /** Load WinPixGpuCapturer.dll — **before the first D3D12 device**. 1/0/-1, [Int.MIN_VALUE] = no export; never throws. */
    fun D3D12SetPIXCapture(enabled: Boolean): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setpixcapture ?: return Int.MIN_VALUE
        return try {
            val status = handle.invokeExact(if (enabled) 1 else 0) as Int
            status
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetPixCapture failed: $t")
            Int.MIN_VALUE
        }
    }
    /** PIX DLL path or directory; call it before [D3D12SetPIXCapture]. "" restores auto-detection. 1/0/-1/[Int.MIN_VALUE]. */
    fun D3D12SetPIXDirectory(path: String): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setpixdirectory ?: return Int.MIN_VALUE
        return try {
            Arena.ofConfined().use { arena ->
                val status = handle.invokeExact(cstringUtf8(arena, path)) as Int
                status
            }
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetPixDirectory failed: $t")
            Int.MIN_VALUE
        }
    }
    /** Start a PIX timing capture written to `path` (.wpix) — only PIXBeginCapture puts a file where the caller asks. 1/0/negative HRESULT/[Int.MIN_VALUE]; waits on a native thread, never on the render thread. */
    fun D3D12StartPIXTimingCapture(path: String): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_startpixtiming ?: return Int.MIN_VALUE
        return try {
            Arena.ofConfined().use { arena ->
                val status = handle.invokeExact(cstringUtf8(arena, path)) as Int
                status
            }
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("mcdrStartPixTimingCapture failed: $t")
            Int.MIN_VALUE
        }
    }
    /** Stop the timing capture and return without waiting (PIX spools on its own thread). 1/0/negative HRESULT/[Int.MIN_VALUE]. */
    fun D3D12StopPIXTimingCapture(): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_stoppixtiming ?: return Int.MIN_VALUE
        return try {
            val status = handle.invokeExact() as Int
            status
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("mcdrStopPixTimingCapture failed: $t")
            Int.MIN_VALUE
        }
    }
    internal fun renderDebugPanel(text: String, pixels: Long, width: Int, height: Int): DebugPanelStatus {
        if (LOAD_FAILURE != null) return DebugPanelStatus.UNAVAILABLE
        val handle = MH_debugpanelrender ?: return DebugPanelStatus.UNAVAILABLE
        return try {
            val status = Arena.ofConfined().use { arena ->
                handle.invokeExact(cstringUtf8(arena, text), ptr(pixels), width, height) as Int
            }
            if (status == 1) DebugPanelStatus.READY else DebugPanelStatus.FAILED
        } catch (failure: Exception) {
            IllusionLogger.warnMessage("Diagnostics panel ABI failed ($failure)")
            DebugPanelStatus.FAILED
        }
    }

    /** Random-access shading rate: raw `D3D12_SHADING_RATE` (1X1=0x0 1X2=0x1 2X1=0x4 2X2=0x5 2X4=0x6 4X2=0x9 4X4=0xA), -1 = issue nothing. Re-issued on every list start. 1/0/-1/[Int.MIN_VALUE]. */
    fun D3D12SetShadingRate(rate: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setshadingrate ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(rate) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetShadingRate failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * Issue one `RSSetShadingRate` on ctx's open list right now — the per-draw ceiling, not the
     * stored one. -1 is **not** accepted here: the caller simply does not call it.
     *  1 = issued, 0 = device cannot honour the rate (or the list is not a GraphicsCommandList5),
     *  -1 = unknown rate, -2 = **no open command list**, [Int.MIN_VALUE] = no export. Never throws.
     */
    fun D3D12SetShadingRateNow(ctx: Long, rate: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setshadingratenow ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(ptr(ctx), rate) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetShadingRateNow failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * Both `D3D12_SHADING_RATE_COMBINER` values (PASSTHROUGH=0 OVERRIDE=1 MIN=2 MAX=3 SUM=4).
     * Stay {PASSTHROUGH, PASSTHROUGH} until SV_ShadingRate is actually written: under MIN a
     * per-primitive 1X1 would undo every 2X2.
     *  1 = stored, -1 = value outside 0..4, [Int.MIN_VALUE] = no export.
     */
    fun D3D12SetShadingRateCombiners(first: Int, second: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setshadingratecombiners ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(first, second) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetShadingRateCombiners failed: $t")
            Int.MIN_VALUE
        }
    }
    /** 0=OFF 1=SMAA 2=TAA 3=DLAA (same numbering as the video option); 4 is **not** legal any more. No restart. 1/0/-1/[Int.MIN_VALUE]. */
    fun D3D12SetAntiAliasing(mode: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setantialiasing ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(mode) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetAntiAliasing failed: $t")
            Int.MIN_VALUE
        }
    }
    /** DLSS switch, decoupled from the AA mode. 1/0/-1/[Int.MIN_VALUE] (an old DLL still gates on `aaMode == 4`). Never throws. */
    fun D3D12SetDlssEnabled(enabled: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setdlssenabled ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(enabled) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetDlssEnabled failed: $t")
            Int.MIN_VALUE
        }
    }
    /** 0=Performance 1=Balanced 2=Quality (native maps it to `NVSDK_NGX_PerfQuality_Value`). 1/0/-1/[Int.MIN_VALUE]. */
    fun D3D12SetDlssQuality(quality: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setdlssquality ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(quality) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetDlssQuality failed: $t")
            Int.MIN_VALUE
        }
    }
    /** NGX render preset: 0=Default, 10=J 11=K 12=L 13=M; a change rebuilds the feature. Stored value / -1 / [Int.MIN_VALUE]. */
    fun D3D12SetDlssRenderPreset(preset: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setdlssrenderpreset ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(preset) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetDlssRenderPreset failed: $t")
            Int.MIN_VALUE
        }
    }
    /** Copy the depth **before** it is cleared into the native-private D32 snapshot; later evaluations prefer it. 1/0/-1/[Int.MIN_VALUE] (= fall back to the caller's depth). */
    fun D3D12SnapshotDlssDepth(ctx: Long, depth: Long): Int =
        dlssCall(MH_snapshotdlssdepth, "dx12SnapshotDlssDepth failed: ", ctx, ptr(depth))
    /** Hand a JVM-created texture to native as the DLSS output; the value must be the **`Dx12Object*` handle** ([D3D12GpuTexture.handle], never a reinterpret_cast'd resource), 0 = revoke. 1/0/-1/[Int.MIN_VALUE]. */
    /** PCL frame begin: opens this frame's SL token (eSimulationStart). */
    fun D3D12ReflexFrameBegin() {
        if (LOAD_FAILURE != null) return
        val handle = MH_reflexframebegin ?: return
        try {
            handle.invokeExact()
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12ReflexFrameBegin failed: ${t}")
        }
    }
    /** 0=off 1=on 2=on+boost. */
    /** DLSS-G: mode 0=off 1=on 2=dynamic; frames 1..5. */
    fun D3D12SetDlssgMode(mode: Int, frames: Int) {
        if (LOAD_FAILURE != null) return
        val handle = MH_setdlssgmode
        if (handle == null) {
            io.github.dxegp.diagnostics.IllusionLogger.warnMessage("DLSS-G: mcdr_dx12SetDlssgMode is not bound (native build too old?)")
            return
        }
        try {
            handle.invokeExact(mode, frames)
        } catch (t: Throwable) {
            io.github.dxegp.diagnostics.IllusionLogger.warnMessage("DLSS-G: mcdr_dx12SetDlssgMode threw ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Frames the last Present really submitted; 1 when the export is missing (= no frame generation). */
    fun D3D12DlssgPresentedFrames(): Int {
        val handle = MH_getdlssgpresented ?: return 1
        return try {
            (handle.invokeExact() as Int).coerceAtLeast(1)
        } catch (e: Throwable) {
            1
        }
    }

    fun D3D12SetReflexMode(mode: Int) {
        if (LOAD_FAILURE != null) return
        val handle = MH_setreflexmode ?: return
        try {
            handle.invokeExact(mode)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetReflexMode(${mode}) failed: $t")
        }
    }
    /** 1 = Reflex available; 0 = no export. */
    /** 1 = Streamline reports DLSS loaded; 0 also covers "SL up but the NGX runtime is too old" — grey the UI out. */
    fun D3D12DlssAvailable(): Int {
        if (LOAD_FAILURE != null) return 0
        val handle = MH_dlssavailable ?: return 1
        return try {
            handle.invokeExact() as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12DlssAvailable failed: $t")
            1
        }
    }
    fun D3D12ReflexAvailable(): Int {
        if (LOAD_FAILURE != null) return 0
        val handle = MH_reflexavailable ?: return 0
        return try {
            handle.invokeExact() as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12ReflexAvailable failed: ${t}")
            0
        }
    }
    /** Reflex frame limiter in microseconds per frame (0 = off). */
    fun D3D12SetReflexFrameLimit(micros: Int) {
        if (LOAD_FAILURE != null) return
        val handle = MH_setreflexframelimit ?: return
        try {
            handle.invokeExact(micros)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetReflexFrameLimit(${micros}) failed: ${t}")
        }
    }
    /** 0=auto 1=force on 2=force off; takes effect only when the swapchain is (re)built. */
    /** 0=off 1=ao 2=ao_shadows 3=full; state only — push it before the device is created. */
    fun D3D12SetRaytracingMode(mode: Int) {
        if (!isAvailable()) return
        @Suppress("TooGenericExceptionCaught")
        try {
            val handle = MH_setraytracingmode ?: return
            handle.invokeExact(mode)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetRaytracingMode($mode) failed: ${t}")
        }
    }
    fun D3D12SetHdrMode(mode: Int) {
        if (LOAD_FAILURE != null) return
        val handle = MH_sethdrmode ?: return
        try {
            handle.invokeExact(mode)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetHdrMode($mode) failed: ${t}")
        }
    }

    /** allowTearing / presentChildWindow; applies at the next swapchain build. */
    fun D3D12SetSwapchainOptions(allowTearing: Boolean, presentChild: Boolean) {
        if (LOAD_FAILURE != null) return
        val handle = MH_setswapchainoptions ?: return
        try {
            handle.invokeExact(if (allowTearing) 1 else 0, if (presentChild) 1 else 0)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage(
                "dx12SetSwapchainOptions($allowTearing, $presentChild) failed: ${t}",
            )
        }
    }
    /** HDR mode the swapchain was actually built with, -1 before any build. */
    fun D3D12HdrAppliedMode(): Int {
        if (LOAD_FAILURE != null) return -1
        val handle = MH_gethdrappliedmode ?: return -1
        return try {
            handle.invokeExact() as Int
        } catch (t: Throwable) {
            -1
        }
    }
    /** 1 = mesh shaders supported, 0 = not, -1 = no export; [reasonOut] gets one line of why. */
    fun D3D12QueryMeshSupport(reasonOut: MemorySegment, capacity: Int): Int {
        if (LOAD_FAILURE != null) return -1
        val handle = MH_meshsupport ?: return -1
        return try {
            (handle.invokeExact(reasonOut, capacity) as Int)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12QueryMeshSupport failed: ${t}")
            -1
        }
    }
    /** PCL marker (1=eSimulationEnd 2=eRenderSubmitStart). */
    fun D3D12ReflexMarker(marker: Int) {
        if (LOAD_FAILURE != null) return
        val handle = MH_reflexmarker ?: return
        try {
            handle.invokeExact(marker)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12ReflexMarker(${marker}) failed: ${t}")
        }
    }
    fun D3D12SetDlssOutput(textureHandle: Long): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_setdlssoutput ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(ptr(textureHandle)) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SetDlssOutput failed: $t")
            Int.MIN_VALUE
        }
    }
    private fun dlssCall(handle: MethodHandle?, what: String, ctx: Long, input: MemorySegment): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val h = handle ?: return Int.MIN_VALUE
        return try {
            h.invokeExact(ptr(ctx), input) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("$what$t")
            Int.MIN_VALUE
        }
    }
    /** Write DLSS/NGX availability into [note] (UTF-8, at most [cap] bytes, may be NULL); 1/0/-1. */
    fun D3D12QueryDlss(note: MemorySegment, cap: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_querydlss ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(note, cap) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12QueryDlss failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * One `mcdr_sr_caps` row, field for field. [note] is native's fixed `char[28]` reason, not a
     * machine verdict — read [available] for that.
     */
    data class SrCaps(
        val backend: Int,
        val available: Boolean,
        val coupledDenoise: Boolean,
        val needsExposure: Boolean,
        val takesMasks: Int,
        val externalHeap: Boolean,
        val jitterPhaseCount: Int,
        val minRenderWidth: Int,
        val minRenderHeight: Int,
        val maxRenderWidth: Int,
        val maxRenderHeight: Int,
        val nativeAA: Boolean,
        val note: String
    ) {
        val takesReactiveMask: Boolean get() = (takesMasks and SR_MASK_REACTIVE) != 0

        val takesResponsiveMask: Boolean get() = (takesMasks and SR_MASK_RESPONSIVE) != 0

        val takesTransparencyAndCompositionMask: Boolean
            get() = (takesMasks and SR_MASK_TRANSPARENCY_AND_COMPOSITION) != 0
    }

    /** Record the wanted backend (`mcdr_dx12SrPick`): pure bookkeeping, nothing is built or destroyed. 1/0/-1/[Int.MIN_VALUE]. */
    fun D3D12SrPick(backend: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_srpick ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(backend) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SrPick failed: $t")
            Int.MIN_VALUE
        }
    }

    /** Query one backend's caps; null = unusable (no export / bad argument / call failed — all treated alike). */
    fun querySrCaps(backend: Int): SrCaps? {
        if (LOAD_FAILURE != null) {
            return null
        }
        val handle = MH_srquerycaps ?: return null
        return try {
            Arena.ofConfined().use { arena ->
                val seg = arena.allocate(MCDRLayout.SR_CAPS)
                val rc = handle.invokeExact(backend, seg) as Int
                if (rc != 1) {
                    return null
                }
                SrCaps(
                    backend = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_BACKEND),
                    available = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_AVAILABLE) != 0,
                    coupledDenoise = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_COUPLED_DENOISE) != 0,
                    needsExposure = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_NEEDS_EXPOSURE) != 0,
                    takesMasks = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_TAKES_MASKS),
                    externalHeap = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_EXTERNAL_HEAP) != 0,
                    jitterPhaseCount = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_JITTER_PHASE_COUNT),
                    minRenderWidth = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_MIN_RENDER_WIDTH),
                    minRenderHeight = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_MIN_RENDER_HEIGHT),
                    maxRenderWidth = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_MAX_RENDER_WIDTH),
                    maxRenderHeight = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_MAX_RENDER_HEIGHT),
                    nativeAA = seg.get(MCDRLayout.I32, MCDRLayout.SR_CAPS_NATIVE_AA) != 0,
                    note = seg.getString(MCDRLayout.SR_CAPS_NOTE, Charsets.UTF_8)
                )
            }
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SrQueryCaps failed: $t")
            null
        }
    }

    /** One line of SR status into [note]. 1/0/-1/[Int.MIN_VALUE]. */
    fun D3D12SrQuery(note: MemorySegment, cap: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_srquery ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(note, cap) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SrQuery failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * Create or wake the backend (`mcdr_dx12SrCreate`); **the command list must be open**.
     * @param maxRenderWidth upper bound for rebuild decisions, not this frame's size.
     * 1/0/-1/[Int.MIN_VALUE].
     */
    fun D3D12SrCreate(
        ctx: Long,
        backend: Int,
        maxRenderWidth: Int,
        maxRenderHeight: Int,
        displayWidth: Int,
        displayHeight: Int
    ): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_srcreate ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(ptr(ctx), backend, maxRenderWidth, maxRenderHeight, displayWidth, displayHeight) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SrCreate failed: $t")
            Int.MIN_VALUE
        }
    }

    /** Size change; 1 = accepted, 0 = backend not ready (ignore), -1, [Int.MIN_VALUE]. */
    fun D3D12SrResize(ctx: Long, renderWidth: Int, renderHeight: Int, displayWidth: Int, displayHeight: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_srresize ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(ptr(ctx), renderWidth, renderHeight, displayWidth, displayHeight) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SrResize failed: $t")
            Int.MIN_VALUE
        }
    }

    enum class SrPreparationFailure { INVALID_ARGUMENT, PROVIDER_REJECTED, COMPLETION_UNKNOWN, CONTRACT_VIOLATION }

    sealed interface SrPreparation {
        val retainedToken: Long
        data class Ready(override val retainedToken: Long) : SrPreparation
        data class NotReady(override val retainedToken: Long) : SrPreparation
        data class Rejected(val reason: SrPreparationFailure, override val retainedToken: Long,
            val detail: String) : SrPreparation
    }

    fun D3D12SrPrepare(ctx: Long, description: MemorySegment, dlssQuality: Int, dlssPreset: Int): SrPreparation {
        check(LOAD_FAILURE == null) { "Native library is unavailable" }
        val function = checkNotNull(MH_srprepare) { "Native SR preparation entry point is unavailable" }
        return Arena.ofConfined().use { arena ->
            val token = arena.allocate(MCDRLayout.I64)
            val status = try {
                function.invokeExact(ptr(ctx), description, dlssQuality, dlssPreset, token) as Int
            } catch (failure: Throwable) {
                return@use SrPreparation.Rejected(SrPreparationFailure.COMPLETION_UNKNOWN,
                    token.get(MCDRLayout.I64, 0L), "Native SR preparation call failed: $failure")
            }
            val retainedToken = token.get(MCDRLayout.I64, 0L)
            when {
                status == 1 && retainedToken != 0L -> SrPreparation.Ready(retainedToken)
                status == 0 -> SrPreparation.NotReady(retainedToken)
                else -> SrPreparation.Rejected(when (status) {
                    -1 -> SrPreparationFailure.INVALID_ARGUMENT
                    -2 -> SrPreparationFailure.PROVIDER_REJECTED
                    -3 -> SrPreparationFailure.COMPLETION_UNKNOWN
                    else -> SrPreparationFailure.CONTRACT_VIOLATION
                }, retainedToken, D3D12LastError().ifEmpty { "SR preparation returned status $status" })
            }
        }
    }

    fun D3D12SrCommit(token: Long): Int {
        val function = checkNotNull(MH_srcommit) { "Native SR commit entry point is unavailable" }
        return function.invokeExact(token) as Int
    }

    fun D3D12SrAbort(token: Long): Int {
        val function = checkNotNull(MH_srabort) { "Native SR abort entry point is unavailable" }
        return function.invokeExact(token) as Int
    }

    enum class FgPreparationFailure {
        INVALID_ARGUMENT, RESTART_REQUIRED, PROVIDER_REJECTED, COMPLETION_UNKNOWN, CONTRACT_VIOLATION
    }

    sealed interface FgPreparation {
        val retainedToken: Long
        data class Ready(override val retainedToken: Long) : FgPreparation
        data class NotReady(override val retainedToken: Long) : FgPreparation
        data class Rejected(val reason: FgPreparationFailure, override val retainedToken: Long,
            val detail: String) : FgPreparation
    }

    fun D3D12FgPrepare(description: MemorySegment): FgPreparation {
        val function = checkNotNull(MH_fgprepare) { "Native FG preparation entry point is unavailable" }
        return Arena.ofConfined().use { arena ->
            val token = arena.allocate(MCDRLayout.I64)
            val status = try {
                function.invokeExact(description, token) as Int
            } catch (failure: Throwable) {
                return@use FgPreparation.Rejected(FgPreparationFailure.COMPLETION_UNKNOWN,
                    token.get(MCDRLayout.I64, 0L), "Native FG preparation call failed: $failure")
            }
            val retainedToken = token.get(MCDRLayout.I64, 0L)
            when {
                status == 1 && retainedToken != 0L -> FgPreparation.Ready(retainedToken)
                status == 0 -> FgPreparation.NotReady(retainedToken)
                else -> FgPreparation.Rejected(when (status) {
                    -1 -> FgPreparationFailure.INVALID_ARGUMENT
                    -2 -> FgPreparationFailure.RESTART_REQUIRED
                    -3 -> FgPreparationFailure.PROVIDER_REJECTED
                    else -> FgPreparationFailure.CONTRACT_VIOLATION
                }, retainedToken, D3D12LastError().ifEmpty { "FG preparation returned status $status" })
            }
        }
    }

    fun D3D12FgAbort(token: Long): Int {
        val function = checkNotNull(MH_fgabort) { "Native FG abort entry point is unavailable" }
        return function.invokeExact(token) as Int
    }

    fun D3D12CommitPreparedConfiguration(srToken: Long, fgToken: Long, antiAliasing: Int): Int {
        val function = checkNotNull(MH_commitpreparedconfiguration) { "Native configuration commit entry point is unavailable" }
        return function.invokeExact(srToken, fgToken, antiAliasing) as Int
    }

    /**
     * Backend's preferred sub-pixel jitter. **Returning 0 is normal** (= no phase table of its own;
     * [outX]/[outY] are untouched). 1/0/-1/[Int.MIN_VALUE].
     */
    fun D3D12SrJitter(frameIndex: Int, outX: MemorySegment, outY: MemorySegment): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_srjitter ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(frameIndex, outX, outY) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SrJitter failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * Ask the backend for its jitter phase length — the only source; never hard-code 8 or 16.
     * 0 = n/a, -1 = bad argument, [Int.MIN_VALUE] = no export.
     */
    fun D3D12SrJitterPhaseCount(backend: Int, renderWidth: Int, displayWidth: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_srjitterphase ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(backend, renderWidth, displayWidth) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SrJitterPhaseCount failed: $t")
            Int.MIN_VALUE
        }
    }

    /** Release the backend; **only with no open command list** (frame start); idempotent. */
    fun D3D12SrDestroy() {
        if (LOAD_FAILURE != null) {
            return
        }
        val handle = MH_srdestroy ?: return
        try {
            handle.invokeExact()
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12SrDestroy failed: $t")
        }
    }

    /**
     * Record the wanted frame-generation backend (pure bookkeeping; SR and FG may be different
     * vendors). backend 0=none 1=DLSS-G 2=FSR-FG 3=XeSS-FG; 1/0/[Int.MIN_VALUE].
     */
    fun D3D12FgPick(backend: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_fgpick ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(backend) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgPick failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * Fill [out] (`FG_CAPS`, 80 bytes, confined arena). **The only verdict bit is `available`** —
     * the rest explain why. 1/-1/[Int.MIN_VALUE].
     */
    fun D3D12FgQueryCaps(backend: Int, out: MemorySegment): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_fgquerycaps ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(backend, out) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgQueryCaps failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * Store the desired options (`FG_DISPATCH`); applied before the next Present, so any thread may
     * call it. mode 0=off 1=fixed(numFrames) 2=dynamic. 1/0/-1/[Int.MIN_VALUE].
     */
    fun D3D12FgSetMode(desc: MemorySegment): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_fgsetmode ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(desc) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgSetMode failed: $t")
            Int.MIN_VALUE
        }
    }

    /** Frames the last Present really submitted (1 = no interpolation); [Int.MIN_VALUE] = no export. */
    fun D3D12FgPresented(): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_fgpresented ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact() as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgPresented failed: $t")
            Int.MIN_VALUE
        }
    }

    /** One line of FG status into [note]. 1/0/-1/[Int.MIN_VALUE]. */
    fun D3D12FgStatus(note: MemorySegment, cap: Int): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_fgstatus ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(note, cap) as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgStatus failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * Hand the GUI composite target to the FG backend as its UI texture (`Dx12Object*` handle,
     * 0 = revoke); call it once per target rebuild. 1/[Int.MIN_VALUE].
     */
    fun D3D12FgSetUiTexture(objectHandle: Long): Int {
        if (LOAD_FAILURE != null) return Int.MIN_VALUE
        val handle = MH_fgsetuitexture ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(MemorySegment.NULL.takeIf { objectHandle == 0L } ?: MemorySegment.ofAddress(objectHandle))
            1
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgSetUiTexture failed: $t")
            Int.MIN_VALUE
        }
    }
    /**
     * hudless present: the backbuffer carries the world only and the backend composites the UI onto
     * every presented frame. Requires [D3D12FgUiCompositionReady] — else the UI disappears; switch it
     * only on the once-per-frame latch. 1/[Int.MIN_VALUE].
     */
    fun D3D12FgSetUiComposition(enabled: Boolean): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_fgsetuicomposition ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(if (enabled) 1 else 0)
            1
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgSetUiComposition failed: $t")
            Int.MIN_VALUE
        }
    }

    /** 1 = the backend will composite the UI this Present, 0 = present world+GUI yourself, [Int.MIN_VALUE] = no export. */
    fun D3D12FgUiCompositionReady(): Int {
        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_fguicompositionready ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact() as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgUiCompositionReady failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * Packed FG state (`mcdr_dx12FgState`): [0..7] desiredMode, [8..15] chainMode, [16..23] active,
     * [24..31] rebuilds. Read this instead of `options.txt` — a native rollback clears desiredMode
     * while the option still says "on". [Int.MIN_VALUE] = no export.
     */
    fun D3D12FgState(): Int {        if (LOAD_FAILURE != null) {
            return Int.MIN_VALUE
        }
        val handle = MH_fgstate ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact() as Int
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgState failed: $t")
            Int.MIN_VALUE
        }
    }

    /**
     * One `mcdr_fg_caps` row. [note] is native's short English reason (<= 27 bytes), shown as-is and
     * deliberately untranslated so it still matches the log.
     */
    data class FgCaps(
        val backend: Int,
        val available: Boolean,
        val runtimeLoaded: Boolean,
        val deviceSupported: Boolean,
        val chainCompatible: Boolean,
        val needsReflex: Boolean,
        val needsUiResource: Boolean,
        val needsHudless: Boolean,
        val transitionsInputs: Boolean,
        val maxGeneratedFrames: Int,
        val chainOwner: Int,
        /** `MCDR_FG_LATENCY_*`: architectural pairing, **not** runtime availability. */
        val latencyProvider: Int,
        val note: String
    )

    /**
     * Query one backend's caps; null = unavailable (no export / bad argument / call failed).
     * Unlike SR this never probes LoadLibrary, so it is safe on the per-frame path.
     */
    fun queryFgCaps(backend: Int): FgCaps? {
        if (LOAD_FAILURE != null) {
            return null
        }
        val handle = MH_fgquerycaps ?: return null
        return try {
            Arena.ofConfined().use { arena ->
                val seg = arena.allocate(MCDRLayout.FG_CAPS)
                val rc = handle.invokeExact(backend, seg) as Int
                if (rc != 1) {
                    return null
                }
                FgCaps(
                    backend = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_BACKEND),
                    available = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_AVAILABLE) != 0,
                    runtimeLoaded = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_RUNTIME_LOADED) != 0,
                    deviceSupported = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_DEVICE_SUPPORTED) != 0,
                    chainCompatible = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_CHAIN_COMPATIBLE) != 0,
                    needsReflex = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_NEEDS_REFLEX) != 0,
                    needsUiResource = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_NEEDS_UI_RESOURCE) != 0,
                    needsHudless = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_NEEDS_HUDLESS) != 0,
                    transitionsInputs = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_TRANSITIONS_INPUTS) != 0,
                    maxGeneratedFrames = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_MAX_GENERATED_FRAMES),
                    chainOwner = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_CHAIN_OWNER),
                    latencyProvider = seg.get(MCDRLayout.I32, MCDRLayout.FG_CAPS_LATENCY_PROVIDER),
                    note = seg.getString(MCDRLayout.FG_CAPS_NOTE, Charsets.UTF_8)
                )
            }
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("dx12FgQueryCaps failed: $t")
            null
        }
    }

    /** Throw with the native error text when `value` is false. */
    private fun check(value: Boolean, what: String) {
        if (!value) {
            val detail = D3D12LastError()
            throw IllegalStateException("${what} failed"
                + (if (detail.isEmpty()) "" else ": $detail"))
        }
    }
    /** Create the device and return its adapter/feature summary, or "ERROR: ...". */
    fun ID3D12CreateDevice(): String {
        requireLoaded()
        Arena.ofConfined().use { arena ->
            val need = MH_createdevice!!.invokeExact(MemorySegment.NULL, 0) as Int
            if (need <= 0) {
                return "ERROR: native library reported no device summary"
            }
            val buf = arena.allocate(need.toLong())
            val written = MH_createdevice.invokeExact(buf, need) as Int
            if (written <= 0) {
                return "ERROR: native library reported no device summary"
            }
            return buf.getString(0)
        }
    }
    /** Returns a native handle (`Dx12Object*`); 0 on failure. */
    fun ID3D12CreateTexture(usage: Int, format: Int, width: Int,
                            height: Int, depthOrLayers: Int, mipLevels: Int): Long {
        requireLoaded()
        try {
            return addr(MH_createtexture!!.invokeExact(
                usage, format, width, height, depthOrLayers, mipLevels) as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Returns a native handle (`Dx12Object*`); 0 on failure. */
    fun D3D12CreateCpuInitializedVertexPage(size: Long): Long {
        requireLoaded()
        return try {
            addr(MH_createCpuInitializedVertexPage!!.invokeExact(size) as MemorySegment)
        } catch (failure: Throwable) {
            throw unexpected(failure)
        }
    }

    fun ID3D12CreateBuffer(usage: Int, size: Long): Long {
        requireLoaded()
        try {
            return addr(MH_createbuffer!!.invokeExact(usage, size) as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Returns a native handle (`Dx12Object*`); 0 on failure. */
    fun ID3D12CreateSampler(addressU: Int, addressV: Int, minFilter: Int,
                            magFilter: Int, maxAnisotropy: Int, maxLod: Float): Long {
        requireLoaded()
        try {
            return addr(MH_createsampler!!.invokeExact(
                addressU, addressV, minFilter, magFilter, maxAnisotropy, maxLod) as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Sampler with mip LOD bias; 0 = no such export — fall back to [ID3D12CreateSampler], never fail startup. */
    fun ID3D12CreateSamplerWithMipBias(addressU: Int, addressV: Int, minFilter: Int,
                                       magFilter: Int, maxAnisotropy: Int, maxLod: Float,
                                       mipLodBias: Float): Long {
        requireLoaded()
        val handle = MH_createsamplerbias ?: return 0L
        try {
            return addr(handle.invokeExact(
                addressU, addressV, minFilter, magFilter, maxAnisotropy, maxLod, mipLodBias) as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }

    /** Returns a native handle (`Dx12Object*`); 0 on failure. */
    fun ID3D12CreateTextureView(textureHandle: Long, baseMipLevel: Int, mipLevels: Int): Long {
        requireLoaded()
        try {
            return addr(MH_createtextureview!!.invokeExact(
                ptr(textureHandle), baseMipLevel, mipLevels) as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun ID3D12DestroyResource(handle: Long) {
        requireLoaded()
        try {
            MH_destroyresource!!.invokeExact(ptr(handle))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Mapped view is explicitly LITTLE_ENDIAN; null on failure (see [D3D12LastError]). */
    fun D3D12MapBuffer(bufferHandle: Long, offset: Long, length: Long,
                       read: Boolean, write: Boolean): ByteBuffer? {
        requireLoaded()
        Arena.ofConfined().use { arena ->
            val pLen = arena.allocate(MCDRLayout.I64)
            val base = MH_mapbuffer!!.invokeExact(
                ptr(bufferHandle), offset, length, if (read) 1 else 0, if (write) 1 else 0, pLen) as MemorySegment
            if (base.address() == 0L) {
                return null
            }
            val actual = pLen.get(MCDRLayout.I64, 0)
            return base.reinterpret(actual).asByteBuffer().order(ByteOrder.nativeOrder())
        }
    }
    fun D3D12UnmapBuffer(bufferHandle: Long) {
        requireLoaded()
        try {
            MH_unmapbuffer!!.invokeExact(ptr(bufferHandle))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** JSON array of every D3D12-capable adapter. */
    fun ID3D12EnumerateAdapters(): String {
        requireLoaded()
        Arena.ofConfined().use { arena ->
            val need = MH_enumerateadapters!!.invokeExact(MemorySegment.NULL, 0) as Int
            if (need <= 0) {
                return "[]"
            }
            val buf = arena.allocate(need.toLong())
            val written = MH_enumerateadapters.invokeExact(buf, need) as Int
            return if (written > 0) buf.getString(0) else "[]"
        }
    }
    /** JSON object for the live device's adapter; "" when there is no device. */
    fun ID3D12GetAdapterInfo(): String {
        requireLoaded()
        Arena.ofConfined().use { arena ->
            val need = MH_getadapterinfo!!.invokeExact(MemorySegment.NULL, 0) as Int
            if (need <= 0) {
                return ""
            }
            val buf = arena.allocate(need.toLong())
            val written = MH_getadapterinfo.invokeExact(buf, need) as Int
            return if (written > 0) buf.getString(0) else ""
        }
    }
    /** Global queue COM pointer; 0 when no device. */
    fun ID3D12GetQueueHandle(): Long {
        requireLoaded()
        try {
            return MH_getqueuehandle!!.invokeExact() as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Global device COM pointer; 0 when no device. */
    fun ID3D12GetDeviceHandle(): Long {
        requireLoaded()
        try {
            return MH_getdevicehandle!!.invokeExact() as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Hidden Win32 window for a standalone loop; 0 on failure. */
    fun D3D12CreateHiddenWindow(width: Int, height: Int): Long {
        requireLoaded()
        try {
            return MH_createhiddenwindow!!.invokeExact(width, height) as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12DestroyHiddenWindow(hwnd: Long) {
        requireLoaded()
        try {
            MH_destroyhiddenwindow!!.invokeExact(hwnd)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** GPU timestamp ticks per second; 0 if unknown. */
    fun D3D12GetTimestampFrequency(): Long {
        requireLoaded()
        try {
            return MH_gettimestampfrequency!!.invokeExact() as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Returns a `CommandContext*` handle. */
    fun D3D12CreateCommandEncoder(): Long {
        requireLoaded()
        try {
            return addr(MH_createcommandencoder!!.invokeExact() as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12DestroyCommandEncoder(ctx: Long) {
        requireLoaded()
        try {
            MH_destroycommandencoder!!.invokeExact(ptr(ctx))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    internal fun D3D12DestroyCommandEncoderCheckedV1(ctx: Long): CommandDestructionOutcome {
        requireLoaded()
        return when (val result = MH_destroycommandencodercheckedv1!!.invokeExact(ptr(ctx)) as Int) {
            1 -> CommandDestructionOutcome.DESTROYED
            2 -> CommandDestructionOutcome.OWNERSHIP_PENDING
            3 -> CommandDestructionOutcome.SUBMISSION_UNKNOWN
            else -> error("Invalid command destruction outcome: $result")
        }
    }

    internal fun D3D12CommandRecordingStatusV1(ctx: Long): CommandSubmissionOutcome {
        requireLoaded()
        return CommandSubmissionOutcome.decode(MH_commandrecordingstatusv1!!.invokeExact(ptr(ctx)) as Int, 0L)
    }

    internal fun D3D12SubmitV1(ctx: Long): CommandSubmissionOutcome {
        requireLoaded()
        return withScratch(MCDRLayout.I64.byteSize(), MCDRLayout.I64.byteAlignment()) { temporary ->
            val fence = scratch(0, MCDRLayout.I64.byteSize(), temporary, MCDRLayout.I64.byteAlignment())
            val status = MH_submitv1!!.invokeExact(ptr(ctx), fence) as Int
            CommandSubmissionOutcome.decode(status, fence.get(MCDRLayout.I64, 0L))
        }
    }

    internal fun D3D12SettleCommandSubmissionV1(ctx: Long, timeoutMs: Long): CommandSubmissionOutcome {
        requireLoaded()
        require(timeoutMs >= 0L)
        return withScratch(MCDRLayout.I64.byteSize(), MCDRLayout.I64.byteAlignment()) { temporary ->
            val fence = scratch(0, MCDRLayout.I64.byteSize(), temporary, MCDRLayout.I64.byteAlignment())
            val status = MH_settlecommandsubmissionv1!!.invokeExact(ptr(ctx), timeoutMs, fence) as Int
            CommandSubmissionOutcome.decode(status, fence.get(MCDRLayout.I64, 0L))
        }
    }
    /** Reset the allocator and open the list. */
    fun D3D12BeginCommandList(ctx: Long) {
        requireLoaded()
        try {
            MH_begincommandlist!!.invokeExact(ptr(ctx))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Wait on the queue fence before resetting the allocator; 0 = no wait. */
    fun D3D12BeginCommandListWithWait(ctx: Long, waitForValue: Long) {
        requireLoaded()
        try {
            MH_begincommandlistwithwait!!.invokeExact(ptr(ctx), waitForValue)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12EndCommandList(ctx: Long) {
        requireLoaded()
        try {
            MH_endcommandlist!!.invokeExact(ptr(ctx))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** ExecuteCommandLists + Signal(fence, ++value); non-blocking, returns this submit's fence value. */
    fun D3D12Submit(ctx: Long): Long {
        requireLoaded()
        try {
            return MH_submit!!.invokeExact(ptr(ctx)) as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Waits on **this context's** fence only — a one-shot encoder cannot advance a frame encoder's value. false = timeout, not an error. */
    fun D3D12WaitForFence(ctx: Long, value: Long, timeoutNs: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_waitforfence!!.invokeExact(ptr(ctx), value, timeoutNs) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Current value of this context's fence; a new fence targets this value + 1. */
    fun D3D12GetFenceValue(ctx: Long): Long = D3D12GetFenceValue(CommandContextHandle(ctx))

    internal fun D3D12GetFenceValue(ctx: CommandContextHandle): Long {
        requireLoaded()
        try {
            return MH_getfencevalue!!.invokeExact(ctx.pointer) as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    internal fun D3D12SetGpuTimingEnabled(enabled: Boolean) {
        requireLoaded()
        setGpuTiming!!.invokeExact(if (enabled) 1 else 0)
    }

    internal fun D3D12MarkGpuTiming(context: Long, stage: Int) {
        requireLoaded()
        markGpuTiming!!.invokeExact(ptr(context), stage)
    }

    internal fun D3D12ReadGpuTimingNs(stage: Int): Long {
        requireLoaded()
        return readGpuTiming!!.invokeExact(stage) as Long
    }

    /** Read the GPU timestamp now (blocking). */
    fun D3D12GetTimestampNow(ctx: Long): Long {
        requireLoaded()
        try {
            return MH_gettimestampnow!!.invokeExact(ptr(ctx)) as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12IsListOpen(ctx: Long): Boolean = D3D12IsListOpen(CommandContextHandle(ctx))

    internal fun D3D12IsListOpen(ctx: CommandContextHandle): Boolean {
        requireLoaded()
        try {
            return ok(MH_islistopen!!.invokeExact(ctx.pointer) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** CopyBufferRegion into the open list. */
    fun D3D12CopyBuffer(ctx: Long, src: Long, srcOffset: Long,
                        dst: Long, dstOffset: Long, size: Long) {
        requireLoaded()
        try {
            MH_copybuffer!!.invokeExact(ptr(ctx), ptr(src), srcOffset, ptr(dst), dstOffset, size)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12CopyBufferChecked(ctx: Long, src: Long, srcOffset: Long,
                             dst: Long, dstOffset: Long, size: Long): Boolean {
        requireLoaded()
        return try {
            (MH_copybufferchecked!!.invokeExact(ptr(ctx), ptr(src), srcOffset,
                ptr(dst), dstOffset, size) as Int) != 0
        } catch (failure: Throwable) {
            throw unexpected(failure)
        }
    }

    /** Record the complete validated batch in order. Callers retain each buffer and the encoder. */
    fun D3D12CopyBufferBatchChecked(ctx: Long, records: MemorySegment, count: Int): Boolean {
        require(count >= 0)
        val layout = MCDRLayout.BUFFER_COPY_REGION
        require(count == 0 || records.isNative && records.address() != 0L &&
            records.byteSize() >= count * layout.byteSize() && records.address() % layout.byteAlignment() == 0L)
        requireLoaded()
        return try {
            val regions = if (count == 0) MemorySegment.NULL else records
            (MH_copybufferbatchchecked!!.invokeExact(ptr(ctx), regions, count) as Int) != 0
        } catch (failure: Throwable) {
            throw unexpected(failure)
        }
    }

    /** Staging -> texture sub-region, tightly packed width*height texels. */
    fun D3D12WriteToTexture(ctx: Long, stagingBuf: Long, stagingOffset: Long,
                            width: Int, height: Int, dstTex: Long, mip: Int, layer: Int, dstX: Int, dstY: Int) {
        requireLoaded()
        try {
            val result = MH_writetotexture!!.invokeExact(ptr(ctx), ptr(stagingBuf), stagingOffset,
                width, height, ptr(dstTex), mip, layer, dstX, dstY) as Int
            check(result == 1) { "Texture upload failed: ${D3D12LastError()}" }
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** (possibly padded) buffer sub-region -> texture. */
    fun D3D12CopyBufferToTexture(ctx: Long, srcBuf: Long,
                                 srcOffset: Long, srcWidth: Int, srcHeight: Int,
                                 dstTex: Long, mip: Int, layer: Int,
                                 dstX: Int, dstY: Int,
                                 w: Int, h: Int) {
        requireLoaded()
        try {
            val result = MH_copybuffertotexture!!.invokeExact(ptr(ctx), ptr(srcBuf), srcOffset,
                srcWidth, srcHeight, ptr(dstTex), mip, layer, dstX, dstY, w, h) as Int
            check(result == 1) { "Buffer to texture copy failed: ${D3D12LastError()}" }
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Texture -> readback buffer; the row pitch is 256-aligned, honour it. */
    fun D3D12CopyTextureToBuffer(ctx: Long, srcTex: Long,
                                 mip: Int, layer: Int,
                                 srcX: Int, srcY: Int,
                                 w: Int, h: Int,
                                 dstBuf: Long, dstOffset: Long) {
        requireLoaded()
        try {
            MH_copytexturetobuffer!!.invokeExact(ptr(ctx),
                ptr(srcTex), mip, layer,
                srcX, srcY, w, h,
                ptr(dstBuf), dstOffset)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12CopyTextureToTexture(ctx: Long, srcTex: Long, dstTex: Long,
                                  mip: Int, layer: Int, srcX: Int, srcY: Int, dstX: Int, dstY: Int, w: Int, h: Int) {
        requireLoaded()
        try {
            val result = MH_copytexturetotexture!!.invokeExact(ptr(ctx), ptr(srcTex), ptr(dstTex),
                mip, layer, srcX, srcY, dstX, dstY, w, h) as Int
            check(result == 1) { "Texture copy failed: ${D3D12LastError()}" }
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Full-texture colour clear; the texture must be a RENDER_ATTACHMENT. */
    fun D3D12ClearColorTexture(ctx: Long, texture: Long, r: Float, g: Float, b: Float, a: Float) {
        requireLoaded()
        try {
            MH_clearcolortexture!!.invokeExact(ptr(ctx), ptr(texture), r, g, b, a)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Three in-place SMAA passes on the world layer; 0 means not selected, 1 applied, negative means failure. */
    fun dx12ApplySmaaToTexture(ctx: Long, texture: Long): Int {
        requireLoaded()
        val handle = MH_applysmaatotexture ?: return Int.MIN_VALUE
        return try {
            handle.invokeExact(ptr(ctx), ptr(texture)) as Int
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Full-screen blit src->dst (sizes may differ); leaves dst in RENDER_TARGET. false when the export is missing. */
    fun dx12BlitTextureToTexture(ctx: Long, src: Long, dst: Long): Boolean {
        requireLoaded()
        val handle = MH_blittexturetotexture ?: return false
        return try {
            ok(handle.invokeExact(ptr(ctx), ptr(src), ptr(dst)) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** 5-tap unsharp src->dst (TAA/DLAA/DLSS post-sharpen); false => fall back to [dx12BlitTextureToTexture]. */
    /** Whether this DLL exports the post-sharpen. */
    fun supportsSharpenTextureToTexture(): Boolean {
        requireLoaded()
        return MH_sharpentexturetotexture != null
    }
    fun dx12SharpenTextureToTexture(ctx: Long, src: Long, dst: Long, amount: Float): Boolean {
        requireLoaded()
        val handle = MH_sharpentexturetotexture ?: return false
        return try {
            ok(handle.invokeExact(ptr(ctx), ptr(src), ptr(dst), amount) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12ClearDepthTexture(ctx: Long, texture: Long, depth: Double) {
        requireLoaded()
        try {
            MH_cleardepthtexture!!.invokeExact(ptr(ctx), ptr(texture), depth)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** 1 = cleared, 0 = failed. */
    fun D3D12ClearStencilTexture(ctx: Long, texture: Long, value: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_clearstenciltexture!!.invokeExact(ptr(ctx), ptr(texture), value) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Rect clear in render-target pixels. */
    fun D3D12ClearColorTextureRegion(ctx: Long, texture: Long,
                                     r: Float, g: Float,
                                     b: Float, a: Float,
                                     x: Int, y: Int, w: Int, h: Int) {
        requireLoaded()
        try {
            MH_clearcolortextureregion!!.invokeExact(ptr(ctx),
                ptr(texture),
                r, g, b, a, x, y, w, h)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12ClearDepthTextureRegion(ctx: Long, texture: Long, depth: Double,
                                     x: Int, y: Int, w: Int, h: Int) {
        requireLoaded()
        try {
            MH_cleardepthtextureregion!!.invokeExact(ptr(ctx), ptr(texture), depth, x, y, w, h)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    // Only the encoder writes these arrays. BeginRenderPass consumes all four before returning.
    internal class RenderPassColors {
        companion object {
            const val MAX_TARGETS = 8
        }

        private val viewBytes = MAX_TARGETS * MCDRLayout.PTR.byteSize()
        private val intBytes = MAX_TARGETS * MCDRLayout.I32.byteSize()
        private val storage = Arena.ofAuto().allocate(viewBytes + 2 * intBytes + 4 * MAX_TARGETS * MCDRLayout.F32.byteSize(),
            MCDRLayout.PTR.byteAlignment())
        val views = storage.asSlice(0L, viewBytes)
        val mips = storage.asSlice(viewBytes, intBytes)
        val flags = storage.asSlice(viewBytes + intBytes, intBytes)
        val colors = storage.asSlice(viewBytes + 2 * intBytes)

        fun bind(index: Int, texture: Long, mip: Int) {
            val slot = index.toLong()
            if (MCDRLayout.PTR.byteSize() == Long.SIZE_BYTES.toLong()) views.setAtIndex(MCDRLayout.I64, slot, texture)
            else views.setAtIndex(MCDRLayout.PTR, slot, ptr(texture))
            mips.setAtIndex(MCDRLayout.I32, slot, mip)
            flags.setAtIndex(MCDRLayout.I32, slot, 0)
        }

        fun clear(index: Int, r: Float, g: Float, b: Float, a: Float) {
            flags.setAtIndex(MCDRLayout.I32, index.toLong(), 1)
            val first = index * 4L
            colors.setAtIndex(MCDRLayout.F32, first, r)
            colors.setAtIndex(MCDRLayout.F32, first + 1L, g)
            colors.setAtIndex(MCDRLayout.F32, first + 2L, b)
            colors.setAtIndex(MCDRLayout.F32, first + 3L, a)
        }
    }

    internal fun D3D12BeginRenderPass(ctx: CommandContextHandle, targets: RenderPassColors, count: Int,
        depthTexture: Long, depthMip: Int, depthClearFlag: Byte, depthClearValue: Double,
        x: Int, y: Int, w: Int, h: Int) {
        requireLoaded()
        require(count in 0..RenderPassColors.MAX_TARGETS)
        beginRenderPass(ctx, targets.views, count, targets.mips, targets.flags, targets.colors,
            depthTexture, depthMip, depthClearFlag, depthClearValue, x, y, w, h)
    }

    private fun beginRenderPass(ctx: CommandContextHandle, views: MemorySegment, count: Int, mips: MemorySegment,
        flags: MemorySegment, colors: MemorySegment, depthTexture: Long, depthMip: Int, depthClearFlag: Byte,
        depthClearValue: Double, x: Int, y: Int, w: Int, h: Int) {
        try {
            MH_beginrenderpass!!.invokeExact(ctx.pointer, views, count, mips, flags, colors,
                ptr(depthTexture), depthMip, depthClearFlag.toInt(), depthClearValue, x, y, w, h)
        } catch (failure: Throwable) {
            throw unexpected(failure)
        }
    }

    /**
     * RTV/DSV + transitions + OMSetRenderTargets + viewport/scissor (+ optional clears).
     * colorMips selects the real RTV mip (atlas uploads bind mipViews[level]); a zero-length colour
     * array is a legal depth-only pass; colorClearFlags 0=load 1=clear.
     */
    fun D3D12BeginRenderPass(ctx: Long, colorTextures: LongArray?, colorMips: IntArray?,
                             colorClearFlags: ByteArray?, clearColors: FloatArray?,
                             depthTexture: Long, depthMip: Int,
                             depthClearFlag: Byte, depthClearValue: Double,
                             x: Int, y: Int, w: Int, h: Int) {
        requireLoaded()
        val colorCount = colorTextures?.size ?: 0
        val clearColorCount = Math.multiplyExact(colorCount, 4)
        val maximumBytes = maxOf(checkedArrayBytes(colorCount.coerceAtLeast(1), MCDRLayout.PTR),
            if (clearColors != null && clearColors.size >= clearColorCount)
                checkedArrayBytes(clearColorCount, MCDRLayout.F32) else 0L)
        withScratch(maximumBytes,
            maxOf(MCDRLayout.PTR.byteAlignment(), MCDRLayout.I32.byteAlignment(), MCDRLayout.F32.byteAlignment())) { temporary ->
            val views = scratchArray(0, colorCount.coerceAtLeast(1), MCDRLayout.PTR, temporary, FfmEmptyAllocation.NON_NULL)
            for (index in 0 until colorCount) {
                views.set(MCDRLayout.PTR, index * MCDRLayout.PTR.byteSize(), ptr(colorTextures!![index]))
            }
            var mips = MemorySegment.NULL
            if (colorCount > 0 && colorMips != null && colorMips.size >= colorCount) {
                mips = scratchArray(2, colorCount, MCDRLayout.I32, temporary)
                MemorySegment.copy(colorMips, 0, mips, MCDRLayout.I32, 0, colorCount)
            }
            var flags = MemorySegment.NULL
            if (colorCount > 0 && colorClearFlags != null && colorClearFlags.size >= colorCount) {
                flags = scratchArray(1, colorCount, MCDRLayout.I32, temporary)
                for (index in 0 until colorCount) {
                    flags.set(MCDRLayout.I32, index * MCDRLayout.I32.byteSize(), colorClearFlags[index].toInt())
                }
            }
            var colors = MemorySegment.NULL
            if (clearColors != null && clearColors.size >= clearColorCount) {
                colors = scratchArray(3, clearColorCount, MCDRLayout.F32, temporary)
                MemorySegment.copy(clearColors, 0, colors, MCDRLayout.F32, 0, clearColorCount)
            }
            beginRenderPass(CommandContextHandle(ctx), views, colorCount, mips, flags, colors,
                depthTexture, depthMip, depthClearFlag, depthClearValue, x, y, w, h)
        }
    }
    fun D3D12EndRenderPass(ctx: Long) {
        requireLoaded()
        try {
            MH_endrenderpass!!.invokeExact(ptr(ctx))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    internal enum class RenderPassReplay(val value: Int) {
        CONTINUE(0),
        END(1),
    }

    @JvmInline
    internal value class CommandContextHandle private constructor(val pointer: MemorySegment) {
        constructor(address: Long) : this(ptr(address))
    }

    internal fun D3D12ReplayRenderPassV1(ctx: CommandContextHandle, commands: MemorySegment, bytes: Int,
        replay: RenderPassReplay, declaredPass: Long = 0L) {
        requireLoaded()
        val result = try {
            MH_replayrenderpassv1!!.invokeExact(ctx.pointer, commands, bytes, replay.value, ptr(declaredPass)) as Int
        } catch (failure: Throwable) {
            throw unexpected(failure)
        }
        check(result == 1) { "Render pass command replay failed: ${D3D12LastError()}" }
    }
    /** First active colour attachment of the open pass; 0 when none. */
    fun D3D12GetActiveColorTexture(ctx: Long): Long {
        requireLoaded()
        try {
            return addr(MH_getactivecolortexture!!.invokeExact(ptr(ctx)) as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Returns a native handle; 0 on failure. */
    fun D3D12CreateQueryPool(size: Int): Long {
        requireLoaded()
        try {
            return addr(MH_createquerypool!!.invokeExact(size) as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12DestroyQueryPool(pool: Long) {
        requireLoaded()
        try {
            MH_destroyquerypool!!.invokeExact(ptr(pool))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** EndQuery(TIMESTAMP) at `index` into the open list. */
    fun D3D12WriteTimestamp(ctx: Long, pool: Long, index: Int) {
        requireLoaded()
        try {
            MH_writetimestamp!!.invokeExact(ptr(ctx), ptr(pool), index)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Blocking read of one timestamp. */
    fun D3D12ReadQueryValue(pool: Long, index: Int): Long {
        requireLoaded()
        try {
            return MH_readqueryvalue!!.invokeExact(ptr(pool), index) as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Blocking read of `count` timestamps into [out]. */
    fun D3D12ReadQueryValues(pool: Long, start: Int, count: Int, out: LongArray) {
        requireLoaded()
        require(start >= 0 && count >= 0)
        require(out.size >= count)
        if (count == 0) {
            return
        }
        withScratch(checkedArrayBytes(count, MCDRLayout.I64), MCDRLayout.I64.byteAlignment()) { temporary ->
            val buf = scratchArray(0, count, MCDRLayout.I64, temporary)
            try {
                val rc = MH_readqueryvalues!!.invokeExact(ptr(pool), start, count, buf) as Int
                if (rc != 0) {
                    MemorySegment.copy(buf, MCDRLayout.I64, 0L, out, 0, count)
                }
            } catch (t: Throwable) {
                throw unexpected(t)
            }
        }
    }
    /** Start the render thread; **must precede [D3D12CreateCommandEncoder]**. */
    fun D3D12InitAsyncRenderer(workerCount: Int) {
        requireLoaded()
        try {
            MH_initasyncrenderer!!.invokeExact(workerCount)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12DestroyAsyncRenderer(): Boolean {
        requireLoaded()
        try {
            return MH_destroyasyncrenderer!!.invokeExact() as Int == 1
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Must run before process exit: releasing the ComPtrs in DLL_PROCESS_DETACH jumps into a dead dxgi vtable (exit code 0x87A); idempotent. */
    fun D3D12DestroyDevice(): Boolean {
        requireLoaded()
        try {
            return ok(MH_destroydevice!!.invokeExact() as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Non-blocking: ask the render thread for the next frame. */
    fun D3D12AsyncRenderBeginFrame(ctx: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_asyncrenderbeginframe!!.invokeExact(ptr(ctx)) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Blocking: wait until this frame is submitted; false = timeout. */
    fun D3D12AsyncRenderWaitComplete(ctx: Long, timeoutMs: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_asyncrenderwaitcomplete!!.invokeExact(ptr(ctx), timeoutMs) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Non-blocking: has the render thread reached "recording ready"? */
    fun D3D12AsyncRenderIsRecordingReady(ctx: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_asyncrenderisrecordingready!!.invokeExact(ptr(ctx)) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Blocking: wait until the render thread reports "recording ready". */
    fun D3D12AsyncRenderWaitRecordingReady(ctx: Long, timeoutMs: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_asyncrenderwaitrecordingready!!.invokeExact(ptr(ctx), timeoutMs) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Tell the render thread that all commands are recorded. */
    fun D3D12AsyncSendCommandsReady(ctx: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_asyncsendcommandsready!!.invokeExact(ptr(ctx)) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Clear `gAsyncRenderCtx` (Java-side timeout fallback). */
    fun D3D12ClearAsyncRenderCtx() {
        requireLoaded()
        try {
            MH_clearasyncrenderctx!!.invokeExact()
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Compile the HLSL pair and build the pipeline; 0 on failure (see [D3D12LastError]). */
    fun D3D12CreateGraphicsPipeline(desc: MCDRPipelineDesc, pushConstantBytes: Int = 0): Long {
        requireLoaded()
        require(pushConstantBytes in 0..128 && pushConstantBytes % 4 == 0)
        Arena.ofConfined().use { arena ->
            val packed = desc.pack(arena)
            return addr(MH_creategraphicsconstants!!.invokeExact(packed, pushConstantBytes) as MemorySegment)
        }
    }

    fun D3D12PushGraphicsConstants(ctx: Long, data: ByteBuffer): Boolean {
        requireLoaded()
        val size = data.remaining()
        require(size in 1..128 && size % 4 == 0)
        val source = MemorySegment.ofBuffer(data)
        return withScratch(size.toLong()) { temporary ->
            val packed = scratch(0, size.toLong(), temporary)
            MemorySegment.copy(source, 0, packed, 0, size.toLong())
            ok(MH_pushgraphicsconstants!!.invokeExact(ptr(ctx), packed, size) as Int)
        }
    }

    fun D3D12EnsureGraphicsState(ctx: Long): Boolean {
        requireLoaded()
        val result = MH_ensuregraphicsstate!!.invokeExact(ptr(ctx)) as Int
        check(result > 0) { "Cannot restore graphics state: ${D3D12LastError()}" }
        return result == 2
    }
    fun D3D12DestroyPipeline(pipeline: Long) {
        requireLoaded()
        try {
            MH_destroypipeline!!.invokeExact(ptr(pipeline))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Compile one entry point to DXIL; [entry] "" means "main"; null on failure. */
    fun D3D12CompileShaderDxc(source: String, entry: String, profile: String): ByteArray? {
        requireLoaded()
        val utf8 = source.toByteArray(StandardCharsets.UTF_8)
        Arena.ofConfined().use { arena ->
            val src = arena.allocate(utf8.size.toLong().coerceAtLeast(1L))
            MemorySegment.copy(utf8, 0, src, ValueLayout.JAVA_BYTE, 0, utf8.size)
            val entrySeg = cstringUtf8(arena, entry)
            val profileSeg = cstringUtf8(arena, profile)
            val size = MH_compileshaderdxc!!.invokeExact(
                src, utf8.size, entrySeg, profileSeg, MemorySegment.NULL, 0) as Int
            if (size <= 0) {
                return null
            }
            val out = arena.allocate(size.toLong())
            val written = MH_compileshaderdxc.invokeExact(
                src, utf8.size, entrySeg, profileSeg, out, size) as Int
            if (written != size) {
                return null
            }
            val bytes = ByteArray(size)
            MemorySegment.copy(out, ValueLayout.JAVA_BYTE, 0, bytes, 0, size)
            return bytes
        }
    }
    /** Build an AS/MS pipeline from DXIL; 0 on failure. */
    fun D3D12CreateMeshPipeline(desc: MCDRMeshPipelineDesc, pushConstantBytes: Int = 0): Long {
        requireLoaded()
        require(pushConstantBytes in 0..128 && pushConstantBytes % 4 == 0)
        Arena.ofConfined().use { arena ->
            val packed = desc.pack(arena)
            return addr(MH_createmeshconstants!!.invokeExact(packed, pushConstantBytes) as MemorySegment)
        }
    }
    internal enum class TerrainGraphBindings { RootBuffers, PageTable, IndirectLayer }
    internal enum class TerrainCandidateLayout { Sections, Regions, ResidentRegions }

    fun D3D12CreateTerrainWorkGraph(nodes: ByteArray, initialize: ByteArray, finalize: ByteArray,
        uniformRegisters: IntArray, budget: Long, reduceDepth: ByteArray?): Long =
        D3D12CreateTerrainWorkGraph(TerrainGraphBindings.RootBuffers, nodes, initialize, finalize,
            uniformRegisters, budget, reduceDepth)

    internal fun D3D12CreateTerrainWorkGraph(bindings: TerrainGraphBindings, nodes: ByteArray, initialize: ByteArray,
        finalize: ByteArray, uniformRegisters: IntArray, budget: Long, reduceDepth: ByteArray?,
        candidateLayout: TerrainCandidateLayout = TerrainCandidateLayout.Sections): Long {
        requireLoaded()
        require(nodes.isNotEmpty() && initialize.isNotEmpty() && finalize.isNotEmpty() && budget >= 0L)
        require(uniformRegisters.size <= 28 && uniformRegisters.all { it >= 0 })
        Arena.ofConfined().use { arena ->
            val nodeCode = arena.allocateBytes(nodes)
            val initCode = arena.allocateBytes(initialize)
            val finalCode = arena.allocateBytes(finalize)
            val registers = arena.allocateInts(uniformRegisters)
            val reduction = reduceDepth?.let { arena.allocateBytes(it) } ?: MemorySegment.NULL
            val reductionBytes = reduceDepth?.size ?: 0
            if (candidateLayout != TerrainCandidateLayout.Sections) {
                val createRegions = when (candidateLayout) {
                    TerrainCandidateLayout.ResidentRegions -> {
                        require(bindings != TerrainGraphBindings.RootBuffers)
                        MH_createResidentTerrainWorkGraph
                    }
                    else -> MH_createterrainworkgraphregions
                }
                val bindingMode = when (bindings) {
                    TerrainGraphBindings.RootBuffers -> 0
                    TerrainGraphBindings.IndirectLayer -> 4
                    TerrainGraphBindings.PageTable -> if (candidateLayout == TerrainCandidateLayout.ResidentRegions) 2 else 1
                }
                return addr(checkNotNull(createRegions).invokeExact(nodeCode, nodes.size, initCode,
                    initialize.size, finalCode, finalize.size, registers, uniformRegisters.size, budget, reduction,
                    reductionBytes, bindingMode) as MemorySegment)
            }
            val create = when (bindings) {
                TerrainGraphBindings.RootBuffers -> MH_createterrainworkgraph
                TerrainGraphBindings.PageTable -> MH_createterrainworkgraphlayer
                TerrainGraphBindings.IndirectLayer -> error("Indirect terrain requires resident regions")
            }
            return addr(checkNotNull(create).invokeExact(nodeCode, nodes.size, initCode,
                initialize.size, finalCode, finalize.size, registers, uniformRegisters.size, budget,
                reduction, reductionBytes) as MemorySegment)
        }
    }

    // Native consumes frame records synchronously. Absent bindings, history and reserved fields must be zero.
    internal inline fun withFrameInput(layout: MemoryLayout, crossinline encode: (MemorySegment) -> Int): Int =
        withScratch(layout.byteSize(), layout.byteAlignment()) { temporary ->
            val input = scratch(0, layout.byteSize(), temporary, layout.byteAlignment())
            encode(input.fill(0))
        }

    fun D3D12VanillaBeginFrame(ctx: Long, input: MemorySegment): Int =
        vanillaFrameCall(MH_vanillabegin, ctx, input)

    fun D3D12VanillaWorldReady(ctx: Long, input: MemorySegment): Int =
        vanillaFrameCall(MH_vanillaworld, ctx, input)

    fun D3D12VanillaGuiReady(ctx: Long, input: MemorySegment): Int =
        vanillaFrameCall(MH_vanillagui, ctx, input)

    fun D3D12VanillaPublishPreparedFrame(ctx: Long, input: MemorySegment): Int =
        vanillaFrameCall(MH_vanillapublish, ctx, input)

    fun D3D12VanillaEvaluateReconstruction(ctx: Long, input: MemorySegment): Int =
        vanillaFrameCall(MH_vanillaevaluate, ctx, input)

    fun D3D12VanillaPrepareWorldOutput(ctx: Long, input: MemorySegment): Int =
        vanillaFrameCall(MH_vanillaworldoutput, ctx, input)

    fun D3D12BeginIndependentDisplayFrame(ctx: Long): Int {
        requireLoaded()
        return MH_beginIndependentDisplay!!.invokeExact(ptr(ctx)) as Int
    }

    fun D3D12BeginDisplayFrame(ctx: Long): Int {
        requireLoaded()
        return MH_begindisplay!!.invokeExact(ptr(ctx)) as Int
    }

    private object PresentReceiptOffsets {
        private fun offset(field: String) = MCDRLayout.PRESENT_RECEIPT.byteOffset(MemoryLayout.PathElement.groupElement(field))
        val identity = offset("identity")
        val serial = offset("serial")
        val providerGeneration = offset("providerGeneration")
        val historyGeneration = offset("historyGeneration")
        val commandFenceValue = offset("commandFenceValue")
        val submitQueueFenceValue = offset("submitQueueFenceValue")
        val presentQueueFenceValue = offset("presentQueueFenceValue")
        val submissionState = offset("submissionState")
        val presentOutcome = offset("presentOutcome")
        val dxgiStatus = offset("dxgiStatus")
        val flags = offset("flags")
        val outputFrameCount = offset("outputFrameCount")
        val retirementState = offset("retirementState")
    }

    internal fun D3D12SettleDisplayFrameV1(ctx: Long, timeoutMs: Long): DisplayFrameSettlement {
        requireLoaded()
        require(timeoutMs >= 0L)
        val layout = MCDRLayout.PRESENT_RECEIPT
        return withScratch(layout.byteSize(), layout.byteAlignment()) { temporary ->
            val output = scratch(0, layout.byteSize(), temporary, layout.byteAlignment())
            output.set(MCDRLayout.I32, 0L, 1)
            output.set(MCDRLayout.I32, 4L, layout.byteSize().toInt())
            val result = MH_settledisplay!!.invokeExact(ptr(ctx), timeoutMs, output) as Int
            check(result in -2..1) { "Display settlement rejected: $result; ${D3D12LastError()}" }
            check(output.get(MCDRLayout.I32, 0L) == 1 &&
                output.get(MCDRLayout.I32, 4L) == layout.byteSize().toInt()) { "Invalid display receipt header" }
            if (result == 0) return@withScratch DisplayFrameSettlement.Empty
            val identity = output.asSlice(PresentReceiptOffsets.identity, 32L)
            val receipt = DisplayPresentReceipt(
                output.get(MCDRLayout.I64, PresentReceiptOffsets.serial), identity.get(MCDRLayout.I64, 0L), identity.get(MCDRLayout.I64, 8L),
                identity.get(MCDRLayout.I64, 16L), identity.get(MCDRLayout.I64, 24L),
                output.get(MCDRLayout.I64, PresentReceiptOffsets.providerGeneration), output.get(MCDRLayout.I64, PresentReceiptOffsets.historyGeneration), output.get(MCDRLayout.I64, PresentReceiptOffsets.commandFenceValue),
                output.get(MCDRLayout.I64, PresentReceiptOffsets.submitQueueFenceValue), output.get(MCDRLayout.I64, PresentReceiptOffsets.presentQueueFenceValue),
                checkNotNull(DisplaySubmissionState.entries.getOrNull(output.get(MCDRLayout.I32, PresentReceiptOffsets.submissionState))),
                checkNotNull(DisplayPresentOutcome.entries.getOrNull(output.get(MCDRLayout.I32, PresentReceiptOffsets.presentOutcome))),
                output.get(MCDRLayout.I32, PresentReceiptOffsets.dxgiStatus), output.get(MCDRLayout.I32, PresentReceiptOffsets.flags), output.get(MCDRLayout.I32, PresentReceiptOffsets.outputFrameCount),
                checkNotNull(DisplayPresentRetirement.entries.getOrNull(output.get(MCDRLayout.I32, PresentReceiptOffsets.retirementState))),
            )
            check(receipt.serial > 0L && receipt.outputFrameCount >= 0 && receipt.flags and 7.inv() == 0) {
                "Invalid display receipt identity or flags"
            }
            when (result) {
                1 -> DisplayFrameSettlement.Completed(receipt)
                -1 -> DisplayFrameSettlement.TimedOut(receipt)
                else -> DisplayFrameSettlement.SubmissionUnknown(receipt)
            }
        }
    }

    fun D3D12AbortDisplayFrame(ctx: Long): Int {
        requireLoaded()
        return MH_abortdisplay!!.invokeExact(ptr(ctx)) as Int
    }

    fun D3D12PrepareDisplayFrame(ctx: Long, input: MemorySegment): Int =
        vanillaFrameCall(MH_preparedisplay, ctx, input)

    fun D3D12SubmitDisplayFrame(ctx: Long, input: MemorySegment): Int =
        vanillaFrameCall(MH_submitdisplay, ctx, input)

    fun D3D12VanillaResetFrame(ctx: Long): Int {
        requireLoaded()
        return MH_vanillareset!!.invokeExact(ptr(ctx)) as Int
    }

    data class VanillaResourceUse(
        val objectHandle: Long,
        val version: Long,
        val firstSubresource: Int = -1,
        val subresourceCount: Int = 0,
        val access: Int,
        val requiredState: Int,
        val finalState: Int = -1,
        val externalState: Int = 0,
    )

    fun D3D12VanillaBeginDeclaredPass(ctx: Long, pass: Int, uses: List<VanillaResourceUse>,
                                      graphicsEffects: Int = 3): Long {
        requireLoaded()
        require(ctx != 0L && pass > 0 && uses.isNotEmpty() && graphicsEffects and -4 == 0)
        val layout = MCDRLayout.VANILLA_RESOURCE_USE
        val maximumBytes = maxOf(checkedArrayBytes(uses.size, layout), MCDRLayout.PTR.byteSize())
        return withScratch(maximumBytes, maxOf(layout.byteAlignment(), MCDRLayout.PTR.byteAlignment())) { temporary ->
            val array = scratchArray(0, uses.size, layout, temporary)
            array.fill(0.toByte())
            uses.forEachIndexed { index, use ->
                val item = array.asSlice(index * layout.byteSize(), layout.byteSize())
                require(use.objectHandle != 0L && use.version > 0L && use.access in 1..4 &&
                    use.requiredState >= 0 && use.externalState in 0..2)
                item.set(MCDRLayout.PTR, MCDRLayout.VANILLA_USE_OBJECT, ptr(use.objectHandle))
                item.set(MCDRLayout.I64, MCDRLayout.VANILLA_USE_VERSION, use.version)
                item.set(MCDRLayout.I32, MCDRLayout.VANILLA_USE_FIRST, if (use.firstSubresource < 0) -1 else use.firstSubresource)
                item.set(MCDRLayout.I32, MCDRLayout.VANILLA_USE_COUNT, use.subresourceCount)
                item.set(MCDRLayout.I32, MCDRLayout.VANILLA_USE_ACCESS, use.access)
                item.set(MCDRLayout.I32, MCDRLayout.VANILLA_USE_REQUIRED, use.requiredState)
                item.set(MCDRLayout.I32, MCDRLayout.VANILLA_USE_FINAL, use.finalState)
                item.set(MCDRLayout.I32, MCDRLayout.VANILLA_USE_EXTERNAL, use.externalState)
            }
            val out = scratch(1, MCDRLayout.PTR.byteSize(), temporary, MCDRLayout.PTR.byteAlignment())
            out.set(MCDRLayout.PTR, 0L, MemorySegment.NULL)
            val result = MH_vanillabegindeclared!!.invokeExact(ptr(ctx), pass, array, uses.size,
                graphicsEffects, out) as Int
            check(result > 0) { "Declared pass rejected: ${D3D12LastError()}" }
            addr(out.get(MCDRLayout.PTR, 0L))
        }
    }

    fun D3D12VanillaBeginRasterPass(ctx: Long): Long {
        requireLoaded()
        require(ctx != 0L)
        return withScratch(MCDRLayout.PTR.byteSize(), MCDRLayout.PTR.byteAlignment()) { temporary ->
            val out = scratch(0, MCDRLayout.PTR.byteSize(), temporary, MCDRLayout.PTR.byteAlignment())
            out.set(MCDRLayout.PTR, 0L, MemorySegment.NULL)
            val result = MH_vanillabeginraster!!.invokeExact(ptr(ctx), out) as Int
            check(result == 1) { "Raster declaration rejected: ${D3D12LastError()}" }
            val token = addr(out.get(MCDRLayout.PTR, 0L))
            check(token != 0L) { "Raster declaration returned a null token" }
            token
        }
    }

    fun D3D12VanillaFinishDeclaredPass(ctx: Long, token: Long): Boolean {
        requireLoaded()
        require(ctx != 0L && token != 0L)
        return (MH_vanillafinishdeclared!!.invokeExact(ptr(ctx), ptr(token)) as Int) == 1
    }

    fun D3D12InvalidateReconstructionInputs(ctx: Long): Boolean {
        requireLoaded()
        return ok(MH_invalidatereconstructioninputs!!.invokeExact(ptr(ctx)) as Int)
    }

    fun D3D12PrewarmFrameprep(ctx: Long, generation: Long, flags: Int) {
        requireLoaded()
        require(ctx != 0L && generation > 0L && flags in 0..3)
        val result = MH_prewarmframeprep!!.invokeExact(ptr(ctx), generation, flags) as Int
        check(result > 0) { "Frameprep Work Graph prewarm failed: ${D3D12LastError()}" }
    }

    fun D3D12PrewarmDisplayFrame(ctx: Long, generation: Long) {
        requireLoaded()
        require(ctx != 0L && generation > 0L)
        val result = MH_prewarmdisplay!!.invokeExact(ptr(ctx), generation) as Int
        check(result > 0) { "Display Work Graph prewarm failed: ${D3D12LastError()}" }
    }

    internal fun D3D12PrepareFramePrograms(ctx: Long, generation: Long, flags: Int): Long {
        requireLoaded()
        require(ctx != 0L && generation > 0L && flags in 0..3)
        Arena.ofConfined().use { arena ->
            val output = arena.allocate(MCDRLayout.PTR)
            val result = checkNotNull(MH_prepareframeprograms).invokeExact(
                ptr(ctx), generation, flags, output) as Int
            requireFrameProgramsSuccess("prepare", result)
            val candidate = addr(output.get(MCDRLayout.PTR, 0L))
            if (candidate == 0L) {
                throw FrameProgramsException(FrameProgramsFailure.ABI_CONTRACT, "prepare", result,
                    "Successful preparation returned a null candidate")
            }
            return candidate
        }
    }

    fun D3D12CommitFramePrograms(ctx: Long, candidate: Long) {
        requireLoaded()
        require(ctx != 0L && candidate != 0L)
        val result = MH_commitframeprograms!!.invokeExact(ptr(ctx), ptr(candidate)) as Int
        requireFrameProgramsSuccess("commit", result)
    }

    fun D3D12AbortFramePrograms(candidate: Long) {
        if (candidate == 0L) return
        requireLoaded()
        MH_abortframeprograms!!.invokeExact(ptr(candidate))
    }

    private fun requireFrameProgramsSuccess(operation: String, result: Int) {
        if (result == 1) return
        val failure = FrameProgramsFailure.entries.firstOrNull { it.resultCode == result }
            ?: FrameProgramsFailure.ABI_CONTRACT
        throw FrameProgramsException(failure, operation, result, D3D12LastError())
    }

    fun D3D12ProduceReactiveMask(ctx: Long, source0: Long, source1: Long, output: Long,
                                 width: Int, height: Int, worldEpoch: Long, realFrameId: Long,
                                 sourceVersion: Long, viewportVersion: Long): Boolean {
        requireLoaded()
        require(ctx != 0L && width > 0 && height > 0)
        require(worldEpoch > 0 && realFrameId > 0 && sourceVersion > 0 && viewportVersion > 0)
        val result = MH_producereactivemask!!.invokeExact(ptr(ctx), ptr(source0), ptr(source1), ptr(output),
            width, height, worldEpoch, realFrameId, sourceVersion, viewportVersion) as Int
        check(result >= 0) { "Native reactive mask production failed" }
        return result > 0
    }

    fun D3D12ProduceProviderMasks(ctx: Long, source0: Long, source1: Long, output: Long,
                                  compositionOutput: Long, width: Int, height: Int, outputFlags: Int,
                                  worldEpoch: Long, realFrameId: Long, sourceVersion: Long,
                                  viewportVersion: Long): Boolean {
        requireLoaded()
        require(ctx != 0L && width > 0 && height > 0 && outputFlags in 1..4)
        require((outputFlags and 1) == 0 || output != 0L)
        require((outputFlags and 2) == 0 || compositionOutput != 0L)
        require((outputFlags and 4) == 0 || output != 0L)
        require(worldEpoch > 0 && realFrameId > 0 && sourceVersion > 0 && viewportVersion > 0)
        val result = MH_produceprovidermasks!!.invokeExact(
            ptr(ctx), ptr(source0), ptr(source1), ptr(output), ptr(compositionOutput),
            width, height, outputFlags, worldEpoch, realFrameId, sourceVersion, viewportVersion
        ) as Int
        check(result >= 0) { "Native provider mask production failed" }
        return result > 0
    }

    fun D3D12ProduceProviderMasksV2(ctx: Long, input: MemorySegment): Boolean {
        requireLoaded()
        require(ctx != 0L && input.byteSize() == MCDRLayout.PROVIDER_MASK_INPUT.byteSize())
        val result = MH_produceprovidermasksv2!!.invokeExact(ptr(ctx), input) as Int
        check(result > 0) { "Native provider-mask classification failed: ${D3D12LastError()}" }
        return true
    }

    fun D3D12ProduceVrs(ctx: Long, depth: Long, motion: Long, previous: Long, output: Long,
                        width: Int, height: Int, tileSize: Int, edgePermille: Int,
                        motionPixels: Int, flags: Int, worldEpoch: Long, realFrameId: Long,
                        sourceVersion: Long, viewportVersion: Long, candidates: Long,
                        previousToCurrent: FloatArray, currentToPrevious: FloatArray): Boolean {
        requireLoaded()
        require(ctx != 0L && output != 0L && candidates != 0L && width > 0 && height > 0 && tileSize > 0)
        require((flags and 1) == 0 || depth != 0L)
        require((flags and 8) == 0 || previous != 0L)
        require((flags and 4) == 0 || (flags and 1) == 0 || motion != 0L)
        require(worldEpoch > 0 && realFrameId > 0 && sourceVersion > 0 && viewportVersion > 0)
        require(previousToCurrent.size == 16 && currentToPrevious.size == 16)
        return withScratch(128L) { temporary ->
            val matrices = scratch(0, 128L, temporary)
            for (index in 0 until 16) {
                matrices.setAtIndex(MCDRLayout.F32, index.toLong(), previousToCurrent[index])
                matrices.setAtIndex(MCDRLayout.F32, (index + 16).toLong(), currentToPrevious[index])
            }
            val result = MH_producevrs!!.invokeExact(
                ptr(ctx), ptr(depth), ptr(motion), ptr(previous), ptr(output),
                width, height, tileSize, edgePermille, motionPixels, flags,
                worldEpoch, realFrameId, sourceVersion, viewportVersion, ptr(candidates),
                matrices.asSlice(0L, 64L), matrices.asSlice(64L, 64L)
            ) as Int
            check(result >= 0) { "Native VRS production failed: ${D3D12LastError()}" }
            result > 0
        }
    }

    fun D3D12ProduceExposure(ctx: Long, color: Long, output: Long,
                            width: Int, height: Int, colorEncoding: Int, preExposure: Float): Boolean {
        requireLoaded()
        val result = MH_produceexposure!!.invokeExact(ptr(ctx), ptr(color), ptr(output),
            width, height, colorEncoding, preExposure) as Int
        check(result > 0) { "Exposure metering failed: ${D3D12LastError()}" }
        return true
    }

    fun D3D12ResetFrameprep(ctx: Long) {
        requireLoaded()
        MH_resetframeprep!!.invokeExact(ptr(ctx))
    }

    private fun vanillaFrameCall(handle: MethodHandle?, ctx: Long, input: MemorySegment): Int {
        requireLoaded()
        return handle!!.invokeExact(ptr(ctx), input) as Int
    }

    fun D3D12DestroyTerrainWorkGraph(program: Long) {
        requireLoaded()
        MH_destroyterrainworkgraph!!.invokeExact(ptr(program))
    }

    private fun MemorySegment.writeHandles(buffers: LongArray, count: Int) {
        if (MCDRLayout.PTR.byteSize() == Long.SIZE_BYTES.toLong()) {
            MemorySegment.copy(buffers, 0, this, MCDRLayout.I64, 0L, count)
        } else {
            for (index in 0 until count) setAtIndex(MCDRLayout.PTR, index.toLong(), ptr(buffers[index]))
        }
    }

    fun D3D12PrepareTerrainWorkGraph(ctx: Long, program: Long, buffers: LongArray,
                                     offsets: LongArray, lengths: LongArray,
                                     sectionCount: Int, meshletCapacity: Int,
                                     bindingCount: Int, layerScope: Long): Long {
        requireLoaded()
        require(sectionCount > 0 && meshletCapacity > 0)
        require(bindingCount in 1..32 && bindingCount <= buffers.size &&
            bindingCount <= offsets.size && bindingCount <= lengths.size)
        val count = bindingCount
        val maximumBytes = maxOf(checkedArrayBytes(count, MCDRLayout.PTR), checkedArrayBytes(count, MCDRLayout.I64))
        return withScratch(maximumBytes, maxOf(MCDRLayout.PTR.byteAlignment(), MCDRLayout.I64.byteAlignment())) { temporary ->
            val handles = scratchArray(0, count, MCDRLayout.PTR, temporary)
            val starts = scratchArray(1, count, MCDRLayout.I64, temporary)
            val sizes = scratchArray(2, count, MCDRLayout.I64, temporary)
            for (index in 0 until count) {
                require(buffers[index] != 0L && offsets[index] >= 0L && lengths[index] > 0L)
            }
            handles.writeHandles(buffers, count)
            MemorySegment.copy(offsets, 0, starts, MCDRLayout.I64, 0L, count)
            MemorySegment.copy(lengths, 0, sizes, MCDRLayout.I64, 0L, count)
            addr(MH_prepareterrainworkgraph!!.invokeExact(ptr(ctx), ptr(program), handles,
                starts, sizes, count, sectionCount, meshletCapacity, layerScope) as MemorySegment)
        }
    }

    fun D3D12DrawTerrainWorkGraph(ctx: Long, batch: Long, vertexBuffer: Long, vertexOffset: Long): Boolean {
        requireLoaded()
        require(vertexOffset >= 0L)
        return ok(MH_drawterrainworkgraph!!.invokeExact(ptr(ctx), ptr(batch), ptr(vertexBuffer), vertexOffset) as Int)
    }

    // Native reads these columns synchronously. The recording owns the resources behind the handles.
    internal class TerrainBufferRanges(arena: Arena, capacity: Long) {
        val handles = arena.allocate(MCDRLayout.PTR, capacity)
        val offsets = arena.allocate(MCDRLayout.I64, capacity)
        val lengths = arena.allocate(MCDRLayout.I64, capacity)
        var size = 0
            private set

        fun clear() { size = 0 }

        fun append(handle: Long, offset: Long, length: Long) {
            require(handle != 0L && offset >= 0L && length > 0L && offset <= Long.MAX_VALUE - length)
            val slot = size.toLong()
            if (MCDRLayout.PTR.byteSize() == Long.SIZE_BYTES.toLong()) handles.setAtIndex(MCDRLayout.I64, slot, handle)
            else handles.setAtIndex(MCDRLayout.PTR, slot, ptr(handle))
            offsets.setAtIndex(MCDRLayout.I64, slot, offset)
            lengths.setAtIndex(MCDRLayout.I64, slot, length)
            size++
        }

        fun repeatPrefix(count: Int) {
            require(count in 1..size)
            val handleBytes = MCDRLayout.PTR.byteSize()
            val rangeBytes = MCDRLayout.I64.byteSize()
            MemorySegment.copy(handles, 0L, handles, size * handleBytes, count * handleBytes)
            MemorySegment.copy(offsets, 0L, offsets, size * rangeBytes, count * rangeBytes)
            MemorySegment.copy(lengths, 0L, lengths, size * rangeBytes, count * rangeBytes)
            size += count
        }
    }

    internal class TerrainLayerBindings(val pageCapacity: Int, val bindingCapacity: Int) {
        init {
            require(pageCapacity in 1..65535 && bindingCapacity in 3..32)
        }

        private val arena = Arena.ofAuto()
        val buffers = TerrainBufferRanges(arena, pageCapacity.toLong() * bindingCapacity)
        val vertices = TerrainBufferRanges(arena, pageCapacity.toLong())
        val sections = arena.allocate(MCDRLayout.I32, pageCapacity.toLong())
        val meshlets = arena.allocate(MCDRLayout.I32, pageCapacity.toLong())
        val output = arena.allocate(MCDRLayout.PTR, pageCapacity.toLong())
        var pages = 0
            private set

        fun clear() {
            buffers.clear()
            vertices.clear()
            pages = 0
        }

        fun addPage(sectionCount: Int, meshletCount: Int) {
            require(sectionCount > 0 && meshletCount > 0)
            sections.setAtIndex(MCDRLayout.I32, pages.toLong(), sectionCount)
            meshlets.setAtIndex(MCDRLayout.I32, pages.toLong(), meshletCount)
            pages++
        }

        fun batch(index: Int): Long = addr(output.getAtIndex(MCDRLayout.PTR, index.toLong()))
    }

    internal fun D3D12PrepareTerrainWorkGraphBatches(bindings: TerrainGraphBindings, ctx: Long, program: Long,
        inputs: TerrainLayerBindings, bindingCount: Int, layerScope: Long): Boolean {
        requireLoaded()
        val pages = inputs.pages
        val buffers = inputs.buffers
        require(pages in 1..inputs.pageCapacity && bindingCount in 3..inputs.bindingCapacity)
        if (bindings == TerrainGraphBindings.IndirectLayer) {
            val vertices = inputs.vertices
            require(vertices.size == pages && bindingCount >= 4 && buffers.size == bindingCount + (pages - 1) * 3)
            val layer = MH_prepareTerrainLayer!!.invokeExact(ptr(ctx), ptr(program), buffers.handles, buffers.offsets,
                buffers.lengths, buffers.size, inputs.sections, inputs.meshlets, pages, layerScope,
                vertices.handles, vertices.offsets, vertices.lengths) as MemorySegment
            inputs.output.set(MCDRLayout.PTR, 0L, layer)
            return addr(layer) != 0L
        }
        require(buffers.size == pages * bindingCount)
        val prepare = if (bindings == TerrainGraphBindings.RootBuffers) MH_prepareterrainworkgraphbatches
            else MH_prepareterrainworkgraphlayer
        return ok(checkNotNull(prepare).invokeExact(ptr(ctx), ptr(program), buffers.handles, buffers.offsets,
            buffers.lengths, bindingCount, inputs.sections, inputs.meshlets, pages, layerScope, inputs.output) as Int)
    }

    internal fun D3D12TryReuseTerrainLayer(ctx: Long, program: Long, producerScope: Long,
        globals: Long, globalsOffset: Long, globalsBytes: Long, inputs: TerrainLayerBindings): Long {
        requireLoaded()
        require(producerScope != 0L && globals != 0L && globalsOffset >= 0L && globalsBytes >= 32L)
        val vertices = inputs.vertices
        require(vertices.size > 0)
        val result = MH_reuseTerrainLayer!!.invokeExact(ptr(ctx), ptr(program), producerScope, ptr(globals),
            globalsOffset, globalsBytes, vertices.handles, vertices.offsets, vertices.lengths, vertices.size,
            inputs.output) as Int
        check(ok(result)) { "Terrain visibility reuse failed: ${D3D12LastError()}" }
        return inputs.batch(0)
    }

    internal fun D3D12TerrainOcclusionEpoch(ctx: Long): Long {
        requireLoaded()
        return MH_terrainocclusionepoch!!.invokeExact(ptr(ctx)) as Long
    }

    internal fun D3D12DrawTerrainWorkGraphV2(ctx: Long, batch: Long, vertexBuffer: Long,
        vertexOffset: Long, vertexBytes: Long): Boolean {
        requireLoaded()
        require(vertexOffset >= 0L && vertexBytes > 0L)
        return ok(checkNotNull(MH_drawterrainworkgraphv2).invokeExact(
            ptr(ctx), ptr(batch), ptr(vertexBuffer), vertexOffset, vertexBytes) as Int)
    }

    fun D3D12DestroyTerrainBatch(batch: Long) {
        requireLoaded()
        MH_destroyterrainbatch!!.invokeExact(ptr(batch))
    }

    fun D3D12CreateWorkGraph(dxil: ByteArray, programName: String, entryName: String,
                            recordSize: Int, bindingTriples: IntArray, backingBudget: Long): Long {
        requireLoaded()
        require(dxil.isNotEmpty() && recordSize > 0 && backingBudget >= 0)
        require(bindingTriples.size % 3 == 0 && bindingTriples.size <= 96)
        require(programName.matches(Regex("[A-Za-z_][A-Za-z_0-9]*")))
        require(entryName.matches(Regex("[A-Za-z_][A-Za-z_0-9]*")))
        Arena.ofConfined().use { arena ->
            val code = arena.allocateBytes(dxil)
            val bindings = arena.allocateInts(bindingTriples)
            return addr(MH_createworkgraph!!.invokeExact(1, code, dxil.size,
                cstringUtf8(arena, programName), cstringUtf8(arena, entryName), recordSize,
                bindings, bindingTriples.size / 3, backingBudget) as MemorySegment)
        }
    }

    fun D3D12DestroyWorkGraph(program: Long) {
        requireLoaded()
        MH_destroyworkgraph!!.invokeExact(ptr(program))
    }

    fun D3D12DispatchWorkGraph(ctx: Long, program: Long, records: MemorySegment,
                              recordCount: Int, recordStride: Int, buffers: LongArray,
                              offsets: LongArray, lengths: LongArray): Boolean {
        requireLoaded()
        require(recordCount >= 0 && recordStride > 0)
        require(buffers.size <= 32 && buffers.size == offsets.size && offsets.size == lengths.size)
        require(records.isNative && records.byteSize() >= Math.multiplyExact(recordCount.toLong(), recordStride.toLong()))
        val count = buffers.size
        val maximumBytes = maxOf(checkedArrayBytes(count, MCDRLayout.PTR), checkedArrayBytes(count, MCDRLayout.I64))
        return withScratch(maximumBytes, maxOf(MCDRLayout.PTR.byteAlignment(), MCDRLayout.I64.byteAlignment())) { temporary ->
            val handles = scratchArray(0, count, MCDRLayout.PTR, temporary, FfmEmptyAllocation.NULL)
            val starts = scratchArray(1, count, MCDRLayout.I64, temporary, FfmEmptyAllocation.NULL)
            val sizes = scratchArray(2, count, MCDRLayout.I64, temporary, FfmEmptyAllocation.NULL)
            for (index in buffers.indices) {
                require(offsets[index] >= 0 && lengths[index] > 0)
            }
            if (count != 0) handles.writeHandles(buffers, count)
            MemorySegment.copy(offsets, 0, starts, MCDRLayout.I64, 0L, count)
            MemorySegment.copy(lengths, 0, sizes, MCDRLayout.I64, 0L, count)
            ok(MH_dispatchworkgraph!!.invokeExact(ptr(ctx), ptr(program), records,
                recordCount, recordStride, handles, starts, sizes, count) as Int)
        }
    }
    /** Same as [D3D12CreateMeshPipeline], but reusing the caller-supplied `ID3D12RootSignature*` address (0 = create one). */
    /** Build a root signature from a binding layout; `meshExtras` != 0 appends b8 + t14/t15. */
    fun D3D12CreateMeshRootSignature(bindings: MemorySegment?, count: Int, meshExtras: Int, pushConstantBytes: Int = 0): Long {
        requireLoaded()
        require(count in 0..MCDRPipelineDesc.MAX_BINDINGS &&
            (count == 0 || (bindings != null && bindings.address() != 0L)))
        require(pushConstantBytes in 0..128 && pushConstantBytes % 4 == 0)
        val handle = MH_meshrootsigconstants!!
        val ptr = bindings ?: MemorySegment.NULL
        return handle.invokeExact(ptr, count, meshExtras, pushConstantBytes) as Long
    }
    /** Same, from a JVM (type, reg) list: type 0=CBV 1=SRV+sampler 2=SRV, reg = b#/t#. */
    fun D3D12CreateMeshRootSignature(bindings: List<Pair<Int, Int>>, meshExtras: Int = 1, pushConstantBytes: Int = 0): Long {
        requireLoaded()
        require(pushConstantBytes in 0..128 && pushConstantBytes % 4 == 0)
        val handle = MH_meshrootsigconstants!!
        if (bindings.isEmpty()) {
            return handle.invokeExact(MemorySegment.NULL, 0, meshExtras, pushConstantBytes) as Long
        }
        Arena.ofConfined().use { arena ->
            val segment = arena.allocateBindingPairs(bindings)
            return handle.invokeExact(segment, bindings.size, meshExtras, pushConstantBytes) as Long
        }
    }
    /** Release a root signature from [D3D12CreateMeshRootSignature]; 0 is safe. */
    fun D3D12ReleaseRootSignature(handle: Long) {
        if (handle == 0L) return
        MH_meshrootsigrelease?.invokeExact(handle)
    }
    fun D3D12CreateMeshPipelineWithRootSignature(desc: MCDRMeshPipelineDesc, rootSignature: Long, pushConstantBytes: Int = 0): Long {
        requireLoaded()
        require(pushConstantBytes in 0..128 && pushConstantBytes % 4 == 0)
        val handle = MH_createmeshrootconstants!!
        Arena.ofConfined().use { arena ->
            val packed = desc.pack(arena)
            return addr(handle.invokeExact(packed, rootSignature, pushConstantBytes) as MemorySegment)
        }
    }
    /** `DispatchMesh(x,y,z)`; needs a mesh pipeline bound and an open render pass. */
    fun D3D12DispatchMesh(ctx: Long, x: Int, y: Int, z: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_dispatchmesh!!.invokeExact(ptr(ctx), x, y, z) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /**
     * One `DispatchMesh(meshletCount)` for a whole batch. Binding contract (`meshExtras = 1`):
     * b8 = [globals] (256-aligned, first dword = meshletCount), t14 vertex pool (28 B/vertex),
     * t15 section table (32 B), t16 meshlet table (32 B) — all RAW SRVs, no index buffer.
     */
    fun D3D12MeshDrawMeshlets(ctx: Long, vertexBuffer: Long, vertexOffset: Long, sections: Long,
                              sectionsOffset: Long, sectionsLength: Long, meshlets: Long, meshletsOffset: Long,
                              meshletsLength: Long, globals: Long, globalsOffset: Long,
                              meshletCount: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_meshdrawmeshlets!!.invokeExact(
                ptr(ctx), ptr(vertexBuffer), vertexOffset, ptr(sections), sectionsOffset, sectionsLength,
                ptr(meshlets), meshletsOffset, meshletsLength, ptr(globals), globalsOffset, meshletCount
            ) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Build the compute PSO from `cs_6_x` DXIL; 0 on failure. */
    fun D3D12CreateComputePipeline(dxil: ByteArray): Long {
        requireLoaded()
        require(dxil.isNotEmpty())
        val handle = MH_createcomputepipeline ?: return 0L
        Arena.ofConfined().use { arena ->
            val src = arena.allocateBytes(dxil)
            return addr(handle.invokeExact(src, dxil.size) as MemorySegment)
        }
    }

    /**
     * `Dispatch(x,y,z)` on the open DIRECT list. [uavTexture] must carry `USAGE_STORAGE`(32);
     * native brackets it with COMMON -> UNORDERED_ACCESS -> COMMON, so the caller tracks no state.
     * @param constants 0..8 dwords for b0
     */
    fun D3D12DispatchCompute(ctx: Long, pipeline: Long, uavTexture: Long, constants: IntArray,
                             x: Int, y: Int, z: Int): Boolean {
        requireLoaded()
        val handle = MH_dispatchcompute ?: return false
        return withComputeConstants(constants) { encoded, count ->
            ok(handle.invokeExact(ptr(ctx), ptr(pipeline), ptr(uavTexture), encoded, count, x, y, z) as Int)
        }
    }

    /** NUL-terminated UTF-8 copy in `arena`; never called with null. */
    /**
     * SRI compute PSO; root signature is fixed: [0] table (t0/t1 SRVs), [1] table (u0 UAV),
     * [2] root constants b0 (8 dwords). Typed UAV/SRV **must** sit in a descriptor table — as root
     * descriptors CreateComputePipelineState returns E_INVALIDARG.
     */
    fun D3D12CreateComputePipelineShadingRate(dxil: ByteArray): Long {
        requireLoaded()
        require(dxil.isNotEmpty())
        val handle = MH_createcomputepipelineshadingrate ?: return 0L
        Arena.ofConfined().use { arena ->
            val src = arena.allocateBytes(dxil)
            return addr(handle.invokeExact(src, dxil.size) as MemorySegment)
        }
    }

    /**
     * `R8_UINT` shading-rate image; the arguments are **tile counts** (ceil(pixel /
     * ShadingRateImageTileSize), NVIDIA 16). 0 on failure, including VRS tier < 2.
     */
    fun D3D12CreateShadingRateImage(tilesX: Int, tilesY: Int): Long {
        requireLoaded()
        val handle = MH_createshadingrateimage ?: return 0L
        return addr(handle.invokeExact(tilesX, tilesY) as MemorySegment)
    }

    /**
     * Regenerate the SRI image from last frame's depth (t0), motion (t1) and image (t2) into u0;
     * with no history pass the current image and clear the temporal-clamp bit (bit1 of dword 8).
     */
    fun D3D12DispatchComputeShadingRate(ctx: Long, pipeline: Long, srvDepth: Long, srvMotion: Long,
                                        srvPrevious: Long, image: Long, constants: IntArray,
                                        x: Int, y: Int, z: Int): Boolean {
        requireLoaded()
        val handle = MH_dispatchcomputeshadingrate ?: return false
        return withComputeConstants(constants) { encoded, count ->
            ok(handle.invokeExact(ptr(ctx), ptr(pipeline), ptr(srvDepth), ptr(srvMotion),
                ptr(srvPrevious), ptr(image), encoded, count, x, y, z) as Int)
        }
    }

    /** Generic 3xSRV + 1xUAV + b0(8 int) compute pass — the SRI signature, same native implementation. */
    fun D3D12CreateComputePipelineTexture3(dxil: ByteArray): Long {
        requireLoaded()
        require(dxil.isNotEmpty())
        val handle = MH_createtexture3 ?: return 0L
        Arena.ofConfined().use { arena ->
            val src = arena.allocateBytes(dxil)
            return addr(handle.invokeExact(src, dxil.size) as MemorySegment)
        }
    }

    /** 1 = dispatched. */
    fun D3D12DispatchComputeTexture3(ctx: Long, pipeline: Long, srv0: Long, srv1: Long, srv2: Long,
                                     image: Long, constants: IntArray, x: Int, y: Int, z: Int): Int {
        requireLoaded()
        val handle = MH_dispatchtexture3 ?: return Int.MIN_VALUE
        return withComputeConstants(constants) { encoded, count ->
            handle.invokeExact(ptr(ctx), ptr(pipeline), ptr(srv0), ptr(srv1), ptr(srv2),
                ptr(image), encoded, count, x, y, z) as Int
        }
    }

    /** Attach the SRI image to the open list (`image == 0L` detaches); native moves it COMMON -> SHADING_RATE_SOURCE. */
    fun D3D12SetShadingRateImage(ctx: Long, image: Long): Boolean {
        requireLoaded()
        val handle = MH_setshadingrateimage ?: return false
        return ok(handle.invokeExact(ptr(ctx), ptr(image)) as Int)
    }

    private fun cstringUtf8(arena: Arena, s: String): MemorySegment {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        val seg = arena.allocate(bytes.size + 1L)
        MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0, bytes.size)
        seg.set(ValueLayout.JAVA_BYTE, bytes.size.toLong(), 0.toByte())
        return seg
    }
    /** DXGI swapchain for a native HWND; 0 on failure. */
    fun D3D12CreateSurface(hwnd: Long): Long {
        requireLoaded()
        try {
            return addr(MH_createsurface!!.invokeExact(hwnd) as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** PresentMode ordinals (IMMEDIATE=0 MAILBOX=1 FIFO=2 FIFO_RELAXED=3); DXGI FLIP supports all but MAILBOX. */
    fun D3D12SurfacePresentModes(): IntArray {
        requireLoaded()
        try {
            val total = MH_surfacepresentmodes!!.invokeExact(MemorySegment.NULL, 0) as Int
            if (total <= 0) {
                return IntArray(0)
            }
            return withScratch(checkedArrayBytes(total, MCDRLayout.I32), MCDRLayout.I32.byteAlignment()) { temporary ->
                val buf = scratchArray(0, total, MCDRLayout.I32, temporary)
                val written = MH_surfacepresentmodes.invokeExact(buf, total) as Int
                val count = minOf(total, written.coerceAtLeast(0))
                val out = IntArray(count)
                for (index in 0 until count) {
                    out[index] = buf.get(MCDRLayout.I32, index * 4L)
                }
                out
            }
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** ResizeBuffers to width x height with the given present mode. */
    /** Real exclusive fullscreen; false keeps the composited picture. */
    fun D3D12SetExclusiveFullscreen(surface: Long, on: Boolean): Boolean {
        requireLoaded()
        try {
            return ok(MH_setexclusivefullscreen!!.invokeExact(ptr(surface), if (on) 1 else 0) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12ConfigureSurface(surface: Long, width: Int, height: Int, presentMode: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_configuresurface!!.invokeExact(ptr(surface), width, height, presentMode) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Acquire the next back buffer. */
    fun D3D12AcquireSurface(surface: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_acquiresurface!!.invokeExact(ptr(surface)) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Copy `texture` into the acquired back buffer on the open list. */
    fun D3D12BlitSurface(ctx: Long, surface: Long, texture: Long) {
        requireLoaded()
        try {
            MH_blitsurface!!.invokeExact(ptr(ctx), ptr(surface), ptr(texture))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12PresentSurface(surface: Long) {
        requireLoaded()
        try {
            MH_presentsurface!!.invokeExact(ptr(surface))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Raw `ID3D12Resource*` of the acquired back buffer (deliberately not a cached `Dx12Object*`). */
    fun D3D12GetBackBufferHandle(surface: Long): Long {
        requireLoaded()
        try {
            return MH_getbackbufferhandle!!.invokeExact(ptr(surface)) as Long
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Whether the last present reported a suboptimal status. */
    fun D3D12IsSurfaceSuboptimal(surface: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_issurfacesuboptimal!!.invokeExact(ptr(surface)) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** 3x3 sampled pixels as int[36] (9 px x RGBA); null on failure. Diagnostic. */
    fun D3D12ReadbackTexturePixels(texHandle: Long): IntArray? {
        return readback36(MH_readbacktexturepixels, texHandle, "dx12ReadbackTexturePixels")
    }
    /**
     * Readback with the **real** current state. The stateless variant assumes COMMON, which only
     * holds for textures the GPU never wrote: a DLSS output stops in COPY_SOURCE or
     * UNORDERED_ACCESS, and a COMMON barrier from there is invalid — it read back as zeros.
     * @param fromState must come from [D3D12DlssOutputState]; it is restored afterwards.
     */
    fun D3D12ReadbackTexturePixelsIn(texHandle: Long, fromState: Int): IntArray? {
        requireLoaded()
        val handle = MH_readbacktexturepixelsin ?: return null
        val count = 36
        return withScratch(checkedArrayBytes(count, MCDRLayout.I32), MCDRLayout.I32.byteAlignment()) { temporary ->
            val buf = scratchArray(0, count, MCDRLayout.I32, temporary)
            try {
                val rc = handle.invokeExact(ptr(texHandle), fromState, buf) as Int
                if (rc == 0) return@withScratch null
                IntArray(count) { index -> buf.getAtIndex(MCDRLayout.I32, index.toLong()) }
            } catch (t: Throwable) {
                throw unexpected(t)
            }
        }
    }
    /** State the DLSS output stopped in at the end of last frame; 0 = no handover this frame, do not sample. */
    fun D3D12DlssOutputState(): Int {
        requireLoaded()
        val handle = MH_dlssoutputstate ?: return 0
        return try {
            handle.invokeExact() as Int
        } catch (t: Throwable) {
            0
        }
    }
    private fun readback36(handle: MethodHandle?, obj: Long, what: String): IntArray? {
        requireLoaded()
        val count = 36
        return withScratch(checkedArrayBytes(count, MCDRLayout.I32), MCDRLayout.I32.byteAlignment()) { temporary ->
            val buf = scratchArray(0, count, MCDRLayout.I32, temporary)
            try {
                val rc = handle!!.invokeExact(ptr(obj), buf) as Int
                if (rc == 0) return@withScratch null
                IntArray(count) { index -> buf.getAtIndex(MCDRLayout.I32, index.toLong()) }
            } catch (t: Throwable) {
                throw unexpected(t)
            }
        }
    }
    fun D3D12DestroySurface(surface: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_destroysurface!!.invokeExact(ptr(surface)) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    internal fun D3D12SetRasterMotionTarget(ctx: Long, color: Long, depth: Long, motion: Long) {
        requireLoaded()
        val result = MH_setrastermotiontarget!!.invokeExact(ptr(ctx), ptr(color), ptr(depth), ptr(motion)) as Int
        check(result == 1) { "Raster motion attachment failed: ${D3D12LastError()}" }
    }

    /** `hasDepth` selects the with/without-depth PSO variant. */
    fun D3D12SetPipeline(ctx: Long, pipeline: Long, hasDepth: Boolean): Boolean {
        requireLoaded()
        try {
            return ok(MH_setpipeline!!.invokeExact(ptr(ctx), ptr(pipeline), if (hasDepth) 1 else 0) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Scissor rect on the open pass. */
    fun D3D12SetScissor(ctx: Long, x: Int, y: Int, width: Int, height: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_setscissor!!.invokeExact(ptr(ctx), x, y, width, height) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** 1 = set, 0 = failed. */
    fun D3D12SetViewport(ctx: Long, x: Int, y: Int, width: Int, height: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_setviewport!!.invokeExact(ptr(ctx), x, y, width, height) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** [slot] 0..15. */
    internal fun D3D12SetVertexBufferRangeV1(ctx: Long, slot: Int, buffer: Long,
        offset: Long, length: Long, stride: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_setvertexbufferrangev1!!.invokeExact(ptr(ctx), slot, ptr(buffer), offset, length, stride) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** `indexType` 0=SHORT(R16_UINT) 1=INT(R32_UINT). */
    fun D3D12SetIndexBuffer(ctx: Long, buffer: Long, indexType: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_setindexbuffer!!.invokeExact(ptr(ctx), ptr(buffer), indexType) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Write the core's descriptors into this frame's transient heap and bind root table 0. Parallel arrays, one entry per binding: 0=CBV 1=SRV(texture view) 2=SRV(texel buffer). */
    fun D3D12PushDescriptors(ctx: Long, types: IntArray?, buffers: LongArray?,
                             offsets: LongArray?, lengths: LongArray?, texelFormats: IntArray?, views: LongArray?,
                             samplers: LongArray? = null): Boolean {
        requireLoaded()
        val count = if (types == null) 0 else types.size
        if (count == 0) {
            return true
        }
        val stride = MCDRLayout.BINDING_SLOT.byteSize()
        return withScratch(checkedArrayBytes(count, MCDRLayout.BINDING_SLOT), MCDRLayout.BINDING_SLOT.byteAlignment()) { temporary ->
            val slots = scratchArray(0, count, MCDRLayout.BINDING_SLOT, temporary, FfmEmptyAllocation.NON_NULL)
            for (index in 0 until count) {
                val base = index * stride
                slots.set(MCDRLayout.I32, base, types!![index])
                slots.set(MCDRLayout.I32, base + MCDRLayout.BINDING_SLOT_TEXEL_FORMAT, if (texelFormats == null || index >= texelFormats.size) 0 else texelFormats[index])
                slots.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_BUFFER, ptr(if (buffers == null || index >= buffers.size) 0L else buffers[index]))
                slots.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_VIEW, ptr(if (views == null || index >= views.size) 0L else views[index]))
                slots.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_SAMPLER, ptr(if (samplers == null || index >= samplers.size) 0L else samplers[index]))
                slots.set(MCDRLayout.I64, base + MCDRLayout.BINDING_SLOT_OFFSET, if (offsets == null || index >= offsets.size) 0L else offsets[index])
                slots.set(MCDRLayout.I64, base + MCDRLayout.BINDING_SLOT_LENGTH, if (lengths == null || index >= lengths.size) 0L else lengths[index])
            }
            try {
                ok(MH_pushdescriptors!!.invokeExact(ptr(ctx), slots, count) as Int)
            } catch (t: Throwable) {
                throw unexpected(t)
            }
        }
    }
    /** DrawIndexedInstanced on the open pass. */
    fun D3D12DrawIndexed(ctx: Long, indexCount: Int, instanceCount: Int,
                         firstIndex: Int, baseVertex: Int, firstInstance: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_drawindexed!!.invokeExact(ptr(ctx), indexCount, instanceCount,
                firstIndex, baseVertex, firstInstance) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun drawInts(slot: Int, values: IntArray, count: Int, temporary: Arena?): MemorySegment {
        require(count >= 0 && count <= values.size)
        val encoded = scratch(slot, checkedArrayBytes(count, MCDRLayout.I32).coerceAtLeast(4L),
            temporary, MCDRLayout.I32.byteAlignment())
        MemorySegment.copy(values, 0, encoded, MCDRLayout.I32, 0, count)
        return encoded
    }

    fun D3D12MultiDrawIndexedPacked(ctx: Long, parameters: IntArray, instanceCount: Int,
                                    firstInstance: Int, drawCount: Int): Boolean {
        requireLoaded()
        require(drawCount >= 0 && drawCount <= parameters.size / 3)
        val parameterCount = Math.multiplyExact(drawCount, 3)
        return withScratch(checkedArrayBytes(parameterCount, MCDRLayout.I32), MCDRLayout.I32.byteAlignment()) { temporary ->
            ok(MH_multiDrawIndexedPacked!!.invokeExact(ptr(ctx), drawInts(0, parameters, parameterCount, temporary),
                instanceCount, firstInstance, drawCount) as Int)
        }
    }

    fun D3D12MultiDrawIndexedSeparate(ctx: Long, firstIndices: IntArray, indexCounts: IntArray,
                                      baseVertices: IntArray, instanceCount: Int,
                                      firstInstance: Int, drawCount: Int): Boolean {
        requireLoaded()
        return withScratch(checkedArrayBytes(drawCount, MCDRLayout.I32), MCDRLayout.I32.byteAlignment()) { temporary ->
            ok(MH_multiDrawIndexedSeparate!!.invokeExact(ptr(ctx), drawInts(0, firstIndices, drawCount, temporary),
                drawInts(1, indexCounts, drawCount, temporary), drawInts(2, baseVertices, drawCount, temporary),
                instanceCount, firstInstance, drawCount) as Int)
        }
    }

    fun D3D12MultiDrawPacked(ctx: Long, parameters: IntArray, instanceCount: Int,
                             firstInstance: Int, drawCount: Int): Boolean {
        requireLoaded()
        require(drawCount >= 0 && drawCount <= parameters.size / 2)
        val parameterCount = Math.multiplyExact(drawCount, 2)
        return withScratch(checkedArrayBytes(parameterCount, MCDRLayout.I32), MCDRLayout.I32.byteAlignment()) { temporary ->
            ok(MH_multiDrawPacked!!.invokeExact(ptr(ctx), drawInts(0, parameters, parameterCount, temporary),
                instanceCount, firstInstance, drawCount) as Int)
        }
    }

    fun D3D12MultiDrawSeparate(ctx: Long, firstVertices: IntArray, vertexCounts: IntArray,
                               drawCount: Int): Boolean {
        requireLoaded()
        return withScratch(checkedArrayBytes(drawCount, MCDRLayout.I32), MCDRLayout.I32.byteAlignment()) { temporary ->
            ok(MH_multiDrawSeparate!!.invokeExact(ptr(ctx), drawInts(0, firstVertices, drawCount, temporary),
                drawInts(1, vertexCounts, drawCount, temporary), drawCount) as Int)
        }
    }

    fun D3D12MultiDrawBound(ctx: Long, indexed: Boolean, parameters: IntArray, instanceCount: Int,
        firstInstance: Int, drawCount: Int, types: IntArray, buffers: LongArray, offsets: LongArray,
        lengths: LongArray, texelFormats: IntArray, views: LongArray, samplers: LongArray, overrideIndices: IntArray,
        overrideBuffers: LongArray, overrideOffsets: LongArray, overrideLengths: LongArray): Boolean {
        requireLoaded()
        require(drawCount >= 0 && drawCount <= parameters.size / 3)
        if (drawCount == 0) return true
        val count = types.size
        require(buffers.size >= count && offsets.size >= count && lengths.size >= count &&
            texelFormats.size >= count && views.size >= count && samplers.size >= count)
        require(overrideIndices.all { it in 0 until count && (types[it] == 0 || types[it] == 2) })
        val overrideEntries = Math.multiplyExact(drawCount, overrideIndices.size)
        require(overrideBuffers.size >= overrideEntries && overrideOffsets.size >= overrideEntries &&
            overrideLengths.size >= overrideEntries)
        val stride = MCDRLayout.BINDING_SLOT.byteSize()
        val drawParameterCount = Math.multiplyExact(drawCount, 3)
        val maximumBytes = maxOf(
            maxOf(checkedArrayBytes(drawParameterCount, MCDRLayout.I32), checkedArrayBytes(count, MCDRLayout.BINDING_SLOT)),
            maxOf(checkedArrayBytes(overrideIndices.size, MCDRLayout.I32), checkedArrayBytes(overrideEntries, MCDRLayout.BINDING_SLOT)))
        return withScratch(maximumBytes, maxOf(MCDRLayout.I32.byteAlignment(), MCDRLayout.BINDING_SLOT.byteAlignment())) { temporary ->
            val draws = drawInts(0, parameters, drawParameterCount, temporary)
            val shared = scratchArray(1, count, MCDRLayout.BINDING_SLOT, temporary, FfmEmptyAllocation.NON_NULL)
            for (index in 0 until count) {
                val base = index * stride
                shared.set(MCDRLayout.I32, base + MCDRLayout.BINDING_SLOT_TYPE, types[index])
                shared.set(MCDRLayout.I32, base + MCDRLayout.BINDING_SLOT_TEXEL_FORMAT, texelFormats[index])
                shared.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_BUFFER, ptr(buffers[index]))
                shared.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_VIEW, ptr(views[index]))
                shared.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_SAMPLER, ptr(samplers[index]))
                shared.set(MCDRLayout.I64, base + MCDRLayout.BINDING_SLOT_OFFSET, offsets[index])
                shared.set(MCDRLayout.I64, base + MCDRLayout.BINDING_SLOT_LENGTH, lengths[index])
            }
            val indices = drawInts(2, overrideIndices, overrideIndices.size, temporary)
            val bindings = scratchArray(3, overrideEntries, MCDRLayout.BINDING_SLOT, temporary, FfmEmptyAllocation.NON_NULL)
            for (index in 0 until overrideEntries) {
                val source = overrideIndices[index % overrideIndices.size]
                val base = index * stride
                bindings.set(MCDRLayout.I32, base + MCDRLayout.BINDING_SLOT_TYPE, types[source])
                bindings.set(MCDRLayout.I32, base + MCDRLayout.BINDING_SLOT_TEXEL_FORMAT, texelFormats[source])
                bindings.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_BUFFER, ptr(overrideBuffers[index]))
                bindings.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_VIEW, MemorySegment.NULL)
                bindings.set(MCDRLayout.PTR, base + MCDRLayout.BINDING_SLOT_SAMPLER, MemorySegment.NULL)
                bindings.set(MCDRLayout.I64, base + MCDRLayout.BINDING_SLOT_OFFSET, overrideOffsets[index])
                bindings.set(MCDRLayout.I64, base + MCDRLayout.BINDING_SLOT_LENGTH, overrideLengths[index])
            }
            ok(MH_multiDrawBound!!.invokeExact(ptr(ctx), if (indexed) 1 else 0, draws,
                instanceCount, firstInstance, drawCount, shared, count, indices, overrideIndices.size,
                bindings) as Int)
        }
    }
    /** DrawInstanced on the open pass. */
    fun D3D12Draw(ctx: Long, vertexCount: Int, instanceCount: Int,
                  firstVertex: Int, firstInstance: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_draw!!.invokeExact(ptr(ctx), vertexCount, instanceCount,
                firstVertex, firstInstance) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** ExecuteIndirect (DrawIndexedInstanced) with the given command buffer. */
    fun D3D12DrawIndexedIndirect(ctx: Long, commands: Long, offset: Long, drawCount: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_drawindexedindirect!!.invokeExact(ptr(ctx), ptr(commands), offset, drawCount) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** ExecuteIndirect (DrawInstanced) with the given command buffer. */
    fun D3D12DrawIndirect(ctx: Long, commands: Long, offset: Long, drawCount: Int): Boolean {
        requireLoaded()
        try {
            return ok(MH_drawindirect!!.invokeExact(ptr(ctx), ptr(commands), offset, drawCount) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** ID3D12Fence + monitor thread; 0 on failure. */
    fun D3D12AsyncFenceCreate(): Long {
        requireLoaded()
        try {
            return addr(MH_asyncfencecreate!!.invokeExact() as MemorySegment)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    fun D3D12AsyncFenceDestroy(mgr: Long) {
        requireLoaded()
        try {
            MH_asyncfencedestroy!!.invokeExact(ptr(mgr))
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** queue->Signal(fence, value). */
    fun AsyncFenceSignal(mgr: Long, value: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_asyncfencesignal!!.invokeExact(ptr(mgr), value) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Block until `value`; `timeoutMs == 0` waits forever. */
    fun AsyncFenceWait(mgr: Long, value: Long, timeoutMs: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_asyncfencewait!!.invokeExact(ptr(mgr), value, timeoutMs) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Non-blocking. */
    fun D3D12AsyncFenceIsComplete(mgr: Long, value: Long): Boolean {
        requireLoaded()
        try {
            return ok(MH_asyncfenceiscomplete!!.invokeExact(ptr(mgr), value) as Int)
        } catch (t: Throwable) {
            throw unexpected(t)
        }
    }
    /** Fires once when the fence reaches `value`, then releases the handle; `timeoutMs == 0` = no timeout, and the callback runs outside the registry lock. */
    fun AsyncFenceRegisterCallback(mgr: Long, value: Long,
                                   callback: D3D12FenceCallback?, timeoutMs: Long): Boolean {
        requireLoaded()
        if (callback == null) {
            return false
        }
        val handle = NEXT_CALLBACK_HANDLE.getAndIncrement()
        CALLBACKS.put(handle, CallbackEntry(callback))
        try {
            val accepted = ok(MH_asyncfenceregistercallback!!.invokeExact(
                ptr(mgr), value, FENCE_STUB!!, handle.toLong(), timeoutMs) as Int)
            if (!accepted) {
                CALLBACKS.remove(handle)
            }
            return accepted
        } catch (t: Throwable) {
            CALLBACKS.remove(handle)
            throw unexpected(t)
        }
    }
    private val CALLBACKS = ConcurrentHashMap<Int, CallbackEntry>()
    private val NEXT_CALLBACK_HANDLE = AtomicInteger(1)
    private class CallbackEntry(val callback: D3D12FenceCallback) {
        val fired = AtomicBoolean()
    }
    /** Upcall target: **never let an exception escape** — that terminates the JVM abruptly. */
    @JvmStatic
    private fun onFenceComplete(userHandle: Long, value: Long, completed: Int) {
        try {
            val handle = userHandle.toInt()
            val entry = CALLBACKS.get(handle) ?: return
            if (completed != 0 && !entry.fired.compareAndSet(false, true)) {
                return
            }
            if (completed != 0) {
                CALLBACKS.remove(handle)
            }
            entry.callback.onFenceComplete(value, completed != 0)
        } catch (t: Throwable) {
            IllusionLogger.warnMessage("fence callback failed: ${t}")
        }
    }




    private fun bindFenceStub() {
        try {
            val target = MethodHandles.lookup().findStatic(MCDR_ABI::class.java, "onFenceComplete",
                MethodType.methodType(Void.TYPE, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType))
            FENCE_STUB = LINKER.upcallStub(target, fdv(MCDRLayout.I64, MCDRLayout.I64, MCDRLayout.I32), ARENA)
        } catch (e: ReflectiveOperationException) {
            throw IllegalStateException("cannot resolve the fence upcall target", e)
        }
    }
    /** Binds the native fence manager and its completion callback. */

}

