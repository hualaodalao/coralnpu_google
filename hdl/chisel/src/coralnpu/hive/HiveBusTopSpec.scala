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
import scala.util.Random

class HiveBusTopSpec extends AnyFreeSpec with ChiselSim with Matchers {
  import HiveBusTop._

  private val rnd       = new Random(7)
  private val beatBytes = HiveDsa.dmaDataBits / 8
  private val maxBurst  = 64
  private val top       = 1L << 40

  private def params(busBits: Int) = {
    val p = new Parameters
    p.lsuDataBits = busBits
    p.hive.enable = true
    p
  }

  private def pattern(k: Long, bits: Int): BigInt =
    BigInt(1, Array.tabulate(bits / 8)(i => ((k * 61 + i * 29 + 7) & 0xff).toByte))

  private def accessBytes(dataBytes: Int, busBytes: Int) = math.max(dataBytes / busBytes, 1) * busBytes

  private def reset(dut: HiveBusTop, idle: () => Unit): Unit = {
    for (i <- 0 until ports) {
      val tl = dut.io.tlul(i)
      tl.a.ready.poke(true.B)
      tl.d.valid.poke(false.B)
      tl.d.bits.source.poke(0.U)
      tl.d.bits.data.poke(0.U)
      tl.d.bits.error.poke(false.B)
    }
    idle()
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
  }

  private def idleStreams(dut: HiveBusTop): Unit = {
    def idle(req: HiveChan[_ <: Data], rsp: HiveChan[_ <: Data]): Unit = {
      req.valid.poke(false.B)
      rsp.ready.poke(true.B)
    }
    Seq(dut.io.gemmA, dut.io.gemmB, dut.io.gemmScaleA, dut.io.gemmScaleB).foreach(s => idle(s.req, s.rsp))
    Seq(dut.io.gemmC, dut.io.gemmCScale).foreach(s => idle(s.req, s.rsp))
    for (i <- 0 until HiveDsa.dmaPorts) {
      idle(dut.io.dmaRd(i).req, dut.io.dmaRd(i).rsp)
      idle(dut.io.dmaWr(i).req, dut.io.dmaWr(i).rsp)
    }
    dut.io.memAxi.ar.valid.poke(false.B)
    dut.io.memAxi.aw.valid.poke(false.B)
    dut.io.memAxi.w.valid.poke(false.B)
    dut.io.memAxi.r.ready.poke(true.B)
    dut.io.memAxi.b.ready.poke(true.B)
  }

  /** One poll read and one atomic write on Queen's memory port, the way Queen issues them. */
  private def driveMem(
      m: HiveMemAxi,
      addr: Long,
      dev: HiveTlulDeviceModel,
      done: () => Unit
  ): () => Unit = {
    var arSent = false
    var gotR  = false
    var awSent  = false
    var wSent   = false
    var gotB    = false
    () => {
      // The write response needs a bus answer after the data beat, so it cannot come before it.
      val bDue = wSent
      m.ar.payload.addr.poke(addr.U)
      m.ar.payload.id.poke(0.U)
      m.ar.payload.len.poke(0.U)
      m.ar.payload.size.poke(2.U)
      m.ar.payload.burst.poke(1.U)
      m.aw.payload.addr.poke(addr.U)
      m.aw.payload.id.poke(1.U)
      m.aw.payload.len.poke(0.U)
      m.aw.payload.size.poke(2.U)
      m.aw.payload.burst.poke(1.U)
      m.w.payload.data.poke(0x1234567L.U)
      m.w.payload.strb.poke(0xfL.U)
      m.w.payload.last.poke(true.B)
      m.ar.valid.poke(!arSent)
      m.aw.valid.poke(gotR && !awSent)
      m.w.valid.poke(awSent && !wSent)
      if (m.ar.valid.peek().litToBoolean) withClue("read address: ") {
        m.ar.ready.peek().litToBoolean shouldBe true
        arSent = true
      }
      if (m.r.valid.peek().litToBoolean) {
        withClue("poll read: ") {
          m.r.payload.data.peek().litValue shouldBe dev.block(addr, 4)
          m.r.payload.resp.peek().litValue shouldBe 0
        }
        gotR = true
      }
      if (m.aw.valid.peek().litToBoolean) withClue("write address: ") {
        m.aw.ready.peek().litToBoolean shouldBe true
        awSent = true
      }
      if (m.w.valid.peek().litToBoolean) withClue("write data: ") {
        m.w.ready.peek().litToBoolean shouldBe true
        wSent = true
      }
      if (m.b.valid.peek().litToBoolean) {
        m.b.payload.resp.peek().litValue shouldBe 0
        gotB = true
        done()
      }
      withClue("write response before the data beat: ") { (!gotB || bDue) shouldBe true }
    }
  }

