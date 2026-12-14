import chisel3._
import chisel3.util._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import ZirconConfig._
import scala.util.Random

class VectorComputeHarness(checkStream: Boolean = false) extends Module {
    val io = IO(new Bundle {
        val in = Flipped(Decoupled(new VectorInstruction))
        val initialize = new VectorRegisterWrite(VectorParams())
        val address = Input(UInt(6.W))
        val data = Output(Vec(8, UInt(32.W)))
        val scalarAddress = Output(UInt(7.W))
        val scalarData = Input(UInt(32.W))
        val registerReady = Input(UInt(64.W))
        val roundingMode = Input(UInt(3.W))
        val writeback = Output(Valid(new VectorTaskWriteback))
        val completion = Decoupled(new VectorCompletion)
        val configuration = Output(Valid(new VectorCSRState))
        val flush = Input(Bool())
        val streamData = if (checkStream) Some(Input(Vec(2, Vec(8, UInt(32.W))))) else None
    })
    val compute = Module(new VectorCompute(shareSerialMultiply = true))
    compute.io.streamData := io.streamData.getOrElse(0.U.asTypeOf(compute.io.streamData))
    compute.io.streamConfig.ready := true.B
    compute.io.serialActive.get := false.B
    compute.io.serialMultiply.get.in.valid := false.B
    compute.io.serialMultiply.get.in.bits := 0.U.asTypeOf(compute.io.serialMultiply.get.in.bits)
    compute.io.serialMultiply.get.out.ready := true.B
    compute.io.serialMultiply.get.flush := io.flush
    val file = Module(new VectorRegisterFile)
    compute.io.in <> io.in
    if (checkStream) {
        val decoder = Module(new VectorDecoder(enableSte = true))
        val grouping = Module(new VectorRegisterGroups(enableSte = true))
        decoder.io.instruction := io.in.bits.scalar.inst
        grouping.io.instruction := io.in.bits.scalar.inst
        grouping.io.control := decoder.io.control
        grouping.io.vtype := io.in.bits.vector.state.vtype
        grouping.io.vl := io.in.bits.vector.state.vl
        grouping.io.vstart := io.in.bits.vector.state.vstart
        compute.io.in.bits.vector.control := decoder.io.control
        compute.io.in.bits.vector.groups := grouping.io.groups
    }
    compute.io.read <> file.io.read
    compute.io.scalarData := io.scalarData
    compute.io.scalarAvailable := true.B
    compute.io.registerReady := io.registerReady
    io.scalarAddress := compute.io.scalarAddress
    compute.io.roundingMode := io.roundingMode
    compute.io.readAvailable := true.B
    io.completion <> compute.io.completion
    io.configuration := compute.io.configuration
    compute.io.flush := io.flush
    io.writeback := compute.io.writeback
    file.io.write(0).valid := compute.io.writeback.valid
    file.io.write(0).address := compute.io.writeback.bits.address
    file.io.write(0).data := compute.io.writeback.bits.data
    file.io.write(0).bytes := compute.io.writeback.bits.bytes
    file.io.write(1).valid := io.initialize.valid
    file.io.write(1).address := io.initialize.address
    file.io.write(1).data := io.initialize.data
    file.io.write(1).bytes := io.initialize.bytes
    val observation = Module(new VectorRegisterFile)
    observation.io.write := file.io.write
    for (read <- observation.io.read) {
        read.address := io.address
        read.oneHot := UIntToOH(io.address, 64)
    }
    io.data := observation.io.read(0).data
}

class FormalSteDecodeHarness extends Module {
    val instruction = IO(Input(UInt(32.W)))
    val admitted = IO(Output(Bool()))
    val legal = IO(Output(Bool()))
    val gpr = IO(Output(Bool()))
    val decoder = Module(new VectorDecoder(enableSte = true))
    decoder.io.instruction := instruction
    admitted := VectorDecoder.recognized(instruction, enableSte = true)
    legal := decoder.io.control.legal
    gpr := decoder.io.control.scalarInfo.dest.valid
}

