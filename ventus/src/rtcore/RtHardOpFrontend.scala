/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, Enum, PopCount, PriorityEncoder, UIntToOH, Valid}

/** Reassembles the accepted dual-source V5 carrier and owns warp admission.
  *
  * The control-store read port is used only by resume validation. It prevents
  * the ingress buffer from becoming a second persistent private-address
  * authority after a new traversal has been admitted.
  */
class RtHardOpFrontend(params: RtCoreParams) extends Module {
  private val storeParams = RtRequestControlStoreParams(
    params.requestEntryCount,
    readPortCount = 1,
    params.widths,
    params.bankCount
  )

  val io = IO(new Bundle {
    val issueHeader = Flipped(Decoupled(new RtHardOpIssueHeader(params)))
    val issueLaneBeat = Flipped(Decoupled(new RtHardOpIssueLaneBeat(params)))

    val fenceReady = Input(Vec(params.warpCount, Bool()))
    val placementValid = Input(Vec(params.warpCount, Bool()))
    val privateRegionBase = Input(Vec(params.warpCount, UInt(32.W)))
    val privateRegionLimit = Input(Vec(params.warpCount, UInt(32.W)))
    val freeMask = Input(UInt(params.requestEntryCount.W))

    val controlReadIndex = Output(UInt(params.widths.requestIndexBits.W))
    val controlRead = Input(new RtRequestControlEntry(params.widths))
    val controlWrite = Decoupled(new RtRequestControlStoreWrite(storeParams))
    val resumeRequest = Decoupled(new RtResumeRequest(params))

    val completion = Flipped(Decoupled(new RtLaneCompletion(params)))
    val traverseWriteback = Decoupled(new RtTraverseWriteback(params))
    val releaseCompletion = Decoupled(new RtReleaseCompletion(params))
    val releaseCommit = Valid(new RtReleaseCompletion(params))
    val protocolFault = Decoupled(new RtProtocolFault(params.widths))
    val resident = Output(Vec(params.warpCount, new RtResidentWarpRecord(params)))
    val traverseIssueEligible = Output(UInt(params.warpCount.W))
    val releaseIssueEligible = Output(UInt(params.warpCount.W))
  })

  private val Seq(idle, collect, allocate, publish, resumeValidate, resumeShrink,
    resumePublish, releaseValidate) = Enum(8)
  private val state = RegInit(idle)
  private val header = Reg(new RtHardOpIssueHeader(params))
  private val pdsAddress = Reg(Vec(params.laneCount, UInt(32.W)))
  private val privateAddress = Reg(Vec(params.laneCount, UInt(32.W)))
  private val expectedPdsBeats = Reg(UInt(params.issueBeatCount.W))
  private val expectedPrivateBeats = Reg(UInt(params.issueBeatCount.W))
  private val receivedPdsBeats = RegInit(0.U(params.issueBeatCount.W))
  private val receivedPrivateBeats = RegInit(0.U(params.issueBeatCount.W))
  private val remainingMask = RegInit(0.U(params.laneCount.W))
  private val assignedIndex = Reg(Vec(params.laneCount, UInt(params.widths.requestIndexBits.W)))
  private val resumeReadPrepared = RegInit(false.B)
  private val resumeReadIndex = RegInit(0.U(params.widths.requestIndexBits.W))
  private val residents = RegInit(VecInit(Seq.fill(params.warpCount)(
    0.U.asTypeOf(new RtResidentWarpRecord(params))
  )))

  private val writebackValid = RegInit(false.B)
  private val writebackBits = Reg(new RtTraverseWriteback(params))
  private val releaseValid = RegInit(false.B)
  private val releaseBits = Reg(new RtReleaseCompletion(params))
  private val faultValid = RegInit(false.B)
  private val faultBits = Reg(new RtProtocolFault(params.widths))

  io.resident := residents
  io.traverseWriteback.valid := writebackValid
  io.traverseWriteback.bits := writebackBits
  io.releaseCompletion.valid := releaseValid
  io.releaseCompletion.bits := releaseBits
  // Pulse on validate+unbind, independent of the notification queue/consumer.
  io.releaseCommit.valid := false.B
  io.releaseCommit.bits.hardwareWarpId := header.hardwareWarpId
  io.releaseCommit.bits.issuePc := header.issuePc
  io.protocolFault.valid := faultValid
  io.protocolFault.bits := faultBits
  io.resumeRequest.valid := false.B
  io.resumeRequest.bits := 0.U.asTypeOf(io.resumeRequest.bits)

