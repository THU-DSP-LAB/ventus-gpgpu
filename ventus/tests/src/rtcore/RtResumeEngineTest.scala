/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtResumeEngineTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)

  private def word(line: BigInt, offset: Int, value: BigInt): BigInt = {
    val mask = BigInt("ffffffff", 16) << (offset * 8)
    (line & ~mask) | ((value & BigInt("ffffffff", 16)) << (offset * 8))
  }

  private def initialize(dut: RtResumeEngine): Unit = {
    dut.io.request.valid.poke(false.B)
    dut.io.memoryRequest.ready.poke(true.B)
    dut.io.memoryResponse.valid.poke(false.B)
    dut.io.memoryResponse.bits.data.poke(0.U)
    dut.io.memoryResponse.bits.accessFault.poke(false.B)
    dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
    dut.io.memoryResponse.bits.fragmentValid.poke(0.U)
    dut.io.memoryResponse.bits.destinationKind.poke(0.U)
    dut.io.memoryResponse.bits.ownerRequestIndex.poke(0.U)
    dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
    dut.io.memoryRequest.ready.poke(true.B)
    dut.io.memoryResponse.valid.poke(false.B)
    dut.io.memoryResponse.bits.data.poke(0.U)
    dut.io.memoryResponse.bits.accessFault.poke(false.B)
    dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
    dut.io.memoryResponse.bits.fragmentValid.poke(0.U)
    dut.io.memoryResponse.bits.destinationKind.poke(0.U)
    dut.io.memoryResponse.bits.ownerRequestIndex.poke(0.U)
    dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
    dut.io.offer.ready.poke(false.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  private def issue(dut: RtResumeEngine, stackControl: BigInt): Unit = {
    dut.io.request.bits.requestControlIndex.poke(5.U)
    dut.io.request.bits.pdsAddress.poke("h2000".U)
    dut.io.request.bits.control.hardwareWarpId.poke(1.U)
    dut.io.request.bits.control.laneId.poke(3.U)
    dut.io.request.bits.control.privateSlotAddress.poke("h1180".U)
    dut.io.request.bits.control.phase.poke(RtRequestPhase.PausedForSoftware)
    dut.io.request.bits.control.target.poke(RtTarget.Primitive)
    dut.io.request.bits.control.stackControl.poke(stackControl.U)
    dut.io.request.bits.control.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    dut.io.request.bits.control.frontierSlotClass(2).poke(RtTarget.Instance)
    dut.io.request.valid.poke(true.B)
    dut.io.request.ready.expect(true.B)
    dut.clock.step()
    dut.io.request.valid.poke(false.B)
  }

  private def respondPrivate(dut: RtResumeEngine, data: BigInt,
                             accessFault: Boolean = false): Unit = {
    dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(0.U)
    dut.io.memoryRequest.bits.blockAddress.expect("h1180".U)
    dut.io.memoryRequest.bits.fragmentValid.expect("b0010".U)
    dut.io.memoryRequest.bits.destinationKind.expect(RtMemDestinationKind.Resume)
    dut.clock.step()
    dut.io.memoryResponse.bits.data.poke(data.U)
    dut.io.memoryResponse.bits.accessFault.poke(accessFault.B)
    dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
    dut.io.memoryResponse.bits.fragmentValid.poke("b0010".U)
    dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Resume)
    dut.io.memoryResponse.bits.ownerRequestIndex.poke(5.U)
    dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
    dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
      dut.io.memoryResponse.valid.poke(true.B)
    dut.io.memoryResponse.ready.expect(true.B)
    dut.clock.step()
    dut.io.memoryResponse.valid.poke(false.B)
  }

  private def respondGlobal(dut: RtResumeEngine, index: Int, data: BigInt): Unit = {
    dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(1.U)
    val fragment = if (index == 0) 8 else 4
    dut.io.memoryRequest.bits.blockAddress.expect(
      (if (index == 0) "h2000".U else "h2080".U))
    dut.io.memoryRequest.bits.fragmentValid.expect(fragment.U)
    dut.io.memoryRequest.bits.destinationIndex.expect(index.U)
    dut.clock.step()
    dut.io.memoryResponse.bits.data.poke(data.U)
    dut.io.memoryResponse.bits.accessFault.poke(false.B)
    dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
    dut.io.memoryResponse.bits.fragmentValid.poke(fragment.U)
    dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Resume)
    dut.io.memoryResponse.bits.ownerRequestIndex.poke(5.U)
    dut.io.memoryResponse.bits.destinationIndex.poke(index.U)
    dut.io.memoryResponse.bits.operandRole.poke(
      if (index == 0) RtMemOperandRole.ResumeS3 else RtMemOperandRole.ResumeS6)
      dut.io.memoryResponse.valid.poke(true.B)
    dut.io.memoryResponse.ready.expect(true.B)
    dut.clock.step()
    dut.io.memoryResponse.valid.poke(false.B)
  }

  private def acquire(dut: RtResumeEngine, effect: Int, returnedT: BigInt,
                      formalCommitted: Boolean, hot: BigInt): Unit = {
    respondPrivate(dut, word(0, 0x3c, hot))
    var s3 = word(0, 0x60, effect)
    s3 = word(s3, 0x64, returnedT)
    respondGlobal(dut, 0, s3)
    var s6 = word(0, 0x40, returnedT)
    s6 = word(s6, 0x58, if (formalCommitted) BigInt(1) << 25 else 0)
    respondGlobal(dut, 1, s6)
    // Callback decoding is materialized in a dedicated output register before
    // the offer is exposed to Result Commit.
    dut.io.offer.valid.expect(false.B)
    dut.clock.step()
    dut.io.offer.valid.expect(true.B)
  }

  private def offerSnapshot(dut: RtResumeEngine): Seq[BigInt] = {
    val offer = dut.io.offer.bits
    Seq(
      offer.header.requestControlIndex.peek().litValue,
      offer.header.producerKind.peek().litValue,
      offer.header.resultKind.peek().litValue,
      offer.header.transitionKind.peek().litValue,
      offer.header.stackControlNext.peek().litValue,
      offer.header.slotClassUpdateMask.peek().litValue,
      offer.header.readyTargetNext.peek().litValue,
      offer.header.privateUpdateKind.peek().litValue,
      if (offer.header.boundaryFactsValid.peek().litToBoolean) BigInt(1) else BigInt(0)
    ) ++ offer.header.slotClassUpdateData.map(_.peek().litValue) ++ Seq(
      offer.privateDelta.fragmentValid.peek().litValue,
      offer.privateDelta.byteMask.peek().litValue,
      offer.privateDelta.data.peek().litValue,
      offer.boundaryProjection.kind.peek().litValue,
      offer.boundaryProjection.primitive.hitTBits.peek().litValue,
      offer.boundaryProjection.primitive.baryUBits.peek().litValue,
      offer.boundaryProjection.primitive.baryVBits.peek().litValue,
      offer.boundaryProjection.primitive.instanceMetadataRef.peek().litValue,
      offer.boundaryProjection.primitive.primitiveRef.peek().litValue,
      offer.boundaryProjection.primitive.instanceSbtContribution.peek().litValue,
      offer.boundaryProjection.primitive.geometryIndex.peek().litValue,
      offer.boundaryProjection.primitive.primitiveIndex.peek().litValue,
      offer.boundaryProjection.primitive.instanceIndex.peek().litValue,
      offer.boundaryProjection.primitive.instanceCustomIndex.peek().litValue,
      offer.boundaryProjection.primitive.hitKind.peek().litValue,
      offer.boundaryProjection.primitive.policyFlags.peek().litValue,
      offer.boundaryProjection.primitive.boundaryRayTmaxBits.peek().litValue,
      offer.boundaryProjection.faultProducerKind.peek().litValue,
      offer.boundaryProjection.faultResultKind.peek().litValue,
      offer.boundaryProjection.faultClass.peek().litValue,
      offer.boundaryProjection.faultOffendingReference.peek().litValue,
      offer.boundaryProjection.faultDetail.peek().litValue,
      offer.compactResult.peek().litValue,
      offer.faultClass.peek().litValue
    )
  }

  "accepted callback updates hot tmax and continues at the remaining frontier" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      // count=1, top=2, current-entry-valid, current slot=3
      issue(dut, 1 | (2 << 3) | (1 << 9) | (3 << 10))
      acquire(dut, effect = 1, returnedT = BigInt("40a00000", 16),
        formalCommitted = true, hot = BigInt("0000c055", 16))

      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.NextTarget)
      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.FrontierNextValue.U)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Instance)
      dut.io.offer.bits.header.privateUpdateKind.expect(
        RtPrivateUpdateKind.PrimitiveCommitState)
      dut.io.offer.bits.privateDelta.fragmentValid.expect("b0010".U)
      val stack = dut.io.offer.bits.header.stackControlNext.peek().litValue
      assert((stack & (BigInt(1) << 9)) == 0)
      assert(((stack >> 0) & 7) == 1)
      assert(((dut.io.offer.bits.privateDelta.data.peek().litValue >> (0x34 * 8)) &
        BigInt("ffffffff", 16)) == BigInt("40a00000", 16))
      assert(((dut.io.offer.bits.privateDelta.data.peek().litValue >> (0x3c * 8)) &
        BigInt("ffffffff", 16)) == BigInt("0000c155", 16))
    }
  }

  "ignored callback consumes the current entry and preserves an older miss" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      issue(dut, (1 << 9) | (3 << 10))
      acquire(dut, effect = 0, returnedT = 0, formalCommitted = false, hot = 0)
      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.TerminalMissValue.U)
      dut.io.offer.bits.compactResult.expect(RtCompactResult(RtCompactResult.MissReason))
      dut.io.offer.bits.privateDelta.fragmentValid.expect(0.U)
    }
  }

  "terminate-after-commit normalizes frontier and returns closest hit" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      issue(dut, 1 | (2 << 3) | (1 << 9) | (3 << 10))
      acquire(dut, effect = 3, returnedT = BigInt("40a00000", 16),
        formalCommitted = true, hot = 0)
      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.TerminalHitValue.U)
      dut.io.offer.bits.header.stackControlNext.expect(0.U)
      dut.io.offer.bits.compactResult.expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
    }
  }

  "terminate without commit fails closed through the typed fault boundary" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      issue(dut, (1 << 9) | (3 << 10))
      acquire(dut, effect = 2, returnedT = 0, formalCommitted = false, hot = 0)
      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Fault)
      dut.io.offer.bits.header.resultKind.expect(RtResultKind.FaultValue.U)
      dut.io.offer.bits.header.boundaryFactsValid.expect(true.B)
      dut.io.offer.bits.boundaryProjection.kind.expect(RtBoundaryProjectionKind.Fault)
      dut.io.offer.bits.boundaryProjection.faultClass.expect(7.U)
      dut.io.offer.bits.boundaryProjection.faultDetail.expect(2.U)
    }
  }

  "materialized offer remains stable while Result Commit is backpressured" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      issue(dut, 1 | (2 << 3) | (1 << 9) | (3 << 10))
      acquire(dut, effect = 1, returnedT = BigInt("40a00000", 16),
        formalCommitted = true, hot = BigInt("0000c055", 16))

      val heldOffer = offerSnapshot(dut)
      for (cycle <- 0 until 3) {
        dut.io.offer.valid.expect(true.B)
        assert(offerSnapshot(dut) == heldOffer,
          s"registered Resume offer changed under backpressure at cycle $cycle")
        dut.clock.step()
      }
      dut.io.offer.ready.poke(true.B)
      dut.io.offer.valid.expect(true.B)
      dut.clock.step()
      dut.io.offer.valid.expect(false.B)
    }
  }
}
