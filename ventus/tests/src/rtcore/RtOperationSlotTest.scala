/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtOperationSlotTest extends AnyFreeSpec with ChiselScalatestTester {
  private val widths = RtV5BundleWidths.fromCounts(16, 8, 2, 2)

  private def initialize(dut: RtOperationSlotControl): Unit = {
    dut.io.reserve.valid.poke(false.B)
    dut.io.reserve.bits.ownerRequestIndex.poke(0.U)
    dut.io.reserve.bits.privateRequiredMask.poke(0.U)
    dut.io.reserve.bits.privateIssuedMask.poke(0.U)
    dut.io.reserve.bits.globalRequiredMask.poke(0.U)
    dut.io.progress.valid.poke(false.B)
    dut.io.progress.bits.privateIssuedMask.poke(0.U)
    dut.io.progress.bits.privateReceivedMask.poke(0.U)
    dut.io.progress.bits.globalIssuedMask.poke(0.U)
    dut.io.progress.bits.globalReceivedMask.poke(0.U)
    dut.io.progress.bits.accessFault.poke(false.B)
    dut.io.progress.bits.faultClass.poke(0.U)
    dut.io.ownerMayAdvance.poke(true.B)
    dut.io.promote.ready.poke(false.B)
    dut.io.unitIssue.ready.poke(false.B)
    dut.io.faultResult.ready.poke(false.B)
  }

  private def reserve(
    dut: RtOperationSlotControl,
    owner: Int,
    privateRequired: Int,
    globalRequired: Int
  ): Unit = {
    dut.io.reserve.valid.poke(true.B)
    dut.io.reserve.bits.ownerRequestIndex.poke(owner.U)
    dut.io.reserve.bits.privateRequiredMask.poke(privateRequired.U)
    dut.io.reserve.bits.globalRequiredMask.poke(globalRequired.U)
    dut.io.reserve.ready.expect(true.B)
    dut.clock.step()
    dut.io.reserve.valid.poke(false.B)
  }

  private def progress(
    dut: RtOperationSlotControl,
    privateIssued: Int = 0,
    privateReceived: Int = 0,
    globalIssued: Int = 0,
    globalReceived: Int = 0,
    accessFault: Boolean = false,
    faultClass: Int = 0
  ): Unit = {
    dut.io.progress.valid.poke(true.B)
    dut.io.progress.bits.privateIssuedMask.poke(privateIssued.U)
    dut.io.progress.bits.privateReceivedMask.poke(privateReceived.U)
    dut.io.progress.bits.globalIssuedMask.poke(globalIssued.U)
    dut.io.progress.bits.globalReceivedMask.poke(globalReceived.U)
    dut.io.progress.bits.accessFault.poke(accessFault.B)
    dut.io.progress.bits.faultClass.poke(faultClass.U)
    dut.io.progress.ready.expect(true.B)
    dut.clock.step()
    dut.io.progress.valid.poke(false.B)
    dut.io.progress.bits.privateIssuedMask.poke(0.U)
    dut.io.progress.bits.privateReceivedMask.poke(0.U)
    dut.io.progress.bits.globalIssuedMask.poke(0.U)
    dut.io.progress.bits.globalReceivedMask.poke(0.U)
    dut.io.progress.bits.accessFault.poke(false.B)
  }

  "last response is registered before promotion even when its consumer is ready" in {
    test(new RtOperationSlotControl(widths)) { dut =>
      initialize(dut)
      dut.io.reserve.bits.privateIssuedMask.poke(1.U)
      reserve(dut, owner = 6, privateRequired = 1, globalRequired = 0)
      dut.io.promote.ready.poke(true.B)
      dut.io.progress.valid.poke(true.B)
      dut.io.progress.bits.privateReceivedMask.poke(1.U)
      dut.io.progress.ready.expect(true.B)
      dut.io.promote.valid.expect(false.B)
      dut.clock.step()
      dut.io.progress.valid.poke(false.B)
      dut.io.status.state.expect(RtOperationSlotState.ReservedCollecting)
      dut.io.promote.valid.expect(true.B)
      dut.io.promote.bits.ownerRequestIndex.expect(6.U)
      dut.clock.step()
      dut.io.status.state.expect(RtOperationSlotState.ReadyForUnit)
    }
  }

  "reservation can install the initial read without a later issued progress event" in {
    test(new RtOperationSlotControl(widths)) { dut =>
      initialize(dut)
      dut.io.reserve.bits.privateIssuedMask.poke(3.U)
      reserve(dut, owner = 5, privateRequired = 3, globalRequired = 0)
      dut.io.status.privateIssuedMask.expect(3.U)
      dut.io.status.privateReceivedMask.expect(0.U)
      dut.io.privateIssuePendingMask.expect(0.U)
      dut.io.promote.valid.expect(false.B)
      progress(dut, privateReceived = 3)
      dut.io.promote.valid.expect(true.B)
      dut.io.promote.bits.ownerRequestIndex.expect(5.U)
    }
  }

  "a slot becomes unit-ready only after every required operand returns" in {
    test(new RtOperationSlotControl(widths)) { dut =>
      initialize(dut)
      reserve(dut, owner = 5, privateRequired = 0x3, globalRequired = 0x4)

      dut.io.status.state.expect(RtOperationSlotState.ReservedCollecting)
      dut.io.privateIssuePendingMask.expect("b0011".U)
      dut.io.globalIssuePendingMask.expect("b0100".U)

      progress(dut, privateIssued = 0x3, privateReceived = 0x1, globalIssued = 0x4)
      dut.io.promote.valid.expect(false.B)
      dut.io.privateIssuePendingMask.expect(0.U)
      dut.io.globalIssuePendingMask.expect(0.U)

      progress(dut, privateReceived = 0x2, globalReceived = 0x4)
      dut.io.promote.valid.expect(true.B)
      dut.io.promote.bits.ownerRequestIndex.expect(5.U)
      dut.io.promote.bits.accessFault.expect(false.B)

      dut.io.promote.ready.poke(true.B)
      dut.clock.step()
      dut.io.promote.ready.poke(false.B)
      dut.io.status.state.expect(RtOperationSlotState.ReadyForUnit)
      dut.io.unitIssue.valid.expect(true.B)
      dut.io.unitIssue.bits.expect(5.U)

      dut.io.unitIssue.ready.poke(true.B)
      dut.clock.step()
      dut.io.status.state.expect(RtOperationSlotState.Free)
      dut.io.reserve.ready.expect(true.B)
    }
  }

  "an access fault cancels unissued work and drains accepted packets" in {
    test(new RtOperationSlotControl(widths)) { dut =>
      initialize(dut)
      reserve(dut, owner = 7, privateRequired = 0xf, globalRequired = 0x0)

      progress(
        dut,
        privateIssued = 0x3,
        privateReceived = 0x1,
        accessFault = true,
        faultClass = 0x2a
      )
      dut.io.canIssuePackets.expect(false.B)
      dut.io.promote.valid.expect(false.B)
      dut.io.status.privateIssuedMask.expect("b0011".U)
      dut.io.status.privateReceivedMask.expect("b0001".U)

      progress(dut, privateReceived = 0x2)
      dut.io.promote.valid.expect(true.B)
      dut.io.promote.bits.accessFault.expect(true.B)
      dut.io.promote.bits.faultClass.expect("h2a".U)

      dut.io.promote.ready.poke(true.B)
      dut.clock.step()
      dut.io.promote.ready.poke(false.B)
      dut.io.status.state.expect(RtOperationSlotState.FaultReady)
      dut.io.faultResult.valid.expect(true.B)
      dut.io.faultResult.bits.ownerRequestIndex.expect(7.U)
      dut.io.faultResult.bits.faultClass.expect("h2a".U)

      dut.io.faultResult.ready.poke(true.B)
      dut.clock.step()
      dut.io.status.state.expect(RtOperationSlotState.Free)
    }
  }

  "a fast-forward reservation cannot promote before owner commit" in {
    test(new RtOperationSlotControl(widths)) { dut =>
      initialize(dut)
      dut.io.ownerMayAdvance.poke(false.B)
      reserve(dut, owner = 9, privateRequired = 0, globalRequired = 0)

      dut.io.promote.valid.expect(false.B)
      dut.io.ownerMayAdvance.poke(true.B)
      dut.io.promote.valid.expect(true.B)
      dut.io.promote.bits.ownerRequestIndex.expect(9.U)
    }
  }
}