  private def zeroResident: RtResidentWarpRecord =
    0.U.asTypeOf(new RtResidentWarpRecord(params))

  private def fault(cause: UInt, warp: UInt, pc: UInt, mask: UInt): Unit = {
    faultValid := true.B
    faultBits.hardwareWarpId := warp
    faultBits.issuePc := pc
    faultBits.affectedLaneMask := mask.pad(32)
    faultBits.cause := cause
  }

  when(io.protocolFault.fire) { faultValid := false.B }
  when(io.releaseCompletion.fire) {
    releaseValid := false.B
  }
  when(io.traverseWriteback.fire) {
    val warp = io.traverseWriteback.bits.hardwareWarpId
    writebackValid := false.B
    residents(warp).currentTraverseValid := false.B
    residents(warp).completedMask := 0.U
    when(residents(warp).liveRequestMask === 0.U) {
      residents(warp).state := RtResidentState.TerminalResident
    }
  }

  private val inputWarpInRange = io.issueHeader.bits.hardwareWarpId < params.warpCount.U
  private val inputWarp = Mux(inputWarpInRange,
    residents(io.issueHeader.bits.hardwareWarpId), zeroResident)
  private val inputFenceReady = Mux(inputWarpInRange,
    io.fenceReady(io.issueHeader.bits.hardwareWarpId), true.B)
  private val newTraverse = io.issueHeader.bits.operation === RtHardOp.Traverse &&
    inputWarp.state === RtResidentState.Unbound
  private val enoughFree = PopCount(io.freeMask) >= PopCount(io.issueHeader.bits.activeLaneMask)
  private val wholeWarpFits = PopCount(io.freeMask) >= params.laneCount.U

  // The shader pipeline must not reserve scoreboard/adapter state for a fresh
  // traversal that cannot be admitted.  In particular, a reduced-capacity
  // profile may have a paused resident warp whose resume is the only operation
  // capable of freeing request entries.  Keep fresh admission out of the
  // pipeline until a complete wavefront fits, while allowing that resident
  // resume (or a terminal release) to bypass it.
  io.traverseIssueEligible := VecInit((0 until params.warpCount).map { warp =>
    val record = residents(warp)
    val fresh = record.state === RtResidentState.Unbound &&
      io.placementValid(warp) && wholeWarpFits
    val resume = record.state === RtResidentState.Active &&
      !record.currentTraverseValid && record.liveRequestMask.orR
    state === idle && !faultValid && io.fenceReady(warp) && (fresh || resume)
  }).asUInt
  io.releaseIssueEligible := VecInit((0 until params.warpCount).map { warp =>
    val record = residents(warp)
    state === idle && !faultValid && !releaseValid &&
      record.state === RtResidentState.TerminalResident &&
      !record.currentTraverseValid
  }).asUInt

  io.issueHeader.ready := state === idle && !faultValid &&
    (io.issueHeader.bits.operation =/= RtHardOp.Release || !releaseValid) &&
    (io.issueHeader.bits.operation === RtHardOp.Release || inputFenceReady) &&
    (!newTraverse || enoughFree)
  io.issueLaneBeat.ready := state === collect && !faultValid

  private val expectedBeats = VecInit((0 until params.issueBeatCount).map { beat =>
    io.issueHeader.bits.activeLaneMask(
      (beat + 1) * params.issueLanesPerBeat - 1,
      beat * params.issueLanesPerBeat
    ).orR
  }).asUInt

  when(io.issueHeader.fire) {
    val placementOkay = Mux(inputWarpInRange,
      io.placementValid(io.issueHeader.bits.hardwareWarpId), false.B)
    val traverseLifecycleOkay = inputWarp.state === RtResidentState.Unbound ||
      (inputWarp.state === RtResidentState.Active && !inputWarp.currentTraverseValid &&
        (io.issueHeader.bits.activeLaneMask & ~inputWarp.originalBoundMask) === 0.U &&
        (io.issueHeader.bits.activeLaneMask & ~inputWarp.liveRequestMask) === 0.U)
    val releaseLifecycleOkay = inputWarp.state === RtResidentState.TerminalResident &&
      !inputWarp.currentTraverseValid &&
      io.issueHeader.bits.activeLaneMask === inputWarp.originalBoundMask
    val lifecycleOkay = Mux(
      io.issueHeader.bits.operation === RtHardOp.Traverse,
      traverseLifecycleOkay,
      releaseLifecycleOkay
    )

    when(!inputWarpInRange || !io.issueHeader.bits.activeLaneMask.orR ||
      (io.issueHeader.bits.operation === RtHardOp.Traverse && !placementOkay) ||
      !lifecycleOkay) {
      fault("h02".U, io.issueHeader.bits.hardwareWarpId,
        io.issueHeader.bits.issuePc, io.issueHeader.bits.activeLaneMask)
    }.otherwise {
      header := io.issueHeader.bits
      expectedPdsBeats := expectedBeats
      expectedPrivateBeats := Mux(
        io.issueHeader.bits.operation === RtHardOp.Traverse,
        expectedBeats,
        0.U
      )
      receivedPdsBeats := 0.U
      receivedPrivateBeats := 0.U
      state := collect
    }
  }

