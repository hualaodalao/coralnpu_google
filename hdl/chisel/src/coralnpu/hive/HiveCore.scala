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

// Each box lists every port of its SV module, including the observation outputs that
// HiveCore leaves unconnected, so that lint reports no missing pins.
class QueenTopBox extends BlackBox with HasBlackBoxResource {
  override def desiredName = "Queen_QueenTop"

  val io = IO(new Bundle {
    val clock = Input(Clock())
    val reset = Input(Bool())

    val io_inst    = Vec(HiveDsa.lanes, Flipped(Decoupled(new HiveIssue)))
    val io_regRead = Vec(2 * HiveDsa.lanes, Flipped(Valid(UInt(HiveDsa.wordBits.W))))
    val io_trap    = Output(Valid(new HiveTrap))
    val io_asyncRd = Decoupled(new HiveAsyncRd)

    val io_gemm_ready = Input(Bool())
    val io_gemm       = Valid(Vec(HiveDsa.lanes, new HiveLaneCmd))
    val io_dma_ready  = Input(Bool())
    val io_dma        = Valid(Vec(HiveDsa.lanes, new HiveLaneCmd))

    val io_gemmResp = Flipped(Decoupled(new HiveDsaRegResp))
    val io_dmaResp  = Flipped(Decoupled(new HiveDsaRegResp))

    val io_gemmCompletion = Input(Valid(new HiveDsaCompletion))
    val io_dmaCompletion  = Input(Valid(new HiveDsaCompletion))
    val io_vpuCompletion  = Input(Valid(new HiveDsaCompletion))

    val io_gemmWrErr    = Vec(HiveDsa.lanes, Input(Bool()))
    val io_dmaWrErr     = Vec(HiveDsa.lanes, Input(Bool()))
    val io_gemmDeviceIdle = Input(Bool())
    val io_dmaDeviceIdle  = Input(Bool())

    val io_memAxi = new HiveMemAxi

    val io_eventApb = new HiveApbTieOff

    val io_flushReq = Input(Bool())
    val io_flushAck = Output(Bool())

    val io_gemmFlushReq = Output(Bool())
    val io_gemmFlushAck = Input(Bool())
    val io_dmaFlushReq  = Output(Bool())
    val io_dmaFlushAck  = Input(Bool())

    val io_idle = Output(Bool())

    val io_faultValid    = Output(Bool())
    val io_faultKind     = Output(UInt(HiveDsa.faultKindBits.W))
    val io_faultEndpoint = Output(UInt(2.W))
    val io_faultCode     = Output(UInt(HiveDsa.faultCodeBits.W))
    val io_irq           = Output(Bool())
    val io_faultIrq      = Output(Bool())

    val io_gemmTrace  = Output(Valid(new HiveTrace))
    val io_dmaTrace   = Output(Valid(new HiveTrace))
    val io_schedTrace = Output(Valid(new HiveTrace))
    val io_events     = Output(Vec(HiveDsa.hwEventCount, UInt(HiveDsa.wordBits.W)))
    val io_timelines  = Output(Vec(HiveDsa.hwTimelineCount, UInt(HiveDsa.hwSignalTimelineBits.W)))
  })

