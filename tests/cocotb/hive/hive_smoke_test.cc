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

// End-to-end Hive smoke test: QWR/QRD, a ForagerBee copy, illegal-instruction
// traps, a QRD read-error fault, and an RVV op alongside Hive.
// Test data lives in external memory and is filled/checked by the testbench.

#include "hive_isa.h"

// ForagerBee register slots.
#define FB_CTRL 0x00
#define FB_SRC_ADDR_LO 0x03
#define FB_DST_ADDR_LO 0x04
#define FB_ADDR_HI 0x05
#define FB_SHAPE_01 0x08
#define FB_OP_COPY 0
#define FB_FMT_INT8 3

#define FB_SRC1 0x20001000u
#define FB_DST1 0x20002000u
#define FB_LEN1 512u
#define FB_SRC2 0x20003000u
#define FB_DST2 0x20004000u
#define FB_LEN2 256u
#define FB_COPY_CTRL \
  (FB_OP_COPY | (1 << 3) | (FB_FMT_INT8 << 6) | (FB_FMT_INT8 << 10))

#define POLL_MAX 200000u

// WorkerBee register slots and one INT8 GEMM (M x N x K) with INT32 output.
#define WB_M_N_K 0x00
#define WB_A_ADDR 0x02
#define WB_B_ADDR 0x03
#define WB_C_ADDR 0x04
#define WB_CONTROL 0x05
#define WB_ERR_CODE 0x41
#define WB_FMT_INT8 8
#define WB_FMT_INT32 6
#define WB_A_ADDR_ 0x20005000u
#define WB_BT_ADDR 0x20006000u
#define WB_C_ADDR_ 0x20007000u
#define WB_M 8u
#define WB_N 16u
#define WB_K 32u
#define WB_CONTROL_VAL                                            \
  (WB_FMT_INT8 | (WB_FMT_INT8 << 4) | (WB_FMT_INT32 << 8) | (1 << 28))

#define WB_GEMM(status, err, int_raw)                                           \
  do {                                                                          \
    hive_qwr2(HIVEP_GEMM, WB_M_N_K, WB_M, WB_N | (WB_K << 16));                 \
    hive_qwr2(HIVEP_GEMM, WB_A_ADDR, WB_A_ADDR_, WB_BT_ADDR);                   \
    hive_qwr2(HIVEP_GEMM, WB_C_ADDR, WB_C_ADDR_, WB_CONTROL_VAL);               \
    hive_run(HIVEP_GEMM, 0xA5);                                                 \
    hive_fence(HIVEP_GEMM);                                                     \
    hive_qrd(HIVEP_GEMM, HIVD_STATUS_BASE, status);                             \
    hive_qrd(HIVEP_GEMM, WB_ERR_CODE, err);                                     \
    hive_qrd(HIVEP_GEMM, HIVD_INT_RAW, int_raw);                                \
  } while (0)

// Values the program leaves for the testbench; unknown = 0xDEADBEEF.
struct hive_results {
  uint32_t sched_idle_reset;
  uint32_t fault_valid_reset;
  uint32_t rb_shape;
  uint32_t rb_src;
  uint32_t rb_dst;
  uint32_t rb_ctrl;
  uint32_t dma1_poll_iters;
  uint32_t dma1_status;
  uint32_t dma1_int_raw;
  uint32_t sched_idle_after_dma1;
  uint32_t fault_valid_after_dma1;
  uint32_t trap_mcause_funct3;
  uint32_t trap_mcause_run_sched;
  uint32_t trap_mcause_qwr2_63;
  uint32_t fault_valid_after_bad_qrd;
  uint32_t fault_kind_after_bad_qrd;
  uint32_t fault_endpoint_after_bad_qrd;
  uint32_t fault_valid_after_clear;
  uint32_t sched_idle_after_clear;
  uint32_t dma2_poll_iters;
  uint32_t dma2_status;
  uint32_t dma2_rb_shape;
  uint32_t dma2_rb_src;
  uint32_t dma2_rb_dst;
  uint32_t dma2_rb_hi;
  uint32_t sched_idle_after_dma2;
  uint32_t fault_valid_after_dma2;
  uint32_t gemm_status;
  uint32_t gemm_err;
  uint32_t gemm_int_raw;
  uint32_t sched_idle_after_gemm;
  uint32_t fault_valid_after_gemm;
  uint32_t rvv_sum;
  uint32_t ret;
} hive_results __attribute__((section(".data"))) = {
    0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF,
    0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF,
    0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF,
    0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF,
    0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF, 0xDEADBEEF,
    0xDEADBEEF, 0xDEADBEEF};

HIVETRAPVARS;
HIVETRAPHANDLER;

