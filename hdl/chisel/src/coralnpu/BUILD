# Copyright 2024 Google LLC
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

load("@coralnpu_hw//rules:autogen.bzl", "autogen_scm_info")
load(
    "@coralnpu_hw//rules:chisel.bzl",
    "chisel_binary",
    "chisel_cc_library",
    "chisel_library",
    "chisel_test",
)
load("@coralnpu_hw//rules:lint.bzl", "vcstatic_lint")
load("@coralnpu_hw//rules:utils.bzl", "filter_files_by_extension", "template_rule")
load("@coralnpu_hw//rules:verilog.bzl", "verilog_zip_bundle")
load(
    "//hdl/chisel/src/coralnpu:flags.bzl",
    "CORE_MINI_AXI_VOPTS",
    "HIVE_CORE_MINI_AXI_COMMON_GEN_FLAGS",
    "HIVE_CORE_MINI_AXI_VOPTS",
    "RVV_CORE_MINI_AXI_COMMON_GEN_FLAGS",
    "RVV_CORE_MINI_AXI_VOPTS",
    "VME_CORE_MINI_AXI_COMMON_GEN_FLAGS",
    "VME_CORE_MINI_AXI_VOPTS",
)

package(default_visibility = ["//visibility:public"])

chisel_library(
    name = "coralnpu_float",
    srcs = [
        "float/FloatCore.scala",
        "float/FloatCoreInterface.scala",
        "scalar/FRegfile.scala",
        "scalar/Fpu.scala",
    ],
    resources = [
        "@common_cells//:all_srcs",
        "@cvfpu//:all_srcs",
        "@fpu_div_sqrt_mvp//:all_srcs",
    ],
    deps = [
        ":coralnpu_base",
        "//hdl/chisel/src/common:fma",
        "//hdl/chisel/src/common:fp",
        "//hdl/chisel/src/common:library",
    ],
)

chisel_test(
    name = "coralnpu_fregfile_tests",
    size = "large",
    srcs = [
        "scalar/FRegfileTest.scala",
    ],
    deps = [
        ":coralnpu",
        ":coralnpu_base",
        ":coralnpu_float",
        "//hdl/chisel/src/common:fp",
    ],
)

chisel_test(
    name = "coralnpu_fpu_tests",
    size = "large",
    srcs = [
        "scalar/FpuTest.scala",
    ],
    deps = [
        ":coralnpu",
        ":coralnpu_base",
        ":coralnpu_float",
        "//hdl/chisel/src/common:fp",
    ],
)

chisel_library(
    name = "rvvi_trace",
    srcs = [
        "RvviTrace.scala",
    ],
    resources = [
        "@RVVI//:all_srcs",
    ],
    deps = [
        ":coralnpu_base",
    ],
)

chisel_library(
    name = "retirement_buffer",
    srcs = [
        "RetirementBuffer.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_hive",
        ":coralnpu_rvv",
        "//hdl/chisel/src/common:aligner",
        "//hdl/chisel/src/common:circular_buffer_multi",
        "//hdl/chisel/src/common:library",
    ],
)

chisel_test(
    name = "coralnpu_retirement_buffer_tests",
    size = "medium",
    srcs = [
        "RetirementBufferSpec.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":retirement_buffer",
        "//hdl/chisel/src/common:testing",
    ],
)