  private def hex(a: Long) = java.lang.Long.toHexString(a)

  private case class RdBurst(addr: Long, len: Int)
  private case class WrBurst(addr: Long, len: Int, strb: Vector[BigInt])

  /** Drives one ForagerBee port the way the engine does: one read burst at a time, and the
    * beats of the next write burst only after the response of the previous one. Reads come
    * from `rdDev` and writes land in `wrDev`, the two devices of the port.
    */
  private final class FbMaster(
    rd: HiveBurstRdStream,
    wr: HiveBurstWrStream,
    rdDev: HiveTlulDeviceModel,
    wrDev: HiveTlulDeviceModel
  ) {
    private val rdTodo    = mutable.ArrayBuffer[RdBurst]()
    private val wrTodo    = mutable.ArrayBuffer[WrBurst]()
    private var rdCur: RdBurst = null
    private var rdIdx         = 0
    private var wrCur: WrBurst = null
    private var wrLast: WrBurst = null
    private var wrIdx          = 0
    private var wrWaiting      = false
    private val ref            = mutable.Map[Long, Int]()
    var rdBeats    = 0
    var rdAccesses = 0
    var wrResps    = 0
    var wrAccesses = 0

    def idle = rdTodo.isEmpty && rdCur == null && wrTodo.isEmpty && wrCur == null && !wrWaiting

    private def data(b: WrBurst, i: Int) = pattern((b.addr >> 5) + i, HiveDsa.dmaDataBits)

    private def fails(dev: HiveTlulDeviceModel, addr: Long) = {
      val step = accessBytes(beatBytes, dev.busBytes)
      (0 until beatBytes by step).exists(i => dev.errorAt(addr + i))
    }

    def read(addr: Long, len: Int): Unit = {
      require(len < maxBurst && addr % beatBytes == 0)
      rdDev.store(addr, (len + 1) * beatBytes)
      rdTodo += RdBurst(addr, len)
      rdAccesses += (len + 1) * (beatBytes / rdDev.busBytes max 1)
    }

    def write(addr: Long, len: Int, strb: Int => BigInt): Unit = {
      require(len < maxBurst && addr % beatBytes == 0)
      wrTodo += WrBurst(addr, len, Vector.tabulate(len + 1)(strb))
      wrAccesses += (len + 1) * (beatBytes / wrDev.busBytes max 1)
    }

    def step(): Unit = {
      val req   = rd.req
      val start = rdCur == null && rdTodo.nonEmpty && rnd.nextInt(4) != 0
      req.valid.poke(start.B)
      if (start) {
        req.payload.addr.poke(rdTodo.head.addr.U)
        req.payload.len.poke(rdTodo.head.len.U)
      }
      if (rdCur != null) withClue("a second read burst was accepted: ") { req.ready.peek().litToBoolean shouldBe false }
      if (start && req.ready.peek().litToBoolean) {
        rdCur = rdTodo.remove(0)
        rdIdx = 0
      }

      rd.rsp.ready.poke((rnd.nextInt(4) != 0).B)
      val rsp = rd.rsp
      if (rsp.valid.peek().litToBoolean && rsp.ready.peek().litToBoolean) {
        val b = rdCur
        withClue(s"read beat $rdIdx of the burst at ${hex(b.addr)} (len ${b.len}): ") {
          rsp.payload.sof.peek().litToBoolean shouldBe (rdIdx == 0)
          rsp.payload.eof.peek().litToBoolean shouldBe (rdIdx == b.len)
          rsp.payload.data.peek().litValue shouldBe rdDev.block(b.addr + rdIdx * beatBytes, beatBytes)
          rsp.payload.err.peek().litToBoolean shouldBe fails(rdDev, b.addr + rdIdx * beatBytes)
        }
        rdBeats += 1
        rdIdx += 1
        if (rdIdx == b.len + 1) rdCur = null
      }

      val wq = wr.req
      if (wrCur == null && !wrWaiting && wrTodo.nonEmpty) {
        wrCur = wrTodo.remove(0)
        wrIdx = 0
      }
      val sending = wrCur != null && rnd.nextInt(4) != 0
      wq.valid.poke(sending.B)
      if (wrCur != null) {
        val b = wrCur
        // Like ForagerBee, the master leaves the address undefined after sof.
        wq.payload.addr.poke((if (wrIdx == 0) b.addr else (b.addr ^ 0x7L) & (top - 1)).U)
        wq.payload.len.poke(b.len.U)
        wq.payload.data.poke(data(b, wrIdx).U)
        wq.payload.strb.poke(b.strb(wrIdx).U)
        wq.payload.sof.poke((wrIdx == 0).B)
        wq.payload.eof.poke((wrIdx == b.len).B)
      }
      if (sending && wq.ready.peek().litToBoolean) {
        val b = wrCur
        val d = data(b, wrIdx)
        (0 until beatBytes).foreach(i =>
          if (b.strb(wrIdx).testBit(i)) ref(b.addr + wrIdx * beatBytes + i) = ((d >> (8 * i)) & 0xff).toInt
        )
        if (wrIdx == b.len) {
          wrLast = b
          wrCur = null
          wrWaiting = true
        } else wrIdx += 1
      }

      wr.rsp.ready.poke((rnd.nextInt(4) != 0).B)
      val wresp = wr.rsp
      if (!wrWaiting) withClue("write response before the end of a burst: ") {
        wresp.valid.peek().litToBoolean shouldBe false
      }
      if (wresp.valid.peek().litToBoolean && wresp.ready.peek().litToBoolean) {
        withClue(s"write response of the burst at ${hex(wrLast.addr)} (len ${wrLast.len}): ") {
          wresp.payload.err.peek().litToBoolean shouldBe
            (0 to wrLast.len).exists(i => fails(wrDev, wrLast.addr + i * beatBytes))
        }
        wrResps += 1
        wrWaiting = false
      }
    }

    def checkMemory(): Unit =
      withClue("written bytes: ") {
        wrDev.memory.filter(_._2 != 0) shouldBe ref.toMap.filter(_._2 != 0)
      }
  }

