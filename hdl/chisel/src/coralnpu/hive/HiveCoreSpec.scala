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

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import coralnpu.Parameters
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable

class HiveCoreSpec extends AnyFreeSpec with ChiselSim with Matchers {
  import HiveDsa.lanes

  private val gemmEp    = 0x0L << 30
  private val dmaEp     = 0x1L << 30
  private val schedEp   = 0x3L << 30
  private val gemmValue = 0x12345678L
  private val dmaValue  = 0xdeadbeefL
  private val gemmBase  = 0x1000L
  private val dmaBase   = 0x2000L
  private val ringCap   = 16L
  private val beatBytes = HiveDsa.memDataBits / 8

  private def qwr1(ep: Long, regAddr: Int, rs1: Int): Long =
    ep | (regAddr.toLong << 20) | (rs1.toLong << 15) | (1L << 12) | 0x0bL

  private def qrd(ep: Long, regAddr: Int, rd: Int): Long =
    ep | (regAddr.toLong << 20) | (2L << 12) | (rd.toLong << 7) | 0x0bL

  private case class Outcome(accepted: Boolean, trap: Option[(BigInt, BigInt, Int)])

  /** The system memory behind Queen's memory port: every address is readable, and a write beat
    * lands on the byte lanes its strobe names. One burst is answered after it was taken.
    */
  private final class Mem(dut: HiveCore) {
    private val bytes = mutable.Map.empty[Long, Int]
    private var addrQ = Vector.empty[(Long, Int, BigInt)]
    private var dataQ = Vector.empty[(BigInt, BigInt)]
    private var bQ    = Vector.empty[BigInt]
    private var rQ    = Vector.empty[(BigInt, BigInt)]
    var reads         = 0
    var writes        = 0

    private val m = dut.io.memAxi

    def read(addr: Long, n: Int): BigInt =
      (0 until n).foldLeft(BigInt(0))((acc, i) => acc | (BigInt(bytes.getOrElse(addr + i, 0)) << (8 * i)))

    private def beat(addr: Long) = read(addr, beatBytes)

    def tick(): Unit = {
      m.ar.ready.poke(true.B)
      m.aw.ready.poke(true.B)
      m.w.ready.poke(true.B)
      m.r.valid.poke(rQ.nonEmpty.B)
      m.r.payload.data.poke(rQ.headOption.map(_._2).getOrElse(BigInt(0)).U)
      m.r.payload.id.poke(rQ.headOption.map(_._1).getOrElse(BigInt(0)).U)
      m.r.payload.last.poke(true.B)
      m.r.payload.resp.poke(0.U)
      m.b.valid.poke(bQ.nonEmpty.B)
      m.b.payload.id.poke(bQ.headOption.getOrElse(BigInt(0)).U)
      m.b.payload.resp.poke(0.U)
      // What Queen offers in this cycle is sampled before the edge that takes it.
      val rTaken = m.r.valid.peek().litToBoolean && m.r.ready.peek().litToBoolean
      val bTaken = m.b.valid.peek().litToBoolean && m.b.ready.peek().litToBoolean
      val arSent = m.ar.valid.peek().litToBoolean
      val arAddr = m.ar.payload.addr.peek().litValue.toLong
      val arId   = m.ar.payload.id.peek().litValue
      val awSent = m.aw.valid.peek().litToBoolean
      val awAddr = m.aw.payload.addr.peek().litValue.toLong
      val awId   = m.aw.payload.id.peek().litValue
      val wSent  = m.w.valid.peek().litToBoolean
      val wData  = m.w.payload.data.peek().litValue
      val wStrb  = m.w.payload.strb.peek().litValue
      dut.clock.step()
      if (rTaken) rQ = rQ.drop(1)
      if (bTaken) bQ = bQ.drop(1)
      if (arSent) {
        reads += 1
        rQ = rQ :+ ((arId, beat(arAddr)))
      }
      if (awSent) addrQ = addrQ :+ ((awAddr, 0, awId))
      if (wSent) dataQ = dataQ :+ ((wData, wStrb))
      while (addrQ.nonEmpty && dataQ.nonEmpty) {
        val (addr, _, id) = addrQ.head
        val (data, strb)  = dataQ.head
        writes += 1
        (0 until beatBytes).foreach(i =>
          if (strb.testBit(i)) bytes(addr + i) = ((data >> (8 * i)) & 0xff).toInt
        )
        addrQ = addrQ.drop(1)
        dataQ = dataQ.drop(1)
        bQ = bQ :+ id
      }
    }
  }

