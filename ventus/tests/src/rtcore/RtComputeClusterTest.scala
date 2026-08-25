/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chisel3.util.DecoupledIO
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtComputeClusterTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)

  private def initializeOperand(in: DecoupledIO[RtComputeOperand], target: UInt): Unit = {
    in.valid.poke(false.B)
    in.bits.requestControlIndex.poke(0.U)
    in.bits.control.hardwareWarpId.poke(0.U)
    in.bits.control.laneId.poke(0.U)
    in.bits.control.privateSlotAddress.poke(0.U)
    in.bits.control.phase.poke(RtRequestPhase.Executing)
    in.bits.control.target.poke(target)
    in.bits.control.stackControl.poke(0.U)
    in.bits.control.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    in.bits.privateData.poke(0.U)
    in.bits.globalData.poke(0.U)
    in.bits.auxiliaryData.poke(0.U)
    in.bits.selectedFrontierEntry.poke(0.U)
    in.bits.diagnosticOverride.poke(true.B)
    in.bits.resultKindCandidate.poke(0.U)
    in.bits.rawPayload.poke(0.U)
    in.bits.accessFault.poke(false.B)
    in.bits.faultClass.poke(0.U)
  }

  private def send(in: DecoupledIO[RtComputeOperand], owner: Int,
                   kind: Int): Unit = {
    in.bits.requestControlIndex.poke(owner.U)
    in.bits.resultKindCandidate.poke(kind.U)
    in.valid.poke(true.B)
    in.ready.expect(true.B)
  }

  "producer-local output holdings progress independently without a max-width arbiter" in {
    test(new RtComputeCluster(params, 1, 1, 1)) { dut =>
      initializeOperand(dut.io.nodeOperand, RtTarget.Node)
      initializeOperand(dut.io.primitiveOperand, RtTarget.Primitive)
      initializeOperand(dut.io.instanceOperand, RtTarget.Instance)
      dut.io.nodeResult.ready.poke(false.B)
      dut.io.primitiveResult.ready.poke(false.B)
      dut.io.instanceResult.ready.poke(false.B)

      send(dut.io.nodeOperand, 1, RtNodeResultKind.MultiChildValue)
      send(dut.io.primitiveOperand, 2, RtPrimitiveResultKind.AnyHitBoundaryValue)
      send(dut.io.instanceOperand, 3, RtInstanceResultKind.NoBlasWorkValue)
      dut.clock.step()
      dut.io.nodeOperand.valid.poke(false.B)
      dut.io.primitiveOperand.valid.poke(false.B)
      dut.io.instanceOperand.valid.poke(false.B)
      dut.clock.step()

      dut.io.nodeResult.valid.expect(true.B)
      dut.io.primitiveResult.valid.expect(true.B)
      dut.io.instanceResult.valid.expect(true.B)
      dut.io.nodeResult.bits.header.requestControlIndex.expect(1.U)
      dut.io.primitiveResult.bits.header.requestControlIndex.expect(2.U)
      dut.io.instanceResult.bits.header.requestControlIndex.expect(3.U)

      dut.io.primitiveResult.ready.poke(true.B)
      dut.clock.step()
      dut.io.nodeResult.valid.expect(true.B)
      dut.io.instanceResult.valid.expect(true.B)
    }
  }
}
