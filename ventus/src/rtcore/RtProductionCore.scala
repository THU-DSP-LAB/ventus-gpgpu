/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, MuxLookup}

/** Live V5 execution loop on the current Ventus logical memory ports.
  *
  * All RequestControlStore mutations pass through one owner-preserving
  * round-robin point.  Reservation, promotion, unit issue and Result Commit
  * therefore change phase in the same handshake that transfers their transient
  * owner.  The external memory ports are intentionally the current 128-byte
  * logical contract; future shader-core interfaces are outside this module.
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
    val ownersQuiescent = Input(Vec(params.warpCount, Bool()))

    val privateRequest = Decoupled(new RtMemReq128(params, destinationIndexBits))
    val privateResponse = Flipped(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
    val globalRequest = Decoupled(new RtMemReq128(params, destinationIndexBits))
    val globalResponse = Flipped(Decoupled(new RtMemRsp128(params, destinationIndexBits)))

    val traverseWriteback = Decoupled(new RtTraverseWriteback(params))
    val releaseCompletion = Decoupled(new RtReleaseCompletion(params))
    val protocolFault = Decoupled(new RtProtocolFault(params.widths))
    val resident = Output(Vec(params.warpCount, new RtResidentWarpRecord(params)))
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
  frontend.io.ownersQuiescent := io.ownersQuiescent
  frontend.io.freeMask := store.io.freeMask
  io.resident := frontend.io.resident
  io.traverseWriteback <> frontend.io.traverseWriteback
  io.releaseCompletion <> frontend.io.releaseCompletion
  frontend.io.completion <> commit.io.completion
  frontend.io.resumeRequest <> resume.io.request

  schedulers.io.readyMask := store.io.readyMask
  for (target <- 0 until 4) {
    store.io.readIndex(1 + target) := schedulers.io.requestReadIndex(target)
    schedulers.io.requestControl(target) := store.io.controlRead(1 + target)
  }
  store.io.readIndex(0) := frontend.io.controlReadIndex
  frontend.io.controlRead := store.io.controlRead(0)

  // A reservation is visible to Operand Fetch in the exact cycle its
  // READY->OPERAND_WAIT store update commits.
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

  private val storeWrites = Module(new RtResettableRRArbiter(
    new RtRequestControlStoreWrite(storeParams), 14))
  storeWrites.io.out.ready := true.B
  store.io.write.valid := storeWrites.io.out.valid
  store.io.write.bits := storeWrites.io.out.bits
  store.io.bankWrite.foreach { write =>
    write.valid := false.B
    write.bits := 0.U.asTypeOf(write.bits)
  }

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
    mapUpdate(schedulers.io.stateWrite(target), storeWrites.io.in(1 + target))
    reservations(target).valid := schedulers.io.stateWrite(target).fire
    reservations(target).bits.slotIndex := reservedSlots(target)
    reservations(target).bits.ownerRequestIndex :=
      schedulers.io.stateWrite(target).bits.requestControlIndex
    reservations(target).bits.control := schedulers.io.stateWrite(target).bits.control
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
      assert(store.io.controlRead(5 + target).phase === RtRequestPhase.OperandWait)
    }
  }

  // Unit issue releases the operation slot only after the matching
  // QUEUED->EXECUTING write and compute operand handshake are both accepted.
  private val computeOperands = Seq(
    compute.io.nodeOperand,
    compute.io.primitiveOperand,
    compute.io.instanceOperand,
    stack.io.frontierOperation)
  for (target <- 0 until 4) {
    val operand = operandFetch.io.operand(target)
    val cluster = computeOperands(target)
    val write = storeWrites.io.in(9 + target)
    val executing = Wire(new RtRequestControlEntry(params.widths))
    executing := operand.bits.control
    executing.phase := RtRequestPhase.Executing
    write.valid := operand.valid && cluster.ready
    write.bits := 0.U.asTypeOf(write.bits)
    write.bits.requestControlIndex := operand.bits.requestControlIndex
    write.bits.control := executing
    cluster.valid := operand.valid && write.ready
    cluster.bits := operand.bits
    cluster.bits.control := executing
    operand.ready := cluster.ready && write.ready
  }

  private val faultResults = Seq(
    schedulers.io.nodeFaultResult,
    schedulers.io.primitiveFaultResult,
    schedulers.io.instanceFaultResult,
    schedulers.io.frontierFaultResult)
  private def residentPdsAddress(
    hardwareWarpId: UInt,
    laneId: UInt
  ): UInt = {
    val warpInRange = hardwareWarpId < params.warpCount.U
    val laneInRange = laneId < params.laneCount.U
    val safeWarp = Mux(warpInRange, hardwareWarpId, 0.U)
    val safeLane = Mux(laneInRange, laneId, 0.U)
    Mux(warpInRange && laneInRange,
      frontend.io.resident(safeWarp).softwarePdsAddress(safeLane), 0.U)
  }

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

  nodeAdapter.io.pdsAddress := residentPdsAddress(
    compute.io.nodeResult.bits.context.hardwareWarpId,
    compute.io.nodeResult.bits.context.laneId)
  stack.io.nodePdsAddress := nodeAdapter.io.pdsAddress
  primitiveAdapter.io.pdsAddress := residentPdsAddress(
    compute.io.primitiveResult.bits.context.hardwareWarpId,
    compute.io.primitiveResult.bits.context.laneId)
  instanceAdapter.io.pdsAddress := residentPdsAddress(
    compute.io.instanceResult.bits.context.hardwareWarpId,
    compute.io.instanceResult.bits.context.laneId)
  stack.io.instancePdsAddress := instanceAdapter.io.pdsAddress
  stack.io.frontierPdsAddress := residentPdsAddress(
    operandFetch.io.operand(3).bits.control.hardwareWarpId,
    operandFetch.io.operand(3).bits.control.laneId(params.laneIndexBits - 1, 0))

  for (target <- 0 until 4) {
    store.io.readIndex(9 + target) := faultResults(target).bits.promotion.ownerRequestIndex
    val adapter = faultAdapters(target)
    adapter.io.result.valid := faultResults(target).valid
    adapter.io.result.bits := 0.U.asTypeOf(adapter.io.result.bits)
    adapter.io.result.bits.header.requestControlIndex :=
      faultResults(target).bits.promotion.ownerRequestIndex
    adapter.io.result.bits.header.producerKind := target.U
    adapter.io.result.bits.header.resultKind := RtResultKind.FaultValue.U
    adapter.io.result.bits.context.hardwareWarpId :=
      store.io.controlRead(9 + target).hardwareWarpId
    adapter.io.result.bits.context.laneId :=
      store.io.controlRead(9 + target).laneId(params.laneIndexBits - 1, 0)
    adapter.io.result.bits.context.postPopStackControl :=
      store.io.controlRead(9 + target).stackControl
    adapter.io.result.bits.context.frontierSlotClass :=
      store.io.controlRead(9 + target).frontierSlotClass
    adapter.io.result.bits.context.hotControlSnapshot := 0.U
    adapter.io.result.bits.faultFacts :=
      Cat(faultResults(target).bits.promotion.faultClass, 0.U(96.W))
    adapter.io.pdsAddress := residentPdsAddress(
      adapter.io.result.bits.context.hardwareWarpId,
      adapter.io.result.bits.context.laneId)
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
  storeWrites.io.in(13).valid := commit.io.controlWrite.valid
  storeWrites.io.in(13).bits := commit.io.controlWrite.bits
  commit.io.controlWrite.ready := storeWrites.io.in(13).ready
  publisher.io.privatePublication <> commit.io.privatePublication
  publisher.io.boundaryPublication <> commit.io.boundaryPublication
  commit.io.privateAck <> publisher.io.privateAck
  commit.io.boundaryAck <> publisher.io.boundaryAck

  private val privateMemoryArbiter = Module(new RtResettableRRArbiter(
    new RtMemReq128(params, destinationIndexBits), 3))
  privateMemoryArbiter.io.in(0) <> operandFetch.io.privateRequest
  privateMemoryArbiter.io.in(1) <> publisher.io.privateRequest
  privateMemoryArbiter.io.in(2) <> resume.io.privateRequest
  io.privateRequest <> privateMemoryArbiter.io.out
  operandFetch.io.privateResponse.valid := io.privateResponse.valid &&
    io.privateResponse.bits.destinationKind === RtMemDestinationKind.Operand
  operandFetch.io.privateResponse.bits := io.privateResponse.bits
  publisher.io.privateResponse.valid := io.privateResponse.valid &&
    io.privateResponse.bits.destinationKind === RtMemDestinationKind.PrivateCommit
  publisher.io.privateResponse.bits := io.privateResponse.bits
  resume.io.privateResponse.valid := io.privateResponse.valid &&
    io.privateResponse.bits.destinationKind === RtMemDestinationKind.Resume
  resume.io.privateResponse.bits := io.privateResponse.bits
  io.privateResponse.ready := MuxLookup(io.privateResponse.bits.destinationKind,
    false.B)(Seq(
      RtMemDestinationKind.Operand -> operandFetch.io.privateResponse.ready,
      RtMemDestinationKind.PrivateCommit -> publisher.io.privateResponse.ready,
      RtMemDestinationKind.Resume -> resume.io.privateResponse.ready))

  private val globalMemoryArbiter = Module(new RtResettableRRArbiter(
    new RtMemReq128(params, destinationIndexBits), 3))
  globalMemoryArbiter.io.in(0) <> operandFetch.io.globalRequest
  globalMemoryArbiter.io.in(1) <> publisher.io.globalRequest
  globalMemoryArbiter.io.in(2) <> resume.io.globalRequest
  io.globalRequest <> globalMemoryArbiter.io.out
  operandFetch.io.globalResponse.valid := io.globalResponse.valid &&
    io.globalResponse.bits.destinationKind === RtMemDestinationKind.Operand
  operandFetch.io.globalResponse.bits := io.globalResponse.bits
  publisher.io.globalResponse.valid := io.globalResponse.valid &&
    io.globalResponse.bits.destinationKind === RtMemDestinationKind.Boundary
  publisher.io.globalResponse.bits := io.globalResponse.bits
  resume.io.globalResponse.valid := io.globalResponse.valid &&
    io.globalResponse.bits.destinationKind === RtMemDestinationKind.Resume
  resume.io.globalResponse.bits := io.globalResponse.bits
  io.globalResponse.ready := MuxLookup(io.globalResponse.bits.destinationKind,
    false.B)(Seq(
      RtMemDestinationKind.Operand -> operandFetch.io.globalResponse.ready,
      RtMemDestinationKind.Boundary -> publisher.io.globalResponse.ready,
      RtMemDestinationKind.Resume -> resume.io.globalResponse.ready))

  private val faults = Module(new RtResettableRRArbiter(
    new RtProtocolFault(params.widths), 5))
  faults.io.in(0) <> frontend.io.protocolFault
  faults.io.in(1) <> operandFetch.io.protocolFault
  faults.io.in(2) <> publisher.io.protocolFault
  faults.io.in(3) <> commit.io.protocolFault
  faults.io.in(4) <> resume.io.protocolFault
  io.protocolFault <> faults.io.out
}
