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

import cocotb
import numpy as np
from bazel_tools.tools.python.runfiles import runfiles
from cocotb.triggers import RisingEdge

from coralnpu_test_utils.coralflow.runner import coralflow_main, coralflow_test
from hive_smoke_test import HIVE_MASTER_PORTS, HiveMasterMemory

DMA = 1 << 30


def _qwr1(addr, rs1):
  return DMA | (addr << 20) | (rs1 << 15) | (1 << 12) | 0x0b


def _qwr2(base, rs1, rs2):
  return DMA | (base << 25) | (rs2 << 20) | (rs1 << 15) | 0x0b


# The three groups of four adjacent writes in hive_qwr4_test.cc, each in
# program order.
GROUPS = {
    'g1: 4 x QWR1 (a0..a3)': tuple(_qwr1(addr, rs1) for addr, rs1 in
                                   ((0x08, 10), (0x03, 11), (0x04, 12),
                                    (0x05, 13))),
    'g2: QWR2 QWR1 QWR2 QWR1': (_qwr2(0x09, 14, 15), _qwr1(0x0b, 8),
                                _qwr2(0x0c, 16, 17), _qwr1(0x0e, 9)),
    'g3: 4 x QWR2 (s2..s9)': tuple(_qwr2(base, rs1, rs2) for base, rs1, rs2 in
                                   ((0x10, 18, 19), (0x12, 20, 21),
                                    (0x14, 22, 23), (0x16, 24, 25))),
}
GROUP_OF_WORD = {w: name for name, words in GROUPS.items() for w in words}

FB_SRC, FB_DST, FB_LEN = 0x20008000, 0x20009000, 128
G2_EXPECTED = (0x11110000, 0x11110001, 0x11110002, 0x11110004, 0x11110005,
               0x11110003)
G3_EXPECTED = tuple(0x22220000 + i for i in range(8))


async def _watch_hive(core_mini_axi, stage, stats):
  """Per cycle, which group members fire on the Hive lanes at one stage.

  stage 'dispatch' is Dispatch's io_hive (Score lanes); 'queen' is the command
  queue's deq (what Queen accepts). Each group records, for every cycle it had
  a member on the lanes, the members as (lane, index in the group).
  """
  dut = core_mini_axi.dut
  score = dut['core']['score']
  if stage == 'dispatch':
    mod, prefix = score['dispatch'], 'io_hive_'
  else:
    mod, prefix = score['hiveCmdQueue'], 'io_deq_'
  valid = [mod[f'{prefix}{i}_valid'] for i in range(4)]
  ready = [mod[f'{prefix}{i}_ready'] for i in range(4)]
  insts = [mod[f'{prefix}{i}_bits_inst'] for i in range(4)]
  while True:
    await RisingEdge(dut.io_aclk)
    fired = {}
    for lane in range(4):
      if int(valid[lane].value) and int(ready[lane].value):
        name = GROUP_OF_WORD.get(int(insts[lane].value))
        if name is not None:
          fired.setdefault(name, []).append((lane, GROUPS[name].index(
              int(insts[lane].value))))
    for name, members in fired.items():
      entry = stats[name]
      entry['cycles'] += 1
      entry['max_lanes'] = max(entry['max_lanes'], len(members))
      entry['per_cycle'].append(members)


def _u32s(raw):
  b = bytes(np.asarray(raw, dtype=np.uint8).tobytes())
  return struct.unpack(f'<{len(b) // 4}I', b)


def _new_stats():
  return {name: {'cycles': 0, 'max_lanes': 0, 'per_cycle': []}
          for name in GROUPS}


