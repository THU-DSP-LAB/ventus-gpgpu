/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package pipeline

import chisel3._
import chisel3.util._
import rtcore._
import top.parameters._

/** The existing instrId wires carry this opaque source/local-ID encoding.
  * It is never a warp ID or a cache MSHR index.
  */
object RtMemoryRequesterTag {
  def rt(id: UInt): UInt = Cat(1.U(1.W), id.pad(memory_requester_local_id_bits))
  def lsu(id: UInt): UInt = Cat(0.U(1.W), id(memory_requester_local_id_bits - 1, 0))
  def isRt(tag: UInt): Bool = tag(memory_requester_tag_bits - 1)
  def localId(tag: UInt): UInt = tag(memory_requester_local_id_bits - 1, 0)
}

/** Compatibility/test composition of the same Memory Unit and backend. */
class RtCurrentVentusMemoryPort(params: RtMemoryUnitParams) extends Module {
  val io = IO(new Bundle {
    val logicalRequest = Flipped(Decoupled(new RtMemReq128(params.core, params.destinationIndexBits)))
    val logicalResponse = Decoupled(new RtMemRsp128(params.core, params.destinationIndexBits))
    val protocolFault = Decoupled(new RtMemoryProtocolFault(params))
    val outstandingMask = Output(UInt(params.outstandingEntryCount.W))
    val globalNormalRequest = Flipped(Decoupled(new DCacheCoreReq_np))
    val globalNormalResponse = Decoupled(new DCacheCoreRsp_np)
    val globalRequest = Decoupled(new DCacheCoreReq_np)
    val globalResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
    val sharedNormalRequest = Flipped(Decoupled(new ShareMemCoreReq_np))
    val sharedNormalResponse = Decoupled(new DCacheCoreRsp_np)
    val sharedRequest = Decoupled(new ShareMemCoreReq_np)
    val sharedResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
  })
  private val memory = Module(new RtMemoryUnit(params))
  private val backend = Module(new RtCurrentVentusMemoryBackend(params))
  memory.io.logicalRequest <> io.logicalRequest
  io.logicalResponse <> memory.io.logicalResponse
  io.protocolFault <> memory.io.protocolFault
  io.outstandingMask := memory.io.outstandingMask
  backend.io.rtRequest <> memory.io.backendRequest
  memory.io.backendResponse <> backend.io.rtResponse
  backend.io.globalNormalRequest <> io.globalNormalRequest
  io.globalNormalResponse <> backend.io.globalNormalResponse
  io.globalRequest <> backend.io.globalRequest
  backend.io.globalResponse <> io.globalResponse
  backend.io.sharedNormalRequest <> io.sharedNormalRequest
  io.sharedNormalResponse <> backend.io.sharedNormalResponse
  io.sharedRequest <> backend.io.sharedRequest
  backend.io.sharedResponse <> io.sharedResponse
}

