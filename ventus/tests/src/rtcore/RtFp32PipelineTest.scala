package play.rtcore

import chisel3._
import chisel3.util.Cat
import chiseltest._
import fudian.{FADD, FMUL}
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtFp32PipelineMiter extends Module {
  val io = IO(new Bundle {
    val valid, subtract = Input(Bool())
    val a, b = Input(UInt(32.W))
    val addValid, mulValid = Output(Bool())
    val add, mul, refAdd, refMul = Output(UInt(32.W))
  })
  val add = Module(new RtFp32AddPipeline)
  val mul = Module(new RtFp32MultiplyPipeline)
  val refAdd = Module(new FADD(8, 24))
  val refMul = Module(new FMUL(8, 24))
  add.io.valid := io.valid
  mul.io.valid := io.valid
  add.io.a := io.a; add.io.b := io.b; add.io.subtract := io.subtract
  mul.io.a := io.a; mul.io.b := io.b
  refAdd.io.a := io.a
  refAdd.io.b := Mux(io.subtract, Cat(~io.b(31), io.b(30, 0)), io.b)
  refAdd.io.rm := 0.U
  refMul.io.a := io.a; refMul.io.b := io.b; refMul.io.rm := 0.U
  io.addValid := add.io.resultValid; io.mulValid := mul.io.resultValid
  io.add := add.io.result; io.mul := mul.io.result
  io.refAdd := refAdd.io.result; io.refMul := refMul.io.result
}

class RtFp32PipelineTest extends AnyFreeSpec with ChiselScalatestTester {
  "registered Fudian operations are bit-exact across bubbles, specials and reset" in {
    test(new RtFp32PipelineMiter).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      val special = Seq("00000000", "80000000", "00000001", "007fffff", "00800000",
        "3f800000", "3f800001", "3f7fffff", "7f7fffff", "ff7fffff",
        "7f800000", "ff800000", "7fc12345", "7f800001", "bf800000")
        .map(BigInt(_, 16))
      val random = new scala.util.Random(812)
      // Adjacent/equal significands at every finite normal exponent stress
      // cancellation, LZA correction, the normal/subnormal boundary and the
      // new pre-round register. The miter keeps Fudian's exact NaN/zero bits.
      val cancellation = for {
        exponent <- 1 until 255
        fraction <- Seq(0, 1, 0x3fffff, 0x7ffffe)
        delta <- Seq(0, 1)
        negative <- Seq(false, true)
      } yield {
        val sign = if (negative) BigInt(1) << 31 else BigInt(0)
        val a = sign | (BigInt(exponent) << 23) | fraction
        (a, a + delta, true, true)
      }
      val cases = (for (a <- special; b <- special; sub <- Seq(false, true))
        yield (a, b, sub, true)) ++ cancellation ++ (0 until 2500).map { i =>
        (BigInt(32, random), BigInt(32, random), random.nextBoolean(), i % 5 != 0)
      }
      val adds = collection.mutable.Queue.fill(RtFp32Pipeline.addLatency)(Option.empty[BigInt])
      val muls = collection.mutable.Queue.fill(RtFp32Pipeline.multiplyLatency)(Option.empty[BigInt])
      def check(expected: Option[BigInt], valid: Bool, value: UInt): Unit = {
        valid.expect(expected.nonEmpty.B)
        expected.foreach(v => value.expect(v.U))
      }
      for ((a, b, subtract, valid) <- cases ++ Seq.fill(8)((BigInt(0), BigInt(0), false, false))) {
        dut.io.a.poke(a.U); dut.io.b.poke(b.U)
        dut.io.subtract.poke(subtract.B); dut.io.valid.poke(valid.B)
        check(adds.dequeue(), dut.io.addValid, dut.io.add)
        check(muls.dequeue(), dut.io.mulValid, dut.io.mul)
        adds.enqueue(if (valid) Some(dut.io.refAdd.peek().litValue) else None)
        muls.enqueue(if (valid) Some(dut.io.refMul.peek().litValue) else None)
        dut.clock.step()
      }
      dut.io.valid.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(true.B); dut.clock.step(); dut.reset.poke(false.B)
      dut.io.valid.poke(false.B)
      for (_ <- 0 until 8) {
        dut.io.addValid.expect(false.B); dut.io.mulValid.expect(false.B)
        dut.clock.step()
      }
    }
  }
}
