/* Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2. */
package play.rtcore

import chisel3._
import chisel3.util.{Decoupled, Valid}
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline._
import rtcore._
import top.parameters._

/** Uses production Issue/packetizer and the ibuffer interlock. This bounds the
  * issue ordering proof; it does not simulate an entire LSU or shared memory.
  * VENTUS_RT_RELEASE_ORDER_BASELINE=1 bypasses only the new interlock to replay
  * the old ordinary-store admission rule and must fail the first regression.
  */
class RtReleaseStoreOrderingHarness(protect: Boolean) extends Module {
  private val params = RtCoreParams()
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new vExeData))
    val headerReady = Input(Bool())
    val beatReady = Input(Bool())
    val headerValid = Output(Bool())
    val beatValid = Output(Bool())
    val packetDone = Output(Bool())
    val committed = Flipped(Valid(new RtReleaseCompletion(params)))
    val notification = Flipped(Valid(new RtReleaseCompletion(params)))
    val notificationReady = Input(Bool())
    val lsu = Decoupled(new vExeData)
    val blocked = Output(UInt(params.warpCount.W))
  })
  private val issue = Module(new Issue)
  private val adapter = Module(new RtShaderCoreAdapter(params))
  private val order = Module(new RtReleaseOrderGuard(params))
  private val blocked = if (protect) order.io.blocked(io.in.bits.ctrl.wid) else false.B
  issue.io.in.bits := io.in.bits
  issue.io.in.valid := io.in.valid && !blocked
  io.in.ready := issue.io.in.ready && !blocked
  order.io.issued.valid := io.in.fire && io.in.bits.ctrl.rt_cmd === RtDecodeCmd.Release
  order.io.issued.bits := io.in.bits.ctrl.wid
  order.io.committed := io.committed
  io.blocked := order.io.blocked
  adapter.io.in <> issue.io.out_RT
  io.lsu <> issue.io.out_LSU
  issue.io.out_sALU.ready := true.B
  issue.io.out_vALU.ready := true.B
  issue.io.out_vFPU.ready := true.B
  issue.io.out_SFU.ready := true.B
  issue.io.out_SIMT.ready := true.B
  issue.io.out_warpscheduler.ready := true.B
  issue.io.out_CSR.ready := true.B
  issue.io.out_MUL.ready := true.B
  issue.io.out_TC.ready := true.B
  adapter.io.issueHeader.ready := io.headerReady
  adapter.io.issueLaneBeat.ready := io.beatReady
  io.headerValid := adapter.io.issueHeader.valid
  io.beatValid := adapter.io.issueLaneBeat.valid
  io.packetDone := adapter.io.packetTransferComplete
  adapter.io.traverseWriteback.valid := false.B
  adapter.io.traverseWriteback.bits := 0.U.asTypeOf(adapter.io.traverseWriteback.bits)
  adapter.io.releaseCompletion.valid := io.notification.valid
  adapter.io.releaseCompletion.bits := io.notification.bits
  adapter.io.releaseRetire.ready := io.notificationReady
  adapter.io.protocolFault.valid := false.B
  adapter.io.protocolFault.bits := 0.U.asTypeOf(adapter.io.protocolFault.bits)
  adapter.io.faultToWarp.ready := true.B
  adapter.io.vectorWriteback.ready := true.B
}

