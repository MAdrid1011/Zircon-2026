import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec

class VectorLayoutStreamSpec extends AnyFreeSpec with ChiselSim {
    for ((dstOffset, groupSize) <- Seq((0, 4), (0, 2), (4, 4), (0, 1))) {
      s"transpose four rows using word writes (offset $dstOffset, group $groupSize), finish on last response" in {
        simulate(new VectorLayoutStream) { dut =>
            val io = dut.io
            io.config.valid.poke(false)
            io.nativeRequest.ready.poke(false)
            io.nativeResponse.valid.poke(false)
            VectorTestUtils.clear(io.nativeResponse.bits)
            io.l2.req.ready.poke(false)
            io.l2.rsp.valid.poke(false)
            VectorTestUtils.clear(io.l2.rsp.bits)
            dut.reset.poke(true)
            dut.clock.step(2)
            dut.reset.poke(false)
            val src = BigInt("b0000200", 16)
            val dst = BigInt("81000000", 16) + dstOffset
            val requests = 128
            def cfg(op: Int, dim: Int, value: BigInt): Unit = {
                io.config.bits.operation.poke(op)
                io.config.bits.dimension.poke(dim)
                io.config.bits.value.poke(value)
                io.config.valid.poke(true)
                io.config.ready.expect(true)
                dut.clock.step()
                io.config.valid.poke(false)
            }
            // Source rows 0,2,1,3 test dim1 rollover into dim3.
            cfg(0x0a,1,2); cfg(0x0a,2,1); cfg(0x0a,3,2)
            cfg(0x0b,0,4); cfg(0x0b,1,256); cfg(0x0b,2,0); cfg(0x0b,3,128)
            cfg(0x1a,0,src)
            cfg(0x0a,1,groupSize); cfg(0x0a,2,4/groupSize); cfg(0x0a,3,1)
            cfg(0x0b,0,16); cfg(0x0b,1,4); cfg(0x0b,2,groupSize*4)
            io.idle.expect(true)
            cfg(0x18,0,dst)

            var reads = 0
            var writes = 0
            var acknowledged = 0
            var pendingRead: Option[(Int,Int)] = None
            val writeDue = scala.collection.mutable.Queue.empty[Int]
            val issueCycles = scala.collection.mutable.ArrayBuffer.empty[Int]
            var halvesReceived = 0
            var cycle = 0
            def datum(word: Int): BigInt = BigInt("ab000000",16) + word
            while (acknowledged < requests && cycle < 3000) {
                io.idle.expect(false)
                io.config.ready.expect(false)
                val readReady = cycle % 5 != 0 && (reads < 2 || writes > 0)
                val writeReady = writes < 16 || cycle % 4 != 0
                io.nativeRequest.ready.poke(readReady)
                io.l2.req.ready.poke(writeReady)
                val returnRead = pendingRead.exists(_._1 == cycle)
                io.nativeResponse.valid.poke(returnRead)
                if (returnRead) {
                    val base = pendingRead.get._2
                    val line = (0 until 16).map(i => datum(base+i) << (32*i)).sum
                    io.nativeResponse.bits.wide.poke(true)
                    io.nativeResponse.bits.uncache.poke(true)
                    io.nativeResponse.bits.line.poke(line)
                }
                val ack = writeDue.headOption.contains(cycle)
                io.l2.rsp.valid.poke(ack)
                if (ack) {
                    io.l2.rsp.ready.expect(true)
                    acknowledged += 1
                    writeDue.dequeue()
                }
                if (io.nativeRequest.valid.peek().litToBoolean) {
                    val row = Seq(0,2,1,3)(reads / 2)
                    val word = row * 32 + 16 * (reads % 2)
                    io.nativeRequest.bits.paddr.expect(src + word*4)
                    if (readReady) {
                        assert(pendingRead.isEmpty)
                        pendingRead = Some((cycle + 3,word))
                        reads += 1
                    }
                }
                if (returnRead) {
                    if ((pendingRead.get._2 % 32) == 16) halvesReceived += 1
                    pendingRead = None
                }
                if (io.l2.req.valid.peek().litToBoolean) {
                    val row = writes / 32
                    assert(row < halvesReceived)
                    val col = writes % 32
                    val addr = dst + 4*(col*4 + row)
                    val lane = ((addr >> 2) & 15).toInt
                    io.l2.req.bits.write.expect(true)
                    io.l2.req.bits.paddr.expect((addr >> 6) << 6)
                    io.l2.req.bits.byteMask.expect(BigInt(15) << (4*lane))
                    val data = io.l2.req.bits.data.peek().litValue
                    val value = (data >> (32*lane)) & BigInt("ffffffff", 16)
                    assert(value == datum(Seq(0,2,1,3)(row)*32+col))
                    if (writeReady) {
                        issueCycles += cycle
                        writes += 1
                        writeDue.enqueue(cycle + (if (writes == requests) 12 else 3))
                    }
                }
                dut.clock.step()
                cycle += 1
            }
            assert(reads == 8 && writes == requests && acknowledged == requests)
            assert(issueCycles.take(16).sliding(2).forall(c => c(1) == c(0) + 1))
            assert(acknowledged == requests && writeDue.isEmpty)
            io.idle.expect(true)
            io.config.ready.expect(true)
            io.nativeRequest.valid.expect(false)
            io.l2.req.valid.expect(false)
        }
      }
    }
}
