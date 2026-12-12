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

/** Shape of the Hive SystemVerilog blackboxes, which carry no parameters. */
object HiveDsa {
  val lanes         = 4
  val dsaRegAddrBits = 10
  val wordBits      = 32
  val cpuRegAddrBits = 5
  val faultCodeBits = 8
  val faultKindBits = 3
  val hwSignalGroupBits = 5
  val hwSignalTimelineBits = 3
  val hwTimelineCount = 8
  val hwEventCount   = 32
  val gemmAddrBits  = 32
  val gemmDataBits  = 256
  val scaleDataBits = 32
  val cScaleDataBits = 8
  val dmaPorts      = 2
  val dmaDataBits   = 256
  val burstLenBits  = 8

  // Queen's memory port: polling, atomics and the fetch of the GEMM/DMA instruction queues.
  val memAddrBits   = 32
  val memDataBits   = 256
  val memIdBits     = 4
  val memLenBits    = 8
}

class HiveIssue extends Bundle {
  val pc   = UInt(32.W)
  val inst = UInt(32.W)
}

class HiveTrap extends Bundle {
  val pc    = UInt(32.W)
  val inst  = UInt(32.W)
  val cause = UInt(HiveDsa.faultCodeBits.W)
}

object HiveTrapCause {
  val none     = 0
  val opcode   = 1
  val funct3   = 2
  val cmd      = 3
  val endpoint = 4
  val reserved = 5
  val regBase  = 6
  val bit25    = 7
  val emptyRun = 8
}

class HiveAsyncRd extends Bundle {
  val addr = UInt(HiveDsa.cpuRegAddrBits.W)
  val data = UInt(HiveDsa.wordBits.W)
}

class HiveFault extends Bundle {
  val kind     = UInt(HiveDsa.faultKindBits.W)
  val endpoint = UInt(2.W)
  val code     = UInt(HiveDsa.faultCodeBits.W)
}

object HiveDsaOp extends ChiselEnum {
  val Write1, Write2, Read, Run = Value
}

class HiveDsaCmd extends Bundle {
  val op       = HiveDsaOp()
  val reg0Addr = UInt(HiveDsa.dsaRegAddrBits.W)
  val reg1Addr = UInt(HiveDsa.dsaRegAddrBits.W)
  val data0    = UInt(HiveDsa.wordBits.W)
  val data1    = UInt(HiveDsa.wordBits.W)
  val swTag    = UInt(HiveDsa.wordBits.W)
}

class HiveHwSignal extends Bundle {
  val enable    = Bool()
  val isTimeline = Bool()
  val group     = UInt(HiveDsa.hwSignalGroupBits.W)
  val mask      = UInt(HiveDsa.wordBits.W)
  val timeline  = UInt(HiveDsa.hwSignalTimelineBits.W)
}

class HiveDsaCompletion extends Bundle {
  val swTag    = UInt(HiveDsa.wordBits.W)
  val hwTag    = UInt(HiveDsa.wordBits.W)
  val error    = Bool()
  val code     = UInt(HiveDsa.faultCodeBits.W)
  val hwSignal = new HiveHwSignal
}

class HiveDsaRegResp extends Bundle {
  val data = UInt(HiveDsa.wordBits.W)
  val err  = Bool()
}

class HiveTrace extends Bundle {
  val swTag = UInt(HiveDsa.wordBits.W)
  val hwTag = UInt(HiveDsa.wordBits.W)
}

class HiveRespTrace extends Bundle {
  val pc    = UInt(32.W)
  val tag   = UInt(HiveDsa.faultCodeBits.W)
  val state = UInt(2.W)
}

class HiveWorkerStatus extends Bundle {
  val busy        = Bool()
  val inFlight    = Bool()
  val progress    = UInt(16.W)
  val aOccupancy  = UInt(7.W)
  val bOccupancy  = UInt(7.W)
  val cOccupancy  = UInt(7.W)
}

class HiveLaneCmd extends Bundle {
  val valid = Bool()
  val bits  = new HiveDsaCmd
}