class VectorComputeSpec extends AnyFreeSpec with ChiselSim {
    "formal STE forms enter vector decode and archived encodings stay reserved" in {
        simulate(new FormalSteDecodeHarness) { dut =>
            def check(form: Int, op: Int, rd: Int, rs1: Int, rs2: Int, legal: Boolean): Unit = {
                val inst = (BigInt(op) << 25) | (rs2 << 20) | (rs1 << 15) |
                    (form << 12) | (rd << 7) | 0x0b
                dut.instruction.poke(inst)
                withClue(s"instruction=0x${inst.toString(16)} form=$form op=$op rd=$rd rs1=$rs1 rs2=$rs2: ") {
                    dut.admitted.expect(legal)
                    dut.legal.expect(legal)
                    val scalarResult = form == 4 && op == 0x68 ||
                        form == 1 && Set(0x28, 0x29, 0x2a).contains(op)
                    if (legal) dut.gpr.expect(scalarResult && rd != 0)
                }
            }
            for (id <- 0 until 32) {
                for ((form, op, dst) <- Seq((1,0x68,29), (2,0x68,2), (2,0x28,2), (4,0x69,31),
                    (4,0x68,29), (1,0x28,29), (1,0x29,29), (1,0x2a,29), (1,0x6a,29))) {
                    val legalSource = id < 2
                    check(form,op,dst,id,1,legalSource)
                    check(form,op,dst,0,id,legalSource)
                }
                check(2,0x6a,id,0,1,false)
                check(2,0x28,id,0,1,id == 2 || (id >= 16 && id < 24))
                val ppDestination = id >= 16 && id < 24
                // Vector SSS.ADD uses FIFO0 then FIFO1 for PP Even. Either
                // source ordering is supported for an ordinary FIFO2 result.
                check(2,0x68,id,0,1,id == 2 || ppDestination)
                check(2,0x68,id,1,0,id == 2)
                check(6,0x6c,id,8,8,ppDestination) // VVS.OR, PP Odd
                check(6,0x2c,id,30,31,ppDestination) // RRS.OR, PP Odd
                check(1,0x68,id,0,1,true)
                check(1,0x6a,id,0,0,true) // A self-product may target any VRF register.
                check(4,0x68,id,0,1,true)
            }
            for (op <- Seq(0x01,0x02,0x03,0x0a,0x10,0x18,0x1a,0x1b)) {
                check(0,op,0,30,31,true)
                check(0,op,1,30,31,false)
            }
            for ((form,op) <- Seq((0,0x00),(7,0x00),(6,0x40),(6,0x41),
                (6,0x43),(6,0x45),(6,0x46),(6,0x47),(6,0x48),(5,0x5b),(5,0x5c),(4,0x6a))) {
                check(form,op,0,0,1,false)
            }
            check(5,0x60,0,0,0,false)
        }
    }
    "formal integer stream operands and GPR or VRF destination" in {
        simulate(new VectorComputeHarness(checkStream = true)) { dut =>
            val in = dut.io.in.bits
            VectorTestUtils.clear(in)
            VectorTestUtils.clear(dut.io.initialize)
            dut.io.in.valid.poke(false)
            dut.io.address.poke(0)
            dut.io.scalarData.poke(0)
            dut.io.registerReady.poke((BigInt(1) << 64) - 1)
            dut.io.roundingMode.poke(0)
            dut.io.flush.poke(false)
            dut.io.completion.ready.poke(true)
            dut.reset.poke(true)
            dut.clock.step(2)
            dut.reset.poke(false)

            val mask = (BigInt(1) << 32) - 1
            val first = Seq[BigInt](mask, 3, BigInt(1) << 31, 0, 9, 24, 56, 200)
            val second = Seq[BigInt](2, 9, 4, mask, 7, 3, 12, 0)
            for (lane <- 0 until 8) {
                dut.io.streamData.get(0)(lane).poke(first(lane))
                dut.io.streamData.get(1)(lane).poke(second(lane))
            }

            // The broadcast MAC must read the old physical destination.
            dut.io.initialize.valid.poke(true)
            dut.io.initialize.address.poke(4)
            for (lane <- 0 until 8) {
                dut.io.initialize.data(lane).poke(100 + lane)
                dut.io.initialize.bytes(lane).poke(15)
            }
            dut.clock.step()
            dut.io.initialize.valid.poke(false)

            var writes = 0
            val expectedScalar = Seq(first.zip(second).map { case (a,b) => a*b }.sum,
                first.head + second.head, first.head - second.head, first.head * second.head)
            var scalars = 0
            def tick(): Unit = {
                if (dut.io.completion.valid.peek().litToBoolean && dut.io.completion.bits.scalar.valid.peek().litToBoolean) {
                    dut.io.completion.bits.scalar.bits.destination.expect(10 + scalars)
                    dut.io.completion.bits.scalar.bits.data.expect(expectedScalar(scalars) & mask)
                    scalars += 1
                }
                if (dut.io.writeback.valid.peek().litToBoolean) {
                    val index = dut.io.writeback.bits.address.peek().litValue.toInt - 40
                    assert(index == writes)
                    for (lane <- 0 until 8) {
                        val a = first(lane)
                        val b = second(lane)
                        val expected = index match {
                            case 0 => a + b
                            case 1 => first.head * b + (100 + lane)
                            case 2 => a * b
                        }
                        dut.io.writeback.bits.data(lane).expect(expected & mask)
                    }
                    writes += 1
                }
                dut.clock.step()
            }
            val operations = Seq((1,0x68), (4,0x69), (1,0x6a), (4,0x68), (1,0x28), (1,0x29), (1,0x2a))
            for (((form, op), index) <- operations.zipWithIndex) {
                val instruction = (BigInt(op) << 25) | (1 << 20) |
                    (form << 12) | ((8 + index) << 7) | 0x0b
                in.vector.source(2)(0).poke(4)
                in.scalar.inst.poke(instruction)
                in.scalar.robIdx.poke(index)
                val scalarResult = index >= 3
                in.scalar.prd.poke(if (scalarResult) 10 + index - 3 else 0)
                in.vector.destination.count.poke(if (scalarResult) 0 else 1)
                in.vector.destination.physical(0).poke(40 + index)
                in.vector.state.vtype.poke(if (scalarResult) BigInt(1) << 31 else BigInt(0x10))
                in.vector.state.vl.poke(if (scalarResult) 0 else 8)
                in.vector.state.vstart.poke(if (scalarResult) 3 else 0)
                dut.io.in.valid.poke(true)
                dut.io.in.ready.expect(true)
                tick()
            }
            dut.io.in.valid.poke(false)
            for (_ <- 0 until 16) tick()
            assert(writes == 3 && scalars == expectedScalar.size)
        }
    }

