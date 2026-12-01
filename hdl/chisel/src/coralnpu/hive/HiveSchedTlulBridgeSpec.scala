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

class HiveSchedTlulBridgeSpec extends AnyFreeSpec with ChiselSim with Matchers {
  import HiveMemOp._

  private val rnd      = new Random(3)
  private val wordMask = (BigInt(1) << 32) - 1
  private val depth   = 8
  private val allOps  = Seq(Read, AtomicAdd, AtomicClr, AtomicSet)

  private def tl(busBits: Int) = new TLULParameters(dataBits = busBits, addrBits = 40, idBits = 6)

  private case class Op(op: HiveMemOp.Type, addr: Long, operand: BigInt = 0)
  private case class Expect(data: BigInt, err: Boolean)

  private def reset(dut: HiveSchedTlulBridge): Unit = {
    dut.io.tl.a.ready.poke(true.B)
    dut.io.tl.d.valid.poke(false.B)
    dut.io.tl.d.bits.source.poke(0.U)
    dut.io.tl.d.bits.data.poke(0.U)
    dut.io.tl.d.bits.error.poke(false.B)
    dut.io.sched.req.valid.poke(false.B)
    dut.io.sched.rsp.ready.poke(true.B)
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
  }

  /** Word model of the memory: a read returns the stored word, an atomic replaces it and
    * returns the old one.
    */
  private def apply(mem: mutable.Map[Long, BigInt], op: Op): BigInt = {
    val old  = mem.getOrElse(op.addr, BigInt(0))
    val next = op.op match {
      case AtomicAdd => (old + op.operand) & wordMask
      case AtomicClr => old & (op.operand ^ wordMask)
      case AtomicSet => old | op.operand
      case _         => old
    }
    mem(op.addr) = next
    old
  }

