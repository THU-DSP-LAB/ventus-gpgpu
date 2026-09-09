/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline.FloatRegFileBank
import top.parameters._

class RtVectorRegFileBypassTest extends AnyFreeSpec with ChiselScalatestTester {
  "same-address forwarding preserves lanes disabled by the write mask" in {
    test(new FloatRegFileBank) { dut =>
      dut.io.rsidx.poke(5.U)
      dut.io.rdidx.poke(5.U)
      dut.io.rdwen.poke(true.B)
      for (lane <- 0 until num_thread) {
        dut.io.rd(lane).poke((0x1000 + lane).U)
        dut.io.rdwmask(lane).poke(true.B)
      }
      dut.clock.step()

      for (lane <- 0 until num_thread) {
        dut.io.rs(lane).expect((0x1000 + lane).U)
      }

      // Read and partially overwrite the same register in one cycle.  The
      // inactive results differ deliberately so a whole-vector bypass fails.
      for (lane <- 0 until num_thread) {
        dut.io.rd(lane).poke((0xdead0000L + lane).U)
        dut.io.rdwmask(lane).poke((lane == 1).B)
      }
      dut.io.rd(1).poke("h22222222".U)
      dut.clock.step()

      for (lane <- 0 until num_thread) {
        val expected = if (lane == 1) BigInt("22222222", 16) else BigInt(0x1000 + lane)
        dut.io.rs(lane).expect(expected.U)
      }
    }
  }
}
