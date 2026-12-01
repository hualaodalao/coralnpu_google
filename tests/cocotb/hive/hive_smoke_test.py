# Copyright 2026 Google LLC
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import struct
from collections import deque

import cocotb
import numpy as np
from bazel_tools.tools.python.runfiles import runfiles
from cocotb.queue import Queue
from cocotb.triggers import RisingEdge

from coralnpu_test_utils.coralflow.runner import coralflow_main, coralflow_test

HIVE_MASTER_PORTS = 11
AXI_DATA_BYTES = 16
SLVERR = 2


class HiveMasterMemory:
  """AXI slave behind one Hive master port, backed by the testbench memory."""

  def __init__(self, dut, index, memory, base_addr):
    self.dut = dut
    self.prefix = f'io_axi_hive_master_{index}'
    self.memory = memory
    self.base_addr = base_addr
    self.read_beats = 0
    self.write_beats = 0
    self.write_bytes = 0
    self.errors = 0
    self._rfifo = Queue()
    self._bfifo = Queue()
    self._wfifo = deque()
    self._afifo = deque()
    self._handles = {}

  def _sig(self, name):
    sig = self._handles.get(name)
    if sig is None:
      sig = self.dut[f'{self.prefix}_{name}']
      self._handles[name] = sig
    return sig

  def _u(self, name):
    return int(self._sig(name).value)

  def _bytes(self, name):
    return int(self._sig(name).value).to_bytes(AXI_DATA_BYTES, 'little')

  async def run(self):
    s = self._sig
    clk = self.dut.io_aclk
    s('read_addr_ready').value = 1
    s('write_addr_ready').value = 1
    s('write_data_ready').value = 1
    s('write_resp_ready').value = 1
    s('read_data_valid').value = 0
    rvalid = False
    bvalid = False
    while True:
      await RisingEdge(clk)
      if rvalid and self._u('read_data_ready'):
        rvalid = False
        self.read_beats += 1
      if bvalid and self._u('write_resp_ready'):
        bvalid = False
      if self._u('read_addr_valid') and self._u('read_addr_ready'):
        addr = self._u('read_addr_bits_addr')
        rid = self._u('read_addr_bits_id')
        beats = self._u('read_addr_bits_len') + 1
        size = 1 << self._u('read_addr_bits_size')
        addr -= addr % size
        ok = self._in_memory(addr, beats * size)
        for i in range(beats):
          await self._rfifo.put((addr, size, i, beats - 1, ok, rid))
        if not ok:
          self.errors += 1
      if self._u('write_addr_valid') and self._u('write_addr_ready'):
        addr = self._u('write_addr_bits_addr')
        size = 1 << self._u('write_addr_bits_size')
        addr -= addr % size
        ok = self._in_memory(addr, AXI_DATA_BYTES)
        self._afifo.append((addr, size, ok, self._u('write_addr_bits_id')))
        if not ok:
          self.errors += 1
      if self._u('write_data_valid') and self._u('write_data_ready'):
        self.write_beats += 1
        self._wfifo.append((self._bytes('write_data_bits_data'),
                            self._u('write_data_bits_strb'),
                            self._u('write_data_bits_last')))
      if self._afifo and self._wfifo:
        addr, size, ok, wid = self._afifo.popleft()
        data, strb, last = self._wfifo.popleft()
        if ok:
          for lane in range(AXI_DATA_BYTES):
            if (strb >> lane) & 1:
              self.memory[addr - self.base_addr + lane] = data[lane]
              self.write_bytes += 1
        if last:
          self._bfifo.put_nowait((ok, wid))
        else:
          self._afifo.appendleft((addr + size, size, ok, wid))
      # Each beat stays driven until the master accepts it.
      if not rvalid and not self._rfifo.empty():
        addr, size, beat, last, ok, rid = self._rfifo.get_nowait()
        off = addr - self.base_addr + beat * size
        line = bytes(self.memory[off:off + AXI_DATA_BYTES])
        line = line.ljust(AXI_DATA_BYTES, b'\0')
        self._sig('read_data_bits_data').value = (
            cocotb.types.LogicArray.from_bytes(line, byteorder='little'))
        self._sig('read_data_bits_id').value = rid
        self._sig('read_data_bits_resp').value = 0 if ok else SLVERR
        self._sig('read_data_bits_last').value = int(beat == last)
        rvalid = True
      if not bvalid and not self._bfifo.empty():
        ok, wid = self._bfifo.get_nowait()
        self._sig('write_resp_bits_id').value = wid
        self._sig('write_resp_bits_resp').value = 0 if ok else SLVERR
        bvalid = True
      self._sig('read_data_valid').value = int(rvalid)
      self._sig('write_resp_valid').value = int(bvalid)

  def _in_memory(self, addr, nbytes):
    off = addr - self.base_addr
    return 0 <= off and off + nbytes <= self.memory.size


