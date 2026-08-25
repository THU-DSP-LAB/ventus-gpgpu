/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled}

private object RtSimpleTransitionLogic {
  def baseOffer(
    params: RtCoreParams,
    header: RtUnitResultHeader,
    context: RtResultRouteContext,
    pdsAddress: UInt
  ): RtTransitionOffer = {
    val offer = Wire(new RtTransitionOffer(params))
    offer := 0.U.asTypeOf(offer)
    offer.header.requestControlIndex := header.requestControlIndex
    offer.header.producerKind := header.producerKind
    offer.header.resultKind := header.resultKind
    offer.header.transitionKind := RtTransitionKind.NextTarget
    offer.header.stackControlNext := context.postPopStackControl
    offer.header.readyTargetNext := RtTarget.FrontierControl
    offer.header.privateUpdateKind := RtPrivateUpdateKind.None
    offer.boundaryProjection.pdsBaseAddress := pdsAddress
    offer
  }

  def continueOrFinish(
    offer: RtTransitionOffer,
    context: RtResultRouteContext,
    stackInput: RtStackControlFields,
    committed: Bool
  ): Unit = {
    val stack = Wire(new RtStackControlFields)
    stack := stackInput
    stack.currentEntryValid := false.B
    val hasWork = stack.stackCount =/= 0.U
    val needsRecovery = stack.crossAs || stack.tlasLost || stack.blasLost
    offer.header.stackControlNext := RtStackControl.pack(stack)
    offer.header.readyTargetNext := Mux(hasWork,
      context.frontierSlotClass(stack.stackTopPtr), RtTarget.FrontierControl)
    when(!hasWork && !needsRecovery) {
      offer.header.transitionKind := RtTransitionKind.Terminal
      offer.compactResult := Mux(committed,
        RtCompactResult(RtCompactResult.ClosestHitReadyReason),
        RtCompactResult(RtCompactResult.MissReason))
    }
  }

  def fault(
    offer: RtTransitionOffer,
    pdsAddress: UInt,
    producerKind: UInt,
    resultKind: UInt,
    faultFacts: UInt
  ): Unit = {
    offer.header.transitionKind := RtTransitionKind.Fault
    offer.header.privateUpdateKind := RtPrivateUpdateKind.None
    offer.header.boundaryFactsValid := true.B
    offer.compactResult := RtCompactResult(RtCompactResult.FaultReason)
    offer.faultClass := faultFacts(103, 96)
    offer.boundaryProjection.kind := RtBoundaryProjectionKind.Fault
    offer.boundaryProjection.pdsBaseAddress := pdsAddress
    offer.boundaryProjection.faultProducerKind := producerKind
    offer.boundaryProjection.faultResultKind := resultKind
    offer.boundaryProjection.faultClass := faultFacts(103, 96)
    offer.boundaryProjection.faultOffendingReference := faultFacts(95, 32)
    offer.boundaryProjection.faultDetail := faultFacts(31, 0)
  }
}

/** Fixed Node templates.  NODE_MULTI_CHILD is rejected at this boundary and
  * must be transferred to RtComplexStackUnit instead. */
