package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtFp32CompareHarness extends RtComputeUnitBase {
  val io = IO(new Bundle {
    val a, b = Input(UInt(32.W))
    val lt, le = Output(Bool())
    val min, max = Output(UInt(32.W))
  })
  io.lt := fpLt(io.a, io.b)
  io.le := fpLe(io.a, io.b)
  io.min := fpMin(io.a, io.b)
  io.max := fpMax(io.a, io.b)
}

class RtFp32CompareTest extends AnyFreeSpec with ChiselScalatestTester {
  "parallel magnitude compare preserves ordered keys including NaNs and signed zero" in {
    test(new RtFp32CompareHarness) { dut =>
      val mask = BigInt("ffffffff", 16)
      def nan(a: BigInt): Boolean = (a & 0x7fffffffL) > 0x7f800000L
      def key(a: BigInt): BigInt = if (a.testBit(31)) a ^ mask else a ^ 0x80000000L
      val special = Seq("00000000", "80000000", "00000001", "80000001",
        "007fffff", "807fffff", "00800000", "80800000", "3f800000",
        "bf800000", "7f7fffff", "ff7fffff", "7f800000", "ff800000",
        "7f800001", "ff800001", "7fc12345", "ffc12345").map(BigInt(_, 16))
      val rng = new scala.util.Random(909)
      val cases = (for (a <- special; b <- special) yield (a, b)) ++
        (0 until 10000).map(_ => (BigInt(32, rng), BigInt(32, rng)))
      for ((a, b) <- cases) {
        val zeroPair = (a & 0x7fffffffL) == 0 && (b & 0x7fffffffL) == 0
        val ordered = !nan(a) && !nan(b)
        val less = ordered && !zeroPair && key(a) < key(b)
        val equal = ordered && (a == b || zeroPair)
        dut.io.a.poke(a.U); dut.io.b.poke(b.U)
        dut.io.lt.expect(less.B); dut.io.le.expect((less || equal).B)
        dut.io.min.expect((if (less) a else b).U)
        dut.io.max.expect((if (less) b else a).U)
      }
    }
  }
}
