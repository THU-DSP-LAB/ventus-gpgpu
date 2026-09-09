package play.rtcore

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtRequestOwnedCompletionHarness extends Module {
  val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 4, issueLanesPerBeat = 4, commitEntryCount = 2, boundaryEntryCount = 2)
  val memoryParams = RtMemoryUnitParams(params, 4, 2)
  val io = IO(new Bundle {
    val header = Flipped(Decoupled(new RtHardOpIssueHeader(params)))
    val beat = Flipped(Decoupled(new RtHardOpIssueLaneBeat(params)))
    val writeback = Decoupled(new RtTraverseWriteback(params))
    val release = Decoupled(new RtReleaseCompletion(params))
    val fault = Output(Bool())
    val resident = Output(Vec(2, new RtResidentWarpRecord(params)))
    val releaseEligible = Output(UInt(2.W))
    val memoryRequest = Decoupled(new RtMemoryBackendRequest(memoryParams))
    val memoryResponse = Flipped(Decoupled(new RtMemoryBackendResponse(memoryParams)))
    val outstanding = Output(UInt(4.W))
  })
  val core = Module(new RtProductionCore(params,
    Some(RtTargetSchedulerSetParams(params, 1, 1, 1, 2)), 2))
  val memory = Module(new RtMemoryUnit(memoryParams))
  core.io.issueHeader <> io.header
  core.io.issueLaneBeat <> io.beat
  core.io.fenceReady.foreach(_ := true.B)
  core.io.placementValid.foreach(_ := true.B)
  core.io.privateRegionBase.foreach(_ := "h1000".U)
  core.io.privateRegionLimit.foreach(_ := "h2000".U)
  io.writeback <> core.io.traverseWriteback
  io.release <> core.io.releaseCompletion
  io.resident := core.io.resident
  io.releaseEligible := core.io.releaseIssueEligible
  core.io.protocolFault.ready := false.B
  memory.io.protocolFault.ready := false.B
  io.fault := core.io.protocolFault.valid || memory.io.protocolFault.valid
  memory.io.logicalRequest <> core.io.memoryRequest
  core.io.memoryResponse <> memory.io.logicalResponse
  io.memoryRequest <> memory.io.backendRequest
  memory.io.backendResponse <> io.memoryResponse
  io.outstanding := memory.io.outstandingMask
}