  // Resources must be sorted topologically by dependency DAG.
  addResource("hdl/verilog/hive/queen/Queen_ram_2x262.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue2_PktEntry.sv")
  addResource("hdl/verilog/hive/queen/Queen_ram_2x6.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue2_RespEntry.sv")
  addResource("hdl/verilog/hive/queen/Queen_ram_8x256.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue8_UInt256.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenCmdQueueMem.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenCmdQueueMem_1.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenDsaDecoder.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenLoopReplay.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenLoopReplay_1.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenEndpointSync.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenEndpointCtrl.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenDsaAdapter.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenSchedCtrl.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenSyncState.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenEventSlave.sv")
  addResource("hdl/verilog/hive/queen/Queen_ram_16x33.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue16_QueenDsaRegResp.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenQrdTracker.sv")
  addResource("hdl/verilog/hive/queen/Queen_ram_8x3.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue8_UInt3.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenMemMaster.sv")
  addResource("hdl/verilog/hive/queen/Queen_ram_4x2.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue4_UInt2.sv")
  addResource("hdl/verilog/hive/queen/Queen_ram_16x2.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue16_UInt2.sv")
  addResource("hdl/verilog/hive/queen/Queen_ram_12x2.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue12_UInt2.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenMemArbiter.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenFlushCtrl.sv")
  addResource("hdl/verilog/hive/queen/Queen_RRArbiter2_QueenMemReq.sv")
  addResource("hdl/verilog/hive/queen/Queen_ram_8x1.sv")
  addResource("hdl/verilog/hive/queen/Queen_Queue8_UInt1.sv")
  addResource("hdl/verilog/hive/queen/Queen_QueenTop.sv")
}

class WorkerBeeBox extends BlackBox with HasBlackBoxResource {
  override def desiredName = "Wb_WorkerBee"

  val io = IO(new Bundle {
    val clock = Input(Clock())
    val reset = Input(Bool())

    val io_cmd_ready = Output(Bool())
    val io_cmd       = Flipped(Valid(Vec(HiveDsa.lanes, new HiveLaneCmd)))
    val io_resp      = Decoupled(new HiveDsaRegResp)
    val io_wrErr     = Vec(HiveDsa.lanes, Output(Bool()))
    val io_completion = Valid(new HiveDsaCompletion)

    val io_dmaA       = new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits)
    val io_dmaB       = new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits)
    val io_dmaC       = new HiveWrStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits)
    val io_dmaScaleA  = new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.scaleDataBits)
    val io_dmaScaleB  = new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.scaleDataBits)
    val io_dmaCScale  = new HiveWrStream(HiveDsa.gemmAddrBits, HiveDsa.cScaleDataBits)

    val io_flushReq  = Input(Bool())
    val io_flushAck  = Output(Bool())
    val io_deviceIdle = Output(Bool())
    val io_irq        = Output(Bool())

    val io_apb = new HiveDevApb

    val io_respForTracing_valid   = Output(Bool())
    val io_respForTracing_payload = Output(new HiveRespTrace)
    val io_status         = Output(new HiveWorkerStatus)

    val io_perf_dmaA       = Output(Bool())
    val io_perf_dmaB       = Output(Bool())
    val io_perf_dmaC       = Output(Bool())
    val io_perf_scaleA     = Output(Bool())
    val io_perf_scaleB     = Output(Bool())
    val io_perf_scaleC     = Output(Bool())
    val io_perf_array      = Output(Bool())
    val io_perf_stallA     = Output(Bool())
    val io_perf_stallB     = Output(Bool())
    val io_perf_epilogue   = Output(Bool())
    val io_perf_busy       = Output(Bool())
    val io_perf_cRowIn     = Output(Bool())
    val io_perf_rdSelFirst = Output(Bool())
    val io_perf_rdSelLast  = Output(Bool())
  })

  // Resources must be sorted topologically by dependency DAG.
  addResource("hdl/verilog/hive/workerbee/Wb_QueenDsaRegIf.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeCalcConfig.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_ram_64x256.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_Queue64_UInt256.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_StreamFifo.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_ram_64x640.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_Queue64_UInt640.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_StreamFifo_2.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_ram_64x32.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_Queue64_UInt32.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_StreamFifo_3.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeScratchpad.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeDmaRdOnly.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeDmaRdOnly_1.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeDmaWrOnly.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeExecutor2.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbRequant.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbOutCvt.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_FpMulMx8.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_FpCvtMx8ToMid.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_FpCvtMx4ToMx8Mid.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_FpMulBf16Mx.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_FpAddLazy3.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_Mx4BlockInt.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbFusionMacFp.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbFusionMacInt.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbWorkUnit.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbWorkerOsM1.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbWorker.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbComb.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbOsM1Feeder.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WbOsM1Sequencer.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeDmaRdOnly_2.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeDmaRdOnly_3.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBeeDmaScaleWr.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_ram_2x8.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_Queue2_UInt8.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_StreamFifo_5.sv")
  addResource("hdl/verilog/hive/workerbee/Wb_WorkerBee.sv")
}

