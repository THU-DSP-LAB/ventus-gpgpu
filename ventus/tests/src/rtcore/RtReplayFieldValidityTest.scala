/* SPDX-License-Identifier: MulanPSL-2.0 */
package play.rtcore

import _root_.rtcore.RtCompactResult
import org.scalatest.freespec.AnyFreeSpec

class RtReplayFieldValidityTest extends AnyFreeSpec {
  private val intersection = RtCompactResult.IntersectionRequiredReason
  private val anyHit = RtCompactResult.AnyHitRequiredReason
  private val committed = RtCompactResult.ClosestHitReadyReason
  private def detects(reason: Int, offset: Int, changedBits: BigInt): Boolean =
    (RtReplayFieldValidity.wordMask(reason, BigInt(offset)) & changedBits) != 0

  "procedural pre-report t and attributes are not reported-hit values" in {
    assert(!detects(intersection, 0x60, BigInt("426fabed", 16)))
    for (offset <- 0xa0 until 0xc0 by 4)
      assert(!detects(intersection, offset, BigInt("ffffffff", 16)))
    assert(!detects(intersection, 0x78, BigInt("00fffffc", 16)))
  }
  "procedural identity and normalized references remain fully compared" in {
    for (offset <- Seq(0x64, 0x68, 0x6c, 0x70, 0x74, 0x80, 0x84, 0x88, 0x8c);
         bit <- 0 until 32)
      assert(detects(intersection, offset, BigInt(1) << bit))
  }
  "geometry eligibility valid and reserved bits remain compared" in {
    for (bit <- Seq(0, 1, 24, 25, 26, 27, 28, 29, 30, 31))
      assert(detects(intersection, 0x78, BigInt(1) << bit))
  }
  "triangle candidate t and barycentrics must match" in {
    for (offset <- Seq(0x60, 0xa0, 0xa4); bit <- 0 until 32)
      assert(detects(anyHit, offset, BigInt(1) << bit))
  }
  "committed t and attributes remain authoritative" in {
    for (offset <- Seq(0xc0, 0x100, 0x104); bit <- 0 until 32)
      assert(detects(committed, offset, BigInt(1) << bit))
  }
  "input and reserved words are not silently dropped with candidate fields" in {
    for (offset <- Seq(0, 0x5c, 0x7c, 0x90, 0x94, 0x98, 0x9c))
      assert(detects(intersection, offset, BigInt("ffffffff", 16)))
    assert(!detects(intersection, -4, 1))
    assert(!detects(intersection, 0x180, 1))
  }
}
