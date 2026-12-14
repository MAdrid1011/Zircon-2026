import chisel3._
import chisel3.util._
import ZirconConfig.{ICacheParams, L2CacheParams}

class L2InstructionStageRequest(c: ICacheParams) extends Bundle {
    val ptw = Bool()
    val paddr = UInt(34.W)
    val uncache = Bool()
    val victimValid = Bool()
    val victimLine = UInt((34 - c.offsetBits).W)
}

class L2DataStageRequest(p: L2CacheParams) extends Bundle {
    val stream = Bool()
    val ptw = Bool()
    val paddr = UInt(34.W)
    val write = Bool()
    val uncache = Bool()
    val writeCombine = Bool()
    val burstBeats = UInt(4.W)
    val burstMask = UInt(p.lineBytes.W)
    val size = UInt(2.W)
    val data = UInt(p.lineBits.W)
    val mask = UInt(4.W)
    val victimValid = Bool()
    val victimLine = UInt((34 - p.offsetBits).W)
    val victimDirty = Bool()
    val victimOnly = Bool()
}

/** A dual-channel, three-stage, victim-biased non-inclusive L2 cache.
  *
  * ICache/ITLB own the read-only SRAM port and DCache/DTLB own the read-write
  * SRAM port. Each L1 cache has same-cycle priority over its PTW. S1 registers
  * the request and launches the SRAM read, S2 compares tags and captures the
  * selected line, and S3 responds or enters the shared refill/victim/writeback
  * engine. On a stream store hit S2 writes the selected bytes directly, while
  * S1 can launch the next store's tag lookup on the separate tag array.
  */