class RtNodeSimpleAdapter(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val result = Flipped(Decoupled(new RtNodeUnitResult(params)))
    val pdsAddress = Input(UInt(32.W))
    val offer = Decoupled(new RtTransitionOffer(params))
  })

  private val result = io.result.bits
  private val context = result.context
  private val kind = result.header.resultKind
  private val oldStack = RtStackControl.unpack(context.postPopStackControl)
  private val currentEntry = context.selectedFrontierEntry
  private val currentDomain = RtFrontierEntry.domain(currentEntry)
  private val activeLost = Mux(currentDomain, oldStack.blasLost, oldStack.tlasLost)
  private val activeBottomCount = Mux(oldStack.crossAs, 1.U, 0.U)
  private val needParent = activeLost && !result.recoveryFacts.root &&
    result.recoveryFacts.metadataValid && oldStack.stackCount === activeBottomCount
  private val offer = RtSimpleTransitionLogic.baseOffer(
    params, result.header, context, io.pdsAddress)

  when(kind === RtResultKind.FaultValue.U) {
    RtSimpleTransitionLogic.fault(offer, io.pdsAddress,
      result.header.producerKind, kind, result.faultFacts)
  }.elsewhen(kind === RtNodeResultKind.NoChildValue.U) {
    val next = Wire(new RtStackControlFields)
    next := oldStack
    next.currentEntryValid := false.B
    when(activeLost && result.recoveryFacts.root) {
      when(currentDomain) { next.blasLost := false.B }
        .otherwise { next.tlasLost := false.B }
    }
    when(needParent) {
      val parent = RtFrontierEntry.parentResume(
        result.recoveryFacts.parentNodeRef,
        currentDomain,
        result.recoveryFacts.parentChildAnchor)
      val byteShift = oldStack.currentEntrySlot << 3
      next.stackCount := oldStack.stackCount + 1.U
      next.stackTopPtr := oldStack.currentEntrySlot
      offer.header.stackControlNext := RtStackControl.pack(next)
      offer.header.readyTargetNext := RtTarget.FrontierControl
      offer.header.slotClassUpdateMask :=
        (1.U(6.W) << oldStack.currentEntrySlot)(5, 0)
      offer.header.slotClassUpdateData(oldStack.currentEntrySlot) := RtTarget.FrontierControl
      offer.header.privateUpdateKind := RtPrivateUpdateKind.FrontierDelta
      offer.privateDelta.fragmentValid := Mux(oldStack.currentEntrySlot < 4.U,
        "b0001".U, "b0010".U)
      offer.privateDelta.byteMask := ("hff".U(128.W) << byteShift)(127, 0)
      offer.privateDelta.data :=
        (parent.pad(1024) << (byteShift << 3))(1023, 0)
    }.otherwise {
      RtSimpleTransitionLogic.continueOrFinish(
        offer, context, next, context.hotControlSnapshot(8))
    }
  }.elsewhen(kind === RtNodeResultKind.SingleChildValue.U) {
    val child = result.payload.child(0)
    val childEntry = RtFrontierEntry.direct(child.childRef, currentDomain)
    val next = Wire(new RtStackControlFields)
    next := oldStack
    next.currentEntryValid := false.B
    when(activeLost && result.recoveryFacts.root) {
      when(currentDomain) { next.blasLost := false.B }
        .otherwise { next.tlasLost := false.B }
    }
    when(needParent) {
      val parentSlot = oldStack.currentEntrySlot
      val childSlot = Mux(parentSlot === 5.U, 0.U, parentSlot + 1.U)
      val parent = RtFrontierEntry.parentResume(
        result.recoveryFacts.parentNodeRef,
        currentDomain,
        result.recoveryFacts.parentChildAnchor)
      val parentByteShift = parentSlot << 3
      val childByteShift = childSlot << 3
      next.stackCount := oldStack.stackCount + 2.U
      next.stackTopPtr := childSlot
      offer.header.stackControlNext := RtStackControl.pack(next)
      offer.header.readyTargetNext := child.childKind
      offer.header.slotClassUpdateMask :=
        ((1.U(6.W) << parentSlot) | (1.U(6.W) << childSlot))(5, 0)
      offer.header.slotClassUpdateData(parentSlot) := RtTarget.FrontierControl
      offer.header.slotClassUpdateData(childSlot) := child.childKind
      offer.header.privateUpdateKind := RtPrivateUpdateKind.FrontierDelta
      offer.privateDelta.fragmentValid :=
        (1.U(4.W) << (parentSlot >> 2) | 1.U(4.W) << (childSlot >> 2))(3, 0)
      offer.privateDelta.byteMask :=
        (("hff".U(128.W) << parentByteShift) |
          ("hff".U(128.W) << childByteShift))(127, 0)
      offer.privateDelta.data :=
        ((parent.pad(1024) << (parentByteShift << 3)) |
          (childEntry.pad(1024) << (childByteShift << 3)))(1023, 0)
    }.otherwise {
      val byteShift = oldStack.currentEntrySlot << 3
      next.stackCount := oldStack.stackCount + 1.U
      next.stackTopPtr := oldStack.currentEntrySlot
      offer.header.stackControlNext := RtStackControl.pack(next)
      offer.header.readyTargetNext := child.childKind
      offer.header.slotClassUpdateMask :=
        (1.U(6.W) << oldStack.currentEntrySlot)(5, 0)
      offer.header.slotClassUpdateData(oldStack.currentEntrySlot) := child.childKind
      offer.header.privateUpdateKind := RtPrivateUpdateKind.FrontierDelta
      offer.privateDelta.fragmentValid := Mux(oldStack.currentEntrySlot < 4.U,
        "b0001".U, "b0010".U)
      offer.privateDelta.byteMask := ("hff".U(128.W) << byteShift)(127, 0)
      offer.privateDelta.data :=
        (childEntry.pad(1024) << (byteShift << 3))(1023, 0)
    }
  }.otherwise {
    RtSimpleTransitionLogic.fault(offer, io.pdsAddress,
      result.header.producerKind, kind,
      Cat("h09".U(8.W), 0.U(96.W)))
  }

  when(io.result.valid) {
    assert(kind =/= RtNodeResultKind.MultiChildValue.U,
      "NODE_MULTI_CHILD must enter the shared Complex Stack Unit")
    when(kind === RtNodeResultKind.NoChildValue.U) {
      assert(result.payload.childCount === 0.U && result.payload.childValidMask === 0.U)
    }
    when(kind === RtNodeResultKind.SingleChildValue.U) {
      assert(result.payload.childCount === 1.U && result.payload.childValidMask === 1.U)
    }
  }
  io.offer.valid := io.result.valid
  io.offer.bits := offer
  io.result.ready := io.offer.ready
}