async def _watch_core_master(core_mini_axi, counters):
  dut = core_mini_axi.dut
  while True:
    await RisingEdge(dut.io_aclk)
    for key, sig in (('ar', dut.io_axi_master_read_addr_valid),
                     ('aw', dut.io_axi_master_write_addr_valid)):
      if int(sig.value) and int(dut[f'io_axi_master_{"read" if key == "ar" else "write"}_addr_ready'].value):
        counters[key] += 1


def _qwr1_word(addr, rs1):
  return (1 << 30) | (addr << 20) | (rs1 << 15) | (1 << 12) | 0x0b


# The four adjacent QWRs that set up copy 2 (FB_COPY4 in the C program), in program
# order: shape, src, dst, addr_hi.
COPY4_WORDS = tuple(_qwr1_word(addr, rs1) for addr, rs1 in
                    ((0x08, 10), (0x03, 11), (0x04, 12), (0x05, 13)))


async def _watch_hive_issue(core_mini_axi, stats):
  """Track how many of the copy-2 QWRs the command queue hands Queen in one cycle."""
  queue = core_mini_axi.dut['core']['score']['hiveCmdQueue']
  valid = [queue[f'io_deq_{i}_valid'] for i in range(4)]
  insts = [queue[f'io_deq_{i}_bits_inst'] for i in range(4)]
  while True:
    await RisingEdge(core_mini_axi.dut.io_aclk)
    words = tuple(int(insts[i].value) for i in range(4) if int(valid[i].value))
    seen = [w for w in words if w in COPY4_WORDS]
    if seen:
      stats['cycles'] += 1
      stats['max_lanes'] = max(stats['max_lanes'], len(seen))
      stats.setdefault('words', words)


def _u32s(raw):
  b = bytes(np.asarray(raw, dtype=np.uint8).tobytes())
  return struct.unpack(f'<{len(b) // 4}I', b)