  private val beatIndexInRange = io.issueLaneBeat.bits.beatIndex < params.issueBeatCount.U
  private val safeBeatIndex = Mux(beatIndexInRange, io.issueLaneBeat.bits.beatIndex, 0.U)
  private val beatOneHot = UIntToOH(safeBeatIndex, params.issueBeatCount)
  private val isPdsBeat = io.issueLaneBeat.bits.addressKind === RtIssueAddressKind.Pds
  private val expectedForKind = Mux(isPdsBeat, expectedPdsBeats, expectedPrivateBeats)
  private val receivedForKind = Mux(isPdsBeat, receivedPdsBeats, receivedPrivateBeats)
  private val expectedLaneValid = Wire(UInt(params.issueLanesPerBeat.W))
  expectedLaneValid := 0.U
  for (beat <- 0 until params.issueBeatCount) {
    when(safeBeatIndex === beat.U) {
      expectedLaneValid := header.activeLaneMask(
        (beat + 1) * params.issueLanesPerBeat - 1,
        beat * params.issueLanesPerBeat
      )
    }
  }
  private val beatShapeLegal = beatIndexInRange &&
    (expectedForKind & beatOneHot).orR && !(receivedForKind & beatOneHot).orR &&
    io.issueLaneBeat.bits.laneValid === expectedLaneValid

  private val beatAddressLegal = VecInit((0 until params.issueLanesPerBeat).map { lane =>
    val address = io.issueLaneBeat.bits.address(lane)
    val laneUsed = io.issueLaneBeat.bits.laneValid(lane)
    val pdsAligned = address(1, 0) === 0.U
    val privateAligned = address(6, 0) === 0.U
    val regionBase = io.privateRegionBase(header.hardwareWarpId)
    val regionLimit = io.privateRegionLimit(header.hardwareWarpId)
    val extendedEnd = address +& 128.U
    val privateInRange = address >= regionBase && extendedEnd <= regionLimit
    !laneUsed || Mux(isPdsBeat, pdsAligned, privateAligned && privateInRange)
  }).asUInt.andR

  when(io.issueLaneBeat.fire) {
    when(!beatShapeLegal || !beatAddressLegal) {
      fault(Mux(beatShapeLegal, "h04".U, "h01".U),
        header.hardwareWarpId, header.issuePc, header.activeLaneMask)
      state := idle
    }.otherwise {
      for {
        beat <- 0 until params.issueBeatCount
        lane <- 0 until params.issueLanesPerBeat
      } {
        when(safeBeatIndex === beat.U && io.issueLaneBeat.bits.laneValid(lane)) {
          val absoluteLane = beat * params.issueLanesPerBeat + lane
          when(isPdsBeat) {
            pdsAddress(absoluteLane) := io.issueLaneBeat.bits.address(lane)
          }.otherwise {
            privateAddress(absoluteLane) := io.issueLaneBeat.bits.address(lane)
          }
        }
      }

      val nextPds = receivedPdsBeats | Mux(isPdsBeat, beatOneHot, 0.U)
      val nextPrivate = receivedPrivateBeats | Mux(isPdsBeat, 0.U, beatOneHot)
      receivedPdsBeats := nextPds
      receivedPrivateBeats := nextPrivate
      when(nextPds === expectedPdsBeats && nextPrivate === expectedPrivateBeats) {
        when(header.operation === RtHardOp.Release) {
          state := releaseValidate
        }.elsewhen(residents(header.hardwareWarpId).state === RtResidentState.Unbound) {
          remainingMask := header.activeLaneMask
          state := allocate
        }.otherwise {
          // Validate the entire previous live set before changing any owner.
          // Selected lanes must remain paused and matching; omitted lanes must
          // also be paused/quiescent before their Control rows can be freed.
          remainingMask := residents(header.hardwareWarpId).liveRequestMask
          state := resumeValidate
        }
      }
    }
  }

