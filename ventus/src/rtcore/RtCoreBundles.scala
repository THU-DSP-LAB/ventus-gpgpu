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
  commitEntryCount: Int = 16,
  boundaryEntryCount: Int = 16,
  forwardSlotCount: Int = 32,
  stackQueueDepth: Int = 4,
  publicationQueueDepth: Int = 4,
  nodeUnitCount: Int = 1,
  primitiveUnitCount: Int = 1,
  instanceUnitCount: Int = 1
) {
  require(requestEntryCount > 0)
  require(warpCount > 0)
  require(laneCount > 0 && laneCount <= 32)
  require(issueLanesPerBeat > 0 && laneCount % issueLanesPerBeat == 0)
  require(destinationVregBits > 0)
  require(bankCount > 1 && (bankCount & (bankCount - 1)) == 0)
  require(requestEntryCount % bankCount == 0)
  require(commitEntryCount > 0)
  require(boundaryEntryCount > 0)
  require(stackQueueDepth > 0)
  require(publicationQueueDepth > 0)
  require(nodeUnitCount > 0)
  require(primitiveUnitCount > 0)
  require(instanceUnitCount > 0)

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
  /** Lanes omitted by a legal strict-subset resume. Their request/private
    * ownership is closed, while the original public binding remains live
    * until the warp-level RT_RELEASE. */
  val shrinkClosedMask = UInt(params.laneCount.W)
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

/** A validated matching resume handed from the hard-op frontend to the
  * acquire engine.  The paused control snapshot is transient: lifecycle
  * authority remains in RtRequestControlStore until Result Commit accepts the
  * corresponding resume transition. */
class RtResumeRequest(params: RtCoreParams) extends Bundle {
  val requestControlIndex = UInt(params.widths.requestIndexBits.W)
  val pdsAddress = UInt(32.W)
  val control = new RtRequestControlEntry(params.widths)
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

/** Operation-local snapshot, not a second Control-store authority. */
class RtOperationContext extends Bundle {
  val stackControl = UInt(RtStackControl.width.W)
  val frontierSlotClass = Vec(6, UInt(RtTarget.width.W))
  /** Request-matching public handoff address captured from the resident
    * binding at reservation. It is an address locator, not trace authority. */
  val pdsAddress = UInt(32.W)
}

class RtOperationOperand(params: RtCoreParams) extends Bundle {
  val requestControlIndex = UInt(params.widths.requestIndexBits.W)
  val stackControl = UInt(RtStackControl.width.W)
  /** Stable copy of the ordinary frontier entry popped at reservation. */
  val selectedFrontierEntry = UInt(64.W)
  val accessFault = Bool()
  val faultClass = UInt(8.W)
}

/** Target-sized raw operands preserve byte decoding and numerical behavior.
  * No SM identity, allocation address, phase or scheduler target crosses here. */
class RtComputeOperand(params: RtCoreParams, privateBits: Int,
                       globalBits: Int, diagnosticBits: Int)
  extends RtOperationOperand(params) {
  val frontierSlotClass = Vec(6, UInt(RtTarget.width.W))
  val privateData = UInt(privateBits.W)
  val globalData = UInt(globalBits.W)
  // Retained as an explicit test/diagnostic carrier.  Production producers
  // derive result kind and payload from privateData/globalData.
  val diagnosticOverride = Bool()
  val resultKindCandidate = UInt(RtResultKind.width.W)
  val rawPayload = UInt(diagnosticBits.W)
}

class RtNodeOperand(params: RtCoreParams)
  extends RtComputeOperand(params, 768, 1024, 288)
class RtPrimitiveOperand(params: RtCoreParams)
  extends RtComputeOperand(params, 1024, 512, 432)
class RtInstanceOperand(params: RtCoreParams)
  extends RtComputeOperand(params, 1024, 1024, 584) {
  // Enter consumes the BLAS header prefix. Return consumes the immutable
  // trace-input prefix from the request-matching public PDS handoff.
  val auxiliaryData = UInt(1024.W)
}
class RtFrontierOperand(params: RtCoreParams) extends RtOperationOperand(params) {
  val committedHit = Bool()
}

/** Small operation context retained beside a producer-specific typed result.
  *
  * These fields are the route facts captured when the operation-slot owner is
  * transferred to a compute unit.  They are not a second request authority:
  * persistent state remains in private memory and lifecycle state remains in
  * RtRequestControlStore.
  */
class RtResultRouteContext extends Bundle {
  val postPopStackControl = UInt(RtStackControl.width.W)
  val frontierSlotClass = Vec(6, UInt(RtTarget.width.W))
}
class RtNodeRouteContext extends RtResultRouteContext {
  val selectedFrontierEntry = UInt(64.W)
  val committedHit = Bool()
}
class RtPrimitiveRouteContext extends RtResultRouteContext {
  val hotControlSnapshot = UInt(32.W)
}
class RtInstanceRouteContext extends RtResultRouteContext {
  val triggeringInstanceRef = UInt(32.W)
  val cullMask = UInt(8.W)
  val committedHit = Bool()
}

/** Node has a 288-bit producer payload.  The frontier snapshot is retained
  * only on this producer because NODE_MULTI_CHILD is the sole route that must
  * merge new children with all pre-existing deferred work. */
class RtNodeUnitResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val context = new RtNodeRouteContext
  val frontierSnapshot = UInt(384.W)
  val recoveryFacts = new RtNodeRecoveryFacts
  val payload = new RtNodeResultPayload
  val faultFacts = UInt(104.W)
}

/** Primitive results use their frozen 432-bit payload and never carry a Node
  * or Instance payload overlay. */
class RtPrimitiveUnitResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val context = new RtPrimitiveRouteContext
  val payload = new RtPrimitiveResultPayload
  val faultFacts = UInt(104.W)
}

