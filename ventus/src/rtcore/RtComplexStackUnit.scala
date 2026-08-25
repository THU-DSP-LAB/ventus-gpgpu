/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, Enum, MuxLookup, Queue}

private object RtComplexStackSource {
  val width = 2
  val Node = 0.U(width.W)
  val Instance = 1.U(width.W)
  val Frontier = 2.U(width.W)
}

/** Stack-local queue carrier.  This tagged union never crosses a producer
  * interface; it is the bounded transient storage owned by the shared complex
  * route engine after a producer-specific ingress handshake. */
private class RtComplexStackWork(params: RtCoreParams) extends Bundle {
  val source = UInt(RtComplexStackSource.width.W)
  val pdsAddress = UInt(32.W)
  val node = new RtNodeUnitResult(params)
  val instance = new RtInstanceUnitResult(params)
  val frontier = new RtComputeOperand(params)
}

/** Shared bounded multi-cycle engine for multi-child merge, cross-AS state and
  * explicit FRONTIER_CONTROL recovery/special operations. */
class RtComplexStackUnit(
  params: RtCoreParams,
  ingressDepth: Int = 4
) extends Module {
  require(ingressDepth > 0)
  val io = IO(new Bundle {
    val nodeResult = Flipped(Decoupled(new RtNodeUnitResult(params)))
    val nodePdsAddress = Input(UInt(32.W))
    val instanceResult = Flipped(Decoupled(new RtInstanceUnitResult(params)))
    val instancePdsAddress = Input(UInt(32.W))
    val frontierOperation = Flipped(Decoupled(new RtComputeOperand(params)))
    val frontierPdsAddress = Input(UInt(32.W))
    val offer = Decoupled(new RtTransitionOffer(params))
  })

  private val sourceQueues = Seq.fill(3)(Module(
    new Queue(new RtComplexStackWork(params), 1)))
  sourceQueues.foreach { queue =>
    queue.io.enq.valid := false.B
    queue.io.enq.bits := 0.U.asTypeOf(queue.io.enq.bits)
  }

  sourceQueues(0).io.enq.valid := io.nodeResult.valid
  sourceQueues(0).io.enq.bits.source := RtComplexStackSource.Node
  sourceQueues(0).io.enq.bits.pdsAddress := io.nodePdsAddress
  sourceQueues(0).io.enq.bits.node := io.nodeResult.bits
  io.nodeResult.ready := sourceQueues(0).io.enq.ready

  sourceQueues(1).io.enq.valid := io.instanceResult.valid
  sourceQueues(1).io.enq.bits.source := RtComplexStackSource.Instance
  sourceQueues(1).io.enq.bits.pdsAddress := io.instancePdsAddress
  sourceQueues(1).io.enq.bits.instance := io.instanceResult.bits
  io.instanceResult.ready := sourceQueues(1).io.enq.ready

  sourceQueues(2).io.enq.valid := io.frontierOperation.valid
  sourceQueues(2).io.enq.bits.source := RtComplexStackSource.Frontier
  sourceQueues(2).io.enq.bits.pdsAddress := io.frontierPdsAddress
  sourceQueues(2).io.enq.bits.frontier := io.frontierOperation.bits
  io.frontierOperation.ready := sourceQueues(2).io.enq.ready

  private val ingress = Module(new RtResettableRRArbiter(
    new RtComplexStackWork(params), 3))
  for (source <- 0 until 3) {
    ingress.io.in(source) <> sourceQueues(source).io.deq
  }

  private val queue = Module(new Queue(new RtComplexStackWork(params), ingressDepth))
  queue.io.enq <> ingress.io.out

  private val Seq(idle, execute, output) = Enum(3)
  private val state = RegInit(idle)
  private val work = Reg(new RtComplexStackWork(params))
  queue.io.deq.ready := state === idle
  when(queue.io.deq.fire) {
    work := queue.io.deq.bits
    state := execute
  }
  when(state === execute) { state := output }
  when(io.offer.fire) { state := idle }

  private def targetFromRef(ref: UInt): UInt = MuxLookup(ref(2, 0),
    RtTarget.FrontierControl)(Seq(
      1.U -> RtTarget.Node,
      2.U -> RtTarget.Primitive,
      3.U -> RtTarget.Instance,
      4.U -> RtTarget.Primitive
    ))

  private def writeFrontier(
    offer: RtTransitionOffer,
    entries: Vec[UInt],
    stack: RtStackControlFields,
    classes: Vec[UInt],
    updateKind: UInt
  ): Unit = {
    offer.header.stackControlNext := RtStackControl.pack(stack)
    offer.header.slotClassUpdateMask := "b111111".U
    offer.header.slotClassUpdateData := classes
    offer.header.readyTargetNext := classes(stack.stackTopPtr)
    offer.header.privateUpdateKind := updateKind
    offer.privateDelta.fragmentValid := "b0011".U
    offer.privateDelta.byteMask := ((BigInt(1) << 48) - 1).U
    offer.privateDelta.data := Cat(0.U(640.W), entries.asUInt)
  }

  private def driveFault(
    offer: RtTransitionOffer,
    pdsAddress: UInt,
    originalProducer: UInt,
    originalKind: UInt,
    faultFacts: UInt
  ): Unit = {
    offer.header.producerKind := RtProducerKind.Stack
    offer.header.resultKind := RtResultKind.FaultValue.U
    offer.header.transitionKind := RtTransitionKind.Fault
    offer.header.privateUpdateKind := RtPrivateUpdateKind.None
    offer.header.boundaryFactsValid := true.B
    offer.compactResult := RtCompactResult(RtCompactResult.FaultReason)
    offer.faultClass := faultFacts(103, 96)
    offer.boundaryProjection.kind := RtBoundaryProjectionKind.Fault
    offer.boundaryProjection.pdsBaseAddress := pdsAddress
    offer.boundaryProjection.faultProducerKind := originalProducer
    offer.boundaryProjection.faultResultKind := originalKind
    offer.boundaryProjection.faultClass := faultFacts(103, 96)
    offer.boundaryProjection.faultOffendingReference := faultFacts(95, 32)
    offer.boundaryProjection.faultDetail := faultFacts(31, 0)
  }

  private val offer = Wire(new RtTransitionOffer(params))
  offer := 0.U.asTypeOf(offer)
  offer.header.producerKind := RtProducerKind.Stack
  offer.header.resultKind := RtStackResultKind.FrontierNextValue.U
  offer.header.transitionKind := RtTransitionKind.NextTarget
  offer.header.readyTargetNext := RtTarget.FrontierControl
  offer.header.privateUpdateKind := RtPrivateUpdateKind.None
  offer.boundaryProjection.pdsBaseAddress := work.pdsAddress

  when(work.source === RtComplexStackSource.Node) {
    val result = work.node
    val context = result.context
    val node = result.payload
    val oldStack = RtStackControl.unpack(context.postPopStackControl)
    val snapshotEntries = result.frontierSnapshot.asTypeOf(Vec(6, UInt(64.W)))
    val currentEntry = context.selectedFrontierEntry
    val currentDomain = RtFrontierEntry.domain(currentEntry)
    val activeLost = Mux(currentDomain, oldStack.blasLost, oldStack.tlasLost)
    val activeBottomCount = Mux(oldStack.crossAs, 1.U, 0.U)
    val needParent = activeLost && !result.recoveryFacts.root &&
      result.recoveryFacts.metadataValid && oldStack.stackCount === activeBottomCount
    val parentCursor = RtFrontierEntry.parentResume(
      result.recoveryFacts.parentNodeRef,
      currentDomain,
      result.recoveryFacts.parentChildAnchor)

    val oldLogicalEntries = Wire(Vec(6, UInt(64.W)))
    val oldLogicalClasses = Wire(Vec(6, UInt(RtTarget.width.W)))
    for (depth <- 0 until 6) {
      val rawPhysical = oldStack.stackTopPtr +& 6.U - depth.U
      val physical = Mux(rawPhysical >= 6.U,
        rawPhysical - 6.U, rawPhysical)(2, 0)
      oldLogicalEntries(depth) := snapshotEntries(physical)
      oldLogicalClasses(depth) := context.frontierSlotClass(physical)
    }

    val baseCount = oldStack.stackCount +& needParent.asUInt
    val total = node.childCount +& baseCount
    val mergedEntries = Wire(Vec(6, UInt(64.W)))
    val mergedClasses = Wire(Vec(6, UInt(RtTarget.width.W)))
    mergedEntries.foreach(_ := 0.U)
    mergedClasses.foreach(_ := RtTarget.FrontierControl)
    for (depth <- 0 until 6) {
      val childAtDepth = depth.U < node.childCount
      val baseDepth = depth.U - node.childCount
      val parentAtDepth = needParent && baseDepth === 0.U
      val oldDepth = baseDepth - needParent.asUInt
      val selectedChild = node.child(depth min 3)
      when(childAtDepth) {
        mergedEntries(5 - depth) := RtFrontierEntry.direct(
          selectedChild.childRef, selectedChild.domain)
        mergedClasses(5 - depth) := selectedChild.childKind
      }.elsewhen(parentAtDepth) {
        mergedEntries(5 - depth) := parentCursor
        mergedClasses(5 - depth) := RtTarget.FrontierControl
      }.elsewhen(oldDepth < oldStack.stackCount) {
        mergedEntries(5 - depth) := oldLogicalEntries(oldDepth)
        mergedClasses(5 - depth) := oldLogicalClasses(oldDepth)
      }
    }

    val overflowEntries = Wire(Vec(6, UInt(64.W)))
    val overflowClasses = Wire(Vec(6, UInt(RtTarget.width.W)))
    overflowEntries.foreach(_ := 0.U)
    overflowClasses.foreach(_ := RtTarget.FrontierControl)
    val replayCursor = RtFrontierEntry.sameNodeReplay(
      currentEntry(31, 0), currentDomain, node.child(0).childSlot)
    overflowEntries(5) := RtFrontierEntry.direct(node.child(0).childRef, currentDomain)
    overflowClasses(5) := node.child(0).childKind
    overflowEntries(4) := replayCursor
    overflowClasses(4) := RtTarget.FrontierControl

    val oldOrdinaryCount = Mux(oldStack.crossAs,
      oldStack.stackCount - 1.U, oldStack.stackCount)
    val rootKeep = Mux(oldStack.crossAs, 3.U, 4.U)
    val nonRootKeep = Mux(oldStack.crossAs, 2.U, 3.U)
    val keepLimit = Mux(result.recoveryFacts.root, rootKeep, nonRootKeep)
    val keepOrdinary = Mux(oldOrdinaryCount > keepLimit, keepLimit, oldOrdinaryCount)

    when(oldStack.crossAs) {
      when(result.recoveryFacts.root) {
        for (depth <- 0 until 3) {
          when(depth.U < keepOrdinary) {
            overflowEntries(3 - depth) := oldLogicalEntries(depth)
            overflowClasses(3 - depth) := oldLogicalClasses(depth)
          }
        }
        val returnSlot = 3.U - keepOrdinary
        overflowEntries(returnSlot) := oldLogicalEntries(oldStack.stackCount - 1.U)
        overflowClasses(returnSlot) := RtTarget.FrontierControl
      }.otherwise {
        when(keepOrdinary === 0.U) {
          overflowEntries(3) := parentCursor
          overflowEntries(2) := oldLogicalEntries(oldStack.stackCount - 1.U)
        }.elsewhen(keepOrdinary === 1.U) {
          overflowEntries(3) := oldLogicalEntries(0)
          overflowClasses(3) := oldLogicalClasses(0)
          overflowEntries(2) := parentCursor
          overflowEntries(1) := oldLogicalEntries(oldStack.stackCount - 1.U)
        }.otherwise {
          overflowEntries(3) := oldLogicalEntries(0)
          overflowClasses(3) := oldLogicalClasses(0)
          overflowEntries(2) := oldLogicalEntries(1)
          overflowClasses(2) := oldLogicalClasses(1)
          overflowEntries(1) := parentCursor
          overflowEntries(0) := oldLogicalEntries(oldStack.stackCount - 1.U)
        }
      }
    }.otherwise {
      when(result.recoveryFacts.root) {
        for (depth <- 0 until 4) {
          when(depth.U < keepOrdinary) {
            overflowEntries(3 - depth) := oldLogicalEntries(depth)
            overflowClasses(3 - depth) := oldLogicalClasses(depth)
          }
        }
      }.otherwise {
        when(keepOrdinary === 0.U) {
          overflowEntries(3) := parentCursor
        }.elsewhen(keepOrdinary === 1.U) {
          overflowEntries(3) := oldLogicalEntries(0)
          overflowClasses(3) := oldLogicalClasses(0)
          overflowEntries(2) := parentCursor
        }.elsewhen(keepOrdinary === 2.U) {
          overflowEntries(3) := oldLogicalEntries(0)
          overflowClasses(3) := oldLogicalClasses(0)
          overflowEntries(2) := oldLogicalEntries(1)
          overflowClasses(2) := oldLogicalClasses(1)
          overflowEntries(1) := parentCursor
        }.otherwise {
          overflowEntries(3) := oldLogicalEntries(0)
          overflowClasses(3) := oldLogicalClasses(0)
          overflowEntries(2) := oldLogicalEntries(1)
          overflowClasses(2) := oldLogicalClasses(1)
          overflowEntries(1) := oldLogicalEntries(2)
          overflowClasses(1) := oldLogicalClasses(2)
          overflowEntries(0) := parentCursor
        }
      }
    }

    val overflowCount = 2.U + keepOrdinary +
      (!result.recoveryFacts.root).asUInt + oldStack.crossAs.asUInt
    val next = Wire(new RtStackControlFields)
    next := oldStack
    next.stackCount := Mux(total > 6.U, overflowCount, total)
    next.stackTopPtr := Mux(next.stackCount === 0.U, 0.U, 5.U)
    next.currentEntryValid := false.B
    when(activeLost && result.recoveryFacts.root) {
      when(currentDomain) { next.blasLost := false.B }
        .otherwise { next.tlasLost := false.B }
    }
    when(total > 6.U) {
      when(currentDomain) { next.blasLost := true.B }
        .otherwise { next.tlasLost := true.B }
    }
    val finalEntries = Mux(total > 6.U, overflowEntries, mergedEntries)
    val finalClasses = Mux(total > 6.U, overflowClasses, mergedClasses)
    offer.header.requestControlIndex := result.header.requestControlIndex
    offer.header.resultKind := RtStackResultKind.FrontierNextValue.U
    writeFrontier(offer, finalEntries, next, finalClasses,
      RtPrivateUpdateKind.FrontierDelta)

    when(state === output) {
      assert(result.header.resultKind === RtNodeResultKind.MultiChildValue.U)
      assert(node.childCount >= 2.U && node.childCount <= 4.U)
      assert(node.childValidMask === ((1.U(5.W) << node.childCount) - 1.U)(3, 0))
    }
  }.elsewhen(work.source === RtComplexStackSource.Instance) {
    val result = work.instance
    val context = result.context
    val oldStack = RtStackControl.unpack(context.postPopStackControl)
    val enter = result.payload.asTypeOf(new RtInstanceEnterPayload)
    val returned = result.payload.asTypeOf(new RtInstanceReturnPayload)
    offer.header.requestControlIndex := result.header.requestControlIndex

    when(result.header.resultKind === RtInstanceResultKind.EnterBlasValue.U) {
      val entries = Wire(Vec(6, UInt(64.W)))
      val classes = Wire(Vec(6, UInt(RtTarget.width.W)))
      entries.foreach(_ := 0.U)
      classes.foreach(_ := RtTarget.Node)
      val triggeringInstance = context.selectedFrontierEntry
      entries(5) := enter.blasRootEntry
      entries(4) := RtFrontierEntry.crossAsReturn(triggeringInstance(31, 0))
      classes(5) := targetFromRef(enter.blasRootEntry(31, 0))
      classes(4) := RtTarget.FrontierControl
      val next = Wire(new RtStackControlFields)
      next := 0.U.asTypeOf(next)
      next.stackCount := 2.U
      next.stackTopPtr := 5.U
      next.crossAs := true.B
      next.tlasLost := true.B
      offer.header.resultKind := RtStackResultKind.InstanceEnterNextValue.U
      writeFrontier(offer, entries, next, classes,
        RtPrivateUpdateKind.InstanceEnterState)
      offer.privateDelta.fragmentValid := "b1111".U
      offer.privateDelta.byteMask := (((BigInt(1) << 48) - 1) |
        (((BigInt(1) << 68) - 1) << 60)).U(128.W)
      val enterHot = Cat(0.U(15.W), enter.parallelAxisMask, enter.instanceFlags,
        1.B, context.hotControlSnapshot(8), context.hotControlSnapshot(7, 0))
      offer.privateDelta.data := Cat(0.U(640.W), entries.asUInt) |
        (enter.objectOrigin.asUInt.pad(1024) << (0x40 * 8)) |
        (enter.objectInverse.asUInt.pad(1024) << (0x4c * 8)) |
        (enter.blasBase.pad(1024) << (0x58 * 8)) |
        (enter.objectDirection.asUInt.pad(1024) << (0x60 * 8)) |
        (enter.instanceSbtContribution.pad(1024) << (0x6c * 8)) |
        (enter.instanceMetadataRef.pad(1024) << (0x70 * 8)) |
        (enter.instanceIndex.pad(1024) << (0x78 * 8)) |
        (enter.instanceCustomIndex.pad(1024) << (0x7c * 8)) |
        (enterHot.pad(1024) << (0x3c * 8))
    }.elsewhen(result.header.resultKind === RtInstanceResultKind.ReturnTlasValue.U) {
      val entries = Wire(Vec(6, UInt(64.W)))
      val classes = Wire(Vec(6, UInt(RtTarget.width.W)))
      entries.foreach(_ := 0.U)
      classes.foreach(_ := RtTarget.Node)
      val hasParent = !returned.rootSentinel
      entries(5) := RtFrontierEntry.parentResume(
        returned.parentNodeRef, false.B, returned.parentChildAnchor)
      classes(5) := RtTarget.FrontierControl
      val next = Wire(new RtStackControlFields)
      next := 0.U.asTypeOf(next)
      next.stackCount := Mux(hasParent, 1.U, 0.U)
      next.stackTopPtr := Mux(hasParent, 5.U, 0.U)
      next.tlasLost := hasParent
      offer.header.resultKind := Mux(hasParent,
        RtStackResultKind.InstanceReturnNextValue.U,
        Mux(context.hotControlSnapshot(8),
          RtStackResultKind.TerminalHitValue.U,
          RtStackResultKind.TerminalMissValue.U))
      writeFrontier(offer, entries, next, classes,
        RtPrivateUpdateKind.InstanceReturnState)
      offer.privateDelta.fragmentValid := "b1111".U
      offer.privateDelta.byteMask := (((BigInt(1) << 48) - 1) |
        (((BigInt(1) << 68) - 1) << 60)).U(128.W)
      val returnHot = Cat(0.U(15.W), returned.parallelAxisMask, 0.U(5.W),
        context.hotControlSnapshot(8), context.hotControlSnapshot(7, 0))
      offer.privateDelta.data := Cat(0.U(640.W), entries.asUInt) |
        (returned.worldOrigin.asUInt.pad(1024) << (0x40 * 8)) |
        (returned.worldInverse.asUInt.pad(1024) << (0x4c * 8)) |
        (returned.tlasBase.pad(1024) << (0x58 * 8)) |
        (returned.worldDirection.asUInt.pad(1024) << (0x60 * 8)) |
        (returnHot.pad(1024) << (0x3c * 8))
      when(!hasParent) {
        offer.header.transitionKind := RtTransitionKind.Terminal
        offer.header.privateUpdateKind := RtPrivateUpdateKind.None
        offer.privateDelta := 0.U.asTypeOf(offer.privateDelta)
        offer.compactResult := Mux(context.hotControlSnapshot(8),
          RtCompactResult(RtCompactResult.ClosestHitReadyReason),
          RtCompactResult(RtCompactResult.MissReason))
      }
    }.otherwise {
      driveFault(offer, work.pdsAddress, result.header.producerKind,
        result.header.resultKind, Cat("h09".U(8.W), 0.U(96.W)))
    }
  }.otherwise {
    val operation = work.frontier
    val stack = RtStackControl.unpack(operation.control.stackControl)
    val selected = operation.selectedFrontierEntry
    val selectedKind = RtFrontierEntry.kind(selected)
    val directTarget = targetFromRef(selected(31, 0))
    val selectedTarget = MuxLookup(selectedKind,
      RtTarget.FrontierControl)(Seq(
        RtFrontierEntryKind.Direct -> directTarget,
        RtFrontierEntryKind.SameNodeReplay -> RtTarget.Node,
        RtFrontierEntryKind.ParentResume -> RtTarget.Node,
        RtFrontierEntryKind.CrossAsReturn -> RtTarget.Instance))
    val directMalformed = selectedKind === RtFrontierEntryKind.Direct &&
      (selected(2, 0) === 0.U || selected(2, 0) > 4.U ||
        RtFrontierEntry.anchorValid(selected) || RtFrontierEntry.inclusive(selected) ||
        RtFrontierEntry.domain(selected) =/= stack.crossAs)
    val sameNodeMalformed = selectedKind === RtFrontierEntryKind.SameNodeReplay &&
      (selected(2, 0) =/= 1.U || selected(6, 3).orR ||
        RtFrontierEntry.domain(selected) =/= stack.crossAs ||
        (RtFrontierEntry.inclusive(selected) && !RtFrontierEntry.anchorValid(selected)))
    val parentMalformed = selectedKind === RtFrontierEntryKind.ParentResume &&
      (selected(2, 0) =/= 1.U || selected(6, 3).orR ||
        RtFrontierEntry.domain(selected) =/= stack.crossAs ||
        !RtFrontierEntry.anchorValid(selected) || RtFrontierEntry.inclusive(selected))
    val returnMalformed = selectedKind === RtFrontierEntryKind.CrossAsReturn &&
      (!stack.crossAs || stack.stackCount =/= 1.U ||
        RtFrontierEntry.domain(selected) || selected(2, 0) =/= 3.U ||
        selected(6, 3).orR || RtFrontierEntry.childAnchor(selected).orR ||
        RtFrontierEntry.anchorValid(selected) || RtFrontierEntry.inclusive(selected))
    val selectedMalformed = stack.stackCount =/= 0.U &&
      (RtFrontierEntry.reservedMalformed(selected) || directMalformed ||
        sameNodeMalformed || parentMalformed || returnMalformed)
    val recoveryMalformed = stack.stackCount === 0.U &&
      (stack.crossAs || stack.tlasLost || stack.blasLost)
    val returnBeforeBlasRecovery = stack.crossAs && stack.stackCount === 1.U &&
      stack.blasLost
    val fault = operation.accessFault || recoveryMalformed || selectedMalformed ||
      stack.currentEntryValid || returnBeforeBlasRecovery

    offer.header.requestControlIndex := operation.requestControlIndex
    offer.header.stackControlNext := operation.control.stackControl
    offer.header.readyTargetNext := selectedTarget
    when(stack.stackCount === 0.U) {
      offer.header.transitionKind := RtTransitionKind.Terminal
      offer.header.resultKind := Mux(
        RtPrivateLayout.word(operation.privateData, 0x3c)(8),
        RtStackResultKind.TerminalHitValue.U,
        RtStackResultKind.TerminalMissValue.U)
      offer.compactResult := Mux(
        RtPrivateLayout.word(operation.privateData, 0x3c)(8),
        RtCompactResult(RtCompactResult.ClosestHitReadyReason),
        RtCompactResult(RtCompactResult.MissReason))
    }
    when(fault) {
      driveFault(offer, work.pdsAddress, RtProducerKind.Stack,
        RtResultKind.FaultValue.U,
        Cat(Mux(operation.accessFault, operation.faultClass, "h09".U(8.W)),
          0.U(96.W)))
    }
  }

  io.offer.valid := state === output
  io.offer.bits := offer
}
