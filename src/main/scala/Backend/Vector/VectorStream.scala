import chisel3._
import chisel3.util._
import ZirconConfig.{BackendParams, CommitParams, DCacheParams}

/** 32-bit STE CUSTOM-0 instruction forms admitted by this core. */
object VectorStreamInstruction {
    // The first engineering datapaths accept memory input streams 0 and 1.
    private def inputs(inst: UInt): Bool = inst(6,0) === 0x0b.U &&
        !inst(19,16).orR && !inst(24,21).orR
    private def addToVector(inst: UInt): Bool = toRegister(inst, 0x68)
    private def vectorAdd(inst: UInt): Bool = inputs(inst) && inst(31,25) === 0x68.U &&
        (inst(14,12) === 2.U && inst(11,7) === 2.U) || addToVector(inst)
    def ppEven(inst: UInt): Bool = inputs(inst) && inst(14,12) === 2.U &&
        inst(31,25) === 0x28.U && inst(11,10) === 2.U
    def ppOdd(inst: UInt): Bool = inst(6,0) === 0x0b.U && inst(14,12) === 6.U &&
        inst(31,25) === 0x2c.U && inst(11,10) === 2.U
    def scalarOutput(inst: UInt): Bool = inputs(inst) && inst(14,12) === 2.U &&
        inst(31,25) === 0x28.U && inst(11,7) === 2.U
    def dot(inst: UInt): Bool = inputs(inst) && inst(14,12) === 4.U && inst(31,25) === 0x68.U
    private def toRegister(inst: UInt, op: Int): Bool =
        inputs(inst) && inst(14,12) === 1.U && inst(31,25) === op.U
    def scalarRegister(inst: UInt): Bool = toRegister(inst, 0x28) || toRegister(inst, 0x29) || toRegister(inst, 0x2a)
    def scalarInputs(inst: UInt): Bool = scalarRegister(inst) || scalarOutput(inst) || ppEven(inst)
    def writesGpr(inst: UInt): Bool = dot(inst) || scalarRegister(inst)
    def sub(inst: UInt): Bool = toRegister(inst, 0x29) || toRegister(inst, 0x69)
    def mul(inst: UInt): Bool = toRegister(inst, 0x6a) || toRegister(inst, 0x2a)
    def mac(inst: UInt): Bool = inputs(inst) && inst(14,12) === 4.U && inst(31,25) === 0x69.U
    def directOutput(inst: UInt): Bool = scalarOutput(inst) || (vectorAdd(inst) && inst(14,12) === 2.U)
    def elementwise(inst: UInt): Bool = vectorAdd(inst) || toRegister(inst, 0x69) || VectorPpInstruction.formalEven(inst) || scalarInputs(inst) || toRegister(inst, 0x6a)
    def wideFirst(inst: UInt): Bool = vectorAdd(inst) || toRegister(inst, 0x69) || VectorPpInstruction.formalEven(inst) || toRegister(inst, 0x6a) || dot(inst)
    def arithmetic(inst: UInt): Bool = elementwise(inst) || mac(inst) || dot(inst)
    def writesVrf(inst: UInt): Bool = mac(inst) || addToVector(inst) || toRegister(inst, 0x69) || toRegister(inst, 0x6a)
    // FIFO1 is implicit. All three register fields are reserved as x0.
    def reuseEmpty(inst: UInt): Bool = inst === "h2200000b".U
    def formalConfig(inst: UInt): Bool = reuseEmpty(inst) || inst(6,0) === 0x0b.U &&
        inst(14,12) === 0.U && inst(11,7) === 0.U &&
        Seq(0x01,0x02,0x03,0x0a,0x0b,0x10,0x18,0x19,0x1a,0x1b,0x1c).map(inst(31,25) === _.U).reduce(_ || _)
    def config(inst: UInt): Bool = formalConfig(inst)
    def preservesVstart(inst: UInt): Bool = config(inst) || scalarOutput(inst) || writesGpr(inst) || ppEven(inst) || ppOdd(inst)
    def recognized(inst: UInt): Bool = arithmetic(inst) || config(inst) || ppOdd(inst) || VectorPpInstruction.formalOdd(inst)
}

