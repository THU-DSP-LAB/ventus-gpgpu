/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, DecoupledIO, Fill, PopCount, Queue,
  Valid, ValidIO, log2Ceil}

class RtOperandReservation(core: RtCoreParams, slotCount: Int) extends Bundle {
  val slotIndex = UInt(math.max(1, log2Ceil(slotCount)).W)
  val ownerRequestIndex = UInt(core.widths.requestIndexBits.W)
  val context = new RtOperationContext
}

/** Read-only ingress descriptor: no payload, warp/lane identity or PDS address. */
class RtInitialPrivateRead(core: RtCoreParams, destinationIndexBits: Int) extends Bundle {
  val blockAddress = UInt(32.W)
  val ownerRequestIndex = UInt(core.widths.requestIndexBits.W)
  val destinationIndex = UInt(destinationIndexBits.W)
  val fragmentValid = UInt(4.W)
}

/** Unified-memory operand collector for the four independent target slot arrays.
  *
  * A destination slot and its initial private read are accepted atomically.
  * The registered read ingress prevents a response before slot ownership is
  * installed, and isolates scheduler acceptance from external memory ready.
  * This module stores the raw private/VTAS line beside that slot and serializes progress
  * events so an accepted response can never race the corresponding issued
  * mask update. Multiple unified Memory Unit transactions may be outstanding.
  * Response routing is registered before payload/progress commit; the upstream
  * Memory Unit retains its existing response holding until the final handshake.
  * Scene fetch and response progress still use one event serializer;
  * initial private issued masks are installed directly at slot reservation.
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
    val nodeOperand = Decoupled(new RtNodeOperand(core))
    val primitiveOperand = Decoupled(new RtPrimitiveOperand(core))
    val instanceOperand = Decoupled(new RtInstanceOperand(core))
    val frontierOperand = Decoupled(new RtFrontierOperand(core))
    def operand = Seq(nodeOperand, primitiveOperand, instanceOperand, frontierOperand)

    val initialPrivateRead = Flipped(Vec(4, Decoupled(new RtInitialPrivateRead(core, destinationIndexBits))))
    val memoryRequest = Decoupled(new RtMemReq128(core, destinationIndexBits))
    val memoryResponse = Flipped(Decoupled(new RtMemRsp128(core, destinationIndexBits)))
    val protocolFault = Decoupled(new RtProtocolFault(core.widths))
  })

  // Four independent narrow target ingress credits allow different Control
  // banks to reserve concurrently. No wide payload or backend-specific queue.
  // flow=false installs the destination before any request can leave.
  private val initialReads = Seq.fill(4)(Module(new Queue(
    new RtInitialPrivateRead(core, destinationIndexBits), 1, pipe = false, flow = false)))
  private val rayReads = Module(new RtResettableRRArbiter(
    new RtInitialPrivateRead(core, destinationIndexBits), 4))
  for (target <- 0 until 4) {
    initialReads(target).io.enq <> io.initialPrivateRead(target)
    rayReads.io.in(target) <> initialReads(target).io.deq
    when(io.initialPrivateRead(target).fire) {
      RtSemanticAuditScaffold.check(io.initialPrivateRead(target).bits.fragmentValid.orR)
    }
  }
  private val rayRequest = Wire(Decoupled(new RtMemReq128(core, destinationIndexBits)))
  private val sceneRequest = Wire(Decoupled(new RtMemReq128(core, destinationIndexBits)))
  private val requests = Module(new RtResettableRRArbiter(
    new RtMemReq128(core, destinationIndexBits), 2))
  requests.io.in(0) <> rayRequest
  requests.io.in(1) <> sceneRequest
  io.memoryRequest <> requests.io.out
  rayRequest.valid := rayReads.io.out.valid
  rayReads.io.out.ready := rayRequest.ready
  rayRequest.bits := 0.U.asTypeOf(rayRequest.bits)
  rayRequest.bits.accessKind := RtMemAccessKind.Shared
  rayRequest.bits.operandRole := RtMemOperandRole.RayState
  rayRequest.bits.blockAddress := rayReads.io.out.bits.blockAddress
  rayRequest.bits.byteMask := Fill(128, 1.U(1.W))
  rayRequest.bits.fragmentValid := rayReads.io.out.bits.fragmentValid
  rayRequest.bits.destinationKind := RtMemDestinationKind.Operand
  rayRequest.bits.ownerRequestIndex := rayReads.io.out.bits.ownerRequestIndex
  rayRequest.bits.destinationIndex := rayReads.io.out.bits.destinationIndex

  private class SlotIdentity extends Bundle {
    val valid = Bool()
    val ownerRequestIndex = UInt(core.widths.requestIndexBits.W)
    val context = new RtOperationContext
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
  private val instancePrimaryReceived = RegInit(VecInit(Seq.fill(params.instanceSlots)(false.B)))
  private val instancePrimaryMask = Reg(Vec(params.instanceSlots, UInt(4.W)))
  // VTAS V2 only requires non-Box4 records to be eight-byte aligned.  A
  // triangle/AABB or instance may therefore straddle two current 128-byte L1D
  // packets.  These local stages assemble that record before unitIssue; the
  // scheduler still observes exactly one logical global operand.
  private val primaryNeedFirst = 0.U(3.W)
  private val primaryWaitFirst = 1.U(3.W)
  private val primaryNeedTail = 2.U(3.W)
  private val primaryWaitTail = 3.U(3.W)
  private val primaryComplete = 4.U(3.W)
  private val primitivePrimaryStage = RegInit(VecInit(
    Seq.fill(params.primitiveSlots)(0.U(3.W))))
  private val primitiveFirstLine = Reg(Vec(params.primitiveSlots, UInt(1024.W)))
  private val instancePrimaryStage = RegInit(VecInit(
    Seq.fill(params.instanceSlots)(0.U(3.W))))
  private val instanceFirstLine = Reg(Vec(params.instanceSlots, UInt(1024.W)))
  private val instanceAuxiliaryStage = RegInit(VecInit(
    Seq.fill(params.instanceSlots)(0.U(3.W))))
  private val instanceAuxiliaryFirstLine = Reg(Vec(params.instanceSlots, UInt(1024.W)))

  private def capture(count: Int, reservation: ValidIO[RtOperandReservation],
                      identity: Vec[SlotIdentity]): Unit = {
    val slot = narrowSlot(reservation.bits.slotIndex, count)
    when(reservation.valid) {
      RtSemanticAuditScaffold.check(reservation.bits.slotIndex < count.U)
      identity(slot).valid := true.B
      identity(slot).ownerRequestIndex := reservation.bits.ownerRequestIndex
      identity(slot).context := reservation.bits.context
    }
  }
  capture(params.nodeSlots, io.nodeReservation, nodeIdentity)
  capture(params.primitiveSlots, io.primitiveReservation, primitiveIdentity)
  capture(params.instanceSlots, io.instanceReservation, instanceIdentity)
  capture(params.frontierSlots, io.frontierReservation, frontierIdentity)
  // Raw payload is overwritten by a complete logical response before normal
  // unit issue. Reservation initializes ownership/masks, not thousands of
  // don't-care data bits. In particular, late bank-arbiter ready must not
  // drive a payload-wide clear tree. Staged first lines are read only in Tail.
  when(io.primitiveReservation.valid) {
    val slot = narrowSlot(io.primitiveReservation.bits.slotIndex, params.primitiveSlots)
    primitivePrimaryStage(slot) := primaryNeedFirst
  }
  when(io.instanceReservation.valid) {
    val slot = narrowSlot(io.instanceReservation.bits.slotIndex, params.instanceSlots)
    instancePrimaryStage(slot) := primaryNeedFirst
    instanceAuxiliaryStage(slot) := primaryNeedFirst
    instancePrimaryReceived(slot) := false.B
    instancePrimaryMask(slot) := 0.U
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
    val isAuxiliary = Bool()
    val isStagedRecord = Bool()
    val isRecordTail = Bool()
    val fragmentValid = UInt(4.W)
    val logicalFragmentValid = UInt(4.W)
    val addressBase = UInt(32.W)
    val addressOffset = UInt(32.W)
    val blockAddress = UInt(32.W)
  }

  private val candidates = Wire(Vec(flatCount + params.instanceSlots, new PacketCandidate))
  candidates.foreach(_ := 0.U.asTypeOf(new PacketCandidate))
  private var candidateBase = 0

  private def selectedEntry(data: UInt, control: RtOperationContext): UInt = {
    val entries = VecInit((0 until 6).map(slot => data(slot * 64 + 63, slot * 64)))
    val stack = RtStackControl.unpack(control.stackControl)
    entries(Mux(stack.currentEntryValid, stack.currentEntrySlot, stack.stackTopPtr))
  }

  private def selectedObjectAddress(
    target: Int,
    privateLine: UInt,
    control: RtOperationContext
  ): UInt = {
    val entry = selectedEntry(privateLine, control)
    val activeAsBase = privateLine(0x5f * 8 + 7, 0x58 * 8)
    val activeInstanceRef = privateLine(0x77 * 8 + 7, 0x70 * 8)
    val byteOffset = entry(31, 0) & "hfffffff8".U
    if (target == RtTarget.InstanceValue) {
      Mux(RtStackControl.unpack(control.stackControl).crossAs,
        activeInstanceRef, activeAsBase + byteOffset)
    } else {
      activeAsBase + byteOffset
    }
  }

  private def installCandidates(
    target: Int,
    count: Int,
    status: Vec[RtOperationSlotCommon],
    identity: Vec[SlotIdentity],
    privateData: Vec[UInt]
  ): Unit = {
    for (slot <- 0 until count) {
      val globalIndex = candidateBase + slot
      val collecting = status(slot).state === RtOperationSlotState.ReservedCollecting &&
        identity(slot).valid && identity(slot).ownerRequestIndex === status(slot).ownerRequestIndex &&
        !status(slot).accessFault
      val globalPending = status(slot).globalRequiredMask & ~status(slot).globalIssuedMask
      val privateComplete = status(slot).privateReceivedMask === status(slot).privateRequiredMask
      val privateLine = privateData(slot).pad(1024)
      // Only the low seven bits are needed to decide record staging. Keep
      // the full address addition after the candidate-selection register.
      val entry = selectedEntry(privateLine, identity(slot).context)
      val crossAs = (target == RtTarget.InstanceValue).B &&
        RtStackControl.unpack(identity(slot).context.stackControl).crossAs
      val addressBase = Mux(crossAs, privateLine(0x73 * 8 + 7, 0x70 * 8),
        privateLine(0x5b * 8 + 7, 0x58 * 8))
      val addressOffset = Mux(crossAs, 0.U(32.W), entry(31, 0) & "hfffffff8".U)
      val recordOffset = (addressBase(6, 0) + addressOffset(6, 0))(6, 0)
      val stagedTarget = target == RtTarget.PrimitiveValue ||
        target == RtTarget.InstanceValue
      val primaryStage = if (target == RtTarget.PrimitiveValue) {
        primitivePrimaryStage(slot)
      } else if (target == RtTarget.InstanceValue) {
        instancePrimaryStage(slot)
      } else {
        primaryComplete
      }
      val stagedRecord = (if (stagedTarget) recordOffset.orR else false.B)
      val stagedNeedsPacket = stagedRecord &&
        (primaryStage === primaryNeedFirst || primaryStage === primaryNeedTail)
      val ordinaryNeedsPacket = !stagedRecord && globalPending.orR

      candidates(globalIndex).valid := collecting && privateComplete &&
        (ordinaryNeedsPacket || stagedNeedsPacket)
      candidates(globalIndex).target := target.U
      candidates(globalIndex).slotIndex := slot.U
      candidates(globalIndex).ownerRequestIndex := status(slot).ownerRequestIndex
      candidates(globalIndex).isAuxiliary := false.B
      candidates(globalIndex).isStagedRecord := stagedRecord
      candidates(globalIndex).isRecordTail := stagedRecord &&
        primaryStage === primaryNeedTail
      candidates(globalIndex).fragmentValid := Mux(stagedRecord, "hf".U,
        globalPending)
      candidates(globalIndex).logicalFragmentValid := globalPending
      candidates(globalIndex).addressBase := addressBase
      candidates(globalIndex).addressOffset := addressOffset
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
  // instance node. A return reads the immutable 64-byte trace-input prefix
  // from the request-matching public PDS handoff. An arbitrarily 4-byte-aligned
  // PDS prefix may span two physical 128-byte Memory Unit packets.
  private val auxiliaryBase = flatCount
  for (slot <- 0 until params.instanceSlots) {
    val candidateIndex = auxiliaryBase + slot
    val stack = RtStackControl.unpack(instanceIdentity(slot).context.stackControl)
    val visibility = instanceGlobal(slot)(0x0c * 8 + 7, 0x0c * 8)
    val cullMask = instancePrivate(slot)(0x3c * 8 + 7, 0x3c * 8)
    val blasBase = instanceGlobal(slot)(63, 0)
    val primaryComplete = instancePrimaryReceived(slot)
    val needsHeader = !stack.crossAs && (visibility & cullMask).orR && blasBase.orR
    val needsAuxiliary = stack.crossAs || needsHeader
    val auxiliaryStage = instanceAuxiliaryStage(slot)
    candidates(candidateIndex).valid :=
      io.instanceStatus(slot).state === RtOperationSlotState.ReservedCollecting &&
        instanceIdentity(slot).valid && primaryComplete && needsAuxiliary &&
        (auxiliaryStage === primaryNeedFirst || auxiliaryStage === primaryNeedTail)
    candidates(candidateIndex).target := RtTarget.Instance
    candidates(candidateIndex).slotIndex := slot.U
    candidates(candidateIndex).ownerRequestIndex := io.instanceStatus(slot).ownerRequestIndex
    candidates(candidateIndex).isAuxiliary := true.B
    candidates(candidateIndex).isRecordTail := auxiliaryStage === primaryNeedTail
    // A response is a physical 128-byte packet. Only the logical prefix is
    // retained after alignment/assembly; the extra bytes gain no authority.
    candidates(candidateIndex).fragmentValid := "b1111".U
    candidates(candidateIndex).addressBase := Mux(stack.crossAs,
      instanceIdentity(slot).context.pdsAddress, blasBase(31, 0))
  }

  private val candidateMask = VecInit(candidates.map(_.valid)).asUInt
  private val responseWaiting = io.memoryResponse.valid
  private val canStartPacket = !progressValid && !faultValid && !responseWaiting
  private val packetValid = RegInit(false.B)
  private val packet = Reg(new PacketCandidate)
  private val addressStage = RegInit(0.U(2.W))
  private val addressInput = Reg(new PacketCandidate)
  private val candidateIndex = Reg(UInt(math.max(1, log2Ceil(candidates.length)).W))
  private val addressLow = Reg(UInt(18.W))
  private val addressHigh = Reg(UInt(17.W))
  private val packetSelector = Module(new RtRoundRobinSelector(
    candidates.length, math.max(1, log2Ceil(candidates.length))))
  // First register selection, then read the selected descriptor. Eligibility
  // and RR arbitration must not feed the wide metadata mux in the same cycle.
  // The slot cannot complete/reallocate while this unissued operand is missing.
  // Snapshot the complete global candidate before it reaches memory arbitration.
  // A response may then update the live slot while this packet is
  // backpressured without changing the held request fields.  Response
  // priority is required to drain older owners on the unified response channel.
  private val canSelectPacket = canStartPacket && !packetValid && addressStage === 0.U
  packetSelector.io.readyMask := Mux(canSelectPacket, candidateMask, 0.U)
  private val candidate = candidates(candidateIndex)
  private val activePacket = packet
  private val packetAvailable = packetValid
  packetSelector.io.issue.ready := canSelectPacket

  // RtResettableRRArbiter explicitly tolerates a selected producer pausing
  // valid.  Pause this buffered request while an older response or its
  // progress event owns the serializer; packet itself remains stable.
  sceneRequest.valid := packetAvailable && canStartPacket
  sceneRequest.bits := 0.U.asTypeOf(sceneRequest.bits)
  sceneRequest.bits.accessKind := RtMemAccessKind.Global
  sceneRequest.bits.operandRole := Mux(activePacket.isAuxiliary,
    RtMemOperandRole.Auxiliary, RtMemOperandRole.Scene)
  sceneRequest.bits.blockAddress := activePacket.blockAddress
  sceneRequest.bits.byteMask := Fill(128, 1.U(1.W))
  sceneRequest.bits.fragmentValid := activePacket.fragmentValid
  sceneRequest.bits.destinationKind := RtMemDestinationKind.Operand
  sceneRequest.bits.ownerRequestIndex := activePacket.ownerRequestIndex
  sceneRequest.bits.destinationIndex := activePacket.slotIndex

  private val packetFire = sceneRequest.fire
  // A real pipeline cut, not a zero-latency skid bypass. Selection owns this
  // one pending descriptor until memory fire; issued masks still change only
  // on that fire. Address arithmetic is modulo the existing 32-bit port width.
  when(packetSelector.io.issue.fire) {
    candidateIndex := packetSelector.io.issue.bits
    addressStage := 3.U
  }
  when(addressStage === 3.U) {
    RtSemanticAuditScaffold.check(candidate.valid, "RT selected operand must remain pending until descriptor capture")
    addressInput := candidate
    addressStage := 1.U
  }
  when(addressStage === 1.U) {
    // The optional tail contributes before alignment. Retain TWO carry bits:
    // 0xffff + 0xffff + 128 can overflow a 17-bit intermediate.
    addressLow := (addressInput.addressBase(15, 0) +&
      addressInput.addressOffset(15, 0)) +& Mux(addressInput.isRecordTail, 128.U, 0.U)
    addressHigh := addressInput.addressBase(31, 16) +& addressInput.addressOffset(31, 16)
    addressStage := 2.U
  }
  when(addressStage === 2.U) {
    val high = addressHigh + addressLow(17, 16)
    packetValid := true.B
    packet := addressInput
    packet.blockAddress := Cat(high(15, 0), addressLow(15, 7), 0.U(7.W))
    addressStage := 0.U
  }
  when(sceneRequest.valid) {
    RtSemanticAuditScaffold.check(activePacket.fragmentValid.orR,
      "RT operand fetch must never issue a zero-fragment packet")
  }
  when(packetFire) {
    packetValid := false.B
    when(activePacket.isStagedRecord) {
      when(activePacket.target === RtTarget.Primitive) {
        val slot = narrowSlot(activePacket.slotIndex, params.primitiveSlots)
        primitivePrimaryStage(slot) := Mux(activePacket.isRecordTail,
          primaryWaitTail, primaryWaitFirst)
      }.otherwise {
        val slot = narrowSlot(activePacket.slotIndex, params.instanceSlots)
        instancePrimaryStage(slot) := Mux(activePacket.isRecordTail,
          primaryWaitTail, primaryWaitFirst)
      }
      // One or two physical lines implement one logical operand.  Publish the
      // logical issued mask once, with the first physical request.
      when(!activePacket.isRecordTail) {
        progressValid := true.B
        progressEvent.target := activePacket.target
        progressEvent.slotIndex := activePacket.slotIndex
        progressEvent.update := 0.U.asTypeOf(progressEvent.update)
        progressEvent.update.globalIssuedMask := activePacket.logicalFragmentValid
      }
    }.elsewhen(activePacket.isAuxiliary) {
      val slot = narrowSlot(activePacket.slotIndex, params.instanceSlots)
      instanceAuxiliaryStage(slot) := Mux(activePacket.isRecordTail,
        primaryWaitTail, primaryWaitFirst)
    }.otherwise {
      progressValid := true.B
      progressEvent.target := activePacket.target
      progressEvent.slotIndex := activePacket.slotIndex
      progressEvent.update := 0.U.asTypeOf(progressEvent.update)
      progressEvent.update.globalIssuedMask := activePacket.fragmentValid
    }
  }

  // Return role, not backend placement, selects the consumer payload.
  private val takePrivateResponse = io.memoryResponse.bits.operandRole === RtMemOperandRole.RayState
  private val responseValid = io.memoryResponse.valid
  private val responseBits = io.memoryResponse.bits
  private val responseRouteValid = RegInit(false.B)
  private val responseTargets = Reg(UInt(4.W))
  private val responseMatches = Reg(Bool())
  private val responseSlot = Reg(UInt(destinationIndexBits.W))
  private val responseOwner = Reg(UInt(core.widths.requestIndexBits.W))
  // R0 only captures a narrow route. It does not consume the response or
  // publish received masks; ready stays low until R1 can commit. No wide
  // payload copy and no consume/refill combinational ready bypass.
  io.memoryResponse.ready := responseRouteValid && !progressValid && !faultValid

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
  private val primitiveBase = params.nodeSlots
  private val instanceBase = primitiveBase + params.primitiveSlots
  private val frontierBase = instanceBase + params.instanceSlots
  when(responseValid && !responseRouteValid && !progressValid && !faultValid) {
    RtSemanticAuditScaffold.check(PopCount(flatMatches) <= 1.U,
      "RT operand response must have exactly one target-slot owner")
    responseRouteValid := true.B
    responseMatches := flatMatches.asUInt.orR
    responseTargets := Cat(
      flatMatches.asUInt(flatCount - 1, frontierBase).orR,
      flatMatches.asUInt(frontierBase - 1, instanceBase).orR,
      flatMatches.asUInt(instanceBase - 1, primitiveBase).orR,
      flatMatches.asUInt(primitiveBase - 1, 0).orR)
    // destinationIndex already is the target-local slot. Do not encode a
    // flat 68-entry match, classify ranges, then subtract a target base.
    responseSlot := responseBits.destinationIndex
    responseOwner := responseBits.ownerRequestIndex
  }
  when(responseRouteValid) {
    RtSemanticAuditScaffold.check(responseValid && responseBits.ownerRequestIndex === responseOwner &&
      responseBits.destinationIndex === responseSlot,
      "RT response producer must hold its owner until response commit")
  }
  private val nodeResponse = responseTargets(0)
  private val primitiveResponse = responseTargets(1)
  private val instanceResponse = responseTargets(2)
  private val frontierResponse = responseTargets(3)

  when(io.memoryResponse.fire) {
    responseRouteValid := false.B
    when(!responseMatches || responseBits.destinationKind =/= RtMemDestinationKind.Operand ||
      responseBits.isWriteAck || responseBits.operandRole > RtMemOperandRole.Auxiliary) {
      faultValid := true.B
      faultBits := 0.U.asTypeOf(faultBits)
      faultBits.cause := "h07".U
    }.otherwise {
      val localSlot = responseSlot
      val nodeSlot = narrowSlot(localSlot, params.nodeSlots)
      val primitiveSlot = narrowSlot(localSlot, params.primitiveSlots)
      val instanceSlot = narrowSlot(localSlot, params.instanceSlots)
      val frontierSlot = narrowSlot(localSlot, params.frontierSlots)
      val primitiveAddress = selectedObjectAddress(RtTarget.PrimitiveValue,
        primitivePrivate(primitiveSlot), primitiveIdentity(primitiveSlot).context)
      val primitiveOffset = primitiveAddress(6, 0)
      val primitiveWaitingFirst =
        primitivePrimaryStage(primitiveSlot) === primaryWaitFirst
      val primitiveWaitingTail =
        primitivePrimaryStage(primitiveSlot) === primaryWaitTail
      val stagedPrimitiveResponse = primitiveResponse && !takePrivateResponse &&
        (primitiveWaitingFirst || primitiveWaitingTail)
      val primitiveCrosses = primitiveOffset > 64.U
      val primitiveLowLine = Mux(primitiveWaitingTail,
        primitiveFirstLine(primitiveSlot), responseBits.data)
      val primitiveHighLine = Mux(primitiveWaitingTail,
        responseBits.data, 0.U)
      val assembledPrimitive =
        (Cat(primitiveHighLine, primitiveLowLine) >>
          (primitiveOffset << 3))(511, 0)

      val instanceAddress = selectedObjectAddress(RtTarget.InstanceValue,
        instancePrivate(instanceSlot), instanceIdentity(instanceSlot).context)
      val instanceOffset = instanceAddress(6, 0)
      val instanceWaitingFirst =
        instancePrimaryStage(instanceSlot) === primaryWaitFirst
      val instanceWaitingTail =
        instancePrimaryStage(instanceSlot) === primaryWaitTail
      val stagedInstanceResponse = instanceResponse && !takePrivateResponse &&
        (instanceWaitingFirst || instanceWaitingTail)
      val instanceLowLine = Mux(instanceWaitingTail,
        instanceFirstLine(instanceSlot), responseBits.data)
      val instanceHighLine = Mux(instanceWaitingTail,
        responseBits.data, 0.U)
      val assembledInstance =
        (Cat(instanceHighLine, instanceLowLine) >>
          (instanceOffset << 3))(1023, 0)
      val primaryStack = RtStackControl.unpack(instanceIdentity(instanceSlot).context.stackControl)
      val auxiliaryWaitingFirst =
        instanceAuxiliaryStage(instanceSlot) === primaryWaitFirst
      val auxiliaryWaitingTail =
        instanceAuxiliaryStage(instanceSlot) === primaryWaitTail
      val instanceAuxiliaryResponse = instanceResponse && !takePrivateResponse &&
        instancePrimaryReceived(instanceSlot) &&
        (auxiliaryWaitingFirst || auxiliaryWaitingTail)
      val auxiliaryOffset = Mux(primaryStack.crossAs,
        instanceIdentity(instanceSlot).context.pdsAddress(6, 0), 0.U)
      val auxiliaryCrosses = primaryStack.crossAs && auxiliaryOffset > 64.U
      val auxiliaryLowLine = Mux(auxiliaryWaitingTail,
        instanceAuxiliaryFirstLine(instanceSlot), responseBits.data)
      val auxiliaryHighLine = Mux(auxiliaryWaitingTail, responseBits.data, 0.U)
      val assembledAuxiliary =
        (Cat(auxiliaryHighLine, auxiliaryLowLine) >>
          (auxiliaryOffset << 3))(1023, 0)
      val primaryVisibility = responseBits.data(0x0c * 8 + 7, 0x0c * 8)
      val primaryCullMask = instancePrivate(instanceSlot)(0x3c * 8 + 7, 0x3c * 8)
      val primaryBlasBase = responseBits.data(63, 0)
      val instancePrimaryNeedsAuxiliary = instanceResponse && !takePrivateResponse &&
        !instanceAuxiliaryResponse && !responseBits.accessFault &&
        (primaryStack.crossAs ||
          ((primaryVisibility & primaryCullMask).orR && primaryBlasBase.orR))
      val assembledVisibility = assembledInstance(0x0c * 8 + 7, 0x0c * 8)
      val assembledBlasBase = assembledInstance(63, 0)
      val stagedInstanceNeedsAuxiliary = stagedInstanceResponse && instanceWaitingTail &&
        !responseBits.accessFault &&
        (primaryStack.crossAs ||
          ((assembledVisibility & primaryCullMask).orR && assembledBlasBase.orR))

      when(stagedPrimitiveResponse) {
        when(responseBits.accessFault) {
          primitivePrimaryStage(primitiveSlot) := primaryComplete
          progressValid := true.B
          progressEvent.target := RtTarget.Primitive
          progressEvent.slotIndex := localSlot
          progressEvent.update := 0.U.asTypeOf(progressEvent.update)
          progressEvent.update.globalReceivedMask :=
            io.primitiveStatus(primitiveSlot).globalRequiredMask
          progressEvent.update.accessFault := true.B
          progressEvent.update.faultClass := "h04".U
        }.elsewhen(primitiveWaitingFirst && primitiveCrosses) {
          primitiveFirstLine(primitiveSlot) := responseBits.data
          primitivePrimaryStage(primitiveSlot) := primaryNeedTail
        }.otherwise {
          primitiveGlobal(primitiveSlot) := assembledPrimitive
          primitivePrimaryStage(primitiveSlot) := primaryComplete
          progressValid := true.B
          progressEvent.target := RtTarget.Primitive
          progressEvent.slotIndex := localSlot
          progressEvent.update := 0.U.asTypeOf(progressEvent.update)
          progressEvent.update.globalReceivedMask :=
            io.primitiveStatus(primitiveSlot).globalRequiredMask
        }
      }.elsewhen(stagedInstanceResponse) {
        when(responseBits.accessFault) {
          instancePrimaryStage(instanceSlot) := primaryComplete
          progressValid := true.B
          progressEvent.target := RtTarget.Instance
          progressEvent.slotIndex := localSlot
          progressEvent.update := 0.U.asTypeOf(progressEvent.update)
          progressEvent.update.globalReceivedMask :=
            io.instanceStatus(instanceSlot).globalRequiredMask
          progressEvent.update.accessFault := true.B
          progressEvent.update.faultClass := "h04".U
        }.elsewhen(instanceWaitingFirst) {
          // Every non-zero-offset 128-byte instance spans two current lines.
          instanceFirstLine(instanceSlot) := responseBits.data
          instancePrimaryStage(instanceSlot) := primaryNeedTail
        }.elsewhen(stagedInstanceNeedsAuxiliary) {
          instanceGlobal(instanceSlot) := assembledInstance
          instancePrimaryStage(instanceSlot) := primaryComplete
          instancePrimaryReceived(instanceSlot) := true.B
          instancePrimaryMask(instanceSlot) :=
            io.instanceStatus(instanceSlot).globalRequiredMask
        }.otherwise {
          instanceGlobal(instanceSlot) := assembledInstance
          instancePrimaryStage(instanceSlot) := primaryComplete
          progressValid := true.B
          progressEvent.target := RtTarget.Instance
          progressEvent.slotIndex := localSlot
          progressEvent.update := 0.U.asTypeOf(progressEvent.update)
          progressEvent.update.globalReceivedMask :=
            io.instanceStatus(instanceSlot).globalRequiredMask
        }
      }.elsewhen(instancePrimaryNeedsAuxiliary) {
        // The operation-slot global response is acknowledged only after the
        // referenced BLAS header has returned, keeping unitIssue closed.
        instanceGlobal(instanceSlot) := responseBits.data
        instancePrimaryReceived(instanceSlot) := true.B
        instancePrimaryMask(instanceSlot) := responseBits.fragmentValid
      }.elsewhen(instanceAuxiliaryResponse && !responseBits.accessFault &&
          auxiliaryWaitingFirst && auxiliaryCrosses) {
        instanceAuxiliaryFirstLine(instanceSlot) := responseBits.data
        instanceAuxiliaryStage(instanceSlot) := primaryNeedTail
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
            instanceAuxiliary(instanceSlot) := assembledAuxiliary
            instanceAuxiliaryStage(instanceSlot) := primaryComplete
          }.otherwise {
            instanceGlobal(instanceSlot) := responseBits.data
          }
        }.elsewhen(frontierResponse) {
          when(takePrivateResponse) { frontierPrivate(frontierSlot) := responseBits.data(511, 0) }
        }
      }
    }
  }

  private def connectOperand[T <: RtOperationOperand](
    out: DecoupledIO[T],
    count: Int,
    issue: DecoupledIO[RtOperationSlotArrayOwnerEvent],
    identity: Vec[SlotIdentity],
    privateData: Vec[UInt],
    globalData: Vec[UInt],
    auxiliaryData: Vec[UInt]
  ): Unit = {
    val indexInRange = issue.bits.slotIndex < count.U
    val issueSlot = narrowSlot(issue.bits.slotIndex, count)
    val selected = identity(issueSlot)
    val privateLine = privateData(issueSlot).pad(1024)
    out.valid := issue.valid && indexInRange && selected.valid &&
      selected.ownerRequestIndex === issue.bits.ownerRequestIndex
    out.bits := 0.U.asTypeOf(out.bits)
    out.bits.requestControlIndex := issue.bits.ownerRequestIndex
    out.bits.stackControl := selected.context.stackControl
    out.bits match {
      case compute: RtComputeOperand =>
        compute.frontierSlotClass := selected.context.frontierSlotClass
        compute.privateData := privateData(issueSlot)
        compute.globalData := globalData(issueSlot)
        // Production never consumes the diagnostic carrier.
        compute.rawPayload := 0.U
      case frontier: RtFrontierOperand =>
        frontier.committedHit := RtPrivateLayout.word(privateLine, 0x3c)(8)
    }
    out.bits match {
      case instance: RtInstanceOperand =>
        instance.auxiliaryData := auxiliaryData(issueSlot)
      case _ =>
    }
    out.bits.selectedFrontierEntry := selectedEntry(privateLine, selected.context)
    issue.ready := out.ready && indexInRange && selected.valid &&
      selected.ownerRequestIndex === issue.bits.ownerRequestIndex
    when(issue.fire) { identity(issueSlot).valid := false.B }
    when(issue.valid) {
      RtSemanticAuditScaffold.check(indexInRange && selected.valid &&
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
  connectOperand(io.nodeOperand, params.nodeSlots, io.nodeUnitIssue,
    nodeIdentity, nodePrivate, nodeGlobal, nodeNoAuxiliary)
  connectOperand(io.primitiveOperand, params.primitiveSlots,
    io.primitiveUnitIssue, primitiveIdentity, primitivePrivate, primitiveGlobal,
    primitiveNoAuxiliary)
  connectOperand(io.instanceOperand, params.instanceSlots,
    io.instanceUnitIssue, instanceIdentity, instancePrivate, instanceGlobal,
    instanceAuxiliary)
  connectOperand(io.frontierOperand, params.frontierSlots,
    io.frontierUnitIssue, frontierIdentity, frontierPrivate, frontierNoGlobal,
    frontierNoAuxiliary)
}