@coralflow_test
async def hive_qwr4_test(fixture):
  """Four Hive register writes leave the four lanes in one cycle."""
  core = fixture.core_mini_axi
  dut = core.dut
  base = core.memory_base_addr
  assert hasattr(dut, 'io_axi_hive_master_0_read_addr_valid'), (
      'DUT has no Hive master ports; use the HiveCoreMiniAxi model')

  masters = [HiveMasterMemory(dut, i, core.memory, base)
             for i in range(HIVE_MASTER_PORTS)]
  for m in masters:
    cocotb.start_soon(m.run())
  dispatch, queen = _new_stats(), _new_stats()
  cocotb.start_soon(_watch_hive(core, 'dispatch', dispatch))
  cocotb.start_soon(_watch_hive(core, 'queen', queen))

  r = runfiles.Create()
  await fixture.load_elf_and_lookup_symbols(
      r.Rlocation('coralnpu_hw/tests/cocotb/hive/hive_qwr4_test.elf'),
      ['hive_results', 'hive_trap_count'])

  fb_src = bytes(((i * 3 + 1) & 0xFF) for i in range(FB_LEN))
  await fixture.write(FB_SRC, np.frombuffer(fb_src, dtype=np.uint8))
  await fixture.write(FB_DST, np.full(FB_LEN + 64, 0xEE, dtype=np.uint8))

  cycles = await fixture.run_to_halt(timeout_cycles=3000000)
  cocotb.log.info(f'Cycle count: {cycles}')

  names = ('g1_rb0', 'g1_rb1', 'g1_rb2', 'g1_rb3', 'g1_status',
           'g2_rb0', 'g2_rb1', 'g2_rb2', 'g2_rb3', 'g2_rb4', 'g2_rb5',
           'g3_rb0', 'g3_rb1', 'g3_rb2', 'g3_rb3', 'g3_rb4', 'g3_rb5',
           'g3_rb6', 'g3_rb7', 'fault_valid', 'ret')
  vals = dict(zip(names, _u32s(await fixture.read('hive_results', len(names) * 4))))
  for k, v in vals.items():
    cocotb.log.info(f'{k}: {v:#x}')
  trap_count = int(await fixture.read_word('hive_trap_count'))
  cocotb.log.info(f'hive_trap_count: {trap_count}')

  for stage, stats in (('dispatch', dispatch), ('queen', queen)):
    for name, s in stats.items():
      cocotb.log.info(f'{stage:8s} {name}: cycles={s["cycles"]} max_lanes={s["max_lanes"]} '
                      f'per_cycle={s["per_cycle"]}')

  # Group 1: the copy set up by four QWR1 from four lanes really ran.
  assert vals['g1_rb0'] == FB_LEN, 'QWR1 shape readback'
  assert vals['g1_rb1'] == FB_SRC, 'QWR1 src readback'
  assert vals['g1_rb2'] == FB_DST, 'QWR1 dst readback'
  assert vals['g1_rb3'] == 0, 'QWR1 addr_hi readback'
  assert vals['g1_status'] & 0x2, 'ForagerBee never went idle after FENCE'
  mem = lambda addr, size: bytes(core.memory[addr - base:addr - base + size])
  assert mem(FB_DST, FB_LEN) == fb_src, 'copy data mismatch'
  assert mem(FB_DST + FB_LEN, 64) == b'\xee' * 64, 'copy overwrote past len'

  # Group 2: QWR2 writes the base slot from rs1 and the next slot from rs2.
  g2 = [vals[f'g2_rb{i}'] for i in range(6)]
  assert tuple(g2) == G2_EXPECTED, f'QWR2/QWR1 slots 0x09..0x0E: {g2}'
  g3 = [vals[f'g3_rb{i}'] for i in range(8)]
  assert tuple(g3) == G3_EXPECTED, f'QWR2 slots 0x10..0x17: {g3}'

  assert trap_count == 0, f'unexpected traps: {trap_count}'
  assert vals['fault_valid'] == 0, 'SCHED fault after the writes'
  assert vals['ret'] == 0
  assert int(dut['core']['hiveCore']['io_idle'].value) == 1, 'Hive not idle after halt'
  assert all(m.errors == 0 for m in masters), 'Hive master accessed outside memory'

  # Every group went through each stage as a whole: all four members, one cycle.
  for stage, stats in (('dispatch', dispatch), ('queen', queen)):
    for name, words in GROUPS.items():
      assert stats[name]['cycles'] == 1, f'{stage} {name}: {stats[name]}'
      assert stats[name]['max_lanes'] == 4, f'{stage} {name}: {stats[name]}'
      assert sorted(stats[name]['per_cycle'][0]) == [(i, i) for i in range(4)], (
          f'{stage} {name}: lanes and program order differ: {stats[name]}')
  cocotb.log.info('All Hive four-lane QWR tests passed!')


if __name__ == '__main__':
  coralflow_main()
