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

class RtCsrVectorMaskHarness extends Module {
  val io = IO(new Bundle {
    val inValid = Input(Bool())
    val inReady = Output(Bool())
    val mask = Input(Vec(num_thread, Bool()))
    val outValid = Output(Bool())
    val outMask = Output(Vec(num_thread, Bool()))
  })

  private val csr = Module(new CSRexe)
  csr.io.in.valid := io.inValid
  csr.io.in.bits := 0.U.asTypeOf(csr.io.in.bits)
  // csrr.v v2, CSR_TID from the raytracingshadows continuation.
  csr.io.in.bits.ctrl.inst := "h80d02172".U
  csr.io.in.bits.ctrl.wid := 0.U
  csr.io.in.bits.ctrl.reg_idxw := 2.U
  csr.io.in.bits.mask := io.mask
  io.inReady := csr.io.in.ready

  csr.io.out.ready := true.B
  csr.io.out_v.ready := true.B
  csr.io.rm_wid.foreach(_ := 0.U)
  csr.io.CTA2csr.valid := false.B
  csr.io.CTA2csr.bits := 0.U.asTypeOf(csr.io.CTA2csr.bits)
  csr.io.lsu_wid := 0.U
  csr.io.simt_wid := 0.U

  io.outValid := csr.io.out_v.valid
  io.outMask := csr.io.out_v.bits.wvd_mask
}

class RtSimtMaskQueryHarness extends Module {
  val io = IO(new Bundle {
    val initValid = Input(Bool())
    val initWid = Input(UInt(depth_warp.W))
    val initMask = Input(UInt(num_thread.W))
    val vectorWid = Input(UInt(depth_warp.W))
    val scalarWid = Input(UInt(depth_warp.W))
    val vectorMask = Output(UInt(num_thread.W))
    val scalarMask = Output(UInt(num_thread.W))
  })

  private val simt = Module(new branch_join(num_thread))
  simt.io.branch_ctl.valid := false.B
  simt.io.branch_ctl.bits := 0.U.asTypeOf(simt.io.branch_ctl.bits)
  simt.io.if_mask.valid := false.B
  simt.io.if_mask.bits := 0.U.asTypeOf(simt.io.if_mask.bits)
  simt.io.pc_reconv.valid := false.B
  simt.io.pc_reconv.bits := 0.U
  simt.io.fetch_ctl.ready := true.B
  simt.io.initMask.valid := io.initValid
  simt.io.initMask.bits.warp_id := io.initWid
  simt.io.initMask.bits.thread_mask := io.initMask
  simt.io.input_wid := io.vectorWid
  simt.io.scalar_input_wid := io.scalarWid
  io.vectorMask := simt.io.out_mask
  io.scalarMask := simt.io.scalar_out_mask
}

class RtCsrVectorMaskTest extends AnyFreeSpec with ChiselScalatestTester {
  "vector CSR reads preserve the current divergent execution mask" in {
    test(new RtCsrVectorMaskHarness) { dut =>
      dut.io.inValid.poke(false.B)
      for (lane <- 0 until num_thread) {
        dut.io.mask(lane).poke((lane == 1).B)
      }
      dut.clock.step()

      dut.io.inValid.poke(true.B)
      dut.io.inReady.expect(true.B)
      dut.clock.step()
      dut.io.inValid.poke(false.B)
      dut.io.outValid.expect(true.B)
      for (lane <- 0 until num_thread) {
        dut.io.outMask(lane).expect((lane == 1).B)
      }
      dut.clock.step()
    }
  }

  "scalar CSR and vector issue can query different warp masks together" in {
    test(new RtSimtMaskQueryHarness) { dut =>
      dut.io.vectorWid.poke(0.U)
      dut.io.scalarWid.poke(1.U)

      dut.io.initValid.poke(true.B)
      dut.io.initWid.poke(0.U)
      dut.io.initMask.poke("b0101".U)
      dut.clock.step()

      dut.io.initWid.poke(1.U)
      dut.io.initMask.poke("b0010".U)
      dut.clock.step()

      dut.io.initValid.poke(false.B)
      dut.io.vectorMask.expect("b0101".U)
      dut.io.scalarMask.expect("b0010".U)
    }
  }
}
