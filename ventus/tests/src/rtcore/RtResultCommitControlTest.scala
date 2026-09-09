/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtResultCommitControlTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    commitEntryCount = 2, boundaryEntryCount = 2, forwardSlotCount = 2)

  private def awaitSignal(dut: RtResultCommitControl, signal: Bool): Unit = {
    var cycles = 0
    while (!signal.peek().litToBoolean && cycles < 12) {
      dut.clock.step()
      cycles += 1
    }
    signal.expect(true.B)
  }

  private def pokeControl(dut: RtResultCommitControl, phase: UInt): Unit = {
    dut.io.controlRead.hardwareWarpId.poke(1.U)
    dut.io.controlRead.laneId.poke(3.U)
    dut.io.controlRead.privateSlotAddress.poke("h1180".U)
    dut.io.controlRead.phase.poke(phase)
    dut.io.controlRead.target.poke(RtTarget.Node)
    dut.io.controlRead.stackControl.poke(1.U)
    dut.io.controlRead.frontierSlotClass.foreach(_.poke(RtTarget.Node))
  }

  private def pokeCommitState(
    dut: RtResultCommitControl,
    transition: UInt,
    privateMask: Int = 0,
    publicMask: Int = 0,
    boundaryValid: Boolean = false,
    boundaryIndex: Int = 0,
    compact: Int = 0x12
  ): Unit = {
    dut.io.commitStateRead.privateAckPendingMask.poke(privateMask.U)
    dut.io.commitStateRead.publicAckPendingMask.poke(publicMask.U)
    dut.io.commitStateRead.transitionKind.poke(transition)
    dut.io.commitStateRead.compactResult.poke(compact.U)
    dut.io.commitStateRead.faultClass.poke(0.U)
    dut.io.commitStateRead.boundaryEntryValid.poke(boundaryValid.B)
    dut.io.commitStateRead.boundaryEntryIndex.poke(boundaryIndex.U)
    dut.io.commitStateRead.forwardSlotValid.poke(false.B)
    dut.io.commitStateRead.forwardSlotIndex.poke(0.U)
  }

  private def initialize(dut: RtResultCommitControl): Unit = {
    for (index <- 0 until 8) {
      dut.io.offer(index).valid.poke(false.B)
    }
    dut.io.resumeOffer.valid.poke(false.B)
    pokeControl(dut, RtRequestPhase.Executing)
    pokeCommitState(dut, RtTransitionKind.NextTarget)
    dut.io.pdsRead.valid.poke(true.B)
    dut.io.pdsRead.bits.poke("h8000".U)
    dut.io.controlWrite.ready.poke(true.B)
    dut.io.privatePublication.ready.poke(false.B)
    dut.io.boundaryPublication.ready.poke(false.B)
    dut.io.privateAck.valid.poke(false.B)
    dut.io.privateAck.bits.ownerRequestIndex.poke(0.U)
    dut.io.privateAck.bits.fragmentMask.poke(0.U)
    dut.io.boundaryAck.valid.poke(false.B)
    dut.io.boundaryAck.bits.ownerRequestIndex.poke(0.U)
    dut.io.boundaryAck.bits.sectorMask.poke(0.U)
    dut.io.completion.ready.poke(true.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  private def pokeOfferBits(
    offer: RtTransitionOffer,
    transition: UInt,
    boundary: Boolean = false,
    owner: Int = 5,
    privateMask: Int = 0
  ): Unit = {
    offer.header.requestControlIndex.poke(owner.U)
    offer.header.producerKind.poke(
      (if (boundary) RtProducerKind.Primitive else RtProducerKind.Node))
    offer.header.resultKind.poke(
      (if (boundary) RtPrimitiveResultKind.AnyHitBoundaryValue.U
       else RtNodeResultKind.NoChildValue.U))
    offer.header.transitionKind.poke(transition)
    offer.header.stackControlNext.poke(1.U)
    offer.header.slotClassUpdateMask.poke(0.U)
    offer.header.slotClassUpdateData.foreach(_.poke(RtTarget.Node))
    offer.header.readyTargetNext.poke(RtTarget.Node)
    offer.header.privateUpdateKind.poke(RtPrivateUpdateKind.None)
    offer.header.boundaryFactsValid.poke(boundary.B)
    offer.privateDelta.fragmentValid.poke(privateMask.U)
    offer.privateDelta.byteMask.poke(0.U)
    offer.privateDelta.data.poke(0.U)
    offer.boundaryProjection.kind.poke(
      (if (boundary) RtBoundaryProjectionKind.TriangleCandidate
       else RtBoundaryProjectionKind.None))
    offer.boundaryProjection.primitive.hitTBits.poke(0.U)
    offer.boundaryProjection.primitive.baryUBits.poke(0.U)
    offer.boundaryProjection.primitive.baryVBits.poke(0.U)
    offer.boundaryProjection.primitive.instanceMetadataRef.poke(0.U)
    offer.boundaryProjection.primitive.primitiveRef.poke(0.U)
    offer.boundaryProjection.primitive.instanceSbtContribution.poke(0.U)
    offer.boundaryProjection.primitive.geometryIndex.poke(0.U)
    offer.boundaryProjection.primitive.primitiveIndex.poke(0.U)
    offer.boundaryProjection.primitive.instanceIndex.poke(0.U)
    offer.boundaryProjection.primitive.instanceCustomIndex.poke(0.U)
    offer.boundaryProjection.primitive.hitKind.poke(0.U)
    offer.boundaryProjection.primitive.policyFlags.poke(0.U)
    offer.boundaryProjection.primitive.boundaryRayTmaxBits.poke(0.U)
    offer.boundaryProjection.faultProducerKind.poke(0.U)
    offer.boundaryProjection.faultResultKind.poke(0.U)
    offer.boundaryProjection.faultClass.poke(0.U)
    offer.boundaryProjection.faultOffendingReference.poke(0.U)
    offer.boundaryProjection.faultDetail.poke(0.U)
    offer.compactResult.poke("h55".U)
    offer.faultClass.poke(0.U)
  }

  private def pokeOffer(
    dut: RtResultCommitControl,
    ingress: Int,
    transition: UInt,
    boundary: Boolean = false,
    owner: Int = 5,
    privateMask: Int = 0
  ): Unit = pokeOfferBits(dut.io.offer(ingress).bits, transition,
    boundary, owner, privateMask)

  "a dedicated resume offer is the only ingress allowed to leave PAUSED_FOR_SOFTWARE" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      pokeControl(dut, RtRequestPhase.PausedForSoftware)
      pokeOfferBits(dut.io.resumeOffer.bits, RtTransitionKind.NextTarget)
      dut.io.resumeOffer.bits.header.producerKind.poke(RtProducerKind.Stack)
      dut.io.resumeOffer.bits.header.resultKind.poke(
        RtStackResultKind.FrontierNextValue.U)
      dut.io.resumeOffer.bits.header.readyTargetNext.poke(RtTarget.Instance)
      dut.io.resumeOffer.valid.poke(true.B)
      awaitSignal(dut, dut.io.resumeOffer.ready)
      dut.io.resumeOffer.ready.expect(true.B)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.valid.expect(true.B)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.CommitWait)
      dut.io.controlWrite.bits.control.target.expect(RtTarget.Instance)
      dut.clock.step()
      dut.io.resumeOffer.valid.poke(false.B)

      pokeControl(dut, RtRequestPhase.CommitWait)
      dut.io.controlRead.target.poke(RtTarget.Instance)
      pokeCommitState(dut, RtTransitionKind.NextTarget)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.valid.expect(true.B)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.Ready)
      dut.io.controlWrite.bits.control.target.expect(RtTarget.Instance)
      dut.io.completion.valid.expect(false.B)
    }
  }

  "pure-control ingress atomically stages COMMIT_WAIT and then publishes READY" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      pokeOffer(dut, 0, RtTransitionKind.NextTarget)
      dut.io.offer(0).valid.poke(true.B)
      awaitSignal(dut, dut.io.offer(0).ready)
      dut.io.offer(0).ready.expect(true.B)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.valid.expect(true.B)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.CommitWait)
      dut.clock.step()
      dut.io.offer(0).valid.poke(false.B)

      pokeControl(dut, RtRequestPhase.CommitWait)
      pokeCommitState(dut, RtTransitionKind.NextTarget)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.valid.expect(true.B)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.Ready)
      dut.io.controlWrite.bits.control.target.expect(RtTarget.Node)
      dut.clock.step()
      dut.io.controlWrite.valid.expect(false.B)
    }
  }

  "boundary data is armed only after COMMIT_WAIT and completes after per-sector ACKs" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      pokeOffer(dut, 1, RtTransitionKind.Boundary, boundary = true)
      dut.io.offer(1).valid.poke(true.B)
      awaitSignal(dut, dut.io.offer(1).ready)
      dut.io.offer(1).ready.expect(true.B)
      val boundaryIndex = dut.io.controlWrite.bits.commitState.boundaryEntryIndex.peek().litValue.toInt
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.CommitWait)
      dut.clock.step()
      dut.io.offer(1).valid.poke(false.B)

      pokeControl(dut, RtRequestPhase.CommitWait)
      pokeCommitState(dut, RtTransitionKind.Boundary,
        boundaryValid = true, boundaryIndex = boundaryIndex, compact = 0x55)
      dut.io.boundaryPublication.valid.expect(false.B)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.BoundaryWait)
      dut.io.controlWrite.bits.commitState.publicAckPendingMask.expect(7.U)
      dut.clock.step()

      pokeControl(dut, RtRequestPhase.BoundaryWait)
      pokeCommitState(dut, RtTransitionKind.Boundary, publicMask = 7,
        boundaryValid = true, boundaryIndex = boundaryIndex, compact = 0x55)
      dut.io.boundaryPublication.valid.expect(true.B)
      dut.io.boundaryPublication.bits.ownerRequestIndex.expect(5.U)
      dut.io.boundaryPublication.bits.boundaryFacts.pdsAddress.expect("h8060".U)
      dut.io.boundaryPublication.bits.boundaryFacts.pdsSectorValid.expect(7.U)
      dut.io.boundaryPublication.ready.poke(true.B)
      dut.clock.step()
      dut.io.boundaryPublication.ready.poke(false.B)

      var pending = 7
      for (mask <- Seq(1, 2, 4)) {
        pokeControl(dut, RtRequestPhase.BoundaryWait)
        pokeCommitState(dut, RtTransitionKind.Boundary, publicMask = pending,
          boundaryValid = true, boundaryIndex = boundaryIndex, compact = 0x55)
        dut.io.boundaryAck.bits.ownerRequestIndex.poke(5.U)
        dut.io.boundaryAck.bits.sectorMask.poke(mask.U)
        dut.io.boundaryAck.valid.poke(true.B)
        awaitSignal(dut, dut.io.boundaryAck.ready)
        dut.io.boundaryAck.ready.expect(true.B)
        dut.clock.step()
        pending &= ~mask
        dut.io.boundaryAck.valid.poke(false.B)
      }

      pokeControl(dut, RtRequestPhase.BoundaryWait)
      pokeCommitState(dut, RtTransitionKind.Boundary, publicMask = 0,
        boundaryValid = true, boundaryIndex = boundaryIndex, compact = 0x55)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.PausedForSoftware)
      dut.io.completion.valid.expect(true.B)
      dut.io.completion.bits.requestControlIndex.expect(5.U)
      dut.io.completion.bits.compactResult.expect("h55".U)
      dut.io.completion.bits.terminal.expect(false.B)
      dut.clock.step()
    }
  }

  "control-store backpressure cannot partially accept an offer" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      pokeOffer(dut, 0, RtTransitionKind.NextTarget, privateMask = 2)
      dut.io.controlWrite.ready.poke(false.B)
      dut.io.offer(0).valid.poke(true.B)
      dut.io.offer(0).ready.expect(false.B)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlWrite.valid.expect(true.B)
      dut.io.privatePublication.valid.expect(false.B)
      dut.clock.step(2)
      dut.io.offer(0).ready.expect(false.B)
      dut.io.privatePublication.valid.expect(false.B)

      dut.io.controlWrite.ready.poke(true.B)
      awaitSignal(dut, dut.io.offer(0).ready)
      dut.io.offer(0).ready.expect(true.B)
      dut.clock.step()
      dut.io.offer(0).valid.poke(false.B)
      dut.io.privatePublication.valid.expect(true.B)
      dut.io.privatePublication.bits.ownerRequestIndex.expect(5.U)
      dut.io.privatePublication.bits.privateDelta.fragmentValid.expect(2.U)
    }
  }

  "selected-owner address lookup survives ACK preemption and freezes only at acceptance" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      // Owner 2 leaves one private ACK outstanding.
      pokeOffer(dut, 0, RtTransitionKind.NextTarget, owner = 2, privateMask = 1)
      dut.io.offer(0).valid.poke(true.B)
      awaitSignal(dut, dut.io.offer(0).ready)
      dut.clock.step()
      dut.io.offer(0).valid.poke(false.B)
      dut.io.privatePublication.ready.poke(true.B)
      dut.clock.step()
      dut.io.privatePublication.ready.poke(false.B)

      pokeOffer(dut, 1, RtTransitionKind.Boundary, boundary = true,
        owner = 5, privateMask = 2)
      dut.io.offer(1).valid.poke(true.B)
      dut.io.pdsRead.valid.poke(false.B)
      awaitSignal(dut, dut.io.pdsLookup.valid)
      for (_ <- 0 until 3) {
        dut.io.pdsLookup.valid.expect(true.B)
        dut.io.pdsLookup.bits.requestControlIndex.expect(5.U)
        dut.io.pdsLookup.bits.hardwareWarpId.expect(1.U)
        dut.io.pdsLookup.bits.laneId.expect(3.U)
        dut.io.offer(1).ready.expect(false.B)
        dut.io.controlWrite.valid.expect(false.B)
        dut.io.privatePublication.valid.expect(false.B)
        dut.clock.step()
      }
      // An unrelated ACK and then its finalize borrow the Control read port.
      pokeControl(dut, RtRequestPhase.CommitWait)
      pokeCommitState(dut, RtTransitionKind.NextTarget, privateMask = 1)
      dut.io.privateAck.bits.ownerRequestIndex.poke(2.U)
      dut.io.privateAck.bits.fragmentMask.poke(1.U)
      dut.io.privateAck.valid.poke(true.B)
      awaitSignal(dut, dut.io.privateAck.ready)
      dut.io.controlReadIndex.expect(2.U)
      dut.io.pdsLookup.valid.expect(false.B)
      dut.io.offer(1).ready.expect(false.B)
      dut.clock.step()
      dut.io.privateAck.valid.poke(false.B)
      pokeCommitState(dut, RtTransitionKind.NextTarget)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.io.controlReadIndex.expect(2.U)
      dut.io.pdsLookup.valid.expect(false.B)
      dut.clock.step()

      pokeControl(dut, RtRequestPhase.Executing)
      dut.io.controlRead.privateSlotAddress.poke("h5500".U)
      dut.io.pdsRead.valid.poke(true.B)
      dut.io.pdsRead.bits.poke("h9000".U)
      dut.io.controlWrite.ready.poke(false.B)
      awaitSignal(dut, dut.io.pdsLookup.valid)
      dut.io.pdsLookup.bits.requestControlIndex.expect(5.U)
      dut.io.offer(1).ready.expect(false.B)
      dut.clock.step(2)
      dut.io.privatePublication.valid.expect(false.B)
      dut.io.controlWrite.ready.poke(true.B)
      awaitSignal(dut, dut.io.offer(1).ready)
      dut.io.offer(1).ready.expect(true.B)
      val boundaryIndex = dut.io.controlWrite.bits.commitState.boundaryEntryIndex.peek().litValue.toInt
      dut.clock.step()
      dut.io.offer(1).valid.poke(false.B)
      dut.io.pdsRead.bits.poke("hb000".U)
      dut.io.controlRead.privateSlotAddress.poke("h6600".U)
      dut.io.privatePublication.bits.ownerRequestIndex.expect(5.U)
      dut.io.privatePublication.bits.privateSlotAddress.expect("h5500".U)
      dut.io.privatePublication.ready.poke(true.B)
      dut.clock.step()
      dut.io.privatePublication.ready.poke(false.B)

      pokeControl(dut, RtRequestPhase.CommitWait)
      pokeCommitState(dut, RtTransitionKind.Boundary, privateMask = 2,
        boundaryValid = true, boundaryIndex = boundaryIndex)
      dut.io.privateAck.bits.ownerRequestIndex.poke(5.U)
      dut.io.privateAck.bits.fragmentMask.poke(2.U)
      dut.io.privateAck.valid.poke(true.B)
      awaitSignal(dut, dut.io.privateAck.ready)
      dut.clock.step()
      dut.io.privateAck.valid.poke(false.B)
      pokeCommitState(dut, RtTransitionKind.Boundary,
        boundaryValid = true, boundaryIndex = boundaryIndex)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.clock.step()
      for (_ <- 0 until 3) {
        dut.io.boundaryPublication.valid.expect(true.B)
        dut.io.boundaryPublication.bits.ownerRequestIndex.expect(5.U)
        dut.io.boundaryPublication.bits.boundaryFacts.pdsAddress.expect("h9060".U)
        dut.clock.step()
      }
    }
  }

  "an ineligible fault does not block an eligible normal offer" in {
    val small = RtCoreParams(requestEntryCount = 8, warpCount = 2,
      laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
      commitEntryCount = 1, boundaryEntryCount = 1, forwardSlotCount = 2)
    test(new RtResultCommitControl(small)) { dut =>
      initialize(dut)

      // Reserve and arm the sole BoundaryDataEntry, then hold its publication.
      pokeOffer(dut, 0, RtTransitionKind.Boundary, boundary = true, owner = 0)
      dut.io.offer(0).valid.poke(true.B)
      awaitSignal(dut, dut.io.offer(0).ready)
      dut.io.offer(0).ready.expect(true.B)
      val boundaryIndex = dut.io.controlWrite.bits.commitState.boundaryEntryIndex.peek().litValue.toInt
      dut.clock.step()
      dut.io.offer(0).valid.poke(false.B)
      pokeControl(dut, RtRequestPhase.CommitWait)
      pokeCommitState(dut, RtTransitionKind.Boundary,
        boundaryValid = true, boundaryIndex = boundaryIndex)
      awaitSignal(dut, dut.io.controlWrite.valid)
      dut.clock.step()
      dut.io.boundaryPublication.valid.expect(true.B)
      dut.io.boundaryPublication.ready.poke(false.B)

      pokeControl(dut, RtRequestPhase.Executing)
      pokeCommitState(dut, RtTransitionKind.NextTarget)
      pokeOffer(dut, 0, RtTransitionKind.Fault, boundary = true, owner = 1)
      dut.io.offer(0).bits.header.producerKind.poke(RtProducerKind.Node)
      dut.io.offer(0).bits.header.resultKind.poke(RtResultKind.FaultValue.U)
      dut.io.offer(0).bits.boundaryProjection.kind.poke(RtBoundaryProjectionKind.Fault)
      dut.io.offer(0).bits.compactResult.poke(
        RtCompactResult(RtCompactResult.FaultReason))
      pokeOffer(dut, 1, RtTransitionKind.NextTarget, owner = 2)
      dut.io.offer(0).valid.poke(true.B)
      dut.io.offer(1).valid.poke(true.B)

      dut.io.offer(0).ready.expect(false.B)
      awaitSignal(dut, dut.io.offer(1).ready)
      dut.io.offer(1).ready.expect(true.B)
      dut.io.controlWrite.bits.requestControlIndex.expect(2.U)
      dut.clock.step()
    }
  }

  "eligible faults have priority over normal ingress" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      pokeOffer(dut, 0, RtTransitionKind.NextTarget, owner = 2)
      pokeOffer(dut, 1, RtTransitionKind.Fault, boundary = true, owner = 3)
      dut.io.offer(1).bits.header.producerKind.poke(RtProducerKind.Node)
      dut.io.offer(1).bits.header.resultKind.poke(RtResultKind.FaultValue.U)
      dut.io.offer(1).bits.boundaryProjection.kind.poke(RtBoundaryProjectionKind.Fault)
      dut.io.offer(1).bits.compactResult.poke(
        RtCompactResult(RtCompactResult.FaultReason))
      dut.io.offer(0).valid.poke(true.B)
      dut.io.offer(1).valid.poke(true.B)

      dut.io.offer(0).ready.expect(false.B)
      awaitSignal(dut, dut.io.offer(1).ready)
      dut.io.offer(1).ready.expect(true.B)
      dut.io.controlWrite.bits.requestControlIndex.expect(3.U)
      dut.io.controlWrite.bits.commitState.transitionKind.expect(RtTransitionKind.Fault)
      dut.clock.step()
    }
  }

  "invalid or duplicate ACK masks fail closed without mutating commit state" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      pokeControl(dut, RtRequestPhase.CommitWait)
      pokeCommitState(dut, RtTransitionKind.NextTarget, privateMask = 1)
      dut.io.privateAck.bits.ownerRequestIndex.poke(5.U)
      dut.io.privateAck.bits.fragmentMask.poke(2.U)
      dut.io.privateAck.valid.poke(true.B)

      awaitSignal(dut, dut.io.privateAck.ready)

      dut.io.privateAck.ready.expect(true.B)
      dut.io.controlWrite.valid.expect(false.B)
      dut.clock.step()
      dut.io.privateAck.valid.poke(false.B)
      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.cause.expect("h08".U)
      dut.io.controlWrite.valid.expect(false.B)
    }
  }
}
