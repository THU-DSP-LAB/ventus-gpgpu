/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, log2Ceil}

case class RtTargetIssuePathParams(
  entryCount: Int,
  bankCount: Int,
  slotCount: Int,
  target: Int,
  popFrontierOnIssue: Boolean,
  privateRequiredMask: Int,
  globalRequiredMask: Int,
  widths: RtV5BundleWidths
) {
  require(entryCount > 0)
  require(slotCount > 0)
  require(bankCount > 1)
  require(entryCount % bankCount == 0)
  require(target >= 0 && target < 4)
  require(privateRequiredMask >= 0 && privateRequiredMask < 16)
  require(globalRequiredMask >= 0 && globalRequiredMask < 16)
  require((BigInt(1) << widths.requestIndexBits) >= entryCount)

  val slotIndexBits: Int = math.max(1, log2Ceil(slotCount))
  val entriesPerBank: Int = entryCount / bankCount
}

class RtRequestControlUpdate(widths: RtV5BundleWidths) extends Bundle {
  val requestControlIndex = UInt(widths.requestIndexBits.W)
  val control = new RtRequestControlEntry(widths)
}

class RtTargetIssuePath(params: RtTargetIssuePathParams) extends Module {
  private val slotParams = RtOperationSlotArrayParams(params.slotCount, params.widths)

  val io = IO(new Bundle {
    val bankReadyMask = Input(Vec(params.bankCount, UInt(params.entriesPerBank.W)))
    val requestReadIndex = Output(UInt(params.widths.requestIndexBits.W))
    val requestControl = Input(new RtRequestControlEntry(params.widths))
    val stateWrite = Decoupled(new RtRequestControlUpdate(params.widths))
    val reservedSlotIndex = Output(UInt(params.slotIndexBits.W))
    val progress = Flipped(Decoupled(new RtOperationSlotArrayProgress(slotParams)))
    val ownerMayAdvance = Input(Vec(params.slotCount, Bool()))
    val promote = Decoupled(new RtOperationSlotArrayPromotion(slotParams))
    val unitIssue = Decoupled(new RtOperationSlotArrayOwnerEvent(slotParams))
    val faultResult = Decoupled(new RtOperationSlotArrayPromotion(slotParams))
    val slotFreeMask = Output(UInt(params.slotCount.W))
    val slotStatus = Output(Vec(params.slotCount, new RtOperationSlotCommon(params.widths)))
  })

  private val requestSelector = Module(
    new RtBankedRoundRobinSelector(
      params.entryCount, params.bankCount, params.widths.requestIndexBits)
  )
  private val slots = Module(new RtOperationSlotArray(slotParams))

  requestSelector.io.bankReadyMask := io.bankReadyMask
  // S0 captures the owner explicitly: driving the read port from the
  // selector's held-or-live mux still times RR -> Control read -> S1 proposal.
  // The register isolates those cones without adding a preparation cycle.
  private val selectedOwner = RegInit(0.U(params.widths.requestIndexBits.W))
  io.requestReadIndex := selectedOwner

  // Select -> read/prepare -> atomic commit. The selector keeps its owner
  // until the final transfer: neither preparation edge pops or reserves.
  private val prepareStage = RegInit(0.U(2.W))
  private val proposal = Reg(new RtRequestControlUpdate(params.widths))
  private val proposalValid = prepareStage === 2.U
  when(prepareStage === 0.U && requestSelector.io.issue.valid) {
    selectedOwner := requestSelector.io.issue.bits
    prepareStage := 1.U
  }

  slots.io.reserve.valid := proposalValid && io.stateWrite.ready
  slots.io.reserve.bits.ownerRequestIndex := proposal.requestControlIndex
  slots.io.reserve.bits.privateRequiredMask := params.privateRequiredMask.U(4.W)
  // stateWrite.ready is the atomic join of Control and initial-read ingress
  // acceptance in RtProductionCore, not just permission to update Control.
  slots.io.reserve.bits.privateIssuedMask := params.privateRequiredMask.U(4.W)
  slots.io.reserve.bits.globalRequiredMask := params.globalRequiredMask.U(4.W)
  requestSelector.io.issue.ready := proposalValid && slots.io.reserve.ready && io.stateWrite.ready
  when(requestSelector.io.issue.fire) { prepareStage := 0.U }

  val oldStack = RtStackControl.unpack(io.requestControl.stackControl)
  val nextStack = Wire(new RtStackControlFields)
  nextStack := oldStack

  if (params.popFrontierOnIssue) {
    nextStack.stackCount := oldStack.stackCount - 1.U
    nextStack.stackTopPtr := Mux(
      oldStack.stackCount === 1.U,
      0.U,
      Mux(oldStack.stackTopPtr === 0.U, 5.U, oldStack.stackTopPtr - 1.U)
    )
    nextStack.currentEntryValid := true.B
    nextStack.currentEntrySlot := oldStack.stackTopPtr
  }

  val nextControl = Wire(new RtRequestControlEntry(params.widths))
  nextControl := io.requestControl
  nextControl.phase := RtRequestPhase.OperandWait
  nextControl.stackControl := RtStackControl.pack(nextStack)

  when(prepareStage === 1.U) {
    proposal.requestControlIndex := selectedOwner
    proposal.control := nextControl
    prepareStage := 2.U
  }
  io.stateWrite.valid := proposalValid && slots.io.reserve.ready
  io.stateWrite.bits := proposal
  io.reservedSlotIndex := slots.io.reservedSlotIndex

  when(prepareStage =/= 0.U) {
    RtSemanticAuditScaffold.check(requestSelector.io.issue.valid && selectedOwner === requestSelector.io.issue.bits,
      "RT selected owner must remain held until atomic issue")
    RtSemanticAuditScaffold.check(io.requestControl.phase === RtRequestPhase.Ready)
    RtSemanticAuditScaffold.check(io.requestControl.target === params.target.U(RtTarget.width.W))
    if (params.popFrontierOnIssue) {
      RtSemanticAuditScaffold.check(oldStack.stackCount =/= 0.U)
      RtSemanticAuditScaffold.check(!oldStack.currentEntryValid)
    }
  }
  when(proposalValid) {
    // Ready phase is exclusively owned by this target; a concurrent mutation
    // would invalidate the prepared snapshot and is a contract violation.
    RtSemanticAuditScaffold.check(proposal.requestControlIndex === requestSelector.io.issue.bits)
    RtSemanticAuditScaffold.check(nextControl.asUInt === proposal.control.asUInt,
      "RT prepared issue must not commit a stale Control snapshot")
  }

  slots.io.progress.valid := io.progress.valid
  slots.io.progress.bits := io.progress.bits
  io.progress.ready := slots.io.progress.ready
  slots.io.ownerMayAdvance := io.ownerMayAdvance

  io.promote.valid := slots.io.promote.valid
  io.promote.bits := slots.io.promote.bits
  slots.io.promote.ready := io.promote.ready

  io.unitIssue.valid := slots.io.unitIssue.valid
  io.unitIssue.bits := slots.io.unitIssue.bits
  slots.io.unitIssue.ready := io.unitIssue.ready

  io.faultResult.valid := slots.io.faultResult.valid
  io.faultResult.bits := slots.io.faultResult.bits
  slots.io.faultResult.ready := io.faultResult.ready

  io.slotFreeMask := slots.io.freeMask
  io.slotStatus := slots.io.status
}
