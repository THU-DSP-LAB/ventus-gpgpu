/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, Enum, Mux1H, MuxLookup, PopCount, log2Ceil}
import fudian.{FADD, FMUL}
import pipeline.FloatDivSqrt

/** One shared add/multiply datapath.  Multi-cycle traversal units sequence this
  * pair instead of elaborating a separate FPU for every expression. */
private class RtFp32AddMul extends Module {
  val io = IO(new Bundle {
    val a = Input(UInt(32.W))
    val b = Input(UInt(32.W))
    val subtract = Input(Bool())
    val multiply = Input(Bool())
    val result = Output(UInt(32.W))
  })
  private val add = Module(new FADD(8, 24))
  private val mul = Module(new FMUL(8, 24))
  add.io.a := io.a
  add.io.b := Mux(io.subtract, Cat(~io.b(31), io.b(30, 0)), io.b)
  add.io.rm := 0.U
  mul.io.a := io.a
  mul.io.b := io.b
  mul.io.rm := 0.U
  io.result := Mux(io.multiply, mul.io.result, add.io.result)
}

abstract class RtComputeUnitBase extends Module {
  protected def fpNaN(a: UInt): Bool = a(30, 23) === "hff".U && a(22, 0).orR
  protected def fpFinite(a: UInt): Bool = a(30, 23) =/= "hff".U
  private def fpZero(a: UInt): Bool = a(30, 0) === 0.U
  private def fpKey(a: UInt): UInt = Mux(a(31), ~a, a ^ "h80000000".U)
  protected def fpEq(a: UInt, b: UInt): Bool =
    !fpNaN(a) && !fpNaN(b) && (a === b || (fpZero(a) && fpZero(b)))
  protected def fpLt(a: UInt, b: UInt): Bool =
    !fpNaN(a) && !fpNaN(b) && !(fpZero(a) && fpZero(b)) && fpKey(a) < fpKey(b)
  protected def fpLe(a: UInt, b: UInt): Bool = fpLt(a, b) || fpEq(a, b)
  protected def fpMin(a: UInt, b: UInt): UInt = Mux(fpLt(a, b), a, b)
  protected def fpMax(a: UInt, b: UInt): UInt = Mux(fpLt(a, b), b, a)
  protected def faultFacts(accessFault: Bool, faultClass: UInt): UInt =
    Cat(Mux(accessFault, faultClass, "h09".U(8.W)), 0.U(96.W))
}

