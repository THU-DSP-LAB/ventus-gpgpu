/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, log2Ceil}

case class RtV5BundleWidths(
  requestIndexBits: Int,
  warpIdBits: Int,
  boundaryEntryIndexBits: Int,
  forwardSlotIndexBits: Int
) {
  require(requestIndexBits > 0)
  require(warpIdBits > 0)
  require(boundaryEntryIndexBits > 0)
  require(forwardSlotIndexBits > 0)
}

object RtV5BundleWidths {
  private def indexBits(count: Int): Int = {
    require(count > 0)
    math.max(1, log2Ceil(count))
  }

  def fromCounts(
    requestEntryCount: Int,
    warpCount: Int,
    boundaryEntryCount: Int,
    forwardSlotCount: Int
  ): RtV5BundleWidths = RtV5BundleWidths(
    requestIndexBits = indexBits(requestEntryCount),
    warpIdBits = indexBits(warpCount),
    boundaryEntryIndexBits = indexBits(boundaryEntryCount),
    forwardSlotIndexBits = indexBits(forwardSlotCount)
  )
}

object RtRequestPhase {
  val width = 4

  val FreeValue = 0
  val InitializingValue = 1
  val ReadyValue = 2
  val OperandWaitValue = 3
  val QueuedValue = 4
  val ExecutingValue = 5
  val CommitWaitValue = 6
  val BoundaryWaitValue = 7
  val PausedForSoftwareValue = 8

  def Free: UInt = FreeValue.U(width.W)
  def Initializing: UInt = InitializingValue.U(width.W)
  def Ready: UInt = ReadyValue.U(width.W)
  def OperandWait: UInt = OperandWaitValue.U(width.W)
  def Queued: UInt = QueuedValue.U(width.W)
  def Executing: UInt = ExecutingValue.U(width.W)
  def CommitWait: UInt = CommitWaitValue.U(width.W)
  def BoundaryWait: UInt = BoundaryWaitValue.U(width.W)
  def PausedForSoftware: UInt = PausedForSoftwareValue.U(width.W)

  def isLegal(value: UInt): Bool = value <= PausedForSoftware
}

object RtTarget {
  val width = 2

  val NodeValue = 0
  val PrimitiveValue = 1
  val InstanceValue = 2
  val FrontierControlValue = 3

  def Node: UInt = NodeValue.U(width.W)
  def Primitive: UInt = PrimitiveValue.U(width.W)
  def Instance: UInt = InstanceValue.U(width.W)
  def FrontierControl: UInt = FrontierControlValue.U(width.W)
}

object RtProducerKind {
  val width = 2

  val NodeValue = 0
  val PrimitiveValue = 1
  val InstanceValue = 2
  val StackValue = 3

  def Node: UInt = NodeValue.U(width.W)
  def Primitive: UInt = PrimitiveValue.U(width.W)
  def Instance: UInt = InstanceValue.U(width.W)
  def Stack: UInt = StackValue.U(width.W)
}

object RtTransitionKind {
  val width = 2

  val NextTargetValue = 0
  val BoundaryValue = 1
  val TerminalValue = 2
  val FaultValue = 3

  def NextTarget: UInt = NextTargetValue.U(width.W)
  def Boundary: UInt = BoundaryValue.U(width.W)
  def Terminal: UInt = TerminalValue.U(width.W)
  def Fault: UInt = FaultValue.U(width.W)
}

object RtPrivateUpdateKind {
  val width = 3

  val NoneValue = 0
  val FrontierDeltaValue = 1
  val PrimitiveCommitStateValue = 2
  val InstanceEnterStateValue = 3
  val InstanceReturnStateValue = 4

  def None: UInt = NoneValue.U(width.W)
  def FrontierDelta: UInt = FrontierDeltaValue.U(width.W)
  def PrimitiveCommitState: UInt = PrimitiveCommitStateValue.U(width.W)
  def InstanceEnterState: UInt = InstanceEnterStateValue.U(width.W)
  def InstanceReturnState: UInt = InstanceReturnStateValue.U(width.W)

  def isLegal(value: UInt): Bool = value <= InstanceReturnState
}

object RtNodeResultKind {
  val NoChildValue = 0x0
  val SingleChildValue = 0x1
  val MultiChildValue = 0x2
}

object RtPrimitiveResultKind {
  val NoCandidateValue = 0x0
  val OpaqueCommitValue = 0x1
  val OpaqueCommitTerminateValue = 0x2
  val AnyHitBoundaryValue = 0x3
  val IntersectionBoundaryValue = 0x4
}

