import chisel3._
import chisel3.util._
import ZirconConfig.BackendParams

class VectorOutputConfig extends Bundle {
    val field = UInt(4.W)
    val value = UInt(32.W)
}

/** Two 32-word halves. One ROB-tagged producer writes one or eight words
  * directly into its reservation. The in-order commit pointer is the only
  * path that makes these words eligible for a store.
  */
class VectorOutputStream(p: BackendParams = BackendParams()) extends Module {
    private val entries = 1 << p.robWidth
    val io = IO(new Bundle {
        val config = Flipped(Decoupled(new VectorOutputConfig))
        val reserve = Flipped(Valid(new Bundle {
            val rob = UInt(p.robWidth.W)
            val scalar = Bool()
        }))
        val credit = Output(Bool())
        val produce = Flipped(Valid(new VectorResultPacket(p)))
        val retire = Input(Vec(3, Valid(UInt(p.robWidth.W))))
        val flush = Input(Bool())
        val request = Decoupled(new DStoreRequest)
        val response = Flipped(Decoupled(new DStoreResponse))
        val idle = Output(Bool())
    })

    val base = RegInit(0.U(32.W))
    val length = RegInit(0.U(32.W))
    val remaining = RegInit(0.U(32.W)) // words from cursor to the end of the descriptor
    val cursor = RegInit(0.U(32.W))

    // Seventh bit distinguishes full from empty after a physical wrap.
    val head = RegInit(0.U(7.W))
    val commitTail = RegInit(0.U(7.W))
    val specTail = RegInit(0.U(7.W))
    val used = specTail - head
    val readyWords = commitTail - head
    val words = Mux(io.reserve.bits.scalar, 1.U(4.W), 8.U(4.W))
    io.credit := used <= 64.U - words
    assert(used <= 64.U && readyWords <= used)

    val starts = Mem(entries, UInt(7.W))
    val scalar = RegInit(0.U(entries.W))
    val reserved = RegInit(0.U(entries.W))
    val completed = RegInit(0.U(entries.W))
    val allocate = io.reserve.valid && !io.flush
    val allocRob = io.reserve.bits.rob
    val allocMask = Mux(allocate, UIntToOH(allocRob, entries), 0.U)
    when(allocate) {
        assert(io.credit, "FIFO2 reservation exceeds the two halves")
        starts.write(allocRob, specTail)
        specTail := specTail + words
    }

    val write = io.produce.valid && !io.flush
    val writeRob = io.produce.bits.rob
    val writeMask = Mux(write, UIntToOH(writeRob, entries), 0.U)
    val start = starts(writeRob)
    when(write) { assert(reserved(writeRob) && !completed(writeRob)) }

    // Bank b stores words b, b+8, ... . An unaligned vector maps one lane
    // to each bank, including when it crosses a half or wraps from 63 to 0.
    val banks = Reg(Vec(8, Vec(8, UInt(32.W))))
    for (bank <- 0 until 8) {
        val lane = bank.U(3.W) - start(2,0)
        val row = start(5,3) + (bank.U < start(2,0)).asUInt
        when(write && (!scalar(writeRob) || lane === 0.U)) {
            banks(bank)(row) := io.produce.bits.data(lane)
        }
    }

    var nextCommit = commitTail
    val retired = io.retire.map(port => port.valid && reserved(port.bits))
    for ((port, hit) <- io.retire.zip(retired)) {
        when(hit) {
            assert(starts(port.bits) === nextCommit)
            assert(completed(port.bits) || (write && writeRob === port.bits))
        }
        nextCommit = nextCommit + Mux(hit, Mux(scalar(port.bits), 1.U, 8.U), 0.U)
    }
    val retiredMask = io.retire.zip(retired).map { case (port, hit) =>
        Mux(hit, UIntToOH(port.bits, entries), 0.U)
    }.reduce(_ | _)
    when(allocate) { assert(!reserved(allocRob) || retiredMask(allocRob)) }
    reserved := Mux(io.flush, 0.U, (reserved & ~retiredMask) | allocMask)
    completed := Mux(io.flush, 0.U, (completed | writeMask) & ~retiredMask)
    scalar := (scalar & ~allocMask) | Mux(io.reserve.bits.scalar, allocMask, 0.U)
    commitTail := nextCommit
    when(io.flush) { specTail := nextCommit }
    assert((nextCommit - head) <= remaining, "FIFO2 retired more than the configured word count")

    val batch = RegInit(0.U(6.W)) // retired words left to send from this half
    val waiting = RegInit(false.B)
    io.idle := !readyWords.orR && !waiting
    io.config.ready := io.idle && !reserved.orR && !io.flush
    when(io.config.fire) {
        val value = io.config.bits.value
        switch(io.config.bits.field) {
            is(0.U) { base := value }
            is(1.U) { length := value }
            is(8.U, 11.U) {
                val address = Mux(io.config.bits.field === 11.U, value, base)
                assert(address(4,0) === 0.U)
                base := address
                cursor := address
                remaining := length
                head := 0.U
                specTail := 0.U
                commitTail := 0.U
            }
        }
    }
    when(!batch.orR && readyWords.orR && (readyWords >= 32.U || readyWords === remaining)) {
        batch := Mux(readyWords >= 32.U, 32.U, readyWords(5,0))
    }

    val upper = cursor(5)
    val capacity = Mux(upper, 8.U, 16.U)
    val count = Mux(batch < capacity, batch, capacity)
    val row = head(5,3)
    val first = VecInit((0 until 8).map(b => banks(b)(row))).asUInt
    val second = VecInit((0 until 8).map(b => banks(b)(row + 1.U))).asUInt
    val byteMask = VecInit((0 until 16).map(i => Fill(4, i.U < count))).asUInt
    io.request.valid := batch.orR && !waiting
    io.request.bits := 0.U.asTypeOf(new DStoreRequest)
    io.request.bits.wide := true.B
    io.request.bits.paddr := Cat(cursor(31,6), 0.U(6.W))
    io.request.bits.size := 2.U
    // Inactive lanes must also remain stable while the request is stalled:
    // younger producers may already be writing their payloads into the ring.
    val storeData = Mux(upper, Cat(first, 0.U(256.W)), Cat(second, first))
    val storeMask = Mux(upper, Cat(byteMask(31,0), 0.U(32.W)), byteMask)
    io.request.bits.lineMask := storeMask
    val validBits = VecInit((0 until 16).map(i => Fill(32, storeMask(i*4)))).asUInt
    io.request.bits.line := storeData & validBits
    io.response.ready := waiting
    when(io.request.fire) {
        assert(head(2,0) === 0.U)
        head := head + count
        cursor := cursor + (count << 2)
        remaining := remaining - count
        batch := batch - count
        waiting := true.B
    }
    when(io.response.fire) {
        assert(io.response.bits.exception === 0.U, "FIFO2 store fault")
        waiting := false.B
    }
}
