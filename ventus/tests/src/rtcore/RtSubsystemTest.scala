package play.rtcore

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline._
import rtcore._

/** Frozen pre-extraction wiring compared to the production wrapper each cycle.
  * Neither side bypasses the actual adapter, frontend, compute loop or Memory
  * Unit. Only hierarchy differs; external handshakes must be cycle-identical.
  */
class RtSubsystemEquivalenceHarness extends Module {
  val params = RtCoreParams(requestEntryCount = 8, warpCount = 2, laneCount = 32,
    commitEntryCount = 2, boundaryEntryCount = 2)
  val schedulers = RtTargetSchedulerSetParams(params, 1, 1, 1, 2)
  val profile = RtCoreElaborationProfile("test", params, schedulers)
  val memoryParams = RtMemoryUnitParams(params, 4, 2)
  val candidate = Module(new RtSubsystem(profile, 4, 2))
  val io = IO(chiselTypeOf(candidate.io))
  candidate.io <> io

  private val oldAdapter = Module(new RtShaderCoreAdapter(params))
  private val oldCore = Module(new RtProductionCore(params, Some(schedulers), 2))
  private val oldMemory = Module(new RtMemoryUnit(memoryParams))
  oldAdapter.io.in.valid := io.in.valid
  oldAdapter.io.in.bits := io.in.bits
  oldCore.io.issueHeader <> oldAdapter.io.issueHeader
  oldCore.io.issueLaneBeat <> oldAdapter.io.issueLaneBeat
  oldAdapter.io.traverseWriteback <> oldCore.io.traverseWriteback
  oldAdapter.io.releaseCompletion <> oldCore.io.releaseCompletion
  oldAdapter.io.protocolFault <> oldCore.io.protocolFault
  oldCore.io.fenceReady := io.fenceReady
  oldCore.io.placementValid := io.placementValid
  oldCore.io.privateRegionBase := io.privateRegionBase
  oldCore.io.privateRegionLimit := io.privateRegionLimit
  oldMemory.io.logicalRequest <> oldCore.io.memoryRequest
  oldCore.io.memoryResponse <> oldMemory.io.logicalResponse
  oldMemory.io.backendResponse.valid := io.memoryResponse.valid
  oldMemory.io.backendResponse.bits := io.memoryResponse.bits
  oldMemory.io.backendRequest.ready := io.memoryRequest.ready
  oldMemory.io.protocolFault.ready := io.memoryProtocolFault.ready
  oldAdapter.io.vectorWriteback.ready := io.vectorWriteback.ready
  oldAdapter.io.releaseRetire.ready := io.releaseRetire.ready
  oldAdapter.io.faultToWarp.ready := io.faultToWarp.ready

  private def equalOutput[T <: Data](a: DecoupledIO[T], b: DecoupledIO[T]): Unit = {
    assert(a.valid === b.valid)
    when(a.valid) { assert(a.bits.asUInt === b.bits.asUInt) }
  }
  equalOutput(candidate.io.memoryRequest, oldMemory.io.backendRequest)
  equalOutput(candidate.io.memoryProtocolFault, oldMemory.io.protocolFault)
  equalOutput(candidate.io.vectorWriteback, oldAdapter.io.vectorWriteback)
  equalOutput(candidate.io.releaseRetire, oldAdapter.io.releaseRetire)
  assert(candidate.io.releaseCommit.valid === oldCore.io.releaseCommit.valid)
  when(candidate.io.releaseCommit.valid) {
    assert(candidate.io.releaseCommit.bits.asUInt === oldCore.io.releaseCommit.bits.asUInt)
  }
  equalOutput(candidate.io.faultToWarp, oldAdapter.io.faultToWarp)
  assert(candidate.io.in.ready === oldAdapter.io.in.ready)
  assert(candidate.io.memoryResponse.ready === oldMemory.io.backendResponse.ready)
  assert(candidate.io.packetTransferComplete === oldAdapter.io.packetTransferComplete)
  assert(candidate.io.traverseIssueEligible === oldCore.io.traverseIssueEligible)
  assert(candidate.io.releaseIssueEligible === oldCore.io.releaseIssueEligible)
}

class RtSubsystemTest extends AnyFreeSpec with ChiselScalatestTester {
  private def initialize(dut: RtSubsystemEquivalenceHarness): Unit = {
    import RtMemoryTestInputs.zero
    dut.io.in.valid.poke(false.B)
    zero(dut.io.in.bits)
    dut.io.memoryRequest.ready.poke(false.B)
    dut.io.memoryResponse.valid.poke(false.B)
    zero(dut.io.memoryResponse.bits)
    dut.io.vectorWriteback.ready.poke(false.B)
    dut.io.releaseRetire.ready.poke(false.B)
    dut.io.faultToWarp.ready.poke(false.B)
    dut.io.memoryProtocolFault.ready.poke(false.B)
    for (warp <- 0 until 2) {
      dut.io.fenceReady(warp).poke(true.B)
      dut.io.placementValid(warp).poke(true.B)
      dut.io.privateRegionBase(warp).poke(0x1000.U)
      dut.io.privateRegionLimit(warp).poke(0x2000.U)
    }
    dut.clock.step()
  }

