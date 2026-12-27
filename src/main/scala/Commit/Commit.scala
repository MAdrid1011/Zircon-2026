import chisel3._
import chisel3.util._
import ZirconConfig._

/** Backend-facing subset owned by Commit. Its directions match BackendIO. */
class BackendCommitIO(bp: BackendParams, load: LoadPipelineParams) extends Bundle {
    val flush = Input(Bool())
    val csrGrant = Flipped(Valid(new CsrIssueGrant(bp)))
    val loadGrant = Flipped(Valid(new LoadIssueGrant(bp)))
    val arith = Vec(2, new ArithCommitIO)
    val mixRob = new MixArithRobIO
    val mixCSR = new CSRExecutionPort
    val ls0 = new LoadCompletionIO(load, withStore = false)
    val ls1 = new LoadCompletionIO(load, withStore = true)
    val store = Flipped(new StoreBufferCacheIO)
    // Same-cycle cached subset of store.request.valid; the selected payload is
    // shared. Native-only immediate vector grants are excluded at their source.
    val cachedStoreValid = Input(Bool())
    val nativeStoreSelected = Input(Bool())
    val atomic = new AtomicBackendIO(bp)
}

/** Architectural CSR inputs and state exported by Commit to the core shell. */
class CommitCSRIO extends Bundle {
    val currentPrivilege = Output(UInt(2.W))
    val time = Input(UInt(64.W))
    val interrupt = Input(new CSRInterrupts)
    val state = Output(new CSRState)
    val tlbFlush = Output(Bool())
}

class CommitIO(
    fp: FrontendParams,
    bp: BackendParams,
    issue: IssueParams,
    load: LoadPipelineParams,
    cp: CommitParams,
    simulationDebug: Boolean,
) extends Bundle {
    /* Ordered execution and allocation interfaces are grouped by their owner. */
    val frontend = Flipped(new FrontendCommitIO(fp))
    val middleend = Flipped(new CommitMiddleendIO(fp, bp, issue.dispatchWidth, cp.width))
    val backend = Flipped(new BackendCommitIO(bp, load))

    /* CSR state is owned by Commit; the shell supplies only time and interrupts. */
    val csr = new CommitCSRIO

    /* This aggregate includes cache/L2 state and is therefore computed by the shell. */
    val memoryIdle = Input(Bool())
    val fault = Output(Bool())

    /* Commit starts cache maintenance required by FENCE.I and SFENCE.VMA. */
    val maintenance = new CacheMaintenanceIO
    val debug = if (simulationDebug) Some(new CommitDebugIO(bp, cp.width, cp.vectorEnabled)) else None
    val vector = if (cp.vectorEnabled) Some(new VectorCommitIO(bp)) else None
}

/** Fields consumed by architectural commit after vector execution completes. */
class CommitVectorCompletion(bp: BackendParams, simulationDebug: Boolean) extends Bundle {
    val robIdx = UInt(bp.robWidth.W)
    val scalarData = if (simulationDebug) Some(UInt(32.W)) else None
    val exception = new BackendException
    val result = UInt((if (simulationDebug) new VectorCSRRetirement().getWidth
        else new CommitVectorResult().getWidth).W)
}

/**
  * Retirement owner for ROB, FTQ, SQ, committed Store buffer and CSR state.
  *
  * A recovery is selected from the three-entry ROB head window, captured, and
  * broadcast one cycle later. The extra cycle removes the ROB-head decision from
  * the Frontend, Middleend, Backend and queue-clear fanout paths.
  */