class L2Cache(
    val ramBackend: DualPortRamBackend = DualPortRamBackend.Vivado,
    val c: ICacheParams = ICacheParams(),
    val p: L2CacheParams = L2CacheParams(),
    val observe: Boolean = false,
    val streamEnabled: Boolean = false,
) extends Module {
    val io = IO(new L2CacheIO(c, p, observe, streamEnabled))
    require(c.lineBytes == p.lineBytes)
    if (ramBackend == DualPortRamBackend.BSG) {
        require(p.tagBits <= 25)
    }

    private def index(address: UInt): UInt = address(p.offsetBits + p.indexBits - 1, p.offsetBits)
    private def tag(address: UInt): UInt = address(33, p.offsetBits + p.indexBits)
    private def lineAddress(address: UInt): UInt = Cat(address(33, p.offsetBits), 0.U(p.offsetBits.W))
    private def plruVictim(state: UInt): UInt = Mux(
        !state(2),
        Mux(!state(1), 1.U(4.W), 2.U(4.W)),
        Mux(!state(0), 4.U(4.W), 8.U(4.W))
    )
    private def plruUpdate(state: UInt, way: UInt): UInt = Mux1H(
        way,
        Seq(
            Cat(1.U(1.W), 1.U(1.W), state(0)),
            Cat(1.U(1.W), 0.U(1.W), state(0)),
            Cat(0.U(1.W), state(1), 1.U(1.W)),
            Cat(0.U(1.W), state(1), 0.U(1.W))
        )
    )

    val engineStates = Enum(11)
    val engineIdle = engineStates(0)
    val engineVictimRead = engineStates(1)
    val engineVictimLookup = engineStates(2)
    val engineVictimSelect = engineStates(3)
    val engineWritebackCapture = engineStates(4)
    val engineWritebackSend = engineStates(5)
    val engineWritebackWait = engineStates(6)
    val engineVictimInstall = engineStates(7)
    val engineMemorySend = engineStates(8)
    val engineMemoryWait = engineStates(9)
    val engineFinish = engineStates(10)
    val engineState = RegInit(engineIdle)
    val enginePreferI = RegInit(false.B)
    val cleanIdle :: cleanRead :: cleanLookup :: cleanSend :: cleanWait :: cleanDone :: Nil = Enum(6)
    val cleanState = RegInit(cleanIdle)
    val cleanSet = RegInit(0.U(p.indexBits.W))
    val cleanWay = RegInit(0.U(log2Ceil(p.ways).W))
    val cleanPort = cleanState === cleanRead || cleanState === cleanLookup
    val cleanClear = WireDefault(false.B)
    val cleanAddress = Reg(UInt(34.W))
    val cleanData = Reg(UInt(p.lineBits.W))
    io.maintenance.done := cleanState === cleanDone
    def advanceClean(): Unit = {
        when(cleanWay === (p.ways-1).U) {
            cleanWay := 0.U
            when(cleanSet === (p.sets-1).U) { cleanState := cleanDone }
            .otherwise { cleanSet := cleanSet+1.U; cleanState := cleanRead }
        }.otherwise { cleanWay := cleanWay+1.U; cleanState := cleanRead }
    }

    val engineSourceI = Reg(Bool())
    val enginePtw = Reg(Bool())
    val enginePaddr = Reg(UInt(34.W))
    val engineWrite = Reg(Bool())
    val engineUncache = Reg(Bool())
    val engineWriteCombine = Reg(Bool())
    val engineBurstBeats = Reg(UInt(4.W))
    val engineBurstMask = Reg(UInt(p.lineBytes.W))
    val engineSize = Reg(UInt(2.W))
    val engineMask = Reg(UInt(8.W))
    val engineVictimValid = Reg(Bool())
    val engineVictimTag = Reg(UInt(p.tagBits.W))
    val engineVictimMetaSet = Reg(UInt(p.indexBits.W))
    val engineVictimTagSet = Reg(Vec(p.ways, UInt(p.indexBits.W)))
    val engineVictimDataReadSetA = Reg(Vec(p.ways, UInt(p.indexBits.W)))
    val engineVictimDataReadSetB = Reg(Vec(p.ways, UInt(p.indexBits.W)))
    val engineVictimDataWriteSet = Reg(Vec(p.ways, UInt(p.indexBits.W)))
    val engineVictimLine = Cat(engineVictimTag, engineVictimMetaSet)
    val engineVictimAddress = Cat(engineVictimLine, 0.U(p.offsetBits.W))
    val engineVictimData = Reg(UInt(p.lineBits.W))
    val engineVictimDirty = Reg(Bool())
    val engineTargetHit = Reg(Bool())
    val engineTargetWay = Reg(UInt(p.ways.W))
    val engineTargetDirty = Reg(Bool())
    val engineVictimWay = Reg(UInt(p.ways.W))
    val engineInstallWriteWay = RegInit(0.U(p.ways.W))
    val victimLookupHit = Reg(UInt(p.ways.W))
    val victimLookupValidWays = Reg(UInt(p.ways.W))
    val victimLookupDirtyWays = Reg(UInt(p.ways.W))
    val victimLookupInstructionWays = Reg(UInt(p.ways.W))
    val victimLookupProtectedWays = Reg(UInt(p.ways.W))
    val victimLookupProtectedOppositeWays = Reg(UInt(p.ways.W))
    val victimLookupPlru = Reg(UInt(3.W))
    val engineWritebackPaddr = Reg(UInt(34.W))
    val engineWritebackData = Reg(UInt(p.lineBits.W))
    val engineResponseDirty = RegInit(false.B)
    val engineResponseError = RegInit(false.B)
    val engineBackground = RegInit(false.B)

    // Clean I/D victims share one background line, so demand responses can
    // return before insertion without adding a second payload buffer.
    // The existing engine drains this buffer with the normal quota and writeback policy.
    val cleanVictimValid = RegInit(false.B)
    val cleanVictimSourceI = Reg(Bool())
    val captureInstructionVictim = Wire(Bool())
    val captureDataVictim = Wire(Bool())
    val captureRefillVictim = Wire(Bool())
    val cleanVictimLine = Reg(UInt((34 - p.offsetBits).W))
    val cleanVictimAddress = Cat(cleanVictimLine, 0.U(p.offsetBits.W))
    val cleanVictimData = Reg(UInt(p.lineBits.W))
    val cleanVictimPop = Wire(Bool())
    val cleanVictimAvailable = !cleanVictimValid || cleanVictimPop

    // Capture victim-port ownership when the maintenance engine enters the
    // lookup.  The source request remains available for policy decisions, but
    // it must not decode every I/D RAM port while the lookup is in flight.
    val engineVictimPortI = RegInit(false.B)
    val engineVictimPortD = RegInit(false.B)
    // These copies are physical timing endpoints for each wide SRAM way.
    engineVictimTagSet.foreach(dontTouch(_))
    Seq(engineVictimDataReadSetA, engineVictimDataReadSetB, engineVictimDataWriteSet)
        .foreach(_.foreach(dontTouch(_)))
    val enteringInstall = WireDefault(false.B)
    val enteringInstallWay = WireDefault(0.U(p.ways.W))
    val engineArrayWrite = RegNext(enteringInstall, false.B)
    val installTagWay = RegNext(enteringInstallWay, 0.U(p.ways.W))
    val installDataWay = RegNext(enteringInstallWay, 0.U(p.ways.W))
    val installValidWay = RegNext(enteringInstallWay, 0.U(p.ways.W))
    val installDirtyWay = RegNext(enteringInstallWay, 0.U(p.ways.W))
    val installInstructionWay = RegNext(enteringInstallWay, 0.U(p.ways.W))
    val enteringInstallSetOH = Wire(UInt(p.sets.W))
    enteringInstallSetOH := UIntToOH(engineVictimMetaSet, p.sets)
    val installSetOH = RegInit(0.U(p.sets.W))
    installSetOH := enteringInstallSetOH
    Seq(installTagWay, installDataWay, installValidWay, installDirtyWay, installInstructionWay)
        .foreach(dontTouch(_))
    val engineArrayRecovery = RegNext(engineArrayWrite, false.B)
    // Re-read the held S2 address after a victim lookup changes a synchronous RAM port.
    val iVictimPortRecovery = RegNext(engineVictimPortI, false.B)
    val dVictimPortRecovery = RegNext(engineVictimPortD, false.B)
    val iPipelineBlocked = engineArrayWrite || engineArrayRecovery ||
        engineVictimPortI || iVictimPortRecovery
    val dPipelineBlocked = engineArrayWrite || engineArrayRecovery ||
        engineVictimPortD || dVictimPortRecovery

    // ==================== Three-stage channel registers ====================
    val iS1Valid = RegInit(false.B)
    val iS1 = Reg(new L2InstructionStageRequest(c))
    val iS2Valid = RegInit(false.B)
    val iS2 = Reg(new L2InstructionStageRequest(c))
    val iS3Valid = RegInit(false.B)
    val iS3 = Reg(new L2InstructionStageRequest(c))
    val iS3Hit = RegInit(false.B)
    val iS3Way = Reg(UInt(p.ways.W))
    val iS3DirtyWays = Reg(UInt(p.ways.W))
    val iS3Started = RegInit(false.B)
    val iS3Done = RegInit(false.B)
    val iS3Result = Reg(UInt(p.lineBits.W))
    val iS3Error = RegInit(false.B)

    val dS1Valid = RegInit(false.B)
    val dS1 = Reg(new L2DataStageRequest(p))
    val dS2Valid = RegInit(false.B)
    val dS2 = Reg(new L2DataStageRequest(p))
    val dS3Valid = RegInit(false.B)
    val dS3 = Reg(new L2DataStageRequest(p))
    val dS3Hit = RegInit(false.B)
    val dS3Way = Reg(UInt(p.ways.W))
    val dS3DirtyWays = Reg(UInt(p.ways.W))
    val dS3Started = RegInit(false.B)
    val dS3Done = RegInit(false.B)
    val dS3Result = Reg(UInt(p.lineBits.W))
    val dS3ResultDirty = RegInit(false.B)
    val dS3Error = RegInit(false.B)
    // Only victim-bearing requests use these sideband payloads. Their metadata
    // can still overlap ordinary requests in the three-stage lookup pipeline.
    val iVictimData = Reg(UInt(p.lineBits.W))
    val dVictimData = Reg(UInt(p.lineBits.W))
    val iVictimPending = RegInit(false.B)
    val dVictimPending = RegInit(false.B)
    val iVictimRelease = WireDefault(false.B)
    val dVictimRelease = WireDefault(false.B)

    io.icache.response.valid := iS3Valid && iS3Done && !iS3.ptw
    def selectPteBits(line: UInt, address: UInt): UInt = Mux1H(
        VecInit.tabulate(p.lineBytes / 4)(word => address(p.offsetBits - 1, 2) === word.U),
        line.asTypeOf(Vec(p.lineBytes / 4, UInt(32.W))).map(word => Cat(word(31, 10), word(7, 0))),
    )
    val dS3SelectedDirty = dS3Hit && Mux1H(dS3Way, dS3DirtyWays.asBools)
    io.icache.response.bits.data := iS3Result
    io.icache.response.bits.error := iS3Error
    io.iptw.rsp.valid := iS3Valid && iS3Done && iS3.ptw
    io.iptw.rsp.bits.pte := Mux(
        iS3Started,
        Cat(iS3Result(31, 10), iS3Result(7, 0)),
        selectPteBits(iS3Result, iS3.paddr)
    ).asTypeOf(new Sv32Pte)
    io.iptw.rsp.bits.error := iS3Error
    io.stream.foreach { stream =>
        stream.rsp.valid := dS3Valid && dS3Done && dS3.stream
        stream.rsp.bits.data := dS3Result
        stream.rsp.bits.error := dS3Error
        stream.rsp.bits.hit := dS3Hit
    }
    io.dcache.rsp.valid := dS3Valid && dS3Done && !dS3.ptw && !dS3.stream
    io.dcache.rsp.bits.data := dS3Result
    io.dcache.rsp.bits.dirty := Mux(dS3Started, dS3ResultDirty, dS3SelectedDirty)
    io.dcache.rsp.bits.error := dS3Error
    io.dptw.rsp.valid := dS3Valid && dS3Done && dS3.ptw
    io.dptw.rsp.bits.pte := Mux(
        dS3Started,
        Cat(dS3Result(31, 10), dS3Result(7, 0)),
        selectPteBits(dS3Result, dS3.paddr)
    ).asTypeOf(new Sv32Pte)
    io.dptw.rsp.bits.error := dS3Error

    val iS3ResponseFire = io.icache.response.fire || io.iptw.rsp.fire
    val dS3ResponseFire = io.dcache.rsp.fire || io.dptw.rsp.fire || io.stream.map(_.rsp.fire).getOrElse(false.B)
    val iS3Available = !iS3Valid || iS3ResponseFire
    val dS3Available = !dS3Valid || dS3ResponseFire
    val streamStoreS2 = dS2Valid && dS2.stream && dS2.write
    // The victim engine may already have selected a line for eviction. Let it
    // finish before changing that line's contents or dirty bit. A slow I hit
    // in S3 similarly owns its snapshot until its engine operation completes.
    val storeEngineFree = engineState === engineIdle && !(iS3Valid && !iS3Done)
    val iS2SameSet = iS2Valid && index(iS2.paddr) === index(dS2.paddr)
    val iS1SameSet = iS1Valid && index(iS1.paddr) === index(dS2.paddr)
    // Give an I lookup already in S2 the older view, then alternate with a
    // conflicting I lookup waiting in S1. Do not rely on macro read-during-write.
    val iLookupOwed = RegInit(false.B)
    val storeTurn = storeEngineFree && !(iLookupOwed && iS1SameSet)
    val holdIS1 = streamStoreS2 && dS3Available && !dPipelineBlocked && storeTurn && iS1SameSet
    val streamStoreHit = Wire(Bool())
    val iS2Advance = iS2Valid && iS3Available && !iPipelineBlocked
    val dS2Advance = dS2Valid && dS3Available && !dPipelineBlocked &&
        (!streamStoreS2 || (storeTurn && !iS2SameSet))
    val iS2Available = !iS2Valid || iS2Advance
    val dS2Available = !dS2Valid || dS2Advance
    val iS1Advance = iS1Valid && iS2Available && !iPipelineBlocked && !holdIS1
    // A following store only needs tags. A following load needs the data read
    // address on port B, so keep it in S1 until the masked write has finished.
    val dS1Advance = dS1Valid && dS2Available && !dPipelineBlocked &&
        (!streamStoreHit || (dS1.stream && dS1.write))
    when(holdIS1 && dS2Advance) { iLookupOwed := true.B }
        .elsewhen(iS1Advance) { iLookupOwed := false.B }
    val iS1Available = !iS1Valid || iS1Advance
    val dS1Available = !dS1Valid || dS1Advance

    val iPtwDeferred = RegInit(false.B)
    val dPtwDeferred = RegInit(false.B)
    val iPtwPriority = iPtwDeferred && io.iptw.req.valid
    val dPtwPriority = dPtwDeferred && io.dptw.req.valid
    io.icache.request.ready := iS1Available && !iPtwPriority && !io.maintenance.request &&
        (!io.icache.request.bits.victimValid || !iVictimPending)
    io.iptw.req.ready := iS1Available && (iPtwPriority || !io.icache.request.valid) && !io.maintenance.request
    // Among non-PTW requests, alternate a continuously demanding stream and DCache.
    val streamWants = io.stream.map(_.req.valid).getOrElse(false.B)
    val preferStream = RegInit(false.B)
    val dCacheWants = io.dcache.req.valid && (!io.dcache.req.bits.victimValid || !dVictimPending)
    val grantStream = streamWants && !dPtwPriority && (preferStream || !dCacheWants)
    io.stream.foreach(_.req.ready := dS1Available && grantStream && !io.maintenance.request)
    val takeStream = io.stream.map(_.req.fire).getOrElse(false.B)
    when(takeStream) { preferStream := false.B }
        .elsewhen(io.dcache.req.fire) { preferStream := true.B }
    io.dcache.req.ready := dS1Available && !grantStream && !dPtwPriority && !io.maintenance.request &&
        (!io.dcache.req.bits.victimValid || !dVictimPending)
    io.dptw.req.ready := dS1Available && !grantStream && (dPtwPriority || !io.dcache.req.valid) && !io.maintenance.request

    when(!io.iptw.req.valid || io.iptw.req.fire) {
        iPtwDeferred := false.B
    }.elsewhen(io.icache.request.fire) {
        iPtwDeferred := true.B
    }
    when(!io.dptw.req.valid || io.dptw.req.fire) {
        dPtwDeferred := false.B
    }.elsewhen(io.dcache.req.fire || takeStream) {
        dPtwDeferred := true.B
    }

    val iInputFire = io.icache.request.fire || io.iptw.req.fire
    val iInput = WireDefault(0.U.asTypeOf(new L2InstructionStageRequest(c)))
    when(io.icache.request.fire) {
        iInput.ptw := false.B
        iInput.paddr := io.icache.request.bits.paddr
        iInput.uncache := io.icache.request.bits.uncache
        iInput.victimValid := io.icache.request.bits.victimValid
        iInput.victimLine := io.icache.request.bits.victimLine
    }.elsewhen(io.iptw.req.fire) {
        iInput.ptw := true.B
        iInput.paddr := io.iptw.req.bits.paddr
    }
    val dInputFire = io.dcache.req.fire || io.dptw.req.fire || takeStream
    val dInput = WireDefault(0.U.asTypeOf(new L2DataStageRequest(p)))
    when(io.dcache.req.fire) {
        dInput.ptw := false.B
        dInput.paddr := io.dcache.req.bits.paddr
        dInput.write := io.dcache.req.bits.write
        dInput.uncache := io.dcache.req.bits.uncache
        dInput.writeCombine := io.dcache.req.bits.writeCombine
        dInput.burstBeats := io.dcache.req.bits.burstBeats
        dInput.burstMask := io.dcache.req.bits.burstMask
        dInput.size := io.dcache.req.bits.size
        dInput.data := io.dcache.req.bits.data
        dInput.mask := io.dcache.req.bits.mask
        dInput.victimValid := io.dcache.req.bits.victimValid
        dInput.victimLine := io.dcache.req.bits.victimLine
        dInput.victimDirty := io.dcache.req.bits.victimDirty
        dInput.victimOnly := io.dcache.req.bits.victimOnly
    }.elsewhen(io.dptw.req.fire) {
        dInput.ptw := true.B
        dInput.paddr := io.dptw.req.bits.paddr
        dInput.size := 2.U
    }
    io.stream.foreach { port =>
        when(port.req.fire) {
            assert(!port.req.bits.paddr(p.offsetBits-1,0).orR)
            dInput.stream := true.B
            dInput.paddr := port.req.bits.paddr
            dInput.write := port.req.bits.write
            dInput.size := 2.U
            dInput.data := port.req.bits.data
            dInput.burstMask := port.req.bits.byteMask
        }
    }
    when(io.icache.request.fire && io.icache.request.bits.victimValid) {
        assert(!iVictimPending)
        iVictimData := io.icache.request.bits.victimData
        iVictimPending := true.B
    }
    when(io.dcache.req.fire && io.dcache.req.bits.victimValid) {
        assert(!dVictimPending)
        dVictimData := io.dcache.req.bits.victimData
        dVictimPending := true.B
    }

    when(iS1Advance) {
        iS1Valid := false.B
    }
    when(iInputFire) {
        iS1Valid := true.B
        iS1 := iInput
    }
    when(dS1Advance) {
        dS1Valid := false.B
    }
    when(dInputFire) {
        dS1Valid := true.B
        dS1 := dInput
    }
    when(iS2Advance) {
        iS2Valid := false.B
    }
    when(iS1Advance) {
        iS2Valid := true.B
        iS2 := iS1
    }
    when(dS2Advance) {
        dS2Valid := false.B
    }
    when(dS1Advance) {
        dS2Valid := true.B
        dS2 := dS1
    }

    // ==================== Dual-port Tag/Data lookup ====================
    val tagTab = VecInit.fill(p.ways)(
        Module(new DualPortMaskedRam(
            p.sets, 1, p.tagBits, ramBackend, readWritePort = 1,
            writeCycleReadUnused = true)).io
    )
    val dataTab = VecInit.fill(p.ways)(
        Module(new StripedDualPortMaskedRam(
            p.sets, p.lineBytes, 8, p.lineBytes / 8, ramBackend, readWritePort = 1,
            fullWriteOnly = !streamEnabled, writeCycleReadUnused = !streamEnabled,
            pipelinedWriteAddress = streamEnabled)).io
    )
    // Maintenance reads the same bit arrays through its own narrow address
    // selection, without a maintenance mux before demand hit/consume logic.
    val validTab = VecInit.fill(p.ways)(Module(new AsyncRegRam(Bool(), p.sets, 2, 4, Some(false.B))).io)
    val dirtyTab = VecInit.fill(p.ways)(Module(new AsyncRegRam(Bool(), p.sets, 1, 4, Some(false.B))).io)
    val instructionBits = RegInit(VecInit.fill(p.ways)(0.U(p.sets.W)))
    val plruTab = Module(new AsyncRegRam(UInt(3.W), p.sets, 1, 3, Some(0.U(3.W)))).io

    val iReadRecovery = iS2Valid && (iVictimPortRecovery || engineArrayRecovery)
    val dReadRecovery = dS2Valid && (dVictimPortRecovery || engineArrayRecovery)
    val iReadIndex = Mux(iReadRecovery, index(iS2.paddr), index(iS1.paddr))
    val dReadIndex = Mux(dReadRecovery, index(dS2.paddr), index(dS1.paddr))
    val iReadEnable = iReadRecovery || iS1Advance
    val dReadEnable = dReadRecovery || dS1Advance
    val iMetaSet = Mux(engineVictimPortI, engineVictimMetaSet, index(iS2.paddr))
    val dMetaSet = Mux(engineVictimPortD, engineVictimMetaSet, index(dS2.paddr))

    val iTags = VecInit(tagTab.map(_.douta))
    val iLines = VecInit(dataTab.map(_.douta))
    val dTags = VecInit(tagTab.map(_.doutb))
    val dLines = VecInit(dataTab.map(_.doutb))
    val iValidWays = VecInit(validTab.map(_.rdata(0))).asUInt
    val dValidWays = VecInit(validTab.map(_.rdata(1))).asUInt
    val iDirtyWays = VecInit(dirtyTab.map(_.rdata(0))).asUInt
    val dDirtyWays = VecInit(dirtyTab.map(_.rdata(1))).asUInt
    val cleanValidWays = VecInit(validTab.map(_.rdata(3))).asUInt
    val cleanDirtyWays = VecInit(dirtyTab.map(_.rdata(3))).asUInt
    val iInstructionWays = VecInit(instructionBits.map(_(iMetaSet))).asUInt
    val dInstructionWays = VecInit(instructionBits.map(_(dMetaSet))).asUInt
    val iHit = VecInit((0 until p.ways).map(way => iValidWays(way) && iTags(way) === tag(iS2.paddr))).asUInt
    val dHit = VecInit((0 until p.ways).map(way => dValidWays(way) && dTags(way) === tag(dS2.paddr))).asUInt
    val iHitDirty = iHit.orR && Mux1H(iHit, iDirtyWays.asBools)
    val dHitDirty = dHit.orR && Mux1H(dHit, dDirtyWays.asBools)
    val iFast = !iS2.uncache && iHit.orR &&
        (iS2.ptw || !iS2.victimValid || cleanVictimAvailable)
    captureInstructionVictim := iS2Advance && iFast && !iS2.ptw && iS2.victimValid
    val dFastVictimSpace = !dS2.victimDirty && cleanVictimAvailable && !captureInstructionVictim
    // Cached writes are full-line ownership requests from the L1 miss unit.
    // The L1 already holds all replacement bytes, so old target data is discarded.
    val dOverwrite = !dS2.stream && dS2.write && !dS2.uncache && !dS2.ptw && !dS2.victimOnly
    streamStoreHit := dS2Advance && streamStoreS2 && dHit.orR
    val dFast = !dS2.victimOnly && !dS2.uncache && (dHit.orR || dOverwrite) &&
        (dS2.ptw || !dS2.victimValid || dFastVictimSpace)
    captureDataVictim := dS2Advance && dFast && !dS2.ptw && dS2.victimValid
    when(iS3ResponseFire && !iS2Advance) {
        iS3Valid := false.B
    }
    when(iS2Advance) {
        iS3Valid := true.B
        iS3 := iS2
        iS3Hit := iHit.orR
        iS3Way := iHit
        iS3Result := Mux1H(iHit, iLines)
        iS3DirtyWays := iDirtyWays
        iS3Started := false.B
        iS3Done := iFast
        iS3Error := false.B
    }
    when(dS3ResponseFire && !dS2Advance) {
        dS3Valid := false.B
    }
    when(dS2Advance) {
        dS3Valid := true.B
        dS3 := dS2
        dS3Hit := dHit.orR
        dS3Way := dHit
        // Write responses are acknowledgements. Only loads return line data.
        dS3Result := Mux(streamStoreHit, 0.U, Mux1H(dHit, dLines))
        dS3DirtyWays := dDirtyWays
        dS3Started := false.B
        dS3Done := dFast
        dS3ResultDirty := false.B
        dS3Error := false.B
    }

    // ==================== Shared S3 miss/victim engine ====================
    val iWaiting = iS3Valid && !iS3Done && !iS3Started
    val dWaiting = dS3Valid && !dS3Done && !dS3Started
    val selectI = iWaiting && (!dWaiting || enginePreferI)
    val selectD = dWaiting && !selectI
    val selectCleanVictim = !iWaiting && !dWaiting && cleanVictimValid
    cleanVictimPop := engineState === engineIdle && selectCleanVictim
    iVictimRelease := (iS2Advance && iFast && !iS2.ptw && iS2.victimValid) ||
        (engineState === engineIdle && selectI && iS3.victimValid && !iS3.ptw)
    dVictimRelease := captureDataVictim ||
        (engineState === engineIdle && selectD && dS3.victimValid)
    val selectedPtw = Mux(selectCleanVictim, false.B, Mux(selectI, iS3.ptw, dS3.ptw))
    val selectedPaddr = Mux(
        selectCleanVictim,
        cleanVictimAddress,
        Mux(selectI, iS3.paddr, dS3.paddr)
    )
    val selectedWrite = selectD && !dS3.stream && dS3.write
    val selectedUncache = !selectCleanVictim && Mux(selectI, iS3.uncache, dS3.uncache)
    val selectedWriteCombine = !selectCleanVictim && !selectI && dS3.writeCombine
    val selectedBurstBeats = Mux(selectCleanVictim || selectI, 0.U(4.W), dS3.burstBeats)
    val selectedBurstMask = Mux(selectCleanVictim || selectI, 0.U(p.lineBytes.W), dS3.burstMask)
    val selectedSize = Mux(selectCleanVictim || selectI, 2.U, dS3.size)
    val selectedMask = Mux(
        selectCleanVictim || selectI,
        0.U(8.W),
        Mux(dS3.paddr(2), Cat(dS3.mask, 0.U(4.W)), Cat(0.U(4.W), dS3.mask))
    )
    val selectedVictimValid = Mux(
        selectCleanVictim,
        true.B,
        Mux(selectI, iS3.victimValid && !iS3.ptw, dS3.victimValid)
    )
    val selectedVictimPaddr = Mux(
        selectCleanVictim,
        cleanVictimAddress,
        Mux(
            selectI,
            Cat(iS3.victimLine, 0.U(p.offsetBits.W)),
            Mux(dS3.stream, dS3.paddr, Cat(dS3.victimLine, 0.U(p.offsetBits.W))),
        )
    )
    val selectedVictimData = Mux1H(
        Seq(selectCleanVictim, selectI, selectD),
        Seq(cleanVictimData, iVictimData, dVictimData),
    )
    val selectedVictimDirty = !selectCleanVictim && !selectI && dS3.victimDirty
    val selectedVictimOnly = selectCleanVictim || (!selectI && dS3.victimOnly)
    val selectedOverwrite = selectD && !dS3.stream && dS3.write && !dS3.uncache && !dS3.ptw && !dS3.victimOnly
    val selectedHit = !selectCleanVictim && Mux(selectI, iS3Hit, dS3Hit)
    val selectedWay = Mux(selectCleanVictim, 0.U, Mux(selectI, iS3Way, dS3Way))
    val selectedHitDirty = Mux(
        selectCleanVictim,
        false.B,
        Mux(selectI, iS3Hit && Mux1H(iS3Way, iS3DirtyWays.asBools), dS3SelectedDirty)
    )

    // A cold masked store fetches the old line to preserve unselected bytes.
    // S3 holds its mask and payload until the refill is installed.
    val streamMask = VecInit(dS3.burstMask.asBools.map(bit => Fill(8, bit))).asUInt
    def streamMerged(old: UInt): UInt = (old & ~streamMask) | (dS3.data & streamMask)
    when(engineState === engineIdle && (selectI || selectD || selectCleanVictim)) {
        assert(PopCount(Seq(selectCleanVictim, selectI, selectD)) === 1.U)
        engineSourceI := selectI || selectCleanVictim && cleanVictimSourceI
        engineBackground := selectCleanVictim
        enginePtw := selectedPtw
        enginePaddr := selectedPaddr
        engineWrite := selectedWrite
        engineUncache := selectedUncache
        engineWriteCombine := selectedWriteCombine
        engineBurstBeats := selectedBurstBeats
        engineBurstMask := selectedBurstMask
        engineSize := selectedSize
        engineMask := selectedMask
        engineVictimValid := selectedVictimValid
        engineVictimTag := tag(selectedVictimPaddr)
        engineVictimMetaSet := index(selectedVictimPaddr)
        engineVictimTagSet.foreach(_ := index(selectedVictimPaddr))
        engineVictimDataReadSetA.foreach(_ := index(selectedVictimPaddr))
        engineVictimDataReadSetB.foreach(_ := index(selectedVictimPaddr))
        engineVictimDataWriteSet.foreach(_ := index(selectedVictimPaddr))
        engineVictimData := selectedVictimData
        engineVictimDirty := selectedVictimDirty
        engineTargetHit := selectedHit && !selectedVictimOnly
        engineTargetWay := selectedWay
        engineTargetDirty := selectedHitDirty
        engineResponseDirty := selectedHit && selectedHitDirty && !selectI && !selectedPtw && !selectedOverwrite
        engineResponseError := false.B
        engineInstallWriteWay := 0.U
        engineState := Mux(
            selectedVictimOnly || (!selectedUncache && !selectedPtw && (selectedHit || selectedOverwrite) && selectedVictimValid),
            engineVictimRead,
            engineMemorySend
        )
        when(selectedVictimOnly || (!selectedUncache && !selectedPtw && (selectedHit || selectedOverwrite) && selectedVictimValid)) {
            engineVictimPortI := selectI || selectCleanVictim && cleanVictimSourceI
            engineVictimPortD := selectD || selectCleanVictim && !cleanVictimSourceI
        }
        enginePreferI := !selectI
        when(!selectCleanVictim) {
            when(selectI) {
                iS3Started := true.B
            }.otherwise {
                dS3Started := true.B
            }
        }
    }

    // Victim metadata uses the held engine address, independently of which
    // synchronous SRAM port owns the line-data read.
    val engineValidWays = VecInit(validTab.map(_.rdata(2))).asUInt
    val engineDirtyWays = VecInit(dirtyTab.map(_.rdata(2))).asUInt
    val engineInstructionWays = VecInit(instructionBits.map(_(engineVictimMetaSet))).asUInt
    val engineTags = Mux(engineSourceI, iTags, dTags)
    val engineLookupHit = VecInit((0 until p.ways).map { way =>
        engineValidWays(way) && engineTags(way) === engineVictimTag
    }).asUInt
    val enginePlru = plruTab.rdata(2)
    val engineConsumeTarget = engineTargetHit && (!engineSourceI || !engineTargetDirty)

    val engineComplete = WireDefault(false.B)
    val engineCompleteDirty = WireDefault(engineResponseDirty)
    val engineCompleteError = WireDefault(engineResponseError)

    io.memory.req.valid := engineState === engineMemorySend || engineState === engineWritebackSend
    io.memory.req.bits := 0.U.asTypeOf(new L2MemoryRequest(p))
    io.memory.req.bits.paddr := Mux(
        engineState === engineWritebackSend,
        engineWritebackPaddr,
        Mux(engineUncache || enginePtw, enginePaddr, lineAddress(enginePaddr))
    )
    io.memory.req.bits.write := Mux(engineState === engineWritebackSend, true.B, engineWrite)
    io.memory.req.bits.uncache := engineState =/= engineWritebackSend && (engineUncache || enginePtw)
    io.memory.req.bits.writeCombine := engineState =/= engineWritebackSend && engineWriteCombine
    io.memory.req.bits.burstBeats := Mux(engineState === engineWritebackSend, 0.U, engineBurstBeats)
    io.memory.req.bits.burstMask := Mux(engineState === engineWritebackSend, 0.U, engineBurstMask)
    io.memory.req.bits.size := Mux(engineState === engineWritebackSend, 2.U, engineSize)
    // The D-side S3 entry cannot advance until this engine completes its
    // response, so its request data remains stable across lower-memory stalls.
    val dRequestData = Mux(dS3.paddr(2), dS3.data << 32, dS3.data)
    io.memory.req.bits.data := Mux(
        engineState === engineWritebackSend,
        engineWritebackData,
        Mux(engineSourceI, 0.U, dRequestData),
    )
    when(engineState === engineMemorySend && !engineSourceI) {
        assert(engineUncache || enginePtw || !engineWrite, "full-line allocation must not read or write lower memory")
        assert(dS3Valid && dS3Started && !dS3Done,
            "D-side S3 must hold the lower-memory request payload")
    }
    io.memory.req.bits.mask := Mux(
        engineState === engineWritebackSend,
        255.U,
        engineMask
    )
    io.memory.rsp.ready := engineState === engineMemoryWait || engineState === engineWritebackWait
    captureRefillVictim := engineState === engineMemoryWait && io.memory.rsp.fire &&
        !io.memory.rsp.bits.error && !engineBackground && !engineUncache && !enginePtw &&
        engineVictimValid && !engineVictimDirty && cleanVictimAvailable &&
        !captureInstructionVictim && !captureDataVictim


    when(cleanState === cleanSend) {
        io.memory.req.valid := true.B
        io.memory.req.bits := 0.U.asTypeOf(new L2MemoryRequest(p))
        io.memory.req.bits.paddr := cleanAddress
        io.memory.req.bits.write := true.B
        io.memory.req.bits.uncache := false.B
        io.memory.req.bits.size := 2.U
        io.memory.req.bits.data := cleanData
        io.memory.req.bits.mask := 255.U
    }
    when(cleanState === cleanWait) { io.memory.rsp.ready := true.B }
    switch(cleanState) {
        is(cleanIdle) { when(io.maintenance.request && io.idle) {
            cleanSet := 0.U; cleanWay := 0.U; cleanState := cleanRead
        }}
        is(cleanRead) { cleanState := cleanLookup }
        is(cleanLookup) {
            when(cleanValidWays(cleanWay) && cleanDirtyWays(cleanWay)) {
                cleanAddress := Cat(dTags(cleanWay),cleanSet,0.U(p.offsetBits.W))
                cleanData := dLines(cleanWay); cleanState := cleanSend
            }.otherwise { cleanClear := true.B; advanceClean() }
        }
        is(cleanSend) { when(io.memory.req.fire) { cleanState := cleanWait } }
        is(cleanWait) { when(io.memory.rsp.fire) {
            assert(!io.memory.rsp.bits.error,"L2 maintenance writeback failed")
            cleanClear := true.B; advanceClean()
        }}
        is(cleanDone) { when(!io.maintenance.request) { cleanState := cleanIdle } }
    }

    switch(engineState) {
        is(engineVictimRead) {
            engineState := engineVictimLookup
        }
        is(engineVictimLookup) {
            assert(PopCount(engineLookupHit) <= 1.U, "L2Cache: multiple victim hits")
            val sameSet = engineVictimMetaSet === index(enginePaddr)
            val protectedTargetWay = Mux(engineTargetHit && sameSet, engineTargetWay, 0.U)
            val oppositeTargetWaiting = Mux(engineSourceI, dWaiting && dS3Hit, iWaiting && iS3Hit)
            val oppositeTargetAddress = Mux(engineSourceI, dS3.paddr, iS3.paddr)
            val oppositeTargetWay = Mux(engineSourceI, dS3Way, iS3Way)
            val protectedOppositeWay = Mux(
                oppositeTargetWaiting && engineVictimMetaSet === index(oppositeTargetAddress),
                oppositeTargetWay,
                0.U
            )
            // A slow hit entering S3 on this edge already owns its captured way.
            // Its waiting register is not visible until after victim selection.
            val oppositeTargetEntering = Mux(engineSourceI, dS2Advance && !dFast, iS2Advance && !iFast)
            val oppositeEnteringAddress = Mux(engineSourceI, dS2.paddr, iS2.paddr)
            val oppositeEnteringWay = Mux(engineSourceI, dHit, iHit)
            val protectedEnteringWay = Mux(
                oppositeTargetEntering && engineVictimMetaSet === index(oppositeEnteringAddress),
                oppositeEnteringWay,
                0.U
            )
            val protectedOppositeWays = protectedOppositeWay | protectedEnteringWay
            victimLookupHit := engineLookupHit
            victimLookupValidWays := engineValidWays
            victimLookupDirtyWays := engineDirtyWays
            victimLookupInstructionWays := engineInstructionWays
            victimLookupProtectedWays := protectedTargetWay | protectedOppositeWays
            victimLookupProtectedOppositeWays := protectedOppositeWays
            victimLookupPlru := enginePlru
            engineState := engineVictimSelect
        }
        is(engineVictimSelect) {
            engineVictimPortI := false.B
            engineVictimPortD := false.B
            val allWays = ((BigInt(1) << p.ways) - 1).U(p.ways.W)
            val allowedWays = allWays & ~victimLookupProtectedWays
            val invalidWays = allowedWays & ~victimLookupValidWays
            val plruWay = plruVictim(victimLookupPlru)
            val fallbackWay = Mux((plruWay & allowedWays).orR, plruWay, PriorityEncoderOH(allowedWays))
            val instructionCandidates = victimLookupInstructionWays & victimLookupValidWays & allowedWays
            val instructionOccupancy = (victimLookupInstructionWays & victimLookupValidWays).asBools
            val instructionLimit = instructionOccupancy.combinations(p.maxInstructionWays)
                .map(_.reduce(_ && _)).reduce(_ || _)
            val instructionWay = Mux(
                (plruWay & instructionCandidates).orR,
                plruWay,
                PriorityEncoderOH(instructionCandidates)
            )
            val dataCandidates = ~victimLookupInstructionWays & victimLookupValidWays & allowedWays
            val dataWay = Mux(
                (plruWay & dataCandidates).orR,
                plruWay,
                PriorityEncoderOH(dataCandidates)
            )
            val replacementWay = Mux(
                invalidWays.orR,
                PriorityEncoderOH(invalidWays),
                Mux(
                    engineSourceI && instructionLimit && instructionCandidates.orR,
                    instructionWay,
                    Mux(!engineSourceI && dataCandidates.orR, dataWay, fallbackWay)
                )
            )
            val selectedVictimWay = Mux(victimLookupHit.orR, victimLookupHit, replacementWay)
            val preserveDirtyCopy = victimLookupHit.orR && Mux1H(victimLookupHit, victimLookupDirtyWays.asBools) &&
                !engineVictimDirty
            val replaceDirty = !victimLookupHit.orR && Mux1H(replacementWay, victimLookupDirtyWays.asBools) &&
                Mux1H(replacementWay, victimLookupValidWays.asBools)
            engineVictimWay := selectedVictimWay
            engineInstallWriteWay := Mux(preserveDirtyCopy, 0.U, selectedVictimWay)
            when(engineTargetHit && engineVictimMetaSet === index(enginePaddr)) {
                assert(
                    !(selectedVictimWay & engineTargetWay).orR,
                    "L2Cache: victim insertion selected the requested line"
                )
            }
            when(!victimLookupHit.orR && victimLookupProtectedOppositeWays.orR) {
                assert(
                    !(replacementWay & victimLookupProtectedOppositeWays).orR,
                    "L2Cache: victim insertion selected an in-flight opposite-channel hit"
                )
            }
            when(replaceDirty) {
                engineState := engineWritebackCapture
            }.otherwise {
                engineState := engineVictimInstall
                enteringInstall := true.B
                enteringInstallWay := Mux(preserveDirtyCopy, 0.U, selectedVictimWay)
            }
        }
        is(engineWritebackCapture) {
            // The victim RAM output remains held through the port-recovery cycle.
            // Select its wide payload using the way registered in victim lookup.
            engineWritebackPaddr := Cat(
                Mux1H(engineVictimWay, engineTags),
                engineVictimMetaSet,
                0.U(p.offsetBits.W)
            )
            engineWritebackData := Mux(
                engineSourceI,
                Mux1H(engineVictimWay, iLines),
                Mux1H(engineVictimWay, dLines),
            )
            engineState := engineWritebackSend
        }
        is(engineWritebackSend) {
            when(io.memory.req.fire) {
                engineState := engineWritebackWait
            }
        }
        is(engineWritebackWait) {
            when(io.memory.rsp.fire) {
                when(io.memory.rsp.bits.error) {
                    engineResponseError := true.B
                    engineState := engineFinish
                }.otherwise {
                    engineState := engineVictimInstall
                    enteringInstall := true.B
                    enteringInstallWay := engineInstallWriteWay
                }
            }
        }
        is(engineVictimInstall) {
            engineState := engineFinish
        }
        is(engineMemorySend) {
            when(io.memory.req.fire) {
                engineState := engineMemoryWait
            }
        }
        is(engineMemoryWait) {
            when(io.memory.rsp.fire) {
                // The owning S3 result is not visible until engineFinish.
                when(!engineBackground) {
                    when(engineSourceI) {
                        iS3Result := io.memory.rsp.bits.data
                    }.otherwise {
                        dS3Result := io.memory.rsp.bits.data
                    }
                }
                engineResponseError := io.memory.rsp.bits.error
                engineResponseDirty := false.B
                when(!io.memory.rsp.bits.error && !engineBackground && !engineSourceI && dS3.stream) {
                    // The request line was captured in all victim address copies at selection.
                    engineVictimDirty := dS3.write
                    engineVictimData := Mux(dS3.write, streamMerged(io.memory.rsp.bits.data), io.memory.rsp.bits.data)
                    engineVictimPortD := true.B
                    engineState := engineVictimRead
                }.elsewhen(!io.memory.rsp.bits.error && !engineUncache && !enginePtw && engineVictimValid && !captureRefillVictim) {
                    engineState := engineVictimRead
                    engineVictimPortI := engineSourceI
                    engineVictimPortD := !engineSourceI
                }.otherwise {
                    engineState := engineFinish
                }
            }
        }
        is(engineFinish) {
            engineComplete := true.B
            engineState := engineIdle
        }
    }

    when(engineComplete) {
        when(!engineBackground) {
            assert(!(engineSourceI && iS2Advance) && !(!engineSourceI && dS2Advance),
                "L2 S3 result cannot complete while accepting the next request")
            when(engineSourceI) {
                iS3Done := true.B
                iS3Error := engineCompleteError
            }.otherwise {
                dS3Done := true.B
                dS3ResultDirty := engineCompleteDirty
                dS3Error := engineCompleteError
            }
        }
    }

    when(cleanVictimPop) {
        cleanVictimValid := false.B
    }
    when(captureInstructionVictim || captureDataVictim || captureRefillVictim) {
        cleanVictimValid := true.B
        cleanVictimSourceI := captureInstructionVictim || captureRefillVictim && engineSourceI
        cleanVictimLine := Mux1H(Seq(captureInstructionVictim, captureDataVictim, captureRefillVictim),
            Seq(iS2.victimLine, dS2.victimLine, engineVictimLine))
        cleanVictimData := Mux1H(Seq(captureInstructionVictim, captureDataVictim, captureRefillVictim),
            Seq(iVictimData, dVictimData, engineVictimData))
    }
    assert(PopCount(Seq(captureInstructionVictim, captureDataVictim, captureRefillVictim)) <= 1.U)
    when(iVictimRelease) {
        assert(iVictimPending)
        iVictimPending := false.B
    }
    when(dVictimRelease) {
        assert(dVictimPending)
        dVictimPending := false.B
    }

    // ==================== Array ports and metadata updates ====================
    val engineInstall = engineArrayWrite
    assert(engineInstall === (engineState === engineVictimInstall))
    when(engineInstall) {
        assert(installTagWay === engineInstallWriteWay)
        assert(installDataWay === engineInstallWriteWay)
        assert(installValidWay === engineInstallWriteWay)
        assert(installDirtyWay === engineInstallWriteWay)
        assert(installInstructionWay === engineInstallWriteWay)
        assert(PopCount(installSetOH) === 1.U)
    }
    for (way <- 0 until p.ways) {
        val consumeEngineTarget = engineInstall && engineConsumeTarget && engineTargetWay(way)
        val iFastConsumeWay = iS2Advance && !iS2.uncache && !iS2.ptw &&
            (!iS2.victimValid || cleanVictimAvailable) && iHit(way) && !iDirtyWays(way)
        val dFastConsumeWay = dS2Advance && dFast && !dS2.ptw && !dS2.stream && dHit(way)
        val wayIdleAddress = Fill(p.indexBits, (way & 1).U(1.W))
        val iTagAddress = Mux(engineVictimPortI, engineVictimTagSet(way), iReadIndex)
        val iDataAddress = Mux(engineVictimPortI, engineVictimDataReadSetA(way), iReadIndex)
        val iArrayEnable = Mux(engineVictimPortI, true.B, iReadEnable && !engineArrayWrite)
        val dTagAddress = Mux(
            engineVictimPortD || engineInstall,
            engineVictimTagSet(way),
            dReadIndex,
        )
        val dDataAddress = Mux(
            engineVictimPortD || engineInstall,
            engineVictimDataReadSetB(way),
            dReadIndex,
        )
        val dTagEnable = Mux(
            engineInstall,
            installTagWay.orR,
            Mux(engineVictimPortD, true.B, dReadEnable),
        )
        val dDataEnable = Mux(
            engineInstall,
            installDataWay.orR,
            Mux(engineVictimPortD, true.B, dReadEnable),
        )

        tagTab(way).clka := clock
        tagTab(way).addra := Mux(iArrayEnable, iTagAddress, wayIdleAddress)
        tagTab(way).writeAddress := engineVictimTagSet(way)
        tagTab(way).ena := iArrayEnable
        tagTab(way).wea := 0.U
        tagTab(way).writeAllA := false.B
        tagTab(way).dina := 0.U
        tagTab(way).addrb := Mux(dTagEnable, dTagAddress, wayIdleAddress)
        tagTab(way).enb := dTagEnable
        tagTab(way).web := installTagWay(way).asUInt
        tagTab(way).writeAllB := false.B
        tagTab(way).dinb := engineVictimTag

        dataTab(way).clka := clock
        dataTab(way).addra := Mux(iArrayEnable, iDataAddress, wayIdleAddress)
        dataTab(way).writeAddress := engineVictimDataWriteSet(way)
        dataTab(way).ena := iArrayEnable
        dataTab(way).wea := 0.U
        dataTab(way).writeAllA := false.B
        dataTab(way).dina := 0.U
        dataTab(way).addrb := Mux(dDataEnable, dDataAddress, wayIdleAddress)
        dataTab(way).enb := dDataEnable
        dataTab(way).web := 0.U
        dataTab(way).writeAllB := installDataWay(way)
        dataTab(way).dinb := engineVictimData
        if (streamEnabled) {
            // Prepare the stripe registers for next cycle's S2 store, including
            // a held S2 entry. Victim installation owns the next write if scheduled.
            dataTab(way).writeAddress := Mux(enteringInstall, engineVictimDataWriteSet(way),
                Mux(dS1Advance, index(dS1.paddr), index(dS2.paddr)))
            dataTab(way).writeAllB := false.B
            dataTab(way).web := Fill(p.lineBytes, installDataWay(way))
        }

        validTab(way).raddr(0) := iMetaSet
        validTab(way).raddr(1) := dMetaSet
        validTab(way).raddr(2) := engineVictimMetaSet
        validTab(way).raddr(3) := cleanSet
        validTab(way).wen(0) := Mux(engineInstall, installValidWay(way), iFastConsumeWay)
        validTab(way).waddr(0) := Mux(engineInstall, engineVictimMetaSet, index(iS2.paddr))
        validTab(way).wdata(0) := engineInstall
        validTab(way).wen(1) := Mux(engineInstall, consumeEngineTarget, dFastConsumeWay)
        validTab(way).waddr(1) := Mux(engineInstall, index(enginePaddr), index(dS2.paddr))
        validTab(way).wdata(1) := false.B

        dirtyTab(way).raddr(0) := iMetaSet
        dirtyTab(way).raddr(1) := dMetaSet
        dirtyTab(way).raddr(2) := engineVictimMetaSet
        dirtyTab(way).raddr(3) := cleanSet
        dirtyTab(way).wen(0) := installDirtyWay(way)
        dirtyTab(way).waddr(0) := engineVictimMetaSet
        dirtyTab(way).wdata(0) := engineVictimDirty

        when(installInstructionWay(way)) {
            instructionBits(way) := Mux(
                engineSourceI,
                instructionBits(way) | installSetOH,
                instructionBits(way) & ~installSetOH,
            )
        }
        if (streamEnabled) {
            when(streamStoreHit && dHit(way)) {
                dataTab(way).enb := true.B
                dataTab(way).addrb := index(dS2.paddr)
                dataTab(way).web := dS2.burstMask
                dataTab(way).dinb := dS2.data
                dirtyTab(way).wen(0) := true.B
                dirtyTab(way).waddr(0) := index(dS2.paddr)
                dirtyTab(way).wdata(0) := true.B
                instructionBits(way) := instructionBits(way) & ~UIntToOH(index(dS2.paddr), p.sets)
            }
        }
        when(cleanPort) {
            tagTab(way).addrb := cleanSet
            tagTab(way).enb := true.B
            dataTab(way).addrb := cleanSet
            dataTab(way).enb := true.B
        }
        when(cleanClear) {
            validTab(way).wen(1) := cleanWay === way.U
            validTab(way).waddr(1) := cleanSet
            validTab(way).wdata(1) := false.B
            dirtyTab(way).wen(0) := cleanWay === way.U
            dirtyTab(way).waddr(0) := cleanSet
            dirtyTab(way).wdata(0) := false.B
        }
    }
    plruTab.raddr(0) := iMetaSet
    plruTab.raddr(1) := dMetaSet
    plruTab.raddr(2) := engineVictimMetaSet
    plruTab.wen(0) := engineInstall
    plruTab.waddr(0) := engineVictimMetaSet
    plruTab.wdata(0) := plruUpdate(victimLookupPlru, engineVictimWay)
    when(streamStoreHit) {
        plruTab.wen(0) := true.B
        plruTab.waddr(0) := index(dS2.paddr)
        plruTab.wdata(0) := plruUpdate(plruTab.rdata(1), dHit)
    }

    io.idle := !iS1Valid && !iS2Valid && !iS3Valid &&
        !dS1Valid && !dS2Valid && !dS3Valid && !cleanVictimValid && engineState === engineIdle && (cleanState === cleanIdle || cleanState === cleanDone)

    when(iS2Advance) {
        assert(PopCount(iHit) <= 1.U, "L2Cache: multiple ICache hits")
    }
    when(dS2Advance) {
        assert(PopCount(dHit) <= 1.U, "L2Cache: multiple DCache/PTW hits")
    }
    when(io.dcache.req.fire && !io.dcache.req.bits.uncache) {
        when(io.dcache.req.bits.write) {
            assert(!io.dcache.req.bits.victimOnly && !io.dcache.req.bits.paddr(p.offsetBits-1,0).orR,
                "L2Cache: full-line Store acquisition must be aligned and carry a target")
        }
    }
    when(io.icache.request.fire) {
        assert(!io.icache.request.bits.victimValid || !io.icache.request.bits.uncache)
    }

    /* Simulation-only counters stay after the cache datapath and invariants. */
    if (observe) {
        val instructionVisits = RegInit(0.U(64.W))
        val instructionHits = RegInit(0.U(64.W))
        val instructionMisses = RegInit(0.U(64.W))
        val dataVisits = RegInit(0.U(64.W))
        val dataHits = RegInit(0.U(64.W))
        val dataMisses = RegInit(0.U(64.W))
        val instructionVictimInsertions = RegInit(0.U(64.W))
        val dataVictimInsertions = RegInit(0.U(64.W))
        val lowerMemoryReads = RegInit(0.U(64.W))
        val lowerMemoryWrites = RegInit(0.U(64.W))
        val engineBusyCycles = RegInit(0.U(64.W))
        val instructionVisit = iS2Advance && !iS2.ptw && !iS2.uncache
        val dataVisit = dS2Advance && !dS2.ptw && !dS2.uncache && !dS2.victimOnly
        when(instructionVisit) {
            instructionVisits := instructionVisits + 1.U
            when(iHit.orR) { instructionHits := instructionHits + 1.U }
                .otherwise { instructionMisses := instructionMisses + 1.U }
        }
        when(dataVisit) {
            dataVisits := dataVisits + 1.U
            when(dHit.orR) { dataHits := dataHits + 1.U }
                .otherwise { dataMisses := dataMisses + 1.U }
        }
        when(iS2Advance && !iS2.ptw && iS2.victimValid) {
            instructionVictimInsertions := instructionVictimInsertions + 1.U
        }
        when(dS2Advance && !dS2.ptw && dS2.victimValid) {
            dataVictimInsertions := dataVictimInsertions + 1.U
        }
        when(io.memory.req.fire) {
            when(io.memory.req.bits.write) { lowerMemoryWrites := lowerMemoryWrites + 1.U }
                .otherwise { lowerMemoryReads := lowerMemoryReads + 1.U }
        }
        when(engineState =/= engineIdle) { engineBusyCycles := engineBusyCycles + 1.U }
        io.performance.get.instructionVisits := instructionVisits
        io.performance.get.instructionHits := instructionHits
        io.performance.get.instructionMisses := instructionMisses
        io.performance.get.dataVisits := dataVisits
        io.performance.get.dataHits := dataHits
        io.performance.get.dataMisses := dataMisses
        io.performance.get.instructionVictimInsertions := instructionVictimInsertions
        io.performance.get.dataVictimInsertions := dataVictimInsertions
        io.performance.get.lowerMemoryReads := lowerMemoryReads
        io.performance.get.lowerMemoryWrites := lowerMemoryWrites
        io.performance.get.engineBusyCycles := engineBusyCycles
    }
}
