/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, Enum, PriorityEncoder, Queue}

/** Memory-queue boundary for private commit data and Software-PDS boundary
  * data.  The two inputs are independent so a CommitDataEntry can be released
  * as soon as its packet transfers even when boundary publication is blocked.
  * ACK events retain only owner identity and the acknowledged mask. */
class RtPublicationEngine(params: RtCoreParams, destinationIndexBits: Int = 5)
  extends Module {
  val io = IO(new Bundle {
    val privatePublication = Flipped(Decoupled(new RtCommitDataEntry(params)))
    val boundaryPublication = Flipped(Decoupled(new RtBoundaryDataEntry(params)))
    val memoryRequest = Decoupled(new RtMemReq128(params, destinationIndexBits))
    val memoryResponse = Flipped(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
    val privateAck = Decoupled(new RtPrivatePublicationAck(params))
    val boundaryAck = Decoupled(new RtBoundaryPublicationAck(params))
    val protocolFault = Decoupled(new RtProtocolFault(params.widths))
  })

  private val privateRequest = Wire(Decoupled(new RtMemReq128(params, destinationIndexBits)))
  private val boundaryRequest = Wire(Decoupled(new RtMemReq128(params, destinationIndexBits)))
  private val requests = Module(new RtResettableRRArbiter(
    new RtMemReq128(params, destinationIndexBits), 2))
  requests.io.in(0) <> privateRequest
  requests.io.in(1) <> boundaryRequest
  io.memoryRequest <> requests.io.out
  private val privateResponse = Wire(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
  private val boundaryResponse = Wire(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
  privateResponse.valid := io.memoryResponse.valid &&
    io.memoryResponse.bits.destinationKind === RtMemDestinationKind.PrivateCommit
  boundaryResponse.valid := io.memoryResponse.valid &&
    io.memoryResponse.bits.destinationKind === RtMemDestinationKind.Boundary
  privateResponse.bits := io.memoryResponse.bits
  boundaryResponse.bits := io.memoryResponse.bits
  io.memoryResponse.ready := Mux(
    io.memoryResponse.bits.destinationKind === RtMemDestinationKind.PrivateCommit,
    privateResponse.ready, boundaryResponse.ready)

  // These queues are the memory queues named by the ADR.  Result Commit wide
  // entries may be released on the corresponding enqueue handshake.
  private val privateQueue = Module(new Queue(
    new RtCommitDataEntry(params), params.publicationQueueDepth))
  private val boundaryQueue = Module(new Queue(
    new RtBoundaryDataEntry(params), params.publicationQueueDepth))
  privateQueue.io.enq <> io.privatePublication
  boundaryQueue.io.enq <> io.boundaryPublication

  private val privateAckQueue = Module(new Queue(
    new RtPrivatePublicationAck(params), 2))
  private val boundaryAckQueue = Module(new Queue(
    new RtBoundaryPublicationAck(params), 2))
  io.privateAck <> privateAckQueue.io.deq
  io.boundaryAck <> boundaryAckQueue.io.deq
  privateAckQueue.io.enq.valid := false.B
  privateAckQueue.io.enq.bits := 0.U.asTypeOf(privateAckQueue.io.enq.bits)
  boundaryAckQueue.io.enq.valid := false.B
  boundaryAckQueue.io.enq.bits := 0.U.asTypeOf(boundaryAckQueue.io.enq.bits)

  private val faultValid = RegInit(false.B)
  private val fault = Reg(new RtProtocolFault(params.widths))
  io.protocolFault.valid := faultValid
  io.protocolFault.bits := fault
  when(io.protocolFault.fire) { faultValid := false.B }

  private def recordFault(): Unit = {
    when(!faultValid) {
      fault := 0.U.asTypeOf(fault)
      fault.cause := "h08".U
      faultValid := true.B
    }
  }

  private val Seq(privateIdle, privateIssue, privateWait) = Enum(3)
  private val privateState = RegInit(privateIdle)
  private val privateHeld = Reg(new RtCommitDataEntry(params))
  privateQueue.io.deq.ready := privateState === privateIdle
  when(privateQueue.io.deq.fire) {
    privateHeld := privateQueue.io.deq.bits
    privateState := privateIssue
  }

  privateRequest.valid := privateState === privateIssue && !faultValid
  privateRequest.bits := 0.U.asTypeOf(privateRequest.bits)
  privateRequest.bits.blockAddress := privateHeld.privateSlotAddress
  privateRequest.bits.accessKind := RtMemAccessKind.Shared
  privateRequest.bits.isWrite := true.B
  privateRequest.bits.data := privateHeld.privateDelta.data
  privateRequest.bits.byteMask := privateHeld.privateDelta.byteMask
  privateRequest.bits.fragmentValid := privateHeld.privateDelta.fragmentValid
  privateRequest.bits.destinationKind := RtMemDestinationKind.PrivateCommit
  privateRequest.bits.ownerRequestIndex := privateHeld.ownerRequestIndex
  private val privateOwner = Reg(UInt(params.widths.requestIndexBits.W))
  private val privateFragments = Reg(UInt(4.W))
  when(privateRequest.fire) {
    privateOwner := privateHeld.ownerRequestIndex
    privateFragments := privateHeld.privateDelta.fragmentValid
    privateHeld := 0.U.asTypeOf(privateHeld)
    privateState := privateWait
  }

  privateResponse.ready := privateState === privateWait &&
    privateAckQueue.io.enq.ready && !faultValid
  when(privateResponse.fire) {
    val responseOkay = privateResponse.bits.isWriteAck &&
      privateResponse.bits.destinationKind === RtMemDestinationKind.PrivateCommit &&
      privateResponse.bits.ownerRequestIndex === privateOwner &&
      privateResponse.bits.fragmentValid === privateFragments &&
      !privateResponse.bits.accessFault
    RtSemanticAuditScaffold.check(responseOkay,
      "RT audit observed a private write ACK with mismatched identity or fragments")
    when(responseOkay) {
      privateAckQueue.io.enq.valid := true.B
      privateAckQueue.io.enq.bits.ownerRequestIndex := privateOwner
      privateAckQueue.io.enq.bits.fragmentMask := privateFragments
      privateState := privateIdle
    }.otherwise {
      recordFault()
      privateState := privateIdle
    }
  }

  private val Seq(boundaryIdle, boundaryIssue, boundaryWait) = Enum(3)
  private val boundaryState = RegInit(boundaryIdle)
  private val boundaryHeld = Reg(new RtBoundaryDataEntry(params))
  private val remainingBoundary = RegInit(0.U(6.W))
  private val activeBoundarySector = Reg(UInt(3.W))
  boundaryQueue.io.deq.ready := boundaryState === boundaryIdle
  when(boundaryQueue.io.deq.fire) {
    boundaryHeld := boundaryQueue.io.deq.bits
    remainingBoundary := boundaryQueue.io.deq.bits.boundaryFacts.pdsSectorValid
    boundaryState := boundaryIssue
  }

  private val nextBoundarySector = PriorityEncoder(remainingBoundary)
  private val boundaryByteAddress = boundaryHeld.boundaryFacts.pdsAddress +
    (nextBoundarySector << 5)
  private val boundaryFragment = boundaryByteAddress(6, 5)
  private val boundaryData = boundaryHeld.boundaryFacts.data >> (nextBoundarySector << 8)
  private val boundaryMask = boundaryHeld.boundaryFacts.byteMask >> (nextBoundarySector << 5)
  boundaryRequest.valid := boundaryState === boundaryIssue &&
    remainingBoundary.orR && !faultValid
  boundaryRequest.bits := 0.U.asTypeOf(boundaryRequest.bits)
  boundaryRequest.bits.blockAddress := boundaryByteAddress & "hffffff80".U
  boundaryRequest.bits.accessKind := RtMemAccessKind.Global
  boundaryRequest.bits.isWrite := true.B
  boundaryRequest.bits.data := (boundaryData(255, 0).pad(1024) <<
    (boundaryFragment << 8))(1023, 0)
  boundaryRequest.bits.byteMask := (boundaryMask(31, 0).pad(128) <<
    (boundaryFragment << 5))(127, 0)
  boundaryRequest.bits.fragmentValid := (1.U(4.W) << boundaryFragment)(3, 0)
  boundaryRequest.bits.destinationKind := RtMemDestinationKind.Boundary
  boundaryRequest.bits.ownerRequestIndex := boundaryHeld.ownerRequestIndex
  boundaryRequest.bits.destinationIndex := nextBoundarySector
  when(boundaryRequest.fire) {
    activeBoundarySector := nextBoundarySector
    boundaryState := boundaryWait
  }

  boundaryResponse.ready := boundaryState === boundaryWait &&
    boundaryAckQueue.io.enq.ready && !faultValid
  when(boundaryResponse.fire) {
    val expectedFragment = ((boundaryHeld.boundaryFacts.pdsAddress +
      (activeBoundarySector << 5)) >> 5)(1, 0)
    val responseOkay = boundaryResponse.bits.isWriteAck &&
      boundaryResponse.bits.destinationKind === RtMemDestinationKind.Boundary &&
      boundaryResponse.bits.ownerRequestIndex === boundaryHeld.ownerRequestIndex &&
      boundaryResponse.bits.destinationIndex === activeBoundarySector &&
      boundaryResponse.bits.fragmentValid === (1.U(4.W) << expectedFragment)(3, 0) &&
      !boundaryResponse.bits.accessFault
    RtSemanticAuditScaffold.check(responseOkay,
      "RT audit observed a boundary write ACK with mismatched owner, sector or fragment")
    when(responseOkay) {
      val sectorMask = (1.U(6.W) << activeBoundarySector)(5, 0)
      boundaryAckQueue.io.enq.valid := true.B
      boundaryAckQueue.io.enq.bits.ownerRequestIndex := boundaryHeld.ownerRequestIndex
      boundaryAckQueue.io.enq.bits.sectorMask := sectorMask
      val nextRemaining = remainingBoundary & ~sectorMask
      remainingBoundary := nextRemaining
      boundaryState := Mux(nextRemaining.orR, boundaryIssue, boundaryIdle)
    }.otherwise {
      recordFault()
      boundaryState := boundaryIdle
    }
  }

  when(boundaryState === boundaryIssue && !remainingBoundary.orR) {
    boundaryState := boundaryIdle
  }
}
