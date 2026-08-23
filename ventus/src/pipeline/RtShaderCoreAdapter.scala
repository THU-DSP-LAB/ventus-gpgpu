/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package pipeline

import chisel3._
import chisel3.util.{Decoupled, Enum, PopCount}
import rtcore._
import top.parameters._

/** Converts one held vector execution packet into the V5 header/lane-beat carrier. */
class RtShaderCoreAdapter(params: RtCoreParams = RtCoreParams()) extends Module {
  require(params.laneCount == num_thread)
  require(params.destinationVregBits == regidx_width + regext_width)
  require(xLen == 32)

  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new vExeData))
    val issueHeader = Decoupled(new RtHardOpIssueHeader(params))
    val issueLaneBeat = Decoupled(new RtHardOpIssueLaneBeat(params))

    val traverseWriteback = Flipped(Decoupled(new RtTraverseWriteback(params)))
    val releaseCompletion = Flipped(Decoupled(new RtReleaseCompletion(params)))
    val protocolFault = Flipped(Decoupled(new RtProtocolFault(params.widths)))
    val vectorWriteback = Decoupled(new WriteVecCtrl)
    val releaseRetire = Decoupled(new RtReleaseCompletion(params))
    val faultToWarp = Decoupled(new RtProtocolFault(params.widths))
    val hardOpBusyMask = Output(UInt(params.warpCount.W))
  })

  private val Seq(idle, sendHeader, sendPds, sendPrivate, waitCompletion) = Enum(5)
  private val state = RegInit(idle)
  private val held = Reg(new vExeData)
  private val beatIndex = RegInit(0.U(params.issueBeatIndexBits.W))
  private val busy = RegInit(0.U(params.warpCount.W))

  io.hardOpBusyMask := busy
  private val inputWarpInRange = io.in.bits.ctrl.wid < params.warpCount.U
  private val inputWarpBusy = Mux(inputWarpInRange, busy(io.in.bits.ctrl.wid), true.B)
  io.in.ready := state === idle && !inputWarpBusy &&
    io.in.bits.ctrl.rt_cmd =/= RtDecodeCmd.None

  when(io.in.fire) {
    held := io.in.bits
    busy := busy.bitSet(io.in.bits.ctrl.wid, true.B)
    state := sendHeader
  }

  private val isTraverse = held.ctrl.rt_cmd === RtDecodeCmd.Traverse
  io.issueHeader.valid := state === sendHeader
  io.issueHeader.bits.operation := Mux(isTraverse, RtHardOp.Traverse, RtHardOp.Release)
  io.issueHeader.bits.hardwareWarpId := held.ctrl.wid
  io.issueHeader.bits.destinationVreg := Mux(isTraverse, held.ctrl.reg_idxw, 0.U)
  io.issueHeader.bits.issuePc := held.ctrl.pc
  io.issueHeader.bits.activeLaneMask := held.mask.asUInt
  when(io.issueHeader.fire) {
    beatIndex := 0.U
    state := sendPds
  }

  private val currentLaneValid = Wire(UInt(params.issueLanesPerBeat.W))
  private val currentPdsAddress = Wire(Vec(params.issueLanesPerBeat, UInt(32.W)))
  private val currentPrivateAddress = Wire(Vec(params.issueLanesPerBeat, UInt(32.W)))
  currentLaneValid := 0.U
  currentPdsAddress := 0.U.asTypeOf(currentPdsAddress)
  currentPrivateAddress := 0.U.asTypeOf(currentPrivateAddress)
  for (beat <- 0 until params.issueBeatCount) {
    when(beatIndex === beat.U) {
      currentLaneValid := VecInit(held.mask.slice(
        beat * params.issueLanesPerBeat,
        (beat + 1) * params.issueLanesPerBeat
      )).asUInt
      for (lane <- 0 until params.issueLanesPerBeat) {
        val absoluteLane = beat * params.issueLanesPerBeat + lane
        currentPdsAddress(lane) := held.in1(absoluteLane)
        currentPrivateAddress(lane) := held.in2(absoluteLane)
      }
    }
  }

  private val sendingPds = state === sendPds
  private val sendingPrivate = state === sendPrivate
  io.issueLaneBeat.valid := (sendingPds || sendingPrivate) && currentLaneValid.orR
  io.issueLaneBeat.bits.addressKind := Mux(sendingPds,
    RtIssueAddressKind.Pds, RtIssueAddressKind.Private)
  io.issueLaneBeat.bits.beatIndex := beatIndex
  io.issueLaneBeat.bits.laneValid := currentLaneValid
  io.issueLaneBeat.bits.address := Mux(sendingPds,
    currentPdsAddress, currentPrivateAddress)

  private def advanceBeat(nextState: UInt): Unit = {
    when(beatIndex === (params.issueBeatCount - 1).U) {
      beatIndex := 0.U
      state := nextState
    }.otherwise {
      beatIndex := beatIndex + 1.U
    }
  }

  when(sendingPds) {
    when(!currentLaneValid.orR || io.issueLaneBeat.fire) {
      advanceBeat(Mux(isTraverse, sendPrivate, waitCompletion))
    }
  }
  when(sendingPrivate) {
    when(!currentLaneValid.orR || io.issueLaneBeat.fire) {
      advanceBeat(waitCompletion)
    }
  }

  private val writebackMatches = state === waitCompletion &&
    io.traverseWriteback.bits.hardwareWarpId === held.ctrl.wid
  io.vectorWriteback.valid := io.traverseWriteback.valid && writebackMatches
  io.vectorWriteback.bits.wb_wvd_rd := io.traverseWriteback.bits.result
  io.vectorWriteback.bits.wvd_mask := io.traverseWriteback.bits.writeMask.asBools
  io.vectorWriteback.bits.wvd := true.B
  io.vectorWriteback.bits.reg_idxw := io.traverseWriteback.bits.destinationVreg
  io.vectorWriteback.bits.warp_id := io.traverseWriteback.bits.hardwareWarpId
  if (SPIKE_OUTPUT) {
    io.vectorWriteback.bits.spike_info.get := held.ctrl.spike_info.get
  }
  io.traverseWriteback.ready := writebackMatches && io.vectorWriteback.ready

  private val releaseMatches = state === waitCompletion &&
    io.releaseCompletion.bits.hardwareWarpId === held.ctrl.wid
  io.releaseRetire.valid := io.releaseCompletion.valid && releaseMatches
  io.releaseRetire.bits := io.releaseCompletion.bits
  io.releaseCompletion.ready := releaseMatches && io.releaseRetire.ready

  private val faultMatches = state === waitCompletion &&
    io.protocolFault.bits.hardwareWarpId === held.ctrl.wid
  io.faultToWarp.valid := io.protocolFault.valid && faultMatches
  io.faultToWarp.bits := io.protocolFault.bits
  io.protocolFault.ready := faultMatches && io.faultToWarp.ready

  private val completionFire = io.traverseWriteback.fire ||
    io.releaseCompletion.fire || io.protocolFault.fire
  when(completionFire) {
    assert(PopCount(VecInit(io.traverseWriteback.fire,
      io.releaseCompletion.fire, io.protocolFault.fire)) === 1.U)
    busy := busy.bitSet(held.ctrl.wid, false.B)
    state := idle
  }
}
