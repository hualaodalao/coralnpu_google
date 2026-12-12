package coralnpu

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import coralnpu.hive.HiveCmdQueue
import org.scalatest.freespec.AnyFreeSpec

class HiveDecodeTester(p: Parameters) extends Module {
  val io = IO(new Bundle {
    val inst  = Input(UInt(32.W))
    val undef = Output(Bool())
    val hive  = Output(Bool())
    val illegal = Output(Bool())
  })
  val d = DecodeInstruction(p, pipeline = 0, addr = 0.U, op = io.inst, csrFrm = 0.U)
  io.undef := d.undef
  io.hive := d.isHive()
  io.illegal := d.hiveIllegal()
}

class DispatchHiveInterlockSpec extends AnyFreeSpec with ChiselSim {
  private def qwr(rs1: Int, rs2: Int) = ((rs2 << 20) | (rs1 << 15) | (1 << 12) | 0x0b).U
  private val qrd                     = ((7 << 7) | (2 << 12) | 0x0b).U // rd = x7
  private def pc(i: Int)              = (0x1000 + 4 * i).U

  private def offer(dut: DispatchV2, lanes: UInt*): Unit = {
    dut.io.inst.zipWithIndex.foreach { case (inst, i) =>
      inst.bits.addr.poke(pc(i))
      if (i < lanes.size) {
        inst.valid.poke(true.B)
        inst.bits.inst.poke(lanes(i))
      } else {
        inst.valid.poke(false.B)
        inst.bits.inst.poke(0x13.U)
      }
    }
  }

  // The retirement buffer stands empty as it is when a Hive instruction may go.
  private def init(dut: DispatchV2, p: Parameters): Unit = {
    DispatchTestUtils.initialize(dut, p)
    dut.io.retirement_buffer_empty.poke(true.B)
  }