chisel_library(
    name = "coralnpu_rvv",
    srcs = [
        "rvv/RvvAlu.scala",
        "rvv/RvvCore.scala",
        "rvv/RvvDecode.scala",
        "rvv/RvvInterface.scala",
    ],
    resources = [
        # FPNew
        "@common_cells//:all_srcs",
        "@cvfpu//:all_srcs",
        "@fpu_div_sqrt_mvp//:all_srcs",
        "//hdl/verilog/rvv/common:adder.sv",
        "//hdl/verilog/rvv/common:arb_round_robin.sv",
        "//hdl/verilog/rvv/common:barrel_shifter.sv",
        "//hdl/verilog/rvv/common:handshake_ff.sv",
        "//hdl/verilog/rvv/common:handshake_multistage_ctrl.sv",
        "//hdl/verilog/rvv/common:handshake_multi_fifo.sv",
        "//hdl/verilog/rvv/common:cdffr.sv",
        "//hdl/verilog/rvv/common:clz.sv",
        "//hdl/verilog/rvv/common:compressor_3to2.sv",
        "//hdl/verilog/rvv/common:compressor_4to2.sv",
        "//hdl/verilog/rvv/common:compressor_tree_4to2.sv",
        "//hdl/verilog/rvv/common:compressor_tree_8to2.sv",
        "//hdl/verilog/rvv/common:compressor_tree_16to2_dadda.sv",
        "//hdl/verilog/rvv/common:prefix_adder_han_carlson_64b.sv",
        "//hdl/verilog/rvv/common:prefix_adder_han_carlson_simd32.sv",
        "//hdl/verilog/rvv/common:brent_kung_prefix_sum_16.sv",
        "//hdl/verilog/rvv/common:priority_encoder_tree.sv",
        "//hdl/verilog/rvv/common:barrel_shifter_tree.sv",
        "//hdl/verilog/rvv/common:compound_incrementer_simd32.sv",
        "//hdl/verilog/rvv/common:dff.sv",
        "//hdl/verilog/rvv/common:edff.sv",
        "//hdl/verilog/rvv/common:edff_2d.sv",
        "//hdl/verilog/rvv/common:multi_fifo.sv",
        "//hdl/verilog/rvv/common:intdivider.sv",
        "//hdl/verilog/rvv/design:Aligner.sv",
        "//hdl/verilog/rvv/design:RvvCore.sv",
        "//hdl/verilog/rvv/design:RvvFrontEnd.sv",
        "//hdl/verilog/rvv/design:Zvt/fp_absaddsub.sv",
        "//hdl/verilog/rvv/design:Zvt/fp_addfront.sv",
        "//hdl/verilog/rvv/design:Zvt/fp_align.sv",
        "//hdl/verilog/rvv/design:Zvt/fp_classifier.sv",
        "//hdl/verilog/rvv/design:Zvt/fp_lza.sv",
        "//hdl/verilog/rvv/design:Zvt/fp_mulfront.sv",
        "//hdl/verilog/rvv/design:Zvt/fp_rounding.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_ctrl.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_mt.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_mt_fpga.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_mt_reg.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_pe_adder.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_pe_adder_fp_lane.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_pe_adder_int_lane.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_pe_array.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_pe_block.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_pe_mulbulk.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_pe_mulbulk_fp_lane.sv",
        "//hdl/verilog/rvv/design:Zvt/zvt_pe_mulbulk_int_lane.sv",
        "//hdl/verilog/rvv/design:rvv_backend_falu_unit.sv",
        "//hdl/verilog/rvv/design:rvv_backend_falu.sv",
        "//hdl/verilog/rvv/design:rvv_backend.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_addsub_p0_datapath.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_addsub_p1_datapath.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_shift_datapath.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_unit.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_unit_addsub.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_unit_execution_p1.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_unit_mask.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_unit_mask_viota.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_unit_other.sv",
        "//hdl/verilog/rvv/design:rvv_backend_alu_unit_shift.sv",
        "//hdl/verilog/rvv/design:rvv_backend_arb.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode_unit_ari_de2.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode_unit_lsu_de2.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode_unit_de2.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode_de2.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode_ctrl.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode_unit.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode_unit_ari.sv",
        "//hdl/verilog/rvv/design:rvv_backend_decode_unit_lsu.sv",
        "//hdl/verilog/rvv/design:rvv_backend_dispatch.sv",
        "//hdl/verilog/rvv/design:rvv_backend_dispatch_bypass.sv",
        "//hdl/verilog/rvv/design:rvv_backend_dispatch_ctrl.sv",
        "//hdl/verilog/rvv/design:rvv_backend_dispatch_operand.sv",
        "//hdl/verilog/rvv/design:rvv_backend_dispatch_opr_byte_type.sv",
        "//hdl/verilog/rvv/design:rvv_backend_dispatch_raw_uop_rob.sv",
        "//hdl/verilog/rvv/design:rvv_backend_dispatch_raw_uop_uop.sv",
        "//hdl/verilog/rvv/design:rvv_backend_dispatch_structure_hazard.sv",
        "//hdl/verilog/rvv/design:rvv_backend_div.sv",
        "//hdl/verilog/rvv/design:rvv_backend_fdiv_unit.sv",
        "//hdl/verilog/rvv/design:rvv_backend_div_unit.sv",
        "//hdl/verilog/rvv/design:rvv_backend_fdiv_wrapper.sv",
        "//hdl/verilog/rvv/design:rvv_backend_lsu_remap.sv",
        "//hdl/verilog/rvv/design:rvv_backend_mac_eew32_datapath.sv",
        "//hdl/verilog/rvv/design:rvv_backend_mac_unit.sv",
        "//hdl/verilog/rvv/design:rvv_backend_mul_eew32_datapath.sv",
        "//hdl/verilog/rvv/design:rvv_backend_mul_unit.sv",
        "//hdl/verilog/rvv/design:rvv_backend_mul_unit_mul8.sv",
        "//hdl/verilog/rvv/design:rvv_backend_sqrt7_rec7.sv",
        "//hdl/verilog/rvv/design:rvv_backend_mulmac.sv",
        "//hdl/verilog/rvv/design:rvv_backend_pmtrdt.sv",
        "//hdl/verilog/rvv/design:rvv_backend_pmtrdt_unit.sv",
        "//hdl/verilog/rvv/design:rvv_backend_freduction.sv",
        "//hdl/verilog/rvv/design:rvv_backend_pmtrdt_unit_permutation.sv",
        "//hdl/verilog/rvv/design:rvv_backend_pmtrdt_unit_reduction_alu.sv",
        "//hdl/verilog/rvv/design:rvv_backend_pmtrdt_unit_reduction.sv",
        "//hdl/verilog/rvv/design:rvv_backend_retire_waw.sv",
        "//hdl/verilog/rvv/design:rvv_backend_retire.sv",
        "//hdl/verilog/rvv/design:rvv_backend_rob.sv",
        "//hdl/verilog/rvv/design:rvv_backend_vrf.sv",
        "//hdl/verilog/rvv/design:rvv_backend_vrf_reg.sv",
        "//hdl/verilog/rvv/inc:rvv_backend.svh",
        "//hdl/verilog/rvv/inc:rvv_backend_alu.svh",
        "//hdl/verilog/rvv/inc:rvv_backend_define.svh",
        "//hdl/verilog/rvv/inc:rvv_backend_dispatch.svh",
        "//hdl/verilog/rvv/inc:rvv_backend_div.svh",
        "//hdl/verilog/rvv/inc:rvv_backend_falu.svh",
        "//hdl/verilog/rvv/inc:rvv_backend_opcode.svh",
        "//hdl/verilog/rvv/inc:rvv_backend_pmtrdt.svh",
        "//hdl/verilog/rvv/inc:rvv_backend_sva.svh",
    ],
    deps = [
        ":coralnpu_base",
        "//hdl/chisel/src/common:library",
    ],
)

