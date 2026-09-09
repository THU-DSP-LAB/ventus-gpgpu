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

class RtLsuIndexedAddressTest extends AnyFreeSpec with ChiselScalatestTester {
  "unordered indexed vector stores use each lane's byte index directly" in {
    test(new AddrCalculate) { dut =>
      dut.io.from_fifo.valid.poke(false.B)
      dut.io.flush_dcache.valid.poke(false.B)
      dut.io.flush_dcache.bits.poke(false.B)
      dut.io.to_mshr.ready.poke(false.B)
      dut.io.idx_entry.poke(3.U)
      dut.io.to_dcache.ready.poke(false.B)
      dut.io.to_shared.ready.poke(false.B)
      dut.io.csr_pds.poke(0.U)
      dut.io.csr_numw.poke(1.U)
      dut.io.csr_numt.poke(1.U)
      dut.io.csr_tid.poke(0.U)

      for (lane <- 0 until num_thread) {
        dut.io.from_fifo.bits.in1(lane).poke("h90000000".U)
        dut.io.from_fifo.bits.in2(lane).poke((lane * 4).U)
        dut.io.from_fifo.bits.in3(lane).poke((0x100 + lane).U)
        dut.io.from_fifo.bits.mask(lane).poke((lane < 4).B)
      }
      dut.io.from_fifo.bits.ctrl.isvec.poke(true.B)
      dut.io.from_fifo.bits.ctrl.disable_mask.poke(false.B)
      dut.io.from_fifo.bits.ctrl.is_vls12.poke(false.B)
      dut.io.from_fifo.bits.ctrl.mop.poke(1.U)
      dut.io.from_fifo.bits.ctrl.mem.poke(true.B)
      dut.io.from_fifo.bits.ctrl.mem_cmd.poke(M_XWR)
      dut.io.from_fifo.bits.ctrl.mem_whb.poke(MEM_W)
      dut.io.from_fifo.bits.ctrl.mem_unsigned.poke(false.B)
      dut.io.from_fifo.bits.ctrl.atomic.poke(false.B)
      dut.io.from_fifo.bits.ctrl.fence.poke(false.B)
      dut.io.from_fifo.bits.ctrl.aq.poke(false.B)
      dut.io.from_fifo.bits.ctrl.rl.poke(false.B)
      dut.io.from_fifo.bits.ctrl.alu_fn.poke(FN_ADD)
      dut.io.from_fifo.bits.ctrl.wid.poke(0.U)
      dut.io.from_fifo.bits.ctrl.reg_idxw.poke(0.U)
      dut.io.from_fifo.bits.ctrl.wxd.poke(false.B)
      dut.io.from_fifo.bits.ctrl.wvd.poke(false.B)
      dut.io.from_fifo.bits.ctrl.pc.poke("h800025bc".U)
      dut.io.from_fifo.bits.ctrl.spike_info.foreach { info =>
        info.sm_id.poke(0.U)
        info.pc.poke("h800025bc".U)
        info.inst.poke("h0612e027".U)
      }

      dut.clock.step()
      dut.io.from_fifo.ready.expect(true.B)
      dut.io.from_fifo.valid.poke(true.B)
      dut.clock.step()
      dut.io.from_fifo.valid.poke(false.B)

      dut.io.to_mshr.valid.expect(true.B)
      dut.io.to_mshr.ready.poke(true.B)
      dut.clock.step()
      dut.io.to_mshr.ready.poke(false.B)

      dut.io.to_dcache.valid.expect(true.B)
      for (lane <- 0 until num_thread) {
        dut.io.to_dcache.bits.perLaneAddr(lane).activeMask.expect((lane < 4).B)
        if (lane < 4) {
          dut.io.to_dcache.bits.perLaneAddr(lane).blockOffset.expect(lane.U)
          dut.io.to_dcache.bits.data(lane).expect((0x100 + lane).U)
        }
      }
    }
  }
}
