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

#ifndef TESTS_COCOTB_HIVE_HIVE_ISA_H_
#define TESTS_COCOTB_HIVE_HIVE_ISA_H_

#include <stdint.h>

// Hive (Queen) custom-0 instructions, opcode 0x0B. Operands travel in t0/t1
// because `.word` cannot name asm operands.
#define HIVESTR_(x) #x
#define HIVESTR(x) HIVESTR_(x)
#define HIVET0 "t0"
#define HIVET1 "t1"
// GPR numbers of the operand registers, encoded in the rs1/rs2 fields.
#define HIVET0_NUM 5
#define HIVET1_NUM 6

#define HIVEP_GEMM 0
#define HIVEP_DMA 1
#define HIVEP_VPU 2
#define HIVEP_SCHED 3

#define HIVCMD_FENCE 0
#define HIVCMD_WAIT_EVENT 1
#define HIVCMD_WAIT_TIMELINE 2
#define HIVCMD_SIGNAL_TIMELINE 3
#define HIVCMD_SIGNAL_EVENT 4
#define HIVCMD_TRACE_TAG 5
#define HIVCMD_POLL_EQ 6
#define HIVCMD_ATOMIC_RMW 8
#define HIVCMD_RUN 9
#define HIVCMD_FLUSH 10

// SCHED endpoint register slots.
#define HIVS_FAULT_CLEAR 0x000
#define HIVS_POLL_INTERVAL 0x002
#define HIVS_EVENT_BASE 0x040
#define HIVS_FAULT_VALID 0x068
#define HIVS_FAULT_KIND 0x069
#define HIVS_FAULT_ENDPOINT 0x06A
#define HIVS_FAULT_CODE 0x06B
#define HIVS_Q_BASE_GEMM 0x070
#define HIVS_Q_BASE_DMA 0x071
#define HIVS_Q_CAP_GEMM 0x072
#define HIVS_Q_CAP_DMA 0x073

// Device common register slots.
#define HIVD_STATUS_BASE 0x040
#define HIVD_INT_RAW 0x060
#define HIVD_INT_MASK 0x068
#define HIVD_HW_SIGNAL_TARGET 0x080
#define HIVD_HW_SIGNAL_MASK 0x081

#define hive_qwr1(ep, addr, val)                                        \
  do {                                                                  \
    register uint32_t t0_ asm(HIVET0) = (uint32_t)(val);                \
    asm volatile(".word " HIVESTR((((ep) << 30) | ((addr) << 20) |      \
                                   (HIVET0_NUM << 15) | (1 << 12) | 0x0B)) \
                 ::"r"(t0_)                                              \
                 : "memory");                                            \
  } while (0)

#define hive_qwr2(ep, base, val0, val1)                                 \
  do {                                                                  \
    register uint32_t t0_ asm(HIVET0) = (uint32_t)(val0);               \
    register uint32_t t1_ asm(HIVET1) = (uint32_t)(val1);               \
    asm volatile(".word " HIVESTR((((ep) << 30) | (((base) & 0x1F) << 25) | \
                                   (HIVET1_NUM << 20) | (HIVET0_NUM << 15) | \
                                   ((((base) >> 5) & 1) << 11) | 0x0B)) \
                 ::"r"(t0_), "r"(t1_)                                    \
                 : "memory");                                            \
  } while (0)

#define hive_qrd(ep, addr, out)                                         \
  do {                                                                  \
    register uint32_t t1_ asm(HIVET1);                                  \
    asm volatile(".word " HIVESTR((((ep) << 30) | ((addr) << 20) |      \
                                   (2 << 12) | (6 << 7) | 0x0B))        \
                 : "=r"(t1_)                                            \
                 :                                                      \
                 : "memory");                                            \
    (out) = t1_;                                                        \
  } while (0)

#define hive_qctrl(ep, cmd, rs1v, rs2v, aux)                             \
  do {                                                                  \
    register uint32_t t0_ asm(HIVET0) = (uint32_t)(rs1v);               \
    register uint32_t t1_ asm(HIVET1) = (uint32_t)(rs2v);               \
    asm volatile(".word " HIVESTR((((ep) << 30) | ((cmd) << 26) |       \
                                   (HIVET1_NUM << 20) | (HIVET0_NUM << 15) | \
                                   (3 << 12) | ((aux) << 7) | 0x0B))      \
                 ::"r"(t0_), "r"(t1_)                                    \
                 : "memory");                                            \
  } while (0)

#define hive_run(ep, tag) hive_qctrl(ep, HIVCMD_RUN, 0, tag, 0)
#define hive_fence(ep) hive_qctrl(ep, HIVCMD_FENCE, 0, 0, 0)

// Queen holds every GEMM and DMA instruction until both queues are open: each
// needs its ring base in memory and a capacity of 32-byte packets (6..32).
#define hive_open_queues(gemm_base, dma_base, cap)                          \
  do {                                                                      \
    hive_qwr1(HIVEP_SCHED, HIVS_Q_BASE_GEMM, (gemm_base));                  \
    hive_qwr1(HIVEP_SCHED, HIVS_Q_BASE_DMA, (dma_base));                    \
    hive_qwr1(HIVEP_SCHED, HIVS_Q_CAP_GEMM, (cap));                         \
    hive_qwr1(HIVEP_SCHED, HIVS_Q_CAP_DMA, (cap));                          \
  } while (0)

// Records mcause/mepc of every synchronous trap and resumes after the
// faulting instruction, so a trap never hides behind a test loop.
#define HIVETRAPVARS                                                \
  volatile uint32_t hive_trap_mcause __attribute__((section(".data"))) = 0xDEADBEEF; \
  volatile uint32_t hive_trap_mepc __attribute__((section(".data"))) = 0xDEADBEEF; \
  volatile uint32_t hive_trap_count __attribute__((section(".data"))) = 0

#define HIVETRAPHANDLER                                                   \
  void __attribute__((naked)) hive_trap_handler(void) {                   \
    asm volatile(                                                         \
        "addi sp, sp, -16\n"                                              \
        "sw a0, 0(sp)\n"                                                  \
        "sw a1, 4(sp)\n"                                                  \
        "sw t0, 8(sp)\n"                                                  \
        "sw t1, 12(sp)\n"                                                 \
        "csrr a0, mcause\n"                                               \
        "csrr a1, mepc\n"                                                 \
        "la t0, hive_trap_mcause\n"                                       \
        "sw a0, 0(t0)\n"                                                  \
        "la t0, hive_trap_mepc\n"                                         \
        "sw a1, 0(t0)\n"                                                  \
        "la t0, hive_trap_count\n"                                        \
        "lw t1, 0(t0)\n"                                                  \
        "addi t1, t1, 1\n"                                                \
        "sw t1, 0(t0)\n"                                                  \
        "addi a1, a1, 4\n"                                                \
        "csrw mepc, a1\n"                                                 \
        "lw a0, 0(sp)\n"                                                  \
        "lw a1, 4(sp)\n"                                                  \
        "lw t0, 8(sp)\n"                                                  \
        "lw t1, 12(sp)\n"                                                 \
        "addi sp, sp, 16\n"                                               \
        "mret");                                                          \
  }

#endif  // TESTS_COCOTB_HIVE_HIVE_ISA_H_
