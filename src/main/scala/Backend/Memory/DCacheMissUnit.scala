import chisel3._
import chisel3.util._
import ZirconConfig.Cache._
import ZirconConfig.DCacheParams
import ZirconUtil.InheritFields

class DCacheMissEntry(p: DCacheParams) extends DLoadRequest(p) {
    val prefetch = Bool()
    val store = Bool()
    val writeCombine = Bool()
    val lane = Bool()
    val way = UInt(l1Way.W)
    val forwardData = UInt(32.W)
    val forwardMask = UInt(4.W)
    val storeData = UInt(32.W)
    val storeMask = UInt(4.W)
    val storeSize = UInt(2.W)
    val storeLine = UInt(l1LineBits.W)
    val storeLineMask = UInt(l1Line.W)
    val victimValid = Bool()
    val victimLine = UInt((34 - l1Offset).W)
    val victimDirty = Bool()
}

class DCacheMissAllocate(p: DCacheParams) extends DCacheMissEntry(p) {
    val victimData = UInt(l1LineBits.W)
}

class DCacheInstall extends Bundle {
    val line = UInt((34 - l1Offset).W)
    val way = UInt(l1Way.W)
    val data = UInt(l1LineBits.W)
    val dirty = Bool()
    val beat = UInt(2.W)
    val last = Bool()
}

class DCacheMissCompletion(p: DCacheParams) extends Bundle {
    val prefetch = Bool()
    val store = Bool()
    val lane = Bool()
    val response = new DLoadResponse(p)
    val storeResponse = new DStoreResponse
    val preserve = Bool()
}

class DCacheMissMemoryIO extends Bundle {
    val req = Decoupled(new DMemoryRequest)
    val rsp = Flipped(Decoupled(new DMemoryResponse))
}

class DCachePrefetchClaim(p: DCacheParams) extends DLoadRequest(p) {
    val lane = Bool()
    val forwardData = UInt(32.W)
    val forwardMask = UInt(4.W)
}
class DCacheMissUnitIO(p: DCacheParams) extends Bundle {
    val claim = Flipped(Decoupled(new DCachePrefetchClaim(p)))
    val prefetchLine = Output(UInt((34-l1Offset).W))
    val allocate = Flipped(Decoupled(new DCacheMissAllocate(p)))
    val flush = Input(Bool())
    val memory = new DCacheMissMemoryIO
    val install = Decoupled(new DCacheInstall)
    val complete = Decoupled(new DCacheMissCompletion(p))
    val busy = Output(Bool())
    val wideLoadPending = Output(UInt(2.W))
    val victimReadValid = Output(Bool())
    val victimReadRow = Output(UInt((p.indexBits + 2).W))
    val victimReadWay = Output(UInt(l1Way.W))
    val victimReadData = Input(UInt(128.W))
}

/** One outstanding cached refill or ordered uncached access.
  *
  * Every outward control output is decoded from `state`. Lower response data only
  * updates local registers and cannot reach another module combinationally.
  */
