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
import chisel3.util._
import coralnpu.{Parameters, RegfileWriteDataIO}

/** The QRDs Queen has taken and not answered yet, each turned into one register write.
  *
  * Queen answers a QRD with one `asyncRd` naming the register it writes, except a read that
  * errors: that one is dropped without any answer, and Queen's fault flag cannot tell how many
  * were dropped. So a read that is still open once Queen is idle is the dropped one, and it
  * writes zero.
  */class HiveQrdWriteback(p: Parameters) extends Module {
  val io = IO(new Bundle {
    val issue = Input(Vec(p.instructionLanes, Valid(UInt(HiveDsa.cpuRegAddrBits.W))))
    val resp  = Flipped(Decoupled(new HiveAsyncRd))
    val idle  = Input(Bool())
    val flush = Input(Bool())
    val stale = Output(Bool())
    val rd    = Decoupled(new RegfileWriteDataIO(p))
    val room  = Output(UInt(log2Ceil(p.instructionLanes + 1).W))
  })

  class Entry extends Bundle {
    val valid    = Bool()
    val rd       = UInt(HiveDsa.cpuRegAddrBits.W)
    val data     = UInt(HiveDsa.wordBits.W)
    val answered = Bool()
  }

  val entries = RegInit(VecInit.fill(p.instructionLanes)(0.U.asTypeOf(new Entry)))
  val matched = entries.map(e =>
    io.resp.valid && e.valid && !e.answered && e.rd === io.resp.bits.addr
  )
  val open = entries.map(e => e.valid && !e.answered)
  val unanswered = PopCount(open.zip(matched).map { case (o, m) => o && !m })
  val issued = PopCount(io.issue.map(_.valid))
  val queenIdle = io.idle && issued === 0.U

  io.resp.ready := true.B

  val writeSel = PriorityEncoder(entries.map(e => e.valid && e.answered))
  val writeEntry = entries(writeSel)
  io.rd.valid := writeEntry.valid && writeEntry.answered
  io.rd.bits.addr := writeEntry.rd
  io.rd.bits.data := writeEntry.data

  // A read goes to any free entry, and holds it until its write has left.
  val idxW = log2Ceil(p.instructionLanes)
  val freeBefore = Wire(Vec(p.instructionLanes, UInt(idxW.W)))
  freeBefore(0) := 0.U
  for (i <- 1 until p.instructionLanes) {
    freeBefore(i) := freeBefore(i - 1) + (!entries(i - 1).valid).asUInt
  }
  io.room := PopCount(entries.map(e => !e.valid))
  assert(
    PopCount(io.issue.map(_.valid)) <= PopCount(entries.map(e => !e.valid)) || io.flush,
    "HiveQrdWriteback: no free entry for a read"
  )

  for (i <- 0 until p.instructionLanes) {
    val e = entries(i)
    val settle = matched(i) || (queenIdle && open(i))
    val written = io.rd.fire && (writeSel === i.U)
    val taken = !e.valid && io.issue(freeBefore(i)).valid

    when(io.flush) {
      e.valid := false.B
    }.elsewhen(taken) {
      e.valid := true.B
      e.answered := false.B
      e.rd := io.issue(freeBefore(i)).bits
    }.elsewhen(written) {
      e.valid := false.B
    }
    when(settle) {
      e.data := Mux(matched(i), io.resp.bits.data, 0.U)
      e.answered := true.B
    }
  }

  // After a trap the retirement buffer no longer waits for the reads it had taken, but Queen
  // still answers each of them: the answers are swallowed until they are through.
  val stale     = RegInit(false.B)
  val staleLeft = RegInit(0.U(log2Ceil(2 * p.instructionLanes + 1).W))
  io.stale := stale

  when(io.flush) {
    staleLeft := unanswered + issued
    stale := (unanswered + issued) =/= 0.U
  }.elsewhen(stale && (io.idle || (staleLeft === 1.U && io.resp.valid))) {
    stale := false.B
  }.elsewhen(stale && io.resp.valid) {
    staleLeft := staleLeft - 1.U
  }
}