/** Physical backend outside RtSubsystem: no RT owner table or request holding. */
class RtCurrentVentusMemoryBackend(params: RtMemoryUnitParams) extends Module {
  val io = IO(new Bundle {
    val rtRequest = Flipped(Decoupled(new RtMemoryBackendRequest(params)))
    val rtResponse = Decoupled(new RtMemoryBackendResponse(params))
    val globalNormalRequest = Flipped(Decoupled(new DCacheCoreReq_np))
    val globalNormalResponse = Decoupled(new DCacheCoreRsp_np)
    val globalRequest = Decoupled(new DCacheCoreReq_np)
    val globalResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
    val sharedNormalRequest = Flipped(Decoupled(new ShareMemCoreReq_np))
    val sharedNormalResponse = Decoupled(new DCacheCoreRsp_np)
    val sharedRequest = Decoupled(new ShareMemCoreReq_np)
    val sharedResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
  })
  private val globalAdapter = Module(new RtCurrentVentusDCacheAdapter(params))
  private val sharedAdapter = Module(new RtCurrentVentusSharedMemoryAdapter(params))
  val toShared = io.rtRequest.bits.accessKind === RtMemAccessKind.Shared
  sharedAdapter.io.rtRequest.valid := io.rtRequest.valid && toShared
  globalAdapter.io.rtRequest.valid := io.rtRequest.valid && !toShared
  sharedAdapter.io.rtRequest.bits := io.rtRequest.bits
  globalAdapter.io.rtRequest.bits := io.rtRequest.bits
  io.rtRequest.ready := Mux(toShared, sharedAdapter.io.rtRequest.ready, globalAdapter.io.rtRequest.ready)
  private val responses = Module(new RtResettableRRArbiter(new RtMemoryBackendResponse(params), 2))
  responses.io.in(0) <> sharedAdapter.io.rtResponse
  responses.io.in(1) <> globalAdapter.io.rtResponse
  io.rtResponse <> responses.io.out
  sharedAdapter.io.normalRequest <> io.sharedNormalRequest
  io.sharedNormalResponse <> sharedAdapter.io.normalResponse
  io.sharedRequest <> sharedAdapter.io.memoryRequest
  sharedAdapter.io.memoryResponse <> io.sharedResponse
  globalAdapter.io.normalRequest <> io.globalNormalRequest
  io.globalNormalResponse <> globalAdapter.io.normalResponse
  io.globalRequest <> globalAdapter.io.memoryRequest
  globalAdapter.io.memoryResponse <> io.globalResponse
}

/** Pure packet formatting and fair physical-port arbitration; no RT owner table
  * or payload holding here. One registered RT response skid per physical port.
  */
class RtCurrentVentusDCacheAdapter(params: RtMemoryUnitParams) extends Module {
  require(num_thread == 32 && xLen == 32 && dcache_BlockWords == 32)
  require(params.transactionIdBits <= memory_requester_local_id_bits)
  val io = IO(new Bundle {
    val normalRequest = Flipped(Decoupled(new DCacheCoreReq_np))
    val normalResponse = Decoupled(new DCacheCoreRsp_np)
    val rtRequest = Flipped(Decoupled(new RtMemoryBackendRequest(params)))
    val rtResponse = Decoupled(new RtMemoryBackendResponse(params))
    val memoryRequest = Decoupled(new DCacheCoreReq_np)
    val memoryResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
  })
  private val rtNativeRequest = Wire(new DCacheCoreReq_np)
  rtNativeRequest := 0.U.asTypeOf(rtNativeRequest)
  rtNativeRequest.instrId := RtMemoryRequesterTag.rt(io.rtRequest.bits.localTransactionId)
  rtNativeRequest.tag := io.rtRequest.bits.blockAddress(
    xLen - 1,
    dcache_SetIdxBits + dcache_BlockOffsetBits + dcache_WordOffsetBits)
  rtNativeRequest.setIdx := io.rtRequest.bits.blockAddress(
    dcache_SetIdxBits + dcache_BlockOffsetBits + dcache_WordOffsetBits - 1,
    dcache_BlockOffsetBits + dcache_WordOffsetBits)
  if (MMU_ENABLED) {
    rtNativeRequest.asid.get := 0.U
  }
  rtNativeRequest.opcode := Mux(io.rtRequest.bits.isWrite, 1.U, 0.U)
  rtNativeRequest.param := 0.U
  rtNativeRequest.spike_info.foreach { info =>
    info.pc := 0.U
    info.vaddr := io.rtRequest.bits.blockAddress
  }
  for (word <- 0 until 32) {
    val fragment = word / 8
    val wordByteMask = io.rtRequest.bits.byteMask(word * 4 + 3, word * 4)
    val naturalWordData = io.rtRequest.bits.data(word * xLen + xLen - 1, word * xLen)
    // The current DCache core port is scalar-LSU-shaped: one-byte and upper
    // halfword lane data is expected in the low bits and CoreReqPipe shifts it
    // into position.  RT packets already hold bytes in natural line position,
    // so undo that interface shift here.  Other arbitrary masks pass through.
    val dcacheWordData = Mux(
      wordByteMask.andR,
      naturalWordData,
      Mux(
        PopCount(wordByteMask) === 1.U,
        naturalWordData >> (OHToUInt(wordByteMask) << 3),
        Mux(wordByteMask(3, 2).andR, naturalWordData >> 16, naturalWordData)
      )
    )
    val wordActive = io.rtRequest.bits.fragmentValid(fragment) &&
      (!io.rtRequest.bits.isWrite || wordByteMask.orR)
    rtNativeRequest.perLaneAddr(word).activeMask := wordActive
    rtNativeRequest.perLaneAddr(word).blockOffset := word.U
    rtNativeRequest.perLaneAddr(word).wordOffset1H :=
      Mux(io.rtRequest.bits.isWrite, wordByteMask, ((BigInt(1) << BytesOfWord) - 1).U)
    rtNativeRequest.data(word) := Mux(io.rtRequest.bits.isWrite, dcacheWordData, naturalWordData)
  }


