import chisel3._
import chisel3.util._
import ZirconConfig.{Cache, DCacheParams}

class LayoutConfig extends Bundle {
    val operation = UInt(7.W)
    val dimension = UInt(2.W)
    val value = UInt(32.W)
}

class LayoutDescriptor extends Bundle {
    // Size of dimensions 1..3; dimension 0 is the 32 words in a row.
    val size = Vec(3, UInt(32.W))
    val stride = Vec(4, UInt(32.W))
}

class LayoutRows extends Bundle {
    val index = Vec(3, UInt(32.W))
    val base = Vec(3, UInt(32.W))

    def last(d: LayoutDescriptor): Bool =
        (0 until 3).map(i => index(i) === d.size(i) - 1.U).reduce(_ && _)

    def advance(d: LayoutDescriptor): LayoutRows = {
        val next = WireDefault(this)
        val end0 = index(0) === d.size(0) - 1.U
        val end1 = index(1) === d.size(1) - 1.U
        val next1 = base(0) + d.stride(1)
        val next2 = base(1) + d.stride(2)
        val next3 = base(2) + d.stride(3)
        next.index(0) := Mux(end0, 0.U, index(0) + 1.U)
        next.base(0) := Mux(!end0, next1, Mux(!end1, next2, next3))
        when(end0) {
            next.index(1) := Mux(end1, 0.U, index(1) + 1.U)
            next.base(1) := Mux(end1, next3, next2)
            when(end1) {
                next.index(2) := index(2) + 1.U
                next.base(2) := next3
            }
        }
        next
    }
}

object VectorLayoutStream {
    val maxOutstanding = 4
}

/** FIFO3 captures two independent descriptors. Read one contiguous 32-word
  * source row into a half; consume its words in destination address order.
  * Acknowledgement of the last masked L2 write completes the operation.
  */
class VectorLayoutStream(cache: DCacheParams = DCacheParams()) extends Module {
    require(Cache.l1Line == 64)
    val io = IO(new Bundle {
        val config = Flipped(Decoupled(new LayoutConfig))
        val nativeRequest = Decoupled(new DLoadRequest(cache))
        val nativeResponse = Flipped(Valid(new DLoadResponse(cache)))
        val l2 = new L2StreamIO(Cache.l1Line)
        val idle = Output(Bool())
    })

    val staged = Reg(new LayoutDescriptor)
    val source = Reg(new LayoutDescriptor)
    val destination = Reg(new LayoutDescriptor)
    val sourceBase = Reg(UInt(32.W))
    val sourceArmed = RegInit(false.B)
    val active = RegInit(false.B)
    val readRows = Reg(new LayoutRows)
    val writeRows = Reg(new LayoutRows)
    val data = Reg(Vec(4, UInt(512.W)))
    val full = RegInit(VecInit.fill(2)(false.B))
    val fillHalf = RegInit(false.B)
    val drainHalf = RegInit(false.B)
    val upper = RegInit(false.B)
    val writeWord = RegInit(0.U(5.W))
    val writeAddress = Reg(UInt(32.W))
    val readDone = RegInit(false.B)
    val nativePending = RegInit(false.B)
    val outstanding = RegInit(0.U(log2Ceil(VectorLayoutStream.maxOutstanding + 1).W))
    val allIssued = RegInit(false.B)
    io.idle := !active
    io.config.ready := !active

