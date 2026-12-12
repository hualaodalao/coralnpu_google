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

// Four Hive register writes issued from the four dispatch lanes in one cycle.
// Every write takes its operand from its own GPR, loaded beforehand, so the
// four writes sit next to each other with nothing between them. Three groups
// cover the register-write shapes: four QWR1, two QWR2 next to two QWR1, and
// four QWR2. The testbench counts, per cycle, how many of each group the
// lanes carry at dispatch and at Queen's input. Group 1 sets up a real
// ForagerBee copy that is started afterwards.

#include "hive_isa.h"

#define FB_CTRL 0x00
#define FB_SRC_ADDR_LO 0x03
#define FB_DST_ADDR_LO 0x04
#define FB_ADDR_HI 0x05
#define FB_SHAPE_01 0x08
#define FB_SHAPE_23 0x09
#define FB_OP_COPY 0
#define FB_FMT_INT8 3

#define FB_SRC 0x20008000u
#define FB_DST 0x20009000u
#define FB_LEN 128u
#define FB_COPY_CTRL \
  (FB_OP_COPY | (1 << 3) | (FB_FMT_INT8 << 6) | (FB_FMT_INT8 << 10))

// GPR numbers of the operand registers.
#define A0 10
#define A1 11
#define A2 12
#define A3 13
#define A4 14
#define A5 15
#define A6 16
#define A7 17
#define S0 8
#define S1 9
#define S2 18
#define S3 19
#define S4 20
#define S5 21
#define S6 22
#define S7 23
#define S8 24
#define S9 25

#define HIVE_QWR1(ep, addr, rs1) \
  ((ep) << 30 | (addr) << 20 | (rs1) << 15 | (1 << 12) | 0x0B)
#define HIVE_QWR2(ep, base, rs1, rs2) \
  ((ep) << 30 | (base) << 25 | (rs2) << 20 | (rs1) << 15 | 0x0B)

#define GROUP1_W0 HIVE_QWR1(HIVEP_DMA, FB_SHAPE_01, A0)
#define GROUP1_W1 HIVE_QWR1(HIVEP_DMA, FB_SRC_ADDR_LO, A1)
#define GROUP1_W2 HIVE_QWR1(HIVEP_DMA, FB_DST_ADDR_LO, A2)
#define GROUP1_W3 HIVE_QWR1(HIVEP_DMA, FB_ADDR_HI, A3)

#define GROUP2_W0 HIVE_QWR2(HIVEP_DMA, FB_SHAPE_23, A4, A5)
#define GROUP2_W1 HIVE_QWR1(HIVEP_DMA, 0x0B, S0)
#define GROUP2_W2 HIVE_QWR2(HIVEP_DMA, 0x0C, A6, A7)
#define GROUP2_W3 HIVE_QWR1(HIVEP_DMA, 0x0E, S1)

#define GROUP3_W0 HIVE_QWR2(HIVEP_DMA, 0x10, S2, S3)
#define GROUP3_W1 HIVE_QWR2(HIVEP_DMA, 0x12, S4, S5)
#define GROUP3_W2 HIVE_QWR2(HIVEP_DMA, 0x14, S6, S7)
#define GROUP3_W3 HIVE_QWR2(HIVEP_DMA, 0x16, S8, S9)

struct hive_results {
  uint32_t g1_rb[4];
  uint32_t g1_status;
  uint32_t g2_rb[6];
  uint32_t g3_rb[8];
  uint32_t fault_valid;
  uint32_t ret;
} hive_results __attribute__((section(".data"))) = {
    {0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF},
    0xDEADBEEF,
    {0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF},
    {0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF,
     0xDEADBEEF, 0xDEADBEEF},
    0xDEADBEEF,
    0xDEADBEEF};

HIVETRAPVARS;
HIVETRAPHANDLER;

static void set_mtvec(void *handler) {
  asm volatile("csrw mtvec, %0" ::"r"(handler));
}

// A CSR only leaves dispatch once the retirement buffer is empty, so the
// retirement buffer has room for the four lanes of the group after it and
// every operand register is already written back. The jump makes fetch start
// again at the group, so the lanes take all four writes as one window.
#define HIVE_QUIET "csrr x0, mscratch\n\tj 99f\n\t.balign 16\n99:\n\t"

#define HIVE_GROUP4(w0, w1, w2, w3, r0, r1, r2, r3)                         \
  asm volatile(HIVE_QUIET ".word %0\n\t.word %1\n\t.word %2\n\t.word %3\n\t" \
               ::"i"(w0), "i"(w1), "i"(w2), "i"(w3),                         \
                 "r"(r0), "r"(r1), "r"(r2), "r"(r3)                          \
               : "memory")

// Group 1: four QWR1, operands in a0..a3, a whole copy setup in one go.
static void group1(void) {
  register uint32_t r0_ asm("a0") = FB_LEN;
  register uint32_t r1_ asm("a1") = FB_SRC;
  register uint32_t r2_ asm("a2") = FB_DST;
  register uint32_t r3_ asm("a3") = 0;
  HIVE_GROUP4(GROUP1_W0, GROUP1_W1, GROUP1_W2, GROUP1_W3, r0_, r1_, r2_, r3_);
}

