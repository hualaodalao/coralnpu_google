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

import bus.{NoUser, TLULOpcodesA, TLULHost2Device, TLULParameters}
import chisel3._
import chisel3.util._

/** The polling and atomic requests of the Queen SCHED on their own TL-UL host port. Up to
  * `depth` requests wait in order; one is on the bus at a time under a single source, so the bus
  * cannot reorder them and an atomic has landed before a later poll is answered.
  */
class HiveSchedTlulBridge(tlP: TLULParameters, depth: Int = 8) extends Module {
  // Arithmetic and Logical are the TileLink encodings; the opcode set of this repo stops at Get
  // and the memory side has to provide them for ATOMIC_RMW.
  private val ArithmeticOpcode = 2.U
  private val LogicalOpcode    = 3.U
  private val AddParam         = 4.U
  private val OrParam          = 1.U
  private val AndParam         = 2.U

  val io = IO(new Bundle {
    val sched = Flipped(new HiveSchedMem)
    val tl    = new TLULHost2Device[NoUser, NoUser](tlP)
  })

  private val wordBits   = HiveDsa.wordBits
  private val wordBytes  = wordBits / 8
  private val offsetBits = log2Ceil(tlP.w)

  class Entry extends Bundle {
    val op      = HiveMemOp()
    val address = UInt(wordBits.W)
    val operand = UInt(wordBits.W)
    val bad     = Bool()
  }
  val pending = Module(new Queue(new Entry, depth, pipe = false))

  val req        = io.sched.req
  val misaligned = req.bits.address(log2Ceil(wordBytes) - 1, 0).orR
  val busy = RegInit(false.B)
  // The request on the bus counts towards the depth as well. A request is queued only when
  // ready says so, because the host keeps valid asserted until then.
  val room = !busy || pending.io.count < (depth - 1).U
  pending.io.enq.valid       := req.valid && room
  pending.io.enq.bits.op      := req.bits.op
  pending.io.enq.bits.address := req.bits.address
  pending.io.enq.bits.operand := req.bits.operand
  pending.io.enq.bits.bad     := misaligned
  req.ready := pending.io.enq.ready && room
  val head = pending.io.deq
  val a    = io.tl.a
  val d    = io.tl.d

  val isRead = head.bits.op === HiveMemOp.Read
  val offset = head.bits.address(offsetBits - 1, 0)
  val arg = Mux(
    head.bits.op === HiveMemOp.AtomicClr,
    ~head.bits.operand,
    head.bits.operand
  )

  a.valid := head.valid && !head.bits.bad && !busy
  a.bits.opcode := Mux(
    isRead,
    TLULOpcodesA.Get.asUInt,
    Mux(head.bits.op === HiveMemOp.AtomicAdd, ArithmeticOpcode, LogicalOpcode)
  )
  a.bits.param := MuxCase(
    0.U,
    Seq(
      (head.bits.op === HiveMemOp.AtomicAdd) -> AddParam,
      (head.bits.op === HiveMemOp.AtomicSet) -> OrParam,
      (head.bits.op === HiveMemOp.AtomicClr) -> AndParam
    )
  )
  a.bits.size    := log2Ceil(wordBytes).U
  a.bits.source  := 0.U
  a.bits.address := head.bits.address.pad(tlP.a)
  a.bits.mask    := (((BigInt(1) << wordBytes) - 1).U << offset)(tlP.w - 1, 0)
  a.bits.data    := (Mux(isRead, 0.U, arg) << (offset << 3))(8 * tlP.w - 1, 0)
  a.bits.user    := 0.U.asTypeOf(a.bits.user)

  // The queue head has moved on by the time the response arrives.
  val rspOffset = RegInit(0.U(offsetBits.W))
  when(a.fire) {
    busy      := true.B
    rspOffset := offset
  }

  val rsp    = io.sched.rsp
  val badRsp = head.valid && head.bits.bad && !busy
  rsp.valid       := badRsp || d.valid
  rsp.bits.data   := Mux(badRsp, 0.U, (d.bits.data >> (rspOffset << 3))(wordBits - 1, 0))
  rsp.bits.error  := badRsp || d.bits.error
  d.ready         := rsp.ready && !badRsp
  // An unaligned head leaves with its response, any other with its bus request.
  head.ready      := Mux(head.bits.bad, rsp.ready, a.ready) && !busy
  when(d.valid && d.ready) { busy := false.B }
}

