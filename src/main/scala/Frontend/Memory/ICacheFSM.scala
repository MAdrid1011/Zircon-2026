// Copied from Zircon-2024 b9f7b2b, then adapted for explicit request and response handshakes.
import chisel3._
import chisel3.util._

class ICacheFSMCacheIO(refillBeats: Int = 1) extends Bundle {
    val rreq = Input(Bool())
    val uncache = Input(Bool())
    val fault = Input(Bool())
    val hit = Input(UInt(2.W))
    val lru = Input(UInt(2.W))
    val flush = Input(Bool())
    val consumed = Input(Bool())
    val responseReady = Input(Bool())
    val cmiss = Output(Bool())
    val tagvWe = Output(UInt(2.W))
    val memWe = Output(UInt(2.W))
    val refillBeat = Output(UInt(math.max(1, log2Ceil(refillBeats)).W))
    val addrOH = Output(UInt(3.W))
    val lruUpd = Output(UInt(2.W))
    val start = Output(Bool())
    val ready = Output(Bool())
}

class ICacheFSML2IO extends Bundle {
    val rreq = Output(Bool())
    val ready = Input(Bool())
    val rrsp = Input(Bool())
    val error = Input(Bool())
    val more = Input(Bool())
    val pending = Output(Bool())
}

class ICacheFSMIO(refillBeats: Int = 1) extends Bundle {
    val cc = new ICacheFSMCacheIO(refillBeats)
    val l2 = new ICacheFSML2IO
}

class ICacheFSM(val refillBeats: Int = 1) extends Module {
    require(refillBeats >= 1 && isPow2(refillBeats))
    val io = IO(new ICacheFSMIO(refillBeats))

    // Keep the original miss, installation and two-phase RAM recovery sequence.
    val mIdle = 1.U(4.W)
    val mMiss = 2.U(4.W)
    val mRefill = 4.U(4.W)
    val mWait = 8.U(4.W)
    val mState = RegInit(mIdle)
    val lruReg = RegInit(0.U(2.W))
    val readIssued = RegInit(false.B)
    val requestHeld = RegInit(false.B)
    val waited = RegNext(mState(3), false.B)
    val refillCounter = if (refillBeats > 1) Some(RegInit(0.U(log2Ceil(refillBeats).W))) else None
    val releasedInRefill = if (refillBeats > 1) Some(RegInit(false.B)) else None

    io.cc.cmiss := false.B
    io.cc.tagvWe := 0.U
    io.cc.memWe := 0.U
    io.cc.refillBeat := refillCounter.getOrElse(0.U(1.W))
    // Normal requests always launch S1. A disabled SRAM port retains its last result.
    io.cc.addrOH := 1.U
    io.cc.lruUpd := 0.U
    io.cc.start := false.B
    io.cc.ready := mState(0)
    io.l2.rreq := false.B
    io.l2.pending := readIssued

    when(mState(0)) {
        releasedInRefill.foreach(_ := false.B)
        when(io.cc.rreq && !io.cc.flush && !io.cc.fault) {
            when(io.cc.uncache || !io.cc.hit.orR) {
                mState := mMiss
                lruReg := io.cc.lru
                io.cc.start := true.B
            }.elsewhen(io.cc.consumed) {
                io.cc.lruUpd := ~io.cc.hit
            }
        }
    }
    when(mState(1)) {
        // Once presented, retain the lower request through backpressure and flush.
        io.l2.rreq := !readIssued && (requestHeld || (io.cc.rreq && !io.cc.flush))
        when(io.l2.rreq) {
            requestHeld := !io.l2.ready
            when(io.l2.ready) { readIssued := true.B }
        }
        when((!io.cc.rreq || io.cc.flush) && !requestHeld && !readIssued) { mState := mWait }
        when(io.l2.rrsp) {
            readIssued := false.B
            when(!io.l2.more) {
                refillCounter.foreach(_ := 0.U)
                mState := Mux(!io.cc.rreq || io.cc.flush || io.cc.uncache || io.l2.error, mWait, mRefill)
            }
        }
    }
    when(mState(2)) {
        val lastBeat = refillCounter.map(_ === (refillBeats - 1).U).getOrElse(true.B)
        when(io.cc.flush) {
            mState := mWait
            refillCounter.foreach(_ := 0.U)
        }.otherwise {
            io.cc.addrOH := 4.U
            io.cc.memWe := lruReg
            if (refillBeats > 1) {
                when(refillCounter.get === 0.U) {
                    io.cc.cmiss := true.B
                    releasedInRefill.get := true.B
                }
            }
            when(lastBeat) {
                io.cc.lruUpd := ~lruReg
                io.cc.tagvWe := lruReg
                mState := mWait
                refillCounter.foreach(_ := 0.U)
            }.otherwise {
                refillCounter.foreach(cnt => cnt := cnt + 1.U)
            }
        }
    }
    when(mState(3)) {
        // Restore the held IF1 address once after refill; later disabled cycles retain the result.
        io.cc.cmiss := !waited && !releasedInRefill.getOrElse(false.B)
        io.cc.ready := waited && (!io.cc.rreq || io.cc.responseReady || io.cc.flush)
        when(!waited) { io.cc.addrOH := 2.U }
        when(io.cc.ready) { mState := mIdle }
    }
    assert(PopCount(mState) === 1.U, "ICache FSM state must remain one-hot")
    assert(PopCount(io.cc.addrOH) === 1.U, "ICache array address source must be one-hot")
}
