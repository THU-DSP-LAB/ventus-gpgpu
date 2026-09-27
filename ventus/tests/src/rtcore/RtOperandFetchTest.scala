/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtOperandFetchTest extends AnyFreeSpec with ChiselScalatestTester {
  private val core = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)
  private val scheduler = RtTargetSchedulerSetParams(core, 1, 1, 1, 1)

  private def clearStatus(status: RtOperationSlotCommon): Unit = {
    status.state.poke(RtOperationSlotState.Free)
    status.ownerRequestIndex.poke(0.U)
    status.privateRequiredMask.poke(0.U)
    status.privateIssuedMask.poke(0.U)
    status.privateReceivedMask.poke(0.U)
    status.globalRequiredMask.poke(0.U)
    status.globalIssuedMask.poke(0.U)
    status.globalReceivedMask.poke(0.U)
    status.accessFault.poke(false.B)
    status.faultClass.poke(0.U)
  }

  private def initialize(dut: RtOperandFetch): Unit = {
    Seq(dut.io.nodeReservation, dut.io.primitiveReservation,
      dut.io.instanceReservation, dut.io.frontierReservation).foreach(_.valid.poke(false.B))
    Seq(dut.io.nodeStatus, dut.io.primitiveStatus,
      dut.io.instanceStatus, dut.io.frontierStatus).foreach(_.foreach(clearStatus))
    Seq(dut.io.nodeProgress, dut.io.primitiveProgress,
      dut.io.instanceProgress, dut.io.frontierProgress).foreach(_.ready.poke(true.B))
    Seq(dut.io.nodeUnitIssue, dut.io.primitiveUnitIssue,
      dut.io.instanceUnitIssue, dut.io.frontierUnitIssue).foreach(_.valid.poke(false.B))
    dut.io.operand.foreach(_.ready.poke(false.B))
    dut.io.initialPrivateRead.foreach(_.valid.poke(false.B))
    dut.io.initialPrivateRead(0).bits.blockAddress.poke(0.U)
    dut.io.initialPrivateRead(0).bits.ownerRequestIndex.poke(0.U)
    dut.io.initialPrivateRead(0).bits.destinationIndex.poke(0.U)
    dut.io.initialPrivateRead(0).bits.fragmentValid.poke(0.U)
    dut.io.memoryRequest.ready.poke(false.B)
    dut.io.memoryResponse.valid.poke(false.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  private def acceptResponse(dut: RtOperandFetch): Unit = {
    // Route preparation cannot consume a response; commit is one cycle later.
    dut.io.memoryResponse.ready.expect(false.B)
    dut.clock.step()
    dut.io.memoryResponse.ready.expect(true.B)
    dut.clock.step()
  }

  private def setNodeCollecting(
    dut: RtOperandFetch,
    privateIssued: Int,
    privateReceived: Int,
    globalIssued: Int,
    globalReceived: Int
  ): Unit = {
    val status = dut.io.nodeStatus(0)
    status.state.poke(RtOperationSlotState.ReservedCollecting)
    status.ownerRequestIndex.poke(3.U)
    status.privateRequiredMask.poke("h7".U)
    status.privateIssuedMask.poke(privateIssued.U)
    status.privateReceivedMask.poke(privateReceived.U)
    status.globalRequiredMask.poke("hf".U)
    status.globalIssuedMask.poke(globalIssued.U)
    status.globalReceivedMask.poke(globalReceived.U)
    status.accessFault.poke(false.B)
    status.faultClass.poke(0.U)
  }

  "atomic initial read holds its owner under backpressure then fetches VTAS data" in {
    test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      dut.clock.step()

      dut.io.nodeReservation.bits.slotIndex.poke(0.U)
      dut.io.nodeReservation.bits.ownerRequestIndex.poke(3.U)
      dut.io.nodeReservation.bits.context.stackControl.poke((BigInt(1) << 9).U)
      for (slot <- 0 until 6) {
        dut.io.nodeReservation.bits.context.frontierSlotClass(slot).poke(RtTarget.Node)
      }
      dut.io.nodeReservation.valid.poke(true.B)
      dut.io.initialPrivateRead(0).bits.blockAddress.poke("h1000".U)
      dut.io.initialPrivateRead(0).bits.ownerRequestIndex.poke(3.U)
      dut.io.initialPrivateRead(0).bits.destinationIndex.poke(0.U)
      dut.io.initialPrivateRead(0).bits.fragmentValid.poke(7.U)
      dut.io.initialPrivateRead(0).valid.poke(true.B)
      dut.io.initialPrivateRead(0).ready.expect(true.B)
      assert(!dut.io.memoryRequest.valid.peek().litToBoolean || dut.io.memoryRequest.bits.accessKind.peek().litValue != 0) // no flow before owner installation
      setNodeCollecting(dut, 7, 0, 0, 0)
      dut.clock.step()
      dut.io.nodeReservation.valid.poke(false.B)
      // A different next candidate cannot overwrite the full holding entry.
      dut.io.initialPrivateRead(0).bits.blockAddress.poke("h2000".U)
      dut.io.initialPrivateRead(0).bits.ownerRequestIndex.poke(4.U)
      for (_ <- 0 until 5) {
        dut.io.initialPrivateRead(0).ready.expect(false.B)
        dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(0.U)
        dut.io.memoryRequest.bits.blockAddress.expect("h1000".U)
        dut.io.memoryRequest.bits.ownerRequestIndex.expect(3.U)
        dut.io.nodeProgress.valid.expect(false.B)
        dut.clock.step()
      }
      dut.io.initialPrivateRead(0).valid.poke(false.B)

      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(0.U)
      dut.io.memoryRequest.bits.blockAddress.expect("h1000".U)
      dut.io.memoryRequest.bits.fragmentValid.expect("h7".U)
      dut.io.memoryRequest.bits.ownerRequestIndex.expect(3.U)
      dut.io.memoryRequest.bits.destinationIndex.expect(0.U)
      dut.io.memoryRequest.ready.poke(true.B)
      dut.io.initialPrivateRead(0).ready.expect(false.B) // ready is registered occupancy only
      dut.clock.step()
      dut.io.memoryRequest.ready.poke(false.B)
      dut.io.initialPrivateRead(0).ready.expect(true.B)
      dut.io.nodeProgress.valid.expect(false.B) // issued mask was installed at reservation
      assert(!dut.io.memoryRequest.valid.peek().litToBoolean || dut.io.memoryRequest.bits.accessKind.peek().litValue != 0)
      dut.clock.step()
      assert(!dut.io.memoryRequest.valid.peek().litToBoolean || dut.io.memoryRequest.bits.accessKind.peek().litValue != 0)

      val selectedEntry = BigInt(0x101)
      val privateData = selectedEntry | (BigInt("80000000", 16) << (0x58 * 8))
      dut.io.memoryResponse.bits.data.poke(privateData.U)
      dut.io.memoryResponse.bits.accessFault.poke(false.B)
      dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
      dut.io.memoryResponse.bits.fragmentValid.poke("h7".U)
      dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(3.U)
      dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
      dut.io.memoryResponse.valid.poke(true.B)
      acceptResponse(dut)
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.nodeProgress.bits.update.privateReceivedMask.expect("h7".U)
      setNodeCollecting(dut, 7, 7, 0, 0)
      dut.clock.step()

      for (_ <- 0 until 4) {
        dut.io.memoryRequest.valid.expect(false.B)
        dut.clock.step()
      }
      assert(!dut.io.memoryRequest.valid.peek().litToBoolean || dut.io.memoryRequest.bits.accessKind.peek().litValue != 0)
      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(1.U)
      dut.io.memoryRequest.bits.blockAddress.expect("h80000100".U)
      dut.io.memoryRequest.bits.fragmentValid.expect("hf".U)
      dut.io.memoryRequest.ready.poke(true.B)
      dut.clock.step()
      dut.io.memoryRequest.ready.poke(false.B)
      setNodeCollecting(dut, 7, 7, 15, 0)
      dut.clock.step()

      val globalData = BigInt("123456789abcdef", 16)
      dut.io.memoryResponse.bits.data.poke(globalData.U)
      dut.io.memoryResponse.bits.accessFault.poke(false.B)
      dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
      dut.io.memoryResponse.bits.fragmentValid.poke("hf".U)
      dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(3.U)
      dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.Scene)
      dut.io.memoryResponse.valid.poke(true.B)
      acceptResponse(dut)
      dut.io.memoryResponse.valid.poke(false.B)
      setNodeCollecting(dut, 7, 7, 15, 15)
      dut.clock.step()

      dut.io.nodeStatus(0).state.poke(RtOperationSlotState.ReadyForUnit)
      dut.io.nodeUnitIssue.bits.slotIndex.poke(0.U)
      dut.io.nodeUnitIssue.bits.ownerRequestIndex.poke(3.U)
      dut.io.nodeUnitIssue.valid.poke(true.B)
      dut.io.nodeOperand.ready.poke(true.B)
      dut.io.nodeOperand.valid.expect(true.B)
      dut.io.nodeOperand.bits.requestControlIndex.expect(3.U)
      dut.io.nodeOperand.bits.privateData.expect(privateData.U)
      dut.io.nodeOperand.bits.globalData.expect(globalData.U)
      dut.io.nodeOperand.bits.selectedFrontierEntry.expect(selectedEntry.U)
      dut.clock.step()
    }
  }

  "an unbound response is rejected as an owner protocol fault" in {
    test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      dut.clock.step()
      dut.io.memoryResponse.bits.data.poke(0.U)
      dut.io.memoryResponse.bits.accessFault.poke(false.B)
      dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
      dut.io.memoryResponse.bits.fragmentValid.poke(1.U)
      dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(7.U)
      dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.Scene)
      dut.io.memoryResponse.valid.poke(true.B)
      acceptResponse(dut)
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.cause.expect("h07".U)
      dut.clock.step()
    }
  }

  for ((base, offset) <- Seq((BigInt("8000fff8", 16), BigInt(0x100)),
    (BigInt("fffffff8", 16), BigInt(0x100)),
    (BigInt("1234fff8", 16), BigInt(0x1fff8)))) {
    s"registered address carries and holds base=${base.toString(16)} offset=${offset.toString(16)}" in {
      test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
        initialize(dut)
        val r = dut.io.nodeReservation
        r.valid.poke(true.B)
        r.bits.slotIndex.poke(0.U)
        r.bits.ownerRequestIndex.poke(3.U)
        r.bits.context.stackControl.poke(512.U)
        r.bits.context.frontierSlotClass.foreach(_.poke(RtTarget.Node))
        setNodeCollecting(dut, 7, 0, 0, 0)
        dut.clock.step()
        r.valid.poke(false.B)
        val response = dut.io.memoryResponse
        response.valid.poke(true.B)
        response.bits.data.poke(((base << (0x58 * 8)) | offset | 1).U)
        response.bits.accessFault.poke(false.B)
        response.bits.isWriteAck.poke(false.B)
        response.bits.fragmentValid.poke(7.U)
        response.bits.destinationKind.poke(RtMemDestinationKind.Operand)
        response.bits.operandRole.poke(RtMemOperandRole.RayState)
        response.bits.ownerRequestIndex.poke(3.U)
        response.bits.destinationIndex.poke(0.U)
        acceptResponse(dut)
        response.valid.poke(false.B)
        setNodeCollecting(dut, 7, 7, 0, 0)
        dut.clock.step(5) // progress drain + selection + descriptor + two address stages
        val expected = (base + offset) & BigInt("ffffff80", 16)
        for (_ <- 0 until 12) {
          dut.io.memoryRequest.valid.expect(true.B)
          dut.io.memoryRequest.bits.blockAddress.expect(expected.U)
          dut.io.memoryRequest.bits.ownerRequestIndex.expect(3.U)
          dut.io.nodeProgress.valid.expect(false.B) // preparation is not issued
          dut.clock.step()
        }
        dut.io.memoryRequest.ready.poke(true.B)
        dut.clock.step()
        dut.io.nodeProgress.bits.update.globalIssuedMask.expect(15.U)
        setNodeCollecting(dut, 7, 7, 15, 0)
        for (_ <- 0 until 6) {
          dut.io.memoryRequest.valid.expect(false.B)
          dut.clock.step()
        }
      }
    }
  }


  for (responseDelay <- Seq(1, 4)) {
  s"an older response drains during scene preparation or backpressure (delay=$responseDelay)" in {
    test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      for ((reservation, owner) <- Seq((dut.io.nodeReservation, 3), (dut.io.primitiveReservation, 4))) {
        reservation.bits.slotIndex.poke(0.U)
        reservation.bits.ownerRequestIndex.poke(owner.U)
        reservation.bits.context.stackControl.poke(1.U)
        reservation.bits.context.frontierSlotClass.foreach(_.poke(RtTarget.Node))
        reservation.valid.poke(true.B)
      }
      setNodeCollecting(dut, 7, 7, 0, 0)
      val primitive = dut.io.primitiveStatus(0)
      primitive.state.poke(RtOperationSlotState.ReservedCollecting)
      primitive.ownerRequestIndex.poke(4.U)
      primitive.privateRequiredMask.poke(1.U)
      primitive.privateIssuedMask.poke(1.U)
      dut.clock.step()
      dut.io.nodeReservation.valid.poke(false.B)
      dut.io.primitiveReservation.valid.poke(false.B)
      dut.clock.step(responseDelay)
      dut.io.memoryRequest.valid.expect((responseDelay == 4).B)
      val heldAddress = BigInt(0) // initialized private line and zero offset
      dut.io.memoryResponse.bits.data.poke(0.U)
      dut.io.memoryResponse.bits.accessFault.poke(false.B)
      dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
      dut.io.memoryResponse.bits.fragmentValid.poke(1.U)
      dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(4.U)
      dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.memoryRequest.valid.expect(false.B)
      acceptResponse(dut)
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.primitiveProgress.valid.expect(true.B)
      dut.io.primitiveProgress.bits.update.privateReceivedMask.expect(1.U)
      primitive.privateReceivedMask.poke(1.U)
      dut.clock.step()
      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.operandRole.expect(RtMemOperandRole.Scene)
      dut.io.memoryRequest.bits.ownerRequestIndex.expect(3.U)
      dut.io.memoryRequest.bits.blockAddress.expect(heldAddress.U)
    }
  }
  }

  "registered response routes preserve target-local slots, stalled progress and reused owners" in {
    val multi = RtTargetSchedulerSetParams(core, 2, 3, 2, 1)
    test(new RtOperandFetch(multi, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      val reservations = Seq(dut.io.nodeReservation, dut.io.primitiveReservation,
        dut.io.instanceReservation, dut.io.frontierReservation)
      val statuses = Seq(dut.io.nodeStatus, dut.io.primitiveStatus,
        dut.io.instanceStatus, dut.io.frontierStatus)
      val progresses = Seq(dut.io.nodeProgress, dut.io.primitiveProgress,
        dut.io.instanceProgress, dut.io.frontierProgress)
      val issues = Seq(dut.io.nodeUnitIssue, dut.io.primitiveUnitIssue,
        dut.io.instanceUnitIssue, dut.io.frontierUnitIssue)
      val slots = Seq(1, 2, 1, 0)
      def reserve(target: Int, owner: Int): Unit = {
        val r = reservations(target)
        r.valid.poke(true.B)
        r.bits.slotIndex.poke(slots(target).U)
        r.bits.ownerRequestIndex.poke(owner.U)
        r.bits.context.stackControl.poke(512.U)
        r.bits.context.frontierSlotClass.foreach(_.poke(RtTarget.Node))
        val s = statuses(target)(slots(target))
        clearStatus(s)
        s.state.poke(RtOperationSlotState.ReservedCollecting)
        s.ownerRequestIndex.poke(owner.U)
        s.privateRequiredMask.poke(1.U)
        s.privateIssuedMask.poke(1.U)
        dut.clock.step()
        r.valid.poke(false.B)
      }
      for (target <- 0 until 4) reserve(target, target)
      def present(target: Int, owner: Int, data: BigInt): Unit = {
        val r = dut.io.memoryResponse
        r.valid.poke(true.B)
        r.bits.data.poke(data.U)
        r.bits.accessFault.poke(false.B)
        r.bits.isWriteAck.poke(false.B)
        r.bits.fragmentValid.poke(1.U)
        r.bits.destinationKind.poke(RtMemDestinationKind.Operand)
        r.bits.operandRole.poke(RtMemOperandRole.RayState)
        r.bits.ownerRequestIndex.poke(owner.U)
        r.bits.destinationIndex.poke(slots(target).U)
      }
      // Different targets use overlapping destination indices; response order
      // deliberately differs from target priority. Last transaction reuses a
      // consumed Primitive slot with a new request owner.
      for ((target, owner) <- Seq((2, 2), (0, 0), (3, 3), (1, 1), (1, 5))) {
        if (owner == 5) reserve(target, owner)
        val data = BigInt(0x101 + owner * 128)
        progresses.foreach(_.ready.poke(false.B))
        present(target, owner, data)
        progresses.foreach(_.valid.expect(false.B))
        acceptResponse(dut)
        dut.io.memoryResponse.valid.poke(false.B)
        for (_ <- 0 until 5) {
          for (t <- 0 until 4) progresses(t).valid.expect((t == target).B)
          progresses(target).bits.slotIndex.expect(slots(target).U)
          progresses(target).bits.update.privateReceivedMask.expect(1.U)
          dut.io.memoryResponse.ready.expect(false.B)
          dut.io.protocolFault.valid.expect(false.B)
          dut.clock.step()
        }
        progresses(target).ready.poke(true.B)
        dut.clock.step()
        val s = statuses(target)(slots(target))
        s.privateReceivedMask.poke(1.U)
        s.state.poke(RtOperationSlotState.ReadyForUnit)
        val issue = issues(target)
        issue.valid.poke(true.B)
        issue.bits.ownerRequestIndex.poke(owner.U)
        issue.bits.slotIndex.poke(slots(target).U)
        dut.io.operand(target).ready.poke(true.B)
        issue.ready.expect(true.B)
        dut.io.operand(target).bits.requestControlIndex.expect(owner.U)
        dut.io.operand(target).bits.selectedFrontierEntry.expect(data.U)
        dut.clock.step()
        issue.valid.poke(false.B)
        dut.io.operand(target).ready.poke(false.B)
        clearStatus(s)
      }
      // Old owner's response must not match a reused slot.
      reserve(1, 6)
      present(1, 1, BigInt(0xdead))
      acceptResponse(dut)
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.protocolFault.valid.expect(true.B)
      progresses.foreach(_.valid.expect(false.B))
      dut.clock.step()
      // Reset also drops a prepared route without consuming/publishing it.
      present(1, 6, BigInt(0xbeef))
      dut.io.memoryResponse.ready.expect(false.B)
      dut.clock.step()
      dut.io.memoryResponse.ready.expect(true.B)
      dut.reset.poke(true.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)
      dut.reset.poke(false.B)
      dut.clock.step(3)
      progresses.foreach(_.valid.expect(false.B))
      dut.io.protocolFault.valid.expect(false.B)
      println("RT_SEMANTIC_REUSE {\"schema\":\"ventus_native_reuse_v1\"," +
        "\"case\":\"operation_destination_owner_reuse\"," +
        "\"destination_slot_reused\":true,\"old_owner_rejected\":true," +
        "\"old_response_published\":false}")
    }
  }

  "cross-AS return loads and assembles an unaligned request-owned PDS prefix" in {
    test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      val owner = 3
      val pdsAddress = BigInt("20e4", 16)
      val pdsOffset = (pdsAddress & 0x7f).toInt
      val activeInstance = BigInt("80000100", 16)
      val selected = (BigInt(RtFrontierEntryKind.CrossAsReturnValue) << 32) | 0x103
      val reservation = dut.io.instanceReservation
      reservation.bits.slotIndex.poke(0.U)
      reservation.bits.ownerRequestIndex.poke(owner.U)
      reservation.bits.context.stackControl.poke(((1 << 6) | (1 << 9)).U)
      reservation.bits.context.frontierSlotClass.foreach(_.poke(RtTarget.Node))
      reservation.bits.context.pdsAddress.poke(pdsAddress.U)
      reservation.valid.poke(true.B)
      val status = dut.io.instanceStatus(0)
      status.state.poke(RtOperationSlotState.ReservedCollecting)
      status.ownerRequestIndex.poke(owner.U)
      status.privateRequiredMask.poke("hf".U)
      status.privateIssuedMask.poke("hf".U)
      status.globalRequiredMask.poke("hf".U)
      dut.clock.step()
      reservation.valid.poke(false.B)

      var privateData = selected
      privateData |= activeInstance << (0x70 * 8)
      val response = dut.io.memoryResponse
      response.bits.data.poke(privateData.U)
      response.bits.accessFault.poke(false.B)
      response.bits.isWriteAck.poke(false.B)
      response.bits.fragmentValid.poke("hf".U)
      response.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      response.bits.operandRole.poke(RtMemOperandRole.RayState)
      response.bits.ownerRequestIndex.poke(owner.U)
      response.bits.destinationIndex.poke(0.U)
      response.valid.poke(true.B)
      acceptResponse(dut)
      response.valid.poke(false.B)
      dut.io.instanceProgress.bits.update.privateReceivedMask.expect("hf".U)
      status.privateReceivedMask.poke("hf".U)
      dut.clock.step()

      def waitForRequest(address: BigInt): Unit = {
        var cycles = 0
        while (!dut.io.memoryRequest.valid.peek().litToBoolean && cycles < 16) {
          dut.clock.step()
          cycles += 1
        }
        assert(cycles < 16, s"request 0x${address.toString(16)} did not appear")
        dut.io.memoryRequest.bits.blockAddress.expect(address.U)
        dut.io.memoryRequest.bits.ownerRequestIndex.expect(owner.U)
      }
      def acceptRequest(): Unit = {
        dut.io.memoryRequest.ready.poke(true.B)
        dut.clock.step()
        dut.io.memoryRequest.ready.poke(false.B)
      }
      def returnGlobal(data: BigInt, role: UInt): Unit = {
        response.bits.data.poke(data.U)
        response.bits.fragmentValid.poke("hf".U)
        response.bits.operandRole.poke(role)
        response.valid.poke(true.B)
        var cycles = 0
        while (!response.ready.peek().litToBoolean && cycles < 8) {
          dut.clock.step()
          cycles += 1
        }
        assert(cycles < 8, "global response did not drain after progress serialization")
        dut.clock.step()
        response.valid.poke(false.B)
      }

      waitForRequest(activeInstance)
      dut.io.memoryRequest.bits.operandRole.expect(RtMemOperandRole.Scene)
      for (_ <- 0 until 3) {
        dut.io.memoryRequest.bits.blockAddress.expect(activeInstance.U)
        dut.clock.step()
      }
      acceptRequest()
      status.globalIssuedMask.poke("hf".U)
      var instance = BigInt(0)
      instance |= BigInt("ffffffff", 16) << (0x1c * 8)
      returnGlobal(instance, RtMemOperandRole.Scene)
      dut.io.instanceProgress.valid.expect(false.B)

      val firstBlock = pdsAddress & ~BigInt(0x7f)
      waitForRequest(firstBlock)
      dut.io.memoryRequest.bits.operandRole.expect(RtMemOperandRole.Auxiliary)
      acceptRequest()
      var prefix = BigInt(0)
      prefix |= BigInt("80000000", 16)
      prefix |= BigInt("3f000000", 16) << (0x2c * 8)
      prefix |= BigInt("3f800000", 16) << (0x30 * 8)
      prefix |= BigInt("40000000", 16) << (0x34 * 8)
      prefix |= BigInt("40400000", 16) << (0x38 * 8)
      val lineMask = (BigInt(1) << 1024) - 1
      val firstLine = (prefix << (pdsOffset * 8)) & lineMask
      val secondLine = prefix >> ((128 - pdsOffset) * 8)
      returnGlobal(firstLine, RtMemOperandRole.Auxiliary)
      dut.io.instanceProgress.valid.expect(false.B)

      waitForRequest(firstBlock + 128)
      dut.io.memoryRequest.bits.operandRole.expect(RtMemOperandRole.Auxiliary)
      acceptRequest()
      returnGlobal(secondLine, RtMemOperandRole.Auxiliary)
      dut.io.instanceProgress.bits.update.globalReceivedMask.expect("hf".U)
      status.globalIssuedMask.poke("hf".U)
      status.globalReceivedMask.poke("hf".U)
      status.state.poke(RtOperationSlotState.ReadyForUnit)
      dut.clock.step()

      dut.io.instanceUnitIssue.bits.slotIndex.poke(0.U)
      dut.io.instanceUnitIssue.bits.ownerRequestIndex.poke(owner.U)
      dut.io.instanceUnitIssue.valid.poke(true.B)
      dut.io.instanceOperand.ready.poke(true.B)
      dut.io.instanceOperand.valid.expect(true.B)
      val observedPrefix = dut.io.instanceOperand.bits.auxiliaryData.peek().litValue &
        ((BigInt(1) << 512) - 1)
      assert(observedPrefix == prefix)
      dut.io.instanceOperand.bits.selectedFrontierEntry.expect(selected.U)
      dut.clock.step()
    }
  }

  "cross-AS reload rejects the wrong owner and reports an auxiliary access fault" in {
    test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      val owner = 3
      val pdsAddress = BigInt("2000", 16)
      val activeInstance = BigInt("80000100", 16)
      val reservation = dut.io.instanceReservation
      val status = dut.io.instanceStatus(0)
      reservation.bits.slotIndex.poke(0.U)
      reservation.bits.ownerRequestIndex.poke(owner.U)
      reservation.bits.context.stackControl.poke(((1 << 6) | (1 << 9)).U)
      reservation.bits.context.frontierSlotClass.foreach(_.poke(RtTarget.Node))
      reservation.bits.context.pdsAddress.poke(pdsAddress.U)
      reservation.valid.poke(true.B)
      status.state.poke(RtOperationSlotState.ReservedCollecting)
      status.ownerRequestIndex.poke(owner.U)
      status.privateRequiredMask.poke("hf".U)
      status.privateIssuedMask.poke("hf".U)
      status.globalRequiredMask.poke("hf".U)
      dut.clock.step()
      reservation.valid.poke(false.B)

      val response = dut.io.memoryResponse
      var privateData = BigInt(RtFrontierEntryKind.CrossAsReturnValue) << 32
      privateData |= BigInt("103", 16)
      privateData |= activeInstance << (0x70 * 8)
      response.bits.data.poke(privateData.U)
      response.bits.accessFault.poke(false.B)
      response.bits.isWriteAck.poke(false.B)
      response.bits.fragmentValid.poke("hf".U)
      response.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      response.bits.operandRole.poke(RtMemOperandRole.RayState)
      response.bits.ownerRequestIndex.poke(owner.U)
      response.bits.destinationIndex.poke(0.U)
      response.valid.poke(true.B)
      acceptResponse(dut)
      response.valid.poke(false.B)
      status.privateReceivedMask.poke("hf".U)
      dut.clock.step()

      def waitForRequest(address: BigInt, role: UInt): Unit = {
        var cycles = 0
        while (!dut.io.memoryRequest.valid.peek().litToBoolean && cycles < 16) {
          dut.clock.step()
          cycles += 1
        }
        assert(cycles < 16, s"request 0x${address.toString(16)} did not appear")
        dut.io.memoryRequest.bits.blockAddress.expect(address.U)
        dut.io.memoryRequest.bits.operandRole.expect(role)
        dut.io.instanceOperand.valid.expect(false.B)
      }
      def acceptRequest(): Unit = {
        dut.io.memoryRequest.ready.poke(true.B)
        dut.clock.step()
        dut.io.memoryRequest.ready.poke(false.B)
      }
      def present(ownerValue: Int, role: UInt, fault: Boolean): Unit = {
        response.bits.data.poke(0.U)
        response.bits.accessFault.poke(fault.B)
        response.bits.operandRole.poke(role)
        response.bits.ownerRequestIndex.poke(ownerValue.U)
        response.valid.poke(true.B)
        var cycles = 0
        while (!response.ready.peek().litToBoolean && cycles < 8) {
          dut.clock.step()
          cycles += 1
        }
        assert(cycles < 8, "cross-AS response did not reach its registered commit stage")
        dut.clock.step()
        response.valid.poke(false.B)
      }

      waitForRequest(activeInstance, RtMemOperandRole.Scene)
      acceptRequest()
      status.globalIssuedMask.poke("hf".U)
      present(owner, RtMemOperandRole.Scene, fault = false)
      dut.io.instanceProgress.valid.expect(false.B)

      waitForRequest(pdsAddress, RtMemOperandRole.Auxiliary)
      for (_ <- 0 until 4) {
        dut.io.memoryRequest.valid.expect(true.B)
        dut.io.instanceProgress.valid.expect(false.B)
        dut.io.instanceOperand.valid.expect(false.B)
        dut.clock.step()
      }
      acceptRequest()

      // A response carrying a different request owner cannot mutate the
      // staged PDS prefix or release the operation slot.
      present(owner + 1, RtMemOperandRole.Auxiliary, fault = false)
      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.cause.expect("h07".U)
      dut.io.instanceProgress.valid.expect(false.B)
      dut.io.instanceOperand.valid.expect(false.B)
      dut.clock.step()

      // The matching transaction fault closes the wait as a fault. It is not
      // converted into an empty/miss operand and never reaches InstanceUnit.
      present(owner, RtMemOperandRole.Auxiliary, fault = true)
      dut.io.instanceProgress.valid.expect(true.B)
      dut.io.instanceProgress.bits.update.accessFault.expect(true.B)
      dut.io.instanceProgress.bits.update.faultClass.expect("h04".U)
      dut.io.instanceProgress.bits.update.globalReceivedMask.expect("hf".U)
      dut.io.instanceOperand.valid.expect(false.B)
    }
  }

  "four target ingress descriptors enqueue together and drain without owner loss" in {
    test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      for (target <- 0 until 4) {
        val in = dut.io.initialPrivateRead(target)
        in.valid.poke(true.B)
        in.bits.blockAddress.poke((0x1000 + target * 128).U)
        in.bits.ownerRequestIndex.poke(target.U)
        in.bits.destinationIndex.poke(0.U)
        in.bits.fragmentValid.poke(scheduler.privateRequiredMasks(target).U)
        in.ready.expect(true.B)
      }
      dut.io.memoryRequest.valid.expect(false.B)
      dut.clock.step()
      dut.io.initialPrivateRead.foreach(_.valid.poke(false.B))
      val seen = scala.collection.mutable.Set.empty[Int]
      dut.io.memoryRequest.ready.poke(true.B)
      for (_ <- 0 until 4) {
        dut.io.memoryRequest.valid.expect(true.B)
        val owner = dut.io.memoryRequest.bits.ownerRequestIndex.peek().litValue.toInt
        assert(!seen(owner))
        seen += owner
        dut.io.memoryRequest.bits.blockAddress.expect((0x1000 + owner * 128).U)
        dut.io.memoryRequest.bits.operandRole.expect(RtMemOperandRole.RayState)
        dut.clock.step()
      }
      assert(seen == Set(0, 1, 2, 3))
      dut.io.memoryRequest.valid.expect(false.B)
    }
  }
}
