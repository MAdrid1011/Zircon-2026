import chisel3._
import chisel3.util._
import ZirconConfig.{DecodeSource, DecodeUnit}

class ArithBranchCommitIO extends Bundle {
    val rob = new ArithRobIO
    val branch = new ArithBranchContextIO
    val flush = Input(Bool())
}

class ArithBranchIO extends Bundle {
    val prefetch = Output(Valid(UInt(32.W)))
    val iq = Flipped(Decoupled(new BackendPackage))
    val rf = new ArithRegfileIO
    val cmt = new ArithBranchCommitIO
    val bypass = new PipelineBypassPort(2)
    val wakeup = new ArithWakeupIO
    val speculation = Input(new SpeculationResolution)
}

/** Fixed-latency RF/EX/WB pipe for integer ALU and control-flow instructions. */
class ArithBranch(val disabled: Boolean = false) extends Module {
    override def desiredName: String = if (disabled) "ArithBranchDisabled" else "ArithBranch"
    val io = IO(new ArithBranchIO)

    if (disabled) {
        io.prefetch := 0.U.asTypeOf(chiselTypeOf(io.prefetch))
        io.iq.ready := true.B
        io.rf.read.foreach(_.addr := 0.U)
        io.rf.write := 0.U.asTypeOf(chiselTypeOf(io.rf.write))
        io.cmt.rob := 0.U.asTypeOf(chiselTypeOf(io.cmt.rob))
        io.cmt.branch := 0.U.asTypeOf(chiselTypeOf(io.cmt.branch))
        io.bypass.consumer.query := 0.U.asTypeOf(chiselTypeOf(io.bypass.consumer.query))
        io.bypass.consumer.advance := false.B
        io.bypass.producer := 0.U.asTypeOf(chiselTypeOf(io.bypass.producer))
        io.wakeup := 0.U.asTypeOf(chiselTypeOf(io.wakeup))
    } else {
    val alu = Module(new ALU)
    val branch = Module(new Branch)

    val delayedFailedMask = RegNext(
        Mux(io.cmt.flush, 0.U(io.speculation.failedMask.getWidth.W), io.speculation.failedMask),
        0.U(io.speculation.failedMask.getWidth.W),
    )
    def specFailed(x: BackendPackage): Bool =
        (x.sourceSpecMask.reduce(_ | _) & (io.speculation.failedMask | delayedFailedMask)).orR
    def killed(x: BackendPackage): Bool = io.cmt.flush || specFailed(x)

    /* Issue and RF stage --------------------------------------------------------- */
    val packageRF = Reg(new BackendPackage) // Issue/RF boundary
    val validRF = RegInit(false.B)
    val liveRF = validRF && !killed(packageRF)
    val inputKilled = specFailed(io.iq.bits)

    // A failed speculative input is consumed from the IQ because its replay
    // checkpoint owns recovery. Do not turn the Load result into IQ backpressure.
    io.iq.ready := true.B
    io.rf.read(0).addr := packageRF.prj(ArithConstants.physWidth - 1, 0)
    io.rf.read(1).addr := packageRF.prk(ArithConstants.physWidth - 1, 0)

    // Flush clears every wakeup consumer with final priority. Use the ordinary
    // handshake capacity here so flush does not feed back through wakeup into IQ.
    val issueProduces = io.iq.valid && !inputKilled && io.iq.bits.rdValid && !io.iq.bits.exception.valid
    io.wakeup.wakeIssue.prd := Mux(issueProduces, io.iq.bits.prd, 0.U)
    io.wakeup.wakeIssue.specMask := Mux(issueProduces, io.iq.bits.sourceSpecMask.reduce(_ | _), 0.U)
    // Qualify RF wakeup before the existing Issue/RF edge. Its registered tag
    // is already zero for a non-producer, avoiding a validRF-to-scoreboard cone.
    val wakeRF = RegInit(0.U.asTypeOf(new BackendWakeup))
    wakeRF.prd := Mux(issueProduces, io.iq.bits.prd, 0.U)
    wakeRF.specMask := Mux(
        issueProduces,
        io.iq.bits.sourceSpecMask.reduce(_ | _) & ~io.speculation.resolvedMask,
        0.U,
    )
    io.wakeup.wakeRF := wakeRF

    val acceptedLiveInput = io.iq.fire && !inputKilled
    validRF := acceptedLiveInput
    // packageRF is unobservable when validRF is clear. Sampling the presented
    // payload every cycle removes a self-hold mux from every payload D input.
    packageRF := io.iq.bits
    for (source <- 0 until 3) {
        packageRF.sourceSpecMask(source) := io.iq.bits.sourceSpecMask(source) &
            ~io.speculation.resolvedMask
    }
    when(acceptedLiveInput) {
        assert(
            io.iq.bits.exception.valid || io.iq.bits.fu === DecodeUnit.ALU.U ||
                io.iq.bits.fu === DecodeUnit.Branch.U,
            "ArithBranch accepts only ALU and Branch instructions"
        )
        assert(!io.iq.bits.prj(ArithConstants.tagWidth - 1) &&
            !io.iq.bits.prk(ArithConstants.tagWidth - 1))
        assert(io.iq.bits.prj < ArithConstants.numIntPhys.U && io.iq.bits.prk < ArithConstants.numIntPhys.U)
        when(io.iq.bits.rdValid) {
            assert(io.iq.bits.prd =/= 0.U && io.iq.bits.prd < ArithConstants.numIntPhys.U)
        }
    }

    /* EX stage ------------------------------------------------------------------- */
    val packageEX = Reg(new BackendPackage) // RF/EX boundary
    val validEX = RegInit(false.B)
    val liveEX = validEX && !killed(packageEX)

    validEX := liveRF
    when(liveRF) {
        packageEX := packageRF
        packageEX.source1 := io.rf.read(0).data
        packageEX.source2 := io.rf.read(1).data
        packageEX.pc := packageRF.pc
        for (source <- 0 until 3) {
            packageEX.sourceSpecMask(source) := packageRF.sourceSpecMask(source) &
                ~io.speculation.resolvedMask
        }
    }.elsewhen(io.speculation.resolvedMask.orR) {
        for (source <- 0 until 3) {
            packageEX.sourceSpecMask(source) := packageEX.sourceSpecMask(source) &
                ~io.speculation.resolvedMask
        }
    }

    val execute = liveEX && !packageEX.exception.valid
    io.bypass.consumer.query(0).prs := packageRF.prj
    io.bypass.consumer.query(1).prs := packageRF.prk
    io.bypass.consumer.advance := liveRF
    val source1 = Mux(io.bypass.consumer.value(0).valid, io.bypass.consumer.value(0).bits, packageEX.source1)
    val source2 = Mux(io.bypass.consumer.value(1).valid, io.bypass.consumer.value(1).bits, packageEX.source2)
    val operand1 = MuxLookup(packageEX.src1Sel, source1)(Seq(
        DecodeSource.PC.U -> packageEX.pc,
        DecodeSource.Zero.U -> 0.U
    ))
    val operand2 = Mux(packageEX.src2Imm, packageEX.imm, source2)

    alu.io.op := packageEX.op
    alu.io.src1 := operand1
    alu.io.src2 := operand2
    branch.io.op := packageEX.op
    branch.io.src1 := source1
    branch.io.src2 := source2
    branch.io.pc := packageEX.pc
    branch.io.imm := packageEX.imm
    branch.io.predOffset := packageEX.predictedValue

    val packageAfterEX = WireDefault(packageEX)
    packageAfterEX.result := alu.io.res
    io.prefetch.valid := execute && packageEX.fu===DecodeUnit.ALU.U &&
        packageEX.inst(6,0)===0x13.U && packageEX.inst(14,12)===6.U &&
        packageEX.inst(11,7)===0.U && packageEX.inst(24,20)===1.U
    // PREFETCH.R always adds rs1 and its signed immediate. It does not need
    // the scalar ALU's operand/opcode selection or its result-selection mux.
    io.prefetch.bits := BLevelPAdder32.sum(source1, packageEX.imm, 0.U(1.W))
    packageAfterEX.branchTaken := branch.io.realJp
    packageAfterEX.branchTarget := branch.io.jumpTgt
    packageAfterEX.predFail := branch.io.predFail || (branch.io.realJp =/= packageEX.predictedTaken)
    when(execute && packageEX.fu === DecodeUnit.Branch.U && branch.io.targetMisaligned) {
        packageAfterEX.exception.valid := true.B
        packageAfterEX.exception.cause := 0.U
        packageAfterEX.exception.tval := branch.io.jumpTgt
    }

    /* WB stage ------------------------------------------------------------------- */
    val packageWB = Reg(new BackendPackage) // EX/WB boundary
    val validWB = RegInit(false.B)
    val branchWriteWB = RegNext(
        liveEX && packageEX.fu === DecodeUnit.Branch.U && !packageAfterEX.exception.valid,
        false.B,
    )
    val bypassDataWB = Reg(UInt(32.W))
    val liveWB = validWB && !killed(packageWB)

    validWB := liveEX
    bypassDataWB := packageAfterEX.result
    when(liveEX) {
        packageWB := packageAfterEX
        for (source <- 0 until 3) {
            packageWB.sourceSpecMask(source) := packageAfterEX.sourceSpecMask(source) &
                ~io.speculation.resolvedMask
        }
    }.elsewhen(io.speculation.resolvedMask.orR) {
        for (source <- 0 until 3) {
            packageWB.sourceSpecMask(source) := packageWB.sourceSpecMask(source) &
                ~io.speculation.resolvedMask
        }
    }

    // A failed speculative result remains unobservable: ReadyBoard clears its
    // destination and the IQ checkpoint replays its producer before any consumer
    // can issue. Allow the physical write so failure resolution does not feed the
    // PRF's same-cycle write-to-read bypass; wakeup and completion stay killed.
    val successfulWrite = validWB && !io.cmt.flush && packageWB.rdValid &&
        !packageWB.prd(ArithConstants.tagWidth - 1) &&
        !packageWB.exception.valid
    io.rf.write.valid := successfulWrite
    io.rf.write.bits.prd := packageWB.prd(ArithConstants.physWidth - 1, 0)
    io.rf.write.bits.data := bypassDataWB
    // Every Bypass field is a direct WB register output. Eligibility is computed in EX.
    io.bypass.producer.result := bypassDataWB
    io.bypass.producer.nextWb.valid := liveEX && packageAfterEX.rdValid && !packageAfterEX.exception.valid
    io.bypass.producer.nextWb.bits := packageAfterEX.prd
    io.bypass.producer.nextResult.valid := io.bypass.producer.nextWb.valid
    io.bypass.producer.nextResult.bits := packageAfterEX.result
    val wbProduces = validWB && !specFailed(packageWB) && packageWB.rdValid &&
        !packageWB.prd(ArithConstants.tagWidth - 1) && !packageWB.exception.valid
    io.wakeup.wakeWB.prd := Mux(wbProduces, packageWB.prd, 0.U)
    io.wakeup.wakeWB.specMask := 0.U

    io.cmt.rob.complete.valid := liveWB
    io.cmt.rob.writeValid := validWB
    io.cmt.rob.complete.bits.robIdx := packageWB.robIdx
    io.cmt.rob.complete.bits.data := bypassDataWB
    io.cmt.rob.complete.bits.exception := packageWB.exception

    when(validWB) {
        assert(bypassDataWB === packageWB.result, "Arith WB data must match the registered bypass result")
    }

    // FTQ occupancy is cleared by flush, so a coincident payload update is
    // unobservable. Keep flush out of this wide payload write-enable cone.
    io.cmt.branch.update.valid := validWB && !specFailed(packageWB) &&
        packageWB.fu === DecodeUnit.Branch.U &&
        !packageWB.exception.valid
    // A failed attempt cannot retire; its target is overwritten by replay or
    // discarded by FTQ flush. Keep failure resolution off the wide FTQ write cone.
    io.cmt.branch.writeValid := branchWriteWB
    io.cmt.branch.update.bits.robIdx := packageWB.robIdx
    io.cmt.branch.update.bits.ftqIdx := packageWB.ftqIdx
    io.cmt.branch.update.bits.slot := packageWB.ftqSlot
    io.cmt.branch.update.bits.taken := packageWB.branchTaken
    io.cmt.branch.update.bits.target := packageWB.branchTarget
    io.cmt.branch.update.bits.predFail := packageWB.predFail

    when(liveWB) {
        assert(
            !(packageWB.sourceSpecMask.reduce(_ | _) & ~io.speculation.resolvedMask).orR,
            "ArithBranch cannot complete while a Load prediction is unresolved",
        )
    }
    }
}
