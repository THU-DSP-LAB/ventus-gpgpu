/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.Decoupled

object RtOperationSlotState {
  val width = 2

  val FreeValue = 0
  val ReservedCollectingValue = 1
  val ReadyForUnitValue = 2
  val FaultReadyValue = 3

  def Free: UInt = FreeValue.U(width.W)
  def ReservedCollecting: UInt = ReservedCollectingValue.U(width.W)
  def ReadyForUnit: UInt = ReadyForUnitValue.U(width.W)
  def FaultReady: UInt = FaultReadyValue.U(width.W)
}

class RtOperationSlotCommon(widths: RtV5BundleWidths) extends Bundle {
  val state = UInt(RtOperationSlotState.width.W)
  val ownerRequestIndex = UInt(widths.requestIndexBits.W)
  val privateRequiredMask = UInt(4.W)
  val privateIssuedMask = UInt(4.W)
  val privateReceivedMask = UInt(4.W)
  val globalRequiredMask = UInt(4.W)
  val globalIssuedMask = UInt(4.W)
  val globalReceivedMask = UInt(4.W)
  val accessFault = Bool()
  val faultClass = UInt(8.W)
}

class RtOperationSlotReservation(widths: RtV5BundleWidths) extends Bundle {
  val ownerRequestIndex = UInt(widths.requestIndexBits.W)
  val privateRequiredMask = UInt(4.W)
  // Requests accepted into the memory ingress in the reservation handshake.
  val privateIssuedMask = UInt(4.W)
  val globalRequiredMask = UInt(4.W)
}

class RtOperationSlotProgress extends Bundle {
  val privateIssuedMask = UInt(4.W)
  val privateReceivedMask = UInt(4.W)
  val globalIssuedMask = UInt(4.W)
  val globalReceivedMask = UInt(4.W)
  val accessFault = Bool()
  val faultClass = UInt(8.W)
}

class RtOperationSlotPromotion(widths: RtV5BundleWidths) extends Bundle {
  val ownerRequestIndex = UInt(widths.requestIndexBits.W)
  val accessFault = Bool()
  val faultClass = UInt(8.W)
}

class RtOperationSlotControl(widths: RtV5BundleWidths) extends Module {
  val io = IO(new Bundle {
    val reserve = Flipped(Decoupled(new RtOperationSlotReservation(widths)))
    val progress = Flipped(Decoupled(new RtOperationSlotProgress))
    val ownerMayAdvance = Input(Bool())
    val promote = Decoupled(new RtOperationSlotPromotion(widths))
    val unitIssue = Decoupled(UInt(widths.requestIndexBits.W))
    val faultResult = Decoupled(new RtOperationSlotPromotion(widths))
    val canIssuePackets = Output(Bool())
    val privateIssuePendingMask = Output(UInt(4.W))
    val globalIssuePendingMask = Output(UInt(4.W))
    val status = Output(new RtOperationSlotCommon(widths))
  })

  private val slot = RegInit(0.U.asTypeOf(new RtOperationSlotCommon(widths)))
  private val collecting = slot.state === RtOperationSlotState.ReservedCollecting

  io.reserve.ready := slot.state === RtOperationSlotState.Free
  io.progress.ready := collecting
  io.canIssuePackets := collecting && !slot.accessFault
  io.privateIssuePendingMask := slot.privateRequiredMask & ~slot.privateIssuedMask
  io.globalIssuePendingMask := slot.globalRequiredMask & ~slot.globalIssuedMask
  io.status := slot

  val progressAccepted = io.progress.fire
  val nextPrivateIssued = slot.privateIssuedMask |
    Mux(progressAccepted, io.progress.bits.privateIssuedMask, 0.U)
  val nextPrivateReceived = slot.privateReceivedMask |
    Mux(progressAccepted, io.progress.bits.privateReceivedMask, 0.U)
  val nextGlobalIssued = slot.globalIssuedMask |
    Mux(progressAccepted, io.progress.bits.globalIssuedMask, 0.U)
  val nextGlobalReceived = slot.globalReceivedMask |
    Mux(progressAccepted, io.progress.bits.globalReceivedMask, 0.U)
  val nextAccessFault = slot.accessFault || (progressAccepted && io.progress.bits.accessFault)
  val nextFaultClass = Mux(
    slot.accessFault,
    slot.faultClass,
    Mux(progressAccepted && io.progress.bits.accessFault, io.progress.bits.faultClass, slot.faultClass)
  )

  val operandsComplete =
    slot.privateReceivedMask === slot.privateRequiredMask &&
      slot.globalReceivedMask === slot.globalRequiredMask
  val faultDrained =
    slot.privateReceivedMask === slot.privateIssuedMask &&
      slot.globalReceivedMask === slot.globalIssuedMask

  // Do not bypass a live response/progress event into promotion, Control
  // reads, bank arbitration and every competing producer's write enable.
  // Complete/drained facts become visible after their existing slot register.
  io.promote.valid := collecting && io.ownerMayAdvance &&
    Mux(slot.accessFault, faultDrained, operandsComplete)
  io.promote.bits.ownerRequestIndex := slot.ownerRequestIndex
  io.promote.bits.accessFault := slot.accessFault
  io.promote.bits.faultClass := slot.faultClass

