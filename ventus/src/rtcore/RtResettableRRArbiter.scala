/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, Mux1H, log2Ceil}

/** A deterministic round-robin Decoupled arbiter for RTcore control paths.
  *
  * Chisel's generic RRArbiter deliberately leaves its last-grant register
  * without reset.  That is sufficient for fairness after the first transfer,
  * but exposes X on four-state simulation and can let a consumer commit an
  * item before the selected producer observes ready.  RTcore request
  * authority cannot tolerate that ambiguity, so selection and holding state
  * are reset through RtRoundRobinSelector.
  */
class RtResettableRRArbiter[T <: Data](gen: T, count: Int) extends Module {
  require(count > 0)
  private val indexBits = math.max(1, log2Ceil(count))

  val io = IO(new Bundle {
    val in = Flipped(Vec(count, Decoupled(gen)))
    val out = Decoupled(gen)
    val chosen = Output(UInt(indexBits.W))
  })

  private val selector = Module(new RtRoundRobinSelector(count, indexBits))
  selector.io.readyMask := VecInit(io.in.map(_.valid)).asUInt

  private val selectedInputValid = Mux1H((0 until count).map { index =>
    (selector.io.issue.bits === index.U) -> io.in(index).valid
  })

  io.chosen := selector.io.issue.bits
  // A held grant identifies a producer, not a transaction.  If that producer
  // temporarily withdraws valid while the consumer is backpressured, the
  // arbiter must not manufacture a transfer from its live bits.  The selected
  // input and the selector therefore advance on the exact same handshake.
  io.out.valid := selector.io.issue.valid && selectedInputValid
  io.out.bits := Mux(selector.io.issue.valid,
    VecInit(io.in.map(_.bits))(selector.io.issue.bits),
    0.U.asTypeOf(io.out.bits))
  selector.io.issue.ready := io.out.ready && selectedInputValid

  for (index <- 0 until count) {
    io.in(index).ready := selector.io.issue.valid &&
      selector.io.issue.bits === index.U && io.out.ready
  }
}