  private val activeLane = PriorityEncoder(remainingMask)
  private val freeIndex = PriorityEncoder(io.freeMask)
  private val safeHeaderWarp = Mux(header.hardwareWarpId < params.warpCount.U,
    header.hardwareWarpId, 0.U)
  // Resolve lane -> owner separately from the wide Control read/validation.
  // The bound lane mapping is immutable during this admission window. Keep
  // the same owner throughout a backpressured resume publication.
  io.controlReadIndex := resumeReadIndex
  when(state === resumeValidate || state === resumeShrink || state === resumePublish) {
    when(!resumeReadPrepared) {
      resumeReadIndex := residents(safeHeaderWarp).laneRequestIndex(activeLane)
      resumeReadPrepared := true.B
    }
  }.otherwise {
    resumeReadPrepared := false.B
  }
  io.controlWrite.valid := false.B
  io.controlWrite.bits := 0.U.asTypeOf(io.controlWrite.bits)

  private def driveControlWrite(lane: UInt, index: UInt, control: RtRequestControlEntry): Unit = {
    io.controlWrite.valid := true.B
    io.controlWrite.bits.requestControlIndex := index
    io.controlWrite.bits.control := control
    io.controlWrite.bits.commitStateWriteEnable := false.B
  }

  private val initialControl = Wire(new RtRequestControlEntry(params.widths))
  initialControl := 0.U.asTypeOf(initialControl)
  initialControl.hardwareWarpId := header.hardwareWarpId
  initialControl.laneId := activeLane
  initialControl.privateSlotAddress := privateAddress(activeLane)
  initialControl.phase := RtRequestPhase.Initializing
  // The frontend does not inspect private P0.  A first Frontier Control pass
  // derives the actual root target from its canonical VTAS reference, so legal
  // primitive and instance roots are not mislabeled as Node work.
  initialControl.target := RtTarget.FrontierControl
  initialControl.stackControl := 1.U
  initialControl.frontierSlotClass.foreach(_ := RtTarget.Node)

  when(state === allocate) {
    RtSemanticAuditScaffold.check(remainingMask.orR)
    RtSemanticAuditScaffold.check(io.freeMask.orR, "RT admission lost its whole-mask free-entry reservation")
    driveControlWrite(activeLane, freeIndex, initialControl)
    when(io.controlWrite.fire) {
      assignedIndex(activeLane) := freeIndex
      remainingMask := remainingMask.bitSet(activeLane, false.B)
      when(PopCount(remainingMask) === 1.U) {
        remainingMask := header.activeLaneMask
        val record = Wire(new RtResidentWarpRecord(params))
        record := zeroResident
        record.state := RtResidentState.Active
        record.originalBoundMask := header.activeLaneMask
        record.currentTraverseValid := true.B
        record.currentIssueMask := header.activeLaneMask
        record.liveRequestMask := header.activeLaneMask
        record.destinationVreg := header.destinationVreg
        record.issuePc := header.issuePc
        for (lane <- 0 until params.laneCount) {
          record.softwarePdsAddress(lane) := Mux(
            header.activeLaneMask(lane), pdsAddress(lane), 0.U)
          record.laneRequestIndex(lane) := Mux(
            header.activeLaneMask(lane), assignedIndex(lane), 0.U)
        }
        record.laneRequestIndex(activeLane) := freeIndex
        residents(header.hardwareWarpId) := record
        state := publish
      }
    }
  }

  private val publishControl = Wire(new RtRequestControlEntry(params.widths))
  publishControl := initialControl
  publishControl.privateSlotAddress := privateAddress(activeLane)
  publishControl.phase := RtRequestPhase.Ready

  when(state === publish) {
    RtSemanticAuditScaffold.check(remainingMask.orR)
    driveControlWrite(activeLane, assignedIndex(activeLane), publishControl)
    when(io.controlWrite.fire) {
      remainingMask := remainingMask.bitSet(activeLane, false.B)
      when(PopCount(remainingMask) === 1.U) {
        state := idle
      }
    }
  }

