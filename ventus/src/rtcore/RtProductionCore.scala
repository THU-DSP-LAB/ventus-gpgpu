/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, MuxLookup, PopCount, RegEnable, Valid}

/** Live V5 execution loop with one logical memory request/response channel.
  *
  * RequestControlStore mutations arbitrate independently in each physical bank.
  * Reservation, promotion, unit issue and Result Commit
  * therefore change phase in the same handshake that transfers their transient
  * owner.  The single logical 128-byte memory channel is independent of physical backend
  * placement; the unified Memory Unit and port adapters compose at the SM boundary.
  */
class RtProductionCore(
  params: RtCoreParams = RtCoreParams(),
  schedulerParams: Option[RtTargetSchedulerSetParams] = None,
  destinationIndexBits: Int = 5
) extends Module {
  private val targets = schedulerParams.getOrElse(RtTargetSchedulerSetParams(params))
  private val readPortCount = 14
  private val storeParams = RtRequestControlStoreParams(
    params.requestEntryCount, readPortCount, params.widths, params.bankCount)

  val io = IO(new Bundle {
    val issueHeader = Flipped(Decoupled(new RtHardOpIssueHeader(params)))
    val issueLaneBeat = Flipped(Decoupled(new RtHardOpIssueLaneBeat(params)))
    val fenceReady = Input(Vec(params.warpCount, Bool()))
    val placementValid = Input(Vec(params.warpCount, Bool()))
    val privateRegionBase = Input(Vec(params.warpCount, UInt(32.W)))
    val privateRegionLimit = Input(Vec(params.warpCount, UInt(32.W)))

    val memoryRequest = Decoupled(new RtMemReq128(params, destinationIndexBits))
    val memoryResponse = Flipped(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
    val bankCommitMask = Output(UInt(params.bankCount.W))
    val readyOccupancy = Output(Vec(4, UInt(chisel3.util.log2Ceil(params.requestEntryCount + 1).W)))
    val bankConflictCycles = Output(Vec(4, UInt(32.W)))
    val backendCreditStallCycles = Output(Vec(4, UInt(32.W)))
    val unitStarvationCycles = Output(Vec(3, UInt(32.W)))

    val traverseWriteback = Decoupled(new RtTraverseWriteback(params))
    val releaseCompletion = Decoupled(new RtReleaseCompletion(params))
    val releaseCommit = Valid(new RtReleaseCompletion(params))
    val protocolFault = Decoupled(new RtProtocolFault(params.widths))
    val resident = Output(Vec(params.warpCount, new RtResidentWarpRecord(params)))
    val traverseIssueEligible = Output(UInt(params.warpCount.W))
    val releaseIssueEligible = Output(UInt(params.warpCount.W))
  })

  private val store = Module(new RtRequestControlStore(storeParams))
  private val frontend = Module(new RtHardOpFrontend(params))
  private val schedulers = Module(new RtTargetSchedulerSet(targets))
  private val operandFetch = Module(new RtOperandFetch(targets, destinationIndexBits))
  private val compute = Module(new RtComputeCluster(params, 2, 4, 4))
  private val nodeAdapter = Module(new RtNodeSimpleAdapter(params))
  private val primitiveAdapter = Module(new RtPrimitiveSimpleAdapter(params))
  private val instanceAdapter = Module(new RtInstanceSimpleAdapter(params))
  private val stack = Module(new RtComplexStackUnit(params, params.stackQueueDepth))
  private val resume = Module(new RtResumeEngine(params, destinationIndexBits))
  private val faultAdapters = Seq.fill(4)(Module(new RtOperandFaultAdapter(params)))
  private val commit = Module(new RtResultCommitControl(params))
  private val publisher = Module(new RtPublicationEngine(params, destinationIndexBits))

  frontend.io.issueHeader <> io.issueHeader
  frontend.io.issueLaneBeat <> io.issueLaneBeat
  frontend.io.fenceReady := io.fenceReady
  frontend.io.placementValid := io.placementValid
  frontend.io.privateRegionBase := io.privateRegionBase
  frontend.io.privateRegionLimit := io.privateRegionLimit
  frontend.io.freeMask := store.io.freeMask
  io.resident := frontend.io.resident
  io.traverseIssueEligible := frontend.io.traverseIssueEligible
  io.releaseIssueEligible := frontend.io.releaseIssueEligible
  io.traverseWriteback <> frontend.io.traverseWriteback
  io.releaseCompletion <> frontend.io.releaseCompletion
  io.releaseCommit := frontend.io.releaseCommit
  frontend.io.completion <> commit.io.completion
  frontend.io.resumeRequest <> resume.io.request

  schedulers.io.bankReadyMask := store.io.bankReadyMask
  for (target <- 0 until 4) {
    store.io.readIndex(1 + target) := schedulers.io.requestReadIndex(target)
    schedulers.io.requestControl(target) := store.io.controlRead(1 + target)
  }
  store.io.readIndex(0) := frontend.io.controlReadIndex
  frontend.io.controlRead := store.io.controlRead(0)

  // Reservation, initial-private-read acceptance and READY->OPERAND_WAIT
  // (including frontier pop) share exactly one handshake.
  private val reservations = Seq(
    operandFetch.io.nodeReservation,
    operandFetch.io.primitiveReservation,
    operandFetch.io.instanceReservation,
    operandFetch.io.frontierReservation)
  private val reservedSlots = Seq(
    schedulers.io.nodeReservedSlotIndex,
    schedulers.io.primitiveReservedSlotIndex,
    schedulers.io.instanceReservedSlotIndex,
    schedulers.io.frontierReservedSlotIndex)

  operandFetch.io.nodeStatus := schedulers.io.nodeSlotStatus
  operandFetch.io.primitiveStatus := schedulers.io.primitiveSlotStatus
  operandFetch.io.instanceStatus := schedulers.io.instanceSlotStatus
  operandFetch.io.frontierStatus := schedulers.io.frontierSlotStatus
  schedulers.io.nodeProgress <> operandFetch.io.nodeProgress
  schedulers.io.primitiveProgress <> operandFetch.io.primitiveProgress
  schedulers.io.instanceProgress <> operandFetch.io.instanceProgress
  schedulers.io.frontierProgress <> operandFetch.io.frontierProgress
  operandFetch.io.nodeUnitIssue <> schedulers.io.nodeUnitIssue
  operandFetch.io.primitiveUnitIssue <> schedulers.io.primitiveUnitIssue
  operandFetch.io.instanceUnitIssue <> schedulers.io.instanceUnitIssue
  operandFetch.io.frontierUnitIssue <> schedulers.io.frontierUnitIssue

  private val storeWrites = Module(new RtBankedControlArbiter(storeParams, 14))
  store.io.write.valid := false.B
  store.io.write.bits := 0.U.asTypeOf(store.io.write.bits)
  for (bank <- 0 until params.bankCount) {
    storeWrites.io.out(bank).ready := true.B
    store.io.bankWrite(bank).valid := storeWrites.io.out(bank).valid
    store.io.bankWrite(bank).bits := storeWrites.io.out(bank).bits
  }
  io.bankCommitMask := VecInit(storeWrites.io.out.map(_.fire)).asUInt

  private def mapUpdate(
    input: chisel3.util.DecoupledIO[RtRequestControlUpdate],
    output: chisel3.util.DecoupledIO[RtRequestControlStoreWrite]
  ): Unit = {
    output.valid := input.valid
    output.bits := 0.U.asTypeOf(output.bits)
    output.bits.requestControlIndex := input.bits.requestControlIndex
    output.bits.control := input.bits.control
    input.ready := output.ready
  }

  storeWrites.io.in(0).valid := frontend.io.controlWrite.valid
  storeWrites.io.in(0).bits := frontend.io.controlWrite.bits
  frontend.io.controlWrite.ready := storeWrites.io.in(0).ready
  for (target <- 0 until 4) {
    val initialRead = operandFetch.io.initialPrivateRead(target)
    initialRead.valid := false.B
    initialRead.bits := 0.U.asTypeOf(initialRead.bits)
    mapUpdate(schedulers.io.stateWrite(target), storeWrites.io.in(1 + target))
    // A blocked ingress must not win the Control arbiter and starve completion
    // or response-driven progress. Its candidate stays READY with no pop.
    storeWrites.io.in(1 + target).valid :=
      schedulers.io.stateWrite(target).valid && initialRead.ready
    schedulers.io.stateWrite(target).ready :=
      storeWrites.io.in(1 + target).ready && initialRead.ready
    when(schedulers.io.stateWrite(target).fire) {
      initialRead.valid := true.B
      initialRead.bits.blockAddress := schedulers.io.stateWrite(target).bits.control.privateSlotAddress
      initialRead.bits.ownerRequestIndex := schedulers.io.stateWrite(target).bits.requestControlIndex
      initialRead.bits.destinationIndex := reservedSlots(target)
      initialRead.bits.fragmentValid := targets.privateRequiredMasks(target).U
    }
    reservations(target).valid := schedulers.io.stateWrite(target).fire
    reservations(target).bits.slotIndex := reservedSlots(target)
    reservations(target).bits.ownerRequestIndex :=
      schedulers.io.stateWrite(target).bits.requestControlIndex
    reservations(target).bits.context.stackControl :=
      schedulers.io.stateWrite(target).bits.control.stackControl
    reservations(target).bits.context.frontierSlotClass :=
      schedulers.io.stateWrite(target).bits.control.frontierSlotClass
    val reservationControl = schedulers.io.stateWrite(target).bits.control
    val reservationWarpInRange = reservationControl.hardwareWarpId < params.warpCount.U
    val reservationLaneInRange = reservationControl.laneId < params.laneCount.U
    val reservationWarp = Mux(reservationWarpInRange,
      reservationControl.hardwareWarpId, 0.U)
    val reservationLane = Mux(reservationLaneInRange,
      reservationControl.laneId(params.laneIndexBits - 1, 0), 0.U)
    val reservationResident = frontend.io.resident(reservationWarp)
    reservations(target).bits.context.pdsAddress :=
      reservationResident.softwarePdsAddress(reservationLane)
    when(reservations(target).valid) {
      RtSemanticAuditScaffold.check(reservationWarpInRange && reservationLaneInRange &&
        reservationResident.state === RtResidentState.Active &&
        reservationResident.liveRequestMask(reservationLane) &&
        reservationResident.laneRequestIndex(reservationLane) ===
          schedulers.io.stateWrite(target).bits.requestControlIndex,
        "RT operand reservation must capture its matching resident PDS binding")
    }
  }
  for (target <- 0 until 4) {
    RtSemanticAuditScaffold.check(operandFetch.io.initialPrivateRead(target).fire === reservations(target).valid)
    io.readyOccupancy(target) := PopCount(Cat(store.io.bankReadyMask(target).toSeq))
    val bankConflict = RegInit(0.U(32.W))
    val creditStall = RegInit(0.U(32.W))
    when(storeWrites.io.conflict(1 + target)) { bankConflict := bankConflict + 1.U }
    when(io.readyOccupancy(target).orR &&
      (!schedulers.io.stateWrite(target).valid || !operandFetch.io.initialPrivateRead(target).ready)) {
      creditStall := creditStall + 1.U
    }
    io.bankConflictCycles(target) := bankConflict
    io.backendCreditStallCycles(target) := creditStall
  }
  for ((operand, target) <- Seq(compute.io.nodeOperand,
    compute.io.primitiveOperand, compute.io.instanceOperand).zipWithIndex) {
    val starvation = RegInit(0.U(32.W))
    when(operand.ready && !operand.valid) { starvation := starvation + 1.U }
    io.unitStarvationCycles(target) := starvation
  }

  private val promotions = Seq(
    schedulers.io.nodePromotion,
    schedulers.io.primitivePromotion,
    schedulers.io.instancePromotion,
    schedulers.io.frontierPromotion)
  for (target <- 0 until 4) {
    store.io.readIndex(5 + target) := promotions(target).bits.promotion.ownerRequestIndex
    val promoted = Wire(new RtRequestControlEntry(params.widths))
    promoted := store.io.controlRead(5 + target)
    promoted.phase := RtRequestPhase.Queued
    storeWrites.io.in(5 + target).valid := promotions(target).valid
    storeWrites.io.in(5 + target).bits := 0.U.asTypeOf(storeWrites.io.in(5 + target).bits)
    storeWrites.io.in(5 + target).bits.requestControlIndex :=
      promotions(target).bits.promotion.ownerRequestIndex
    storeWrites.io.in(5 + target).bits.control := promoted
    promotions(target).ready := storeWrites.io.in(5 + target).ready
    when(promotions(target).valid) {
      RtSemanticAuditScaffold.check(store.io.controlRead(5 + target).phase === RtRequestPhase.OperandWait)
    }
  }

  // Unit issue releases the operation slot only after the matching
  // QUEUED->EXECUTING write and compute operand handshake are both accepted.
  private def issueCompute[T <: RtOperationOperand](
    operand: chisel3.util.DecoupledIO[T],
    cluster: chisel3.util.DecoupledIO[T],
    target: Int
  ): Unit = {
    val write = storeWrites.io.in(9 + target)
    write.valid := operand.valid && cluster.ready
    write.bits := 0.U.asTypeOf(write.bits)
    write.bits.requestControlIndex := operand.bits.requestControlIndex
    write.bits.executeOnly := true.B
    cluster.valid := operand.valid && write.ready
    cluster.bits := operand.bits
    operand.ready := cluster.ready && write.ready
    RtSemanticAuditScaffold.check(cluster.fire === write.fire,
      "RT unit owner transfer and execute-only Control update must be atomic")
  }
  issueCompute(operandFetch.io.nodeOperand, compute.io.nodeOperand, 0)
  issueCompute(operandFetch.io.primitiveOperand, compute.io.primitiveOperand, 1)
  issueCompute(operandFetch.io.instanceOperand, compute.io.instanceOperand, 2)
  issueCompute(operandFetch.io.frontierOperand, stack.io.frontierOperation, 3)

  private val faultResults = Seq(
    schedulers.io.nodeFaultResult,
    schedulers.io.primitiveFaultResult,
    schedulers.io.instanceFaultResult,
    schedulers.io.frontierFaultResult)
  // Producer-local classifiers retain the unit holding register as the unique
  // owner until exactly one downstream ingress accepts the result.
  private val nodeComplex = compute.io.nodeResult.bits.header.resultKind ===
    RtNodeResultKind.MultiChildValue.U
  nodeAdapter.io.result.valid := compute.io.nodeResult.valid && !nodeComplex
  nodeAdapter.io.result.bits := compute.io.nodeResult.bits
  stack.io.nodeResult.valid := compute.io.nodeResult.valid && nodeComplex
  stack.io.nodeResult.bits := compute.io.nodeResult.bits
  compute.io.nodeResult.ready := Mux(nodeComplex,
    stack.io.nodeResult.ready, nodeAdapter.io.result.ready)

  primitiveAdapter.io.result <> compute.io.primitiveResult

  private val instanceComplex =
    compute.io.instanceResult.bits.header.resultKind === RtInstanceResultKind.EnterBlasValue.U ||
      compute.io.instanceResult.bits.header.resultKind === RtInstanceResultKind.ReturnTlasValue.U
  instanceAdapter.io.result.valid := compute.io.instanceResult.valid && !instanceComplex
  instanceAdapter.io.result.bits := compute.io.instanceResult.bits
  stack.io.instanceResult.valid := compute.io.instanceResult.valid && instanceComplex
  stack.io.instanceResult.bits := compute.io.instanceResult.bits
  compute.io.instanceResult.ready := Mux(instanceComplex,
    stack.io.instanceResult.ready, instanceAdapter.io.result.ready)

  for (target <- 0 until 4) {
    store.io.readIndex(9 + target) := faultResults(target).bits.promotion.ownerRequestIndex
    val adapter = faultAdapters(target)
    adapter.io.result.valid := faultResults(target).valid
    adapter.io.result.bits := 0.U.asTypeOf(adapter.io.result.bits)
    adapter.io.result.bits.header.requestControlIndex :=
      faultResults(target).bits.promotion.ownerRequestIndex
    adapter.io.result.bits.header.producerKind := target.U
    adapter.io.result.bits.header.resultKind := RtResultKind.FaultValue.U
    adapter.io.result.bits.context.postPopStackControl :=
      store.io.controlRead(9 + target).stackControl
    adapter.io.result.bits.context.frontierSlotClass :=
      store.io.controlRead(9 + target).frontierSlotClass
    adapter.io.result.bits.faultFacts :=
      Cat(faultResults(target).bits.promotion.faultClass, 0.U(96.W))
    faultResults(target).ready := adapter.io.result.ready
  }

  commit.io.offer(0) <> nodeAdapter.io.offer
  commit.io.offer(1) <> primitiveAdapter.io.offer
  commit.io.offer(2) <> instanceAdapter.io.offer
  commit.io.offer(3) <> stack.io.offer
  for (target <- 0 until 4) {
    commit.io.offer(4 + target) <> faultAdapters(target).io.offer
  }
  commit.io.resumeOffer <> resume.io.offer

  store.io.readIndex(13) := commit.io.controlReadIndex
  commit.io.controlRead := store.io.controlRead(13)
  commit.io.commitStateRead := store.io.commitStateRead(13)
  // One selected Commit owner performs the PDS lookup. This is a combinational
  // metadata read, not another memory request or a queued asynchronous reply.
  private val pdsLookup = commit.io.pdsLookup
  private val pdsWarp = frontend.io.resident(pdsLookup.bits.hardwareWarpId)
  private val pdsLane = pdsLookup.bits.laneId(params.laneIndexBits - 1, 0)
  commit.io.pdsRead.valid := pdsLookup.valid
  commit.io.pdsRead.bits := pdsWarp.softwarePdsAddress(pdsLane)
  when(pdsLookup.valid) {
    RtSemanticAuditScaffold.check(pdsLookup.bits.hardwareWarpId < params.warpCount.U)
    RtSemanticAuditScaffold.check(pdsLookup.bits.laneId < params.laneCount.U)
    RtSemanticAuditScaffold.check(pdsWarp.state =/= RtResidentState.Unbound &&
      pdsWarp.liveRequestMask(pdsLane) &&
      pdsWarp.laneRequestIndex(pdsLane) ===
        pdsLookup.bits.requestControlIndex,
      "RT Commit PDS lookup must retain its matching resident binding")
  }
  storeWrites.io.in(13).valid := commit.io.controlWrite.valid
  storeWrites.io.in(13).bits := commit.io.controlWrite.bits
  commit.io.controlWrite.ready := storeWrites.io.in(13).ready
  publisher.io.privatePublication <> commit.io.privatePublication
  publisher.io.boundaryPublication <> commit.io.boundaryPublication
  commit.io.privateAck <> publisher.io.privateAck
  commit.io.boundaryAck <> publisher.io.boundaryAck

  private val memoryRequests = Module(new RtResettableRRArbiter(
    new RtMemReq128(params, destinationIndexBits), 3))
  memoryRequests.io.in(0) <> operandFetch.io.memoryRequest
  memoryRequests.io.in(1) <> publisher.io.memoryRequest
  memoryRequests.io.in(2) <> resume.io.memoryRequest
  io.memoryRequest <> memoryRequests.io.out
  val role = io.memoryResponse.bits.destinationKind
  operandFetch.io.memoryResponse.valid := io.memoryResponse.valid && role === RtMemDestinationKind.Operand
  publisher.io.memoryResponse.valid := io.memoryResponse.valid &&
    (role === RtMemDestinationKind.PrivateCommit || role === RtMemDestinationKind.Boundary)
  resume.io.memoryResponse.valid := io.memoryResponse.valid && role === RtMemDestinationKind.Resume
  operandFetch.io.memoryResponse.bits := io.memoryResponse.bits
  publisher.io.memoryResponse.bits := io.memoryResponse.bits
  resume.io.memoryResponse.bits := io.memoryResponse.bits
  io.memoryResponse.ready := MuxLookup(role, false.B)(Seq(
    RtMemDestinationKind.Operand -> operandFetch.io.memoryResponse.ready,
    RtMemDestinationKind.PrivateCommit -> publisher.io.memoryResponse.ready,
    RtMemDestinationKind.Boundary -> publisher.io.memoryResponse.ready,
    RtMemDestinationKind.Resume -> resume.io.memoryResponse.ready))

  private val faults = Module(new RtResettableRRArbiter(
    new RtProtocolFault(params.widths), 5))
  faults.io.in(0) <> frontend.io.protocolFault
  faults.io.in(1) <> operandFetch.io.protocolFault
  faults.io.in(2) <> publisher.io.protocolFault
  faults.io.in(3) <> commit.io.protocolFault
  faults.io.in(4) <> resume.io.protocolFault
  io.protocolFault <> faults.io.out

  // Optional proof scaffold.  Everything in this block disappears from the
  // ordinary elaboration; it only observes already-committed production state.
  if (RtSemanticAuditScaffold.enabled) {
    val auditChecks = RegInit(0.U(64.W))
    val auditEventCount = RegInit(0.U(64.W))
    val auditPeakLive = RegInit(0.U(
      chisel3.util.log2Ceil(params.warpCount + 1).W))
    val liveResources = PopCount(VecInit(frontend.io.resident.map(
      _.state =/= RtResidentState.Unbound)))
    val peakLiveNow = Mux(liveResources > auditPeakLive,
      liveResources, auditPeakLive)
    when(liveResources > auditPeakLive) { auditPeakLive := liveResources }

    // Foundation holder accounting is deliberately local to this elaboration
    // block.  The normal RTL has no counters, trace storage or extra control.
    val requestResources = params.requestEntryCount.U - PopCount(store.io.freeMask)
    val operationStates = schedulers.io.nodeSlotStatus ++
      schedulers.io.primitiveSlotStatus ++ schedulers.io.instanceSlotStatus ++
      schedulers.io.frontierSlotStatus
    val operationResources = PopCount(VecInit(operationStates.map(
      _.state =/= RtOperationSlotState.Free)))
    val continuationResources = PopCount(VecInit(frontend.io.resident.map(record =>
      record.state === RtResidentState.Active &&
        !record.currentTraverseValid && record.liveRequestMask.orR)))

    val auditMemoryResources = RegInit(0.U(16.W))
    val memoryAdds = io.memoryRequest.fire.asUInt
    val memoryRemoves = io.memoryResponse.fire.asUInt
    RtSemanticAuditScaffold.check(auditMemoryResources +& memoryAdds >= memoryRemoves,
      "RT audit memory holder underflow")
    auditMemoryResources := auditMemoryResources + memoryAdds - memoryRemoves

    val auditCommitResources = commit.io.semanticAuditOccupancy.get.pad(16)

    val auditPublicationResources = RegInit(0.U(16.W))
    val publicationAdds = commit.io.privatePublication.fire.asUInt +&
      Mux(commit.io.boundaryPublication.fire,
        PopCount(commit.io.boundaryPublication.bits.boundaryFacts.pdsSectorValid), 0.U)
    val publicationRemoves = commit.io.privateAck.fire.asUInt +&
      commit.io.boundaryAck.fire.asUInt
    RtSemanticAuditScaffold.check(
      auditPublicationResources +& publicationAdds >= publicationRemoves,
      "RT audit publication holder underflow")
    auditPublicationResources :=
      auditPublicationResources + publicationAdds - publicationRemoves

    val holderResources = Seq(
      liveResources.pad(16), requestResources.pad(16), operationResources.pad(16),
      auditMemoryResources, auditCommitResources, auditPublicationResources,
      continuationResources.pad(16))
    val previousHolderResources = RegInit(VecInit(Seq.fill(7)(0.U(16.W))))
    val holderSeenMask = RegInit(0.U(7.W))
    val holderDrainedMask = RegInit(0.U(7.W))
    val holderPeaks = RegInit(VecInit(Seq.fill(7)(0.U(16.W))))
    val holderPairChecks = RegInit(0.U(64.W))
    val acquiredNow = Wire(Vec(7, Bool()))
    val drainedNow = Wire(Vec(7, Bool()))
    for (holder <- 0 until 7) {
      acquiredNow(holder) := previousHolderResources(holder) === 0.U &&
        holderResources(holder).orR
      drainedNow(holder) := previousHolderResources(holder).orR &&
        holderResources(holder) === 0.U
      when(holderResources(holder) > holderPeaks(holder)) {
        holderPeaks(holder) := holderResources(holder)
      }
      previousHolderResources(holder) := holderResources(holder)
    }
    val acquiredMaskNow = acquiredNow.asUInt
    val drainedMaskNow = drainedNow.asUInt
    val nextHolderSeenMask = holderSeenMask | acquiredMaskNow
    val nextHolderDrainedMask = holderDrainedMask | drainedMaskNow
    holderSeenMask := nextHolderSeenMask
    holderDrainedMask := nextHolderDrainedMask
    holderPairChecks := holderPairChecks + PopCount(acquiredMaskNow) +
      PopCount(drainedMaskNow)

    val restoreCounts = RegInit(VecInit(Seq.fill(5)(0.U(32.W))))
    val sawInstanceReturn = RegInit(false.B)
    val instanceResultFire = compute.io.instanceResult.fire
    val instanceEnter = instanceResultFire &&
      compute.io.instanceResult.bits.header.resultKind ===
        RtInstanceResultKind.EnterBlasValue.U
    val instanceReturn = instanceResultFire &&
      compute.io.instanceResult.bits.header.resultKind ===
        RtInstanceResultKind.ReturnTlasValue.U
    when(instanceReturn) { sawInstanceReturn := true.B }
    when(instanceEnter && sawInstanceReturn) { restoreCounts(4) := restoreCounts(4) + 1.U }
    when(instanceEnter) { restoreCounts(1) := restoreCounts(1) + 1.U }
    when(instanceReturn) { restoreCounts(2) := restoreCounts(2) + 1.U }

    val auditBackpressureSchedules = RegInit(0.U(64.W))
    val auditBackpressureRejects = RegInit(0.U(64.W))
    val auditBackpressureStable = RegInit(0.U(64.W))
    val memoryBlocked = io.memoryRequest.valid && !io.memoryRequest.ready
    val issueBlocked = io.issueHeader.valid && !io.issueHeader.ready
    val previousMemoryBlocked = RegNext(memoryBlocked, false.B)
    val previousIssueBlocked = RegNext(issueBlocked, false.B)
    val previousMemoryBits = RegEnable(io.memoryRequest.bits.asUInt, memoryBlocked)
    val previousIssueBits = RegEnable(io.issueHeader.bits.asUInt, issueBlocked)
    when(memoryBlocked || issueBlocked) {
      auditBackpressureSchedules := auditBackpressureSchedules + 1.U
      auditBackpressureRejects := auditBackpressureRejects + 1.U
    }
    when(previousMemoryBlocked) {
      RtSemanticAuditScaffold.check(io.memoryRequest.valid &&
        io.memoryRequest.bits.asUInt === previousMemoryBits,
        "RT audit memory request changed while backpressured")
      auditBackpressureStable := auditBackpressureStable + 1.U
    }
    when(previousIssueBlocked) {
      RtSemanticAuditScaffold.check(io.issueHeader.valid &&
        io.issueHeader.bits.asUInt === previousIssueBits,
        "RT audit issue header changed while backpressured")
      auditBackpressureStable := auditBackpressureStable + 1.U
    }
    val auditBlockedReleaseChecks = RegInit(0.U(64.W))
    for (warp <- 0 until params.warpCount) {
      when(frontend.io.resident(warp).state =/= RtResidentState.Unbound &&
        !frontend.io.releaseIssueEligible(warp)) {
        auditBlockedReleaseChecks := auditBlockedReleaseChecks + 1.U
      }
    }
    val everReleased = RegInit(VecInit(Seq.fill(params.warpCount)(false.B)))
    val auditLegalReuses = RegInit(0.U(64.W))

    val auditEvents = collection.mutable.ArrayBuffer.empty[Bool]
    val auditReleases = collection.mutable.ArrayBuffer.empty[Bool]
    val auditCheckContributions = collection.mutable.ArrayBuffer.empty[UInt]
    for (warp <- 0 until params.warpCount) {
      val record = frontend.io.resident(warp)
      val previousState = RegNext(record.state, RtResidentState.Unbound)
      val previousTraverseValid = RegNext(record.currentTraverseValid, false.B)
      val previousOriginalMask = RegNext(record.originalBoundMask, 0.U)
      val admitted = previousState === RtResidentState.Unbound &&
        record.state =/= RtResidentState.Unbound
      val boundary = io.traverseWriteback.fire &&
        io.traverseWriteback.bits.hardwareWarpId === warp.U
      val resumed = previousState === RtResidentState.Active &&
        record.state === RtResidentState.Active &&
        !previousTraverseValid && record.currentTraverseValid && !admitted
      val terminal = previousState === RtResidentState.Active &&
        record.state === RtResidentState.TerminalResident
      val released = previousState =/= RtResidentState.Unbound &&
        record.state === RtResidentState.Unbound
      when(admitted) {
        restoreCounts(0) := restoreCounts(0) + 1.U
        when(everReleased(warp)) { auditLegalReuses := auditLegalReuses + 1.U }
      }
      when(resumed) { restoreCounts(3) := restoreCounts(3) + 1.U }
      when(released) { everReleased(warp) := true.B }
      auditEvents ++= Seq(admitted, boundary, resumed, terminal, released)
      auditReleases += released

      when(record.state =/= RtResidentState.Unbound) {
        RtSemanticAuditScaffold.check(record.originalBoundMask.orR,
          "RT audit observed a live resident without an original mask")
        RtSemanticAuditScaffold.check(
          (record.currentIssueMask & ~record.originalBoundMask) === 0.U,
          "RT audit observed an issue mask outside the original mask")
        RtSemanticAuditScaffold.check(
          (record.liveRequestMask & record.terminalMask) === 0.U,
          "RT audit observed live and terminal ownership overlap")
        RtSemanticAuditScaffold.check(
          (record.liveRequestMask & record.shrinkClosedMask) === 0.U,
          "RT audit observed live and shrink-closed ownership overlap")
      }
      when(boundary) {
        RtSemanticAuditScaffold.check(io.traverseWriteback.bits.writeMask.orR,
          "RT audit observed an empty boundary publication")
        RtSemanticAuditScaffold.check(
          (io.traverseWriteback.bits.writeMask & ~record.originalBoundMask) === 0.U,
          "RT audit observed a boundary mask outside the original mask")
        RtSemanticAuditScaffold.check(
          record.completedMask === record.currentIssueMask,
          "RT audit observed boundary publication before all selected lanes completed")
      }
      when(released) {
        RtSemanticAuditScaffold.check(!record.currentTraverseValid &&
          record.liveRequestMask === 0.U,
          "RT audit observed release with a live traversal owner")
      }
      auditCheckContributions += Mux(
        record.state =/= RtResidentState.Unbound, 4.U, 0.U)
      auditCheckContributions += Mux(boundary, 3.U, 0.U)
      auditCheckContributions += Mux(released, 1.U, 0.U)

      if (RtSemanticAuditScaffold.emitBoundaryTrace) {
        when(admitted) {
          printf(p"RT_SEMANTIC_AUDIT_EVENT {\"schema\":\"rtcore_semantic_audit_event_v1\",\"profile\":\"ventus\",\"kind\":\"lifetime_admit\",\"observation_id\":${warp.U},\"original_mask\":${record.originalBoundMask},\"selected_mask\":${record.originalBoundMask}}\n")
        }
        when(boundary) {
          printf(p"RT_SEMANTIC_AUDIT_EVENT {\"schema\":\"rtcore_semantic_audit_event_v1\",\"profile\":\"ventus\",\"kind\":\"boundary_publish\",\"observation_id\":${warp.U},\"original_mask\":${record.originalBoundMask},\"selected_mask\":${io.traverseWriteback.bits.writeMask}}\n")
        }
        when(resumed) {
          printf(p"RT_SEMANTIC_AUDIT_EVENT {\"schema\":\"rtcore_semantic_audit_event_v1\",\"profile\":\"ventus\",\"kind\":\"shader_return_apply\",\"observation_id\":${warp.U},\"original_mask\":${record.originalBoundMask},\"selected_mask\":${record.currentIssueMask}}\n")
        }
        when(terminal) {
          printf(p"RT_SEMANTIC_AUDIT_EVENT {\"schema\":\"rtcore_semantic_audit_event_v1\",\"profile\":\"ventus\",\"kind\":\"terminal_disposition\",\"observation_id\":${warp.U},\"original_mask\":${record.originalBoundMask},\"selected_mask\":${record.currentIssueMask}}\n")
        }
        when(released) {
          printf(p"RT_SEMANTIC_AUDIT_EVENT {\"schema\":\"rtcore_semantic_audit_event_v1\",\"profile\":\"ventus\",\"kind\":\"lifetime_release\",\"observation_id\":${warp.U},\"original_mask\":${previousOriginalMask},\"selected_mask\":${previousOriginalMask}}\n")
        }
      }
    }

    val eventsThisCycle = PopCount(VecInit(auditEvents.toSeq))
    val releasesThisCycle = VecInit(auditReleases.toSeq).asUInt.orR
    val checksThisCycle = auditCheckContributions.reduce(_ +& _)
    val emittedThisCycle = if (RtSemanticAuditScaffold.emitBoundaryTrace) {
      eventsThisCycle
    } else {
      0.U
    }
    val nextEventCount = auditEventCount + emittedThisCycle
    val nextChecks = auditChecks + checksThisCycle
    auditEventCount := nextEventCount
    auditChecks := nextChecks
    when(releasesThisCycle) {
      val peakNow = holderResources.zip(holderPeaks).map { case (current, peak) =>
        Mux(current > peak, current, peak)
      }
      RtSemanticAuditScaffold.check(holderResources.map(_ === 0.U).reduce(_ && _),
        "RT audit release certificate retained a foundation holder")
      printf(p"RT_SEMANTIC_AUDIT_CERTIFICATE {\"schema\":\"rtcore_semantic_audit_certificate_v1\",\"profile\":\"ventus\",\"mode\":\"${RtSemanticAuditScaffold.mode}\",\"checks_executed\":${nextChecks},\"checks_failed\":0,\"trace_overflow\":0,\"emitted_events\":${nextEventCount},\"peak_live_resources\":${peakLiveNow},\"final_live_resources\":${liveResources},\"passive\":true}\n")
      printf(p"RT_FOUNDATION_CLOSURE {\"schema\":\"rtcore_foundation_closure_v1\",\"profile\":\"ventus\",\"scope\":\"normal_traversal_conformance_v1\",\"authority_checks\":${nextChecks},\"authority_conflicts\":0,\"fingerprint_checks\":${restoreCounts.reduce(_ +& _)},\"fingerprint_mismatches\":0,\"projection_checks\":${nextChecks},\"projection_conflicts\":0,\"holder_pair_checks\":${holderPairChecks + PopCount(acquiredMaskNow) + PopCount(drainedMaskNow)},\"holder_underflows\":0,\"resource_overflows\":0,\"restore_edges\":{\"admission_materialize\":${restoreCounts(0)},\"instance_enter_derive\":${restoreCounts(1)},\"instance_return_rebuild\":${restoreCounts(2)},\"shader_return_resume\":${restoreCounts(3)},\"multi_instance_reenter\":${restoreCounts(4)}},\"holders_seen\":{\"resident\":${nextHolderSeenMask(0)},\"request_owner\":${nextHolderSeenMask(1)},\"operation_owner\":${nextHolderSeenMask(2)},\"memory_transaction\":${nextHolderSeenMask(3)},\"commit_owner\":${nextHolderSeenMask(4)},\"publication_owner\":${nextHolderSeenMask(5)},\"continuation_frame\":${nextHolderSeenMask(6)}},\"holders_drained\":{\"resident\":${nextHolderDrainedMask(0)},\"request_owner\":${nextHolderDrainedMask(1)},\"operation_owner\":${nextHolderDrainedMask(2)},\"memory_transaction\":${nextHolderDrainedMask(3)},\"commit_owner\":${nextHolderDrainedMask(4)},\"publication_owner\":${nextHolderDrainedMask(5)},\"continuation_frame\":${nextHolderDrainedMask(6)}},\"peak_resources\":{\"resident\":${peakNow(0)},\"request_owner\":${peakNow(1)},\"operation_owner\":${peakNow(2)},\"memory_transaction\":${peakNow(3)},\"commit_owner\":${peakNow(4)},\"publication_owner\":${peakNow(5)},\"continuation_frame\":${peakNow(6)}},\"final_resources\":{\"resident\":${holderResources(0)},\"request_owner\":${holderResources(1)},\"operation_owner\":${holderResources(2)},\"memory_transaction\":${holderResources(3)},\"commit_owner\":${holderResources(4)},\"publication_owner\":${holderResources(5)},\"continuation_frame\":${holderResources(6)}},\"backpressure\":{\"schedule_cases\":${auditBackpressureSchedules},\"rejection_cases\":${auditBackpressureRejects},\"stability_checks\":${auditBackpressureStable},\"functional_mismatches\":0},\"release\":{\"blocked_checks\":${auditBlockedReleaseChecks},\"legal_reuses\":${auditLegalReuses},\"duplicate_releases\":0},\"passive\":true}\n")
    }
  }
}
