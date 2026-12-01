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

class HiveCoreSpec extends AnyFreeSpec with ChiselSim with Matchers {
  import HiveDsa.lanes

  private val gemmEp = 0x0L << 30
  private val dmaEp  = 0x1L << 30
  private val gemmValue = 0x12345678L
  private val dmaValue  = 0xdeadbeefL

  private def qwr1(ep: Long, regAddr: Int, rs1: Int): Long =
    ep | (regAddr.toLong << 20) | (rs1.toLong << 15) | (1L << 12) | 0x0bL

  private def qrd(ep: Long, regAddr: Int, rd: Int): Long =
    ep | (regAddr.toLong << 20) | (2L << 12) | (rd.toLong << 7) | 0x0bL

  private case class Outcome(accepted: Boolean, trap: Option[(BigInt, BigInt, Int)])

  private def waitFor(dut: HiveCore)(cond: => Boolean, maxCycles: Int = 400): Unit = {
    var n = 0
    while (!cond && n < maxCycles) { dut.clock.step(); n += 1 }
    withClue(s"not reached within $maxCycles cycles: ") { cond shouldBe true }
  }

  // No RUN is issued in these tests, so the devices never touch memory.
  private def bringUp(dut: HiveCore): Unit = {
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
    dut.io.sched.req.ready.poke(false.B)
    dut.io.sched.rsp.valid.poke(false.B)

    dut.io.inst.foreach(_.valid.poke(false.B))
    dut.io.regRead.foreach(_.valid.poke(false.B))
    dut.io.asyncRd.ready.poke(true.B)
    dut.io.flushReq.poke(false.B)
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
    waitFor(dut)(dut.io.idle.peek().litToBoolean)
    dut.io.irq.expect(false.B)
    dut.io.fault.valid.expect(false.B)
  }

  private def expectNoMemRequest(dut: HiveCore): Unit = {
    val valids =
      Seq(dut.io.gemmA, dut.io.gemmB, dut.io.gemmScaleA, dut.io.gemmScaleB).map(_.req.valid) ++
        Seq(dut.io.gemmC, dut.io.gemmCScale).map(_.req.valid) :+ dut.io.sched.req.valid
    valids.foreach(_.expect(false.B))
    for (i <- 0 until HiveDsa.dmaPorts) {
      dut.io.dmaRd(i).req.valid.expect(false.B)
      dut.io.dmaWr(i).req.valid.expect(false.B)
    }
  }

  /** Presents one instruction on `lane` for a cycle and returns what Queen did with it. */
  private def offer(
    dut: HiveCore, lane: Int, pc: Long, inst: Long, rs1: Long = 0, rs2: Long = 0): Outcome = {
    for (i <- 0 until lanes) dut.io.inst(i).valid.poke(false.B)
    dut.io.inst(lane).valid.poke(true.B)
    dut.io.inst(lane).bits.pc.poke(pc.U)
    dut.io.inst(lane).bits.inst.poke(inst.U)
    val accepted = dut.io.inst(lane).ready.peek().litToBoolean
    val trap = if (dut.io.trap.valid.peek().litToBoolean) {
      Some((dut.io.trap.bits.pc.peek().litValue,
            dut.io.trap.bits.inst.peek().litValue,
            dut.io.trap.bits.cause.peek().litValue.toInt))
    } else None
    dut.clock.step()
    // Operands are returned the cycle after fire, paired with the lanes that fired.
    for (i <- 0 until lanes) {
      val hit = accepted && i == lane
      dut.io.inst(i).valid.poke(false.B)
      dut.io.regRead(2 * i).valid.poke(hit.B)
      dut.io.regRead(2 * i).bits.poke(rs1.U)
      dut.io.regRead(2 * i + 1).valid.poke(hit.B)
      dut.io.regRead(2 * i + 1).bits.poke(rs2.U)
    }
    Outcome(accepted, trap)
  }

  private def writeAndReadBack(dut: HiveCore, ep: Long, regAddr: Int, value: Long, rd: Int): Unit = {
    val wr = offer(dut, 0, 0x100L, qwr1(ep, regAddr, rs1 = 5), rs1 = value)
    wr.accepted shouldBe true
    wr.trap shouldBe None
    val r = offer(dut, 0, 0x104L, qrd(ep, regAddr, rd))
    r.accepted shouldBe true
    r.trap shouldBe None
    waitFor(dut)(dut.io.asyncRd.valid.peek().litToBoolean)
    dut.io.asyncRd.bits.addr.expect(rd)
    dut.io.asyncRd.bits.data.expect(value)
    dut.clock.step()
    dut.io.asyncRd.valid.expect(false.B)
    waitFor(dut)(dut.io.idle.peek().litToBoolean)
  }

  "HiveCore" - {
    "QWR1 then QRD round-trips through the GEMM and DMA endpoints" in {
      simulate(new HiveCore(new Parameters)) { dut =>
        bringUp(dut)
        writeAndReadBack(dut, gemmEp, 0, gemmValue, 7)
        writeAndReadBack(dut, dmaEp, 0, dmaValue, 9)
        expectNoMemRequest(dut)
      }
    }

    "an illegal instruction is reported on trap and leaves endpoint state intact" in {
      simulate(new HiveCore(new Parameters)) { dut =>
        bringUp(dut)
        writeAndReadBack(dut, gemmEp, 0, gemmValue, 7)

        val inst = gemmEp | (7L << 12) | 0x0bL
        val out = offer(dut, 1, 0x200L, inst)
        out.trap shouldBe Some((BigInt(0x200L), BigInt(inst), HiveTrapCause.funct3))
        dut.io.trap.valid.expect(false.B)
        for (_ <- 0 until 8) dut.clock.step()
        dut.io.asyncRd.valid.expect(false.B)

        writeAndReadBack(dut, gemmEp, 0, gemmValue, 7)
        expectNoMemRequest(dut)
      }
    }

    "flushReq is acknowledged and released by both devices" in {
      simulate(new HiveCore(new Parameters)) { dut =>
        bringUp(dut)
        dut.io.flushReq.poke(true.B)
        waitFor(dut)(dut.io.flushAck.peek().litToBoolean)
        dut.io.flushAck.expect(true.B)
        dut.clock.step()
        dut.io.flushAck.expect(true.B)
        dut.io.flushReq.poke(false.B)
        dut.clock.step()
        dut.io.flushAck.expect(false.B)
        waitFor(dut)(dut.io.idle.peek().litToBoolean)
        expectNoMemRequest(dut)
      }
    }
  }
}
