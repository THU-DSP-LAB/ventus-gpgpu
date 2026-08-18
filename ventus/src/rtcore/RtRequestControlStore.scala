/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, PopCount, PriorityEncoder, Valid}

case class RtRequestControlStoreParams(
  entryCount: Int,
  readPortCount: Int,
  widths: RtV5BundleWidths
) {
  require(entryCount > 0)
  require(readPortCount > 0)
  require((BigInt(1) << widths.requestIndexBits) >= entryCount)
}

class RtRequestControlStoreWrite(params: RtRequestControlStoreParams) extends Bundle {
  val requestControlIndex = UInt(params.widths.requestIndexBits.W)
  val control = new RtRequestControlEntry(params.widths)
  val commitStateWriteEnable = Bool()
  val commitState = new RtRequestCommitState(params.widths)
}

class RtRequestControlStore(params: RtRequestControlStoreParams) extends Module {
  val io = IO(new Bundle {
    val write = Flipped(Valid(new RtRequestControlStoreWrite(params)))
    val readIndex = Input(Vec(params.readPortCount, UInt(params.widths.requestIndexBits.W)))
    val controlRead = Output(Vec(params.readPortCount, new RtRequestControlEntry(params.widths)))
    val commitStateRead = Output(Vec(params.readPortCount, new RtRequestCommitState(params.widths)))
    val readyMask = Output(Vec(4, UInt(params.entryCount.W)))
    val freeMask = Output(UInt(params.entryCount.W))
  })

  private val emptyControl = 0.U.asTypeOf(new RtRequestControlEntry(params.widths))
  private val emptyCommitState = 0.U.asTypeOf(new RtRequestCommitState(params.widths))
  private val controlRows = RegInit(VecInit(Seq.fill(params.entryCount)(
    0.U.asTypeOf(new RtRequestControlEntry(params.widths))
  )))
  private val commitStateRows = RegInit(VecInit(Seq.fill(params.entryCount)(
    0.U.asTypeOf(new RtRequestCommitState(params.widths))
  )))

  for (port <- 0 until params.readPortCount) {
    val readInRange = io.readIndex(port) < params.entryCount.U
    io.controlRead(port) := Mux(readInRange, controlRows(io.readIndex(port)), emptyControl)
    io.commitStateRead(port) := Mux(readInRange, commitStateRows(io.readIndex(port)), emptyCommitState)
    assert(readInRange, "RT request-control read index is out of range")
  }

  val readyProjection = Wire(Vec(4, Vec(params.entryCount, Bool())))
  val freeProjection = Wire(Vec(params.entryCount, Bool()))
  for (entry <- 0 until params.entryCount) {
    freeProjection(entry) := controlRows(entry).phase === RtRequestPhase.Free
    for (target <- 0 until 4) {
      readyProjection(target)(entry) :=
        controlRows(entry).phase === RtRequestPhase.Ready &&
          controlRows(entry).target === target.U(RtTarget.width.W)
    }
    assert(PopCount(VecInit((0 until 4).map(target => readyProjection(target)(entry)))) <= 1.U)
  }
  io.freeMask := freeProjection.asUInt
  for (target <- 0 until 4) {
    io.readyMask(target) := readyProjection(target).asUInt
  }

  when(io.write.valid) {
    val writeIndex = io.write.bits.requestControlIndex
    val stack = RtStackControl.unpack(io.write.bits.control.stackControl)

    assert(writeIndex < params.entryCount.U, "RT request-control write index is out of range")
    assert(RtRequestPhase.isLegal(io.write.bits.control.phase), "RT request phase is reserved")
    assert(stack.reservedZero === 0.U, "RT stack-control reserved bits must remain zero")
    assert(stack.stackCount <= 6.U, "RT stack count exceeds the six-slot frontier")
    when(stack.stackCount =/= 0.U) {
      assert(stack.stackTopPtr < 6.U, "RT stack top points outside the six-slot frontier")
    }
    when(stack.currentEntryValid) {
      assert(stack.currentEntrySlot < 6.U, "RT current entry points outside the six-slot frontier")
    }

    when(writeIndex < params.entryCount.U) {
      controlRows(writeIndex) := io.write.bits.control
      when(io.write.bits.commitStateWriteEnable) {
        commitStateRows(writeIndex) := io.write.bits.commitState
      }
    }
  }
}

class RtRoundRobinSelector(entryCount: Int, requestIndexBits: Int) extends Module {
  require(entryCount > 0)
  require(requestIndexBits > 0)
  require((BigInt(1) << requestIndexBits) >= entryCount)

  val io = IO(new Bundle {
    val readyMask = Input(UInt(entryCount.W))
    val issue = Decoupled(UInt(requestIndexBits.W))
  })

  private val nextStart = RegInit(0.U(requestIndexBits.W))
  private val selectedFromMask = Wire(UInt(requestIndexBits.W))
  private val holding = RegInit(false.B)
  private val heldIndex = Reg(UInt(requestIndexBits.W))

  if (entryCount == 1) {
    selectedFromMask := 0.U
  } else {
    val rotated = (Cat(io.readyMask, io.readyMask) >> nextStart)(entryCount - 1, 0)
    val offset = PriorityEncoder(rotated)
    val unwrapped = Wire(UInt((requestIndexBits + 1).W))
    unwrapped := nextStart +& offset
    selectedFromMask := Mux(unwrapped >= entryCount.U, unwrapped - entryCount.U, unwrapped)
  }

  io.issue.valid := holding || io.readyMask.orR
  io.issue.bits := Mux(holding, heldIndex, selectedFromMask)

  when(io.issue.fire) {
    holding := false.B
    nextStart := Mux(io.issue.bits === (entryCount - 1).U, 0.U, io.issue.bits + 1.U)
  }.elsewhen(io.issue.valid && !io.issue.ready && !holding) {
    holding := true.B
    heldIndex := selectedFromMask
  }
}