chisel_test(
    name = "coralnpu_rvv_tests",
    size = "large",
    srcs = [
        "rvv/RvvDecodeTest.scala",
    ],
    args = [
        "-P",  # Allows parallel tests.
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_rvv",
        "//hdl/chisel/src/common:testing",
    ],
)

chisel_library(
    name = "coralnpu_hive",
    srcs = [
        "hive/HiveInterface.scala",
        "hive/HiveEncoding.scala",
        "hive/HiveCore.scala",
        "hive/HiveTlulStreamBridge.scala",
        "hive/FbBurstSplitter.scala",
        "hive/HiveBusTop.scala",
        "hive/HiveAxiTlulBridge.scala",
        "hive/HiveQrdWriteback.scala",
        "hive/HiveCmdQueue.scala",
    ],
    resources = [
        # Queen
        "//hdl/verilog/hive:queen/Queen_ram_2x262.sv",
        "//hdl/verilog/hive:queen/Queen_Queue2_PktEntry.sv",
        "//hdl/verilog/hive:queen/Queen_ram_2x6.sv",
        "//hdl/verilog/hive:queen/Queen_Queue2_RespEntry.sv",
        "//hdl/verilog/hive:queen/Queen_ram_8x256.sv",
        "//hdl/verilog/hive:queen/Queen_Queue8_UInt256.sv",
        "//hdl/verilog/hive:queen/Queen_QueenCmdQueueMem.sv",
        "//hdl/verilog/hive:queen/Queen_QueenCmdQueueMem_1.sv",
        "//hdl/verilog/hive:queen/Queen_QueenDsaDecoder.sv",
        "//hdl/verilog/hive:queen/Queen_QueenLoopReplay.sv",
        "//hdl/verilog/hive:queen/Queen_QueenLoopReplay_1.sv",
        "//hdl/verilog/hive:queen/Queen_QueenEndpointSync.sv",
        "//hdl/verilog/hive:queen/Queen_QueenEndpointCtrl.sv",
        "//hdl/verilog/hive:queen/Queen_QueenDsaAdapter.sv",
        "//hdl/verilog/hive:queen/Queen_QueenSchedCtrl.sv",
        "//hdl/verilog/hive:queen/Queen_QueenSyncState.sv",
        "//hdl/verilog/hive:queen/Queen_QueenEventSlave.sv",
        "//hdl/verilog/hive:queen/Queen_ram_16x33.sv",
        "//hdl/verilog/hive:queen/Queen_Queue16_QueenDsaRegResp.sv",
        "//hdl/verilog/hive:queen/Queen_QueenQrdTracker.sv",
        "//hdl/verilog/hive:queen/Queen_ram_8x3.sv",
        "//hdl/verilog/hive:queen/Queen_Queue8_UInt3.sv",
        "//hdl/verilog/hive:queen/Queen_QueenMemMaster.sv",
        "//hdl/verilog/hive:queen/Queen_ram_4x2.sv",
        "//hdl/verilog/hive:queen/Queen_Queue4_UInt2.sv",
        "//hdl/verilog/hive:queen/Queen_ram_16x2.sv",
        "//hdl/verilog/hive:queen/Queen_Queue16_UInt2.sv",
        "//hdl/verilog/hive:queen/Queen_ram_12x2.sv",
        "//hdl/verilog/hive:queen/Queen_Queue12_UInt2.sv",
        "//hdl/verilog/hive:queen/Queen_QueenMemArbiter.sv",
        "//hdl/verilog/hive:queen/Queen_QueenFlushCtrl.sv",
        "//hdl/verilog/hive:queen/Queen_RRArbiter2_QueenMemReq.sv",
        "//hdl/verilog/hive:queen/Queen_ram_8x1.sv",
        "//hdl/verilog/hive:queen/Queen_Queue8_UInt1.sv",
        "//hdl/verilog/hive:queen/Queen_QueenTop.sv",
        # WorkerBee
        "//hdl/verilog/hive:workerbee/Wb_QueenDsaRegIf.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeCalcConfig.sv",
        "//hdl/verilog/hive:workerbee/Wb_ram_64x256.sv",
        "//hdl/verilog/hive:workerbee/Wb_Queue64_UInt256.sv",
        "//hdl/verilog/hive:workerbee/Wb_StreamFifo.sv",
        "//hdl/verilog/hive:workerbee/Wb_ram_64x640.sv",
        "//hdl/verilog/hive:workerbee/Wb_Queue64_UInt640.sv",
        "//hdl/verilog/hive:workerbee/Wb_StreamFifo_2.sv",
        "//hdl/verilog/hive:workerbee/Wb_ram_64x32.sv",
        "//hdl/verilog/hive:workerbee/Wb_Queue64_UInt32.sv",
        "//hdl/verilog/hive:workerbee/Wb_StreamFifo_3.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeScratchpad.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeDmaRdOnly.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeDmaRdOnly_1.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeDmaWrOnly.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeExecutor2.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbRequant.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbOutCvt.sv",
        "//hdl/verilog/hive:workerbee/Wb_FpMulMx8.sv",
        "//hdl/verilog/hive:workerbee/Wb_FpCvtMx8ToMid.sv",
        "//hdl/verilog/hive:workerbee/Wb_FpCvtMx4ToMx8Mid.sv",
        "//hdl/verilog/hive:workerbee/Wb_FpMulBf16Mx.sv",
        "//hdl/verilog/hive:workerbee/Wb_FpAddLazy3.sv",
        "//hdl/verilog/hive:workerbee/Wb_Mx4BlockInt.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbFusionMacFp.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbFusionMacInt.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbWorkUnit.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbWorkerOsM1.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbWorker.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbComb.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbOsM1Feeder.sv",
        "//hdl/verilog/hive:workerbee/Wb_WbOsM1Sequencer.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeDmaRdOnly_2.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeDmaRdOnly_3.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBeeDmaScaleWr.sv",
        "//hdl/verilog/hive:workerbee/Wb_ram_2x8.sv",
        "//hdl/verilog/hive:workerbee/Wb_Queue2_UInt8.sv",
        "//hdl/verilog/hive:workerbee/Wb_StreamFifo_5.sv",
        "//hdl/verilog/hive:workerbee/Wb_WorkerBee.sv",
        # ForagerBee
        "//hdl/verilog/hive:foragerbee/Fb_ram_64x256.sv",
        "//hdl/verilog/hive:foragerbee/Fb_Queue64_UInt256.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbByteReader.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbByteWriter.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbFormatConverter.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbMxQuantizer.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbTransposeBuffer.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbScatterGatherCtrl.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbEngine.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbIm2colAddrGen.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbEngine_1.sv",
        "//hdl/verilog/hive:foragerbee/Fb_ram_4x983.sv",
        "//hdl/verilog/hive:foragerbee/Fb_Queue4_FbCmd.sv",
        "//hdl/verilog/hive:foragerbee/Fb_StreamFifo.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbDispatcher.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbTile2LinearExpander.sv",
        "//hdl/verilog/hive:foragerbee/Fb_StreamArbiter.sv",
        "//hdl/verilog/hive:foragerbee/Fb_FbCore.sv",
        "//hdl/verilog/hive:foragerbee/Fb_QueenDsaRegIf.sv",
        "//hdl/verilog/hive:foragerbee/Fb_ForagerBee.sv",
    ],
    deps = [
        ":coralnpu_base",
        "//hdl/chisel/src/common:library",
    ],
)

