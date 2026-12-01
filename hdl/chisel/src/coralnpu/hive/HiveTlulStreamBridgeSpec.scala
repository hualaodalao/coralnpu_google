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
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable
import scala.util.Random

class HiveTlulStreamBridgeSpec extends AnyFreeSpec with ChiselSim with Matchers {
  private val rnd = new Random(1)

  private def tl(busBits: Int) = new TLULParameters(dataBits = busBits, addrBits = 40, idBits = 6)

  private case class Op(addr: Long, data: BigInt = 0, strb: BigInt = 0)
  private case class Expect(data: BigInt, err: Boolean)

  private def reset(dut: HiveTlulStreamBridge[_, _]): Unit = {
    dut.io.tl.a.ready.poke(true.B)
    dut.io.tl.d.valid.poke(false.B)
    dut.io.tl.d.bits.source.poke(0.U)
    dut.io.tl.d.bits.data.poke(0.U)
    dut.io.tl.d.bits.error.poke(false.B)
    dut.io.req.valid.poke(false.B)
    dut.io.rsp.ready.poke(true.B)
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
  }

  /** Sends `ops` and checks every response against the order they were accepted in. The
    * bus stays silent for the first `stallCycles`, during which at most `depth` are accepted.
    */
  private def run(
      dut: HiveTlulStreamBridge[_, _],
      isWrite: Boolean,
      dsaBits: Int,
      depth: Int,
      dev: HiveTlulDeviceModel,
      ops: Seq[Op],
      stallCycles: Int = 0
  ): Unit = {
    val dsaBytes = dsaBits / 8
    val nBeats   = math.max(dsaBytes / dev.busBytes, 1)
    val pending  = mutable.ArrayBuffer(ops: _*)
    val expected = mutable.ArrayBuffer[Expect]()
    dev.stalled = stallCycles > 0
    var cycles = 0
    val limit  = stallCycles + ops.size * 64 + 64
    while ((pending.nonEmpty || expected.nonEmpty) && cycles < limit) {
      dev.capture(dut.io.tl)
      val rspValid = dut.io.rsp.valid.peek().litToBoolean
      if (rspValid) {
        withClue(s"unexpected response in cycle $cycles: ") { expected should not be 'empty }
        val rspErr = if (isWrite) dut.io.rsp.bits.asInstanceOf[HiveWrRspPayload].err
                     else dut.io.rsp.bits.asInstanceOf[HiveRdRspPayload].err
        withClue(s"response ${ops.size - expected.size} in cycle $cycles: ") {
          rspErr.peek().litToBoolean shouldBe expected.head.err
          if (!isWrite) {
            dut.io.rsp.bits.asInstanceOf[HiveRdRspPayload].data.peek().litValue shouldBe expected.head.data
          }
        }
      }
      val take = rnd.nextInt(4) != 0
      dut.io.rsp.ready.poke(take.B)
      if (rspValid && take) expected.remove(0)
      dut.io.req.valid.poke((pending.nonEmpty && (cycles < stallCycles || rnd.nextBoolean())).B)
      if (pending.nonEmpty) {
        if (isWrite) {
          val r = dut.io.req.bits.asInstanceOf[HiveWrReqPayload]
          r.addr.poke(pending.head.addr.U)
          r.data.poke(pending.head.data.U)
          r.strb.poke(pending.head.strb.U)
        } else {
          dut.io.req.bits.asInstanceOf[HiveRdReqPayload].addr.poke(pending.head.addr.U)
        }
      }
      val accept = dut.io.req.valid.peek().litToBoolean && dut.io.req.ready.peek().litToBoolean
      if (accept) {
        val op = pending.remove(0)
        val aligned = op.addr % dsaBytes == 0
        val err = !aligned || (0 until nBeats).exists(i => dev.errorAt(op.addr + i * dev.busBytes))
        expected += Expect(if (aligned) dev.block(op.addr, dsaBytes) else BigInt(0), err)
      }
      if (cycles + 1 == stallCycles) {
        withClue("requests outstanding while the bus is silent: ") {
          expected.size shouldBe math.min(depth, ops.size)
        }
        dev.stalled = false
        dev.releaseAll()
      }
      cycles += 1
      dev.cycle = cycles
      dev.drive(dut.io.tl)
      dut.clock.step()
    }
    withClue(s"not finished within $limit cycles: ") { cycles should be < limit }
    dev.violations shouldBe 'empty
    dev.aCount shouldBe ops.count(_.addr % dsaBytes == 0) * nBeats
  }

  private def pattern(k: Int, bits: Int): BigInt =
    BigInt(1, Array.tabulate(bits / 8)(i => (k * 61 + i * 29 + 7).toByte))

  /** Highest-addressed region the DSA address width can name, to see it reach the bus. */
  private def highAddr(addrBits: Int): Long = (1L << addrBits) - 0x10000L

  /** Byte lane of request k within a bus beat: 0 for beat-wide data, otherwise every lane
    * the data width allows.
    */
  private def laneOffset(k: Int, dsaBytes: Int, busBytes: Int): Long =
    if (dsaBytes >= busBytes) 0L else ((k * 5) % busBytes / dsaBytes).toLong * dsaBytes

  private val widths = for { dsa <- Seq(8, 32, 256); bus <- Seq(128, 256) } yield (dsa, bus)

  "read bridges return the addressed bytes for every width pairing" in widths.foreach { case (dsa, bus) =>
    val dsaBytes = dsa / 8
    val dev = new HiveTlulDeviceModel(bus / 8, _ => false, rnd)
    val addrBits = if (dsa == 256) 32 else 40
    val ops = (0 until 12).map { k =>
      val addr = highAddr(addrBits) + k * dsaBytes + laneOffset(k, dsaBytes, bus / 8)
      dev.store(addr, dsaBytes)
      Op(addr)
    }
    simulate(HiveTlulStreamBridge.read(addrBits, dsa, tl(bus))) { dut =>
      reset(dut)
      run(dut, isWrite = false, dsa, depth = 4, dev, ops)
    }
  }

  "write bridges change only the bytes selected by strb" in widths.foreach { case (dsa, bus) =>
    val dsaBytes = dsa / 8
    val dev = new HiveTlulDeviceModel(bus / 8, _ => false, rnd)
    val ref = mutable.Map[Long, Int]()
    val ops = (0 until 12).map { k =>
      val addr = highAddr(40) + k * dsaBytes + laneOffset(k, dsaBytes, bus / 8)
      val data = pattern(k, dsa)
      val strb = if (k % 3 == 0) (BigInt(1) << dsaBytes) - 1 else BigInt(rnd.nextInt(1 << dsaBytes))
      (0 until dsaBytes).foreach(i => if (strb.testBit(i)) ref(addr + i) = ((data >> (8 * i)) & 0xff).toInt)
      Op(addr, data, strb)
    }
    simulate(HiveTlulStreamBridge.write(40, dsa, tl(bus))) { dut =>
      reset(dut)
      run(dut, isWrite = true, dsa, depth = 4, dev, ops)
      withClue(s"($dsa on $bus) memory: ") {
        dev.memory.filter(_._2 != 0) shouldBe ref.toMap.filter(_._2 != 0)
      }
    }
  }

  private def checkOutOfOrder(isWrite: Boolean): Unit = {
    val dev = new HiveTlulDeviceModel(16, _ => false, rnd)
    dev.lastFirst = true
    val ops = (0 until 24).map(k => Op(0x3000L + k * 32, pattern(k, 256), BigInt(1) << 32))
    if (!isWrite) ops.foreach(op => dev.store(op.addr, 32))
    val body = (dut: HiveTlulStreamBridge[_, _]) => { reset(dut); run(dut, isWrite, 256, depth = 4, dev, ops) }
    if (isWrite) simulate(HiveTlulStreamBridge.write(32, 256, tl(128)))(body)
    else simulate(HiveTlulStreamBridge.read(32, 256, tl(128)))(body)
  }

  "responses keep the request order when the bus answers out of order" in {
    checkOutOfOrder(isWrite = true)
    checkOutOfOrder(isWrite = false)
  }

  "a bus error or an unaligned address is reported on its own response only" in {
    val dev = new HiveTlulDeviceModel(16, a => a >= 0x5000L && a < 0x5020L, rnd)
    val ops = Seq(0x4800L, 0x5000L, 0x4804L, 0x4800L).zipWithIndex.map { case (a, k) =>
      Op(a, pattern(k, 256), BigInt(1) << 32)
    }
    simulate(HiveTlulStreamBridge.write(40, 256, tl(128))) { dut =>
      reset(dut)
      run(dut, isWrite = true, 256, depth = 4, dev, ops)
    }
  }

  "requests are accepted only while a slot is free" in {
    val dev = new HiveTlulDeviceModel(32, _ => false, rnd)
    val ops = (0 until 5).map(k => Op(0x6000L + k * 4))
    (0 until 5).foreach(k => dev.store(0x6000L + k * 4, 4))
    simulate(HiveTlulStreamBridge.read(32, 32, tl(256), depth = 2)) { dut =>
      reset(dut)
      run(dut, isWrite = false, 32, depth = 2, dev, ops, stallCycles = 6)
    }
  }
}