    "consecutive scalar capture" in {
        simulate(new VectorComputeHarness) { dut =>
            VectorTestUtils.clear(dut.io.in.bits); VectorTestUtils.clear(dut.io.initialize)
            dut.io.in.valid.poke(false); dut.io.address.poke(0); dut.io.scalarData.poke(0)
            dut.io.registerReady.poke((BigInt(1) << 64) - 1)
            dut.io.roundingMode.poke(0); dut.io.flush.poke(false); dut.io.completion.ready.poke(true)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            dut.io.initialize.valid.poke(true); dut.io.initialize.address.poke(4)
            for (lane <- 0 until 8) {
                dut.io.initialize.data(lane).poke(1); dut.io.initialize.bytes(lane).poke(15)
            }
            dut.clock.step(); dut.io.initialize.valid.poke(false)
            var writes = 0
            def step(): Unit = {
                if (dut.io.writeback.valid.peek().litToBoolean) {
                    val index = dut.io.writeback.bits.address.peek().litValue.toInt - 40
                    assert(index >= 0 && index < 8)
                    for (lane <- 0 until 8) dut.io.writeback.bits.data(lane).expect(101 + index)
                    writes += 1
                }
                dut.clock.step()
            }
            for (index <- 0 until 8) {
                val in = dut.io.in.bits
                VectorTestUtils.clear(in)
                in.scalar.inst.poke(BigInt("02404557",16))
                in.scalar.prs(0).poke(5 + index); in.scalar.robIdx.poke(index)
                in.vector.control.execution.poke(VectorExecution.ALU)
                in.vector.control.operation.poke(EXEOp.ADD)
                in.vector.control.scalar.poke(true); in.vector.control.writesVector.poke(true)
                in.vector.groups.sourceCount(0).poke(1); in.vector.source(0)(0).poke(4)
                in.vector.destination.count.poke(1); in.vector.destination.physical(0).poke(40 + index)
                in.vector.state.vtype.poke(0xd0); in.vector.state.vl.poke(8)
                dut.io.scalarData.poke(100 + index); dut.io.in.valid.poke(true)
                dut.io.scalarAddress.expect(5 + index)
                dut.io.in.ready.expect(true)
                step()
            }
            dut.io.in.valid.poke(false)
            for (_ <- 0 until 20) step()
            assert(writes == 8)
        }
    }

