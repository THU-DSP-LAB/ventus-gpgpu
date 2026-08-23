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
  private val params = RtCoreParams(
    requestEntryCount = 8,
    warpCount = 2,
    laneCount = 8,
    issueLanesPerBeat = 4,
    bankCount = 4,
    boundaryEntryCount = 2,
    forwardSlotCount = 2
  )

  private def initialize(dut: RtResultCommitControl): Unit = {
    dut.io.offer.valid.poke(false.B)
    dut.io.controlRead.hardwareWarpId.poke(1.U)
    dut.io.controlRead.laneId.poke(3.U)
    dut.io.controlRead.privateSlotAddress.poke("h1180".U)
    dut.io.controlRead.phase.poke(RtRequestPhase.Executing)
    dut.io.controlRead.target.poke(RtTarget.Node)
    dut.io.controlRead.stackControl.poke(1.U)
    for (slot <- 0 until 6) {
      dut.io.controlRead.frontierSlotClass(slot).poke(RtTarget.Node)
    }
    dut.io.controlWrite.ready.poke(false.B)
    dut.io.publication.ready.poke(false.B)
    dut.io.publicationAck.valid.poke(false.B)
    dut.io.publicationAck.bits.poke(0.U)
    dut.io.completion.ready.poke(false.B)
  }

  private def pokeOfferDefaults(dut: RtResultCommitControl): Unit = {
    dut.io.offer.bits.header.requestControlIndex.poke(5.U)
    dut.io.offer.bits.header.producerKind.poke(RtProducerKind.Node)
    dut.io.offer.bits.header.resultKind.poke(RtNodeResultKind.SingleChildValue.U)
    dut.io.offer.bits.header.transitionKind.poke(RtTransitionKind.NextTarget)
    dut.io.offer.bits.header.stackControlNext.poke(1.U)
    dut.io.offer.bits.header.slotClassUpdateMask.poke(0.U)
    for (slot <- 0 until 6) {
      dut.io.offer.bits.header.slotClassUpdateData(slot).poke(RtTarget.Node)
    }
    dut.io.offer.bits.header.readyTargetNext.poke(RtTarget.Node)
    dut.io.offer.bits.header.privateUpdateKind.poke(RtPrivateUpdateKind.None)
    dut.io.offer.bits.header.boundaryFactsValid.poke(false.B)
    dut.io.offer.bits.privateDelta.fragmentValid.poke(0.U)
    dut.io.offer.bits.privateDelta.byteMask.poke(0.U)
    dut.io.offer.bits.privateDelta.data.poke(0.U)
    dut.io.offer.bits.boundaryFacts.pdsAddress.poke(0.U)
    dut.io.offer.bits.boundaryFacts.pdsSectorValid.poke(0.U)
    dut.io.offer.bits.boundaryFacts.byteMask.poke(0.U)
    dut.io.offer.bits.boundaryFacts.data.poke(0.U)
    dut.io.offer.bits.compactResult.poke("h12".U)
    dut.io.offer.bits.faultClass.poke(0.U)
  }

  private def acceptOffer(dut: RtResultCommitControl): Unit = {
    dut.io.offer.valid.poke(true.B)
    dut.io.offer.ready.expect(true.B)
    dut.clock.step()
    dut.io.offer.valid.poke(false.B)
  }

  "pure control transitions stage COMMIT_WAIT before publishing READY" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      pokeOfferDefaults(dut)
      acceptOffer(dut)

      dut.io.controlWrite.valid.expect(true.B)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.CommitWait)
      dut.clock.step(2)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.CommitWait)
      dut.io.controlWrite.ready.poke(true.B)
      dut.clock.step()
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.Ready)
      dut.io.controlWrite.bits.control.target.expect(RtTarget.Node)
      dut.clock.step()
      dut.io.controlWrite.valid.expect(false.B)
      dut.io.completion.valid.expect(false.B)
      dut.io.offer.ready.expect(true.B)
    }
  }

  "boundary publication preserves owner until ACK and then emits a nonterminal completion" in {
    test(new RtResultCommitControl(params)) { dut =>
      initialize(dut)
      pokeOfferDefaults(dut)
      dut.io.offer.bits.header.producerKind.poke(RtProducerKind.Primitive)
      dut.io.offer.bits.header.resultKind.poke(RtPrimitiveResultKind.AnyHitBoundaryValue.U)
      dut.io.offer.bits.header.transitionKind.poke(RtTransitionKind.Boundary)
      dut.io.offer.bits.header.boundaryFactsValid.poke(true.B)
      dut.io.offer.bits.boundaryFacts.pdsAddress.poke("h8000".U)
      dut.io.offer.bits.boundaryFacts.pdsSectorValid.poke("h07".U)
      dut.io.offer.bits.compactResult.poke("h55".U)
      acceptOffer(dut)

      dut.io.controlWrite.ready.poke(true.B)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.BoundaryWait)
      dut.clock.step()
      dut.io.controlWrite.ready.poke(false.B)
      dut.io.publication.valid.expect(true.B)
      dut.io.publication.bits.ownerRequestIndex.expect(5.U)
      dut.clock.step(2)
      dut.io.publication.bits.ownerRequestIndex.expect(5.U)
      dut.io.publication.ready.poke(true.B)
      dut.clock.step()
      dut.io.publication.ready.poke(false.B)

      dut.io.publicationAck.bits.poke(5.U)
      dut.io.publicationAck.valid.poke(true.B)
      dut.clock.step()
      dut.io.publicationAck.valid.poke(false.B)
      dut.io.controlWrite.ready.poke(true.B)
      dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.PausedForSoftware)
      dut.clock.step()
      dut.io.controlWrite.ready.poke(false.B)

      dut.io.completion.valid.expect(true.B)
      dut.io.completion.bits.requestControlIndex.expect(5.U)
      dut.io.completion.bits.hardwareWarpId.expect(1.U)
      dut.io.completion.bits.laneId.expect(3.U)
      dut.io.completion.bits.compactResult.expect("h55".U)
      dut.io.completion.bits.terminal.expect(false.B)
    }
  }
}
