/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, PopCount}

/** One fair transition commit port per physical bank, not a global grant. */
class RtBankedControlArbiter(params: RtRequestControlStoreParams, writers: Int)
  extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Vec(writers, Decoupled(new RtRequestControlStoreWrite(params))))
    val out = Vec(params.bankCount, Decoupled(new RtRequestControlStoreWrite(params)))
    val conflict = Output(Vec(writers, Bool()))
  })
  private val banks = Seq.fill(params.bankCount)(Module(new RtResettableRRArbiter(
    new RtRequestControlStoreWrite(params), writers)))
  for (bank <- 0 until params.bankCount) {
    io.out(bank) <> banks(bank).io.out
    for (writer <- 0 until writers) {
      banks(bank).io.in(writer).valid := io.in(writer).valid &&
        io.in(writer).bits.requestControlIndex(params.bankIndexBits - 1, 0) === bank.U
      banks(bank).io.in(writer).bits := io.in(writer).bits
    }
  }
  for (writer <- 0 until writers) {
    io.in(writer).ready := VecInit((0 until params.bankCount).map { bank =>
      io.in(writer).bits.requestControlIndex(params.bankIndexBits - 1, 0) === bank.U &&
        banks(bank).io.in(writer).ready
    }).asUInt.orR
    io.conflict(writer) := io.in(writer).valid && !io.in(writer).ready
    RtSemanticAuditScaffold.check(PopCount(VecInit(banks.map(_.io.in(writer).fire))) <= 1.U)
  }
}