// Group 2: QWR2, QWR1, QWR2, QWR1; operands in a4..a7 and s0, s1.
static void group2(void) {
  register uint32_t r4_ asm("a4") = 0x11110000u;
  register uint32_t r5_ asm("a5") = 0x11110001u;
  register uint32_t r6_ asm("a6") = 0x11110004u;
  register uint32_t r7_ asm("a7") = 0x11110005u;
  register uint32_t r0_ asm("s0") = 0x11110002u;
  register uint32_t r1_ asm("s1") = 0x11110003u;
  asm volatile(HIVE_QUIET ".word %0\n\t.word %1\n\t.word %2\n\t.word %3\n\t"
               ::"i"(GROUP2_W0), "i"(GROUP2_W1), "i"(GROUP2_W2),
                 "i"(GROUP2_W3), "r"(r4_), "r"(r5_), "r"(r6_), "r"(r7_),
                 "r"(r0_), "r"(r1_)
               : "memory");
}

// Group 3: four QWR2, operands in s2..s9.
static void group3(void) {
  register uint32_t r0_ asm("s2") = 0x22220000u;
  register uint32_t r1_ asm("s3") = 0x22220001u;
  register uint32_t r2_ asm("s4") = 0x22220002u;
  register uint32_t r3_ asm("s5") = 0x22220003u;
  register uint32_t r4_ asm("s6") = 0x22220004u;
  register uint32_t r5_ asm("s7") = 0x22220005u;
  register uint32_t r6_ asm("s8") = 0x22220006u;
  register uint32_t r7_ asm("s9") = 0x22220007u;
  asm volatile(HIVE_QUIET ".word %0\n\t.word %1\n\t.word %2\n\t.word %3\n\t"
               ::"i"(GROUP3_W0), "i"(GROUP3_W1), "i"(GROUP3_W2),
                 "i"(GROUP3_W3), "r"(r0_), "r"(r1_), "r"(r2_), "r"(r3_),
                 "r"(r4_), "r"(r5_), "r"(r6_), "r"(r7_)
               : "memory");
}

int main(void) {
  set_mtvec((void *)hive_trap_handler);

  hive_open_queues(0x2000A000u, 0x2000B000u, 32u);

  // 1. Four QWR1 from four lanes set up a copy; read back, then run it.
  group1();
  hive_qrd(HIVEP_DMA, FB_SHAPE_01, hive_results.g1_rb[0]);
  hive_qrd(HIVEP_DMA, FB_SRC_ADDR_LO, hive_results.g1_rb[1]);
  hive_qrd(HIVEP_DMA, FB_DST_ADDR_LO, hive_results.g1_rb[2]);
  hive_qrd(HIVEP_DMA, FB_ADDR_HI, hive_results.g1_rb[3]);
  hive_qwr1(HIVEP_DMA, FB_CTRL, FB_COPY_CTRL);
  hive_run(HIVEP_DMA, 0x5A);
  hive_fence(HIVEP_DMA);
  hive_qrd(HIVEP_DMA, HIVD_STATUS_BASE, hive_results.g1_status);

  // 2. Two QWR2 next to two QWR1, then the six slots are read back.
  group2();
  hive_qrd(HIVEP_DMA, 0x09, hive_results.g2_rb[0]);
  hive_qrd(HIVEP_DMA, 0x0A, hive_results.g2_rb[1]);
  hive_qrd(HIVEP_DMA, 0x0B, hive_results.g2_rb[2]);
  hive_qrd(HIVEP_DMA, 0x0C, hive_results.g2_rb[3]);
  hive_qrd(HIVEP_DMA, 0x0D, hive_results.g2_rb[4]);
  hive_qrd(HIVEP_DMA, 0x0E, hive_results.g2_rb[5]);

  // 3. Four QWR2, then the eight slots are read back.
  group3();
  hive_qrd(HIVEP_DMA, 0x10, hive_results.g3_rb[0]);
  hive_qrd(HIVEP_DMA, 0x11, hive_results.g3_rb[1]);
  hive_qrd(HIVEP_DMA, 0x12, hive_results.g3_rb[2]);
  hive_qrd(HIVEP_DMA, 0x13, hive_results.g3_rb[3]);
  hive_qrd(HIVEP_DMA, 0x14, hive_results.g3_rb[4]);
  hive_qrd(HIVEP_DMA, 0x15, hive_results.g3_rb[5]);
  hive_qrd(HIVEP_DMA, 0x16, hive_results.g3_rb[6]);
  hive_qrd(HIVEP_DMA, 0x17, hive_results.g3_rb[7]);
  hive_qrd(HIVEP_SCHED, HIVS_FAULT_VALID, hive_results.fault_valid);

  hive_results.ret = 0;
  return 0;
}
