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

/** The encoding of a Hive instruction as the scalar core reads it. The full decoder is
  * Queen's; what stands here is what the core has to know before it hands an instruction over,
  * and it follows QueenDsaDecoder.trapCause. A change to the Hive ISA is made here and there
  * together.
  */
object HiveEncoding {
  val opcode = "b0001011".U(7.W)

  def funct3(inst: UInt): UInt   = inst(14, 12)
  def cmd(inst: UInt): UInt      = inst(29, 26)
  def aux(inst: UInt): UInt      = inst(11, 7)
  def endpoint(inst: UInt): UInt = inst(31, 30)

  def isHive(inst: UInt): Bool = inst(6, 0) === opcode

  def isQrd(inst: UInt): Bool = funct3(inst) === 2.U

  def isCtrl(inst: UInt): Bool = funct3(inst) === 3.U

  /** A RUN starts the job queue of its endpoint; Queen traps on it when the queue is empty. */
  def isRun(inst: UInt): Bool = isCtrl(inst) && cmd(inst) === 9.U

  /** A QRD writes the register Queen answers with; a QWR writes none. */
  def writesRd(inst: UInt): Bool = isQrd(inst) && aux(inst) =/= 0.U

  /** The encodings Queen rejects whatever its state. Queen only sees an instruction once it is
    * the oldest one left, and by then the core cannot undo what younger instructions have
    * written, so the core traps on these at dispatch and never sends them.
    */
  def illegal(inst: UInt): Bool = {
    val f3      = funct3(inst)
    val c       = cmd(inst)
    val a       = aux(inst)
    val ep      = endpoint(inst)
    val ctrl    = isCtrl(inst)
    val schedOnly  = c === 3.U || c === 4.U || c === 6.U || c === 8.U || c === 10.U
    val gemmDmaOnly = c === 0.U || c === 9.U
    val noSched     = c === 1.U || c === 2.U
    val auxZero     = c === 0.U || c === 5.U || c === 6.U || c === 9.U || c === 10.U
    val auxHiZero   = c === 2.U || c === 3.U
    f3 > 3.U ||
      (ctrl && (c === 7.U || c >= 11.U)) ||
      ep === 2.U || (ctrl && ((schedOnly && ep =/= 3.U) ||
        (gemmDmaOnly && ep =/= 0.U && ep =/= 1.U) ||
        (noSched && ep === 3.U))) ||
      ((f3 === 0.U && inst(10, 7) =/= 0.U) || (f3 === 1.U && a =/= 0.U) ||
        (f3 === 2.U && inst(19, 15) =/= 0.U) ||
        (ctrl && ((auxZero && a =/= 0.U) || (auxHiZero && a(4, 3) =/= 0.U) ||
          (c === 8.U && a(4, 2) =/= 0.U)))) ||
      (f3 === 0.U && Cat(inst(11), inst(29, 25)) === 63.U) ||
      (ctrl && c =/= 4.U && inst(25))
  }
}