    "redundant immediate configurations retire without publishing a stale decode state" in {
        simulate(new VectorComputeHarness) { dut =>
            VectorTestUtils.clear(dut.io.in.bits); VectorTestUtils.clear(dut.io.initialize)
            dut.io.in.valid.poke(false); dut.io.address.poke(0); dut.io.scalarData.poke(0)
            dut.io.registerReady.poke((BigInt(1) << 64) - 1)
            dut.io.roundingMode.poke(0); dut.io.flush.poke(false); dut.io.completion.ready.poke(false)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            def configuration(tag: Int, avl: Int, oldVl: Int, oldType: Int, start: Int): Unit = {
                val in = dut.io.in.bits
                VectorTestUtils.clear(in)
                in.scalar.inst.poke(BigInt("cd007057",16) | (avl << 15) | (1 << 7))
                in.scalar.robIdx.poke(tag); in.scalar.prd.poke(5)
                in.vector.control.execution.poke(VectorExecution.Configuration)
                in.vector.state.vl.poke(oldVl); in.vector.state.vtype.poke(oldType)
                in.vector.state.vstart.poke(start)
                dut.io.in.valid.poke(true)
                var cycles = 0
                while (!dut.io.in.ready.peek().litToBoolean && cycles < 40) { dut.clock.step(); cycles += 1 }
                assert(cycles < 40); dut.clock.step(); dut.io.in.valid.poke(false)
            }
            for ((tag,avl,oldVl,oldType,start,updates) <- Seq(
                (1,8,8,0xd0,0,false), (2,4,8,0xd0,0,true),
                (3,8,8,0xd1,0,true), (4,8,8,0xd0,1,true),
                (5,8,8,0xd0,0,false))) {
                configuration(tag,avl,oldVl,oldType,start)
                var cycles = 0
                while (!dut.io.completion.valid.peek().litToBoolean && cycles < 40) { dut.clock.step(); cycles += 1 }
                assert(cycles < 40)
                for (_ <- 0 until 4) {
                    dut.io.completion.bits.robIdx.expect(tag)
                    dut.io.completion.bits.scalar.valid.expect(true)
                    dut.io.completion.bits.scalar.bits.data.expect(avl)
                    dut.io.completion.bits.retirement.configuration.expect(true)
                    dut.io.configuration.valid.expect(false); dut.clock.step()
                }
                dut.io.completion.ready.poke(true)
                dut.io.configuration.valid.expect(updates)
                dut.clock.step(); dut.io.completion.valid.expect(false)
                dut.io.completion.ready.poke(false)
            }
            configuration(6,8,8,0xd0,0)
            dut.clock.step(3); dut.io.flush.poke(true); dut.clock.step()
            dut.io.flush.poke(false); dut.io.completion.ready.poke(true)
            for (_ <- 0 until 8) {
                dut.io.configuration.valid.expect(false); dut.io.completion.valid.expect(false); dut.clock.step()
            }
        }
    }

    "a stalled configuration completion retains its payload when arithmetic completes" in {
        simulate(new VectorComputeHarness) { dut =>
            VectorTestUtils.clear(dut.io.in.bits); VectorTestUtils.clear(dut.io.initialize)
            dut.io.in.valid.poke(false); dut.io.address.poke(0); dut.io.scalarData.poke(2)
            dut.io.registerReady.poke((BigInt(1) << 64) - 1)
            dut.io.roundingMode.poke(0); dut.io.flush.poke(false); dut.io.completion.ready.poke(false)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            dut.io.initialize.valid.poke(true); dut.io.initialize.address.poke(4)
            for (lane <- 0 until 8) { dut.io.initialize.data(lane).poke(1); dut.io.initialize.bytes(lane).poke(15) }
            dut.clock.step(); dut.io.initialize.valid.poke(false)
            val input = dut.io.in.bits
            input.scalar.inst.poke(1 << 25); input.scalar.robIdx.poke(1)
            input.vector.control.execution.poke(VectorExecution.ALU)
            input.vector.control.operation.poke(EXEOp.ADD.litValue)
            input.vector.control.scalar.poke(true); input.vector.control.writesVector.poke(true)
            input.vector.destination.count.poke(1); input.vector.destination.physical(0).poke(32)
            input.vector.source(0)(0).poke(4); input.vector.groups.sourceCount(0).poke(1)
            input.vector.state.vtype.poke(0xd0); input.vector.state.vl.poke(8)
            dut.io.in.valid.poke(true); dut.io.in.ready.expect(true); dut.clock.step()
            VectorTestUtils.clear(input)
            input.scalar.inst.poke(BigInt("01007057", 16) | (1 << 15))
            input.scalar.robIdx.poke(2); input.vector.control.execution.poke(VectorExecution.Configuration)
            dut.io.scalarData.poke(8); dut.io.in.ready.expect(true); dut.clock.step()
            dut.io.in.valid.poke(false)
            var observed = false
            for (_ <- 0 until 16) {
                if (dut.io.completion.valid.peek().litToBoolean) {
                    observed = true
                    dut.io.completion.bits.robIdx.expect(2)
                    dut.io.completion.bits.retirement.configuration.expect(true)
                    dut.io.completion.bits.retirement.vl.expect(8)
                    dut.io.completion.bits.retirement.vtype.expect(0x10)
                }
                dut.io.configuration.valid.expect(false); dut.clock.step()
            }
            assert(observed)
            dut.io.completion.ready.poke(true)
            dut.io.configuration.valid.expect(true); dut.clock.step()
            dut.io.completion.bits.robIdx.expect(1)
            dut.io.completion.bits.retirement.configuration.expect(false)
            dut.io.writeback.valid.expect(true)
            for (lane <- 0 until 8) dut.io.writeback.bits.data(lane).expect(3)
            dut.clock.step(); dut.io.completion.valid.expect(false)
        }
    }