chisel_test(
    name = "coralnpu_hive_tests",
    size = "large",
    srcs = [
        "hive/HiveCoreSpec.scala",
        "hive/HiveTlulStreamBridgeSpec.scala",
        "hive/HiveTlulDeviceModel.scala",
        "hive/HiveBusTopSpec.scala",
        "hive/HiveAxiTlulBridgeSpec.scala",
        "hive/HiveQrdWritebackSpec.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_hive",
        "//hdl/chisel/src/common:testing",
    ],
)

chisel_test(
    name = "coralnpu_decode_tests",
    size = "medium",
    srcs = [
        "scalar/DecodeTest.scala",
        "scalar/DispatchBranchAlignTest.scala",
        "scalar/DispatchHiveInterlockTest.scala",
        "scalar/DispatchLsuInterlockTest.scala",
        "scalar/DispatchRvvInterlockTest.scala",
        "scalar/DispatchScoreboardTest.scala",
        "scalar/DispatchTestUtils.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_float",
        ":coralnpu_hive",
        ":coralnpu_rvv",
        ":coralnpu_scalar",
        "//hdl/chisel/src/common:testing",
    ],
)

chisel_test(
    name = "coralnpu_alu_tests",
    size = "large",
    srcs = [
        "scalar/AluTest.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_scalar",
        "//hdl/chisel/src/common:testing",
    ],
)

chisel_test(
    name = "coralnpu_csr_tests",
    size = "large",
    srcs = [
        "scalar/CsrTest.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_float",
        ":coralnpu_scalar",
        "//hdl/chisel/src/common:testing",
    ],
)

chisel_test(
    name = "coralnpu_mlu_tests",
    size = "large",
    srcs = [
        "scalar/MluTest.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_scalar",
        "//hdl/chisel/src/common:testing",
    ],
)

chisel_test(
    name = "coralnpu_dvu_tests",
    size = "large",
    srcs = [
        "scalar/DvuTest.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_scalar",
        "//hdl/chisel/src/common:testing",
    ],
)

