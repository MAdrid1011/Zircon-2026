import chisel3._
import chisel3.util._
import ZirconConfig.{ICacheParams, L2CacheParams}

/** Zero-SRAM, zero-bubble L2 bypass for Performance compute PEs.
  *
  * Arbitrates ICache and DCache misses directly onto L2MemoryIO -> L2AXI4Bridge.
  * Clean victims are dropped; dirty DCache victims are written back before demand
  * refill (or alone when victimOnly / full-line store allocation).
  */
class L2Bypass(
    val c: ICacheParams = ICacheParams(),
    val p: L2CacheParams = L2CacheParams(),
    val observe: Boolean = false,
) extends Module {
    val io = IO(new L2CacheIO(c, p, observe))
    require(c.lineBytes == p.lineBytes)

    private def lineAddress(address: UInt): UInt = Cat(address(33, p.offsetBits), 0.U(p.offsetBits.W))

    // Tie off unused PTW ports (Performance profile has privileged = false).
    Seq(io.iptw, io.dptw).foreach { port =>
        port.req.ready := false.B
        port.rsp.valid := false.B
        port.rsp.bits := 0.U.asTypeOf(new L2PTWResponse)
    }

    val sIdle :: sWbWait :: sMemSend :: sMemWait :: sRespond :: Nil = Enum(5)
    val state = RegInit(sIdle)
    val preferI = RegInit(false.B)

    val srcI = RegInit(false.B)
    val reqPaddr = Reg(UInt(34.W))
    val reqWrite = Reg(Bool())
    val reqUncache = Reg(Bool())
    val reqWriteCombine = Reg(Bool())
    val reqBurstBeats = Reg(UInt(4.W))
    val reqBurstMask = Reg(UInt(p.lineBytes.W))
    val reqSize = Reg(UInt(2.W))
    val reqData = Reg(UInt(p.lineBits.W))
    val reqMask = Reg(UInt(8.W))
    val needMemAfterWb = Reg(Bool())

    val rspData = Reg(UInt(p.lineBits.W))
    val rspError = RegInit(false.B)

    // Maintenance handshake: no L2 storage to clean or invalidate.
    val maintDone = RegInit(false.B)
    when(!io.maintenance.request) {
        maintDone := false.B
    }.elsewhen(state === sIdle) {
        maintDone := true.B
    }
    io.maintenance.done := maintDone
    io.idle := state === sIdle

    val iReq = io.icache.request.bits
    val dReq = io.dcache.req.bits
    val dNeedWb = !dReq.uncache && dReq.victimValid && dReq.victimDirty
    val dNeedMem = !dReq.victimOnly && (dReq.uncache || !dReq.write)
    val dImmediate = !dNeedWb && !dNeedMem

    val iReqValid = io.icache.request.valid
    val dReqValid = io.dcache.req.valid
    val wantI = state === sIdle && !io.maintenance.request && iReqValid && (!dReqValid || preferI)
    val wantD = state === sIdle && !io.maintenance.request && dReqValid && (!iReqValid || !preferI)

    // Zero-bubble launch: accept from sIdle only when bridge can accept immediately (or dImmediate).
    val pickI = wantI && io.memory.req.ready
    val pickD = wantD && (dImmediate || io.memory.req.ready)

    io.icache.request.ready := pickI
    io.dcache.req.ready := pickD

    val idleMemReq = Wire(new L2MemoryRequest(p))
    idleMemReq := 0.U.asTypeOf(new L2MemoryRequest(p))
    val dIdleMask = Mux(dReq.paddr(2), Cat(dReq.mask, 0.U(4.W)), Cat(0.U(4.W), dReq.mask))
    val dIdleData = Mux(dReq.paddr(2), dReq.data << 32, dReq.data)
    when(wantI) {
        idleMemReq.paddr := Mux(iReq.uncache, iReq.paddr, lineAddress(iReq.paddr))
        idleMemReq.write := false.B
        idleMemReq.uncache := iReq.uncache
        idleMemReq.size := 2.U
    }.otherwise {
        idleMemReq.paddr := Mux(dNeedWb, Cat(dReq.victimLine, 0.U(p.offsetBits.W)),
            Mux(dReq.uncache, dReq.paddr, lineAddress(dReq.paddr)))
        idleMemReq.write := Mux(dNeedWb, true.B, dReq.write)
        idleMemReq.uncache := !dNeedWb && dReq.uncache
        idleMemReq.writeCombine := !dNeedWb && dReq.writeCombine
        idleMemReq.burstBeats := Mux(dNeedWb, 0.U, dReq.burstBeats)
        idleMemReq.burstMask := Mux(dNeedWb, 0.U, dReq.burstMask)
        idleMemReq.size := Mux(dNeedWb, 2.U, dReq.size)
        idleMemReq.data := Mux(dNeedWb, dReq.victimData, dIdleData)
        idleMemReq.mask := Mux(dNeedWb, 255.U, dIdleMask)
    }

    val memSendReq = Wire(new L2MemoryRequest(p))
    memSendReq := 0.U.asTypeOf(new L2MemoryRequest(p))
    memSendReq.paddr := Mux(reqUncache, reqPaddr, lineAddress(reqPaddr))
    memSendReq.write := reqWrite
    memSendReq.uncache := reqUncache
    memSendReq.writeCombine := reqWriteCombine
    memSendReq.burstBeats := reqBurstBeats
    memSendReq.burstMask := reqBurstMask
    memSendReq.size := reqSize
    memSendReq.data := Mux(srcI, 0.U, Mux(reqPaddr(2), reqData << 32, reqData))
    memSendReq.mask := reqMask

    io.memory.req.valid := (wantI || (wantD && !dImmediate)) || (state === sMemSend)
    io.memory.req.bits := Mux(state === sMemSend, memSendReq, idleMemReq)

    // Zero-bubble response pass-through in sMemWait (and sWbWait when !needMemAfterWb).
    val directRspFromMem = state === sMemWait && io.memory.rsp.valid
    val directRspFromWbOnly = state === sWbWait && !needMemAfterWb && io.memory.rsp.valid
    val directRspActive = directRspFromMem || directRspFromWbOnly

    io.icache.response.valid := (state === sRespond && srcI) || (directRspActive && srcI)
    io.icache.response.bits.data := Mux(directRspActive, io.memory.rsp.bits.data, rspData)
    io.icache.response.bits.error := Mux(directRspActive, io.memory.rsp.bits.error, rspError)

    io.dcache.rsp.valid := (state === sRespond && !srcI) || (directRspActive && !srcI)
    io.dcache.rsp.bits.data := Mux(directRspActive, io.memory.rsp.bits.data, rspData)
    io.dcache.rsp.bits.dirty := false.B
    io.dcache.rsp.bits.error := Mux(directRspActive, io.memory.rsp.bits.error, rspError)

    val dstRspReady = Mux(srcI, io.icache.response.ready, io.dcache.rsp.ready)
    io.memory.rsp.ready := Mux(
        state === sMemWait || (state === sWbWait && !needMemAfterWb),
        dstRspReady,
        state === sWbWait,
    )

    switch(state) {
        is(sIdle) {
            when(pickI) {
                srcI := true.B
                preferI := false.B
                reqPaddr := iReq.paddr
                reqWrite := false.B
                reqUncache := iReq.uncache
                needMemAfterWb := false.B
                state := sMemWait
            }.elsewhen(pickD) {
                srcI := false.B
                preferI := true.B
                reqPaddr := dReq.paddr
                reqWrite := dReq.write
                reqUncache := dReq.uncache
                reqWriteCombine := dReq.writeCombine
                reqBurstBeats := dReq.burstBeats
                reqBurstMask := dReq.burstMask
                reqSize := dReq.size
                reqData := dReq.data
                reqMask := dIdleMask
                needMemAfterWb := dNeedMem
                rspData := 0.U
                rspError := false.B
                when(dNeedWb) {
                    state := sWbWait
                }.elsewhen(dNeedMem) {
                    state := sMemWait
                }.otherwise {
                    state := sRespond
                }
            }
        }
        is(sWbWait) {
            when(io.memory.rsp.fire) {
                when(!needMemAfterWb) {
                    state := sIdle
                }.elsewhen(io.memory.rsp.bits.error) {
                    rspError := true.B
                    state := sRespond
                }.otherwise {
                    state := sMemSend
                }
            }
        }
        is(sMemSend) {
            when(io.memory.req.fire) {
                state := sMemWait
            }
        }
        is(sMemWait) {
            when(io.memory.rsp.fire) {
                state := sIdle
            }
        }
        is(sRespond) {
            when((srcI && io.icache.response.fire) || (!srcI && io.dcache.rsp.fire)) {
                state := sIdle
            }
        }
    }

    if (observe) {
        val instructionVisits = RegInit(0.U(64.W))
        val dataVisits = RegInit(0.U(64.W))
        val lowerMemoryReads = RegInit(0.U(64.W))
        val lowerMemoryWrites = RegInit(0.U(64.W))
        val engineBusyCycles = RegInit(0.U(64.W))
        when(pickI && !iReq.uncache) {
            instructionVisits := instructionVisits + 1.U
        }
        when(pickD && !dReq.uncache && !dReq.victimOnly) {
            dataVisits := dataVisits + 1.U
        }
        when(io.memory.req.fire) {
            when(io.memory.req.bits.write) { lowerMemoryWrites := lowerMemoryWrites + 1.U }
                .otherwise { lowerMemoryReads := lowerMemoryReads + 1.U }
        }
        when(state =/= sIdle) {
            engineBusyCycles := engineBusyCycles + 1.U
        }
        io.performance.get.instructionVisits := instructionVisits
        io.performance.get.instructionHits := 0.U
        io.performance.get.instructionMisses := instructionVisits
        io.performance.get.dataVisits := dataVisits
        io.performance.get.dataHits := 0.U
        io.performance.get.dataMisses := dataVisits
        io.performance.get.instructionVictimInsertions := 0.U
        io.performance.get.dataVictimInsertions := 0.U
        io.performance.get.lowerMemoryReads := lowerMemoryReads
        io.performance.get.lowerMemoryWrites := lowerMemoryWrites
        io.performance.get.engineBusyCycles := engineBusyCycles
    }
}
