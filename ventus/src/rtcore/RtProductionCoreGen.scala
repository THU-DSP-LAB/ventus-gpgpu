/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import circt.stage.ChiselStage

/** Standalone production-loop elaboration target used by focused RTL builds. */
object RtProductionCoreGen extends App {
  private val profile = RtCoreElaborationProfile.production(
    warpCount = 8,
    laneCount = 32,
    destinationVregBits = 8)
  ChiselStage.emitSystemVerilogFile(
    new RtProductionCore(profile.core, Some(profile.schedulers)),
    args = Array("--target-dir", args.headOption.getOrElse("generated-rtcore")),
    firtoolOpts = Array(
      "--disable-mem-randomization",
      "--disable-reg-randomization",
      "-lowering-options=disallowLocalVariables"
    )
  )
}