  private def waitFor(dut: HiveCore, mem: Mem, where: String = "")(cond: => Boolean, maxCycles: Int = 400): Unit = {
    var n = 0
    while (!cond && n < maxCycles) { mem.tick(); n += 1 }
    withClue(s"$where not reached within $maxCycles cycles (trap=${dut.io.trap.valid.peek().litToBoolean} " +
      s"fault=${dut.io.fault.valid.peek().litToBoolean} asyncRd=${dut.io.asyncRd.valid.peek().litToBoolean} " +
      s"mem reads=${mem.reads} writes=${mem.writes}): ") { cond shouldBe true }
  }

  // No RUN is issued in these tests, so the devices never touch memory.
  private def bringUp(dut: HiveCore): Mem = {
    Seq(dut.io.gemmA, dut.io.gemmB, dut.io.gemmScaleA, dut.io.gemmScaleB).foreach { s =>
      s.req.ready.poke(false.B)
      s.rsp.valid.poke(false.B)
      s.rsp.payload.data.poke(0.U)
      s.rsp.payload.err.poke(false.B)
    }
    Seq(dut.io.gemmC, dut.io.gemmCScale).foreach { s =>
      s.req.ready.poke(false.B)
      s.rsp.valid.poke(false.B)
      s.rsp.payload.err.poke(false.B)
    }
    for (i <- 0 until HiveDsa.dmaPorts) {
      val rd = dut.io.dmaRd(i)
      rd.req.ready.poke(false.B)
      rd.rsp.valid.poke(false.B)
      rd.rsp.payload.data.poke(0.U)
      rd.rsp.payload.sof.poke(false.B)
      rd.rsp.payload.eof.poke(false.B)
      rd.rsp.payload.err.poke(false.B)
      val wr = dut.io.dmaWr(i)
      wr.req.ready.poke(false.B)
      wr.rsp.valid.poke(false.B)
      wr.rsp.payload.err.poke(false.B)
    }
    val mem = new Mem(dut)

    dut.io.inst.foreach(_.valid.poke(false.B))
    dut.io.regRead.foreach(_.valid.poke(false.B))
    dut.io.asyncRd.ready.poke(true.B)
    dut.io.flushReq.poke(false.B)
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
    waitFor(dut, mem)(dut.io.idle.peek().litToBoolean)
    dut.io.irq.expect(false.B)
    dut.io.fault.valid.expect(false.B)
    mem
  }

  /** Queen keeps the queues closed until software has written their base and capacity. */
  private def configureQueues(dut: HiveCore, mem: Mem): Unit = {
    Seq((0x70, gemmBase), (0x71, dmaBase), (0x72, ringCap), (0x73, ringCap)).foreach { case (a, v) =>
      val o = offer(dut, mem, 0, 0x10L + a, qwr1(schedEp, a, rs1 = 5), rs1 = v)
      o.accepted shouldBe true
      o.trap shouldBe None
    }
    waitFor(dut, mem, "idle after the queue setup")(dut.io.idle.peek().litToBoolean)
    dut.io.fault.valid.expect(false.B)
  }

  private def expectNoMemRequest(dut: HiveCore): Unit = {
    val valids =
      Seq(dut.io.gemmA, dut.io.gemmB, dut.io.gemmScaleA, dut.io.gemmScaleB).map(_.req.valid) ++
        Seq(dut.io.gemmC, dut.io.gemmCScale).map(_.req.valid)
    valids.foreach(_.expect(false.B))
    for (i <- 0 until HiveDsa.dmaPorts) {
      dut.io.dmaRd(i).req.valid.expect(false.B)
      dut.io.dmaWr(i).req.valid.expect(false.B)
    }
    dut.io.memAxi.ar.valid.expect(false.B)
    dut.io.memAxi.aw.valid.expect(false.B)
    dut.io.memAxi.w.valid.expect(false.B)
  }

  /** Presents one instruction on `lane` until Queen takes it or traps, for `maxCycles` at most,
    * and returns what Queen did. The operands follow the cycle after the lane fires.
    */
  private def offer(
      dut: HiveCore,
      mem: Mem,
      lane: Int,
      pc: Long,
      inst: Long,
      rs1: Long = 0,
      rs2: Long = 0,
      maxCycles: Int = 400,
      mustBeTaken: Boolean = true
  ): Outcome = {
    for (i <- 0 until lanes) dut.io.inst(i).valid.poke(false.B)
    dut.io.regRead.foreach(_.valid.poke(false.B))
    dut.io.inst(lane).valid.poke(true.B)
    dut.io.inst(lane).bits.pc.poke(pc.U)
    dut.io.inst(lane).bits.inst.poke(inst.U)
    var accepted = false
    var trap     = Option.empty[(BigInt, BigInt, Int)]
    var n        = 0
    while (!accepted && trap.isEmpty && n < maxCycles) {
      accepted = dut.io.inst(lane).ready.peek().litToBoolean
      trap = if (dut.io.trap.valid.peek().litToBoolean) {
        Some((dut.io.trap.bits.pc.peek().litValue,
              dut.io.trap.bits.inst.peek().litValue,
              dut.io.trap.bits.cause.peek().litValue.toInt))
      } else None
      mem.tick()
      n += 1
    }
    if (mustBeTaken) withClue(s"not taken within $maxCycles cycles: ") {
      accepted || trap.nonEmpty shouldBe true
    }
    for (i <- 0 until lanes) {
      val hit = accepted && i == lane
      dut.io.inst(i).valid.poke(false.B)
      dut.io.regRead(2 * i).valid.poke(hit.B)
      dut.io.regRead(2 * i).bits.poke(rs1.U)
      dut.io.regRead(2 * i + 1).valid.poke(hit.B)
      dut.io.regRead(2 * i + 1).bits.poke(rs2.U)
    }
    mem.tick()
    dut.io.regRead.foreach(_.valid.poke(false.B))
    Outcome(accepted, trap)
  }

