/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, PriorityEncoder, Queue, RegEnable, Reverse, ShiftRegister}
import fudian.utils.Multiplier

private class RtRcpClassified extends Bundle {
  val sign = Bool()
  val exponent = SInt(10.W)
  val mantissa = UInt(23.W)
  val bypass = Bool()
  val bypassValue = UInt(32.W)
}

private class RtRcpSquared extends Bundle {
  val sign = Bool()
  val exponent = SInt(10.W)
  val xl = UInt(16.W)
  val xl2 = UInt(15.W)
  val c0 = UInt(26.W)
  val c1 = UInt(16.W)
  val c2 = UInt(12.W)
  val bypass = Bool()
  val bypassValue = UInt(32.W)
}

private class RtRcpProducts extends Bundle {
  val sign = Bool()
  val exponent = SInt(10.W)
  val c0 = UInt(26.W)
  val linear = UInt(32.W)
  val quadratic = UInt(27.W)
  val bypass = Bool()
  val bypassValue = UInt(32.W)
}

private class RtRcpPolynomial extends Bundle {
  val sign = Bool()
  val exponent = SInt(10.W)
  val value = UInt(27.W)
  val bypass = Bool()
  val bypassValue = UInt(32.W)
}

/** Lookup and square execute in parallel, as in the supplied UNFU organization.
  * Unlike its monolithic squarer, the existing Fudian signed Booth multiplier
  * has a compressor-tree cut plus a final product register. Zero-extending the
  * 16-bit residue to 17 bits makes the multiplication unsigned and exact.
  * Both internal cycles stall together; valid, coefficients and product cannot
  * drift when the next group or the final consumer applies backpressure.
  */
private class RtRcpLookupSquare extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtRcpClassified))
    val out = Decoupled(new RtRcpSquared)
  })
  private val valid = RegInit(VecInit(Seq.fill(2)(false.B)))
  private val advance = !valid(1) || io.out.ready
  io.in.ready := advance
  io.out.valid := valid(1)
  when(advance) {
    valid(0) := io.in.valid
    valid(1) := valid(0)
  }

  private val square = Module(new Multiplier(17, pipeAt = Seq(0)))
  square.io.a := Cat(0.U(1.W), io.in.bits.mantissa(15, 0))
  square.io.b := square.io.a
  square.io.regEnables(0) := advance
  private val product = RegEnable(square.io.result, advance)

  private val index = io.in.bits.mantissa(22, 16)
  private val c0Table = VecInit(RtRcpCoefficients.values.map(_._1.U(26.W)))
  // The linear sign is fixed at elaboration; apply it in the compressor row,
  // not with a wide negate on the multiplier's result path.
  private val c1Table = VecInit(RtRcpCoefficients.values.map(_._2.U(16.W)))
  private val c2Table = VecInit(RtRcpCoefficients.values.map(_._3.U(12.W)))
  private val metadata = Wire(new RtRcpSquared)
  metadata.sign := io.in.bits.sign
  metadata.exponent := io.in.bits.exponent
  metadata.xl := io.in.bits.mantissa(15, 0)
  metadata.xl2 := 0.U
  metadata.c0 := c0Table(index)
  metadata.c1 := c1Table(index)
  metadata.c2 := c2Table(index)
  metadata.bypass := io.in.bits.bypass
  metadata.bypassValue := io.in.bits.bypassValue
  io.out.bits := ShiftRegister(metadata, 2, advance)
  // Keep the old 15-bit, >>17 truncation (UNFU uses a different precision frame).
  io.out.bits.xl2 := product(31, 17)
}

private class RtRcpParallelProducts extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtRcpSquared))
    val out = Decoupled(new RtRcpProducts)
  })
  private val valid = RegInit(VecInit(Seq.fill(2)(false.B)))
  private val advance = !valid(1) || io.out.ready
  io.in.ready := advance
  io.out.valid := valid(1)
  when(advance) {
    valid(0) := io.in.valid
    valid(1) := valid(0)
  }

  private val linear = Module(new Multiplier(17, pipeAt = Seq(0)))
  linear.io.a := Cat(0.U(1.W), io.in.bits.c1)
  linear.io.b := Cat(0.U(1.W), io.in.bits.xl)
  linear.io.regEnables(0) := advance
  private val quadratic = Module(new Multiplier(17, pipeAt = Seq(0)))
  quadratic.io.a := io.in.bits.c2
  quadratic.io.b := io.in.bits.xl2
  quadratic.io.regEnables(0) := advance

  private val metadata = Wire(new RtRcpProducts)
  metadata.sign := io.in.bits.sign
  metadata.exponent := io.in.bits.exponent
  metadata.c0 := io.in.bits.c0
  metadata.linear := 0.U
  metadata.quadratic := 0.U
  metadata.bypass := io.in.bits.bypass
  metadata.bypassValue := io.in.bits.bypassValue
  io.out.bits := ShiftRegister(metadata, 2, advance)
  io.out.bits.linear := RegEnable(linear.io.result(31, 0), advance)
  io.out.bits.quadratic := RegEnable(quadratic.io.result(26, 0), advance)
}

object RtFp32Reciprocal {
  val latency = 7
}