class Commit(
    val fp: FrontendParams = FrontendParams(),
    val bp: BackendParams = BackendParams(),
    val issue: IssueParams = IssueParams(),
    val load: LoadPipelineParams = LoadPipelineParams(numIntPhys = 64, numFpPhys = 64),
    val cp: CommitParams = CommitParams(),
    val simulationDebug: Boolean = false,
    val privileged: Boolean = true,
) extends Module {
    require(bp == load.backend)
    val io = IO(new CommitIO(fp, bp, issue, load, cp, simulationDebug))

    /* Commit owns all structures whose allocation or removal follows program order. */
    val rob = Module(new ReorderBuffer(fp, bp, issue.dispatchWidth, cp, simulationDebug))
    val ftq = Module(new FetchTargetQueue(fp, issue.dispatchWidth, cp.width))
    val sq = Module(new StoreQueue(fp, bp, load, issue.dispatchWidth, cp))
    val sb = Module(new StoreBuffer(cp, DCacheParams(load.entries)))
    val csr: CSRBase = if (privileged) Module(new CSR) else Module(new PerformanceCSR)
    require(!cp.vectorEnabled || !privileged)
    csr.io.vector.foreach(_.retire := 0.U.asTypeOf(Valid(new VectorCSRRetirement)))
    val privilege = if (privileged) RegInit(3.U(2.W)) else 0.U(2.W)
    val delayedRecovery = RegInit(false.B)
    // The middleend clear uses the opposite register polarity so synthesis does
    // not merge its high-fanout source with the frontend/backend clear source.
    val delayedBackendRecovery = RegInit(false.B)
    val delayedMiddleendRecoveryN = RegInit(true.B)
    val delayedMiddleendRecovery = !delayedMiddleendRecoveryN
    val delayedMiddleendRestore = RegInit(false.B)
    val delayedTlbFlush = RegInit(false.B)

    /* Middleend may advance only through the common ROB/SQ/FTQ availability prefix. */
    ftq.io.allocate := io.middleend.ftqAllocate
    io.middleend.ftqIdx := ftq.io.allocateIdx
    if (fp.observe) {
        io.frontend.ftq.used.get := ftq.io.used
    }

    sq.io.request := io.middleend.request
    rob.io.enqueue := io.middleend.enqueue
    sq.io.enqueue := io.middleend.enqueue
    val ftqAvailable = VecInit((0 until issue.dispatchWidth).map { lane =>
        val packetStarts = PopCount((0 to lane).map { previous =>
            io.middleend.request.packetStart(previous)
        })
        VecInit((0 to lane + 1).map { count =>
            packetStarts === count.U && ftq.io.used <= (fp.ftqDepth - count).U
        }).asUInt.orR
    })
    val vcqHasSpace = WireDefault(true.B)
    val vcqResourceMask = Mux(vcqHasSpace, ~0.U(issue.dispatchWidth.W), 0.U(issue.dispatchWidth.W))
    io.middleend.resourcePrefix := rob.io.availablePrefix & sq.io.availablePrefix & ftqAvailable.asUInt & vcqResourceMask
    for (lane <- 0 until issue.dispatchWidth) {
        io.middleend.allocation(lane).robIdx := rob.io.allocation(lane)
        io.middleend.allocation(lane).sqTail := sq.io.allocation(lane).tail
        io.middleend.allocation(lane).sqIdx := sq.io.allocation(lane).index
    }

    /* Normalize heterogeneous execution results into the ROB completion format. */
    def completion(
        valid: Bool,
        payloadWrite: Bool,
        robIdx: UInt,
        data: UInt,
        exception: BackendException,
        fflags: UInt = 0.U,
        fpFlagsValid: Bool = false.B,
        mispredicted: Bool = false.B,
    ): Valid[ROBWrite] = {
        val result = Wire(Valid(new ROBWrite(CommitIndex.addressWidth(cp.robEntries))))
        result.valid := payloadWrite
        result.bits.address := robIdx(CommitIndex.addressWidth(cp.robEntries) - 1, 0)
        result.bits.complete := valid
        result.bits.data := data
        result.bits.mispredicted := mispredicted
        result.bits.exception := exception
        result.bits.fflags := fflags
        result.bits.fpFlagsValid := fpFlagsValid
        result
    }

    for ((port, index) <- io.backend.arith.zipWithIndex) {
        rob.io.completion(index) := completion(
            port.rob.complete.valid,
            port.rob.writeValid,
            port.rob.complete.bits.robIdx,
            port.rob.complete.bits.data,
            port.rob.complete.bits.exception,
            mispredicted = port.branch.update.valid && port.branch.update.bits.predFail,
        )
    }

    /* Resolved branches update their FTQ packet before retirement produces predictor training. */
    val branchInputs = io.backend.arith.map(_.branch.update)
    for (port <- branchInputs.indices) {
        val input = branchInputs(port)
        ftq.io.commit.branch(port).valid := io.backend.arith(port).branch.writeValid
        ftq.io.commit.branch(port).bits.ftqIdx := input.bits.ftqIdx
        ftq.io.commit.branch(port).bits.slot := input.bits.slot
        ftq.io.commit.branch(port).bits.taken := input.bits.taken
        ftq.io.commit.branch(port).bits.target := input.bits.target
        when(input.valid && !delayedBackendRecovery) {
            assert(io.backend.arith(port).rob.complete.valid)
            assert(input.bits.robIdx === io.backend.arith(port).rob.complete.bits.robIdx)
        }
    }
    /* Atomic shares LS1's completion port while the memory pipelines are quiescent. */
    rob.io.completion(2) := completion(
        io.backend.mixRob.complete.valid,
        io.backend.mixRob.complete.valid,
        io.backend.mixRob.complete.bits.robIdx,
        io.backend.mixRob.complete.bits.data,
        io.backend.mixRob.complete.bits.exception,
        io.backend.mixRob.complete.bits.fflags,
        io.backend.mixRob.complete.bits.fpFlagsValid,
    )
    val ls0Exception = WireDefault(0.U.asTypeOf(new BackendException))
    ls0Exception.valid := io.backend.ls0.rob.bits.exception.orR
    ls0Exception.cause := io.backend.ls0.rob.bits.exception
    ls0Exception.tval := io.backend.ls0.rob.bits.vaddr
    rob.io.completion(3) := completion(
        io.backend.ls0.rob.valid,
        io.backend.ls0.rob.valid,
        io.backend.ls0.rob.bits.robIdx,
        io.backend.ls0.rob.bits.data,
        ls0Exception,
    )
    val ls1Exception = WireDefault(0.U.asTypeOf(new BackendException))
    ls1Exception.valid := io.backend.ls1.rob.bits.exception.orR
    ls1Exception.cause := io.backend.ls1.rob.bits.exception
    ls1Exception.tval := io.backend.ls1.rob.bits.vaddr
    val atomicResponse = io.backend.atomic.response
    val atomicException = WireDefault(0.U.asTypeOf(new BackendException))
    atomicException.valid := atomicResponse.bits.exception.orR
    atomicException.cause := atomicResponse.bits.exception
    atomicException.tval := atomicResponse.bits.vaddr
    rob.io.completion(4) := completion(
        io.backend.ls1.rob.valid || atomicResponse.fire,
        io.backend.ls1.rob.valid || atomicResponse.fire,
        Mux(io.backend.ls1.rob.valid, io.backend.ls1.rob.bits.robIdx, atomicResponse.bits.robIdx),
        Mux(io.backend.ls1.rob.valid, io.backend.ls1.rob.bits.data, atomicResponse.bits.data),
        Mux(io.backend.ls1.rob.valid, ls1Exception, atomicException),
    )
    assert(!(io.backend.ls1.rob.valid && atomicResponse.valid),
        "LS1 and Atomic must not complete in the same cycle")
    atomicResponse.ready := true.B
    rob.io.completion(5) := sq.io.completion(0)
    rob.io.completion(6) := sq.io.completion(1)
    val stagedVectorCompletion = if (cp.vectorEnabled)
        Some(Reg(new CommitVectorCompletion(bp, simulationDebug))) else None
    val stagedVectorCompletionValid = if (cp.vectorEnabled) Some(RegInit(false.B)) else None
    val vectorCompletionCommitValid = WireDefault(false.B)
    io.vector.foreach { vector =>
        vector.completion.ready := !delayedBackendRecovery
        val stage = stagedVectorCompletion.get
        val stageValid = stagedVectorCompletionValid.get
        val acceptedResult = Wire(new CommitVectorResult)
        acceptedResult.configuration := vector.completion.bits.retirement.configuration
        acceptedResult.vl := vector.completion.bits.retirement.vl(8, 0)
        acceptedResult.vtypeVill := vector.completion.bits.retirement.vtype(31)
        acceptedResult.vtypeLow := vector.completion.bits.retirement.vtype(7, 0)
        acceptedResult.fflags := vector.completion.bits.retirement.fflags
        acceptedResult.saturated := vector.completion.bits.retirement.saturated
        when(vector.completion.fire && vector.completion.bits.retirement.configuration) {
            assert(vector.completion.bits.retirement.vl <= 256.U &&
                vector.completion.bits.retirement.vtype(30, 8) === 0.U,
                "CommitVectorResult compact encoding violated")
        }
        when(delayedBackendRecovery) {
            stageValid := false.B
        }.otherwise {
            // The stage drains unconditionally, so it can accept one result
            // every cycle while cutting execution selection from Commit state.
            stageValid := vector.completion.fire
        }
        when(vector.completion.fire) {
            stage.robIdx := vector.completion.bits.robIdx
            stage.scalarData.foreach(_ := vector.completion.bits.scalar.bits.data)
            stage.exception := vector.completion.bits.exception
            stage.result := (if (simulationDebug)
                vector.completion.bits.retirement.asUInt else acceptedResult.asUInt)
        }
        vectorCompletionCommitValid := stageValid && !delayedRecovery
        rob.io.completion(7) := completion(
            vectorCompletionCommitValid,
            vectorCompletionCommitValid,
            stage.robIdx,
            stage.scalarData.getOrElse(0.U),
            stage.exception,
        )
    }

    /* SQ collects speculative stores; SB drains committed stores and supplies byte-wise forwarding. */
    sq.io.address <> io.backend.ls1.storeAddress.get
    sq.io.data <> io.backend.ls1.storeData.get
    for ((loadPort, port) <- Seq(io.backend.ls0 -> 0, io.backend.ls1 -> 1)) {
        sq.io.query(port).request := loadPort.sqQuery
        loadPort.sqResult := sq.io.query(port).response
        sb.io.query(port).request := loadPort.sbQuery
        loadPort.sbResult := sb.io.query(port).response
    }
    sb.io.enqueue <> sq.io.drain
    if (cp.vectorEnabled) {
        val wide = Module(new VectorStoreBuffer(bp, simulationDebug))
        if (simulationDebug) {
            io.debug.get.vectorStore.get := wide.io.observation.get
        }
        wide.io.collect <> io.vector.get.store
        wide.io.commit := sq.io.commit
        wide.io.flush := delayedRecovery
        wide.io.drain <> sb.io.vector.get
        sq.io.vector.get.store.valid := wide.io.collect.fire && !wide.io.collect.bits.addressOnly
        sq.io.vector.get.store.bits := wide.io.collect.bits
        sq.io.vector.get.ordering.tail := io.vector.get.ordering.tail
        sq.io.vector.get.ordering.native := io.vector.get.ordering.native
        sq.io.vector.get.ordering.line := io.vector.get.ordering.line
        wide.io.loadLine := io.vector.get.ordering.line
        wide.io.loadTail := io.vector.get.ordering.tail
        for(port <- 0 until 2) {
            wide.io.scalarLoadLine(port) := PeScratchpadBridge.cachedTaskLine(sb.io.query(port).request.bits.wordAddress)
            wide.io.scalarLoadTail(port) := PriorityEncoder(sb.io.query(port).request.bits.sqTailOH)
            sb.io.scalarVectorClear.get(port) := wide.io.scalarLoadClear(port)
        }
        io.vector.get.ordering.clear := sq.io.vector.get.ordering.clear &&
            Mux(io.vector.get.ordering.native,sb.io.scalarEmpty && wide.io.loadClear,sb.io.empty)
        val wideActive = wide.io.active
        // SB owns selection and never launches a scalar request during a wide
        // drain. Wide cache responses remain local until the whole token ends.
        io.backend.store.request.valid := sb.io.store.request.valid || wide.io.cache.request.valid
        io.backend.nativeStoreSelected := wide.io.cachePayloadSelected && wide.io.cachePayloadNative
        io.backend.cachedStoreValid :=
            (sb.io.store.request.valid || wide.io.preparedRequestValid) &&
                !(wide.io.cachePayloadSelected && wide.io.cachePayloadNative)
        io.backend.store.request.bits := Mux(wide.io.cachePayloadSelected,
            wide.io.cache.request.bits, sb.io.store.request.bits)
        sb.io.store.request.ready := io.backend.store.request.ready
        wide.io.cache.request.ready := io.backend.store.request.ready
        wide.io.cache.response.valid := io.backend.store.response.valid && wideActive
        wide.io.cache.response.bits := io.backend.store.response.bits
        sb.io.store.response.valid := io.backend.store.response.valid && !wideActive
        sb.io.store.response.bits := io.backend.store.response.bits
        io.backend.store.response.ready := wide.io.cache.response.ready || sb.io.store.response.ready
        assert(!(sb.io.store.request.valid && wide.io.cache.request.valid))
        when(wide.io.cache.request.valid) { assert(wide.io.cachePayloadSelected) }
        when(sb.io.store.request.valid) { assert(!wide.io.cachePayloadSelected) }
        when(sb.io.store.request.valid) { assert(!wideActive || wide.io.drain.done) }
    } else {
        io.backend.store <> sb.io.store
        io.backend.cachedStoreValid := sb.io.store.request.valid
        io.backend.nativeStoreSelected := false.B
    }
    /* Retirement stops at the first recovery event and delays its global redirect by one cycle. */
    val trainQueue = Module(new ClusterIndexFIFO(
        new FrontendTraining(fp),
        6,
        cp.width,
        1,
        0,
        0,
        compactEnq = true,
        resetPayload = false,
    ))
    val trainStage = Reg(Vec(cp.width, new FrontendTraining(fp)))
    val trainStageValid = RegInit(0.U(cp.width.W))
    val pendingRecoveryTrain = Reg(new FrontendTraining(fp))
    val pendingRecoveryTrainValid = RegInit(false.B)
    for (port <- 0 until cp.width) {
        trainQueue.io.enq(port).valid := Mux(
            pendingRecoveryTrainValid,
            if (port == 0) true.B else false.B,
            trainStageValid(port),
        )
        val trainPayload = if (port == 0)
            Mux(pendingRecoveryTrainValid, pendingRecoveryTrain, trainStage(port))
        else trainStage(port)
        trainQueue.io.enq(port).bits := trainPayload
    }
    val trainStageAccepted = !pendingRecoveryTrainValid &&
        trainStageValid.orR && trainQueue.io.enq(0).ready
    val trainStageReady = !trainStageValid.orR || trainStageAccepted
    val pendingRecoveryTrainAccepted = pendingRecoveryTrainValid && trainQueue.io.enq(0).ready
    trainQueue.io.flush := false.B
    trainQueue.io.deq(0).ready := io.frontend.ftq.train.ready
    io.frontend.ftq.train.valid := trainQueue.io.deq(0).valid
    io.frontend.ftq.train.bits := trainQueue.io.deq(0).bits
    val trainingSpace = trainStageReady && !pendingRecoveryTrainValid
    val headSystem = rob.io.head(0).valid && rob.io.head(0).bits.isSystem
    val headAtomic = if (privileged) rob.io.head(0).valid && rob.io.head(0).bits.isAtomic else false.B
    val headSystemOp = rob.io.head(0).bits.systemOp
    val fence = headSystem && headSystemOp === SystemOp.FENCE.U
    val fenceI = headSystem && headSystemOp === SystemOp.FENCE_I.U
    // Wait in M-mode for locally enabled interrupts (Dandelion host runtime);
    // in S/U-mode retire WFI as a hint when mstatus.TW=0 (Linux idle / ZirconSim
    // differential compatibility) or trap Illegal Instruction when mstatus.TW=1.
    val wfi = if (privileged) headSystem && headSystemOp === SystemOp.WFI.U && privilege === 3.U else false.B
    // WFI wakes on a locally enabled interrupt, independently of mstatus.MIE.
    // Keep the current foreground context and retire without a recovery flush.
    val wfiWake = (csr.io.state.mip & csr.io.state.mie).orR
    val sfence = if (privileged) headSystem && headSystemOp === SystemOp.SFENCE_VMA.U else false.B
    val committedStoresDrained = sq.io.committedEmpty && sb.io.empty
    val memoryDrained = committedStoresDrained && io.memoryIdle
    io.backend.loadGrant.valid := rob.io.head(0).valid && !rob.io.head(0).bits.complete &&
        committedStoresDrained && !delayedRecovery
    io.backend.loadGrant.bits.robIdx := rob.io.head(0).bits.robIdx
    sq.io.atomic.sqIdx.valid := headAtomic && !delayedRecovery
    sq.io.atomic.sqIdx.bits := rob.io.head(0).bits.sqIdx
    io.backend.atomic.request.valid := headAtomic && !rob.io.head(0).bits.complete &&
        sq.io.atomic.request.valid && sb.io.empty && io.memoryIdle && !delayedRecovery
    io.backend.atomic.request.bits.robIdx := sq.io.atomic.request.bits.robIdx
    io.backend.atomic.request.bits.prd := sq.io.atomic.request.bits.prd
    io.backend.atomic.request.bits.vaddr := sq.io.atomic.request.bits.vaddr
    io.backend.atomic.request.bits.paddr := sq.io.atomic.request.bits.paddr
    io.backend.atomic.request.bits.data := sq.io.atomic.request.bits.data
    io.backend.atomic.request.bits.op := sq.io.atomic.request.bits.op
    io.backend.atomic.request.bits.uncache := sq.io.atomic.request.bits.uncache
    io.backend.atomic.request.bits.exception := sq.io.atomic.request.bits.exception
    val maintenanceStarted = RegInit(false.B)
    val maintenanceInvalidate = RegInit(false.B)
    val cacheMaintenance = fenceI || sfence
    // At the ROB head all older addresses/data have completed. Stop younger
    // issue while draining so their blocked-load replays cannot keep a fence
    // waiting for an idle cache forever. Already accepted requests still drain.
    val fenceDrain = RegNext((fence || cacheMaintenance) && !delayedRecovery, false.B)
    io.backend.atomic.blockMemoryIssue := fenceDrain ||
        headAtomic && sq.io.atomic.request.valid && !delayedRecovery
    when(!cacheMaintenance || delayedRecovery) {
        maintenanceStarted := false.B
        maintenanceInvalidate := false.B
    }.elsewhen(memoryDrained) {
        maintenanceStarted := true.B
        when(!maintenanceStarted) { maintenanceInvalidate := fenceI }
    }
    // Once maintenance starts, its registered kind owns the request until the
    // recovery edge. ROB head decode must not feed the cache/frontend flush tree.
    io.maintenance.request := maintenanceStarted && !delayedRecovery
    io.maintenance.invalidate := maintenanceInvalidate
    val systemReadyNow = Mux(
        cacheMaintenance,
        maintenanceStarted && io.maintenance.done,
        Mux(fence, memoryDrained, !wfi || wfiWake),
    )
    val systemReadyValid = RegInit(false.B)
    val systemReadyRobIdx = Reg(UInt(bp.robWidth.W))
    when(delayedRecovery || !headSystem) {
        systemReadyValid := false.B
    }.otherwise {
        systemReadyValid := systemReadyNow
        when(systemReadyNow) { systemReadyRobIdx := rob.io.head(0).bits.robIdx }
    }
    val systemReady = !headSystem ||
        (systemReadyValid && systemReadyRobIdx === rob.io.head(0).bits.robIdx)
    /* ROB entries retain their FTQ identity; the ordered head window validates it. */
    val ftqHeadSelect = Wire(Vec(cp.width, UInt(cp.width.W)))
    val headMatchesFtq = Wire(Vec(cp.width, Bool()))
    for (lane <- 0 until cp.width) {
        val packetRank = if (lane == 0) 0.U else PopCount((0 until lane).map { previous =>
            rob.io.head(previous).valid && rob.io.head(previous).bits.packetEnd
        })
        ftqHeadSelect(lane) := VecInit((0 until cp.width).map(packet =>
            packetRank === packet.U)).asUInt
        val expectedFtqIdx = Mux1H(ftqHeadSelect(lane).asBools, ftq.io.commit.headIdx)
        val selectedFtqValid = Mux1H(ftqHeadSelect(lane).asBools, ftq.io.commit.head.map(_.valid))
        headMatchesFtq(lane) := selectedFtqValid &&
            expectedFtqIdx === rob.io.head(lane).bits.ftqIdx
    }
    val robHeadPc = VecInit((0 until cp.width).map { lane =>
        val packetPcWord = Mux1H(ftqHeadSelect(lane).asBools,
            ftq.io.commit.head.map(_.bits.record.train.pcWord))
        FrontendMath.blockBase(Cat(packetPcWord, 0.U(2.W)), fp) |
            (rob.io.head(lane).bits.slot << 2)
    })
    val retire = Wire(Vec(cp.width, Bool()))
    val recovery = Wire(Vec(cp.width, Bool()))
    val recoveryCandidate = Wire(Vec(cp.width, Bool()))
    val packetEnd = Wire(Vec(cp.width, Bool()))
    var continue = true.B
    for (lane <- 0 until cp.width) {
        val entry = rob.io.head(lane).bits
        val commitSystem = entry.isSystem &&
            (entry.systemOp <= SystemOp.FENCE_I.U || entry.systemOp >= SystemOp.ECALL.U) &&
            entry.systemOp =/= SystemOp.WFI.U
        val ecall = entry.isSystem && entry.systemOp === SystemOp.ECALL.U
        val ebreak = entry.isSystem && entry.systemOp === SystemOp.EBREAK.U
        val mretIllegal = entry.isSystem && entry.systemOp === SystemOp.MRET.U && privilege =/= 3.U
        val sretIllegal = entry.isSystem && entry.systemOp === SystemOp.SRET.U &&
            !(privilege === 3.U || (privilege === 1.U && !csr.io.state.mstatus(22)))
        val wfiIllegal = entry.isSystem && entry.systemOp === SystemOp.WFI.U &&
            privilege =/= 3.U && csr.io.state.mstatus(21)
        val systemException = if (privileged) ecall || ebreak || mretIllegal || sretIllegal || wfiIllegal else false.B
        val exceptionValid = entry.exception.valid
        val atomic = if (privileged) entry.isAtomic else false.B
        val systemRecovery = if (privileged) commitSystem else entry.isSystem &&
            (entry.systemOp === SystemOp.FENCE.U || entry.systemOp === SystemOp.FENCE_I.U)
        recoveryCandidate(lane) := (if (privileged) exceptionValid else false.B) || entry.mispredicted || systemRecovery ||
            entry.writesExecutionState || atomic || systemException
        val needsFeedback = entry.packetEnd || recoveryCandidate(lane)
        val completed = rob.io.head(lane).valid && entry.complete &&
            (if (lane == 0) systemReady else !headSystem && !entry.isSystem) &&
            (!needsFeedback || trainingSpace)
        val recover = completed && recoveryCandidate(lane)
        packetEnd(lane) := completed && entry.packetEnd
        recovery(lane) := continue && recover
        retire(lane) := continue && completed && !exceptionValid && !systemException
        continue = continue && completed && !recover && !exceptionValid && !entry.isSystem && !atomic
    }
    // Performance tasks have no privileged handler. Only the oldest live
    // exception may fail the task; younger speculative responses remain inert.
    val taskHeadFault = if (privileged) false.B else rob.io.head(0).valid &&
        rob.io.head(0).bits.complete && rob.io.head(0).bits.exception.valid && !delayedRecovery
    io.fault := taskHeadFault || (if (privileged) false.B else
        io.backend.store.response.fire && io.backend.store.response.bits.exception.orR)
    val takeInterrupt = Wire(Bool())
    val retireFire = VecInit(retire.map(_ && !delayedRecovery && !takeInterrupt))
    rob.io.pop := retireFire.asUInt
    io.vector.foreach { vector =>
        // Compact 16-entry program-order vector commit queue replacing the
        // triplicated 64-entry SRAM CommitSideTables (saves 6 SRAM macros/PE).
        val vcqDepth = 16
        val vcqPtrBits = log2Ceil(vcqDepth)
        val resultWidth = if (simulationDebug) (new VectorCSRRetirement).getWidth
            else (new CommitVectorResult).getWidth
        val vcqValid = RegInit(VecInit.fill(vcqDepth)(false.B))
        val vcqRobIdx = Reg(Vec(vcqDepth, UInt(bp.robWidth.W)))
        val vcqDest = Reg(Vec(vcqDepth, new VectorDestination))
        val vcqResult = Reg(Vec(vcqDepth, UInt(resultWidth.W)))
        val vcqHead = RegInit(0.U(vcqPtrBits.W))
        val vcqTail = RegInit(0.U(vcqPtrBits.W))
        val vcqCount = RegInit(0.U((vcqPtrBits + 1).W))
        vcqHasSpace := !vcqCount(vcqPtrBits)

        val vectorRetire = VecInit((0 until cp.width).map(lane =>
            retireFire(lane) && rob.io.head(lane).bits.isVector))
        val retireCount = PopCount(vectorRetire)

        // Pre-index the three oldest FIFO entries from the registered head pointer.
        val h0 = vcqHead
        val h1 = vcqHead + 1.U
        val h2 = vcqHead + 2.U
        val winDest = VecInit(Seq(vcqDest(h0), vcqDest(h1), vcqDest(h2)))
        val winRes = VecInit(Seq(vcqResult(h0), vcqResult(h1), vcqResult(h2)))
        val winRob = VecInit(Seq(vcqRobIdx(h0), vcqRobIdx(h1), vcqRobIdx(h2)))
        val winVld = VecInit(Seq(vcqValid(h0), vcqValid(h1), vcqValid(h2)))

        val laneRank = (0 until cp.width).map {
            case 0 => 0.U(2.W)
            case 1 => Cat(0.U(1.W), vectorRetire(0))
            case lane => PopCount(vectorRetire.take(lane))
        }
        val headDestinations = VecInit((0 until cp.width).map { lane =>
            winDest(laneRank(lane))
        })
        def decodeResult(data: UInt): VectorCSRRetirement = {
            val result = WireDefault(0.U.asTypeOf(new VectorCSRRetirement))
            if (simulationDebug) {
                result := data.asTypeOf(new VectorCSRRetirement)
            } else {
                val stored = data.asTypeOf(new CommitVectorResult)
                result.configuration := stored.configuration
                result.vl := stored.vl.pad(32)
                result.vtype := Cat(stored.vtypeVill, 0.U(23.W), stored.vtypeLow)
                result.fflags := stored.fflags
                result.saturated := stored.saturated
            }
            result
        }
        val headResults = VecInit((0 until cp.width).map { lane =>
            decodeResult(winRes(laneRank(lane)))
        })
        for (lane <- 0 until cp.width) {
            when(vectorRetire(lane)) {
                assert(winVld(laneRank(lane)) &&
                    winRob(laneRank(lane)) === rob.io.head(lane).bits.robIdx,
                    "VectorCommitQueue retirement order mismatch")
            }
        }

        // Write completion payload into the matching in-flight VCQ entry.
        val completeMatch = VecInit((0 until vcqDepth).map { idx =>
            vcqValid(idx) && vcqRobIdx(idx) === stagedVectorCompletion.get.robIdx
        })
        when(vectorCompletionCommitValid) {
            assert(PopCount(completeMatch) === 1.U, "VectorCommitQueue completion must match one live entry")
            for (idx <- 0 until vcqDepth) {
                when(completeMatch(idx)) {
                    vcqResult(idx) := stagedVectorCompletion.get.result
                }
            }
        }

        when(delayedRecovery) {
            vcqHead := 0.U
            vcqTail := 0.U
            vcqCount := 0.U
            vcqValid.foreach(_ := false.B)
        }.otherwise {
            when(retireCount >= 1.U) { vcqValid(h0) := false.B }
            when(retireCount >= 2.U) { vcqValid(h1) := false.B }
            when(retireCount >= 3.U) { vcqValid(h2) := false.B }
            when(vector.enqueue.valid) {
                assert(vcqCount < vcqDepth.U, "VectorCommitQueue overflow")
                vcqValid(vcqTail) := true.B
                vcqRobIdx(vcqTail) := vector.enqueue.bits.scalar.robIdx
                vcqDest(vcqTail) := vector.enqueue.bits.vector.destination
            }
            vcqHead := vcqHead + retireCount
            vcqTail := vcqTail + vector.enqueue.valid.asUInt
            vcqCount := vcqCount + vector.enqueue.valid.asUInt - retireCount
        }

        val configurationRetire = VecInit((0 until cp.width).map(lane =>
            vectorRetire(lane) && headResults(lane).configuration))
        val lastConfiguration = Reverse(PriorityEncoderOH(Reverse(configurationRetire.asUInt)))
        val csrRetire = csr.io.vector.get.retire
        csrRetire.valid := vectorRetire.asUInt.orR
        csrRetire.bits.configuration := configurationRetire.asUInt.orR
        csrRetire.bits.vl := Mux1H(lastConfiguration, headResults.map(_.vl))
        csrRetire.bits.vtype := Mux1H(lastConfiguration, headResults.map(_.vtype))
        csrRetire.bits.fflags := vectorRetire.zip(headResults).map { case (fire, result) =>
            Mux(fire, result.fflags, 0.U)
        }.reduce(_ | _)
        csrRetire.bits.saturated := vectorRetire.zip(headResults).map { case (fire, result) =>
            fire && result.saturated
        }.reduce(_ || _)
        vector.state := csr.io.vector.get.state
        val retired = RegInit(VecInit.fill(cp.width)(0.U.asTypeOf(Valid(new VectorDestination))))
        for (lane <- 0 until cp.width) {
            retired(lane).valid := vectorRetire(lane) && headDestinations(lane).count.orR
            when(vectorRetire(lane)) { retired(lane).bits := headDestinations(lane) }
        }
        vector.retire := retired
        if (simulationDebug) {
            for (lane <- 0 until cp.width) {
                val trace = io.debug.get.vector.get(lane)
                trace.base := headDestinations(lane).base
                trace.count := headDestinations(lane).count
                trace.physical := headDestinations(lane).physical.asUInt
                trace.result := headResults(lane)
            }
        }
    }

    /* Interrupt selection shares the recovery path and obeys privilege delegation. */
    val interruptBits = csr.io.state.mip & csr.io.state.mie
    val machineInterruptEnabled = privilege =/= 3.U || csr.io.state.mstatus(3)
    val supervisorInterruptEnabled = privilege === 0.U || (privilege === 1.U && csr.io.state.mstatus(1))
    val interruptCandidates = Seq(11, 3, 7, 9, 1, 5)
    val interruptEligible = VecInit(interruptCandidates.map { cause =>
        val delegated = csr.io.state.mideleg(cause)
        interruptBits(cause) && Mux(
            delegated && privilege =/= 3.U,
            supervisorInterruptEnabled,
            machineInterruptEnabled && !delegated,
        )
    })
    // Interrupts are already excluded while a System instruction is at the
    // head. Recompute the non-System recovery window without Fence/atomic drain
    // readiness so those mutually exclusive conditions cannot select payload.
    val interruptRecovery = Wire(Vec(cp.width, Bool()))
    var interruptContinue = true.B
    for (lane <- 0 until cp.width) {
        val entry = rob.io.head(lane).bits
        val needsFeedback = entry.packetEnd || recoveryCandidate(lane)
        val completed = rob.io.head(lane).valid && entry.complete &&
            !entry.isSystem && (!needsFeedback || trainingSpace)
        val recover = completed && recoveryCandidate(lane)
        interruptRecovery(lane) := interruptContinue && recover
        interruptContinue = interruptContinue && completed && !recover && !entry.isAtomic
    }
    takeInterrupt := (if (privileged) interruptEligible.asUInt.orR && rob.io.head(0).valid &&
        !interruptRecovery.asUInt.orR && !delayedRecovery && !headSystem && !headAtomic else false.B)
    val interruptCause = Mux1H(interruptEligible, interruptCandidates.map(_.U(5.W)))
    val recoveryValid = (recovery.asUInt.orR || takeInterrupt) && !delayedRecovery
    // Payload selection is independent of readiness. recoveryValid qualifies its
    // use, so memory drain and atomic state need not enter every recovery data bit.
    val recoveryPayloadSelect = PriorityEncoderOH(
        recoveryCandidate.asUInt & VecInit(rob.io.head.map(_.valid)).asUInt
    )
    val recoverySlot = Mux1H(recoveryPayloadSelect, rob.io.head.map(_.bits.slot))
    val recoveryPc = Mux1H(recoveryPayloadSelect, robHeadPc)
    val recoveryWritesSatp = Mux1H(recoveryPayloadSelect, rob.io.head.map(_.bits.writesSatp))
    val recoveryExceptionValid = Mux1H(recoveryPayloadSelect, rob.io.head.map(_.bits.exception.valid))
    val recoveryExceptionCause = Mux1H(recoveryPayloadSelect, rob.io.head.map(_.bits.exception.cause))
    val recoveryFtqSelect = Mux1H(recoveryPayloadSelect.asBools, ftqHeadSelect)
    val recoveryFtq = Mux1H(recoveryFtqSelect.asBools, ftq.io.commit.head.map(_.bits))
    val recoverySelectedFtqIdx = Mux1H(recoveryPayloadSelect,
        rob.io.head.map(_.bits.ftqIdx))
    val recoverySlotOH = UIntToOH(recoverySlot, fp.fetchWidth)
    val recoveryTaken = (recoveryFtq.taken & recoverySlotOH).orR
    val recoveryTarget = Mux1H(recoverySlotOH.asBools, recoveryFtq.targets)
    val recoveryRetirement = Wire(new FrontendRetirement(fp))
    val recoveryMask = recoveryFtq.record.train.mask & VecInit.tabulate(fp.fetchWidth) { slot =>
        slot.U <= recoverySlot
    }.asUInt
    recoveryRetirement.ftqIdx := recoverySelectedFtqIdx
    recoveryRetirement.mask := recoveryMask
    recoveryRetirement.taken := recoveryFtq.taken & recoveryMask
    for (slot <- 0 until fp.fetchWidth) {
        recoveryRetirement.targets(slot) := Mux(
            recoveryFtq.resolved(slot),
            recoveryFtq.targets(slot),
            0.U,
        )
    }
    recoveryRetirement.nextPc := 0.U

    val delayedRetireFtq = RegInit(false.B)
    val delayedRecoveryBase = Reg(UInt(32.W))
    val delayedRecoveryAddFour = Reg(Bool())
    val delayedRetirement = Reg(new FrontendRetirement(fp))
    val delayedFtq = Reg(new FrontendFtqEntry(fp))
    val selectedPc = Mux(takeInterrupt, robHeadPc(0), recoveryPc)
    val selectedWritesSatp = Mux(takeInterrupt, rob.io.head(0).bits.writesSatp, recoveryWritesSatp)
    val selectedExceptionValid = Mux(takeInterrupt, rob.io.head(0).bits.exception.valid, recoveryExceptionValid)
    val selectedExceptionCause = Mux(takeInterrupt, rob.io.head(0).bits.exception.cause, recoveryExceptionCause)
    def selectedSystemKind(op: UInt): Bool = Mux(
        takeInterrupt,
        rob.io.head(0).bits.isSystem && rob.io.head(0).bits.systemOp === op,
        Mux1H(recoveryPayloadSelect, rob.io.head.map { head =>
            head.bits.isSystem && head.bits.systemOp === op
        }),
    )
    val selectedEcall = if (privileged) selectedSystemKind(SystemOp.ECALL.U) else false.B
    val selectedEbreak = if (privileged) selectedSystemKind(SystemOp.EBREAK.U) else false.B
    val selectedMret = if (privileged) selectedSystemKind(SystemOp.MRET.U) else false.B
    val selectedSret = if (privileged) selectedSystemKind(SystemOp.SRET.U) else false.B
    val selectedWfi = if (privileged) selectedSystemKind(SystemOp.WFI.U) else false.B
    val selectedMretIllegal = selectedMret && privilege =/= 3.U
    val selectedSretIllegal = selectedSret &&
        !(privilege === 3.U || (privilege === 1.U && !csr.io.state.mstatus(22)))
    val selectedWfiIllegal = selectedWfi && privilege =/= 3.U && csr.io.state.mstatus(21)
    val selectedSystemException =
        selectedEcall || selectedEbreak || selectedMretIllegal || selectedSretIllegal || selectedWfiIllegal
    val trapCause = Mux(
        takeInterrupt,
        Cat(1.U(1.W), 0.U(26.W), interruptCause),
        Mux(
            selectedEcall,
            Mux(privilege === 0.U, 8.U, Mux(privilege === 1.U, 9.U, 11.U)),
            Mux(selectedEbreak, 3.U, Mux(selectedMretIllegal || selectedSretIllegal || selectedWfiIllegal, 2.U, selectedExceptionCause)),
        ),
    )
    val trap = if (privileged) takeInterrupt || selectedExceptionValid || selectedSystemException else false.B
    val delegatedInterrupt = Mux1H(
        VecInit.tabulate(32)(cause => interruptCause === cause.U),
        csr.io.state.mideleg.asBools,
    )
    val delegatedException = Mux1H(
        VecInit.tabulate(32)(cause => trapCause(4, 0) === cause.U),
        csr.io.state.medeleg.asBools,
    )
    val delegatedTrap = privilege =/= 3.U && Mux(takeInterrupt, delegatedInterrupt, delegatedException)
    val vectorOffset = Cat(0.U(25.W), interruptCause, 0.U(2.W))
    def interruptVectorTarget(vector: UInt): UInt = {
        val base = Cat(vector(31, 2), 0.U(2.W))
        val vectored = BLevelPAdder32.sum(base, vectorOffset, 0.U)
        Mux(vector(1, 0) === 1.U, vectored, base)
    }
    val interruptTarget = Mux(
        privilege =/= 3.U && delegatedInterrupt,
        interruptVectorTarget(csr.io.state.stvec),
        interruptVectorTarget(csr.io.state.mtvec),
    )
    val exceptionVector = Mux(
        privilege =/= 3.U && delegatedException,
        csr.io.state.stvec,
        csr.io.state.mtvec,
    )
    val trapTarget = Mux(takeInterrupt, interruptTarget, Cat(exceptionVector(31, 2), 0.U(2.W)))
    val returnTarget = Mux(selectedSret, csr.io.state.sepc, csr.io.state.mepc)

    delayedRecovery := recoveryValid
    delayedBackendRecovery := recoveryValid
    delayedMiddleendRecoveryN := !recoveryValid
    delayedTlbFlush := recoveryValid && (sfence || (selectedWritesSatp && !trap))
    // Rename restoration follows the global clear so it sees the committed map
    // and free-list tail after the final registered retirement update.
    delayedMiddleendRestore := delayedMiddleendRecovery
    delayedRetireFtq := recoveryValid && !trap && !takeInterrupt
    val returnFromTrap = selectedMret || selectedSret
    delayedRecoveryBase := Mux1H(
        Seq(
            trap,
            !trap && returnFromTrap,
            !trap && !returnFromTrap && recoveryTaken,
            !trap && !returnFromTrap && !recoveryTaken,
        ),
        Seq(trapTarget, returnTarget, recoveryTarget, selectedPc),
    )
    delayedRecoveryAddFour := !trap && !selectedMret && !selectedSret && !recoveryTaken
    delayedRetirement := recoveryRetirement
    delayedFtq := recoveryFtq
    val delayedSequentialPc = BLevelPAdder32.sum(delayedRecoveryBase, 4.U, 0.U)
    val delayedRecoveryPc = Mux(delayedRecoveryAddFour, delayedSequentialPc, delayedRecoveryBase)

    /* Completed packets use their ROB-owned FTQ index; predictor feedback crosses a register boundary. */
    val normalPacketEnd = Wire(Vec(cp.width, Bool()))
    val normalRetirements = Wire(Vec(cp.width, new FrontendRetirement(fp)))
    val ftqPop = Wire(Vec(cp.width, Bool()))
    val normalFeedback = Seq.fill(cp.width)(Module(new CommitRecovery(fp)))
    def connectFeedback(
        feedback: CommitRecovery,
        valid: Bool,
        retirement: FrontendRetirement,
        entry: FrontendFtqEntry,
    ): Unit = {
        feedback.io.valid := valid
        feedback.io.retire.mask := retirement.mask
        feedback.io.retire.taken := retirement.taken
        feedback.io.retire.targets := retirement.targets
        feedback.io.retire.nextPc := retirement.nextPc
        feedback.io.record.pcWord := entry.record.train.pcWord
        feedback.io.record.kinds := entry.record.train.kinds
        feedback.io.record.meta := entry.record.train.meta
        feedback.io.record.earlyDirections := entry.record.train.earlyDirections
    }
    for (lane <- 0 until cp.width) {
        normalPacketEnd(lane) := retireFire(lane) && packetEnd(lane) && !recovery(lane)
    }
    val normalPacketFire = VecInit((0 until cp.width).map { packet =>
        (0 until cp.width).map { lane =>
            normalPacketEnd(lane) && ftqHeadSelect(lane)(packet)
        }.reduce(_ || _)
    })
    for (packet <- 0 until cp.width) {
        val ftqEntry = ftq.io.commit.head(packet).bits
        normalRetirements(packet).ftqIdx := ftq.io.commit.headIdx(packet)
        normalRetirements(packet).mask := ftqEntry.record.train.mask
        normalRetirements(packet).taken := ftqEntry.taken & normalRetirements(packet).mask
        normalRetirements(packet).nextPc := ftqEntry.record.nextPc
        for (slot <- 0 until fp.fetchWidth) {
            normalRetirements(packet).targets(slot) := Mux(
                ftqEntry.resolved(slot),
                ftqEntry.targets(slot),
                0.U,
            )
        }
        connectFeedback(
            normalFeedback(packet),
            normalPacketFire(packet),
            normalRetirements(packet),
            ftqEntry,
        )
    }
    assert(PopCount(normalPacketFire) === PopCount(normalPacketEnd))
    FIFOUtil.assertPrefix(normalPacketFire.toSeq, "Normal FTQ retirements must be ordered")
    val ftqPopCount = PopCount(normalPacketFire)
    for (packet <- 0 until cp.width) { ftqPop(packet) := ftqPopCount > packet.U }
    ftq.io.commit.pop := ftqPop.asUInt

    val delayedFeedback = Module(new CommitRecovery(fp))
    val delayedFeedbackRetirement = WireDefault(delayedRetirement)
    delayedFeedbackRetirement.nextPc := delayedRecoveryPc
    connectFeedback(
        delayedFeedback,
        delayedRecovery && delayedRetireFtq,
        delayedFeedbackRetirement,
        delayedFtq,
    )

    /* Normal events are already ordered by FTQ bank head; recovery remains independent. */
    require(cp.width == 3, "frontend predictor state retirement is three packets wide")
    val delayedNormalStateValid = RegInit(0.U(cp.width.W))
    val delayedNormalState = Reg(Vec(cp.width, new FrontendStateEvent(fp)))
    delayedNormalStateValid := normalPacketFire.asUInt
    delayedNormalState := VecInit(normalFeedback.map(_.io.state.bits))
    val delayedNormalCount = PopCount(delayedNormalStateValid)
    for (port <- 0 until cp.width) {
        io.frontend.ftq.retire(port).valid := delayedNormalStateValid(port)
        io.frontend.ftq.retire(port).bits := delayedNormalState(port)
    }
    io.frontend.ftq.recovery := delayedFeedback.io.state
    when(delayedRecovery) {
        assert(delayedNormalCount + delayedFeedback.io.state.valid <= cp.width.U)
    }

    val recoveryTrain = delayedFeedback.io.train.valid
    val normalTrainValid = VecInit(normalFeedback.map(_.io.train.valid))
    when(trainStageReady) {
        trainStageValid := normalTrainValid.asUInt
        for (lane <- 0 until cp.width) {
            // Validity controls observability; an invalid payload may be overwritten.
            trainStage(lane) := normalFeedback(lane).io.train.bits
        }
    }
    when(pendingRecoveryTrainAccepted) {
        pendingRecoveryTrainValid := false.B
    }
    when(recoveryTrain) {
        pendingRecoveryTrain := delayedFeedback.io.train.bits
        pendingRecoveryTrainValid := true.B
    }
    assert(!(pendingRecoveryTrainValid && recoveryTrain))

    ftq.io.commit.flush := delayedRecovery
    io.frontend.rob.redirect.valid := delayedRecovery
    io.frontend.rob.redirect.bits.pc := delayedRecoveryPc

    /* Rename release is registered so recovery restores after the final retirement update. */
    val retireDestinations = RegInit(VecInit.fill(cp.width)(0.U.asTypeOf(Valid(new MiddleendCommitDestination(bp)))))
    for (lane <- 0 until cp.width) {
        val destination = rob.io.head(lane).bits.destination
        retireDestinations(lane).valid := retireFire(lane) && destination.writesPhysical
        when(retireFire(lane)) { retireDestinations(lane).bits := rob.io.head(lane).bits.destination }
        io.middleend.retire(lane) := retireDestinations(lane)
        sq.io.commit(lane).valid := retireFire(lane) &&
            (rob.io.head(lane).bits.isStore || rob.io.head(lane).bits.isAtomic)
        sq.io.commit(lane).bits := rob.io.head(lane).bits.sqIdx
    }

    rob.io.clear := delayedRecovery
    sq.io.flush := delayedRecovery
    io.middleend.flush := delayedMiddleendRecovery
    io.middleend.restore := delayedMiddleendRestore
    io.backend.flush := delayedBackendRecovery

    /* CSR execution is serialized at the ROB head; architectural CSR effects commit here. */
    val csrGrantValid = RegNext(
        rob.io.head(0).valid && !rob.io.head(0).bits.complete && rob.io.head(0).bits.isSystem && !delayedRecovery,
        false.B,
    )
    val csrGrantIndex = RegEnable(rob.io.head(0).bits.robIdx, rob.io.head(0).valid && rob.io.head(0).bits.isSystem)
    io.backend.csrGrant.valid := csrGrantValid && !delayedRecovery
    io.backend.csrGrant.bits.robIdx := csrGrantIndex
    io.backend.mixCSR.rsp := csr.io.rsp
    io.backend.mixCSR.frm := csr.io.state.frm
    csr.io.req := io.backend.mixCSR.req
    csr.io.commit := io.backend.mixCSR.commit
    val ordinaryRetired = PopCount(retireFire.zip(rob.io.head).map { case (fire, entry) =>
        fire && (if (privileged) !entry.bits.isSystem else true.B)
    })
    val delayedOrdinaryRetired = RegNext(ordinaryRetired, 0.U)
    csr.io.retired := (if (privileged) Mux(
        io.backend.mixCSR.commit,
        Mux(csr.io.rsp.bits.illegal, 0.U, 1.U),
        delayedOrdinaryRetired,
    ) else delayedOrdinaryRetired)
    csr.io.time := io.csr.time
    csr.io.interrupt := io.csr.interrupt
    csr.io.fp.valid := retireFire.zip(rob.io.head).map { case (fire, entry) =>
        fire && entry.bits.fpDirty
    }.reduce(_ || _)
    csr.io.fp.bits.flags := retireFire.zip(rob.io.head).map { case (fire, entry) =>
        Mux(fire && entry.bits.fpFlagsValid, entry.bits.fflags, 0.U)
    }.reduce(_ | _)
    csr.io.fp.bits.dirty := csr.io.fp.valid
    val acceptedTrap = Wire(Valid(new CSRTrap))
    acceptedTrap.valid := recoveryValid && trap
    acceptedTrap.bits.supervisor := delegatedTrap
    acceptedTrap.bits.pcWord := selectedPc(31, 2)
    acceptedTrap.bits.cause := trapCause
    val candidateTrapTval = rob.io.head.zipWithIndex.map { case (head, lane) =>
        val entry = head.bits
        val ecall = entry.isSystem && entry.systemOp === SystemOp.ECALL.U
        val ebreak = entry.isSystem && entry.systemOp === SystemOp.EBREAK.U
        val illegalMret = entry.isSystem && entry.systemOp === SystemOp.MRET.U && privilege =/= 3.U
        val illegalSret = entry.isSystem && entry.systemOp === SystemOp.SRET.U &&
            !(privilege === 3.U || (privilege === 1.U && !csr.io.state.mstatus(22)))
        val illegalWfi = entry.isSystem && entry.systemOp === SystemOp.WFI.U &&
            privilege =/= 3.U && csr.io.state.mstatus(21)
        // Decode recognizes only these exact xRET encodings.
        Mux(ecall, 0.U, Mux(ebreak, robHeadPc(lane),
            Mux(illegalMret, "h30200073".U,
                Mux(illegalSret, "h10200073".U,
                    Mux(illegalWfi, "h10500073".U, entry.exception.tval)))))
    }
    acceptedTrap.bits.tval := Mux(takeInterrupt, 0.U, Mux1H(recoveryPayloadSelect, candidateTrapTval))
    val acceptedXret = Wire(Valid(Bool()))
    acceptedXret.valid := recoveryValid && !trap && (selectedMret || selectedSret)
    acceptedXret.bits := selectedSret
    val trapPrivilege = RegEnable(privilege, acceptedTrap.valid)
    val delayedTrap = RegNext(acceptedTrap, 0.U.asTypeOf(Valid(new CSRTrap)))
    val delayedXret = RegNext(acceptedXret, 0.U.asTypeOf(Valid(Bool())))
    csr.io.trap := delayedTrap
    csr.io.xret := delayedXret
    csr.io.privilege := Mux(delayedTrap.valid, trapPrivilege, privilege)
    if (privileged) { when(acceptedTrap.valid) {
        privilege := Mux(acceptedTrap.bits.supervisor, 1.U, 3.U)
    }.elsewhen(acceptedXret.valid) {
        privilege := Mux(
            selectedSret,
            Mux(csr.io.state.mstatus(8), 1.U, 0.U),
            csr.io.state.mstatus(12, 11),
        )
    } }
    // SATP changes become visible only after all younger work is discarded and the
    // frontend redirects to the next instruction under the new translation regime.
    io.csr.tlbFlush := delayedTlbFlush
    io.csr.currentPrivilege := privilege
    io.csr.state := csr.io.state

    when(recoveryValid && !takeInterrupt) {
        assert(PopCount(recovery) === 1.U)
    }
    when(acceptedTrap.valid) {
        assert(!retireFire.asUInt.orR, "Trap acceptance and instruction retirement must not share a cycle")
    }
    for (lane <- 0 until cp.width) {
        when(rob.io.head(lane).valid && !delayedRecovery) {
            assert(headMatchesFtq(lane), "ROB and FTQ retirement order must match")
        }
    }
    if (simulationDebug) {
        val debug = io.debug.get
        val branchCount = RegInit(0.U(64.W))
        val branchFailCount = RegInit(0.U(64.W))
        val directJumpCount = RegInit(0.U(64.W))
        val directJumpFailCount = RegInit(0.U(64.W))
        val callCount = RegInit(0.U(64.W))
        val callFailCount = RegInit(0.U(64.W))
        val retCount = RegInit(0.U(64.W))
        val retFailCount = RegInit(0.U(64.W))
        val indirectCount = RegInit(0.U(64.W))
        val indirectFailCount = RegInit(0.U(64.W))
        val storeBufferFullCycles = RegInit(0.U(64.W))
        val storeBufferBusyCycles = RegInit(0.U(64.W))
        val retiredBranch = VecInit(retireFire.zip(rob.io.head).map { case (fire, entry) =>
            fire && entry.bits.instruction(6, 0) === "h63".U
        })
        val retiredCall = VecInit(retireFire.zip(rob.io.head).map { case (fire, entry) =>
            val instruction = entry.bits.instruction
            val rd = instruction(11, 7)
            fire && (instruction(6, 0) === "h6f".U || instruction(6, 0) === "h67".U) &&
                (rd === 1.U || rd === 5.U)
        })
        val retiredDirectJump = VecInit(retireFire.zip(rob.io.head).map { case (fire, entry) =>
            val instruction = entry.bits.instruction
            val rd = instruction(11, 7)
            fire && instruction(6, 0) === "h6f".U && rd =/= 1.U && rd =/= 5.U
        })
        val retiredRet = VecInit(retireFire.zip(rob.io.head).map { case (fire, entry) =>
            val instruction = entry.bits.instruction
            fire && instruction(6, 0) === "h67".U && instruction(11, 7) === 0.U &&
                (instruction(19, 15) === 1.U || instruction(19, 15) === 5.U)
        })
        val retiredIndirect = VecInit(retireFire.zip(rob.io.head).map { case (fire, entry) =>
            val instruction = entry.bits.instruction
            val rd = instruction(11, 7)
            val rs1 = instruction(19, 15)
            val call = rd === 1.U || rd === 5.U
            val ret = rd === 0.U && (rs1 === 1.U || rs1 === 5.U)
            fire && instruction(6, 0) === "h67".U && !call && !ret
        })
        val retiredPredictionFail = VecInit(retireFire.zip(rob.io.head).map {
            case (fire, entry) => fire && entry.bits.mispredicted
        })
        branchCount := branchCount + PopCount(retiredBranch)
        branchFailCount := branchFailCount + PopCount(retiredBranch.asUInt & retiredPredictionFail.asUInt)
        directJumpCount := directJumpCount + PopCount(retiredDirectJump)
        directJumpFailCount := directJumpFailCount + PopCount(retiredDirectJump.asUInt & retiredPredictionFail.asUInt)
        callCount := callCount + PopCount(retiredCall)
        callFailCount := callFailCount + PopCount(retiredCall.asUInt & retiredPredictionFail.asUInt)
        retCount := retCount + PopCount(retiredRet)
        retFailCount := retFailCount + PopCount(retiredRet.asUInt & retiredPredictionFail.asUInt)
        indirectCount := indirectCount + PopCount(retiredIndirect)
        indirectFailCount := indirectFailCount + PopCount(retiredIndirect.asUInt & retiredPredictionFail.asUInt)
        when(sb.io.enqueue.valid && !sb.io.enqueue.ready) { storeBufferFullCycles := storeBufferFullCycles + 1.U }
        when(!sb.io.empty) { storeBufferBusyCycles := storeBufferBusyCycles + 1.U }

        for (lane <- 0 until cp.width) {
            val entry = rob.io.head(lane).bits
            debug.retire(lane).valid := retireFire(lane)
            debug.retire(lane).pc := robHeadPc(lane)
            debug.retire(lane).instruction := entry.instruction
            debug.retire(lane).mispredicted := retiredPredictionFail(lane)
            debug.retire(lane).rd := entry.destination.rd
            debug.retire(lane).isFp := entry.destination.isFp
            debug.retire(lane).writeValid := entry.destination.writesPhysical
            debug.retire(lane).value := rob.io.headData.get(lane)
        }
        debug.robHeadValid := rob.io.head(0).valid
        debug.robHeadComplete := rob.io.head(0).bits.complete
        debug.robHeadPc := robHeadPc(0)
        debug.trap.valid := acceptedTrap.valid || taskHeadFault
        debug.trap.bits.epc := Cat(acceptedTrap.bits.pcWord, 0.U(2.W))
        debug.trap.bits.cause := acceptedTrap.bits.cause
        debug.trap.bits.tval := acceptedTrap.bits.tval
        when(taskHeadFault) {
            debug.trap.bits.epc := robHeadPc(0)
            debug.trap.bits.cause := rob.io.head(0).bits.exception.cause
            debug.trap.bits.tval := rob.io.head(0).bits.exception.tval
        }
        debug.trap.bits.targetPrivilege := Mux(acceptedTrap.bits.supervisor, 1.U, 3.U)
        debug.performance.branch := branchCount
        debug.performance.branchFail := branchFailCount
        debug.performance.directJump := directJumpCount
        debug.performance.directJumpFail := directJumpFailCount
        debug.performance.call := callCount
        debug.performance.callFail := callFailCount
        debug.performance.ret := retCount
        debug.performance.retFail := retFailCount
        debug.performance.indirect := indirectCount
        debug.performance.indirectFail := indirectFailCount
        debug.performance.robFullCycles := rob.io.fullCycles
        debug.performance.storeBufferFullCycles := storeBufferFullCycles
        debug.performance.storeBufferBusyCycles := storeBufferBusyCycles
    }

}

