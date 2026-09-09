/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline._
import rtcore._
import top.parameters._

class RtShaderCoreAdapterTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams()

  private def initialize(dut: RtShaderCoreAdapter): Unit = {
    dut.io.in.valid.poke(false.B)
    dut.io.in.bits.ctrl.rt_cmd.poke(RtDecodeCmd.None)
    dut.io.in.bits.ctrl.wid.poke(0.U)
    dut.io.in.bits.ctrl.reg_idxw.poke(0.U)
    dut.io.in.bits.ctrl.pc.poke(0.U)
    for (lane <- 0 until num_thread) {
      dut.io.in.bits.in1(lane).poke(0.U)
      dut.io.in.bits.in2(lane).poke(0.U)
      dut.io.in.bits.in3(lane).poke(0.U)
      dut.io.in.bits.mask(lane).poke(false.B)
    }
    dut.io.issueHeader.ready.poke(false.B)
    dut.io.issueLaneBeat.ready.poke(false.B)
    dut.io.traverseWriteback.valid.poke(false.B)
    dut.io.traverseWriteback.bits.hardwareWarpId.poke(0.U)
    dut.io.traverseWriteback.bits.destinationVreg.poke(0.U)
    dut.io.traverseWriteback.bits.writeMask.poke(0.U)
    dut.io.traverseWriteback.bits.issuePc.poke(0.U)
    for (lane <- 0 until params.laneCount) {
      dut.io.traverseWriteback.bits.result(lane).poke(0.U)
    }
    dut.io.releaseCompletion.valid.poke(false.B)
    dut.io.releaseCompletion.bits.hardwareWarpId.poke(0.U)
    dut.io.releaseCompletion.bits.issuePc.poke(0.U)
    dut.io.protocolFault.valid.poke(false.B)
    dut.io.protocolFault.bits.hardwareWarpId.poke(0.U)
    dut.io.protocolFault.bits.issuePc.poke(0.U)
    dut.io.protocolFault.bits.affectedLaneMask.poke(0.U)
    dut.io.protocolFault.bits.cause.poke(0.U)
    dut.io.vectorWriteback.ready.poke(false.B)
    dut.io.releaseRetire.ready.poke(false.B)
    dut.io.faultToWarp.ready.poke(false.B)
  }

  private def acceptTraverse(
    dut: RtShaderCoreAdapter,
    warp: Int = 1,
    destination: Int = 7,
    pc: Int = 0x80
  ): Unit = {
    dut.io.in.bits.ctrl.rt_cmd.poke(RtDecodeCmd.Traverse)
    dut.io.in.bits.ctrl.wid.poke(warp.U)
    dut.io.in.bits.ctrl.reg_idxw.poke(destination.U)
    dut.io.in.bits.ctrl.pc.poke(pc.U)
    dut.io.in.bits.mask(0).poke(true.B)
    dut.io.in.bits.mask(9).poke(true.B)
    // Current LLVM encoding: private is vs1/in1 and PDS is vs2/in2.
    dut.io.in.bits.in1(0).poke("h1000".U)
    dut.io.in.bits.in1(9).poke("h1480".U)
    dut.io.in.bits.in2(0).poke("h8000".U)
    dut.io.in.bits.in2(9).poke("h8900".U)
    dut.io.in.valid.poke(true.B)
    dut.io.in.ready.expect(true.B)
    dut.clock.step()
    dut.io.in.valid.poke(false.B)
  }

  "dual vector sources serialize into stable typed beats and write back once" in {
    test(new RtShaderCoreAdapter(params)) { dut =>
      initialize(dut)
      dut.clock.step()
      acceptTraverse(dut)

      dut.io.issueHeader.valid.expect(true.B)
      dut.io.issueHeader.bits.operation.expect(RtHardOp.Traverse)
      dut.io.issueHeader.bits.activeLaneMask.expect((BigInt(1) | (BigInt(1) << 9)).U)
      dut.io.issueHeader.bits.destinationVreg.expect(7.U)
      dut.clock.step(2)
      dut.io.issueHeader.bits.issuePc.expect("h80".U)
      dut.io.issueHeader.ready.poke(true.B)
      dut.clock.step()
      dut.io.issueHeader.ready.poke(false.B)

      dut.io.issueLaneBeat.valid.expect(true.B)
      dut.io.issueLaneBeat.bits.addressKind.expect(RtIssueAddressKind.Pds)
      dut.io.issueLaneBeat.bits.beatIndex.expect(0.U)
      dut.io.issueLaneBeat.bits.laneValid.expect(1.U)
      dut.io.issueLaneBeat.bits.address(0).expect("h8000".U)
      dut.io.issueLaneBeat.ready.poke(true.B)
      dut.clock.step()
      dut.io.issueLaneBeat.bits.beatIndex.expect(1.U)
      dut.io.issueLaneBeat.bits.laneValid.expect(2.U)
      dut.io.issueLaneBeat.bits.address(1).expect("h8900".U)
      dut.clock.step()
      dut.clock.step(2)
      dut.io.issueLaneBeat.bits.addressKind.expect(RtIssueAddressKind.Private)
      dut.io.issueLaneBeat.bits.beatIndex.expect(0.U)
      dut.io.issueLaneBeat.bits.address(0).expect("h1000".U)
      dut.clock.step()
      dut.io.issueLaneBeat.bits.beatIndex.expect(1.U)
      dut.io.issueLaneBeat.bits.address(1).expect("h1480".U)
      dut.clock.step()
      dut.io.issueLaneBeat.ready.poke(false.B)
      dut.clock.step(2)

      // Packet ownership has moved to the frontend, so another warp can enter
      // the shared packetizer before warp 1 completes.
      for (lane <- 0 until num_thread)
        dut.io.in.bits.mask(lane).poke(false.B)
      acceptTraverse(dut, warp = 2, destination = 8, pc = 0x84)
      dut.io.issueHeader.valid.expect(true.B)
      dut.io.issueHeader.bits.hardwareWarpId.expect(2.U)

      // A completion is routed by its own identity even while `held` contains
      // warp 2's packet.
      dut.io.traverseWriteback.bits.hardwareWarpId.poke(1.U)
      dut.io.traverseWriteback.bits.destinationVreg.poke(7.U)
      dut.io.traverseWriteback.bits.writeMask.poke((BigInt(1) | (BigInt(1) << 9)).U)
      dut.io.traverseWriteback.bits.issuePc.poke("h80".U)
      dut.io.traverseWriteback.bits.result(0).poke("h11".U)
      dut.io.traverseWriteback.bits.result(9).poke("h99".U)
      dut.io.traverseWriteback.valid.poke(true.B)
      dut.io.vectorWriteback.valid.expect(true.B)
      dut.io.vectorWriteback.bits.reg_idxw.expect(7.U)
      dut.io.vectorWriteback.bits.wvd_mask(0).expect(true.B)
      dut.io.vectorWriteback.bits.wvd_mask(9).expect(true.B)
      dut.io.vectorWriteback.bits.wb_wvd_rd(9).expect("h99".U)
      dut.clock.step(2)
      dut.io.vectorWriteback.valid.expect(true.B)
      dut.io.vectorWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.valid.poke(false.B)
      dut.io.vectorWriteback.ready.poke(false.B)
    }
  }

  "packet drain admits the same warp without waiting for traversal completion" in {
    test(new RtShaderCoreAdapter(params)) { dut =>
      initialize(dut)
      dut.io.issueHeader.ready.poke(true.B)
      dut.io.issueLaneBeat.ready.poke(true.B)
      dut.clock.step()

      acceptTraverse(dut, warp = 1, destination = 7, pc = 0x80)

      // Drain the complete header/PDS/private packet without supplying a
      // traversal completion.  The packetizer, unlike the scoreboard, owns
      // only this bounded transfer lifetime.
      dut.clock.step(12)

      // The adapter has no traversal-completion lifetime state.  Compiler
      // ordering plus the destination scoreboard keeps completion-sensitive
      // operations behind the verified frontier, while independent prefix
      // instructions remain free to issue.
      dut.io.in.bits.ctrl.rt_cmd.poke(RtDecodeCmd.Traverse)
      dut.io.in.bits.ctrl.wid.poke(1.U)
      dut.io.in.valid.poke(true.B)
      dut.io.in.ready.expect(true.B)
    }
  }
}
