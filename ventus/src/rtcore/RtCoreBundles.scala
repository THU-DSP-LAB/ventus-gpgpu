/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.log2Ceil

case class RtCoreParams(
  requestEntryCount: Int = 256,
  warpCount: Int = 8,
  laneCount: Int = 32,
  issueLanesPerBeat: Int = 8,
  destinationVregBits: Int = 8,
  bankCount: Int = 4,
  boundaryEntryCount: Int = 16,
  forwardSlotCount: Int = 32
) {
  require(requestEntryCount > 0)
  require(warpCount > 0)
  require(laneCount > 0 && laneCount <= 32)
  require(issueLanesPerBeat > 0 && laneCount % issueLanesPerBeat == 0)
  require(destinationVregBits > 0)
  require(bankCount > 1 && (bankCount & (bankCount - 1)) == 0)
  require(requestEntryCount % bankCount == 0)

  val widths: RtV5BundleWidths = RtV5BundleWidths.fromCounts(
    requestEntryCount,
    warpCount,
    boundaryEntryCount,
    forwardSlotCount
  )
  val laneIndexBits: Int = math.max(1, log2Ceil(laneCount))
  val issueBeatCount: Int = laneCount / issueLanesPerBeat
  val issueBeatIndexBits: Int = math.max(1, log2Ceil(issueBeatCount))
}

object RtHardOp {
  val width = 1
  val TraverseValue = 0
  val ReleaseValue = 1

  def Traverse: UInt = TraverseValue.U(width.W)
  def Release: UInt = ReleaseValue.U(width.W)
}

object RtResidentState {
  val width = 2
  val UnboundValue = 0
  val ActiveValue = 1
  val TerminalResidentValue = 2

  def Unbound: UInt = UnboundValue.U(width.W)
  def Active: UInt = ActiveValue.U(width.W)
  def TerminalResident: UInt = TerminalResidentValue.U(width.W)
}

object RtIssueAddressKind {
  val width = 1
  val PdsValue = 0
  val PrivateValue = 1

  def Pds: UInt = PdsValue.U(width.W)
  def Private: UInt = PrivateValue.U(width.W)
}

class RtShaderCoreHardOp(params: RtCoreParams) extends Bundle {
  val operation = UInt(RtHardOp.width.W)
  val hardwareWarpId = UInt(params.widths.warpIdBits.W)
  val destinationVreg = UInt(params.destinationVregBits.W)
  val issuePc = UInt(32.W)
  val activeLaneMask = UInt(params.laneCount.W)
  val pdsAddress = Vec(params.laneCount, UInt(32.W))
  val privateStateAddress = Vec(params.laneCount, UInt(32.W))
}

class RtHardOpIssueHeader(params: RtCoreParams) extends Bundle {
  val operation = UInt(RtHardOp.width.W)
  val hardwareWarpId = UInt(params.widths.warpIdBits.W)
  val destinationVreg = UInt(params.destinationVregBits.W)
  val issuePc = UInt(32.W)
  val activeLaneMask = UInt(params.laneCount.W)
}

class RtHardOpIssueLaneBeat(params: RtCoreParams) extends Bundle {
  val addressKind = UInt(RtIssueAddressKind.width.W)
  val beatIndex = UInt(params.issueBeatIndexBits.W)
  val laneValid = UInt(params.issueLanesPerBeat.W)
  val address = Vec(params.issueLanesPerBeat, UInt(32.W))
}

class RtResidentWarpRecord(params: RtCoreParams) extends Bundle {
  val state = UInt(RtResidentState.width.W)
  val originalBoundMask = UInt(params.laneCount.W)
  val currentTraverseValid = Bool()
  val currentIssueMask = UInt(params.laneCount.W)
  val liveRequestMask = UInt(params.laneCount.W)
  val completedMask = UInt(params.laneCount.W)
  val terminalMask = UInt(params.laneCount.W)
  val destinationVreg = UInt(params.destinationVregBits.W)
  val issuePc = UInt(32.W)
  val softwarePdsAddress = Vec(params.laneCount, UInt(32.W))
  val laneRequestIndex = Vec(params.laneCount, UInt(params.widths.requestIndexBits.W))
  val laneResult = Vec(params.laneCount, UInt(32.W))
}

class RtLaneCompletion(params: RtCoreParams) extends Bundle {
  val requestControlIndex = UInt(params.widths.requestIndexBits.W)
  val hardwareWarpId = UInt(params.widths.warpIdBits.W)
  val laneId = UInt(params.laneIndexBits.W)
  val compactResult = UInt(32.W)
  val terminal = Bool()
  val faultClass = UInt(8.W)
}

class RtTraverseWriteback(params: RtCoreParams) extends Bundle {
  val hardwareWarpId = UInt(params.widths.warpIdBits.W)
  val destinationVreg = UInt(params.destinationVregBits.W)
  val writeMask = UInt(params.laneCount.W)
  val result = Vec(params.laneCount, UInt(32.W))
  val issuePc = UInt(32.W)
}

class RtReleaseCompletion(params: RtCoreParams) extends Bundle {
  val hardwareWarpId = UInt(params.widths.warpIdBits.W)
  val issuePc = UInt(32.W)
}

class RtComputeOperand(params: RtCoreParams) extends Bundle {
  val requestControlIndex = UInt(params.widths.requestIndexBits.W)
  val control = new RtRequestControlEntry(params.widths)
  val resultKindCandidate = UInt(RtResultKind.width.W)
  val rawPayload = UInt(1024.W)
  val accessFault = Bool()
  val faultClass = UInt(8.W)
}

class RtTypedUnitResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val payload = UInt(584.W)
  val faultFacts = UInt(104.W)
}

class RtPrivateDelta extends Bundle {
  val fragmentValid = UInt(4.W)
  val byteMask = UInt(128.W)
  val data = UInt(1024.W)
}

class RtBoundaryFacts extends Bundle {
  val pdsAddress = UInt(32.W)
  val pdsSectorValid = UInt(6.W)
  val byteMask = UInt(96.W)
  val data = UInt(768.W)
}

class RtTransitionOffer(params: RtCoreParams) extends Bundle {
  val header = new RtTransitionOfferHeader(params.widths)
  val privateDelta = new RtPrivateDelta
  val boundaryFacts = new RtBoundaryFacts
  val compactResult = UInt(32.W)
  val faultClass = UInt(8.W)
}

class RtPublicationRequest(params: RtCoreParams) extends Bundle {
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
  val privateDelta = new RtPrivateDelta
  val boundaryFactsValid = Bool()
  val boundaryFacts = new RtBoundaryFacts
}

object RtMemDestinationKind {
  val width = 2
  val Operand = 0.U(width.W)
  val PrivateCommit = 1.U(width.W)
  val Boundary = 2.U(width.W)
}

class RtMemReq128(params: RtCoreParams, destinationIndexBits: Int) extends Bundle {
  val blockAddress = UInt(32.W)
  val isWrite = Bool()
  val data = UInt(1024.W)
  val byteMask = UInt(128.W)
  val fragmentValid = UInt(4.W)
  val destinationKind = UInt(RtMemDestinationKind.width.W)
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
  val destinationIndex = UInt(destinationIndexBits.W)
}

class RtMemRsp128(params: RtCoreParams, destinationIndexBits: Int) extends Bundle {
  val data = UInt(1024.W)
  val accessFault = Bool()
  val isWriteAck = Bool()
  val fragmentValid = UInt(4.W)
  val destinationKind = UInt(RtMemDestinationKind.width.W)
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
  val destinationIndex = UInt(destinationIndexBits.W)
}
