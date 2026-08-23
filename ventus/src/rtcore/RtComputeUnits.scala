/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, log2Ceil}

abstract class RtTypedComputeUnit(
  params: RtCoreParams,
  producerKind: Int,
  latency: Int
) extends Module {
  require(latency > 0)

  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtComputeOperand(params)))
    val out = Decoupled(new RtTypedUnitResult(params))
  })

  private val busy = RegInit(false.B)
  private val countdown = RegInit(0.U(math.max(1, log2Ceil(latency + 1)).W))
  private val result = Reg(new RtTypedUnitResult(params))

  io.in.ready := !busy
  io.out.valid := busy && countdown === 0.U
  io.out.bits := result

  when(io.in.fire) {
    // The producer-specific decode/FSM supplies the candidate kind together
    // with its raw typed payload. This common tail validates the producer/kind
    // pairing, applies the implementation-profile latency and holds the owner
    // stable until Result Commit accepts it.
    val candidateResult = io.in.bits.resultKindCandidate
    val resultLegal = RtResultKind.isLegal(producerKind.U, candidateResult)
    val fault = io.in.bits.accessFault || !resultLegal

    busy := true.B
    countdown := (latency - 1).U
    result.header.requestControlIndex := io.in.bits.requestControlIndex
    result.header.producerKind := producerKind.U
    result.header.resultKind := Mux(fault, RtResultKind.FaultValue.U, candidateResult)
    result.payload := io.in.bits.rawPayload(583, 0)
    result.faultFacts := Mux(
      fault,
      Cat(Mux(io.in.bits.accessFault, io.in.bits.faultClass, "h09".U), 0.U(96.W)),
      0.U
    )
  }

  when(busy && countdown =/= 0.U) {
    countdown := countdown - 1.U
  }
  when(io.out.fire) {
    busy := false.B
  }
}

class RtNodeUnit(params: RtCoreParams, latency: Int = 60)
  extends RtTypedComputeUnit(params, RtProducerKind.NodeValue, latency)

class RtPrimitiveUnit(params: RtCoreParams, latency: Int = 74)
  extends RtTypedComputeUnit(params, RtProducerKind.PrimitiveValue, latency)

class RtInstanceUnit(params: RtCoreParams, latency: Int = 105)
  extends RtTypedComputeUnit(params, RtProducerKind.InstanceValue, latency)

class RtFrontierUnit(params: RtCoreParams, latency: Int = 6)
  extends RtTypedComputeUnit(params, RtProducerKind.StackValue, latency)