  /** Sends `ops` and checks every response against the order they were accepted in. Requests
    * keep coming while the bus stays silent for the first `stallCycles`.
    */
  private def run(
      dut: HiveSchedTlulBridge,
      dev: HiveTlulDeviceModel,
      mem: mutable.Map[Long, BigInt],
      ops: Seq[Op],
      stallCycles: Int = 0
  ): Unit = {
    val pending  = mutable.ArrayBuffer(ops: _*)
    val expected = mutable.ArrayBuffer[Expect]()
    dev.stalled = stallCycles > 0
    var cycles = 0
    var taken  = 0
    val limit  = stallCycles + ops.size * 64 + 64
    while ((pending.nonEmpty || expected.nonEmpty) && cycles < limit) {
      cycles += 1
      dev.cycle = cycles
      // D reaches the response unregistered, so the host looks at a beat only after the device
      // has driven it, and the model samples the handshakes after the host has poked its own.
      dev.drive(dut.io.tl)
      dev.drive(dut.io.tl)
      val rsp      = dut.io.sched.rsp
      val rspValid = rsp.valid.peek().litToBoolean
      if (rspValid) {
        withClue(s"unexpected response in cycle $cycles: ") { expected should not be 'empty }
        val op = ops(taken)
        withClue(s"response $taken in cycle $cycles: ") {
          val e = expected.head
          rsp.bits.error.peek().litToBoolean shouldBe e.err
          if (op.op == Read && !e.err) rsp.bits.data.peek().litValue shouldBe e.data
        }
      }
      val take = rnd.nextInt(4) != 0
      rsp.ready.poke(take.B)
      if (rspValid && take) { expected.remove(0); taken += 1 }
      val req = dut.io.sched.req
      req.valid.poke((pending.nonEmpty && (cycles <= stallCycles || rnd.nextBoolean())).B)
      pending.headOption.foreach { op =>
        req.bits.op.poke(op.op)
        req.bits.address.poke(op.addr.U)
        req.bits.operand.poke(op.operand.U)
      }
      val accept = req.valid.peek().litToBoolean && req.ready.peek().litToBoolean
      if (accept) {
        val op      = pending.remove(0)
        val aligned = op.addr % 4 == 0
        val err     = !aligned || dev.errorAt(op.addr)
        expected += Expect(if (aligned) apply(mem, op) else BigInt(0), err)
      }
      dev.capture(dut.io.tl)
      if (cycles == stallCycles) {
        withClue("requests outstanding while the bus is silent: ") {
          expected.size shouldBe math.min(depth, ops.size)
        }
        dev.stalled = false
        dev.releaseAll()
      }
      dut.clock.step()
    }
    withClue(s"not finished within $limit cycles: ") { cycles should be <= limit }
    dev.violations shouldBe 'empty
    dev.aCount shouldBe ops.count(_.addr % 4 == 0)
  }

  /** Starts every word at the value the device model derives from its address. */
  private def remember(dev: HiveTlulDeviceModel, mem: mutable.Map[Long, BigInt], addr: Long): Unit = {
    dev.store(addr, 4)
    mem(addr) = dev.block(addr, 4)
  }

  private def checkMemory(dev: HiveTlulDeviceModel, mem: mutable.Map[Long, BigInt]): Unit =
    withClue("memory: ") { mem.foreach { case (a, v) => dev.block(a, 4) shouldBe v } }

  private def word = (BigInt(rnd.nextInt(1 << 16)) << 16) | BigInt(rnd.nextInt(1 << 16))

  "reads and atomics reach the bus in order with up to eight outstanding" in Seq(128, 256)
    .foreach { busBits =>
      val dev = new HiveTlulDeviceModel(busBits / 8, _ => false, rnd)
      val mem = mutable.Map[Long, BigInt]()
      // Low words and the top of the 32-bit space, on every byte lane the bus has.
      val addrs = (0 until 24).map(k =>
        if (k % 2 == 0) 0x1000L + k * 4 else 0x100000000L - 0x40L + (k / 2) * 4
      )
      addrs.foreach(remember(dev, mem, _))
      val ops = addrs.map(a => Op(allOps(rnd.nextInt(4)), a, word))
      simulate(new HiveSchedTlulBridge(tl(busBits))) { dut =>
        reset(dut)
        run(dut, dev, mem, ops, stallCycles = 12)
        checkMemory(dev, mem)
      }
    }

  "a port that only polls carries Get alone" in {
    val dev = new HiveTlulDeviceModel(16, _ => false, rnd)
    val mem = mutable.Map[Long, BigInt]()
    val ops = (0 until 16).map(k => Op(Read, 0x2000L + k * 8))
    ops.foreach(op => remember(dev, mem, op.addr))
    simulate(new HiveSchedTlulBridge(tl(128))) { dut =>
      reset(dut)
      run(dut, dev, mem, ops)
      dev.kinds shouldBe Set(4)
      checkMemory(dev, mem)
    }
  }

  "a bus error is reported on its own response only" in {
    val dev = new HiveTlulDeviceModel(32, a => a >= 0x5000L && a < 0x5010L, rnd)
    val mem = mutable.Map[Long, BigInt]()
    val ops = Seq(0x4800L, 0x5000L, 0x5004L, 0x5008L, 0x4804L, 0x5000L, 0x4800L).zipWithIndex.map {
      case (a, k) => Op(allOps(k % allOps.size), a, word)
    }
    ops.foreach(op => remember(dev, mem, op.addr))
    simulate(new HiveSchedTlulBridge(tl(256))) { dut =>
      reset(dut)
      run(dut, dev, mem, ops)
      checkMemory(dev, mem)
    }
  }

  "an unaligned address is answered without a bus transaction" in {
    val dev = new HiveTlulDeviceModel(16, _ => false, rnd)
    val mem = mutable.Map[Long, BigInt]()
    val aligned = (0 until 6).map(k => 0x6000L + k * 4)
    aligned.foreach(remember(dev, mem, _))
    val ops = aligned.flatMap { a =>
      Seq(Op(AtomicSet, a, word), Op(Read, a + 2), Op(AtomicAdd, a, word), Op(Read, a + 1), Op(Read, a))
    }
    simulate(new HiveSchedTlulBridge(tl(128))) { dut =>
      reset(dut)
      run(dut, dev, mem, ops)
      checkMemory(dev, mem)
    }
  }
}