chisel_test(
    name = "coralnpu_fetch_reorder_buffer_tests",
    size = "large",
    srcs = [
        "scalar/FetchReorderBufferSpec.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_scalar",
        "//hdl/chisel/src/common",
        "//hdl/chisel/src/common:instruction_buffer",
    ],
)

chisel_test(
    name = "coralnpu_fetch_control_tests",
    size = "large",
    srcs = [
        "scalar/FetchControlSpec.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_scalar",
        "//hdl/chisel/src/common",
        "//hdl/chisel/src/common:instruction_buffer",
    ],
)

chisel_test(
    name = "coralnpu_fetcher_tests",
    size = "large",
    srcs = [
        "scalar/FetcherSpec.scala",
    ],
    deps = [
        ":coralnpu_base",
        ":coralnpu_scalar",
        "//hdl/chisel/src/bus",
        "//hdl/chisel/src/common",
        "//hdl/chisel/src/common:instruction_buffer",
    ],
)

chisel_test(
    name = "coralnpu_core_axi_csr_tests",
    size = "large",
    srcs = [
        "CoreAxiCSRTest.scala",
    ],
    deps = [
        ":coralnpu",
        ":coralnpu_base",
        ":coralnpu_scalar",
        "//hdl/chisel/src/bus",
    ],
)

chisel_library(
    name = "clock_gate",
    srcs = [
        "ClockGate.scala",
    ],
    resource_strip_prefix = "hdl/verilog",
    resources = [
        "//hdl/verilog:ClockGate.sv",
    ],
)

chisel_test(
    name = "clock_gate_test",
    srcs = [
        "ClockGateTest.scala",
    ],
    deps = [
        ":clock_gate",
        ":coralnpu_base",
    ],
)

chisel_library(
    name = "RstSync",
    srcs = [
        "RstSync.scala",
    ],
    resource_strip_prefix = "hdl/verilog",
    resources = [
        "//hdl/verilog:RstSync.sv",
    ],
)

autogen_scm_info(name = "CoralNPUScmInfo")

chisel_library(
    name = "coralnpu_base",
    srcs = [
        "Interfaces.scala",
        "Library.scala",
        "Parameters.scala",
    ],
    deps = [
        ":clock_gate",
        "//hdl/chisel/src/bus",
        "//hdl/chisel/src/common",
        "//hdl/chisel/src/common:fp",
        "//hdl/chisel/src/common:sv_generation_utils",
    ],
)

chisel_library(
    name = "coralnpu_scalar",
    srcs = [
        "scalar/Alu.scala",
        "scalar/Bru.scala",
        "scalar/Csr.scala",
        "scalar/Debug.scala",
        "scalar/Decode.scala",
        "scalar/Dvu.scala",
        "scalar/FaultManager.scala",
        "scalar/Lsu.scala",
        "scalar/Mlu.scala",
        "scalar/Regfile.scala",
        "scalar/SCore.scala",
        "scalar/UncachedFetch.scala",
    ],
    deps = [
        ":CoralNPUScmInfo",
        ":coralnpu_base",
        ":coralnpu_float",
        ":coralnpu_hive",
        ":coralnpu_rvv",
        ":retirement_buffer",
        ":rvvi_trace",
        "//hdl/chisel/src/bus",
        "//hdl/chisel/src/common",
        "//hdl/chisel/src/common:aligner",
        "//hdl/chisel/src/common:circular_buffer_multi",
        "//hdl/chisel/src/common:fp",
        "//hdl/chisel/src/common:instruction_buffer",
        "//hdl/chisel/src/common:scatter_gather",
        "//hdl/chisel/src/common:sv_generation_utils",
    ],
)

chisel_library(
    name = "srams",
    srcs = [
        "SramBlock.scala",
        "SramNx128.scala",
    ],
    resource_strip_prefix = "hdl/verilog",
    resources = [
        "//hdl/verilog:Sram.v",
    ],
    deps = [
        ":coralnpu_base",
        "//hdl/chisel/src/bus",
    ],
)

chisel_library(
    name = "coralnpu",
    srcs = [
        "BankedDtcm.scala",
        "BankedItcm.scala",
        "Core.scala",
        "CoreAxi.scala",
        "CoreDomainTlulBridge.scala",
        "CoreTlul.scala",
        "CoreTlulCSR.scala",
    ],
    deps = [
        ":RstSync",
        ":clock_gate",
        ":coralnpu_base",
        ":coralnpu_float",
        ":coralnpu_hive",
        ":coralnpu_rvv",
        ":coralnpu_scalar",
        ":srams",
        "//hdl/chisel/src/bus",
        "//hdl/chisel/src/common",
        "//hdl/chisel/src/common:instruction_buffer",
        "//hdl/chisel/src/common:sv_generation_utils",
        "//hdl/chisel/src/dma",
        "//hdl/chisel/src/soc:crossbar_config_lib",
    ],
)

chisel_library(
    name = "coralnpu_params",
    srcs = [
        "MemorySize.scala",
        "Parameters.scala",
    ],
    deps = [
        "//hdl/chisel/src/bus",
    ],
)