    "group readiness delays only the unavailable group and flush releases its owner" in {
        simulate(new VectorComputeHarness) { dut =>
            VectorTestUtils.clear(dut.io.initialize); VectorTestUtils.clear(dut.io.in.bits)
            dut.io.in.valid.poke(false); dut.io.address.poke(0); dut.io.scalarData.poke(3)
            dut.io.roundingMode.poke(0); dut.io.flush.poke(false); dut.io.completion.ready.poke(true)
            val all = (BigInt(1) << 64) - 1
            dut.io.registerReady.poke(all & ~(BigInt(1) << 5))
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            for (address <- 4 until 6) {
                dut.io.initialize.valid.poke(true); dut.io.initialize.address.poke(address)
                for (lane <- 0 until 8) {
                    dut.io.initialize.data(lane).poke(10 + address)
                    dut.io.initialize.bytes(lane).poke(15)
                }
                dut.clock.step()
            }
            dut.io.initialize.valid.poke(false)
            val input = dut.io.in.bits
            input.scalar.inst.poke(1 << 25)
            input.vector.control.execution.poke(VectorExecution.ALU)
            input.vector.control.operation.poke(EXEOp.ADD.litValue)
            input.vector.control.scalar.poke(true); input.vector.control.writesVector.poke(true)
            input.vector.destination.count.poke(2)
            input.vector.groups.sourceCount(0).poke(2)
            input.vector.state.vtype.poke(0xd1); input.vector.state.vl.poke(16)
            for (group <- 0 until 8) {
                input.vector.source(0)(group).poke(4 + group)
                input.vector.destination.physical(group).poke(32 + group)
            }
            dut.io.in.valid.poke(true); dut.clock.step(); dut.io.in.valid.poke(false)
            var writes = 0
            for (_ <- 0 until 15) {
                if (dut.io.writeback.valid.peek().litToBoolean) {
                    writes += 1; dut.io.writeback.bits.address.expect(32)
                    for (lane <- 0 until 8) dut.io.writeback.bits.data(lane).expect(17)
                }
                dut.io.completion.valid.expect(false); dut.clock.step()
            }
            assert(writes == 1)
            dut.io.registerReady.poke(all)
            var completed = false
            for (_ <- 0 until 15 if !completed) {
                if (dut.io.writeback.valid.peek().litToBoolean) {
                    dut.io.writeback.bits.address.expect(33)
                    for (lane <- 0 until 8) dut.io.writeback.bits.data(lane).expect(18)
                }
                completed = dut.io.completion.valid.peek().litToBoolean
                dut.clock.step()
            }
            assert(completed)
            dut.io.registerReady.poke(all & ~(BigInt(1) << 5))
            dut.io.in.valid.poke(true); dut.clock.step(); dut.io.in.valid.poke(false)
            dut.clock.step(2); dut.io.flush.poke(true); dut.clock.step(); dut.io.flush.poke(false)
            dut.io.in.ready.expect(true)
            for (_ <- 0 until 10) { dut.io.writeback.valid.expect(false); dut.io.completion.valid.expect(false); dut.clock.step() }
        }
    }

