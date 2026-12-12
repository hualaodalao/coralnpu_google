// Copyright 2026 Google LLC
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package coralnpu.hive

import bus.TLULParameters
import chisel3._
import chisel3.util.log2Ceil
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable
import scala.util.Random

class HiveAxiTlulBridgeSpec extends AnyFreeSpec with ChiselSim with Matchers {
  private val rnd          = new Random(3)
  private val depth        = 8
  private val packetBytes  = HiveDsa.memDataBits / 8
  private val packetMask   = (BigInt(1) << (8 * packetBytes)) - 1
  private val strbMask      = (BigInt(1) << packetBytes) - 1

  private def tl(busBits: Int) = new TLULParameters(dataBits = busBits, addrBits = 40, idBits = 6)

  private case class Req(addr: Long, bytes: Int, data: BigInt = 0, id: Int = 0)
  private case class Expect(data: BigInt, err: Boolean, id: Int = 0)

  private def reset(dut: HiveAxiTlulBridge): Unit = {
    dut.io.tl.a.ready.poke(true.B)
    dut.io.tl.d.valid.poke(false.B)
    dut.io.tl.d.bits.source.poke(0.U)
    dut.io.tl.d.bits.data.poke(0.U)
    dut.io.tl.d.bits.error.poke(false.B)
    for (c <- Seq(dut.io.axi.ar, dut.io.axi.aw, dut.io.axi.w)) c.valid.poke(false.B)
    dut.io.axi.r.ready.poke(true.B)
    dut.io.axi.b.ready.poke(true.B)
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
  }

  private def beatsOf(bytes: Int, busBytes: Int) = math.max(bytes / busBytes, 1)

  private def fails(dev: HiveTlulDeviceModel, r: Req): Boolean =
    (0 until beatsOf(r.bytes, dev.busBytes)).exists(k => dev.errorAt(r.addr + k * dev.busBytes))

  /** Byte lanes a write leaves behind. */
  private def written(r: Req): Seq[(Long, Int)] =
    (0 until r.bytes).filter(i => r.data.testBit(8 * packetBytes + i)).map(i => r.addr + i -> ((r.data >> (8 * i)) & 0xff).toInt)

