// Adapted from Zircon-2024; the original and migration baseline remain under src/test.
import chisel3._
import chisel3.util._
import ZirconConfig.Cache._
import ZirconConfig.DCacheParams
import ZirconUtil.InheritFields

class DCacheExecuteStage(p: DCacheParams, compactDataRam: Boolean = false) extends DLoadRequest(p) {
    val prefetch = Bool()
    private val l1Index = p.indexBits
    private val l1IndexNum = p.sets
    val hit = UInt(l1Way.W)
    val words = Vec(l1Way, UInt(32.W))
    val lines = if (compactDataRam) None else Some(Vec(l1Way, UInt(l1LineBits.W)))
    val byteEnable = UInt(4.W)
    val victimWay = UInt(l1Way.W)
    val victimValid = Bool()
    val victimTag = UInt((34 - l1Index - l1Offset).W)
    val victimData = if (compactDataRam) None else Some(UInt(l1LineBits.W))
    val victimDirty = Bool()
    val generation = Vec(l1Way, UInt(8.W))
    val forwardValid = Bool()
    val forwardData = UInt(32.W)
    val forwardMask = UInt(4.W)
    val forwardBlocked = Bool()
}

class DCacheLookupStage(p: DCacheParams) extends DLoadRequest(p) {
    val prefetch = Bool()
    val cacheIndex = UInt(p.indexBits.W)
    val permission = new DCachePermissionContext
}

class DCacheStoreLookupResult(compactDataRam: Boolean = false) extends Bundle {
    val hit = UInt(l1Way.W)
    val victimWay = UInt(l1Way.W)
    val victimValid = Bool()
    val victimLine = UInt((34 - l1Offset).W)
    val victimData = if (compactDataRam) None else Some(UInt(l1LineBits.W))
    val victimDirty = Bool()
}

