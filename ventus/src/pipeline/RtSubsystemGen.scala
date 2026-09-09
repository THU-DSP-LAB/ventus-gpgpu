/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package pipeline

import circt.stage.ChiselStage
import rtcore.RtCoreElaborationProfile
import top.parameters._

/** Usage: RtSubsystemGen <target-directory> [production|sim-1x1].
  * Profile is explicit, not inherited from an unrelated shell's RT profile.
  */
object RtSubsystemGen extends App {
  require(args.length >= 1 && args.length <= 2,
    "usage: RtSubsystemGen <target-directory> [production|sim-1x1]")
  private val profile = RtCoreElaborationProfile.select(
    args.lift(1).getOrElse(RtCoreElaborationProfile.ProductionName),
    num_warp, num_thread, regidx_width + regext_width)
  require(profile.core.bankCount == 4)
  println(s"RT synthesis profile=${profile.name} banks=${profile.core.bankCount} " +
    s"requests=${profile.core.requestEntryCount} node=${profile.core.nodeUnitCount} " +
    s"primitive=${profile.core.primitiveUnitCount} instance=${profile.core.instanceUnitCount} " +
    s"outstanding=$rt_outstanding_entries warps=$num_warp lanes=$num_thread")
  ChiselStage.emitSystemVerilogFile(
    new RtSubsystem(profile),
    args = Array("--target-dir", args(0)),
    firtoolOpts = Array("--disable-mem-randomization", "--disable-reg-randomization",
      "-lowering-options=disallowLocalVariables"))
}
