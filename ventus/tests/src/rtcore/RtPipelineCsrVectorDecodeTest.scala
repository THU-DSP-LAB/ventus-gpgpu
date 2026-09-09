/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline.InstrDecodeV2
import top.parameters.{num_fetch, num_warp}

class RtPipelineCsrVectorDecodeTest extends AnyFreeSpec with ChiselScalatestTester {
  "CSRRSV reserves and retires its vector destination" in {
    test(new InstrDecodeV2) { dut =>
      dut.io.pc.poke("h80001964".U)
      dut.io.wid.poke(0.U)
      dut.io.sm_id.poke(0.U)
      dut.io.flush_wid.valid.poke(false.B)
      dut.io.flush_wid.bits.poke(0.U)
      for (warp <- 0 until num_warp) {
        dut.io.ibuffer_ready(warp).poke(true.B)
      }
      for (slot <- 0 until num_fetch) {
        dut.io.inst(slot).poke(0.U)
        dut.io.inst_mask(slot).poke(false.B)
      }

      // csrr.v v2, CSR_TID from the real raytracingshadows shader.
      dut.io.inst(0).poke("h80d02172".U)
      dut.io.inst_mask(0).poke(true.B)
      dut.clock.step()

      dut.io.control_mask(0).expect(true.B)
      dut.io.control(0).reg_idxw.expect(2.U)
      dut.io.control(0).wvd.expect(true.B)
      dut.io.control(0).wxd.expect(false.B)
    }
  }
}
