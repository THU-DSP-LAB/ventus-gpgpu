/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, MuxLookup, PopCount, PriorityEncoder, RegEnable, Valid}

/** Result Commit ingress, bounded wide-entry storage and fixed-index ACK
  * control.  No next-target operation slot is required for accepting or
  * retiring an offer. */
class RtResultCommitControl(
  params: RtCoreParams,
  ingressCount: Int = 8
) extends Module {
  require(ingressCount > 0)
  private val storeParams = RtRequestControlStoreParams(
    params.requestEntryCount, 1, params.widths, params.bankCount)

  val io = IO(new Bundle {
    val offer = Flipped(Vec(ingressCount, Decoupled(new RtTransitionOffer(params))))
    val resumeOffer = Flipped(Decoupled(new RtTransitionOffer(params)))
    val controlReadIndex = Output(UInt(params.widths.requestIndexBits.W))
    val controlRead = Input(new RtRequestControlEntry(params.widths))
    // Combinational metadata lookup for this cycle's selected ingress only.
    // A missing response stalls acceptance; ACK/finalize may select other rows.
    val pdsLookup = Output(Valid(new Bundle {
      val requestControlIndex = UInt(params.widths.requestIndexBits.W)
      val hardwareWarpId = UInt(params.widths.warpIdBits.W)
      val laneId = UInt(5.W)
    }))
    val pdsRead = Flipped(Valid(UInt(32.W)))
    val commitStateRead = Input(new RtRequestCommitState(params.widths))
    val controlWrite = Decoupled(new RtRequestControlStoreWrite(storeParams))
    val privatePublication = Decoupled(new RtCommitDataEntry(params))
    val boundaryPublication = Decoupled(new RtBoundaryDataEntry(params))
    val privateAck = Flipped(Decoupled(new RtPrivatePublicationAck(params)))
    val boundaryAck = Flipped(Decoupled(new RtBoundaryPublicationAck(params)))
    val completion = Decoupled(new RtLaneCompletion(params))
    val protocolFault = Decoupled(new RtProtocolFault(params.widths))
    val semanticAuditOccupancy = if (RtSemanticAuditScaffold.enabled) {
      Some(Output(UInt(chisel3.util.log2Ceil(
        params.commitEntryCount + params.boundaryEntryCount + 1).W)))
    } else {
      None
    }
  })

  private val commitValid = RegInit(VecInit(
    Seq.fill(params.commitEntryCount)(false.B)))
  private val commitEntries = Reg(Vec(params.commitEntryCount,
    new RtCommitDataEntry(params)))
  private val boundaryValid = RegInit(VecInit(
    Seq.fill(params.boundaryEntryCount)(false.B)))
  private val boundaryArmed = RegInit(VecInit(
    Seq.fill(params.boundaryEntryCount)(false.B)))
  private val boundaryEntries = Reg(Vec(params.boundaryEntryCount,
    new RtBoundaryDataEntry(params)))

  if (RtSemanticAuditScaffold.enabled) {
    io.semanticAuditOccupancy.get := PopCount(commitValid) +& PopCount(boundaryValid)
  }

  private val commitFreeMask = VecInit(commitValid.map(!_)).asUInt
  private val boundaryFreeMask = VecInit(boundaryValid.map(!_)).asUInt
  private val commitFreeAvailable = commitFreeMask.orR
  private val boundaryFreeAvailable = boundaryFreeMask.orR
  private val freeCommitIndex = PriorityEncoder(commitFreeMask)
  private val freeBoundaryIndex = PriorityEncoder(boundaryFreeMask)

  // Wide entries release when their payload transfers into the memory queue.
  private val commitDispatch = Module(new RtRoundRobinSelector(
    params.commitEntryCount, math.max(1, chisel3.util.log2Ceil(params.commitEntryCount))))
  commitDispatch.io.readyMask := commitValid.asUInt
  private val commitDispatchIndex = commitDispatch.io.issue.bits
  io.privatePublication.valid := commitDispatch.io.issue.valid
  io.privatePublication.bits := commitEntries(commitDispatchIndex)
  commitDispatch.io.issue.ready := io.privatePublication.ready
  when(io.privatePublication.fire) {
    commitValid(commitDispatchIndex) := false.B
  }

  private val boundaryDispatchMask = VecInit((0 until params.boundaryEntryCount).map(
    index => boundaryValid(index) && boundaryArmed(index))).asUInt
  private val boundaryDispatch = Module(new RtRoundRobinSelector(
    params.boundaryEntryCount,
    math.max(1, chisel3.util.log2Ceil(params.boundaryEntryCount))))
  boundaryDispatch.io.readyMask := boundaryDispatchMask
  private val boundaryDispatchIndex = boundaryDispatch.io.issue.bits
  io.boundaryPublication.valid := boundaryDispatch.io.issue.valid
  io.boundaryPublication.bits := boundaryEntries(boundaryDispatchIndex)
  boundaryDispatch.io.issue.ready := io.boundaryPublication.ready
  when(io.boundaryPublication.fire) {
    boundaryValid(boundaryDispatchIndex) := false.B
    boundaryArmed(boundaryDispatchIndex) := false.B
  }

  private def needsPrivate(offer: RtTransitionOffer): Bool =
    offer.privateDelta.fragmentValid.orR
  private def needsBoundary(offer: RtTransitionOffer): Bool =
    offer.header.boundaryFactsValid &&
      offer.boundaryProjection.kind =/= RtBoundaryProjectionKind.None
  private def resourcesAvailable(offer: RtTransitionOffer): Bool =
    (!needsPrivate(offer) || commitFreeAvailable) &&
      (!needsBoundary(offer) || boundaryFreeAvailable)

  // Faults have priority only while eligible; a fault waiting for a missing
  // boundary entry does not block a pure-control normal offer.
  private val totalIngressCount = ingressCount + 1
  private val faultIngress = Module(new RtResettableRRArbiter(
    new RtTransitionOffer(params), totalIngressCount))
  private val normalIngress = Module(new RtResettableRRArbiter(
    new RtTransitionOffer(params), totalIngressCount))
  for (index <- 0 until totalIngressCount) {
    val input = if (index < ingressCount) io.offer(index) else io.resumeOffer
    val isFault = input.bits.header.transitionKind === RtTransitionKind.Fault
    val eligible = resourcesAvailable(input.bits)
    faultIngress.io.in(index).valid := input.valid && isFault && eligible
    faultIngress.io.in(index).bits := input.bits
    normalIngress.io.in(index).valid := input.valid && !isFault && eligible
    normalIngress.io.in(index).bits := input.bits
    input.ready := Mux(isFault,
      faultIngress.io.in(index).ready && eligible,
      normalIngress.io.in(index).ready && eligible)
  }
  private val selectedIngressValid = faultIngress.io.out.valid || normalIngress.io.out.valid
  // Selection and Control qualification are separate from final acceptance.
  // Upstream remains the payload owner until C2 fire; no extra wide FIFO.
  private val prepareStage = RegInit(0.U(2.W))
  private val heldAction = Reg(UInt(2.W)) // 0 finalize, 1 ACK, 2 ingress
  private val heldOwner = Reg(UInt(params.widths.requestIndexBits.W))
  private val heldPrivateAck = Reg(Bool())
  private val heldFaultIngress = Reg(Bool())
  private val useFaultIngress = Mux(prepareStage =/= 0.U,
    heldFaultIngress, faultIngress.io.out.valid)
  private val selectedIngress = Mux(useFaultIngress,
    faultIngress.io.out.bits, normalIngress.io.out.bits)
  private val selectedResume = Mux(useFaultIngress,
    faultIngress.io.chosen === ingressCount.U,
    normalIngress.io.chosen === ingressCount.U)
  // Only this controller allocates these entries; while C2 stalls, dispatch
  // may free more entries but cannot consume either selected free entry.
  private val preparedCommitIndex = RegEnable(freeCommitIndex, prepareStage === 1.U)
  private val preparedBoundaryIndex = RegEnable(freeBoundaryIndex, prepareStage === 1.U)

  private val controlReadyMask = RegInit(0.U(params.requestEntryCount.W))
  private val controlFinalize = Module(new RtRoundRobinSelector(
    params.requestEntryCount, params.widths.requestIndexBits))
  controlFinalize.io.readyMask := controlReadyMask
  private val finalIndex = controlFinalize.io.issue.bits
  private val hasFinal = controlFinalize.io.issue.valid
  private val hasAck = io.privateAck.valid || io.boundaryAck.valid
  private val selectPrivateAck = Mux(prepareStage =/= 0.U,
    heldPrivateAck, io.privateAck.valid)
  private val ackOwner = Mux(selectPrivateAck,
    io.privateAck.bits.ownerRequestIndex,
    io.boundaryAck.bits.ownerRequestIndex)

  private val actionFinalize = prepareStage =/= 0.U && heldAction === 0.U
  private val actionAck = prepareStage =/= 0.U && heldAction === 1.U
  private val actionIngress = prepareStage =/= 0.U && heldAction === 2.U
  io.controlReadIndex := heldOwner
  when(prepareStage === 0.U && (hasFinal || hasAck || selectedIngressValid)) {
    heldAction := Mux(hasFinal, 0.U, Mux(hasAck, 1.U, 2.U))
    heldOwner := Mux(hasFinal, finalIndex,
      Mux(hasAck, ackOwner, selectedIngress.header.requestControlIndex))
    heldPrivateAck := io.privateAck.valid
    heldFaultIngress := faultIngress.io.out.valid
    prepareStage := 1.U
  }

  io.pdsLookup.valid := actionIngress && needsBoundary(selectedIngress)
  io.pdsLookup.bits.requestControlIndex := io.controlReadIndex
  io.pdsLookup.bits.hardwareWarpId := io.controlRead.hardwareWarpId
  io.pdsLookup.bits.laneId := io.controlRead.laneId
  private val ingressContextReady = !needsBoundary(selectedIngress) || io.pdsRead.valid
  when(prepareStage === 1.U) {
    when(!actionIngress || ingressContextReady) {
      prepareStage := 2.U
    }.elsewhen(hasFinal || hasAck) {
      // An unavailable PDS lookup must not prevent older ACKs/finalize from
      // borrowing this read port. The unaccepted ingress stays upstream.
      prepareStage := 0.U
    }
  }
  private val prepared = prepareStage === 2.U
  when(actionIngress && !ingressContextReady && (hasFinal || hasAck)) {
    prepareStage := 0.U
  }

  private val faultValid = RegInit(false.B)
  private val fault = Reg(new RtProtocolFault(params.widths))
  io.protocolFault.valid := faultValid
  io.protocolFault.bits := fault
  when(io.protocolFault.fire) { faultValid := false.B }

  private val ackMaskLegal = Mux(selectPrivateAck,
    io.privateAck.bits.fragmentMask.orR &&
      (io.commitStateRead.privateAckPendingMask & io.privateAck.bits.fragmentMask) ===
        io.privateAck.bits.fragmentMask,
    io.boundaryAck.bits.sectorMask.orR &&
      (io.commitStateRead.publicAckPendingMask & io.boundaryAck.bits.sectorMask) ===
        io.boundaryAck.bits.sectorMask)
  private val ackPhaseLegal = Mux(selectPrivateAck,
    io.controlRead.phase === RtRequestPhase.CommitWait,
    io.controlRead.phase === RtRequestPhase.BoundaryWait)
  private val ackLegal = RegEnable(ackMaskLegal && ackPhaseLegal, prepareStage === 1.U)

  private val updatedAckState = Wire(new RtRequestCommitState(params.widths))
  updatedAckState := io.commitStateRead
  when(selectPrivateAck) {
    updatedAckState.privateAckPendingMask :=
      io.commitStateRead.privateAckPendingMask & ~io.privateAck.bits.fragmentMask
  }.otherwise {
    updatedAckState.publicAckPendingMask :=
      io.commitStateRead.publicAckPendingMask & ~io.boundaryAck.bits.sectorMask
  }

  private val ingressStagedControl = Wire(new RtRequestControlEntry(params.widths))
  ingressStagedControl := io.controlRead
  ingressStagedControl.phase := RtRequestPhase.CommitWait
  ingressStagedControl.target := selectedIngress.header.readyTargetNext
  ingressStagedControl.stackControl := selectedIngress.header.stackControlNext
  for (slot <- 0 until 6) {
    when(selectedIngress.header.slotClassUpdateMask(slot)) {
      ingressStagedControl.frontierSlotClass(slot) :=
        selectedIngress.header.slotClassUpdateData(slot)
    }
  }

  private val ingressCommitState = Wire(new RtRequestCommitState(params.widths))
  ingressCommitState := 0.U.asTypeOf(ingressCommitState)
  ingressCommitState.privateAckPendingMask := selectedIngress.privateDelta.fragmentValid
  ingressCommitState.transitionKind := selectedIngress.header.transitionKind
  ingressCommitState.compactResult := selectedIngress.compactResult
  ingressCommitState.faultClass := selectedIngress.faultClass
  ingressCommitState.boundaryEntryValid := needsBoundary(selectedIngress)
  ingressCommitState.boundaryEntryIndex := preparedBoundaryIndex
  // Registered fast-forward is an optional optimization and remains disabled.
  ingressCommitState.forwardSlotValid := false.B

  private val boundaryFormatter = Module(new RtBoundaryFormatter)
  boundaryFormatter.io.projection := selectedIngress.boundaryProjection
  boundaryFormatter.io.pdsBaseAddress := io.pdsRead.bits

  private val finalCommit = io.commitStateRead
  private val stageBoundaryRaw = actionFinalize &&
    io.controlRead.phase === RtRequestPhase.CommitWait &&
    finalCommit.privateAckPendingMask === 0.U &&
    finalCommit.boundaryEntryValid
  private val stageBoundary = RegEnable(stageBoundaryRaw, prepareStage === 1.U)
  private val finalControl = Wire(new RtRequestControlEntry(params.widths))
  finalControl := io.controlRead
  finalControl.phase := Mux(stageBoundary,
    RtRequestPhase.BoundaryWait,
    MuxLookup(finalCommit.transitionKind, RtRequestPhase.Free)(Seq(
      RtTransitionKind.NextTarget -> RtRequestPhase.Ready,
      RtTransitionKind.Boundary -> RtRequestPhase.PausedForSoftware,
      RtTransitionKind.Terminal -> RtRequestPhase.Free,
      RtTransitionKind.Fault -> RtRequestPhase.Free)))

  private val finalCommitState = Wire(new RtRequestCommitState(params.widths))
  finalCommitState := Mux(stageBoundary, finalCommit,
    0.U.asTypeOf(new RtRequestCommitState(params.widths)))
  private val boundaryIndex = finalCommit.boundaryEntryIndex
  when(stageBoundary) {
    finalCommitState.publicAckPendingMask :=
      boundaryEntries(boundaryIndex).boundaryFacts.pdsSectorValid
  }

  private val finalProducesCompletion = RegEnable(!stageBoundaryRaw &&
    finalCommit.transitionKind =/= RtTransitionKind.NextTarget, prepareStage === 1.U)
  io.completion.valid := prepared && actionFinalize && finalProducesCompletion &&
    io.controlWrite.ready
  io.completion.bits.requestControlIndex := heldOwner
  io.completion.bits.hardwareWarpId := io.controlRead.hardwareWarpId
  io.completion.bits.laneId := io.controlRead.laneId(params.laneIndexBits - 1, 0)
  io.completion.bits.compactResult := finalCommit.compactResult
  io.completion.bits.terminal :=
    finalCommit.transitionKind === RtTransitionKind.Terminal ||
      finalCommit.transitionKind === RtTransitionKind.Fault
  io.completion.bits.faultClass := finalCommit.faultClass

  private val finalizeCanWrite = !finalProducesCompletion || io.completion.ready
  private val ackCanWrite = ackLegal
  io.controlWrite.valid := prepared && (
    (actionFinalize && finalizeCanWrite) ||
      (actionAck && ackCanWrite) ||
      (actionIngress && ingressContextReady))
  io.controlWrite.bits := 0.U.asTypeOf(io.controlWrite.bits)
  io.controlWrite.bits.requestControlIndex := heldOwner
  io.controlWrite.bits.control := Mux(actionFinalize, finalControl,
    Mux(actionAck, io.controlRead, ingressStagedControl))
  io.controlWrite.bits.commitStateWriteEnable := true.B
  io.controlWrite.bits.commitState := Mux(actionFinalize, finalCommitState,
    Mux(actionAck, updatedAckState, ingressCommitState))
  controlFinalize.io.issue.ready := io.controlWrite.fire && actionFinalize

  private val ingressReady = prepared && actionIngress && ingressContextReady && io.controlWrite.ready
  faultIngress.io.out.ready := ingressReady && useFaultIngress
  normalIngress.io.out.ready := ingressReady && !useFaultIngress

  io.privateAck.ready := prepared && actionAck && selectPrivateAck &&
    Mux(ackLegal, io.controlWrite.ready, !faultValid)
  io.boundaryAck.ready := prepared && actionAck && !selectPrivateAck &&
    Mux(ackLegal, io.controlWrite.ready, !faultValid)

  when(actionAck && !ackLegal && !faultValid) {
    val invalidAckFire = Mux(selectPrivateAck,
      io.privateAck.valid && io.privateAck.ready,
      io.boundaryAck.valid && io.boundaryAck.ready)
    when(invalidAckFire) {
      RtSemanticAuditScaffold.check(false.B,
        "RT audit observed an ACK outside its pending identity, mask or phase")
      prepareStage := 0.U
      fault := 0.U.asTypeOf(fault)
      fault.cause := "h08".U
      faultValid := true.B
    }
  }

  when(io.controlWrite.fire) {
    prepareStage := 0.U
    RtSemanticAuditScaffold.check(Mux(actionFinalize, finalIndex,
      Mux(actionAck, ackOwner, selectedIngress.header.requestControlIndex)) === heldOwner,
      "RT Commit prepared action changed owner before acceptance")
    when(actionIngress) {
      val owner = heldOwner
      RtSemanticAuditScaffold.check((selectedResume &&
        io.controlRead.phase === RtRequestPhase.PausedForSoftware) ||
        (!selectedResume && (io.controlRead.phase === RtRequestPhase.Executing ||
        (io.controlRead.phase === RtRequestPhase.OperandWait &&
          selectedIngress.header.resultKind === RtResultKind.FaultValue.U))))
      RtSemanticAuditScaffold.check(RtResultKind.isLegalOffer(
        selectedIngress.header.producerKind,
        selectedIngress.header.resultKind,
        selectedIngress.header.transitionKind))
      RtSemanticAuditScaffold.check(RtPrivateUpdateKind.isLegal(selectedIngress.header.privateUpdateKind))
      when(needsPrivate(selectedIngress)) {
        RtSemanticAuditScaffold.check(!commitValid(preparedCommitIndex))
        commitValid(preparedCommitIndex) := true.B
        commitEntries(preparedCommitIndex).ownerRequestIndex := owner
        commitEntries(preparedCommitIndex).privateSlotAddress := io.controlRead.privateSlotAddress
        commitEntries(preparedCommitIndex).privateDelta := selectedIngress.privateDelta
      }
      when(needsBoundary(selectedIngress)) {
        RtSemanticAuditScaffold.check(!boundaryValid(preparedBoundaryIndex))
        boundaryValid(preparedBoundaryIndex) := true.B
        boundaryArmed(preparedBoundaryIndex) := false.B
        boundaryEntries(preparedBoundaryIndex).ownerRequestIndex := owner
        boundaryEntries(preparedBoundaryIndex).boundaryFacts := boundaryFormatter.io.facts
      }
      when(!needsPrivate(selectedIngress)) {
        controlReadyMask := controlReadyMask.bitSet(owner, true.B)
      }
    }.elsewhen(actionAck) {
      val nextPendingEmpty = Mux(selectPrivateAck,
        updatedAckState.privateAckPendingMask === 0.U,
        updatedAckState.publicAckPendingMask === 0.U)
      when(nextPendingEmpty) {
        controlReadyMask := controlReadyMask.bitSet(heldOwner, true.B)
      }
    }.elsewhen(actionFinalize) {
      controlReadyMask := controlReadyMask.bitSet(heldOwner, false.B)
      when(stageBoundary) {
        RtSemanticAuditScaffold.check(boundaryValid(boundaryIndex) && !boundaryArmed(boundaryIndex),
          "RT boundary entry must remain reserved until private commit completes")
        boundaryArmed(boundaryIndex) := true.B
      }
    }
  }

  when(actionFinalize) {
    RtSemanticAuditScaffold.check(io.controlRead.phase === RtRequestPhase.CommitWait ||
      io.controlRead.phase === RtRequestPhase.BoundaryWait)
    RtSemanticAuditScaffold.check(Mux(io.controlRead.phase === RtRequestPhase.CommitWait,
      finalCommit.privateAckPendingMask === 0.U,
      finalCommit.publicAckPendingMask === 0.U))
  }
}