  "a Hive instruction does not wait for the retirement buffer, only for Queen's stale answers" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new DispatchV2(p)) { dut =>
      DispatchTestUtils.initialize(dut, p)
      dut.io.retirement_buffer_empty.poke(false.B)
      offer(dut, qwr(5, 6))
      dut.io.hive.get(0).valid.expect(true.B)
      dut.io.inst(0).ready.expect(true.B)

      dut.io.hiveStale.get.poke(true.B)
      dut.io.inst(0).ready.expect(false.B)

      offer(dut, 0x93.U) // addi x1, x0, 0
      dut.io.inst(0).ready.expect(true.B)

      offer(dut, 0x93.U, qwr(5, 6))
      dut.io.inst(1).ready.expect(false.B)
      dut.io.hiveStale.get.poke(false.B)
      dut.io.inst(1).ready.expect(true.B)
      dut.io.hive.get(1).valid.expect(true.B)
      dut.io.hive.get(1).bits.pc.expect(pc(1))
      dut.io.hive.get(1).bits.inst.expect(qwr(5, 6))
    }
  }

  "two lanes take a Hive instruction in one cycle, each with both operands" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new DispatchV2(p)) { dut =>
      init(dut, p)
      offer(dut, qwr(5, 6), qwr(7, 8))
      dut.io.hive.get(0).valid.expect(true.B)
      dut.io.hive.get(1).valid.expect(true.B)
      dut.io.hive.get(0).bits.pc.expect(pc(0))
      dut.io.hive.get(0).bits.inst.expect(qwr(5, 6))
      dut.io.hive.get(1).bits.pc.expect(pc(1))
      dut.io.inst(0).ready.expect(true.B)
      dut.io.inst(1).ready.expect(true.B)
      for (i <- 0 until 2) {
        dut.io.rs1Read(i).valid.expect(true.B)
        dut.io.rs2Read(i).valid.expect(true.B)
        dut.io.rdMark(i).valid.expect(false.B)
      }
      dut.io.rs1Read(0).addr.expect(5.U)
      dut.io.rs2Read(0).addr.expect(6.U)
      dut.io.rs1Read(1).addr.expect(7.U)
      dut.io.rs2Read(1).addr.expect(8.U)
      (2 until p.instructionLanes).foreach(i => dut.io.rs1Read(i).valid.expect(false.B))

      // A lane Queen holds back holds the lanes after it.
      dut.io.hive.get(0).ready.poke(false.B)
      dut.io.inst(0).ready.expect(false.B)
      dut.io.inst(1).ready.expect(false.B)
    }
  }

  "a lane Queen holds back does not hold an earlier lane" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new DispatchV2(p)) { dut =>
      init(dut, p)

      // Queen out of QRD slots: the write before the read still goes.
      offer(dut, qwr(5, 6), qrd)
      dut.io.hive.get(1).ready.poke(false.B)
      dut.io.inst(0).ready.expect(true.B)
      dut.io.inst(1).ready.expect(false.B)

      // The other way round the read is older and keeps the write behind it.
      offer(dut, qrd, qwr(5, 6))
      dut.io.hive.get(0).ready.poke(false.B)
      dut.io.hive.get(1).ready.poke(true.B)
      dut.io.inst(0).ready.expect(false.B)
      dut.io.inst(1).ready.expect(false.B)
    }
  }

  "a Hive instruction waits for a register an earlier lane of the same cycle writes" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new DispatchV2(p)) { dut =>
      init(dut, p)
      offer(dut, 0x00100293.U /* addi x5, x0, 1 */, qwr(5, 6))
      dut.io.inst(0).ready.expect(true.B)
      dut.io.inst(1).ready.expect(false.B)

      offer(dut, 0x00100413.U /* addi x8, x0, 1 */, qwr(5, 6))
      dut.io.inst(1).ready.expect(true.B)

      // x0 is never pending, and rs2 counts as well.
      dut.io.scoreboard.comb.poke((1 << 9).U)
      offer(dut, qwr(0, 0))
      dut.io.inst(0).ready.expect(true.B)
      offer(dut, qwr(0, 9))
      dut.io.inst(0).ready.expect(false.B)
    }
  }

  "a QRD marks its rd, which holds later readers and writers until Queen answers" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new DispatchV2(p)) { dut =>
      init(dut, p)
      offer(dut, qrd)
      dut.io.hive.get(0).valid.expect(true.B)
      dut.io.rdMark(0).valid.expect(true.B)
      dut.io.rdMark(0).addr.expect(7.U)
      dut.io.hiveQrd.get(0).expect(true.B)

      // A read into x0 takes no write.
      offer(dut, ((2 << 12) | 0x0b).U)
      dut.io.rdMark(0).valid.expect(false.B)
      dut.io.hiveQrd.get(0).expect(false.B)

      // A reader behind the read waits, also when x7 is only pending in the register file.
      offer(dut, qrd, 0x00038293.U /* addi x5, x7, 0 */)
      dut.io.inst(0).ready.expect(true.B)
      dut.io.inst(1).ready.expect(false.B)
      offer(dut, qwr(5, 6), 0x00038293.U)
      dut.io.inst(1).ready.expect(true.B)
      dut.io.scoreboard.comb.poke((1 << 7).U)
      offer(dut, qwr(5, 6), 0x00038293.U)
      dut.io.inst(1).ready.expect(false.B)

      // A later writer of the same register waits as well.
      dut.io.scoreboard.comb.poke(0.U)
      offer(dut, qrd, 0x00100393.U /* addi x7, x0, 1 */)
      dut.io.inst(1).ready.expect(false.B)
      offer(dut, qwr(5, 6), 0x00100393.U)
      dut.io.inst(1).ready.expect(true.B)

      // A read Queen does not take marks nothing.
      dut.io.hive.get(0).ready.poke(false.B)
      offer(dut, qrd)
      dut.io.rdMark(0).valid.expect(false.B)
      dut.io.hiveQrd.get(0).expect(false.B)
    }
  }

  "a Hive instruction waits for the answers Queen still owes to the instructions a trap dropped" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new DispatchV2(p)) { dut =>
      init(dut, p)
      dut.io.hiveStale.get.poke(true.B)
      offer(dut, qwr(5, 6))
      dut.io.hive.get(0).valid.expect(false.B)
      dut.io.inst(0).ready.expect(false.B)

      offer(dut, 0x93.U)
      dut.io.inst(0).ready.expect(true.B)

      dut.io.hiveStale.get.poke(false.B)
      offer(dut, qwr(5, 6))
      dut.io.hive.get(0).valid.expect(true.B)
    }
  }

  "an illegal Hive instruction traps from slot 0 and never reaches Queen" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new DispatchV2(p)) { dut =>
      init(dut, p)
      val bad = 0x4000400bL // funct3 = 4

      // Behind another instruction it waits; the instruction in front still goes.
      offer(dut, 0x93.U, bad.U)
      dut.io.inst(0).ready.expect(true.B)
      dut.io.inst(1).ready.expect(false.B)
      dut.io.hive.get(1).valid.expect(false.B)
      dut.io.hiveFault.get(0).expect(false.B)

      // At slot 0 it fires no unit, as an undef does not, so the retirement buffer takes it as
      // the no-fire fault entry and the lane behind it stays.
      offer(dut, bad.U, qwr(5, 6))
      dut.io.inst(0).ready.expect(false.B)
      dut.io.inst(1).ready.expect(false.B)
      dut.io.hiveFault.get(0).expect(true.B)
      dut.io.hive.get(0).valid.expect(false.B)
      dut.io.hive.get(1).valid.expect(false.B)

      offer(dut, qwr(5, 6))
      dut.io.hiveFault.get(0).expect(false.B)
    }
  }

  "a RUN goes alone and holds every lane until it has retired" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new DispatchV2(p)) { dut =>
      init(dut, p)
      val run = 0x2400300bL // RUN on GEMM

      offer(dut, qwr(5, 6), run.U)
      dut.io.inst(0).ready.expect(true.B)
      dut.io.hive.get(1).valid.expect(false.B)

      offer(dut, run.U, qwr(5, 6))
      dut.io.inst(0).ready.expect(true.B)
      dut.io.hive.get(0).valid.expect(true.B)
      dut.io.hive.get(1).valid.expect(false.B)
      dut.io.inst(1).ready.expect(false.B)

      dut.io.hiveRunActive.get.poke(true.B)
      offer(dut, 0x93.U)
      dut.io.inst(0).ready.expect(false.B)
      dut.io.hiveRunActive.get.poke(false.B)
      dut.io.inst(0).ready.expect(true.B)
    }
  }

  "the custom-0 opcode belongs to Hive" in {
    def check(dut: HiveDecodeTester, inst: Long, hive: Boolean, undef: Boolean): Unit = {
      dut.io.inst.poke(inst.U)
      dut.io.hive.expect(hive.B)
      dut.io.undef.expect(undef.B)
    }
    def checkIllegal(dut: HiveDecodeTester, inst: Long, illegal: Boolean): Unit = {
      dut.io.inst.poke(inst.U)
      dut.io.illegal.expect(illegal.B)
    }
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveDecodeTester(p)) { dut =>
      check(dut, 0x0062900bL, hive = true, undef = false)
      check(dut, 0x0000238bL, hive = true, undef = false)
      check(dut, 0x00000073L, hive = false, undef = false) // ecall
      check(dut, 0x00000013L, hive = false, undef = false) // nop
      check(dut, 0xffffffffL, hive = false, undef = true)

      // The rules QueenDsaDecoder.trapCause decides without its state.
      checkIllegal(dut, 0x0062900bL, illegal = false) // qwr
      checkIllegal(dut, 0x0000238bL, illegal = false) // qrd
      checkIllegal(dut, 0x2400300bL, illegal = false) // RUN on GEMM
      checkIllegal(dut, 0x4000400bL, illegal = true) // funct3 = 4
      checkIllegal(dut, 0x1c00300bL, illegal = true) // ctrl cmd 7
      checkIllegal(dut, 0x2c00300bL, illegal = true) // ctrl cmd 11
      checkIllegal(dut, 0x8000100bL, illegal = true) // endpoint VPU
      checkIllegal(dut, 0x0c00300bL, illegal = false) // signal timeline on GEMM
      checkIllegal(dut, 0x2800300bL, illegal = true) // sched-only cmd on GEMM
      checkIllegal(dut, 0xc000300bL, illegal = true) // ctrl qwr on SCHED
      checkIllegal(dut, 0xc400300bL, illegal = true) // no-sched cmd on SCHED
      checkIllegal(dut, 0x7e62880bL, illegal = true) // register base 63
      checkIllegal(dut, 0xe220300bL, illegal = true) // ctrl cmd 8 with bit 25
      checkIllegal(dut, 0x0000838bL, illegal = true) // qrd with a base register
    }
    val off = new Parameters()
    simulate(new HiveDecodeTester(off)) { dut =>
      check(dut, 0x0062900bL, hive = false, undef = true)
    }
  }

  "the fault manager turns the report into an illegal-instruction trap" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new FaultManager(p)) { dut =>
      dut.io.in.fault.foreach { f =>
        f.csr.poke(false.B)
        f.jal.poke(false.B)
        f.jalr.poke(false.B)
        f.bxx.poke(false.B)
        f.undef.poke(false.B)
      }
      dut.io.in.pc.zipWithIndex.foreach { case (x, i) => x.pc.poke(pc(i)) }
      dut.io.in.undef.foreach(_.inst.poke(0x13.U))
      dut.io.in.jal.foreach(_.target.poke(0.U))
      dut.io.in.jalr.foreach(_.target.poke(0.U))
      dut.io.in.fetchFault.valid.poke(false.B)
      dut.io.in.memory_fault.valid.poke(false.B)
      dut.io.out.valid.expect(false.B)

      dut.io.in.fault(2).hive.get.poke(true.B)
      dut.io.in.undef(2).inst.poke(qwr(5, 6))
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.mepc.expect(pc(2))
      dut.io.out.bits.mcause.expect(2.U)
      dut.io.out.bits.mtval.expect(qwr(5, 6))
      dut.io.out.bits.decode.expect(true.B)

      // Two faults in one cycle trap on the older lane.
      dut.io.in.fault(0).undef.poke(true.B)
      dut.io.in.undef(0).inst.poke(0x93.U)
      dut.io.out.bits.mepc.expect(pc(0))
      dut.io.out.bits.mtval.expect(0x93.U)
    }
  }
}

