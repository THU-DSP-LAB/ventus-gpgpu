/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtTargetSchedulerSetTest extends AnyFreeSpec with ChiselScalatestTester {
  private val core = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)
  private val params = RtTargetSchedulerSetParams(core, 1, 1, 1, 1)

  "all four targets can propose independent owner transfers in one cycle" in {
    test(new RtTargetSchedulerSet(params)) { dut =>
      for (target <- 0 until 4) {
        for (bank <- 0 until core.bankCount)
          dut.io.bankReadyMask(target)(bank).poke(0.U)
        dut.io.bankReadyMask(target)(target).poke(1.U)
        dut.io.requestControl(target).hardwareWarpId.poke(0.U)
        dut.io.requestControl(target).laneId.poke(target.U)
        dut.io.requestControl(target).privateSlotAddress.poke((0x1000 + target * 0x80).U)
        dut.io.requestControl(target).phase.poke(RtRequestPhase.Ready)
        dut.io.requestControl(target).target.poke(target.U)
        dut.io.requestControl(target).stackControl.poke(
          (if (target == RtTarget.FrontierControlValue) 0 else 1).U)
        for (slot <- 0 until 6) {
          dut.io.requestControl(target).frontierSlotClass(slot).poke(RtTarget.Node)
        }
        dut.io.stateWrite(target).ready.poke(true.B)
      }
      Seq(dut.io.nodeProgress, dut.io.primitiveProgress,
        dut.io.instanceProgress, dut.io.frontierProgress).foreach { progress =>
        progress.valid.poke(false.B)
      }
      dut.io.nodeUnitIssue.ready.poke(false.B)
      dut.io.primitiveUnitIssue.ready.poke(false.B)
      dut.io.instanceUnitIssue.ready.poke(false.B)
      dut.io.frontierUnitIssue.ready.poke(false.B)
      dut.io.nodeFaultResult.ready.poke(false.B)
      dut.io.primitiveFaultResult.ready.poke(false.B)
      dut.io.instanceFaultResult.ready.poke(false.B)
      dut.io.frontierFaultResult.ready.poke(false.B)

      dut.io.stateWrite.foreach(_.valid.expect(false.B))
      dut.clock.step(2)
      for (target <- 0 until 4) {
        dut.io.requestReadIndex(target).expect(target.U)
        dut.io.stateWrite(target).valid.expect(true.B)
        dut.io.stateWrite(target).bits.requestControlIndex.expect(target.U)
        dut.io.stateWrite(target).bits.control.phase.expect(RtRequestPhase.OperandWait)
      }
      dut.clock.step()
    }
  }
}
