package play.fence

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline.{AddrCalculate, CtrlSigs, Scoreboard, WriteScalarCtrl, WriteVecCtrl}
import top.parameters._

// Regression test for issue #161: FENCE must reach the LSU DCache
// flush/invalidate handler instead of being routed to sALU as a NOP.
class FenceAddrCalculateTest extends AnyFreeSpec with ChiselScalatestTester {
  "AddrCalculate sends fence to DCache opcode 3 even for a shared-range address" in {
    test(new AddrCalculate) { dut =>
      dut.io.csr_pds.poke(0.U)
      dut.io.csr_numw.poke(1.U)
      dut.io.csr_numt.poke(1.U)
      dut.io.csr_tid.poke(0.U)
      dut.io.idx_entry.poke(3.U)
      dut.io.flush_dcache.valid.poke(false.B)
      dut.io.flush_dcache.bits.poke(false.B)
      dut.io.flush_dcache_done.poke(false.B)
      dut.io.to_mshr.ready.poke(true.B)
      dut.io.to_dcache.ready.poke(true.B)
      dut.io.to_shared.ready.poke(true.B)
      dut.io.from_fifo.valid.poke(false.B)
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)

      // FENCE as decoded after the fix: mem write-class, fence=1, wxd=0.
      // in1 points into the shared-memory range on purpose: the fence must
      // still go to the DCache, never to shared memory.
      dut.io.from_fifo.bits.ctrl.fence.poke(true.B)
      dut.io.from_fifo.bits.ctrl.mem.poke(true.B)
      dut.io.from_fifo.bits.ctrl.mem_cmd.poke(2.U) // M_XWR
      dut.io.from_fifo.bits.in1(0).poke(LDS_BASE.U)
      dut.io.from_fifo.valid.poke(true.B)
      dut.io.from_fifo.ready.expect(true.B)
      dut.clock.step(1)
      dut.io.from_fifo.valid.poke(false.B)

      // s_save: allocates an MSHR entry (write-class tag for LSU2WB).
      dut.io.to_mshr.valid.expect(true.B)
      dut.io.to_mshr.bits.tag.isWrite.expect(true.B)
      dut.io.to_mshr.bits.tag.wxd.expect(false.B)
      dut.io.to_shared.valid.expect(false.B)
      dut.clock.step(1)

      // s_dcache: single flush/invalidate request, not a kernel flush.
      dut.io.to_dcache.valid.expect(true.B)
      dut.io.to_dcache.bits.opcode.expect(3.U)
      dut.io.to_dcache.bits.param.expect(0.U)
      dut.io.to_dcache.bits.isKernelFlush.expect(false.B)
      dut.io.to_dcache.bits.instrId.expect(3.U)
      dut.io.to_shared.valid.expect(false.B)
      dut.clock.step(1)
      dut.io.to_dcache.valid.expect(false.B)
    }
  }
}

class FenceScoreboardHarness extends Module {
  val io = IO(new Bundle {
    val ifFire = Input(Bool())
    val fence = Input(Bool())
    val mem = Input(Bool())
    val fenceEnd = Input(Bool())
    val delay = Output(Bool())
  })
  val scoreboard = Module(new Scoreboard)
  scoreboard.io.ibuffer_if_ctrl := 0.U.asTypeOf(new CtrlSigs)
  scoreboard.io.ibuffer_if_ctrl.mem := io.mem
  scoreboard.io.if_ctrl := 0.U.asTypeOf(new CtrlSigs)
  scoreboard.io.if_ctrl.fence := io.fence
  scoreboard.io.wb_v_ctrl := 0.U.asTypeOf(new WriteVecCtrl)
  scoreboard.io.wb_x_ctrl := 0.U.asTypeOf(new WriteScalarCtrl)
  scoreboard.io.if_fire := io.ifFire
  scoreboard.io.br_ctrl := false.B
  scoreboard.io.fence_end := io.fenceEnd
  scoreboard.io.wb_v_fire := false.B
  scoreboard.io.wb_x_fire := false.B
  scoreboard.io.op_colV_in_fire := false.B
  scoreboard.io.op_colV_out_fire := false.B
  scoreboard.io.op_colX_in_fire := false.B
  scoreboard.io.op_colX_out_fire := false.B
  io.delay := scoreboard.io.delay
}

class FenceScoreboardTest extends AnyFreeSpec with ChiselScalatestTester {
  "fence stalls following mem ops until LSU was busy and drains" in {
    test(new FenceScoreboardHarness) { dut =>
      dut.io.ifFire.poke(false.B)
      dut.io.fence.poke(false.B)
      dut.io.mem.poke(true.B)
      dut.io.fenceEnd.poke(true.B) // LSU idle before fence enters it
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)
      dut.io.delay.expect(false.B)

      // Issue the fence while the LSU is still empty.
      dut.io.ifFire.poke(true.B)
      dut.io.fence.poke(true.B)
      dut.clock.step(1)
      dut.io.ifFire.poke(false.B)
      dut.io.fence.poke(false.B)

      // Must stay stalled even though fence_end is asserted: the fence has
      // not entered the LSU yet.
      dut.io.delay.expect(true.B)
      dut.clock.step(3)
      dut.io.delay.expect(true.B)

      // Fence enters LSU (busy), then drains.
      dut.io.fenceEnd.poke(false.B)
      dut.clock.step(2)
      dut.io.delay.expect(true.B)
      dut.io.fenceEnd.poke(true.B)
      dut.clock.step(1)
      dut.io.delay.expect(false.B)
    }
  }
}
