/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, Enum, Mux1H, MuxLookup, PopCount, ShiftRegister, log2Ceil}

/** Independently-routed FP32 add/subtract and multiply pair. */
private class RtFp32Dual extends Module {
  val io = IO(new Bundle {
    val addA = Input(UInt(32.W))
    val addB = Input(UInt(32.W))
    val subtract = Input(Bool())
    val mulA = Input(UInt(32.W))
    val mulB = Input(UInt(32.W))
    val addEnable, mulEnable = Input(Bool())
    val addValid, mulValid = Output(Bool())
    val addResult = Output(UInt(32.W))
    val mulResult = Output(UInt(32.W))
  })
  private val add = Module(new RtFp32AddPipeline)
  private val mul = Module(new RtFp32MultiplyPipeline)
  add.io.a := io.addA
  add.io.b := io.addB
  add.io.subtract := io.subtract
  add.io.valid := io.addEnable
  mul.io.a := io.mulA
  mul.io.b := io.mulB
  mul.io.valid := io.mulEnable
  io.addValid := add.io.resultValid
  io.mulValid := mul.io.resultValid
  io.addResult := add.io.result
  io.mulResult := mul.io.result
}

/** Compatibility wrapper for the still-serialized Instance datapath. */
private class RtFp32AddMul extends Module {
  val io = IO(new Bundle {
    val a = Input(UInt(32.W))
    val b = Input(UInt(32.W))
    val subtract = Input(Bool())
    val multiply = Input(Bool())
    val enable = Input(Bool())
    val valid = Output(Bool())
    val result = Output(UInt(32.W))
  })
  private val dual = Module(new RtFp32Dual)
  dual.io.addA := io.a
  dual.io.addB := io.b
  dual.io.subtract := io.subtract
  dual.io.mulA := io.a
  dual.io.mulB := io.b
  dual.io.addEnable := io.enable && !io.multiply
  dual.io.mulEnable := io.enable && io.multiply
  io.valid := dual.io.addValid || dual.io.mulValid
  io.result := Mux(dual.io.mulValid, dual.io.mulResult, dual.io.addResult)
}

abstract class RtComputeUnitBase extends Module {
  protected def fpNaN(a: UInt): Bool = a(30, 23) === "hff".U && a(22, 0).orR
  protected def fpFinite(a: UInt): Bool = a(30, 23) =/= "hff".U
  private def fpZero(a: UInt): Bool = a(30, 0) === 0.U
  protected def fpEq(a: UInt, b: UInt): Bool =
    !fpNaN(a) && !fpNaN(b) && (a === b || (fpZero(a) && fpZero(b)))
  protected def fpLt(a: UInt, b: UInt): Bool = {
    // Compare magnitudes in parallel with sign decoding. Do not put a
    // sign-controlled inversion/mux in front of the full-width comparator.
    val less = a(30, 0) < b(30, 0)
    val greater = a(30, 0) > b(30, 0)
    val orderedLess = Mux(a(31) =/= b(31), a(31), Mux(a(31), greater, less))
    !fpNaN(a) && !fpNaN(b) && !(fpZero(a) && fpZero(b)) && orderedLess
  }
  protected def fpLe(a: UInt, b: UInt): Bool = fpLt(a, b) || fpEq(a, b)
  protected def fpMin(a: UInt, b: UInt): UInt = Mux(fpLt(a, b), a, b)
  protected def fpMax(a: UInt, b: UInt): UInt = Mux(fpLt(a, b), b, a)
  protected def faultFacts(accessFault: Bool, faultClass: UInt): UInt =
    Cat(Mux(accessFault, faultClass, "h09".U(8.W)), 0.U(96.W))
}