class DCache(
    val ramBackend: DualPortRamBackend = DualPortRamBackend.Vivado,
    val p: DCacheParams = DCacheParams(),
    val tlbEnabled: Boolean = false,
    val observe: Boolean = false,
) extends Module {
    private val l1Index = p.indexBits
    private val l1IndexNum = p.sets
    private val compactDataRam = p.directPhysical && p.sets == 128
    private val beatBytes = 16
    private val beatBits = beatBytes * 8
    private val beatShift = log2Ceil(beatBytes)
    val io = IO(new DCacheIO(p, tlbEnabled, observe))
    require(l1Way == 2)

    // Permission state travels with the request across the existing lookup
    // boundary. Trap/xRET clears ordinary requests before this context can age.
    val currentPermission = WireDefault(0.U.asTypeOf(new DCachePermissionContext))
    currentPermission.direct := true.B

    // Loads retain their two fixed lookup ports; store-address translation uses
    // a third combinational read port so no ownership mux precedes the DTLB.
    val dtlb = if (tlbEnabled) Some(Module(new DataTLB(queryPorts = 3))) else None
    if (tlbEnabled) {
        val manage = io.tlb.get
        val translation = dtlb.get
        currentPermission.direct := !manage.control.enabled || manage.control.privilege === 3.U
        currentPermission.privilege := manage.control.privilege
        currentPermission.mxr := manage.control.mxr
        currentPermission.sum := manage.control.sum
        val activeAsid = RegInit(0.U(9.W))
        val asidChanged = activeAsid =/= manage.control.asid
        translation.io.refill := manage.refill
        translation.io.scopeUpdate.valid := asidChanged
        translation.io.scopeUpdate.bits.asid := manage.control.asid
        translation.io.flush := manage.flush
        translation.io.lookup.foreach { lookup =>
            lookup.valid := false.B
            lookup.bits.vaddr := 0.U
        }
        when(asidChanged) {
            activeAsid := manage.control.asid
        }
        io.tlbMiss.get.foreach { miss =>
            miss.valid := false.B
            miss.bits.vaddr := 0.U
            miss.bits.store := false.B
        }
        io.storeTranslation.get.response := 0.U.asTypeOf(new DStoreTranslationResponse)
        io.storeTranslation.get.response.miss := true.B
    }

    // ==================== Address and data helpers ====================
    def index(address: UInt): UInt = address(l1Index + l1Offset - 1, l1Offset)
    def lookupAddress(request: DLoadRequest): UInt = if (tlbEnabled) request.vaddr else request.paddr
    def offset(address: UInt): UInt = address(l1Offset - 1, 0)
    def tag(address: UInt): UInt = address(33, l1Index + l1Offset)
    def byteMask(size: UInt): UInt =
        MuxLookup(size, 0.U(4.W))(Seq(0.U -> 1.U, 1.U -> 3.U, 2.U -> 15.U))
    def shiftMaskLeft(mask: UInt, amount: UInt): UInt = MuxLookup(amount, 0.U(4.W))(Seq(
        0.U -> mask,
        1.U -> Cat(mask(2, 0), 0.U(1.W)),
        2.U -> Cat(mask(1, 0), 0.U(2.W)),
        3.U -> Cat(mask(0), 0.U(3.W)),
    ))
    def accessMask(request: DLoadRequest): UInt =
        shiftMaskLeft(byteMask(request.mtype(1, 0)), request.paddr(1, 0))
    def misaligned(address: UInt, size: UInt): Bool =
        size === 3.U || (size === 1.U && address(0)) || (size === 2.U && address(1, 0).orR)
    def lineWord(line: UInt, address: UInt): UInt =
        line.asTypeOf(Vec(l1Line / 4, UInt(32.W)))(address(l1Offset - 1, 2))
    def beatIndex(address: UInt): UInt = address(l1Offset - 1, beatShift)
    def beatWord(beat: UInt, address: UInt): UInt =
        beat.asTypeOf(Vec(beatBytes / 4, UInt(32.W)))(address(beatShift - 1, 2))
    def shiftMaskRight(mask: UInt, amount: UInt): UInt = MuxLookup(amount, 0.U(4.W))(Seq(
        0.U -> mask,
        1.U -> Cat(0.U(1.W), mask(3, 1)),
        2.U -> Cat(0.U(2.W), mask(3, 2)),
        3.U -> Cat(0.U(3.W), mask(3)),
    ))
    def extend(data: UInt, mtype: UInt): UInt = MuxLookup(mtype(1, 0), data)(Seq(
        0.U -> Cat(Fill(24, data(7) && !mtype(2)), data(7, 0)),
        1.U -> Cat(Fill(16, data(15) && !mtype(2)), data(15, 0))
    ))
    def preserved(uncache: Bool, ioAuthorized: Bool): Bool = uncache && ioAuthorized

    // ==================== Cache arrays ====================
    // Load 0 owns RAM A. Load 1 shares RAM B with committed stores. Refill uses
    // Tag A and Data B and is a registered scheduling state.
    val tagTab = VecInit.fill(l1Way)(
        Module(new DualPortMaskedRam(
            l1IndexNum, 1, 34 - l1Index - l1Offset, ramBackend,
            writeCycleReadUnused = true)).io
    )
    val dataTab = if (compactDataRam) None else Some(VecInit.fill(l1Way)(
        Module(new StripedDualPortMaskedRam(
            l1IndexNum, l1Line, 8, stripes = l1LineBits / 64,
            backend = ramBackend, readWritePort = 1,
            writeCycleReadUnused = true)).io
    ))
    // Compact 16 KiB data array: 2 ways x 2 stripes of 512x64W (128-bit beat per row).
    val compactDataTab = if (compactDataRam) Some(VecInit.fill(l1Way)(VecInit.fill(2)(
        Module(new DualPortMaskedRam(
            l1IndexNum * 4, 8, 8, ramBackend,
            readWritePort = 1, writeCycleReadUnused = true)).io
    ))) else None
    val compactDoutA = compactDataTab.map(ways =>
        VecInit(ways.map(stripes => Cat(stripes(1).douta, stripes(0).douta)))
    )
    val compactDoutB = compactDataTab.map(ways =>
        VecInit(ways.map(stripes => Cat(stripes(1).doutb, stripes(0).doutb)))
    )
    val sharedLineBuf = if (compactDataRam) Some(Reg(Vec(4, UInt(beatBits.W)))) else None
    val maintReading = if (compactDataRam) Some(RegInit(false.B)) else None
    val maintReadBeat = if (compactDataRam) Some(RegInit(0.U(3.W))) else None
    val wideReadActive = if (compactDataRam) Some(RegInit(false.B)) else None
    val wideReadBeat = if (compactDataRam) Some(RegInit(1.U(2.W))) else None
    val wideReadCapture = if (compactDataRam) Some(RegInit(false.B)) else None
    val wideReadCaptureBeat = if (compactDataRam) Some(RegInit(1.U(2.W))) else None
    val storeWideBeat = if (compactDataRam) Some(RegInit(0.U(2.W))) else None
    val validTab = VecInit.fill(l1Way)(
        Module(new AsyncRegRam(Bool(), l1IndexNum, 1, 3, Some(false.B))).io
    )
    val dirtyTab = VecInit.fill(l1Way)(
        Module(new AsyncRegRam(Bool(), l1IndexNum, 2, 3, Some(false.B))).io
    )
    // Two ways have one bit of replacement state; expand it only at the consumers.
    val lruTab = Module(new AsyncRegRam(Bool(), l1IndexNum, 4, 3, Some(false.B))).io
    def lruWay(bit: Bool): UInt = Cat(bit, !bit)
    val cacheGeneration = RegInit(VecInit.fill(l1IndexNum)(VecInit.fill(l1Way)(0.U(8.W))))

    // ==================== Registered interface boundaries ====================
    val requestBuffer = Reg(Vec(2, new DLoadRequest(p)))
    val requestBufferValid = RegInit(VecInit.fill(2)(false.B))
    val requestBufferPrefetch = RegInit(VecInit.fill(2)(false.B))
    val prefetchCount = if(p.directPhysical) Some(RegInit(0.U(2.W))) else None
    val prefetchPending = prefetchCount.map(_ =/= 0.U)
    val prefetchAddress = if(p.directPhysical) Some(Reg(Vec(2,UInt(32.W)))) else None
    val injectPrefetch = WireDefault(false.B)
    val prefetchMissReady = Wire(Bool())
    val incomingRequest = Wire(Vec(2,new DLoadRequest(p)))
    incomingRequest := VecInit(io.load.map(_.req.bits))
    if(p.directPhysical) {
        val pending = prefetchPending.get
        val address = prefetchAddress.get
        val count = prefetchCount.get
        injectPrefetch := pending && io.load(0).req.ready && !io.load(0).req.valid &&
            !io.flush && !io.maintenance.request && prefetchMissReady
        when(injectPrefetch) {
            incomingRequest(0) := 0.U.asTypeOf(new DLoadRequest(p))
            incomingRequest(0).vaddr := address(0)
            incomingRequest(0).paddr := address(0)
            incomingRequest(0).mtype := 2.U
        }
        val candidates = io.prefetch.get.map(hint => hint.valid &&
            PMA.attribute(hint.bits.pad(34), p.scratchpadEnabled)===PMAAttribute.cached)
        val remaining = count - injectPrefetch.asUInt
        val acceptFirst = candidates.reduce(_ || _) && remaining<2.U
        val acceptSecond = candidates.reduce(_ && _) && remaining===0.U
        val firstHint = Mux(candidates(0),io.prefetch.get(0).bits,io.prefetch.get(1).bits)
        when(injectPrefetch) { address(0) := address(1) }
        when(acceptFirst) { address(remaining(0)) := Cat(firstHint(31,l1Offset),0.U(l1Offset.W)) }
        when(acceptSecond) { address(1) := Cat(io.prefetch.get(1).bits(31,l1Offset),0.U(l1Offset.W)) }
        when(acceptFirst || injectPrefetch) {
            count := remaining + acceptFirst.asUInt + acceptSecond.asUInt
        }
        when(io.flush || io.maintenance.request) { count := 0.U }
    }
    val responseWB = Reg(Vec(2, new DLoadResponse(p)))
    val responseValid = RegInit(VecInit.fill(2)(false.B))
    val recovering = RegNext(io.flush, false.B)

    for (lane <- 0 until 2) {
        // Neither request payload nor request valid participates in ready.
        io.load(lane).req.ready := !requestBufferValid(lane) && !recovering && !io.maintenance.request
        io.load(lane).rsp.valid := responseValid(lane)
        io.load(lane).rsp.bits := responseWB(lane)
    }

    // ==================== Load lookup and execute registers ====================
    // S2 names the active synchronous RAM output. If S3 cannot accept it, a
    // fresh bit is cleared and the same fixed port rereads the address later.
    val lookup = Reg(Vec(2, new DCacheLookupStage(p)))
    val lookupValid = RegInit(VecInit.fill(2)(false.B))
    val lookupFresh = RegInit(VecInit.fill(2)(false.B))
    val resolvedLookup = Wire(Vec(2, new DLoadRequest(p)))
    for (lane <- 0 until 2) {
        resolvedLookup(lane) := 0.U.asTypeOf(new DLoadRequest(p))
        InheritFields(resolvedLookup(lane), lookup(lane))
    }
    if (p.directPhysical) {
        require(!tlbEnabled)
        // Classify registered addresses alongside the synchronous RAM result;
        // AGU outputs only drive the preceding request boundary.
        for (lane <- 0 until 2) {
            resolvedLookup(lane).uncache := lookup(lane).uncache ||
                PMA.attribute(lookup(lane).paddr, p.scratchpadEnabled) =/= PMAAttribute.cached
        }
    }

    // S3 owns forwarding, hit completion, retry generation and MSHR allocation.
    val execute = Reg(Vec(2, new DCacheExecuteStage(p, compactDataRam)))
    val executeValid = RegInit(VecInit.fill(2)(false.B))

    val hitNow = Wire(Vec(2, UInt(l1Way.W)))
    val linesNow = if (compactDataRam) None else Some(Wire(Vec(2, Vec(l1Way, UInt(l1LineBits.W)))))
    val beatsNow = if (compactDataRam) Some(Wire(Vec(2, Vec(l1Way, UInt(beatBits.W))))) else None
    val tagsNow = Wire(Vec(2, Vec(l1Way, UInt((34 - l1Index - l1Offset).W))))
    val validWaysNow = Wire(Vec(2, UInt(l1Way.W)))
    val dirtyWaysNow = Wire(Vec(2, UInt(l1Way.W)))
    for (lane <- 0 until 2) {
        hitNow(lane) := VecInit((0 until l1Way).map { way =>
            val ramTag = if (lane == 0) tagTab(way).douta else tagTab(way).doutb
            ramTag === tag(resolvedLookup(lane).paddr) && validTab(way).rdata(lane)
        }).asUInt
        if (compactDataRam) {
            beatsNow.get(lane) := (if (lane == 0) compactDoutA.get else compactDoutB.get)
        } else {
            linesNow.get(lane) := VecInit(dataTab.get.map(ram => if (lane == 0) ram.douta else ram.doutb))
        }
        tagsNow(lane) := VecInit(tagTab.map(ram => if (lane == 0) ram.douta else ram.doutb))
        validWaysNow(lane) := VecInit(validTab.map(_.rdata(lane))).asUInt
        dirtyWaysNow(lane) := VecInit(dirtyTab.map(_.rdata(lane))).asUInt
        validTab.foreach(_.raddr(lane) := lookup(lane).cacheIndex)
        dirtyTab.foreach(_.raddr(lane) := lookup(lane).cacheIndex)
        lruTab.raddr(lane) := lookup(lane).cacheIndex
    }
    val victimWayNow = VecInit((0 until 2).map { lane =>
        val invalidWays = ~validWaysNow(lane) & ((BigInt(1) << l1Way) - 1).U(l1Way.W)
        Mux(invalidWays.orR, PriorityEncoderOH(invalidWays), lruWay(lruTab.rdata(lane)))
    })

    // ==================== Miss and store state ====================
    val missUnit = Module(new DCacheMissUnit(p, compactDataRam = compactDataRam))
    missUnit.io.flush := io.flush
    missUnit.io.victimReadData := (if (compactDataRam) {
        Mux1H(missUnit.io.victimReadWay, compactDoutB.get)
    } else {
        0.U
    })
    val victimReadActive = if (compactDataRam) missUnit.io.victimReadValid else false.B
    for (lane <- 0 until 2) {
        io.load(lane).widePending :=
            requestBufferValid(lane) && requestBuffer(lane).wide ||
            lookupValid(lane) && lookup(lane).wide ||
            executeValid(lane) && execute(lane).wide ||
            responseValid(lane) && responseWB(lane).wide || missUnit.io.wideLoadPending(lane)
    }
    val writeCombineQueue = Module(new WriteCombineQueue)
    writeCombineQueue.io.enq.bits := io.store.req.bits
    // Strongly ordered traffic closes the open burst. Ordinary gaps retain it
    // briefly so StoreBuffer's one-cycle response turn-around does not split a
    // sequential stream; WriteCombineQueue's age timeout handles Fence/idle.
    writeCombineQueue.io.seal := io.store.req.valid && !io.store.req.bits.writeCombine

    val Seq(
        storeIdle,
        storeBuffered,
        storeLookup,
        storeResolve,
        storeWrite,
        storeWideWrite,
        storeMissWait,
        storeRespond
    ) = Enum(8)
    val storeState = RegInit(storeIdle)
    val storeRequest = Reg(new DStoreRequest)
    val storeLookupResult = Reg(new DCacheStoreLookupResult(compactDataRam))
    val storeResponse = Reg(new DStoreResponse)

    // Posted stores complete at this interface as soon as they enter the
    // write-combine queue. The lower AXI response only releases that queue;
    // each original Store still receives exactly one immediate completion.
    val postedResponsePending = RegInit(false.B)
    val postedStoreRequest = io.store.req.bits.writeCombine && io.store.req.bits.uncache
    val storeCanReplaceResponse = storeState === storeRespond && io.store.rsp.ready
    val normalStoreReady = (storeState === storeIdle || storeCanReplaceResponse) &&
        writeCombineQueue.io.empty && !postedResponsePending && !recovering && !io.maintenance.request
    io.store.req.ready := Mux(
        postedStoreRequest,
        writeCombineQueue.io.enq.ready && !postedResponsePending && !recovering && !io.maintenance.request,
        normalStoreReady,
    )
    writeCombineQueue.io.enq.valid := io.store.req.valid && postedStoreRequest
    io.store.rsp.valid := storeState === storeRespond || postedResponsePending
    io.store.rsp.bits := Mux(
        postedResponsePending,
        0.U.asTypeOf(new DStoreResponse),
        storeResponse,
    )
    val storeResponseFire = io.store.rsp.fire

    val storeBlocked = missUnit.io.busy || wideReadActive.getOrElse(false.B)
    // A normal Store cannot use the posted queue's address-dependent ready.
    // Resolve its accepted event before the interface ready mux.
    val storeDirectLookup = (if (p.directPhysical)
        io.store.req.valid && !postedStoreRequest && normalStoreReady
        else io.store.req.fire && !postedStoreRequest) && !storeBlocked
    val storeLookupIssue = storeDirectLookup || (storeState === storeBuffered && !storeBlocked)
    // A blocked committed Store cannot select RAM B while a Load uses that port.
    val storeDirectAddress = io.store.req.valid && !postedStoreRequest &&
        normalStoreReady && !storeBlocked
    val storeLookupAddressOwner = storeDirectAddress ||
        (storeState === storeBuffered && !storeBlocked)
    val storeLookupAddress = Mux(storeDirectAddress, io.store.req.bits.paddr, storeRequest.paddr)
    assert(storeDirectAddress === storeDirectLookup)
    val storeArrayWrite = WireDefault(false.B)
    val storeWideWriteActive = compactDataRam.B && storeState === storeWideWrite
    val storeDataWrite = storeArrayWrite || storeWideWriteActive
    val storeMetaUpdate = storeArrayWrite || (storeWideWriteActive && storeWideBeat.map(_ === 3.U).getOrElse(false.B))
    val storeHitNow = VecInit((0 until l1Way).map { way =>
        tagTab(way).doutb === tag(storeRequest.paddr) && validTab(way).rdata(2)
    }).asUInt
    val storeValidWays = VecInit(validTab.map(_.rdata(2))).asUInt
    val storeDirtyWays = VecInit(dirtyTab.map(_.rdata(2))).asUInt
    val storeInvalidWays = ~storeValidWays & ((BigInt(1) << l1Way) - 1).U(l1Way.W)
    val storeVictimWay = Mux(storeInvalidWays.orR, PriorityEncoderOH(storeInvalidWays), lruWay(lruTab.rdata(2)))
    val storeVictimValid = (storeVictimWay & storeValidWays).orR
    val storeVictimDirty = Mux1H(storeVictimWay, storeDirtyWays.asBools)
    val storeVictimPaddr = Cat(Mux1H(storeVictimWay, tagTab.map(_.doutb)), index(storeRequest.paddr), 0.U(l1Offset.W))
    val storeVictimData = dataTab.map(dt => Mux1H(storeVictimWay, dt.map(_.doutb))).getOrElse(0.U(l1LineBits.W))
    val storeException = Mux(
        Mux(storeRequest.wide, storeRequest.paddr(l1Offset - 1, 0).orR || !storeRequest.lineMask.orR,
            misaligned(storeRequest.paddr, storeRequest.size) || !storeRequest.mask.orR) ||
            (storeRequest.uncache &&
                storeRequest.mask =/= (byteMask(storeRequest.size) << storeRequest.paddr(1, 0))),
        6.U,
        0.U
    )
    val storeWord = storeRequest.paddr(l1Offset - 1, 2)
    val scalarStoreLineMask = VecInit.tabulate(l1Line) { byte =>
        storeWord === (byte / 4).U && storeRequest.mask(byte % 4)
    }.asUInt
    val storeLineMask = Mux(storeRequest.wide, storeRequest.lineMask, scalarStoreLineMask)
    val storeLineData = Mux(storeRequest.wide, storeRequest.line, Fill(l1Line / 4, storeRequest.data))
    // Bit 6 records the active interval; bits 0-5 identify its state.
    val maintenanceIdle = (1 << 0).U(7.W)
    val maintenanceReadState = ((1 << 6) | (1 << 1)).U(7.W)
    val maintenanceLookup = ((1 << 6) | (1 << 2)).U(7.W)
    val maintenanceSend = ((1 << 6) | (1 << 3)).U(7.W)
    val maintenanceWait = ((1 << 6) | (1 << 4)).U(7.W)
    val maintenanceDone = (1 << 5).U(7.W)
    val maintenanceState = RegInit(maintenanceIdle)
    val maintenanceSet = RegInit(0.U(l1Index.W))
    val maintenanceWay = RegInit(0.U(log2Ceil(l1Way).W))
    val maintenanceShouldInvalidate = RegInit(false.B)
    val maintenanceRead = maintenanceState(1)
    val maintenanceActive = maintenanceState(6)
    assert(PopCount(maintenanceState(5, 0)) === 1.U)
    assert(maintenanceActive === maintenanceState(4, 1).orR)
    val maintenanceWaySelect = UIntToOH(maintenanceWay, l1Way)
    val maintenanceValid = Mux1H(maintenanceWaySelect, validTab.map(_.rdata(2)))
    val maintenanceDirty = Mux1H(maintenanceWaySelect, dirtyTab.map(_.rdata(2)))
    val maintenanceTag = Mux1H(maintenanceWaySelect, tagTab.map(_.doutb))
    val maintenanceData = if (compactDataRam) {
        sharedLineBuf.get.asUInt
    } else {
        Mux1H(maintenanceWaySelect, dataTab.get.map(_.doutb))
    }
    val maintenanceInvalidate = WireDefault(false.B)
    val maintenanceClean = WireDefault(false.B)
    val maintenanceRequest = Wire(Decoupled(new DMemoryRequest))
    maintenanceRequest.valid := maintenanceState(3)
    maintenanceRequest.bits := 0.U.asTypeOf(new DMemoryRequest)
    maintenanceRequest.bits.paddr := Cat(maintenanceTag, maintenanceSet, 0.U(l1Offset.W))
    maintenanceRequest.bits.victimValid := true.B
    maintenanceRequest.bits.victimLine := maintenanceRequest.bits.paddr(33, l1Offset)
    maintenanceRequest.bits.victimData := maintenanceData
    maintenanceRequest.bits.victimDirty := true.B
    maintenanceRequest.bits.victimOnly := true.B
    io.maintenance.done := maintenanceState(5)

    def advanceMaintenance(): Unit = {
        when(maintenanceWay === (l1Way - 1).U) {
            maintenanceWay := 0.U
            when(maintenanceSet === (l1IndexNum - 1).U) {
                maintenanceState := maintenanceDone
            }.otherwise {
                maintenanceSet := maintenanceSet + 1.U
                maintenanceState := maintenanceReadState
            }
        }.otherwise {
            maintenanceWay := maintenanceWay + 1.U
            maintenanceState := maintenanceReadState
        }
    }

    val pipelineIdle =
        !(requestBufferValid.asUInt.orR || lookupValid.asUInt.orR || executeValid.asUInt.orR ||
            responseValid.asUInt.orR || missUnit.io.busy || storeState =/= storeIdle)
    when(maintenanceState(0)) {
        when(io.maintenance.request && pipelineIdle) {
            maintenanceSet := 0.U
            maintenanceWay := 0.U
            maintenanceShouldInvalidate := io.maintenance.invalidate
            maintReading.foreach(_ := false.B)
            maintReadBeat.foreach(_ := 0.U)
            maintenanceState := maintenanceReadState
        }
    }.elsewhen(maintenanceState(1)) {
        maintenanceState := maintenanceLookup
    }.elsewhen(maintenanceState(2)) {
        if (compactDataRam) {
            val mr = maintReading.get
            val mb = maintReadBeat.get
            when(!mr) {
                when(maintenanceValid && maintenanceDirty) {
                    mr := true.B
                    mb := 0.U
                }.otherwise {
                    maintenanceInvalidate := maintenanceValid && maintenanceShouldInvalidate
                    advanceMaintenance()
                }
            }.otherwise {
                val beatData = Mux1H(maintenanceWaySelect, compactDoutB.get)
                when(mb === 1.U) { sharedLineBuf.get(0) := beatData }
                when(mb === 2.U) { sharedLineBuf.get(1) := beatData }
                when(mb === 3.U) { sharedLineBuf.get(2) := beatData }
                when(mb === 4.U) {
                    sharedLineBuf.get(3) := beatData
                    mr := false.B
                    maintenanceState := maintenanceSend
                }.otherwise {
                    mb := mb + 1.U
                }
            }
        } else {
            when(maintenanceValid && maintenanceDirty) {
                maintenanceState := maintenanceSend
            }.otherwise {
                maintenanceInvalidate := maintenanceValid && maintenanceShouldInvalidate
                advanceMaintenance()
            }
        }
    }.elsewhen(maintenanceState(3)) {
        when(maintenanceRequest.fire) { maintenanceState := maintenanceWait }
    }.elsewhen(maintenanceState(4)) {
        when(io.l2.rsp.fire) {
            maintenanceInvalidate := !io.l2.rsp.bits.error && maintenanceShouldInvalidate
            maintenanceClean := !io.l2.rsp.bits.error
            advanceMaintenance()
        }
    }.elsewhen(maintenanceState(5)) {
        when(!io.maintenance.request) { maintenanceState := maintenanceIdle }
    }

    validTab.foreach(_.raddr(2) := Mux(maintenanceActive, maintenanceSet, index(storeRequest.paddr)))
    dirtyTab.foreach(_.raddr(2) := Mux(maintenanceActive, maintenanceSet, index(storeRequest.paddr)))
    lruTab.raddr(2) := Mux(maintenanceActive, maintenanceSet, index(storeRequest.paddr))

    // ==================== S3 forwarding and completion ====================
    val executeForwardMatch = VecInit((0 until 2).map { lane =>
        io.forward(lane).result.valid && io.forward(lane).result.bits.slot === execute(lane).slot
    })
    val effectiveForwardValid = VecInit((0 until 2).map { lane =>
        execute(lane).forwardValid || (executeValid(lane) && executeForwardMatch(lane))
    })
    val effectiveForwardData = Wire(Vec(2, UInt(32.W)))
    val effectiveForwardMask = Wire(Vec(2, UInt(4.W)))
    val effectiveForwardBlocked = Wire(Vec(2, Bool()))
    for (lane <- 0 until 2) {
        effectiveForwardData(lane) := Mux(
            execute(lane).forwardValid,
            execute(lane).forwardData,
            io.forward(lane).result.bits.data,
        )
        effectiveForwardMask(lane) := Mux(
            execute(lane).forwardValid,
            execute(lane).forwardMask,
            io.forward(lane).result.bits.mask,
        )
        effectiveForwardBlocked(lane) := Mux(
            execute(lane).forwardValid,
            execute(lane).forwardBlocked,
            io.forward(lane).result.bits.blocked,
        )
    }
    val wideReadBusy = if (compactDataRam) {
        wideReadActive.get || (wideReadCapture.get && wideReadCaptureBeat.get =/= 3.U)
    } else {
        false.B
    }
    val forwardComplete = VecInit((0 until 2).map { lane =>
        val laneWideReady = if (lane == 1 && compactDataRam) !wideReadBusy else true.B
        executeValid(lane) && effectiveForwardValid(lane) && laneWideReady
    })
    val fullForward = VecInit((0 until 2).map { lane =>
        !execute(lane).wide && (effectiveForwardMask(lane) & execute(lane).byteEnable) === execute(lane).byteEnable
    })
    val requiresMemory = VecInit((0 until 2).map { lane =>
        forwardComplete(lane) && !execute(lane).translationMiss &&
        execute(lane).exception === 0.U && !effectiveForwardBlocked(lane) &&
        !fullForward(lane) && Mux(
            execute(lane).uncache,
            execute(lane).ioAuthorized,
            !execute(lane).hit.orR
        )
    })
    val staleLookup = VecInit((0 until 2).map { lane =>
        val changedWays = VecInit((0 until l1Way).map { way =>
            execute(lane).generation(way) =/=
                cacheGeneration(index(execute(lane).paddr))(way)
        }).asUInt
        val relevantWays = Mux(execute(lane).hit.orR, execute(lane).hit, Fill(l1Way, 1.U))
        forwardComplete(lane) && execute(lane).exception === 0.U && !execute(lane).uncache &&
        !fullForward(lane) && (changedWays & relevantWays).orR
    })
    val needsMiss = VecInit((0 until 2).map(lane => requiresMemory(lane) && !staleLookup(lane)))
    prefetchMissReady := !missUnit.io.busy && !needsMiss.asUInt.orR &&
        !(requestBufferValid(0) && requestBufferPrefetch(0) ||
          lookupValid(0) && lookup(0).prefetch || executeValid(0) && execute(0).prefetch)

    val missRoundRobin = RegInit(false.B)
    val claimMatches = VecInit((0 until 2).map(lane => needsMiss(lane) &&
        !execute(lane).prefetch && !execute(lane).uncache &&
        execute(lane).paddr(33,l1Offset)===missUnit.io.prefetchLine))
    val claimLane = Mux(claimMatches.asUInt.andR,missRoundRobin,claimMatches(1))
    val claimExecute = Mux(claimLane,execute(1),execute(0))
    missUnit.io.claim.valid := claimMatches.asUInt.orR && !io.flush && missUnit.io.claim.ready
    missUnit.io.claim.bits := 0.U.asTypeOf(new DCachePrefetchClaim(p))
    InheritFields(missUnit.io.claim.bits,claimExecute)
    missUnit.io.claim.bits.lane := claimLane
    missUnit.io.claim.bits.forwardData := Mux(claimLane,effectiveForwardData(1),effectiveForwardData(0))
    missUnit.io.claim.bits.forwardMask := Mux(claimLane,effectiveForwardMask(1),effectiveForwardMask(0)) & claimExecute.byteEnable
    val claimed = VecInit((0 until 2).map(lane => missUnit.io.claim.fire && claimLane===(lane==1).B))
    val bothNeedMiss = needsMiss.asUInt.andR
    val selectedMissLane = Mux(bothNeedMiss,
        Mux(execute(0).prefetch ^ execute(1).prefetch,execute(0).prefetch,missRoundRobin),needsMiss(1))
    val selectedExecute = Mux(selectedMissLane, execute(1), execute(0))
    val laneVictimWay = VecInit((0 until 2).map(lane => execute(lane).victimWay))
    val victimWay = Mux(selectedMissLane, laneVictimWay(1), laneVictimWay(0))
    val laneVictimTag = VecInit((0 until 2).map(lane => execute(lane).victimTag))
    val laneVictimData = if (compactDataRam) None else Some(VecInit((0 until 2).map(lane => execute(lane).victimData.get)))
    val laneVictimDirty = VecInit((0 until 2).map(lane => execute(lane).victimDirty))
    val storeResolveHit = storeState === storeResolve && storeException === 0.U &&
        !storeRequest.uncache && storeLookupResult.hit.orR
    val storeScalarWrite = storeResolveHit && (!compactDataRam.B || !storeRequest.wide)
    val storeWideStart = compactDataRam.B && storeResolveHit && storeRequest.wide
    storeArrayWrite := storeScalarWrite
    val laneStoreVictimConflict = VecInit((0 until 2).map { lane =>
        index(execute(lane).paddr) === index(storeRequest.paddr) &&
            (laneVictimWay(lane) & storeLookupResult.hit).orR
    })
    val storeResolveAllowsLoadMiss = VecInit((0 until 2).map { lane =>
        storeState === storeResolve &&
            (storeException =/= 0.U || (storeScalarWrite && !laneStoreVictimConflict(lane)))
    })
    val missAdmission = VecInit((0 until 2).map { lane =>
        needsMiss(lane) && !missUnit.io.busy && !storeDirectLookup && !io.flush &&
            (storeState === storeIdle || storeResolveAllowsLoadMiss(lane))
    })
    val offerMiss = Mux(selectedMissLane, missAdmission(1), missAdmission(0))
    missUnit.io.allocate.valid := offerMiss
    missUnit.io.allocate.bits := 0.U.asTypeOf(new DCacheMissAllocate(p))
    InheritFields(missUnit.io.allocate.bits, selectedExecute)
    missUnit.io.allocate.bits.lane := selectedMissLane
    missUnit.io.allocate.bits.way := Mux(selectedExecute.uncache, 0.U, victimWay)
    missUnit.io.allocate.bits.forwardData := Mux(selectedMissLane, effectiveForwardData(1), effectiveForwardData(0))
    missUnit.io.allocate.bits.forwardMask :=
        Mux(selectedMissLane, effectiveForwardMask(1), effectiveForwardMask(0)) & selectedExecute.byteEnable
    missUnit.io.allocate.bits.victimValid :=
        Mux(selectedMissLane, execute(1).victimValid, execute(0).victimValid) && !selectedExecute.uncache
    missUnit.io.allocate.bits.victimLine :=
        Cat(Mux(selectedMissLane, laneVictimTag(1), laneVictimTag(0)), index(selectedExecute.paddr))
    missUnit.io.allocate.bits.victimDirty := Mux(selectedMissLane, laneVictimDirty(1), laneVictimDirty(0))

    val storeNeedsMiss = storeState === storeResolve && storeException === 0.U &&
        (storeRequest.uncache || !storeLookupResult.hit.orR)
    when(storeNeedsMiss) {
        missUnit.io.allocate.valid := true.B
        missUnit.io.allocate.bits := 0.U.asTypeOf(new DCacheMissAllocate(p))
        missUnit.io.allocate.bits.store := true.B
        missUnit.io.allocate.bits.paddr := storeRequest.paddr
        missUnit.io.allocate.bits.uncache := storeRequest.uncache
        missUnit.io.allocate.bits.writeCombine := storeRequest.writeCombine
        missUnit.io.allocate.bits.ioAuthorized := true.B
        missUnit.io.allocate.bits.way := Mux(storeRequest.uncache, 0.U, storeLookupResult.victimWay)
        missUnit.io.allocate.bits.storeData := storeRequest.data
        missUnit.io.allocate.bits.storeMask := storeRequest.mask
        missUnit.io.allocate.bits.storeSize := storeRequest.size
        missUnit.io.allocate.bits.wide := storeRequest.wide
        missUnit.io.allocate.bits.storeLine := storeRequest.line
        missUnit.io.allocate.bits.storeLineMask := storeRequest.lineMask
        missUnit.io.allocate.bits.victimValid := storeLookupResult.victimValid && !storeRequest.uncache
        missUnit.io.allocate.bits.victimLine := storeLookupResult.victimLine
        missUnit.io.allocate.bits.victimDirty := storeLookupResult.victimDirty
    }
    missUnit.io.allocate.bits.victimData := (if (compactDataRam) {
        0.U
    } else {
        Mux1H(
            Seq(!storeNeedsMiss && !selectedMissLane, !storeNeedsMiss && selectedMissLane, storeNeedsMiss),
            Seq(laneVictimData.get(0), laneVictimData.get(1), storeLookupResult.victimData.get),
        )
    })

    val missCompletionForLane = VecInit((0 until 2).map { lane =>
        missUnit.io.complete.valid && !missUnit.io.complete.bits.store && !missUnit.io.complete.bits.prefetch &&
        missUnit.io.complete.bits.lane === (lane == 1).B
    })
    val localResponseValid = Wire(Vec(2, Bool()))
    val localResponse = Wire(Vec(2, new DLoadResponse(p)))
    val localResponseFire = Wire(Vec(2, Bool()))
    val executeRelease = Wire(Vec(2, Bool()))
    val responseInputValid = Wire(Vec(2, Bool()))
    val responseInput = Wire(Vec(2, new DLoadResponse(p)))

    for (lane <- 0 until 2) {
        val selectedForAllocation = missAdmission(lane) && selectedMissLane === (lane == 1).B
        val alignedWord = Mux1H(
            execute(lane).hit,
            execute(lane).words,
        )
        val byteOffset = execute(lane).paddr(1, 0)
        val memoryWord = alignedWord >> (byteOffset << 3)
        val shiftedForwardData = effectiveForwardData(lane) >> (byteOffset << 3)
        val shiftedForwardMask = shiftMaskRight(effectiveForwardMask(lane), byteOffset)
        val mergedWord = VecInit((0 until 4).map { byte =>
            Mux(
                shiftedForwardMask(byte),
                shiftedForwardData(8 * byte + 7, 8 * byte),
                memoryWord(8 * byte + 7, 8 * byte)
            )
        }).asUInt

        localResponseValid(lane) := forwardComplete(lane) && !execute(lane).prefetch && !claimed(lane) && !selectedForAllocation && !io.flush
        localResponse(lane) := 0.U.asTypeOf(new DLoadResponse(p))
        localResponse(lane).slot := execute(lane).slot
        localResponse(lane).wide := execute(lane).wide
        localResponse(lane).line := (if (compactDataRam) {
            if (lane == 1) {
                val beat3Now = Mux(
                    wideReadCapture.get && wideReadCaptureBeat.get === 3.U,
                    Mux1H(execute(1).hit, compactDoutB.get),
                    sharedLineBuf.get(3),
                )
                Cat(beat3Now, sharedLineBuf.get(2), sharedLineBuf.get(1), sharedLineBuf.get(0))
            } else {
                0.U
            }
        } else {
            Mux1H(execute(lane).hit, execute(lane).lines.get)
        })
        localResponse(lane).data := extend(mergedWord, execute(lane).mtype)
        localResponse(lane).exception := execute(lane).exception
        localResponse(lane).retry := execute(lane).exception === 0.U &&
            (execute(lane).translationMiss || effectiveForwardBlocked(lane) ||
                (execute(lane).uncache && !execute(lane).ioAuthorized) ||
                requiresMemory(lane) || staleLookup(lane))
        localResponse(lane).uncache := execute(lane).uncache && !execute(lane).translationMiss
        localResponse(lane).atomic := execute(lane).atomic

        responseInputValid(lane) := missCompletionForLane(lane) || localResponseValid(lane)
        responseInput(lane) := localResponse(lane)
        when(missCompletionForLane(lane)) {
            responseInput(lane) := missUnit.io.complete.bits.response
        }
        localResponseFire(lane) := localResponseValid(lane) && !missCompletionForLane(lane)
        // A miss offer implies an idle MissUnit, hence allocate.ready. Completion
        // is only valid in the non-idle respond state, so the two events cannot
        // overlap. Every completed forwarding query therefore releases S3 unless
        // an older completion for the same lane owns this cycle's WB slot.
        executeRelease(lane) := forwardComplete(lane) && !io.flush && !missCompletionForLane(lane)
    }
    missUnit.io.complete.ready := !io.flush

    // The response-valid register alone owns visibility; payload may sample an idle cycle.
    for (lane <- 0 until 2) {
        responseWB(lane) := responseInput(lane)
    }

    for (lane <- 0 until 2) {
        // Select LoadPipeline metadata in parallel with capturing the DCache WB data.
        io.load(lane).wbSelect.valid := responseInputValid(lane) && !io.flush
        io.load(lane).wbSelect.bits.slot := responseInput(lane).slot
        io.load(lane).wbSelect.bits.wide := responseInput(lane).wide
        io.load(lane).wbSelect.bits.exception := responseInput(lane).exception
        io.load(lane).wbSelect.bits.retry := responseInput(lane).retry
        io.load(lane).wbSelect.bits.uncache := responseInput(lane).uncache
        io.load(lane).wbSelect.bits.atomic := responseInput(lane).atomic
    }

    // Each lane has one fixed WB register. Its current response is consumed every
    // cycle, while a new local or miss response replaces it at the same edge.
    when(io.flush) {
        for (lane <- 0 until 2) {
            // The current WB value is visible in this cycle and retires at this edge.
            // Ordinary responses are rejected by LoadPipeline; authorized IO may complete.
            responseValid(lane) := false.B
        }
    }.otherwise {
        for (lane <- 0 until 2) {
            responseValid(lane) := responseInputValid(lane)
        }
    }

    when(offerMiss && missUnit.io.allocate.fire && bothNeedMiss) {
        missRoundRobin := !missRoundRobin
    }

    // ==================== Load input and RAM scheduling ====================
    val executeAvailable = VecInit((0 until 2).map(lane => !executeValid(lane) || executeRelease(lane)))
    val lookupResponseMatch = VecInit((0 until 2).map { lane =>
        io.forward(lane).result.valid && io.forward(lane).result.bits.slot === lookup(lane).slot
    })
    val lookupMove = VecInit((0 until 2).map { lane =>
        lookupValid(lane) && lookupFresh(lane) && executeAvailable(lane) && !io.flush
    })
    val lookupAvailable = VecInit((0 until 2).map(lane => !lookupValid(lane) || lookupMove(lane)))
    val inputFire = VecInit((0 until 2).map(lane => io.load(lane).req.fire || (lane==0).B && injectPrefetch))
    val incomingPrefetch = VecInit(Seq(injectPrefetch,false.B))
    val candidatePrefetch = VecInit((0 until 2).map(lane =>
        Mux(requestBufferValid(lane),requestBufferPrefetch(lane),incomingPrefetch(lane))))
    val candidateValid = Wire(Vec(2, Bool()))
    val rawCandidate = Wire(Vec(2, new DLoadRequest(p)))
    val arrayBlocked = Wire(Vec(2, Bool()))
    val lookupReissue = Wire(Vec(2, Bool()))
    val lookupNeedsRead = Wire(Vec(2, Bool()))
    val loadIssue = Wire(Vec(2, Bool()))
    val arrayRead = Wire(Vec(2, Bool()))
    val arrayAddress = Wire(Vec(2, UInt(34.W)))
    val arrayReissue = Wire(Vec(2, Bool()))
    val arrayBuffered = Wire(Vec(2, Bool()))
    val arrayIncoming = Wire(Vec(2, Bool()))
    val installActive = missUnit.io.install.valid
    for (lane <- 0 until 2) {
        candidateValid(lane) := requestBufferValid(lane) || inputFire(lane)
        rawCandidate(lane) := Mux(requestBufferValid(lane), requestBuffer(lane), incomingRequest(lane))
        arrayBlocked(lane) := maintenanceActive || installActive || storeDataWrite ||
            (if (lane == 1) {
                storeLookupIssue || (if (compactDataRam) victimReadActive || wideReadActive.get else false.B)
            } else {
                false.B
            })
        lookupNeedsRead(lane) := lookupValid(lane) && !lookupFresh(lane)
        lookupReissue(lane) := lookupNeedsRead(lane) && executeAvailable(lane) &&
            !arrayBlocked(lane) && !io.flush
        loadIssue(lane) := candidateValid(lane) && lookupAvailable(lane) &&
            !arrayBlocked(lane) && !io.flush
        io.load(lane).fixedLatency := io.load(lane).req.ready && !lookupValid(lane) &&
            !arrayBlocked(lane) && !io.flush
        arrayRead(lane) := loadIssue(lane) || lookupReissue(lane)
        val reissue = lookupNeedsRead(lane)
        val buffered = !reissue && requestBufferValid(lane)
        val incoming = !reissue && !requestBufferValid(lane)
        arrayReissue(lane) := reissue
        arrayBuffered(lane) := buffered
        arrayIncoming(lane) := incoming
        arrayAddress(lane) := Mux1H(Seq(
            reissue -> Cat(lookup(lane).cacheIndex, lookupAddress(lookup(lane))(l1Offset - 1, 0)),
            buffered -> lookupAddress(requestBuffer(lane)),
            incoming -> lookupAddress(incomingRequest(lane)),
        ))
    }
    if (tlbEnabled) {
        val manage = io.tlb.get
        val translation = dtlb.get
        val asidChanged = translation.io.scopeUpdate.valid
        val storePermission = io.storeTranslation.get.request.bits.permission
        val storeDirect = storePermission.direct
        val storeUsesDTLB = io.storeTranslation.get.request.valid && !storeDirect
        val loadTranslationMiss = Wire(Vec(2, Bool()))

        for (lane <- 0 until 2) {
            val permission = lookup(lane).permission
            val direct = permission.direct
            val loadLookupValid = lookupValid(lane) && lookupFresh(lane)
            translation.io.lookup(lane).valid := loadLookupValid
            translation.io.lookup(lane).bits.vaddr := lookup(lane).vaddr
            val hit = translation.io.response(lane).hit && !asidChanged && !manage.flush
            val miss = lookup(lane).exception === 0.U && !direct && !hit
            val permissionFault = !direct && hit && !MMUPermission.data(
                translation.io.response(lane),
                permission.privilege,
                permission.mxr,
                permission.sum,
                false.B,
            )
            val accessFault = !direct && hit && translation.io.response(lane).pma === PMAAttribute.invalid
            resolvedLookup(lane).paddr := Mux(
                direct,
                Cat(0.U(2.W), lookup(lane).vaddr),
                translation.io.response(lane).paddr
            )
            resolvedLookup(lane).uncache := Mux(
                direct,
                PMA.attribute(Cat(0.U(2.W), lookup(lane).vaddr), p.scratchpadEnabled) =/= PMAAttribute.cached,
                translation.io.response(lane).pma =/= PMAAttribute.cached
            )
            resolvedLookup(lane).exception := Mux(
                lookup(lane).exception =/= 0.U,
                lookup(lane).exception,
                Mux(
                    direct && !PMA.readable(Cat(0.U(2.W), lookup(lane).vaddr), p.scratchpadEnabled),
                    5.U,
                    Mux(permissionFault, 13.U, Mux(accessFault, 5.U, 0.U)),
                )
            )
            resolvedLookup(lane).translationMiss := miss
            loadTranslationMiss(lane) := loadLookupValid && miss
            io.tlbMiss.get(lane).valid := loadTranslationMiss(lane)
            io.tlbMiss.get(lane).bits.vaddr := lookup(lane).vaddr
        }

        translation.io.lookup(2).valid := storeUsesDTLB
        translation.io.lookup(2).bits.vaddr := io.storeTranslation.get.request.bits.vaddr
        when(storeUsesDTLB && io.storeTranslation.get.response.miss && !loadTranslationMiss(1)) {
            io.tlbMiss.get(1).valid := io.storeTranslation.get.response.miss
            io.tlbMiss.get(1).bits.vaddr := io.storeTranslation.get.request.bits.vaddr
            io.tlbMiss.get(1).bits.store := true.B
        }
        // Response calculation is side-effect-free. Keeping request validity out
        // of this cone prevents LS1 occupancy from traversing the DTLB before SQ/ROB.
        val hit = translation.io.response(2).hit && !asidChanged && !manage.flush
        val miss = io.storeTranslation.get.request.bits.exception === 0.U && !storeDirect && !hit
        val readPermitted = MMUPermission.data(
            translation.io.response(2),
            storePermission.privilege,
            storePermission.mxr,
            storePermission.sum,
            false.B,
        )
        val writePermitted = MMUPermission.data(
            translation.io.response(2),
            storePermission.privilege,
            storePermission.mxr,
            storePermission.sum,
            true.B,
        )
        val permissionFault = !storeDirect && hit && Mux(
            io.storeTranslation.get.request.bits.atomic,
            !readPermitted || (!io.storeTranslation.get.request.bits.lr && !writePermitted),
            !writePermitted,
        )
        val accessFault = !storeDirect && hit && translation.io.response(2).pma === PMAAttribute.invalid
        val directAccessFault = Mux(
            io.storeTranslation.get.request.bits.atomic,
            !PMA.readable(Cat(0.U(2.W), io.storeTranslation.get.request.bits.vaddr), p.scratchpadEnabled) ||
                (!io.storeTranslation.get.request.bits.lr &&
                    !PMA.writable(Cat(0.U(2.W), io.storeTranslation.get.request.bits.vaddr), p.scratchpadEnabled)),
            !PMA.writable(Cat(0.U(2.W), io.storeTranslation.get.request.bits.vaddr), p.scratchpadEnabled),
        )
        val faultCause = Mux(io.storeTranslation.get.request.bits.lr, 5.U, 7.U)
        val pageFaultCause = Mux(io.storeTranslation.get.request.bits.lr, 13.U, 15.U)
        io.storeTranslation.get.response.paddr := Mux(
            storeDirect,
            Cat(0.U(2.W), io.storeTranslation.get.request.bits.vaddr),
            translation.io.response(2).paddr
        )
        io.storeTranslation.get.response.uncache := Mux(
            storeDirect,
            PMA.attribute(Cat(0.U(2.W), io.storeTranslation.get.request.bits.vaddr), p.scratchpadEnabled) =/=
                PMAAttribute.cached,
            translation.io.response(2).pma =/= PMAAttribute.cached
        )
        io.storeTranslation.get.response.writeCombine := Mux(
            storeDirect,
            PMA.attribute(Cat(0.U(2.W), io.storeTranslation.get.request.bits.vaddr), p.scratchpadEnabled) ===
                PMAAttribute.uncached,
            translation.io.response(2).pma === PMAAttribute.uncached
        ) && !io.storeTranslation.get.request.bits.atomic
        io.storeTranslation.get.response.exception := Mux(
            io.storeTranslation.get.request.bits.exception =/= 0.U,
            io.storeTranslation.get.request.bits.exception,
            Mux(
                storeDirect && directAccessFault,
                faultCause,
                Mux(permissionFault, pageFaultCause, Mux(accessFault, faultCause, 0.U)),
            )
        )
        io.storeTranslation.get.response.miss := miss
    }

    for (lane <- 0 until 2) {
        // SQ/SB reads are side-effect free. Their eligibility is determined by
        // the registered lookup; translated faults and uncached accesses ignore
        // the returned data after the existing lookup-to-execute boundary.
        // Wide loads resolve Store ordering before issue and do not use scalar forwarding.
        io.forward(lane).query.valid := lookupValid(lane) && lookupFresh(lane) &&
            !lookup(lane).wide && !lookup(lane).prefetch && lookup(lane).exception === 0.U
        io.forward(lane).query.bits.wordAddress := resolvedLookup(lane).paddr(33, 2)
        io.forward(lane).query.bits.slot := resolvedLookup(lane).slot
        io.forward(lane).query.bits.mask := accessMask(resolvedLookup(lane))
        io.forward(lane).query.bits.sqTailOH := resolvedLookup(lane).sqTailOH
        when(io.forward(lane).result.valid && !io.flush) {
            assert(
                (lookupValid(lane) && io.forward(lane).result.bits.slot === lookup(lane).slot) ||
                    (executeValid(lane) && io.forward(lane).result.bits.slot === execute(lane).slot),
                "Forwarding response must match an active DCache stage"
            )
        }
    }

    // ==================== Load pipeline state updates ====================
    when(io.flush) {
        wideReadActive.foreach(_ := false.B)
        wideReadCapture.foreach(_ := false.B)
        for (lane <- 0 until 2) {
            when(requestBufferValid(lane) && !preserved(requestBuffer(lane).uncache, requestBuffer(lane).ioAuthorized)) {
                requestBufferValid(lane) := false.B
            }
            when(lookupValid(lane) && !preserved(lookup(lane).uncache, lookup(lane).ioAuthorized)) {
                lookupValid(lane) := false.B
                lookupFresh(lane) := false.B
            }.elsewhen(lookupValid(lane)) {
                lookupFresh(lane) := false.B
            }
            when(executeValid(lane) && !preserved(execute(lane).uncache, execute(lane).ioAuthorized)) {
                executeValid(lane) := false.B
            }
            when(inputFire(lane) && preserved(io.load(lane).req.bits.uncache, io.load(lane).req.bits.ioAuthorized)) {
                requestBuffer(lane) := incomingRequest(lane)
                requestBufferPrefetch(lane) := incomingPrefetch(lane)
                requestBufferValid(lane) := true.B
            }
        }
    }.otherwise {
        for (lane <- 0 until 2) {
            when(requestBufferValid(lane) && loadIssue(lane)) {
                requestBufferValid(lane) := false.B
            }
            when(inputFire(lane) && !loadIssue(lane)) {
                requestBuffer(lane) := incomingRequest(lane)
                requestBufferPrefetch(lane) := incomingPrefetch(lane)
                requestBufferValid(lane) := true.B
            }

            when(lookupMove(lane)) {
                execute(lane) := 0.U.asTypeOf(new DCacheExecuteStage(p, compactDataRam))
                InheritFields(execute(lane), resolvedLookup(lane))
                execute(lane).prefetch := lookup(lane).prefetch
                execute(lane).hit := hitNow(lane)
                execute(lane).lines.foreach(_ := linesNow.get(lane))
                execute(lane).victimWay := victimWayNow(lane)
                execute(lane).victimValid := (victimWayNow(lane) & validWaysNow(lane)).orR
                execute(lane).victimDirty := Mux1H(victimWayNow(lane), dirtyWaysNow(lane).asBools)
                execute(lane).generation := cacheGeneration(index(resolvedLookup(lane).paddr))
                execute(lane).byteEnable := accessMask(resolvedLookup(lane))
                val noForward = lookup(lane).prefetch || resolvedLookup(lane).translationMiss || resolvedLookup(lane).uncache ||
                    resolvedLookup(lane).exception =/= 0.U ||
                    misaligned(resolvedLookup(lane).paddr, resolvedLookup(lane).mtype(1, 0))
                execute(lane).forwardValid := noForward
                when(resolvedLookup(lane).wide) {
                    execute(lane).forwardValid := true.B
                    execute(lane).forwardMask := 0.U
                    execute(lane).forwardBlocked := false.B
                    assert(!resolvedLookup(lane).uncache && !resolvedLookup(lane).paddr(l1Offset - 1, 0).orR)
                    if (compactDataRam && lane == 0) {
                        assert(false.B, "DCache compact mode expects wide loads on lane 1")
                    }
                    if (compactDataRam && lane == 1) {
                        when(hitNow(1).orR && resolvedLookup(1).exception === 0.U && !resolvedLookup(1).uncache) {
                            sharedLineBuf.get(0) := Mux1H(hitNow(1), compactDoutB.get)
                            wideReadActive.get := true.B
                            wideReadBeat.get := 1.U
                            wideReadCapture.get := false.B
                        }
                    }
                }
                when(resolvedLookup(lane).exception === 0.U &&
                    misaligned(resolvedLookup(lane).paddr, resolvedLookup(lane).mtype(1, 0))) {
                    execute(lane).exception := 4.U
                }
                executeValid(lane) := true.B
            }.elsewhen(executeRelease(lane)) {
                executeValid(lane) := false.B
            }
            when(executeForwardMatch(lane) && !execute(lane).forwardValid &&
                !lookupMove(lane) && !executeRelease(lane)) {
                execute(lane).forwardValid := true.B
                execute(lane).forwardData := io.forward(lane).result.bits.data
                execute(lane).forwardMask := io.forward(lane).result.bits.mask
                execute(lane).forwardBlocked := io.forward(lane).result.bits.blocked
            }

            when(loadIssue(lane)) {
                lookup(lane) := 0.U.asTypeOf(new DCacheLookupStage(p))
                InheritFields(lookup(lane), rawCandidate(lane))
                lookup(lane).prefetch := candidatePrefetch(lane)
                lookup(lane).cacheIndex := index(lookupAddress(rawCandidate(lane)))
                lookup(lane).permission := currentPermission
                lookupValid(lane) := true.B
                lookupFresh(lane) := true.B
            }.elsewhen(lookupMove(lane)) {
                lookupValid(lane) := false.B
                lookupFresh(lane) := false.B
            }.elsewhen(lookupReissue(lane)) {
                lookupFresh(lane) := true.B
            }.elsewhen(lookupValid(lane) && lookupFresh(lane)) {
                lookupFresh(lane) := false.B
            }
        }
    }
    for (lane <- 0 until 2) {
        // lookupFresh implies a live lookup. Permit the payload write on flush:
        // executeValid is cleared independently, so that write is unobservable,
        // while excluding flush and lookupValid from these wide D-input muxes.
        val captureLookupPayload = lookupFresh(lane) && executeAvailable(lane)
        when(captureLookupPayload) {
            execute(lane).victimTag := Mux1H(victimWayNow(lane), tagsNow(lane))
            execute(lane).victimData.foreach(_ := Mux1H(victimWayNow(lane), linesNow.get(lane)))
            execute(lane).words := (if (compactDataRam) {
                VecInit(beatsNow.get(lane).map(beat => beatWord(beat, resolvedLookup(lane).paddr)))
            } else {
                VecInit(linesNow.get(lane).map(line => lineWord(line, resolvedLookup(lane).paddr)))
            })
        }
        when(lookupFresh(lane)) {
            assert(lookupValid(lane), "DCache: fresh lookup must be valid")
        }
    }
    if (tlbEnabled) {
        for (lane <- 0 until 2) {
            when(lookupMove(lane) && !resolvedLookup(lane).translationMiss) {
                assert(
                    resolvedLookup(lane).paddr(l1Offset + l1Index - 1, 0) ===
                        resolvedLookup(lane).vaddr(l1Offset + l1Index - 1, 0),
                    "DCache: translation changed VIPT page-offset index bits"
                )
            }
        }
    }

    // ==================== Store pipeline ====================
    when(io.store.req.fire && !postedStoreRequest) {
        storeRequest := io.store.req.bits
        storeState := Mux(storeBlocked, storeBuffered, storeLookup)
    }
    when(io.store.req.fire && postedStoreRequest) {
        postedResponsePending := true.B
    }
    when(storeResponseFire && postedResponsePending) {
        postedResponsePending := io.store.req.fire && postedStoreRequest
    }
    when(storeLookupIssue) {
        storeState := storeLookup
    }
    when(storeState === storeLookup) {
        // Capture every SRAM result unconditionally. The tag comparison only
        // terminates at the narrow hit register and cannot control MissUnit state.
        storeLookupResult.hit := storeHitNow
        storeLookupResult.victimWay := storeVictimWay
        storeLookupResult.victimValid := storeVictimValid
        storeLookupResult.victimLine := storeVictimPaddr(33, l1Offset)
        storeLookupResult.victimData.foreach(_ := storeVictimData)
        storeLookupResult.victimDirty := storeVictimDirty
        storeState := storeResolve
    }
    when(storeState === storeResolve) {
        when(storeException =/= 0.U) {
            storeResponse.exception := storeException
            storeState := storeRespond
        }.elsewhen(storeScalarWrite) {
            storeResponse.exception := 0.U
            storeState := storeRespond
        }.elsewhen(storeWideStart) {
            storeWideBeat.foreach(_ := 0.U)
            storeState := storeWideWrite
        }.elsewhen(missUnit.io.allocate.fire) {
            storeState := storeMissWait
        }
    }
    if (compactDataRam) {
        when(storeState === storeWideWrite) {
            val wb = storeWideBeat.get
            when(wb === 3.U) {
                storeResponse.exception := 0.U
                storeState := storeRespond
            }.otherwise {
                wb := wb + 1.U
            }
        }
    }
    when(storeState === storeMissWait && missUnit.io.complete.valid && missUnit.io.complete.bits.store) {
        storeResponse := missUnit.io.complete.bits.storeResponse
        storeState := storeRespond
    }
    when(storeResponseFire && !postedResponsePending) {
        // A posted request may be accepted in the same cycle as a normal
        // response, but it belongs exclusively to WriteCombineQueue and must
        // never restart the ordinary store state machine with stale payload.
        val nextNormalStore = io.store.req.fire && !postedStoreRequest
        storeState := Mux(nextNormalStore, Mux(storeBlocked, storeBuffered, storeLookup), storeIdle)
    }

    // ==================== Lower-memory transaction ====================
    val lowerOwnerWriteCombine = RegInit(false.B)
    val lowerPending = RegInit(false.B)
    val lowerLocked = RegInit(false.B)
    // Keep the offered request stable under backpressure and retain the
    // untagged response owner until completion. Existing producers hold data.
    val writeCombineOut = Mux(lowerLocked,lowerOwnerWriteCombine,writeCombineQueue.io.out.valid)
    val missRequestEligible = missUnit.io.memory.req.valid &&
        (lowerLocked || !writeCombineQueue.io.busy)
    val lowerRequestValid = Mux(writeCombineOut,writeCombineQueue.io.out.valid,missRequestEligible)
    val lowerAvailable = !lowerPending || io.l2.rsp.fire
    io.l2.req.valid := lowerAvailable && Mux(
        maintenanceActive,
        maintenanceRequest.valid,
        lowerRequestValid,
    )
    io.l2.req.bits := Mux(
        maintenanceActive,
        maintenanceRequest.bits,
        Mux(writeCombineOut, writeCombineQueue.io.out.bits, missUnit.io.memory.req.bits),
    )
    maintenanceRequest.ready := maintenanceActive && lowerAvailable && io.l2.req.ready
    missUnit.io.memory.req.ready := !maintenanceActive && lowerAvailable &&
        !writeCombineOut && (lowerLocked || !writeCombineQueue.io.busy) && io.l2.req.ready
    writeCombineQueue.io.out.ready := !maintenanceActive && lowerAvailable &&
        writeCombineOut && io.l2.req.ready
    val lowerOfferHeld = io.l2.req.valid && !io.l2.req.ready && !maintenanceActive
    when(lowerOfferHeld) {
        lowerLocked := true.B
        lowerOwnerWriteCombine := writeCombineOut
    }
    when(lowerLocked && !lowerRequestValid) { lowerLocked := false.B }
    when(io.l2.req.fire) {
        lowerLocked := false.B
        lowerOwnerWriteCombine := !maintenanceActive && writeCombineOut
    }.elsewhen(io.l2.rsp.fire && !lowerOfferHeld) {
        lowerOwnerWriteCombine := false.B
    }
    when(io.l2.req.fire || io.l2.rsp.fire) { lowerPending := io.l2.req.fire }
    missUnit.io.memory.rsp.valid := !maintenanceActive && !lowerOwnerWriteCombine && io.l2.rsp.valid
    missUnit.io.memory.rsp.bits := io.l2.rsp.bits
    writeCombineQueue.io.rsp.valid := !maintenanceActive && lowerOwnerWriteCombine && io.l2.rsp.valid
    writeCombineQueue.io.rsp.bits := io.l2.rsp.bits
    io.l2.rsp.ready := Mux(
        maintenanceActive,
        maintenanceState(4),
        Mux(lowerOwnerWriteCombine, writeCombineQueue.io.rsp.ready, missUnit.io.memory.rsp.ready),
    )

    // ==================== Refill and array connections ====================
    missUnit.io.install.ready := (if (compactDataRam) true.B else !io.flush)
    val installFire = missUnit.io.install.fire
    val installCommit = installFire && (!compactDataRam.B || missUnit.io.install.bits.last)
    val installAddressOwner = missUnit.io.install.valid && !storeDataWrite
    val installAddress = Cat(missUnit.io.install.bits.line, 0.U(l1Offset.W))
    val pendingInstallAddress = Cat(missUnit.io.prefetchLine, 0.U(l1Offset.W))
    when(installFire || storeDataWrite) {
        assert(!arrayRead(0) && !arrayRead(1),
            "DCache write cycles cannot launch an array read")
    }
    val tagBLoadAddress = !maintenanceRead && !storeLookupAddressOwner
    val tagBAddress = Mux1H(Seq(
        maintenanceRead,
        !maintenanceRead && storeLookupAddressOwner,
        tagBLoadAddress && arrayReissue(1),
        tagBLoadAddress && arrayBuffered(1),
        tagBLoadAddress && arrayIncoming(1),
    ), Seq(
        maintenanceSet,
        index(storeLookupAddress),
        lookup(1).cacheIndex,
        index(lookupAddress(requestBuffer(1))),
        index(lookupAddress(io.load(1).req.bits)),
    ))
    if (compactDataRam) {
        val wideReadIssue = wideReadActive.get && !maintenanceActive && !installActive &&
            !victimReadActive && !storeDataWrite && !io.flush
        when(!io.flush) {
            when(wideReadIssue) {
                wideReadCapture.get := true.B
                wideReadCaptureBeat.get := wideReadBeat.get
                when(wideReadBeat.get === 3.U) {
                    wideReadActive.get := false.B
                }.otherwise {
                    wideReadBeat.get := wideReadBeat.get + 1.U
                }
            }.otherwise {
                wideReadCapture.get := false.B
            }
            when(wideReadCapture.get) {
                sharedLineBuf.get(wideReadCaptureBeat.get) := Mux1H(execute(1).hit, compactDoutB.get)
            }
        }
        val maintDataRead = maintReading.get && maintReadBeat.get < 4.U
        val installDataWrite = installFire
        val victimDataRead = victimReadActive
        val wideDataRead = wideReadIssue
        val load1DataRead = arrayRead(1)
        assert(
            PopCount(VecInit(Seq(
                maintDataRead,
                installDataWrite,
                victimDataRead,
                storeDataWrite,
                wideDataRead,
                load1DataRead,
            ))) <= 1.U,
            "DCache compact Port B conflict"
        )
        val storeWriteBeat = Mux(storeWideWriteActive, storeWideBeat.get, beatIndex(storeRequest.paddr))
        val scalarStoreBeatMask = VecInit.tabulate(beatBytes) { byte =>
            storeRequest.paddr(beatShift - 1, 2) === (byte / 4).U && storeRequest.mask(byte % 4)
        }.asUInt
        val storeBeatMask = Mux(
            storeWideWriteActive,
            storeRequest.lineMask.asTypeOf(Vec(4, UInt(beatBytes.W)))(storeWideBeat.get),
            scalarStoreBeatMask,
        )
        val storeBeatData = Mux(
            storeWideWriteActive,
            storeRequest.line.asTypeOf(Vec(4, UInt(beatBits.W)))(storeWideBeat.get),
            Fill(beatBytes / 4, storeRequest.data),
        )
        val installBeatData = missUnit.io.install.bits.data
            .asTypeOf(Vec(4, UInt(beatBits.W)))(missUnit.io.install.bits.beat)
        val compactWriteRow = Mux(
            installDataWrite,
            Cat(index(installAddress), missUnit.io.install.bits.beat),
            Cat(index(storeRequest.paddr), storeWriteBeat),
        )
        val compactLoad0Row = Cat(index(arrayAddress(0)), beatIndex(arrayAddress(0)))
        val compactLoad1Row = Cat(index(arrayAddress(1)), beatIndex(arrayAddress(1)))
        val compactPortBOther = !(maintDataRead || installDataWrite || victimDataRead || storeDataWrite || wideDataRead)
        val compactPortBRow = Mux1H(Seq(
            maintDataRead -> Cat(maintenanceSet, maintReadBeat.get(1, 0)),
            installDataWrite -> Cat(index(installAddress), missUnit.io.install.bits.beat),
            victimDataRead -> missUnit.io.victimReadRow,
            storeDataWrite -> Cat(index(storeRequest.paddr), storeWriteBeat),
            wideDataRead -> Cat(index(execute(1).paddr), wideReadBeat.get),
            compactPortBOther -> compactLoad1Row,
        ))
        val compactPortBEn = maintDataRead || installDataWrite || victimDataRead ||
            storeDataWrite || wideDataRead || load1DataRead
        val compactWriteData = Mux(installDataWrite, installBeatData, storeBeatData)
        for (way <- 0 until l1Way) {
            val wayMask16 = Mux(
                installDataWrite,
                Fill(beatBytes, missUnit.io.install.bits.way(way)),
                Mux(storeDataWrite && !storeRequest.uncache && storeLookupResult.hit(way), storeBeatMask, 0.U),
            )
            for (stripe <- 0 until 2) {
                val ram = compactDataTab.get(way)(stripe)
                ram.clka := clock
                ram.addra := compactLoad0Row
                ram.writeAddress := compactWriteRow
                ram.ena := arrayRead(0)
                ram.wea := 0.U
                ram.writeAllA := false.B
                ram.dina := 0.U
                ram.addrb := compactPortBRow
                ram.enb := compactPortBEn
                ram.web := wayMask16(stripe * 8 + 7, stripe * 8)
                ram.writeAllB := false.B
                ram.dinb := compactWriteData(stripe * 64 + 63, stripe * 64)
            }
        }
    } else {
        val dataBLoadAddress = !(maintenanceRead || installAddressOwner ||
            storeLookupAddressOwner || storeArrayWrite)
        val dataBAddressSelect = Seq(
            maintenanceRead,
            !maintenanceRead && installAddressOwner,
            !maintenanceRead && !installAddressOwner && storeLookupAddressOwner,
            !maintenanceRead && !installAddressOwner && !storeLookupAddressOwner && storeArrayWrite,
            dataBLoadAddress && arrayReissue(1),
            dataBLoadAddress && arrayBuffered(1),
            dataBLoadAddress && arrayIncoming(1),
        )
        val dataBAddress = Mux1H(dataBAddressSelect, Seq(
            maintenanceSet,
            index(installAddress),
            index(storeLookupAddress),
            index(storeRequest.paddr),
            lookup(1).cacheIndex,
            index(lookupAddress(requestBuffer(1))),
            index(lookupAddress(io.load(1).req.bits)),
        ))
        assert(PopCount(VecInit(dataBAddressSelect)) === 1.U)
        for (way <- 0 until l1Way) {
            dataTab.get(way).clka := clock
            dataTab.get(way).addra := index(arrayAddress(0))
            dataTab.get(way).writeAddress := Mux(
                missUnit.io.busy,
                index(pendingInstallAddress),
                index(storeRequest.paddr),
            )
            dataTab.get(way).ena := arrayRead(0)
            dataTab.get(way).wea := 0.U
            dataTab.get(way).writeAllA := false.B
            dataTab.get(way).dina := 0.U
            dataTab.get(way).addrb := dataBAddress
            dataTab.get(way).enb := maintenanceRead || installFire || storeLookupIssue || storeArrayWrite || arrayRead(1)
            dataTab.get(way).web := Mux(
                installFire,
                Fill(l1Line, missUnit.io.install.bits.way(way)),
                Mux(
                    storeArrayWrite && !storeRequest.uncache && storeLookupResult.hit(way),
                    storeLineMask,
                    0.U
                )
            )
            dataTab.get(way).writeAllB := false.B
            dataTab.get(way).dinb := Mux(
                installFire,
                missUnit.io.install.bits.data,
                storeLineData
            )
        }
    }
    for (way <- 0 until l1Way) {
        tagTab(way).clka := clock
        tagTab(way).addra := Mux(installAddressOwner, index(installAddress), index(arrayAddress(0)))
        tagTab(way).writeAddress := index(installAddress)
        tagTab(way).ena := installCommit || arrayRead(0)
        tagTab(way).wea := installCommit && missUnit.io.install.bits.way(way)
        tagTab(way).writeAllA := false.B
        tagTab(way).dina := tag(installAddress)
        tagTab(way).addrb := tagBAddress
        tagTab(way).enb := maintenanceRead || storeLookupIssue || arrayRead(1)
        tagTab(way).web := 0.U
        tagTab(way).writeAllB := false.B
        tagTab(way).dinb := 0.U

        validTab(way).wen(0) := maintenanceInvalidate && maintenanceWay === way.U ||
            (installCommit && missUnit.io.install.bits.way(way))
        validTab(way).waddr(0) := Mux(
            maintenanceInvalidate,
            maintenanceSet,
            index(installAddress)
        )
        validTab(way).wdata(0) := !maintenanceInvalidate

        dirtyTab(way).wen(0) := (maintenanceInvalidate || maintenanceClean) && maintenanceWay === way.U ||
            (installCommit && missUnit.io.install.bits.way(way))
        dirtyTab(way).waddr(0) := Mux(
            maintenanceInvalidate || maintenanceClean,
            maintenanceSet,
            index(installAddress)
        )
        dirtyTab(way).wdata(0) := Mux(
            maintenanceInvalidate || maintenanceClean,
            false.B,
            missUnit.io.install.bits.dirty,
        )
        dirtyTab(way).wen(1) := storeMetaUpdate && storeLookupResult.hit(way)
        dirtyTab(way).waddr(1) := index(storeRequest.paddr)
        dirtyTab(way).wdata(1) := true.B
    }

    for (lane <- 0 until 2) {
        val hitCompletion = forwardComplete(lane) && !io.flush && !missCompletionForLane(lane) &&
            execute(lane).exception === 0.U && !execute(lane).uncache && execute(lane).hit.orR
        when(hitCompletion) {
            assert(!(offerMiss && selectedMissLane === (lane == 1).B),
                "DCache hit cannot own a miss allocation")
        }
        lruTab.wen(lane) := hitCompletion
        lruTab.waddr(lane) := index(execute(lane).paddr)
        lruTab.wdata(lane) := !execute(lane).hit(1)
        when(hitCompletion) { assert(PopCount(execute(lane).hit) === 1.U) }
    }
    lruTab.wen(2) := storeMetaUpdate && storeLookupResult.hit.orR
    lruTab.waddr(2) := index(storeRequest.paddr)
    lruTab.wdata(2) := !storeLookupResult.hit(1)
    lruTab.wen(3) := installCommit
    lruTab.waddr(3) := index(installAddress)
    lruTab.wdata(3) := !missUnit.io.install.bits.way(1)
    when(lruTab.wen(2).asBool) { assert(PopCount(storeLookupResult.hit) === 1.U) }
    when(installCommit) { assert(PopCount(missUnit.io.install.bits.way) === 1.U) }
    when(installCommit) {
        val installSet = index(installAddress)
        for (way <- 0 until l1Way) {
            when(missUnit.io.install.bits.way(way)) {
                cacheGeneration(installSet)(way) := cacheGeneration(installSet)(way) + 1.U
            }
        }
    }
    when(storeMetaUpdate) {
        val storeSet = index(storeRequest.paddr)
        for (way <- 0 until l1Way) {
            when(storeLookupResult.hit(way)) {
                cacheGeneration(storeSet)(way) := cacheGeneration(storeSet)(way) + 1.U
            }
        }
    }

    io.idle := !prefetchPending.getOrElse(false.B) && pipelineIdle && maintenanceState(0) && writeCombineQueue.io.empty && !postedResponsePending

    assert(!(installFire && storeDataWrite), "DCache: refill and committed store write overlap")
    for (lane <- 0 until 2) {
        assert(!(loadIssue(lane) && lookupReissue(lane)), "DCache: new lookup and reread overlap")
        when(lookupMove(lane)) {
            assert(PopCount(hitNow(lane)) <= 1.U, "DCache: multiple hits")
        }
    }

    /* Simulation-only counters stay after the cache datapath and invariants. */
    if (observe) {
        val loadVisits = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadHits = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadMisses = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadRetries = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadRetryTranslation = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadRetryForwardBlocked = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadRetryUncachedOrder = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadRetryStaleLookup = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadRetryMissBusy = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadRetryStoreConflict = RegInit(VecInit.fill(2)(0.U(64.W)))
        val loadRetryLaneConflict = RegInit(VecInit.fill(2)(0.U(64.W)))
        val storeVisits = RegInit(0.U(64.W))
        val storeHits = RegInit(0.U(64.W))
        val storeMisses = RegInit(0.U(64.W))
        val missBusyCycles = RegInit(0.U(64.W))
        for (lane <- 0 until 2) {
            val cachedLookup = lookupMove(lane) && resolvedLookup(lane).exception === 0.U &&
                !resolvedLookup(lane).translationMiss && !resolvedLookup(lane).uncache
            when(cachedLookup) {
                loadVisits(lane) := loadVisits(lane) + 1.U
                when(hitNow(lane).orR) { loadHits(lane) := loadHits(lane) + 1.U }
            }
            when(offerMiss && missUnit.io.allocate.fire && selectedMissLane === (lane == 1).B &&
                !selectedExecute.uncache) {
                loadMisses(lane) := loadMisses(lane) + 1.U
            }
            when(localResponseFire(lane) && localResponse(lane).retry) {
                loadRetries(lane) := loadRetries(lane) + 1.U
                when(execute(lane).translationMiss) {
                    loadRetryTranslation(lane) := loadRetryTranslation(lane) + 1.U
                }.elsewhen(effectiveForwardBlocked(lane)) {
                    loadRetryForwardBlocked(lane) := loadRetryForwardBlocked(lane) + 1.U
                }.elsewhen(execute(lane).uncache && !execute(lane).ioAuthorized) {
                    loadRetryUncachedOrder(lane) := loadRetryUncachedOrder(lane) + 1.U
                }.elsewhen(staleLookup(lane)) {
                    loadRetryStaleLookup(lane) := loadRetryStaleLookup(lane) + 1.U
                }.elsewhen(missUnit.io.busy) {
                    loadRetryMissBusy(lane) := loadRetryMissBusy(lane) + 1.U
                }.elsewhen(storeState =/= storeIdle && !storeResolveAllowsLoadMiss(lane)) {
                    loadRetryStoreConflict(lane) := loadRetryStoreConflict(lane) + 1.U
                }.otherwise {
                    loadRetryLaneConflict(lane) := loadRetryLaneConflict(lane) + 1.U
                }
            }
        }
        val cachedStoreLookup = storeState === storeLookup && storeException === 0.U && !storeRequest.uncache
        when(cachedStoreLookup) {
            storeVisits := storeVisits + 1.U
            when(storeHitNow.orR) { storeHits := storeHits + 1.U }
        }
        when(storeNeedsMiss && missUnit.io.allocate.fire && !storeRequest.uncache) {
            storeMisses := storeMisses + 1.U
        }
        when(missUnit.io.busy) { missBusyCycles := missBusyCycles + 1.U }
        io.performance.get.loadVisits := loadVisits
        io.performance.get.loadHits := loadHits
        io.performance.get.loadMisses := loadMisses
        io.performance.get.loadRetries := loadRetries
        io.performance.get.loadRetryTranslation := loadRetryTranslation
        io.performance.get.loadRetryForwardBlocked := loadRetryForwardBlocked
        io.performance.get.loadRetryUncachedOrder := loadRetryUncachedOrder
        io.performance.get.loadRetryStaleLookup := loadRetryStaleLookup
        io.performance.get.loadRetryMissBusy := loadRetryMissBusy
        io.performance.get.loadRetryStoreConflict := loadRetryStoreConflict
        io.performance.get.loadRetryLaneConflict := loadRetryLaneConflict
        io.performance.get.storeVisits := storeVisits
        io.performance.get.storeHits := storeHits
        io.performance.get.storeMisses := storeMisses
        io.performance.get.missBusyCycles := missBusyCycles
        io.debug.get.requestBufferValid := requestBufferValid.asUInt
        io.debug.get.lookupValid := lookupValid.asUInt
        io.debug.get.lookupFresh := lookupFresh.asUInt
        io.debug.get.executeValid := executeValid.asUInt
        io.debug.get.responseValid := responseValid.asUInt
        io.debug.get.forwardQueryValid := io.forward(1).query.valid
        io.debug.get.forwardResultValid := io.forward(1).result.valid
        io.debug.get.lookupResponseMatch := lookupResponseMatch(1)
        io.debug.get.lookupMove := lookupMove(1)
        io.debug.get.executeRelease := executeRelease(1)
        io.debug.get.missBusy := missUnit.io.busy
        io.debug.get.storeState := storeState
        io.debug.get.postedResponsePending := postedResponsePending
        io.debug.get.writeCombineBusy := writeCombineQueue.io.busy
        io.debug.get.lowerOwnerWriteCombine := lowerOwnerWriteCombine
        io.debug.get.flush := io.flush
    }
}
