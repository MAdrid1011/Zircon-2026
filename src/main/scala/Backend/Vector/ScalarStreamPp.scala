import chisel3._
import chisel3.util._
import ZirconConfig.BackendParams

class ScalarPpResult(p: BackendParams) extends Bundle {
    val rob = UInt(p.robWidth.W)
    val data = UInt(32.W)
    val odd = Bool()
}

/** word counts one branch's real/imaginary words. At zero-based stage s,
  * the Stockham permutation inserts the branch bit at position s+1.
  */
object StockhamPpIndex {
    val points = 32
    val stages = log2Ceil(points)
    val lastPpStage = stages - 2
    def address(word: UInt, stage: UInt, half: Bool, odd: Bool): UInt = {
        val bits = word.getWidth
        val permutations = (1 until bits).map { position =>
            (position - 1).U -> Cat(word(bits-1,position), odd, word(position-1,0))
        }
        val slot = MuxLookup(stage, Cat(odd, word))(permutations)
        Cat(slot(bits), half, slot(bits-1,0).pad(5))
    }
}

class ScalarPpCursor extends Bundle {
    val word = UInt(StockhamPpIndex.stages.W)
    val stage = UInt(log2Ceil(StockhamPpIndex.stages-1).W)
    val half = Bool()
    def address(odd: Bool): UInt = StockhamPpIndex.address(word, stage, half, odd)
    def advance(fire: Bool): ScalarPpCursor = {
        val next = WireDefault(this)
        when(fire) {
            next.word := word + 1.U
            when(word.andR) {
                // The final stage writes registers; the next block starts
                // writing to the half that held this block's final PP results.
                val last = stage === StockhamPpIndex.lastPpStage.U
                next.stage := Mux(last, 0.U, stage + 1.U)
                next.half := Mux(last, half, !half)
            }
        }
        next
    }
}

/** Reserve the destination in dispatch order. WB places the result in the
  * reserved word; retirement publishes the word's configured reuse count.
  */
class ScalarStreamPp(p: BackendParams, queries: Int = 1) extends Module {
    val io = IO(new Bundle {
        val dispatch = Flipped(Valid(new VectorResultDispatch(p)))
        val query = Input(Vec(queries, UInt(p.robWidth.W)))
        val destination = Output(Vec(queries, Valid(UInt(7.W))))
        val odd = Output(Vec(queries, Bool()))
        val result = Flipped(Valid(new ScalarPpResult(p)))
        val retire = Input(Vec(3, Valid(UInt(p.robWidth.W))))
        val flush = Input(Bool())
        val start = Input(Bool())
        val readRowRetired = Input(Bool())
        val permits = Output(UInt(32.W))
        val executeWrite = Output(Valid(new Bundle {
            val address = UInt(7.W)
            val data = UInt(32.W)
        }))
        val retireWrite = Output(Vec(3, Valid(UInt(7.W))))
    })
    val entries = 1 << p.robWidth
    val valid = RegInit(0.U(entries.W))
    val addresses = Reg(Vec(entries, UInt(7.W)))
    val isOdd = Reg(Vec(entries, Bool()))
    val startCursor = WireDefault(0.U.asTypeOf(new ScalarPpCursor))
    startCursor.half := true.B
    val specEven = RegInit(startCursor)
    val specOdd = RegInit(startCursor)
    val archEven = RegInit(startCursor)
    val archOdd = RegInit(startCursor)
    val inst = io.dispatch.bits.inst
    val allocatingOdd = VectorStreamInstruction.ppOdd(inst)
    val writer = allocatingOdd || VectorStreamInstruction.ppEven(inst)
    val address = Mux(allocatingOdd, specOdd, specEven).address(allocatingOdd)
    val allocate = io.dispatch.valid && writer && !io.flush
    val allocationTag = io.dispatch.bits.rob
    when(allocate) {
        addresses(allocationTag) := address
        isOdd(allocationTag) := allocatingOdd
    }
    for (i <- io.query.indices) {
        val tag = io.query(i)
        io.destination(i).valid := valid(tag)
        io.destination(i).bits := addresses(tag)
        io.odd(i) := valid(tag) && isOdd(tag)
    }
    val wb = io.result.bits.rob
    io.executeWrite.valid := io.result.valid && !io.flush
    io.executeWrite.bits.address := addresses(wb)
    io.executeWrite.bits.data := io.result.bits.data
    when(io.executeWrite.valid) {
        assert(valid(wb) && isOdd(wb) === io.result.bits.odd, "scalar PP writeback lacks reserved destination")
    }
    val retireMask = io.retire.map(r => Mux(r.valid, UIntToOH(r.bits, entries), 0.U)).reduce(_ | _)
    val allocatedMask = Mux(allocate, UIntToOH(allocationTag, entries), 0.U)
    valid := Mux(io.flush, 0.U, (valid & ~retireMask) | allocatedMask)
    var evenCursor = archEven
    var oddCursor = archOdd
    for (i <- io.retire.indices) {
        val r = io.retire(i)
        val publish = r.valid && valid(r.bits)
        io.retireWrite(i).valid := publish
        io.retireWrite(i).bits := addresses(r.bits)
        evenCursor = evenCursor.advance(publish && !isOdd(r.bits))
        oddCursor = oddCursor.advance(publish && isOdd(r.bits))
    }
    archEven := Mux(io.start, startCursor, evenCursor)
    archOdd := Mux(io.start, startCursor, oddCursor)
    specEven := Mux(io.start, startCursor, Mux(io.flush, evenCursor, specEven.advance(allocate && !allocatingOdd)))
    specOdd := Mux(io.start, startCursor, Mux(io.flush, oddCursor, specOdd.advance(allocate && allocatingOdd)))
    val readStage = RegInit(0.U(log2Ceil(StockhamPpIndex.stages).W))
    val permits = RegInit(1.U(32.W))
    io.permits := permits
    when(io.start) {
        assert(!valid.orR)
        readStage := 0.U
        permits := 1.U
    }.elsewhen(io.readRowRetired) {
        when(readStage === StockhamPpIndex.lastPpStage.U) { permits := permits + 1.U }
        readStage := Mux(readStage === (StockhamPpIndex.stages-1).U, 0.U, readStage+1.U)
    }
}