chisel_cc_library(
    name = "alu_cc_library",
    chisel_lib = ":coralnpu_scalar",
    emit_class = "coralnpu.EmitAlu",
    module_name = "Alu",
)

template_rule(
    chisel_cc_library,
    {
        "core_mini_axi_cc_library": {
            "extra_outs": [
                "VCoreMiniAxi_parameters.h",
                "CoreMiniAxi.zip",
            ],
            "gen_flags": [
                "--fetchDataBits=128",
                "--lsuDataBits=128",
                "--enableFloat=True",
                "--enableZfbfmin=True",
                "--moduleName=CoreMini",
                "--useAxi",
                "--exposeDebugPorts=True",
            ],
            "module_name": "CoreMiniAxi",
            "verilog_file_path": "CoreMiniAxi.sv",
        },
        "core_mini_dma_axi_cc_library": {
            "extra_outs": [
                "VCoreMiniDmaAxi_parameters.h",
                "CoreMiniDmaAxi.zip",
            ],
            "gen_flags": [
                "--fetchDataBits=128",
                "--lsuDataBits=128",
                "--enableFloat=True",
                "--enableZfbfmin=True",
                "--moduleName=CoreMiniDma",
                "--useAxi",
                "--exposeDebugPorts=True",
                "--enableDma=True",
            ],
            "module_name": "CoreMiniDmaAxi",
            "verilog_file_path": "CoreMiniDmaAxi.sv",
        },
        "core_mini_verification_axi_cc_library": {
            "extra_outs": [
                "VCoreMiniVerificationAxi_parameters.h",
                "CoreMiniVerificationAxi.zip",
            ],
            "gen_flags": [
                "--fetchDataBits=128",
                "--lsuDataBits=128",
                "--enableFloat=True",
                "--enableZfbfmin=True",
                "--moduleName=CoreMiniVerification",
                "--useAxi",
                "--enableVerification=True",
            ],
            "module_name": "CoreMiniVerificationAxi",
            "verilog_file_path": "CoreMiniVerificationAxi.sv",
        },
    },
    chisel_lib = ":coralnpu",
    emit_class = "coralnpu.EmitCore",
    vopts = CORE_MINI_AXI_VOPTS,
)

chisel_cc_library(
    name = "core_mini_highmem_axi_cc_library",
    chisel_lib = ":coralnpu",
    emit_class = "coralnpu.EmitCore",
    extra_outs = [
        "VCoreMiniHighmemAxi_parameters.h",
        "CoreMiniHighmemAxi.zip",
    ],
    gen_flags = [
        "--fetchDataBits=128",
        "--lsuDataBits=128",
        "--enableFloat=True",
        "--enableZfbfmin=True",
        "--moduleName=CoreMini",
        "--useAxi",
        "--itcmSizeKBytes=1024",
        "--dtcmSizeKBytes=1024",
    ],
    module_name = "CoreMiniHighmemAxi",
    vopts = CORE_MINI_AXI_VOPTS,
)

chisel_cc_library(
    name = "core_mini_itcm512kb_dtcm512kb_axi_cc_library",
    chisel_lib = ":coralnpu",
    emit_class = "coralnpu.EmitCore",
    extra_outs = [
        "VCoreMini_ITCM512KB_DTCM512KBAxi_parameters.h",
        "CoreMini_ITCM512KB_DTCM512KBAxi.zip",
    ],
    gen_flags = [
        "--fetchDataBits=128",
        "--lsuDataBits=128",
        "--enableFloat=True",
        "--enableZfbfmin=True",
        "--moduleName=CoreMini",
        "--useAxi",
        "--itcmSizeKBytes=512",
        "--dtcmSizeKBytes=512",
    ],
    module_name = "CoreMini_ITCM512KB_DTCM512KBAxi",
    vopts = CORE_MINI_AXI_VOPTS,
)

CORE_MINI_AXI_BLACKBOX_DESIGNS = [
    "CKLNQD10BWP6T20P96CPDLVT",
    "TS1N12FFCLLMBLVTD2048X128M4SWBSHO",
    "TS1N12FFCLLSBLVTD512X128M4SWBSHO",
    "sasdulssd8LOW1p512x128m4b1w0c0p0d0l0rm3sdrw01",
    "sasdulssd8LOW1p2048x128m4b2w0c0p0d0l0rm3sdrw01",
]

CORE_MINI_AXI_LINT_TAGS = [
    "STARC05-1.3.1.3",
    "STARC05-2.7.1.3a",
    "STARC05-2.7.1.3b",
]

vcstatic_lint(
    name = "core_mini_axi_cc_library_lint_check",
    blackbox_designs = CORE_MINI_AXI_BLACKBOX_DESIGNS,
    lint_tags = CORE_MINI_AXI_LINT_TAGS,
    module = "CoreMiniAxi",
    package = "core_mini_axi_cc_library_verilog",
)

vcstatic_lint(
    name = "core_mini_axi_cc_library_lint",
    blackbox_designs = CORE_MINI_AXI_BLACKBOX_DESIGNS,
    goal = "lint_rtl",
    lint_tags = CORE_MINI_AXI_LINT_TAGS,
    module = "CoreMiniAxi",
    package = "core_mini_axi_cc_library_verilog",
    waive_tags = ["UndrivenInTerm-ML"],
)

