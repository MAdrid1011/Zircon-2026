import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import ZirconConfig._

class ScalarPpDecodeHarness extends Module {
    val inst = IO(Input(UInt(32.W)))
    val admitted = IO(Output(Bool()))
    val legal = IO(Output(Bool()))
    val preservesVstart = IO(Output(Bool()))
    val decoder = Module(new VectorDecoder(enableSte = true))
    decoder.io.instruction := inst
    val groups = Module(new VectorRegisterGroups(enableSte = true))
    groups.io.instruction := inst
    groups.io.control := decoder.io.control
    groups.io.vtype := "h80000000".U
    groups.io.vl := 0.U
    groups.io.vstart := 3.U
    admitted := VectorDecoder.recognized(inst, enableSte = true)
    legal := decoder.io.control.legal && groups.io.groups.legal
    preservesVstart := VectorStreamInstruction.preservesVstart(inst)
}

class ScalarStreamPpSpec extends AnyFreeSpec with ChiselSim with VectorFftPpChecks {
    private def scalarWriter(odd: Boolean): BigInt =
        if (odd) BigInt("5800680b", 16) else BigInt("5010280b", 16)

    "decode scalar PP independently of RVV state while ignoring the low destination bits" in {
        simulate(new ScalarPpDecodeHarness) { dut =>
            def encode(form: Int, op: Int, rd: Int, src1: Int, src2: Int): BigInt =
                (BigInt(op) << 25) | (src2 << 20) | (src1 << 15) | (form << 12) | (rd << 7) | 0x0b
            for (rd <- 16 until 24; inst <- Seq(encode(2,0x28,rd,0,1), encode(6,0x2c,rd,31,27))) {
                dut.inst.poke(inst)
                dut.admitted.expect(true); dut.legal.expect(true); dut.preservesVstart.expect(true)
            }
            for (inst <- Seq(encode(2,0x28,24,0,1), encode(6,0x2c,24,31,27),
                encode(2,0x28,16,6,1), encode(6,0x29,16,31,27), encode(0,0x1c,1,2,1))) {
                dut.inst.poke(inst); dut.admitted.expect(false)
            }
        }
    }

    "write scalar PP results to their dispatch addresses and publish only the retiring prefix" in {
        simulate(new ScalarStreamPp(BackendParams())) { dut =>
            VectorTestUtils.clear(dut.io.result)
            VectorTestUtils.clear(dut.io.dispatch)
            VectorTestUtils.clear(dut.io.query)
            VectorTestUtils.clear(dut.io.retire)
            dut.io.start.poke(false)
            dut.io.readRowRetired.poke(false)
            dut.io.flush.poke(false)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            def reserve(tag: Int, odd: Boolean, address: Int): Unit = {
                dut.io.dispatch.valid.poke(true)
                dut.io.dispatch.bits.rob.poke(tag)
                dut.io.dispatch.bits.inst.poke(scalarWriter(odd))
                dut.clock.step()
                dut.io.dispatch.valid.poke(false)
                dut.io.query(0).poke(tag)
                dut.io.destination(0).valid.expect(true)
                dut.io.destination(0).bits.expect(address)
            }
            def result(tag: Int, value: Int, odd: Boolean): Unit = {
                dut.io.result.valid.poke(true)
                dut.io.result.bits.rob.poke(tag)
                dut.io.result.bits.data.poke(value)
                dut.io.result.bits.odd.poke(odd)
            }
            def retire(lane: Int, tag: Int): Unit = {
                dut.io.retire(lane).valid.poke(true); dut.io.retire(lane).bits.poke(tag)
            }
            def write(tag: Int, value: Int, odd: Boolean, address: Int): Unit = {
                result(tag,value,odd)
                dut.io.executeWrite.valid.expect(true)
                dut.io.executeWrite.bits.address.expect(address)
                dut.io.executeWrite.bits.data.expect(value)
                dut.clock.step()
                dut.io.result.valid.poke(false)
            }
            def expectPublished(lane: Int, address: Int): Unit = {
                dut.io.retireWrite(lane).valid.expect(true)
                dut.io.retireWrite(lane).bits.expect(address)
            }
            reserve(1,false,32); reserve(2,true,34); reserve(3,true,35)
            write(2,222,true,34); write(1,111,false,32)
            result(3, 333, true)
            retire(0, 1); dut.io.flush.poke(true)
            dut.io.executeWrite.valid.expect(false)
            expectPublished(0,32); dut.clock.step()
            dut.io.flush.poke(false); dut.io.result.valid.poke(false)
            retire(1, 2); retire(2, 3)
            dut.io.retireWrite.foreach(_.valid.expect(false))
            dut.clock.step(); VectorTestUtils.clear(dut.io.retire)
            reserve(2,true,34); reserve(3,false,33); reserve(4,true,35)
            write(3,555,false,33); write(2,444,true,34)
            result(4, 666, true)
            retire(0, 2); retire(1, 3); retire(2, 4)
            dut.io.executeWrite.valid.expect(true)
            dut.io.executeWrite.bits.address.expect(35)
            expectPublished(0,34); expectPublished(1,33); expectPublished(2,35)
            dut.clock.step(); VectorTestUtils.clear(dut.io.retire)
            dut.io.result.valid.poke(false)
            dut.io.start.poke(true); dut.clock.step(); dut.io.start.poke(false)
            reserve(4,false,32); write(4,777,false,32); retire(0,4); expectPublished(0,32)
        }
    }

