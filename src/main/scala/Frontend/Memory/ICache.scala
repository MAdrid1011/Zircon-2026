import chisel3._
import chisel3.util._
import ZirconConfig.{FrontendParams, ICacheParams}

class IStage1Signal extends Bundle {
    val rreq = Bool()
    val vaddr = UInt(32.W)
}

class IStage2Signal(p: FrontendParams, c: ICacheParams) extends Bundle {
    val rreq = Bool()
    val vaddrWord = UInt((c.indexBits + c.offsetBits - 2).W)
    val victimWay = UInt(c.ways.W)
    val victimData = UInt(c.lineBits.W)
    val victimTag = UInt(c.tagBits.W)
    val victimValid = Bool()
    val hit = UInt(c.ways.W)
    val paddrBlock = UInt((34 - p.blockBits).W)
    val uncache = Bool()
    val fault = Bool()
}

class ICache(
    p: FrontendParams = FrontendParams(),
    c: ICacheParams = ICacheParams(),
    ramBackend: DualPortRamBackend = DualPortRamBackend.Vivado,
) extends Module {
    val io = IO(new ICacheIO(p, c))
    require(p.fetchWidth * 4 <= c.lineBytes)
    private val fetchBlocksPerLine = c.lineBytes / (p.fetchWidth * 4)
    private val fetchBytes = p.fetchWidth * 4
    private val fetchBits = fetchBytes * 8
    // Performance compute PEs (directPhysical, no private L2) pack both ways
    // into one shared 2-port fetch-block array (2 x 512x64W for 8 KiB) instead
    // of 16 low-density 32x64 macros, reading way 0 on port A and way 1 on port B.
    private val compactFetchRam = c.directPhysical && c.ways == 2 && fetchBytes == 16 && fetchBlocksPerLine == 4

    /* Memory Arrays */
    // Preserve per-way synchronous Tag/Data and small asynchronous Valid/LRU tables.
    val tagTab = VecInit.fill(c.ways)(
        Module(new SinglePortMaskedRam(c.sets, 1, c.tagBits, writeCycleReadUnused = true)).io)
    val vldTab = VecInit.fill(c.ways)(Module(new AsyncRegRam(Bool(), c.sets, 1, 1, Some(false.B))).io)
    val dataTab = if (!compactFetchRam) Some(VecInit.fill(c.ways)(
        Module(new SinglePortMaskedRam(c.sets, 1, c.lineBits, writeCycleReadUnused = true)).io)) else None
    val compactDataRam = if (compactFetchRam) Some(Seq.fill(2)(
        Module(new DualPortMaskedRam(
            depth = c.ways * c.sets * fetchBlocksPerLine,
            lanes = 8,
            laneBits = 8,
            backend = ramBackend,
            readWritePort = 1,
            fullWriteOnly = true,
            writeCycleReadUnused = true,
        )).io)) else None
    val lruTab = Module(new AsyncRegRam(UInt(2.W), c.sets, 1, 1, Some(1.U(2.W)))).io

    def index(addr: UInt): UInt = addr(c.indexBits + c.offsetBits - 1, c.offsetBits)
    def tag(addr: UInt): UInt = addr(33, c.indexBits + c.offsetBits)
    def fetchOffset(addr: UInt): UInt = addr(c.offsetBits - 1, 0) &
        (~(p.fetchWidth * 4 - 1).U(c.offsetBits.W)).asUInt
    def fragment(line: UInt, addr: UInt): UInt = {
        val words = line.asTypeOf(Vec(c.lineBytes / 4, UInt(32.W)))
        if (c.lineBytes == 4) {
            words(0)
        } else {
            val first = fetchOffset(addr)(c.offsetBits - 1, 2)
            VecInit.tabulate(p.fetchWidth)(slot => words(first + slot.U)).asUInt
        }
    }

    /* Control and Return Buffers */
    val fsm = Module(new ICacheFSM(refillBeats = if (compactFetchRam) fetchBlocksPerLine else 1))
    val missC1 = RegInit(false.B)
    val rbuf = Reg(UInt(c.lineBits.W))
    val responseWords = Reg(Vec(p.fetchWidth, UInt(32.W)))
    val responseFields = Reg(Vec(p.fetchWidth, new FrontendPredecodeFields))
    val hitWordsSnapshot = Reg(Vec(c.ways, Vec(p.fetchWidth, UInt(32.W))))
    val hitFieldsSnapshot = Reg(Vec(c.ways, Vec(p.fetchWidth, new FrontendPredecodeFields)))
    val payloadSelect = RegInit(VecInit.fill(p.fetchWidth)(0.U((c.ways + 1).W)))
    def predecodeWords(words: Vec[UInt]): Vec[FrontendPredecodeFields] = {
        VecInit((0 until p.fetchWidth).map { slot =>
            val predecode = Module(new PredecodeFields)
            predecode.io.inst := words(slot)
            predecode.io.fields
        })
    }
    val dbufFault = RegInit(0.U(p.fetchWidth.W))
    val readSlot = RegInit(0.U(p.slotBits.W))
    io.miss := missC1
    val invalidateActive = RegInit(false.B)
    val invalidateDone = RegInit(false.B)
    val invalidateSet = RegInit(0.U(c.indexBits.W))
    val invalidateStart = io.maintenance.request && !invalidateActive && !invalidateDone &&
        fsm.io.cc.ready && !missC1
    when(invalidateStart) {
        invalidateActive := true.B
        invalidateSet := 0.U
    }
    when(invalidateActive) {
        when(invalidateSet === (c.sets - 1).U) {
            invalidateActive := false.B
            invalidateDone := true.B
        }.otherwise {
            invalidateSet := invalidateSet + 1.U
        }
    }
    when(invalidateDone && !io.maintenance.request) { invalidateDone := false.B }
    io.maintenance.done := invalidateDone

    /* Stage 1: Request / PF */
    val c1s1 = Wire(new IStage1Signal)
    c1s1.rreq := io.pp.request.fire
    c1s1.vaddr := io.pp.request.bits.pc

    /* Stage 2: RAM Output, Translation and Hit Check / IF1 */
    val c1s2 = Reg(new IStage1Signal)
    val c1s2TlbVaddrInverted = Reg(UInt(32.W))
    val c1s2TlbVaddr = ~c1s2TlbVaddrInverted
    val c1s2FragmentOH = Reg(UInt(fetchBlocksPerLine.W))
    val c1s3 = Reg(new IStage2Signal(p, c))
    def fragmentFromOH(line: UInt): UInt = {
        val words = line.asTypeOf(Vec(c.lineBytes / 4, UInt(32.W)))
        val blocks = (0 until fetchBlocksPerLine).map { block =>
            VecInit((0 until p.fetchWidth).map(slot => words(block * p.fetchWidth + slot))).asUInt
        }
        Mux1H(c1s2FragmentOH.asBools, blocks)
    }
    when(invalidateStart) {
        c1s2.rreq := false.B
        c1s3.rreq := false.B
    }
    val directPaddr = Cat(0.U(2.W), c1s2.vaddr)
    val localTranslation = WireDefault(false.B)
    val translationValid = WireDefault(io.mmu.response.valid)
    val translatedBlock = WireDefault(io.mmu.response.bits.paddr(33, p.blockBits))
    val translatedUncache = WireDefault(io.mmu.response.bits.uncache)
    val translatedFault = WireDefault(io.mmu.response.bits.fault)

    if (c.tlbEnabled) {
        val itlb = Module(new InstructionTLB(paddrLowBits = p.blockBits))
        itlb.io.lookup(0).bits.vaddr := c1s2TlbVaddr(31, p.blockBits)
        val manage = io.tlb.get
        val activeAsid = RegInit(0.U(9.W))
        val asidChanged = activeAsid =/= manage.control.asid
        val direct = !manage.control.enabled || manage.control.privilege === 3.U
        val tlbHit = itlb.io.response(0).hit && !asidChanged && !manage.flush
        itlb.io.lookup(0).valid := c1s2.rreq && !direct && !asidChanged && !io.flush && !manage.flush
        itlb.io.refill := manage.refill
        itlb.io.scopeUpdate.valid := asidChanged
        itlb.io.scopeUpdate.bits.asid := manage.control.asid
        itlb.io.flush := manage.flush
        when(asidChanged) {
            activeAsid := manage.control.asid
        }
        localTranslation := direct || tlbHit
        translationValid := c1s2.rreq && localTranslation
        translatedBlock := Mux(
            direct,
            directPaddr(33, p.blockBits),
            itlb.io.response(0).paddr,
        )
        translatedUncache := Mux(
            direct,
            PMA.attribute(directPaddr) =/= PMAAttribute.cached,
            itlb.io.response(0).pma =/= PMAAttribute.cached,
        )
        translatedFault := Mux(
            direct,
            !PMA.executable(directPaddr),
            !MMUPermission.instruction(itlb.io.response(0), manage.control) ||
                itlb.io.response(0).pma === PMAAttribute.invalid,
        )
    } else if (c.directPhysical) {
        localTranslation := true.B
        translationValid := c1s2.rreq
        translatedBlock := directPaddr(33, p.blockBits)
        translatedUncache := PMA.attribute(directPaddr) =/= PMAAttribute.cached
        translatedFault := false.B
    }
    val c1s2MayRelease = c1s2.rreq && translationValid && !missC1 && fsm.io.cc.ready &&
        (!c1s3.rreq || (!missC1 && io.pp.response.ready))
    val c1s2Go = c1s2MayRelease && !io.flush
    val translationDrain = if (c.tlbEnabled || c.directPhysical) None else Some(RegInit(false.B))
    val translationSlotAvailable = translationDrain.map(drain => !drain).getOrElse(true.B)
    val flushCanReplaceTranslation = if (c.tlbEnabled || c.directPhysical) io.flush else
        io.flush && (!c1s2.rreq || io.mmu.response.valid)
    io.pp.request.ready := !reset.asBool && !io.maintenance.request && !invalidateActive && !missC1 && fsm.io.cc.ready &&
        translationSlotAvailable && (!c1s2.rreq || c1s2Go || flushCanReplaceTranslation)
    io.mmu.request.valid := c1s2.rreq && !localTranslation && !io.flush
    io.mmu.request.bits.pc := c1s2.vaddr
    io.mmu.response.ready := (if (c.tlbEnabled || c.directPhysical) true.B else
        translationDrain.get || c1s2Go || (io.flush && c1s2.rreq))
    if (!c.tlbEnabled && !c.directPhysical) {
        when(io.flush && c1s2.rreq && !io.mmu.response.valid) {
            translationDrain.get := true.B
        }
        when(translationDrain.get && io.mmu.response.fire) {
            translationDrain.get := false.B
        }
    }
    val faultC1s2 = translatedFault || c1s2.vaddr(1, 0).orR
    val hitC1s2 = VecInit(tagTab.zip(vldTab).map { case (t, v) =>
        t.dataOut === tag(Cat(translatedBlock, 0.U(p.blockBits.W))) && v.rdata(0)
    }).asUInt
    val c1s3In = Wire(new IStage2Signal(p, c))
    c1s3In.rreq := c1s2.rreq
    c1s3In.vaddrWord := c1s2.vaddr(c.indexBits + c.offsetBits - 1, 2)
    c1s3In.paddrBlock := translatedBlock
    c1s3In.uncache := translatedUncache
    c1s3In.fault := faultC1s2
    c1s3In.hit := hitC1s2
    val hitWordsPerWay = if (compactFetchRam) {
        val ram = compactDataRam.get
        Seq(
            Cat(ram(1).douta, ram(0).douta),
            Cat(ram(1).doutb, ram(0).doutb),
        )
    } else {
        dataTab.get.map(t => fragmentFromOH(t.dataOut))
    }
    val hitFieldsPerWay = hitWordsPerWay.map { wayWords =>
        VecInit((0 until p.fetchWidth).map { slot =>
            val predecode = Module(new PredecodeFields)
            predecode.io.inst := wayWords.asTypeOf(Vec(p.fetchWidth, UInt(32.W)))(slot)
            predecode.io.fields
        })
    }
    c1s3In.victimWay := lruTab.rdata(0)
    c1s3In.victimData := (if (compactFetchRam) 0.U(c.lineBits.W) else Mux1H(lruTab.rdata(0), dataTab.get.map(_.dataOut)))
    c1s3In.victimTag := Mux1H(lruTab.rdata(0), tagTab.map(_.dataOut))
    c1s3In.victimValid := Mux1H(lruTab.rdata(0), vldTab.map(_.rdata(0)))

    when(fsm.io.cc.cmiss) { missC1 := false.B }
    when(c1s2Go) { missC1 := !faultC1s2 && (translatedUncache || !hitC1s2.orR) }
    when(io.flush && fsm.io.cc.ready) { missC1 := false.B }

    /* Stage 3: Way/Return Selection and Miss Service / IF2 */
    val c1s3Vaddr = Cat(0.U((32 - c.indexBits - c.offsetBits).W), c1s3.vaddrWord, 0.U(2.W))
    val c1s3Paddr = if (p.blockBits == 2) {
        Cat(c1s3.paddrBlock, 0.U(2.W))
    } else {
        Cat(c1s3.paddrBlock, c1s3Vaddr(p.blockBits - 1, 2), 0.U(2.W))
    }
    io.pp.response.valid := c1s3.rreq && !missC1 && !io.flush
    io.pp.response.bits.mask := FrontendMath.range(c1s3Vaddr, p)
    for (slot <- 0 until p.fetchWidth) {
        io.pp.response.bits.inst(slot) := Mux1H(
            payloadSelect(slot).asBools,
            hitWordsSnapshot.map(_(slot)) :+ responseWords(slot),
        )
        io.pp.response.bits.fields(slot) := Mux1H(
            payloadSelect(slot).asBools,
            hitFieldsSnapshot.map(_(slot)) :+ responseFields(slot),
        )
    }
    io.pp.response.bits.fault := Mux(
        c1s3.fault,
        io.pp.response.bits.mask,
        dbufFault & io.pp.response.bits.mask
    )

    // The payload is unobservable without rreq, but a miss retains it even after
    // flush until the lower transaction drains. Keep FSM ready off its wide D enables.
    val payloadMayOverwrite = (if (compactFetchRam) fsm.io.cc.ready else true.B) &&
        !missC1 && (!c1s3.rreq || io.pp.response.fire)
    when(payloadMayOverwrite) {
        for (way <- 0 until c.ways) {
            hitWordsSnapshot(way) := hitWordsPerWay(way).asTypeOf(Vec(p.fetchWidth, UInt(32.W)))
            hitFieldsSnapshot(way) := hitFieldsPerWay(way)
        }
        c1s3.vaddrWord := c1s3In.vaddrWord
        c1s3.paddrBlock := c1s3In.paddrBlock
        c1s3.uncache := c1s3In.uncache
        c1s3.fault := c1s3In.fault
        c1s3.hit := c1s3In.hit
        c1s3.victimWay := c1s3In.victimWay
        c1s3.victimData := c1s3In.victimData
        c1s3.victimTag := c1s3In.victimTag
        c1s3.victimValid := c1s3In.victimValid
    }
    when(c1s2Go) { assert(payloadMayOverwrite) }
    // Consumption and flush clear validity, while an active lower transaction retains its address.
    when(io.pp.response.fire) { c1s3.rreq := false.B }
    when(c1s2Go) {
        c1s3.rreq := true.B
        c1s2.rreq := false.B
        val visibleSlots = FrontendMath.range(c1s2.vaddr, p)
        val hitPayload = hitC1s2.orR && !translatedUncache && !faultC1s2
        for (slot <- 0 until p.fetchWidth) {
            payloadSelect(slot) := Mux(visibleSlots(slot),
                Cat(!hitPayload, hitC1s2 & Fill(c.ways, hitPayload)), 0.U)
        }
        dbufFault := 0.U
    }
    when(io.flush) { c1s2.rreq := false.B; c1s3.rreq := false.B }
    when(io.pp.request.fire) {
        c1s2 := c1s1
        c1s2TlbVaddrInverted := ~io.pp.request.bits.pc
        c1s2FragmentOH := (if (fetchBlocksPerLine == 1) 1.U else
            UIntToOH(io.pp.request.bits.pc(c.offsetBits - 1, p.blockBits), fetchBlocksPerLine))
    }
    // Only request validity needs reset; payload is written before it can be observed.
    when(reset.asBool) { c1s2.rreq := false.B; c1s3.rreq := false.B }

    /* FSM Connections */
    fsm.io.cc.rreq := c1s3.rreq
    fsm.io.cc.uncache := c1s3.uncache
    fsm.io.cc.fault := c1s3.fault
    fsm.io.cc.hit := c1s3.hit
    fsm.io.cc.lru := c1s3.victimWay
    fsm.io.cc.flush := io.flush
    fsm.io.cc.consumed := io.pp.response.fire
    fsm.io.cc.responseReady := io.pp.response.ready
    fsm.io.l2.ready := io.l2.request.ready
    fsm.io.l2.rrsp := io.l2.response.fire
    fsm.io.l2.error := io.l2.response.bits.error
    fsm.io.l2.more := c1s3.uncache && readSlot =/= (p.fetchWidth - 1).U && c1s3.rreq && !io.flush

    /* LRU and Array Ports */
    lruTab.raddr(0) := index(c1s2.vaddr)
    lruTab.wen(0) := fsm.io.cc.lruUpd.orR
    lruTab.waddr(0) := index(c1s3Vaddr)
    lruTab.wdata(0) := fsm.io.cc.lruUpd
    // ICacheFSM asserts exactly one address owner; all candidates reach the SRAM in parallel.
    val arrayAddress = Mux1H(fsm.io.cc.addrOH.asBools, Seq(
        index(c1s1.vaddr), index(c1s2.vaddr), index(c1s3Vaddr),
    ))
    // A flush may replace an occupied S2 with the redirect PC in this cycle.
    val arrayEnable =
        (fsm.io.cc.addrOH(0) && io.pp.request.ready) ||
            (fsm.io.cc.addrOH(1) && c1s2.rreq) ||
            (fsm.io.cc.addrOH(2) && ((c1s3.rreq && !io.flush) || fsm.io.cc.memWe.orR))
    for (way <- 0 until c.ways) {
        // A disabled port does not observe its address. Complementary idle values
        // keep each way's active address load bounded without changing RAM timing.
        val wayAddress = Mux(arrayEnable, arrayAddress,
            Fill(c.indexBits, (way & 1).U(1.W)))
        tagTab(way).clock := clock
        tagTab(way).address := wayAddress
        tagTab(way).writeAddress := index(c1s3Vaddr)
        tagTab(way).enable := arrayEnable
        tagTab(way).dataIn := tag(c1s3Paddr)
        tagTab(way).write := fsm.io.cc.tagvWe(way)
        tagTab(way).mask := 1.U
        dataTab.foreach { tab =>
            tab(way).clock := clock
            tab(way).address := wayAddress
            tab(way).writeAddress := index(c1s3Vaddr)
            tab(way).enable := arrayEnable
            tab(way).dataIn := rbuf
            tab(way).write := fsm.io.cc.memWe(way)
            tab(way).mask := 1.U
        }
        vldTab(way).raddr(0) := index(c1s2.vaddr)
        vldTab(way).wen(0) := invalidateActive || fsm.io.cc.tagvWe(way)
        vldTab(way).waddr(0) := Mux(invalidateActive, invalidateSet, index(c1s3Vaddr))
        vldTab(way).wdata(0) := !invalidateActive
    }
    compactDataRam.foreach { ram =>
        def blockIndex(addr: UInt): UInt = addr(c.indexBits + c.offsetBits - 1, p.blockBits)
        val fetchBlockAddr = Mux1H(fsm.io.cc.addrOH.asBools, Seq(
            blockIndex(c1s1.vaddr), blockIndex(c1s2.vaddr), blockIndex(c1s3Vaddr),
        ))
        val refillWrite = fsm.io.cc.memWe.orR
        val refillWayBit = fsm.io.cc.memWe(1)
        val refillAddr = Cat(refillWayBit, index(c1s3Vaddr), fsm.io.cc.refillBeat)
        val rbufBlocks = rbuf.asTypeOf(Vec(fetchBlocksPerLine, UInt(fetchBits.W)))
        val refillData = rbufBlocks(fsm.io.cc.refillBeat)
        for (stripe <- 0 until 2) {
            ram(stripe).clka := clock
            ram(stripe).addra := Cat(0.U(1.W), fetchBlockAddr)
            ram(stripe).ena := arrayEnable && !refillWrite
            ram(stripe).wea := 0.U
            ram(stripe).writeAllA := false.B
            ram(stripe).dina := 0.U
            ram(stripe).addrb := Mux(refillWrite, refillAddr, Cat(1.U(1.W), fetchBlockAddr))
            ram(stripe).writeAddress := refillAddr
            ram(stripe).enb := arrayEnable
            ram(stripe).web := 0.U
            ram(stripe).writeAllB := refillWrite
            ram(stripe).dinb := refillData(stripe * 64 + 63, stripe * 64)
        }
    }

    /* Lower Request and Return Buffers */
    io.l2.request.valid := fsm.io.l2.rreq
    io.l2.request.bits.uncache := c1s3.uncache
    io.l2.request.bits.victimValid := (if (compactFetchRam) false.B else !c1s3.uncache && c1s3.victimValid)
    io.l2.request.bits.victimLine := Cat(
        c1s3.victimTag,
        index(c1s3Paddr),
    )
    io.l2.request.bits.victimData := (if (compactFetchRam) 0.U(c.lineBits.W) else c1s3.victimData)
    io.l2.request.bits.paddr := Mux(
        c1s3.uncache,
        Cat(c1s3Paddr(33, p.blockBits), 0.U(p.blockBits.W)) | (readSlot << 2),
        Cat(c1s3Paddr(33, c.offsetBits), 0.U(c.offsetBits.W))
    )
    io.l2.response.ready := fsm.io.l2.pending
    // Every response-visible slot is overwritten before Wait; masked slots need no clearing.
    when(fsm.io.cc.start) {
        readSlot := (if (p.fetchWidth == 1) 0.U else c1s3Vaddr(p.blockBits - 1, 2))
    }
    when(io.l2.response.fire) {
        val responseError = io.l2.response.bits.error
        when(c1s3.uncache) {
            if (p.fetchWidth == 1) responseWords(0) := io.l2.response.bits.data(31, 0)
            else responseWords(readSlot) := io.l2.response.bits.data(31, 0)
            val predecode = Module(new PredecodeFields)
            predecode.io.inst := io.l2.response.bits.data(31, 0)
            if (p.fetchWidth == 1) responseFields(0) := predecode.io.fields
            else responseFields(readSlot) := predecode.io.fields
            dbufFault := dbufFault | Mux(responseError, UIntToOH(readSlot, p.fetchWidth), 0.U)
            readSlot := readSlot + 1.U
        }.otherwise {
            rbuf := io.l2.response.bits.data
            val refillWords = fragment(io.l2.response.bits.data, c1s3Vaddr).asTypeOf(Vec(p.fetchWidth, UInt(32.W)))
            responseWords := refillWords
            responseFields := predecodeWords(refillWords)
            dbufFault := Fill(p.fetchWidth, responseError)
        }
    }

    /* Assertions and Optional Statistics */
    assert(!(c1s2Go && io.l2.response.fire), "ICache: new fetch cannot overlap lower response")
    when(fsm.io.cc.tagvWe.orR || fsm.io.cc.memWe.orR) {
        assert(fsm.io.cc.addrOH === 4.U,
            "ICache writes must use the retained miss address")
    }
    when(c1s2Go && !faultC1s2) {
        assert(PopCount(hitC1s2) <= 1.U, "ICache: multiple hits")
        assert(
            Cat(translatedBlock, c1s2.vaddr(p.blockBits - 1, 0))(c.offsetBits + c.indexBits - 1, 0) ===
                c1s2.vaddr(c.offsetBits + c.indexBits - 1, 0),
            "ICache: translation changed page-offset index bits"
        )
    }
    if (p.observe) {
        val visitReg = RegInit(0.U(64.W))
        val hitReg = RegInit(0.U(64.W))
        val missCycleReg = RegInit(0.U(64.W))
        val visit = c1s2Go && !faultC1s2 && !translatedUncache
        when(visit) { visitReg := visitReg + 1.U }
        when(visit && hitC1s2.orR) { hitReg := hitReg + 1.U }
        when(missC1) { missCycleReg := missCycleReg + 1.U }
        io.dbg.get.visit := visitReg
        io.dbg.get.hit := hitReg
        io.dbg.get.missCycle := missCycleReg
    }
}