vcstatic_lint(
    name = "rvv_core_mini_axi_cc_library_lint",
    blackbox_designs = CORE_MINI_AXI_BLACKBOX_DESIGNS,
    goal = "lint_rtl",
    lint_tags = CORE_MINI_AXI_LINT_TAGS,
    module = "RvvCoreMiniAxi",
    package = "rvv_core_mini_axi_cc_library_verilog",
    waive_tags = ["UndrivenInTerm-ML"],
)

template_rule(
    chisel_cc_library,
    {
        "rvv_core_mini_tlul_cc_library": {
            "verilog_file_path": "RvvCoreMiniTlul.sv",
            "extra_outs": [
                "VRvvCoreMiniTlul_parameters.h",
                "RvvCoreMiniTlul.zip",
            ],
            "gen_flags": [
                "--moduleName=RvvCoreMini",
                "--fetchDataBits=128",
                "--lsuDataBits=128",
                "--enableRvv=True",
                "--enableFloat=True",
                "--useTlul=True",
            ],
            "module_name": "RvvCoreMiniTlul",
        },
        "rvv_core_mini_axi_cc_library": {
            "verilog_file_path": "RvvCoreMiniAxi.sv",
            "extra_outs": [
                "VRvvCoreMiniAxi_parameters.h",
                "RvvCoreMiniAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=RvvCoreMini",
                "--itcmSizeKBytes=8",
                "--dtcmSizeKBytes=32",
            ] + RVV_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "RvvCoreMiniAxi",
        },
        "rvv_core_mini_verification_axi_cc_library": {
            "verilog_file_path": "RvvCoreMiniVerificationAxi.sv",
            "extra_outs": [
                "VRvvCoreMiniVerificationAxi_parameters.h",
                "RvvCoreMiniVerificationAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=RvvCoreMiniVerification",
                "--enableVerification=True",
            ] + RVV_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "RvvCoreMiniVerificationAxi",
        },
        "rvv_core_mini_highmem_axi_cc_library": {
            "extra_outs": [
                "VRvvCoreMiniHighmemAxi_parameters.h",
                "RvvCoreMiniHighmemAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=RvvCoreMini",
                "--itcmSizeKBytes=1024",
                "--dtcmSizeKBytes=1024",
                # Highmem naming is handled in Core.scala
            ] + RVV_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "RvvCoreMiniHighmemAxi",
        },
        "rvv_core_mini_itcm512kb_dtcm512kb_axi_cc_library": {
            "extra_outs": [
                "VRvvCoreMini_ITCM512KB_DTCM512KBAxi_parameters.h",
                "RvvCoreMini_ITCM512KB_DTCM512KBAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=RvvCoreMini",
                "--itcmSizeKBytes=512",
                "--dtcmSizeKBytes=512",
            ] + RVV_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "RvvCoreMini_ITCM512KB_DTCM512KBAxi",
        },
    },
    chisel_lib = ":coralnpu",
    emit_class = "coralnpu.EmitCore",
    vopts = RVV_CORE_MINI_AXI_VOPTS,
)

filter_files_by_extension(
    name = "rvv_core_mini_verification_axi_cc_library_emit_verilog_single_sv",
    src = ":rvv_core_mini_verification_axi_cc_library_emit_verilog",
    extensions = ["sv"],
)

filegroup(
    name = "rvv_core_mini_tlul_verilog",
    srcs = [":rvv_core_mini_tlul_cc_library_verilog"],
)

# VME (Zvt) variant. Adds the non-tile mset* CSR plumbing on top of the RVV
# core. Kept as a separate template_rule call so the RVV-only targets above
# remain byte-identical (the ZVT_ON define widens the RVVConfigState struct).
template_rule(
    chisel_cc_library,
    {
        "vme_core_mini_axi_cc_library": {
            "verilog_file_path": "VmeCoreMiniAxi.sv",
            "extra_outs": [
                "VVmeCoreMiniAxi_parameters.h",
                "VmeCoreMiniAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=VmeCoreMini",
                "--itcmSizeKBytes=8",
                "--dtcmSizeKBytes=32",
            ] + VME_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "VmeCoreMiniAxi",
        },
        "vme_core_mini_verification_axi_cc_library": {
            "verilog_file_path": "VmeCoreMiniVerificationAxi.sv",
            "extra_outs": [
                "VVmeCoreMiniVerificationAxi_parameters.h",
                "VmeCoreMiniVerificationAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=VmeCoreMiniVerification",
                "--enableVerification=True",
            ] + VME_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "VmeCoreMiniVerificationAxi",
            "tags": ["manual"],
        },
        "vme_core_mini_highmem_axi_cc_library": {
            "extra_outs": [
                "VVmeCoreMiniHighmemAxi_parameters.h",
                "VmeCoreMiniHighmemAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=VmeCoreMini",
                "--itcmSizeKBytes=1024",
                "--dtcmSizeKBytes=1024",
            ] + VME_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "VmeCoreMiniHighmemAxi",
            "tags": ["manual"],
        },
        "vme_core_mini_verification_highmem_axi_cc_library": {
            "verilog_file_path": "VmeCoreMiniVerificationHighmemAxi.sv",
            "extra_outs": [
                "VVmeCoreMiniVerificationHighmemAxi_parameters.h",
                "VmeCoreMiniVerificationHighmemAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=VmeCoreMiniVerification",
                "--enableVerification=True",
                "--itcmSizeKBytes=1024",
                "--dtcmSizeKBytes=1024",
            ] + VME_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "VmeCoreMiniVerificationHighmemAxi",
            "tags": ["manual"],
        },
    },
    chisel_lib = ":coralnpu",
    emit_class = "coralnpu.EmitCore",
    vopts = VME_CORE_MINI_AXI_VOPTS,
)