class HiveCmdQueueSpec extends AnyFreeSpec with ChiselSim {
  private val lanes = 4
  private def qwr(rs1: Int, rs2: Int) = ((rs2 << 20) | (rs1 << 15) | (1 << 12) | 0x0b).U
  private val qrdWord                = (7 << 7) | (2 << 12) | 0x0b // rd = x7
  private val qrd                    = qrdWord.U
  private def pc(i: Int)             = (0x1000 + 4 * i).U

  private def init(dut: HiveCmdQueue): Unit = {
    withdraw(dut)
    (0 until lanes).foreach { i =>
      dut.io.deq(i).ready.poke(true.B)
      dut.io.regReadIn(2 * i).valid.poke(false.B)
      dut.io.regReadIn(2 * i + 1).valid.poke(false.B)
    }
    dut.io.trap.valid.poke(false.B)
    dut.io.trapRetired.poke(false.B)
    dut.io.deqPtr.poke(0.U)
    dut.io.qrdRoom.poke(lanes.U)
  }

  private def withdraw(dut: HiveCmdQueue): Unit = {
    (0 until lanes).foreach(i => dut.io.enq(i).valid.poke(false.B))
  }

  // One entry per lane: its retirement buffer index and its encoding.
  private def offer(dut: HiveCmdQueue, entries: (Int, UInt)*): Unit = offerFrom(dut, 0, entries: _*)

