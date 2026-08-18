/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, log2Ceil}

case class RtTargetIssuePathParams(
  entryCount: Int,
  slotCount: Int,
  target: Int,
  popFrontierOnIssue: Boolean,
  privateRequiredMask: Int,
  globalRequiredMask: Int,
  widths: RtV5BundleWidths
) {
  require(entryCount > 0)
  require(slotCount > 0)
  require(target >= 0 && target < 4)
  require(privateRequiredMask >= 0 && privateRequiredMask < 16)
  require(globalRequiredMask >= 0 && globalRequiredMask < 16)
  require((BigInt(1) << widths.requestIndexBits) >= entryCount)

  val slotIndexBits: Int = math.max(1, log2Ceil(slotCount))
}

class RtRequestControlUpdate(widths: RtV5BundleWidths) extends Bundle {
  val requestControlIndex = UInt(widths.requestIndexBits.W)
  val control = new RtRequestControlEntry(widths)
}

class RtTargetIssuePath(params: RtTargetIssuePathParams) extends Module {
  private val slotParams = RtOperationSlotArrayParams(params.slotCount, params.widths)

  val io = IO(new Bundle {
    val readyMask = Input(UInt(params.entryCount.W))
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
    new RtRoundRobinSelector(params.entryCount, params.widths.requestIndexBits)
  )
  private val slots = Module(new RtOperationSlotArray(slotParams))

  requestSelector.io.readyMask := io.readyMask
  io.requestReadIndex := requestSelector.io.issue.bits

  slots.io.reserve.valid := requestSelector.io.issue.valid && io.stateWrite.ready
  slots.io.reserve.bits.ownerRequestIndex := requestSelector.io.issue.bits
  slots.io.reserve.bits.privateRequiredMask := params.privateRequiredMask.U(4.W)
  slots.io.reserve.bits.globalRequiredMask := params.globalRequiredMask.U(4.W)
  requestSelector.io.issue.ready := slots.io.reserve.ready && io.stateWrite.ready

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

  io.stateWrite.valid := requestSelector.io.issue.valid && slots.io.reserve.ready
  io.stateWrite.bits.requestControlIndex := requestSelector.io.issue.bits
  io.stateWrite.bits.control := nextControl
  io.reservedSlotIndex := slots.io.reservedSlotIndex

  when(requestSelector.io.issue.valid) {
    assert(io.requestControl.phase === RtRequestPhase.Ready)
    assert(io.requestControl.target === params.target.U(RtTarget.width.W))
    if (params.popFrontierOnIssue) {
      assert(oldStack.stackCount =/= 0.U)
      assert(!oldStack.currentEntryValid)
    }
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
