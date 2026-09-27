/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chisel3.util.DecoupledIO
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

private class RtInstanceDualResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val enter = new RtInstanceEnterPayload
  val returned = new RtInstanceReturnPayload
  val faultFacts = UInt(104.W)
}

private class RtInstanceDualHarness(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val in = Flipped(chisel3.util.Decoupled(new RtInstanceOperand(params)))
    val out = chisel3.util.Decoupled(new RtInstanceDualResult(params))
  })
  private val unit = Module(new RtInstanceUnit(params, latency = 1))
  unit.io.in <> io.in
  io.out.valid := unit.io.out.valid
  unit.io.out.ready := io.out.ready
  io.out.bits.header := unit.io.out.bits.header
  io.out.bits.enter := unit.io.out.bits.payload.asTypeOf(new RtInstanceEnterPayload)
  io.out.bits.returned := unit.io.out.bits.payload.asTypeOf(new RtInstanceReturnPayload)
  io.out.bits.faultFacts := unit.io.out.bits.faultFacts
}

class RtComputeUnitsTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)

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

  private def initialize(in: DecoupledIO[_ <: RtComputeOperand], outReady: Bool): Unit = {
    in.valid.poke(false.B)
    in.bits.requestControlIndex.poke(0.U)
    in.bits.stackControl.poke(0.U)
    in.bits.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    in.bits.privateData.poke(0.U)
    in.bits.globalData.poke(0.U)
    in.bits match {
      case instance: RtInstanceOperand => instance.auxiliaryData.poke(0.U)
      case _ =>
    }
    in.bits.selectedFrontierEntry.poke(0.U)
    in.bits.diagnosticOverride.poke(true.B)
    in.bits.resultKindCandidate.poke(0.U)
    in.bits.rawPayload.poke(0.U)
    in.bits.accessFault.poke(false.B)
    in.bits.faultClass.poke(0.U)
    outReady.poke(false.B)
  }

  private def submit(in: DecoupledIO[_ <: RtComputeOperand], clock: Clock,
                     owner: Int, kind: Int, payload: BigInt): Unit = {
    in.bits.requestControlIndex.poke(owner.U)
    in.bits.resultKindCandidate.poke(kind.U)
    in.bits.rawPayload.poke(payload.U)
    in.valid.poke(true.B)
    in.ready.expect(true.B)
    clock.step()
    in.valid.poke(false.B)
  }

  private def waitFor(valid: Bool, clock: Clock): Unit = {
    var cycles = 0
    while (!valid.peek().litToBoolean && cycles < 10) {
      clock.step()
      cycles += 1
    }
    valid.expect(true.B)
  }

  "Node output holding exposes only the Node typed payload" in {
    test(new RtNodeUnit(params, latency = 1)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      val snapshot = (BigInt("301", 16) << 320) | BigInt("102", 16)
      dut.io.in.bits.stackControl.poke(0x623.U)
      dut.io.in.bits.selectedFrontierEntry.poke("h81".U)
      dut.io.in.bits.frontierSlotClass(4).poke(RtTarget.Instance)
      dut.io.in.bits.privateData.poke((snapshot | (BigInt(1) << (0x3c * 8 + 8))).U)
      submit(dut.io.in, dut.clock, 5, RtNodeResultKind.SingleChildValue, 0x1234)
      // The released operand slot may immediately be reused by another owner.
      dut.io.in.bits.requestControlIndex.poke(4.U)
      dut.io.in.bits.stackControl.poke(0.U)
      dut.io.in.bits.selectedFrontierEntry.poke("h181".U)
      dut.io.in.bits.frontierSlotClass.foreach(_.poke(RtTarget.Node))
      dut.io.in.bits.privateData.poke(0.U)
      waitFor(dut.io.out.valid, dut.clock)
      dut.io.out.bits.header.requestControlIndex.expect(5.U)
      dut.io.out.bits.header.producerKind.expect(RtProducerKind.Node)
      dut.io.out.bits.header.resultKind.expect(RtNodeResultKind.SingleChildValue.U)
      for (_ <- 0 until 3) {
        dut.io.out.bits.context.postPopStackControl.expect(0x623.U)
        dut.io.out.bits.context.selectedFrontierEntry.expect("h81".U)
        dut.io.out.bits.context.frontierSlotClass(4).expect(RtTarget.Instance)
        dut.io.out.bits.context.committedHit.expect(true.B)
        dut.io.out.bits.frontierSnapshot.expect(snapshot.U)
        dut.clock.step()
      }
      dut.io.out.valid.expect(true.B)
      dut.io.out.ready.poke(true.B)
      dut.clock.step()
      dut.io.out.ready.poke(false.B)
      submit(dut.io.in, dut.clock, 4, RtNodeResultKind.NoChildValue, 0)
      waitFor(dut.io.out.valid, dut.clock)
      dut.io.out.bits.header.requestControlIndex.expect(4.U)
      dut.io.out.bits.context.selectedFrontierEntry.expect("h181".U)
      dut.io.out.bits.context.committedHit.expect(false.B)
      dut.io.out.bits.frontierSnapshot.expect(0.U)
    }
  }

  "Primitive output holding exposes only the Primitive typed payload" in {
    test(new RtPrimitiveUnit(params, latency = 1)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      submit(dut.io.in, dut.clock, 4,
        RtPrimitiveResultKind.AnyHitBoundaryValue, 0x5678)
      waitFor(dut.io.out.valid, dut.clock)
      dut.io.out.bits.header.producerKind.expect(RtProducerKind.Primitive)
      dut.io.out.bits.header.resultKind.expect(
        RtPrimitiveResultKind.AnyHitBoundaryValue.U)
    }
  }

  "Instance output holding retains its producer-qualified overlay" in {
    test(new RtInstanceUnit(params, latency = 1)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      submit(dut.io.in, dut.clock, 3,
        RtInstanceResultKind.EnterBlasValue, 0x9abc)
      waitFor(dut.io.out.valid, dut.clock)
      dut.io.out.bits.header.producerKind.expect(RtProducerKind.Instance)
      dut.io.out.bits.payload.expect(0x9abc.U)
    }
  }

  "Primitive functional path reuses one reciprocal and matches the Spike triangle facts" in {
    test(new RtPrimitiveUnit(params, latency = 1)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      dut.io.in.bits.diagnosticOverride.poke(false.B)
      dut.io.in.bits.requestControlIndex.poke(4.U)
      // BLAS domain plus the current-entry owner left by the scheduler pop.
      dut.io.in.bits.stackControl.poke(((1 << 6) | (1 << 9)).U)
      dut.io.in.bits.selectedFrontierEntry.poke(
        ((BigInt(1) << 34) | BigInt("82", 16)).U)

      var privateLine = BigInt(0)
      privateLine = word(privateLine, 0x30, fp(0.0f))
      privateLine = word(privateLine, 0x34, fp(100.0f))
      privateLine = word(privateLine, 0x3c, BigInt("2ff", 16))
      for (axis <- 0 until 3) {
        privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
        privateLine = word(privateLine, 0x60 + axis * 4,
          if (axis == 2) fp(1.0f) else fp(0.0f))
      }
      privateLine = dword(privateLine, 0x58, BigInt("81000000", 16))
      privateLine = word(privateLine, 0x6c, 4)
      privateLine = dword(privateLine, 0x70, BigInt("80000100", 16))
      privateLine = word(privateLine, 0x78, 55)
      dut.io.in.bits.privateData.poke(privateLine.U)

      var triangle = BigInt(0)
      val vertices = Seq(
        Seq(-1.0f, -1.0f, 5.0f),
        Seq(1.0f, -1.0f, 5.0f),
        Seq(0.0f, 1.0f, 5.0f))
      for (vertex <- vertices.indices; axis <- 0 until 3) {
        triangle = word(triangle, vertex * 0x0c + axis * 4,
          fp(vertices(vertex)(axis)))
      }
      triangle = word(triangle, 0x24, 188)
      triangle = word(triangle, 0x28, 5)
      triangle = word(triangle, 0x2c, 2)
      triangle = word(triangle, 0x30, 0)
      triangle = dword(triangle, 0x38, BigInt("82001234", 16))
      dut.io.in.bits.globalData.poke(triangle.U)

      dut.io.in.valid.poke(true.B)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      var cycles = 0
      while (!dut.io.out.valid.peek().litToBoolean && cycles < 300) {
        dut.clock.step()
        cycles += 1
      }
      assert(dut.io.out.valid.peek().litToBoolean,
        "functional primitive did not finish within 300 cycles")
      assert(cycles == 64,
        s"dependency-scheduled primitive should complete in 64 cycles, observed $cycles")
      dut.io.out.bits.header.resultKind.expect(
        RtPrimitiveResultKind.AnyHitBoundaryValue.U)
      dut.io.out.bits.payload.hitTBits.expect(BigInt("409fffff", 16).U)
      dut.io.out.bits.payload.baryUBits.expect(BigInt("3e7fffff", 16).U)
      dut.io.out.bits.payload.baryVBits.expect(BigInt("3effffff", 16).U)
      dut.io.out.bits.payload.primitiveIndex.expect(188.U)
      dut.io.out.bits.payload.geometryIndex.expect(5.U)
      dut.io.out.bits.payload.primitiveRef.expect("h81000080".U)
    }
  }

  "Instance functional path pipelines three axes through one reciprocal adapter" in {
    test(new RtInstanceDualHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      dut.io.in.bits.diagnosticOverride.poke(false.B)
      dut.io.in.bits.requestControlIndex.poke(3.U)
      dut.io.in.bits.stackControl.poke((1 << 9).U)
      dut.io.in.bits.selectedFrontierEntry.poke("h103".U)

      var privateLine = BigInt(0)
      privateLine = word(privateLine, 0x30, fp(0.25f))
      privateLine = word(privateLine, 0x34, fp(100.0f))
      privateLine = word(privateLine, 0x3c, BigInt("ff", 16))
      privateLine = dword(privateLine, 0x58, BigInt("80000000", 16))
      for (axis <- 0 until 3) {
        privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
        privateLine = word(privateLine, 0x60 + axis * 4,
          if (axis == 2) fp(1.0f) else fp(0.0f))
      }
      dut.io.in.bits.privateData.poke(privateLine.U)

      var instance = BigInt(0)
      instance = dword(instance, 0x00, BigInt("81000000", 16))
      instance = word(instance, 0x0c, BigInt("ff", 16))
      instance = word(instance, 0x10, 4)
      instance = word(instance, 0x18, 55)
      instance = word(instance, 0x1c, BigInt("80", 16))
      val identity = Seq(
        1.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 1.0f, 0.0f)
      identity.zipWithIndex.foreach { case (value, element) =>
        instance = word(instance, 0x50 + element * 4, fp(value))
      }
      dut.io.in.bits.globalData.poke(instance.U)

      var header = BigInt(0)
      header = word(header, 0x00, BigInt("53415456", 16))
      header = word(header, 0x04, BigInt("00500002", 16))
      header = word(header, 0x08, 1)
      header = word(header, 0x10, BigInt("82", 16))
      header = word(header, 0x14, 1)
      header = word(header, 0x18, BigInt("50", 16))
      header = word(header, 0x1c, BigInt("70", 16))
      dut.io.in.bits.auxiliaryData.poke(header.U)

      dut.io.in.valid.poke(true.B)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      var cycles = 0
      while (!dut.io.out.valid.peek().litToBoolean && cycles < 300) {
        dut.clock.step()
        cycles += 1
      }
      assert(dut.io.out.valid.peek().litToBoolean,
        "functional instance did not finish within 300 cycles")
      assert(cycles == 45,
        s"dependency-scheduled instance should complete in 45 cycles, observed $cycles")
      dut.io.out.bits.header.resultKind.expect(RtInstanceResultKind.EnterBlasValue.U)
      dut.io.out.bits.faultFacts.expect(0.U)
      // The next request starts only after output fire; no result or ready bit
      // from the preceding schedule may leak into its independent return run.
      dut.io.in.ready.expect(false.B)
      dut.io.out.ready.poke(true.B)
      dut.clock.step()
      dut.io.out.ready.poke(false.B)
      var returnInstance = instance
      identity.zipWithIndex.foreach { case (value, element) =>
        returnInstance = word(returnInstance, 0x20 + element * 4, fp(value))
      }
      dut.io.in.bits.globalData.poke(returnInstance.U)
      var originalInput = BigInt(0)
      originalInput = dword(originalInput, 0x00, BigInt("80000000", 16))
      Seq(10.0f, 20.0f, 30.0f).zipWithIndex.foreach { case (value, axis) =>
        originalInput = word(originalInput, 0x20 + axis * 4, fp(value))
      }
      originalInput = word(originalInput, 0x2c, fp(0.5f))
      Seq(2.0f, 4.0f, 8.0f).zipWithIndex.foreach { case (value, axis) =>
        originalInput = word(originalInput, 0x30 + axis * 4, fp(value))
      }
      originalInput = word(originalInput, 0x3c, fp(200.0f))
      dut.io.in.bits.auxiliaryData.poke(originalInput.U)
      dut.io.in.bits.stackControl.poke(((1 << 6) | (1 << 9)).U)
      dut.io.in.bits.selectedFrontierEntry.poke(((BigInt(3) << 32) | 0x103).U)
      dut.io.in.bits.requestControlIndex.poke(4.U)
      dut.io.in.valid.poke(true.B)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      cycles = 0
      while (!dut.io.out.valid.peek().litToBoolean && cycles < 300) {
        dut.clock.step()
        cycles += 1
      }
      assert(cycles < 45,
        s"PDS reload return should bypass the transform schedule, observed $cycles cycles")
      dut.io.out.bits.header.requestControlIndex.expect(4.U)
      dut.io.out.bits.header.resultKind.expect(RtInstanceResultKind.ReturnTlasValue.U)
      dut.io.out.bits.faultFacts.expect(0.U)
      dut.io.out.bits.returned.worldOrigin.zip(Seq(10.0f, 20.0f, 30.0f)).foreach {
        case (actual, expected) => actual.expect(fp(expected).U)
      }
      dut.io.out.bits.returned.worldDirection.zip(Seq(2.0f, 4.0f, 8.0f)).foreach {
        case (actual, expected) => actual.expect(fp(expected).U)
      }
      // Ventus reciprocal is the Profile implementation of inverse; for exact
      // powers of two its current finite pipeline result is one FP32 ULP low.
      dut.io.out.bits.returned.worldInverse.zip(
        Seq(BigInt("3effffff", 16), BigInt("3e7fffff", 16), BigInt("3dffffff", 16))).foreach {
        case (actual, expected) => actual.expect(expected.U)
      }
      dut.io.out.bits.returned.worldTmin.expect(fp(0.5f).U)
      dut.io.out.bits.returned.tlasBase.expect("h80000000".U)
      dut.io.out.bits.returned.parallelAxisMask.expect(0.U)
    }
  }
}