// Memory-side channel payload classes are nested under a `payload` field so that the
// blackbox port names match the generated SV (`io_dmaA_req_payload_addr`).
class HiveRdReqPayload(addrBits: Int) extends Bundle {
  val addr = UInt(addrBits.W)
}

class HiveRdRspPayload(dataBits: Int) extends Bundle {
  val data = UInt(dataBits.W)
  val err  = Bool()
}

class HiveWrReqPayload(addrBits: Int, dataBits: Int) extends Bundle {
  val addr = UInt(addrBits.W)
  val data = UInt(dataBits.W)
  val strb = UInt((dataBits / 8).W)
}

class HiveWrRspPayload extends Bundle {
  val err = Bool()
}

class HiveBurstRdReqPayload(addrBits: Int) extends Bundle {
  val addr = UInt(addrBits.W)
  val len  = UInt(HiveDsa.burstLenBits.W)
}

class HiveBurstRdRspPayload(dataBits: Int) extends Bundle {
  val data = UInt(dataBits.W)
  val sof  = Bool()
  val eof  = Bool()
  val err  = Bool()
}

class HiveBurstWrReqPayload(addrBits: Int, dataBits: Int) extends Bundle {
  val addr = UInt(addrBits.W)
  val len  = UInt(HiveDsa.burstLenBits.W)
  val data = UInt(dataBits.W)
  val strb = UInt((dataBits / 8).W)
  val sof  = Bool()
  val eof  = Bool()
}

/** Valid/ready channel with a `payload` field, so that blackbox port names match the
  * Hive SV devices (`io_dmaA_req_payload_addr`).
  */
class HiveChan[P <: Data](gen: P) extends Bundle {
  val valid   = Output(Bool())
  val ready   = Input(Bool())
  val payload = gen
}

object HiveChan {
  /** Connects two channels that face the same way in their modules, such as a port passed
    * down to a submodule: valid and payload travel from `src` to `dst`, ready the other way.
    */
  def connect(dst: HiveChan[_ <: Data], src: HiveChan[_ <: Data]): Unit = {
    dst.valid   := src.valid
    dst.payload := src.payload
    src.ready   := dst.ready
  }

  def connectMemAxi(dst: HiveMemAxi, src: HiveMemAxi): Unit = {
    connect(dst.aw, src.aw)
    connect(dst.w, src.w)
    connect(dst.ar, src.ar)
    connect(src.r, dst.r)
    connect(src.b, dst.b)
  }
}

class HiveRdStream(addrBits: Int, dataBits: Int) extends Bundle {
  val req = new HiveChan(new HiveRdReqPayload(addrBits))
  val rsp = Flipped(new HiveChan(new HiveRdRspPayload(dataBits)))
}

class HiveWrStream(addrBits: Int, dataBits: Int) extends Bundle {
  val req = new HiveChan(new HiveWrReqPayload(addrBits, dataBits))
  val rsp = Flipped(new HiveChan(new HiveWrRspPayload))
}

class HiveBurstRdStream(addrBits: Int, dataBits: Int) extends Bundle {
  val req = new HiveChan(new HiveBurstRdReqPayload(addrBits))
  val rsp = Flipped(new HiveChan(new HiveBurstRdRspPayload(dataBits)))
}

class HiveBurstWrStream(addrBits: Int, dataBits: Int) extends Bundle {
  val req = new HiveChan(new HiveBurstWrReqPayload(addrBits, dataBits))
  val rsp = Flipped(new HiveChan(new HiveWrRspPayload))
}

/** Master-view bus of one ForagerBee port, with the four channels of FbStreamBus. */
class HiveFbBusPort(addrBits: Int, dataBits: Int) extends Bundle {
  val wr     = new HiveBurstWrStream(addrBits, dataBits).req
  val wrResp = new HiveBurstWrStream(addrBits, dataBits).rsp
  val rd     = new HiveBurstRdStream(addrBits, dataBits).req
  val rdData = new HiveBurstRdStream(addrBits, dataBits).rsp
}

class HiveMemAddr extends Bundle {
  val addr  = UInt(HiveDsa.memAddrBits.W)
  val id    = UInt(HiveDsa.memIdBits.W)
  val len   = UInt(HiveDsa.memLenBits.W)
  val size  = UInt(3.W)
  val burst = UInt(2.W)
}