filter_files_by_extension(
    name = "vme_core_mini_verification_axi_cc_library_emit_verilog_single_sv",
    src = ":vme_core_mini_verification_axi_cc_library_emit_verilog",
    extensions = ["sv"],
    tags = ["manual"],
)

vcstatic_lint(
    name = "vme_core_mini_axi_cc_library_lint",
    blackbox_designs = CORE_MINI_AXI_BLACKBOX_DESIGNS,
    goal = "lint_rtl",
    lint_tags = CORE_MINI_AXI_LINT_TAGS,
    module = "VmeCoreMiniAxi",
    package = "vme_core_mini_axi_cc_library_verilog",
    waive_tags = ["UndrivenInTerm-ML"],
)

# Hive (Queen + WorkerBee + ForagerBee) next to RVV. Its own template_rule call so the RVV
# and VME targets above stay byte-identical.
template_rule(
    chisel_cc_library,
    {
        "hive_core_mini_tlul_cc_library": {
            "verilog_file_path": "HiveCoreMiniTlul.sv",
            "extra_outs": [
                "VHiveCoreMiniTlul_parameters.h",
                "HiveCoreMiniTlul.zip",
            ],
            "gen_flags": [
                "--moduleName=HiveCoreMini",
                "--fetchDataBits=128",
                "--lsuDataBits=128",
                "--enableRvv=True",
                "--enableFloat=True",
                "--enableHive=True",
                "--useTlul=True",
            ],
            "module_name": "HiveCoreMiniTlul",
        },
        "hive_core_mini_axi_cc_library": {
            "verilog_file_path": "HiveCoreMiniAxi.sv",
            "extra_outs": [
                "VHiveCoreMiniAxi_parameters.h",
                "HiveCoreMiniAxi.zip",
            ],
            "gen_flags": [
                "--moduleName=HiveCoreMini",
                "--itcmSizeKBytes=8",
                "--dtcmSizeKBytes=32",
            ] + HIVE_CORE_MINI_AXI_COMMON_GEN_FLAGS,
            "module_name": "HiveCoreMiniAxi",
        },
    },
    chisel_lib = ":coralnpu",
    emit_class = "coralnpu.EmitCore",
    vopts = HIVE_CORE_MINI_AXI_VOPTS,
)

filegroup(
    name = "hive_core_mini_tlul_verilog",
    srcs = [":hive_core_mini_tlul_cc_library_verilog"],
)

vcstatic_lint(
    name = "hive_core_mini_axi_cc_library_lint",
    blackbox_designs = CORE_MINI_AXI_BLACKBOX_DESIGNS,
    goal = "lint_rtl",
    lint_tags = CORE_MINI_AXI_LINT_TAGS,
    module = "HiveCoreMiniAxi",
    package = "hive_core_mini_axi_cc_library_verilog",
    waive_tags = ["UndrivenInTerm-ML"],
)

verilog_zip_bundle(
    name = "core_mini_axi_bundle",
    lib = ":core_mini_axi_cc_library_verilog",
)

chisel_cc_library(
    name = "banked_dtcm_cc_library",
    chisel_lib = ":coralnpu",
    emit_class = "coralnpu.BankedDtcmEmitter",
    gen_flags = [
        "--lsuDataBits=128",
    ],
    module_name = "BankedDtcm",
)

chisel_cc_library(
    name = "banked_itcm_cc_library",
    chisel_lib = ":coralnpu",
    emit_class = "coralnpu.BankedItcmEmitter",
    gen_flags = [
        "--lsuDataBits=128",
    ],
    module_name = "BankedItcm",
)

chisel_cc_library(
    name = "dvu_cc_library",
    chisel_lib = ":coralnpu_scalar",
    emit_class = "coralnpu.EmitDvu",
    module_name = "Dvu",
)

chisel_cc_library(
    name = "mlu_cc_library",
    chisel_lib = ":coralnpu_scalar",
    emit_class = "coralnpu.EmitMlu",
    module_name = "Mlu",
)

chisel_binary(
    name = "decode_table_dump",
    srcs = [
        "scalar/DecodeTableDump.scala",
    ],
    main_class = "coralnpu.DecodeTableDump",
    deps = [
        ":coralnpu_base",
        ":coralnpu_float",
        ":coralnpu_scalar",
    ],
)

genrule(
    name = "alphabet_core_mini_axi",
    outs = ["alphabet_core_mini_axi.json"],
    cmd = "$(location :decode_table_dump) --config=core_mini_axi --output=$@",
    tools = [":decode_table_dump"],
)
