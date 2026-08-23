/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package pipeline

import chisel3._
import chisel3.util._
import rtcore._
import top.parameters._

/** Shared ownership rules for the current per-SM Ventus memory ports.
  *
  * The existing core-side bundles do not carry a requester-source bit.  The
  * adapter therefore borrows one native instrId for a single RT request and
  * prevents a normal LSU request with that same ID from entering the port
  * until the RT response returns.  All other normal IDs remain independent.
  */
private[pipeline] object RtCurrentVentusMemoryAdapter {
  val NativeIdCount: Int = lsu_nMshrEntry
  val DefaultRtInstrId: Int = NativeIdCount - 1
  val NormalOutstandingCountBits: Int = math.max(1, log2Ceil(num_thread + 1))
}

/** Complete logical-outstanding plus current-L1D port boundary for RtCore top. */
class RtCurrentVentusDCachePort(
  params: RtSharedLsuBoundaryParams,
  rtInstrId: Int = RtCurrentVentusMemoryAdapter.DefaultRtInstrId
) extends Module {
  val io = IO(new Bundle {
    val logicalRequest = Flipped(Decoupled(
      new RtMemReq128(params.core, params.destinationIndexBits)))
    val logicalResponse = Decoupled(
      new RtMemRsp128(params.core, params.destinationIndexBits))
    val protocolFault = Decoupled(new RtMemoryProtocolFault(params))
    val outstandingMask = Output(UInt(params.outstandingEntryCount.W))
    val normalRequest = Flipped(Decoupled(new DCacheCoreReq_np))
    val normalResponse = Decoupled(new DCacheCoreRsp_np)
    val memoryRequest = Decoupled(new DCacheCoreReq_np)
    val memoryResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
  })

  private val boundary = Module(new RtSharedLsuOutstandingBoundary(params))
  private val adapter = Module(new RtCurrentVentusDCacheAdapter(params, rtInstrId))

  boundary.io.logicalRequest <> io.logicalRequest
  io.logicalResponse <> boundary.io.logicalResponse
  io.protocolFault <> boundary.io.protocolFault
  io.outstandingMask := boundary.io.outstandingMask
  adapter.io.rtRequest <> boundary.io.sharedRequest
  boundary.io.sharedResponse <> adapter.io.rtResponse
  adapter.io.normalRequest <> io.normalRequest
  io.normalResponse <> adapter.io.normalResponse
  io.memoryRequest <> adapter.io.memoryRequest
  adapter.io.memoryResponse <> io.memoryResponse
}

/** Complete logical-outstanding plus current-SharedMemory boundary for RtCore top. */
class RtCurrentVentusSharedMemoryPort(
  params: RtSharedLsuBoundaryParams,
  rtInstrId: Int = RtCurrentVentusMemoryAdapter.DefaultRtInstrId
) extends Module {
  val io = IO(new Bundle {
    val logicalRequest = Flipped(Decoupled(
      new RtMemReq128(params.core, params.destinationIndexBits)))
    val logicalResponse = Decoupled(
      new RtMemRsp128(params.core, params.destinationIndexBits))
    val protocolFault = Decoupled(new RtMemoryProtocolFault(params))
    val outstandingMask = Output(UInt(params.outstandingEntryCount.W))
    val normalRequest = Flipped(Decoupled(new ShareMemCoreReq_np))
    val normalResponse = Decoupled(new DCacheCoreRsp_np)
    val memoryRequest = Decoupled(new ShareMemCoreReq_np)
    val memoryResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
  })

  private val boundary = Module(new RtSharedLsuOutstandingBoundary(params))
  private val adapter = Module(new RtCurrentVentusSharedMemoryAdapter(params, rtInstrId))

  boundary.io.logicalRequest <> io.logicalRequest
  io.logicalResponse <> boundary.io.logicalResponse
  io.protocolFault <> boundary.io.protocolFault
  io.outstandingMask := boundary.io.outstandingMask
  adapter.io.rtRequest <> boundary.io.sharedRequest
  boundary.io.sharedResponse <> adapter.io.rtResponse
  adapter.io.normalRequest <> io.normalRequest
  io.normalResponse <> adapter.io.normalResponse
  io.memoryRequest <> adapter.io.memoryRequest
  adapter.io.memoryResponse <> io.memoryResponse
}