object RtInstanceResultKind {
  val NoBlasWorkValue = 0x0
  val EnterBlasValue = 0x1
  val ReturnTlasValue = 0x2
}

object RtStackResultKind {
  val FrontierNextValue = 0x0
  val InstanceEnterNextValue = 0x1
  val InstanceReturnNextValue = 0x2
  val TerminalMissValue = 0x3
  val TerminalHitValue = 0x4
}

object RtResultKind {
  val width = 4
  val FaultValue = 0xf

  private def equalsAny(value: UInt, encodings: Seq[Int]): Bool =
    encodings.map(code => value === code.U(width.W)).reduce(_ || _)

  def isLegal(producer: UInt, result: UInt): Bool = {
    val nodeLegal = equalsAny(result, Seq(
      RtNodeResultKind.NoChildValue,
      RtNodeResultKind.SingleChildValue,
      RtNodeResultKind.MultiChildValue,
      FaultValue
    ))
    val primitiveLegal = equalsAny(result, Seq(
      RtPrimitiveResultKind.NoCandidateValue,
      RtPrimitiveResultKind.OpaqueCommitValue,
      RtPrimitiveResultKind.OpaqueCommitTerminateValue,
      RtPrimitiveResultKind.AnyHitBoundaryValue,
      RtPrimitiveResultKind.IntersectionBoundaryValue,
      FaultValue
    ))
    val instanceLegal = equalsAny(result, Seq(
      RtInstanceResultKind.NoBlasWorkValue,
      RtInstanceResultKind.EnterBlasValue,
      RtInstanceResultKind.ReturnTlasValue,
      FaultValue
    ))
    val stackLegal = equalsAny(result, Seq(
      RtStackResultKind.FrontierNextValue,
      RtStackResultKind.InstanceEnterNextValue,
      RtStackResultKind.InstanceReturnNextValue,
      RtStackResultKind.TerminalMissValue,
      RtStackResultKind.TerminalHitValue,
      FaultValue
    ))

    (producer === RtProducerKind.Node && nodeLegal) ||
      (producer === RtProducerKind.Primitive && primitiveLegal) ||
      (producer === RtProducerKind.Instance && instanceLegal) ||
      (producer === RtProducerKind.Stack && stackLegal)
  }

  def isLegalOffer(producer: UInt, result: UInt, transition: UInt): Bool = {
    val isNext = transition === RtTransitionKind.NextTarget
    val isBoundary = transition === RtTransitionKind.Boundary
    val isTerminal = transition === RtTransitionKind.Terminal
    val isFault = transition === RtTransitionKind.Fault

    val nodeOffer = producer === RtProducerKind.Node && (
      (result === RtNodeResultKind.NoChildValue.U && (isNext || isTerminal)) ||
        (result === RtNodeResultKind.SingleChildValue.U && isNext) ||
        (result === FaultValue.U && isFault)
    )
    val primitiveOffer = producer === RtProducerKind.Primitive && (
      (result === RtPrimitiveResultKind.NoCandidateValue.U && (isNext || isTerminal)) ||
        (result === RtPrimitiveResultKind.OpaqueCommitValue.U && (isNext || isTerminal)) ||
        (result === RtPrimitiveResultKind.OpaqueCommitTerminateValue.U && isTerminal) ||
        (result === RtPrimitiveResultKind.AnyHitBoundaryValue.U && isBoundary) ||
        (result === RtPrimitiveResultKind.IntersectionBoundaryValue.U && isBoundary) ||
        (result === FaultValue.U && isFault)
    )
    val instanceOffer = producer === RtProducerKind.Instance && (
      (result === RtInstanceResultKind.NoBlasWorkValue.U && (isNext || isTerminal)) ||
        (result === FaultValue.U && isFault)
    )
    val stackOffer = producer === RtProducerKind.Stack && (
      (result === RtStackResultKind.FrontierNextValue.U && isNext) ||
        (result === RtStackResultKind.InstanceEnterNextValue.U && isNext) ||
        (result === RtStackResultKind.InstanceReturnNextValue.U && isNext) ||
        (result === RtStackResultKind.TerminalMissValue.U && isTerminal) ||
        (result === RtStackResultKind.TerminalHitValue.U && isTerminal) ||
        (result === FaultValue.U && isFault)
    )

    nodeOffer || primitiveOffer || instanceOffer || stackOffer
  }
}

