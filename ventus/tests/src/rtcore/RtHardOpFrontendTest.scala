/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chisel3.util.{Decoupled, Valid}
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtHardOpFrontendHarness(params: RtCoreParams) extends Module {
  private val storeParams = RtRequestControlStoreParams(
    params.requestEntryCount,
    readPortCount = 3,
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
    val completion = Flipped(Decoupled(new RtLaneCompletion(params)))
    val traverseWriteback = Decoupled(new RtTraverseWriteback(params))
    val releaseCompletion = Decoupled(new RtReleaseCompletion(params))
    val releaseCommit = Valid(new RtReleaseCompletion(params))
    val protocolFault = Decoupled(new RtProtocolFault(params.widths))
    val resumeRequest = Decoupled(new RtResumeRequest(params))
    val resident = Output(Vec(params.warpCount, new RtResidentWarpRecord(params)))
    val traverseIssueEligible = Output(UInt(params.warpCount.W))
    val releaseIssueEligible = Output(UInt(params.warpCount.W))
    val readyMask = Output(Vec(4, UInt(params.requestEntryCount.W)))
    val freeMask = Output(UInt(params.requestEntryCount.W))
    val debugControlReadIndex = Input(UInt(params.widths.requestIndexBits.W))
    val debugControlRead = Output(new RtRequestControlEntry(params.widths))
  })

  private val frontend = Module(new RtHardOpFrontend(params))
  private val store = Module(new RtRequestControlStore(storeParams))

  frontend.io.issueHeader <> io.issueHeader
  frontend.io.issueLaneBeat <> io.issueLaneBeat
  frontend.io.fenceReady := io.fenceReady
  frontend.io.placementValid := io.placementValid
  frontend.io.privateRegionBase := io.privateRegionBase
  frontend.io.privateRegionLimit := io.privateRegionLimit
  frontend.io.freeMask := store.io.freeMask
  frontend.io.controlRead := store.io.controlRead(0)
  store.io.readIndex(0) := frontend.io.controlReadIndex
  store.io.readIndex(1) := io.debugControlReadIndex
  store.io.readIndex(2) := io.completion.bits.requestControlIndex
  io.debugControlRead := store.io.controlRead(1)
  frontend.io.controlWrite.ready := true.B
  store.io.write.valid := frontend.io.controlWrite.valid
  store.io.write.bits := frontend.io.controlWrite.bits
  for (bank <- 0 until params.bankCount) {
    store.io.bankWrite(bank).valid := false.B
    store.io.bankWrite(bank).bits := 0.U.asTypeOf(store.io.bankWrite(bank).bits)
    when(io.completion.fire &&
      io.completion.bits.requestControlIndex % params.bankCount.U === bank.U) {
      store.io.bankWrite(bank).valid := true.B
      store.io.bankWrite(bank).bits.requestControlIndex :=
        io.completion.bits.requestControlIndex
      store.io.bankWrite(bank).bits.control := store.io.controlRead(2)
      store.io.bankWrite(bank).bits.control.phase := Mux(
        io.completion.bits.terminal,
        RtRequestPhase.Free,
        RtRequestPhase.PausedForSoftware)
    }
  }

  frontend.io.completion <> io.completion
  io.traverseWriteback <> frontend.io.traverseWriteback
  io.releaseCompletion <> frontend.io.releaseCompletion
  io.releaseCommit := frontend.io.releaseCommit
  io.protocolFault <> frontend.io.protocolFault
  io.resumeRequest <> frontend.io.resumeRequest
  io.resident := frontend.io.resident
  io.traverseIssueEligible := frontend.io.traverseIssueEligible
  io.releaseIssueEligible := frontend.io.releaseIssueEligible
  val readyProjection = Wire(Vec(4, Vec(params.requestEntryCount, Bool())))
  for (target <- 0 until 4; entry <- 0 until params.requestEntryCount) {
    val bank = entry % params.bankCount
    val row = entry / params.bankCount
    readyProjection(target)(entry) := store.io.bankReadyMask(target)(bank)(row)
  }
  for (target <- 0 until 4)
    io.readyMask(target) := readyProjection(target).asUInt
  io.freeMask := store.io.freeMask
}

class RtHardOpFrontendTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(
    requestEntryCount = 8,
    warpCount = 2,
    laneCount = 8,
    issueLanesPerBeat = 4,
    bankCount = 4,
    boundaryEntryCount = 2,
    forwardSlotCount = 2
  )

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
    for (lane <- 0 until params.issueLanesPerBeat) {
      dut.io.issueLaneBeat.bits.address(lane).poke(0.U)
    }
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
    dut.io.protocolFault.ready.poke(false.B)
    dut.io.resumeRequest.ready.poke(true.B)
    dut.io.debugControlReadIndex.poke(0.U)
  }

  private def sendHeader(
    dut: RtHardOpFrontendHarness,
    operation: UInt,
    mask: Int,
    destination: Int,
    pc: Int
  ): Unit = {
    dut.io.issueHeader.bits.operation.poke(operation)
    dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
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
    laneValid: Int,
    addresses: Seq[BigInt]
  ): Unit = {
    dut.io.issueLaneBeat.bits.addressKind.poke(kind)
    dut.io.issueLaneBeat.bits.beatIndex.poke(0.U)
    dut.io.issueLaneBeat.bits.laneValid.poke(laneValid.U)
    addresses.zipWithIndex.foreach { case (address, lane) =>
      dut.io.issueLaneBeat.bits.address(lane).poke(address.U)
    }
    dut.io.issueLaneBeat.valid.poke(true.B)
    dut.io.issueLaneBeat.ready.expect(true.B)
    dut.clock.step()
    dut.io.issueLaneBeat.valid.poke(false.B)
  }

  private def completeLane(
    dut: RtHardOpFrontendHarness,
    lane: Int,
    requestIndex: BigInt,
    result: BigInt,
    terminal: Boolean
  ): Unit = {
    dut.io.completion.bits.requestControlIndex.poke(requestIndex.U)
    dut.io.completion.bits.hardwareWarpId.poke(0.U)
    dut.io.completion.bits.laneId.poke(lane.U)
    dut.io.completion.bits.compactResult.poke(result.U)
    dut.io.completion.bits.terminal.poke(terminal.B)
    dut.io.completion.bits.faultClass.poke(0.U)
    dut.io.completion.valid.poke(true.B)
    dut.io.completion.ready.expect(true.B)
    dut.clock.step()
    dut.io.completion.valid.poke(false.B)
  }

  "dual-source beats remain hidden until a whole-mask admission is published" in {
    test(new RtHardOpFrontendHarness(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      sendHeader(dut, RtHardOp.Traverse, mask = 0x05, destination = 9, pc = 0x80)
      sendBeat(dut, RtIssueAddressKind.Pds, 0x05,
        Seq(0x8000, 0, 0x8300, 0).map(BigInt(_)))
      dut.io.readyMask(RtTarget.FrontierControlValue).expect(0.U)
      sendBeat(dut, RtIssueAddressKind.Private, 0x05,
        Seq(0x1000, 0, 0x1100, 0).map(BigInt(_)))

      dut.io.readyMask(RtTarget.FrontierControlValue).expect(0.U)
      dut.clock.step(4)
      val request0 = dut.io.resident(0).laneRequestIndex(0).peek().litValue
      val request2 = dut.io.resident(0).laneRequestIndex(2).peek().litValue
      assert(request0 != request2)
      val expectedReady = (BigInt(1) << request0.toInt) | (BigInt(1) << request2.toInt)
      dut.io.readyMask(RtTarget.FrontierControlValue).expect(expectedReady.U)
      dut.io.resident(0).state.expect(RtResidentState.Active)
      dut.io.resident(0).currentTraverseValid.expect(true.B)
      dut.io.resident(0).softwarePdsAddress(0).expect("h8000".U)
      dut.io.resident(0).softwarePdsAddress(2).expect("h8300".U)

      completeLane(dut, lane = 0, request0, result = 0x11, terminal = true)
      dut.io.traverseWriteback.valid.expect(false.B)
      completeLane(dut, lane = 2, request2, result = 0x22, terminal = true)
      dut.io.traverseWriteback.valid.expect(true.B)
      dut.io.traverseWriteback.bits.destinationVreg.expect(9.U)
      dut.io.traverseWriteback.bits.writeMask.expect("h05".U)
      dut.io.traverseWriteback.bits.result(0).expect("h11".U)
      dut.io.traverseWriteback.bits.result(2).expect("h22".U)

      dut.clock.step(2)
      dut.io.traverseWriteback.valid.expect(true.B)
      dut.io.traverseWriteback.bits.result(2).expect("h22".U)
      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).currentTraverseValid.expect(false.B)

      sendHeader(dut, RtHardOp.Release, mask = 0x05, destination = 0, pc = 0x84)
      sendBeat(dut, RtIssueAddressKind.Pds, 0x05,
        Seq(0x8000, 0, 0x8300, 0).map(BigInt(_)))

      // The same warp cannot start a fresh traversal before validate+unbind.
      dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(10.U)
      dut.io.issueHeader.bits.issuePc.poke("h88".U)
      dut.io.issueHeader.bits.activeLaneMask.poke("h05".U)
      dut.io.issueHeader.ready.expect(false.B)
      dut.io.releaseCommit.valid.expect(true.B)
      dut.io.releaseCommit.bits.hardwareWarpId.expect(0.U)
      dut.io.releaseCommit.bits.issuePc.expect("h84".U)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.clock.step()
      dut.io.releaseCommit.valid.expect(false.B)
      dut.io.releaseCompletion.valid.expect(true.B)
      dut.io.releaseCompletion.bits.issuePc.expect("h84".U)
      dut.io.resident(0).state.expect(RtResidentState.Unbound)
      dut.clock.step(2)
      dut.io.releaseCompletion.valid.expect(true.B)
      dut.io.releaseCommit.valid.expect(false.B)
      dut.io.resident(0).state.expect(RtResidentState.Unbound)

      // Post-commit notification backpressure cannot delay fresh admission.
      dut.io.issueHeader.ready.expect(true.B)

      dut.io.releaseCompletion.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.Unbound)

      println("RT_SEMANTIC_MULTILANE {\"schema\":\"ventus_native_multilane_v1\"," +
        "\"case\":\"frontend_full_mask_terminal_aggregate\"," +
        "\"component\":\"RtHardOpFrontend\",\"original_mask\":5," +
        "\"lane_ids\":[0,2],\"lane_results\":[17,34]," +
        "\"partial_completion_blocked\":true,\"aggregate_count\":1," +
        "\"aggregate_mask\":5,\"terminal_mask\":5,\"live_mask\":0," +
        "\"release_mask\":5,\"release_commit_before_notify\":true}")
    }
  }

  "release with the wrong PDS binding preserves resident authority" in {
    test(new RtHardOpFrontendHarness(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      sendHeader(dut, RtHardOp.Traverse, mask = 0x01, destination = 3, pc = 0x90)
      sendBeat(dut, RtIssueAddressKind.Pds, 0x01,
        Seq(0x8000, 0, 0, 0).map(BigInt(_)))
      sendBeat(dut, RtIssueAddressKind.Private, 0x01,
        Seq(0x1000, 0, 0, 0).map(BigInt(_)))
      dut.clock.step(2)
      val request = dut.io.resident(0).laneRequestIndex(0).peek().litValue

      completeLane(dut, lane = 0, request, result = 0x33, terminal = true)
      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)

      sendHeader(dut, RtHardOp.Release, mask = 0x01, destination = 0, pc = 0x94)
      sendBeat(dut, RtIssueAddressKind.Pds, 0x01,
        Seq(0x8004, 0, 0, 0).map(BigInt(_)))
      dut.io.releaseCommit.valid.expect(false.B)
      dut.clock.step()

      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.cause.expect("h06".U)
      dut.io.releaseCompletion.valid.expect(false.B)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).originalBoundMask.expect("h01".U)
      dut.io.resident(0).softwarePdsAddress(0).expect("h8000".U)
    }
  }

  "released request and private locators are rebound without stale state" in {
    test(new RtHardOpFrontendHarness(params)) { dut =>
      initialize(dut)
      dut.io.traverseWriteback.ready.poke(true.B)
      dut.io.releaseCompletion.ready.poke(true.B)
      dut.clock.step()

      val observedRequests = scala.collection.mutable.ArrayBuffer.empty[BigInt]
      val observedResults = scala.collection.mutable.ArrayBuffer.empty[BigInt]
      for (iteration <- 0 to params.requestEntryCount) {
        val pds = BigInt(0x9000 + iteration * 0x100)
        val privateAddress = BigInt(0x1100 + iteration * 0x100)
        val result = BigInt(0x40 + iteration)
        sendHeader(dut, RtHardOp.Traverse, mask = 0x01,
          destination = 1 + iteration, pc = 0x100 + iteration * 8)
        sendBeat(dut, RtIssueAddressKind.Pds, 0x01,
          Seq(pds, 0, 0, 0))
        sendBeat(dut, RtIssueAddressKind.Private, 0x01,
          Seq(privateAddress, 0, 0, 0))
        dut.clock.step(4)

        val request = dut.io.resident(0).laneRequestIndex(0).peek().litValue
        observedRequests += request
        dut.io.resident(0).softwarePdsAddress(0).expect(pds.U)
        dut.io.debugControlReadIndex.poke(request.U)
        dut.io.debugControlRead.hardwareWarpId.expect(0.U)
        dut.io.debugControlRead.laneId.expect(0.U)
        dut.io.debugControlRead.privateSlotAddress.expect(privateAddress.U)
        completeLane(dut, lane = 0, request, result, terminal = true)
        dut.io.traverseWriteback.valid.expect(true.B)
        dut.io.traverseWriteback.bits.result(0).expect(result.U)
        observedResults += dut.io.traverseWriteback.bits.result(0).peek().litValue
        dut.clock.step()
        dut.io.resident(0).state.expect(RtResidentState.TerminalResident)

        sendHeader(dut, RtHardOp.Release, mask = 0x01,
          destination = 0, pc = 0x104 + iteration * 8)
        sendBeat(dut, RtIssueAddressKind.Pds, 0x01,
          Seq(pds, 0, 0, 0))
        dut.io.releaseCommit.valid.expect(true.B)
        dut.io.releaseCommit.bits.hardwareWarpId.expect(0.U)
        dut.clock.step()
        dut.io.resident(0).state.expect(RtResidentState.Unbound)
        dut.io.releaseCompletion.valid.expect(true.B)
        dut.clock.step()
      }

      assert(observedRequests.distinct.size == 1)
      assert(observedRequests.last == observedRequests.head)
      assert(observedResults == (0 to params.requestEntryCount).map(i => BigInt(0x40 + i)))
      dut.io.freeMask.expect("hff".U)
      dut.io.resident(0).state.expect(RtResidentState.Unbound)

      println("RT_SEMANTIC_REUSE {\"schema\":\"ventus_native_reuse_v1\"," +
        "\"case\":\"request_private_locator_reuse\",\"iterations\":9," +
        "\"request_slot_reused\":true,\"private_locator_rebound\":true," +
        "\"result_isolation\":true,\"release_before_reuse\":true," +
        "\"free_mask_final\":255,\"resident_unbound_final\":true}")
    }
  }

  "duplicate or malformed address beats fail closed without publishing a request" in {
    test(new RtHardOpFrontendHarness(params)) { dut =>
      initialize(dut)
      dut.clock.step()
      sendHeader(dut, RtHardOp.Traverse, mask = 0x03, destination = 1, pc = 0x40)

      dut.io.issueLaneBeat.bits.addressKind.poke(RtIssueAddressKind.Pds)
      dut.io.issueLaneBeat.bits.beatIndex.poke(0.U)
      dut.io.issueLaneBeat.bits.laneValid.poke("h01".U)
      for (lane <- 0 until params.issueLanesPerBeat) {
        dut.io.issueLaneBeat.bits.address(lane).poke((0x8000 + lane * 4).U)
      }
      dut.io.issueLaneBeat.valid.poke(true.B)
      dut.clock.step()
      dut.io.issueLaneBeat.valid.poke(false.B)

      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.cause.expect("h01".U)
      dut.io.readyMask(RtTarget.FrontierControlValue).expect(0.U)
      dut.io.freeMask.expect("hff".U)
      dut.io.resident(0).state.expect(RtResidentState.Unbound)
    }
  }
}
