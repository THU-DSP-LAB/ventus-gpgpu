/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.Decoupled

case class RtTargetSchedulerSetParams(
  core: RtCoreParams,
  nodeSlots: Int = 32,
  primitiveSlots: Int = 16,
  instanceSlots: Int = 8,
  frontierSlots: Int = 4
) {
  // Shared by slot reservation and the atomically accepted initial read.
  val privateRequiredMasks: Seq[Int] = Seq(0x7, 0xf, 0xf, 0x3)
}

/** The four target schedulers remain independent up to the banked store ports. */
class RtTargetSchedulerSet(params: RtTargetSchedulerSetParams) extends Module {
  private val core = params.core
  private val pathParams = Seq(
    RtTargetIssuePathParams(core.requestEntryCount, core.bankCount, params.nodeSlots,
      RtTarget.NodeValue, popFrontierOnIssue = true, params.privateRequiredMasks(0), 0xf, core.widths),
    RtTargetIssuePathParams(core.requestEntryCount, core.bankCount, params.primitiveSlots,
      RtTarget.PrimitiveValue, popFrontierOnIssue = true, params.privateRequiredMasks(1), 0x3, core.widths),
    RtTargetIssuePathParams(core.requestEntryCount, core.bankCount, params.instanceSlots,
      RtTarget.InstanceValue, popFrontierOnIssue = true, params.privateRequiredMasks(2), 0xf, core.widths),
    RtTargetIssuePathParams(core.requestEntryCount, core.bankCount, params.frontierSlots,
      RtTarget.FrontierControlValue, popFrontierOnIssue = false, params.privateRequiredMasks(3), 0x0, core.widths)
  )
  private val paths = pathParams.map(path => Module(new RtTargetIssuePath(path)))

  val io = IO(new Bundle {
    val bankReadyMask = Input(Vec(4,
      Vec(core.bankCount, UInt((core.requestEntryCount / core.bankCount).W))))
    val requestReadIndex = Output(Vec(4, UInt(core.widths.requestIndexBits.W)))
    val requestControl = Input(Vec(4, new RtRequestControlEntry(core.widths)))
    val stateWrite = Vec(4, Decoupled(new RtRequestControlUpdate(core.widths)))

    val nodeProgress = Flipped(Decoupled(new RtOperationSlotArrayProgress(
      RtOperationSlotArrayParams(params.nodeSlots, core.widths))))
    val primitiveProgress = Flipped(Decoupled(new RtOperationSlotArrayProgress(
      RtOperationSlotArrayParams(params.primitiveSlots, core.widths))))
    val instanceProgress = Flipped(Decoupled(new RtOperationSlotArrayProgress(
      RtOperationSlotArrayParams(params.instanceSlots, core.widths))))
    val frontierProgress = Flipped(Decoupled(new RtOperationSlotArrayProgress(
      RtOperationSlotArrayParams(params.frontierSlots, core.widths))))

    val nodePromotion = Decoupled(new RtOperationSlotArrayPromotion(
      RtOperationSlotArrayParams(params.nodeSlots, core.widths)))
    val primitivePromotion = Decoupled(new RtOperationSlotArrayPromotion(
      RtOperationSlotArrayParams(params.primitiveSlots, core.widths)))
    val instancePromotion = Decoupled(new RtOperationSlotArrayPromotion(
      RtOperationSlotArrayParams(params.instanceSlots, core.widths)))
    val frontierPromotion = Decoupled(new RtOperationSlotArrayPromotion(
      RtOperationSlotArrayParams(params.frontierSlots, core.widths)))

    val nodeReservedSlotIndex = Output(UInt(math.max(1, chisel3.util.log2Ceil(params.nodeSlots)).W))
    val primitiveReservedSlotIndex = Output(UInt(math.max(1, chisel3.util.log2Ceil(params.primitiveSlots)).W))
    val instanceReservedSlotIndex = Output(UInt(math.max(1, chisel3.util.log2Ceil(params.instanceSlots)).W))
    val frontierReservedSlotIndex = Output(UInt(math.max(1, chisel3.util.log2Ceil(params.frontierSlots)).W))
    val nodeSlotStatus = Output(Vec(params.nodeSlots, new RtOperationSlotCommon(core.widths)))
    val primitiveSlotStatus = Output(Vec(params.primitiveSlots, new RtOperationSlotCommon(core.widths)))
    val instanceSlotStatus = Output(Vec(params.instanceSlots, new RtOperationSlotCommon(core.widths)))
    val frontierSlotStatus = Output(Vec(params.frontierSlots, new RtOperationSlotCommon(core.widths)))

    val nodeUnitIssue = Decoupled(new RtOperationSlotArrayOwnerEvent(
      RtOperationSlotArrayParams(params.nodeSlots, core.widths)))
    val primitiveUnitIssue = Decoupled(new RtOperationSlotArrayOwnerEvent(
      RtOperationSlotArrayParams(params.primitiveSlots, core.widths)))
    val instanceUnitIssue = Decoupled(new RtOperationSlotArrayOwnerEvent(
      RtOperationSlotArrayParams(params.instanceSlots, core.widths)))
    val frontierUnitIssue = Decoupled(new RtOperationSlotArrayOwnerEvent(
      RtOperationSlotArrayParams(params.frontierSlots, core.widths)))
    val nodeFaultResult = Decoupled(new RtOperationSlotArrayPromotion(
      RtOperationSlotArrayParams(params.nodeSlots, core.widths)))
    val primitiveFaultResult = Decoupled(new RtOperationSlotArrayPromotion(
      RtOperationSlotArrayParams(params.primitiveSlots, core.widths)))
    val instanceFaultResult = Decoupled(new RtOperationSlotArrayPromotion(
      RtOperationSlotArrayParams(params.instanceSlots, core.widths)))
    val frontierFaultResult = Decoupled(new RtOperationSlotArrayPromotion(
      RtOperationSlotArrayParams(params.frontierSlots, core.widths)))
  })

