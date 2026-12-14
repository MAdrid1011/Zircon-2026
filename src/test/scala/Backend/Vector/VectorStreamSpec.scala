import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import ZirconConfig._
import scala.collection.mutable
import scala.util.Random

class VectorStreamSpec extends AnyFreeSpec with ChiselSim {
    "keep an accepted native input fill with its stream across flush" in {
        simulate(new VectorStream(queries = 1)) { dut =>
            VectorTestUtils.clear(dut.io.ppDispatch)
            VectorTestUtils.clear(dut.io.ppProduce)
            VectorTestUtils.clear(dut.io.scalarPp)
            VectorTestUtils.clear(dut.io.config.bits)
            VectorTestUtils.clear(dut.io.retire)
            VectorTestUtils.clear(dut.io.dispatch.bits)
            VectorTestUtils.clear(dut.io.query)
            VectorTestUtils.clear(dut.io.read)
            VectorTestUtils.clear(dut.io.response.bits)
            dut.io.config.valid.poke(false)
            dut.io.dispatch.valid.poke(false)
            dut.io.request.ready.poke(false)
            dut.io.response.valid.poke(false)
            dut.io.cachePending.poke(false)
            dut.io.flush.poke(false)
            dut.reset.poke(true)
            dut.clock.step(2)
            dut.reset.poke(false)

            def configure(source: Int, field: Int, value: BigInt): Unit = {
                dut.io.config.bits.stream.poke(source != 0)
                dut.io.config.bits.field.poke(field)
                dut.io.config.bits.nativeInput.poke(field == 11)
                dut.io.config.bits.value.poke(value)
                dut.io.config.valid.poke(true)
                dut.io.config.ready.expect(true)
                dut.clock.step()
                dut.io.config.valid.poke(false)
            }
            val addresses = Seq(BigInt("b0000100", 16), BigInt("b0000180", 16))
            for (source <- addresses.indices) {
                configure(source, 1, 16)
                configure(source, 2, 16)
                configure(source, 3, 1)
                configure(source, 5, 1)
                configure(source, 11, addresses(source))
            }
            dut.io.read.sources(0).poke(false)
            dut.io.read.sources(1).poke(true)
            dut.io.read.wideFirst.poke(true)
            dut.io.query(0).sources(0).poke(false)
            dut.io.query(0).sources(1).poke(true)
            dut.io.query(0).wideFirst.poke(true)

            def accept(source: Int): Unit = {
                var cycles = 0
                while (!dut.io.request.valid.peek().litToBoolean && cycles < 6) {
                    dut.clock.step()
                    cycles += 1
                }
                dut.io.request.valid.expect(true)
                dut.io.requestNative.expect(true)
                dut.io.request.bits.paddr.expect(addresses(source))
                dut.io.request.ready.poke(true)
                dut.clock.step()
                dut.io.request.ready.poke(false)
                dut.io.cachePending.poke(true)
                dut.io.pending.expect(true)
            }
            def returnLine(first: Int, flushWithReply: Boolean): Unit = {
                val line = (0 until 16).map(i => BigInt(first + i) << (32*i)).sum
                dut.io.response.bits.wide.poke(true)
                dut.io.response.bits.uncache.poke(true)
                dut.io.response.bits.line.poke(line)
                dut.io.response.valid.poke(true)
                dut.io.flush.poke(flushWithReply)
                dut.clock.step()
                dut.io.flush.poke(false)
                dut.io.response.valid.poke(false)
                dut.io.cachePending.poke(false)
                dut.io.pending.expect(false)
            }
            accept(0)
            dut.io.flush.poke(true)
            dut.clock.step()
            dut.io.flush.poke(false)
            // An already accepted native read cannot be cancelled in the bridge.
            // A concurrent configuration must wait for its returned payload.
            dut.io.config.valid.poke(true)
            dut.io.config.bits.field.poke(11)
            dut.io.config.bits.value.poke(BigInt("b0000280", 16))
            for (_ <- 0 until 3) {
                dut.io.pending.expect(true)
                dut.io.config.ready.expect(false)
                dut.io.request.valid.expect(false)
                dut.clock.step()
            }
            dut.io.config.valid.poke(false)
            returnLine(100, flushWithReply = false)
            dut.io.ready(0).expect(false) // the second source still has no data
            accept(1)
            returnLine(200, flushWithReply = true)
            dut.io.ready(0).expect(true)
            for (lane <- 0 until 8) {
                dut.io.data(0)(lane).expect(100 + lane)
                dut.io.data(1)(lane).expect(200 + lane)
            }
            dut.clock.step(3)
            dut.io.request.valid.expect(false)
            dut.io.counters(0).expect(2)
            dut.io.counters(1).expect(2)
        }
    }

