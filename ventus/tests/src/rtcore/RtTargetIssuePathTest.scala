/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtTargetIssuePathTest extends AnyFreeSpec with ChiselScalatestTester {
  private val widths = RtV5BundleWidths.fromCounts(8, 8, 2, 2)

  private def initialize(dut: RtTargetIssuePath, slotCount: Int): Unit = {
    for (bank <- 0 until dut.io.bankReadyMask.length)
      dut.io.bankReadyMask(bank).poke(0.U)
    dut.io.requestControl.hardwareWarpId.poke(0.U)
    dut.io.requestControl.laneId.poke(0.U)
    dut.io.requestControl.privateSlotAddress.poke(0.U)
    dut.io.requestControl.phase.poke(RtRequestPhase.Free)
    dut.io.requestControl.target.poke(RtTarget.Node)
    dut.io.requestControl.stackControl.poke(0.U)
    for (slot <- 0 until 6) {
      dut.io.requestControl.frontierSlotClass(slot).poke(RtTarget.Node)
    }
    dut.io.progress.valid.poke(false.B)
    dut.io.progress.bits.slotIndex.poke(0.U)
    dut.io.progress.bits.update.privateIssuedMask.poke(0.U)
    dut.io.progress.bits.update.privateReceivedMask.poke(0.U)
    dut.io.progress.bits.update.globalIssuedMask.poke(0.U)
    dut.io.progress.bits.update.globalReceivedMask.poke(0.U)
    dut.io.progress.bits.update.accessFault.poke(false.B)
    dut.io.progress.bits.update.faultClass.poke(0.U)
    for (slot <- 0 until slotCount) {
      dut.io.ownerMayAdvance(slot).poke(true.B)
    }
    dut.io.stateWrite.ready.poke(false.B)
    dut.io.promote.ready.poke(false.B)
    dut.io.unitIssue.ready.poke(false.B)
    dut.io.faultResult.ready.poke(false.B)
  }

  "ordinary target issue atomically pops frontier and reserves a slot" in {
    val params = RtTargetIssuePathParams(
      entryCount = 8,
      bankCount = 4,
      slotCount = 2,
      target = RtTarget.NodeValue,
      popFrontierOnIssue = true,
      privateRequiredMask = 0x7,
      globalRequiredMask = 0xf,
      widths = widths
    )
    test(new RtTargetIssuePath(params)) { dut =>
      initialize(dut, params.slotCount)
      dut.io.bankReadyMask(2).poke("b01".U)
      dut.io.requestControl.hardwareWarpId.poke(1.U)
      dut.io.requestControl.laneId.poke(2.U)
      dut.io.requestControl.privateSlotAddress.poke("h2000".U)
      dut.io.requestControl.phase.poke(RtRequestPhase.Ready)
      dut.io.requestControl.target.poke(RtTarget.Node)
      dut.io.requestControl.stackControl.poke((2 | (4 << 3)).U)

      // S0 must not expose the live RR selection to the Control read mux.
      dut.io.requestReadIndex.expect(0.U)
      dut.io.stateWrite.valid.expect(false.B)
      dut.clock.step()
      dut.io.requestReadIndex.expect(2.U)
      // A new bank may become eligible, but the captured owner stays fixed.
      dut.io.bankReadyMask(0).poke("b01".U)
      dut.io.requestReadIndex.expect(2.U)
      dut.io.stateWrite.valid.expect(false.B)
      dut.clock.step()
      dut.io.stateWrite.valid.expect(true.B)
      dut.io.stateWrite.bits.requestControlIndex.expect(2.U)
      dut.io.stateWrite.bits.control.phase.expect(RtRequestPhase.OperandWait)
      val expectedStack = 1 | (3 << 3) | (1 << 9) | (4 << 10)
      dut.io.stateWrite.bits.control.stackControl.expect(expectedStack.U)
      dut.io.reservedSlotIndex.expect(0.U)

      dut.clock.step()
      dut.io.slotFreeMask.expect("b11".U)
      dut.io.bankReadyMask(0).poke("b01".U)
      dut.io.requestReadIndex.expect(2.U)

      dut.io.stateWrite.ready.poke(true.B)
      dut.clock.step()
      for (bank <- 0 until params.bankCount)
        dut.io.bankReadyMask(bank).poke(0.U)
      dut.io.slotStatus(0).state.expect(RtOperationSlotState.ReservedCollecting)
      dut.io.slotStatus(0).ownerRequestIndex.expect(2.U)
      dut.io.slotStatus(0).privateRequiredMask.expect("b0111".U)
      dut.io.slotStatus(0).privateIssuedMask.expect("b0111".U)
      dut.io.slotStatus(0).privateReceivedMask.expect(0.U)
      dut.io.slotStatus(0).globalRequiredMask.expect("b1111".U)
    }
  }

  "frontier-control issue preserves stack state" in {
    val params = RtTargetIssuePathParams(
      entryCount = 8,
      bankCount = 4,
      slotCount = 1,
      target = RtTarget.FrontierControlValue,
      popFrontierOnIssue = false,
      privateRequiredMask = 0x3,
      globalRequiredMask = 0x0,
      widths = widths
    )
    test(new RtTargetIssuePath(params)) { dut =>
      initialize(dut, params.slotCount)
      val stackControl = 3 | (5 << 3) | (1 << 7)
      dut.io.bankReadyMask(1).poke("b10".U)
      dut.io.requestControl.phase.poke(RtRequestPhase.Ready)
      dut.io.requestControl.target.poke(RtTarget.FrontierControl)
      dut.io.requestControl.stackControl.poke(stackControl.U)

      dut.io.requestReadIndex.expect(0.U)
      dut.io.stateWrite.valid.expect(false.B)
      dut.clock.step()
      dut.io.requestReadIndex.expect(5.U)
      dut.clock.step()
      dut.io.stateWrite.valid.expect(true.B)
      dut.io.stateWrite.bits.control.phase.expect(RtRequestPhase.OperandWait)
      dut.io.stateWrite.bits.control.stackControl.expect(stackControl.U)
      dut.io.stateWrite.ready.poke(true.B)
      dut.clock.step()
      for (bank <- 0 until params.bankCount)
        dut.io.bankReadyMask(bank).poke(0.U)
      dut.io.slotStatus(0).privateRequiredMask.expect("b0011".U)
      dut.io.slotStatus(0).privateIssuedMask.expect("b0011".U)
      dut.io.slotStatus(0).globalRequiredMask.expect(0.U)
    }
  }
}