class RtReleaseStoreOrderingTest extends AnyFreeSpec with ChiselScalatestTester {
  private val protect = !sys.env.get("VENTUS_RT_RELEASE_ORDER_BASELINE").contains("1")
  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: Vec[_] => value.foreach(zero)
    case value: Record => value.elements.values.foreach(zero)
  }

  "younger same-warp store waits through header, beats and unbind, not notification" in {
    test(new RtReleaseStoreOrderingHarness(protect)) { dut =>
      zero(dut.io.in.bits)
      dut.io.in.valid.poke(false.B)
      dut.io.headerReady.poke(false.B)
      dut.io.beatReady.poke(false.B)
      dut.io.committed.valid.poke(false.B)
      dut.io.committed.bits.hardwareWarpId.poke(0.U)
      dut.io.committed.bits.issuePc.poke("h80".U)
      dut.io.notification.valid.poke(false.B)
      dut.io.notification.bits.hardwareWarpId.poke(0.U)
      dut.io.notification.bits.issuePc.poke("h80".U)
      dut.io.notificationReady.poke(false.B)
      dut.io.lsu.ready.poke(true.B)
      dut.clock.step()
      dut.io.in.bits.ctrl.rt_cmd.poke(RtDecodeCmd.Release)
      dut.io.in.bits.ctrl.pc.poke("h80".U)
      dut.io.in.bits.mask(0).poke(true.B)
      dut.io.in.valid.poke(true.B)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()
      dut.io.in.bits.ctrl.rt_cmd.poke(RtDecodeCmd.None)
      dut.io.in.bits.ctrl.mem.poke(true.B)
      dut.io.in.bits.ctrl.mem_cmd.poke(IDecode.M_XWR)
      dut.io.headerValid.expect(true.B)
      dut.io.packetDone.expect(false.B)
      dut.io.lsu.valid.expect(false.B) // old path fails here, before header transfer
      dut.clock.step(4)
      dut.io.lsu.valid.expect(false.B)

      // Another warp's ordinary memory work remains independent.
      dut.io.in.bits.ctrl.wid.poke(1.U)
      dut.io.lsu.valid.expect(true.B)
      dut.clock.step()
      dut.io.in.bits.ctrl.wid.poke(0.U)
      dut.io.lsu.valid.expect(false.B)
      dut.io.headerReady.poke(true.B)
      dut.clock.step()
      dut.io.headerReady.poke(false.B)
      dut.io.beatValid.expect(true.B)
      dut.clock.step(3)
      dut.io.lsu.valid.expect(false.B)
      dut.io.beatReady.poke(true.B)
      var cycles = 0
      while (!dut.io.packetDone.peek().litToBoolean && cycles < 32) {
        dut.io.lsu.valid.expect(false.B)
        dut.clock.step()
        cycles += 1
      }
      dut.io.packetDone.expect(true.B)
      dut.clock.step()
      dut.io.lsu.valid.expect(false.B) // packet done is not release commit
      dut.io.committed.valid.poke(true.B)
      dut.io.lsu.valid.expect(false.B) // no combinational early unblock
      dut.clock.step()
      dut.io.committed.valid.poke(false.B)
      dut.io.notification.valid.poke(true.B) // notification remains backpressured
      dut.io.lsu.valid.expect(true.B)
      dut.io.in.ready.expect(true.B)
      dut.clock.step(3)
      dut.io.lsu.valid.expect(true.B)
    }
  }

  "per-warp pending releases clear independently and reset removes a fault-held wait" in {
    test(new RtReleaseOrderGuard(RtCoreParams())) { dut =>
      dut.io.issued.valid.poke(false.B)
      dut.io.issued.bits.poke(0.U)
      dut.io.committed.valid.poke(false.B)
      dut.io.committed.bits.hardwareWarpId.poke(0.U)
      dut.io.committed.bits.issuePc.poke(0.U)
      dut.clock.step()
      dut.io.issued.valid.poke(true.B)
      dut.clock.step()
      dut.io.issued.bits.poke(1.U)
      dut.clock.step()
      dut.io.issued.valid.poke(false.B)
      dut.io.blocked.expect(3.U)
      dut.io.committed.valid.poke(true.B)
      dut.clock.step()
      dut.io.committed.valid.poke(false.B)
      dut.io.blocked.expect(2.U)
      dut.clock.step(4) // no successful commit: a fault must not silently unblock
      dut.io.blocked.expect(2.U)
      dut.reset.poke(true.B)
      dut.clock.step()
      dut.reset.poke(false.B)
      dut.io.blocked.expect(0.U)
    }
  }
}