  // The same, with the first entry on lane `from` and the lanes before it empty.
  private def offerFrom(dut: HiveCmdQueue, from: Int, entries: (Int, UInt)*): Unit = {
    entries.zipWithIndex.foreach { case ((tag, inst), n) =>
      val i = from + n
      dut.io.enq(i).valid.poke(true.B)
      dut.io.enq(i).bits.pc.poke(pc(i))
      dut.io.enq(i).bits.inst.poke(inst)
      dut.io.enqTag(i).poke(tag.U)
      dut.io.enqQrd(i).poke((inst.litValue == qrdWord).B)
    }
  }

  // The register file answers lane i's read the cycle after the enqueue.
  private def operands(dut: HiveCmdQueue, values: Int*): Unit = {
    values.zipWithIndex.foreach { case (v, i) =>
      dut.io.regReadIn(2 * i).valid.poke(true.B)
      dut.io.regReadIn(2 * i).bits.poke(v.U)
      dut.io.regReadIn(2 * i + 1).valid.poke(true.B)
      dut.io.regReadIn(2 * i + 1).bits.poke((v + 1).U)
    }
  }

  "an entry leaves once it is the oldest retirement buffer entry, with its operands" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveCmdQueue(p)) { dut =>
      init(dut)
      offer(dut, (3, qwr(5, 6)))
      dut.io.enq(0).ready.expect(true.B)
      dut.io.deq(0).valid.expect(false.B)
      dut.clock.step()
      withdraw(dut)
      dut.io.deq(0).valid.expect(false.B)

      operands(dut, 0x111)
      dut.io.deqPtr.poke(3.U)
      dut.io.deq(0).valid.expect(true.B)
      dut.io.deq(0).bits.pc.expect(pc(0))
      dut.io.deq(0).bits.inst.expect(qwr(5, 6))
      dut.io.done(0).valid.expect(true.B)
      dut.io.done(0).bits.expect(3.U)
      dut.io.deqQrd(0).valid.expect(false.B)
      dut.clock.step()
      dut.io.regReadOut(0).valid.expect(true.B)
      dut.io.regReadOut(0).bits.expect(0x111.U)
      dut.io.regReadOut(1).valid.expect(true.B)
      dut.io.regReadOut(1).bits.expect(0x112.U)
      dut.io.deq(0).valid.expect(false.B)
    }
  }

  "entries adjacent in the retirement buffer leave together, each with its own operands" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveCmdQueue(p)) { dut =>
      init(dut)
      offer(dut, (10, qwr(5, 6)), (11, qwr(7, 8)), (12, qrd), (13, qwr(9, 10)))
      dut.clock.step()
      withdraw(dut)
      operands(dut, 0x100, 0x200, 0x300, 0x400)
      dut.io.deqPtr.poke(10.U)
      for (i <- 0 until lanes) {
        dut.io.deq(i).valid.expect(true.B)
        dut.io.deq(i).bits.pc.expect(pc(i))
        dut.io.done(i).valid.expect(true.B)
        dut.io.done(i).bits.expect((10 + i).U)
      }
      dut.io.deqQrd(2).valid.expect(true.B)
      dut.io.deqQrd(2).bits.expect(7.U)
      dut.clock.step()
      for (i <- 0 until lanes) {
        dut.io.regReadOut(2 * i).bits.expect((0x100 * (i + 1)).U)
        dut.io.regReadOut(2 * i + 1).bits.expect((0x100 * (i + 1) + 1).U)
        dut.io.regReadOut(2 * i).valid.expect(true.B)
      }
    }
  }

  "an empty earlier lane leaves no hole, and its entry leaves once it is the oldest" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveCmdQueue(p)) { dut =>
      init(dut)
      offerFrom(dut, 1, (3, qwr(5, 6)))
      dut.io.enq(1).ready.expect(true.B)
      dut.clock.step()
      withdraw(dut)
      dut.io.deqPtr.poke(3.U)
      dut.io.deq(0).valid.expect(true.B)
      dut.io.deq(0).bits.pc.expect(pc(1))
      dut.io.deq(0).bits.inst.expect(qwr(5, 6))
      dut.io.done(0).valid.expect(true.B)
      dut.io.done(0).bits.expect(3.U)
    }
  }

  "a gap in the retirement buffer holds the entry behind it" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveCmdQueue(p)) { dut =>
      init(dut)
      offer(dut, (5, qwr(5, 6)), (7, qwr(7, 8)))
      dut.clock.step()
      withdraw(dut)
      operands(dut, 0x100, 0x200)
      dut.io.deqPtr.poke(5.U)
      dut.io.deq(0).valid.expect(true.B)
      dut.io.deq(1).valid.expect(false.B)
      dut.clock.step()
      dut.io.deqPtr.poke(7.U)
      dut.io.deq(0).valid.expect(true.B)
      dut.io.deq(0).bits.inst.expect(qwr(7, 8))
    }
  }

  "a lane Queen holds back holds the lanes after it" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveCmdQueue(p)) { dut =>
      init(dut)
      offer(dut, (0, qwr(5, 6)), (1, qwr(7, 8)))
      dut.clock.step()
      withdraw(dut)
      operands(dut, 0x100, 0x200)
      dut.io.deq(0).ready.poke(false.B)
      dut.io.deq(0).valid.expect(true.B)
      dut.io.deq(1).valid.expect(false.B)
      dut.io.done(0).valid.expect(false.B)
    }
  }

  "a read waits for a free writeback entry" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveCmdQueue(p)) { dut =>
      init(dut)
      dut.io.qrdRoom.poke(0.U)
      offer(dut, (0, qrd))
      dut.clock.step()
      withdraw(dut)
      operands(dut, 0x100)
      dut.io.deq(0).valid.expect(false.B)
      dut.io.qrdRoom.poke(1.U)
      dut.io.deq(0).valid.expect(true.B)
      dut.io.deqQrd(0).valid.expect(true.B)
      dut.io.deqQrd(0).bits.expect(7.U)
    }
  }

  "Queen's report drops the head entry and raises a fault until the trap retires" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveCmdQueue(p)) { dut =>
      init(dut)
      offer(dut, (0, qwr(5, 6)), (1, qwr(7, 8)), (2, qrd))
      dut.clock.step()
      withdraw(dut)
      operands(dut, 0x100, 0x200, 0x300)
      dut.io.deq(0).ready.poke(false.B)

      // Queen's report is combinational on the head it is offered, and comes with its
      // ready held back (as Queen does for an illegal instruction), so the head stays
      // offered, is not taken, and the report pops it.
      dut.io.trap.valid.poke(true.B)
      dut.io.trap.bits.pc.poke(pc(0))
      dut.io.trap.bits.inst.poke(qwr(5, 6))
      dut.io.deq(0).valid.expect(true.B)
      dut.io.done(0).valid.expect(false.B)
      dut.io.deq(1).valid.expect(false.B)
      dut.io.fault.valid.expect(true.B)
      dut.io.fault.bits.pc.expect(pc(0))
      dut.io.fault.bits.inst.expect(qwr(5, 6))
      dut.clock.step()

      // The entries behind are younger than the trapping one and wait for the trap; the
      // report stays until the trap retires, which empties the queue.
      dut.io.trap.valid.poke(false.B)
      dut.io.deq(0).valid.expect(false.B)
      dut.io.fault.valid.expect(true.B)
      dut.io.fault.bits.pc.expect(pc(0))
      dut.clock.step()
      dut.io.trapRetired.poke(true.B)
      dut.clock.step()
      dut.io.trapRetired.poke(false.B)
      dut.io.deq(0).valid.expect(false.B)
      dut.io.fault.valid.expect(false.B)
    }
  }

  "the queue holds eight entries" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveCmdQueue(p)) { dut =>
      init(dut)
      offer(dut, (20, qwr(5, 6)), (21, qwr(5, 6)), (22, qwr(5, 6)), (23, qwr(5, 6)))
      dut.clock.step()
      withdraw(dut)
      offer(dut, (24, qwr(5, 6)), (25, qwr(5, 6)), (26, qwr(5, 6)), (27, qwr(5, 6)))
      dut.io.enq(3).ready.expect(true.B)
      dut.clock.step()
      withdraw(dut)
      offer(dut, (28, qwr(5, 6)), (29, qwr(5, 6)))
      dut.io.enq(0).ready.expect(false.B)
      dut.io.enq(1).ready.expect(false.B)
      dut.io.deq(0).valid.expect(false.B)
    }
  }
}
