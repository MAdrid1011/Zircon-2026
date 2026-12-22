import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import ZirconConfig.{BackendParams, EXEOp}

class VectorFftDecodeHarness extends Module {
    val inst = IO(Input(UInt(32.W)))
    val recognized = IO(Output(Bool()))
    val control = IO(Output(new VectorDecodeControl))
    val groups = IO(Output(new VectorRegisterGroupInfo))
    val decoder = Module(new VectorDecoder(enableSte = true))
    val grouping = Module(new VectorRegisterGroups(enableSte = true))
    decoder.io.instruction := inst
    grouping.io.instruction := inst
    grouping.io.control := decoder.io.control
    grouping.io.vtype := 16.U // e32, m1
    grouping.io.vl := 8.U
    grouping.io.vstart := 0.U
    recognized := VectorDecoder.recognized(inst, enableSte = true)
    control := decoder.io.control
    groups := grouping.io.groups
}

trait VectorFftPpChecks { self: AnyFreeSpec with ChiselSim =>
    private def op(form: Int, operation: Int, rd: Int, a: Int = 0, b: Int = 1): BigInt =
        (BigInt(operation) << 25) | (b << 20) | (a << 15) | (form << 12) | (rd << 7) | 0x0b

    "decode packed FFT sums, differences, and both VRF operands of VVS.OR" in {
        simulate(new VectorFftDecodeHarness) { dut =>
            for (rd <- 16 until 24) {
                dut.inst.poke(op(2, 0x68, rd))
                dut.recognized.expect(true); dut.groups.legal.expect(true)
                dut.control.writesResult.expect(true); dut.control.writesVector.expect(false)
                dut.control.streamWideFirst.expect(true)
                dut.inst.poke(op(6, 0x6c, rd, 29, 4))
                dut.recognized.expect(true); dut.groups.legal.expect(true)
                dut.control.operation.expect(EXEOp.OR)
                dut.control.streamArithmetic.expect(false)
                dut.groups.sourceBase(0).expect(4); dut.groups.sourceCount(0).expect(1)
                dut.groups.sourceBase(1).expect(29); dut.groups.sourceCount(1).expect(1)
                dut.groups.destinationCount.expect(0)
                dut.control.scalarInfo.src.foreach(_.valid.expect(false))
            }
            for (fn <- Seq(0x68, 0x69)) {
                dut.inst.poke(op(1, fn, 31))
                dut.recognized.expect(true); dut.groups.legal.expect(true)
                dut.control.streamWideFirst.expect(true); dut.control.writesVector.expect(true)
                dut.control.reverse.expect(fn == 0x69)
                dut.groups.destinationBase.expect(31); dut.groups.destinationCount.expect(1)
            }
            for (code <- Seq(op(2,0x68,24), op(6,0x6c,24), op(2,0x68,16,1,0))) {
                dut.inst.poke(code); dut.recognized.expect(false)
            }
        }
    }

    "scatter four packed butterflies per write, roll back reads, and prefetch at stage four retirement" in {
        simulate(new VectorStreamPp(BackendParams(),1)) { dut =>
            val io = dut.io
            VectorTestUtils.clear(io.dispatch); VectorTestUtils.clear(io.produce)
            VectorTestUtils.clear(io.retire); VectorTestUtils.clear(io.query)
            VectorTestUtils.clear(io.fillWord)
            io.sourceIndex.poke(0)
            val credits = Array.tabulate(128)(i => if (i % 64 < 32) 2 else 0)
            def reusable: BigInt = credits.indices.foldLeft(BigInt(0)) { (mask,i) =>
                if (credits(i) == 0) mask.setBit(i) else mask
            }
            io.reusable.poke(reusable)
            io.restart.poke(false); io.flush.poke(false)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            io.fillWord.foreach(_.poke(32))
            io.allowFill.foreach(_.expect(false))
            var nextTag = 0
            def reserve(code: BigInt): Int = {
                val tag = nextTag
                nextTag = (nextTag + 1) % 24
                io.dispatch.valid.poke(true); io.dispatch.bits.inst.poke(code)
                io.dispatch.bits.rob.poke(tag); dut.clock.step(); io.dispatch.valid.poke(false)
                io.query(0).poke(tag); io.ready(0).expect(true)
                tag
            }
            def run(code: BigInt, stage: Int, group: Int, odd: Boolean, writes: Boolean): Unit = {
                io.sourceIndex.poke(32*stage + 8*group)
                val tag = reserve(code)
                io.produce.valid.poke(true); io.produce.bits.rob.poke(tag)
                io.executeWrite.valid.expect(writes)
                val span = 1 << stage
                val addresses = (0 until (if (writes) 8 else 0)).map { lane =>
                    val j = 4*group + lane/2
                    val index = 2*((j/span)*2*span + j%span + (if (odd) span else 0)) + lane%2
                    val address = (index/32)*64 + ((stage+1)%2)*32 + index%32
                    assert(credits(address) == 0)
                    io.executeWrite.bits.address(lane).expect(address)
                    address
                }
                dut.clock.step(); io.produce.valid.poke(false)
                if (stage == 3 && group == 3 && !writes) io.allowFill.foreach(_.expect(false))
                io.retire(0).valid.poke(true); io.retire(0).bits.poke(tag)
                io.retireWrite(0).valid.expect(writes)
                for ((address,lane) <- addresses.zipWithIndex)
                    io.retireWrite(0).bits.address(lane).expect(address)
                dut.clock.step(); io.retire(0).valid.poke(false)
                if (!odd) {
                    for (s <- 0 until 2; lane <- 0 until 8) {
                        val address = s*64 + (stage%2)*32 + group*8 + lane
                        assert(credits(address) > 0)
                        credits(address) -= 1
                    }
                }
                addresses.foreach(address => credits(address) = 2)
                io.reusable.poke(reusable)
                if (stage == 3 && group == 3 && !writes) io.allowFill.foreach(_.expect(true))
            }
            // An executed first sum may be squashed before retirement.
            val squashed = reserve(op(2,0x68,16))
            io.reusable.poke(reusable.setBit(1))        // one source word unavailable
            io.ready(0).expect(false)
            io.reusable.poke(reusable.clearBit(33))     // one destination still in use
            io.ready(0).expect(false)
            io.reusable.poke(reusable)
            io.produce.valid.poke(true); io.produce.bits.rob.poke(squashed)
            dut.clock.step(); io.produce.valid.poke(false)
            io.flush.poke(true); dut.clock.step(); io.flush.poke(false)
            io.retire(0).valid.poke(true); io.retire(0).bits.poke(squashed)
            io.retireWrite(0).valid.expect(false)
            dut.clock.step(); io.retire(0).valid.poke(false)
            for (stage <- 0 until 5; group <- 0 until 4) {
                run(if (stage == 4) op(1,0x68,11) else op(2,0x68,16), stage, group, false, stage < 4)
                run(op(1,0x69,8), stage, group, false, false)
                if (stage < 4) run(op(6,0x6c,16,8,8), stage, group, true, true)
            }
        }
    }
}