    when(reset.asBool) {
        staged.size.foreach(_ := 1.U)
        staged.stride := VecInit(Seq(4.U, 128.U, 0.U, 0.U))
    }.elsewhen(io.config.fire) {
        val c = io.config.bits
        switch(c.operation) {
            is(0x0a.U) {
                assert(c.dimension =/= 0.U && c.value =/= 0.U)
                for (i <- 0 until 3) {
                    when(c.dimension === (i+1).U) { staged.size(i) := c.value }
                }
            }
            is(0x0b.U) { staged.stride(c.dimension) := c.value }
            is(0x1a.U) {
                assert(!c.value(5,0).orR && staged.stride(0) === 4.U)
                for (i <- 0 until 3) {
                    assert(staged.size(i) === 1.U || !staged.stride(i+1)(5,0).orR)
                }
                source := staged
                sourceBase := c.value
                sourceArmed := true.B
            }
            is(0x18.U) {
                assert(sourceArmed && !c.value(1,0).orR)
                assert(!staged.stride(0)(1,0).orR)
                for (i <- 0 until 3) {
                    assert(staged.size(i) === 1.U || !staged.stride(i+1)(1,0).orR)
                }
                destination := staged
                allIssued := false.B
                sourceArmed := false.B
                active := true.B
                for (i <- 0 until 3) {
                    readRows.index(i) := 0.U
                    readRows.base(i) := sourceBase
                    writeRows.index(i) := 0.U
                    writeRows.base(i) := c.value
                }
                fillHalf := false.B
                drainHalf := false.B
                upper := false.B
                readDone := false.B
                writeWord := 0.U
                writeAddress := c.value
            }
        }
    }

    val readAddress = readRows.base(0) + Mux(upper, 64.U, 0.U)
    io.nativeRequest.valid := active && !readDone && !full(fillHalf) && !nativePending
    io.nativeRequest.bits := 0.U.asTypeOf(io.nativeRequest.bits)
    io.nativeRequest.bits.vaddr := readAddress
    io.nativeRequest.bits.paddr := readAddress
    io.nativeRequest.bits.wide := true.B
    io.nativeRequest.bits.halfMask := 3.U
    io.nativeRequest.bits.mtype := 2.U
    when(io.nativeRequest.fire) {
        assert(PeScratchpadBridge.matches(io.nativeRequest.bits.paddr))
        nativePending := true.B
    }
    val nextRead = readRows.advance(source)
    when(io.nativeResponse.valid) {
        assert(nativePending)
        nativePending := false.B
        // A retry reoffers the identical half-line request without advancing.
        when(!io.nativeResponse.bits.retry) {
            assert(!io.nativeResponse.bits.exception.orR && io.nativeResponse.bits.wide)
            data(Cat(fillHalf, upper)) := io.nativeResponse.bits.line
            upper := !upper
            when(upper) {
                full(fillHalf) := true.B
                fillHalf := !fillHalf
                readDone := readRows.last(source)
                readRows := nextRead
            }
        }
    }

    val line = data(Cat(drainHalf, writeWord(4))).asTypeOf(Vec(16, UInt(32.W)))
    val word = line(writeWord(3,0))
    io.l2.rsp.ready := outstanding =/= 0.U
    val hasCredit = outstanding < VectorLayoutStream.maxOutstanding.U || io.l2.rsp.fire
    io.l2.req.valid := active && !allIssued && full(drainHalf) && hasCredit
    io.l2.req.bits.write := true.B
    io.l2.req.bits.paddr := Cat(writeAddress(31,6), 0.U(6.W))
    io.l2.req.bits.data := Fill(16, word)
    io.l2.req.bits.byteMask := VecInit((0 until 16).map(i => Fill(4, writeAddress(5,2) === i.U))).asUInt

    val nextWrite = writeRows.advance(destination)
    when(io.l2.req.fire) {
        writeWord := writeWord + 1.U
        writeAddress := writeAddress + destination.stride(0)
        when(writeWord.andR) {
            full(drainHalf) := false.B
            drainHalf := !drainHalf
            writeRows := nextWrite
            writeAddress := nextWrite.base(0)
            when(writeRows.last(destination)) {
                assert(readDone && !nativePending && !full(!drainHalf))
                allIssued := true.B
            }
        }
    }
    when(io.l2.req.fire =/= io.l2.rsp.fire) {
        outstanding := Mux(io.l2.req.fire, outstanding + 1.U, outstanding - 1.U)
    }
    when(io.l2.rsp.fire) {
        assert(!io.l2.rsp.bits.error)
        when(allIssued && outstanding === 1.U) { active := false.B }
    }
    when(active && readDone && !allIssued) {
        assert(full.asUInt.orR, "FIFO3 source shorter than destination")
    }
}