/** Maps one 128-byte RT global packet to the current Ventus L1D core port. */
class RtCurrentVentusDCacheAdapter(
  params: RtSharedLsuBoundaryParams,
  rtInstrId: Int = RtCurrentVentusMemoryAdapter.DefaultRtInstrId
) extends Module {
  require(num_thread == 32, "current RT/L1D adapter requires the 32-lane Ventus profile")
  require(xLen == 32, "current RT/L1D adapter requires 32-bit Ventus words")
  require(dcache_BlockWords == 32,
    "one current RT/L1D request must cover exactly one 128-byte cache line")
  require(rtInstrId >= 0 && rtInstrId < lsu_nMshrEntry)

  val io = IO(new Bundle {
    val normalRequest = Flipped(Decoupled(new DCacheCoreReq_np))
    val normalResponse = Decoupled(new DCacheCoreRsp_np)
    val rtRequest = Flipped(Decoupled(new RtSharedLsuRequest(params)))
    val rtResponse = Decoupled(new RtSharedLsuResponse(params))
    val memoryRequest = Decoupled(new DCacheCoreReq_np)
    val memoryResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
    val rtOwnsNativeId = Output(Bool())
    val normalOutstandingOnNativeId =
      Output(UInt(RtCurrentVentusMemoryAdapter.NormalOutstandingCountBits.W))
  })

  private val heldValid = RegInit(false.B)
  private val held = Reg(new RtSharedLsuRequest(params))
  private val rtOwnsNativeId = RegInit(false.B)
  private val normalOutstanding =
    RegInit(0.U(RtCurrentVentusMemoryAdapter.NormalOutstandingCountBits.W))
  private val nativeId = rtInstrId.U(log2Ceil(lsu_nMshrEntry).W)

  io.rtOwnsNativeId := rtOwnsNativeId
  io.normalOutstandingOnNativeId := normalOutstanding
  io.rtRequest.ready := !heldValid
  when(io.rtRequest.fire) {
    heldValid := true.B
    held := io.rtRequest.bits
    assert(io.rtRequest.bits.blockAddress(6, 0) === 0.U,
      "current Ventus RT/L1D request must be 128-byte aligned")
    assert(io.rtRequest.bits.fragmentValid.orR,
      "current Ventus RT/L1D request must enable at least one 32-byte fragment")
    for (fragment <- 0 until 4) {
      when(io.rtRequest.bits.isWrite && io.rtRequest.bits.fragmentValid(fragment)) {
        assert(io.rtRequest.bits.byteMask(fragment * 32 + 31, fragment * 32).orR,
          "each enabled RT/L1D write fragment must contain at least one enabled byte")
      }
    }
  }

  private val rtNativeRequest = Wire(new DCacheCoreReq_np)
  rtNativeRequest := 0.U.asTypeOf(rtNativeRequest)
  rtNativeRequest.instrId := nativeId
  rtNativeRequest.tag := held.blockAddress(
    xLen - 1,
    dcache_SetIdxBits + dcache_BlockOffsetBits + dcache_WordOffsetBits)
  rtNativeRequest.setIdx := held.blockAddress(
    dcache_SetIdxBits + dcache_BlockOffsetBits + dcache_WordOffsetBits - 1,
    dcache_BlockOffsetBits + dcache_WordOffsetBits)
  if (MMU_ENABLED) {
    rtNativeRequest.asid.get := 0.U
  }
  rtNativeRequest.opcode := Mux(held.isWrite, 1.U, 0.U)
  rtNativeRequest.param := 0.U
  rtNativeRequest.spike_info.foreach { info =>
    info.pc := 0.U
    info.vaddr := held.blockAddress
  }
  for (word <- 0 until 32) {
    val fragment = word / 8
    val wordByteMask = held.byteMask(word * 4 + 3, word * 4)
    val naturalWordData = held.data(word * xLen + xLen - 1, word * xLen)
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
    val wordActive = held.fragmentValid(fragment) &&
      (!held.isWrite || wordByteMask.orR)
    rtNativeRequest.perLaneAddr(word).activeMask := wordActive
    rtNativeRequest.perLaneAddr(word).blockOffset := word.U
    rtNativeRequest.perLaneAddr(word).wordOffset1H :=
      Mux(held.isWrite, wordByteMask, ((BigInt(1) << BytesOfWord) - 1).U)
    rtNativeRequest.data(word) := Mux(held.isWrite, dcacheWordData, naturalWordData)
  }

  private val requestArbiter = Module(new RRArbiter(new DCacheCoreReq_np, 2))
  private val normalUsesRtId = io.normalRequest.bits.instrId === nativeId
  private val normalMayIssue = !rtOwnsNativeId || !normalUsesRtId
  requestArbiter.io.in(0).valid := io.normalRequest.valid && normalMayIssue
  requestArbiter.io.in(0).bits := io.normalRequest.bits
  io.normalRequest.ready := requestArbiter.io.in(0).ready && normalMayIssue

  private val rtMayIssue = heldValid && !rtOwnsNativeId && normalOutstanding === 0.U
  requestArbiter.io.in(1).valid := rtMayIssue
  requestArbiter.io.in(1).bits := rtNativeRequest
  io.memoryRequest <> requestArbiter.io.out

  private val normalNativeRequestFire = requestArbiter.io.in(0).fire && normalUsesRtId
  private val rtNativeRequestFire = requestArbiter.io.in(1).fire
  when(rtNativeRequestFire) {
    rtOwnsNativeId := true.B
    assert(normalOutstanding === 0.U)
  }

  private val responseIsRt = rtOwnsNativeId &&
    io.memoryResponse.bits.instrId === nativeId
  io.normalResponse.valid := io.memoryResponse.valid && !responseIsRt
  io.normalResponse.bits := io.memoryResponse.bits
  io.rtResponse.valid := io.memoryResponse.valid && responseIsRt
  io.rtResponse.bits.localTransactionId := held.localTransactionId
  io.rtResponse.bits.data := VecInit(io.memoryResponse.bits.data.zip(
    io.memoryResponse.bits.activeMask).map { case (data, active) =>
      Mux(active, data, 0.U)
    }).asUInt
  io.rtResponse.bits.accessFault := false.B
  io.rtResponse.bits.isWriteAck := held.isWrite
  io.rtResponse.bits.fragmentValid := held.fragmentValid
  io.memoryResponse.ready := Mux(responseIsRt,
    io.rtResponse.ready, io.normalResponse.ready)

  private val rtNativeResponseFire = io.memoryResponse.fire && responseIsRt
  private val normalNativeResponseFire = io.memoryResponse.fire && !responseIsRt &&
    io.memoryResponse.bits.instrId === nativeId
  when(rtNativeResponseFire) {
    rtOwnsNativeId := false.B
    heldValid := false.B
  }

  switch(Cat(normalNativeRequestFire, normalNativeResponseFire)) {
    is("b10".U) {
      assert(!normalOutstanding.andR,
        "normal L1D outstanding count overflow on the RT native instrId")
      normalOutstanding := normalOutstanding + 1.U
    }
    is("b01".U) {
      assert(normalOutstanding =/= 0.U,
        "normal L1D response returned without an outstanding native instrId")
      normalOutstanding := normalOutstanding - 1.U
    }
  }

  when(io.memoryResponse.valid && rtOwnsNativeId &&
    io.memoryResponse.bits.instrId === nativeId) {
    assert(heldValid, "RT/L1D native response lost its held logical request")
  }
}

