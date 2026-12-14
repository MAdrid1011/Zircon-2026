import chisel3._
import chisel3.util.{Cat, Valid}
import ZirconConfig._

class ZirconInterrupts extends Bundle {
    val meip = Bool()
    val msip = Bool()
    val mtip = Bool()
    val seip = Bool()
}

class ZirconCoreIO(simulationDebug: Boolean, profile: CoreProfile = CoreProfile.System,
    scratchpadEnabled: Boolean = false) extends Bundle {
    val axi = new AXI4MasterIO(profile.axiDataBits)
    val fault = Output(Bool())
    val scratchpad = if (scratchpadEnabled) Some(new PeScratchpadPort) else None
    val interrupts = if (profile.privileged) Some(Input(new ZirconInterrupts)) else None
    val debug = if (simulationDebug) Some(new ZirconDebugIO(profile.vlen != 0)) else None
}

/** Integration top level. Architectural behavior belongs to the instantiated blocks. */
class ZirconCore(
    val simulationDebug: Boolean = false,
    val ramBackend: DualPortRamBackend = DualPortRamBackend.Vivado,
    val l2Params: L2CacheParams = L2CacheParams(),
    val profile: CoreProfile = CoreProfile.System,
    val scratchpadEnabled: Boolean = false,
    val rtlPrefix: String = "",
    val enableSte: Boolean = false,
) extends Module {
    require(!scratchpadEnabled || profile == CoreProfile.Performance,
        "The native scratchpad port requires the performance profile")
    override val desiredName = s"${rtlPrefix}ZirconCore"
    val io = IO(new ZirconCoreIO(simulationDebug, profile, scratchpadEnabled))

    withModulePrefix(rtlPrefix, includeSeparator = false) {
    val frontendParams = profile.frontend(simulationDebug)
    val issueParams = IssueParams()
    val vectorEnabled = profile.vlen != 0
    val streamEnabled = vectorEnabled && enableSte
    val commitParams = CommitParams(vectorEnabled = vectorEnabled)
    val actualL2Params = if (profile == CoreProfile.Performance) profile.l2 else l2Params
    val frontend = Module(new Frontend(p = frontendParams, c = profile.icache,
        tlbEnabled = profile.privileged, issue = issueParams, ramBackend = ramBackend,
        vectorEnabled = vectorEnabled, enableSte = streamEnabled))
    val middleend = Module(new Middleend(frontendParams = frontendParams, issueParams = issueParams,
        privileged = profile.privileged, vectorEnabled = vectorEnabled, commitParams = commitParams,
        vectorParams = profile.vector, enableSte = streamEnabled))
    val backend = Module(new Backend(issueParams = issueParams, ramBackend = ramBackend,
        observe = simulationDebug, tlbEnabled = profile.privileged,
        atomicEnabled = profile.privileged, dcacheSets = profile.dcacheSets,
        directPhysical = !profile.privileged, vectorEnabled = vectorEnabled, vectorParams = profile.vector,
        scratchpadEnabled = scratchpadEnabled, enableSte = streamEnabled))
    val commit = Module(new Commit(fp = frontendParams, issue = issueParams,
        simulationDebug = simulationDebug, privileged = profile.privileged, cp = commitParams, enableSte = streamEnabled))
    val l2 = Module(new L2Cache(ramBackend = ramBackend, p = actualL2Params, observe = simulationDebug,
        streamEnabled = streamEnabled))
    val bridge = Module(new L2AXI4Bridge(actualL2Params, dataBits = profile.axiDataBits))

    /* Major pipeline blocks exchange one owned interface per module boundary. */
    frontend.io.middle <> middleend.io.frontend
    middleend.io.fpState := (if (profile.privileged) commit.io.csr.state.mstatus(14, 13) else 3.U)
    middleend.io.backend <> backend.io.middleend
    frontend.io.commit <> commit.io.frontend
    middleend.io.commit <> commit.io.middleend
    backend.io.commit <> commit.io.backend
    io.scratchpad.foreach(_ <> backend.io.scratchpad.get)
    io.fault := commit.io.fault
    if (vectorEnabled) {
        backend.io.vector.get.enqueue := middleend.io.vector.get.enqueue
        backend.io.vector.get.streamHead := commit.io.vector.get.streamHead
        backend.io.vector.get.streamRetire := commit.io.vector.get.streamRetire
        backend.io.vector.get.allocate := middleend.io.vector.get.allocate
        middleend.io.vector.get.availableCompute := backend.io.vector.get.availableCompute
        middleend.io.vector.get.availableMemory := backend.io.vector.get.availableMemory
        middleend.io.vector.get.configuration := backend.io.vector.get.configuration
        middleend.io.vector.get.committed := commit.io.vector.get.state
        middleend.io.vector.get.retire := commit.io.vector.get.retire
        commit.io.vector.get.enqueue := middleend.io.vector.get.enqueue
        commit.io.vector.get.completion <> backend.io.vector.get.completion
        commit.io.vector.get.store <> backend.io.vector.get.store
        backend.io.vector.get.ordering <> commit.io.vector.get.ordering
        backend.io.vector.get.roundingMode := commit.io.csr.state.frm
    }
    /* Instruction, data and page-table traffic share the unified L2 and AXI bridge. */
    frontend.io.mem.l2 <> l2.io.icache
    backend.io.l2 <> l2.io.dcache
    l2.io.stream.foreach(_ <> backend.io.streamL2.get)
    l2.io.memory <> bridge.io.memory
    bridge.io.axi <> io.axi

    /* Commit owns CSR state; the core shell supplies time, interrupts and cache-idle status. */
    val timeWords = RegInit(VecInit.fill(4)(0.U(16.W)))
    val timeSubcycle = RegInit(0.U(4.W))
    val timeTick = RegInit(false.B)
    val timeCarry = RegInit(VecInit(true.B, false.B, false.B, false.B))
    /* The platform exposes a 10 MHz timebase while the core runs at 100 MHz. */
    timeTick := timeSubcycle === 8.U
    when(timeSubcycle === 9.U) {
        timeSubcycle := 0.U
    }.otherwise {
        timeSubcycle := timeSubcycle + 1.U
    }
    for (word <- timeWords.indices) {
        timeCarry(word) := (if (word == 0) true.B else timeWords.take(word).map(_.andR).reduce(_ && _))
        when(timeTick && timeCarry(word)) { timeWords(word) := timeWords(word) + 1.U }
    }
    commit.io.csr.time := Cat(timeWords.reverse)
    commit.io.csr.interrupt := io.interrupts.map { irq =>
        val csrIrq = Wire(new CSRInterrupts)
        csrIrq.software := irq.msip
        csrIrq.timer := irq.mtip
        csrIrq.external := irq.meip
        csrIrq.supervisorExternal := irq.seip
        csrIrq
    }.getOrElse(0.U.asTypeOf(new CSRInterrupts))
    commit.io.memoryIdle := backend.io.dcacheIdle && l2.io.idle
    /* FENCE.I invalidates both L1s; SFENCE.VMA cleans DCache for the L2-backed PTW. */
    frontend.io.maintenance.request := commit.io.maintenance.request && commit.io.maintenance.invalidate
    frontend.io.maintenance.invalidate := true.B
    backend.io.maintenance.request := commit.io.maintenance.request
    backend.io.maintenance.invalidate := commit.io.maintenance.invalidate
    val l1MaintenanceDone = backend.io.maintenance.done &&
        (!commit.io.maintenance.invalidate || frontend.io.maintenance.done)
    l2.io.maintenance.request := commit.io.maintenance.request &&
        commit.io.maintenance.invalidate && l1MaintenanceDone
    l2.io.maintenance.invalidate := true.B
    commit.io.maintenance.done := l1MaintenanceDone &&
        (!commit.io.maintenance.invalidate || l2.io.maintenance.done)

    if (profile.privileged) {
    val ptw = Module(new PageTableWalker)
    /* ITLB and DTLB use the same current address-space and privilege controls. */
    val translation = Wire(new AddressTranslationControl)
    translation.enabled := commit.io.csr.state.satp(31) && commit.io.csr.currentPrivilege =/= 3.U
    translation.asid := commit.io.csr.state.satp(30, 22)
    translation.privilege := commit.io.csr.currentPrivilege
    translation.mxr := commit.io.csr.state.mstatus(19)
    translation.sum := commit.io.csr.state.mstatus(18)
    frontend.io.tlb.get.control := translation
    frontend.io.tlb.get.refill := ptw.io.instruction.refill
    frontend.io.tlb.get.flush := commit.io.csr.tlbFlush
    backend.io.dtlb.get.control := translation
    backend.io.dtlb.get.refill := ptw.io.data.refill
    backend.io.dtlb.get.flush := commit.io.csr.tlbFlush

    /* The shared PTW serves both TLBs through dedicated L2 request channels. */
    ptw.io.control := translation
    ptw.io.rootPpn := commit.io.csr.state.satp(21, 0)
    val dataMissFlush = commit.io.backend.flush || commit.io.csr.tlbFlush
    // The ICache keeps an ITLB miss asserted until refill or flush. Capture it
    // before the shared walker so the fetch address does not cross the core
    // into the PTW arbitration and result-register write cone in one cycle.
    val instructionMissStage = RegInit(0.U.asTypeOf(chiselTypeOf(frontend.io.mmu.request)))
    val dataMissStage = RegInit(VecInit.fill(2)(0.U.asTypeOf(Valid(new DTLBMissRequest))))
    when(dataMissFlush) {
        instructionMissStage.valid := false.B
        dataMissStage.foreach(_.valid := false.B)
    }.otherwise {
        instructionMissStage := frontend.io.mmu.request
        dataMissStage := backend.io.dtlbMiss.get
    }
    ptw.io.flush := dataMissFlush
    ptw.io.instruction.miss.valid := instructionMissStage.valid && !dataMissFlush
    ptw.io.instruction.miss.bits := instructionMissStage.bits
    for (lane <- 0 until 2) {
        ptw.io.data.miss(lane).valid := dataMissStage(lane).valid && !dataMissFlush
        ptw.io.data.miss(lane).bits := dataMissStage(lane).bits
    }
    frontend.io.mmu.response.valid := false.B
    frontend.io.mmu.response.bits := 0.U.asTypeOf(new ICacheTranslation)
    ptw.io.iptw <> l2.io.iptw
    ptw.io.dptw <> l2.io.dptw
    } else {
        frontend.io.mmu.response.valid := false.B
        frontend.io.mmu.response.bits := 0.U.asTypeOf(new ICacheTranslation)
        Seq(l2.io.iptw, l2.io.dptw).foreach { port =>
            port.req.valid := false.B
            port.req.bits := 0.U.asTypeOf(port.req.bits)
            port.rsp.ready := true.B
        }
    }

    /* Simulation-only observability stays after all architectural connections. */
    if (simulationDebug) {
        if (vectorEnabled) {
            io.debug.get.vector.get.registers := backend.io.vectorObservation.get
            io.debug.get.vector.get.performance := backend.io.vectorPerformance.get
            io.debug.get.vector.get.retire := commit.io.debug.get.vector.get
            io.debug.get.vector.get.state := commit.io.vector.get.state
            io.debug.get.vector.get.store := commit.io.debug.get.vectorStore.get
        }
        for (lane <- 0 until CommitParams().width) {
            io.debug.get.retire(lane) := commit.io.debug.get.retire(lane)
        }
        io.debug.get.robHeadValid := commit.io.debug.get.robHeadValid
        io.debug.get.robHeadComplete := commit.io.debug.get.robHeadComplete
        io.debug.get.robHeadPc := commit.io.debug.get.robHeadPc
        io.debug.get.trap := commit.io.debug.get.trap
        io.debug.get.privilege := commit.io.csr.currentPrivilege
        io.debug.get.csr := commit.io.csr.state
        io.debug.get.performance.icacheVisit := frontend.io.observe.get.icache.visit
        io.debug.get.performance.icacheHit := frontend.io.observe.get.icache.hit
        io.debug.get.performance.icacheMissCycles := frontend.io.observe.get.icache.missCycle
        io.debug.get.performance.fqBlockedCycles := frontend.io.observe.get.fqBlockedCycles
        io.debug.get.performance.fqEmptyCycles := frontend.io.observe.get.fqEmptyCycles
        io.debug.get.performance.ftqBlockedCycles := middleend.io.performance.get.ftqBlockedCycles
        io.debug.get.performance.integerFreeListBlockedCycles := middleend.io.performance.get.integerFreeListBlockedCycles
        io.debug.get.performance.floatingFreeListBlockedCycles := middleend.io.performance.get.floatingFreeListBlockedCycles
        io.debug.get.performance.dispatchBlockedCycles := middleend.io.performance.get.dispatchBlockedCycles
        io.debug.get.performance.branch := commit.io.debug.get.performance.branch
        io.debug.get.performance.branchFail := commit.io.debug.get.performance.branchFail
        io.debug.get.performance.directJump := commit.io.debug.get.performance.directJump
        io.debug.get.performance.directJumpFail := commit.io.debug.get.performance.directJumpFail
        io.debug.get.performance.call := commit.io.debug.get.performance.call
        io.debug.get.performance.callFail := commit.io.debug.get.performance.callFail
        io.debug.get.performance.ret := commit.io.debug.get.performance.ret
        io.debug.get.performance.retFail := commit.io.debug.get.performance.retFail
        io.debug.get.performance.indirect := commit.io.debug.get.performance.indirect
        io.debug.get.performance.indirectFail := commit.io.debug.get.performance.indirectFail
        io.debug.get.performance.loopTraining := frontend.io.observe.get.loopTraining
        io.debug.get.performance.loopProvider := frontend.io.observe.get.loopProvider
        io.debug.get.performance.loopCorrect := frontend.io.observe.get.loopCorrect
        io.debug.get.performance.robFullCycles := commit.io.debug.get.performance.robFullCycles
        io.debug.get.performance.storeBufferFullCycles := commit.io.debug.get.performance.storeBufferFullCycles
        io.debug.get.performance.storeBufferBusyCycles := commit.io.debug.get.performance.storeBufferBusyCycles
        io.debug.get.performance.issueQueueFullCycles := backend.io.performance.get.issueQueueFullCycles
        io.debug.get.performance.pipelineIssueCycles := backend.io.performance.get.pipelineIssueCycles
        io.debug.get.performance.pipelineOperandWaitCycles := backend.io.performance.get.pipelineOperandWaitCycles
        io.debug.get.performance.pipelineReplayBlockedCycles := backend.io.performance.get.pipelineReplayBlockedCycles
        io.debug.get.performance.pipelineExecutionBlockedCycles := backend.io.performance.get.pipelineExecutionBlockedCycles
        io.debug.get.performance.divideBusyCycles := backend.io.performance.get.divideBusyCycles
        io.debug.get.performance.dcacheLoadVisits := backend.io.performance.get.dcache.loadVisits
        io.debug.get.performance.dcacheLoadHits := backend.io.performance.get.dcache.loadHits
        io.debug.get.performance.dcacheLoadMisses := backend.io.performance.get.dcache.loadMisses
        io.debug.get.performance.dcacheLoadRetries := backend.io.performance.get.dcache.loadRetries
        io.debug.get.performance.dcacheLoadRetryTranslation := backend.io.performance.get.dcache.loadRetryTranslation
        io.debug.get.performance.dcacheLoadRetryForwardBlocked := backend.io.performance.get.dcache.loadRetryForwardBlocked
        io.debug.get.performance.dcacheLoadRetryUncachedOrder := backend.io.performance.get.dcache.loadRetryUncachedOrder
        io.debug.get.performance.dcacheLoadRetryStaleLookup := backend.io.performance.get.dcache.loadRetryStaleLookup
        io.debug.get.performance.dcacheLoadRetryMissBusy := backend.io.performance.get.dcache.loadRetryMissBusy
        io.debug.get.performance.dcacheLoadRetryStoreConflict := backend.io.performance.get.dcache.loadRetryStoreConflict
        io.debug.get.performance.dcacheLoadRetryLaneConflict := backend.io.performance.get.dcache.loadRetryLaneConflict
        io.debug.get.performance.dcacheStoreVisits := backend.io.performance.get.dcache.storeVisits
        io.debug.get.performance.dcacheStoreHits := backend.io.performance.get.dcache.storeHits
        io.debug.get.performance.dcacheStoreMisses := backend.io.performance.get.dcache.storeMisses
        io.debug.get.performance.dcacheMissBusyCycles := backend.io.performance.get.dcache.missBusyCycles
        io.debug.get.performance.l2InstructionVisits := l2.io.performance.get.instructionVisits
        io.debug.get.performance.l2InstructionHits := l2.io.performance.get.instructionHits
        io.debug.get.performance.l2InstructionMisses := l2.io.performance.get.instructionMisses
        io.debug.get.performance.l2DataVisits := l2.io.performance.get.dataVisits
        io.debug.get.performance.l2DataHits := l2.io.performance.get.dataHits
        io.debug.get.performance.l2DataMisses := l2.io.performance.get.dataMisses
        io.debug.get.performance.l2InstructionVictimInsertions := l2.io.performance.get.instructionVictimInsertions
        io.debug.get.performance.l2DataVictimInsertions := l2.io.performance.get.dataVictimInsertions
        io.debug.get.performance.lowerMemoryReads := l2.io.performance.get.lowerMemoryReads
        io.debug.get.performance.lowerMemoryWrites := l2.io.performance.get.lowerMemoryWrites
        io.debug.get.performance.l2EngineBusyCycles := l2.io.performance.get.engineBusyCycles
        io.debug.get.backend := backend.io.debug.get
        io.debug.get.throughput := backend.io.throughput.get
        io.debug.get.memoryIdle := commit.io.memoryIdle
        io.debug.get.l2Idle := l2.io.idle
    }
    }
}

