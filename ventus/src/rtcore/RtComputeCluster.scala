/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Decoupled, PriorityEncoderOH}

/** Producer-local compute/output holding boundary.
  *
  * Different producer payload types are never widened into a common result.
  * A holding grant selects a physical unit within each producer type. Its
  * result register remains the transient owner until its lightweight route
  * classifier selects the matching Simple Adapter or the shared Complex Stack
  * ingress.  FRONTIER_CONTROL is a Stack operation and therefore bypasses this
  * compute cluster.
  */
class RtComputeCluster(
  params: RtCoreParams,
  nodeLatency: Int = 60,
  primitiveLatency: Int = 74,
  instanceLatency: Int = 105
) extends Module {
  val io = IO(new Bundle {
    val nodeOperand = Flipped(Decoupled(new RtNodeOperand(params)))
    val primitiveOperand = Flipped(Decoupled(new RtPrimitiveOperand(params)))
    val instanceOperand = Flipped(Decoupled(new RtInstanceOperand(params)))
    val nodeResult = Decoupled(new RtNodeUnitResult(params))
    val primitiveResult = Decoupled(new RtPrimitiveUnitResult(params))
    val instanceResult = Decoupled(new RtInstanceUnitResult(params))
  })

  private val nodes = Seq.fill(params.nodeUnitCount)(
    Module(new RtNodeUnit(params, nodeLatency)))
  private val primitives = Seq.fill(params.primitiveUnitCount)(
    Module(new RtPrimitiveUnit(params, primitiveLatency)))
  private val instances = Seq.fill(params.instanceUnitCount)(
    Module(new RtInstanceUnit(params, instanceLatency)))

  private def dispatch[T <: Data](
    input: chisel3.util.DecoupledIO[T],
    unitInputs: Seq[chisel3.util.DecoupledIO[T]]
  ): Unit = {
    val readyMask = VecInit(unitInputs.map(_.ready)).asUInt
    val selected = PriorityEncoderOH(readyMask)
    input.ready := readyMask.orR
    for ((unitInput, index) <- unitInputs.zipWithIndex) {
      unitInput.valid := input.valid && selected(index)
      unitInput.bits := input.bits
    }
  }

  private def collect[T <: Data](
    unitOutputs: Seq[chisel3.util.DecoupledIO[T]],
    output: chisel3.util.DecoupledIO[T],
    generator: => T
  ): Unit = {
    // Commit snapshots the owner before it accepts the live result payload.
    // Lock the selected physical unit under backpressure, not only the outer
    // producer port: a later result must not replace either owner or route kind.
    // Only the narrow grant is retained; payload stays in the unit's register.
    val arbiter = Module(new RtResettableRRArbiter(generator, unitOutputs.size))
    for ((unitOutput, index) <- unitOutputs.zipWithIndex) {
      arbiter.io.in(index) <> unitOutput
    }
    output <> arbiter.io.out
  }

  dispatch(io.nodeOperand, nodes.map(_.io.in))
  dispatch(io.primitiveOperand, primitives.map(_.io.in))
  dispatch(io.instanceOperand, instances.map(_.io.in))
  collect(nodes.map(_.io.out), io.nodeResult, new RtNodeUnitResult(params))
  collect(primitives.map(_.io.out), io.primitiveResult,
    new RtPrimitiveUnitResult(params))
  collect(instances.map(_.io.out), io.instanceResult,
    new RtInstanceUnitResult(params))
}
