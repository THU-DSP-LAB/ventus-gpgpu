/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Fill, MuxLookup}

/** The only module allowed to project typed traversal facts into Software-PDS
  * sector bytes. */
class RtBoundaryFormatter extends Module {
  val io = IO(new Bundle {
    val projection = Input(new RtBoundaryProjection)
    val pdsBaseAddress = Input(UInt(32.W))
    val facts = Output(new RtBoundaryFacts)
  })

  private val projection = io.projection
  private val primitive = projection.primitive
  private val procedural = projection.kind ===
    RtBoundaryProjectionKind.ProceduralCandidate
  private val committed = projection.kind ===
    RtBoundaryProjectionKind.CommittedTriangle
  private val primitiveProjection =
    projection.kind === RtBoundaryProjectionKind.TriangleCandidate ||
      procedural || committed
  // The current Ventus callback ABI exposes metadata[24] through the legacy
  // need_software_opacity_test field.  Every non-opaque triangle boundary
  // therefore sets it; procedural candidates use the producer's any-hit
  // eligibility policy bit.  Committed triangle records keep it clear.
  private val softwareOpacityTest =
    projection.kind === RtBoundaryProjectionKind.TriangleCandidate ||
      (procedural && primitive.policyFlags(0))

  io.facts := 0.U.asTypeOf(io.facts)
  io.facts.pdsAddress := io.pdsBaseAddress + Mux(committed,
    "hc0".U, "h60".U)

  private val metadata = Cat(0.U(6.W), committed,
    softwareOpacityTest,
    Mux(procedural, 0.U(8.W), 1.U(8.W)),
    Mux(procedural, 0.U(6.W), 8.U(6.W)),
    Mux(procedural, 0.U(8.W), primitive.hitKind),
    Mux(procedural, 2.U(2.W), 1.U(2.W)))
  private val hitT = Mux(procedural, 0.U, primitive.hitTBits)
  private val baryU = Mux(procedural, 0.U, primitive.baryUBits)
  private val baryV = Mux(procedural, 0.U, primitive.baryVBits)
  private val primitiveRecord =
    hitT |
    (primitive.instanceSbtContribution << 32) |
    (primitive.geometryIndex << 64) |
    (primitive.primitiveIndex << 96) |
    (primitive.instanceMetadataRef << 128) |
    (metadata << 192) |
    (primitive.primitiveRef << 256) |
    (primitive.instanceIndex << 320) |
    (primitive.instanceCustomIndex << 352) |
    (baryU << 512) |
    (baryV << 544)

  // Traversal causes are an internal hardware namespace.  Software consumes
  // the stable ADR-0008 S3 diagnostic classes instead.
  private val diagnosticClass = MuxLookup(projection.faultClass, 7.U(8.W))(Seq(
    1.U -> 2.U, // VTAS profile/header -> MALFORMED_AS
    2.U -> 2.U, // VTAS node type/encoding -> MALFORMED_AS
    3.U -> 4.U, // parent/replay -> RETURN_BINDING_FAULT
    4.U -> 1.U, // memory access -> ADDRESS_FAULT
    5.U -> 8.U, // non-finite interval/input -> INVALID_TRACE_INPUT
    6.U -> 3.U, // unrecoverable frontier -> FRONTIER_OVERFLOW
    7.U -> 7.U, // callback state -> INTERNAL_INVARIANT
    8.U -> 6.U  // unsupported geometry/flag -> UNSUPPORTED_FEATURE
  ))
  private val faultOperation = MuxLookup(projection.faultProducerKind,
    8.U(32.W))(Seq(
      RtProducerKind.Node -> 6.U,       // BOX_TEST
      RtProducerKind.Primitive -> 7.U,  // PRIMITIVE_TEST
      RtProducerKind.Instance -> 5.U,   // INSTANCE_FETCH_OR_TRANSITION
      RtProducerKind.Stack -> 8.U       // FRONTIER_PUSH_OR_REPLAY
    ))
  private val diagnosticHeader = diagnosticClass | (1.U << 8) // terminate lane
  private val faultRecord = diagnosticHeader |
    (faultOperation << 32) |
    (projection.faultOffendingReference << 64) |
    (projection.faultDetail << 128)

  when(primitiveProjection) {
    io.facts.pdsSectorValid := "b000111".U
    io.facts.byteMask := Fill(96, 1.U(1.W))
    io.facts.data := primitiveRecord
  }.elsewhen(projection.kind === RtBoundaryProjectionKind.Fault) {
    io.facts.pdsSectorValid := "b000001".U
    io.facts.byteMask := ((BigInt(1) << 32) - 1).U
    io.facts.data := faultRecord
  }

  // The original 64-byte trace-input prefix remains the public authority for
  // the lifetime. Boundary publication is allowed to update only the selected
  // result regions beginning at +0x60 (or the committed image at +0xc0).
  // This assertion exists only in semantic-audit elaborations.
  when(projection.kind =/= RtBoundaryProjectionKind.None) {
    RtSemanticAuditScaffold.check(
      io.facts.pdsAddress >= io.pdsBaseAddress + "h40".U,
      "RT boundary publication overlaps immutable trace-input prefix")
  }
}
