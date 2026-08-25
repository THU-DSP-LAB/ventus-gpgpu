/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtTransitionAdapterTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)

  private def stack(count: Int, top: Int = 0,
                    currentValid: Boolean = false, currentSlot: Int = 0): BigInt =
    BigInt(count) | (BigInt(top) << 3) |
      (if (currentValid) BigInt(1) << 9 else BigInt(0)) |
      (BigInt(currentSlot) << 10)

  private def initializeContext(context: RtResultRouteContext): Unit = {
    context.hardwareWarpId.poke(1.U)
    context.laneId.poke(2.U)
    context.postPopStackControl.poke(0.U)
    context.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    context.selectedFrontierEntry.poke(0.U)
    context.hotControlSnapshot.poke(0.U)
  }

  "Node Simple Adapter reuses the popped slot without entering Stack" in {
    test(new RtNodeSimpleAdapter(params)) { dut =>
      dut.io.result.valid.poke(false.B)
      dut.io.result.bits.header.requestControlIndex.poke(3.U)
      dut.io.result.bits.header.producerKind.poke(RtProducerKind.Node)
      dut.io.result.bits.header.resultKind.poke(RtNodeResultKind.SingleChildValue.U)
      initializeContext(dut.io.result.bits.context)
      dut.io.result.bits.context.postPopStackControl.poke(
        stack(0, currentValid = true, currentSlot = 2).U)
      dut.io.result.bits.context.selectedFrontierEntry.poke("h81".U)
      dut.io.result.bits.frontierSnapshot.poke(0.U)
      dut.io.result.bits.recoveryFacts.parentNodeRef.poke("hffffffff".U)
      dut.io.result.bits.recoveryFacts.parentChildAnchor.poke(0.U)
      dut.io.result.bits.recoveryFacts.root.poke(true.B)
      dut.io.result.bits.recoveryFacts.metadataValid.poke(true.B)
      dut.io.result.bits.payload.childCount.poke(1.U)
      dut.io.result.bits.payload.childValidMask.poke(1.U)
      dut.io.result.bits.payload.reservedZero.poke(false.B)
      dut.io.result.bits.payload.reservedZeroTail.poke(0.U)
      dut.io.result.bits.payload.child.foreach { child =>
        child.childRef.poke(0.U)
        child.nearTBits.poke(0.U)
        child.childKind.poke(RtTarget.Node)
        child.domain.poke(false.B)
        child.childSlot.poke(0.U)
      }
      dut.io.result.bits.payload.child(0).childRef.poke("h102".U)
      dut.io.result.bits.payload.child(0).childKind.poke(RtTarget.Primitive)
      dut.io.result.bits.faultFacts.poke(0.U)
      dut.io.pdsAddress.poke("h2000".U)
      dut.io.offer.ready.poke(false.B)
      dut.io.result.valid.poke(true.B)

      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Primitive)
      dut.io.offer.bits.header.stackControlNext.expect(
        stack(1, top = 2, currentSlot = 2).U)
      dut.io.offer.bits.header.slotClassUpdateMask.expect("b000100".U)
      dut.io.offer.bits.header.privateUpdateKind.expect(RtPrivateUpdateKind.FrontierDelta)
      dut.clock.step(2)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Primitive)
      dut.io.offer.ready.poke(true.B)
      dut.clock.step()
    }
  }

  "Primitive Simple Adapter formats an any-hit boundary" in {
    test(new RtPrimitiveSimpleAdapter(params)) { dut =>
      dut.io.result.valid.poke(false.B)
      dut.io.result.bits.header.requestControlIndex.poke(2.U)
      dut.io.result.bits.header.producerKind.poke(RtProducerKind.Primitive)
      dut.io.result.bits.header.resultKind.poke(
        RtPrimitiveResultKind.AnyHitBoundaryValue.U)
      initializeContext(dut.io.result.bits.context)
      dut.io.result.bits.payload.hitTBits.poke(0.U)
      dut.io.result.bits.payload.baryUBits.poke(0.U)
      dut.io.result.bits.payload.baryVBits.poke(0.U)
      dut.io.result.bits.payload.instanceMetadataRef.poke(0.U)
      dut.io.result.bits.payload.primitiveRef.poke(0.U)
      dut.io.result.bits.payload.instanceSbtContribution.poke(0.U)
      dut.io.result.bits.payload.geometryIndex.poke(0.U)
      dut.io.result.bits.payload.primitiveIndex.poke(0.U)
      dut.io.result.bits.payload.instanceIndex.poke(0.U)
      dut.io.result.bits.payload.instanceCustomIndex.poke(0.U)
      dut.io.result.bits.payload.hitKind.poke(0.U)
      dut.io.result.bits.payload.policyFlags.poke(0.U)
      dut.io.result.bits.payload.boundaryRayTmaxBits.poke(0.U)
      dut.io.result.bits.payload.hitTBits.poke("h40000000".U)
      dut.io.result.bits.faultFacts.poke(0.U)
      dut.io.pdsAddress.poke("h2000".U)
      dut.io.offer.ready.poke(true.B)
      dut.io.result.valid.poke(true.B)

      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Boundary)
      dut.io.offer.bits.header.boundaryFactsValid.expect(true.B)
      dut.io.offer.bits.boundaryProjection.kind.expect(
        RtBoundaryProjectionKind.TriangleCandidate)
      dut.io.offer.bits.boundaryProjection.pdsBaseAddress.expect("h2000".U)
      dut.io.offer.bits.compactResult.expect(
        RtCompactResult(RtCompactResult.AnyHitRequiredReason))
    }
  }

  "Node no-child terminates only after ordinary and recovery work drain" in {
    test(new RtNodeSimpleAdapter(params)) { dut =>
      dut.io.result.valid.poke(false.B)
      dut.io.result.bits.header.requestControlIndex.poke(1.U)
      dut.io.result.bits.header.producerKind.poke(RtProducerKind.Node)
      dut.io.result.bits.header.resultKind.poke(RtNodeResultKind.NoChildValue.U)
      initializeContext(dut.io.result.bits.context)
      dut.io.result.bits.context.postPopStackControl.poke(
        stack(0, currentValid = true, currentSlot = 4).U)
      dut.io.result.bits.context.selectedFrontierEntry.poke("h81".U)
      dut.io.result.bits.frontierSnapshot.poke(0.U)
      dut.io.result.bits.recoveryFacts.parentNodeRef.poke("hffffffff".U)
      dut.io.result.bits.recoveryFacts.parentChildAnchor.poke(0.U)
      dut.io.result.bits.recoveryFacts.root.poke(true.B)
      dut.io.result.bits.recoveryFacts.metadataValid.poke(true.B)
      dut.io.result.bits.payload.childCount.poke(0.U)
      dut.io.result.bits.payload.childValidMask.poke(0.U)
      dut.io.result.bits.payload.reservedZero.poke(false.B)
      dut.io.result.bits.payload.reservedZeroTail.poke(0.U)
      dut.io.result.bits.payload.child.foreach { child =>
        child.childRef.poke(0.U)
        child.nearTBits.poke(0.U)
        child.childKind.poke(RtTarget.Node)
        child.domain.poke(false.B)
        child.childSlot.poke(0.U)
      }
      dut.io.result.bits.faultFacts.poke(0.U)
      dut.io.pdsAddress.poke("h2000".U)
      dut.io.offer.ready.poke(true.B)
      dut.io.result.valid.poke(true.B)

      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.stackControlNext.expect(
        stack(0, currentSlot = 4).U)
      dut.io.offer.bits.header.privateUpdateKind.expect(RtPrivateUpdateKind.None)
      dut.io.offer.bits.compactResult.expect(RtCompactResult(RtCompactResult.MissReason))
    }
  }

  "Node no-child materializes the required TLAS parent before continuing" in {
    test(new RtNodeSimpleAdapter(params)) { dut =>
      dut.io.result.valid.poke(false.B)
      dut.io.result.bits.header.requestControlIndex.poke(1.U)
      dut.io.result.bits.header.producerKind.poke(RtProducerKind.Node)
      dut.io.result.bits.header.resultKind.poke(RtNodeResultKind.NoChildValue.U)
      initializeContext(dut.io.result.bits.context)
      dut.io.result.bits.context.postPopStackControl.poke(
        (stack(0, currentValid = true, currentSlot = 3) | (BigInt(1) << 7)).U)
      dut.io.result.bits.context.selectedFrontierEntry.poke("h181".U)
      dut.io.result.bits.frontierSnapshot.poke(0.U)
      dut.io.result.bits.recoveryFacts.parentNodeRef.poke("h101".U)
      dut.io.result.bits.recoveryFacts.parentChildAnchor.poke(2.U)
      dut.io.result.bits.recoveryFacts.root.poke(false.B)
      dut.io.result.bits.recoveryFacts.metadataValid.poke(true.B)
      dut.io.result.bits.payload.childCount.poke(0.U)
      dut.io.result.bits.payload.childValidMask.poke(0.U)
      dut.io.result.bits.payload.reservedZero.poke(false.B)
      dut.io.result.bits.payload.reservedZeroTail.poke(0.U)
      dut.io.result.bits.payload.child.foreach { child =>
        child.childRef.poke(0.U)
        child.nearTBits.poke(0.U)
        child.childKind.poke(RtTarget.Node)
        child.domain.poke(false.B)
        child.childSlot.poke(0.U)
      }
      dut.io.result.bits.faultFacts.poke(0.U)
      dut.io.pdsAddress.poke("h2000".U)
      dut.io.offer.ready.poke(true.B)
      dut.io.result.valid.poke(true.B)

      val expectedParent = BigInt("101", 16) |
        (BigInt(RtFrontierEntryKind.ParentResumeValue) << 32) |
        (BigInt(2) << 35) | (BigInt(1) << 37)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.NextTarget)
      dut.io.offer.bits.header.stackControlNext.expect(
        (stack(1, top = 3, currentSlot = 3) | (BigInt(1) << 7)).U)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.FrontierControl)
      dut.io.offer.bits.header.privateUpdateKind.expect(RtPrivateUpdateKind.FrontierDelta)
      dut.io.offer.bits.header.slotClassUpdateMask.expect("b001000".U)
      val written = (dut.io.offer.bits.privateDelta.data.peek().litValue >> (3 * 64)) &
        ((BigInt(1) << 64) - 1)
      assert(written == expectedParent)
    }
  }

  "Primitive opaque commit publishes formal committed data and hot tmax" in {
    test(new RtPrimitiveSimpleAdapter(params)) { dut =>
      dut.io.result.valid.poke(false.B)
      dut.io.result.bits.header.requestControlIndex.poke(2.U)
      dut.io.result.bits.header.producerKind.poke(RtProducerKind.Primitive)
      dut.io.result.bits.header.resultKind.poke(RtPrimitiveResultKind.OpaqueCommitValue.U)
      initializeContext(dut.io.result.bits.context)
      dut.io.result.bits.context.postPopStackControl.poke(
        stack(0, currentValid = true, currentSlot = 1).U)
      dut.io.result.bits.payload.hitTBits.poke("h40a00000".U)
      dut.io.result.bits.payload.baryUBits.poke("h3e800000".U)
      dut.io.result.bits.payload.baryVBits.poke("h3e800000".U)
      dut.io.result.bits.payload.instanceMetadataRef.poke("h80000080".U)
      dut.io.result.bits.payload.primitiveRef.poke("h81000050".U)
      dut.io.result.bits.payload.instanceSbtContribution.poke(4.U)
      dut.io.result.bits.payload.geometryIndex.poke(5.U)
      dut.io.result.bits.payload.primitiveIndex.poke(188.U)
      dut.io.result.bits.payload.instanceIndex.poke(55.U)
      dut.io.result.bits.payload.instanceCustomIndex.poke(7.U)
      dut.io.result.bits.payload.hitKind.poke("hfe".U)
      dut.io.result.bits.payload.policyFlags.poke(0.U)
      dut.io.result.bits.payload.boundaryRayTmaxBits.poke(0.U)
      dut.io.result.bits.faultFacts.poke(0.U)
      dut.io.pdsAddress.poke("h3000".U)
      dut.io.offer.ready.poke(true.B)
      dut.io.result.valid.poke(true.B)

      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.privateUpdateKind.expect(
        RtPrivateUpdateKind.PrimitiveCommitState)
      dut.io.offer.bits.privateDelta.fragmentValid.expect("b0010".U)
      val privateData = dut.io.offer.bits.privateDelta.data.peek().litValue
      assert(((privateData >> (0x34 * 8)) & 0xffffffffL) == BigInt("40a00000", 16))
      assert(((privateData >> (0x3c * 8 + 8)) & 1) == 1)
      dut.io.offer.bits.boundaryProjection.kind.expect(
        RtBoundaryProjectionKind.CommittedTriangle)
      dut.io.offer.bits.boundaryProjection.pdsBaseAddress.expect("h3000".U)
      dut.io.offer.bits.compactResult.expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
    }
  }

  "Primitive terminate-on-first-hit discards deferred work only after staging the hit" in {
    test(new RtPrimitiveSimpleAdapter(params)) { dut =>
      dut.io.result.valid.poke(false.B)
      dut.io.result.bits.header.requestControlIndex.poke(2.U)
      dut.io.result.bits.header.producerKind.poke(RtProducerKind.Primitive)
      dut.io.result.bits.header.resultKind.poke(
        RtPrimitiveResultKind.OpaqueCommitTerminateValue.U)
      initializeContext(dut.io.result.bits.context)
      dut.io.result.bits.context.postPopStackControl.poke(stack(2, top = 4).U)
      dut.io.result.bits.payload.hitTBits.poke("h3f800000".U)
      dut.io.result.bits.payload.baryUBits.poke(0.U)
      dut.io.result.bits.payload.baryVBits.poke(0.U)
      dut.io.result.bits.payload.instanceMetadataRef.poke(0.U)
      dut.io.result.bits.payload.primitiveRef.poke(0.U)
      dut.io.result.bits.payload.instanceSbtContribution.poke(0.U)
      dut.io.result.bits.payload.geometryIndex.poke(0.U)
      dut.io.result.bits.payload.primitiveIndex.poke(0.U)
      dut.io.result.bits.payload.instanceIndex.poke(0.U)
      dut.io.result.bits.payload.instanceCustomIndex.poke(0.U)
      dut.io.result.bits.payload.hitKind.poke(0.U)
      dut.io.result.bits.payload.policyFlags.poke(0.U)
      dut.io.result.bits.payload.boundaryRayTmaxBits.poke(0.U)
      dut.io.result.bits.faultFacts.poke(0.U)
      dut.io.pdsAddress.poke("h3000".U)
      dut.io.offer.ready.poke(true.B)
      dut.io.result.valid.poke(true.B)

      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.stackControlNext.expect(0.U)
      dut.io.offer.bits.header.privateUpdateKind.expect(
        RtPrivateUpdateKind.PrimitiveCommitState)
      dut.io.offer.bits.boundaryProjection.kind.expect(
        RtBoundaryProjectionKind.CommittedTriangle)
    }
  }

  "Instance no-work follows the same drained terminal rule" in {
    test(new RtInstanceSimpleAdapter(params)) { dut =>
      dut.io.result.valid.poke(false.B)
      dut.io.result.bits.header.requestControlIndex.poke(3.U)
      dut.io.result.bits.header.producerKind.poke(RtProducerKind.Instance)
      dut.io.result.bits.header.resultKind.poke(RtInstanceResultKind.NoBlasWorkValue.U)
      initializeContext(dut.io.result.bits.context)
      dut.io.result.bits.context.postPopStackControl.poke(
        stack(0, currentValid = true, currentSlot = 5).U)
      dut.io.result.bits.context.hotControlSnapshot.poke((BigInt(1) << 8).U)
      dut.io.result.bits.payload.poke(0.U)
      dut.io.result.bits.faultFacts.poke(0.U)
      dut.io.pdsAddress.poke("h4000".U)
      dut.io.offer.ready.poke(true.B)
      dut.io.result.valid.poke(true.B)

      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.stackControlNext.expect(
        stack(0, currentSlot = 5).U)
      dut.io.offer.bits.compactResult.expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
    }
  }

  "FRONTIER_CONTROL enters the shared Stack FSM and routes the stored entry" in {
    test(new RtComplexStackUnit(params, ingressDepth = 2)) { dut =>
      dut.io.nodeResult.valid.poke(false.B)
      dut.io.nodePdsAddress.poke(0.U)
      dut.io.instanceResult.valid.poke(false.B)
      dut.io.instancePdsAddress.poke(0.U)
      dut.io.frontierOperation.valid.poke(false.B)
      dut.io.frontierOperation.bits.requestControlIndex.poke(4.U)
      dut.io.frontierOperation.bits.control.hardwareWarpId.poke(1.U)
      dut.io.frontierOperation.bits.control.laneId.poke(2.U)
      dut.io.frontierOperation.bits.control.privateSlotAddress.poke("h1000".U)
      dut.io.frontierOperation.bits.control.phase.poke(RtRequestPhase.Executing)
      dut.io.frontierOperation.bits.control.target.poke(RtTarget.FrontierControl)
      dut.io.frontierOperation.bits.control.stackControl.poke(stack(1, top = 2).U)
      dut.io.frontierOperation.bits.control.frontierSlotClass.foreach(_.poke(RtTarget.Node))
      dut.io.frontierOperation.bits.privateData.poke(0.U)
      dut.io.frontierOperation.bits.globalData.poke(0.U)
      dut.io.frontierOperation.bits.auxiliaryData.poke(0.U)
      dut.io.frontierOperation.bits.selectedFrontierEntry.poke("h102".U)
      dut.io.frontierOperation.bits.diagnosticOverride.poke(false.B)
      dut.io.frontierOperation.bits.resultKindCandidate.poke(0.U)
      dut.io.frontierOperation.bits.rawPayload.poke(0.U)
      dut.io.frontierOperation.bits.accessFault.poke(false.B)
      dut.io.frontierOperation.bits.faultClass.poke(0.U)
      dut.io.frontierPdsAddress.poke("h3000".U)
      dut.io.offer.ready.poke(false.B)

      dut.io.frontierOperation.valid.poke(true.B)
      dut.io.frontierOperation.ready.expect(true.B)
      dut.clock.step()
      dut.io.frontierOperation.valid.poke(false.B)
      var cycles = 0
      while (!dut.io.offer.valid.peek().litToBoolean && cycles < 10) {
        dut.clock.step()
        cycles += 1
      }
      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.producerKind.expect(RtProducerKind.Stack)
      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.FrontierNextValue.U)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Primitive)
      dut.clock.step(2)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Primitive)
      dut.io.offer.ready.poke(true.B)
      dut.clock.step()
    }
  }
}
