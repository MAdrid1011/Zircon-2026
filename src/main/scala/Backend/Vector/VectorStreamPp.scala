import chisel3._
import chisel3.util._
import ZirconConfig.BackendParams

/** The public stream forms reuse the same FFT32 operand and destination mapping. */
object VectorPpInstruction {
    private def formalPair(inst: UInt, form: Int, op: Int): Bool =
        inst(6,0) === 0x0b.U && inst(14,12) === form.U && inst(31,25) === op.U &&
        inst(19,15) === 0.U && inst(24,20) === 1.U
    def formalEven(inst: UInt): Bool = formalPair(inst, 2, 0x68) && inst(11,10) === 2.U
    def formalOdd(inst: UInt): Bool = inst(6,0) === 0x0b.U && inst(14,12) === 6.U &&
        inst(31,25) === 0x6c.U && inst(11,10) === 2.U
    def registerSum(inst: UInt): Bool = formalPair(inst, 1, 0x68)
    def registerDifference(inst: UInt): Bool = formalPair(inst, 1, 0x69)
    def registerRead(inst: UInt): Bool = registerSum(inst) || registerDifference(inst)
    def recognized(inst: UInt): Bool = formalEven(inst) || formalOdd(inst)
}

/** One program-order write cursor for each of the Even and Odd results. */
class VectorPpCursor(rowBits: Int) extends Bundle {
    val group = UInt(2.W)
    val stage = UInt(2.W)
    val row = UInt(rowBits.W)

    def advance: VectorPpCursor = {
        val next = WireDefault(this)
        next.group := group + 1.U
        when(group.andR) {
            next.stage := stage + 1.U
            // The fifth stage reads the streams and writes only the VRF.
            next.row := row + Mux(stage.andR, 2.U, 1.U)
        }
        next
    }
}

class VectorPpAddress extends Bundle {
    val address = Vec(8, UInt(7.W))
}
class VectorPpWrite extends VectorPpAddress {
    val data = Vec(8, UInt(32.W))
}

class VectorPpReservation(rowBits: Int) extends VectorPpAddress {
    val read = Bool()
    val write = Bool()
    val odd = Bool()
    val readGroup = UInt(3.W)
    val lastRead = Bool()
    val mask = UInt(16.W)
    val after = new VectorPpCursor(rowBits)
}

class VectorStreamPp(p: BackendParams, queries: Int) extends Module {
    val entries = 1 << p.robWidth
    // Logical rows advance at most once per four instructions on each path.
    // An in-flight row cannot span a full turn of this counter.
    val rowBits = p.robWidth + 1
    val io = IO(new Bundle {
        val dispatch = Flipped(Valid(new VectorResultDispatch(p)))
        val sourceIndex = Input(UInt(32.W))
        val produce = Flipped(Valid(new VectorResultPacket(p)))
        val retire = Input(Vec(3, Valid(UInt(p.robWidth.W))))
        val query = Input(Vec(queries, UInt(p.robWidth.W)))
        val ready = Output(Vec(queries, Bool()))
        val reusable = Input(UInt(128.W))
        val executeWrite = Output(Valid(new VectorPpWrite))
        val retireWrite = Output(Vec(3, Valid(new VectorPpAddress)))
        val fillWord = Input(Vec(2, UInt(32.W)))
        val allowFill = Output(Vec(2, Bool()))
        val restart = Input(Bool())
        val flush = Input(Bool())
    })
    val emptyCursor = 0.U.asTypeOf(new VectorPpCursor(rowBits))
    val evenSpec = RegInit(emptyCursor)
    val oddSpec = RegInit(emptyCursor)
    val evenArch = RegInit(emptyCursor)
    val oddArch = RegInit(emptyCursor)
    val reservations = Reg(Vec(entries, new VectorPpReservation(rowBits)))
    val reserved = RegInit(0.U(entries.W))
    val activeStage = RegInit(0.U(3.W))
    val permits = RegInit(1.U(32.W))