class ZirconRetireTrace extends Bundle {
    val valid = Bool()
    val pc = UInt(32.W)
    val instruction = UInt(32.W)
    val mispredicted = Bool()
    val rd = UInt(5.W)
    val isFp = Bool()
    val writeValid = Bool()
    val value = UInt(32.W)
}

class ZirconDebugIO(vectorEnabled: Boolean = false) extends Bundle {
    val throughput = Output(UInt(11.W))
    val retire = Output(Vec(CommitParams().width, new ZirconRetireTrace))
    val robHeadValid = Output(Bool())
    val robHeadComplete = Output(Bool())
    val robHeadPc = Output(UInt(32.W))
    val trap = Output(Valid(new CommitTrapTrace))
    val privilege = Output(UInt(2.W))
    val csr = Output(new CSRState)
    val performance = Output(new ZirconPerformanceCounters)
    val backend = Output(new BackendDebugIO)
    val memoryIdle = Output(Bool())
    val l2Idle = Output(Bool())
    val vector = if (vectorEnabled) Some(Output(new VectorCoreDebug)) else None
}

class ZirconPerformanceCounters extends Bundle {
    val icacheVisit = UInt(64.W)
    val icacheHit = UInt(64.W)
    val icacheMissCycles = UInt(64.W)
    val fqBlockedCycles = UInt(64.W)
    val fqEmptyCycles = UInt(64.W)
    val ftqBlockedCycles = UInt(64.W)
    val integerFreeListBlockedCycles = UInt(64.W)
    val floatingFreeListBlockedCycles = UInt(64.W)
    val dispatchBlockedCycles = UInt(64.W)
    val branch = UInt(64.W)
    val branchFail = UInt(64.W)
    val directJump = UInt(64.W)
    val directJumpFail = UInt(64.W)
    val call = UInt(64.W)
    val callFail = UInt(64.W)
    val ret = UInt(64.W)
    val retFail = UInt(64.W)
    val indirect = UInt(64.W)
    val indirectFail = UInt(64.W)
    val loopTraining = UInt(64.W)
    val loopProvider = UInt(64.W)
    val loopCorrect = UInt(64.W)
    val robFullCycles = UInt(64.W)
    val storeBufferFullCycles = UInt(64.W)
    val storeBufferBusyCycles = UInt(64.W)
    val issueQueueFullCycles = Vec(IssueQueueIndex.Count, UInt(64.W))
    val pipelineIssueCycles = Vec(IssueQueueIndex.Count, UInt(64.W))
    val pipelineOperandWaitCycles = Vec(IssueQueueIndex.Count, UInt(64.W))
    val pipelineReplayBlockedCycles = Vec(IssueQueueIndex.Count, UInt(64.W))
    val pipelineExecutionBlockedCycles = Vec(IssueQueueIndex.Count, UInt(64.W))
    val divideBusyCycles = UInt(64.W)
    val dcacheLoadVisits = Vec(2, UInt(64.W))
    val dcacheLoadHits = Vec(2, UInt(64.W))
    val dcacheLoadMisses = Vec(2, UInt(64.W))
    val dcacheLoadRetries = Vec(2, UInt(64.W))
    val dcacheLoadRetryTranslation = Vec(2, UInt(64.W))
    val dcacheLoadRetryForwardBlocked = Vec(2, UInt(64.W))
    val dcacheLoadRetryUncachedOrder = Vec(2, UInt(64.W))
    val dcacheLoadRetryStaleLookup = Vec(2, UInt(64.W))
    val dcacheLoadRetryMissBusy = Vec(2, UInt(64.W))
    val dcacheLoadRetryStoreConflict = Vec(2, UInt(64.W))
    val dcacheLoadRetryLaneConflict = Vec(2, UInt(64.W))
    val dcacheStoreVisits = UInt(64.W)
    val dcacheStoreHits = UInt(64.W)
    val dcacheStoreMisses = UInt(64.W)
    val dcacheMissBusyCycles = UInt(64.W)
    val l2InstructionVisits = UInt(64.W)
    val l2InstructionHits = UInt(64.W)
    val l2InstructionMisses = UInt(64.W)
    val l2DataVisits = UInt(64.W)
    val l2DataHits = UInt(64.W)
    val l2DataMisses = UInt(64.W)
    val l2InstructionVictimInsertions = UInt(64.W)
    val l2DataVictimInsertions = UInt(64.W)
    val lowerMemoryReads = UInt(64.W)
    val lowerMemoryWrites = UInt(64.W)
    val l2EngineBusyCycles = UInt(64.W)
}