  /** Sends reads and writes together. Address and data beats of the writes are offered
    * independently, so a data beat can lag behind addresses accepted after its own. The device
    * answers in a random order, and each channel is answered in the order its requests were
    * accepted.
    */
  private def run(
      dut: HiveAxiTlulBridge,
      dev: HiveTlulDeviceModel,
      reads: Seq[Req],
      writes: Seq[Req],
      stallCycles: Int = 0
  ): Unit = {
    val rdTodo = mutable.ArrayBuffer[Req](reads: _*)
    val wrAddr = mutable.ArrayBuffer[Req](writes: _*)
    val wrData = mutable.ArrayBuffer[Req]()
    val rdExp  = mutable.ArrayBuffer[Expect]()
    val wrExp  = mutable.ArrayBuffer[Expect]()
    var cycles = 0
    val limit  = stallCycles + (reads.size + writes.size) * 64 + 64
    val axi    = dut.io.axi
    dev.stalled = stallCycles > 0
    while ((rdTodo.nonEmpty || wrAddr.nonEmpty || wrData.nonEmpty || rdExp.nonEmpty || wrExp.nonEmpty || !dev.answered) &&
        cycles < limit) {
      cycles += 1
      dev.cycle = cycles
      dev.drive(dut.io.tl)

      axi.r.ready.poke((rnd.nextInt(4) != 0).B)
      axi.b.ready.poke((rnd.nextInt(4) != 0).B)
      val rTaken = axi.r.valid.peek().litToBoolean && axi.r.ready.peek().litToBoolean
      if (rTaken) {
        withClue(s"read response in cycle $cycles: ") {
          val e = rdExp.remove(0)
          axi.r.payload.resp.peek().litValue shouldBe (if (e.err) 2 else 0)
          axi.r.payload.last.peek().litToBoolean shouldBe true
          if (!e.err) axi.r.payload.data.peek().litValue shouldBe e.data
          axi.r.payload.id.peek().litValue shouldBe e.id
        }
      }
      val bTaken = axi.b.valid.peek().litToBoolean && axi.b.ready.peek().litToBoolean
      if (bTaken) {
        withClue(s"write response in cycle $cycles: ") {
          val e = wrExp.remove(0)
          axi.b.payload.resp.peek().litValue shouldBe (if (e.err) 2 else 0)
          axi.b.payload.id.peek().litValue shouldBe e.id
        }
      }

      def pokeAddr(ch: HiveChan[HiveMemAddr], r: Req): Unit = {
        ch.payload.addr.poke(r.addr.U)
        ch.payload.id.poke(r.id.U)
        ch.payload.len.poke(0.U)
        ch.payload.size.poke(log2Ceil(r.bytes).U)
        ch.payload.burst.poke(1.U)
      }
      axi.ar.valid.poke((rdTodo.nonEmpty && rnd.nextBoolean()).B)
      rdTodo.headOption.foreach(pokeAddr(axi.ar, _))
      axi.aw.valid.poke((wrAddr.nonEmpty && rnd.nextBoolean()).B)
      wrAddr.headOption.foreach(pokeAddr(axi.aw, _))
      axi.w.valid.poke((wrData.nonEmpty && rnd.nextBoolean()).B)
      wrData.headOption.foreach { r =>
        axi.w.payload.data.poke((r.data & packetMask).U)
        axi.w.payload.strb.poke((r.data >> (8 * packetBytes)).U)
        axi.w.payload.last.poke(true.B)
      }
      if (axi.ar.valid.peek().litToBoolean && axi.ar.ready.peek().litToBoolean) {
        val r = rdTodo.remove(0)
        rdExp += Expect(dev.block(r.addr, r.bytes), fails(dev, r), r.id)
      }
      if (axi.aw.valid.peek().litToBoolean && axi.aw.ready.peek().litToBoolean) wrData += wrAddr.remove(0)
      if (axi.w.valid.peek().litToBoolean && axi.w.ready.peek().litToBoolean) {
        val r = wrData.remove(0)
        wrExp += Expect(0, fails(dev, r), r.id)
      }

      dev.capture(dut.io.tl)
      if (cycles == stallCycles) {
        withClue("requests outstanding while the bus is silent: ") {
          rdExp.size shouldBe math.min(depth, reads.size)
          wrExp.size + wrData.size shouldBe math.min(depth, writes.size)
        }
        dev.stalled = false
        dev.releaseAll()
      }
      dut.clock.step()
    }
    withClue(s"not finished within $limit cycles (todo=${rdTodo.map(_.addr.toHexString)} wrAddr=${wrAddr
        .map(_.addr.toHexString)} wrData=${wrData.map(_.addr.toHexString)} rdExp=${rdExp.map(_.id)} wrExp=${wrExp
        .map(_.id)} answered=${dev.answered}): ") { cycles should be < limit }
    dev.violations shouldBe 'empty
    dev.aCount shouldBe (reads ++ writes).map(r => beatsOf(r.bytes, dev.busBytes)).sum
    dev.kinds shouldBe Set(1, 4)
  }

  private def checkWrites(dev: HiveTlulDeviceModel, writes: Seq[Req]): Unit =
    withClue("written bytes: ") {
      writes.flatMap(written).foreach { case (a, v) => dev.block(a, 1) shouldBe BigInt(v) }
    }

  private def word = (BigInt(rnd.nextInt(1 << 16)) << 16) | BigInt(rnd.nextInt(1 << 16))

  /** A 32-byte write whose byte lanes are the top half of the data word. */
  private def packetWrite(addr: Long, strb: BigInt) =
    Req(addr, packetBytes, BigInt(1, Array.tabulate(packetBytes)(i => ((addr + i) & 0xff).toByte)) | (strb << (8 * packetBytes)), rnd.nextInt(16))

  "queue packets and polls cross the bus with up to eight outstanding per channel" in Seq(128, 256)
    .foreach { busBits =>
      val busBytes = busBits / 8
      val dev = new HiveTlulDeviceModel(busBytes, _ => false, rnd)
      val reads = (0 until 20).map { k =>
        if (k % 2 == 0) Req(0x1000L + k * packetBytes, packetBytes, id = rnd.nextInt(16))
        else Req(0x8000L + k * 4, 4, id = 7)
      } ++ (0 until busBytes / 4).map(k => Req(0x8000L + k * 4, 4, id = 9))
      reads.filter(_.bytes == 4).foreach(r => dev.store(r.addr, 4))
      val writes = (0 until 10).map(k => packetWrite(0x20000L + k * packetBytes, strbMask)) ++
        (0 until busBytes / 4).map(k => Req(0x28000L + k * 4, 4, word | (BigInt(0xf) << (8 * packetBytes)), 3))
      simulate(new HiveAxiTlulBridge(tl(busBits))) { dut =>
        reset(dut)
        run(dut, dev, reads, writes, stallCycles = 40)
        checkWrites(dev, writes)
      }
    }

  "a bus error is reported on its own response only" in Seq(128, 256).foreach { busBits =>
    val busBytes = busBits / 8
    val errBase  = 0x5000L
    def bad(a: Long) = a >= errBase && a < errBase + busBytes
    val dev = new HiveTlulDeviceModel(busBytes, bad, rnd)
    // On a 128-bit bus the packet that starts one beat below the window has its second beat fail.
    val reads = Seq(0x4800L, errBase - packetBytes + busBytes, errBase).map(a => Req(a, packetBytes, id = 5)) ++
      Seq(0x4804L, 0x6000L, errBase, 0x6004L).map(a => Req(a, 4))
    val writes = Seq(0x7000L, errBase).map(a => packetWrite(a, strbMask)) ++
      Seq(0x7004L, 0x7800L, errBase, 0x7804L).map(a => Req(a, 4, word | (BigInt(0xf) << (8 * packetBytes))))
    simulate(new HiveAxiTlulBridge(tl(busBits))) { dut =>
      reset(dut)
      run(dut, dev, reads, writes)
    }
  }
}
