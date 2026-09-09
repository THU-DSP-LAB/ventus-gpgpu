/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import circt.stage.ChiselStage

/** Standalone elaboration target for exhaustive reciprocal RTL validation. */
object RtFp32ReciprocalGen extends App {
  ChiselStage.emitSystemVerilogFile(
    new RtFp32Reciprocal,
    args = Array("--target-dir", args.headOption.getOrElse("generated-rtcore-rcp")),
    firtoolOpts = Array(
      "--disable-mem-randomization",
      "--disable-reg-randomization",
      "-lowering-options=disallowLocalVariables"
    )
  )
}
