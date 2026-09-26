/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package pipeline

import chisel3._
import chisel3.util.{Decoupled, Valid}
import rtcore._
import top.parameters._

/** Production RT synthesis boundary, also instantiated directly by pipe.
  *
  * The existing adapter held packet is the SM-side input register. The existing
  * Memory Unit request holding is the backend-side output register. Composition
  * adds no queue, register, arbitration or cycle of latency. Physical Shared /
  * L1D routing, ordinary LSU arbitration and the SM scoreboard stay outside.
  */
class RtSubsystem(
  profile: RtCoreElaborationProfile,
  outstandingEntryCount: Int = rt_outstanding_entries,
  destinationIndexBits: Int = 5
) extends Module {
  private val params = profile.core
  private val memoryParams = RtMemoryUnitParams(params, outstandingEntryCount, destinationIndexBits)
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new vExeData))
    val vectorWriteback = Decoupled(new WriteVecCtrl)
    val releaseRetire = Decoupled(new RtReleaseCompletion(params))
    val releaseCommit = Valid(new RtReleaseCompletion(params))
    val faultToWarp = Decoupled(new RtProtocolFault(params.widths))
    val packetTransferComplete = Output(Bool())
    val traverseIssueEligible = Output(UInt(params.warpCount.W))
    val releaseIssueEligible = Output(UInt(params.warpCount.W))
    val fenceReady = Input(Vec(params.warpCount, Bool()))
    val placementValid = Input(Vec(params.warpCount, Bool()))
    val privateRegionBase = Input(Vec(params.warpCount, UInt(32.W)))
    val privateRegionLimit = Input(Vec(params.warpCount, UInt(32.W)))
    val memoryRequest = Decoupled(new RtMemoryBackendRequest(memoryParams))
    val memoryResponse = Flipped(Decoupled(new RtMemoryBackendResponse(memoryParams)))
    val memoryProtocolFault = Decoupled(new RtMemoryProtocolFault(memoryParams))
  })

  private val adapter = Module(new RtShaderCoreAdapter(params))
  private val core = Module(new RtProductionCore(params, Some(profile.schedulers), destinationIndexBits))
  private val memory = Module(new RtMemoryUnit(memoryParams))

  adapter.io.in <> io.in
  io.vectorWriteback <> adapter.io.vectorWriteback
  io.releaseRetire <> adapter.io.releaseRetire
  io.releaseCommit := core.io.releaseCommit
  io.faultToWarp <> adapter.io.faultToWarp
  io.packetTransferComplete := adapter.io.packetTransferComplete
  core.io.issueHeader <> adapter.io.issueHeader
  core.io.issueLaneBeat <> adapter.io.issueLaneBeat
  adapter.io.traverseWriteback <> core.io.traverseWriteback
  adapter.io.releaseCompletion <> core.io.releaseCompletion
  adapter.io.protocolFault <> core.io.protocolFault
  core.io.fenceReady := io.fenceReady
  core.io.placementValid := io.placementValid
  core.io.privateRegionBase := io.privateRegionBase
  core.io.privateRegionLimit := io.privateRegionLimit
  io.traverseIssueEligible := core.io.traverseIssueEligible
  io.releaseIssueEligible := core.io.releaseIssueEligible
  memory.io.logicalRequest <> core.io.memoryRequest
  core.io.memoryResponse <> memory.io.logicalResponse
  io.memoryRequest <> memory.io.backendRequest
  memory.io.backendResponse <> io.memoryResponse
  io.memoryProtocolFault <> memory.io.protocolFault
}
