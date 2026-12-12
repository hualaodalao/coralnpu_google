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

import bus.{NoUser, TLULHost2Device, TLULOpcodesA, TLULParameters, TileLink_A_Channel, TileLink_D_Channel}
import chisel3._
import chisel3.util._

/** One direction of Queen's AXI4 memory port on TL-UL. Address requests are taken in order and
  * answered in that order, whatever order the D channel uses. Each request holds a slot until
  * its response has left, and the slot is the TL source, so no source is shared. A request
  * wider than one bus beat is sent as consecutive beats; a narrower one is a single access on
  * its byte lanes.
  */
class HiveAxiTlulSide(val isWrite: Boolean, tlP: TLULParameters, val depth: Int, sourceBase: Int)
    extends Module {
  override def desiredName = if (isWrite) "HiveAxiTlulWr" else "HiveAxiTlulRd"

  private val dsaBits  = HiveDsa.memDataBits
  private val dsaBytes = dsaBits / 8
  private val busBytes = tlP.w
  private val busBits  = 8 * busBytes
  private val busSize  = log2Ceil(busBytes)
  private val maxBeats = if (dsaBytes >= busBytes) dsaBytes / busBytes else 1
  private val beatBits = math.max(1, log2Ceil(maxBeats))
  private val idxBits  = log2Ceil(depth)
  private val offBits  = log2Ceil(busBytes)

  require(
    dsaBytes >= busBytes && dsaBytes % busBytes == 0 || busBytes % dsaBytes == 0,
    s"memDataBits($dsaBits) and bus data bits(${tlP.dataBits}) are not integer multiples"
  )
  require(
    isPow2(depth) && depth >= 2 && 2 * depth <= (1 << tlP.o),
    s"depth must be a power of two in [2, ${1 << (tlP.o - 1)}]: $depth"
  )
  require(HiveDsa.memAddrBits <= tlP.a,
    s"memAddrBits(${HiveDsa.memAddrBits}) exceeds the bus address width(${tlP.a})")

  val io = IO(new Bundle {
    val addr  = Flipped(new HiveChan(new HiveMemAddr))
    val wdata = if (isWrite) Some(Flipped(new HiveChan(new HiveMemWrData))) else None
    val wrRsp = if (isWrite) Some(new HiveChan(new HiveMemWrResp)) else None
    val rdRsp = if (isWrite) None else Some(new HiveChan(new HiveMemRdData))
    val a     = Decoupled(new TileLink_A_Channel(tlP))
    val d     = Flipped(Decoupled(new TileLink_D_Channel(tlP)))
  })

  class Slot extends Bundle {
    val used    = Bool()
    val gotData = Bool()
    val pending = Bool()
    val done    = Bool()
    val beat    = UInt(beatBits.W)
    val last    = UInt(beatBits.W)
    val size    = UInt(3.W)
    val id      = UInt(HiveDsa.memIdBits.W)
    val addr    = UInt(HiveDsa.memAddrBits.W)
    val err     = Bool()
    val wdata   = if (isWrite) Some(UInt(dsaBits.W)) else None
    val strb    = if (isWrite) Some(UInt(dsaBytes.W)) else None
    val rdata   = if (isWrite) None else Some(Vec(maxBeats, UInt(busBits.W)))
  }
  val slots = Reg(Vec(depth, new Slot))
  val count = RegInit(0.U(log2Ceil(depth + 1).W))
  val head  = RegInit(0.U(idxBits.W))
  val tail  = (head + count)(idxBits - 1, 0)

  val empty    = count === 0.U
  val full     = count === depth.U
  val headSlot = slots(head)

  val rspValid = !empty && headSlot.done
  val deq = if (isWrite) {
    val r = io.wrRsp.get
    r.valid        := rspValid
    r.payload.id   := headSlot.id
    r.payload.resp := Mux(headSlot.err, 2.U, 0.U)
    r.valid && r.ready
  } else {
    val r = io.rdRsp.get
    r.valid := rspValid
    r.payload.id   := headSlot.id
    r.payload.last := true.B
    r.payload.resp := Mux(headSlot.err, 2.U, 0.U)
    r.payload.data := Mux(headSlot.size < busSize.U, headSlot.rdata.get(0).pad(dsaBits),
      headSlot.rdata.get.asUInt)(dsaBits - 1, 0)
    r.valid && r.ready
  }
  when(deq) { headSlot.used := false.B }

  // Queen sends one beat per request; wider ones would have to be split into address beats.
  val addr = io.addr
  addr.ready := !full
  val addrFire = addr.valid && addr.ready
  val reqBytes = 1.U(6.W) << addr.payload.size
  when(addrFire) {
    val t = slots(tail)
    t.used      := true.B
    t.gotData   := !isWrite.B
    t.pending   := false.B
    t.done      := false.B
    t.beat      := 0.U
    t.last      := Mux(reqBytes >= busBytes.U, reqBytes >> busSize, 1.U) - 1.U
    t.size      := addr.payload.size
    t.id        := addr.payload.id
    t.addr      := addr.payload.addr
    t.err       := false.B
    t.rdata.foreach(_.foreach(_ := 0.U))
  }
  assert(!addrFire || addr.payload.len === 0.U, "HiveAxiTlul: only single-beat bursts")

  if (isWrite) {
    // Address beats and data beats are each taken in order, so a data beat belongs to the
    // oldest request that has its address and no data yet; responses can free slots behind
    // that pointer meanwhile, so it is kept on its own.
    val w      = io.wdata.get
    val wCount = RegInit(0.U((idxBits + 1).W))
    val wHead  = RegInit(0.U(idxBits.W))
    val wSlot  = slots(wHead)
    val wFire  = w.valid && w.ready
    w.ready := wCount =/= 0.U
    when(wFire) {
      wSlot.wdata.get := w.payload.data
      wSlot.strb.get  := w.payload.strb
      wSlot.gotData   := true.B
      wCount := wCount - 1.U
      wHead  := wHead + 1.U
    }
    when(addrFire) { wCount := wCount + 1.U }
    assert(!wFire || w.payload.last, "HiveAxiTlul: only single-beat writes")
  }

  count := count + addrFire.asTypeOf(UInt(1.W)) - deq.asTypeOf(UInt(1.W))
  head  := head + deq.asTypeOf(UInt(idxBits.W))

  val eligible = VecInit((0 until depth).map(i => slots(i).used && !slots(i).done && !slots(i).pending &&
    (if (isWrite) slots(i).gotData else true.B)))
  val issueIdx = PriorityEncoder(eligible)
  val s        = slots(issueIdx)
  val wide     = s.size >= busSize.U
  val offset   = s.addr(offBits - 1, 0)
  // The byte lanes of a request narrower than the bus beat.
  val laneMask = ((1.U(dsaBytes.W) << reqBytesOf(s.size)) - 1.U)(dsaBytes - 1, 0)

  val a = io.a
  a.valid        := eligible.asUInt.orR
  a.bits.opcode  := Mux(isWrite.B, TLULOpcodesA.PutPartialData.asUInt, TLULOpcodesA.Get.asUInt)
  a.bits.param   := 0.U
  a.bits.size    := Mux(wide, busSize.U, s.size)
  a.bits.source  := sourceBase.U(tlP.o.W) + issueIdx.pad(tlP.o)
  a.bits.address := Mux(wide, s.addr + (s.beat << busSize), s.addr).pad(tlP.a)
  val wideMask   = (if (isWrite) s.strb.get >> (s.beat << busSize) else Fill(busBytes, 1.B))(tlP.w - 1, 0)
  val narrowMask = ((if (isWrite) s.strb.get & laneMask else laneMask) << offset)(tlP.w - 1, 0)
  a.bits.mask := Mux(wide, wideMask, narrowMask)
  a.bits.data := 0.U
  if (isWrite) {
    val wideData   = (s.wdata.get >> (s.beat << (busSize + 3)))(busBits - 1, 0)
    val narrowData = (s.wdata.get << (offset << 3))(busBits - 1, 0)
    a.bits.data := Mux(wide, wideData, narrowData)
  }
  a.bits.user := 0.U.asTypeOf(a.bits.user)

  when(a.fire) { s.pending := true.B }

  private def reqBytesOf(size: UInt): UInt = 1.U(6.W) << size

  val d = io.d
  d.ready := true.B
  val dSlot = slots(d.bits.source(idxBits - 1, 0))
  when(d.valid) {
    dSlot.pending := false.B
    dSlot.err     := dSlot.err || d.bits.error
    if (!isWrite) {
      val raw  = d.bits.data >> (dSlot.addr(offBits - 1, 0) << 3)
      val mask = Fill(busBits, 1.B) >> ((busBytes.U - reqBytesOf(dSlot.size)) << 3)
      val rbeat = if (maxBeats == 1) 0.U else dSlot.beat
      dSlot.rdata.get(rbeat) := Mux(dSlot.size < busSize.U, raw & mask, d.bits.data)
    }
    when(dSlot.beat === dSlot.last) {
      dSlot.done := true.B
    }.otherwise {
      dSlot.beat := dSlot.beat + 1.U
    }
  }

  // The slot state decides what is issued, so it must start from a known value.
  when(reset.asBool) {
    slots.foreach { s =>
      s.used    := false.B
      s.gotData := false.B
      s.pending := false.B
      s.done    := false.B
    }
  }
}

