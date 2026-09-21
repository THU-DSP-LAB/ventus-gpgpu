/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chisel3.util.{Decoupled, DecoupledIO}
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

private class RtNodeFunctionalResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val payload = new RtNodeResultPayload
}

private class RtNodeFunctionalHarness(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtNodeOperand(params)))
    val out = Decoupled(new RtNodeFunctionalResult(params))
  })
  private val unit = Module(new RtNodeUnit(params))
  unit.io.in <> io.in
  io.out.valid := unit.io.out.valid
  io.out.bits.header := unit.io.out.bits.header
  io.out.bits.payload := unit.io.out.bits.payload
  unit.io.out.ready := io.out.ready
}

private class RtPrimitiveFunctionalResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val payload = new RtPrimitiveResultPayload
}

private class RtPrimitiveFunctionalHarness(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtPrimitiveOperand(params)))
    val out = Decoupled(new RtPrimitiveFunctionalResult(params))
  })
  private val unit = Module(new RtPrimitiveUnit(params))
  unit.io.in <> io.in
  io.out.valid := unit.io.out.valid
  io.out.bits.header := unit.io.out.bits.header
  io.out.bits.payload := unit.io.out.bits.payload
  unit.io.out.ready := io.out.ready
}

private class RtInstanceFunctionalResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val payload = new RtInstanceEnterPayload
}

private class RtInstanceFunctionalHarness(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtInstanceOperand(params)))
    val out = Decoupled(new RtInstanceFunctionalResult(params))
  })
  private val unit = Module(new RtInstanceUnit(params))
  unit.io.in <> io.in
  io.out.valid := unit.io.out.valid
  io.out.bits.header := unit.io.out.bits.header
  io.out.bits.payload := unit.io.out.bits.payload.asTypeOf(new RtInstanceEnterPayload)
  unit.io.out.ready := io.out.ready
}

class RtTraversalComputeTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(
    requestEntryCount = 8,
    warpCount = 2,
    laneCount = 8,
    issueLanesPerBeat = 4,
    bankCount = 4,
    boundaryEntryCount = 2,
    forwardSlotCount = 2
  )

  private def fp(value: Float): BigInt =
    BigInt(java.lang.Float.floatToRawIntBits(value) & 0xffffffffL)

  private def word(line: BigInt, offset: Int, value: BigInt): BigInt = {
    val mask = BigInt("ffffffff", 16) << (offset * 8)
    (line & ~mask) | ((value & BigInt("ffffffff", 16)) << (offset * 8))
  }

  private def dword(line: BigInt, offset: Int, value: BigInt): BigInt = {
    val mask = BigInt("ffffffffffffffff", 16) << (offset * 8)
    (line & ~mask) | ((value & BigInt("ffffffffffffffff", 16)) << (offset * 8))
  }

  private def stack(
    count: Int,
    top: Int = 0,
    crossAs: Boolean = false,
    currentValid: Boolean = false,
    currentSlot: Int = 0
  ): BigInt = BigInt(count) | (BigInt(top) << 3) |
    (if (crossAs) BigInt(1) << 6 else BigInt(0)) |
    (if (currentValid) BigInt(1) << 9 else BigInt(0)) |
    (BigInt(currentSlot) << 10)

  private def initialize(in: DecoupledIO[_ <: RtComputeOperand], outReady: Bool): Unit = {
    in.valid.poke(false.B)
    in.bits.requestControlIndex.poke(3.U)
    in.bits.stackControl.poke(0.U)
    in.bits.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    in.bits.privateData.poke(0.U)
    in.bits.globalData.poke(0.U)
    in.bits match {
      case instance: RtInstanceOperand => instance.auxiliaryData.poke(0.U)
      case _ =>
    }
    in.bits.selectedFrontierEntry.poke(0.U)
    in.bits.diagnosticOverride.poke(false.B)
    in.bits.resultKindCandidate.poke(0.U)
    in.bits.rawPayload.poke(0.U)
    in.bits.accessFault.poke(false.B)
    in.bits.faultClass.poke(0.U)
    outReady.poke(false.B)
  }

  private def submit(in: DecoupledIO[_ <: RtComputeOperand], clock: Clock): Unit = {
    in.valid.poke(true.B)
    in.ready.expect(true.B)
    clock.step()
    in.valid.poke(false.B)
  }

  private def waitFor(valid: Bool, clock: Clock, limit: Int = 600): Int = {
    var cycles = 0
    while (!valid.peek().litToBoolean && cycles < limit) {
      clock.step()
      cycles += 1
    }
    assert(valid.peek().litToBoolean, s"functional RT unit did not finish within $limit cycles")
    cycles
  }

  "Node decodes Box4 bytes, intersects slabs, and sorts near-first" in {
    test(new RtNodeFunctionalHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      var privateLine = BigInt(0)
      privateLine = word(privateLine, 0x30, fp(0.0f))
      privateLine = word(privateLine, 0x34, fp(10.0f))
      privateLine = word(privateLine, 0x3c, BigInt(6 << 14))
      for (axis <- 0 until 3) {
        privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
        privateLine = word(privateLine, 0x4c + axis * 4, fp(1.0f))
      }

      var box = BigInt(0)
      box = word(box, 0x00, BigInt("00000081", 16))
      box = word(box, 0x04, BigInt("00000102", 16))
      box = word(box, 0x08, BigInt("ffffffff", 16))
      box = word(box, 0x0c, BigInt("ffffffff", 16))
      box = word(box, 0x70, BigInt("ffffffff", 16))
      box |= BigInt("ff", 16) << (0x74 * 8)
      box |= BigInt(1) << (0x75 * 8)
      for (child <- 0 until 2) {
        val xmin = if (child == 0) 1.0f else 3.0f
        val xmax = if (child == 0) 2.0f else 4.0f
        box = word(box, 0x10 + child * 4, fp(xmin))
        box = word(box, 0x20 + child * 4, fp(-1.0f))
        box = word(box, 0x30 + child * 4, fp(-1.0f))
        box = word(box, 0x40 + child * 4, fp(xmax))
        box = word(box, 0x50 + child * 4, fp(1.0f))
        box = word(box, 0x60 + child * 4, fp(1.0f))
      }

      dut.io.in.bits.privateData.poke(privateLine.U)
      dut.io.in.bits.globalData.poke(box.U)
      dut.io.in.bits.selectedFrontierEntry.poke(BigInt("81", 16).U)
      submit(dut.io.in, dut.clock)
      val cycles = waitFor(dut.io.out.valid, dut.clock)
      assert(cycles == 20,
        s"two-child Node should complete in 20 cycles, observed $cycles")

      dut.io.out.bits.header.resultKind.expect(RtNodeResultKind.MultiChildValue.U)
      dut.io.out.bits.payload.childCount.expect(2.U)
      dut.io.out.bits.payload.childValidMask.expect("b0011".U)
      dut.io.out.bits.payload.child(0).childRef.expect("h81".U)
      dut.io.out.bits.payload.child(0).nearTBits.expect(fp(1.0f).U)
      dut.io.out.bits.payload.child(0).domain.expect(false.B)
      dut.io.out.bits.payload.child(1).childRef.expect("h102".U)
      dut.io.out.bits.payload.child(1).nearTBits.expect(fp(3.0f).U)
    }
  }

  "Node pipeline tags survive one through four active children and request reuse" in {
    test(new RtNodeFunctionalHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      var privateLine = word(BigInt(0), 0x34, fp(10.0f))
      privateLine = word(privateLine, 0x3c, BigInt(6 << 14))
      for (axis <- 0 until 3)
        privateLine = word(privateLine, 0x4c + axis * 4, fp(1.0f))
      for (count <- 1 to 4) {
        var box = word(BigInt(0), 0x70, BigInt("ffffffff", 16)) |
          (BigInt("ff", 16) << (0x74 * 8)) | (BigInt(1) << (0x75 * 8))
        for (child <- 0 until 4) {
          box = word(box, child * 4,
            if (child < count) BigInt((child + 1) * 128 + 2) else BigInt("ffffffff", 16))
          for (axis <- 0 until 3) {
            box = word(box, 0x10 + axis * 16 + child * 4,
              fp(if (axis == 0) (2 * child + 1).toFloat else -1.0f))
            box = word(box, 0x40 + axis * 16 + child * 4,
              fp(if (axis == 0) (2 * child + 2).toFloat else 1.0f))
          }
        }
        dut.io.in.bits.requestControlIndex.poke((count - 1).U)
        dut.io.in.bits.privateData.poke(privateLine.U)
        dut.io.in.bits.globalData.poke(box.U)
        dut.io.in.bits.selectedFrontierEntry.poke(0x81.U)
        submit(dut.io.in, dut.clock)
        val cycles = waitFor(dut.io.out.valid, dut.clock)
        assert(cycles == 3 * count + 14, s"Node $count children took $cycles cycles")
        dut.io.out.bits.header.requestControlIndex.expect((count - 1).U)
        dut.io.out.bits.payload.childCount.expect(count.U)
        for (child <- 0 until count) {
          dut.io.out.bits.payload.child(child).childRef.expect(((child + 1) * 128 + 2).U)
          dut.io.out.bits.payload.child(child).nearTBits.expect(fp((2 * child + 1).toFloat).U)
        }
        dut.clock.step(4)
        dut.io.out.valid.expect(true.B)
        dut.io.out.bits.payload.childCount.expect(count.U)
        dut.io.out.ready.poke(true.B)
        dut.clock.step()
        dut.io.out.ready.poke(false.B)
      }
    }
  }

  "Node broad phase keeps the exact tmax boundary and rejects only its FP32 successor" in {
    test(new RtNodeFunctionalHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      var privateLine = BigInt(0)
      privateLine = word(privateLine, 0x30, fp(0.0f))
      privateLine = word(privateLine, 0x34, BigInt("3f800000", 16))
      privateLine = word(privateLine, 0x3c, BigInt(3 << 14))
      for (axis <- 0 until 3) {
        privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
        privateLine = word(privateLine, 0x4c + axis * 4,
          if (axis == 2) fp(1.0f) else BigInt("7f7fffff", 16))
      }

      def run(nearBits: BigInt, expectedKind: Int): Unit = {
        var box = BigInt(0)
        box = word(box, 0x00, BigInt("84", 16))
        for (child <- 1 until 4) {
          box = word(box, child * 4, BigInt("ffffffff", 16))
        }
        Seq(fp(-1.0f), fp(-1.0f), nearBits).zipWithIndex.foreach {
          case (value, axis) =>
            box = word(box, 0x10 + axis * 0x10, value)
        }
        Seq(fp(1.0f), fp(1.0f), fp(2.0f)).zipWithIndex.foreach {
          case (value, axis) =>
            box = word(box, 0x40 + axis * 0x10, value)
        }
        box = word(box, 0x70, BigInt("ffffffff", 16))
        box |= BigInt("ff", 16) << (0x74 * 8)
        box |= BigInt(1) << (0x75 * 8)

        dut.io.in.bits.privateData.poke(privateLine.U)
        dut.io.in.bits.globalData.poke(box.U)
        dut.io.in.bits.selectedFrontierEntry.poke(BigInt("81", 16).U)
        submit(dut.io.in, dut.clock)
        val cycles = waitFor(dut.io.out.valid, dut.clock)
        assert(cycles == 17,
          s"one-child Node should complete in 17 cycles, observed $cycles")
        dut.io.out.bits.header.resultKind.expect(expectedKind.U)
        dut.io.out.ready.poke(true.B)
        dut.clock.step()
        dut.io.out.ready.poke(false.B)
      }

      run(BigInt("3f7fffff", 16), RtNodeResultKind.SingleChildValue)
      run(BigInt("3f800000", 16), RtNodeResultKind.SingleChildValue)
      run(BigInt("3f800001", 16), RtNodeResultKind.NoChildValue)
    }
  }

  "Primitive uses one determinant reciprocal to produce an opaque triangle hit" in {
    test(new RtPrimitiveFunctionalHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      var privateLine = BigInt(0)
      privateLine = word(privateLine, 0x30, fp(0.0f))
      privateLine = word(privateLine, 0x34, fp(10.0f))
      privateLine = word(privateLine, 0x38, BigInt(1)) // force opaque
      privateLine = dword(privateLine, 0x58, BigInt("81000000", 16))
      Seq(0.25f, 0.25f, 0.0f).zipWithIndex.foreach { case (value, axis) =>
        privateLine = word(privateLine, 0x40 + axis * 4, fp(value))
      }
      Seq(0.0f, 0.0f, 1.0f).zipWithIndex.foreach { case (value, axis) =>
        privateLine = word(privateLine, 0x60 + axis * 4, fp(value))
      }

      var triangle = BigInt(0)
      val vertices = Seq(
        Seq(0.0f, 0.0f, 1.0f),
        Seq(1.0f, 0.0f, 1.0f),
        Seq(0.0f, 1.0f, 1.0f))
      for (vertex <- vertices.indices; axis <- 0 until 3) {
        triangle = word(triangle, vertex * 0x0c + axis * 4, fp(vertices(vertex)(axis)))
      }
      triangle = word(triangle, 0x24, BigInt(7))
      triangle = word(triangle, 0x28, BigInt(11))
      triangle = dword(triangle, 0x38, BigInt("123456789abcdef0", 16))

      dut.io.in.bits.privateData.poke(privateLine.U)
      dut.io.in.bits.globalData.poke(triangle.U)
      dut.io.in.bits.selectedFrontierEntry.poke("h82".U)
      submit(dut.io.in, dut.clock)
      val cycles = waitFor(dut.io.out.valid, dut.clock)
      assert(cycles == 64,
        s"dependency-scheduled triangle should complete in 64 cycles, observed $cycles")

      dut.io.out.bits.header.resultKind.expect(RtPrimitiveResultKind.OpaqueCommitValue.U)
      dut.io.out.bits.payload.hitTBits.expect(BigInt("3f7fffff", 16).U)
      dut.io.out.bits.payload.baryUBits.expect(BigInt("3e7fffff", 16).U)
      dut.io.out.bits.payload.baryVBits.expect(BigInt("3e7fffff", 16).U)
      dut.io.out.bits.payload.geometryIndex.expect(11.U)
      dut.io.out.bits.payload.primitiveIndex.expect(7.U)
      dut.io.out.bits.payload.primitiveRef.expect("h81000080".U)
    }
  }

  "Primitive accepts a finite nonzero determinant below the old Spike epsilon" in {
    test(new RtPrimitiveFunctionalHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      var privateLine = BigInt(0)
      privateLine = word(privateLine, 0x30, fp(0.0f))
      privateLine = word(privateLine, 0x34, fp(2.0f))
      privateLine = word(privateLine, 0x38, 1) // force opaque
      for (axis <- 0 until 3) {
        privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
        privateLine = word(privateLine, 0x60 + axis * 4,
          if (axis == 2) fp(1.0f) else fp(0.0f))
      }

      // The x edge is exactly 2^-24, so |det| is finite and nonzero but
      // smaller than Spike's former arbitrary 1e-7 rejection threshold.
      // The ray crosses the triangle at u=v=0.25 and t=1.
      var triangle = BigInt(0)
      val vertices = Seq(
        Seq(BigInt("b2800000", 16), fp(-0.25f), fp(1.0f)),
        Seq(BigInt("33400000", 16), fp(-0.25f), fp(1.0f)),
        Seq(BigInt("b2800000", 16), fp(0.75f), fp(1.0f)))
      for (vertex <- vertices.indices; axis <- 0 until 3) {
        triangle = word(triangle, vertex * 0x0c + axis * 4,
          vertices(vertex)(axis))
      }

      dut.io.in.bits.privateData.poke(privateLine.U)
      dut.io.in.bits.globalData.poke(triangle.U)
      dut.io.in.bits.selectedFrontierEntry.poke(2.U)
      submit(dut.io.in, dut.clock)
      waitFor(dut.io.out.valid, dut.clock)

      dut.io.out.bits.header.resultKind.expect(
        RtPrimitiveResultKind.OpaqueCommitValue.U)
      dut.io.out.bits.payload.hitTBits.expect(BigInt("3f7fffff", 16).U)
      dut.io.out.bits.payload.baryUBits.expect(BigInt("3e7fffff", 16).U)
      dut.io.out.bits.payload.baryVBits.expect(BigInt("3e7fffff", 16).U)
    }
  }

  "fixed triangle candidates use strict FP32 lower and upper ray bounds" in {
    test(new RtPrimitiveFunctionalHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)

      def run(tMinBits: BigInt, tMaxBits: BigInt, triangleZBits: BigInt,
              expectedKind: Int): Unit = {
        var privateLine = BigInt(0)
        privateLine = word(privateLine, 0x30, tMinBits)
        privateLine = word(privateLine, 0x34, tMaxBits)
        privateLine = word(privateLine, 0x38, 1) // force opaque
        for (axis <- 0 until 3) {
          privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
          privateLine = word(privateLine, 0x60 + axis * 4,
            if (axis == 2) fp(1.0f) else fp(0.0f))
        }

        var triangle = BigInt(0)
        val vertices = Seq(
          Seq(fp(-1.0f), fp(-1.0f), triangleZBits),
          Seq(fp(1.0f), fp(-1.0f), triangleZBits),
          Seq(fp(0.0f), fp(1.0f), triangleZBits))
        for (vertex <- vertices.indices; axis <- 0 until 3) {
          triangle = word(triangle, vertex * 0x0c + axis * 4,
            vertices(vertex)(axis))
        }
        triangle = word(triangle, 0x24, 7)
        triangle = word(triangle, 0x28, 11)

        dut.io.in.bits.privateData.poke(privateLine.U)
        dut.io.in.bits.globalData.poke(triangle.U)
        dut.io.in.bits.selectedFrontierEntry.poke(2.U)
        submit(dut.io.in, dut.clock)
        val cycles = waitFor(dut.io.out.valid, dut.clock)
        assert(cycles == 64,
          s"dependency-scheduled triangle should complete in 64 cycles, observed $cycles")
        dut.io.out.bits.header.resultKind.expect(expectedKind.U)
        dut.io.out.ready.poke(true.B)
        dut.clock.step()
        dut.io.out.ready.poke(false.B)
      }

      val noCandidate = RtPrimitiveResultKind.NoCandidateValue
      val opaque = RtPrimitiveResultKind.OpaqueCommitValue
      run(fp(0.0f), BigInt("3f800000", 16),
        BigInt("3f7fffff", 16), opaque)
      // The strict bounds apply to the computed FP32 t.  The reciprocal
      // adapter is one ULP below exact at det=4, so these source-plane
      // boundaries move by one source ULP without relaxing the comparison.
      run(fp(0.0f), BigInt("3f800000", 16),
        BigInt("3f800000", 16), opaque)
      run(fp(0.0f), BigInt("3f800000", 16),
        BigInt("3f800001", 16), noCandidate)
      run(BigInt("3f800000", 16), fp(2.0f),
        BigInt("3f7fffff", 16), noCandidate)
      run(BigInt("3f800000", 16), fp(2.0f),
        BigInt("3f800000", 16), noCandidate)
      run(BigInt("3f800000", 16), fp(2.0f),
        BigInt("3f800001", 16), noCandidate)
      run(BigInt("3f800000", 16), fp(2.0f),
        BigInt("3f800002", 16), opaque)
    }
  }

  "procedural AABB broad phase keeps equal tmax after an earlier commit" in {
    test(new RtPrimitiveFunctionalHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)

      def run(nearBits: BigInt, expectedKind: Int): Unit = {
        var privateLine = BigInt(0)
        privateLine = word(privateLine, 0x30, fp(0.0f))
        privateLine = word(privateLine, 0x34, BigInt("3f800000", 16))
        privateLine = word(privateLine, 0x3c,
          BigInt(1 << 8) | BigInt(3 << 14))
        for (axis <- 0 until 3) {
          privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
          privateLine = word(privateLine, 0x4c + axis * 4,
            if (axis == 2) fp(1.0f) else BigInt("7f7fffff", 16))
        }

        var aabb = BigInt(0)
        Seq(fp(-1.0f), fp(-1.0f), nearBits).zipWithIndex.foreach {
          case (value, axis) => aabb = word(aabb, axis * 4, value)
        }
        Seq(fp(1.0f), fp(1.0f), fp(2.0f)).zipWithIndex.foreach {
          case (value, axis) => aabb = word(aabb, 0x0c + axis * 4, value)
        }
        aabb = word(aabb, 0x18, 7)
        aabb = word(aabb, 0x1c, 11)
        aabb = word(aabb, 0x2c, 0)

        dut.io.in.bits.privateData.poke(privateLine.U)
        dut.io.in.bits.globalData.poke(aabb.U)
        dut.io.in.bits.selectedFrontierEntry.poke(4.U)
        submit(dut.io.in, dut.clock)
        val cycles = waitFor(dut.io.out.valid, dut.clock)
        assert(cycles == 21,
          s"procedural AABB should complete in 21 cycles, observed $cycles")
        dut.io.out.bits.header.resultKind.expect(expectedKind.U)
        dut.io.out.ready.poke(true.B)
        dut.clock.step()
        dut.io.out.ready.poke(false.B)
      }

      run(BigInt("3f7fffff", 16),
        RtPrimitiveResultKind.IntersectionBoundaryValue)
      run(BigInt("3f800000", 16),
        RtPrimitiveResultKind.IntersectionBoundaryValue)
      run(BigInt("3f800001", 16),
        RtPrimitiveResultKind.NoCandidateValue)
    }
  }

  "Instance transforms an entering ray and emits the referenced BLAS root" in {
    test(new RtInstanceFunctionalHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      var privateLine = BigInt(0)
      Seq(1.0f, 2.0f, 3.0f).zipWithIndex.foreach { case (value, axis) =>
        privateLine = word(privateLine, 0x40 + axis * 4, fp(value))
      }
      Seq(1.0f, 2.0f, 4.0f).zipWithIndex.foreach { case (value, axis) =>
        privateLine = word(privateLine, 0x60 + axis * 4, fp(value))
      }
      privateLine = word(privateLine, 0x3c, BigInt("000000ff", 16))
      privateLine = dword(privateLine, 0x58, BigInt("0000000090000000", 16))

      var instance = BigInt(0)
      instance = dword(instance, 0x00, BigInt("0000000080001000", 16))
      instance = word(instance, 0x08, BigInt("00123456", 16))
      instance = word(instance, 0x0c, BigInt("000000ff", 16))
      instance = word(instance, 0x10, BigInt(9))
      instance = word(instance, 0x14, BigInt(0))
      instance = word(instance, 0x18, BigInt(5))
      // Non-diagonal rows exercise independent multiply/add launches without
      // relying on the identity matrix's many zero-valued terms.
      val transform = Seq(
        2.0f, 1.0f, 0.0f, 1.0f,
        0.0f, 4.0f, 1.0f, 2.0f,
        1.0f, 0.0f, 8.0f, 3.0f)
      transform.zipWithIndex.foreach { case (value, element) =>
        instance = word(instance, 0x50 + element * 4, fp(value))
      }

      var header = BigInt(0)
      header = word(header, 0x00, BigInt("53415456", 16))
      header = word(header, 0x04, BigInt("00500002", 16))
      header = word(header, 0x08, BigInt(1))
      header = word(header, 0x10, BigInt("00000081", 16))
      header = word(header, 0x14, BigInt(1))
      header = word(header, 0x18, BigInt(80))
      header = word(header, 0x1c, BigInt(176))

      dut.io.in.bits.stackControl.poke(stack(0, currentValid = true).U)
      dut.io.in.bits.privateData.poke(privateLine.U)
      dut.io.in.bits.globalData.poke(instance.U)
      dut.io.in.bits.auxiliaryData.poke(header.U)
      dut.io.in.bits.selectedFrontierEntry.poke("h83".U)
      submit(dut.io.in, dut.clock)
      waitFor(dut.io.out.valid, dut.clock)

      dut.io.out.bits.header.resultKind.expect(RtInstanceResultKind.EnterBlasValue.U)
      dut.io.out.bits.payload.objectOrigin(0).expect(fp(5.0f).U)
      dut.io.out.bits.payload.objectOrigin(1).expect(fp(13.0f).U)
      dut.io.out.bits.payload.objectOrigin(2).expect(fp(28.0f).U)
      dut.io.out.bits.payload.objectDirection(0).expect(fp(4.0f).U)
      dut.io.out.bits.payload.objectDirection(1).expect(fp(12.0f).U)
      dut.io.out.bits.payload.objectDirection(2).expect(fp(33.0f).U)
      dut.io.out.bits.payload.objectInverse(0).expect(BigInt("3e7fffff", 16).U)
      dut.io.out.bits.payload.blasRootEntry.expect(((BigInt(1) << 34) | 0x81).U)
      dut.io.out.bits.payload.instanceMetadataRef.expect("h90000080".U)
    }
  }

}