static void set_mtvec(void *handler) {
  asm volatile("csrw mtvec, %0" ::"r"(handler));
}

// Register addresses are instruction immediates, so these helpers are macros
// and only take constant slots/addresses.
#define SCHED_READ(addr, out) hive_qrd(HIVEP_SCHED, addr, out)

#define WAIT_DMA_IDLE(iters, status)                                 \
  do {                                                               \
    uint32_t i_;                                                     \
    (status) = 0;                                                    \
    for (i_ = 0; i_ < POLL_MAX; i_++) {                              \
      hive_qrd(HIVEP_DMA, HIVD_STATUS_BASE, status);                 \
      if ((status) & 0x2) break;                                     \
    }                                                                \
    (iters) = i_;                                                    \
  } while (0)

// One ForagerBee copy; use_fence selects QCTRL FENCE instead of STATUS polling
// as the completion path.
#define FB_COPY(src, dst, len, iters, status, use_fence)             \
  do {                                                               \
    hive_qwr1(HIVEP_DMA, FB_SHAPE_01, (len));                        \
    hive_qwr2(HIVEP_DMA, FB_SRC_ADDR_LO, (src), (dst));              \
    hive_qwr1(HIVEP_DMA, FB_ADDR_HI, 0);                             \
    hive_qwr1(HIVEP_DMA, FB_CTRL, FB_COPY_CTRL);                     \
    hive_run(HIVEP_DMA, 0x5A);                                       \
    (iters) = 0xFFFF;                                                \
    if (use_fence) {                                                 \
      hive_fence(HIVEP_DMA);                                         \
      hive_qrd(HIVEP_DMA, HIVD_STATUS_BASE, status);                 \
    } else {                                                         \
      WAIT_DMA_IDLE((iters), (status));                              \
    }                                                                \
  } while (0)

// A QWR1 whose operand is a GPR loaded beforehand; the write is a plain immediate so
// that four of them sit next to each other in the instruction stream.
#define HIVET0_A0 10
#define HIVET0_A1 11
#define HIVET0_A2 12
#define HIVET0_A3 13
#define FB_QWR1_WORD(addr, rs1) \
  ((HIVEP_DMA << 30) | ((addr) << 20) | ((rs1) << 15) | (1 << 12) | 0x0B)

// One ForagerBee copy whose four register writes are adjacent, completion observed by
// QCTRL FENCE; the four slots are read back afterwards.
#define FB_COPY4(iters, status, rb_shape, rb_src, rb_dst, rb_hi)       \
  do {                                                                 \
    register uint32_t v0_ asm("a0") = FB_LEN2;                         \
    register uint32_t v1_ asm("a1") = FB_SRC2;                         \
    register uint32_t v2_ asm("a2") = FB_DST2;                         \
    register uint32_t v3_ asm("a3") = 0;                               \
    asm volatile(".word %0\n\t.word %1\n\t.word %2\n\t.word %3\n\t"    \
                 :: "i"(FB_QWR1_WORD(FB_SHAPE_01, HIVET0_A0)),         \
                    "i"(FB_QWR1_WORD(FB_SRC_ADDR_LO, HIVET0_A1)),      \
                    "i"(FB_QWR1_WORD(FB_DST_ADDR_LO, HIVET0_A2)),      \
                    "i"(FB_QWR1_WORD(FB_ADDR_HI, HIVET0_A3)),          \
                    "r"(v0_), "r"(v1_), "r"(v2_), "r"(v3_)             \
                 : "memory");                                          \
    hive_qrd(HIVEP_DMA, FB_SHAPE_01, rb_shape);                        \
    hive_qrd(HIVEP_DMA, FB_SRC_ADDR_LO, rb_src);                       \
    hive_qrd(HIVEP_DMA, FB_DST_ADDR_LO, rb_dst);                       \
    hive_qrd(HIVEP_DMA, FB_ADDR_HI, rb_hi);                            \
    hive_qwr1(HIVEP_DMA, FB_CTRL, FB_COPY_CTRL);                       \
    hive_run(HIVEP_DMA, 0x5A);                                         \
    (iters) = 0xFFFF;                                                  \
    hive_fence(HIVEP_DMA);                                             \
    hive_qrd(HIVEP_DMA, HIVD_STATUS_BASE, status);                     \
  } while (0)

