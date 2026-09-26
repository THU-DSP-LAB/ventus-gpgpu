/* SPDX-License-Identifier: MulanPSL-2.0 */
package play.rtcore

import _root_.rtcore.RtCompactResult

/** ADR-0008 reason-selected PDS validity for native Spike/RTL comparison.
  * This is a test projection, not a new hardware layout. In an intersection
  * input, t/hit-kind/attribute shape/body have no reported-hit meaning. Keep
  * comparing identity, eligibility, committed-valid and reserved-zero bits.
  */
private[rtcore] object RtReplayFieldValidity {
  private val full = BigInt("ffffffff", 16)
  def wordMask(reason: Int, offset: BigInt): BigInt = {
    if (offset < 0 || offset >= 0x180) BigInt(0)
    else if (offset < 0x60) full
    else reason match {
      case RtCompactResult.IntersectionRequiredReason if offset < 0xc0 =>
        if (offset == 0x60 || offset >= 0xa0) BigInt(0)
        else if (offset == 0x78) BigInt("ff000003", 16)
        else full
      case RtCompactResult.AnyHitRequiredReason if offset < 0xc0 => full
      case RtCompactResult.ClosestHitReadyReason | RtCompactResult.HitDoneNoShaderReason
          if offset >= 0xc0 && offset < 0x120 => full
      case RtCompactResult.FaultReason | RtCompactResult.UnsupportedReason
          if offset < 0x80 => full
      case _ => BigInt(0)
    }
  }
}