class RtPrimitiveSimpleAdapter(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val result = Flipped(Decoupled(new RtPrimitiveUnitResult(params)))
    val pdsAddress = Input(UInt(32.W))
    val offer = Decoupled(new RtTransitionOffer(params))
  })

  private val result = io.result.bits
  private val context = result.context
  private val kind = result.header.resultKind
  private val primitive = result.payload
  private val oldStack = RtStackControl.unpack(context.postPopStackControl)
  private val offer = RtSimpleTransitionLogic.baseOffer(
    params, result.header, context, io.pdsAddress)

  when(kind === RtResultKind.FaultValue.U) {
    RtSimpleTransitionLogic.fault(offer, io.pdsAddress,
      result.header.producerKind, kind, result.faultFacts)
  }.elsewhen(kind === RtPrimitiveResultKind.NoCandidateValue.U) {
    RtSimpleTransitionLogic.continueOrFinish(
      offer, context, oldStack, context.hotControlSnapshot(8))
  }.elsewhen(kind === RtPrimitiveResultKind.AnyHitBoundaryValue.U ||
    kind === RtPrimitiveResultKind.IntersectionBoundaryValue.U) {
    val procedural = kind === RtPrimitiveResultKind.IntersectionBoundaryValue.U
    offer.header.transitionKind := RtTransitionKind.Boundary
    offer.header.boundaryFactsValid := true.B
    offer.boundaryProjection.kind := Mux(procedural,
      RtBoundaryProjectionKind.ProceduralCandidate,
      RtBoundaryProjectionKind.TriangleCandidate)
    offer.boundaryProjection.pdsBaseAddress := io.pdsAddress
    offer.boundaryProjection.primitive := primitive
    offer.compactResult := Mux(procedural,
      RtCompactResult(RtCompactResult.IntersectionRequiredReason),
      RtCompactResult(RtCompactResult.AnyHitRequiredReason))
  }.elsewhen(kind === RtPrimitiveResultKind.OpaqueCommitValue.U ||
    kind === RtPrimitiveResultKind.OpaqueCommitTerminateValue.U) {
    RtSimpleTransitionLogic.continueOrFinish(offer, context, oldStack, true.B)
    when(kind === RtPrimitiveResultKind.OpaqueCommitTerminateValue.U) {
      val empty = Wire(new RtStackControlFields)
      empty := 0.U.asTypeOf(empty)
      offer.header.stackControlNext := RtStackControl.pack(empty)
      offer.header.transitionKind := RtTransitionKind.Terminal
      offer.compactResult := RtCompactResult(RtCompactResult.ClosestHitReadyReason)
    }
    offer.header.privateUpdateKind := RtPrivateUpdateKind.PrimitiveCommitState
    offer.privateDelta.fragmentValid := "b0010".U
    offer.privateDelta.byteMask := (("hf".U(128.W) << 0x34) |
      ("hf".U(128.W) << 0x3c))(127, 0)
    offer.privateDelta.data :=
      (primitive.hitTBits.pad(1024) << (0x34 * 8)) |
      ((context.hotControlSnapshot | (1.U << 8)).pad(1024) << (0x3c * 8))
    offer.header.boundaryFactsValid := true.B
    offer.boundaryProjection.kind := RtBoundaryProjectionKind.CommittedTriangle
    offer.boundaryProjection.pdsBaseAddress := io.pdsAddress
    offer.boundaryProjection.primitive := primitive
  }.otherwise {
    RtSimpleTransitionLogic.fault(offer, io.pdsAddress,
      result.header.producerKind, kind, Cat("h09".U(8.W), 0.U(96.W)))
  }

  io.offer.valid := io.result.valid
  io.offer.bits := offer
  io.result.ready := io.offer.ready
}