  private val requests = Module(new RtResettableRRArbiter(new DCacheCoreReq_np, 2))
  requests.io.in(0) <> io.normalRequest
  requests.io.in(0).bits.instrId := RtMemoryRequesterTag.lsu(io.normalRequest.bits.instrId)
  requests.io.in(1).valid := io.rtRequest.valid
  requests.io.in(1).bits := rtNativeRequest
  io.rtRequest.ready := requests.io.in(1).ready
  io.memoryRequest <> requests.io.out
  when(io.normalRequest.fire) {
    assert(io.normalRequest.bits.instrId < lsu_nMshrEntry.U)
  }
  when(io.rtRequest.fire) {
    assert(io.rtRequest.bits.blockAddress(6, 0) === 0.U)
    assert(io.rtRequest.bits.fragmentValid.orR)
    for (fragment <- 0 until 4) {
      when(io.rtRequest.bits.isWrite && io.rtRequest.bits.fragmentValid(fragment)) {
        assert(io.rtRequest.bits.byteMask(fragment * 32 + 31, fragment * 32).orR)
      }
    }
  }
  private val responseIsRt = RtMemoryRequesterTag.isRt(io.memoryResponse.bits.instrId)
  private val skid = Module(new Queue(new RtMemoryBackendResponse(params), 1, pipe = true, flow = false))
  io.rtResponse <> skid.io.deq
  skid.io.enq.valid := io.memoryResponse.valid && responseIsRt
  skid.io.enq.bits.localTransactionId := RtMemoryRequesterTag.localId(io.memoryResponse.bits.instrId)
  skid.io.enq.bits.data := VecInit(io.memoryResponse.bits.data.zip(
    io.memoryResponse.bits.activeMask).map { case (data, active) => Mux(active, data, 0.U) }).asUInt
  skid.io.enq.bits.accessFault := false.B
  io.normalResponse.valid := io.memoryResponse.valid && !responseIsRt
  io.normalResponse.bits := io.memoryResponse.bits
  io.normalResponse.bits.instrId := RtMemoryRequesterTag.localId(io.memoryResponse.bits.instrId)
  io.memoryResponse.ready := Mux(responseIsRt, skid.io.enq.ready, io.normalResponse.ready)
  when(io.memoryResponse.fire && responseIsRt) {
    assert(RtMemoryRequesterTag.localId(io.memoryResponse.bits.instrId) < params.outstandingEntryCount.U)
  }
}

/** Pure packet formatting and fair physical-port arbitration; no RT owner table
  * or payload holding here. One registered RT response skid per physical port.
  */