/** Queen's AXI4 memory port on its own TL-UL host port: polling and atomics, and the write and
  * fetch of the GEMM/DMA instruction queues. Reads and writes answer on their own channels.
  */
class HiveAxiTlulBridge(tlP: TLULParameters, depth: Int = 8) extends Module {
  val io = IO(new Bundle {
    val axi = Flipped(new HiveMemAxi)
    val tl  = new TLULHost2Device[NoUser, NoUser](tlP)
  })

  private val idxBits = log2Ceil(depth)
  val rd = Module(new HiveAxiTlulSide(false, tlP, depth, 0))
  val wr = Module(new HiveAxiTlulSide(true, tlP, depth, depth))

  HiveChan.connect(wr.io.addr, io.axi.aw)
  HiveChan.connect(wr.io.wdata.get, io.axi.w)
  HiveChan.connect(rd.io.addr, io.axi.ar)
  HiveChan.connect(io.axi.r, rd.io.rdRsp.get)
  HiveChan.connect(io.axi.b, wr.io.wrRsp.get)

  val arb = Module(new Arbiter(new TileLink_A_Channel(tlP), 2))
  arb.io.in(0) <> rd.io.a
  arb.io.in(1) <> wr.io.a
  io.tl.a <> arb.io.out

  val d = io.tl.d
  val isRead = d.bits.source < depth.U
  d.ready := true.B
  rd.io.d.valid := d.valid && isRead
  wr.io.d.valid := d.valid && !isRead
  rd.io.d.bits  := d.bits
  wr.io.d.bits  := d.bits
}
