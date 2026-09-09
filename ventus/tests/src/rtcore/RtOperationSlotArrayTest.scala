/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtOperationSlotArrayTest extends AnyFreeSpec with ChiselScalatestTester {
  private val widths = RtV5BundleWidths.fromCounts(16, 8, 2, 2)
  private val params = RtOperationSlotArrayParams(slotCount = 3, widths)

  private def initialize(dut: RtOperationSlotArray): Unit = {
    dut.io.reserve.valid.poke(false.B)
    dut.io.reserve.bits.ownerRequestIndex.poke(0.U)
    dut.io.reserve.bits.privateRequiredMask.poke(0.U)
    dut.io.reserve.bits.privateIssuedMask.poke(0.U)
    dut.io.reserve.bits.globalRequiredMask.poke(0.U)
    dut.io.progress.valid.poke(false.B)
    dut.io.progress.bits.slotIndex.poke(0.U)
    dut.io.progress.bits.update.privateIssuedMask.poke(0.U)
    dut.io.progress.bits.update.privateReceivedMask.poke(0.U)
    dut.io.progress.bits.update.globalIssuedMask.poke(0.U)
    dut.io.progress.bits.update.globalReceivedMask.poke(0.U)
    dut.io.progress.bits.update.accessFault.poke(false.B)
    dut.io.progress.bits.update.faultClass.poke(0.U)
    for (slot <- 0 until params.slotCount) {
      dut.io.ownerMayAdvance(slot).poke(true.B)
    }
    dut.io.promote.ready.poke(false.B)
    dut.io.unitIssue.ready.poke(false.B)
    dut.io.faultResult.ready.poke(false.B)
  }

  private def reserve(
    dut: RtOperationSlotArray,
    owner: Int,
    privateRequired: Int
  ): Int = {
    dut.io.reserve.valid.poke(true.B)
    dut.io.reserve.bits.ownerRequestIndex.poke(owner.U)
    dut.io.reserve.bits.privateRequiredMask.poke(privateRequired.U)
    dut.io.reserve.bits.globalRequiredMask.poke(0.U)
    dut.io.reserve.ready.expect(true.B)
    val slot = dut.io.reservedSlotIndex.peek().litValue.toInt
    dut.clock.step()
    dut.io.reserve.valid.poke(false.B)
    slot
  }

  private def progressComplete(dut: RtOperationSlotArray, slot: Int, mask: Int): Unit = {
    dut.io.progress.valid.poke(true.B)
    dut.io.progress.bits.slotIndex.poke(slot.U)
    dut.io.progress.bits.update.privateIssuedMask.poke(mask.U)
    dut.io.progress.bits.update.privateReceivedMask.poke(mask.U)
    dut.io.progress.bits.update.globalIssuedMask.poke(0.U)
    dut.io.progress.bits.update.globalReceivedMask.poke(0.U)
    dut.io.progress.bits.update.accessFault.poke(false.B)
    dut.io.progress.bits.update.faultClass.poke(0.U)
    dut.io.progress.ready.expect(true.B)
    dut.clock.step()
    dut.io.progress.valid.poke(false.B)
    dut.io.progress.bits.update.privateIssuedMask.poke(0.U)
    dut.io.progress.bits.update.privateReceivedMask.poke(0.U)
  }

  "a waiting older slot does not block a later completed slot" in {
    test(new RtOperationSlotArray(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      val waitingSlot = reserve(dut, owner = 2, privateRequired = 0x1)
      val readySlot = reserve(dut, owner = 3, privateRequired = 0x1)
      assert(waitingSlot == 0)
      assert(readySlot == 1)

      progressComplete(dut, readySlot, mask = 0x1)
      dut.io.promote.valid.expect(true.B)
      dut.io.promote.bits.slotIndex.expect(readySlot.U)
      dut.io.promote.bits.promotion.ownerRequestIndex.expect(3.U)

      dut.io.promote.ready.poke(true.B)
      dut.clock.step()
      dut.io.promote.ready.poke(false.B)
      dut.io.unitIssue.valid.expect(true.B)
      dut.io.unitIssue.bits.slotIndex.expect(readySlot.U)
      dut.io.unitIssue.bits.ownerRequestIndex.expect(3.U)
      dut.io.status(waitingSlot).state.expect(RtOperationSlotState.ReservedCollecting)

      dut.io.unitIssue.ready.poke(true.B)
      dut.clock.step()
      dut.io.unitIssue.ready.poke(false.B)
      dut.io.status(readySlot).state.expect(RtOperationSlotState.Free)
      dut.io.status(waitingSlot).state.expect(RtOperationSlotState.ReservedCollecting)
    }
  }

  "free-slot allocation advances round-robin and reuses released slots" in {
    test(new RtOperationSlotArray(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      assert(reserve(dut, owner = 0, privateRequired = 0) == 0)
      assert(reserve(dut, owner = 1, privateRequired = 0) == 1)
      assert(reserve(dut, owner = 2, privateRequired = 0) == 2)
      dut.io.reserve.ready.expect(false.B)

      dut.io.promote.ready.poke(true.B)
      dut.clock.step()
      dut.io.promote.ready.poke(false.B)
      val releasedSlot = dut.io.unitIssue.bits.slotIndex.peek().litValue.toInt
      dut.io.unitIssue.ready.poke(true.B)
      dut.clock.step()
      dut.io.unitIssue.ready.poke(false.B)

      assert(reserve(dut, owner = 3, privateRequired = 0) == releasedSlot)
    }
  }
}