  io.unitIssue.valid := slot.state === RtOperationSlotState.ReadyForUnit
  io.unitIssue.bits := slot.ownerRequestIndex

  io.faultResult.valid := slot.state === RtOperationSlotState.FaultReady
  io.faultResult.bits.ownerRequestIndex := slot.ownerRequestIndex
  io.faultResult.bits.accessFault := true.B
  io.faultResult.bits.faultClass := slot.faultClass

  when(io.reserve.fire) {
    RtSemanticAuditScaffold.check((io.reserve.bits.privateIssuedMask & ~io.reserve.bits.privateRequiredMask) === 0.U)
    slot.state := RtOperationSlotState.ReservedCollecting
    slot.ownerRequestIndex := io.reserve.bits.ownerRequestIndex
    slot.privateRequiredMask := io.reserve.bits.privateRequiredMask
    slot.privateIssuedMask := io.reserve.bits.privateIssuedMask
    slot.privateReceivedMask := 0.U
    slot.globalRequiredMask := io.reserve.bits.globalRequiredMask
    slot.globalIssuedMask := 0.U
    slot.globalReceivedMask := 0.U
    slot.accessFault := false.B
    slot.faultClass := 0.U
  }

  when(io.progress.fire) {
    RtSemanticAuditScaffold.check(
      (io.progress.bits.privateIssuedMask & slot.privateIssuedMask) === 0.U,
      "RT private fragments cannot be issued twice"
    )
    RtSemanticAuditScaffold.check(
      (io.progress.bits.globalIssuedMask & slot.globalIssuedMask) === 0.U,
      "RT global fragments cannot be issued twice"
    )
    RtSemanticAuditScaffold.check(
      (io.progress.bits.privateReceivedMask & slot.privateReceivedMask) === 0.U,
      "RT private fragments cannot respond twice"
    )
    RtSemanticAuditScaffold.check(
      (io.progress.bits.globalReceivedMask & slot.globalReceivedMask) === 0.U,
      "RT global fragments cannot respond twice"
    )
    RtSemanticAuditScaffold.check(
      (nextPrivateIssued & ~slot.privateRequiredMask) === 0.U,
      "RT private issue mask exceeds the required mask"
    )
    RtSemanticAuditScaffold.check(
      (nextGlobalIssued & ~slot.globalRequiredMask) === 0.U,
      "RT global issue mask exceeds the required mask"
    )
    RtSemanticAuditScaffold.checkPrintable(
      (nextPrivateReceived & ~nextPrivateIssued) === 0.U,
      p"RT private response has no accepted request owner: " +
        p"owner=${slot.ownerRequestIndex} required=0x${Hexadecimal(slot.privateRequiredMask)} " +
        p"issuedOld=0x${Hexadecimal(slot.privateIssuedMask)} " +
        p"issuedEvent=0x${Hexadecimal(io.progress.bits.privateIssuedMask)} " +
        p"receivedOld=0x${Hexadecimal(slot.privateReceivedMask)} " +
        p"receivedEvent=0x${Hexadecimal(io.progress.bits.privateReceivedMask)}"
    )
    RtSemanticAuditScaffold.checkPrintable(
      (nextGlobalReceived & ~nextGlobalIssued) === 0.U,
      p"RT global response has no accepted request owner: " +
        p"owner=${slot.ownerRequestIndex} required=0x${Hexadecimal(slot.globalRequiredMask)} " +
        p"issuedOld=0x${Hexadecimal(slot.globalIssuedMask)} " +
        p"issuedEvent=0x${Hexadecimal(io.progress.bits.globalIssuedMask)} " +
        p"receivedOld=0x${Hexadecimal(slot.globalReceivedMask)} " +
        p"receivedEvent=0x${Hexadecimal(io.progress.bits.globalReceivedMask)}"
    )
    when(slot.accessFault) {
      RtSemanticAuditScaffold.check(io.progress.bits.privateIssuedMask === 0.U)
      RtSemanticAuditScaffold.check(io.progress.bits.globalIssuedMask === 0.U)
    }

    slot.privateIssuedMask := nextPrivateIssued
    slot.privateReceivedMask := nextPrivateReceived
    slot.globalIssuedMask := nextGlobalIssued
    slot.globalReceivedMask := nextGlobalReceived
    slot.accessFault := nextAccessFault
    slot.faultClass := nextFaultClass
  }

  when(io.promote.fire) {
    slot.state := Mux(io.promote.bits.accessFault,
      RtOperationSlotState.FaultReady,
      RtOperationSlotState.ReadyForUnit)
  }

  when(io.unitIssue.fire || io.faultResult.fire) {
    slot.state := RtOperationSlotState.Free
  }

  RtSemanticAuditScaffold.check(!(io.unitIssue.valid && io.faultResult.valid))
}
