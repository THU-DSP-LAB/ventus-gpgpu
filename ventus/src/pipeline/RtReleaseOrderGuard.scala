/* Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2. */
package pipeline

import chisel3._
import chisel3.util.Valid
import rtcore._

/** Program-order interlock, not a second resident owner or traversal scoreboard.
  * Set before a release leaves ibuffer; clear on the same edge that unbinds the
  * resident. Packet acceptance and post-commit notification are not clear events.
  * Protocol faults retain the interlock until reset under the existing fatal
  * warp-fault policy; recoverable fault draining is a separate contract.
  */
class RtReleaseOrderGuard(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val issued = Flipped(Valid(UInt(params.widths.warpIdBits.W)))
    val committed = Flipped(Valid(new RtReleaseCompletion(params)))
    val blocked = Output(UInt(params.warpCount.W))
  })
  private val pending = RegInit(VecInit(Seq.fill(params.warpCount)(false.B)))
  io.blocked := pending.asUInt
  when(io.issued.valid) {
    assert(io.issued.bits < params.warpCount.U)
    assert(!pending(io.issued.bits), "same warp issued a second pending RT_RELEASE")
    pending(io.issued.bits) := true.B
  }
  when(io.committed.valid) {
    assert(io.committed.bits.hardwareWarpId < params.warpCount.U)
    assert(pending(io.committed.bits.hardwareWarpId), "RT release commit without issued release")
    pending(io.committed.bits.hardwareWarpId) := false.B
  }
}