  /** Runs the bus until `settled`, sampling every port each cycle. */
  private def run(
    dut: HiveBusTop,
    devs: Seq[HiveTlulDeviceModel],
    hooks: Seq[() => Unit],
    settled: () => Boolean,
    limit: Int = 20000
  ): Unit = {
    var cycles = 0
    while (!(settled() && devs.forall(_.answered)) && cycles < limit) {
      cycles += 1
      // A device answer of this cycle has to be on D before the host side looks at it; the
      // handshakes are sampled once everybody has poked.
      devs.zipWithIndex.foreach { case (d, i) =>
        d.cycle = cycles
        d.drive(dut.io.tlul(i))
      }
      hooks.foreach(_())
      devs.zipWithIndex.foreach { case (d, i) => d.capture(dut.io.tlul(i)) }
      dut.clock.step()
    }
    withClue(s"not settled within $limit cycles: ") { cycles should be < limit }
    devs.foreach(_.violations shouldBe 'empty)
  }

  private val burstLens = Seq(0, 1, 3, 63, 7, 15, 31)

  "ForagerBee bursts become one access per beat and keep their own boundaries" in Seq(128, 256)
    .foreach { busBits =>
      val errBase = top - 0x28000L
      // The read port of DMA 1 and the write port of DMA 0 answer errors in one 4 KiB window.
      def failsAt(port: Int)(a: Long) =
        (port == dmaRdPort(1) || port == dmaWrPort(0)) && a >= errBase && a < errBase + 0x1000L
      val devs = (0 until ports).map(i => new HiveTlulDeviceModel(busBits / 8, failsAt(i), rnd))
      simulate(new HiveBusTop(params(busBits))) { dut =>
        reset(dut, () => idleStreams(dut))
        val masters = (0 until HiveDsa.dmaPorts).map { i =>
          new FbMaster(dut.io.dmaRd(i), dut.io.dmaWr(i), devs(dmaRdPort(i)), devs(dmaWrPort(i)))
        }
        for (i <- 0 until HiveDsa.dmaPorts; (len, k) <- burstLens.zipWithIndex) {
          val addr = top - 0x40000L + i * 0x10000L + k * 0x800L
          masters(i).read(addr, len)
          masters(i).write(
            addr,
            len,
            b => if (b % 3 == 0) (BigInt(1) << beatBytes) - 1 else BigInt(rnd.nextInt(1 << beatBytes))
          )
        }
        // The failing beat is the third of a five-beat burst, so only that beat carries err.
        masters(1).read(errBase - 2L * beatBytes, 4)
        masters(0).write(errBase - 2L * beatBytes, 4, _ => BigInt(1))

        run(dut, devs, masters.map(m => () => m.step()), () => masters.forall(_.idle))
        withClue(s"($busBits) accesses on port: ") {
          (0 until dmaRdPort(0)).foreach(i => devs(i).aCount shouldBe 0)
          devs(memPort).aCount shouldBe 0
          masters.zipWithIndex.foreach { case (m, i) =>
            devs(dmaRdPort(i)).aCount shouldBe m.rdAccesses
            devs(dmaWrPort(i)).aCount shouldBe m.wrAccesses
          }
        }
        masters.foreach(_.checkMemory())
      }
    }

  private def driveRead(
    s: HiveRdStream,
    addr: Long,
    bytes: Int,
    dev: HiveTlulDeviceModel,
    done: () => Unit
  ): () => Unit = {
    var sent = false
    var fin  = false
    () => {
      s.req.valid.poke((!sent).B)
      s.req.payload.addr.poke(addr.U)
      if (!sent && s.req.ready.peek().litToBoolean) sent = true
      s.rsp.ready.poke((rnd.nextInt(4) != 0).B)
      if (s.rsp.valid.peek().litToBoolean && s.rsp.ready.peek().litToBoolean) {
        withClue("stream read: ") {
          s.rsp.payload.data.peek().litValue shouldBe dev.block(addr, bytes)
          s.rsp.payload.err.peek().litToBoolean shouldBe false
        }
        fin = true
      }
      if (fin) done()
    }
  }

  private def driveWrite(
    s: HiveWrStream,
    addr: Long,
    data: Long,
    done: () => Unit
  ): () => Unit = {
    var sent = false
    var fin  = false
    () => {
      s.req.valid.poke((!sent).B)
      s.req.payload.addr.poke(addr.U)
      s.req.payload.data.poke(data.U)
      s.req.payload.strb.poke(((BigInt(1) << (s.req.payload.strb.getWidth)) - 1).U)
      if (!sent && s.req.ready.peek().litToBoolean) sent = true
      s.rsp.ready.poke((rnd.nextInt(4) != 0).B)
      if (s.rsp.valid.peek().litToBoolean && s.rsp.ready.peek().litToBoolean) {
        s.rsp.payload.err.peek().litToBoolean shouldBe false
        fin = true
      }
      if (fin) done()
    }
  }

  "the eleven ports carry only their own stream" in {
    val busBits  = 128
    val busBytes = busBits / 8
    val base     = 0x40000000L
    val span     = 0x10000L
    val devs = (0 until ports).map(i => new HiveTlulDeviceModel(busBytes, _ => false, rnd, Some((base + i * span, base + (i + 1) * span))))
    simulate(new HiveBusTop(params(busBits))) { dut =>
      reset(dut, () => idleStreams(dut))
      val done = Array.fill(ports)(false)
      val a    = (i: Int) => base + i * span + 0x1200L
      devs(gemmAPort).store(a(gemmAPort), HiveDsa.gemmDataBits / 8)
      devs(gemmBPort).store(a(gemmBPort), HiveDsa.gemmDataBits / 8)
      devs(gemmScaleAPort).store(a(gemmScaleAPort), HiveDsa.scaleDataBits / 8)
      devs(gemmScaleBPort).store(a(gemmScaleBPort), HiveDsa.scaleDataBits / 8)
      val masters = (0 until HiveDsa.dmaPorts).map { i =>
        val m = new FbMaster(dut.io.dmaRd(i), dut.io.dmaWr(i), devs(dmaRdPort(i)), devs(dmaWrPort(i)))
        m.read(a(dmaRdPort(i)), 0)
        m.write(a(dmaWrPort(i)), 0, _ => BigInt(1))
        m
      }
      val hooks = (0 until ports).map {
        case `gemmAPort`      => driveRead(dut.io.gemmA, a(gemmAPort), HiveDsa.gemmDataBits / 8, devs(gemmAPort), () => done(gemmAPort) = true)
        case `gemmBPort`      => driveRead(dut.io.gemmB, a(gemmBPort), HiveDsa.gemmDataBits / 8, devs(gemmBPort), () => done(gemmBPort) = true)
        case `gemmScaleAPort` => driveRead(dut.io.gemmScaleA, a(gemmScaleAPort), 4, devs(gemmScaleAPort), () => done(gemmScaleAPort) = true)
        case `gemmScaleBPort` => driveRead(dut.io.gemmScaleB, a(gemmScaleBPort), 4, devs(gemmScaleBPort), () => done(gemmScaleBPort) = true)
        case `gemmCPort`      => driveWrite(dut.io.gemmC, a(gemmCPort), 0x55667788L, () => done(gemmCPort) = true)
        case `gemmCScalePort` => driveWrite(dut.io.gemmCScale, a(gemmCScalePort), 0x5aL, () => done(gemmCScalePort) = true)
        case i if i == dmaRdPort(0) =>
          val m = masters(0)
          () => { m.step(); if (m.idle) { done(dmaRdPort(0)) = true; done(dmaWrPort(0)) = true } }
        case i if i == dmaRdPort(1) =>
          val m = masters(1)
          () => { m.step(); if (m.idle) { done(dmaRdPort(1)) = true; done(dmaWrPort(1)) = true } }
        case `memPort` =>
          devs(memPort).store(a(memPort), 4)
          driveMem(dut.io.memAxi, a(memPort), devs(memPort), () => done(memPort) = true)
        case _ => () => ()
      }
      run(dut, devs, hooks, () => done.forall(identity))
      withClue("accesses per port: ") {
        val expected = Map(
          gemmAPort -> 2, gemmBPort -> 2, gemmScaleAPort -> 1, gemmScaleBPort -> 1,
          gemmCPort -> 2, gemmCScalePort -> 1, dmaRdPort(0) -> 2, dmaWrPort(0) -> 2,
          dmaRdPort(1) -> 2, dmaWrPort(1) -> 2, memPort -> 2
        )
        devs.zipWithIndex.foreach { case (d, i) => d.aCount shouldBe expected(i) }
      }
      masters.foreach(_.checkMemory())
    }
  }
}