    "independent LMUL4 VF FMAs collect without scalar preparation bubbles" in {
        simulate(new VectorComputeHarness) { dut =>
            dut.io.registerReady.poke((BigInt(1) << 64) - 1)
            VectorTestUtils.clear(dut.io.initialize); VectorTestUtils.clear(dut.io.in.bits)
            dut.io.in.valid.poke(false); dut.io.address.poke(0); dut.io.roundingMode.poke(0)
            dut.io.scalarData.poke(BigInt("3f800000", 16)); dut.io.flush.poke(false)
            dut.io.completion.ready.poke(true)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            for (address <- 4 until 20) {
                dut.io.initialize.valid.poke(true); dut.io.initialize.address.poke(address)
                for (lane <- 0 until 8) {
                    dut.io.initialize.data(lane).poke(if (address < 8) BigInt("40000000", 16) else BigInt(0))
                    dut.io.initialize.bytes(lane).poke(15)
                }
                dut.clock.step()
            }
            dut.io.initialize.valid.poke(false)
            val input = dut.io.in.bits
            input.scalar.inst.poke((BigInt(0x2c) << 26) | (1 << 25) | (5 << 12) | 0x57)
            input.vector.control.execution.poke(VectorExecution.Multiply)
            input.vector.control.operation.poke(MultiplyOp.FMADD.litValue)
            input.vector.control.scalar.poke(true); input.vector.control.floating.poke(true)
            input.vector.control.writesVector.poke(true); input.vector.control.readsDestination.poke(true)
            input.vector.destination.count.poke(4)
            input.vector.state.vtype.poke(0xd2); input.vector.state.vl.poke(32)
            input.vector.groups.sourceCount(0).poke(4); input.vector.groups.sourceCount(2).poke(4)
            for (group <- 0 until 8) {
                input.vector.source(0)(group).poke(4 + group)
                input.vector.source(2)(group).poke(12 + group)
                input.vector.destination.physical(group).poke(32 + group)
            }
            var accepted = Vector.empty[Int]
            var writes = Vector.empty[Int]
            var completions = 0
            for (cycle <- 0 until 100 if completions < 8) {
                dut.io.in.valid.poke(accepted.size < 8)
                input.scalar.robIdx.poke(accepted.size)
                input.scalar.prs(0).poke(65 + accepted.size)
                if (accepted.size < 8 && dut.io.in.ready.peek().litToBoolean) accepted :+= cycle
                if (dut.io.writeback.valid.peek().litToBoolean) {
                    writes :+= cycle
                    for (lane <- 0 until 8) dut.io.writeback.bits.data(lane).expect(BigInt("40000000", 16))
                }
                if (dut.io.completion.valid.peek().litToBoolean) completions += 1
                dut.clock.step()
            }
            assert(accepted.size == 8 && completions == 8 && writes.size == 32)
            assert(accepted.sliding(2).forall(pair => pair(1) - pair(0) == 4), s"VF acceptance: $accepted")
            assert(writes.sliding(2).forall(pair => pair(1) - pair(0) == 1), s"VF writeback: $writes")
        }
    }

