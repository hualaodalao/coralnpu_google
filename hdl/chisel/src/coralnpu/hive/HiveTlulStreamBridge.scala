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

import bus.{NoUser, TLULHost2Device, TLULOpcodesA, TLULParameters}
import chisel3._
import chisel3.util._

/** One Hive memory stream on its own TL-UL host port. A stream carries either reads
  * (`addr -> data, err`) or writes (`addr, data, strb -> err`); requests are answered in
  * arrival order whatever order the D channel uses. A request wider than one bus beat is
  * sent as consecutive beats; a narrower one is a single access on its byte lanes.
  */
class HiveTlulStreamBridge[RQ <: Bundle, RP <: Bundle](
  reqGen:          RQ,
  rspGen:          RP,
  val dsaAddrBits: Int,
  val dsaDataBits: Int,
  val tlP:         TLULParameters,
  isWrite:         Boolean,
  depth:           Int = 4,
  name:            String = ""
) extends Module {
  override def desiredName =
    if (name.nonEmpty) name else if (isWrite) "HiveTlulWrBridge" else "HiveTlulRdBridge"

  require(
    dsaDataBits % 8 == 0 && isPow2(dsaDataBits),
    s"dsaDataBits must be a power of two multiple of 8: $dsaDataBits"
  )
  private val dsaBytes = dsaDataBits / 8
  private val busBytes = tlP.w
  private val busBits  = 8 * busBytes
  private val beats    = if (dsaBytes >= busBytes) dsaBytes / busBytes else 1
  require(
    dsaBytes >= busBytes && dsaBytes % busBytes == 0 || busBytes % dsaBytes == 0,
    s"dsaDataBits($dsaDataBits) and bus data bits(${tlP.dataBits}) are not integer multiples"
  )
  require(
    isPow2(depth) && depth >= 2 && depth <= (1 << tlP.o),
    s"depth must be a power of two in [2, ${1 << tlP.o}]: $depth"
  )
  require(dsaAddrBits <= tlP.a, s"dsaAddrBits($dsaAddrBits) exceeds the bus address width(${tlP.a})")

  private val beatIdxBits = log2Ceil(beats)
  private val offsetBits  = log2Ceil(busBytes)
  private val alignBits   = log2Ceil(dsaBytes)
  private val idxBits     = log2Ceil(depth)
  private val wide        = beats > 1
  private val beatOffset  = log2Ceil(busBytes)

  val io = IO(new Bundle {
    val req = Flipped(Decoupled(reqGen))
    val rsp = Decoupled(rspGen)
    val tl  = new TLULHost2Device[NoUser, NoUser](tlP)
  })

  // The read and write variants use different payload types; each cast is only evaluated
  // for the variant that owns it.
  private def wrReq = io.req.bits.asInstanceOf[HiveWrReqPayload]
  private def rdReq = io.req.bits.asInstanceOf[HiveRdReqPayload]
  private def rdRsp = io.rsp.bits.asInstanceOf[HiveRdRspPayload]
  private def wrRsp = io.rsp.bits.asInstanceOf[HiveWrRspPayload]
  private val reqAddr = if (isWrite) wrReq.addr else rdReq.addr
  private val reqData = if (isWrite) wrReq.data else 0.U
  private val reqStrb = if (isWrite) wrReq.strb else 0.U
  private val rspErr  = if (isWrite) wrRsp.err else rdRsp.err

  // A slot holds one request until the DSA has taken its response. `pending` marks a slot
  // with a beat on the bus, because a TL-UL source may not be reused before its response.
  class Slot extends Bundle {
    val used    = Bool()
    val done    = Bool()
    val pending = Bool()
    val beat    = UInt(beatIdxBits.W)
    val offset  = UInt(offsetBits.W)
    val err     = Bool()
    val addr    = UInt(dsaAddrBits.W)
    val wdata   = UInt(dsaDataBits.W)
    val strb    = UInt(dsaBytes.W)
    val rdata   = Vec(beats, UInt(busBits.W))
  }
  val slots = Reg(Vec(depth, new Slot))
  val count = RegInit(0.U(log2Ceil(depth + 1).W))
  val head  = RegInit(0.U(idxBits.W))
  val tail  = (head + count)(idxBits - 1, 0)

  val empty    = count === 0.U
  val full     = count === depth.U
  val headSlot = slots(head)

  io.rsp.valid := !empty && headSlot.done
  rspErr := headSlot.err
  if (!isWrite) {
    rdRsp.data := (if (wide) headSlot.rdata.asUInt
                   else headSlot.rdata(0) >> (headSlot.offset << 3))(dsaDataBits - 1, 0)
  }
  val deq = io.rsp.fire
  when(deq) { headSlot.used := false.B }

  // An unaligned address never reaches the bus; it is answered with err in its turn.
  io.req.ready := !full
  val misaligned = if (alignBits == 0) false.B else reqAddr(alignBits - 1, 0).orR
  when(io.req.fire) {
    val t = slots(tail)
    t.used    := true.B
    t.done    := misaligned
    t.pending := false.B
    t.beat    := 0.U
    t.offset  := (if (wide) 0.U else reqAddr(offsetBits - 1, 0))
    t.err     := misaligned
    t.addr    := reqAddr
    t.wdata   := reqData
    t.strb    := reqStrb
    t.rdata.foreach(_ := 0.U)
  }
  count := count + io.req.fire.asTypeOf(UInt(1.W)) - deq.asTypeOf(UInt(1.W))
  head  := head + deq.asTypeOf(UInt(idxBits.W))

  val eligible = VecInit((0 until depth).map(i => slots(i).used && !slots(i).done && !slots(i).pending))
  val issueIdx = PriorityEncoder(eligible)
  val islot    = slots(issueIdx)
  val laneMask = if (isWrite) islot.strb else Fill(dsaBytes, 1.B)

  val a = io.tl.a
  a.valid        := eligible.asUInt.orR
  a.bits.opcode  := Mux(isWrite.B, TLULOpcodesA.PutPartialData.asUInt, TLULOpcodesA.Get.asUInt)
  a.bits.param   := 0.U
  a.bits.size    := log2Ceil(if (wide) busBytes else dsaBytes).U
  a.bits.source  := issueIdx
  a.bits.address := islot.addr.pad(tlP.a) + (if (wide) islot.beat << beatOffset else 0.U)
  a.bits.mask := (if (wide) { if (isWrite) islot.strb >> (islot.beat << beatOffset) else Fill(busBytes, 1.B) }
                  else laneMask << islot.offset)(tlP.w - 1, 0)
  a.bits.data    := 0.U
  if (isWrite) {
    a.bits.data := (if (wide) islot.wdata >> (islot.beat << (beatOffset + 3))
                    else islot.wdata << (islot.offset << 3))(busBits - 1, 0)
  }
  a.bits.user := 0.U.asTypeOf(a.bits.user)

  when(a.fire) { islot.pending := true.B }

  val d = io.tl.d
  d.ready := true.B
  val dSlot = slots(d.bits.source(idxBits - 1, 0))
  when(d.valid) {
    dSlot.pending := false.B
    dSlot.err     := dSlot.err || d.bits.error
    if (!isWrite) { dSlot.rdata(if (wide) dSlot.beat else 0.U) := d.bits.data }
    if (wide) {
      when(dSlot.beat === (beats - 1).U) { dSlot.done := true.B }
      dSlot.beat := dSlot.beat + 1.U
    } else {
      dSlot.done := true.B
    }
  }
}

object HiveTlulStreamBridge {
  def read(
    addrBits: Int,
    dataBits: Int,
    tlP: TLULParameters,
    depth: Int = 4,
    name: String = ""
  ) =
    new HiveTlulStreamBridge(
      new HiveRdReqPayload(addrBits),
      new HiveRdRspPayload(dataBits),
      addrBits,
      dataBits,
      tlP,
      isWrite = false,
      depth,
      name
    )

  def write(
    addrBits: Int,
    dataBits: Int,
    tlP: TLULParameters,
    depth: Int = 4,
    name: String = ""
  ) =
    new HiveTlulStreamBridge(
      new HiveWrReqPayload(addrBits, dataBits),
      new HiveWrRspPayload,
      addrBits,
      dataBits,
      tlP,
      isWrite = true,
      depth,
      name
    )
}
