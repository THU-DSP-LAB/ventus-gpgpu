/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, PriorityEncoder, log2Ceil}

case class RtMemoryUnitParams(
  core: RtCoreParams,
  outstandingEntryCount: Int = 32,
  destinationIndexBits: Int = 5
) {
  require(outstandingEntryCount > 1)
  require(destinationIndexBits > 0)
  val transactionIdBits: Int = math.max(1, log2Ceil(outstandingEntryCount))
}

/** Unified request presented to the existing memory backend boundary.
  *
  * Queueing, merging and the physical transaction remain memory-backend-owned.
  * This boundary contributes only a local transaction ID and holds the RT
  * owner/destination facts needed to restore the logical response.
  */
class RtMemoryBackendRequest(params: RtMemoryUnitParams) extends Bundle {
  val accessKind = UInt(1.W)
  val localTransactionId = UInt(params.transactionIdBits.W)
  val blockAddress = UInt(32.W)
  val isWrite = Bool()
  val data = UInt(1024.W)
  val byteMask = UInt(128.W)
  val fragmentValid = UInt(4.W)
}

class RtMemoryBackendResponse(params: RtMemoryUnitParams) extends Bundle {
  val localTransactionId = UInt(params.transactionIdBits.W)
  val data = UInt(1024.W)
  val accessFault = Bool()
}

class RtMemoryProtocolFault(params: RtMemoryUnitParams) extends Bundle {
  val localTransactionId = UInt(params.transactionIdBits.W)
  val cause = UInt(8.W)
}

class RtMemoryOutstandingEntry(params: RtMemoryUnitParams) extends Bundle {
  val valid = Bool()
  val dispatched = Bool()
  val operandRole = UInt(RtMemOperandRole.width.W)
  val ownerRequestIndex = UInt(params.core.widths.requestIndexBits.W)
  val destinationKind = UInt(RtMemDestinationKind.width.W)
  val destinationIndex = UInt(params.destinationIndexBits.W)
  val fragmentValid = UInt(4.W)
  val isWrite = Bool()
}

/** One registered full-packet holding plus a metadata-only outstanding table. */
class RtMemoryUnit(params: RtMemoryUnitParams) extends Module {
  val io = IO(new Bundle {
    val logicalRequest = Flipped(Decoupled(
      new RtMemReq128(params.core, params.destinationIndexBits)))
    val backendRequest = Decoupled(new RtMemoryBackendRequest(params))
    val backendResponse = Flipped(Decoupled(new RtMemoryBackendResponse(params)))
    val logicalResponse = Decoupled(
      new RtMemRsp128(params.core, params.destinationIndexBits))
    val protocolFault = Decoupled(new RtMemoryProtocolFault(params))
    val outstandingMask = Output(UInt(params.outstandingEntryCount.W))
  })

  private val entries = RegInit(VecInit(Seq.fill(params.outstandingEntryCount)(
    0.U.asTypeOf(new RtMemoryOutstandingEntry(params))
  )))
  private val requestValid = RegInit(false.B)
  private val requestBits = Reg(new RtMemoryBackendRequest(params))
  private val responseValid = RegInit(false.B)
  private val responseBits = Reg(new RtMemRsp128(params.core, params.destinationIndexBits))
  private val faultValid = RegInit(false.B)
  private val faultBits = Reg(new RtMemoryProtocolFault(params))

  private val outstandingMask = VecInit(entries.map(_.valid)).asUInt
  private val freeMask = ~outstandingMask
  private val allocationId = PriorityEncoder(freeMask)

  io.outstandingMask := outstandingMask
  io.logicalRequest.ready := (!requestValid || io.backendRequest.ready) && freeMask.orR && !faultValid
  io.backendRequest.valid := requestValid
  io.backendRequest.bits := requestBits
  io.logicalResponse.valid := responseValid
  io.logicalResponse.bits := responseBits
  io.protocolFault.valid := faultValid
  io.protocolFault.bits := faultBits

  when(io.backendRequest.fire) {
    requestValid := false.B
    entries(requestBits.localTransactionId).dispatched := true.B
  }
  when(io.logicalRequest.fire) {
    RtSemanticAuditScaffold.check(!entries(allocationId).valid,
      "RT memory transaction ID must be quiescent before reassignment")
    requestValid := true.B
    requestBits.accessKind := io.logicalRequest.bits.accessKind
    requestBits.localTransactionId := allocationId
    requestBits.blockAddress := io.logicalRequest.bits.blockAddress
    requestBits.isWrite := io.logicalRequest.bits.isWrite
    requestBits.data := io.logicalRequest.bits.data
    requestBits.byteMask := io.logicalRequest.bits.byteMask
    requestBits.fragmentValid := io.logicalRequest.bits.fragmentValid

    entries(allocationId).valid := true.B
    entries(allocationId).dispatched := false.B
    entries(allocationId).operandRole := io.logicalRequest.bits.operandRole
    entries(allocationId).ownerRequestIndex := io.logicalRequest.bits.ownerRequestIndex
    entries(allocationId).destinationKind := io.logicalRequest.bits.destinationKind
    entries(allocationId).destinationIndex := io.logicalRequest.bits.destinationIndex
    entries(allocationId).fragmentValid := io.logicalRequest.bits.fragmentValid
    entries(allocationId).isWrite := io.logicalRequest.bits.isWrite

    RtSemanticAuditScaffold.check(io.logicalRequest.bits.blockAddress(6, 0) === 0.U,
      "RT memory packet must use a 128-byte-aligned block address")
    RtSemanticAuditScaffold.check(io.logicalRequest.bits.fragmentValid.orR,
      "RT memory packet must contain at least one 32-byte fragment")
  }

  when(io.logicalResponse.fire) { responseValid := false.B }
  when(io.protocolFault.fire) { faultValid := false.B }

  private val responseIdInRange =
    io.backendResponse.bits.localTransactionId < params.outstandingEntryCount.U
  private val safeResponseId = Mux(responseIdInRange,
    io.backendResponse.bits.localTransactionId, 0.U)
  private val responseEntry = entries(safeResponseId)
  private val responseMatches = responseIdInRange && responseEntry.valid &&
    (responseEntry.dispatched || (io.backendRequest.fire &&
      requestBits.localTransactionId === safeResponseId))

  io.backendResponse.ready := (!responseValid || io.logicalResponse.ready) && !faultValid
  when(io.backendResponse.fire) {
    RtSemanticAuditScaffold.check(responseMatches,
      "RT audit observed a backend response without an accepted outstanding owner")
    when(responseMatches) {
      responseValid := true.B
      responseBits.data := io.backendResponse.bits.data
      responseBits.accessFault := io.backendResponse.bits.accessFault
      responseBits.isWriteAck := responseEntry.isWrite
      responseBits.operandRole := responseEntry.operandRole
      responseBits.fragmentValid := responseEntry.fragmentValid
      responseBits.destinationKind := responseEntry.destinationKind
      responseBits.ownerRequestIndex := responseEntry.ownerRequestIndex
      responseBits.destinationIndex := responseEntry.destinationIndex
      entries(safeResponseId).valid := false.B
    }.otherwise {
      faultValid := true.B
      faultBits.localTransactionId := io.backendResponse.bits.localTransactionId
      faultBits.cause := "h07".U
    }
  }
}