    "eight-lane collection handles LMUL, narrow elements, mask/tail, overlap and WB stalls" in {
        simulate(new VectorComputeHarness) { dut =>
            dut.io.registerReady.poke((BigInt(1) << 64) - 1)
            VectorTestUtils.clear(dut.io.in.bits)
            VectorTestUtils.clear(dut.io.initialize)
            dut.io.in.valid.poke(false); dut.io.address.poke(0)
            dut.io.scalarData.poke(0); dut.io.roundingMode.poke(0)
            dut.io.completion.ready.poke(true); dut.io.flush.poke(false)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            val rng = new Random(20261013)
            val words = Array.fill(64, 8)(BigInt(32, rng))
            for (address <- 0 until 64) {
                dut.io.initialize.valid.poke(true); dut.io.initialize.address.poke(address)
                for (lane <- 0 until 8) {
                    dut.io.initialize.data(lane).poke(words(address)(lane))
                    dut.io.initialize.bytes(lane).poke(15)
                }
                dut.clock.step()
            }
            dut.io.initialize.valid.poke(false)
            var tasks = 0
            var cycles = 0
            def step(): Unit = {
                if (dut.io.writeback.valid.peek().litToBoolean) tasks += 1
                dut.clock.step(); cycles += 1
            }
            for (sew <- 0 to 2; count <- Seq(1, 2, 8); masked <- Seq(false, true);
                 policy <- Seq(0, 3)) {
                val bits = 8 << sew
                val perWord = 32 / bits
                val maximum = count * 8 * perWord
                val vl = maximum - 3
                val start = if (masked) 2 else 0
                val base = 32
                val oldBase = 16
                val expected = Array.tabulate(count, 8)((group, lane) => words(oldBase + group)(lane))
                val bitMask = (BigInt(1) << bits) - 1
                val mask = words(0).zipWithIndex.map { case (value, lane) => value << (lane * 32) }.reduce(_ | _)
                for (group <- 0 until count; lane <- 0 until 8; sub <- 0 until perWord) {
                    val index = (group * 8 + lane) * perWord + sub
                    val body = index >= start && index < vl
                    val enabled = !masked || mask.testBit(index)
                    val active = body && enabled
                    val agnostic = index >= start && (index >= vl && (policy & 1) != 0 ||
                        body && !enabled && (policy & 2) != 0)
                    if (active || agnostic) {
                        val a = (words(4 + group)(lane) >> (sub * bits)) & bitMask
                        val b = (words(8 + group)(lane) >> (sub * bits)) & bitMask
                        val value = if (agnostic) bitMask else (a + b) & bitMask
                        val positioned = bitMask << (sub * bits)
                        expected(group)(lane) = (expected(group)(lane) & ~positioned) | (value << (sub * bits))
                    }
                }
                val input = dut.io.in.bits
                VectorTestUtils.clear(input)
                input.scalar.robIdx.poke(9)
                input.scalar.inst.poke(if (masked) BigInt(0) else BigInt(1) << 25)
                input.vector.control.execution.poke(VectorExecution.ALU)
                input.vector.control.writesVector.poke(true)
                input.vector.control.operation.poke(EXEOp.ADD.litValue)
                input.vector.destination.count.poke(count)
                input.vector.state.vtype.poke((sew << 3) | ((if (count == 8) 3 else if (count == 2) 1 else 0)) | (policy << 6))
                input.vector.state.vl.poke(vl); input.vector.state.vstart.poke(start)
                input.vector.groups.mask.poke(masked); input.vector.mask.poke(0)
                for (source <- 0 until 3) input.vector.groups.sourceCount(source).poke(count)
                for (group <- 0 until 8) {
                    input.vector.source(0)(group).poke(4 + group)
                    input.vector.source(1)(group).poke(8 + group)
                    input.vector.source(2)(group).poke(oldBase + group)
                    input.vector.destination.physical(group).poke(base + group)
                }
                dut.io.in.valid.poke(true)
                while (!dut.io.in.ready.peek().litToBoolean) step()
                step(); dut.io.in.valid.poke(false)
                dut.io.completion.ready.poke(false)
                var waited = 0
                while (!dut.io.completion.valid.peek().litToBoolean && waited < 200) { step(); waited += 1 }
                assert(waited < 200)
                dut.io.completion.bits.robIdx.expect(9)
                step(); step() // Completion and last task must hold without duplicate writes.
                dut.io.completion.bits.robIdx.expect(9)
                dut.io.completion.ready.poke(true); step()
                for (group <- 0 until count) {
                    dut.io.address.poke(base + group)
                    for (lane <- 0 until 8) {
                        dut.io.data(lane).expect(expected(group)(lane))
                        words(base + group)(lane) = expected(group)(lane)
                    }
                }
            }
            // Destructive and accumulating forms share the same eight MUL
            // lanes, with modulo-SEW addition after the product register.
            for (sew <- 0 to 2; funct <- Seq(0x29, 0x2b, 0x2d, 0x2f); scalar <- Seq(false, true)) {
                val input = dut.io.in.bits
                VectorTestUtils.clear(input)
                val bits = 8 << sew; val m = (BigInt(1) << bits) - 1
                val scalarValue = BigInt(32, rng)
                input.scalar.inst.poke((BigInt(funct) << 26) | (BigInt(1) << 25) |
                    ((if (scalar) 6 else 2) << 12) | 0x57)
                input.scalar.robIdx.poke(11)
                input.vector.control.execution.poke(VectorExecution.Multiply)
                input.vector.control.operation.poke(16 | ((funct >> 1) & 1))
                input.vector.control.scalar.poke(scalar)
                input.vector.control.readsDestination.poke(true)
                input.vector.control.writesVector.poke(true)
                input.vector.destination.count.poke(2)
                input.vector.state.vtype.poke((sew << 3) | 1)
                input.vector.state.vl.poke(512 / bits)
                dut.io.scalarData.poke(scalarValue)
                for (source <- 0 until 3) input.vector.groups.sourceCount(source).poke(2)
                for (group <- 0 until 8) {
                    input.vector.source(0)(group).poke(4 + group)
                    input.vector.source(1)(group).poke(8 + group)
                    input.vector.source(2)(group).poke(16 + group)
                    input.vector.destination.physical(group).poke(32 + group)
                }
                input.vector.control.floating.poke(false)
                dut.io.in.valid.poke(true)
                while (!dut.io.in.ready.peek().litToBoolean) step()
                step(); dut.io.in.valid.poke(false)
                var waited = 0
                while (!dut.io.completion.valid.peek().litToBoolean && waited < 200) { step(); waited += 1 }
                assert(waited < 200)
                dut.io.completion.bits.robIdx.expect(11)
                dut.io.completion.ready.poke(false); step(); step()
                dut.io.completion.ready.poke(true); step()
                for (group <- 0 until 2; lane <- 0 until 8) {
                    var expected = BigInt(0)
                    for (sub <- 0 until 32 / bits) {
                        val a = (words(4 + group)(lane) >> (sub * bits)) & m
                        val b = if (scalar) scalarValue & m else (words(8 + group)(lane) >> (sub * bits)) & m
                        val c = (words(16 + group)(lane) >> (sub * bits)) & m
                        val product = b * (if ((funct & 4) == 0) c else a)
                        val addend = if ((funct & 4) == 0) a else c
                        expected |= ((if ((funct & 2) == 0) addend + product else addend - product) & m) << (sub * bits)
                    }
                    dut.io.address.poke(32 + group)
                    dut.io.data(lane).expect(expected, s"MAC SEW=$bits funct=$funct scalar=$scalar")
                }
            }
            info(s"Verified $tasks vector subelement tasks across $cycles cycles")
        }
    }

