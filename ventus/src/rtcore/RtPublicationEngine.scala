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
    val privateRequest = Decoupled(new RtMemReq128(params, destinationIndexBits))
    val privateResponse = Flipped(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
    val globalRequest = Decoupled(new RtMemReq128(params, destinationIndexBits))
    val globalResponse = Flipped(Decoupled(new RtMemRsp128(params, destinationIndexBits)))
    val privateAck = Decoupled(new RtPrivatePublicationAck(params))
    val boundaryAck = Decoupled(new RtBoundaryPublicationAck(params))
    val protocolFault = Decoupled(new RtProtocolFault(params.widths))
  })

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

  io.privateRequest.valid := privateState === privateIssue && !faultValid
  io.privateRequest.bits := 0.U.asTypeOf(io.privateRequest.bits)
  io.privateRequest.bits.blockAddress := privateHeld.privateSlotAddress
  io.privateRequest.bits.isWrite := true.B
  io.privateRequest.bits.data := privateHeld.privateDelta.data
  io.privateRequest.bits.byteMask := privateHeld.privateDelta.byteMask
  io.privateRequest.bits.fragmentValid := privateHeld.privateDelta.fragmentValid
  io.privateRequest.bits.destinationKind := RtMemDestinationKind.PrivateCommit
  io.privateRequest.bits.ownerRequestIndex := privateHeld.ownerRequestIndex
  when(io.privateRequest.fire) { privateState := privateWait }

  io.privateResponse.ready := privateState === privateWait &&
    privateAckQueue.io.enq.ready && !faultValid
  when(io.privateResponse.fire) {
    val responseOkay = io.privateResponse.bits.isWriteAck &&
      io.privateResponse.bits.destinationKind === RtMemDestinationKind.PrivateCommit &&
      io.privateResponse.bits.ownerRequestIndex === privateHeld.ownerRequestIndex &&
      io.privateResponse.bits.fragmentValid === privateHeld.privateDelta.fragmentValid &&
      !io.privateResponse.bits.accessFault
    when(responseOkay) {
      privateAckQueue.io.enq.valid := true.B
      privateAckQueue.io.enq.bits.ownerRequestIndex := privateHeld.ownerRequestIndex
      privateAckQueue.io.enq.bits.fragmentMask := privateHeld.privateDelta.fragmentValid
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
  io.globalRequest.valid := boundaryState === boundaryIssue &&
    remainingBoundary.orR && !faultValid
  io.globalRequest.bits := 0.U.asTypeOf(io.globalRequest.bits)
  io.globalRequest.bits.blockAddress := boundaryByteAddress & "hffffff80".U
  io.globalRequest.bits.isWrite := true.B
  io.globalRequest.bits.data := (boundaryData(255, 0).pad(1024) <<
    (boundaryFragment << 8))(1023, 0)
  io.globalRequest.bits.byteMask := (boundaryMask(31, 0).pad(128) <<
    (boundaryFragment << 5))(127, 0)
  io.globalRequest.bits.fragmentValid := (1.U(4.W) << boundaryFragment)(3, 0)
  io.globalRequest.bits.destinationKind := RtMemDestinationKind.Boundary
  io.globalRequest.bits.ownerRequestIndex := boundaryHeld.ownerRequestIndex
  io.globalRequest.bits.destinationIndex := nextBoundarySector
  when(io.globalRequest.fire) {
    activeBoundarySector := nextBoundarySector
    boundaryState := boundaryWait
  }

  io.globalResponse.ready := boundaryState === boundaryWait &&
    boundaryAckQueue.io.enq.ready && !faultValid
  when(io.globalResponse.fire) {
    val expectedFragment = ((boundaryHeld.boundaryFacts.pdsAddress +
      (activeBoundarySector << 5)) >> 5)(1, 0)
    val responseOkay = io.globalResponse.bits.isWriteAck &&
      io.globalResponse.bits.destinationKind === RtMemDestinationKind.Boundary &&
      io.globalResponse.bits.ownerRequestIndex === boundaryHeld.ownerRequestIndex &&
      io.globalResponse.bits.destinationIndex === activeBoundarySector &&
      io.globalResponse.bits.fragmentValid === (1.U(4.W) << expectedFragment)(3, 0) &&
      !io.globalResponse.bits.accessFault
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
