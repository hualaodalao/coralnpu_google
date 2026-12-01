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

class HiveQrdWritebackSpec extends AnyFreeSpec with ChiselSim {
  private def issue(dut: HiveQrdWriteback, rds: Int*): Unit = {
    dut.io.issue.zipWithIndex.foreach { case (x, i) =>
      x.valid.poke((i < rds.size).B)
      if (i < rds.size) x.bits.poke(rds(i).U)
    }
  }

  private def idle(dut: HiveQrdWriteback, value: Boolean): Unit = dut.io.idle.poke(value.B)

  private def init(dut: HiveQrdWriteback): Unit = {
    issue(dut)
    dut.io.resp.valid.poke(false.B)
    dut.io.resp.bits.addr.poke(0.U)
    dut.io.resp.bits.data.poke(0.U)
    dut.io.flush.poke(false.B)
    dut.io.rd.ready.poke(true.B)
    idle(dut, false)
  }

  private def answer(dut: HiveQrdWriteback, rd: Int, data: Long): Unit = {
    dut.io.resp.valid.poke(true.B)
    dut.io.resp.bits.addr.poke(rd.U)
    dut.io.resp.bits.data.poke(data.U)
    dut.clock.step()
    dut.io.resp.valid.poke(false.B)
  }

  private def expectWrite(dut: HiveQrdWriteback, rd: Int, data: Long): Unit = {
    dut.io.rd.valid.expect(true.B)
    dut.io.rd.bits.addr.expect(rd.U)
    dut.io.rd.bits.data.expect(data.U)
  }

  private def expectNoWrite(dut: HiveQrdWriteback): Unit = dut.io.rd.valid.expect(false.B)

  "each answer becomes one write to the register it names" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveQrdWriteback(p)) { dut =>
      init(dut)
      issue(dut, 5, 6, 7, 8)
      dut.clock.step()
      issue(dut)
      dut.clock.step()
      expectNoWrite(dut)

      answer(dut, 8, 0x8888L)
      expectWrite(dut, 8, 0x8888L)
      answer(dut, 5, 0x1111L)
      expectWrite(dut, 5, 0x1111L)
      dut.clock.step()
      answer(dut, 7, 0x7777L)
      expectWrite(dut, 7, 0x7777L)
      answer(dut, 6, 0x6666L)
      expectWrite(dut, 6, 0x6666L)
      dut.clock.step()
      expectNoWrite(dut)

      // The entries are free again for the next group of reads.
      issue(dut, 5)
      dut.clock.step()
      issue(dut)
      answer(dut, 5, 0x2222L)
      expectWrite(dut, 5, 0x2222L)
    }
  }

  "writes wait for the register file port" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveQrdWriteback(p)) { dut =>
      init(dut)
      dut.io.rd.ready.poke(false.B)
      issue(dut, 5, 6)
      dut.clock.step()
      issue(dut)
      answer(dut, 6, 0x66L)
      answer(dut, 5, 0x55L)
      dut.clock.step(3)
      dut.io.rd.ready.poke(true.B)
      expectWrite(dut, 5, 0x55L)
      dut.clock.step()
      expectWrite(dut, 6, 0x66L)
      dut.clock.step()
      expectNoWrite(dut)
    }
  }

  "a read Queen never answers writes zero once Queen is idle" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveQrdWriteback(p)) { dut =>
      init(dut)
      issue(dut, 5, 6)
      dut.clock.step()
      issue(dut)
      answer(dut, 6, 0x66L)
      expectWrite(dut, 6, 0x66L)
      dut.clock.step()
      expectNoWrite(dut)

      idle(dut, true)
      dut.clock.step()
      expectWrite(dut, 5, 0L)
      idle(dut, false)

      // Idle in the cycle a read leaves says nothing about that read.
      dut.clock.step()
      idle(dut, true)
      issue(dut, 9)
      dut.clock.step()
      issue(dut)
      idle(dut, false)
      expectNoWrite(dut)
      answer(dut, 9, 0x99L)
      expectWrite(dut, 9, 0x99L)
    }
  }

  "a trap drops the reads taken and swallows the answers still coming" in {
    val p = new Parameters()
    p.hive.enable = true
    simulate(new HiveQrdWriteback(p)) { dut =>
      init(dut)
      issue(dut, 5, 6)
      dut.clock.step()
      issue(dut)
      dut.io.flush.poke(true.B)
      dut.clock.step()
      dut.io.flush.poke(false.B)
      dut.io.stale.expect(true.B)
      expectNoWrite(dut)

      answer(dut, 5, 0x55L)
      expectNoWrite(dut)
      dut.io.stale.expect(true.B)
      answer(dut, 6, 0x66L)
      expectNoWrite(dut)
      dut.clock.step()
      dut.io.stale.expect(false.B)

      // A read Queen drops by erroring never answers; Queen going idle ends the wait.
      issue(dut, 5)
      dut.clock.step()
      issue(dut)
      dut.io.flush.poke(true.B)
      dut.clock.step()
      dut.io.flush.poke(false.B)
      dut.io.stale.expect(true.B)
      idle(dut, true)
      dut.clock.step()
      dut.io.stale.expect(false.B)
      idle(dut, false)

      // A read taken in the cycle of the trap is gone from the retirement buffer as well.
      dut.io.flush.poke(true.B)
      issue(dut, 7)
      dut.clock.step()
      dut.io.flush.poke(false.B)
      issue(dut)
      dut.io.stale.expect(true.B)
      answer(dut, 7, 0x77L)
      expectNoWrite(dut)
      dut.clock.step()
      dut.io.stale.expect(false.B)

      // Nothing outstanding: the next Hive instructions go right away.
      dut.io.flush.poke(true.B)
      dut.clock.step()
      dut.io.flush.poke(false.B)
      dut.io.stale.expect(false.B)
    }
  }
}
