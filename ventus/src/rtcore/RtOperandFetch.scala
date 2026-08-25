/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, DecoupledIO, Fill, PopCount, PriorityEncoder,
  Valid, ValidIO, log2Ceil}

class RtOperandReservation(core: RtCoreParams, slotCount: Int) extends Bundle {
  val slotIndex = UInt(math.max(1, log2Ceil(slotCount)).W)
  val ownerRequestIndex = UInt(core.widths.requestIndexBits.W)
  val control = new RtRequestControlEntry(core.widths)
}

/** Current-port operand collector for the four independent target slot arrays.
  *
  * A destination slot is reserved before any packet is emitted.  This module
  * stores the raw private/VTAS line beside that slot and serializes progress
  * events so an accepted response can never race the corresponding issued
  * mask update.  The current adapters support one physical RT transaction per
  * port; this collector deliberately exposes only one new logical packet per
  * cycle while preserving independent private/global outstanding state.
  */
class RtOperandFetch(
  params: RtTargetSchedulerSetParams,
  destinationIndexBits: Int = 5
) extends Module {
  private val core = params.core
  private val maxSlots = Seq(params.nodeSlots, params.primitiveSlots,
    params.instanceSlots, params.frontierSlots).max
  private val flatCount = params.nodeSlots + params.primitiveSlots +
    params.instanceSlots + params.frontierSlots
  require(maxSlots <= (1 << destinationIndexBits))

  private def slotParams(count: Int) = RtOperationSlotArrayParams(count, core.widths)
  private def narrowSlot(index: UInt, count: Int): UInt =
    if (count == 1) 0.U else index(log2Ceil(count) - 1, 0)

  val io = IO(new Bundle {
    val nodeReservation = Flipped(Valid(new RtOperandReservation(core, params.nodeSlots)))
    val primitiveReservation = Flipped(Valid(new RtOperandReservation(core, params.primitiveSlots)))
    val instanceReservation = Flipped(Valid(new RtOperandReservation(core, params.instanceSlots)))
    val frontierReservation = Flipped(Valid(new RtOperandReservation(core, params.frontierSlots)))

    val nodeStatus = Input(Vec(params.nodeSlots, new RtOperationSlotCommon(core.widths)))
    val primitiveStatus = Input(Vec(params.primitiveSlots, new RtOperationSlotCommon(core.widths)))
    val instanceStatus = Input(Vec(params.instanceSlots, new RtOperationSlotCommon(core.widths)))
    val frontierStatus = Input(Vec(params.frontierSlots, new RtOperationSlotCommon(core.widths)))

    val nodeProgress = Decoupled(new RtOperationSlotArrayProgress(slotParams(params.nodeSlots)))
    val primitiveProgress = Decoupled(new RtOperationSlotArrayProgress(slotParams(params.primitiveSlots)))
    val instanceProgress = Decoupled(new RtOperationSlotArrayProgress(slotParams(params.instanceSlots)))
    val frontierProgress = Decoupled(new RtOperationSlotArrayProgress(slotParams(params.frontierSlots)))

    val nodeUnitIssue = Flipped(Decoupled(new RtOperationSlotArrayOwnerEvent(slotParams(params.nodeSlots))))
    val primitiveUnitIssue = Flipped(Decoupled(new RtOperationSlotArrayOwnerEvent(slotParams(params.primitiveSlots))))
    val instanceUnitIssue = Flipped(Decoupled(new RtOperationSlotArrayOwnerEvent(slotParams(params.instanceSlots))))
    val frontierUnitIssue = Flipped(Decoupled(new RtOperationSlotArrayOwnerEvent(slotParams(params.frontierSlots))))
    val operand = Vec(4, Decoupled(new RtComputeOperand(core)))

    val privateRequest = Decoupled(new RtMemReq128(core, destinationIndexBits))
    val privateResponse = Flipped(Decoupled(new RtMemRsp128(core, destinationIndexBits)))
    val globalRequest = Decoupled(new RtMemReq128(core, destinationIndexBits))
    val globalResponse = Flipped(Decoupled(new RtMemRsp128(core, destinationIndexBits)))
    val protocolFault = Decoupled(new RtProtocolFault(core.widths))
  })

  private class SlotIdentity extends Bundle {
    val valid = Bool()
    val ownerRequestIndex = UInt(core.widths.requestIndexBits.W)
    val control = new RtRequestControlEntry(core.widths)
  }

  private val nodeIdentity = RegInit(VecInit(Seq.fill(params.nodeSlots)(
    0.U.asTypeOf(new SlotIdentity))))
  private val nodePrivate = RegInit(VecInit(Seq.fill(params.nodeSlots)(0.U(768.W))))
  private val nodeGlobal = RegInit(VecInit(Seq.fill(params.nodeSlots)(0.U(1024.W))))
  private val primitiveIdentity = RegInit(VecInit(Seq.fill(params.primitiveSlots)(
    0.U.asTypeOf(new SlotIdentity))))
  private val primitivePrivate = RegInit(VecInit(Seq.fill(params.primitiveSlots)(0.U(1024.W))))
  private val primitiveGlobal = RegInit(VecInit(Seq.fill(params.primitiveSlots)(0.U(512.W))))
  private val instanceIdentity = RegInit(VecInit(Seq.fill(params.instanceSlots)(
    0.U.asTypeOf(new SlotIdentity))))
  private val instancePrivate = RegInit(VecInit(Seq.fill(params.instanceSlots)(0.U(1024.W))))
  private val instanceGlobal = RegInit(VecInit(Seq.fill(params.instanceSlots)(0.U(1024.W))))
  private val instanceAuxiliary = RegInit(VecInit(Seq.fill(params.instanceSlots)(0.U(1024.W))))
  private val frontierIdentity = RegInit(VecInit(Seq.fill(params.frontierSlots)(
    0.U.asTypeOf(new SlotIdentity))))
  private val frontierPrivate = RegInit(VecInit(Seq.fill(params.frontierSlots)(0.U(512.W))))
  private val instanceAuxIssued = RegInit(VecInit(Seq.fill(params.instanceSlots)(false.B)))
  private val instanceAuxReceived = RegInit(VecInit(Seq.fill(params.instanceSlots)(false.B)))
  private val instancePrimaryReceived = RegInit(VecInit(Seq.fill(params.instanceSlots)(false.B)))
  private val instancePrimaryMask = Reg(Vec(params.instanceSlots, UInt(4.W)))

  private def capture(count: Int, reservation: ValidIO[RtOperandReservation],
                      identity: Vec[SlotIdentity]): Unit = {
    val slot = narrowSlot(reservation.bits.slotIndex, count)
    when(reservation.valid) {
      assert(reservation.bits.slotIndex < count.U)
      identity(slot).valid := true.B
      identity(slot).ownerRequestIndex := reservation.bits.ownerRequestIndex
      identity(slot).control := reservation.bits.control
    }
  }
  capture(params.nodeSlots, io.nodeReservation, nodeIdentity)
  capture(params.primitiveSlots, io.primitiveReservation, primitiveIdentity)
  capture(params.instanceSlots, io.instanceReservation, instanceIdentity)
  capture(params.frontierSlots, io.frontierReservation, frontierIdentity)
  when(io.nodeReservation.valid) {
    val slot = narrowSlot(io.nodeReservation.bits.slotIndex, params.nodeSlots)
    nodePrivate(slot) := 0.U
    nodeGlobal(slot) := 0.U
  }
  when(io.primitiveReservation.valid) {
    val slot = narrowSlot(io.primitiveReservation.bits.slotIndex, params.primitiveSlots)
    primitivePrivate(slot) := 0.U
    primitiveGlobal(slot) := 0.U
  }
  when(io.instanceReservation.valid) {
    val slot = narrowSlot(io.instanceReservation.bits.slotIndex, params.instanceSlots)
    instancePrivate(slot) := 0.U
    instanceGlobal(slot) := 0.U
    instanceAuxiliary(slot) := 0.U
  }
  when(io.frontierReservation.valid) {
    frontierPrivate(narrowSlot(io.frontierReservation.bits.slotIndex,
      params.frontierSlots)) := 0.U
  }
  private val reservedInstanceSlot = narrowSlot(
    io.instanceReservation.bits.slotIndex, params.instanceSlots)
  when(io.instanceReservation.valid) {
    instanceAuxIssued(reservedInstanceSlot) := false.B
    instanceAuxReceived(reservedInstanceSlot) := false.B
    instancePrimaryReceived(reservedInstanceSlot) := false.B
    instancePrimaryMask(reservedInstanceSlot) := 0.U
  }

  private class ProgressEvent extends Bundle {
    val target = UInt(RtTarget.width.W)
    val slotIndex = UInt(destinationIndexBits.W)
    val update = new RtOperationSlotProgress
  }
  private val progressValid = RegInit(false.B)
  private val progressEvent = Reg(new ProgressEvent)

  Seq(io.nodeProgress, io.primitiveProgress, io.instanceProgress, io.frontierProgress).foreach { out =>
    out.valid := false.B
    out.bits := 0.U.asTypeOf(out.bits)
  }
  private val progressReady = WireDefault(false.B)
  when(progressEvent.target === RtTarget.Node) {
    io.nodeProgress.valid := progressValid
    io.nodeProgress.bits.slotIndex := progressEvent.slotIndex
    io.nodeProgress.bits.update := progressEvent.update
    progressReady := io.nodeProgress.ready
  }.elsewhen(progressEvent.target === RtTarget.Primitive) {
    io.primitiveProgress.valid := progressValid
    io.primitiveProgress.bits.slotIndex := progressEvent.slotIndex
    io.primitiveProgress.bits.update := progressEvent.update
    progressReady := io.primitiveProgress.ready
  }.elsewhen(progressEvent.target === RtTarget.Instance) {
    io.instanceProgress.valid := progressValid
    io.instanceProgress.bits.slotIndex := progressEvent.slotIndex
    io.instanceProgress.bits.update := progressEvent.update
    progressReady := io.instanceProgress.ready
  }.otherwise {
    io.frontierProgress.valid := progressValid
    io.frontierProgress.bits.slotIndex := progressEvent.slotIndex
    io.frontierProgress.bits.update := progressEvent.update
    progressReady := io.frontierProgress.ready
  }
  when(progressValid && progressReady) { progressValid := false.B }

  private val faultValid = RegInit(false.B)
  private val faultBits = Reg(new RtProtocolFault(core.widths))
  io.protocolFault.valid := faultValid
  io.protocolFault.bits := faultBits
  when(io.protocolFault.fire) { faultValid := false.B }

  private class PacketCandidate extends Bundle {
    val valid = Bool()
    val target = UInt(RtTarget.width.W)
    val slotIndex = UInt(destinationIndexBits.W)
    val ownerRequestIndex = UInt(core.widths.requestIndexBits.W)
    val isPrivate = Bool()
    val isAuxiliary = Bool()
    val fragmentValid = UInt(4.W)
    val blockAddress = UInt(32.W)
  }

  private val candidates = Wire(Vec(flatCount * 2 + params.instanceSlots, new PacketCandidate))
  candidates.foreach(_ := 0.U.asTypeOf(new PacketCandidate))
  private var candidateBase = 0

  private def selectedEntry(data: UInt, control: RtRequestControlEntry): UInt = {
    val entries = VecInit((0 until 6).map(slot => data(slot * 64 + 63, slot * 64)))
    val stack = RtStackControl.unpack(control.stackControl)
    entries(Mux(stack.currentEntryValid, stack.currentEntrySlot, stack.stackTopPtr))
  }

  private def installCandidates(
    target: Int,
    count: Int,
    status: Vec[RtOperationSlotCommon],
    identity: Vec[SlotIdentity],
    privateData: Vec[UInt]
  ): Unit = {
    for (slot <- 0 until count) {
      val privateIndex = (candidateBase + slot) * 2
      val globalIndex = privateIndex + 1
      val collecting = status(slot).state === RtOperationSlotState.ReservedCollecting &&
        identity(slot).valid && identity(slot).ownerRequestIndex === status(slot).ownerRequestIndex &&
        !status(slot).accessFault
      val privatePending = status(slot).privateRequiredMask & ~status(slot).privateIssuedMask
      val globalPending = status(slot).globalRequiredMask & ~status(slot).globalIssuedMask
      val privateComplete = status(slot).privateReceivedMask === status(slot).privateRequiredMask
      val privateLine = privateData(slot).pad(1024)
      val entry = selectedEntry(privateLine, identity(slot).control)
      val activeAsBase = privateLine(0x5f * 8 + 7, 0x58 * 8)
      val activeInstanceRef = privateLine(0x77 * 8 + 7, 0x70 * 8)
      val byteOffset = entry(31, 0) & "hfffffff8".U
      val objectAddress = if (target == RtTarget.InstanceValue) {
        Mux(RtStackControl.unpack(identity(slot).control.stackControl).crossAs,
          activeInstanceRef, activeAsBase + byteOffset)
      } else {
        activeAsBase + byteOffset
      }
      val globalAddress = objectAddress(31, 0) & "hffffff80".U

      candidates(privateIndex).valid := collecting && privatePending.orR
      candidates(privateIndex).target := target.U
      candidates(privateIndex).slotIndex := slot.U
      candidates(privateIndex).ownerRequestIndex := status(slot).ownerRequestIndex
      candidates(privateIndex).isPrivate := true.B
      candidates(privateIndex).isAuxiliary := false.B
      candidates(privateIndex).fragmentValid := privatePending
      candidates(privateIndex).blockAddress := identity(slot).control.privateSlotAddress

      candidates(globalIndex).valid := collecting && privateComplete && globalPending.orR
      candidates(globalIndex).target := target.U
      candidates(globalIndex).slotIndex := slot.U
      candidates(globalIndex).ownerRequestIndex := status(slot).ownerRequestIndex
      candidates(globalIndex).isPrivate := false.B
      candidates(globalIndex).isAuxiliary := false.B
      candidates(globalIndex).fragmentValid := globalPending
      candidates(globalIndex).blockAddress := globalAddress
    }
    candidateBase += count
  }
  installCandidates(RtTarget.NodeValue, params.nodeSlots, io.nodeStatus,
    nodeIdentity, nodePrivate)
  installCandidates(RtTarget.PrimitiveValue, params.primitiveSlots, io.primitiveStatus,
    primitiveIdentity, primitivePrivate)
  installCandidates(RtTarget.InstanceValue, params.instanceSlots, io.instanceStatus,
    instanceIdentity, instancePrivate)
  installCandidates(RtTarget.FrontierControlValue, params.frontierSlots, io.frontierStatus,
    frontierIdentity, frontierPrivate)

  // A live instance enter reads the 80-byte BLAS header after the immutable
  // instance node.  Return operations and visibility-masked instances do not
  // need this second packet.
  private val auxiliaryBase = flatCount * 2
  for (slot <- 0 until params.instanceSlots) {
    val candidateIndex = auxiliaryBase + slot
    val stack = RtStackControl.unpack(instanceIdentity(slot).control.stackControl)
    val visibility = instanceGlobal(slot)(0x0c * 8 + 7, 0x0c * 8)
    val cullMask = instancePrivate(slot)(0x3c * 8 + 7, 0x3c * 8)
    val blasBase = instanceGlobal(slot)(63, 0)
    val primaryComplete = instancePrimaryReceived(slot)
    val needsHeader = !stack.crossAs && (visibility & cullMask).orR && blasBase.orR
    candidates(candidateIndex).valid :=
      io.instanceStatus(slot).state === RtOperationSlotState.ReservedCollecting &&
        instanceIdentity(slot).valid && primaryComplete && needsHeader &&
        !instanceAuxIssued(slot)
    candidates(candidateIndex).target := RtTarget.Instance
    candidates(candidateIndex).slotIndex := slot.U
    candidates(candidateIndex).ownerRequestIndex := io.instanceStatus(slot).ownerRequestIndex
    candidates(candidateIndex).isPrivate := false.B
    candidates(candidateIndex).isAuxiliary := true.B
    candidates(candidateIndex).fragmentValid := "b0111".U
    candidates(candidateIndex).blockAddress := blasBase(31, 0) & "hffffff80".U
  }

  private val candidateMask = VecInit(candidates.map(_.valid)).asUInt
  private val responseWaiting = io.privateResponse.valid || io.globalResponse.valid
  private val canStartPacket = !progressValid && !faultValid && !responseWaiting
  private val packetSelector = Module(new RtRoundRobinSelector(
    candidates.length, math.max(1, log2Ceil(candidates.length))))
  // Do not present candidates while a progress event or response owns this
  // serializer.  Otherwise RtRoundRobinSelector may hold only a candidate
  // index across the progress update, then re-read that slot after its pending
  // mask has become zero and emit a stale zero-fragment packet.
  packetSelector.io.readyMask := Mux(canStartPacket, candidateMask, 0.U)
  private val selectedCandidateIndex = packetSelector.io.issue.bits
  private val candidate = candidates(selectedCandidateIndex)

  io.privateRequest.valid := canStartPacket && packetSelector.io.issue.valid && candidate.isPrivate
  io.globalRequest.valid := canStartPacket && packetSelector.io.issue.valid && !candidate.isPrivate
  Seq(io.privateRequest, io.globalRequest).foreach { request =>
    request.bits := 0.U.asTypeOf(request.bits)
    request.bits.blockAddress := candidate.blockAddress
    request.bits.isWrite := false.B
    request.bits.byteMask := Fill(128, 1.U(1.W))
    request.bits.fragmentValid := candidate.fragmentValid
    request.bits.destinationKind := RtMemDestinationKind.Operand
    request.bits.ownerRequestIndex := candidate.ownerRequestIndex
    request.bits.destinationIndex := candidate.slotIndex
  }

  private val packetFire = io.privateRequest.fire || io.globalRequest.fire
  when(io.privateRequest.valid || io.globalRequest.valid) {
    assert(candidate.fragmentValid.orR,
      "RT operand fetch must never issue a zero-fragment packet")
  }
  packetSelector.io.issue.ready := packetFire
  when(packetFire) {
    when(candidate.isAuxiliary) {
      instanceAuxIssued(narrowSlot(candidate.slotIndex, params.instanceSlots)) := true.B
    }.otherwise {
      progressValid := true.B
      progressEvent.target := candidate.target
      progressEvent.slotIndex := candidate.slotIndex
      progressEvent.update := 0.U.asTypeOf(progressEvent.update)
      when(candidate.isPrivate) {
        progressEvent.update.privateIssuedMask := candidate.fragmentValid
      }.otherwise {
        progressEvent.update.globalIssuedMask := candidate.fragmentValid
      }
    }
  }

  // At most one memory response is consumed per cycle.  Private response gets
  // priority only for this cycle; its physical port has one RT owner, so the
  // global port necessarily makes progress once this event is recorded.
  private val takePrivateResponse = io.privateResponse.valid
  private val responseValid = io.privateResponse.valid || io.globalResponse.valid
  private val responseBits = Mux(takePrivateResponse, io.privateResponse.bits, io.globalResponse.bits)
  io.privateResponse.ready := !progressValid && !faultValid
  io.globalResponse.ready := !progressValid && !faultValid && !io.privateResponse.valid

  private val flatMatches = Wire(Vec(flatCount, Bool()))
  private var matchBase = 0
  private def installMatches(
    count: Int,
    status: Vec[RtOperationSlotCommon]
  ): Unit = {
    for (slot <- 0 until count) {
      flatMatches(matchBase + slot) := status(slot).state === RtOperationSlotState.ReservedCollecting &&
        status(slot).ownerRequestIndex === responseBits.ownerRequestIndex &&
        responseBits.destinationIndex === slot.U
    }
    matchBase += count
  }
  installMatches(params.nodeSlots, io.nodeStatus)
  installMatches(params.primitiveSlots, io.primitiveStatus)
  installMatches(params.instanceSlots, io.instanceStatus)
  installMatches(params.frontierSlots, io.frontierStatus)
  private val responseMatches = flatMatches.asUInt.orR
  private val responseMatchIndex = PriorityEncoder(flatMatches.asUInt)

  when(responseValid && !progressValid && !faultValid) {
    assert(PopCount(flatMatches) <= 1.U,
      "RT operand response must have exactly one target-slot owner")
  }

  private def responseInRange(base: Int, count: Int): Bool =
    responseMatchIndex >= base.U && responseMatchIndex < (base + count).U

  private val nodeResponse = responseInRange(0, params.nodeSlots)
  private val primitiveBase = params.nodeSlots
  private val primitiveResponse = responseInRange(primitiveBase, params.primitiveSlots)
  private val instanceBase = primitiveBase + params.primitiveSlots
  private val instanceResponse = responseInRange(instanceBase, params.instanceSlots)
  private val frontierBase = instanceBase + params.instanceSlots
  private val frontierResponse = responseInRange(frontierBase, params.frontierSlots)

  when((io.privateResponse.fire || io.globalResponse.fire)) {
    when(!responseMatches || responseBits.destinationKind =/= RtMemDestinationKind.Operand) {
      faultValid := true.B
      faultBits := 0.U.asTypeOf(faultBits)
      faultBits.cause := "h07".U
    }.otherwise {
      val localSlot = Mux(nodeResponse, responseMatchIndex,
        Mux(primitiveResponse, responseMatchIndex - primitiveBase.U,
          Mux(instanceResponse, responseMatchIndex - instanceBase.U,
            responseMatchIndex - frontierBase.U)))
      val nodeSlot = narrowSlot(localSlot, params.nodeSlots)
      val primitiveSlot = narrowSlot(localSlot, params.primitiveSlots)
      val instanceSlot = narrowSlot(localSlot, params.instanceSlots)
      val frontierSlot = narrowSlot(localSlot, params.frontierSlots)
      val instanceAuxiliaryResponse = instanceResponse && !takePrivateResponse &&
        instancePrimaryReceived(instanceSlot) && instanceAuxIssued(instanceSlot) &&
        !instanceAuxReceived(instanceSlot)
      val primaryStack = RtStackControl.unpack(instanceIdentity(instanceSlot).control.stackControl)
      val primaryVisibility = responseBits.data(0x0c * 8 + 7, 0x0c * 8)
      val primaryCullMask = instancePrivate(instanceSlot)(0x3c * 8 + 7, 0x3c * 8)
      val primaryBlasBase = responseBits.data(63, 0)
      val instancePrimaryNeedsHeader = instanceResponse && !takePrivateResponse &&
        !instanceAuxiliaryResponse && !responseBits.accessFault && !primaryStack.crossAs &&
        (primaryVisibility & primaryCullMask).orR && primaryBlasBase.orR

      when(instancePrimaryNeedsHeader) {
        // The operation-slot global response is acknowledged only after the
        // referenced BLAS header has returned, keeping unitIssue closed.
        instanceGlobal(instanceSlot) := responseBits.data
        instancePrimaryReceived(instanceSlot) := true.B
        instancePrimaryMask(instanceSlot) := responseBits.fragmentValid
      }.otherwise {
        progressValid := true.B
        progressEvent.target := Mux(nodeResponse, RtTarget.Node,
          Mux(primitiveResponse, RtTarget.Primitive,
            Mux(instanceResponse, RtTarget.Instance, RtTarget.FrontierControl)))
        progressEvent.slotIndex := localSlot
        progressEvent.update := 0.U.asTypeOf(progressEvent.update)
        progressEvent.update.accessFault := responseBits.accessFault
        progressEvent.update.faultClass := Mux(responseBits.accessFault, "h04".U, 0.U)
        when(takePrivateResponse) {
          progressEvent.update.privateReceivedMask := responseBits.fragmentValid
        }.otherwise {
          progressEvent.update.globalReceivedMask := Mux(instanceAuxiliaryResponse,
            instancePrimaryMask(instanceSlot), responseBits.fragmentValid)
        }

        when(nodeResponse) {
          when(takePrivateResponse) { nodePrivate(nodeSlot) := responseBits.data(767, 0) }
            .otherwise { nodeGlobal(nodeSlot) := responseBits.data }
        }.elsewhen(primitiveResponse) {
          when(takePrivateResponse) { primitivePrivate(primitiveSlot) := responseBits.data }
            .otherwise { primitiveGlobal(primitiveSlot) := responseBits.data(511, 0) }
        }.elsewhen(instanceResponse) {
          when(takePrivateResponse) {
            instancePrivate(instanceSlot) := responseBits.data
          }.elsewhen(instanceAuxiliaryResponse) {
            instanceAuxiliary(instanceSlot) := responseBits.data
            instanceAuxReceived(instanceSlot) := true.B
          }.otherwise {
            instanceGlobal(instanceSlot) := responseBits.data
          }
        }.elsewhen(frontierResponse) {
          when(takePrivateResponse) { frontierPrivate(frontierSlot) := responseBits.data(511, 0) }
        }
      }
    }
  }

  private def connectOperand(
    producer: Int,
    count: Int,
    issue: DecoupledIO[RtOperationSlotArrayOwnerEvent],
    identity: Vec[SlotIdentity],
    privateData: Vec[UInt],
    globalData: Vec[UInt],
    auxiliaryData: Vec[UInt]
  ): Unit = {
    val out = io.operand(producer)
    val indexInRange = issue.bits.slotIndex < count.U
    val issueSlot = narrowSlot(issue.bits.slotIndex, count)
    val selected = identity(issueSlot)
    val privateLine = privateData(issueSlot).pad(1024)
    out.valid := issue.valid && indexInRange && selected.valid &&
      selected.ownerRequestIndex === issue.bits.ownerRequestIndex
    out.bits := 0.U.asTypeOf(out.bits)
    out.bits.requestControlIndex := issue.bits.ownerRequestIndex
    out.bits.control := selected.control
    out.bits.control.phase := RtRequestPhase.Executing
    out.bits.privateData := privateLine
    out.bits.globalData := globalData(issueSlot).pad(1024)
    out.bits.auxiliaryData := auxiliaryData(issueSlot).pad(1024)
    out.bits.selectedFrontierEntry := selectedEntry(privateLine, selected.control)
    out.bits.rawPayload := globalData(issueSlot).pad(1024)
    issue.ready := out.ready && indexInRange && selected.valid &&
      selected.ownerRequestIndex === issue.bits.ownerRequestIndex
    when(issue.fire) { identity(issueSlot).valid := false.B }
    when(issue.valid) {
      assert(indexInRange && selected.valid &&
        selected.ownerRequestIndex === issue.bits.ownerRequestIndex,
        "RT unit issue lost its bound operand-slot owner")
    }
  }
  private val nodeNoAuxiliary = Wire(Vec(params.nodeSlots, UInt(1.W)))
  private val primitiveNoAuxiliary = Wire(Vec(params.primitiveSlots, UInt(1.W)))
  private val frontierNoGlobal = Wire(Vec(params.frontierSlots, UInt(1.W)))
  private val frontierNoAuxiliary = Wire(Vec(params.frontierSlots, UInt(1.W)))
  nodeNoAuxiliary.foreach(_ := 0.U)
  primitiveNoAuxiliary.foreach(_ := 0.U)
  frontierNoGlobal.foreach(_ := 0.U)
  frontierNoAuxiliary.foreach(_ := 0.U)
  connectOperand(RtProducerKind.NodeValue, params.nodeSlots, io.nodeUnitIssue,
    nodeIdentity, nodePrivate, nodeGlobal, nodeNoAuxiliary)
  connectOperand(RtProducerKind.PrimitiveValue, params.primitiveSlots,
    io.primitiveUnitIssue, primitiveIdentity, primitivePrivate, primitiveGlobal,
    primitiveNoAuxiliary)
  connectOperand(RtProducerKind.InstanceValue, params.instanceSlots,
    io.instanceUnitIssue, instanceIdentity, instancePrivate, instanceGlobal,
    instanceAuxiliary)
  connectOperand(RtProducerKind.StackValue, params.frontierSlots,
    io.frontierUnitIssue, frontierIdentity, frontierPrivate, frontierNoGlobal,
    frontierNoAuxiliary)
}
