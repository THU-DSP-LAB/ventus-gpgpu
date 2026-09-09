/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtResettableRRArbiterTest extends AnyFreeSpec with ChiselScalatestTester {
  "a held source cannot create an output transfer after withdrawing valid" in {
    test(new RtResettableRRArbiter(UInt(8.W), 2)) { dut =>
      dut.io.in(0).valid.poke(false.B)
      dut.io.in(0).bits.poke(0.U)
      dut.io.in(1).valid.poke(false.B)
      dut.io.in(1).bits.poke(0.U)
      dut.io.out.ready.poke(false.B)
      dut.clock.step()

      dut.io.in(0).bits.poke("h11".U)
      dut.io.in(0).valid.poke(true.B)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.expect("h11".U)
      dut.clock.step()

      // The selector now holds input zero.  Withdrawing that producer must
      // suppress the consumer handshake even if its live bits change.
      dut.io.in(0).valid.poke(false.B)
      dut.io.in(0).bits.poke("h22".U)
      dut.io.out.ready.poke(true.B)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()

      dut.io.in(0).bits.poke("h33".U)
      dut.io.in(0).valid.poke(true.B)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.expect("h33".U)
      dut.io.in(0).ready.expect(true.B)
      dut.clock.step()
      dut.io.in(0).valid.poke(false.B)
      dut.io.out.valid.expect(false.B)
    }
  }
}