class VectorStreamCursor extends Bundle {
    val index = UInt(32.W)
    val boundary = UInt(32.W)
    val repeated = UInt(32.W)
}

/** Same limit/repeat/offset recurrence as the existing STE. */
object VectorStreamIndex {
    def advance(old: VectorStreamCursor, fire: Bool, words: UInt,
        limit: UInt, repeat: UInt, offset: UInt): VectorStreamCursor = {
        val next = WireDefault(old)
        val sum = old.index + words
        when(fire) {
            when(sum < old.boundary) { next.index := sum }
            .elsewhen(old.repeated + 1.U === repeat) {
                next.index := sum
                next.boundary := old.boundary + limit
                next.repeated := 0.U
            }.otherwise {
                next.index := sum - limit + offset
                next.boundary := old.boundary + offset
                next.repeated := old.repeated + 1.U
            }
        }
        next
    }
}

class VectorStreamToken(p: BackendParams) extends Bundle {
    val rob = UInt(p.robWidth.W)
    val sources = Vec(2, Bool())
    val index = Vec(2, UInt(32.W))
    val wideFirst = Bool()
    val scalarSecond = Bool()
}

class VectorStreamConfig(p: BackendParams) extends Bundle {
    val output = Bool()
    val layout = Bool()
    val layoutOp = UInt(7.W)
    val dimension = UInt(2.W)
    val nativeInput = Bool()
    val stream = Bool()
    val field = UInt(4.W)
    val value = UInt(32.W)
    val sqTail = UInt(p.sqWidth.W)
}

/** Two 64-word input buffers. FFT PP writes intermediate butterfly results
  * into the alternate 32-word half of each input buffer.
  */