class RtRequestOwnedCompletionTest extends AnyFreeSpec with ChiselScalatestTester {
  "warp A terminals and releases while warp B retains an accepted memory owner" in {
    test(new RtRequestOwnedCompletionHarness).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      import RtMemoryTestInputs.zero
      dut.io.header.valid.poke(false.B)
      zero(dut.io.header.bits)
      dut.io.beat.valid.poke(false.B)
      zero(dut.io.beat.bits)
      dut.io.writeback.ready.poke(false.B)
      dut.io.release.ready.poke(true.B)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.io.memoryResponse.valid.poke(false.B)
      zero(dut.io.memoryResponse.bits)
      def waitFor(signal: Bool, limit: Int = 1500): Unit = {
        var n = 0
        while (!signal.peek().litToBoolean && n < limit) {
          dut.io.fault.expect(false.B)
          dut.clock.step()
          n += 1
        }
        assert(n < limit)
      }
      def packet(warp: Int, release: Boolean): Unit = {
        dut.io.header.bits.hardwareWarpId.poke(warp.U)
        dut.io.header.bits.operation.poke(if (release) RtHardOp.Release else RtHardOp.Traverse)
        dut.io.header.bits.destinationVreg.poke((3 + warp).U)
        dut.io.header.bits.issuePc.poke((0x100 + warp * 16 + (if (release) 4 else 0)).U)
        dut.io.header.bits.activeLaneMask.poke(1.U)
        dut.io.header.valid.poke(true.B)
        waitFor(dut.io.header.ready)
        dut.clock.step()
        dut.io.header.valid.poke(false.B)
        for (kind <- 0 until (if (release) 1 else 2)) {
          dut.io.beat.bits.addressKind.poke(kind.U)
          dut.io.beat.bits.beatIndex.poke(0.U)
          dut.io.beat.bits.laneValid.poke(1.U)
          dut.io.beat.bits.address(0).poke(
            (if (kind == 0) 0x2000 + warp * 0x200 else 0x1000 + warp * 128).U)
          dut.io.beat.valid.poke(true.B)
          waitFor(dut.io.beat.ready)
          dut.clock.step()
          dut.io.beat.valid.poke(false.B)
        }
      }
      var ray = BigInt(0x81) | (BigInt("41200000", 16) << (0x34 * 8)) |
        (BigInt("80000000", 16) << (0x58 * 8))
      for (axis <- 0 until 3) ray |= BigInt("3f800000", 16) << ((0x4c + axis * 4) * 8)
      var emptyBox = BigInt("ffffffffffffffffffffffffffffffff", 16)
      emptyBox |= BigInt("ffffffff", 16) << (0x70 * 8)
      emptyBox |= BigInt(255) << (0x74 * 8)
      emptyBox |= BigInt(1) << (0x75 * 8)
      def respond(id: BigInt, data: BigInt): Unit = {
        dut.io.memoryResponse.bits.localTransactionId.poke(id.U)
        dut.io.memoryResponse.bits.data.poke(data.U)
        dut.io.memoryResponse.bits.accessFault.poke(false.B)
        dut.io.memoryResponse.valid.poke(true.B)
        waitFor(dut.io.memoryResponse.ready)
        dut.clock.step()
        dut.io.memoryResponse.valid.poke(false.B)
      }
      def accept(): (BigInt, BigInt, Boolean) = {
        waitFor(dut.io.memoryRequest.valid)
        val id = dut.io.memoryRequest.bits.localTransactionId.peek().litValue
        val address = dut.io.memoryRequest.bits.blockAddress.peek().litValue
        val write = dut.io.memoryRequest.bits.isWrite.peek().litToBoolean
        dut.io.memoryRequest.ready.poke(true.B)
        dut.clock.step()
        dut.io.memoryRequest.ready.poke(false.B)
        (id, address, write)
      }
      def finish(warp: Int): Unit = {
        var n = 0
        while (!dut.io.writeback.valid.peek().litToBoolean && n < 1500) {
          if (dut.io.memoryRequest.valid.peek().litToBoolean) {
            val (id, address, write) = accept()
            assert(!write, "empty Box4 miss does not need persistent writes")
            respond(id, if (address < BigInt("80000000", 16)) ray else emptyBox)
          } else dut.clock.step()
          dut.io.fault.expect(false.B)
          n += 1
        }
        assert(n < 1500)
        dut.io.writeback.bits.hardwareWarpId.expect(warp.U)
        dut.io.writeback.bits.result(0).expect(RtCompactResult(RtCompactResult.MissReason))
        dut.io.writeback.ready.poke(true.B)
        dut.clock.step()
        dut.io.writeback.ready.poke(false.B)
        dut.io.resident(warp).state.expect(RtResidentState.TerminalResident)
      }
      dut.clock.step()
      packet(1, release = false)
      val (blockedId, blockedAddress, _) = accept()
      assert(blockedAddress == 0x1080)
      packet(0, release = false)
      finish(0)
      dut.io.outstanding.expect((BigInt(1) << blockedId.toInt).U)
      dut.io.resident(1).state.expect(RtResidentState.Active)
      dut.io.resident(1).currentTraverseValid.expect(true.B)
      dut.io.releaseEligible.expect(1.U)
      packet(0, release = true)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.Unbound)
      dut.io.outstanding.expect((BigInt(1) << blockedId.toInt).U)
      dut.io.resident(1).liveRequestMask.expect(1.U)
      respond(blockedId, ray)
      finish(1)
      packet(1, release = true)
      dut.clock.step()
      dut.io.resident(1).state.expect(RtResidentState.Unbound)
      dut.io.outstanding.expect(0.U)
      dut.io.fault.expect(false.B)
    }
  }
}