    "configuration captures both scalar operands, and flush cancels collected arithmetic" in {
        simulate(new VectorComputeHarness) { dut =>
            dut.io.registerReady.poke((BigInt(1) << 64) - 1)
            VectorTestUtils.clear(dut.io.initialize); VectorTestUtils.clear(dut.io.in.bits)
            dut.io.in.valid.poke(false); dut.io.address.poke(0); dut.io.roundingMode.poke(0)
            dut.io.scalarData.poke(0); dut.io.flush.poke(false); dut.io.completion.ready.poke(true)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            val input = dut.io.in.bits
            input.scalar.inst.poke((BigInt(0x40) << 25) | (2 << 20) | (1 << 15) | (7 << 12) | (3 << 7) | 0x57)
            input.scalar.prs(0).poke(5); input.scalar.prs(1).poke(6); input.scalar.prd.poke(7)
            input.scalar.robIdx.poke(4); input.vector.control.execution.poke(VectorExecution.Configuration)
            dut.io.scalarData.poke(17)
            dut.io.in.valid.poke(true)
            while (!dut.io.in.ready.peek().litToBoolean) dut.clock.step()
            dut.clock.step(); dut.io.in.valid.poke(false)
            var finished = false
            for (_ <- 0 until 20 if !finished) {
                dut.io.scalarData.poke(if (dut.io.scalarAddress.peek().litValue == 5) 17 else 0x11)
                if (dut.io.completion.valid.peek().litToBoolean) {
                    dut.io.completion.bits.scalar.valid.expect(true)
                    dut.io.completion.bits.scalar.bits.data.expect(16)
                    dut.io.configuration.valid.expect(true)
                    dut.io.configuration.bits.vl.expect(16)
                    dut.io.configuration.bits.vtype.expect(0x11)
                    finished = true
                }
                dut.clock.step()
            }
            assert(finished)
            VectorTestUtils.clear(input)
            input.vector.control.execution.poke(VectorExecution.ALU)
            input.vector.control.writesVector.poke(true)
            input.vector.destination.count.poke(1)
            input.vector.destination.physical(0).poke(40)
            input.vector.state.vtype.poke(0xd0); input.vector.state.vl.poke(8)
            dut.io.in.valid.poke(true); dut.clock.step(); dut.io.in.valid.poke(false)
            dut.clock.step(2); dut.io.flush.poke(true); dut.clock.step(); dut.io.flush.poke(false)
            for (_ <- 0 until 10) {
                dut.io.completion.valid.expect(false); dut.io.writeback.valid.expect(false)
                dut.clock.step()
            }
        }
    }
}
