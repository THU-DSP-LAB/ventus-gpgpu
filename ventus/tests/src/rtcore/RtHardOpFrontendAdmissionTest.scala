/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtHardOpFrontendAdmissionTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(
    requestEntryCount = 4,
    warpCount = 2,
    laneCount = 4,
    issueLanesPerBeat = 2,
    bankCount = 4,
    commitEntryCount = 2,
    boundaryEntryCount = 2,
    forwardSlotCount = 2)

  private def initialize(dut: RtHardOpFrontend): Unit = {
    dut.io.issueHeader.valid.poke(false.B)
    dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
    dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
    dut.io.issueHeader.bits.destinationVreg.poke(7.U)
    dut.io.issueHeader.bits.issuePc.poke("h100".U)
    dut.io.issueHeader.bits.activeLaneMask.poke("hf".U)
    dut.io.issueLaneBeat.valid.poke(false.B)
    dut.io.issueLaneBeat.bits.addressKind.poke(RtIssueAddressKind.Pds)
    dut.io.issueLaneBeat.bits.beatIndex.poke(0.U)
    dut.io.issueLaneBeat.bits.laneValid.poke(0.U)
    for (lane <- 0 until params.issueLanesPerBeat) {
      dut.io.issueLaneBeat.bits.address(lane).poke(0.U)
    }
    for (warp <- 0 until params.warpCount) {
      dut.io.fenceReady(warp).poke(true.B)
      dut.io.placementValid(warp).poke(true.B)
      dut.io.privateRegionBase(warp).poke("h1000".U)
      dut.io.privateRegionLimit(warp).poke("h2000".U)
    }
    dut.io.freeMask.poke("hf".U)
    dut.io.controlRead.hardwareWarpId.poke(0.U)
    dut.io.controlRead.laneId.poke(0.U)
    dut.io.controlRead.privateSlotAddress.poke(0.U)
    dut.io.controlRead.phase.poke(RtRequestPhase.Free)
    dut.io.controlRead.target.poke(RtTarget.Node)
    dut.io.controlRead.stackControl.poke(0.U)
    for (slot <- dut.io.controlRead.frontierSlotClass) {
      slot.poke(RtTarget.Node)
    }
    dut.io.controlWrite.ready.poke(true.B)
    dut.io.resumeRequest.ready.poke(true.B)
    dut.io.completion.valid.poke(false.B)
    dut.io.traverseWriteback.ready.poke(false.B)
    dut.io.releaseCompletion.ready.poke(true.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  private def sendBeat(
      dut: RtHardOpFrontend,
      kind: UInt,
      beat: Int,
      firstAddress: BigInt,
      privateAddresses: Boolean = false,
      laneValid: Int = 3): Unit = {
    dut.io.issueLaneBeat.bits.addressKind.poke(kind)
    dut.io.issueLaneBeat.bits.beatIndex.poke(beat.U)
    dut.io.issueLaneBeat.bits.laneValid.poke(laneValid.U)
    dut.io.issueLaneBeat.bits.address(0).poke(firstAddress.U)
    dut.io.issueLaneBeat.bits.address(1).poke(
      (firstAddress + (if (privateAddresses) 0x80 else 4)).U)
    dut.io.issueLaneBeat.valid.poke(true.B)
    dut.io.issueLaneBeat.ready.expect(true.B)
    dut.clock.step()
    dut.io.issueLaneBeat.valid.poke(false.B)
  }

  "a paused resident bypasses fresh admission and atomically closes an omitted lane" in {
    test(new RtHardOpFrontend(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      dut.io.traverseIssueEligible.expect("b11".U)
      dut.io.releaseIssueEligible.expect(0.U)

      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)

      sendBeat(dut, RtIssueAddressKind.Pds, 0, 0x8000)
      sendBeat(dut, RtIssueAddressKind.Pds, 1, 0x8008)
      sendBeat(dut, RtIssueAddressKind.Private, 0, 0x1000, privateAddresses = true)
      sendBeat(dut, RtIssueAddressKind.Private, 1, 0x1100, privateAddresses = true)

      var freeMask = BigInt(0xf)
      for (_ <- 0 until params.laneCount) {
        var wait = 0
        while (!dut.io.controlWrite.valid.peek().litToBoolean && wait < 20) {
          dut.clock.step()
          wait += 1
        }
        assert(wait < 20, "frontend did not publish an allocation write")
        dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.Initializing)
        val index = dut.io.controlWrite.bits.requestControlIndex.peek().litValue.toInt
        dut.clock.step()
        freeMask &= ~(BigInt(1) << index)
        dut.io.freeMask.poke(freeMask.U)
      }

      for (_ <- 0 until params.laneCount) {
        var wait = 0
        while (!dut.io.controlWrite.valid.peek().litToBoolean && wait < 20) {
          dut.clock.step()
          wait += 1
        }
        assert(wait < 20, "frontend did not publish a ready write")
        dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.Ready)
        dut.clock.step()
      }

      dut.io.resident(0).state.expect(RtResidentState.Active)
      dut.io.traverseIssueEligible.expect(0.U)

      val requestIndex = (0 until params.laneCount).map { lane =>
        dut.io.resident(0).laneRequestIndex(lane).peek().litValue
      }
      for (lane <- 0 until params.laneCount) {
        dut.io.completion.bits.requestControlIndex.poke(requestIndex(lane).U)
        dut.io.completion.bits.hardwareWarpId.poke(0.U)
        dut.io.completion.bits.laneId.poke(lane.U)
        dut.io.completion.bits.compactResult.poke((0x20 + lane).U)
        dut.io.completion.bits.terminal.poke((lane < 2).B)
        dut.io.completion.bits.faultClass.poke(0.U)
        dut.io.completion.valid.poke(true.B)
        dut.io.completion.ready.expect(true.B)
        dut.clock.step()
        dut.io.completion.valid.poke(false.B)
      }

      dut.io.traverseWriteback.valid.expect(true.B)
      dut.io.freeMask.poke("b0011".U)
      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)

      dut.io.resident(0).liveRequestMask.expect("b1100".U)
      dut.io.resident(0).terminalMask.expect("b0011".U)
      dut.io.traverseIssueEligible.expect("b01".U)
      dut.io.releaseIssueEligible.expect(0.U)
      // Resume only lane 3. Both previous live owners must validate before
      // lane 2 can be freed, and lane 3 cannot publish before that free write.
      dut.io.issueHeader.bits.activeLaneMask.poke("h8".U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, 1, 0x8008, laneValid = 2)
      sendBeat(dut, RtIssueAddressKind.Private, 1, 0x1100,
        privateAddresses = true, laneValid = 2)
      def controlFor(lane: Int): Unit = {
        dut.io.controlRead.laneId.poke(lane.U)
        dut.io.controlRead.privateSlotAddress.poke((0x1000 + lane * 128).U)
        dut.io.controlRead.phase.poke(RtRequestPhase.PausedForSoftware)
      }
      for (lane <- 2 until 4) {
        dut.io.resumeRequest.valid.expect(false.B)
        // Invalid data during the owner-selection cycle must not fault.
        dut.io.controlRead.phase.poke(RtRequestPhase.Free)
        dut.clock.step()
        dut.io.controlReadIndex.expect(requestIndex(lane).U)
        dut.io.protocolFault.valid.expect(false.B)
        controlFor(lane)
        dut.clock.step()
      }

      // The omitted lane's Free mutation is held stable under backpressure;
      // resident disposition and retained-lane traversal stay uncommitted.
      dut.io.controlWrite.ready.poke(false.B)
      dut.io.controlRead.phase.poke(RtRequestPhase.Free)
      dut.clock.step()
      dut.io.controlReadIndex.expect(requestIndex(2).U)
      controlFor(2)
      dut.clock.step()
      for (_ <- 0 until 4) {
        dut.io.controlWrite.valid.expect(true.B)
        dut.io.controlWrite.bits.requestControlIndex.expect(requestIndex(2).U)
        dut.io.controlWrite.bits.control.phase.expect(RtRequestPhase.Free)
        dut.io.controlWrite.bits.commitStateWriteEnable.expect(true.B)
        dut.io.resident(0).currentTraverseValid.expect(false.B)
        dut.io.resident(0).liveRequestMask.expect("b1100".U)
        dut.io.resident(0).shrinkClosedMask.expect(0.U)
        dut.io.resumeRequest.valid.expect(false.B)
        dut.clock.step()
      }
      dut.io.controlWrite.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).currentTraverseValid.expect(true.B)
      dut.io.resident(0).currentIssueMask.expect("b1000".U)
      dut.io.resident(0).liveRequestMask.expect("b1000".U)
      dut.io.resident(0).terminalMask.expect("b0011".U)
      dut.io.resident(0).shrinkClosedMask.expect("b0100".U)
      for (lane <- Seq(3)) {
        dut.io.resumeRequest.ready.poke(false.B)
        dut.io.resumeRequest.valid.expect(false.B)
        dut.clock.step()
        controlFor(lane)
        for (_ <- 0 until 4) {
          dut.io.resumeRequest.valid.expect(true.B)
          dut.io.controlReadIndex.expect(requestIndex(lane).U)
          dut.io.resumeRequest.bits.requestControlIndex.expect(requestIndex(lane).U)
          dut.io.resumeRequest.bits.pdsAddress.expect((0x8000 + lane * 4).U)
          dut.io.resumeRequest.bits.control.laneId.expect(lane.U)
          dut.clock.step()
        }
        dut.io.resumeRequest.ready.poke(true.B)
        dut.clock.step()
      }
      dut.io.protocolFault.valid.expect(false.B)
    }
  }
}
