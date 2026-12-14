import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import ZirconConfig.CoreProfile
import java.nio.{ByteBuffer,ByteOrder}
import java.nio.file.{Files,Paths}
import scala.collection.mutable
import scala.util.Random

/** Optional execution of the ELF produced by the existing simd Makefile.
  * This is a firmware/golden test, not a replacement for Spike difftest.
  */
class VectorStreamCoreSpec extends AnyFreeSpec with ChiselSim {
    "firmware" in {
        val portElf = sys.env.get("ZIRCON_STE_PORT_ELF")
        val path = portElf.orElse(sys.env.get("ZIRCON_FIR_ELF"))
            .getOrElse(cancel("Set ZIRCON_FIR_ELF or ZIRCON_STE_PORT_ELF to the firmware ELF"))
        val bytes=Files.readAllBytes(Paths.get(path))
        val elf=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.take(4).toSeq==Seq(0x7f.toByte,'E'.toByte,'L'.toByte,'F'.toByte) && bytes(4)==1)
        val memory=mutable.Map.empty[Long,Int]
        val phoff=elf.getInt(28)
        val phsize=elf.getShort(42)&0xffff
        val phcount=elf.getShort(44)&0xffff
        for(i<-0 until phcount) {
            val ph=phoff+i*phsize
            if(elf.getInt(ph)==1) {
                val offset=elf.getInt(ph+4)
                val address=elf.getInt(ph+12).toLong&0xffffffffL
                val size=elf.getInt(ph+16)
                for(j<-0 until size)memory(address+j)=bytes(offset+j)&255
            }
        }
        simulate(new ZirconCore(simulationDebug=true,profile=CoreProfile.Performance,enableSte=true)) { dut =>
            val axi=dut.io.axi
            VectorTestUtils.clear(axi.r.bits); VectorTestUtils.clear(axi.b.bits)
            axi.ar.ready.poke(false);axi.aw.ready.poke(false);axi.w.ready.poke(false)
            axi.r.valid.poke(false);axi.b.valid.poke(false)
            dut.reset.poke(true);dut.clock.step(4);dut.reset.poke(false)
            val random=new Random(1)
            case class Burst(address:Long,size:Int,length:Int,id:Int,var beat:Int=0)
            var read=Option.empty[Burst]
            var write=Option.empty[Burst]
            var response=Option.empty[Int]
            var exit=Option.empty[Long]
            var cycles=0L
            val text=new StringBuilder
            val line=new StringBuilder
            val limit=sys.env.get("ZIRCON_FIR_MAX_CYCLES").map(_.toLong).getOrElse(10000000L)
            def read32(address:Long):Long=(0 until 4).foldLeft(0L)((v,b)=>v|(memory.getOrElse(address+b,0).toLong<<(8*b)))
            while(exit.isEmpty && cycles<limit) {
                val arReady=read.isEmpty && random.nextInt(5)!=0
                val awReady=write.isEmpty && response.isEmpty
                val wReady=write.nonEmpty && random.nextInt(5)!=0
                axi.ar.ready.poke(arReady);axi.aw.ready.poke(awReady);axi.w.ready.poke(wReady)
                axi.r.valid.poke(read.nonEmpty)
                read.foreach { burst=>
                    val address=(burst.address+(burst.beat.toLong<<burst.size)) & ~31L
                    val data=(0 until 32).foldLeft(BigInt(0))((v,b)=>v|(BigInt(memory.getOrElse(address+b,0))<<(8*b)))
                    axi.r.bits.data.poke(data);axi.r.bits.id.poke(burst.id)
                    axi.r.bits.resp.poke(0);axi.r.bits.last.poke(burst.beat==burst.length)
                }
                axi.b.valid.poke(response.nonEmpty)
                response.foreach { id=>axi.b.bits.id.poke(id);axi.b.bits.resp.poke(0) }
                val acceptRead=arReady&&axi.ar.valid.peek().litToBoolean
                val acceptWrite=awReady&&axi.aw.valid.peek().litToBoolean
                val readBeat=read.nonEmpty&&axi.r.ready.peek().litToBoolean
                val writeBeat=wReady&&axi.w.valid.peek().litToBoolean
                val finishWrite=response.nonEmpty&&axi.b.ready.peek().litToBoolean
                val incomingRead=if(acceptRead)Some(Burst(axi.ar.bits.addr.peek().litValue.toLong,
                    axi.ar.bits.size.peek().litValue.toInt,axi.ar.bits.len.peek().litValue.toInt,axi.ar.bits.id.peek().litValue.toInt))else None
                val incomingWrite=if(acceptWrite)Some(Burst(axi.aw.bits.addr.peek().litValue.toLong,
                    axi.aw.bits.size.peek().litValue.toInt,axi.aw.bits.len.peek().litValue.toInt,axi.aw.bits.id.peek().litValue.toInt))else None
                if(writeBeat) {
                    val burst=write.get
                    val address=(burst.address+(burst.beat.toLong<<burst.size)) & ~31L
                    val data=axi.w.bits.data.peek().litValue
                    val strobe=axi.w.bits.strb.peek().litValue
                    for(b<-0 until 32 if strobe.testBit(b)) {
                        val a=address+b
                        val value=((data>>(8*b))&255).toInt
                        memory(a)=value
                        if(a==0xa00003f8L) {
                            val c=value.toChar;text.append(c);line.append(c)
                            if(c=='\n') { print(line.toString);line.clear() }
                        }
                    }
                    if(burst.address==0xaffff000L)exit=Some(read32(0xaffff000L))
                }
                dut.clock.step()
                if(finishWrite)response=None
                if(readBeat) {
                    val burst=read.get
                    if(burst.beat==burst.length)read=None else burst.beat+=1
                }
                if(writeBeat) {
                    val burst=write.get
                    if(burst.beat==burst.length) {response=Some(burst.id);write=None}
                    else burst.beat+=1
                }
                incomingRead.foreach(b=>read=Some(b));incomingWrite.foreach(b=>write=Some(b))
                cycles+=1
                if(cycles%250000==0)println(s"CORE_PROGRESS cycles=$cycles uart=${text.length}")
            }
            assert(exit.contains(1L),s"Firmware exit=$exit after $cycles cycles; tail=${text.takeRight(400)}")
            if (portElf.isDefined) {
                assert(text.toString.contains("STE_PORT_PASS"))
            } else {
                assert(text.toString.contains("FIR_BENCH_PASS"))
                assert(text.toString.contains("FIR_CHECK stream-4acc warmup+5 PASS"))
            }
            println(s"STREAM_CORE_PASS cycles=$cycles elf=$path")
        }
    }
}
