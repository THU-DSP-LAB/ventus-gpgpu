/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, RRArbiter}

/** Four producer classes with one owner-preserving result routing point. */
class RtComputeCluster(
  params: RtCoreParams,
  nodeLatency: Int = 60,
  primitiveLatency: Int = 74,
  instanceLatency: Int = 105,
  frontierLatency: Int = 6
) extends Module {
  val io = IO(new Bundle {
    val operand = Flipped(Vec(4, Decoupled(new RtComputeOperand(params))))
    val simpleResult = Decoupled(new RtTypedUnitResult(params))
    val complexResult = Decoupled(new RtTypedUnitResult(params))
    val boundaryResult = Decoupled(new RtTypedUnitResult(params))
    val faultResult = Decoupled(new RtTypedUnitResult(params))
  })

  private val units = Seq(
    Module(new RtNodeUnit(params, nodeLatency)),
    Module(new RtPrimitiveUnit(params, primitiveLatency)),
    Module(new RtInstanceUnit(params, instanceLatency)),
    Module(new RtFrontierUnit(params, frontierLatency))
  )
  for (index <- units.indices) {
    units(index).io.in <> io.operand(index)
  }

  private val results = Module(new RRArbiter(new RtTypedUnitResult(params), 4))
  for (index <- units.indices) {
    results.io.in(index) <> units(index).io.out
  }

  private val result = results.io.out.bits.header
  private val isFault = result.resultKind === RtResultKind.FaultValue.U
  private val isBoundary = result.producerKind === RtProducerKind.Primitive &&
    (result.resultKind === RtPrimitiveResultKind.AnyHitBoundaryValue.U ||
      result.resultKind === RtPrimitiveResultKind.IntersectionBoundaryValue.U)
  private val isComplex =
    (result.producerKind === RtProducerKind.Node &&
      result.resultKind === RtNodeResultKind.MultiChildValue.U) ||
      (result.producerKind === RtProducerKind.Instance &&
        (result.resultKind === RtInstanceResultKind.EnterBlasValue.U ||
          result.resultKind === RtInstanceResultKind.ReturnTlasValue.U))

  Seq(io.simpleResult, io.complexResult, io.boundaryResult, io.faultResult).foreach { out =>
    out.valid := false.B
    out.bits := results.io.out.bits
  }
  results.io.out.ready := false.B
  when(isFault) {
    io.faultResult.valid := results.io.out.valid
    results.io.out.ready := io.faultResult.ready
  }.elsewhen(isBoundary) {
    io.boundaryResult.valid := results.io.out.valid
    results.io.out.ready := io.boundaryResult.ready
  }.elsewhen(isComplex) {
    io.complexResult.valid := results.io.out.valid
    results.io.out.ready := io.complexResult.ready
  }.otherwise {
    io.simpleResult.valid := results.io.out.valid
    results.io.out.ready := io.simpleResult.ready
  }
}