/** Enter (584 bit) and return (424 bit) are producer-qualified overlays on the
  * Instance producer's 584-bit physical result port. */
class RtInstanceUnitResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val context = new RtInstanceRouteContext
  val payload = UInt(584.W)
  val faultFacts = UInt(104.W)
}

/** Operation-slot access faults enter Result Commit without pretending that a
  * compute producer executed. */
class RtOperandFaultResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val context = new RtResultRouteContext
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

object RtBoundaryProjectionKind {
  val width = 3
  val NoneValue = 0
  val TriangleCandidateValue = 1
  val ProceduralCandidateValue = 2
  val CommittedTriangleValue = 3
  val FaultValue = 4

  def None: UInt = NoneValue.U(width.W)
  def TriangleCandidate: UInt = TriangleCandidateValue.U(width.W)
  def ProceduralCandidate: UInt = ProceduralCandidateValue.U(width.W)
  def CommittedTriangle: UInt = CommittedTriangleValue.U(width.W)
  def Fault: UInt = FaultValue.U(width.W)
}

/** Typed facts crossing Result Commit ingress.  This is not a preformatted
  * public image: address offsets, sector masks and bytes are generated only by
  * RtBoundaryFormatter after atomic BoundaryDataEntry reservation. */
class RtBoundaryProjection extends Bundle {
  val kind = UInt(RtBoundaryProjectionKind.width.W)
  val primitive = new RtPrimitiveResultPayload
  /** Producer-qualified traversal cause.  RtBoundaryFormatter maps this
    * internal cause namespace to the software-visible S3 diagnostic class. */
  val faultProducerKind = UInt(RtProducerKind.width.W)
  val faultResultKind = UInt(RtResultKind.width.W)
  val faultClass = UInt(8.W)
  val faultOffendingReference = UInt(64.W)
  val faultDetail = UInt(32.W)
}

class RtTransitionOffer(params: RtCoreParams) extends Bundle {
  val header = new RtTransitionOfferHeader(params.widths)
  val privateDelta = new RtPrivateDelta
  val boundaryProjection = new RtBoundaryProjection
  val compactResult = UInt(32.W)
  val faultClass = UInt(8.W)
}

class RtCommitDataEntry(params: RtCoreParams) extends Bundle {
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
  val privateSlotAddress = UInt(32.W)
  val privateDelta = new RtPrivateDelta
}

class RtBoundaryDataEntry(params: RtCoreParams) extends Bundle {
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
  val boundaryFacts = new RtBoundaryFacts
}

class RtPrivatePublicationAck(params: RtCoreParams) extends Bundle {
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
  val fragmentMask = UInt(4.W)
}

class RtBoundaryPublicationAck(params: RtCoreParams) extends Bundle {
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
  val sectorMask = UInt(6.W)
}

object RtMemDestinationKind {
  val width = 2
  val Operand = 0.U(width.W)
  val PrivateCommit = 1.U(width.W)
  val Boundary = 2.U(width.W)
  val Resume = 3.U(width.W)
}

/** Placement is consumed only at the physical backend boundary. */
object RtMemAccessKind {
  val Shared = 0.U(1.W)
  val Global = 1.U(1.W)
}

/** Consumer role, independent of Shared/Global placement. */
object RtMemOperandRole {
  val width = 3
  val RayState = 0.U(width.W)
  val Scene = 1.U(width.W)
  val Auxiliary = 2.U(width.W)
  val ResumeS3 = 3.U(width.W)
  val ResumeS6 = 4.U(width.W)
}

class RtMemReq128(params: RtCoreParams, destinationIndexBits: Int) extends Bundle {
  val accessKind = UInt(1.W)
  val operandRole = UInt(RtMemOperandRole.width.W)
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
  val operandRole = UInt(RtMemOperandRole.width.W)
  val data = UInt(1024.W)
  val accessFault = Bool()
  val isWriteAck = Bool()
  val fragmentValid = UInt(4.W)
  val destinationKind = UInt(RtMemDestinationKind.width.W)
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
  val destinationIndex = UInt(destinationIndexBits.W)
}
