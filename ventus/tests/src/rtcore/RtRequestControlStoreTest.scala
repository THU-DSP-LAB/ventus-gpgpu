/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtRequestControlStoreTest extends AnyFreeSpec with ChiselScalatestTester {
  private val widths = RtV5BundleWidths.fromCounts(4, 8, 2, 2)
  private val params = RtRequestControlStoreParams(4, 1, widths)

  private def clearWrite(dut: RtRequestControlStore): Unit = {
    dut.io.write.valid.poke(false.B)
    for (bank <- 0 until dut.io.bankWrite.length) {
      dut.io.bankWrite(bank).valid.poke(false.B)
    }
  }

  private def pokeWriteDefaults(dut: RtRequestControlStore): Unit = {
    dut.io.write.bits.requestControlIndex.poke(0.U)
    dut.io.write.bits.control.hardwareWarpId.poke(0.U)
    dut.io.write.bits.control.laneId.poke(0.U)
    dut.io.write.bits.control.privateSlotAddress.poke(0.U)
    dut.io.write.bits.control.phase.poke(RtRequestPhase.Free)
    dut.io.write.bits.control.target.poke(RtTarget.Node)
    dut.io.write.bits.control.stackControl.poke(0.U)
    for (slot <- 0 until 6) {
      dut.io.write.bits.control.frontierSlotClass(slot).poke(RtTarget.Node)
    }
    dut.io.write.bits.commitStateWriteEnable.poke(false.B)
    dut.io.write.bits.commitState.privateAckPendingMask.poke(0.U)
    dut.io.write.bits.commitState.publicAckPendingMask.poke(0.U)
    dut.io.write.bits.commitState.transitionKind.poke(RtTransitionKind.NextTarget)
    dut.io.write.bits.commitState.compactResult.poke(0.U)
    dut.io.write.bits.commitState.faultClass.poke(0.U)
    dut.io.write.bits.commitState.boundaryEntryValid.poke(false.B)
    dut.io.write.bits.commitState.boundaryEntryIndex.poke(0.U)
    dut.io.write.bits.commitState.forwardSlotValid.poke(false.B)
    dut.io.write.bits.commitState.forwardSlotIndex.poke(0.U)
  }

  private def pokeBankWrite(
    dut: RtRequestControlStore,
    bank: Int,
    index: Int,
    target: Int
  ): Unit = {
    val write = dut.io.bankWrite(bank)
    write.valid.poke(true.B)
    write.bits.requestControlIndex.poke(index.U)
    write.bits.control.hardwareWarpId.poke(0.U)
    write.bits.control.laneId.poke(index.U)
    write.bits.control.privateSlotAddress.poke((0x1000 + index * 0x80).U)
    write.bits.control.phase.poke(RtRequestPhase.Ready)
    write.bits.control.target.poke(target.U)
    write.bits.control.stackControl.poke(1.U)
    for (slot <- 0 until 6) {
      write.bits.control.frontierSlotClass(slot).poke(RtTarget.Node)
    }
    write.bits.commitStateWriteEnable.poke(false.B)
    write.bits.commitState.privateAckPendingMask.poke(0.U)
    write.bits.commitState.publicAckPendingMask.poke(0.U)
    write.bits.commitState.transitionKind.poke(0.U)
    write.bits.commitState.compactResult.poke(0.U)
    write.bits.commitState.faultClass.poke(0.U)
    write.bits.commitState.boundaryEntryValid.poke(false.B)
    write.bits.commitState.boundaryEntryIndex.poke(0.U)
    write.bits.commitState.forwardSlotValid.poke(false.B)
    write.bits.commitState.forwardSlotIndex.poke(0.U)
  }

  private def writeControl(
    dut: RtRequestControlStore,
    index: Int,
    phase: Int,
    target: Int,
    commitState: Option[(Int, Int)] = None
  ): Unit = {
    dut.io.write.valid.poke(true.B)
    pokeWriteDefaults(dut)
    dut.io.write.bits.requestControlIndex.poke(index.U)
    dut.io.write.bits.control.hardwareWarpId.poke(1.U)
    dut.io.write.bits.control.laneId.poke(index.U)
    dut.io.write.bits.control.privateSlotAddress.poke((0x1000 + index * 0x80).U)
    dut.io.write.bits.control.phase.poke(phase.U)
    dut.io.write.bits.control.target.poke(target.U)
    commitState.foreach { case (compactResult, faultClass) =>
      dut.io.write.bits.commitStateWriteEnable.poke(true.B)
      dut.io.write.bits.commitState.compactResult.poke(compactResult.U)
      dut.io.write.bits.commitState.faultClass.poke(faultClass.U)
    }
    dut.clock.step()
    clearWrite(dut)
  }

  "control transitions atomically update target-ready projections" in {
    test(new RtRequestControlStore(params)) { dut =>
      dut.io.readIndex(0).poke(0.U)
      clearWrite(dut)
      dut.clock.step()

      dut.io.freeMask.expect("b1111".U)
      for (target <- 0 until 4) {
        dut.io.readyMask(target).expect(0.U)
      }

      writeControl(dut, 0, RtRequestPhase.ReadyValue, RtTarget.NodeValue)
      writeControl(dut, 1, RtRequestPhase.ReadyValue, RtTarget.PrimitiveValue)
      writeControl(dut, 2, RtRequestPhase.CommitWaitValue, RtTarget.NodeValue)

      dut.io.freeMask.expect("b1000".U)
      dut.io.bankFreeMask(0).expect(0.U)
      dut.io.bankFreeMask(1).expect(0.U)
      dut.io.bankFreeMask(2).expect(0.U)
      dut.io.bankFreeMask(3).expect(1.U)
      dut.io.readyMask(RtTarget.NodeValue).expect("b0001".U)
      dut.io.readyMask(RtTarget.PrimitiveValue).expect("b0010".U)
      dut.io.readyMask(RtTarget.InstanceValue).expect(0.U)
      dut.io.readyMask(RtTarget.FrontierControlValue).expect(0.U)
      dut.io.bankReadyMask(RtTarget.NodeValue)(0).expect(1.U)
      dut.io.bankReadyMask(RtTarget.PrimitiveValue)(1).expect(1.U)

      writeControl(dut, 0, RtRequestPhase.ReadyValue, RtTarget.InstanceValue)
      dut.io.readyMask(RtTarget.NodeValue).expect(0.U)
      dut.io.readyMask(RtTarget.InstanceValue).expect("b0001".U)

      writeControl(dut, 0, RtRequestPhase.OperandWaitValue, RtTarget.InstanceValue)
      dut.io.readyMask(RtTarget.InstanceValue).expect(0.U)
    }
  }

  "bank-local sidecars preserve row order and isolate bank updates" in {
    val bankedWidths = RtV5BundleWidths.fromCounts(8, 8, 2, 2)
    val bankedParams = RtRequestControlStoreParams(8, 2, bankedWidths, bankCount = 4)
    test(new RtRequestControlStore(bankedParams)) { dut =>
      dut.io.readIndex(0).poke(0.U)
      dut.io.readIndex(1).poke(4.U)
      clearWrite(dut)

      writeControl(dut, 0, RtRequestPhase.ReadyValue, RtTarget.NodeValue)
      writeControl(dut, 4, RtRequestPhase.ReadyValue, RtTarget.PrimitiveValue)
      writeControl(dut, 3, RtRequestPhase.ReadyValue, RtTarget.InstanceValue)

      dut.io.bankReadyMask(RtTarget.NodeValue)(0).expect("b01".U)
      dut.io.bankReadyMask(RtTarget.PrimitiveValue)(0).expect("b10".U)
      dut.io.bankReadyMask(RtTarget.InstanceValue)(3).expect("b01".U)
      dut.io.bankFreeMask(0).expect(0.U)
      dut.io.bankFreeMask(1).expect("b11".U)
      dut.io.bankFreeMask(2).expect("b11".U)
      dut.io.bankFreeMask(3).expect("b10".U)

      dut.io.controlRead(0).target.expect(RtTarget.Node)
      dut.io.controlRead(1).target.expect(RtTarget.Primitive)
      dut.io.readyMask(RtTarget.NodeValue).expect("h01".U)
      dut.io.readyMask(RtTarget.PrimitiveValue).expect("h10".U)
      dut.io.readyMask(RtTarget.InstanceValue).expect("h08".U)

      writeControl(dut, 4, RtRequestPhase.FreeValue, RtTarget.PrimitiveValue)
      dut.io.bankReadyMask(RtTarget.PrimitiveValue)(0).expect(0.U)
      dut.io.bankFreeMask(0).expect("b10".U)
      dut.io.controlRead(0).target.expect(RtTarget.Node)
    }
  }

  "different physical banks accept control transitions in the same cycle" in {
    val bankedWidths = RtV5BundleWidths.fromCounts(8, 8, 2, 2)
    val bankedParams = RtRequestControlStoreParams(8, 2, bankedWidths, bankCount = 4)
    test(new RtRequestControlStore(bankedParams)) { dut =>
      dut.io.readIndex(0).poke(0.U)
      dut.io.readIndex(1).poke(1.U)
      clearWrite(dut)
      pokeBankWrite(dut, bank = 0, index = 0, target = RtTarget.NodeValue)
      pokeBankWrite(dut, bank = 1, index = 1, target = RtTarget.PrimitiveValue)
      dut.clock.step()
      clearWrite(dut)

      dut.io.controlRead(0).target.expect(RtTarget.Node)
      dut.io.controlRead(1).target.expect(RtTarget.Primitive)
      dut.io.bankReadyMask(RtTarget.NodeValue)(0).expect("b01".U)
      dut.io.bankReadyMask(RtTarget.PrimitiveValue)(1).expect("b01".U)
      dut.io.freeMask.expect("hfc".U)
    }
  }

  "control and fixed-index commit state share the selected row" in {
    test(new RtRequestControlStore(params)) { dut =>
      dut.io.readIndex(0).poke(2.U)
      clearWrite(dut)

      writeControl(
        dut,
        index = 2,
        phase = RtRequestPhase.CommitWaitValue,
        target = RtTarget.PrimitiveValue,
        commitState = Some(0x12345678 -> 0x2a)
      )

      dut.io.controlRead(0).phase.expect(RtRequestPhase.CommitWait)
      dut.io.controlRead(0).target.expect(RtTarget.Primitive)
      dut.io.controlRead(0).laneId.expect(2.U)
      dut.io.commitStateRead(0).compactResult.expect("h12345678".U)
      dut.io.commitStateRead(0).faultClass.expect("h2a".U)

      writeControl(dut, 2, RtRequestPhase.BoundaryWaitValue, RtTarget.PrimitiveValue)
      dut.io.controlRead(0).phase.expect(RtRequestPhase.BoundaryWait)
      dut.io.commitStateRead(0).compactResult.expect("h12345678".U)
      dut.io.commitStateRead(0).faultClass.expect("h2a".U)
    }
  }

  "round-robin selection advances only after an accepted issue" in {
    test(new RtRoundRobinSelector(entryCount = 8, requestIndexBits = 3)) { dut =>
      dut.io.readyMask.poke("b00101010".U)
      dut.io.issue.ready.poke(false.B)
      dut.io.issue.valid.expect(true.B)
      dut.io.issue.bits.expect(1.U)
      dut.clock.step()

      dut.io.readyMask.poke("b00101011".U)
      dut.clock.step(2)
      dut.io.issue.bits.expect(1.U)

      dut.io.issue.ready.poke(true.B)
      dut.clock.step()
      dut.io.issue.bits.expect(3.U)
      dut.clock.step()
      dut.io.issue.bits.expect(5.U)
      dut.clock.step()
      dut.io.issue.bits.expect(0.U)

      dut.io.readyMask.poke(0.U)
      dut.io.issue.valid.expect(false.B)
    }
  }

  "single-entry round-robin configuration retains a one-bit index" in {
    test(new RtRoundRobinSelector(entryCount = 1, requestIndexBits = 1)) { dut =>
      dut.io.readyMask.poke(1.U)
      dut.io.issue.ready.poke(true.B)
      dut.io.issue.valid.expect(true.B)
      dut.io.issue.bits.expect(0.U)
      dut.clock.step(2)
      dut.io.issue.bits.expect(0.U)
    }
  }
}