  private def writeAndReadBack(dut: HiveCore, mem: Mem, ep: Long, regAddr: Int, value: Long, rd: Int): Unit = {
    val wr = offer(dut, mem, 0, 0x100L, qwr1(ep, regAddr, rs1 = 5), rs1 = value)
    wr.accepted shouldBe true
    wr.trap shouldBe None
    val r = offer(dut, mem, 0, 0x104L, qrd(ep, regAddr, rd))
    r.accepted shouldBe true
    r.trap shouldBe None
    waitFor(dut, mem, "answer of the QRD")(dut.io.asyncRd.valid.peek().litToBoolean)
    dut.io.asyncRd.bits.addr.expect(rd)
    dut.io.asyncRd.bits.data.expect(value)
    mem.tick()
    dut.io.asyncRd.valid.expect(false.B)
    waitFor(dut, mem, s"idle after the read of $regAddr")(dut.io.idle.peek().litToBoolean)
  }

  "HiveCore" - {
    "a GEMM instruction is not taken before the queue is configured" in {
      simulate(new HiveCore(new Parameters)) { dut =>
        val mem = bringUp(dut)
        val out = offer(dut, mem, 0, 0x100L, qwr1(gemmEp, 0, rs1 = 5), rs1 = gemmValue, maxCycles = 1, mustBeTaken = false)
        out.accepted shouldBe false
        out.trap shouldBe None
        waitFor(dut, mem)(dut.io.idle.peek().litToBoolean)
        mem.reads shouldBe 0
        mem.writes shouldBe 0
        expectNoMemRequest(dut)

        configureQueues(dut, mem)
        writeAndReadBack(dut, mem, gemmEp, 0, gemmValue, 7)
        withClue("queue traffic on Queen's memory port: ") {
          mem.reads should be > 0
          mem.writes should be > 0
        }
        expectNoMemRequest(dut)
      }
    }

    "QWR1 then QRD round-trips through the GEMM and DMA endpoints" in {
      simulate(new HiveCore(new Parameters)) { dut =>
        val mem = bringUp(dut)
        configureQueues(dut, mem)
        writeAndReadBack(dut, mem, gemmEp, 0, gemmValue, 7)
        writeAndReadBack(dut, mem, dmaEp, 0, dmaValue, 9)
        expectNoMemRequest(dut)
      }
    }

    "an illegal instruction is reported on trap and leaves endpoint state intact" in {
      simulate(new HiveCore(new Parameters)) { dut =>
        val mem = bringUp(dut)
        configureQueues(dut, mem)
        writeAndReadBack(dut, mem, gemmEp, 0, gemmValue, 7)

        val inst = gemmEp | (7L << 12) | 0x0bL
        val out = offer(dut, mem, 1, 0x200L, inst)
        out.accepted shouldBe false
        out.trap shouldBe Some((BigInt(0x200L), BigInt(inst), HiveTrapCause.funct3))
        dut.io.trap.valid.expect(false.B)
        waitFor(dut, mem)(dut.io.idle.peek().litToBoolean)
        dut.io.asyncRd.valid.expect(false.B)
        dut.io.fault.valid.expect(false.B)

        writeAndReadBack(dut, mem, gemmEp, 0, gemmValue, 7)
        expectNoMemRequest(dut)
      }
    }

    "flushReq is acknowledged and released by both devices" in {
      simulate(new HiveCore(new Parameters)) { dut =>
        val mem = bringUp(dut)
        configureQueues(dut, mem)
        dut.io.flushReq.poke(true.B)
        waitFor(dut, mem)(dut.io.flushAck.peek().litToBoolean)
        dut.io.flushAck.expect(true.B)
        mem.tick()
        dut.io.flushAck.expect(true.B)
        dut.io.flushReq.poke(false.B)
        mem.tick()
        dut.io.flushAck.expect(false.B)
        waitFor(dut, mem)(dut.io.idle.peek().litToBoolean)
        expectNoMemRequest(dut)
      }
    }
  }
}