class VectorStream(p: BackendParams = BackendParams(), cache: DCacheParams = DCacheParams(),
    queries: Int = 8) extends Module {
    val io = IO(new Bundle {
        val config = Flipped(Decoupled(new VectorStreamConfig(p)))
        val ppDispatch = Flipped(Valid(new VectorResultDispatch(p)))
        val scalarPp = Flipped(Valid(new ScalarPpResult(p)))
        val ppProduce = Flipped(Valid(new VectorResultPacket(p)))
        val ppReady = Output(Vec(queries, Bool()))
        val dispatch = Flipped(Valid(new VectorStreamToken(p)))
        val dispatchIndex = Output(Vec(2, UInt(32.W)))
        val retire = Input(Vec(3, Valid(UInt(p.robWidth.W))))
        val query = Input(Vec(queries, new VectorStreamToken(p)))
        val ready = Output(Vec(queries, Bool()))
        val read = Input(new VectorStreamToken(p))
        val data = Output(Vec(2, Vec(8, UInt(32.W))))
        val request = Decoupled(new DLoadRequest(cache))
        val requestNative = Output(Bool())
        val response = Flipped(Valid(new DLoadResponse(cache)))
        val cachePending = Input(Bool())
        val pending = Output(Bool())
        val flush = Input(Bool())
        val counters = Output(Vec(4, UInt(64.W)))
    })
    val base = RegInit(VecInit.fill(2)(0.U(32.W)))
    val scalarPpMode = RegInit(VecInit.fill(2)(false.B))
    val scalarPp = Module(new ScalarStreamPp(p, queries))
    scalarPp.io.dispatch := io.ppDispatch
    scalarPp.io.query := VecInit(io.query.map(_.rob))
    scalarPp.io.result := io.scalarPp
    scalarPp.io.retire := io.retire
    scalarPp.io.flush := io.flush
    val nativeInput = RegInit(VecInit.fill(2)(false.B))
    val length = RegInit(VecInit.fill(2)(0.U(32.W)))
    val limit = RegInit(VecInit.fill(2)(0.U(32.W)))
    val ppStart = io.config.fire &&
        io.config.bits.field === 11.U && io.config.bits.layoutOp === 0x1c.U
    val vectorStart = ppStart && limit(io.config.bits.stream) === 8.U
    val scalarStart = ppStart && limit(io.config.bits.stream) === 1.U
    scalarPp.io.start := scalarStart && !io.config.bits.stream
    when(ppStart) { assert(scalarStart || vectorStart, "FFT32 PP limit must be 1 or 8 words") }
    val repeat = RegInit(VecInit.fill(2)(0.U(32.W)))
    val offset = RegInit(VecInit.fill(2)(0.U(32.W)))
    val reuse = RegInit(VecInit.fill(2)(0.U(16.W)))
    val addressMask = RegInit(VecInit.fill(2)("hffffffff".U(32.W)))
    // bit 0 selects the resident ring, bit 1 FIR head cleanup, and bit 3 vector FFT PP.
    val mode = RegInit(VecInit.fill(2)(0.U(4.W)))
    val enabled = RegInit(VecInit.fill(2)(false.B))
    val headCleaned = RegInit(VecInit.fill(2)(false.B))
    val fifo1HeadCleanupArmed = RegInit(false.B)
    val fillCursor = RegInit(VecInit.fill(2)(0.U(32.W)))
    // Formal input loads use the same row traversal as the layout reader.
    // Buffer tags and credits continue to follow the logical word sequence.
    val defaultDescriptor = Wire(new LayoutDescriptor)
    defaultDescriptor.size := VecInit.fill(3)(1.U(32.W))
    defaultDescriptor.stride := VecInit(Seq(4.U(32.W), 128.U(32.W), 0.U(32.W), 0.U(32.W)))
    val descriptors = RegInit(VecInit.fill(2)(defaultDescriptor))
    val descriptorSet = RegInit(VecInit.fill(2)(false.B))
    val useRows = RegInit(VecInit.fill(2)(false.B))
    val fillRows = Reg(Vec(2, new LayoutRows))
    val rowsDone = RegInit(VecInit.fill(2)(false.B))
    val storeTail = Reg(Vec(2, UInt(p.sqWidth.W)))
    val speculative = RegInit(VecInit.fill(2)(0.U.asTypeOf(new VectorStreamCursor)))
    val committed = RegInit(VecInit.fill(2)(0.U.asTypeOf(new VectorStreamCursor)))
    val data = Reg(Vec(2, Vec(64, UInt(32.W))))
    val pp = Module(new VectorStreamPp(p, queries))
    pp.io.sourceIndex := speculative(0).index
    pp.io.dispatch := io.ppDispatch
    // Register-destination ADD/SUB have ordinary stream semantics outside PP.
    pp.io.dispatch.valid := io.ppDispatch.valid && (VectorPpInstruction.recognized(io.ppDispatch.bits.inst) ||
        mode(0)(3) && VectorPpInstruction.registerRead(io.ppDispatch.bits.inst))
    pp.io.produce := io.ppProduce
    pp.io.produce.valid := io.ppProduce.valid && mode(0)(3)
    pp.io.retire := io.retire
    pp.io.query := VecInit(io.query.map(_.rob))
    pp.io.fillWord := fillCursor
    pp.io.flush := io.flush
    pp.io.restart := !io.config.bits.stream && (vectorStart ||
        io.config.fire && io.config.bits.field === 8.U && mode(0)(3))
    io.ppReady := pp.io.ready
    val credits = RegInit(VecInit.fill(2)(VecInit.fill(64)(0.U(16.W))))
    val hasCredit = VecInit(credits.map(row => VecInit(row.map(_.orR)).asUInt))
    pp.io.reusable := ~Cat(hasCredit(1), hasCredit(0))
    val lineValid = RegInit(VecInit.fill(2)(VecInit.fill(4)(false.B)))
    val lineTag = Reg(Vec(2, Vec(4, UInt(28.W))))
    val tokens = Mem(1 << p.robWidth, new VectorStreamToken(p))
    val tokenValid = RegInit(VecInit.fill(1 << p.robWidth)(false.B))
    val retired = io.retire.map(port => port.valid && tokenValid(port.bits))
    val retiredToken = io.retire.map(port => tokens(port.bits))
    def physical(source: UInt, logical: UInt): UInt =
        Mux(mode(source)(0), logical(5,0) & addressMask(source)(5,0), logical(5,0))

    // Generate the window once per retirement port. The low three bits select
    // lanes; a borrow on those bits moves the match to the following group.
    def retireWindow(start: UInt, width: UInt, mask: UInt, valid: Bool): UInt = {
        val startLane = start(2,0)
        val laneMask = mask(2,0)
        val groupMask = mask(5,3)
        val lanes = (0 until 8).map { i =>
            val lane = i.U(3.W)
            val distance = (lane - startLane) & laneMask
            val used = (lane & ~laneMask) === 0.U && distance < width
            val borrow = lane < startLane
            (used && !borrow, used && borrow)
        }
        val firstLanes = VecInit(lanes.map(_._1)).asUInt
        val nextLanes = VecInit(lanes.map(_._2)).asUInt
        val firstGroup = (0 until 8).map { i =>
            val distance = i.U(3.W) - start(5,3)
            valid && (distance & groupMask) === 0.U
        }
        VecInit((0 until 8).map { i =>
            val inRing = (i.U(3.W) & ~groupMask) === 0.U
            val previous = (i + 7) % 8
            Mux(inRing && firstGroup(i), firstLanes, 0.U(8.W)) |
                Mux(inRing && firstGroup(previous), nextLanes, 0.U(8.W))
        }).asUInt
    }

    for (operand <- 0 until 2) {
        io.dispatchIndex(operand) := speculative(io.dispatch.bits.sources(operand)).index
        val source = io.read.sources(operand)
        val wide = if (operand == 0) io.read.wideFirst else !io.read.scalarSecond
        for (lane <- 0 until 8) {
            val word = physical(source, io.read.index(operand) + lane.U)
            io.data(operand)(lane) := Mux(wide || lane.U === 0.U, data(source)(word), 0.U)
        }
    }

    def windowReady(token: VectorStreamToken): Bool = {
        (0 until 2).map { operand =>
            val source = token.sources(operand)
            val wide = if (operand == 0) token.wideFirst else !token.scalarSecond
            enabled(source) && (0 until 8).map { lane =>
                val logical = token.index(operand) + lane.U
                val position = physical(source, logical)
                val ready = hasCredit(source)(position) && Mux(scalarPpMode(source),
                    committed(source).index(31,5) === logical(31,5),
                    lineValid(source)(position(5,4)) &&
                        (mode(source)(0) || lineTag(source)(position(5,4)) === logical(31,4)))
                (!wide && lane.U =/= 0.U) || ready
            }.reduce(_ && _)
        }.reduce(_ && _)
    }
    for (query <- 0 until queries) {
        val dst = scalarPp.io.destination(query)
        val free = !hasCredit(dst.bits(6))(dst.bits(5,0))
        val sourceReady = Mux(mode(0)(3),
            pp.io.ready(query), windowReady(io.query(query)))
        io.ready(query) := (scalarPp.io.odd(query) || sourceReady) && (!dst.valid || free)
    }

    val nextCommitted = Wire(Vec(2, new VectorStreamCursor))
    val cleanHead = Wire(Vec(2, Bool()))
    for (source <- 0 until 2) {
        val readFirst = io.dispatch.bits.sources(0) === source.U
        val readSecond = io.dispatch.bits.sources(1) === source.U
        val advance = io.dispatch.valid && (readFirst || readSecond) && !io.flush
        val firstWide = readFirst && io.dispatch.bits.wideFirst
        val secondWide = readSecond && !io.dispatch.bits.scalarSecond
        val step = Mux(firstWide || secondWide, 8.U, 1.U)
        speculative(source) := VectorStreamIndex.advance(speculative(source), advance,
            step, limit(source), repeat(source), offset(source))

        // Both operands of a same-source instruction share an index and consume it once.
        val retireRead = retiredToken.zip(retired).map { case (token, valid) =>
            val first = token.sources(0) === source.U
            val second = token.sources(1) === source.U
            val start = Mux(second, token.index(1), token.index(0))
            val width = Mux((first && token.wideFirst) || (second && !token.scalarSecond), 8.U, 1.U)
            (valid && (first || second), start, width)
        }
        var cursor = committed(source)
        for ((fire, start, width) <- retireRead) {
            when(fire) {
                assert(start === cursor.index, "Stream retirement must follow the dispatch cursor")
            }
            cursor = VectorStreamIndex.advance(cursor, fire, width, limit(source), repeat(source), offset(source))
        }
        nextCommitted(source) := cursor
        committed(source) := cursor
        cleanHead(source) := enabled(source) && mode(source)(1) && !headCleaned(source) &&
            cursor.repeated >= reuse(source) && reuse(source).orR
        when(cleanHead(source)) { headCleaned(source) := true.B }
        val ringMask = Mux(mode(source)(0), addressMask(source)(5,0), 63.U(6.W))
        val consumedMasks = retireRead.map { case (fire, start, width) =>
            retireWindow(start, width, ringMask, fire)
        }
        for (word <- 0 until 64) {
            val consumed = PopCount(consumedMasks.map(_(word)))
            when(consumed.orR) {
                assert(credits(source)(word) >= consumed, "Committed stream reuse credit underflow")
                credits(source)(word) := credits(source)(word) - consumed
            }
            // Cleanup follows the committed prefix, never the dispatch cursor.
            when(cleanHead(source) && word.U < reuse(source)) {
                credits(source)(word) := 0.U
            }
        }
    }
    for (port <- 0 until 3) when(io.retire(port).valid) { tokenValid(io.retire(port).bits) := false.B }
    when(io.dispatch.valid && !io.flush) {
        val token = WireDefault(io.dispatch.bits)
        token.index := io.dispatchIndex
        tokens(io.dispatch.bits.rob) := token
        tokenValid(io.dispatch.bits.rob) := true.B
    }
    when(io.flush) {
        speculative := nextCommitted
        tokenValid.foreach(_ := false.B)
    }

    val advancedRow = nextCommitted(0).index(31,5) =/= committed(0).index(31,5)
    scalarPp.io.readRowRetired := scalarPpMode(0) && advancedRow
    val held = RegInit(false.B)
    val pending = RegInit(false.B)
    val cancelling = RegInit(false.B)
    val requestStream = Reg(Bool())
    val requestWord = Reg(UInt(32.W))
    val requestAddress = Reg(UInt(32.W))
    val requestGather = Reg(Bool())
    // One byte offset per input because the refill arbiter can alternate streams.
    val gatherOffset = RegInit(VecInit.fill(2)(0.U(32.W)))
    val prefer = RegInit(false.B)
    io.pending := pending
    io.config.ready := !pending && !io.cachePending && !io.flush
    val canFill = VecInit((0 until 2).map { stream =>
        val slot = fillCursor(stream)(5,4)
        // Preserve the existing two 32-word segments. Each segment is filled
        // by two 64-byte cache responses in this core.
        val empty = Mux(fillCursor(stream)(5),
            credits(stream).slice(32,64).map(_ === 0.U).reduce(_ && _),
            credits(stream).slice(0,32).map(_ === 0.U).reduce(_ && _))
        val more = Mux(useRows(stream), !rowsDone(stream), fillCursor(stream) < length(stream))
        val ppMayFill = (fillCursor(stream) >> 5) < scalarPp.io.permits &&
            (empty || fillCursor(stream)(4))
        enabled(stream) && more && (!scalarPpMode(stream) || ppMayFill) &&
            Mux(mode(stream)(3), (empty || fillCursor(stream)(4)) && pp.io.allowFill(stream), (!lineValid(stream)(slot) || empty))
    })
    when(!held && !pending && !io.cachePending && !io.config.valid && !io.flush && canFill.asUInt.orR) {
        val chosen = Mux(canFill(prefer), prefer, !prefer)
        requestStream := chosen
        requestWord := fillCursor(chosen)
        val logical = fillCursor(chosen)
        val addressWord = Mux(mode(chosen)(3), (logical & 31.U) | ((logical >> 5) << 6),
            logical & addressMask(chosen))
        val rowBase = fillRows(chosen).base(0)
        val gather = useRows(chosen) && !nativeInput(chosen) &&
            (descriptors(chosen).stride(0) =/= 4.U || rowBase(5,0).orR)
        requestGather := gather
        requestAddress := Mux(useRows(chosen),
            rowBase + Mux(gather, gatherOffset(chosen), Mux(logical(4), 64.U, 0.U)),
            base(chosen) + (addressWord << 2))
        held := true.B
    }
    io.request.valid := held && !pending && !io.config.valid && !io.flush
    io.requestNative := nativeInput(requestStream)
    io.request.bits := 0.U.asTypeOf(new DLoadRequest(cache))
    io.request.bits.wide := true.B
    // The L2 interface returns the whole aligned 64-byte line. Retain its
    // original word offset in requestAddress until the selected word lands.
    val alignedAddress = Cat(requestAddress(31,6), 0.U(6.W))
    io.request.bits.vaddr := alignedAddress
    io.request.bits.paddr := alignedAddress
    io.request.bits.sqTailOH := UIntToOH(storeTail(requestStream), CommitParams().sqEntries * 2)
    io.request.bits.mtype := 2.U
    when(io.request.fire) {
        held := false.B; pending := true.B; cancelling := false.B
        when(!requestWord(4) && (!requestGather || requestWord(3,0) === 0.U)) {
            lineValid(requestStream)(Cat(requestWord(5),0.U(1.W))) := false.B
            lineValid(requestStream)(Cat(requestWord(5),1.U(1.W))) := false.B
        }
    }
    when(io.response.valid) {
        assert(pending, "Stream response must have a reserved landing slot")
        pending := false.B
        cancelling := false.B
        val validFill = io.response.bits.exception === 0.U && io.response.bits.uncache === io.requestNative
        when(!io.response.bits.retry && !validFill) {
            enabled(requestStream) := false.B
            assert(false.B, "STE input fill fault or unexpected response route")
        }
        when(!io.response.bits.retry && validFill) {
            val stream = requestStream
            val slot = requestWord(5,4)
            val returnedWords = io.response.bits.line.asTypeOf(Vec(16, UInt(32.W)))
            val pickedWord = returnedWords(requestAddress(5,2))
            for (word <- 0 until 16) {
                when(!requestGather || requestWord(3,0) === word.U) {
                    val position = Cat(slot, word.U(4.W))
                    val value = Mux(requestGather, pickedWord, returnedWords(word))
                    assert(credits(stream)(position) === 0.U)
                    data(stream)(position) := value
                    credits(stream)(position) := reuse(stream)
                }
            }
            val slotComplete = !requestGather || requestWord(3,0).andR
            when(slotComplete) {
                lineValid(stream)(slot) := true.B
                lineTag(stream)(slot) := requestWord(31,4)
            }
            fillCursor(stream) := requestWord + Mux(requestGather, 1.U, 16.U)
            when(requestGather) {
                gatherOffset(stream) := Mux(requestWord(4,0).andR, 0.U,
                    gatherOffset(stream) + descriptors(stream).stride(0))
            }
            when(useRows(stream) && requestWord(4) && slotComplete) {
                rowsDone(stream) := fillRows(stream).last(descriptors(stream))
                fillRows(stream) := fillRows(stream).advance(descriptors(stream))
            }
            prefer := !stream
        }
    }
    // A cache flush may cancel a request without delivering a response. Keep
    // ownership until the cache's accepted wide work has drained, then retry.
    when(io.flush) { held := false.B; when(pending) { cancelling := true.B } }
    when(pending && cancelling && !io.cachePending && !io.response.valid) {
        pending := false.B
        cancelling := false.B
    }
    when(io.config.fire && io.config.bits.field === 14.U) {
        // This configuration is issued at the ROB head. A younger flush must
        // not forget it, nor should it disturb an already running descriptor.
        fifo1HeadCleanupArmed := true.B
    }.elsewhen(io.config.fire) {
        held := false.B
        val stream = io.config.bits.stream
        val value = io.config.bits.value
        when(!io.config.bits.output &&
            (io.config.bits.field === 0.U || io.config.bits.field === 11.U)) {
            nativeInput(stream) := io.config.bits.nativeInput
            scalarPpMode(stream) := scalarStart
        }
        enabled(stream) := false.B
        switch(io.config.bits.field) {
            is(0.U) { base(stream) := value }
            is(1.U) { length(stream) := value }
            is(12.U) {
                descriptorSet(stream) := true.B
                for (dim <- 1 to 3) {
                    when(io.config.bits.dimension === dim.U) { descriptors(stream).size(dim-1) := value }
                }
            }
            is(13.U) {
                descriptorSet(stream) := true.B
                descriptors(stream).stride(io.config.bits.dimension) := value
            }
            is(2.U) { limit(stream) := value }
            is(3.U) { repeat(stream) := value }
            is(4.U) { offset(stream) := value }
            is(5.U) { reuse(stream) := value(15,0) }
            is(6.U) { addressMask(stream) := value }
            is(7.U) {
                assert(value < 4.U || value === 8.U, "Unsupported input stream mode")
                mode(stream) := value(3,0)
            }
            is(8.U, 11.U) {
                val formalStart = io.config.bits.field === 11.U
                val startBase = Mux(formalStart, value, base(stream))
                val cleanFirHead = stream && fifo1HeadCleanupArmed && !ppStart
                val startMode = Mux(formalStart, Mux(vectorStart, 8.U, Mux(cleanFirHead, 2.U, 0.U)), mode(stream))
                when(stream) { fifo1HeadCleanupArmed := false.B }
                when(formalStart && cleanFirHead) {
                    assert(offset(stream) === 1.U && limit(stream) === reuse(stream),
                        "FIFO1 head cleanup requires a unit-slide FIR window with limit equal to reuse")
                }
                val startRows = formalStart && descriptorSet(stream)
                useRows(stream) := startRows
                rowsDone(stream) := false.B
                val cachedRows = startRows && !io.config.bits.nativeInput
                gatherOffset(stream) := 0.U
                when(startRows) {
                    assert(cachedRows || descriptors(stream).stride(0) === 4.U,
                        "Native input requires contiguous words within each row")
                    for (i <- 0 until 3) {
                        fillRows(stream).index(i) := 0.U
                        fillRows(stream).base(i) := startBase
                        assert(descriptors(stream).size(i) === 1.U || cachedRows || !descriptors(stream).stride(i+1)(5,0).orR)
                    }
                }
                when(formalStart) {
                    base(stream) := value
                    addressMask(stream) := "hffffffff".U
                    mode(stream) := startMode
                }
                assert(Mux(cachedRows, !startBase(1,0).orR, !startBase(5,0).orR) && (startRows || length(stream)(3,0) === 0.U))
                assert((startRows || length(stream).orR) && limit(stream).orR && repeat(stream).orR && reuse(stream).orR)
                assert(formalStart || addressMask(stream)(3,0) === 15.U)
                assert(!startMode(1) || reuse(stream) <= 32.U)
                assert(!startMode(0) || length(stream) <= 64.U)
                assert(!startMode(0) || (length(stream) === 32.U || length(stream) === 64.U) &&
                    addressMask(stream) === length(stream)-1.U)
                when(startMode(3)) {
                    assert((formalStart || length(stream) <= 0x1000000.U) &&
                        limit(stream) === 8.U && repeat(stream) === 2.U &&
                        offset(stream) === 0.U && reuse(stream) === 2.U && (formalStart || addressMask(stream).andR),
                        "FFT32 PP requires paired eight-word reads and a bounded descriptor")
                }
                enabled(stream) := true.B
                fillCursor(stream) := 0.U
                headCleaned(stream) := false.B
                speculative(stream).index := 0.U
                speculative(stream).boundary := limit(stream)
                speculative(stream).repeated := 0.U
                committed(stream).index := 0.U
                committed(stream).boundary := limit(stream)
                committed(stream).repeated := 0.U
                lineValid(stream).foreach(_ := false.B)
                credits(stream).foreach(_ := 0.U)
                storeTail(stream) := io.config.bits.sqTail
            }
        }
    }
    // The eight FFT destinations occupy one aligned 16-word group and preserve
    // real/imaginary parity. Only the writeback port routes payload data.
    def selectPpLanes(address: Vec[UInt]) = (0 until 16).map { offset =>
        (offset % 2 until 8 by 2).map(lane => address(lane)(3,1) === (offset / 2).U)
    }
    val write = pp.io.executeWrite
    val executeSelect = selectPpLanes(write.bits.address)
    val executeData = executeSelect.zipWithIndex.map { case (hits, offset) =>
        Mux1H(hits, (offset % 2 until 8 by 2).map(lane => write.bits.data(lane)))
    }
    val publishMask = pp.io.retireWrite.map { port =>
        VecInit(selectPpLanes(port.bits.address).map(_.reduce(_ || _))).asUInt
    }
    for (s <- 0 until 2; w <- 0 until 64) {
        val group = (s * 4 + w / 16).U
        val offset = w % 16
        val publish = pp.io.retireWrite.zip(publishMask).map { case (port, mask) =>
            port.valid && port.bits.address(0)(6,4) === group && mask(offset)
        }.reduce(_ || _)
        when(publish) {
            assert(mode(s)(3) && !hasCredit(s)(w))
            credits(s)(w) := reuse(s)
        }
        when(write.valid && write.bits.address(0)(6,4) === group && executeSelect(offset).reduce(_ || _)) {
            assert(!hasCredit(s)(w))
            data(s)(w) := executeData(offset)
        }
    }
    when(scalarPp.io.executeWrite.valid) {
        val dst = scalarPp.io.executeWrite.bits
        assert(scalarPpMode(dst.address(6)) && !hasCredit(dst.address(6))(dst.address(5,0)))
        data(dst.address(6))(dst.address(5,0)) := dst.data
    }
    for (port <- scalarPp.io.retireWrite) {
        when(port.valid) {
            val stream = port.bits(6)
            val word = port.bits(5,0)
            assert(scalarPpMode(stream) && !hasCredit(stream)(word))
            credits(stream)(word) := reuse(stream)
        }
    }
    val requests = RegInit(0.U(64.W))
    val returnedLines = RegInit(0.U(64.W))
    val retiredComputations = RegInit(0.U(64.W))
    val flushes = RegInit(0.U(64.W))
    when(io.request.fire) { requests := requests + 1.U }
    when(io.response.valid && !io.response.bits.retry) { returnedLines := returnedLines + 1.U }
    retiredComputations := retiredComputations + PopCount(retired)
    when(io.flush) { flushes := flushes + 1.U }
    io.counters := VecInit(Seq(requests, returnedLines, retiredComputations, flushes))
}