class HiveMemWrData extends Bundle {
  val data = UInt(HiveDsa.memDataBits.W)
  val strb = UInt((HiveDsa.memDataBits / 8).W)
  val last = Bool()
}

class HiveMemRdData extends Bundle {
  val data = UInt(HiveDsa.memDataBits.W)
  val id   = UInt(HiveDsa.memIdBits.W)
  val last = Bool()
  val resp = UInt(2.W)
}

class HiveMemWrResp extends Bundle {
  val id   = UInt(HiveDsa.memIdBits.W)
  val resp = UInt(2.W)
}

/** Queen's AXI4 memory port, as a master. The channels are HiveChans so that the blackbox
  * port names match the generated SV (`io_memAxi_aw_payload_addr`).
  */
class HiveMemAxi extends Bundle {
  val aw = new HiveChan(new HiveMemAddr)
  val w  = new HiveChan(new HiveMemWrData)
  val ar = new HiveChan(new HiveMemAddr)
  val r  = Flipped(new HiveChan(new HiveMemRdData))
  val b  = Flipped(new HiveChan(new HiveMemWrResp))
}

/** APB4 slave left unselected: Queen's event port and the devices' debug ports. */
class HiveApbTieOff extends Bundle {
  val PADDR   = Input(UInt(32.W))
  val PSEL    = Input(Bool())
  val PENABLE = Input(Bool())
  val PWRITE  = Input(Bool())
  val PWDATA  = Input(UInt(32.W))
  val PPROT   = Input(UInt(3.W))
  val PSTRB   = Input(UInt(4.W))
  val PREADY  = Output(Bool())
  val PRDATA  = Output(UInt(32.W))
  val PSLVERR = Output(Bool())
}

/** APB3 debug slave of WorkerBee and ForagerBee, left unselected. */
class HiveDevApb extends Bundle {
  val PADDR   = Input(UInt(12.W))
  val PSEL    = Input(Bool())
  val PENABLE = Input(Bool())
  val PWRITE  = Input(Bool())
  val PWDATA  = Input(UInt(32.W))
  val PREADY  = Output(Bool())
  val PRDATA  = Output(UInt(32.W))
  val PSLVERR = Output(Bool())
}

/** What the scalar core sees of Hive: the instruction lanes with the GPR operands
  * Queen samples the cycle after it takes an instruction, the illegal-instruction
  * report Queen makes while a lane is presented, the asynchronous QRD writeback, and whether
  * Queen has nothing left to answer.
  */
class HiveCpuIO(p: Parameters) extends Bundle {
  val inst    = Vec(p.instructionLanes, Flipped(Decoupled(new HiveIssue)))
  val regRead = Vec(2 * p.instructionLanes, Flipped(Valid(UInt(HiveDsa.wordBits.W))))
  val trap    = Output(Valid(new HiveTrap))
  val asyncRd = Decoupled(new HiveAsyncRd)
  val idle    = Output(Bool())
}

class HiveCoreIO(p: Parameters) extends HiveCpuIO(p) {
  val irq   = Output(Bool())
  val fault = Output(Valid(new HiveFault))

  val flushReq = Input(Bool())
  val flushAck = Output(Bool())

  val gemmA      = new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits)
  val gemmB      = new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits)
  val gemmScaleA = new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.scaleDataBits)
  val gemmScaleB = new HiveRdStream(HiveDsa.gemmAddrBits, HiveDsa.scaleDataBits)
  val gemmC      = new HiveWrStream(HiveDsa.gemmAddrBits, HiveDsa.gemmDataBits)
  val gemmCScale = new HiveWrStream(HiveDsa.gemmAddrBits, HiveDsa.cScaleDataBits)

  val dmaRd = Vec(HiveDsa.dmaPorts, new HiveBurstRdStream(p.hive.addrBits, HiveDsa.dmaDataBits))
  val dmaWr = Vec(HiveDsa.dmaPorts, new HiveBurstWrStream(p.hive.addrBits, HiveDsa.dmaDataBits))

  val memAxi = new HiveMemAxi
}
