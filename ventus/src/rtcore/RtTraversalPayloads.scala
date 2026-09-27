/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.Cat

class RtNodeChildFact extends Bundle {
  val childRef = UInt(32.W)
  val nearTBits = UInt(32.W)
  val childKind = UInt(2.W)
  val domain = Bool()
  val childSlot = UInt(2.W)
}

class RtNodeResultPayload extends Bundle {
  val childCount = UInt(3.W)
  val childValidMask = UInt(4.W)
  val reservedZero = Bool()
  val child = Vec(4, new RtNodeChildFact)
  val reservedZeroTail = UInt(4.W)
}

/** Internal recovery facts captured from the VTAS V2 Box4 tail.  These facts
  * deliberately remain outside the frozen 288-bit Node result payload. */
class RtNodeRecoveryFacts extends Bundle {
  val parentNodeRef = UInt(32.W)
  val parentChildAnchor = UInt(2.W)
  val root = Bool()
  val metadataValid = Bool()
}

class RtPrimitiveResultPayload extends Bundle {
  val hitTBits = UInt(32.W)
  val baryUBits = UInt(32.W)
  val baryVBits = UInt(32.W)
  val instanceMetadataRef = UInt(64.W)
  val primitiveRef = UInt(64.W)
  val instanceSbtContribution = UInt(32.W)
  val geometryIndex = UInt(32.W)
  val primitiveIndex = UInt(32.W)
  val instanceIndex = UInt(32.W)
  val instanceCustomIndex = UInt(32.W)
  val hitKind = UInt(8.W)
  val policyFlags = UInt(8.W)
  val boundaryRayTmaxBits = UInt(32.W)
}

class RtInstanceEnterPayload extends Bundle {
  val objectOrigin = Vec(3, UInt(32.W))
  val objectDirection = Vec(3, UInt(32.W))
  val objectInverse = Vec(3, UInt(32.W))
  val blasBase = UInt(64.W)
  val blasRootEntry = UInt(64.W)
  val instanceMetadataRef = UInt(64.W)
  val instanceSbtContribution = UInt(32.W)
  val instanceIndex = UInt(32.W)
  val instanceCustomIndex = UInt(32.W)
  val parallelAxisMask = UInt(3.W)
  val instanceFlags = UInt(4.W)
  val reservedZero = Bool()
}

class RtInstanceReturnPayload extends Bundle {
  val worldOrigin = Vec(3, UInt(32.W))
  val worldDirection = Vec(3, UInt(32.W))
  val worldInverse = Vec(3, UInt(32.W))
  val worldTmin = UInt(32.W)
  val tlasBase = UInt(64.W)
  val parentNodeRef = UInt(32.W)
  val parallelAxisMask = UInt(3.W)
  val parentChildAnchor = UInt(2.W)
  val rootSentinel = Bool()
  val reservedZero = UInt(2.W)
}

object RtCompactResult {
  val MissReason = 0x01
  val ClosestHitReadyReason = 0x02
  val AnyHitRequiredReason = 0x03
  val IntersectionRequiredReason = 0x04
  val HitDoneNoShaderReason = 0x05
  val FaultReason = 0x06
  val UnsupportedReason = 0x07

  def apply(reason: Int): UInt = ((BigInt(1) << 31) | reason).U(32.W)
}

object RtFrontierEntryKind {
  val width = 2
  val DirectValue = 0
  val SameNodeReplayValue = 1
  val ParentResumeValue = 2
  val CrossAsReturnValue = 3

  def Direct: UInt = DirectValue.U(width.W)
  def SameNodeReplay: UInt = SameNodeReplayValue.U(width.W)
  def ParentResume: UInt = ParentResumeValue.U(width.W)
  def CrossAsReturn: UInt = CrossAsReturnValue.U(width.W)
}

object RtFrontierEntry {
  def apply(
    nodeRef: UInt,
    kind: UInt,
    domain: Bool,
    childAnchor: UInt = 0.U(2.W),
    anchorValid: Bool = false.B,
    inclusive: Bool = false.B
  ): UInt = Cat(
    0.U(25.W), inclusive, anchorValid, childAnchor, domain, kind, nodeRef)

  def direct(nodeRef: UInt, domain: Bool): UInt =
    apply(nodeRef, RtFrontierEntryKind.Direct, domain)

  def sameNodeReplay(nodeRef: UInt, domain: Bool, childAnchor: UInt): UInt =
    apply(nodeRef, RtFrontierEntryKind.SameNodeReplay, domain,
      childAnchor, true.B, false.B)

  def parentResume(nodeRef: UInt, domain: Bool, childAnchor: UInt): UInt =
    apply(nodeRef, RtFrontierEntryKind.ParentResume, domain,
      childAnchor, true.B, false.B)

  def crossAsReturn(instanceRef: UInt): UInt =
    apply(instanceRef, RtFrontierEntryKind.CrossAsReturn, false.B)

  def kind(entry: UInt): UInt = entry(33, 32)
  def domain(entry: UInt): Bool = entry(34)
  def childAnchor(entry: UInt): UInt = entry(36, 35)
  def anchorValid(entry: UInt): Bool = entry(37)
  def inclusive(entry: UInt): Bool = entry(38)
  def reservedMalformed(entry: UInt): Bool = entry(63, 39).orR
}

object RtPrivateLayout {
  def word(line: UInt, byteOffset: Int): UInt =
    line(byteOffset * 8 + 31, byteOffset * 8)

  def dword(line: UInt, byteOffset: Int): UInt =
    line(byteOffset * 8 + 63, byteOffset * 8)

  def frontier(line: UInt, slot: UInt): UInt = {
    val entries = VecInit((0 until 6).map(index =>
      line(index * 64 + 63, index * 64)))
    entries(slot)
  }
}
