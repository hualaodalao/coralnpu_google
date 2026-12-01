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

import bus.{NoUser, TLULHost2Device, TLULParameters}
import chisel3._
import chisel3.util._

/** One ForagerBee port on two TL-UL host ports. Every 256-bit beat of a burst becomes one
  * access of a HiveTlulStreamBridge, in address order, so no access crosses a 4 KiB boundary.
  *
  * Read: a request of `len + 1` beats keeps up to `depth` accesses in flight and is answered
  * with exactly `len + 1` data beats, `sof` on the first and `eof` on the last. A new request is
  * taken only once the last data beat has been consumed.
  *
  * Write: each beat is accepted on its own and its `err` is folded into the single response,
  * which is raised after the `eof` beat's access has been acknowledged.
  */
class FbBurstSplitter(
  addrBits: Int,
  dataBits: Int,
  tlP: TLULParameters,
  depth: Int = 4
) extends Module {
  private val beatBytes = dataBits / 8
  private val beatShift = log2Ceil(beatBytes)
  private val maxBeats  = 1 << HiveDsa.burstLenBits
  private val cntBits   = log2Ceil(maxBeats + 1)

  val io = IO(new Bundle {
    // ForagerBee is the master of both streams, so they are seen from the slave side here.
    val rd   = Flipped(new HiveBurstRdStream(addrBits, dataBits))
    val wr   = Flipped(new HiveBurstWrStream(addrBits, dataBits))
    val tlRd = new TLULHost2Device[NoUser, NoUser](tlP)
    val tlWr = new TLULHost2Device[NoUser, NoUser](tlP)
  })

  // --- Read ---
  private val rdBridge = Module(
    new HiveTlulStreamBridge(
      new HiveRdReqPayload(addrBits),
      new HiveRdRspPayload(dataBits),
      addrBits,
      dataBits,
      tlP,
      isWrite = false,
      depth
    )
  )
  rdBridge.io.tl <> io.tlRd

  val rdActive  = RegInit(false.B)
  val rdBase    = RegInit(0.U(addrBits.W))
  val rdTotal   = RegInit(0.U(cntBits.W))
  val rdIssued  = RegInit(0.U(cntBits.W))
  val rdTaken   = RegInit(0.U(cntBits.W))
  val rdLast    = rdTaken === rdTotal - 1.U
  val rdData    = io.rd.rsp
  val rdDataGo  = rdData.valid && rdData.ready

  // The bridge holds at least two responses, so the first beat of a burst is always accepted.
  val rdReqGo   = io.rd.req.valid && io.rd.req.ready
  io.rd.req.ready := !rdActive
  when(rdReqGo) {
    rdActive := true.B
    rdBase   := io.rd.req.payload.addr
    rdTotal  := io.rd.req.payload.len + 1.U
    rdIssued := 0.U
    rdTaken  := 0.U
  }

  rdBridge.io.req.valid      := rdActive && rdIssued =/= rdTotal && (rdIssued - rdTaken) < depth.U
  rdBridge.io.req.bits.addr  := rdBase + (rdIssued << beatShift)
  when(rdBridge.io.req.fire) { rdIssued := rdIssued + 1.U }

  rdData.valid         := rdActive && rdBridge.io.rsp.valid
  rdData.payload.sof   := rdTaken === 0.U
  rdData.payload.eof   := rdLast
  rdData.payload.data  := rdBridge.io.rsp.bits.data
  rdData.payload.err   := rdBridge.io.rsp.bits.err
  rdBridge.io.rsp.ready := rdData.ready
  when(rdDataGo) {
    rdTaken := rdTaken + 1.U
    when(rdLast) { rdActive := false.B }
  }

  // --- Write ---
  private val wrBridge = Module(
    new HiveTlulStreamBridge(
      new HiveWrReqPayload(addrBits, dataBits),
      new HiveWrRspPayload,
      addrBits,
      dataBits,
      tlP,
      isWrite = true,
      depth
    )
  )
  wrBridge.io.tl <> io.tlWr

  // Bridges answer in order, so the eof flags of the accepted beats can ride in a queue that
  // is filled and emptied together with the bridge.
  val eofQ     = Module(new Queue(Bool(), depth, pipe = false))
  val respPend = RegInit(false.B)
  val wrErr    = RegInit(false.B)
  val wrBeat   = io.wr.req
  val wrBeatGo = wrBeat.valid && wrBeat.ready

  // Only the sof beat carries a valid address; each later beat names the next one.
  val wrBase  = RegInit(0.U(addrBits.W))
  val wrIndex = RegInit(0.U(cntBits.W))

  // The bridge takes a beat on its own valid and ready, so both gates have to reach its valid.
  wrBeat.ready              := wrBridge.io.req.ready && eofQ.io.enq.ready && !respPend
  wrBridge.io.req.valid     := wrBeat.valid && eofQ.io.enq.ready && !respPend
  wrBridge.io.req.bits.addr := Mux(wrBeat.payload.sof, wrBeat.payload.addr, wrBase + (wrIndex << beatShift))
  wrBridge.io.req.bits.data := wrBeat.payload.data
  wrBridge.io.req.bits.strb := wrBeat.payload.strb
  when(wrBeatGo) {
    wrBase  := Mux(wrBeat.payload.sof, wrBeat.payload.addr, wrBase)
    wrIndex := Mux(wrBeat.payload.sof, 1.U, wrIndex + 1.U)
  }

  eofQ.io.enq.valid     := wrBeatGo
  eofQ.io.enq.bits      := wrBeat.payload.eof
  eofQ.io.deq.ready     := wrBridge.io.rsp.valid
  wrBridge.io.rsp.ready := eofQ.io.deq.valid
  when(wrBridge.io.rsp.fire) {
    wrErr := wrErr || wrBridge.io.rsp.bits.err
    when(eofQ.io.deq.bits) { respPend := true.B }
  }

  io.wr.rsp.valid       := respPend
  io.wr.rsp.payload.err := wrErr
  val wrRespGo = io.wr.rsp.valid && io.wr.rsp.ready
  when(wrRespGo) {
    respPend := false.B
    wrErr    := false.B
  }
}
