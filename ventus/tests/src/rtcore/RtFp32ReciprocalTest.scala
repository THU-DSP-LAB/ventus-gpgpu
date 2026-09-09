/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec

class RtFp32ReciprocalTest extends AnyFreeSpec with ChiselScalatestTester {
  "RCP adapter preserves signed boundaries, subnormals, and pipeline order" in {
    test(new RtFp32Reciprocal).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      val vectors = Seq(
        "00000000" -> "7f7fffff",
        "80000000" -> "ff7fffff",
        "00000001" -> "7f7fffff",
        "80000001" -> "ff7fffff",
        "00200000" -> "7f7fffff",
        "00200001" -> "7f7ffff7",
        "007fffff" -> "7e800001",
        "807fffff" -> "fe800001",
        "3f000000" -> "3fffffff",
        "3f800000" -> "3f7fffff",
        "bf800000" -> "bf7fffff",
        "40000000" -> "3effffff",
        "7f7fffff" -> "00200000",
        "ff7fffff" -> "80200000",
        "7f800000" -> "00000000",
        "ff800000" -> "80000000",
        "7fc12345" -> "7fc00000")
      val inputs = vectors.map { case (input, _) => BigInt(input, 16) }
      val expected = vectors.map { case (_, output) => BigInt(output, 16) }

      dut.io.in.valid.poke(false.B)
      dut.io.in.bits.poke(0.U)
      dut.io.out.ready.poke(true.B)
      dut.clock.step()

      var issued = 0
      var captured = 0
      var cycles = 0
      while (captured < vectors.length && cycles < 80) {
        val driving = issued < inputs.length
        dut.io.in.valid.poke(driving.B)
        dut.io.in.bits.poke((if (driving) inputs(issued) else BigInt(0)).U)

        if (driving && dut.io.in.ready.peek().litToBoolean)
          issued += 1
        if (dut.io.out.valid.peek().litToBoolean) {
          if (captured == 0) assert(cycles == 7, s"RCP latency was $cycles, expected 7")
          dut.io.out.bits.expect(expected(captured).U)
          captured += 1
        }
        dut.clock.step()
        cycles += 1
      }

      assert(issued == vectors.length)
      assert(captured == vectors.length)
      assert(cycles == vectors.length + 7,
        s"seven-stage RCP failed full-throughput bound: $cycles cycles")
    }
  }

  "RCP adapter holds its result and propagates backpressure" in {
    test(new RtFp32Reciprocal).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      dut.io.in.valid.poke(true.B)
      dut.io.in.bits.poke("h3f800000".U)
      dut.io.out.ready.poke(false.B)
      while (!dut.io.in.ready.peek().litToBoolean)
        dut.clock.step()
      dut.clock.step()
      dut.io.in.valid.poke(false.B)

      var waited = 0
      while (!dut.io.out.valid.peek().litToBoolean && waited < 20) {
        dut.clock.step()
        waited += 1
      }
      assert(dut.io.out.valid.peek().litToBoolean)
      dut.io.out.bits.expect("h3f7fffff".U)
      dut.clock.step(3)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.expect("h3f7fffff".U)
      dut.io.out.ready.poke(true.B)
      dut.clock.step()
      dut.io.out.valid.expect(false.B)
    }
  }
}
