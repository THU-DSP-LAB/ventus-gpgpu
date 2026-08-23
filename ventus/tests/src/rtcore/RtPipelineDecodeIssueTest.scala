/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline._
import top.parameters._

class RtPipelineDecodeIssueTest extends AnyFreeSpec with ChiselScalatestTester {
  private def encoding(funct3: Int, rd: Int, rs1: Int, rs2: Int): BigInt =
    (BigInt(0x38) << 26) | (BigInt(rs2) << 20) | (BigInt(rs1) << 15) |
      (BigInt(funct3) << 12) | (BigInt(rd) << 7) | 0x0b

  "provisional local decode preserves the accepted operand shapes" in {
    test(new InstrDecodeV2) { dut =>
      for (index <- 0 until num_fetch) {
        dut.io.inst(index).poke(0.U)
        dut.io.inst_mask(index).poke(false.B)
      }
      dut.io.pc.poke("h100".U)
      dut.io.wid.poke(2.U)
      dut.io.sm_id.poke(0.U)
      dut.io.flush_wid.valid.poke(false.B)
      dut.io.flush_wid.bits.poke(0.U)
      for (warp <- 0 until num_warp) {
        dut.io.ibuffer_ready(warp).poke(true.B)
      }

      dut.io.inst(0).poke(encoding(funct3 = 2, rd = 5, rs1 = 3, rs2 = 4).U)
      dut.io.inst_mask(0).poke(true.B)
      dut.io.control(0).rt_cmd.expect(RtDecodeCmd.Traverse)
      dut.io.control(0).isvec.expect(true.B)
      dut.io.control(0).sel_alu1.expect(IDecode.A1_VRS1)
      dut.io.control(0).sel_alu2.expect(IDecode.A2_VRS2)
      dut.io.control(0).wvd.expect(true.B)
      dut.io.control(0).reg_idx1.expect(3.U)
      dut.io.control(0).reg_idx2.expect(4.U)
      dut.io.control(0).reg_idxw.expect(5.U)

      dut.io.inst(0).poke(encoding(funct3 = 1, rd = 0, rs1 = 6, rs2 = 0).U)
      dut.io.control(0).rt_cmd.expect(RtDecodeCmd.Release)
      dut.io.control(0).sel_alu1.expect(IDecode.A1_VRS1)
      dut.io.control(0).sel_alu2.expect(IDecode.A2_X)
      dut.io.control(0).wvd.expect(false.B)
    }
  }

  "Issue routes RT before the generic vector ALU branch" in {
    test(new Issue) { dut =>
      dut.io.in.valid.poke(false.B)
      dut.io.in.bits.ctrl.rt_cmd.poke(RtDecodeCmd.Traverse)
      dut.io.out_RT.ready.poke(true.B)
      dut.io.out_TC.ready.poke(true.B)
      dut.io.out_sALU.ready.poke(true.B)
      dut.io.out_vALU.ready.poke(true.B)
      dut.io.out_vFPU.ready.poke(true.B)
      dut.io.out_LSU.ready.poke(true.B)
      dut.io.out_SFU.ready.poke(true.B)
      dut.io.out_SIMT.ready.poke(true.B)
      dut.io.out_warpscheduler.ready.poke(true.B)
      dut.io.out_CSR.ready.poke(true.B)
      dut.io.out_MUL.ready.poke(true.B)
      dut.clock.step()

      dut.io.in.valid.poke(true.B)
      dut.io.in.ready.expect(true.B)
      dut.io.out_RT.valid.expect(true.B)
      dut.io.out_vALU.valid.expect(false.B)
      dut.io.out_LSU.valid.expect(false.B)
      dut.clock.step()
    }
  }
}