class RtCurrentVentusSharedMemoryAdapter(params: RtMemoryUnitParams) extends Module {
  require(num_thread == 32 && xLen == 32 && dcache_BlockWords == 32)
  require(params.transactionIdBits <= memory_requester_local_id_bits)
  val io = IO(new Bundle {
    val normalRequest = Flipped(Decoupled(new ShareMemCoreReq_np))
    val normalResponse = Decoupled(new DCacheCoreRsp_np)
    val rtRequest = Flipped(Decoupled(new RtMemoryBackendRequest(params)))
    val rtResponse = Decoupled(new RtMemoryBackendResponse(params))
    val memoryRequest = Decoupled(new ShareMemCoreReq_np)
    val memoryResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
  })
  private val rtNativeRequest = Wire(new ShareMemCoreReq_np)
  rtNativeRequest := 0.U.asTypeOf(rtNativeRequest)
  rtNativeRequest.instrId := RtMemoryRequesterTag.rt(io.rtRequest.bits.localTransactionId)
  rtNativeRequest.isWrite := io.rtRequest.bits.isWrite
  rtNativeRequest.setIdx := io.rtRequest.bits.blockAddress(
    log2Ceil(sharedmem_depth) + dcache_BlockOffsetBits + dcache_WordOffsetBits - 1,
    dcache_BlockOffsetBits + dcache_WordOffsetBits)
  for (word <- 0 until 32) {
    val fragment = word / 8
    val wordByteMask = io.rtRequest.bits.byteMask(word * 4 + 3, word * 4)
    val wordActive = io.rtRequest.bits.fragmentValid(fragment) &&
      (!io.rtRequest.bits.isWrite || wordByteMask.orR)
    rtNativeRequest.perLaneAddr(word).activeMask := wordActive
    rtNativeRequest.perLaneAddr(word).blockOffset := word.U
    rtNativeRequest.perLaneAddr(word).wordOffset1H :=
      Mux(io.rtRequest.bits.isWrite, wordByteMask, ((BigInt(1) << BytesOfWord) - 1).U)
    rtNativeRequest.data(word) := io.rtRequest.bits.data(word * xLen + xLen - 1, word * xLen)
  }


  private val requests = Module(new RtResettableRRArbiter(new ShareMemCoreReq_np, 2))
  requests.io.in(0) <> io.normalRequest
  requests.io.in(0).bits.instrId := RtMemoryRequesterTag.lsu(io.normalRequest.bits.instrId)
  requests.io.in(1).valid := io.rtRequest.valid
  requests.io.in(1).bits := rtNativeRequest
  io.rtRequest.ready := requests.io.in(1).ready
  io.memoryRequest <> requests.io.out
  when(io.normalRequest.fire) {
    assert(io.normalRequest.bits.instrId < lsu_nMshrEntry.U)
  }
  when(io.rtRequest.fire) {
    assert(io.rtRequest.bits.blockAddress(6, 0) === 0.U)
    assert(io.rtRequest.bits.fragmentValid.orR)
    for (fragment <- 0 until 4) {
      when(io.rtRequest.bits.isWrite && io.rtRequest.bits.fragmentValid(fragment)) {
        assert(io.rtRequest.bits.byteMask(fragment * 32 + 31, fragment * 32).orR)
      }
    }
  }
  private val responseIsRt = RtMemoryRequesterTag.isRt(io.memoryResponse.bits.instrId)
  private val skid = Module(new Queue(new RtMemoryBackendResponse(params), 1, pipe = true, flow = false))
  io.rtResponse <> skid.io.deq
  skid.io.enq.valid := io.memoryResponse.valid && responseIsRt
  skid.io.enq.bits.localTransactionId := RtMemoryRequesterTag.localId(io.memoryResponse.bits.instrId)
  skid.io.enq.bits.data := VecInit(io.memoryResponse.bits.data.zip(
    io.memoryResponse.bits.activeMask).map { case (data, active) => Mux(active, data, 0.U) }).asUInt
  skid.io.enq.bits.accessFault := false.B
  io.normalResponse.valid := io.memoryResponse.valid && !responseIsRt
  io.normalResponse.bits := io.memoryResponse.bits
  io.normalResponse.bits.instrId := RtMemoryRequesterTag.localId(io.memoryResponse.bits.instrId)
  io.memoryResponse.ready := Mux(responseIsRt, skid.io.enq.ready, io.normalResponse.ready)
  when(io.memoryResponse.fire && responseIsRt) {
    assert(RtMemoryRequesterTag.localId(io.memoryResponse.bits.instrId) < params.outstandingEntryCount.U)
  }
}