    "VADD" in {
        simulate(new VectorStream(queries = 1)) { dut =>
            VectorTestUtils.clear(dut.io.ppDispatch)
            VectorTestUtils.clear(dut.io.ppProduce)
            VectorTestUtils.clear(dut.io.scalarPp)
            VectorTestUtils.clear(dut.io.config.bits)
            VectorTestUtils.clear(dut.io.dispatch.bits)
            VectorTestUtils.clear(dut.io.retire)
            VectorTestUtils.clear(dut.io.query)
            VectorTestUtils.clear(dut.io.read)
            VectorTestUtils.clear(dut.io.response.bits)
            dut.io.config.valid.poke(false)
            dut.io.dispatch.valid.poke(false)
            dut.io.response.valid.poke(false)
            dut.io.request.ready.poke(false)
            dut.io.cachePending.poke(false)
            dut.io.flush.poke(false)
            dut.reset.poke(true)
            dut.clock.step(2)
            dut.reset.poke(false)

            val a = BigInt("80100000", 16)
            val b = BigInt("80100100", 16)
            def configure(stream: Boolean, values: Seq[BigInt]): Unit = {
                dut.io.config.bits.stream.poke(stream)
                dut.io.config.valid.poke(true)
                for ((value, field) <- values.zipWithIndex) {
                    dut.io.config.bits.field.poke(field)
                    dut.io.config.bits.value.poke(value)
                    dut.io.config.ready.expect(true)
                    dut.clock.step()
                }
                dut.io.config.valid.poke(false)
            }
            val mask = BigInt("ffffffff", 16)
            configure(false, Seq(a, 32, 8, 2, 9, 1, mask, 0, 0))
            configure(true, Seq(b, 16, 8, 1, 0, 1, mask, 0, 0))

            def fill(address: BigInt, first: Int): Unit = {
                dut.io.request.ready.poke(true)
                var waited = 0
                while (!dut.io.request.valid.peek().litToBoolean && waited < 10) {
                    dut.clock.step()
                    waited += 1
                }
                dut.io.request.valid.expect(true)
                dut.io.request.bits.vaddr.expect(address)
                dut.clock.step()
                dut.io.request.ready.poke(false)
                val line = (0 until 16).map(i => BigInt(first + i) << (32 * i)).sum
                dut.io.response.bits.line.poke(line)
                dut.io.response.bits.wide.poke(true)
                dut.io.response.valid.poke(true)
                dut.clock.step()
                dut.io.response.valid.poke(false)
            }
            def operands(token: VectorStreamToken, second: Boolean, firstIndex: Int,
                secondIndex: Int): Unit = {
                token.sources(0).poke(false)
                token.sources(1).poke(second)
                token.index(0).poke(firstIndex)
                token.index(1).poke(secondIndex)
                token.wideFirst.poke(true)
            }
            def dispatch(rob: Int, second: Boolean, firstIndex: Int, secondIndex: Int): Unit = {
                operands(dut.io.dispatch.bits, second, firstIndex, secondIndex)
                dut.io.dispatch.bits.rob.poke(rob)
                dut.io.dispatchIndex(0).expect(firstIndex)
                dut.io.dispatchIndex(1).expect(secondIndex)
                dut.io.dispatch.valid.poke(true)
                dut.clock.step()
                dut.io.dispatch.valid.poke(false)
            }
            def retire(rob: Int): Unit = {
                dut.io.retire(0).valid.poke(true)
                dut.io.retire(0).bits.poke(rob)
                dut.clock.step()
                dut.io.retire(0).valid.poke(false)
            }

            fill(a, 100)
            fill(b, 200)
            operands(dut.io.query(0), true, 0, 0)
            dut.io.ready(0).expect(true)
            dispatch(0, true, 0, 0)
            retire(0)

            // The second A window crosses a cache line. B is already present.
            operands(dut.io.query(0), true, 9, 8)
            dut.io.ready(0).expect(false)
            dut.io.query(0).wideFirst.poke(false)
            dut.io.ready(0).expect(true)
            dut.io.query(0).wideFirst.poke(true)
            fill(a + 64, 116)
            dut.io.ready(0).expect(true)
            operands(dut.io.read, true, 9, 8)
            for (lane <- 0 until 8) {
                dut.io.data(0)(lane).expect(109 + lane)
                dut.io.data(1)(lane).expect(208 + lane)
            }

            operands(dut.io.query(0), false, 9, 9)
            dut.io.ready(0).expect(true)
            dispatch(1, false, 9, 9)
            dut.io.flush.poke(true)
            dut.clock.step()
            dut.io.flush.poke(false)
            dispatch(2, false, 9, 9)
            retire(2)
            dut.io.ready(0).expect(false)
            dut.io.dispatchIndex(0).expect(17)
            dut.io.dispatchIndex(1).expect(17)
            dut.io.counters(2).expect(2)
        }
    }

