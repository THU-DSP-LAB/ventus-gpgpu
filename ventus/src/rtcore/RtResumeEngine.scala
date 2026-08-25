/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, Enum}

/** Acquires the software callback return before a paused request can become
  * schedulable again.
  *
  * S3 supplies the normalized callback effect, S6 remains the formal
  * committed-hit authority, and private P1 supplies the hot control word that
  * must be preserved by the masked tmax/committed update.  The resulting
  * transition enters the same Result Commit path as compute-unit results; the
  * engine never writes RequestControlStore directly.
  */
class RtResumeEngine(params: RtCoreParams, destinationIndexBits: Int = 5)
  extends Module {
  require(destinationIndexBits > 0)

  val io = IO(new Bundle {
    val request = Flipped(Decoupled(new RtResumeRequest(params)))
    val privateRequest = Decoupled(new RtMemReq128(params, destinationIndexBits))
    val privateResponse = Flipped(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
    val globalRequest = Decoupled(new RtMemReq128(params, destinationIndexBits))
    val globalResponse = Flipped(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
    val offer = Decoupled(new RtTransitionOffer(params))
    val protocolFault = Decoupled(new RtProtocolFault(params.widths))
  })

  private val Seq(idle, issuePrivate, waitPrivate, issueS3, waitS3,
    issueS6, waitS6, output) = Enum(8)
  private val state = RegInit(idle)
  private val held = Reg(new RtResumeRequest(params))
  private val privateLine = Reg(UInt(1024.W))
  private val s3Line = Reg(UInt(1024.W))
  private val s6Line = Reg(UInt(1024.W))
  private val accessFault = RegInit(false.B)
  private val offendingAddress = Reg(UInt(32.W))

  private val faultValid = RegInit(false.B)
  private val fault = Reg(new RtProtocolFault(params.widths))
  io.protocolFault.valid := faultValid
  io.protocolFault.bits := fault
  when(io.protocolFault.fire) { faultValid := false.B }

  private def recordProtocolFault(): Unit = {
    when(!faultValid) {
      fault := 0.U.asTypeOf(fault)
      fault.hardwareWarpId := held.control.hardwareWarpId
      fault.affectedLaneMask := (1.U(32.W) << held.control.laneId)(31, 0)
      fault.cause := "h08".U
      faultValid := true.B
    }
  }

  io.request.ready := state === idle && !faultValid
  when(io.request.fire) {
    held := io.request.bits
    privateLine := 0.U
    s3Line := 0.U
    s6Line := 0.U
    accessFault := false.B
    offendingAddress := 0.U
    state := issuePrivate
  }

  private val s3Address = held.pdsAddress + "h60".U
  private val s6Address = held.pdsAddress + "hc0".U
  private val s3Fragment = s3Address(6, 5)
  private val s6Fragment = s6Address(6, 5)

  io.privateRequest.valid := state === issuePrivate && !faultValid
  io.privateRequest.bits := 0.U.asTypeOf(io.privateRequest.bits)
  io.privateRequest.bits.blockAddress := held.control.privateSlotAddress
  io.privateRequest.bits.fragmentValid := "b0010".U
  io.privateRequest.bits.destinationKind := RtMemDestinationKind.Resume
  io.privateRequest.bits.ownerRequestIndex := held.requestControlIndex
  io.privateRequest.bits.destinationIndex := 0.U
  when(io.privateRequest.fire) { state := waitPrivate }

  io.globalRequest.valid := (state === issueS3 || state === issueS6) && !faultValid
  io.globalRequest.bits := 0.U.asTypeOf(io.globalRequest.bits)
  io.globalRequest.bits.blockAddress := Mux(state === issueS3,
    s3Address & "hffffff80".U, s6Address & "hffffff80".U)
  io.globalRequest.bits.fragmentValid := Mux(state === issueS3,
    (1.U(4.W) << s3Fragment)(3, 0),
    (1.U(4.W) << s6Fragment)(3, 0))
  io.globalRequest.bits.destinationKind := RtMemDestinationKind.Resume
  io.globalRequest.bits.ownerRequestIndex := held.requestControlIndex
  io.globalRequest.bits.destinationIndex := Mux(state === issueS3, 0.U, 1.U)
  when(io.globalRequest.fire) {
    state := Mux(state === issueS3, waitS3, waitS6)
  }

  private val privateResponseMatches =
    io.privateResponse.bits.destinationKind === RtMemDestinationKind.Resume &&
      io.privateResponse.bits.ownerRequestIndex === held.requestControlIndex &&
      io.privateResponse.bits.destinationIndex === 0.U &&
      io.privateResponse.bits.fragmentValid === "b0010".U &&
      !io.privateResponse.bits.isWriteAck
  io.privateResponse.ready := state === waitPrivate && !faultValid
  when(io.privateResponse.fire) {
    when(!privateResponseMatches) {
      recordProtocolFault()
      state := idle
    }.otherwise {
      privateLine := io.privateResponse.bits.data
      when(io.privateResponse.bits.accessFault) {
        accessFault := true.B
        offendingAddress := held.control.privateSlotAddress
      }
      state := issueS3
    }
  }

  private val waitingS3 = state === waitS3
  private val expectedGlobalFragment = Mux(waitingS3,
    (1.U(4.W) << s3Fragment)(3, 0),
    (1.U(4.W) << s6Fragment)(3, 0))
  private val expectedGlobalIndex = Mux(waitingS3, 0.U, 1.U)
  private val globalResponseMatches =
    io.globalResponse.bits.destinationKind === RtMemDestinationKind.Resume &&
      io.globalResponse.bits.ownerRequestIndex === held.requestControlIndex &&
      io.globalResponse.bits.destinationIndex === expectedGlobalIndex &&
      io.globalResponse.bits.fragmentValid === expectedGlobalFragment &&
      !io.globalResponse.bits.isWriteAck
  io.globalResponse.ready := (state === waitS3 || state === waitS6) && !faultValid
  when(io.globalResponse.fire) {
    when(!globalResponseMatches) {
      recordProtocolFault()
      state := idle
    }.elsewhen(waitingS3) {
      s3Line := io.globalResponse.bits.data
      when(io.globalResponse.bits.accessFault) {
        accessFault := true.B
        offendingAddress := s3Address
      }
      state := issueS6
    }.otherwise {
      s6Line := io.globalResponse.bits.data
      when(io.globalResponse.bits.accessFault) {
        accessFault := true.B
        offendingAddress := s6Address
      }
      state := output
    }
  }

  private val s3Shift = (s3Address(6, 0) << 3)
  private val s6Shift = (s6Address(6, 0) << 3)
  private val s3View = (s3Line >> s3Shift)(255, 0)
  private val s6View = (s6Line >> s6Shift)(255, 0)
  private val returnEffect = s3View(31, 0)
  private val returnedT = s3View(63, 32)
  private val s3ReservedZero = s3View(255, 64) === 0.U
  private val committedT = s6View(31, 0)
  private val committedMetadata = s6View(223, 192)
  private val formalCommitted = committedMetadata(25)
  private val privateHot = RtPrivateLayout.word(privateLine, 0x3c)
  private val commits = returnEffect(0)
  private val terminates = returnEffect(1)
  private val effectLegal = returnEffect(31, 2) === 0.U &&
    !(terminates && !commits)
  private val returnedTFinite = returnedT(30, 23) =/= "hff".U
  private val committedMatches = !commits ||
    (formalCommitted && committedT === returnedT && returnedTFinite)

  private val oldStack = RtStackControl.unpack(held.control.stackControl)
  private val nextStack = Wire(new RtStackControlFields)
  nextStack := oldStack
  nextStack.currentEntryValid := false.B
  when(terminates) { nextStack := 0.U.asTypeOf(nextStack) }
  private val hasWork = nextStack.stackCount =/= 0.U
  private val needsRecovery = nextStack.crossAs || nextStack.tlasLost || nextStack.blasLost
  private val committedAfter = Mux(commits, true.B, privateHot(8))
  private val terminal = terminates || (!hasWork && !needsRecovery)
  private val malformed = !oldStack.currentEntryValid || !effectLegal ||
    !s3ReservedZero || !committedMatches

  private val offer = Wire(new RtTransitionOffer(params))
  offer := 0.U.asTypeOf(offer)
  offer.header.requestControlIndex := held.requestControlIndex
  offer.header.producerKind := RtProducerKind.Stack
  offer.header.resultKind := RtStackResultKind.FrontierNextValue.U
  offer.header.transitionKind := Mux(terminal,
    RtTransitionKind.Terminal, RtTransitionKind.NextTarget)
  offer.header.stackControlNext := RtStackControl.pack(nextStack)
  offer.header.readyTargetNext := Mux(hasWork,
    held.control.frontierSlotClass(nextStack.stackTopPtr), RtTarget.FrontierControl)
  offer.compactResult := Mux(committedAfter,
    RtCompactResult(RtCompactResult.ClosestHitReadyReason),
    RtCompactResult(RtCompactResult.MissReason))
  when(terminal) {
    offer.header.resultKind := Mux(committedAfter,
      RtStackResultKind.TerminalHitValue.U,
      RtStackResultKind.TerminalMissValue.U)
  }
  when(commits) {
    offer.header.privateUpdateKind := RtPrivateUpdateKind.PrimitiveCommitState
    offer.privateDelta.fragmentValid := "b0010".U
    offer.privateDelta.byteMask := (("hf".U(128.W) << 0x34) |
      ("hf".U(128.W) << 0x3c))(127, 0)
    offer.privateDelta.data :=
      (returnedT.pad(1024) << (0x34 * 8)) |
      ((privateHot | (1.U << 8)).pad(1024) << (0x3c * 8))
  }
  when(accessFault || malformed) {
    offer.header.resultKind := RtResultKind.FaultValue.U
    offer.header.transitionKind := RtTransitionKind.Fault
    offer.header.privateUpdateKind := RtPrivateUpdateKind.None
    offer.privateDelta := 0.U.asTypeOf(offer.privateDelta)
    offer.header.boundaryFactsValid := true.B
    offer.boundaryProjection.kind := RtBoundaryProjectionKind.Fault
    offer.boundaryProjection.pdsBaseAddress := held.pdsAddress
    offer.boundaryProjection.faultProducerKind := RtProducerKind.Stack
    offer.boundaryProjection.faultResultKind := RtResultKind.FaultValue.U
    offer.boundaryProjection.faultClass := Mux(accessFault, 4.U, 7.U)
    offer.boundaryProjection.faultOffendingReference := Mux(accessFault,
      offendingAddress, held.pdsAddress).pad(64)
    offer.boundaryProjection.faultDetail := returnEffect
    offer.compactResult := RtCompactResult(RtCompactResult.FaultReason)
    offer.faultClass := Mux(accessFault, 4.U, 7.U)
  }

  io.offer.valid := state === output && !faultValid
  io.offer.bits := offer
  when(io.offer.fire) {
    accessFault := false.B
    state := idle
  }
}
