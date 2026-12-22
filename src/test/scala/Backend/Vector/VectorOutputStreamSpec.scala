import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec

class VectorOutputStreamSpec extends AnyFreeSpec with ChiselSim {
    "publish committed scalar and vector reservations in order and mask the final word range" in {
        simulate(new VectorOutputStream()) { dut =>
            dut.io.config.valid.poke(false.B)
            dut.io.config.bits.field.poke(0.U)
            dut.io.config.bits.value.poke(0.U)
            dut.io.reserve.valid.poke(false.B)
            dut.io.reserve.bits.rob.poke(0.U)
            dut.io.reserve.bits.scalar.poke(false.B)
            dut.io.produce.valid.poke(false.B)
            dut.io.produce.bits.rob.poke(0.U)
            for (lane <- 0 until 8) dut.io.produce.bits.data(lane).poke(0.U)
            dut.io.flush.poke(false.B)
            dut.io.request.ready.poke(false.B)
            dut.io.response.valid.poke(false.B)
            dut.io.response.bits.exception.poke(0.U)
            for (port <- dut.io.retire) {
                port.valid.poke(false.B)
                port.bits.poke(0.U)
            }
            dut.reset.poke(true.B)
            dut.clock.step()
            dut.reset.poke(false.B)

            def configure(field: Int, value: BigInt): Unit = {
                dut.io.config.ready.expect(true.B)
                dut.io.config.valid.poke(true.B)
                dut.io.config.bits.field.poke(field.U)
                dut.io.config.bits.value.poke(value.U)
                dut.clock.step()
                dut.io.config.valid.poke(false.B)
            }
            def reserve(tag: Int, scalar: Boolean = false): Unit = {
                dut.io.reserve.valid.poke(true.B)
                dut.io.reserve.bits.rob.poke(tag.U)
                dut.io.reserve.bits.scalar.poke(scalar.B)
                dut.io.credit.expect(true.B)
                dut.clock.step()
                dut.io.reserve.valid.poke(false.B)
            }
            def produce(tag: Int, start: Int): Unit = {
                dut.io.produce.valid.poke(true.B)
                dut.io.produce.bits.rob.poke(tag.U)
                for (i <- 0 until 8) dut.io.produce.bits.data(i).poke((start+i).U)
                dut.clock.step()
                dut.io.produce.valid.poke(false.B)
            }
            def retire(tags: Int*): Unit = {
                for ((tag, i) <- tags.zipWithIndex) {
                    dut.io.retire(i).valid.poke(true.B)
                    dut.io.retire(i).bits.poke(tag.U)
                }
                dut.clock.step()
                for (port <- dut.io.retire) port.valid.poke(false.B)
            }
            def drain(address: BigInt, first: Int, count: Int): Unit = {
                val offset = (address % 64).toInt / 4
                val mask = ((BigInt(1) << (count*4))-1) << (offset*4)
                val line = (0 until count).foldLeft(BigInt(0)) { (value, i) =>
                    value | (BigInt(first + i) << ((offset + i)*32))
                }
                var wait = 0
                while (!dut.io.request.valid.peek().litToBoolean && wait < 8) {
                    dut.clock.step()
                    wait += 1
                }
                for (_ <- 0 until 2) {
                    dut.io.request.valid.expect(true.B)
                    dut.io.request.bits.paddr.expect((address - offset*4).U)
                    dut.io.request.bits.lineMask.expect(mask.U)
                    dut.io.request.bits.line.expect(line.U)
                    dut.clock.step()
                }
                dut.io.request.ready.poke(true.B)
                dut.clock.step()
                dut.io.request.ready.poke(false.B)
                dut.io.idle.expect(false.B)
                dut.io.config.ready.expect(false.B)
                dut.io.response.ready.expect(true.B)
                dut.io.response.valid.poke(true.B)
                dut.clock.step()
                dut.io.response.valid.poke(false.B)
            }

            val address = BigInt("b0000020", 16)
            configure(1, 35)
            configure(11, address)
            reserve(1, scalar = true)
            reserve(2)
            reserve(3)
            produce(3, 999)
            produce(2, 2)
            produce(1, 1)
            dut.io.flush.poke(true.B)
            retire(1, 2)
            dut.io.flush.poke(false.B)
            reserve(3)
            reserve(4)
            produce(4, 18)
            produce(3, 10)
            retire(3, 4)
            dut.clock.step(3)
            dut.io.request.valid.expect(false.B) // 25 committed words
            reserve(5)
            reserve(6, scalar = true)
            reserve(7, scalar = true)
            produce(5, 26)
            produce(7, 35)
            produce(6, 34)
            retire(5, 6, 7)
            drain(address, 1, 8)
            drain(address+32, 9, 16)
            drain(address+96, 25, 8)
            drain(address+128, 33, 3)
            dut.io.idle.expect(true.B)

            configure(0, address)
            configure(1, 0)
            configure(8, 0)
            dut.clock.step(5)
            dut.io.request.valid.expect(false.B)
            dut.io.idle.expect(true.B)

            // Fill both halves. Reuse the first eight words and check the
            // final response before a new descriptor can start.
            val aligned = address + 32
            configure(1, 65)
            configure(11, aligned)
            for (tag <- 0 until 8) {
                reserve(tag)
                produce(tag, tag*8+1)
                retire(tag)
            }
            dut.io.reserve.bits.scalar.poke(true.B)
            dut.io.credit.expect(false.B)
            drain(aligned, 1, 16)
            reserve(0, scalar = true)
            produce(0, 65)
            retire(0)
            drain(aligned+64, 17, 16)
            drain(aligned+128, 33, 16)
            drain(aligned+192, 49, 16)
            drain(aligned+256, 65, 1)
            dut.io.idle.expect(true.B)
        }
    }
}