  private val resumeLaneSelected = header.activeLaneMask(activeLane)
  private val resumeControlOwnerMatches =
    io.controlRead.hardwareWarpId === header.hardwareWarpId &&
      io.controlRead.laneId === activeLane &&
      io.controlRead.phase === RtRequestPhase.PausedForSoftware
  private val resumeSelectedBindingMatches =
    io.controlRead.privateSlotAddress === privateAddress(activeLane) &&
      pdsAddress(activeLane) === residents(header.hardwareWarpId).softwarePdsAddress(activeLane)
  private val resumeControlMatches = resumeControlOwnerMatches &&
    (!resumeLaneSelected || resumeSelectedBindingMatches)
  private val resumeOmittedMask =
    residents(safeHeaderWarp).liveRequestMask & ~header.activeLaneMask

  when(state === resumeValidate && resumeReadPrepared) {
    RtSemanticAuditScaffold.check(remainingMask.orR)
    resumeReadPrepared := false.B
    when(!resumeControlMatches) {
      fault("h05".U, header.hardwareWarpId, header.issuePc, header.activeLaneMask)
      state := idle
    }.otherwise {
      remainingMask := remainingMask.bitSet(activeLane, false.B)
      when(PopCount(remainingMask) === 1.U) {
        when(resumeOmittedMask.orR) {
          remainingMask := resumeOmittedMask
          state := resumeShrink
        }.otherwise {
          remainingMask := header.activeLaneMask
          residents(header.hardwareWarpId).currentTraverseValid := true.B
          residents(header.hardwareWarpId).currentIssueMask := header.activeLaneMask
          residents(header.hardwareWarpId).completedMask := 0.U
          residents(header.hardwareWarpId).destinationVreg := header.destinationVreg
          residents(header.hardwareWarpId).issuePc := header.issuePc
          state := resumePublish
        }
      }
    }
  }

  private val shrinkFreeControl = Wire(new RtRequestControlEntry(params.widths))
  shrinkFreeControl := 0.U.asTypeOf(shrinkFreeControl)
  shrinkFreeControl.phase := RtRequestPhase.Free

  // No omitted row is freed until every lane in the previous live set has
  // passed validation. While these writes serialize through the banked store,
  // the frontend remains busy, so no allocator can observe a freed row before
  // the resident disposition commit below makes the shrink visible.
  when(state === resumeShrink && resumeReadPrepared) {
    RtSemanticAuditScaffold.check(remainingMask.orR)
    RtSemanticAuditScaffold.check(!resumeLaneSelected)
    RtSemanticAuditScaffold.check(resumeControlOwnerMatches,
      "RT mask-shrink may release only a matching paused request")
    driveControlWrite(activeLane, resumeReadIndex, shrinkFreeControl)
    io.controlWrite.bits.commitStateWriteEnable := true.B
    io.controlWrite.bits.commitState :=
      0.U.asTypeOf(new RtRequestCommitState(params.widths))
    when(io.controlWrite.fire) {
      resumeReadPrepared := false.B
      remainingMask := remainingMask.bitSet(activeLane, false.B)
      when(PopCount(remainingMask) === 1.U) {
        val warp = header.hardwareWarpId
        val closed = resumeOmittedMask
        remainingMask := header.activeLaneMask
        residents(warp).liveRequestMask := header.activeLaneMask
        residents(warp).shrinkClosedMask := residents(warp).shrinkClosedMask | closed
        residents(warp).currentTraverseValid := true.B
        residents(warp).currentIssueMask := header.activeLaneMask
        residents(warp).completedMask := 0.U
        residents(warp).destinationVreg := header.destinationVreg
        residents(warp).issuePc := header.issuePc
        state := resumePublish
      }
    }
  }

  when(state === resumePublish && resumeReadPrepared) {
    RtSemanticAuditScaffold.check(remainingMask.orR)
    io.resumeRequest.valid := true.B
    io.resumeRequest.bits.requestControlIndex :=
      resumeReadIndex
    io.resumeRequest.bits.pdsAddress := pdsAddress(activeLane)
    io.resumeRequest.bits.control := io.controlRead
    when(io.resumeRequest.fire) {
      resumeReadPrepared := false.B
      remainingMask := remainingMask.bitSet(activeLane, false.B)
      when(PopCount(remainingMask) === 1.U) {
        state := idle
      }
    }
  }

  private val releasePdsMatches = VecInit((0 until params.laneCount).map { lane =>
    !header.activeLaneMask(lane) ||
      pdsAddress(lane) === residents(header.hardwareWarpId).softwarePdsAddress(lane)
  }).asUInt.andR