class DCacheMissUnit(
    val p: DCacheParams = DCacheParams(),
    val compactDataRam: Boolean = false,
) extends Module {
    val io = IO(new DCacheMissUnitIO(p))

    val idle :: readVictim :: send :: waitResponse :: install :: respond :: Nil = Enum(6)
    val state = RegInit(idle)
    // The idle state prewrites both payloads before any request can observe them.
    val entry = Reg(new DCacheMissEntry(p))
    val lineBeats = Reg(Vec(4, UInt(128.W)))
    val line = lineBeats.asUInt
    val lineDirty = RegInit(false.B)
    val error = RegInit(false.B)
    val discard = RegInit(false.B)
    val victimBeat = if (compactDataRam) Some(RegInit(0.U(3.W))) else None
    val installBeat = if (compactDataRam) Some(RegInit(0.U(2.W))) else None
    val responded = if (compactDataRam) Some(RegInit(false.B)) else None

    def offset(address: UInt): UInt = address(l1Offset - 1, 0)
    def requestedMask(request: DLoadRequest): UInt =
        MuxLookup(request.mtype(1, 0), 0.U(4.W))(Seq(0.U -> 1.U, 1.U -> 3.U, 2.U -> 15.U))
    def extend(data: UInt, mtype: UInt): UInt = MuxLookup(mtype(1, 0), data)(Seq(
        0.U -> Cat(Fill(24, data(7) && !mtype(2)), data(7, 0)),
        1.U -> Cat(Fill(16, data(15) && !mtype(2)), data(15, 0))
    ))

    // A full-line Store owns every byte; L2 acquires its replacement without a target read.
    val overwrite = entry.store && entry.wide && !entry.uncache && entry.storeLineMask.andR
    io.prefetchLine := entry.paddr(33,l1Offset)
    io.claim.ready := entry.prefetch && !entry.store && !entry.uncache && !discard && !io.flush &&
        (state===waitResponse || state===install)
    when(io.claim.fire) {
        // Transfer only the response owner; the selected way and victim stay unchanged.
        entry.prefetch := false.B
        entry.lane := io.claim.bits.lane
        entry.slot := io.claim.bits.slot
        entry.vaddr := io.claim.bits.vaddr
        entry.paddr := io.claim.bits.paddr
        entry.mtype := io.claim.bits.mtype
        entry.wide := io.claim.bits.wide
        entry.atomic := io.claim.bits.atomic
        entry.forwardData := io.claim.bits.forwardData
        entry.forwardMask := io.claim.bits.forwardMask
    }
    val preserve = entry.store || (entry.uncache && entry.ioAuthorized)
    val flushed = io.flush && !preserve
    val cachedWord = line.asTypeOf(Vec(l1Line / 4, UInt(32.W)))(entry.paddr(l1Offset - 1, 2))
    val byteOffset = entry.paddr(1, 0)
    val memoryWord = Mux(entry.uncache, line(31, 0), cachedWord >> (byteOffset << 3))
    val shiftedForwardData = entry.forwardData >> (byteOffset << 3)
    val shiftedForwardMask = entry.forwardMask >> byteOffset
    val mergedWord = VecInit((0 until 4).map { byte =>
        Mux(
            shiftedForwardMask(byte),
            shiftedForwardData(8 * byte + 7, 8 * byte),
            memoryWord(8 * byte + 7, 8 * byte)
        )
    }).asUInt
    val storeWord = entry.paddr(l1Offset - 1, 2)
    val scalarStoreLineMask = VecInit.tabulate(l1Line) { byte =>
        storeWord === (byte / 4).U && entry.storeMask(byte % 4)
    }.asUInt
    val storeLineMask = Mux(entry.wide, entry.storeLineMask, scalarStoreLineMask)
    val storeLineData = Mux(entry.wide, entry.storeLine, Fill(l1Line / 4, entry.storeData))
    val installedLine = VecInit((0 until l1Line).map { byte =>
        Mux(storeLineMask(byte), storeLineData(8 * byte + 7, 8 * byte), line(8 * byte + 7, 8 * byte))
    }).asUInt

    io.allocate.ready := state === idle
    io.memory.req.valid := state === send
    io.memory.req.bits := 0.U.asTypeOf(new DMemoryRequest)
    io.memory.req.bits.paddr := Mux(
        entry.uncache,
        entry.paddr,
        Cat(entry.paddr(33, l1Offset), 0.U(l1Offset.W))
    )
    io.memory.req.bits.write := entry.store && entry.uncache || overwrite
    io.memory.req.bits.uncache := entry.uncache
    io.memory.req.bits.size := Mux(entry.store, entry.storeSize, entry.mtype(1, 0))
    io.memory.req.bits.data := entry.storeData
    io.memory.req.bits.mask := entry.storeMask
    io.memory.req.bits.victimValid := entry.victimValid && !entry.uncache
    io.memory.req.bits.victimLine := entry.victimLine
    io.memory.req.bits.victimData := line
    io.memory.req.bits.victimDirty := entry.victimDirty
    io.memory.req.bits.victimOnly := false.B
    io.memory.rsp.ready := state === waitResponse

    io.install.valid := state === install
    io.install.bits.line := entry.paddr(33, l1Offset)
    io.install.bits.way := entry.way
    io.install.bits.data := Mux(entry.store, installedLine, line)
    io.install.bits.dirty := entry.store || lineDirty
    io.install.bits.beat := installBeat.getOrElse(0.U)
    io.install.bits.last := installBeat.map(_ === 3.U).getOrElse(true.B)

    io.victimReadValid := compactDataRam.B && state === readVictim && victimBeat.map(_ < 4.U).getOrElse(false.B)
    io.victimReadRow := Cat(entry.victimLine(p.indexBits - 1, 0), victimBeat.map(_(1, 0)).getOrElse(0.U(2.W)))
    io.victimReadWay := entry.way

    val earlyComplete = if (compactDataRam) {
        state === install && !entry.store && !entry.prefetch && !discard && !responded.get
    } else {
        false.B
    }
    if (compactDataRam) {
        when(earlyComplete && io.complete.fire) {
            responded.get := true.B
        }
    }

    io.complete.valid := (state === respond && !discard) || earlyComplete
    io.complete.bits.prefetch := entry.prefetch
    io.complete.bits.store := entry.store
    io.complete.bits.lane := entry.lane
    io.complete.bits.preserve := preserve
    io.complete.bits.response.slot := entry.slot
    io.complete.bits.response.wide := entry.wide
    io.complete.bits.response.line := line
    io.complete.bits.response.data := extend(mergedWord, entry.mtype)
    io.complete.bits.response.exception := Mux(error, 5.U, 0.U)
    io.complete.bits.response.retry := false.B
    io.complete.bits.response.uncache := entry.uncache
    io.complete.bits.response.atomic := entry.atomic
    io.complete.bits.storeResponse.exception := Mux(error, 7.U, 0.U)
    io.busy := state =/= idle
    io.wideLoadPending := Mux(io.busy && entry.wide && !entry.store,
        UIntToOH(entry.lane, 2), 0.U)

    switch(state) {
        is(idle) {
            // Idle payload is invisible until allocation advances the state.
            // Prewrite it without putting late miss eligibility on every payload D input.
            entry := 0.U.asTypeOf(new DCacheMissEntry(p))
            InheritFields(entry, io.allocate.bits)
            if (!compactDataRam) {
                lineBeats := io.allocate.bits.victimData.asTypeOf(Vec(4, UInt(128.W)))
            }
            when(io.allocate.fire) {
                lineDirty := false.B
                error := false.B
                discard := false.B
                victimBeat.foreach(_ := 0.U)
                installBeat.foreach(_ := 0.U)
                responded.foreach(_ := false.B)
                val needVictimRead = compactDataRam.B && io.allocate.bits.victimValid &&
                    io.allocate.bits.victimDirty && !io.allocate.bits.uncache
                state := Mux(needVictimRead, readVictim, send)
            }
        }
        is(readVictim) {
            if (compactDataRam) {
                val vb = victimBeat.get
                when(vb === 1.U) { lineBeats(0) := io.victimReadData }
                when(vb === 2.U) { lineBeats(1) := io.victimReadData }
                when(vb === 3.U) { lineBeats(2) := io.victimReadData }
                when(vb === 4.U) {
                    lineBeats(3) := io.victimReadData
                    state := send
                }.otherwise {
                    vb := vb + 1.U
                }
            } else {
                state := send
            }
        }
        is(send) {
            when(io.memory.req.fire) {
                state := waitResponse
            }
        }
        is(waitResponse) {
            when(io.memory.rsp.fire) {
                lineBeats := io.memory.rsp.bits.data.asTypeOf(Vec(4, UInt(128.W)))
                lineDirty := io.memory.rsp.bits.dirty
                error := io.memory.rsp.bits.error
                installBeat.foreach(_ := 0.U)
                responded.foreach(_ := false.B)
                when(io.memory.rsp.bits.error || entry.uncache) {
                    state := Mux(discard, idle, respond)
                }.elsewhen(discard && !io.memory.rsp.bits.dirty) {
                    state := idle
                }.otherwise {
                    state := install
                }
            }
        }
        is(install) {
            when(io.install.fire) {
                if (compactDataRam) {
                    val ib = installBeat.get
                    when(ib === 3.U) {
                        val doneResponded = responded.get || (earlyComplete && io.complete.fire)
                        state := Mux(
                            discard || flushed || doneResponded || (entry.prefetch && !io.claim.fire),
                            idle,
                            respond,
                        )
                    }.otherwise {
                        ib := ib + 1.U
                    }
                } else {
                    state := Mux(discard, idle, respond)
                }
            }
        }
        is(respond) {
            when(io.complete.fire || discard) {
                state := idle
            }
        }
    }

    // Recovery owns the edge. A request accepted by lower memory on the same
    // edge must still be drained, while an unsent request can be removed.
    when(flushed) {
        switch(state) {
            is(readVictim) {
                state := idle
            }
            is(send) {
                when(io.memory.req.fire) {
                    discard := true.B
                    state := waitResponse
                }.otherwise {
                    state := idle
                }
            }
            is(waitResponse) {
                when(io.memory.rsp.fire) {
                    discard := true.B
                    state := Mux(
                        io.memory.rsp.bits.error || entry.uncache || !io.memory.rsp.bits.dirty,
                        idle,
                        install
                    )
                }.otherwise {
                    discard := true.B
                }
            }
            is(install) {
                discard := true.B
                if (!compactDataRam) {
                    when(!lineDirty) {
                        state := idle
                    }
                }
            }
            is(respond) {
                state := idle
            }
        }
    }

    when(state === install) {
        assert(!entry.uncache && !error, "DCacheMissUnit: only successful cached accesses install")
    }
    when(io.allocate.fire) {
        val mask = (requestedMask(io.allocate.bits) << io.allocate.bits.paddr(1, 0))(3, 0)
        assert(io.allocate.bits.way.orR || io.allocate.bits.uncache, "DCacheMissUnit: cached miss needs a victim")
        assert(PopCount(io.allocate.bits.way) <= 1.U, "DCacheMissUnit: victim must be one-hot")
        when(!io.allocate.bits.store) {
            assert(!(io.allocate.bits.forwardMask & ~mask).orR, "DCacheMissUnit: forwarding exceeds access mask")
        }
        when(io.allocate.bits.victimValid) {
            assert(!io.allocate.bits.uncache, "DCacheMissUnit: uncached access cannot carry a victim")
        }
    }
}