    "prefetch the next FFT block on fourth-stage retirement and preserve stage five" in {
        simulate(new VectorStream(queries = 1)) { dut =>
            VectorTestUtils.clear(dut.io.config.bits)
            dut.io.config.valid.poke(false)
            VectorTestUtils.clear(dut.io.ppDispatch)
            VectorTestUtils.clear(dut.io.ppProduce)
            VectorTestUtils.clear(dut.io.scalarPp)
            VectorTestUtils.clear(dut.io.retire)
            VectorTestUtils.clear(dut.io.dispatch)
            VectorTestUtils.clear(dut.io.query)
            VectorTestUtils.clear(dut.io.read)
            VectorTestUtils.clear(dut.io.response)
            dut.io.request.ready.poke(false)
            dut.io.cachePending.poke(false)
            dut.io.flush.poke(false)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            val base = BigInt("b0000100", 16)
            for (s <- 0 until 2) {
                def config(field: Int, value: BigInt, op: Int = 0): Unit = {
                    dut.io.config.valid.poke(true)
                    dut.io.config.bits.stream.poke(s != 0)
                    dut.io.config.bits.field.poke(field)
                    dut.io.config.bits.dimension.poke(1)
                    dut.io.config.bits.layoutOp.poke(op)
                    dut.io.config.bits.nativeInput.poke(op == 0x1c)
                    dut.io.config.bits.value.poke(value)
                    dut.io.config.ready.expect(true)
                    dut.clock.step()
                }
                config(2,1); config(3,2); config(4,0); config(5,2)
                config(12,2); config(13,256); config(11,base + s*128,0x1c)
            }
            dut.io.config.valid.poke(false)
            def fillBlock(block: Int): Unit = {
                val seen = scala.collection.mutable.Set.empty[Int]
                for (_ <- 0 until 4) {
                    for (_ <- 0 until 4 if !dut.io.request.valid.peek().litToBoolean) dut.clock.step()
                    dut.io.request.valid.expect(true)
                    dut.io.requestNative.expect(true)
                    val offset = (dut.io.request.bits.paddr.peek().litValue - base).toInt
                    assert(seen.add(offset))
                    dut.io.request.ready.poke(true); dut.clock.step()
                    dut.io.request.ready.poke(false)
                    dut.io.response.bits.uncache.poke(true)
                    dut.io.response.bits.wide.poke(true)
                    dut.io.response.bits.line.poke((0 until 16).map(i =>
                        BigInt(offset/4+i+1) << (32*i)).sum)
                    dut.io.response.valid.poke(true); dut.clock.step()
                    dut.io.response.valid.poke(false)
                }
                assert(seen.toSet == (0 until 4).map(i => block*256+i*64).toSet)
            }
            fillBlock(0)
            dut.io.dispatch.bits.sources(1).poke(true)
            dut.io.dispatch.bits.scalarSecond.poke(true)
            dut.io.dispatch.bits.rob.poke(1)
            dut.io.query(0).sources(1).poke(true)
            dut.io.query(0).scalarSecond.poke(true)
            dut.io.read.sources(1).poke(true)
            dut.io.read.scalarSecond.poke(true)
            dut.io.query(0).rob.poke(1)
            def capture(index: Int, evenWrite: Boolean = false): Unit = {
                dut.io.dispatchIndex.foreach(_.expect(index))
                dut.io.query(0).index.foreach(_.poke(index))
                dut.io.ppDispatch.valid.poke(evenWrite)
                dut.io.ppDispatch.bits.inst.poke(scalarWriter(false))
                dut.io.ppDispatch.bits.rob.poke(1)
                dut.io.dispatch.valid.poke(true); dut.clock.step()
                dut.io.dispatch.valid.poke(false)
                dut.io.ppDispatch.valid.poke(false)
                dut.io.ready(0).expect(true)
            }
            def write(tag: Int, odd: Boolean, data: Int): Unit = {
                if (odd) {
                    dut.io.ppDispatch.valid.poke(true)
                    dut.io.ppDispatch.bits.inst.poke(scalarWriter(true))
                    dut.io.ppDispatch.bits.rob.poke(tag)
                    dut.clock.step()
                    dut.io.ppDispatch.valid.poke(false)
                }
                dut.io.scalarPp.valid.poke(true)
                dut.io.scalarPp.bits.rob.poke(tag)
                dut.io.scalarPp.bits.odd.poke(odd)
                dut.io.scalarPp.bits.data.poke(data)
            }
            def retire(tag: Int): Unit = {
                dut.io.retire(0).valid.poke(true); dut.io.retire(0).bits.poke(tag)
                dut.clock.step()
                dut.io.retire(0).valid.poke(false)
                dut.io.scalarPp.valid.poke(false)
            }
            for (stage <- 0 until 4; word <- 0 until 32) {
                val index = 32*stage+word
                capture(index,evenWrite = true); write(1,false,1000 + index); retire(1)
                capture(index)
                if (stage == 3 && word == 31) {
                    write(2,true,0xdead); dut.clock.step()
                    dut.io.scalarPp.valid.poke(false)
                    dut.io.flush.poke(true); dut.clock.step(); dut.io.flush.poke(false)
                    dut.clock.step(4)
                    dut.io.request.valid.expect(false)
                    capture(index)
                }
                dut.io.request.valid.expect(false)
                retire(1)
                write(2,true,2000 + index)
                if (stage == 3 && word == 31) {
                    dut.clock.step()
                    dut.io.scalarPp.valid.poke(false)
                    // The last Odd update is FIFO1.H0[31]. Stage five can
                    // already read H0, but this word still has zero credits.
                    dut.io.query(0).rob.poke(0)
                    dut.io.query(0).index.foreach(_.poke(128 + 31))
                    dut.io.read.index.foreach(_.poke(128 + 31))
                    dut.io.data(1)(0).expect(2000 + index)
                    dut.io.ready(0).expect(false)
                    retire(2)
                    dut.io.ready(0).expect(true)
                    dut.io.query(0).rob.poke(1)
                } else retire(2)
            }
            // Demand all four next-block beats BEFORE the first stage-five read.
            fillBlock(1)
            for (word <- 0 until 32) {
                val logical = 128 + word
                dut.io.read.index.foreach(_.poke(logical))
                val component = word & 15
                val isOdd = (word & 16) != 0
                for (s <- 0 until 2) {
                    dut.io.data(s)(0).expect((if (isOdd) 2000 else 1000) + 96 + s*16 + component)
                }
                capture(logical); retire(1); capture(logical); retire(1)
            }
            dut.io.read.index.foreach(_.poke(160))
            dut.io.data(0)(0).expect(65)
            dut.io.data(1)(0).expect(97)
            capture(160)
        }
    }
}