    val inst = io.dispatch.bits.inst
    val dispatch = io.dispatch.valid && !io.flush
    val isOdd = VectorPpInstruction.formalOdd(inst)
    val isEven = VectorPpInstruction.formalEven(inst)
    val isRead = isEven || VectorPpInstruction.registerRead(inst)
    val cursor = Mux(isOdd, oddSpec, evenSpec)
    val item = Wire(new VectorPpReservation(rowBits))
    item.read := isRead
    item.odd := isOdd
    item.write := isEven || isOdd
    item.after := cursor.advance
    item.readGroup := io.sourceIndex(5,3)
    item.lastRead := VectorPpInstruction.registerDifference(inst) && io.sourceIndex(4,3).andR
    for (lane <- 0 until 8) {
        val word = Cat(cursor.group, lane.U(3.W))
        item.address(lane) := StockhamPpIndex.address(word, cursor.stage, !cursor.row(0), isOdd)
    }
    item.mask := item.address.map(a => UIntToOH(a(3,0),16)).reduce(_ | _)

    val retireMask = io.retire.map(r => Mux(r.valid, UIntToOH(r.bits, entries), 0.U)).reduce(_ | _)
    val retireFire = io.retire.map(r => r.valid && reserved(r.bits))
    val retiring = io.retire.map(r => reservations(r.bits))
    val reserveMask = Mux(dispatch, UIntToOH(io.dispatch.bits.rob, entries), 0.U)
    reserved := Mux(io.flush, 0.U, (reserved & ~retireMask) | reserveMask)
    when(dispatch) {
        assert(!reserved(io.dispatch.bits.rob) || retireMask(io.dispatch.bits.rob),
            "PP dispatch reused a live ROB entry")
        when(isEven) {
            assert(cursor.row === io.sourceIndex(rowBits+4,5) && cursor.group === io.sourceIndex(4,3),
                "Even PP destination and ordinary stream group must agree")
            evenSpec := item.after
        }
        when(isOdd) { oddSpec := item.after }
        reservations(io.dispatch.bits.rob) := item
    }

    val readReady = VecInit((0 until 8).map { group =>
        val word = group * 8
        !(io.reusable(word+7,word) | io.reusable(64+word+7,64+word)).orR
    })
    val freeMasks = VecInit((0 until 8).map(g => io.reusable(16*g+15,16*g)))
    for (q <- 0 until queries) {
        val rob = io.query(q)
        val queued = reservations(rob)
        val free = freeMasks(queued.address(0)(6,4))
        io.ready(q) := reserved(rob) &&
            (!queued.read || readReady(queued.readGroup)) &&
            (!queued.write || !(queued.mask & ~free).orR)
    }

    val rob = io.produce.bits.rob
    val wb = reservations(rob)
    io.executeWrite.valid := io.produce.valid && !io.flush && reserved(rob) && wb.write
    io.executeWrite.bits.address := wb.address
    io.executeWrite.bits.data := io.produce.bits.data
    when(io.executeWrite.valid) {
        assert(!(wb.mask & ~freeMasks(wb.address(0)(6,4))).orR,
            "PP writeback requires a reusable destination in the current stage")
    }

    var nextEven = evenArch
    var nextOdd = oddArch
    for (port <- io.retire.indices) {
        val r = retiring(port)
        val publish = retireFire(port) && r.write
        io.retireWrite(port).valid := publish
        io.retireWrite(port).bits.address := r.address
        nextEven = Mux(publish && !r.odd, r.after, nextEven)
        nextOdd = Mux(publish && r.odd, r.after, nextOdd)
    }
    evenArch := nextEven
    oddArch := nextOdd
    val readEnd = io.retire.indices.map(i => retireFire(i) && retiring(i).lastRead).reduce(_ || _)
    when(readEnd) {
        activeStage := Mux(activeStage === (StockhamPpIndex.stages - 1).U, 0.U, activeStage + 1.U)
    }
    when(readEnd && activeStage === StockhamPpIndex.lastPpStage.U) {
        permits := permits + 1.U
    }
    for (stream <- 0 until 2) {
        io.allowFill(stream) := (io.fillWord(stream) >> 5) < permits
    }

    when(io.flush) {
        evenSpec := nextEven
        oddSpec := nextOdd
    }
    when(io.restart) {
        assert(!reserved.orR, "PP restart requires all prior operations to retire")
        evenSpec := emptyCursor
        oddSpec := emptyCursor
        evenArch := emptyCursor
        oddArch := emptyCursor
        activeStage := 0.U
        permits := 1.U
    }
}
