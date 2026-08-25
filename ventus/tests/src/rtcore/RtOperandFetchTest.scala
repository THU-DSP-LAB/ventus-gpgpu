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
    Seq(dut.io.nodeStatus(0), dut.io.primitiveStatus(0),
      dut.io.instanceStatus(0), dut.io.frontierStatus(0)).foreach(clearStatus)
    Seq(dut.io.nodeProgress, dut.io.primitiveProgress,
      dut.io.instanceProgress, dut.io.frontierProgress).foreach(_.ready.poke(true.B))
    Seq(dut.io.nodeUnitIssue, dut.io.primitiveUnitIssue,
      dut.io.instanceUnitIssue, dut.io.frontierUnitIssue).foreach(_.valid.poke(false.B))
    dut.io.operand.foreach(_.ready.poke(false.B))
    dut.io.privateRequest.ready.poke(false.B)
    dut.io.globalRequest.ready.poke(false.B)
    dut.io.privateResponse.valid.poke(false.B)
    dut.io.globalResponse.valid.poke(false.B)
    dut.io.protocolFault.ready.poke(true.B)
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

  "a reserved Node slot fetches private then VTAS data and preserves its owner" in {
    test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      dut.clock.step()

      dut.io.nodeReservation.bits.slotIndex.poke(0.U)
      dut.io.nodeReservation.bits.ownerRequestIndex.poke(3.U)
      dut.io.nodeReservation.bits.control.hardwareWarpId.poke(1.U)
      dut.io.nodeReservation.bits.control.laneId.poke(5.U)
      dut.io.nodeReservation.bits.control.privateSlotAddress.poke("h1000".U)
      dut.io.nodeReservation.bits.control.phase.poke(RtRequestPhase.OperandWait)
      dut.io.nodeReservation.bits.control.target.poke(RtTarget.Node)
      dut.io.nodeReservation.bits.control.stackControl.poke((BigInt(1) << 9).U)
      for (slot <- 0 until 6) {
        dut.io.nodeReservation.bits.control.frontierSlotClass(slot).poke(RtTarget.Node)
      }
      dut.io.nodeReservation.valid.poke(true.B)
      setNodeCollecting(dut, 0, 0, 0, 0)
      dut.clock.step()
      dut.io.nodeReservation.valid.poke(false.B)

      dut.io.privateRequest.valid.expect(true.B)
      dut.io.privateRequest.bits.blockAddress.expect("h1000".U)
      dut.io.privateRequest.bits.fragmentValid.expect("h7".U)
      dut.io.privateRequest.bits.ownerRequestIndex.expect(3.U)
      dut.io.privateRequest.bits.destinationIndex.expect(0.U)
      dut.io.privateRequest.ready.poke(true.B)
      dut.clock.step()
      dut.io.privateRequest.ready.poke(false.B)
      dut.io.nodeProgress.valid.expect(true.B)
      dut.io.nodeProgress.bits.update.privateIssuedMask.expect("h7".U)
      dut.io.privateRequest.valid.expect(false.B)
      setNodeCollecting(dut, 7, 0, 0, 0)
      dut.clock.step()
      dut.io.privateRequest.valid.expect(false.B)

      val selectedEntry = BigInt(0x101)
      val privateData = selectedEntry | (BigInt("80000000", 16) << (0x58 * 8))
      dut.io.privateResponse.bits.data.poke(privateData.U)
      dut.io.privateResponse.bits.accessFault.poke(false.B)
      dut.io.privateResponse.bits.isWriteAck.poke(false.B)
      dut.io.privateResponse.bits.fragmentValid.poke("h7".U)
      dut.io.privateResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.privateResponse.bits.ownerRequestIndex.poke(3.U)
      dut.io.privateResponse.bits.destinationIndex.poke(0.U)
      dut.io.privateResponse.valid.poke(true.B)
      dut.io.privateResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.privateResponse.valid.poke(false.B)
      dut.io.nodeProgress.bits.update.privateReceivedMask.expect("h7".U)
      setNodeCollecting(dut, 7, 7, 0, 0)
      dut.clock.step()

      dut.io.privateRequest.valid.expect(false.B)
      dut.io.globalRequest.valid.expect(true.B)
      dut.io.globalRequest.bits.blockAddress.expect("h80000100".U)
      dut.io.globalRequest.bits.fragmentValid.expect("hf".U)
      dut.io.globalRequest.ready.poke(true.B)
      dut.clock.step()
      dut.io.globalRequest.ready.poke(false.B)
      setNodeCollecting(dut, 7, 7, 15, 0)
      dut.clock.step()

      val globalData = BigInt("123456789abcdef", 16)
      dut.io.globalResponse.bits.data.poke(globalData.U)
      dut.io.globalResponse.bits.accessFault.poke(false.B)
      dut.io.globalResponse.bits.isWriteAck.poke(false.B)
      dut.io.globalResponse.bits.fragmentValid.poke("hf".U)
      dut.io.globalResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.globalResponse.bits.ownerRequestIndex.poke(3.U)
      dut.io.globalResponse.bits.destinationIndex.poke(0.U)
      dut.io.globalResponse.valid.poke(true.B)
      dut.io.globalResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.globalResponse.valid.poke(false.B)
      setNodeCollecting(dut, 7, 7, 15, 15)
      dut.clock.step()

      dut.io.nodeStatus(0).state.poke(RtOperationSlotState.ReadyForUnit)
      dut.io.nodeUnitIssue.bits.slotIndex.poke(0.U)
      dut.io.nodeUnitIssue.bits.ownerRequestIndex.poke(3.U)
      dut.io.nodeUnitIssue.valid.poke(true.B)
      dut.io.operand(RtProducerKind.NodeValue).ready.poke(true.B)
      dut.io.operand(RtProducerKind.NodeValue).valid.expect(true.B)
      dut.io.operand(RtProducerKind.NodeValue).bits.requestControlIndex.expect(3.U)
      dut.io.operand(RtProducerKind.NodeValue).bits.privateData.expect(privateData.U)
      dut.io.operand(RtProducerKind.NodeValue).bits.globalData.expect(globalData.U)
      dut.io.operand(RtProducerKind.NodeValue).bits.selectedFrontierEntry.expect(selectedEntry.U)
      dut.clock.step()
    }
  }

  "an unbound response is rejected as an owner protocol fault" in {
    test(new RtOperandFetch(scheduler, destinationIndexBits = 2)) { dut =>
      initialize(dut)
      dut.clock.step()
      dut.io.globalResponse.bits.data.poke(0.U)
      dut.io.globalResponse.bits.accessFault.poke(false.B)
      dut.io.globalResponse.bits.isWriteAck.poke(false.B)
      dut.io.globalResponse.bits.fragmentValid.poke(1.U)
      dut.io.globalResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.globalResponse.bits.ownerRequestIndex.poke(7.U)
      dut.io.globalResponse.bits.destinationIndex.poke(0.U)
      dut.io.globalResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.globalResponse.valid.poke(false.B)
      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.cause.expect("h07".U)
      dut.clock.step()
    }
  }
}
