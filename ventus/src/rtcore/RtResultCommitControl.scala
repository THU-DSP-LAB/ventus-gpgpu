/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, Enum, MuxLookup}

/** Fixed-index Result Commit control plane.
  *
  * Wide private/public data crosses `publication` atomically and is owned by
  * the memory/publication implementation until `publicationAck`. This module
  * never waits for a next-target operation slot, so it cannot form the
  * producer/commit/scheduler deadlock prohibited by the V5 contract.
  */
class RtResultCommitControl(params: RtCoreParams) extends Module {
  private val storeParams = RtRequestControlStoreParams(
    params.requestEntryCount,
    readPortCount = 1,
    params.widths,
    params.bankCount
  )

  val io = IO(new Bundle {
    val offer = Flipped(Decoupled(new RtTransitionOffer(params)))
    val controlReadIndex = Output(UInt(params.widths.requestIndexBits.W))
    val controlRead = Input(new RtRequestControlEntry(params.widths))
    val controlWrite = Decoupled(new RtRequestControlStoreWrite(storeParams))
    val publication = Decoupled(new RtPublicationRequest(params))
    val publicationAck = Flipped(Decoupled(UInt(params.widths.requestIndexBits.W)))
    val completion = Decoupled(new RtLaneCompletion(params))
  })

  private val Seq(idle, stageControl, publishData, waitPublicationAck,
    commitControl, emitCompletion) = Enum(6)
  private val state = RegInit(idle)
  private val offer = Reg(new RtTransitionOffer(params))
  private val control = Reg(new RtRequestControlEntry(params.widths))

  io.offer.ready := state === idle
  io.controlReadIndex := Mux(state === idle,
    Mux(io.offer.valid, io.offer.bits.header.requestControlIndex, 0.U),
    offer.header.requestControlIndex)
  when(io.offer.fire) {
    offer := io.offer.bits
    control := io.controlRead
    state := stageControl
    assert(io.controlRead.phase === RtRequestPhase.Executing ||
      io.controlRead.phase === RtRequestPhase.Queued)
    assert(RtResultKind.isLegalOffer(
      io.offer.bits.header.producerKind,
      io.offer.bits.header.resultKind,
      io.offer.bits.header.transitionKind))
    assert(RtPrivateUpdateKind.isLegal(io.offer.bits.header.privateUpdateKind))
  }

  private val needsPrivate = offer.privateDelta.fragmentValid.orR
  private val needsBoundary = offer.header.boundaryFactsValid
  private val needsPublication = needsPrivate || needsBoundary

  private val stagedControl = Wire(new RtRequestControlEntry(params.widths))
  stagedControl := control
  stagedControl.phase := Mux(needsBoundary,
    RtRequestPhase.BoundaryWait, RtRequestPhase.CommitWait)
  stagedControl.target := offer.header.readyTargetNext
  stagedControl.stackControl := offer.header.stackControlNext
  for (slot <- 0 until 6) {
    when(offer.header.slotClassUpdateMask(slot)) {
      stagedControl.frontierSlotClass(slot) := offer.header.slotClassUpdateData(slot)
    }
  }

  private val finalControl = Wire(new RtRequestControlEntry(params.widths))
  finalControl := stagedControl
  finalControl.phase := MuxLookup(offer.header.transitionKind,
    RtRequestPhase.Free)(Seq(
      RtTransitionKind.NextTarget -> RtRequestPhase.Ready,
      RtTransitionKind.Boundary -> RtRequestPhase.PausedForSoftware,
      RtTransitionKind.Terminal -> RtRequestPhase.Free,
      RtTransitionKind.Fault -> RtRequestPhase.Free
    ))

  io.controlWrite.valid := state === stageControl || state === commitControl
  io.controlWrite.bits := 0.U.asTypeOf(io.controlWrite.bits)
  io.controlWrite.bits.requestControlIndex := offer.header.requestControlIndex
  io.controlWrite.bits.control := Mux(state === stageControl, stagedControl, finalControl)
  io.controlWrite.bits.commitStateWriteEnable := state === stageControl
  io.controlWrite.bits.commitState.privateAckPendingMask := offer.privateDelta.fragmentValid
  io.controlWrite.bits.commitState.publicAckPendingMask :=
    Mux(needsBoundary, offer.boundaryFacts.pdsSectorValid, 0.U)
  io.controlWrite.bits.commitState.transitionKind := offer.header.transitionKind
  io.controlWrite.bits.commitState.compactResult := offer.compactResult
  io.controlWrite.bits.commitState.faultClass := offer.faultClass
  io.controlWrite.bits.commitState.boundaryEntryValid := false.B
  io.controlWrite.bits.commitState.forwardSlotValid := false.B

  when(state === stageControl && io.controlWrite.fire) {
    state := Mux(needsPublication, publishData, commitControl)
  }

  io.publication.valid := state === publishData
  io.publication.bits.ownerRequestIndex := offer.header.requestControlIndex
  io.publication.bits.privateDelta := offer.privateDelta
  io.publication.bits.boundaryFactsValid := offer.header.boundaryFactsValid
  io.publication.bits.boundaryFacts := offer.boundaryFacts
  when(io.publication.fire) {
    state := waitPublicationAck
  }

  io.publicationAck.ready := state === waitPublicationAck
  when(io.publicationAck.fire) {
    assert(io.publicationAck.bits === offer.header.requestControlIndex,
      "RT publication ACK must preserve the fixed request owner")
    state := commitControl
  }

  private val producesCompletion =
    offer.header.transitionKind =/= RtTransitionKind.NextTarget
  when(state === commitControl && io.controlWrite.fire) {
    state := Mux(producesCompletion, emitCompletion, idle)
  }

  io.completion.valid := state === emitCompletion
  io.completion.bits.requestControlIndex := offer.header.requestControlIndex
  io.completion.bits.hardwareWarpId := control.hardwareWarpId
  io.completion.bits.laneId := control.laneId(params.laneIndexBits - 1, 0)
  io.completion.bits.compactResult := offer.compactResult
  io.completion.bits.terminal := offer.header.transitionKind === RtTransitionKind.Terminal ||
    offer.header.transitionKind === RtTransitionKind.Fault
  io.completion.bits.faultClass := offer.faultClass
  when(io.completion.fire) {
    state := idle
  }
}
