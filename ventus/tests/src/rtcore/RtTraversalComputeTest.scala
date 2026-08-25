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
    val in = Flipped(Decoupled(new RtComputeOperand(params)))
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
    val in = Flipped(Decoupled(new RtComputeOperand(params)))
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
    val in = Flipped(Decoupled(new RtComputeOperand(params)))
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

  private def initialize(in: DecoupledIO[RtComputeOperand], outReady: Bool): Unit = {
    in.valid.poke(false.B)
    in.bits.requestControlIndex.poke(3.U)
    in.bits.control.hardwareWarpId.poke(1.U)
    in.bits.control.laneId.poke(2.U)
    in.bits.control.privateSlotAddress.poke("h1000".U)
    in.bits.control.phase.poke(RtRequestPhase.Executing)
    in.bits.control.target.poke(RtTarget.Node)
    in.bits.control.stackControl.poke(0.U)
    in.bits.control.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    in.bits.privateData.poke(0.U)
    in.bits.globalData.poke(0.U)
    in.bits.auxiliaryData.poke(0.U)
    in.bits.selectedFrontierEntry.poke(0.U)
    in.bits.diagnosticOverride.poke(false.B)
    in.bits.resultKindCandidate.poke(0.U)
    in.bits.rawPayload.poke(0.U)
    in.bits.accessFault.poke(false.B)
    in.bits.faultClass.poke(0.U)
    outReady.poke(false.B)
  }

  private def submit(in: DecoupledIO[RtComputeOperand], clock: Clock): Unit = {
    in.valid.poke(true.B)
    in.ready.expect(true.B)
    clock.step()
    in.valid.poke(false.B)
  }

  private def waitFor(valid: Bool, clock: Clock, limit: Int = 600): Unit = {
    var cycles = 0
    while (!valid.peek().litToBoolean && cycles < limit) {
      clock.step()
      cycles += 1
    }
    assert(valid.peek().litToBoolean, s"functional RT unit did not finish within $limit cycles")
  }

  "Node decodes Box4 bytes, intersects slabs, and sorts near-first" in {
    test(new RtNodeFunctionalHarness(params)) { dut =>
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
      waitFor(dut.io.out.valid, dut.clock)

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

  "Primitive uses one determinant reciprocal to produce an opaque triangle hit" in {
    test(new RtPrimitiveFunctionalHarness(params)) { dut =>
      initialize(dut.io.in, dut.io.out.ready)
      var privateLine = BigInt(0)
      privateLine = word(privateLine, 0x30, fp(0.0f))
      privateLine = word(privateLine, 0x34, fp(10.0f))
      privateLine = word(privateLine, 0x38, BigInt(1)) // force opaque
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
      dut.io.in.bits.selectedFrontierEntry.poke(2.U)
      submit(dut.io.in, dut.clock)
      waitFor(dut.io.out.valid, dut.clock)

      dut.io.out.bits.header.resultKind.expect(RtPrimitiveResultKind.OpaqueCommitValue.U)
      dut.io.out.bits.payload.hitTBits.expect(fp(1.0f).U)
      dut.io.out.bits.payload.baryUBits.expect(fp(0.25f).U)
      dut.io.out.bits.payload.baryVBits.expect(fp(0.25f).U)
      dut.io.out.bits.payload.geometryIndex.expect(11.U)
      dut.io.out.bits.payload.primitiveIndex.expect(7.U)
      dut.io.out.bits.payload.primitiveRef.expect("h123456789abcdef0".U)
    }
  }

  "Instance transforms an entering ray and emits the referenced BLAS root" in {
    test(new RtInstanceFunctionalHarness(params)) { dut =>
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
      val identity = Seq(
        1.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 1.0f, 0.0f)
      identity.zipWithIndex.foreach { case (value, element) =>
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

      dut.io.in.bits.control.target.poke(RtTarget.Instance)
      dut.io.in.bits.control.stackControl.poke(stack(0, currentValid = true).U)
      dut.io.in.bits.privateData.poke(privateLine.U)
      dut.io.in.bits.globalData.poke(instance.U)
      dut.io.in.bits.auxiliaryData.poke(header.U)
      dut.io.in.bits.selectedFrontierEntry.poke("h83".U)
      submit(dut.io.in, dut.clock)
      waitFor(dut.io.out.valid, dut.clock)

      dut.io.out.bits.header.resultKind.expect(RtInstanceResultKind.EnterBlasValue.U)
      dut.io.out.bits.payload.objectOrigin(0).expect(fp(1.0f).U)
      dut.io.out.bits.payload.objectOrigin(1).expect(fp(2.0f).U)
      dut.io.out.bits.payload.objectOrigin(2).expect(fp(3.0f).U)
      dut.io.out.bits.payload.objectDirection(2).expect(fp(4.0f).U)
      dut.io.out.bits.payload.objectInverse(0).expect(fp(1.0f).U)
      dut.io.out.bits.payload.objectInverse(1).expect(fp(0.5f).U)
      dut.io.out.bits.payload.objectInverse(2).expect(fp(0.25f).U)
      dut.io.out.bits.payload.blasRootEntry.expect(((BigInt(1) << 34) | 0x81).U)
      dut.io.out.bits.payload.instanceMetadataRef.expect("h90000080".U)
    }
  }

}