class ForagerBeeBox(addrBits: Int) extends BlackBox with HasBlackBoxResource {
  override def desiredName = "Fb_ForagerBee"

  val io = IO(new Bundle {
    val clock = Input(Clock())
    val reset = Input(Bool())

    val io_cmd_ready = Output(Bool())
    val io_cmd       = Flipped(Valid(Vec(HiveDsa.lanes, new HiveLaneCmd)))
    val io_resp      = Decoupled(new HiveDsaRegResp)
    val io_wrErr     = Vec(HiveDsa.lanes, Output(Bool()))
    val io_completion = Valid(new HiveDsaCompletion)

    val io_bus = Vec(HiveDsa.dmaPorts, new HiveFbBusPort(addrBits, HiveDsa.dmaDataBits))

    val io_deviceIdle = Output(Bool())
    val io_flushReq  = Input(Bool())
    val io_flushAck  = Output(Bool())
    val io_irq       = Output(Bool())

    val io_apb = new HiveDevApb
  })

  // Resources must be sorted topologically by dependency DAG.
  addResource("hdl/verilog/hive/foragerbee/Fb_ram_64x256.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_Queue64_UInt256.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbByteReader.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbByteWriter.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbFormatConverter.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbMxQuantizer.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbTransposeBuffer.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbScatterGatherCtrl.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbEngine.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbIm2colAddrGen.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbEngine_1.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_ram_4x983.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_Queue4_FbCmd.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_StreamFifo.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbDispatcher.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbTile2LinearExpander.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_StreamArbiter.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_FbCore.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_QueenDsaRegIf.sv")
  addResource("hdl/verilog/hive/foragerbee/Fb_ForagerBee.sv")
}

/** Hive DSA: Queen dispatches to WorkerBee (GEMM endpoint) and ForagerBee
  * (DMA endpoint). The VPU endpoint is not attached, so its completion is
  * tied off.
  */
class HiveCore(p: Parameters) extends Module {
  require(p.instructionLanes == HiveDsa.lanes,
    s"HiveCore: instructionLanes(${p.instructionLanes}) must be ${HiveDsa.lanes}")
  require(p.hive.addrBits == 40, s"HiveCore: hive.addrBits(${p.hive.addrBits}) must be 40")

  val io = IO(new HiveCoreIO(p))

  private val queen = Module(new QueenTopBox)
  private val gemm  = Module(new WorkerBeeBox)
  private val dma   = Module(new ForagerBeeBox(p.hive.addrBits))

  queen.io.clock := clock
  queen.io.reset := reset.asBool
  gemm.io.clock := clock
  gemm.io.reset := reset.asBool
  dma.io.clock := clock
  dma.io.reset := reset.asBool

  def tieOffApb(apb: HiveApbTieOff): Unit = {
    apb.PADDR   := 0.U
    apb.PSEL    := false.B
    apb.PENABLE := false.B
    apb.PWRITE  := false.B
    apb.PWDATA  := 0.U
    apb.PPROT   := 0.U
    apb.PSTRB   := 0.U
  }
  tieOffApb(queen.io.io_eventApb)
  for (apb <- Seq(gemm.io.io_apb, dma.io.io_apb)) {
    apb.PADDR   := 0.U
    apb.PSEL    := false.B
    apb.PENABLE := false.B
    apb.PWRITE  := false.B
    apb.PWDATA  := 0.U
  }

  io.inst <> queen.io.io_inst
  queen.io.io_regRead := io.regRead
  io.trap := queen.io.io_trap
  io.asyncRd <> queen.io.io_asyncRd
  HiveChan.connectMemAxi(io.memAxi, queen.io.io_memAxi)
  io.idle := queen.io.io_idle
  io.irq := queen.io.io_irq
  io.flushAck := queen.io.io_flushAck
  queen.io.io_flushReq := io.flushReq