class RtNodeUnit(params: RtCoreParams, latency: Int = 2)
  extends RtComputeUnitBase {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtNodeOperand(params)))
    val out = Decoupled(new RtNodeUnitResult(params))
  })
  require(latency > 0)
  private val Seq(idle, diagnosticDelay, slab, rankChildren, finish, output) = Enum(6)
  private val state = RegInit(idle)
  private val delay = RegInit(0.U(math.max(1, log2Ceil(latency + 1)).W))
  private val heldOperand = Reg(new RtNodeOperand(params))
  private val heldResult = Reg(new RtNodeUnitResult(params))
  private val activeChildren = Reg(Vec(4, UInt(2.W)))
  private val activeCount = RegInit(0.U(3.W))
  private val taskIndex = RegInit(0.U(4.W))
  private val pipeValid = Wire(Bool())
  private val pipeLast = Wire(Bool())
  private val pipeChild = Wire(UInt(2.W))
  private val pipeAxis = Wire(UInt(2.W))
  private val runningNear = Reg(Vec(4, UInt(32.W)))
  private val runningFar = Reg(Vec(4, UInt(32.W)))
  private val runningInside = Reg(Vec(4, Bool()))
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

  private val totalTasks = activeCount * 3.U
  private val issueValid = taskIndex < totalTasks
  private val taskRank = VecInit((0 until 16).map(index =>
    math.min(index / 3, 3).U(2.W)))(taskIndex)
  private val taskAxis = VecInit((0 until 16).map(index =>
    (index % 3).U(2.W)))(taskIndex)
  private val taskChild = activeChildren(taskRank)
  private def axisValue(values: Vec[UInt], axis: UInt): UInt =
    MuxLookup(axis, 0.U)(Seq(0.U -> values(0), 1.U -> values(1), 2.U -> values(2)))
  private def boundValue(values: Vec[Vec[UInt]], axis: UInt, child: UInt): UInt =
    MuxLookup(Cat(axis, child), 0.U)((for {
      axisIndex <- 0 until 3
      childIndex <- 0 until 4
    } yield Cat(axisIndex.U(2.W), childIndex.U(2.W)) ->
      values(axisIndex)(childIndex)))
  private val taskMin = boundValue(minWords, taskAxis, taskChild)
  private val taskMax = boundValue(maxWords, taskAxis, taskChild)
  private val taskOrigin = axisValue(origin, taskAxis)
  private val pipeMin = boundValue(minWords, pipeAxis, pipeChild)
  private val pipeMax = boundValue(maxWords, pipeAxis, pipeChild)
  private val pipeOrigin = axisValue(origin, pipeAxis)
  private val addAxis = ShiftRegister(taskAxis, RtFp32Pipeline.addLatency)
  private val pipeInverse = axisValue(inverse, addAxis)
  // The two endpoint lanes process low/high for one (child, axis) pair.  Their
  // add and multiply halves are independently routed, so the next pair's
  // subtracts overlap the previous pair's products.
  private val lowLane = Module(new RtFp32Dual)
  private val highLane = Module(new RtFp32Dual)
  lowLane.io.addA := taskMin
  lowLane.io.addB := taskOrigin
  lowLane.io.subtract := true.B
  lowLane.io.addEnable := state === slab && issueValid
  lowLane.io.mulEnable := lowLane.io.addValid
  lowLane.io.mulA := lowLane.io.addResult
  lowLane.io.mulB := pipeInverse
  highLane.io.addA := taskMax
  highLane.io.addB := taskOrigin
  highLane.io.subtract := true.B
  highLane.io.addEnable := lowLane.io.addEnable
  highLane.io.mulEnable := highLane.io.addValid
  highLane.io.mulA := highLane.io.addResult
  highLane.io.mulB := pipeInverse
  private val endpointLatency = RtFp32Pipeline.addLatency + RtFp32Pipeline.multiplyLatency
  private val productAxis = ShiftRegister(taskAxis, endpointLatency)
  private val productParallel = parallel(productAxis)
  private val endpointNear = RegNext(Mux(productParallel, tMin,
    fpMin(lowLane.io.mulResult, highLane.io.mulResult)))
  private val endpointFar = RegNext(Mux(productParallel, tMax,
    fpMax(lowLane.io.mulResult, highLane.io.mulResult)))
  private val productLow = RegNext(lowLane.io.mulResult)
  private val productHigh = RegNext(highLane.io.mulResult)
  pipeChild := ShiftRegister(taskChild, endpointLatency + 1)
  pipeAxis := ShiftRegister(taskAxis, endpointLatency + 1)
  pipeLast := ShiftRegister(taskIndex === totalTasks - 1.U, endpointLatency + 1)
  pipeValid := RegNext(lowLane.io.mulValid, false.B)

  when(io.in.fire) {
    heldOperand := io.in.bits
    heldResult := 0.U.asTypeOf(heldResult)
    heldResult.header.requestControlIndex := io.in.bits.requestControlIndex
    heldResult.header.producerKind := RtProducerKind.Node
    heldResult.context.postPopStackControl := io.in.bits.stackControl
    heldResult.context.frontierSlotClass := io.in.bits.frontierSlotClass
    heldResult.context.selectedFrontierEntry := io.in.bits.selectedFrontierEntry
    heldResult.context.committedHit := word(io.in.bits.privateData, 0x3c)(8)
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
      val inputRefs = VecInit((0 until 4).map(child =>
        word(io.in.bits.globalData, child * 4)))
      val inputActive = VecInit(inputRefs.map(ref =>
        ref =/= "hffffffff".U && ref(2, 0) =/= 0.U))
      val inputRanks = VecInit((0 until 4).map(child =>
        PopCount(VecInit((0 until 4).map(other =>
          inputActive(other) && other.U < child.U)))))
      for (rank <- 0 until 4) {
        activeChildren(rank) := Mux1H((0 until 4).map(child =>
          inputActive(child) && inputRanks(child) === rank.U),
          (0 until 4).map(_.U(2.W)))
      }
      activeCount := PopCount(inputActive)
      taskIndex := 0.U
      for (child <- 0 until 4) {
        runningNear(child) := word(io.in.bits.privateData, 0x30)
        runningFar(child) := word(io.in.bits.privateData, 0x34)
        runningInside(child) := true.B
        childNear(child) := 0.U
        childHit(child) := false.B
      }
      malformedRef := false.B
      numericMalformed := false.B
      state := Mux(PopCount(inputActive) === 0.U, rankChildren, slab)
    }
  }

  when(state === diagnosticDelay) {
    when(delay === 0.U) { state := output }
      .otherwise { delay := delay - 1.U }
  }

  when(state === slab) {
    when(issueValid) {
      taskIndex := taskIndex + 1.U
    }

    when(pipeValid) {
      val t0 = productLow
      val t1 = productHigh
      val axisParallel = parallel(pipeAxis)
      val axisNear = endpointNear
      val axisFar = endpointFar
      val nextNear = fpMax(runningNear(pipeChild), axisNear)
      val nextFar = fpMin(runningFar(pipeChild), axisFar)
      val inside = !axisParallel ||
        (fpLe(pipeMin, pipeOrigin) && fpLe(pipeOrigin, pipeMax))
      val nextInside = runningInside(pipeChild) && inside
      when(pipeAxis === 2.U) {
        val refType = childRef(pipeChild)(2, 0)
        val active = !fpNaN(minWords(0)(pipeChild)) &&
          childRef(pipeChild) =/= "hffffffff".U && refType =/= 0.U
        // VTAS V2 packs triangle, instance and AABB records at eight-byte
        // granularity.  Only a Box4 carries the stronger 128-byte alignment
        // requirement.
        val badAlignment = refType === 1.U &&
          childRef(pipeChild)(6, 3).orR
        val badRef = active && (refType > 4.U || badAlignment)
        childNear(pipeChild) := nextNear
        childHit(pipeChild) := active && !badRef && nextInside &&
          fpLe(nextNear, nextFar) && fpLe(nextNear, tMax)
        malformedRef := malformedRef || badRef
      }.otherwise {
        runningNear(pipeChild) := nextNear
        runningFar(pipeChild) := nextFar
        runningInside(pipeChild) := nextInside
      }
      val activeRef = childRef(pipeChild) =/= "hffffffff".U &&
        childRef(pipeChild)(2, 0) =/= 0.U
      val malformedBounds = activeRef &&
        (!fpFinite(pipeMin) || !fpFinite(pipeMax) || !fpLe(pipeMin, pipeMax))
      val malformedProduct = activeRef && !axisParallel &&
        (!fpFinite(t0) || !fpFinite(t1))
      numericMalformed := numericMalformed || malformedBounds || malformedProduct
      when(pipeLast) { state := rankChildren }
    }
  }

  private val rawRanks = Reg(Vec(4, UInt(3.W)))
  for (child <- 0 until 4) {
    when(state === rankChildren) {
      rawRanks(child) := PopCount(VecInit((0 until 4).map { other =>
        childHit(other) && (fpLt(childNear(other), childNear(child)) ||
          (fpEq(childNear(other), childNear(child)) && other.U < child.U))
      }))
    }
  }
  when(state === rankChildren) { state := finish }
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
      filteredHit(other) && rawRanks(other) < rawRanks(child)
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
  private val currentStack = RtStackControl.unpack(heldOperand.stackControl)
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
  case class AddOp(valid: Boolean, subtract: Boolean, destination: Int,
                   a: Int, b: Int)
  case class MulOp(valid: Boolean, destination: Int, a: Int, b: Int)
  case class Cycle(add: AddOp, mul: MulOp, issueReciprocal: Boolean = false)

  val E10 = 15; val E11 = 16; val E12 = 17
  val E20 = 18; val E21 = 19; val E22 = 20
  val P0 = 21; val P1 = 22; val P2 = 23; val Det = 24
  val Tv0 = 25; val Tv1 = 26; val Tv2 = 27; val Un = 28
  val Q0 = 29; val Q1 = 30; val Q2 = 31; val Vn = 32; val Tn = 33
  val P0a = 34; val P0b = 35; val P1a = 36; val P1b = 37
  val P2a = 38; val P2b = 39
  val DetM0 = 40; val DetM1 = 41; val DetM2 = 42; val DetSum = 43
  val Q0a = 44; val Q0b = 45; val Q1a = 46; val Q1b = 47
  val Q2a = 48; val Q2b = 49
  val UnM0 = 50; val UnM1 = 51; val UnM2 = 52; val UnSum = 53
  val VnM0 = 54; val VnM1 = 55; val VnM2 = 56; val VnSum = 57
  val TnM0 = 58; val TnM1 = 59; val TnM2 = 60; val TnSum = 61
  val UScaled = 62; val VScaled = 63; val TScaled = 64
  val InvDet = 65
  val ValueCount = 66

  private val noAdd = AddOp(false, false, 0, 0, 0)
  private val noMul = MulOp(false, 0, 0, 0)
  private def add(destination: Int, a: Int, b: Int): AddOp =
    AddOp(true, false, destination, a, b)
  private def sub(destination: Int, a: Int, b: Int): AddOp =
    AddOp(true, true, destination, a, b)
  private def mul(destination: Int, a: Int, b: Int): MulOp =
    MulOp(true, destination, a, b)
  private def cycle(addOp: AddOp = noAdd, mulOp: MulOp = noMul,
                    issueReciprocal: Boolean = false): Cycle =
    Cycle(addOp, mulOp, issueReciprocal)

  /** Resource-constrained static schedule for one FADD and one FMUL.  The
    * arithmetic association is identical to the former 47-op serial program;
    * only independent operations overlap.  Determinant reciprocal starts as
    * soon as Det is available and drains underneath numerator computation. */
  val program: Seq[Cycle] = Seq(
    cycle(sub(E20, 6, 0)),
    cycle(sub(E22, 8, 2), mul(P2b, 13, E20)),
    cycle(sub(Tv0, 9, 0), mul(P1b, 12, E22)),
    cycle(sub(E11, 4, 1), mul(P1a, 14, E20)),
    cycle(sub(P1, P1a, P1b), mul(Q2a, Tv0, E11)),
    cycle(sub(E12, 5, 2), mul(P0a, 13, E22)),
    cycle(sub(E21, 7, 1), mul(DetM1, E11, P1)),
    cycle(sub(Tv1, 10, 1), mul(P0b, 14, E21)),
    cycle(sub(E10, 3, 0), mul(P2a, 12, E21)),
    cycle(sub(P0, P0a, P0b), mul(Q2b, Tv1, E10)),
    cycle(sub(P2, P2a, P2b), mul(Q0a, Tv1, E12)),
    cycle(sub(Tv2, 11, 2), mul(DetM0, E10, P0)),
    cycle(sub(Q2, Q2a, Q2b), mul(DetM2, E12, P2)),
    cycle(add(DetSum, DetM0, DetM1), mul(Q1a, Tv2, E10)),
    cycle(mulOp = mul(Q1b, Tv0, E12)),
    cycle(add(Det, DetSum, DetM2), mul(Q0b, Tv2, E11)),
    cycle(sub(Q0, Q0a, Q0b), mul(UnM0, Tv0, P0), issueReciprocal = true),
    cycle(mulOp = mul(UnM1, Tv1, P1)),
    cycle(mulOp = mul(TnM0, E20, Q0)),
    cycle(sub(Q1, Q1a, Q1b), mul(VnM0, 12, Q0)),
    cycle(mulOp = mul(TnM1, E21, Q1)),
    cycle(add(TnSum, TnM0, TnM1), mul(VnM1, 13, Q1)),
    cycle(add(VnSum, VnM0, VnM1), mul(UnM2, Tv2, P2)),
    cycle(add(UnSum, UnM0, UnM1), mul(VnM2, 14, Q2)),
    cycle(add(Un, UnSum, UnM2), mul(TnM2, E22, Q2)),
    cycle(add(Tn, TnSum, TnM2), mul(UScaled, Un, InvDet)),
    cycle(add(Vn, VnSum, VnM2), mul(TScaled, Tn, InvDet)),
    cycle(mulOp = mul(VScaled, Vn, InvDet))
  )
  require(program.length == 28)
}

