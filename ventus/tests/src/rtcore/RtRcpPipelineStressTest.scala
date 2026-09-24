package rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec

class RtRcpPipelineStressTest extends AnyFreeSpec with ChiselScalatestTester {
  // Independent integer evaluation of the established Spike/ADR-0023 contract.
  private def reference(input: BigInt): BigInt = {
    val sign = input & BigInt("80000000", 16)
    val magnitude = input & BigInt("7fffffff", 16)
    val rawExp = ((input >> 23) & 255).toInt
    var mantissa = input & BigInt("7fffff", 16)
    if (magnitude == 0) return sign | BigInt("7f7fffff", 16)
    if (rawExp == 255) return if (mantissa == 0) sign else BigInt("7fc00000", 16)
    var exponent = rawExp - 127
    if (rawExp == 0) {
      val zeros = 23 - mantissa.bitLength
      mantissa = (mantissa << (zeros + 1)) & BigInt("7fffff", 16)
      exponent = -127 - zeros
    }
    val (c0, c1, c2) = RtRcpCoefficients.values((mantissa >> 16).toInt)
    val xl = mantissa & 65535
    val poly = c0 + ((-c1 * xl) >> 13) + ((c2 * ((xl * xl) >> 17)) >> 15)
    val biased = 126 - exponent
    if (biased >= 255) sign | BigInt("7f7fffff", 16)
    else if (biased > 0) sign | (BigInt(biased) << 23) | ((poly >> 2) & BigInt("7fffff", 16))
    else {
      val shift = 3 - biased
      val base = poly >> shift
      val remainder = poly & ((BigInt(1) << shift) - 1)
      val half = BigInt(1) << (shift - 1)
      val increment = remainder > half || (remainder == half && base.testBit(0))
      sign | (base + (if (increment) 1 else 0)).min(BigInt("00800000", 16))
    }
  }

  "two-cycle arithmetic groups retain ordering through bubbles, full stalls and reset" in {
    test(new RtFp32Reciprocal).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      val random = new scala.util.Random(9082026)
      val boundary = for {
        exponent <- Seq(0, 1, 2, 126, 127, 128, 252, 253, 254, 255)
        index <- 0 until 128
        residual <- Seq(0, 1, 65535)
      } yield (BigInt(exponent) << 23) | (BigInt(index) << 16) | residual
      val signed = boundary.zipWithIndex.map { case (x, i) =>
        if ((i & 1) == 0) x else x | BigInt("80000000", 16)
      }
      val allExponents = (0 until 256).flatMap(e => Seq(0, 1, 0x7fffff).map(m =>
        (BigInt(e) << 23) | m))
      val inputs = signed ++ allExponents ++ Seq.fill(2000)(BigInt(32, random))
      val expected = collection.mutable.Queue.empty[BigInt]
      var issued = 0
      var received = 0
      var cycle = 0
      var offer = false
      var stalled: Option[BigInt] = None
      dut.io.in.valid.poke(false.B)
      dut.io.in.bits.poke(0.U)
      dut.io.out.ready.poke(false.B)
      while ((issued < inputs.size || expected.nonEmpty) && cycle < inputs.size * 10) {
        if (!offer && issued < inputs.size) offer = random.nextInt(5) != 0
        val ready = cycle % 251 >= 31 && random.nextInt(4) != 0
        dut.io.in.valid.poke(offer.B)
        dut.io.in.bits.poke((if (issued < inputs.size) inputs(issued) else BigInt(0)).U)
        dut.io.out.ready.poke(ready.B)
        stalled.foreach { bits =>
          dut.io.out.valid.expect(true.B)
          dut.io.out.bits.expect(bits.U)
        }
        val outValid = dut.io.out.valid.peek().litToBoolean
        stalled = if (outValid && !ready) Some(dut.io.out.bits.peek().litValue) else None
        if (outValid && ready) {
          assert(expected.nonEmpty, "unsolicited or duplicated reciprocal result")
          dut.io.out.bits.expect(expected.dequeue().U)
          received += 1
        }
        if (offer && dut.io.in.ready.peek().litToBoolean) {
          expected.enqueue(reference(inputs(issued)))
          issued += 1
          offer = false
        }
        dut.clock.step()
        cycle += 1
      }
      assert(issued == inputs.size && received == inputs.size && expected.isEmpty)
      dut.io.in.valid.poke(true.B)
      dut.io.in.bits.poke("h3f800001".U)
      dut.io.out.ready.poke(false.B)
      dut.clock.step(12) // fill all groups, including a held final result
      dut.io.out.valid.expect(true.B)
      dut.io.in.ready.expect(false.B)
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)
      dut.io.in.valid.poke(false.B)
      dut.io.out.ready.poke(true.B)
      for (_ <- 0 until 10) {
        dut.io.out.valid.expect(false.B)
        dut.clock.step()
      }
      dut.io.in.valid.poke(true.B)
      dut.io.in.bits.poke("h00200001".U)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      dut.clock.step(6)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.expect(reference(BigInt("00200001", 16)).U)
      dut.clock.step()
      dut.io.out.valid.expect(false.B)
    }
  }
}