class RtStackControlFields extends Bundle {
  val stackCount = UInt(3.W)
  val stackTopPtr = UInt(3.W)
  val crossAs = Bool()
  val tlasLost = Bool()
  val blasLost = Bool()
  val currentEntryValid = Bool()
  val currentEntrySlot = UInt(3.W)
  val reservedZero = UInt(3.W)
}

object RtStackControl {
  val width = 16

  def pack(fields: RtStackControlFields): UInt = Cat(
    fields.reservedZero,
    fields.currentEntrySlot,
    fields.currentEntryValid,
    fields.blasLost,
    fields.tlasLost,
    fields.crossAs,
    fields.stackTopPtr,
    fields.stackCount
  )

  def unpack(value: UInt): RtStackControlFields = {
    require(value.getWidth == width)
    val fields = Wire(new RtStackControlFields)
    fields.stackCount := value(2, 0)
    fields.stackTopPtr := value(5, 3)
    fields.crossAs := value(6)
    fields.tlasLost := value(7)
    fields.blasLost := value(8)
    fields.currentEntryValid := value(9)
    fields.currentEntrySlot := value(12, 10)
    fields.reservedZero := value(15, 13)
    fields
  }
}

class RtRequestControlEntry(widths: RtV5BundleWidths) extends Bundle {
  val hardwareWarpId = UInt(widths.warpIdBits.W)
  val laneId = UInt(5.W)
  val privateSlotAddress = UInt(32.W)
  val phase = UInt(RtRequestPhase.width.W)
  val target = UInt(RtTarget.width.W)
  val stackControl = UInt(RtStackControl.width.W)
  val frontierSlotClass = Vec(6, UInt(RtTarget.width.W))
}

class RtRequestCommitState(widths: RtV5BundleWidths) extends Bundle {
  val privateAckPendingMask = UInt(4.W)
  val publicAckPendingMask = UInt(6.W)
  val transitionKind = UInt(RtTransitionKind.width.W)
  val compactResult = UInt(32.W)
  val faultClass = UInt(8.W)
  val boundaryEntryValid = Bool()
  val boundaryEntryIndex = UInt(widths.boundaryEntryIndexBits.W)
  val forwardSlotValid = Bool()
  val forwardSlotIndex = UInt(widths.forwardSlotIndexBits.W)
}

class RtUnitResultHeader(widths: RtV5BundleWidths) extends Bundle {
  val requestControlIndex = UInt(widths.requestIndexBits.W)
  val producerKind = UInt(RtProducerKind.width.W)
  val resultKind = UInt(RtResultKind.width.W)
}

class RtTransitionOfferHeader(widths: RtV5BundleWidths) extends Bundle {
  val requestControlIndex = UInt(widths.requestIndexBits.W)
  val producerKind = UInt(RtProducerKind.width.W)
  val resultKind = UInt(RtResultKind.width.W)
  val transitionKind = UInt(RtTransitionKind.width.W)
  val stackControlNext = UInt(RtStackControl.width.W)
  val slotClassUpdateMask = UInt(6.W)
  val slotClassUpdateData = Vec(6, UInt(RtTarget.width.W))
  val readyTargetNext = UInt(RtTarget.width.W)
  val privateUpdateKind = UInt(RtPrivateUpdateKind.width.W)
  val boundaryFactsValid = Bool()
}

class RtProtocolFault(widths: RtV5BundleWidths) extends Bundle {
  val hardwareWarpId = UInt(widths.warpIdBits.W)
  val issuePc = UInt(32.W)
  val affectedLaneMask = UInt(32.W)
  val cause = UInt(8.W)
}

class RtResultKindValidator extends Module {
  val io = IO(new Bundle {
    val producerKind = Input(UInt(RtProducerKind.width.W))
    val resultKind = Input(UInt(RtResultKind.width.W))
    val transitionKind = Input(UInt(RtTransitionKind.width.W))
    val resultKindLegal = Output(Bool())
    val offerLegal = Output(Bool())
  })

  io.resultKindLegal := RtResultKind.isLegal(io.producerKind, io.resultKind)
  io.offerLegal := RtResultKind.isLegalOffer(io.producerKind, io.resultKind, io.transitionKind)
}

class RtStackControlPacker extends Module {
  val io = IO(new Bundle {
    val fields = Input(new RtStackControlFields)
    val packed = Output(UInt(RtStackControl.width.W))
  })

  io.packed := RtStackControl.pack(io.fields)
}
