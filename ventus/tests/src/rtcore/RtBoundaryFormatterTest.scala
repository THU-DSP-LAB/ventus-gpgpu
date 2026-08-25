/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtBoundaryFormatterTest extends AnyFreeSpec with ChiselScalatestTester {
  private def initialize(dut: RtBoundaryFormatter): Unit = {
    dut.io.projection.kind.poke(RtBoundaryProjectionKind.None)
    dut.io.projection.pdsBaseAddress.poke(0.U)
    dut.io.projection.primitive.hitTBits.poke(0.U)
    dut.io.projection.primitive.baryUBits.poke(0.U)
    dut.io.projection.primitive.baryVBits.poke(0.U)
    dut.io.projection.primitive.instanceMetadataRef.poke(0.U)
    dut.io.projection.primitive.primitiveRef.poke(0.U)
    dut.io.projection.primitive.instanceSbtContribution.poke(0.U)
    dut.io.projection.primitive.geometryIndex.poke(0.U)
    dut.io.projection.primitive.primitiveIndex.poke(0.U)
    dut.io.projection.primitive.instanceIndex.poke(0.U)
    dut.io.projection.primitive.instanceCustomIndex.poke(0.U)
    dut.io.projection.primitive.hitKind.poke(0.U)
    dut.io.projection.primitive.policyFlags.poke(0.U)
    dut.io.projection.primitive.boundaryRayTmaxBits.poke(0.U)
    dut.io.projection.faultProducerKind.poke(0.U)
    dut.io.projection.faultResultKind.poke(0.U)
    dut.io.projection.faultClass.poke(0.U)
    dut.io.projection.faultOffendingReference.poke(0.U)
    dut.io.projection.faultDetail.poke(0.U)
  }

  private def word(data: BigInt, byteOffset: Int): BigInt =
    (data >> (byteOffset * 8)) & BigInt("ffffffff", 16)

  private def dword(data: BigInt, byteOffset: Int): BigInt =
    (data >> (byteOffset * 8)) & BigInt("ffffffffffffffff", 16)

  private def pokePrimitive(dut: RtBoundaryFormatter): Unit = {
    dut.io.projection.primitive.hitTBits.poke("h40a00000".U)
    dut.io.projection.primitive.baryUBits.poke("h3e800000".U)
    dut.io.projection.primitive.baryVBits.poke("h3e000000".U)
    dut.io.projection.primitive.instanceMetadataRef.poke("h0000000080000080".U)
    dut.io.projection.primitive.primitiveRef.poke("h0000000081000050".U)
    dut.io.projection.primitive.instanceSbtContribution.poke(4.U)
    dut.io.projection.primitive.geometryIndex.poke(5.U)
    dut.io.projection.primitive.primitiveIndex.poke(188.U)
    dut.io.projection.primitive.instanceIndex.poke(55.U)
    dut.io.projection.primitive.instanceCustomIndex.poke("h123456".U)
    dut.io.projection.primitive.hitKind.poke("hfe".U)
    dut.io.projection.primitive.boundaryRayTmaxBits.poke("h42c80000".U)
  }

  "triangle candidate matches the Spike V5 S3-S5 record layout" in {
    test(new RtBoundaryFormatter) { dut =>
      initialize(dut)
      pokePrimitive(dut)
      dut.io.projection.kind.poke(RtBoundaryProjectionKind.TriangleCandidate)
      dut.io.projection.pdsBaseAddress.poke("h3000".U)

      dut.io.facts.pdsAddress.expect("h3060".U)
      dut.io.facts.pdsSectorValid.expect("b000111".U)
      dut.io.facts.byteMask.expect(((BigInt(1) << 96) - 1).U)
      val data = dut.io.facts.data.peek().litValue
      assert(word(data, 0x00) == BigInt("40a00000", 16))
      assert(word(data, 0x04) == 4)
      assert(word(data, 0x08) == 5)
      assert(word(data, 0x0c) == 188)
      assert(dword(data, 0x10) == BigInt("80000080", 16))
      val metadata = BigInt(1) | (BigInt(0xfe) << 2) |
        (BigInt(8) << 10) | (BigInt(1) << 16)
      assert(word(data, 0x18) == metadata)
      assert(dword(data, 0x20) == BigInt("81000050", 16))
      assert(word(data, 0x28) == 55)
      assert(word(data, 0x2c) == BigInt("123456", 16))
      assert(word(data, 0x30) == 0 && word(data, 0x3c) == 0)
      assert(word(data, 0x40) == BigInt("3e800000", 16))
      assert(word(data, 0x44) == BigInt("3e000000", 16))
      assert((data >> (0x48 * 8)) == 0)
    }
  }

  "committed triangle selects S6-S8 and sets committed-valid only" in {
    test(new RtBoundaryFormatter) { dut =>
      initialize(dut)
      pokePrimitive(dut)
      dut.io.projection.kind.poke(RtBoundaryProjectionKind.CommittedTriangle)
      dut.io.projection.pdsBaseAddress.poke("h3000".U)

      dut.io.facts.pdsAddress.expect("h30c0".U)
      dut.io.facts.pdsSectorValid.expect("b000111".U)
      val metadata = word(dut.io.facts.data.peek().litValue, 0x18)
      assert((metadata & (BigInt(1) << 25)) != 0)
      assert((metadata & (BigInt(1) << 24)) == 0)
      assert((metadata & 3) == 1)
    }
  }

  "procedural boundary publishes identity without fake hit or attributes" in {
    test(new RtBoundaryFormatter) { dut =>
      initialize(dut)
      pokePrimitive(dut)
      dut.io.projection.kind.poke(RtBoundaryProjectionKind.ProceduralCandidate)
      dut.io.projection.pdsBaseAddress.poke("h5000".U)
      dut.io.projection.primitive.policyFlags.poke(1.U)

      dut.io.facts.pdsAddress.expect("h5060".U)
      val data = dut.io.facts.data.peek().litValue
      assert(word(data, 0x00) == 0)
      assert(word(data, 0x18) == ((BigInt(1) << 24) | 2))
      assert(word(data, 0x40) == 0)
      assert(word(data, 0x44) == 0)
      assert(word(data, 0x08) == 5)
      assert(word(data, 0x0c) == 188)
      assert(dword(data, 0x10) == BigInt("80000080", 16))
      assert(dword(data, 0x20) == BigInt("81000050", 16))
    }
  }

  "fault projection emits the ADR-0008 diagnostic overlay" in {
    test(new RtBoundaryFormatter) { dut =>
      initialize(dut)
      dut.io.projection.kind.poke(RtBoundaryProjectionKind.Fault)
      dut.io.projection.pdsBaseAddress.poke("h7000".U)
      dut.io.projection.faultProducerKind.poke(RtProducerKind.Primitive)
      dut.io.projection.faultResultKind.poke(RtResultKind.FaultValue.U)
      dut.io.projection.faultClass.poke(4.U) // MEMORY_ACCESS traversal cause
      dut.io.projection.faultOffendingReference.poke("h0000000081000050".U)
      dut.io.projection.faultDetail.poke(2.U)

      dut.io.facts.pdsAddress.expect("h7060".U)
      dut.io.facts.pdsSectorValid.expect("b000001".U)
      dut.io.facts.byteMask.expect(((BigInt(1) << 32) - 1).U)
      val data = dut.io.facts.data.peek().litValue
      assert(word(data, 0x00) == 0x101) // ADDRESS_FAULT, terminate lane
      assert(word(data, 0x04) == 7) // PRIMITIVE_TEST
      assert(dword(data, 0x08) == BigInt("81000050", 16))
      assert(word(data, 0x10) == 2)
      assert((data >> (0x14 * 8)) == 0)
    }
  }
}
