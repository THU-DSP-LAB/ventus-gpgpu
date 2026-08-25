/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.Decoupled

/** Producer-local compute/output holding boundary.
  *
  * Results are deliberately not arbitrated or widened here.  Each producer's
  * holding register remains the transient owner until its lightweight route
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
    val nodeOperand = Flipped(Decoupled(new RtComputeOperand(params)))
    val primitiveOperand = Flipped(Decoupled(new RtComputeOperand(params)))
    val instanceOperand = Flipped(Decoupled(new RtComputeOperand(params)))
    val nodeResult = Decoupled(new RtNodeUnitResult(params))
    val primitiveResult = Decoupled(new RtPrimitiveUnitResult(params))
    val instanceResult = Decoupled(new RtInstanceUnitResult(params))
  })

  private val node = Module(new RtNodeUnit(params, nodeLatency))
  private val primitive = Module(new RtPrimitiveUnit(params, primitiveLatency))
  private val instance = Module(new RtInstanceUnit(params, instanceLatency))

  node.io.in <> io.nodeOperand
  primitive.io.in <> io.primitiveOperand
  instance.io.in <> io.instanceOperand
  io.nodeResult <> node.io.out
  io.primitiveResult <> primitive.io.out
  io.instanceResult <> instance.io.out
}
