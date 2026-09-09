/* RT-local pipeline wrappers; Fudian arithmetic and RNE semantics unchanged. */
package rtcore

import chisel3._
import chisel3.util.{Cat, ShiftRegister}
import fudian._
import fudian.utils.Multiplier

object RtFp32Pipeline {
  val addLatency = 4
  val multiplyLatency = 7
}

/** Fixed-latency, II=1 operation stream. Consumers reserve result destinations
  * before launch, so there is no downstream ready chain through arithmetic.
  * Invalid cycles never constitute a result; payload registers need no reset.
  */
class RtFp32AddPipeline extends Module {
  val io = IO(new Bundle {
    val valid = Input(Bool())
    val a, b = Input(UInt(32.W))
    val subtract = Input(Bool())
    val resultValid = Output(Bool())
    val result = Output(UInt(32.W))
  })
  private val a = RegNext(io.a)
  private val b = RegNext(Mux(io.subtract, Cat(~io.b(31), io.b(30, 0)), io.b))
  private val s1 = Module(new FCMA_ADD_s1(8, 24, 24))
  private val s2 = Module(new FCMA_ADD_s2(8, 24, 24))
  s1.io.a := a
  s1.io.b := b
  s1.io.rm := 0.U
  s1.io.b_inter_valid := false.B
  s1.io.b_inter_flags := 0.U.asTypeOf(s1.io.b_inter_flags)
  private val aligned = RegNext(s1.io.out)
  // Split Fudian s2 at its pre-round boundary without changing the vendor
  // implementation or RNE bits. Evaluate its far-path addition and near-path
  // normalization here; constant-neutral inputs make the original s2 repeat
  // neither operation after the register. Special-case/sign metadata advances
  // with exactly the same enable/latency as the significands.
  private val normalized = WireInit(aligned)
  private val farSum = Cat(0.U(1.W), aligned.far_sig_a, 0.U(3.W)) + aligned.far_sig_b
  normalized.far_sig_a := 0.U
  normalized.far_sig_b := farSum
  private val nearShifted = (aligned.near_path_sig_raw << aligned.near_path_lzc)(24, 0)
  normalized.near_path_sig_raw := Mux(aligned.near_path_lza_error,
    Cat(nearShifted(23, 0), 0.U(1.W)), nearShifted)
  normalized.near_path_out.exp := Mux(aligned.near_path_int_bit,
    aligned.near_path_out.exp - aligned.near_path_lzc - aligned.near_path_lza_error, 0.U)
  normalized.near_path_lzc := 0.U
  normalized.near_path_lza_error := false.B
  normalized.near_path_int_bit := true.B
  s2.io.in := RegNext(normalized)
  io.result := RegNext(s2.io.result)
  io.resultValid := ShiftRegister(io.valid, RtFp32Pipeline.addLatency, false.B, true.B)
}

class RtFp32MultiplyPipeline extends Module {
  val io = IO(new Bundle {
    val valid = Input(Bool())
    val a, b = Input(UInt(32.W))
    val resultValid = Output(Bool())
    val result = Output(UInt(32.W))
  })
  private val a = RegNext(io.a)
  private val b = RegNext(io.b)
  private val s1 = Module(new FMUL_s1(8, 24))
  private val s2 = Module(new FMUL_s2(8, 24))
  private val s3 = Module(new FMUL_s3(8, 24))
  s1.io.a := a
  s1.io.b := b
  s1.io.rm := 0.U
  private val metadata = RegNext(s1.io.out)
  // 24 unsigned significand bits padded to 25, exactly as Fudian FMUL.
  private val multiplier = Module(new Multiplier(25, pipeAt = Seq(0, 2)))
  multiplier.io.a := RegNext(RawFloat.fromUInt(a, 8, 24).sig)
  multiplier.io.b := RegNext(RawFloat.fromUInt(b, 8, 24).sig)
  multiplier.io.regEnables.foreach(_ := true.B)
  private val product = RegNext(multiplier.io.result(47, 0))
  s2.io.in := RegNext(ShiftRegister(metadata, 2))
  s2.io.prod := product
  s3.io.in := RegNext(s2.io.out)
  io.result := RegNext(s3.io.result)
  io.resultValid := ShiftRegister(io.valid, RtFp32Pipeline.multiplyLatency, false.B, true.B)
}
