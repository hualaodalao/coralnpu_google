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
import coralnpu.Parameters

/** Hive instructions wait here until nothing older than them is left in the retirement buffer.
  *
  * Queen cannot cancel what it has taken. An entry leaves only when its retirement buffer entry
  * is the oldest one left, or follows an entry that leaves in the same cycle; the retirement
  * buffer holds the entry until `done` reports the hand-over. The register file answers the
  * operands the cycle after the enqueue handshake, Queen reads them the cycle after it has taken
  * the instruction. A retirement buffer trap empties the queue. Queen's illegal-instruction
  * report is turned into `fault`, which stays until the trap retires.
  */
class HiveCmdQueue(p: Parameters) extends Module {
  val lanes    = p.instructionLanes
  val depth    = 8
  val tagWidth = log2Ceil(p.retirementBufferSize)

  val io = IO(new Bundle {
    val enq         = Flipped(Vec(lanes, Decoupled(new HiveIssue)))
    val enqQrd      = Input(Vec(lanes, Bool()))
    val enqTag      = Input(Vec(lanes, UInt(tagWidth.W)))
    val regReadIn   = Input(Vec(2 * lanes, Valid(UInt(HiveDsa.wordBits.W))))
    val deq         = Vec(lanes, Decoupled(new HiveIssue))
    val regReadOut  = Output(Vec(2 * lanes, Valid(UInt(HiveDsa.wordBits.W))))
    val deqQrd      = Output(Vec(lanes, Valid(UInt(HiveDsa.cpuRegAddrBits.W))))
    val done        = Output(Vec(lanes, Valid(UInt(tagWidth.W))))
    val trap        = Input(Valid(new HiveTrap))
    val fault       = Output(Valid(new HiveTrap))
    val deqPtr      = Input(UInt(tagWidth.W))
    val trapRetired = Input(Bool())
    val qrdRoom     = Input(UInt(log2Ceil(lanes + 1).W))
  })

  val idxWidth  = log2Ceil(depth)
  val laneWidth = log2Ceil(lanes)

  class Entry extends Bundle {
    val pc       = UInt(32.W)
    val inst     = UInt(32.W)
    val tag      = UInt(tagWidth.W)
    val rs1      = UInt(HiveDsa.wordBits.W)
    val rs2      = UInt(HiveDsa.wordBits.W)
    val qrd      = Bool()
    val lane     = UInt(laneWidth.W)
    val opsValid = Bool()
    val fresh    = Bool()
  }

  val entries = Reg(Vec(depth, new Entry))
  val valid   = RegInit(VecInit.fill(depth)(false.B))
  val base    = RegInit(0.U(idxWidth.W))
  val count   = PopCount(valid)

  def slotOf(k: UInt): UInt = (base + k)(idxWidth - 1, 0)
  def entryAt(k: UInt): Entry = entries(slotOf(k))
  def validAt(k: UInt): Bool = valid(slotOf(k))

  // Enqueue: lanes of one cycle go in order, each ready only if a slot is left for it. A
  // lane's slot counts the lanes before it that actually enqueue, not its own number, so an
  // empty earlier lane leaves no hole.
  val enqFire = Wire(Vec(lanes, Bool()))
  val enqBefore = Wire(Vec(lanes, UInt(idxWidth.W)))
  enqBefore(0) := 0.U
  for (i <- 1 until lanes) {
    enqBefore(i) := enqBefore(i - 1) + enqFire(i - 1).asUInt
  }
  for (i <- 0 until lanes) {
    val pos = count + enqBefore(i)
    io.enq(i).ready := pos < depth.U
    enqFire(i) := io.enq(i).valid && io.enq(i).ready
  }
  val enqSlot = (0 until lanes).map(i => slotOf(count + enqBefore(i)))

  // Dequeue: the retirement buffer position up to which nothing is left. An entry is
  // presented only once every older entry has retired, so a trap retiring this cycle
  // (its own entry is the oldest one) never meets a younger entry on the way out.
  // Queen's report depends on the lanes it is offered and Queen holds its ready back for
  // the instruction it reports, so the report may pop the head but must not gate valid.
  val deqFire  = Wire(Vec(lanes, Bool()))
  val deqValid = Wire(Vec(lanes, Bool()))
  val headTrap = validAt(0.U) && io.trap.valid && (io.trap.bits.pc === entryAt(0.U).pc)
  val retired  = Wire(Vec(lanes + 1, UInt(tagWidth.W)))
  // Free writeback entries for the reads of the lanes before this one.
  val roomLeft = Wire(Vec(lanes + 1, UInt(log2Ceil(lanes + 1).W)))
  retired(0) := io.deqPtr
  roomLeft(0) := io.qrdRoom