  io.fault.valid := queen.io.io_faultValid
  io.fault.bits.kind := queen.io.io_faultKind
  io.fault.bits.endpoint := queen.io.io_faultEndpoint
  io.fault.bits.code := queen.io.io_faultCode

  gemm.io.io_cmd.valid := queen.io.io_gemm.valid
  gemm.io.io_cmd.bits := queen.io.io_gemm.bits
  queen.io.io_gemm_ready := gemm.io.io_cmd_ready
  gemm.io.io_resp <> queen.io.io_gemmResp
  queen.io.io_gemmCompletion.valid := gemm.io.io_completion.valid
  queen.io.io_gemmCompletion.bits := gemm.io.io_completion.bits
  queen.io.io_gemmWrErr := gemm.io.io_wrErr
  queen.io.io_gemmDeviceIdle := gemm.io.io_deviceIdle
  gemm.io.io_flushReq := queen.io.io_gemmFlushReq
  queen.io.io_gemmFlushAck := gemm.io.io_flushAck

  dma.io.io_cmd.valid := queen.io.io_dma.valid
  dma.io.io_cmd.bits := queen.io.io_dma.bits
  queen.io.io_dma_ready := dma.io.io_cmd_ready
  dma.io.io_resp <> queen.io.io_dmaResp
  queen.io.io_dmaCompletion.valid := dma.io.io_completion.valid
  queen.io.io_dmaCompletion.bits := dma.io.io_completion.bits
  queen.io.io_dmaWrErr := dma.io.io_wrErr
  queen.io.io_dmaDeviceIdle := dma.io.io_deviceIdle
  dma.io.io_flushReq := queen.io.io_dmaFlushReq
  queen.io.io_dmaFlushAck := dma.io.io_flushAck

  queen.io.io_vpuCompletion.valid := false.B
  queen.io.io_vpuCompletion.bits := 0.U.asTypeOf(new HiveDsaCompletion)

  // The external port and the device are both masters of a HiveChan, so each direction
  // of a channel is driven by exactly one of them.
  def connectChan(dst: HiveChan[_ <: Data], src: HiveChan[_ <: Data]): Unit = {
    dst.valid := src.valid
    dst.payload := src.payload
    src.ready := dst.ready
  }

  connectChan(io.gemmA.req, gemm.io.io_dmaA.req)
  connectChan(gemm.io.io_dmaA.rsp, io.gemmA.rsp)
  connectChan(io.gemmB.req, gemm.io.io_dmaB.req)
  connectChan(gemm.io.io_dmaB.rsp, io.gemmB.rsp)
  connectChan(io.gemmC.req, gemm.io.io_dmaC.req)
  connectChan(gemm.io.io_dmaC.rsp, io.gemmC.rsp)
  connectChan(io.gemmScaleA.req, gemm.io.io_dmaScaleA.req)
  connectChan(gemm.io.io_dmaScaleA.rsp, io.gemmScaleA.rsp)
  connectChan(io.gemmScaleB.req, gemm.io.io_dmaScaleB.req)
  connectChan(gemm.io.io_dmaScaleB.rsp, io.gemmScaleB.rsp)
  connectChan(io.gemmCScale.req, gemm.io.io_dmaCScale.req)
  connectChan(gemm.io.io_dmaCScale.rsp, io.gemmCScale.rsp)

  for (i <- 0 until HiveDsa.dmaPorts) {
    connectChan(io.dmaRd(i).req, dma.io.io_bus(i).rd)
    connectChan(dma.io.io_bus(i).rdData, io.dmaRd(i).rsp)
    connectChan(io.dmaWr(i).req, dma.io.io_bus(i).wr)
    connectChan(dma.io.io_bus(i).wrResp, io.dmaWr(i).rsp)
  }
}