/** FP32-only reciprocal structural adaptation of the supplied UNFU pipeline.
  *
  * Seven cycles, II=1 without stalls. Preserve the independently generated RT
  * LUT and all ADR-0016 numeric results, including nonzero subnormal normalization,
  * signed FP32_MAX saturation, signed infinity-to-zero and canonical NaN.
  * UNFU's FTZ/bias/LUT choices are deliberately not imported. The three small
  * multipliers use the existing Fudian implementation, not a second SFU library.
  */
class RtFp32Reciprocal extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(UInt(32.W)))
    val out = Decoupled(UInt(32.W))
  })

  // S0: classify and normalize. Only exact magnitude-zero is a zero input.
  private val input = io.in.bits
  private val sign = input(31)
  private val rawExponent = input(30, 23)
  private val rawMantissa = input(22, 0)
  private val magnitudeZero = input(30, 0) === 0.U
  private val exponentSpecial = rawExponent === "hff".U
  private val leadingZeros = PriorityEncoder(Reverse(rawMantissa))
  private val subnormalShift = leadingZeros + 1.U
  private val normalizedSignificand =
    (Cat(0.U(1.W), rawMantissa) << subnormalShift)(23, 0)

  private val s0Raw = Wire(Decoupled(new RtRcpClassified))
  s0Raw.valid := io.in.valid
  io.in.ready := s0Raw.ready
  s0Raw.bits.sign := sign
  s0Raw.bits.exponent := Mux(rawExponent === 0.U,
    -127.S(10.W) - leadingZeros.zext,
    rawExponent.zext - 127.S(10.W))
  s0Raw.bits.mantissa := Mux(rawExponent === 0.U,
    normalizedSignificand(22, 0), rawMantissa)
  s0Raw.bits.bypass := magnitudeZero || exponentSpecial
  s0Raw.bits.bypassValue := Mux(magnitudeZero,
    Cat(sign, "h7f7fffff".U(31.W)),
    Mux(rawMantissa.orR, "h7fc00000".U,
      Cat(sign, 0.U(31.W))))
  private val s0 = Queue(s0Raw, 1, pipe = true, flow = false)

  // S1/S2: lookup alongside two-cycle square; S3/S4: two-cycle products.
  private val lookupSquare = Module(new RtRcpLookupSquare)
  private val products = Module(new RtRcpParallelProducts)
  lookupSquare.io.in <> s0
  products.io.in <> lookupSquare.io.out

  // S5: constant alignment, one carry-save row, one carry-propagate adder.
  // floor(-L/8192) = ~floor(L/8192) + (L % 8192 == 0). The correction
  // occupies the otherwise-zero bit 0 of the carry row. There is no negate
  // or increment carry chain between the multiplier and its result register.
  private val p = products.io.out
  private val a = p.bits.c0.pad(27)
  private val b = ~(p.bits.linear >> 13).pad(27)
  private val c = (p.bits.quadratic >> 15).pad(27)
  private val sum = a ^ b ^ c
  private val carry = Cat(((a & b) | (a & c) | (b & c))(25, 0), !p.bits.linear(12, 0).orR)
  private val s5Raw = Wire(Decoupled(new RtRcpPolynomial))
  s5Raw.valid := p.valid
  p.ready := s5Raw.ready
  s5Raw.bits.sign := p.bits.sign
  s5Raw.bits.exponent := p.bits.exponent
  s5Raw.bits.value := sum + carry
  s5Raw.bits.bypass := p.bits.bypass
  s5Raw.bits.bypassValue := p.bits.bypassValue
  private val s5 = Queue(s5Raw, 1, pipe = true, flow = false)

  // S6: compose. A finite FP32 input has unbiased exponent <=127, hence a
  // subnormal reciprocal can only have biased exponent 0 or -1: the only
  // required polynomial shifts are 3 and 4. No 11-bit variable shift/mask tree.
  private val biasedExponent = 126.S(11.W) - s5.bits.exponent
  private val shiftFour = biasedExponent === -1.S
  private val value = s5.bits.value
  private val subnormalBase = Mux(shiftFour, value(26, 4), value(26, 3))
  private val guard = Mux(shiftFour, value(3), value(2))
  private val sticky = Mux(shiftFour, value(2, 0).orR, value(1, 0).orR)
  private val subnormalIncrement = guard && (sticky || subnormalBase(0))
  private val subnormalRounded = subnormalBase +& subnormalIncrement
  private val subnormalMagnitude = Mux(subnormalRounded >= "h00800000".U,
    "h00800000".U(31.W), subnormalRounded.pad(31))
  private val normalResult = Cat(s5.bits.sign,
    biasedExponent.asUInt(7, 0), value(24, 2))
  private val composedResult = Mux(biasedExponent >= 255.S,
    Cat(s5.bits.sign, "h7f7fffff".U(31.W)),
    Mux(biasedExponent > 0.S, normalResult,
      Cat(s5.bits.sign, subnormalMagnitude)))

  private val s6Raw = Wire(Decoupled(UInt(32.W)))
  s6Raw.valid := s5.valid
  s5.ready := s6Raw.ready
  s6Raw.bits := Mux(s5.bits.bypass, s5.bits.bypassValue, composedResult)
  private val s6 = Queue(s6Raw, 1, pipe = true, flow = false)
  io.out <> s6
}
