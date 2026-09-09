/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline._
import pipeline.IDecode._
import top.parameters._

class RtScoreboardCompletionHarness extends Module {
  val io = IO(new Bundle {
    val issueTraverse = Input(Bool())
    val destination = Input(UInt((regidx_width + regext_width).W))
    val readResult = Input(Bool())
    val readRegister = Input(UInt((regidx_width + regext_width).W))
    val complete = Input(Bool())
    val delay = Output(Bool())
  })

  private val scoreboard = Module(new Scoreboard)
  scoreboard.io.ibuffer_if_ctrl := 0.U.asTypeOf(new CtrlSigs)
  scoreboard.io.ibuffer_if_ctrl.sel_alu1 := Mux(io.readResult, A1_VRS1, A1_X)
  scoreboard.io.ibuffer_if_ctrl.reg_idx1 := io.readRegister

  scoreboard.io.if_ctrl := 0.U.asTypeOf(new CtrlSigs)
  scoreboard.io.if_ctrl.wvd := io.issueTraverse
  scoreboard.io.if_ctrl.reg_idxw := io.destination
  scoreboard.io.if_fire := io.issueTraverse

  scoreboard.io.wb_v_ctrl := 0.U.asTypeOf(new WriteVecCtrl)
  scoreboard.io.wb_v_ctrl.wvd := io.complete
  scoreboard.io.wb_v_ctrl.reg_idxw := io.destination
  scoreboard.io.wb_v_fire := io.complete
  scoreboard.io.wb_x_ctrl := 0.U.asTypeOf(new WriteScalarCtrl)
  scoreboard.io.wb_x_fire := false.B
  scoreboard.io.br_ctrl := false.B
  scoreboard.io.fence_end := false.B
  scoreboard.io.op_colV_in_fire := false.B
  scoreboard.io.op_colV_out_fire := false.B
  scoreboard.io.op_colX_in_fire := false.B
  scoreboard.io.op_colX_out_fire := false.B
  io.delay := scoreboard.io.delay
}

class RtScoreboardCompletionTest extends AnyFreeSpec with ChiselScalatestTester {
  "independent prefix runs while the first result consumer waits for writeback" in {
    test(new RtScoreboardCompletionHarness) { dut =>
      dut.io.destination.poke(17.U)
      dut.io.readRegister.poke(17.U)
      dut.io.readResult.poke(false.B)
      dut.io.complete.poke(false.B)
      dut.io.issueTraverse.poke(true.B)
      dut.clock.step()
      dut.io.issueTraverse.poke(false.B)

      // A completion-independent prefix instruction has no RAW dependency.
      dut.io.delay.expect(false.B)

      // The first real destination read stalls until aggregate writeback.
      dut.io.readResult.poke(true.B)
      dut.io.delay.expect(true.B)
      dut.io.complete.poke(true.B)
      dut.clock.step()
      dut.io.complete.poke(false.B)
      dut.io.delay.expect(false.B)

      // A different vector register was never made busy.
      dut.io.readRegister.poke(18.U)
      dut.io.delay.expect(false.B)
    }
  }
}