class CommitRetireTrace(bp: BackendParams) extends Bundle {
    val valid = Bool()
    val pc = UInt(32.W)
    val instruction = UInt(32.W)
    val mispredicted = Bool()
    val rd = UInt(5.W)
    val isFp = Bool()
    val writeValid = Bool()
    val value = UInt(32.W)
}

class CommitTrapTrace extends Bundle {
    val epc = UInt(32.W)
    val cause = UInt(32.W)
    val tval = UInt(32.W)
    val targetPrivilege = UInt(2.W)
}

class CommitPerformanceCounters extends Bundle {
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
    val robFullCycles = UInt(64.W)
    val storeBufferFullCycles = UInt(64.W)
    val storeBufferBusyCycles = UInt(64.W)
}

class CommitDebugIO(bp: BackendParams, width: Int, vectorEnabled: Boolean = false) extends Bundle {
    val vectorStore = if (vectorEnabled) Some(Output(new VectorStoreTrace)) else None
    val retire = Output(Vec(width, new CommitRetireTrace(bp)))
    val robHeadValid = Output(Bool())
    val robHeadComplete = Output(Bool())
    val robHeadPc = Output(UInt(32.W))
    val trap = Output(Valid(new CommitTrapTrace))
    val performance = Output(new CommitPerformanceCounters)
    val vector = if (vectorEnabled) Some(Output(Vec(width, new VectorRetireTrace))) else None
}