  for (target <- 0 until 4) {
    paths(target).io.bankReadyMask := io.bankReadyMask(target)
    paths(target).io.requestControl := io.requestControl(target)
    io.requestReadIndex(target) := paths(target).io.requestReadIndex
    io.stateWrite(target) <> paths(target).io.stateWrite
    paths(target).io.ownerMayAdvance.foreach(_ := true.B)
  }

  paths(0).io.progress <> io.nodeProgress
  paths(1).io.progress <> io.primitiveProgress
  paths(2).io.progress <> io.instanceProgress
  paths(3).io.progress <> io.frontierProgress
  io.nodePromotion <> paths(0).io.promote
  io.primitivePromotion <> paths(1).io.promote
  io.instancePromotion <> paths(2).io.promote
  io.frontierPromotion <> paths(3).io.promote
  io.nodeReservedSlotIndex := paths(0).io.reservedSlotIndex
  io.primitiveReservedSlotIndex := paths(1).io.reservedSlotIndex
  io.instanceReservedSlotIndex := paths(2).io.reservedSlotIndex
  io.frontierReservedSlotIndex := paths(3).io.reservedSlotIndex
  io.nodeSlotStatus := paths(0).io.slotStatus
  io.primitiveSlotStatus := paths(1).io.slotStatus
  io.instanceSlotStatus := paths(2).io.slotStatus
  io.frontierSlotStatus := paths(3).io.slotStatus
  io.nodeUnitIssue <> paths(0).io.unitIssue
  io.primitiveUnitIssue <> paths(1).io.unitIssue
  io.instanceUnitIssue <> paths(2).io.unitIssue
  io.frontierUnitIssue <> paths(3).io.unitIssue
  io.nodeFaultResult <> paths(0).io.faultResult
  io.primitiveFaultResult <> paths(1).io.faultResult
  io.instanceFaultResult <> paths(2).io.faultResult
  io.frontierFaultResult <> paths(3).io.faultResult
}