/** Only INSTANCE_NO_BLAS_WORK and FAULT are fixed templates.  Both enter and
  * return transfer the producer holding owner to RtComplexStackUnit. */
class RtInstanceSimpleAdapter(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val result = Flipped(Decoupled(new RtInstanceUnitResult(params)))
    val pdsAddress = Input(UInt(32.W))
    val offer = Decoupled(new RtTransitionOffer(params))
  })

  private val result = io.result.bits
  private val kind = result.header.resultKind
  private val stack = RtStackControl.unpack(result.context.postPopStackControl)
  private val offer = RtSimpleTransitionLogic.baseOffer(
    params, result.header, result.context, io.pdsAddress)
  when(kind === RtResultKind.FaultValue.U) {
    RtSimpleTransitionLogic.fault(offer, io.pdsAddress,
      result.header.producerKind, kind, result.faultFacts)
  }.elsewhen(kind === RtInstanceResultKind.NoBlasWorkValue.U) {
    RtSimpleTransitionLogic.continueOrFinish(
      offer, result.context, stack, result.context.hotControlSnapshot(8))
  }.otherwise {
    RtSimpleTransitionLogic.fault(offer, io.pdsAddress,
      result.header.producerKind, kind, Cat("h09".U(8.W), 0.U(96.W)))
  }
  when(io.result.valid) {
    assert(kind =/= RtInstanceResultKind.EnterBlasValue.U &&
      kind =/= RtInstanceResultKind.ReturnTlasValue.U,
      "Instance enter/return must enter the shared Complex Stack Unit")
  }
  io.offer.valid := io.result.valid
  io.offer.bits := offer
  io.result.ready := io.offer.ready
}

class RtOperandFaultAdapter(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val result = Flipped(Decoupled(new RtOperandFaultResult(params)))
    val pdsAddress = Input(UInt(32.W))
    val offer = Decoupled(new RtTransitionOffer(params))
  })
  private val offer = RtSimpleTransitionLogic.baseOffer(
    params, io.result.bits.header, io.result.bits.context, io.pdsAddress)
  RtSimpleTransitionLogic.fault(offer, io.pdsAddress,
    io.result.bits.header.producerKind,
    io.result.bits.header.resultKind,
    io.result.bits.faultFacts)
  io.offer.valid := io.result.valid
  io.offer.bits := offer
  io.result.ready := io.offer.ready
}