  "production boundary is cycle-identical with two warps, held responses and writeback/release stalls" in {
    test(new RtSubsystemEquivalenceHarness).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      def waitFor(signal: Bool, limit: Int = 2000): Unit = {
        var n = 0
        while (!signal.peek().litToBoolean && n < limit) {
          dut.io.faultToWarp.valid.expect(false.B)
          dut.io.memoryProtocolFault.valid.expect(false.B)
          dut.clock.step()
          n += 1
        }
        assert(n < limit)
      }
      def issue(warp: Int, release: Boolean): Unit = {
        import RtMemoryTestInputs.zero
        zero(dut.io.in.bits)
        dut.io.in.bits.ctrl.rt_cmd.poke(if (release) RtDecodeCmd.Release else RtDecodeCmd.Traverse)
        dut.io.in.bits.ctrl.wid.poke(warp.U)
        dut.io.in.bits.ctrl.reg_idxw.poke((6 + warp).U)
        dut.io.in.bits.ctrl.pc.poke((0x100 + warp * 16 + (if (release) 4 else 0)).U)
        dut.io.in.bits.mask(0).poke(true.B)
        dut.io.in.bits.in1(0).poke((0x1000 + warp * 128).U)
        dut.io.in.bits.in2(0).poke((0x2000 + warp * 512).U)
        dut.io.in.valid.poke(true.B)
        waitFor(dut.io.in.ready)
        dut.clock.step()
        dut.io.in.valid.poke(false.B)
        zero(dut.io.in.bits) // only the existing adapter register retains it
      }
      var ray = BigInt(0x81) | (BigInt("41200000", 16) << (0x34 * 8)) |
        (BigInt("80000000", 16) << (0x58 * 8))
      for (axis <- 0 until 3) ray |= BigInt("3f800000", 16) << ((0x4c + axis * 4) * 8)
      val emptyBox = BigInt("ffffffffffffffffffffffffffffffff", 16) |
        (BigInt("ffffffff", 16) << (0x70 * 8)) | (BigInt(255) << (0x74 * 8)) |
        (BigInt(1) << (0x75 * 8))
      def accept(): (BigInt, BigInt) = {
        waitFor(dut.io.memoryRequest.valid)
        val id = dut.io.memoryRequest.bits.localTransactionId.peek().litValue
        val address = dut.io.memoryRequest.bits.blockAddress.peek().litValue
        dut.io.memoryRequest.bits.isWrite.expect(false.B)
        dut.clock.step(3) // output payload must survive backend backpressure
        dut.io.memoryRequest.bits.localTransactionId.expect(id.U)
        dut.io.memoryRequest.bits.blockAddress.expect(address.U)
        dut.io.memoryRequest.ready.poke(true.B)
        dut.clock.step()
        dut.io.memoryRequest.ready.poke(false.B)
        (id, address)
      }
      def respond(id: BigInt, data: BigInt): Unit = {
        dut.io.memoryResponse.bits.localTransactionId.poke(id.U)
        dut.io.memoryResponse.bits.data.poke(data.U)
        dut.io.memoryResponse.valid.poke(true.B)
        waitFor(dut.io.memoryResponse.ready)
        dut.clock.step()
        dut.io.memoryResponse.valid.poke(false.B)
      }
      def finish(warp: Int): Unit = {
        var n = 0
        while (!dut.io.vectorWriteback.valid.peek().litToBoolean && n < 2000) {
          if (dut.io.memoryRequest.valid.peek().litToBoolean) {
            val (id, address) = accept()
            respond(id, if (address < BigInt("80000000", 16)) ray else emptyBox)
          } else dut.clock.step()
          dut.io.faultToWarp.valid.expect(false.B)
          dut.io.memoryProtocolFault.valid.expect(false.B)
          n += 1
        }
        assert(n < 2000)
        dut.io.vectorWriteback.bits.warp_id.expect(warp.U)
        dut.io.vectorWriteback.bits.reg_idxw.expect((6 + warp).U)
        dut.io.vectorWriteback.bits.wb_wvd_rd(0).expect(RtCompactResult(RtCompactResult.MissReason))
        dut.clock.step(4)
        dut.io.vectorWriteback.valid.expect(true.B)
        dut.io.vectorWriteback.ready.poke(true.B)
        dut.clock.step()
        dut.io.vectorWriteback.ready.poke(false.B)
        dut.io.releaseIssueEligible.expect((1 << warp).U)
      }
      def release(warp: Int): Unit = {
        issue(warp, release = true)
        waitFor(dut.io.releaseRetire.valid)
        dut.io.releaseRetire.bits.hardwareWarpId.expect(warp.U)
        dut.clock.step(3)
        dut.io.releaseRetire.valid.expect(true.B)
        dut.io.releaseRetire.ready.poke(true.B)
        dut.clock.step()
        dut.io.releaseRetire.ready.poke(false.B)
      }
      issue(1, release = false)
      val (blockedId, blockedAddress) = accept()
      assert(blockedAddress == 0x1080)
      issue(0, release = false)
      finish(0)
      release(0)
      respond(blockedId, ray)
      finish(1)
      release(1)
      dut.io.memoryRequest.valid.expect(false.B)
      dut.io.vectorWriteback.valid.expect(false.B)
    }
  }

  "memory ownership fault remains visible and stable at the extracted interface" in {
    test(new RtSubsystemEquivalenceHarness).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryResponse.bits.localTransactionId.poke(3.U)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.memoryResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.memoryProtocolFault.valid.expect(true.B)
      dut.io.memoryProtocolFault.bits.localTransactionId.expect(3.U)
      dut.io.memoryProtocolFault.bits.cause.expect(7.U)
      dut.clock.step(4)
      dut.io.memoryProtocolFault.valid.expect(true.B)
      dut.io.memoryProtocolFault.ready.poke(true.B)
      dut.clock.step()
      dut.io.memoryProtocolFault.valid.expect(false.B)
    }
  }
}
