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

import bus.{NoUser, TLULHost2Device}
import chisel3._
import chisel3.util._
import coralnpu.Parameters

/** Memory side of Hive. Every stream of HiveCore and Queen's memory port get a bridge and a
  * TL-UL host port of their own; nothing is arbitrated, so the ports differ only in the device
  * that drives them.
  */
class HiveBusTop(p: Parameters) extends Module {
  import HiveBusTop._

  val io = IO(new Bundle {
    val gemmA      = Flipped(new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits))
    val gemmB      = Flipped(new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits))
    val gemmScaleA = Flipped(new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.scaleDataBits))
    val gemmScaleB = Flipped(new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.scaleDataBits))
    val gemmC      = Flipped(new HiveWrStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits))
    val gemmCScale = Flipped(new HiveWrStream(HiveDsa.gemmAddrBits, HiveDsa.cScaleDataBits))

    val dmaRd = Vec(HiveDsa.dmaPorts, Flipped(new HiveBurstRdStream(p.hive.addrBits, HiveDsa.dmaDataBits)))
    val dmaWr = Vec(HiveDsa.dmaPorts, Flipped(new HiveBurstWrStream(p.hive.addrBits, HiveDsa.dmaDataBits)))

    val memAxi = Flipped(new HiveMemAxi)

    val tlul = Vec(ports, new TLULHost2Device[NoUser, NoUser](p.hiveTlParams))
  })

  private def sink[T <: Data](c: HiveChan[T]) = {
    val d = Wire(Decoupled(chiselTypeOf(c.payload)))
    d.valid := c.valid
    d.bits := c.payload
    c.ready := d.ready
    d
  }

  private def source[T <: Data](c: HiveChan[T], d: DecoupledIO[T]) = {
    c.valid := d.valid
    c.payload := d.bits
    d.ready := c.ready
  }

  private def readBridge(
    name: String,
    s: HiveRdStream,
    port: TLULHost2Device[NoUser, NoUser]
  ) = {
    val addrBits = s.req.payload.addr.getWidth
    val dataBits = s.rsp.payload.data.getWidth
    val b = Module(HiveTlulStreamBridge.read(addrBits, dataBits, p.hiveTlParams, name = name))
    b.io.req <> sink(s.req)
    source(s.rsp, b.io.rsp)
    b.io.tl <> port
  }

  private def writeBridge(
    name: String,
    s: HiveWrStream,
    port: TLULHost2Device[NoUser, NoUser]
  ) = {
    val addrBits = s.req.payload.addr.getWidth
    val dataBits = s.req.payload.data.getWidth
    val b = Module(HiveTlulStreamBridge.write(addrBits, dataBits, p.hiveTlParams, name = name))
    b.io.req <> sink(s.req)
    source(s.rsp, b.io.rsp)
    b.io.tl <> port
  }

  readBridge("HiveTlulRdBridge_gemmA", io.gemmA, io.tlul(gemmAPort))
  readBridge("HiveTlulRdBridge_gemmB", io.gemmB, io.tlul(gemmBPort))
  readBridge("HiveTlulRdBridge_gemmScaleA", io.gemmScaleA, io.tlul(gemmScaleAPort))
  readBridge("HiveTlulRdBridge_gemmScaleB", io.gemmScaleB, io.tlul(gemmScaleBPort))
  writeBridge("HiveTlulWrBridge_gemmC", io.gemmC, io.tlul(gemmCPort))
  writeBridge("HiveTlulWrBridge_gemmCScale", io.gemmCScale, io.tlul(gemmCScalePort))

  for (i <- 0 until HiveDsa.dmaPorts) {
    val s = Module(new FbBurstSplitter(p.hive.addrBits, HiveDsa.dmaDataBits, p.hiveTlParams))
    s.io.rd <> io.dmaRd(i)
    s.io.wr <> io.dmaWr(i)
    s.io.tlRd <> io.tlul(dmaRdPort(i))
    s.io.tlWr <> io.tlul(dmaWrPort(i))
  }

  val memBridge = Module(new HiveAxiTlulBridge(p.hiveTlParams))
  HiveChan.connectMemAxi(memBridge.io.axi, io.memAxi)
  memBridge.io.tl <> io.tlul(memPort)
}

object HiveBusTop {
  val ports = 11

  val gemmAPort      = 0
  val gemmBPort      = 1
  val gemmScaleAPort = 2
  val gemmScaleBPort = 3
  val gemmCPort      = 4
  val gemmCScalePort = 5
  def dmaRdPort(i: Int) = 6 + 2 * i
  def dmaWrPort(i: Int) = 7 + 2 * i
  val memPort          = 10
}