  for (k <- 0 until lanes) {
    val e = entryAt(k.U)
    // The operands arrive the cycle after the enqueue handshake, or never for a field the
    // instruction does not read, so a fresh entry is complete that cycle whatever the ports say.
    val opsReady = e.opsValid || e.fresh
    val rs1Port  = io.regReadIn(Cat(e.lane, 0.B))
    val rs2Port  = io.regReadIn(Cat(e.lane, 1.B))
    val rs1      = Mux(e.opsValid, e.rs1, rs1Port.bits)
    val rs2      = Mux(e.opsValid, e.rs2, rs2Port.bits)

    val eligible = validAt(k.U) && (e.tag === retired(k)) && opsReady &&
      (!e.qrd || roomLeft(k) =/= 0.U)
    deqValid(k) := (if (k == 0) eligible else eligible && deqFire(k - 1))
    deqFire(k) := deqValid(k) && io.deq(k).ready
    retired(k + 1) := Mux(deqFire(k), (e.tag + 1.U)(tagWidth - 1, 0), retired(k))
    roomLeft(k + 1) := roomLeft(k) - (deqFire(k) && e.qrd).asUInt

    io.deq(k).valid     := deqValid(k)
    io.deq(k).bits.pc   := e.pc
    io.deq(k).bits.inst := e.inst
    io.deqQrd(k).valid  := deqFire(k) && e.qrd
    io.deqQrd(k).bits   := e.inst(11, 7)
    io.done(k).valid    := deqFire(k)
    io.done(k).bits     := e.tag

    io.regReadOut(2 * k).valid     := RegNext(deqFire(k), false.B)
    io.regReadOut(2 * k).bits      := RegEnable(rs1, deqFire(k))
    io.regReadOut(2 * k + 1).valid := RegNext(deqFire(k), false.B)
    io.regReadOut(2 * k + 1).bits  := RegEnable(rs2, deqFire(k))
  }

  val pops = PopCount(deqFire) + headTrap.asUInt

  for (s <- 0 until depth) {
    val e = entries(s)
    val pos    = (s.U - base)(idxWidth - 1, 0)
    val popped = valid(s) && (pos < pops)
    val enqTo  = enqFire.zip(enqSlot).map { case (f, slot) => f && (slot === s.U) }.reduce(_ || _)
    val rs1Port = io.regReadIn(Cat(e.lane, 0.B))
    val rs2Port = io.regReadIn(Cat(e.lane, 1.B))

    when(valid(s) && e.fresh) {
      e.rs1      := Mux(rs1Port.valid, rs1Port.bits, 0.U)
      e.rs2      := Mux(rs2Port.valid, rs2Port.bits, 0.U)
      e.opsValid := true.B
      e.fresh    := false.B
    }
    for (i <- 0 until lanes) {
      when(enqFire(i) && (enqSlot(i) === s.U)) {
        e.pc       := io.enq(i).bits.pc
        e.inst     := io.enq(i).bits.inst
        e.tag      := io.enqTag(i)
        e.qrd      := io.enqQrd(i)
        e.lane     := i.U
        e.opsValid := false.B
        e.fresh    := true.B
      }
    }
    when(io.trapRetired) {
      valid(s) := false.B
    }.elsewhen(enqTo) {
      valid(s) := true.B
    }.elsewhen(popped) {
      valid(s) := false.B
    }
  }
  base := base + pops(idxWidth - 1, 0)

  val faultReg  = RegInit(false.B)
  val faultBits = Reg(new HiveTrap)
  when(io.trapRetired) {
    faultReg := false.B
  }.elsewhen(headTrap) {
    faultReg  := true.B
    faultBits := io.trap.bits
  }
  io.fault.valid := headTrap || faultReg
  io.fault.bits  := Mux(headTrap, io.trap.bits, faultBits)

  assert(count <= depth.U)
}