  when(state === releaseValidate) {
    val record = residents(header.hardwareWarpId)
    when(releasePdsMatches && record.state === RtResidentState.TerminalResident &&
      !record.currentTraverseValid && header.activeLaneMask === record.originalBoundMask) {
      residents(header.hardwareWarpId) := zeroResident
      io.releaseCommit.valid := true.B
      releaseValid := true.B
      releaseBits.hardwareWarpId := header.hardwareWarpId
      releaseBits.issuePc := header.issuePc
    }.otherwise {
      fault("h06".U, header.hardwareWarpId, header.issuePc, header.activeLaneMask)
    }
    state := idle
  }

  private val completionWarpInRange = io.completion.bits.hardwareWarpId < params.warpCount.U
  private val completionLaneInRange = io.completion.bits.laneId < params.laneCount.U
  private val safeCompletionWarp = Mux(completionWarpInRange,
    io.completion.bits.hardwareWarpId, 0.U)
  private val safeCompletionLane = Mux(completionLaneInRange,
    io.completion.bits.laneId, 0.U)
  private val completionRecord = residents(safeCompletionWarp)
  private val completionMatches = completionWarpInRange && completionLaneInRange &&
    completionRecord.state === RtResidentState.Active && completionRecord.currentTraverseValid &&
    completionRecord.laneRequestIndex(safeCompletionLane) === io.completion.bits.requestControlIndex &&
    completionRecord.currentIssueMask(safeCompletionLane) &&
    !completionRecord.completedMask(safeCompletionLane)

  io.completion.ready := !writebackValid && !faultValid
  when(io.completion.fire) {
    when(!completionMatches) {
      val badLaneMask = (1.U(params.laneCount.W) << safeCompletionLane)(params.laneCount - 1, 0)
      fault("h07".U, safeCompletionWarp, completionRecord.issuePc, badLaneMask)
    }.otherwise {
      val laneBit = (1.U(params.laneCount.W) << safeCompletionLane)(params.laneCount - 1, 0)
      val nextCompleted = completionRecord.completedMask | laneBit
      val nextTerminal = completionRecord.terminalMask |
        Mux(io.completion.bits.terminal, laneBit, 0.U)

      residents(safeCompletionWarp).laneResult(safeCompletionLane) :=
        io.completion.bits.compactResult
      residents(safeCompletionWarp).completedMask := nextCompleted
      when(io.completion.bits.terminal) {
        residents(safeCompletionWarp).terminalMask := nextTerminal
        residents(safeCompletionWarp).liveRequestMask :=
          completionRecord.liveRequestMask & ~laneBit
      }

      when(nextCompleted === completionRecord.currentIssueMask) {
        writebackValid := true.B
        writebackBits.hardwareWarpId := safeCompletionWarp
        writebackBits.destinationVreg := completionRecord.destinationVreg
        writebackBits.writeMask := completionRecord.currentIssueMask
        writebackBits.result := completionRecord.laneResult
        writebackBits.result(safeCompletionLane) := io.completion.bits.compactResult
        writebackBits.issuePc := completionRecord.issuePc
      }
    }
  }

  for (warp <- 0 until params.warpCount) {
    val record = residents(warp)
    when(record.state =/= RtResidentState.Unbound) {
      RtSemanticAuditScaffold.check((record.currentIssueMask & ~record.originalBoundMask) === 0.U)
      RtSemanticAuditScaffold.check((record.liveRequestMask & ~record.originalBoundMask) === 0.U)
      RtSemanticAuditScaffold.check((record.terminalMask & ~record.originalBoundMask) === 0.U)
      RtSemanticAuditScaffold.check((record.shrinkClosedMask & ~record.originalBoundMask) === 0.U)
      RtSemanticAuditScaffold.check((record.completedMask & ~record.currentIssueMask) === 0.U)
      RtSemanticAuditScaffold.check((record.liveRequestMask & record.terminalMask) === 0.U)
      RtSemanticAuditScaffold.check((record.liveRequestMask & record.shrinkClosedMask) === 0.U)
      RtSemanticAuditScaffold.check((record.terminalMask & record.shrinkClosedMask) === 0.U)
      RtSemanticAuditScaffold.check((record.liveRequestMask | record.terminalMask | record.shrinkClosedMask) ===
        record.originalBoundMask)
    }
    when(record.state === RtResidentState.TerminalResident) {
      RtSemanticAuditScaffold.check((record.terminalMask | record.shrinkClosedMask) === record.originalBoundMask)
      RtSemanticAuditScaffold.check(record.liveRequestMask === 0.U)
      RtSemanticAuditScaffold.check(!record.currentTraverseValid)
    }
  }
}