/** Maps one 128-byte RT private packet to the current Ventus SharedMemory port. */
class RtCurrentVentusSharedMemoryAdapter(
  params: RtSharedLsuBoundaryParams,
  rtInstrId: Int = RtCurrentVentusMemoryAdapter.DefaultRtInstrId
) extends Module {
  require(num_thread == 32,
    "current RT/SharedMemory adapter requires the 32-lane Ventus profile")
  require(xLen == 32, "current RT/SharedMemory adapter requires 32-bit Ventus words")
  require(sharedmem_BlockWords == 32,
    "one current RT/SharedMemory request must cover exactly one 128-byte line")
  require(rtInstrId >= 0 && rtInstrId < lsu_nMshrEntry)

  val io = IO(new Bundle {
    val normalRequest = Flipped(Decoupled(new ShareMemCoreReq_np))
    val normalResponse = Decoupled(new DCacheCoreRsp_np)
    val rtRequest = Flipped(Decoupled(new RtSharedLsuRequest(params)))
    val rtResponse = Decoupled(new RtSharedLsuResponse(params))
    val memoryRequest = Decoupled(new ShareMemCoreReq_np)
    val memoryResponse = Flipped(Decoupled(new DCacheCoreRsp_np))
    val rtOwnsNativeId = Output(Bool())
    val normalOutstandingOnNativeId =
      Output(UInt(RtCurrentVentusMemoryAdapter.NormalOutstandingCountBits.W))
  })

  private val heldValid = RegInit(false.B)
  private val held = Reg(new RtSharedLsuRequest(params))
  private val rtOwnsNativeId = RegInit(false.B)
  private val normalOutstanding =
    RegInit(0.U(RtCurrentVentusMemoryAdapter.NormalOutstandingCountBits.W))
  private val nativeId = rtInstrId.U(log2Ceil(lsu_nMshrEntry).W)

  io.rtOwnsNativeId := rtOwnsNativeId
  io.normalOutstandingOnNativeId := normalOutstanding
  io.rtRequest.ready := !heldValid
  when(io.rtRequest.fire) {
    heldValid := true.B
    held := io.rtRequest.bits
    assert(io.rtRequest.bits.blockAddress(6, 0) === 0.U,
      "current Ventus RT/SharedMemory request must be 128-byte aligned")
    assert(io.rtRequest.bits.fragmentValid.orR,
      "current Ventus RT/SharedMemory request must enable at least one fragment")
    for (fragment <- 0 until 4) {
      when(io.rtRequest.bits.isWrite && io.rtRequest.bits.fragmentValid(fragment)) {
        assert(io.rtRequest.bits.byteMask(fragment * 32 + 31, fragment * 32).orR,
          "each enabled RT/SharedMemory write fragment must contain an enabled byte")
      }
    }
  }

  private val rtNativeRequest = Wire(new ShareMemCoreReq_np)
  rtNativeRequest := 0.U.asTypeOf(rtNativeRequest)
  rtNativeRequest.instrId := nativeId
  rtNativeRequest.isWrite := held.isWrite
  rtNativeRequest.setIdx := held.blockAddress(
    log2Ceil(sharedmem_depth) + dcache_BlockOffsetBits + dcache_WordOffsetBits - 1,
    dcache_BlockOffsetBits + dcache_WordOffsetBits)
  for (word <- 0 until 32) {
    val fragment = word / 8
    val wordByteMask = held.byteMask(word * 4 + 3, word * 4)
    val wordActive = held.fragmentValid(fragment) &&
      (!held.isWrite || wordByteMask.orR)
    rtNativeRequest.perLaneAddr(word).activeMask := wordActive
    rtNativeRequest.perLaneAddr(word).blockOffset := word.U
    rtNativeRequest.perLaneAddr(word).wordOffset1H :=
      Mux(held.isWrite, wordByteMask, ((BigInt(1) << BytesOfWord) - 1).U)
    rtNativeRequest.data(word) := held.data(word * xLen + xLen - 1, word * xLen)
  }

  private val requestArbiter = Module(new RRArbiter(new ShareMemCoreReq_np, 2))
  private val normalUsesRtId = io.normalRequest.bits.instrId === nativeId
  private val normalMayIssue = !rtOwnsNativeId || !normalUsesRtId
  requestArbiter.io.in(0).valid := io.normalRequest.valid && normalMayIssue
  requestArbiter.io.in(0).bits := io.normalRequest.bits
  io.normalRequest.ready := requestArbiter.io.in(0).ready && normalMayIssue

  private val rtMayIssue = heldValid && !rtOwnsNativeId && normalOutstanding === 0.U
  requestArbiter.io.in(1).valid := rtMayIssue
  requestArbiter.io.in(1).bits := rtNativeRequest
  io.memoryRequest <> requestArbiter.io.out

  private val normalNativeRequestFire = requestArbiter.io.in(0).fire && normalUsesRtId
  private val rtNativeRequestFire = requestArbiter.io.in(1).fire
  when(rtNativeRequestFire) {
    rtOwnsNativeId := true.B
    assert(normalOutstanding === 0.U)
  }

  private val responseIsRt = rtOwnsNativeId &&
    io.memoryResponse.bits.instrId === nativeId
  io.normalResponse.valid := io.memoryResponse.valid && !responseIsRt
  io.normalResponse.bits := io.memoryResponse.bits
  io.rtResponse.valid := io.memoryResponse.valid && responseIsRt
  io.rtResponse.bits.localTransactionId := held.localTransactionId
  io.rtResponse.bits.data := VecInit(io.memoryResponse.bits.data.zip(
    io.memoryResponse.bits.activeMask).map { case (data, active) =>
      Mux(active, data, 0.U)
    }).asUInt
  io.rtResponse.bits.accessFault := false.B
  io.rtResponse.bits.isWriteAck := held.isWrite
  io.rtResponse.bits.fragmentValid := held.fragmentValid
  io.memoryResponse.ready := Mux(responseIsRt,
    io.rtResponse.ready, io.normalResponse.ready)

  private val rtNativeResponseFire = io.memoryResponse.fire && responseIsRt
  private val normalNativeResponseFire = io.memoryResponse.fire && !responseIsRt &&
    io.memoryResponse.bits.instrId === nativeId
  when(rtNativeResponseFire) {
    rtOwnsNativeId := false.B
    heldValid := false.B
  }

  switch(Cat(normalNativeRequestFire, normalNativeResponseFire)) {
    is("b10".U) {
      assert(!normalOutstanding.andR,
        "normal SharedMemory outstanding count overflow on the RT native instrId")
      normalOutstanding := normalOutstanding + 1.U
    }
    is("b01".U) {
      assert(normalOutstanding =/= 0.U,
        "normal SharedMemory response returned without an outstanding native instrId")
      normalOutstanding := normalOutstanding - 1.U
    }
  }

  when(io.memoryResponse.valid && rtOwnsNativeId &&
    io.memoryResponse.bits.instrId === nativeId) {
    assert(heldValid, "RT/SharedMemory native response lost its held logical request")
  }
}
