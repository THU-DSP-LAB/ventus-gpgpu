/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtComputeClusterTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)

  private def initialize(dut: RtComputeCluster): Unit = {
    for (producer <- 0 until 4) {
      dut.io.operand(producer).valid.poke(false.B)
      dut.io.operand(producer).bits.requestControlIndex.poke(0.U)
      dut.io.operand(producer).bits.resultKindCandidate.poke(0.U)
      dut.io.operand(producer).bits.rawPayload.poke(0.U)
      dut.io.operand(producer).bits.accessFault.poke(false.B)
      dut.io.operand(producer).bits.faultClass.poke(0.U)
      dut.io.operand(producer).bits.control.hardwareWarpId.poke(0.U)
      dut.io.operand(producer).bits.control.laneId.poke(0.U)
      dut.io.operand(producer).bits.control.privateSlotAddress.poke(0.U)
      dut.io.operand(producer).bits.control.phase.poke(RtRequestPhase.Executing)
      dut.io.operand(producer).bits.control.target.poke(producer.U)
      dut.io.operand(producer).bits.control.stackControl.poke(0.U)
      for (slot <- 0 until 6) {
        dut.io.operand(producer).bits.control.frontierSlotClass(slot).poke(RtTarget.Node)
      }
    }
    dut.io.simpleResult.ready.poke(false.B)
    dut.io.complexResult.ready.poke(false.B)
    dut.io.boundaryResult.ready.poke(false.B)
    dut.io.faultResult.ready.poke(false.B)
  }

  private def send(dut: RtComputeCluster, producer: Int, owner: Int, kind: Int): Unit = {
    dut.io.operand(producer).bits.requestControlIndex.poke(owner.U)
    dut.io.operand(producer).bits.resultKindCandidate.poke(kind.U)
    dut.io.operand(producer).valid.poke(true.B)
    dut.io.operand(producer).ready.expect(true.B)
    dut.clock.step()
    dut.io.operand(producer).valid.poke(false.B)
  }

  "typed results route by producer-qualified kind without losing owner under backpressure" in {
    test(new RtComputeCluster(params, 1, 1, 1, 1)) { dut =>
      initialize(dut)
      dut.clock.step()
      send(dut, producer = RtProducerKind.NodeValue, owner = 1,
        kind = RtNodeResultKind.MultiChildValue)
      dut.io.complexResult.valid.expect(true.B)
      dut.io.complexResult.bits.header.requestControlIndex.expect(1.U)
      dut.clock.step(2)
      dut.io.complexResult.bits.header.requestControlIndex.expect(1.U)
      dut.io.complexResult.ready.poke(true.B)
      dut.clock.step()
      dut.io.complexResult.ready.poke(false.B)

      send(dut, producer = RtProducerKind.PrimitiveValue, owner = 2,
        kind = RtPrimitiveResultKind.AnyHitBoundaryValue)
      dut.io.boundaryResult.valid.expect(true.B)
      dut.io.boundaryResult.bits.header.requestControlIndex.expect(2.U)
      dut.io.boundaryResult.ready.poke(true.B)
      dut.clock.step()
      dut.io.boundaryResult.ready.poke(false.B)

      send(dut, producer = RtProducerKind.InstanceValue, owner = 3,
        kind = RtInstanceResultKind.NoBlasWorkValue)
      dut.io.simpleResult.valid.expect(true.B)
      dut.io.simpleResult.bits.header.requestControlIndex.expect(3.U)
      dut.io.simpleResult.ready.poke(true.B)
      dut.clock.step()
      dut.io.simpleResult.ready.poke(false.B)

      send(dut, producer = RtProducerKind.StackValue, owner = 4,
        kind = RtStackResultKind.TerminalMissValue)
      dut.io.simpleResult.valid.expect(true.B)
      dut.io.simpleResult.bits.header.requestControlIndex.expect(4.U)
      dut.io.simpleResult.ready.poke(true.B)
      dut.clock.step()
    }
  }
}