int main(void) {
  uint32_t v;
  static uint8_t rvv_a[16] __attribute__((section(".data"))) = {
      0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
  static uint8_t rvv_b[16] __attribute__((section(".data"))) = {
      100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100,
      100, 100};
  static uint8_t rvv_c[16] __attribute__((section(".data"))) = {0};

  set_mtvec((void *)hive_trap_handler);

  SCHED_READ(HIVS_IDLE, hive_results.sched_idle_reset);
  SCHED_READ(HIVS_FAULT_VALID, hive_results.fault_valid_reset);

  // 1. QWR/QWR2 shadow write and QRD readback.
  hive_qwr1(HIVEP_DMA, FB_SHAPE_01, FB_LEN1);
  hive_qwr2(HIVEP_DMA, FB_SRC_ADDR_LO, FB_SRC1, FB_DST1);
  hive_qwr1(HIVEP_DMA, FB_CTRL, FB_COPY_CTRL);
  hive_qrd(HIVEP_DMA, FB_SHAPE_01, hive_results.rb_shape);
  hive_qrd(HIVEP_DMA, FB_SRC_ADDR_LO, hive_results.rb_src);
  hive_qrd(HIVEP_DMA, FB_DST_ADDR_LO, hive_results.rb_dst);
  hive_qrd(HIVEP_DMA, FB_CTRL, hive_results.rb_ctrl);

  // 2. ForagerBee copy, completion observed by polling device STATUS.
  FB_COPY(FB_SRC1, FB_DST1, FB_LEN1, hive_results.dma1_poll_iters,
          hive_results.dma1_status, 0);
  hive_qrd(HIVEP_DMA, HIVD_INT_RAW, hive_results.dma1_int_raw);
  SCHED_READ(HIVS_IDLE, hive_results.sched_idle_after_dma1);
  SCHED_READ(HIVS_FAULT_VALID, hive_results.fault_valid_after_dma1);

  // 3. Illegal Hive encodings must trap as illegal instructions.
  asm volatile(".word %0" ::"i"((HIVEP_DMA << 30) | (4 << 12) | 0x0B) : "memory");
  hive_results.trap_mcause_funct3 = hive_trap_mcause;
  hive_qctrl(HIVEP_SCHED, HIVCMD_RUN, 0, 0, 0);
  hive_results.trap_mcause_run_sched = hive_trap_mcause;
  hive_qwr2(HIVEP_DMA, 63, 0, 0);
  hive_results.trap_mcause_qwr2_63 = hive_trap_mcause;

  // 4. QRD of a reserved slot returns no data and raises a kind=4 fault.
  hive_qrd(HIVEP_DMA, 0x100, v);
  SCHED_READ(HIVS_FAULT_VALID, hive_results.fault_valid_after_bad_qrd);
  SCHED_READ(HIVS_FAULT_KIND, hive_results.fault_kind_after_bad_qrd);
  SCHED_READ(HIVS_FAULT_ENDPOINT, hive_results.fault_endpoint_after_bad_qrd);
  hive_qwr1(HIVEP_SCHED, HIVS_FAULT_CLEAR, 1);
  SCHED_READ(HIVS_FAULT_VALID, hive_results.fault_valid_after_clear);
  SCHED_READ(HIVS_IDLE, hive_results.sched_idle_after_clear);

  // 5. The fault is recoverable: a second copy whose four register writes are adjacent
  //    Hive instructions, completion observed by FENCE.
  FB_COPY4(hive_results.dma2_poll_iters, hive_results.dma2_status,
           hive_results.dma2_rb_shape, hive_results.dma2_rb_src,
           hive_results.dma2_rb_dst, hive_results.dma2_rb_hi);
  SCHED_READ(HIVS_IDLE, hive_results.sched_idle_after_dma2);
  SCHED_READ(HIVS_FAULT_VALID, hive_results.fault_valid_after_dma2);

  // 6. WorkerBee INT8 GEMM (8x16x32), B supplied transposed, INT32 output.
  WB_GEMM(hive_results.gemm_status, hive_results.gemm_err,
          hive_results.gemm_int_raw);
  SCHED_READ(HIVS_IDLE, hive_results.sched_idle_after_gemm);
  SCHED_READ(HIVS_FAULT_VALID, hive_results.fault_valid_after_gemm);

  // 7. RVV still works next to Hive.
  asm volatile(
      "vsetivli zero, 16, e8, m1, ta, ma\n"
      "vle8.v v1, (%0)\n"
      "vle8.v v2, (%1)\n"
      "vadd.vv v3, v1, v2\n"
      "vse8.v v3, (%2)\n"
      ::"r"(rvv_a),
      "r"(rvv_b),
      "r"(rvv_c)
      : "v1", "v2", "v3", "memory");
  {
    uint32_t sum = 0;
    for (int i = 0; i < 16; i++) sum += rvv_c[i];
    hive_results.rvv_sum = sum;
  }

  hive_results.ret = 0;
  return 0;
}
