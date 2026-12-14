import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec

class L2StreamPortSpec extends AnyFreeSpec with ChiselSim {
    "STE line reads, masked writes and DCache transfers share the L2 pipeline" in {
        simulate(new L2Cache(DualPortRamBackend.Registers, streamEnabled = true)) { dut =>
            val d = new L2CacheDriver(dut)
            val s = dut.io.stream.get
            s.req.valid.poke(false)
            s.rsp.ready.poke(false)
            dut.io.maintenance.request.poke(false)
            d.tick()

            def request(address: Long, mask: BigInt = 0, data: BigInt = 0): Unit = {
                s.req.bits.paddr.poke(address)
                s.req.bits.write.poke(mask != 0)
                s.req.bits.byteMask.poke(mask)
                s.req.bits.data.poke(data)
                s.req.valid.poke(true)
                while (!s.req.ready.peek().litToBoolean) d.tick()
                d.tick()
                s.req.valid.poke(false)
            }
            def response(hit: Boolean, error: Boolean = false): BigInt = {
                while (!s.rsp.valid.peek().litToBoolean) d.tick()
                s.rsp.bits.hit.expect(hit)
                s.rsp.bits.error.expect(error)
                val data = s.rsp.bits.data.peek().litValue
                s.rsp.ready.poke(true)
                d.tick()
                s.rsp.ready.poke(false)
                data
            }
            val a = 0x80001000L
            val b = a + 64
            val c = b + 64
            request(a)
            assert(response(false) == d.line(a) && d.reads == 1)
            request(b)
            assert(response(false) == d.line(b) && d.reads == 2)
            // Fill S1/S2/S3 on consecutive cycles. Hold S3 for several cycles
            // and drain all three retained hits in order, without rereads.
            val issueCycle = d.cycle
            for (addr <- Seq(a, b, a)) request(addr)
            assert(d.cycle == issueCycle + 3)
            while (!s.rsp.valid.peek().litToBoolean) d.tick()
            for (_ <- 0 until 3) {
                s.rsp.bits.data.expect(d.line(a))
                d.tick()
            }
            val drainCycle = d.cycle
            for (addr <- Seq(a,b,a)) assert(response(true) == d.line(addr))
            assert(d.cycle == drainCycle + 3 && d.reads == 2)

            // Distinct clients can have responses outstanding at the same time.
            dut.io.dcache.rsp.ready.poke(false)
            dut.io.dcache.req.bits.paddr.poke(b)
            dut.io.dcache.req.valid.poke(true)
            s.req.bits.paddr.poke(a)
            s.req.valid.poke(true)
            var haveD = false
            var haveS = false
            while (!haveD || !haveS) {
                val takeD = !haveD && dut.io.dcache.req.ready.peek().litToBoolean
                val takeS = !haveS && s.req.ready.peek().litToBoolean
                assert(!(takeD && takeS))
                d.tick()
                haveD = haveD || takeD
                haveS = haveS || takeS
                dut.io.dcache.req.valid.poke(!haveD)
                s.req.valid.poke(!haveS)
            }
            while (!dut.io.dcache.rsp.valid.peek().litToBoolean && !s.rsp.valid.peek().litToBoolean) d.tick()
            if (s.rsp.valid.peek().litToBoolean) {
                assert(response(true) == d.line(a))
                while (!dut.io.dcache.rsp.valid.peek().litToBoolean) d.tick()
                dut.io.dcache.rsp.bits.data.expect(d.line(b))
                dut.io.dcache.rsp.ready.poke(true)
                d.tick()
            } else {
                dut.io.dcache.rsp.bits.data.expect(d.line(b))
                dut.io.dcache.rsp.ready.poke(true)
                d.tick()
                assert(response(true) == d.line(a))
            }
            assert(d.reads == 2)

            val patch = BigInt("01234567", 16)
            val expectedA = d.replaceWord(d.line(a), 12, patch)
            request(a, BigInt(15) << 12, patch << 96)
            response(true)
            request(a)
            assert(response(true) == expectedA)
            assert(d.dcache(a) == (expectedA -> false) && d.lastDcacheDirty && d.reads == 2)
            // C is cold. A sparse store fetches C once, preserves the unmasked
            // bytes, and subsequent stream reads leave the updated line dirty.
            val expectedC = d.replaceWord(d.line(c), 60, patch)
            request(c, BigInt(15) << 60, patch << 480)
            response(false)
            request(c)
            assert(response(true) == expectedC && d.reads == 3)
            assert(d.dcache(c) == (expectedC -> false) && d.lastDcacheDirty)
            d.failing += c
            request(c)
            response(false, error = true)
            d.failing -= c
            request(c)
            assert(response(false) == d.line(c))
            d.drain()
        }
    }
    "masked STE hit stores sustain one request and response per cycle" in {
        simulate(new L2Cache(DualPortRamBackend.Registers, streamEnabled = true)) { dut =>
            val d = new L2CacheDriver(dut)
            val s = dut.io.stream.get
            s.req.valid.poke(false)
            s.rsp.ready.poke(false)
            dut.io.maintenance.request.poke(false)
            d.tick()

            case class Access(addr: Long, mask: BigInt, data: BigInt, hit: Boolean, readback: Option[BigInt])
            val golden = scala.collection.mutable.Map.empty[Long,BigInt]
            def line(addr: Long): BigInt = golden.getOrElse(addr, d.line(addr))
            def read(addr: Long, hit: Boolean = true): Access = Access(addr, 0, 0, hit, Some(line(addr)))
            def store(addr: Long, offset: Int, value: BigInt, hit: Boolean = true): Access = {
                golden(addr) = d.replaceWord(line(addr), offset, value)
                Access(addr, BigInt(15) << offset, value << (offset * 8), hit, None)
            }

            def run(ops: Seq[Access], consecutive: Boolean = false, stall: Boolean = false): Unit = {
                val accepted = scala.collection.mutable.ArrayBuffer.empty[Int]
                val retired = scala.collection.mutable.ArrayBuffer.empty[Int]
                val start = d.cycle
                var held: Option[(BigInt, Boolean, Boolean)] = None
                var blocked = false
                while (retired.size < ops.size) {
                    val age = d.cycle - start
                    assert(age < 100 + ops.size * 40, "stream did not drain")
                    val ready = !stall || age >= 12 && age % 5 != 1
                    s.rsp.ready.poke(ready)
                    val pending = accepted.size < ops.size
                    s.req.valid.poke(pending)
                    if (pending) {
                        val op = ops(accepted.size)
                        s.req.bits.paddr.poke(op.addr)
                        s.req.bits.write.poke(op.mask != 0)
                        s.req.bits.byteMask.poke(op.mask)
                        s.req.bits.data.poke(op.data)
                    }
                    if (s.rsp.valid.peek().litToBoolean) {
                        val reply = (s.rsp.bits.data.peek().litValue, s.rsp.bits.hit.peek().litToBoolean,
                            s.rsp.bits.error.peek().litToBoolean)
                        held.foreach(old => assert(old == reply, "response changed under backpressure"))
                        held = if (ready) None else Some(reply)
                        if (ready) {
                            assert(retired.size < accepted.size, "unexpected response")
                            val op = ops(retired.size)
                            assert(reply._2 == op.hit && !reply._3)
                            op.readback.foreach(expected => assert(reply._1 == expected))
                            retired += d.cycle
                        }
                    } else assert(held.isEmpty, "response withdrawn under backpressure")
                    if (pending && s.req.ready.peek().litToBoolean) accepted += d.cycle
                    else if (pending) blocked = true
                    d.tick()
                }
                s.req.valid.poke(false)
                assert(accepted.size == ops.size)
                if (stall) assert(blocked, "response stall never propagated to the request port")
                if (consecutive) {
                    assert(accepted.last - accepted.head + 1 == ops.size, s"request fire cycles $accepted")
                    assert(retired.last - retired.head + 1 == ops.size, s"response fire cycles $retired")
                    info(s"${ops.size} stores: requests ${accepted.head}..${accepted.last}, responses ${retired.head}..${retired.last}")
                }
            }

            val base = 0x80010000L
            val addresses = (0 until 32).map(i => base + i * 64L)
            run(addresses.map(addr => read(addr, hit = false)))
            // A transpose column writes one word each to 32 different lines.
            run(addresses.zipWithIndex.map { case (addr, i) =>
                store(addr, 4 * (i % 16), BigInt(0xaabb0000L + i))
            }, consecutive = true)
            run(addresses.map(addr => read(addr)))
            // Repeatedly patch one line without losing bytes from earlier stores.
            run((0 until 32).map(i => store(base, 4 * (i % 16), BigInt(0x76540000L + i))), consecutive = true)
            run(Seq(read(base)))
            assert(d.reads == 32 && d.writes == 0)

            val cold = base + 32 * 64
            run(Seq(store(cold, 8, 77, hit = false), store(cold, 4, 1234), read(cold),
                store(base, 0, 99), read(base), store(cold, 8, 55), read(cold)), stall = true)
            assert(d.reads == 33)

            // The dirty line stays in L2. Simultaneous I lookups and stream
            // stores to its set must both progress without losing dirty data.
            dut.io.icache.request.bits.paddr.poke(base)
            dut.io.icache.request.valid.poke(true)
            var iAccepted = 0
            var iReturned = 0
            d.beforeStep = () => {
                if (dut.io.icache.request.valid.peek().litToBoolean &&
                    dut.io.icache.request.ready.peek().litToBoolean) iAccepted += 1
                if (dut.io.icache.response.valid.peek().litToBoolean) {
                    dut.io.icache.response.bits.data.expect(line(base))
                    dut.io.icache.response.bits.error.expect(false)
                    iReturned += 1
                }
            }
            run(Seq.fill(12)(store(base, 0, 99)))
            dut.io.icache.request.valid.poke(false)
            while (iReturned < iAccepted) d.tick()
            assert(iAccepted >= 3 && d.reads == 33)
            d.beforeStep = () => ()

            dut.io.maintenance.request.poke(true)
            while (!dut.io.maintenance.done.peek().litToBoolean) d.tick()
            dut.io.maintenance.request.poke(false)
            d.tick()
            golden.foreach { case (addr, expected) => assert(d.line(addr) == expected) }
            d.drain()
        }
    }
}