    "FIR" in {
        simulate(new VectorStream(queries = 8)) { dut =>
            VectorTestUtils.clear(dut.io.ppDispatch)
            VectorTestUtils.clear(dut.io.ppProduce)
            VectorTestUtils.clear(dut.io.scalarPp)
            val random = new Random(0x51ea)
            VectorTestUtils.clear(dut.io.config.bits)
            VectorTestUtils.clear(dut.io.dispatch.bits)
            VectorTestUtils.clear(dut.io.retire)
            VectorTestUtils.clear(dut.io.query)
            VectorTestUtils.clear(dut.io.read)
            VectorTestUtils.clear(dut.io.response.bits)
            dut.io.config.valid.poke(false); dut.io.dispatch.valid.poke(false)
            dut.io.response.valid.poke(false); dut.io.request.ready.poke(false)
            dut.io.cachePending.poke(false); dut.io.flush.poke(false)
            dut.reset.poke(true); dut.clock.step(2); dut.reset.poke(false)
            val mask = BigInt("ffffffff",16)
            def mix(value: BigInt): BigInt = {
                var x = value & mask
                x = ((x ^ (x >> 16)) * BigInt("7feb352d",16)) & mask
                x = ((x ^ (x >> 15)) * BigInt("846ca68b",16)) & mask
                (x ^ (x >> 16)) & mask
            }
            def input(i: Int): BigInt = mix(BigInt("31415927",16) + BigInt(i)*BigInt("9e3779b9",16))
            def tap(i: Int): BigInt = mix(BigInt("6a09e667",16) ^ (BigInt(i+1)*BigInt("85ebca6b",16)))
            val inputBase = BigInt("80100000",16)
            val coefficientBase = BigInt("80102080",16)
            var cycle = 0
            var reply = Option.empty[(Int,BigInt,Boolean)]
            var acceptedRequests = 0
            var retries = 0
            def tick(): Boolean = {
                dut.io.cachePending.poke(reply.nonEmpty)
                dut.io.request.ready.poke(random.nextInt(4) != 0)
                val response = reply.filter(_._1 <= cycle)
                dut.io.response.valid.poke(response.nonEmpty)
                response.foreach { case (_, address, retry) =>
                    dut.io.response.bits.wide.poke(true)
                    dut.io.response.bits.retry.poke(retry)
                    var line = BigInt(0)
                    for (word <- 0 until 16) {
                        val a = address + word*4
                        val value = if (a >= coefficientBase && a < coefficientBase+128)
                            tap(((a-coefficientBase)/4).toInt)
                        else input(((a-inputBase)/4).toInt)
                        line |= value << (32*word)
                    }
                    dut.io.response.bits.line.poke(line)
                }
                val accepted = dut.io.request.valid.peek().litToBoolean &&
                    dut.io.request.ready.peek().litToBoolean
                val address = if (accepted) dut.io.request.bits.vaddr.peek().litValue else BigInt(0)
                val configured = dut.io.config.valid.peek().litToBoolean && dut.io.config.ready.peek().litToBoolean
                if (accepted) {
                    assert(reply.isEmpty, "Only one response landing reservation may be outstanding")
                    assert((address & 63) == 0)
                }
                dut.clock.step()
                if (response.nonEmpty) reply = None
                if (accepted) {
                    val retry = random.nextInt(7) == 0
                    if (retry) retries += 1
                    reply = Some((cycle + 2 + random.nextInt(7), address, retry))
                    acceptedRequests += 1
                }
                cycle += 1
                configured
            }
            def configure(stream: Int, field: Int, value: BigInt): Unit = {
                dut.io.config.bits.stream.poke(stream != 0)
                dut.io.config.bits.field.poke(field)
                dut.io.config.bits.value.poke(value & mask)
                dut.io.config.bits.sqTail.poke(0)
                dut.io.config.valid.poke(true)
                var waiting = 0
                var configured = false
                while (!configured && waiting < 100) { configured=tick(); waiting += 1 }
                assert(waiting < 100)
                dut.io.config.valid.poke(false)
            }
            // Two calls in the SAME simulation test descriptor reuse and residual
            // tail credits, not just a fresh reset for each FIR.
            for (outputs <- Seq(64,1024)) {
                val tiles = outputs/32
                val setup0 = Seq(coefficientBase,BigInt(32),BigInt(1),BigInt(4),BigInt(0),
                    BigInt(tiles*4),BigInt(31),BigInt(1))
                val setup1 = Seq(inputBase,BigInt(outputs+32),BigInt(32),BigInt(outputs),
                    BigInt(1),BigInt(32),mask,BigInt(2))
                // Exercise both interfaces across resets of the descriptor.
                // Arm FIFO1 before the FIFO0 start to check their independence.
                if (outputs == 1024) configure(1,14,0)
                for ((values,stream) <- Seq(setup0->0,setup1->1)) {
                    if (outputs == 1024 && stream == 1) {
                        for (field <- 1 to 5) configure(stream,field,values(field))
                        configure(stream,11,inputBase)
                    } else {
                        values.zipWithIndex.foreach { case (value,field) => configure(stream,field,value) }
                        configure(stream,8,0)
                    }
                }
                case class Token(n: Int, rob: Int, a: Int, b: Int,
                    var products: Option[Vector[BigInt]] = None)
                val queue = mutable.ArrayBuffer.empty[Token]
                val actual = Array.fill(outputs)(BigInt(0))
                val count = tiles*128
                var dispatched = 0
                var committed = 0
                var flushes = 0
                val start = cycle
                while (committed < count && cycle-start < 100000) {
                    dut.io.dispatch.valid.poke(false)
                    VectorTestUtils.clear(dut.io.retire)
                    VectorTestUtils.clear(dut.io.query)
                    dut.io.response.valid.poke(false)
                    for ((token,slot) <- queue.zipWithIndex) {
                        dut.io.query(slot).rob.poke(token.rob)
                        dut.io.query(slot).sources(0).poke(false)
                        dut.io.query(slot).sources(1).poke(true)
                        dut.io.query(slot).index(0).poke(token.a)
                        dut.io.query(slot).index(1).poke(token.b)
                    }
                    val flush = queue.nonEmpty && random.nextInt(91) == 0
                    if (flush) {
                        dut.io.flush.poke(true); tick(); dut.io.flush.poke(false)
                        queue.clear(); dispatched = committed; flushes += 1
                    } else {
                        val retiring = queue.takeWhile(_.products.nonEmpty).take(1+random.nextInt(3)).toVector
                        for ((token,port) <- retiring.zipWithIndex) {
                            dut.io.retire(port).valid.poke(true)
                            dut.io.retire(port).bits.poke(token.rob)
                        }
                        val eligible = queue.zipWithIndex.filter { case (token,slot) =>
                            token.products.isEmpty && dut.io.ready(slot).peek().litToBoolean
                        }
                        val issue = if (eligible.nonEmpty) Some(eligible(random.nextInt(eligible.size))._1) else None
                        issue.foreach { token =>
                            dut.io.read.rob.poke(token.rob)
                            dut.io.read.sources(0).poke(false); dut.io.read.sources(1).poke(true)
                            dut.io.read.index(0).poke(token.a); dut.io.read.index(1).poke(token.b)
                            val coefficient = dut.io.data(0)(0).peek().litValue
                            assert(coefficient == tap((token.n/4)%32), s"coefficient mismatch at ${token.n}")
                            val values = Vector.tabulate(8)(lane => dut.io.data(1)(lane).peek().litValue)
                            for (lane <- 0 until 8) assert(values(lane) == input(token.b+lane),
                                s"window mismatch at ${token.n}, lane $lane")
                            token.products = Some(values.map(v => (v*coefficient)&mask))
                        }
                        val incoming = if (queue.size-retiring.size < 8 && dispatched < count) {
                            val n = dispatched
                            Some(Token(n,n%64,n/4,32*(n/128)+(n/4)%32+8*(n%4)))
                        } else None
                        incoming.foreach { token =>
                            dut.io.dispatch.valid.poke(true)
                            dut.io.dispatch.bits.rob.poke(token.rob)
                            dut.io.dispatch.bits.sources(0).poke(false); dut.io.dispatch.bits.sources(1).poke(true)
                            dut.io.dispatchIndex(0).expect(token.a)
                            dut.io.dispatchIndex(1).expect(token.b)
                        }
                        tick()
                        retiring.foreach { token =>
                            val first = (token.n/128)*32+(token.n%4)*8
                            for (lane <- 0 until 8) actual(first+lane) =
                                (actual(first+lane)+token.products.get(lane))&mask
                        }
                        committed += retiring.size
                        queue.remove(0,retiring.size)
                        incoming.foreach { token => queue += token; dispatched += 1 }
                    }
                }
                assert(committed == count,s"FIR stalled: outputs=$outputs committed=$committed dispatched=$dispatched cycle=$cycle")
                for (p <- 0 until outputs) {
                    val expected = (0 until 32).map(k => input(p+k)*tap(k)).sum & mask
                    assert(actual(p) == expected,s"FIR[$p] mismatch")
                }
                dut.io.dispatch.valid.poke(false); VectorTestUtils.clear(dut.io.retire)
                configure(0,9,0); configure(1,9,0)
                println(s"STREAM_PROTOCOL_PASS outputs=$outputs committed=$committed flushes=$flushes requests=$acceptedRequests retries=$retries")
            }
            assert(retries > 0)
            dut.io.counters(1).expect(76)
        }
    }
}