class RtNodeUnit(params: RtCoreParams, latency: Int = 2)
  extends RtComputeUnitBase {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtComputeOperand(params)))
    val out = Decoupled(new RtNodeUnitResult(params))
  })
  require(latency > 0)
  private val Seq(idle, diagnosticDelay, slab, finish, output) = Enum(5)
  private val state = RegInit(idle)
  private val delay = RegInit(0.U(math.max(1, log2Ceil(latency + 1)).W))
  private val heldOperand = Reg(new RtComputeOperand(params))
  private val heldResult = Reg(new RtNodeUnitResult(params))
  private val childIndex = RegInit(0.U(2.W))
  private val axisIndex = RegInit(0.U(2.W))
  private val phase = RegInit(0.U(2.W))
  private val difference = Reg(UInt(32.W))
  private val t0 = Reg(UInt(32.W))
  private val runningNear = Reg(UInt(32.W))
  private val runningFar = Reg(UInt(32.W))
  private val runningInside = RegInit(true.B)
  private val childNear = Reg(Vec(4, UInt(32.W)))
  private val childHit = RegInit(VecInit(Seq.fill(4)(false.B)))
  private val malformedRef = RegInit(false.B)
  private val numericMalformed = RegInit(false.B)

  io.in.ready := state === idle
  io.out.valid := state === output
  io.out.bits := heldResult

  private def word(data: UInt, byteOffset: Int): UInt =
    data(byteOffset * 8 + 31, byteOffset * 8)
  private def byte(data: UInt, byteOffset: Int): UInt =
    data(byteOffset * 8 + 7, byteOffset * 8)
  private val minWords = VecInit(Seq(0x10, 0x20, 0x30).map { base =>
    VecInit((0 until 4).map(child => word(heldOperand.globalData, base + child * 4)))
  })
  private val maxWords = VecInit(Seq(0x40, 0x50, 0x60).map { base =>
    VecInit((0 until 4).map(child => word(heldOperand.globalData, base + child * 4)))
  })
  private val origin = VecInit((0 until 3).map(axis =>
    word(heldOperand.privateData, 0x40 + axis * 4)))
  private val inverse = VecInit((0 until 3).map(axis =>
    word(heldOperand.privateData, 0x4c + axis * 4)))
  private val tMin = word(heldOperand.privateData, 0x30)
  private val tMax = word(heldOperand.privateData, 0x34)
  private val parallel = word(heldOperand.privateData, 0x3c)(16, 14)
  private val childRef = VecInit((0 until 4).map(child =>
    word(heldOperand.globalData, child * 4)))

  private val alu = Module(new RtFp32AddMul)
  alu.io.a := Mux(phase === 0.U || phase === 2.U,
    Mux(phase === 0.U, minWords(axisIndex)(childIndex), maxWords(axisIndex)(childIndex)),
    difference)
  alu.io.b := Mux(phase === 0.U || phase === 2.U,
    origin(axisIndex), inverse(axisIndex))
  alu.io.subtract := phase === 0.U || phase === 2.U
  alu.io.multiply := phase === 1.U || phase === 3.U

  when(io.in.fire) {
    heldOperand := io.in.bits
    heldResult := 0.U.asTypeOf(heldResult)
    heldResult.header.requestControlIndex := io.in.bits.requestControlIndex
    heldResult.header.producerKind := RtProducerKind.Node
    heldResult.context.hardwareWarpId := io.in.bits.control.hardwareWarpId
    heldResult.context.laneId := io.in.bits.control.laneId(params.laneIndexBits - 1, 0)
    heldResult.context.postPopStackControl := io.in.bits.control.stackControl
    heldResult.context.frontierSlotClass := io.in.bits.control.frontierSlotClass
    heldResult.context.selectedFrontierEntry := io.in.bits.selectedFrontierEntry
    heldResult.context.hotControlSnapshot := word(io.in.bits.privateData, 0x3c)
    heldResult.frontierSnapshot := io.in.bits.privateData(383, 0)
    when(io.in.bits.diagnosticOverride) {
      val legal = RtResultKind.isLegal(RtProducerKind.Node,
        io.in.bits.resultKindCandidate)
      val fault = io.in.bits.accessFault || !legal
      heldResult.header.resultKind := Mux(fault, RtResultKind.FaultValue.U,
        io.in.bits.resultKindCandidate)
      heldResult.payload := io.in.bits.rawPayload(287, 0).asTypeOf(new RtNodeResultPayload)
      heldResult.faultFacts := Mux(fault,
        faultFacts(io.in.bits.accessFault, io.in.bits.faultClass), 0.U)
      delay := (latency - 1).U
      state := diagnosticDelay
    }.elsewhen(io.in.bits.accessFault) {
      heldResult.header.resultKind := RtResultKind.FaultValue.U
      heldResult.faultFacts := faultFacts(true.B, io.in.bits.faultClass)
      state := output
    }.otherwise {
      childIndex := 0.U
      axisIndex := 0.U
      phase := 0.U
      runningNear := word(io.in.bits.privateData, 0x30)
      runningFar := word(io.in.bits.privateData, 0x34)
      runningInside := true.B
      childHit.foreach(_ := false.B)
      malformedRef := false.B
      numericMalformed := false.B
      state := slab
    }
  }

  when(state === diagnosticDelay) {
    when(delay === 0.U) { state := output }
      .otherwise { delay := delay - 1.U }
  }

  when(state === slab) {
    when(phase === 0.U) {
      difference := alu.io.result
      phase := 1.U
    }.elsewhen(phase === 1.U) {
      t0 := alu.io.result
      phase := 2.U
    }.elsewhen(phase === 2.U) {
      difference := alu.io.result
      phase := 3.U
    }.otherwise {
      val t1 = alu.io.result
      val axisParallel = parallel(axisIndex)
      val axisNear = Mux(axisParallel, tMin, fpMin(t0, t1))
      val axisFar = Mux(axisParallel, tMax, fpMax(t0, t1))
      val nextNear = fpMax(runningNear, axisNear)
      val nextFar = fpMin(runningFar, axisFar)
      val inside = !axisParallel ||
        (fpLe(minWords(axisIndex)(childIndex), origin(axisIndex)) &&
          fpLe(origin(axisIndex), maxWords(axisIndex)(childIndex)))
      val nextInside = runningInside && inside
      when(axisIndex === 2.U) {
        val refType = childRef(childIndex)(2, 0)
        val active = !fpNaN(minWords(0)(childIndex)) &&
          childRef(childIndex) =/= "hffffffff".U && refType =/= 0.U
        val badAlignment = Mux(refType === 1.U || refType === 3.U,
          childRef(childIndex)(6, 3).orR,
          Mux(refType === 2.U || refType === 4.U,
            childRef(childIndex)(5, 3).orR, false.B))
        val badRef = active && (refType > 4.U || badAlignment)
        childNear(childIndex) := nextNear
        childHit(childIndex) := active && !badRef && nextInside &&
          fpLe(nextNear, nextFar) && fpLt(nextNear, tMax)
        malformedRef := malformedRef || badRef
        when(childIndex === 3.U) {
          state := finish
        }.otherwise {
          childIndex := childIndex + 1.U
          axisIndex := 0.U
          runningNear := tMin
          runningFar := tMax
          runningInside := true.B
          phase := 0.U
        }
      }.otherwise {
        axisIndex := axisIndex + 1.U
        runningNear := nextNear
        runningFar := nextFar
        runningInside := nextInside
        phase := 0.U
      }
      val activeRef = childRef(childIndex) =/= "hffffffff".U &&
        childRef(childIndex)(2, 0) =/= 0.U
      val malformedBounds = activeRef &&
        (!fpFinite(minWords(axisIndex)(childIndex)) ||
          !fpFinite(maxWords(axisIndex)(childIndex)) ||
          !fpLe(minWords(axisIndex)(childIndex), maxWords(axisIndex)(childIndex)))
      val malformedProduct = activeRef && !axisParallel &&
        (!fpFinite(t0) || !fpFinite(t1))
      numericMalformed := numericMalformed || malformedBounds || malformedProduct
    }
  }

  private val rawRanks = Wire(Vec(4, UInt(3.W)))
  for (child <- 0 until 4) {
    rawRanks(child) := PopCount(VecInit((0 until 4).map { other =>
      childHit(other) && (fpLt(childNear(other), childNear(child)) ||
        (fpEq(childNear(other), childNear(child)) && other.U < child.U))
    }))
  }
  private val entryKind = RtFrontierEntry.kind(heldOperand.selectedFrontierEntry)
  private val anchor = RtFrontierEntry.childAnchor(heldOperand.selectedFrontierEntry)
  private val anchorPresent = childHit(anchor)
  private val anchorRank = rawRanks(anchor)
  private val applyAnchor =
    (entryKind === RtFrontierEntryKind.SameNodeReplay ||
      entryKind === RtFrontierEntryKind.ParentResume) &&
      RtFrontierEntry.anchorValid(heldOperand.selectedFrontierEntry)
  private val filteredHit = Wire(Vec(4, Bool()))
  for (child <- 0 until 4) {
    filteredHit(child) := childHit(child) &&
      (!applyAnchor || (anchorPresent &&
        (rawRanks(child) > anchorRank ||
          (RtFrontierEntry.inclusive(heldOperand.selectedFrontierEntry) &&
            rawRanks(child) === anchorRank))))
  }
  private val ranks = Wire(Vec(4, UInt(3.W)))
  for (child <- 0 until 4) {
    ranks(child) := PopCount(VecInit((0 until 4).map { other =>
      filteredHit(other) && (fpLt(childNear(other), childNear(child)) ||
        (fpEq(childNear(other), childNear(child)) && other.U < child.U))
    }))
  }
  private val nodePayload = Wire(new RtNodeResultPayload)
  nodePayload := 0.U.asTypeOf(nodePayload)
  nodePayload.childCount := PopCount(filteredHit)
  nodePayload.childValidMask := Mux(nodePayload.childCount === 0.U, 0.U,
    ((1.U(5.W) << nodePayload.childCount) - 1.U)(3, 0))
  for (rank <- 0 until 4) {
    val select = VecInit((0 until 4).map(child =>
      filteredHit(child) && ranks(child) === rank.U))
    val selectedRef = Mux1H(select, childRef)
    val refType = selectedRef(2, 0)
    nodePayload.child(rank).childRef := selectedRef
    nodePayload.child(rank).nearTBits := Mux1H(select, childNear)
    nodePayload.child(rank).childKind := MuxLookup(refType,
      RtTarget.FrontierControl)(Seq(
        1.U -> RtTarget.Node, 2.U -> RtTarget.Primitive,
        3.U -> RtTarget.Instance, 4.U -> RtTarget.Primitive))
    nodePayload.child(rank).domain := heldOperand.selectedFrontierEntry(34)
    nodePayload.child(rank).childSlot := Mux1H(select,
      VecInit((0 until 4).map(_.U(2.W))))
  }
  private val parentNodeRef = word(heldOperand.globalData, 0x70)
  private val parentChildIndex = byte(heldOperand.globalData, 0x74)
  private val nodeFlags = byte(heldOperand.globalData, 0x75)
  private val nodeRoot = nodeFlags(0)
  private val parentIsBox4 = parentNodeRef(2, 0) === 1.U &&
    !parentNodeRef(6, 3).orR
  private val tailReservedMalformed = nodeFlags(7, 1).orR ||
    heldOperand.globalData(0x7a * 8 + 47, 0x76 * 8).orR
  private val parentMalformed = Mux(nodeRoot,
    parentNodeRef =/= "hffffffff".U || parentChildIndex =/= "hff".U,
    parentNodeRef === "hffffffff".U || !parentIsBox4 ||
      parentChildIndex(7, 2).orR)
  private val currentNodeRef = heldOperand.selectedFrontierEntry(31, 0)
  private val currentEntryDomain = RtFrontierEntry.domain(heldOperand.selectedFrontierEntry)
  private val currentStack = RtStackControl.unpack(heldOperand.control.stackControl)
  private val directEntryMalformed = entryKind === RtFrontierEntryKind.Direct &&
    (RtFrontierEntry.anchorValid(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.inclusive(heldOperand.selectedFrontierEntry))
  private val replayEntryMalformed = entryKind === RtFrontierEntryKind.SameNodeReplay &&
    (RtFrontierEntry.inclusive(heldOperand.selectedFrontierEntry) &&
      !RtFrontierEntry.anchorValid(heldOperand.selectedFrontierEntry))
  private val parentEntryMalformed = entryKind === RtFrontierEntryKind.ParentResume &&
    (!RtFrontierEntry.anchorValid(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.inclusive(heldOperand.selectedFrontierEntry))
  private val entryMalformed = RtFrontierEntry.reservedMalformed(
      heldOperand.selectedFrontierEntry) ||
    currentNodeRef(2, 0) =/= 1.U || currentNodeRef(6, 3).orR ||
    currentEntryDomain =/= currentStack.crossAs ||
    entryKind === RtFrontierEntryKind.CrossAsReturn ||
    directEntryMalformed || replayEntryMalformed || parentEntryMalformed
  private val v2TailMalformed = tailReservedMalformed || parentMalformed

  when(state === finish) {
    val fault = malformedRef || numericMalformed || v2TailMalformed || entryMalformed
    heldResult.header.resultKind := Mux(fault, RtResultKind.FaultValue.U,
      MuxLookup(nodePayload.childCount, RtNodeResultKind.MultiChildValue.U)(Seq(
        0.U -> RtNodeResultKind.NoChildValue.U,
        1.U -> RtNodeResultKind.SingleChildValue.U)))
    heldResult.payload := nodePayload
    heldResult.recoveryFacts.parentNodeRef := parentNodeRef
    heldResult.recoveryFacts.parentChildAnchor := parentChildIndex(1, 0)
    heldResult.recoveryFacts.root := nodeRoot
    heldResult.recoveryFacts.metadataValid := !v2TailMalformed
    heldResult.faultFacts := Mux(fault, faultFacts(false.B, 0.U), 0.U)
    state := output
  }
  when(io.out.fire) { state := idle }
}

private object RtPrimitiveMicrocode {
  val Add = 0
  val Sub = 1
  val Mul = 2
  case class Op(kind: Int, destination: Int, a: Int, b: Int)

  val program: Seq[Op] = {
    val ops = collection.mutable.ArrayBuffer[Op]()
    for (axis <- 0 until 3) {
      ops += Op(Sub, 15 + axis, 3 + axis, axis)
      ops += Op(Sub, 18 + axis, 6 + axis, axis)
    }
    // p = cross(direction, e2)
    ops ++= Seq(
      Op(Mul, 34, 13, 20), Op(Mul, 35, 14, 19), Op(Sub, 21, 34, 35),
      Op(Mul, 34, 14, 18), Op(Mul, 35, 12, 20), Op(Sub, 22, 34, 35),
      Op(Mul, 34, 12, 19), Op(Mul, 35, 13, 18), Op(Sub, 23, 34, 35))
    def dot(destination: Int, a: Int, b: Int): Unit = {
      ops += Op(Mul, 34, a, b)
      ops += Op(Mul, 35, a + 1, b + 1)
      ops += Op(Mul, 36, a + 2, b + 2)
      ops += Op(Add, 37, 34, 35)
      ops += Op(Add, destination, 37, 36)
    }
    dot(24, 15, 21)
    for (axis <- 0 until 3) ops += Op(Sub, 25 + axis, 9 + axis, axis)
    dot(28, 25, 21)
    // q = cross(tvec, e1)
    ops ++= Seq(
      Op(Mul, 34, 26, 17), Op(Mul, 35, 27, 16), Op(Sub, 29, 34, 35),
      Op(Mul, 34, 27, 15), Op(Mul, 35, 25, 17), Op(Sub, 30, 34, 35),
      Op(Mul, 34, 25, 16), Op(Mul, 35, 26, 15), Op(Sub, 31, 34, 35))
    dot(32, 12, 29)
    dot(33, 18, 29)
    ops.toSeq
  }
}

class RtPrimitiveUnit(params: RtCoreParams, latency: Int = 4)
  extends RtComputeUnitBase {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtComputeOperand(params)))
    val out = Decoupled(new RtPrimitiveUnitResult(params))
  })
  require(latency > 0)
  import RtPrimitiveMicrocode._
  private val Seq(idle, diagnosticDelay, execute, divideInvDet, captureInvDet,
    scaleU, scaleV, scaleT, proceduralSlab, evaluate, output) = Enum(11)
  private val state = RegInit(idle)
  private val delay = RegInit(0.U(math.max(1, log2Ceil(latency + 1)).W))
  private val heldOperand = Reg(new RtComputeOperand(params))
  private val heldResult = Reg(new RtPrimitiveUnitResult(params))
  private val values = Reg(Vec(38, UInt(32.W)))
  private val pc = RegInit(0.U(math.max(1, log2Ceil(program.length)).W))
  private val baryU = Reg(UInt(32.W))
  private val baryV = Reg(UInt(32.W))
  private val hitT = Reg(UInt(32.W))
  private val invDet = Reg(UInt(32.W))
  private val dividerIssued = RegInit(false.B)
  private val proceduralAxis = RegInit(0.U(2.W))
  private val proceduralPhase = RegInit(0.U(2.W))
  private val proceduralDifference = Reg(UInt(32.W))
  private val proceduralT0 = Reg(UInt(32.W))
  private val proceduralNear = Reg(UInt(32.W))
  private val proceduralFar = Reg(UInt(32.W))
  private val proceduralInside = RegInit(true.B)
  private val proceduralHit = RegInit(false.B)
  private val proceduralNumericFault = RegInit(false.B)

  io.in.ready := state === idle
  io.out.valid := state === output
  io.out.bits := heldResult
  private def word(data: UInt, byteOffset: Int): UInt =
    data(byteOffset * 8 + 31, byteOffset * 8)
  private def dword(data: UInt, byteOffset: Int): UInt =
    data(byteOffset * 8 + 63, byteOffset * 8)

  private val operation = VecInit(program.map(_.kind.U(2.W)))(pc)
  private val destination = VecInit(program.map(_.destination.U(6.W)))(pc)
  private val sourceA = VecInit(program.map(_.a.U(6.W)))(pc)
  private val sourceB = VecInit(program.map(_.b.U(6.W)))(pc)
  private val alu = Module(new RtFp32AddMul)
  alu.io.a := values(sourceA)
  alu.io.b := values(sourceB)
  alu.io.subtract := operation === Sub.U
  alu.io.multiply := operation === Mul.U
  private val proceduralMin = VecInit((0 until 3).map(axis =>
    word(heldOperand.globalData, axis * 4)))
  private val proceduralMax = VecInit((0 until 3).map(axis =>
    word(heldOperand.globalData, 0x0c + axis * 4)))
  private val proceduralOrigin = VecInit((0 until 3).map(axis =>
    word(heldOperand.privateData, 0x40 + axis * 4)))
  private val proceduralInverse = VecInit((0 until 3).map(axis =>
    word(heldOperand.privateData, 0x4c + axis * 4)))
  private val proceduralParallel = word(heldOperand.privateData, 0x3c)(16, 14)

  when(state === proceduralSlab) {
    alu.io.a := Mux(proceduralPhase === 0.U || proceduralPhase === 2.U,
      Mux(proceduralPhase === 0.U, proceduralMin(proceduralAxis),
        proceduralMax(proceduralAxis)), proceduralDifference)
    alu.io.b := Mux(proceduralPhase === 0.U || proceduralPhase === 2.U,
      proceduralOrigin(proceduralAxis), proceduralInverse(proceduralAxis))
    alu.io.subtract := proceduralPhase === 0.U || proceduralPhase === 2.U
    alu.io.multiply := proceduralPhase === 1.U || proceduralPhase === 3.U
  }

  // Reuse the divider already exercised by Ventus' scalar/vector SFU path.
  private val divider = Module(new FloatDivSqrt)
  // The three ray-dependent numerators share one determinant reciprocal.
  // This keeps the unit at one FDIV invocation per triangle instead of three.
  divider.io.in.bits.a := "h3f800000".U
  divider.io.in.bits.b := values(24)
  divider.io.in.bits.c := 0.U
  divider.io.in.bits.rm := 0.U
  divider.io.in.bits.op := 0.U
  divider.io.in.valid := state === divideInvDet && !dividerIssued
  divider.io.out.ready := true.B
  when(divider.io.in.fire) {
    dividerIssued := true.B
  }
  when(divider.io.out.fire) {
    dividerIssued := false.B
    invDet := divider.io.out.bits.result
    state := scaleU
  }

  when(io.in.fire) {
    heldOperand := io.in.bits
    heldResult := 0.U.asTypeOf(heldResult)
    heldResult.header.requestControlIndex := io.in.bits.requestControlIndex
    heldResult.header.producerKind := RtProducerKind.Primitive
    heldResult.context.hardwareWarpId := io.in.bits.control.hardwareWarpId
    heldResult.context.laneId := io.in.bits.control.laneId(params.laneIndexBits - 1, 0)
    heldResult.context.postPopStackControl := io.in.bits.control.stackControl
    heldResult.context.frontierSlotClass := io.in.bits.control.frontierSlotClass
    heldResult.context.selectedFrontierEntry := io.in.bits.selectedFrontierEntry
    heldResult.context.hotControlSnapshot := word(io.in.bits.privateData, 0x3c)
    when(io.in.bits.diagnosticOverride) {
      val legal = RtResultKind.isLegal(RtProducerKind.Primitive,
        io.in.bits.resultKindCandidate)
      val fault = io.in.bits.accessFault || !legal
      heldResult.header.resultKind := Mux(fault, RtResultKind.FaultValue.U,
        io.in.bits.resultKindCandidate)
      heldResult.payload := io.in.bits.rawPayload(431, 0).asTypeOf(new RtPrimitiveResultPayload)
      heldResult.faultFacts := Mux(fault,
        faultFacts(io.in.bits.accessFault, io.in.bits.faultClass), 0.U)
      delay := (latency - 1).U
      state := diagnosticDelay
    }.elsewhen(io.in.bits.accessFault) {
      heldResult.header.resultKind := RtResultKind.FaultValue.U
      heldResult.faultFacts := faultFacts(true.B, io.in.bits.faultClass)
      state := output
    }.otherwise {
      baryU := 0.U
      baryV := 0.U
      hitT := 0.U
      proceduralHit := false.B
      proceduralNumericFault := false.B
      for (axis <- 0 until 3) {
        values(axis) := word(io.in.bits.globalData, axis * 4)
        values(3 + axis) := word(io.in.bits.globalData, 0x0c + axis * 4)
        values(6 + axis) := word(io.in.bits.globalData, 0x18 + axis * 4)
        values(9 + axis) := word(io.in.bits.privateData, 0x40 + axis * 4)
        values(12 + axis) := word(io.in.bits.privateData, 0x60 + axis * 4)
      }
      pc := 0.U
      when(io.in.bits.selectedFrontierEntry(2, 0) === 4.U) {
        proceduralAxis := 0.U
        proceduralPhase := 0.U
        proceduralNear := word(io.in.bits.privateData, 0x30)
        proceduralFar := word(io.in.bits.privateData, 0x34)
        proceduralInside := true.B
        state := proceduralSlab
      }.otherwise {
        state := execute
      }
    }
  }
  when(state === diagnosticDelay) {
    when(delay === 0.U) { state := output }
      .otherwise { delay := delay - 1.U }
  }
  when(state === execute) {
    values(destination) := alu.io.result
    when(pc === (program.length - 1).U) {
      dividerIssued := false.B
      state := divideInvDet
    }.otherwise { pc := pc + 1.U }
  }

  when(state === scaleU || state === scaleV || state === scaleT) {
    alu.io.a := Mux(state === scaleU, values(28),
      Mux(state === scaleV, values(32), values(33)))
    alu.io.b := invDet
    alu.io.subtract := false.B
    alu.io.multiply := true.B
    when(state === scaleU) {
      baryU := alu.io.result
      state := scaleV
    }.elsewhen(state === scaleV) {
      baryV := alu.io.result
      state := scaleT
    }.otherwise {
      hitT := alu.io.result
      state := evaluate
    }
  }

  when(state === proceduralSlab) {
    when(proceduralPhase === 0.U) {
      proceduralDifference := alu.io.result
      proceduralPhase := 1.U
    }.elsewhen(proceduralPhase === 1.U) {
      proceduralT0 := alu.io.result
      proceduralPhase := 2.U
    }.elsewhen(proceduralPhase === 2.U) {
      proceduralDifference := alu.io.result
      proceduralPhase := 3.U
    }.otherwise {
      val t1 = alu.io.result
      val axisParallel = proceduralParallel(proceduralAxis)
      val proceduralTMin = word(heldOperand.privateData, 0x30)
      val proceduralTMax = word(heldOperand.privateData, 0x34)
      val axisNear = Mux(axisParallel, proceduralTMin, fpMin(proceduralT0, t1))
      val axisFar = Mux(axisParallel, proceduralTMax, fpMax(proceduralT0, t1))
      val nextNear = fpMax(proceduralNear, axisNear)
      val nextFar = fpMin(proceduralFar, axisFar)
      val inside = !axisParallel ||
        (fpLe(proceduralMin(proceduralAxis), proceduralOrigin(proceduralAxis)) &&
          fpLe(proceduralOrigin(proceduralAxis), proceduralMax(proceduralAxis)))
      val nextInside = proceduralInside && inside
      proceduralNumericFault := proceduralNumericFault ||
        (!axisParallel && (!fpFinite(proceduralT0) || !fpFinite(t1)))
      when(proceduralAxis === 2.U) {
        proceduralHit := nextInside && fpLe(nextNear, nextFar) &&
          Mux(word(heldOperand.privateData, 0x3c)(8),
            fpLt(nextNear, proceduralTMax), fpLe(nextNear, proceduralTMax))
        state := evaluate
      }.otherwise {
        proceduralAxis := proceduralAxis + 1.U
        proceduralPhase := 0.U
        proceduralNear := nextNear
        proceduralFar := nextFar
        proceduralInside := nextInside
      }
    }
  }

  private val rayFlags = word(heldOperand.privateData, 0x38)
  private val hotControl = word(heldOperand.privateData, 0x3c)
  private val tMin = word(heldOperand.privateData, 0x30)
  private val tMax = word(heldOperand.privateData, 0x34)
  private val refType = heldOperand.selectedFrontierEntry(2, 0)
  private val triangle = refType === 2.U
  private val procedural = refType === 4.U
  private val instanceFlags = hotControl(13, 10)
  private val geometryFlags = Mux(triangle,
    word(heldOperand.globalData, 0x30), word(heldOperand.globalData, 0x28))
  private val effectiveOpaque = Mux(rayFlags(0), true.B,
    Mux(rayFlags(1), false.B,
      Mux(instanceFlags(2), true.B,
        Mux(instanceFlags(3), false.B, geometryFlags(0)))))
  private val frontFacing = values(24)(31) ^ instanceFlags(1)
  private val facingCulled = !instanceFlags(0) &&
    ((rayFlags(4) && !frontFacing) || (rayFlags(5) && frontFacing))
  private val opacityCulled = (rayFlags(6) && effectiveOpaque) ||
    (rayFlags(7) && !effectiveOpaque)
  private val skipType = (triangle && rayFlags(8)) || (procedural && rayFlags(9))
  private val primitiveStack = RtStackControl.unpack(heldOperand.control.stackControl)
  private val primitiveEntryMalformed =
    RtFrontierEntry.reservedMalformed(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.kind(heldOperand.selectedFrontierEntry) =/=
        RtFrontierEntryKind.Direct ||
      RtFrontierEntry.anchorValid(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.inclusive(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.domain(heldOperand.selectedFrontierEntry) =/=
        primitiveStack.crossAs ||
      heldOperand.selectedFrontierEntry(5, 3).orR
  private val proceduralBoundsMalformed = procedural && (
    (0 until 3).map(axis =>
      !fpFinite(word(heldOperand.globalData, axis * 4)) ||
        !fpFinite(word(heldOperand.globalData, 0x0c + axis * 4)) ||
        !fpLe(word(heldOperand.globalData, axis * 4),
          word(heldOperand.globalData, 0x0c + axis * 4))).reduce(_ || _) ||
      word(heldOperand.globalData, 0x2c).orR)
  private val triangleInputsMalformed = triangle &&
    ((0 until 9).map(index => !fpFinite(word(heldOperand.globalData, index * 4))) ++
      (0 until 3).map(axis => !fpFinite(word(heldOperand.privateData, 0x40 + axis * 4))) ++
      (0 until 3).map(axis => !fpFinite(word(heldOperand.privateData, 0x60 + axis * 4))))
      .reduce(_ || _)
  private val triangleResultMalformed = triangle && values(24)(30, 0).orR &&
    (!fpFinite(values(24)) || !fpFinite(baryU) || !fpFinite(baryV) ||
      !fpFinite(hitT))
  private val triangleHit = values(24)(30, 0).orR && fpFinite(values(24)) &&
    fpLe(0.U(32.W), baryU) && fpLe(0.U(32.W), baryV) &&
    fpLe(alu.io.result, "h3f800000".U) &&
    fpLe(tMin, hitT) && Mux(hotControl(8), fpLt(hitT, tMax), fpLe(hitT, tMax)) &&
    fpFinite(hitT)

  private val primitivePayload = Wire(new RtPrimitiveResultPayload)
  primitivePayload := 0.U.asTypeOf(primitivePayload)
  primitivePayload.hitTBits := hitT
  primitivePayload.baryUBits := baryU
  primitivePayload.baryVBits := baryV
  primitivePayload.instanceMetadataRef := dword(heldOperand.privateData, 0x70)
  primitivePayload.primitiveRef := Mux(triangle,
    dword(heldOperand.globalData, 0x38), dword(heldOperand.globalData, 0x30))
  primitivePayload.instanceSbtContribution := word(heldOperand.privateData, 0x6c)
  primitivePayload.geometryIndex := Mux(triangle,
    word(heldOperand.globalData, 0x28), word(heldOperand.globalData, 0x1c))
  primitivePayload.primitiveIndex := Mux(triangle,
    word(heldOperand.globalData, 0x24), word(heldOperand.globalData, 0x18))
  primitivePayload.instanceIndex := word(heldOperand.privateData, 0x78)
  primitivePayload.instanceCustomIndex := word(heldOperand.privateData, 0x7c)
  primitivePayload.hitKind := Mux(frontFacing, "hfe".U, "hff".U)
  primitivePayload.policyFlags := Cat(0.U(3.W), instanceFlags,
    procedural && !effectiveOpaque)
  primitivePayload.boundaryRayTmaxBits := tMax

  // During evaluate, select ADD for the final u+v range check.
  when(state === evaluate) {
    alu.io.a := baryU
    alu.io.b := baryV
    alu.io.subtract := false.B
    alu.io.multiply := false.B
    val decodeFault = primitiveEntryMalformed || proceduralBoundsMalformed ||
      (procedural && proceduralNumericFault) || triangleInputsMalformed ||
      triangleResultMalformed
    val noCandidate = !(triangle || procedural) || skipType ||
      (triangle && facingCulled) || opacityCulled ||
      (triangle && !triangleHit) || (procedural && !proceduralHit)
    heldResult.header.resultKind := Mux(decodeFault,
      RtResultKind.FaultValue.U,
      Mux(noCandidate, RtPrimitiveResultKind.NoCandidateValue.U,
        Mux(procedural, RtPrimitiveResultKind.IntersectionBoundaryValue.U,
          Mux(!effectiveOpaque, RtPrimitiveResultKind.AnyHitBoundaryValue.U,
            Mux(rayFlags(2), RtPrimitiveResultKind.OpaqueCommitTerminateValue.U,
              RtPrimitiveResultKind.OpaqueCommitValue.U)))))
    heldResult.payload := primitivePayload
    heldResult.faultFacts := Mux(decodeFault, faultFacts(false.B, 0.U), 0.U)
    state := output
  }
  when(io.out.fire) { state := idle }
}

private object RtInstanceMicrocode {
  val Add = 0
  val Mul = 1
  val Sub = 2
  case class Op(kind: Int, destination: Int, a: Int, b: Int)
  val program: Seq[Op] = {
    val ops = collection.mutable.ArrayBuffer[Op]()
    for (row <- 0 until 3) {
      val matrix = 6 + row * 4
      ops += Op(Mul, 24, matrix, 0)
      ops += Op(Mul, 25, matrix + 1, 1)
      ops += Op(Mul, 26, matrix + 2, 2)
      ops += Op(Add, 27, 24, 25)
      ops += Op(Add, 27, 27, 26)
      ops += Op(Add, 18 + row, 27, matrix + 3)
      ops += Op(Mul, 24, matrix, 3)
      ops += Op(Mul, 25, matrix + 1, 4)
      ops += Op(Mul, 26, matrix + 2, 5)
      ops += Op(Add, 27, 24, 25)
      ops += Op(Add, 21 + row, 27, 26)
    }
    // Validate the affine transform's linear 3x3 determinant with the same
    // shared add/multiply datapath used by the transform itself.
    ops ++= Seq(
      Op(Mul, 24, 11, 16), Op(Mul, 25, 12, 15), Op(Sub, 24, 24, 25),
      Op(Mul, 25, 7, 16), Op(Mul, 26, 8, 15), Op(Sub, 25, 25, 26),
      Op(Mul, 26, 7, 12), Op(Mul, 27, 8, 11), Op(Sub, 26, 26, 27),
      Op(Mul, 24, 6, 24), Op(Mul, 25, 10, 25), Op(Sub, 24, 24, 25),
      Op(Mul, 25, 14, 26), Op(Add, 27, 24, 25))
    ops.toSeq
  }
}

class RtInstanceUnit(params: RtCoreParams, latency: Int = 4)
  extends RtComputeUnitBase {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtComputeOperand(params)))
    val out = Decoupled(new RtInstanceUnitResult(params))
  })
  require(latency > 0)
  import RtInstanceMicrocode._
  private val Seq(idle, diagnosticDelay, execute, divideX, captureX, divideY,
    captureY, divideZ, captureZ, build, output) = Enum(11)
  private val state = RegInit(idle)
  private val delay = RegInit(0.U(math.max(1, log2Ceil(latency + 1)).W))
  private val heldOperand = Reg(new RtComputeOperand(params))
  private val heldResult = Reg(new RtInstanceUnitResult(params))
  private val values = Reg(Vec(28, UInt(32.W)))
  private val reciprocal = Reg(Vec(3, UInt(32.W)))
  private val returning = RegInit(false.B)
  private val pc = RegInit(0.U(math.max(1, log2Ceil(program.length)).W))
  private val dividerIssued = RegInit(false.B)

  io.in.ready := state === idle
  io.out.valid := state === output
  io.out.bits := heldResult
  private def word(data: UInt, byteOffset: Int): UInt =
    data(byteOffset * 8 + 31, byteOffset * 8)
  private def dword(data: UInt, byteOffset: Int): UInt =
    data(byteOffset * 8 + 63, byteOffset * 8)

  private val operation = VecInit(program.map(_.kind.U))(pc)
  private val destination = VecInit(program.map(_.destination.U(5.W)))(pc)
  private val sourceA = VecInit(program.map(_.a.U(5.W)))(pc)
  private val sourceB = VecInit(program.map(_.b.U(5.W)))(pc)
  private val alu = Module(new RtFp32AddMul)
  alu.io.a := values(sourceA)
  alu.io.b := values(sourceB)
  alu.io.subtract := operation === Sub.U
  alu.io.multiply := operation === Mul.U

  private val divideAxis = Mux(state === divideX, 0.U,
    Mux(state === divideY, 1.U, 2.U))
  // Use the same FloatDivSqrt block as Ventus SFU instead of maintaining a
  // second RT-only division implementation.
  private val divider = Module(new FloatDivSqrt)
  divider.io.in.bits.a := "h3f800000".U
  divider.io.in.bits.b := values(21.U + divideAxis)
  divider.io.in.bits.c := 0.U
  divider.io.in.bits.rm := 0.U
  divider.io.in.bits.op := 0.U
  divider.io.in.valid :=
    (state === divideX || state === divideY || state === divideZ) && !dividerIssued
  divider.io.out.ready := true.B
  when(divider.io.in.fire) {
    dividerIssued := true.B
  }
  when(divider.io.out.fire) {
    val direction = values(21.U + divideAxis)
    val result = divider.io.out.bits.result
    reciprocal(divideAxis) := Mux(direction(30, 0) === 0.U,
      Cat(direction(31), "h7f7fffff".U(31.W)),
      Mux(result(30, 23) === "hff".U,
        Cat(result(31), "h7f7fffff".U(31.W)), result))
    dividerIssued := false.B
    state := Mux(state === divideX, divideY,
      Mux(state === divideY, divideZ, build))
  }

  when(io.in.fire) {
    heldOperand := io.in.bits
    heldResult := 0.U.asTypeOf(heldResult)
    heldResult.header.requestControlIndex := io.in.bits.requestControlIndex
    heldResult.header.producerKind := RtProducerKind.Instance
    heldResult.context.hardwareWarpId := io.in.bits.control.hardwareWarpId
    heldResult.context.laneId := io.in.bits.control.laneId(params.laneIndexBits - 1, 0)
    heldResult.context.postPopStackControl := io.in.bits.control.stackControl
    heldResult.context.frontierSlotClass := io.in.bits.control.frontierSlotClass
    heldResult.context.selectedFrontierEntry := io.in.bits.selectedFrontierEntry
    heldResult.context.hotControlSnapshot := word(io.in.bits.privateData, 0x3c)
    when(io.in.bits.diagnosticOverride) {
      val legal = RtResultKind.isLegal(RtProducerKind.Instance,
        io.in.bits.resultKindCandidate)
      val fault = io.in.bits.accessFault || !legal
      heldResult.header.resultKind := Mux(fault, RtResultKind.FaultValue.U,
        io.in.bits.resultKindCandidate)
      heldResult.payload := io.in.bits.rawPayload(583, 0)
      heldResult.faultFacts := Mux(fault,
        faultFacts(io.in.bits.accessFault, io.in.bits.faultClass), 0.U)
      delay := (latency - 1).U
      state := diagnosticDelay
    }.elsewhen(io.in.bits.accessFault) {
      heldResult.header.resultKind := RtResultKind.FaultValue.U
      heldResult.faultFacts := faultFacts(true.B, io.in.bits.faultClass)
      state := output
    }.otherwise {
      val returnNow = RtStackControl.unpack(io.in.bits.control.stackControl).crossAs
      returning := returnNow
      for (axis <- 0 until 3) {
        values(axis) := word(io.in.bits.privateData, 0x40 + axis * 4)
        values(3 + axis) := word(io.in.bits.privateData, 0x60 + axis * 4)
      }
      for (element <- 0 until 12) {
        values(6 + element) := Mux(returnNow,
          word(io.in.bits.globalData, 0x20 + element * 4),
          word(io.in.bits.globalData, 0x50 + element * 4))
      }
      pc := 0.U
      state := execute
    }
  }
  when(state === diagnosticDelay) {
    when(delay === 0.U) { state := output }
      .otherwise { delay := delay - 1.U }
  }
  when(state === execute) {
    values(destination) := alu.io.result
    when(pc === (program.length - 1).U) {
      dividerIssued := false.B
      state := divideX
    }.otherwise { pc := pc + 1.U }
  }

  private val transformedOrigin = VecInit((0 until 3).map(axis => values(18 + axis)))
  private val transformedDirection = VecInit((0 until 3).map(axis => values(21 + axis)))
  private val visibilityMask = word(heldOperand.globalData, 0x0c)(7, 0)
  private val hotControl = word(heldOperand.privateData, 0x3c)
  private val blasBase = dword(heldOperand.globalData, 0x00)
  private val parentEdge = word(heldOperand.globalData, 0x1c)
  private val primaryNoBlasWork = !returning &&
    ((visibilityMask & hotControl(7, 0)) === 0.U || blasBase === 0.U)
  private val headerVersionSize = word(heldOperand.auxiliaryData, 0x04)
  private val rootRef = word(heldOperand.auxiliaryData, 0x10)
  private val headerType = word(heldOperand.auxiliaryData, 0x08)
  private val nodeCount = word(heldOperand.auxiliaryData, 0x14)
  private val nodeRegionOffset = word(heldOperand.auxiliaryData, 0x18)
  private val nodeRegionSize = word(heldOperand.auxiliaryData, 0x1c)
  private val rootType = rootRef(2, 0)
  private val rootOffset = rootRef & "hfffffff8".U
  private val rootBytes = Mux(rootType === 1.U, 128.U, 64.U)
  private val rootAlignmentMalformed = Mux(rootType === 1.U,
    rootRef(6, 3).orR, rootRef(5, 3).orR)
  private val rootRangeMalformed = rootOffset < nodeRegionOffset ||
    (rootOffset +& rootBytes) > (nodeRegionOffset +& nodeRegionSize)
  private val checksBlasHeader = !returning && !primaryNoBlasWork
  private val headerEnvelopeMalformed = checksBlasHeader &&
    (word(heldOperand.auxiliaryData, 0x00) =/= "h53415456".U ||
      headerVersionSize(15, 0) =/= 2.U || headerVersionSize(31, 16) =/= 80.U ||
      headerType =/= 1.U || nodeRegionOffset =/= 80.U)
  private val emptyBlas = checksBlasHeader && !headerEnvelopeMalformed &&
    rootRef === "hffffffff".U && nodeCount === 0.U
  private val nonEmptyRootMalformed = checksBlasHeader && !emptyBlas &&
    (nodeCount === 0.U || rootType === 0.U || rootType === 3.U ||
      rootType > 4.U || rootAlignmentMalformed || rootRangeMalformed)
  private val headerMalformed = headerEnvelopeMalformed ||
    (checksBlasHeader && rootRef === "hffffffff".U && nodeCount =/= 0.U) ||
    nonEmptyRootMalformed
  private val noBlasWork = primaryNoBlasWork || emptyBlas
  private val numericFault = transformedOrigin.map(value => !fpFinite(value)).reduce(_ || _) ||
    transformedDirection.map(value => fpNaN(value)).reduce(_ || _) ||
    !fpFinite(values(27)) || values(27)(30, 0) === 0.U
  private val instanceEntryMalformed =
    RtFrontierEntry.reservedMalformed(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.kind(heldOperand.selectedFrontierEntry) =/=
        Mux(returning, RtFrontierEntryKind.CrossAsReturn,
          RtFrontierEntryKind.Direct) ||
      RtFrontierEntry.domain(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.anchorValid(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.inclusive(heldOperand.selectedFrontierEntry) ||
      heldOperand.selectedFrontierEntry(2, 0) =/= 3.U ||
      heldOperand.selectedFrontierEntry(6, 3).orR

  private val enterPayload = Wire(new RtInstanceEnterPayload)
  enterPayload := 0.U.asTypeOf(enterPayload)
  enterPayload.objectOrigin := transformedOrigin
  enterPayload.objectDirection := transformedDirection
  enterPayload.objectInverse := reciprocal
  enterPayload.blasBase := blasBase
  enterPayload.blasRootEntry := Cat(0.U(29.W), 1.B, 0.U(2.W), rootRef)
  enterPayload.instanceMetadataRef := dword(heldOperand.privateData, 0x58) +
    (heldOperand.selectedFrontierEntry(31, 0) & "hfffffff8".U)
  enterPayload.instanceSbtContribution := word(heldOperand.globalData, 0x10)
  enterPayload.instanceIndex := word(heldOperand.globalData, 0x18)
  enterPayload.instanceCustomIndex := word(heldOperand.globalData, 0x08)
  enterPayload.parallelAxisMask := VecInit(transformedDirection.map(_(30, 0) === 0.U)).asUInt
  enterPayload.instanceFlags := word(heldOperand.globalData, 0x14)(3, 0)

  private val returnPayload = Wire(new RtInstanceReturnPayload)
  returnPayload := 0.U.asTypeOf(returnPayload)
  returnPayload.worldOrigin := transformedOrigin
  returnPayload.worldDirection := transformedDirection
  returnPayload.worldInverse := reciprocal
  returnPayload.tlasBase := dword(heldOperand.privateData, 0x70) -
    (heldOperand.selectedFrontierEntry(31, 0) & "hfffffff8".U)
  returnPayload.parentNodeRef := (parentEdge & "hffffff80".U) | 1.U
  returnPayload.parallelAxisMask := VecInit(transformedDirection.map(_(30, 0) === 0.U)).asUInt
  returnPayload.parentChildAnchor := parentEdge(1, 0)
  returnPayload.rootSentinel := parentEdge === "hffffffff".U

  when(state === build) {
    val fault = (numericFault && !noBlasWork) || headerMalformed || instanceEntryMalformed ||
      (!returning && !noBlasWork && blasBase(6, 0).orR) ||
      (returning && parentEdge =/= "hffffffff".U && parentEdge(6, 2).orR)
    heldResult.header.resultKind := Mux(fault, RtResultKind.FaultValue.U,
      Mux(noBlasWork, RtInstanceResultKind.NoBlasWorkValue.U,
        Mux(returning, RtInstanceResultKind.ReturnTlasValue.U,
          RtInstanceResultKind.EnterBlasValue.U)))
    heldResult.payload := Mux(returning,
      returnPayload.asUInt, enterPayload.asUInt).pad(584)(583, 0)
    heldResult.faultFacts := Mux(fault, faultFacts(false.B, 0.U), 0.U)
    state := output
  }
  when(io.out.fire) { state := idle }
}
