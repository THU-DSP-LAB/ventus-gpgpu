/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package pipeline

import chisel3._
import chisel3.util.{Decoupled, Enum}
import rtcore._
import top.parameters._

/** Packetizes one vector execution packet and independently adapts completions. */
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
    val packetTransferComplete = Output(Bool())
  })

  private val Seq(idle, sendHeader, sendPds, sendPrivate) = Enum(4)
  private val state = RegInit(idle)
  private val held = Reg(new vExeData)
  private val beatIndex = RegInit(0.U(params.issueBeatIndexBits.W))
  private val spikeInfoByWarp = if (SPIKE_OUTPUT)
    Some(Reg(Vec(params.warpCount, new InstWriteBack))) else None

  private val inputWarpInRange = io.in.bits.ctrl.wid < params.warpCount.U
  io.in.ready := state === idle && inputWarpInRange &&
    io.in.bits.ctrl.rt_cmd =/= RtDecodeCmd.None

  when(io.in.fire) {
    held := io.in.bits
    if (SPIKE_OUTPUT) {
      spikeInfoByWarp.get(io.in.bits.ctrl.wid) := io.in.bits.ctrl.spike_info.get
    }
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
        // The accepted assembly order is `vd, v_pds, v_private`, while the
        // V5 encoding places PDS in vs2 and private in vs1.  Ventus therefore
        // presents private through in1 and PDS through in2.
        currentPdsAddress(lane) := held.in2(absoluteLane)
        currentPrivateAddress(lane) := held.in1(absoluteLane)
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

  io.packetTransferComplete := false.B
  private def advanceBeat(nextState: UInt): Unit = {
    when(beatIndex === (params.issueBeatCount - 1).U) {
      beatIndex := 0.U
      state := nextState
      when(nextState === idle) {
        io.packetTransferComplete := true.B
      }
    }.otherwise {
      beatIndex := beatIndex + 1.U
    }
  }

  when(sendingPds) {
    when(!currentLaneValid.orR || io.issueLaneBeat.fire) {
      advanceBeat(Mux(isTraverse, sendPrivate, idle))
    }
  }
  when(sendingPrivate) {
    when(!currentLaneValid.orR || io.issueLaneBeat.fire) {
      advanceBeat(idle)
    }
  }

  io.vectorWriteback.valid := io.traverseWriteback.valid
  io.vectorWriteback.bits.wb_wvd_rd := io.traverseWriteback.bits.result
  io.vectorWriteback.bits.wvd_mask := io.traverseWriteback.bits.writeMask.asBools
  io.vectorWriteback.bits.wvd := true.B
  io.vectorWriteback.bits.reg_idxw := io.traverseWriteback.bits.destinationVreg
  io.vectorWriteback.bits.warp_id := io.traverseWriteback.bits.hardwareWarpId
  if (SPIKE_OUTPUT) {
    val safeWarp = Mux(io.traverseWriteback.bits.hardwareWarpId < params.warpCount.U,
      io.traverseWriteback.bits.hardwareWarpId, 0.U)
    io.vectorWriteback.bits.spike_info.get := spikeInfoByWarp.get(safeWarp)
  }
  io.traverseWriteback.ready := io.vectorWriteback.ready

  io.releaseRetire.valid := io.releaseCompletion.valid
  io.releaseRetire.bits := io.releaseCompletion.bits
  io.releaseCompletion.ready := io.releaseRetire.ready

  io.faultToWarp.valid := io.protocolFault.valid
  io.faultToWarp.bits := io.protocolFault.bits
  io.protocolFault.ready := io.faultToWarp.ready

  // A synchronous ingress fault terminates only the matching packet transfer;
  // completions for an older/different warp remain independent of `held`.
  when(io.protocolFault.fire && state =/= idle &&
    io.protocolFault.bits.hardwareWarpId === held.ctrl.wid) {
    state := idle
    io.packetTransferComplete := true.B
  }

  when(io.traverseWriteback.valid) {
    assert(io.traverseWriteback.bits.hardwareWarpId < params.warpCount.U)
  }
  when(io.releaseCompletion.valid) {
    assert(io.releaseCompletion.bits.hardwareWarpId < params.warpCount.U)
  }
  when(io.protocolFault.valid) {
    assert(io.protocolFault.bits.hardwareWarpId < params.warpCount.U)
  }
}
