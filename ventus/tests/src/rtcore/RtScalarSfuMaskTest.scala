/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline.PipelineExecutionMask
import top.parameters._

class RtScalarSfuMaskHarness extends Module {
  val io = IO(new Bundle {
    val collectedMask = Input(Vec(num_thread, Bool()))
    val simtMask = Input(UInt(num_thread.W))
    val scalarSfu = Input(Bool())
    val executionMask = Output(Vec(num_thread, Bool()))
  })

  io.executionMask := PipelineExecutionMask.forVectorIssue(
    io.collectedMask,
    io.simtMask,
    io.scalarSfu)
}

class RtScalarSfuMaskTest extends AnyFreeSpec with ChiselScalatestTester {
  "a divergent scalar SFU operation retains its physical lane-zero execution slot" in {
    test(new RtScalarSfuMaskHarness) { dut =>
      dut.io.scalarSfu.poke(true.B)
      dut.io.simtMask.poke("b0110".U)
      for (lane <- 0 until num_thread) {
        dut.io.collectedMask(lane).poke((lane == 0).B)
      }

      for (lane <- 0 until num_thread) {
        dut.io.executionMask(lane).expect((lane == 0).B)
      }
    }
  }

  "a vector SFU operation still intersects its predicate and SIMT masks" in {
    test(new RtScalarSfuMaskHarness) { dut =>
      dut.io.scalarSfu.poke(false.B)
      dut.io.simtMask.poke("b0110".U)
      for (lane <- 0 until num_thread) {
        dut.io.collectedMask(lane).poke((lane != 2).B)
      }

      for (lane <- 0 until num_thread) {
        dut.io.executionMask(lane).expect((lane == 1).B)
      }
    }
  }
}
