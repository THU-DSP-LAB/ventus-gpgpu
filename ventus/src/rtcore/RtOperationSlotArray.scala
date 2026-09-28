/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, Mux1H, log2Ceil}

case class RtOperationSlotArrayParams(slotCount: Int, widths: RtV5BundleWidths) {
  require(slotCount > 0)
  val slotIndexBits: Int = math.max(1, log2Ceil(slotCount))
}

class RtOperationSlotArrayProgress(params: RtOperationSlotArrayParams) extends Bundle {
  val slotIndex = UInt(params.slotIndexBits.W)
  val update = new RtOperationSlotProgress
}

class RtOperationSlotArrayPromotion(params: RtOperationSlotArrayParams) extends Bundle {
  val slotIndex = UInt(params.slotIndexBits.W)
  val promotion = new RtOperationSlotPromotion(params.widths)
}

class RtOperationSlotArrayOwnerEvent(params: RtOperationSlotArrayParams) extends Bundle {
  val slotIndex = UInt(params.slotIndexBits.W)
  val ownerRequestIndex = UInt(params.widths.requestIndexBits.W)
}

class RtOperationSlotArray(params: RtOperationSlotArrayParams) extends Module {
  val io = IO(new Bundle {
    val reserve = Flipped(Decoupled(new RtOperationSlotReservation(params.widths)))
    val reservedSlotIndex = Output(UInt(params.slotIndexBits.W))
    val progress = Flipped(Decoupled(new RtOperationSlotArrayProgress(params)))
    val ownerMayAdvance = Input(Vec(params.slotCount, Bool()))
    val promote = Decoupled(new RtOperationSlotArrayPromotion(params))
    val unitIssue = Decoupled(new RtOperationSlotArrayOwnerEvent(params))
    val faultResult = Decoupled(new RtOperationSlotArrayPromotion(params))
    val freeMask = Output(UInt(params.slotCount.W))
    val status = Output(Vec(params.slotCount, new RtOperationSlotCommon(params.widths)))
  })

  private val slots = Seq.fill(params.slotCount)(Module(new RtOperationSlotControl(params.widths)))

  for (slot <- 0 until params.slotCount) {
    slots(slot).io.ownerMayAdvance := io.ownerMayAdvance(slot)
    io.status(slot) := slots(slot).io.status
  }

  val freeMask = VecInit(slots.map(_.io.reserve.ready)).asUInt
  val allocationSelector = Module(new RtRoundRobinSelector(params.slotCount, params.slotIndexBits))
  allocationSelector.io.readyMask := freeMask
  io.freeMask := freeMask
  io.reservedSlotIndex := allocationSelector.io.issue.bits

  for (slot <- 0 until params.slotCount) {
    slots(slot).io.reserve.valid :=
      io.reserve.valid && allocationSelector.io.issue.valid &&
        allocationSelector.io.issue.bits === slot.U
    slots(slot).io.reserve.bits := io.reserve.bits
  }
  val selectedReserveReady = Mux1H((0 until params.slotCount).map { slot =>
    (allocationSelector.io.issue.bits === slot.U) -> slots(slot).io.reserve.ready
  })
  io.reserve.ready := allocationSelector.io.issue.valid && selectedReserveReady
  allocationSelector.io.issue.ready := io.reserve.fire

  val progressIndexInRange = io.progress.bits.slotIndex < params.slotCount.U
  for (slot <- 0 until params.slotCount) {
    slots(slot).io.progress.valid :=
      io.progress.valid && progressIndexInRange && io.progress.bits.slotIndex === slot.U
    slots(slot).io.progress.bits := io.progress.bits.update
  }
  io.progress.ready := progressIndexInRange && Mux1H((0 until params.slotCount).map { slot =>
    (io.progress.bits.slotIndex === slot.U) -> slots(slot).io.progress.ready
  })
  when(io.progress.valid) {
    RtSemanticAuditScaffold.check(progressIndexInRange, "RT operation-slot progress index is out of range")
  }

  val promoteSelector = Module(new RtRoundRobinSelector(params.slotCount, params.slotIndexBits))
  promoteSelector.io.readyMask := VecInit(slots.map(_.io.promote.valid)).asUInt
  io.promote.valid := promoteSelector.io.issue.valid
  io.promote.bits.slotIndex := promoteSelector.io.issue.bits
  io.promote.bits.promotion := Mux1H((0 until params.slotCount).map { slot =>
    (promoteSelector.io.issue.bits === slot.U) -> slots(slot).io.promote.bits
  })
  promoteSelector.io.issue.ready := io.promote.ready
  for (slot <- 0 until params.slotCount) {
    slots(slot).io.promote.ready :=
      io.promote.ready && promoteSelector.io.issue.valid && promoteSelector.io.issue.bits === slot.U
  }

  val unitSelector = Module(new RtRoundRobinSelector(params.slotCount, params.slotIndexBits))
  unitSelector.io.readyMask := VecInit(slots.map(_.io.unitIssue.valid)).asUInt
  io.unitIssue.valid := unitSelector.io.issue.valid
  io.unitIssue.bits.slotIndex := unitSelector.io.issue.bits
  io.unitIssue.bits.ownerRequestIndex := Mux1H((0 until params.slotCount).map { slot =>
    (unitSelector.io.issue.bits === slot.U) -> slots(slot).io.unitIssue.bits
  })
  unitSelector.io.issue.ready := io.unitIssue.ready
  for (slot <- 0 until params.slotCount) {
    slots(slot).io.unitIssue.ready :=
      io.unitIssue.ready && unitSelector.io.issue.valid && unitSelector.io.issue.bits === slot.U
  }

  val faultSelector = Module(new RtRoundRobinSelector(params.slotCount, params.slotIndexBits))
  faultSelector.io.readyMask := VecInit(slots.map(_.io.faultResult.valid)).asUInt
  io.faultResult.valid := faultSelector.io.issue.valid
  io.faultResult.bits.slotIndex := faultSelector.io.issue.bits
  io.faultResult.bits.promotion := Mux1H((0 until params.slotCount).map { slot =>
    (faultSelector.io.issue.bits === slot.U) -> slots(slot).io.faultResult.bits
  })
  faultSelector.io.issue.ready := io.faultResult.ready
  for (slot <- 0 until params.slotCount) {
    slots(slot).io.faultResult.ready :=
      io.faultResult.ready && faultSelector.io.issue.valid && faultSelector.io.issue.bits === slot.U
  }
}
