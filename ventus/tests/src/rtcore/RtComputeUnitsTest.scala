/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtComputeUnitsTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(
    requestEntryCount = 8,
    warpCount = 2,
    laneCount = 8,
    issueLanesPerBeat = 4,
    bankCount = 4,
    boundaryEntryCount = 2,
    forwardSlotCount = 2
  )

  private def initialize(dut: RtTypedComputeUnit): Unit = {
    dut.io.in.valid.poke(false.B)
    dut.io.in.bits.requestControlIndex.poke(0.U)
    dut.io.in.bits.control.hardwareWarpId.poke(0.U)
    dut.io.in.bits.control.laneId.poke(0.U)
    dut.io.in.bits.control.privateSlotAddress.poke(0.U)
    dut.io.in.bits.control.phase.poke(RtRequestPhase.Executing)
    dut.io.in.bits.control.target.poke(RtTarget.Node)
    dut.io.in.bits.control.stackControl.poke(0.U)
    for (slot <- 0 until 6) {
      dut.io.in.bits.control.frontierSlotClass(slot).poke(RtTarget.Node)
    }
    dut.io.in.bits.resultKindCandidate.poke(0.U)
    dut.io.in.bits.rawPayload.poke(0.U)
    dut.io.in.bits.accessFault.poke(false.B)
    dut.io.in.bits.faultClass.poke(0.U)
    dut.io.out.ready.poke(false.B)
  }

  private def exercise(
    dut: RtTypedComputeUnit,
    producer: Int,
    legalResult: Int
  ): Unit = {
    initialize(dut)
    dut.clock.step()
    dut.io.in.bits.requestControlIndex.poke(5.U)
    dut.io.in.bits.resultKindCandidate.poke(legalResult.U)
    dut.io.in.bits.rawPayload.poke("h123456789abcdef".U)
    dut.io.in.valid.poke(true.B)
    dut.io.in.ready.expect(true.B)
    dut.clock.step()
    dut.io.in.valid.poke(false.B)

    while (!dut.io.out.valid.peek().litToBoolean) {
      dut.clock.step()
    }
    dut.io.out.bits.header.requestControlIndex.expect(5.U)
    dut.io.out.bits.header.producerKind.expect(producer.U)
    dut.io.out.bits.header.resultKind.expect(legalResult.U)
    dut.io.out.bits.payload.expect("h123456789abcdef".U)
    dut.clock.step(2)
    dut.io.out.valid.expect(true.B)
    dut.io.out.bits.header.requestControlIndex.expect(5.U)
    dut.io.out.ready.poke(true.B)
    dut.clock.step()
    dut.io.out.valid.expect(false.B)
  }

  "Node unit preserves typed owner and output under backpressure" in {
    test(new RtNodeUnit(params, latency = 2)) { dut =>
      exercise(dut, RtProducerKind.NodeValue, RtNodeResultKind.MultiChildValue)
    }
  }

  "Primitive unit preserves typed owner and output under backpressure" in {
    test(new RtPrimitiveUnit(params, latency = 2)) { dut =>
      exercise(dut, RtProducerKind.PrimitiveValue,
        RtPrimitiveResultKind.AnyHitBoundaryValue)
    }
  }

  "Instance unit preserves typed owner and output under backpressure" in {
    test(new RtInstanceUnit(params, latency = 2)) { dut =>
      exercise(dut, RtProducerKind.InstanceValue, RtInstanceResultKind.EnterBlasValue)
    }
  }

  "Frontier unit converts access faults to a typed fault result" in {
    test(new RtFrontierUnit(params, latency = 1)) { dut =>
      initialize(dut)
      dut.io.in.bits.requestControlIndex.poke(3.U)
      dut.io.in.bits.resultKindCandidate.poke(RtStackResultKind.FrontierNextValue.U)
      dut.io.in.bits.accessFault.poke(true.B)
      dut.io.in.bits.faultClass.poke("h04".U)
      dut.io.in.valid.poke(true.B)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.header.producerKind.expect(RtProducerKind.Stack)
      dut.io.out.bits.header.resultKind.expect(RtResultKind.FaultValue.U)
      dut.io.out.bits.faultFacts.expect((BigInt(4) << 96).U)
    }
  }
}
