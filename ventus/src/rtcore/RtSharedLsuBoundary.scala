/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, PriorityEncoder, log2Ceil}

case class RtSharedLsuBoundaryParams(
  core: RtCoreParams,
  outstandingEntryCount: Int = 32,
  destinationIndexBits: Int = 5
) {
  require(outstandingEntryCount > 0)
  require(destinationIndexBits > 0)
  val transactionIdBits: Int = math.max(1, log2Ceil(outstandingEntryCount))
}

/** Information presented to the future SM-shared LSU.
  *
  * Queueing, merging and the physical memory transaction remain LSU-owned.
  * This boundary contributes only a local transaction ID and holds the RT
  * owner/destination facts needed to restore the logical response.
  */
class RtSharedLsuRequest(params: RtSharedLsuBoundaryParams) extends Bundle {
  val localTransactionId = UInt(params.transactionIdBits.W)
  val blockAddress = UInt(32.W)
  val isWrite = Bool()
  val data = UInt(1024.W)
  val byteMask = UInt(128.W)
  val fragmentValid = UInt(4.W)
}

class RtSharedLsuResponse(params: RtSharedLsuBoundaryParams) extends Bundle {
  val localTransactionId = UInt(params.transactionIdBits.W)
  val data = UInt(1024.W)
  val accessFault = Bool()
  val isWriteAck = Bool()
  val fragmentValid = UInt(4.W)
}

class RtMemoryProtocolFault(params: RtSharedLsuBoundaryParams) extends Bundle {
  val localTransactionId = UInt(params.transactionIdBits.W)
  val cause = UInt(8.W)
}

class RtSharedLsuOutstandingEntry(params: RtSharedLsuBoundaryParams) extends Bundle {
  val valid = Bool()
  val ownerRequestIndex = UInt(params.core.widths.requestIndexBits.W)
  val destinationKind = UInt(RtMemDestinationKind.width.W)
  val destinationIndex = UInt(params.destinationIndexBits.W)
  val blockAddress = UInt(32.W)
  val fragmentValid = UInt(4.W)
  val isWrite = Bool()
}

class RtSharedLsuOutstandingBoundary(params: RtSharedLsuBoundaryParams) extends Module {
  val io = IO(new Bundle {
    val logicalRequest = Flipped(Decoupled(
      new RtMemReq128(params.core, params.destinationIndexBits)))
    val sharedRequest = Decoupled(new RtSharedLsuRequest(params))
    val sharedResponse = Flipped(Decoupled(new RtSharedLsuResponse(params)))
    val logicalResponse = Decoupled(
      new RtMemRsp128(params.core, params.destinationIndexBits))
    val protocolFault = Decoupled(new RtMemoryProtocolFault(params))
    val outstandingMask = Output(UInt(params.outstandingEntryCount.W))
  })

  private val entries = RegInit(VecInit(Seq.fill(params.outstandingEntryCount)(
    0.U.asTypeOf(new RtSharedLsuOutstandingEntry(params))
  )))
  private val requestValid = RegInit(false.B)
  private val requestBits = Reg(new RtSharedLsuRequest(params))
  private val responseValid = RegInit(false.B)
  private val responseBits = Reg(new RtMemRsp128(params.core, params.destinationIndexBits))
  private val faultValid = RegInit(false.B)
  private val faultBits = Reg(new RtMemoryProtocolFault(params))

  private val outstandingMask = VecInit(entries.map(_.valid)).asUInt
  private val freeMask = ~outstandingMask
  private val allocationId = PriorityEncoder(freeMask)

  io.outstandingMask := outstandingMask
  io.logicalRequest.ready := !requestValid && freeMask.orR
  io.sharedRequest.valid := requestValid
  io.sharedRequest.bits := requestBits
  io.logicalResponse.valid := responseValid
  io.logicalResponse.bits := responseBits
  io.protocolFault.valid := faultValid
  io.protocolFault.bits := faultBits

  when(io.logicalRequest.fire) {
    requestValid := true.B
    requestBits.localTransactionId := allocationId
    requestBits.blockAddress := io.logicalRequest.bits.blockAddress
    requestBits.isWrite := io.logicalRequest.bits.isWrite
    requestBits.data := io.logicalRequest.bits.data
    requestBits.byteMask := io.logicalRequest.bits.byteMask
    requestBits.fragmentValid := io.logicalRequest.bits.fragmentValid

    entries(allocationId).valid := true.B
    entries(allocationId).ownerRequestIndex := io.logicalRequest.bits.ownerRequestIndex
    entries(allocationId).destinationKind := io.logicalRequest.bits.destinationKind
    entries(allocationId).destinationIndex := io.logicalRequest.bits.destinationIndex
    entries(allocationId).blockAddress := io.logicalRequest.bits.blockAddress
    entries(allocationId).fragmentValid := io.logicalRequest.bits.fragmentValid
    entries(allocationId).isWrite := io.logicalRequest.bits.isWrite

    assert(io.logicalRequest.bits.blockAddress(6, 0) === 0.U,
      "RT shared-LSU packet must use a 128-byte-aligned block address")
    assert(io.logicalRequest.bits.fragmentValid.orR,
      "RT shared-LSU packet must contain at least one 32-byte fragment")
  }
  when(io.sharedRequest.fire) {
    requestValid := false.B
  }

  when(io.logicalResponse.fire) { responseValid := false.B }
  when(io.protocolFault.fire) { faultValid := false.B }

  private val responseIdInRange =
    io.sharedResponse.bits.localTransactionId < params.outstandingEntryCount.U
  private val safeResponseId = Mux(responseIdInRange,
    io.sharedResponse.bits.localTransactionId, 0.U)
  private val responseEntry = entries(safeResponseId)
  private val responseMatches = responseIdInRange && responseEntry.valid &&
    responseEntry.fragmentValid === io.sharedResponse.bits.fragmentValid &&
    responseEntry.isWrite === io.sharedResponse.bits.isWriteAck

  io.sharedResponse.ready := !responseValid && !faultValid
  when(io.sharedResponse.fire) {
    when(responseMatches) {
      responseValid := true.B
      responseBits.data := io.sharedResponse.bits.data
      responseBits.accessFault := io.sharedResponse.bits.accessFault
      responseBits.isWriteAck := io.sharedResponse.bits.isWriteAck
      responseBits.fragmentValid := responseEntry.fragmentValid
      responseBits.destinationKind := responseEntry.destinationKind
      responseBits.ownerRequestIndex := responseEntry.ownerRequestIndex
      responseBits.destinationIndex := responseEntry.destinationIndex
      entries(safeResponseId).valid := false.B
    }.otherwise {
      faultValid := true.B
      faultBits.localTransactionId := io.sharedResponse.bits.localTransactionId
      faultBits.cause := "h07".U
    }
  }
}