@coralflow_test
async def hive_smoke_test(fixture):
  """Hive DSA: register access, ForagerBee copy, WorkerBee GEMM, traps."""
  core = fixture.core_mini_axi
  dut = core.dut
  base = core.memory_base_addr
  assert hasattr(dut, 'io_axi_hive_master_0_read_addr_valid'), (
      'DUT has no Hive master ports; use the HiveCoreMiniAxi model')

  masters = [HiveMasterMemory(dut, i, core.memory, base)
             for i in range(HIVE_MASTER_PORTS)]
  for m in masters:
    cocotb.start_soon(m.run())
  core_master = {'ar': 0, 'aw': 0}
  cocotb.start_soon(_watch_core_master(core, core_master))
  hive_issue = {'cycles': 0, 'max_lanes': 0}
  cocotb.start_soon(_watch_hive_issue(core, hive_issue))

  r = runfiles.Create()
  await fixture.load_elf_and_lookup_symbols(
      r.Rlocation('coralnpu_hw/tests/cocotb/hive/hive_smoke_test.elf'),
      ['hive_results', 'hive_trap_count'])

  # Test data in external memory, 32-byte aligned like the DSA bus beats.
  fb_src1 = bytes(((i * 7 + 3) & 0xFF) for i in range(512))
  fb_src2 = bytes(((i * 5 + 11) & 0xFF) for i in range(256))
  wb_a = np.array([(i * 13 + 5) % 127 - 64 for i in range(8 * 32)],
                  dtype=np.int8)
  # B is stored transposed: BT[n][k] = B[k][n].
  wb_bt = np.array([(i * 11 + 7) % 101 - 50 for i in range(16 * 32)],
                   dtype=np.int8)
  wb_ref = np.zeros((8, 16), dtype=np.int64)
  for m in range(8):
    for n in range(16):
      wb_ref[m, n] = sum(int(wb_a[m * 32 + k]) * int(wb_bt[n * 32 + k])
                         for k in range(32))
  await fixture.write(0x20001000, np.frombuffer(fb_src1, dtype=np.uint8))
  await fixture.write(0x20003000, np.frombuffer(fb_src2, dtype=np.uint8))
  await fixture.write(0x20005000, wb_a)
  await fixture.write(0x20006000, wb_bt)
  for addr, size in ((0x20002000, 1024), (0x20004000, 512),
                     (0x20007000, 512)):
    await fixture.write(addr, np.full(size, 0xEE, dtype=np.uint8))

  core_master_before = dict(core_master)
  cycles = await fixture.run_to_halt(timeout_cycles=3000000)
  core_master_during = {k: core_master[k] - core_master_before[k]
                        for k in core_master}
  cocotb.log.info(f'Cycle count: {cycles}')

  names = (
      'sched_idle_reset', 'fault_valid_reset', 'rb_shape', 'rb_src', 'rb_dst',
      'rb_ctrl', 'dma1_poll_iters', 'dma1_status', 'dma1_int_raw',
      'sched_idle_after_dma1', 'fault_valid_after_dma1',
      'trap_mcause_funct3', 'trap_mcause_run_sched', 'trap_mcause_qwr2_63',
      'fault_valid_after_bad_qrd', 'fault_kind_after_bad_qrd',
      'fault_endpoint_after_bad_qrd', 'fault_valid_after_clear',
      'sched_idle_after_clear', 'dma2_poll_iters', 'dma2_status',
      'dma2_rb_shape', 'dma2_rb_src', 'dma2_rb_dst', 'dma2_rb_hi',
      'sched_idle_after_dma2', 'fault_valid_after_dma2', 'gemm_status',
      'gemm_err', 'gemm_int_raw', 'sched_idle_after_gemm',
      'fault_valid_after_gemm', 'rvv_sum', 'ret')
  vals = dict(zip(names, _u32s(await fixture.read('hive_results', len(names) * 4))))
  for k, v in vals.items():
    cocotb.log.info(f'{k}: {v:#x}')
  trap_count = int(await fixture.read_word('hive_trap_count'))
  cocotb.log.info(f'hive_trap_count: {trap_count}')
  for i, m in enumerate(masters):
    cocotb.log.info(f'hive master {i}: reads={m.read_beats} writes={m.write_beats} '
                 f'write_bytes={m.write_bytes} errors={m.errors}')
  cocotb.log.info(f'core master during program: {core_master_during}')
  cocotb.log.info(f'copy-2 QWRs on the Queen lanes: {hive_issue}')

  def mem(addr, size):
    return bytes(core.memory[addr - base:addr - base + size])

  # Register access.
  # SCHED IDLE (0x6C) is read with a QRD that itself keeps QueenSchedCtrl active, so the
  # readback is always 0; the reads above only check that the SCHED port answers without a
  # fault, and idleness is sampled from the HiveCore output below.
  assert vals['fault_valid_reset'] == 0
  assert vals['rb_shape'] == 512
  assert vals['rb_src'] == 0x20001000, 'QWR2 reg0 readback'
  assert vals['rb_dst'] == 0x20002000, 'QWR2 reg1 readback'
  assert vals['rb_ctrl'] == 0xCC8
  # The four adjacent QWRs reached Queen in one cycle, in program order.
  assert hive_issue == {'cycles': 1, 'max_lanes': 4, 'words': COPY4_WORDS}, hive_issue
  assert vals['dma2_rb_shape'] == 256, 'adjacent QWR shape readback'
  assert vals['dma2_rb_src'] == 0x20003000, 'adjacent QWR src readback'
  assert vals['dma2_rb_dst'] == 0x20004000, 'adjacent QWR dst readback'
  assert vals['dma2_rb_hi'] == 0, 'adjacent QWR addr_hi readback'

  # ForagerBee copy 1.
  assert vals['dma1_poll_iters'] != 200000, 'DMA never went idle'
  assert vals['dma1_status'] & 0x2
  assert mem(0x20002000, 512) == fb_src1, 'copy 1 data mismatch'
  assert mem(0x20002000 + 512, 512) == b'\xee' * 512, 'copy 1 overwrote past len'
  assert mem(0x20001000, 512) == fb_src1, 'copy 1 corrupted source'
  assert vals['dma1_int_raw'] == 0, 'DMA raised an error interrupt'
  assert vals['fault_valid_after_dma1'] == 0

  # Illegal instructions trap synchronously with mcause=2.
  assert trap_count == 3, f'expected 3 traps, got {trap_count}'
  for k in ('trap_mcause_funct3', 'trap_mcause_run_sched',
            'trap_mcause_qwr2_63'):
    assert vals[k] == 2, f'{k}: expected illegal instruction (2)'

  # QRD read error: no writeback, async fault kind=4 on the DMA endpoint.
  assert vals['fault_valid_after_bad_qrd'] == 1
  assert vals['fault_kind_after_bad_qrd'] == 4
  assert vals['fault_endpoint_after_bad_qrd'] == 1
  assert vals['fault_valid_after_clear'] == 0

  # Copy 2 after fault recovery, completion via QCTRL FENCE.
  assert vals['dma2_status'] & 0x2
  assert mem(0x20004000, 256) == fb_src2, 'copy 2 data mismatch'
  assert vals['fault_valid_after_dma2'] == 0

  # WorkerBee INT8 GEMM with INT32 output.
  assert vals['gemm_err'] == 0, f'WorkerBee errCode {vals["gemm_err"]}'
  assert not vals['gemm_status'] & 0x5, 'WorkerBee still busy after FENCE'
  got = np.frombuffer(mem(0x20007000, 512), dtype=np.int32).reshape(8, 16)
  assert np.array_equal(got.astype(np.int64), wb_ref), (
      f'GEMM mismatch\n got={got}\n ref={wb_ref}')
  assert vals['gemm_int_raw'] == 0, 'WorkerBee raised a DMA error interrupt'
  assert vals['fault_valid_after_gemm'] == 0

  # RVV next to Hive: 16 x (i + 100).
  assert vals['rvv_sum'] == sum(i + 100 for i in range(16))
  assert vals['ret'] == 0
  assert int(dut['core']['hiveCore']['io_idle'].value) == 1, 'Hive not idle after halt'

  # DSA traffic used only the Hive masters; the core master stayed idle while
  # the program ran (the debug-module accesses above happen before/after).
  assert core_master_during == {'ar': 0, 'aw': 0}, (
      f'core master carried {core_master_during} transactions during the program')
  assert sum(m.read_beats for m in masters) > 0
  dma_writes = sum(m.write_bytes for m in masters)
  assert dma_writes >= 512 + 256, f'hive masters wrote {dma_writes} bytes'
  assert all(m.errors == 0 for m in masters), 'Hive master accessed outside memory'
  cocotb.log.info('All Hive smoke tests passed!')


if __name__ == '__main__':
  coralflow_main()
