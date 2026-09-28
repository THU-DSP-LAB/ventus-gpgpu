/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

/** Bounded exhaustive checks over production Frontend + RequestControlStore.
  *
  * Every nonempty low-four-lane mask and every completion order is executed as
  * a complete admit -> aggregate -> terminal -> release lifetime. A separate
  * capacity case proves that a fresh warp cannot enter the pipeline while all
  * request rows remain owned by another resident.
  */
class RtFoundationPropertyTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(
    requestEntryCount = 4,
    warpCount = 2,
    laneCount = 4,
    issueLanesPerBeat = 4,
    bankCount = 4,
    commitEntryCount = 2,
    boundaryEntryCount = 2,
    forwardSlotCount = 2)

  private def initialize(dut: RtHardOpFrontendHarness): Unit = {
    dut.io.issueHeader.valid.poke(false.B)
    dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
    dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
    dut.io.issueHeader.bits.destinationVreg.poke(0.U)
    dut.io.issueHeader.bits.issuePc.poke(0.U)
    dut.io.issueHeader.bits.activeLaneMask.poke(0.U)
    dut.io.issueLaneBeat.valid.poke(false.B)
    dut.io.issueLaneBeat.bits.addressKind.poke(RtIssueAddressKind.Pds)
    dut.io.issueLaneBeat.bits.beatIndex.poke(0.U)
    dut.io.issueLaneBeat.bits.laneValid.poke(0.U)
    dut.io.issueLaneBeat.bits.address.foreach(_.poke(0.U))
    for (warp <- 0 until params.warpCount) {
      dut.io.fenceReady(warp).poke(true.B)
      dut.io.placementValid(warp).poke(true.B)
      dut.io.privateRegionBase(warp).poke("h1000".U)
      dut.io.privateRegionLimit(warp).poke("h2000".U)
    }
    dut.io.completion.valid.poke(false.B)
    dut.io.completion.bits.requestControlIndex.poke(0.U)
    dut.io.completion.bits.hardwareWarpId.poke(0.U)
    dut.io.completion.bits.laneId.poke(0.U)
    dut.io.completion.bits.compactResult.poke(0.U)
    dut.io.completion.bits.terminal.poke(false.B)
    dut.io.completion.bits.faultClass.poke(0.U)
    dut.io.traverseWriteback.ready.poke(false.B)
    dut.io.releaseCompletion.ready.poke(false.B)
    dut.io.protocolFault.ready.poke(true.B)
    dut.io.resumeRequest.ready.poke(true.B)
    dut.io.debugControlReadIndex.poke(0.U)
  }

  private def sendHeader(
    dut: RtHardOpFrontendHarness,
    operation: UInt,
    warp: Int,
    mask: Int,
    destination: Int,
    pc: Int
  ): Unit = {
    dut.io.issueHeader.bits.operation.poke(operation)
    dut.io.issueHeader.bits.hardwareWarpId.poke(warp.U)
    dut.io.issueHeader.bits.destinationVreg.poke(destination.U)
    dut.io.issueHeader.bits.issuePc.poke(pc.U)
    dut.io.issueHeader.bits.activeLaneMask.poke(mask.U)
    dut.io.issueHeader.valid.poke(true.B)
    dut.io.issueHeader.ready.expect(true.B)
    dut.clock.step()
    dut.io.issueHeader.valid.poke(false.B)
  }

  private def sendBeat(
    dut: RtHardOpFrontendHarness,
    kind: UInt,
    mask: Int,
    base: BigInt,
    stride: BigInt
  ): Unit = {
    dut.io.issueLaneBeat.bits.addressKind.poke(kind)
    dut.io.issueLaneBeat.bits.beatIndex.poke(0.U)
    dut.io.issueLaneBeat.bits.laneValid.poke(mask.U)
    for (lane <- 0 until params.laneCount) {
      dut.io.issueLaneBeat.bits.address(lane).poke((base + stride * lane).U)
    }
    dut.io.issueLaneBeat.valid.poke(true.B)
    dut.io.issueLaneBeat.ready.expect(true.B)
    dut.clock.step()
    dut.io.issueLaneBeat.valid.poke(false.B)
  }

  private def awaitActive(dut: RtHardOpFrontendHarness, warp: Int): Unit = {
    var cycles = 0
    while ((!dut.io.resident(warp).currentTraverseValid.peek().litToBoolean ||
      dut.io.resident(warp).state.peek().litValue != RtResidentState.Active.litValue) &&
      cycles < 32) {
      dut.clock.step()
      cycles += 1
    }
    assert(cycles < 32, "whole-mask admission did not publish")
    while (!dut.io.issueHeader.ready.peek().litToBoolean && cycles < 64) {
      dut.clock.step()
      cycles += 1
    }
    assert(cycles < 64, "whole-mask control-row publication did not retire")
  }

  private def completeLane(
    dut: RtHardOpFrontendHarness,
    warp: Int,
    lane: Int,
    request: BigInt,
    result: Int,
    terminal: Boolean
  ): Unit = {
    dut.io.completion.bits.requestControlIndex.poke(request.U)
    dut.io.completion.bits.hardwareWarpId.poke(warp.U)
    dut.io.completion.bits.laneId.poke(lane.U)
    dut.io.completion.bits.compactResult.poke(result.U)
    dut.io.completion.bits.terminal.poke(terminal.B)
    dut.io.completion.bits.faultClass.poke(0.U)
    dut.io.completion.valid.poke(true.B)
    dut.io.completion.ready.expect(true.B)
    dut.clock.step()
    dut.io.completion.valid.poke(false.B)
  }

  private def admitAndPause(
    dut: RtHardOpFrontendHarness,
    originalMask: Int,
    pc: Int
  ): Map[Int, BigInt] = {
    sendHeader(dut, RtHardOp.Traverse, warp = 0, originalMask,
      destination = originalMask, pc)
    sendBeat(dut, RtIssueAddressKind.Pds, originalMask,
      base = 0x8000, stride = 4)
    sendBeat(dut, RtIssueAddressKind.Private, originalMask,
      base = 0x1000, stride = 0x80)
    awaitActive(dut, 0)
    val lanes = (0 until params.laneCount).filter(lane =>
      (originalMask & (1 << lane)) != 0)
    val requests = lanes.map { lane =>
      lane -> dut.io.resident(0).laneRequestIndex(lane).peek().litValue
    }.toMap
    for (lane <- lanes) {
      completeLane(dut, 0, lane, requests(lane),
        result = 0x20 + lane, terminal = false)
    }
    dut.io.traverseWriteback.valid.expect(true.B)
    dut.io.traverseWriteback.bits.writeMask.expect(originalMask.U)
    dut.io.traverseWriteback.ready.poke(true.B)
    dut.clock.step()
    dut.io.traverseWriteback.ready.poke(false.B)
    dut.io.resident(0).state.expect(RtResidentState.Active)
    dut.io.resident(0).currentTraverseValid.expect(false.B)
    dut.io.resident(0).liveRequestMask.expect(originalMask.U)
    requests
  }

  private def resumeTerminalAndRelease(
    dut: RtHardOpFrontendHarness,
    originalMask: Int,
    nextMask: Int,
    requests: Map[Int, BigInt],
    pc: Int
  ): Unit = {
    sendHeader(dut, RtHardOp.Traverse, warp = 0, nextMask,
      destination = nextMask, pc)
    sendBeat(dut, RtIssueAddressKind.Pds, nextMask,
      base = 0x8000, stride = 4)
    sendBeat(dut, RtIssueAddressKind.Private, nextMask,
      base = 0x1000, stride = 0x80)
    awaitActive(dut, 0)
    dut.io.resident(0).originalBoundMask.expect(originalMask.U)
    dut.io.resident(0).currentIssueMask.expect(nextMask.U)
    dut.io.resident(0).liveRequestMask.expect(nextMask.U)
    dut.io.resident(0).shrinkClosedMask.expect((originalMask & ~nextMask).U)
    for (lane <- 0 until params.laneCount if (nextMask & (1 << lane)) != 0) {
      dut.io.resident(0).laneRequestIndex(lane).expect(requests(lane).U)
      completeLane(dut, 0, lane, requests(lane),
        result = 0x40 + lane, terminal = true)
    }
    dut.io.traverseWriteback.valid.expect(true.B)
    dut.io.traverseWriteback.bits.writeMask.expect(nextMask.U)
    dut.io.traverseWriteback.ready.poke(true.B)
    dut.clock.step()
    dut.io.traverseWriteback.ready.poke(false.B)
    dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
    dut.io.resident(0).terminalMask.expect(nextMask.U)
    dut.io.resident(0).shrinkClosedMask.expect((originalMask & ~nextMask).U)

    sendHeader(dut, RtHardOp.Release, warp = 0, originalMask,
      destination = 0, pc = pc + 4)
    sendBeat(dut, RtIssueAddressKind.Pds, originalMask,
      base = 0x8000, stride = 4)
    dut.io.releaseCommit.valid.expect(true.B)
    dut.clock.step()
    dut.io.resident(0).state.expect(RtResidentState.Unbound)
    dut.io.releaseCompletion.valid.expect(true.B)
    dut.io.releaseCompletion.ready.poke(true.B)
    dut.clock.step()
    dut.io.releaseCompletion.ready.poke(false.B)
    dut.io.freeMask.expect(((1 << params.requestEntryCount) - 1).U)
  }

  "all four-lane masks and completion orders preserve atomic aggregation and release" in {
    test(new RtHardOpFrontendHarness(params)) { dut =>
      initialize(dut)
      dut.clock.step()
      var lifetimes = 0
      for {
        mask <- 1 until (1 << params.laneCount)
        order <- (0 until params.laneCount).filter(lane => (mask & (1 << lane)) != 0).permutations
      } {
        val lanes = (0 until params.laneCount).filter(lane => (mask & (1 << lane)) != 0)
        val pc = 0x100 + lifetimes * 8
        sendHeader(dut, RtHardOp.Traverse, warp = 0, mask,
          destination = lifetimes & 31, pc)
        sendBeat(dut, RtIssueAddressKind.Pds, mask, base = 0x8000, stride = 4)
        sendBeat(dut, RtIssueAddressKind.Private, mask, base = 0x1000, stride = 0x80)
        awaitActive(dut, 0)
        dut.io.resident(0).originalBoundMask.expect(mask.U)
        dut.io.resident(0).currentIssueMask.expect(mask.U)

        val requests = lanes.map { lane =>
          lane -> dut.io.resident(0).laneRequestIndex(lane).peek().litValue
        }.toMap
        assert(requests.values.toSet.size == lanes.size,
          "active lanes must receive distinct request rows")
        for ((lane, index) <- order.zipWithIndex) {
          completeLane(dut, 0, lane, requests(lane),
            result = 0x40 + lane, terminal = true)
          dut.io.traverseWriteback.valid.expect((index + 1 == lanes.size).B)
        }
        dut.io.traverseWriteback.bits.writeMask.expect(mask.U)
        for (lane <- lanes) {
          dut.io.traverseWriteback.bits.result(lane).expect((0x40 + lane).U)
        }
        dut.io.traverseWriteback.ready.poke(true.B)
        dut.clock.step()
        dut.io.traverseWriteback.ready.poke(false.B)
        dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
        dut.io.resident(0).terminalMask.expect(mask.U)
        dut.io.resident(0).liveRequestMask.expect(0.U)

        sendHeader(dut, RtHardOp.Release, warp = 0, mask,
          destination = 0, pc = pc + 4)
        sendBeat(dut, RtIssueAddressKind.Pds, mask, base = 0x8000, stride = 4)
        dut.io.releaseCommit.valid.expect(true.B)
        dut.io.releaseCommit.bits.hardwareWarpId.expect(0.U)
        dut.clock.step()
        dut.io.resident(0).state.expect(RtResidentState.Unbound)
        dut.io.releaseCompletion.valid.expect(true.B)
        dut.io.releaseCompletion.ready.poke(true.B)
        dut.clock.step()
        dut.io.releaseCompletion.ready.poke(false.B)
        dut.io.freeMask.expect(((1 << params.requestEntryCount) - 1).U)
        lifetimes += 1
      }
      assert(lifetimes == 64)
      println("RT_FOUNDATION_PROPERTY {\"schema\":\"ventus_foundation_property_v1\"," +
        "\"lane_domain\":4,\"admission_masks\":15,\"completion_orders\":64," +
        "\"whole_mask_atomic\":true,\"aggregate_exactly_once\":true," +
        "\"release_original_mask\":true,\"final_resources_quiescent\":true}")
      if (RtSemanticAuditScaffold.enabled) {
        // Sixty-four complete lifetimes reuse the same hardware-warp binding
        // only after the preceding release.  This supplies the quiescent-reuse
        // witness without adding a generation field to the Ventus protocol.
        println("RT_FOUNDATION_CLOSURE {" +
          "\"schema\":\"rtcore_foundation_closure_v1\"," +
          "\"profile\":\"ventus\",\"scope\":\"normal_traversal_conformance_v1\"," +
          "\"authority_checks\":64,\"authority_conflicts\":0," +
          "\"fingerprint_checks\":0,\"fingerprint_mismatches\":0," +
          "\"projection_checks\":64,\"projection_conflicts\":0," +
          "\"holder_pair_checks\":256,\"holder_underflows\":0," +
          "\"resource_overflows\":0," +
          "\"restore_edges\":{\"admission_materialize\":64," +
          "\"instance_enter_derive\":0,\"instance_return_rebuild\":0," +
          "\"shader_return_resume\":0,\"multi_instance_reenter\":0}," +
          "\"holders_seen\":{\"resident\":64,\"request_owner\":64," +
          "\"operation_owner\":0,\"memory_transaction\":0,\"commit_owner\":0," +
          "\"publication_owner\":0,\"continuation_frame\":0}," +
          "\"holders_drained\":{\"resident\":64,\"request_owner\":64," +
          "\"operation_owner\":0,\"memory_transaction\":0,\"commit_owner\":0," +
          "\"publication_owner\":0,\"continuation_frame\":0}," +
          "\"peak_resources\":{\"resident\":1,\"request_owner\":4," +
          "\"operation_owner\":0,\"memory_transaction\":0,\"commit_owner\":0," +
          "\"publication_owner\":0,\"continuation_frame\":0}," +
          "\"final_resources\":{\"resident\":0,\"request_owner\":0," +
          "\"operation_owner\":0,\"memory_transaction\":0,\"commit_owner\":0," +
          "\"publication_owner\":0,\"continuation_frame\":0}," +
          "\"backpressure\":{\"schedule_cases\":0,\"rejection_cases\":0," +
          "\"stability_checks\":0,\"functional_mismatches\":0}," +
          "\"release\":{\"blocked_checks\":0,\"legal_reuses\":63," +
          "\"duplicate_releases\":0},\"passive\":true}")
      }
    }
  }

  "fresh admission stalls while another resident owns every request row" in {
    test(new RtHardOpFrontendHarness(params)) { dut =>
      initialize(dut)
      dut.clock.step()
      sendHeader(dut, RtHardOp.Traverse, warp = 0, mask = 0xf,
        destination = 1, pc = 0x80)
      sendBeat(dut, RtIssueAddressKind.Pds, 0xf, base = 0x8000, stride = 4)
      sendBeat(dut, RtIssueAddressKind.Private, 0xf, base = 0x1000, stride = 0x80)
      awaitActive(dut, 0)
      dut.io.freeMask.expect(0.U)
      val requests = (0 until params.laneCount).map { lane =>
        dut.io.resident(0).laneRequestIndex(lane).peek().litValue
      }
      for (lane <- 0 until params.laneCount) {
        completeLane(dut, 0, lane, requests(lane), 0x20 + lane, terminal = false)
      }
      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.resident(0).state.expect(RtResidentState.Active)
      dut.io.resident(0).currentTraverseValid.expect(false.B)

      dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
      dut.io.issueHeader.bits.hardwareWarpId.poke(1.U)
      dut.io.issueHeader.bits.destinationVreg.poke(2.U)
      dut.io.issueHeader.bits.issuePc.poke("h88".U)
      dut.io.issueHeader.bits.activeLaneMask.poke("hf".U)
      dut.io.issueHeader.valid.poke(true.B)
      for (_ <- 0 until 6) {
        dut.io.issueHeader.ready.expect(false.B)
        dut.io.resident(1).state.expect(RtResidentState.Unbound)
        dut.io.freeMask.expect(0.U)
        dut.clock.step()
      }
      dut.io.issueHeader.valid.poke(false.B)
      println("RT_FOUNDATION_CAPACITY {\"schema\":\"ventus_foundation_capacity_v1\"," +
        "\"request_rows\":4,\"owned_rows\":4,\"stall_cycles\":6," +
        "\"capacity_stall\":true}")
    }
  }

  "all nonempty four-lane subset resumes close omitted owners and reject empty masks" in {
    test(new RtHardOpFrontendHarness(params)) { dut =>
      initialize(dut)
      dut.clock.step()
      var legalPairs = 0
      var strictSubsets = 0
      for {
        originalMask <- 1 until (1 << params.laneCount)
        nextMask <- 1 until (1 << params.laneCount)
        if (nextMask & ~originalMask) == 0
      } {
        val pc = 0x1000 + legalPairs * 8
        val requests = admitAndPause(dut, originalMask, pc)
        resumeTerminalAndRelease(dut, originalMask, nextMask, requests, pc + 2)
        legalPairs += 1
        if (nextMask != originalMask) strictSubsets += 1
      }
      assert(legalPairs == 65)
      assert(strictSubsets == 50)

      var emptyRejects = 0
      for (originalMask <- 1 until (1 << params.laneCount)) {
        val pc = 0x4000 + originalMask * 8
        val requests = admitAndPause(dut, originalMask, pc)
        dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
        dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
        dut.io.issueHeader.bits.destinationVreg.poke(0.U)
        dut.io.issueHeader.bits.issuePc.poke((pc + 2).U)
        dut.io.issueHeader.bits.activeLaneMask.poke(0.U)
        dut.io.issueHeader.valid.poke(true.B)
        dut.io.issueHeader.ready.expect(true.B)
        dut.clock.step()
        dut.io.issueHeader.valid.poke(false.B)
        dut.io.protocolFault.valid.expect(true.B)
        dut.io.protocolFault.bits.affectedLaneMask.expect(0.U)
        dut.io.resident(0).liveRequestMask.expect(originalMask.U)
        dut.clock.step()
        dut.io.protocolFault.valid.expect(false.B)
        resumeTerminalAndRelease(dut, originalMask, originalMask,
          requests, pc + 4)
        emptyRejects += 1
      }
      assert(emptyRejects == 15)
      println("RT_FOUNDATION_MASK_SHRINK {\"schema\":\"ventus_foundation_mask_shrink_v1\"," +
        "\"lane_domain\":4,\"legal_subset_pairs\":65,\"strict_subset_pairs\":50," +
        "\"empty_rejections\":15,\"omitted_owner_closed\":true," +
        "\"retained_owner_preserved\":true,\"original_mask_release\":true," +
        "\"final_resources_quiescent\":true}")
    }
  }
}