class RtPrimitiveUnit(params: RtCoreParams, latency: Int = 4)
  extends RtComputeUnitBase {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new RtPrimitiveOperand(params)))
    val out = Decoupled(new RtPrimitiveUnitResult(params))
  })
  require(latency > 0)
  import RtPrimitiveMicrocode._
  private val Seq(idle, diagnosticDelay, execute, drain, sumUV, proceduralSlab,
    proceduralFinish, evaluate, output) = Enum(9)
  private val state = RegInit(idle)
  private val delay = RegInit(0.U(math.max(1, log2Ceil(latency + 1)).W))
  private val heldOperand = Reg(new RtPrimitiveOperand(params))
  private val heldResult = Reg(new RtPrimitiveUnitResult(params))
  private val values = Reg(Vec(ValueCount, UInt(32.W)))
  private val valueReady = RegInit(VecInit(Seq.fill(ValueCount)(false.B)))
  private val addSent = RegInit(false.B)
  private val mulSent = RegInit(false.B)
  private val rcpSent = RegInit(false.B)
  private val scalarWaiting = RegInit(false.B)
  private val pc = RegInit(0.U(math.max(1, log2Ceil(program.length)).W))
  private val baryU = Reg(UInt(32.W))
  private val baryV = Reg(UInt(32.W))
  private val hitT = Reg(UInt(32.W))
  private val barySum = Reg(UInt(32.W))
  private val reciprocalComplete = RegInit(false.B)
  private val proceduralAxis = RegInit(0.U(2.W))
  private val proceduralTask = RegInit(0.U(3.W))
  private val proceduralT0 = Reg(UInt(32.W))
  private val proceduralT1 = Reg(UInt(32.W))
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

  private val addValid = VecInit(program.map(_.add.valid.B))(pc)
  private val addSubtract = VecInit(program.map(_.add.subtract.B))(pc)
  private val addDestination = VecInit(program.map(_.add.destination.U(7.W)))(pc)
  private val addSourceA = VecInit(program.map(_.add.a.U(7.W)))(pc)
  private val addSourceB = VecInit(program.map(_.add.b.U(7.W)))(pc)
  private val mulValid = VecInit(program.map(_.mul.valid.B))(pc)
  private val mulDestination = VecInit(program.map(_.mul.destination.U(7.W)))(pc)
  private val mulSourceA = VecInit(program.map(_.mul.a.U(7.W)))(pc)
  private val mulSourceB = VecInit(program.map(_.mul.b.U(7.W)))(pc)
  private val issueReciprocal = VecInit(program.map(_.issueReciprocal.B))(pc)
  private val alu = Module(new RtFp32Dual)
  alu.io.addA := values(addSourceA)
  alu.io.addB := values(addSourceB)
  alu.io.subtract := addSubtract
  alu.io.mulA := values(mulSourceA)
  alu.io.mulB := values(mulSourceB)
  private val triangleAdd = state === execute && addValid && !addSent &&
    valueReady(addSourceA) && valueReady(addSourceB)
  private val triangleMul = state === execute && mulValid && !mulSent &&
    valueReady(mulSourceA) && valueReady(mulSourceB)
  alu.io.addEnable := triangleAdd
  alu.io.mulEnable := triangleMul
  private val addReturned = ShiftRegister(triangleAdd, RtFp32Pipeline.addLatency, false.B, true.B)
  private val mulReturned = ShiftRegister(triangleMul, RtFp32Pipeline.multiplyLatency, false.B, true.B)
  private val addReturnDestination = ShiftRegister(addDestination, RtFp32Pipeline.addLatency)
  private val mulReturnDestination = ShiftRegister(mulDestination, RtFp32Pipeline.multiplyLatency)
  when(addReturned) {
    values(addReturnDestination) := alu.io.addResult
    valueReady(addReturnDestination) := true.B
  }
  when(mulReturned) {
    values(mulReturnDestination) := alu.io.mulResult
    valueReady(mulReturnDestination) := true.B
    when(mulReturnDestination === UScaled.U) { baryU := alu.io.mulResult }
    when(mulReturnDestination === VScaled.U) { baryV := alu.io.mulResult }
    when(mulReturnDestination === TScaled.U) { hitT := alu.io.mulResult }
  }
  private val proceduralMin = VecInit((0 until 3).map(axis =>
    word(heldOperand.globalData, axis * 4)))
  private val proceduralMax = VecInit((0 until 3).map(axis =>
    word(heldOperand.globalData, 0x0c + axis * 4)))
  private val proceduralOrigin = VecInit((0 until 3).map(axis =>
    word(heldOperand.privateData, 0x40 + axis * 4)))
  private val proceduralInverse = VecInit((0 until 3).map(axis =>
    word(heldOperand.privateData, 0x4c + axis * 4)))
  private val proceduralParallel = word(heldOperand.privateData, 0x3c)(16, 14)
  private val proceduralAddAxis = ShiftRegister(proceduralTask(2, 1), RtFp32Pipeline.addLatency)
  private val proceduralReturnTask = ShiftRegister(proceduralTask,
    RtFp32Pipeline.addLatency + RtFp32Pipeline.multiplyLatency)
  private val proceduralHighReturned = state === proceduralSlab && alu.io.mulValid &&
    proceduralReturnTask(0)
  private val proceduralCompareValid = RegNext(proceduralHighReturned, false.B)
  private val proceduralIntervalValid = RegNext(
    state === proceduralSlab && proceduralCompareValid, false.B)
  private val proceduralAxisNear = Reg(UInt(32.W))
  private val proceduralAxisFar = Reg(UInt(32.W))
  private val proceduralAxisInside = Reg(Bool())
  private val proceduralAxisLast = Reg(Bool())

  when(state === proceduralSlab) {
    val axis = proceduralTask(2, 1)
    alu.io.addA := Mux(proceduralTask(0), proceduralMax(axis), proceduralMin(axis))
    alu.io.addB := proceduralOrigin(axis)
    alu.io.subtract := true.B
    alu.io.mulA := alu.io.addResult
    alu.io.mulB := proceduralInverse(proceduralAddAxis)
    alu.io.addEnable := proceduralTask < 6.U
    alu.io.mulEnable := alu.io.addValid
    when(alu.io.addEnable) { proceduralTask := proceduralTask + 1.U }
    when(alu.io.mulValid) {
      when(proceduralReturnTask(0)) {
        proceduralT1 := alu.io.mulResult
        proceduralAxis := proceduralReturnTask(2, 1)
      }.otherwise { proceduralT0 := alu.io.mulResult }
    }
  }

  // One determinant reciprocal is retained and reused by u, v and t.
  private val reciprocalUnit = Module(new RtFp32Reciprocal)
  reciprocalUnit.io.in.bits := values(Det)
  reciprocalUnit.io.in.valid := state === execute && issueReciprocal && !rcpSent && valueReady(Det)
  reciprocalUnit.io.out.ready := true.B
  when(reciprocalUnit.io.out.fire) {
    values(InvDet) := reciprocalUnit.io.out.bits
    valueReady(InvDet) := true.B
    reciprocalComplete := true.B
  }

  when(io.in.fire) {
    heldOperand := io.in.bits
    heldResult := 0.U.asTypeOf(heldResult)
    heldResult.header.requestControlIndex := io.in.bits.requestControlIndex
    heldResult.header.producerKind := RtProducerKind.Primitive
    heldResult.context.postPopStackControl := io.in.bits.stackControl
    heldResult.context.frontierSlotClass := io.in.bits.frontierSlotClass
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
      reciprocalComplete := false.B
      for (i <- 0 until ValueCount) { valueReady(i) := (i < 15).B }
      addSent := false.B
      mulSent := false.B
      rcpSent := false.B
      scalarWaiting := false.B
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
        proceduralTask := 0.U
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
    when(triangleAdd) { addSent := true.B }
    when(triangleMul) { mulSent := true.B }
    when(reciprocalUnit.io.in.fire) { rcpSent := true.B }
    val canAdvance = (!addValid || addSent || triangleAdd) &&
      (!mulValid || mulSent || triangleMul) &&
      (!issueReciprocal || rcpSent || reciprocalUnit.io.in.fire)
    when(canAdvance) {
      addSent := false.B
      mulSent := false.B
      rcpSent := false.B
      when(pc === (program.length - 1).U) {
        state := drain
      }.otherwise { pc := pc + 1.U }
    }
  }
  when(state === drain && valueReady(UScaled) && valueReady(VScaled) && valueReady(TScaled)) {
    assert(reciprocalComplete)
    state := sumUV
  }
  when(state === sumUV) {
    alu.io.addA := baryU
    alu.io.addB := baryV
    alu.io.subtract := false.B
    alu.io.addEnable := !scalarWaiting
    when(alu.io.addEnable) { scalarWaiting := true.B }
    when(alu.io.addValid) {
      barySum := alu.io.addResult
      scalarWaiting := false.B
      state := evaluate
    }
  }

  when(state === proceduralSlab && proceduralCompareValid) {
      val t1 = proceduralT1
      val axisParallel = proceduralParallel(proceduralAxis)
      val proceduralTMin = word(heldOperand.privateData, 0x30)
      val proceduralTMax = word(heldOperand.privateData, 0x34)
      val axisNear = Mux(axisParallel, proceduralTMin, fpMin(proceduralT0, t1))
      val axisFar = Mux(axisParallel, proceduralTMax, fpMax(proceduralT0, t1))
      val inside = !axisParallel ||
        (fpLe(proceduralMin(proceduralAxis), proceduralOrigin(proceduralAxis)) &&
          fpLe(proceduralOrigin(proceduralAxis), proceduralMax(proceduralAxis)))
      // C0: sort this axis's two endpoints. All metadata follows the same cut.
      proceduralAxisNear := axisNear
      proceduralAxisFar := axisFar
      proceduralAxisInside := inside
      proceduralAxisLast := proceduralAxis === 2.U
      proceduralNumericFault := proceduralNumericFault ||
        (!axisParallel && (!fpFinite(proceduralT0) || !fpFinite(t1)))
  }
  when(state === proceduralSlab && proceduralIntervalValid) {
    // C1: update the running intersection, including the last axis. Endpoint
    // pairs return every two cycles, so this one-cycle recurrence cannot clash.
    proceduralNear := fpMax(proceduralNear, proceduralAxisNear)
    proceduralFar := fpMin(proceduralFar, proceduralAxisFar)
    proceduralInside := proceduralInside && proceduralAxisInside
    when(proceduralAxisLast) { state := proceduralFinish }
  }
  when(state === proceduralFinish) {
    // C2: decide the hit from registered interval bounds, not nested min/max.
    proceduralHit := proceduralInside && fpLe(proceduralNear, proceduralFar) &&
      fpLe(proceduralNear, word(heldOperand.privateData, 0x34))
    state := evaluate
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
  private val primitiveStack = RtStackControl.unpack(heldOperand.stackControl)
  private val primitiveEntryMalformed =
    RtFrontierEntry.reservedMalformed(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.kind(heldOperand.selectedFrontierEntry) =/=
        RtFrontierEntryKind.Direct ||
      RtFrontierEntry.anchorValid(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.inclusive(heldOperand.selectedFrontierEntry) ||
      RtFrontierEntry.domain(heldOperand.selectedFrontierEntry) =/=
        primitiveStack.crossAs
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
    (!fpFinite(values(Det)) || !fpFinite(baryU) || !fpFinite(baryV) ||
      !fpFinite(hitT))
  private val triangleHit = values(Det)(30, 0).orR && fpFinite(values(Det)) &&
    fpLe(0.U(32.W), baryU) && fpLe(0.U(32.W), baryV) &&
    fpLe(barySum, "h3f800000".U) &&
    fpLt(tMin, hitT) && fpLt(hitT, tMax) &&
    fpFinite(hitT)

  private val primitivePayload = Wire(new RtPrimitiveResultPayload)
  primitivePayload := 0.U.asTypeOf(primitivePayload)
  primitivePayload.hitTBits := hitT
  primitivePayload.baryUBits := baryU
  primitivePayload.baryVBits := baryV
  primitivePayload.instanceMetadataRef := dword(heldOperand.privateData, 0x70)
  // A VTAS V2 triangle leaf is itself the normalized vertex/primitive
  // record.  Its raw +0x38 field points back to builder source geometry and
  // is not the Software-PDS primitive_reference.  Procedural leaves retain
  // their explicit application primitive reference at +0x30.
  primitivePayload.primitiveRef := Mux(triangle,
    dword(heldOperand.privateData, 0x58) +
      (heldOperand.selectedFrontierEntry(31, 0) & "hfffffff8".U),
    dword(heldOperand.globalData, 0x30))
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

  // The u+v result is registered before the final range/policy comparisons.
  when(state === evaluate) {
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
    val in = Flipped(Decoupled(new RtInstanceOperand(params)))
    val out = Decoupled(new RtInstanceUnitResult(params))
  })
  require(latency > 0)
  import RtInstanceMicrocode._
  private val Seq(idle, diagnosticDelay, execute, drain, reciprocals, build, output) =
    Enum(7)
  private val state = RegInit(idle)
  private val delay = RegInit(0.U(math.max(1, log2Ceil(latency + 1)).W))
  private val heldOperand = Reg(new RtInstanceOperand(params))
  private val heldResult = Reg(new RtInstanceUnitResult(params))
  private val values = Reg(Vec(28, UInt(32.W)))
  private val valueReady = RegInit(VecInit(Seq.fill(28)(false.B)))
  private val reciprocal = Reg(Vec(3, UInt(32.W)))
  private val returning = RegInit(false.B)
  private val pc = RegInit(0.U(math.max(1, log2Ceil(program.length)).W))
  private val reciprocalIssueAxis = RegInit(0.U(2.W))
  private val reciprocalCaptureAxis = RegInit(0.U(2.W))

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
  private val alu = Module(new RtFp32Dual)
  alu.io.addA := values(sourceA)
  alu.io.addB := values(sourceB)
  alu.io.mulA := values(sourceA)
  alu.io.mulB := values(sourceB)
  alu.io.subtract := operation === Sub.U
  // This microprogram reuses scratch destinations. Keep WAW ordering as well
  // as RAW readiness; source operands are captured by the pipeline on launch.
  private val destinationBusy = RegInit(VecInit(Seq.fill(28)(false.B)))
  private val launch = state === execute && valueReady(sourceA) && valueReady(sourceB) &&
    !destinationBusy(destination)
  alu.io.addEnable := launch && operation =/= Mul.U
  alu.io.mulEnable := launch && operation === Mul.U
  private val addDestination = ShiftRegister(destination, RtFp32Pipeline.addLatency)
  private val mulDestination = ShiftRegister(destination, RtFp32Pipeline.multiplyLatency)
  when(alu.io.addValid) {
    values(addDestination) := alu.io.addResult
    valueReady(addDestination) := true.B
    destinationBusy(addDestination) := false.B
  }
  when(alu.io.mulValid) {
    values(mulDestination) := alu.io.mulResult
    valueReady(mulDestination) := true.B
    destinationBusy(mulDestination) := false.B
  }

  // The RCP pipeline accepts x/y/z on consecutive cycles and returns them in
  // order.  One Instance unit therefore retains one physical reciprocal
  // datapath while reducing three serialized divider waits to one pipeline.
  private val reciprocalUnit = Module(new RtFp32Reciprocal)
  reciprocalUnit.io.in.bits := values(21.U + reciprocalIssueAxis)
  reciprocalUnit.io.in.valid := state === reciprocals &&
    reciprocalIssueAxis < 3.U
  reciprocalUnit.io.out.ready := state === reciprocals
  when(reciprocalUnit.io.in.fire) {
    reciprocalIssueAxis := reciprocalIssueAxis + 1.U
  }
  when(reciprocalUnit.io.out.fire) {
    reciprocal(reciprocalCaptureAxis) := reciprocalUnit.io.out.bits
    when(reciprocalCaptureAxis === 2.U) {
      state := build
    }.otherwise {
      reciprocalCaptureAxis := reciprocalCaptureAxis + 1.U
    }
  }

  when(io.in.fire) {
    heldOperand := io.in.bits
    heldResult := 0.U.asTypeOf(heldResult)
    heldResult.header.requestControlIndex := io.in.bits.requestControlIndex
    heldResult.header.producerKind := RtProducerKind.Instance
    heldResult.context.postPopStackControl := io.in.bits.stackControl
    heldResult.context.frontierSlotClass := io.in.bits.frontierSlotClass
    heldResult.context.triggeringInstanceRef := io.in.bits.selectedFrontierEntry(31, 0)
    heldResult.context.cullMask := word(io.in.bits.privateData, 0x3c)(7, 0)
    heldResult.context.committedHit := word(io.in.bits.privateData, 0x3c)(8)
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
      val returnNow = RtStackControl.unpack(io.in.bits.stackControl).crossAs
      returning := returnNow
      for (i <- 0 until 28) {
        valueReady(i) := (i < 18).B
        destinationBusy(i) := false.B
      }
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
  when(launch) {
    valueReady(destination) := false.B
    destinationBusy(destination) := true.B
    when(pc === (program.length - 1).U) {
      state := drain
    }.otherwise { pc := pc + 1.U }
  }
  when(state === drain && !destinationBusy.asUInt.orR) {
      reciprocalIssueAxis := 0.U
      reciprocalCaptureAxis := 0.U
      state := reciprocals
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
  private val rootAlignmentMalformed = rootType === 1.U &&
    rootRef(6, 3).orR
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
      heldOperand.selectedFrontierEntry(2, 0) =/= 3.U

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
