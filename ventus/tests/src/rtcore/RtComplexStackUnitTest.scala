/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chisel3.util.Decoupled
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

private class RtInstanceEnterTestResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val context = new RtInstanceRouteContext
  val payload = new RtInstanceEnterPayload
  val faultFacts = UInt(104.W)
}

private class RtInstanceReturnTestResult(params: RtCoreParams) extends Bundle {
  val header = new RtUnitResultHeader(params.widths)
  val context = new RtInstanceRouteContext
  val payload = new RtInstanceReturnPayload
  val faultFacts = UInt(104.W)
}

/** Test-only typed views for the two producer-qualified overlays carried by
  * RtInstanceUnitResult.payload.  The arbitration is not under test: each
  * case drives at most one typed input. */
private class RtComplexStackTypedHarness(params: RtCoreParams) extends Module {
  val io = IO(new Bundle {
    val nodeResult = Flipped(Decoupled(new RtNodeUnitResult(params)))
    val instanceEnter = Flipped(Decoupled(new RtInstanceEnterTestResult(params)))
    val instanceReturn = Flipped(Decoupled(new RtInstanceReturnTestResult(params)))
    val frontierOperation = Flipped(Decoupled(new RtFrontierOperand(params)))
    val offer = Decoupled(new RtTransitionOffer(params))
  })

  private val stack = Module(new RtComplexStackUnit(params, ingressDepth = 2))
  stack.io.nodeResult <> io.nodeResult
  stack.io.frontierOperation <> io.frontierOperation
  io.offer <> stack.io.offer

  private val takeEnter = io.instanceEnter.valid
  stack.io.instanceResult.valid := io.instanceEnter.valid || io.instanceReturn.valid
  stack.io.instanceResult.bits := 0.U.asTypeOf(stack.io.instanceResult.bits)
  when(takeEnter) {
    stack.io.instanceResult.bits.header := io.instanceEnter.bits.header
    stack.io.instanceResult.bits.context := io.instanceEnter.bits.context
    stack.io.instanceResult.bits.payload := io.instanceEnter.bits.payload.asUInt
    stack.io.instanceResult.bits.faultFacts := io.instanceEnter.bits.faultFacts
  }.otherwise {
    stack.io.instanceResult.bits.header := io.instanceReturn.bits.header
    stack.io.instanceResult.bits.context := io.instanceReturn.bits.context
    stack.io.instanceResult.bits.payload := io.instanceReturn.bits.payload.asUInt.pad(584)
    stack.io.instanceResult.bits.faultFacts := io.instanceReturn.bits.faultFacts
  }
  io.instanceEnter.ready := stack.io.instanceResult.ready
  io.instanceReturn.ready := stack.io.instanceResult.ready && !takeEnter
}

class RtComplexStackUnitTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)

  private def stack(
    count: Int,
    top: Int = 0,
    crossAs: Boolean = false,
    tlasLost: Boolean = false,
    blasLost: Boolean = false,
    currentValid: Boolean = false,
    currentSlot: Int = 0
  ): BigInt = BigInt(count) | (BigInt(top) << 3) |
    (if (crossAs) BigInt(1) << 6 else BigInt(0)) |
    (if (tlasLost) BigInt(1) << 7 else BigInt(0)) |
    (if (blasLost) BigInt(1) << 8 else BigInt(0)) |
    (if (currentValid) BigInt(1) << 9 else BigInt(0)) |
    (BigInt(currentSlot) << 10)

  private def frontier(
    ref: BigInt,
    kind: Int = RtFrontierEntryKind.DirectValue,
    domain: Boolean = false,
    anchor: Int = 0,
    anchorValid: Boolean = false,
    inclusive: Boolean = false
  ): BigInt = ref | (BigInt(kind) << 32) |
    (if (domain) BigInt(1) << 34 else BigInt(0)) |
    (BigInt(anchor) << 35) |
    (if (anchorValid) BigInt(1) << 37 else BigInt(0)) |
    (if (inclusive) BigInt(1) << 38 else BigInt(0))

  private def frontierLine(entries: Map[Int, BigInt]): BigInt =
    entries.map { case (slot, entry) => entry << (slot * 64) }.foldLeft(BigInt(0))(_ | _)

  private def outputEntry(dut: RtComplexStackTypedHarness, slot: Int): BigInt =
    (dut.io.offer.bits.privateDelta.data.peek().litValue >> (slot * 64)) &
      ((BigInt(1) << 64) - 1)

  private def zeroHeader(header: RtUnitResultHeader): Unit = {
    header.requestControlIndex.poke(0.U)
    header.producerKind.poke(0.U)
    header.resultKind.poke(0.U)
  }

  private def zeroContext(context: RtResultRouteContext): Unit = {
    context.postPopStackControl.poke(0.U)
    context.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    context match {
      case node: RtNodeRouteContext =>
        node.selectedFrontierEntry.poke(0.U)
        node.committedHit.poke(false.B)
      case primitive: RtPrimitiveRouteContext => primitive.hotControlSnapshot.poke(0.U)
      case instance: RtInstanceRouteContext =>
        instance.triggeringInstanceRef.poke(0.U)
        instance.cullMask.poke(0.U)
        instance.committedHit.poke(false.B)
      case _ =>
    }
  }

  private def initialize(dut: RtComplexStackTypedHarness): Unit = {
    dut.io.nodeResult.valid.poke(false.B)
    zeroHeader(dut.io.nodeResult.bits.header)
    zeroContext(dut.io.nodeResult.bits.context)
    dut.io.nodeResult.bits.frontierSnapshot.poke(0.U)
    dut.io.nodeResult.bits.recoveryFacts.parentNodeRef.poke(0.U)
    dut.io.nodeResult.bits.recoveryFacts.parentChildAnchor.poke(0.U)
    dut.io.nodeResult.bits.recoveryFacts.root.poke(false.B)
    dut.io.nodeResult.bits.recoveryFacts.metadataValid.poke(false.B)
    dut.io.nodeResult.bits.payload.childCount.poke(0.U)
    dut.io.nodeResult.bits.payload.childValidMask.poke(0.U)
    dut.io.nodeResult.bits.payload.reservedZero.poke(false.B)
    dut.io.nodeResult.bits.payload.reservedZeroTail.poke(0.U)
    dut.io.nodeResult.bits.payload.child.foreach { child =>
      child.childRef.poke(0.U)
      child.nearTBits.poke(0.U)
      child.childKind.poke(RtTarget.Node)
      child.domain.poke(false.B)
      child.childSlot.poke(0.U)
    }
    dut.io.nodeResult.bits.faultFacts.poke(0.U)
    dut.io.instanceEnter.valid.poke(false.B)
    zeroHeader(dut.io.instanceEnter.bits.header)
    zeroContext(dut.io.instanceEnter.bits.context)
    dut.io.instanceEnter.bits.payload.objectOrigin.foreach(_.poke(0.U))
    dut.io.instanceEnter.bits.payload.objectDirection.foreach(_.poke(0.U))
    dut.io.instanceEnter.bits.payload.objectInverse.foreach(_.poke(0.U))
    dut.io.instanceEnter.bits.payload.blasBase.poke(0.U)
    dut.io.instanceEnter.bits.payload.blasRootEntry.poke(0.U)
    dut.io.instanceEnter.bits.payload.instanceMetadataRef.poke(0.U)
    dut.io.instanceEnter.bits.payload.instanceSbtContribution.poke(0.U)
    dut.io.instanceEnter.bits.payload.instanceIndex.poke(0.U)
    dut.io.instanceEnter.bits.payload.instanceCustomIndex.poke(0.U)
    dut.io.instanceEnter.bits.payload.parallelAxisMask.poke(0.U)
    dut.io.instanceEnter.bits.payload.instanceFlags.poke(0.U)
    dut.io.instanceEnter.bits.payload.reservedZero.poke(false.B)
    dut.io.instanceEnter.bits.faultFacts.poke(0.U)
    dut.io.instanceReturn.valid.poke(false.B)
    zeroHeader(dut.io.instanceReturn.bits.header)
    zeroContext(dut.io.instanceReturn.bits.context)
    dut.io.instanceReturn.bits.payload.worldOrigin.foreach(_.poke(0.U))
    dut.io.instanceReturn.bits.payload.worldDirection.foreach(_.poke(0.U))
    dut.io.instanceReturn.bits.payload.worldInverse.foreach(_.poke(0.U))
    dut.io.instanceReturn.bits.payload.worldTmin.poke(0.U)
    dut.io.instanceReturn.bits.payload.tlasBase.poke(0.U)
    dut.io.instanceReturn.bits.payload.parentNodeRef.poke(0.U)
    dut.io.instanceReturn.bits.payload.parallelAxisMask.poke(0.U)
    dut.io.instanceReturn.bits.payload.parentChildAnchor.poke(0.U)
    dut.io.instanceReturn.bits.payload.rootSentinel.poke(false.B)
    dut.io.instanceReturn.bits.payload.reservedZero.poke(0.U)
    dut.io.instanceReturn.bits.faultFacts.poke(0.U)
    dut.io.frontierOperation.valid.poke(false.B)
    dut.io.frontierOperation.bits.requestControlIndex.poke(0.U)
    dut.io.frontierOperation.bits.stackControl.poke(0.U)
    dut.io.frontierOperation.bits.committedHit.poke(false.B)
    dut.io.frontierOperation.bits.selectedFrontierEntry.poke(0.U)
    dut.io.frontierOperation.bits.accessFault.poke(false.B)
    dut.io.frontierOperation.bits.faultClass.poke(0.U)
    dut.io.offer.ready.poke(false.B)
  }

  private def pokeContext(
    context: RtResultRouteContext,
    stackControl: BigInt,
    selected: BigInt,
    hotControl: BigInt = 0
  ): Unit = {
    context.postPopStackControl.poke(stackControl.U)
    context.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    context match {
      case node: RtNodeRouteContext =>
        node.selectedFrontierEntry.poke(selected.U)
        node.committedHit.poke(hotControl.testBit(8).B)
      case instance: RtInstanceRouteContext =>
        instance.triggeringInstanceRef.poke((selected & 0xffffffffL).U)
        instance.cullMask.poke((hotControl & 0xff).U)
        instance.committedHit.poke(hotControl.testBit(8).B)
      case _ => fail("unexpected Stack context")
    }
  }

  private def waitForOffer(dut: RtComplexStackTypedHarness, limit: Int = 12): Unit = {
    var cycles = 0
    while (!dut.io.offer.valid.peek().litToBoolean && cycles < limit) {
      dut.clock.step()
      cycles += 1
    }
    assert(dut.io.offer.valid.peek().litToBoolean,
      s"complex Stack did not produce an offer within $limit cycles")
  }

  "packed Stack queue preserves interleaved typed owners under output backpressure" in {
    test(new RtComplexStackTypedHarness(params)) { dut =>
      initialize(dut)
      val node = dut.io.nodeResult.bits
      node.header.requestControlIndex.poke(1.U)
      node.header.producerKind.poke(RtProducerKind.Node)
      node.header.resultKind.poke(RtNodeResultKind.MultiChildValue.U)
      pokeContext(node.context, stack(1, top = 2, currentValid = true, currentSlot = 3), 0x81)
      node.frontierSnapshot.poke(frontierLine(Map(2 -> BigInt(0x301))).U)
      node.recoveryFacts.root.poke(true.B)
      node.recoveryFacts.metadataValid.poke(true.B)
      node.payload.childCount.poke(2.U)
      node.payload.childValidMask.poke(3.U)
      node.payload.child(0).childRef.poke(0x102.U)
      node.payload.child(0).childKind.poke(RtTarget.Primitive)
      node.payload.child(1).childRef.poke(0x181.U)
      val instance = dut.io.instanceReturn.bits
      instance.header.requestControlIndex.poke(2.U)
      instance.header.producerKind.poke(RtProducerKind.Instance)
      instance.header.resultKind.poke(RtInstanceResultKind.ReturnTlasValue.U)
      pokeContext(instance.context, stack(0, crossAs = true), 0x83, 0x1ab)
      instance.payload.rootSentinel.poke(true.B)
      dut.io.frontierOperation.bits.requestControlIndex.poke(3.U)
      dut.io.frontierOperation.bits.stackControl.poke(0.U)
      dut.io.frontierOperation.bits.committedHit.poke(false.B)
      dut.io.nodeResult.valid.poke(true.B)
      dut.io.instanceReturn.valid.poke(true.B)
      dut.io.frontierOperation.valid.poke(true.B)
      dut.io.nodeResult.ready.expect(true.B)
      dut.io.instanceReturn.ready.expect(true.B)
      dut.io.frontierOperation.ready.expect(true.B)
      dut.clock.step()
      dut.io.nodeResult.valid.poke(false.B)
      dut.io.instanceReturn.valid.poke(false.B)
      dut.io.frontierOperation.valid.poke(false.B)
      node.header.requestControlIndex.poke(7.U)
      node.frontierSnapshot.poke(0.U)
      node.payload.child(0).childRef.poke(0.U)
      instance.header.requestControlIndex.poke(7.U)
      instance.context.committedHit.poke(false.B)
      dut.io.frontierOperation.bits.requestControlIndex.poke(7.U)
      var observed = Set.empty[BigInt]
      for (_ <- 0 until 3) {
        waitForOffer(dut)
        val owner = dut.io.offer.bits.header.requestControlIndex.peek().litValue
        assert(!observed(owner))
        for (_ <- 0 until 4) {
          dut.io.offer.bits.header.requestControlIndex.expect(owner.U)
          owner.toInt match {
            case 1 =>
              assert(outputEntry(dut, 5) == 0x102)
              assert(outputEntry(dut, 4) == 0x181)
              assert(outputEntry(dut, 3) == 0x301)
            case 2 => dut.io.offer.bits.compactResult.expect(
              RtCompactResult(RtCompactResult.ClosestHitReadyReason))
            case 3 => dut.io.offer.bits.compactResult.expect(
              RtCompactResult(RtCompactResult.MissReason))
            case _ => fail(s"unexpected packed queue owner $owner")
          }
          dut.clock.step()
        }
        observed += owner
        dut.io.offer.ready.poke(true.B)
        dut.clock.step()
        dut.io.offer.ready.poke(false.B)
      }
      assert(observed == Set(BigInt(1), BigInt(2), BigInt(3)))
    }
  }

  "multi-child merge keeps near-first children above resident work" in {
    test(new RtComplexStackTypedHarness(params)) { dut =>
      initialize(dut)
      val old = frontier(BigInt("301", 16))
      val current = frontier(BigInt("81", 16))
      val child0 = frontier(BigInt("102", 16))
      val child1 = frontier(BigInt("183", 16))
      val bits = dut.io.nodeResult.bits
      bits.header.requestControlIndex.poke(3.U)
      bits.header.producerKind.poke(RtProducerKind.Node)
      bits.header.resultKind.poke(RtNodeResultKind.MultiChildValue.U)
      pokeContext(bits.context,
        stack(1, top = 2, currentValid = true, currentSlot = 3), current)
      bits.context.frontierSlotClass(2).poke(RtTarget.Node)
      bits.frontierSnapshot.poke(frontierLine(Map(2 -> old)).U)
      bits.recoveryFacts.parentNodeRef.poke("hffffffff".U)
      bits.recoveryFacts.parentChildAnchor.poke(0.U)
      bits.recoveryFacts.root.poke(true.B)
      bits.recoveryFacts.metadataValid.poke(true.B)
      bits.payload.childCount.poke(2.U)
      bits.payload.childValidMask.poke("b0011".U)
      bits.payload.child(0).childRef.poke("h102".U)
      bits.payload.child(0).childKind.poke(RtTarget.Primitive)
      bits.payload.child(0).domain.poke(false.B)
      bits.payload.child(0).childSlot.poke(0.U)
      bits.payload.child(1).childRef.poke("h183".U)
      bits.payload.child(1).childKind.poke(RtTarget.Instance)
      bits.payload.child(1).domain.poke(false.B)
      bits.payload.child(1).childSlot.poke(1.U)

      dut.io.nodeResult.valid.poke(true.B)
      dut.io.nodeResult.ready.expect(true.B)
      dut.clock.step()
      dut.io.nodeResult.valid.poke(false.B)
      waitForOffer(dut)

      dut.io.offer.bits.header.producerKind.expect(RtProducerKind.Stack)
      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.FrontierNextValue.U)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.NextTarget)
      dut.io.offer.bits.header.stackControlNext.expect(
        stack(3, top = 5, currentSlot = 3).U)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Primitive)
      dut.io.offer.bits.header.privateUpdateKind.expect(RtPrivateUpdateKind.FrontierDelta)
      assert(outputEntry(dut, 5) == child0)
      assert(outputEntry(dut, 4) == child1)
      assert(outputEntry(dut, 3) == old)
    }
  }

  "overflow emits selected work plus SAME_NODE_REPLAY and marks TLAS lost" in {
    test(new RtComplexStackTypedHarness(params)) { dut =>
      initialize(dut)
      val current = frontier(BigInt("81", 16))
      val oldEntries = (0 until 5).map { depth =>
        val slot = 5 - depth
        slot -> frontier(BigInt(0x201 + depth * 0x80))
      }.toMap
      val bits = dut.io.nodeResult.bits
      bits.header.requestControlIndex.poke(4.U)
      bits.header.producerKind.poke(RtProducerKind.Node)
      bits.header.resultKind.poke(RtNodeResultKind.MultiChildValue.U)
      pokeContext(bits.context,
        stack(5, top = 5, currentValid = true, currentSlot = 0), current)
      bits.frontierSnapshot.poke(frontierLine(oldEntries).U)
      bits.recoveryFacts.parentNodeRef.poke("hffffffff".U)
      bits.recoveryFacts.parentChildAnchor.poke(0.U)
      bits.recoveryFacts.root.poke(true.B)
      bits.recoveryFacts.metadataValid.poke(true.B)
      bits.payload.childCount.poke(4.U)
      bits.payload.childValidMask.poke("b1111".U)
      for (child <- 0 until 4) {
        bits.payload.child(child).childRef.poke((BigInt(0x102 + child * 0x80)).U)
        bits.payload.child(child).childKind.poke(RtTarget.Primitive)
        bits.payload.child(child).domain.poke(false.B)
        bits.payload.child(child).childSlot.poke(child.U)
      }

      dut.io.nodeResult.valid.poke(true.B)
      dut.clock.step()
      dut.io.nodeResult.valid.poke(false.B)
      waitForOffer(dut)

      dut.io.offer.bits.header.stackControlNext.expect(
        stack(6, top = 5, tlasLost = true).U)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Primitive)
      assert(outputEntry(dut, 5) == frontier(BigInt("102", 16)))
      assert(outputEntry(dut, 4) == frontier(BigInt("81", 16),
        kind = RtFrontierEntryKind.SameNodeReplayValue,
        anchor = 0, anchorValid = true))
      assert(outputEntry(dut, 3) == oldEntries(5))
      assert(outputEntry(dut, 0) == oldEntries(2))
    }
  }

  for (crossAs <- Seq(false, true)) {
    s"non-root overflow preserves pending work exactly once crossAs=$crossAs" in {
      test(new RtComplexStackTypedHarness(params)) { dut =>
        initialize(dut)
        // Parent P has current subtree C followed by three pending siblings.
        // C itself has four children. Expand the actual output frontier against
        // this independent tiny tree: all seven remaining leaves must occur once.
        val parent = BigInt(0x81)
        val current = BigInt(0x101)
        val children = (0 until 4).map(i => BigInt(0x202 + i * 0x80))
        val siblings = (0 until 3).map(i => BigInt(0x501 + i * 0x80))
        val returnEntry = frontier(BigInt(0x83),
          kind = RtFrontierEntryKind.CrossAsReturnValue)
        val old = siblings.zipWithIndex.map { case (ref, i) =>
          (5 - i) -> frontier(ref, domain = crossAs)
        }.toMap ++ (if (crossAs) Map(2 -> returnEntry) else Map.empty[Int, BigInt])
        val bits = dut.io.nodeResult.bits
        bits.header.resultKind.poke(RtNodeResultKind.MultiChildValue.U)
        pokeContext(bits.context,
          stack(old.size, top = 5, crossAs = crossAs, currentValid = true),
          frontier(current, domain = crossAs))
        bits.frontierSnapshot.poke(frontierLine(old).U)
        bits.recoveryFacts.parentNodeRef.poke(parent.U)
        bits.recoveryFacts.parentChildAnchor.poke(0.U)
        bits.recoveryFacts.root.poke(false.B)
        bits.recoveryFacts.metadataValid.poke(true.B)
        bits.payload.childCount.poke(4.U)
        bits.payload.childValidMask.poke(15.U)
        children.zipWithIndex.foreach { case (ref, i) =>
          bits.payload.child(i).childRef.poke(ref.U)
          bits.payload.child(i).childKind.poke(RtTarget.Primitive)
          bits.payload.child(i).domain.poke(crossAs.B)
          bits.payload.child(i).childSlot.poke(i.U)
        }
        dut.io.nodeResult.valid.poke(true.B)
        dut.clock.step()
        dut.io.nodeResult.valid.poke(false.B)
        waitForOffer(dut)
        val control = dut.io.offer.bits.header.stackControlNext.peek().litValue
        val count = (control & 7).toInt
        val top = ((control >> 3) & 7).toInt
        val entries = (0 until count).map(i => outputEntry(dut, (top + 6 - i) % 6))
        val leaves = entries.flatMap { entry =>
          val kind = ((entry >> 32) & 3).toInt
          val ref = entry & BigInt("ffffffff", 16)
          val anchor = ((entry >> 35) & 3).toInt
          kind match {
            case RtFrontierEntryKind.DirectValue => Seq(ref)
            case RtFrontierEntryKind.SameNodeReplayValue =>
              assert(ref == current)
              children.drop(anchor + 1)
            case RtFrontierEntryKind.ParentResumeValue =>
              assert(ref == parent)
              (Seq(current) ++ siblings).drop(anchor + 1)
            case RtFrontierEntryKind.CrossAsReturnValue => Seq.empty[BigInt]
          }
        }
        assert(leaves == children ++ siblings,
          s"pending work omitted or replayed twice: $leaves")
        assert(entries.count(_ == returnEntry) == (if (crossAs) 1 else 0))
        assert(control.testBit(if (crossAs) 8 else 7), "discarded frontier must mark lost")
      }
    }
  }

  "instance enter installs BLAS root above a protected TLAS return" in {
    test(new RtComplexStackTypedHarness(params)) { dut =>
      initialize(dut)
      val selectedInstance = frontier(BigInt("83", 16))
      val blasRoot = frontier(BigInt("102", 16), domain = true)
      val bits = dut.io.instanceEnter.bits
      bits.header.requestControlIndex.poke(5.U)
      bits.header.producerKind.poke(RtProducerKind.Instance)
      bits.header.resultKind.poke(RtInstanceResultKind.EnterBlasValue.U)
      pokeContext(bits.context,
        stack(0, currentValid = true, currentSlot = 0), selectedInstance)
      bits.payload.objectOrigin(0).poke("h3f800000".U)
      bits.payload.objectDirection(2).poke("h3f800000".U)
      bits.payload.objectInverse(2).poke("h3f800000".U)
      bits.payload.blasBase.poke("h0000000081000000".U)
      bits.payload.blasRootEntry.poke(blasRoot.U)
      bits.payload.instanceMetadataRef.poke("h0000000080000080".U)
      bits.payload.instanceSbtContribution.poke(4.U)
      bits.payload.instanceIndex.poke(55.U)
      bits.payload.instanceCustomIndex.poke(7.U)

      dut.io.instanceEnter.valid.poke(true.B)
      dut.io.instanceEnter.ready.expect(true.B)
      dut.clock.step()
      dut.io.instanceEnter.valid.poke(false.B)
      waitForOffer(dut)

      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.InstanceEnterNextValue.U)
      dut.io.offer.bits.header.stackControlNext.expect(
        stack(2, top = 5, crossAs = true, tlasLost = true).U)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Primitive)
      dut.io.offer.bits.header.privateUpdateKind.expect(RtPrivateUpdateKind.InstanceEnterState)
      dut.io.offer.bits.privateDelta.fragmentValid.expect("b1111".U)
      assert(outputEntry(dut, 5) == blasRoot)
      assert(outputEntry(dut, 4) == frontier(BigInt("83", 16),
        kind = RtFrontierEntryKind.CrossAsReturnValue))
    }
  }

  "non-root instance return materializes a TLAS parent replay" in {
    test(new RtComplexStackTypedHarness(params)) { dut =>
      initialize(dut)
      val bits = dut.io.instanceReturn.bits
      bits.header.requestControlIndex.poke(6.U)
      bits.header.producerKind.poke(RtProducerKind.Instance)
      bits.header.resultKind.poke(RtInstanceResultKind.ReturnTlasValue.U)
      pokeContext(bits.context,
        stack(0, crossAs = true, tlasLost = true,
          currentValid = true, currentSlot = 4),
        frontier(BigInt("83", 16), kind = RtFrontierEntryKind.CrossAsReturnValue))
      bits.payload.tlasBase.poke("h0000000080000000".U)
      bits.payload.worldTmin.poke("h3f000000".U)
      bits.payload.worldOrigin.zip(Seq("h3f800000", "h40000000", "h40400000")).foreach {
        case (field, value) => field.poke(value.U)
      }
      bits.payload.worldDirection.zip(Seq("h40800000", "h40a00000", "h40c00000")).foreach {
        case (field, value) => field.poke(value.U)
      }
      bits.payload.worldInverse.zip(Seq("h3e800000", "h3e4ccccd", "h3e2aaaab")).foreach {
        case (field, value) => field.poke(value.U)
      }
      bits.payload.parentNodeRef.poke("h201".U)
      bits.payload.parentChildAnchor.poke(2.U)
      bits.payload.rootSentinel.poke(false.B)

      dut.io.instanceReturn.valid.poke(true.B)
      dut.io.instanceReturn.ready.expect(true.B)
      dut.clock.step()
      dut.io.instanceReturn.valid.poke(false.B)
      waitForOffer(dut)

      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.InstanceReturnNextValue.U)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.NextTarget)
      dut.io.offer.bits.header.stackControlNext.expect(
        stack(1, top = 5, tlasLost = true).U)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.FrontierControl)
      dut.io.offer.bits.header.privateUpdateKind.expect(RtPrivateUpdateKind.InstanceReturnState)
      val returnMask = dut.io.offer.bits.privateDelta.byteMask.peek().litValue
      val exactReturnMask = ((BigInt(1) << 52) - 1) |
        (((BigInt(1) << 68) - 1) << 60)
      assert(returnMask == exactReturnMask,
        "instance return may update only frontier, tmin, hot control and world/TLAS fields")
      assert(((returnMask >> 0x30) & 0xf) == 0xf,
        "instance return must publish the reloaded original tmin")
      assert(((returnMask >> 0x34) & 0xf) == 0,
        "instance return must preserve the current traversal tmax")
      assert(((dut.io.offer.bits.privateDelta.data.peek().litValue >> (0x30 * 8)) &
        0xffffffffL) == BigInt("3f000000", 16))
      assert(((dut.io.offer.bits.privateDelta.data.peek().litValue >> (0x40 * 8)) &
        ((BigInt(1) << 96) - 1)) == BigInt("40400000400000003f800000", 16))
      assert(((dut.io.offer.bits.privateDelta.data.peek().litValue >> (0x58 * 8)) &
        ((BigInt(1) << 64) - 1)) == BigInt("80000000", 16))
      assert(outputEntry(dut, 5) == frontier(BigInt("201", 16),
        kind = RtFrontierEntryKind.ParentResumeValue,
        anchor = 2, anchorValid = true))
    }
  }

  "root instance return terminates with the committed-hit projection" in {
    test(new RtComplexStackTypedHarness(params)) { dut =>
      initialize(dut)
      val bits = dut.io.instanceReturn.bits
      bits.header.requestControlIndex.poke(7.U)
      bits.header.producerKind.poke(RtProducerKind.Instance)
      bits.header.resultKind.poke(RtInstanceResultKind.ReturnTlasValue.U)
      pokeContext(bits.context,
        stack(0, crossAs = true, tlasLost = true,
          currentValid = true, currentSlot = 4),
        frontier(BigInt("83", 16), kind = RtFrontierEntryKind.CrossAsReturnValue),
        hotControl = BigInt(1) << 8)
      bits.payload.rootSentinel.poke(true.B)

      dut.io.instanceReturn.valid.poke(true.B)
      dut.clock.step()
      dut.io.instanceReturn.valid.poke(false.B)
      waitForOffer(dut)

      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.TerminalHitValue.U)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.stackControlNext.expect(0.U)
      dut.io.offer.bits.header.privateUpdateKind.expect(RtPrivateUpdateKind.None)
      dut.io.offer.bits.privateDelta.fragmentValid.expect(0.U)
      dut.io.offer.bits.compactResult.expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
    }
  }

  "malformed frontier control fails closed with producer-qualified fault" in {
    test(new RtComplexStackTypedHarness(params)) { dut =>
      initialize(dut)
      val operation = dut.io.frontierOperation.bits
      operation.requestControlIndex.poke(2.U)
      operation.stackControl.poke(stack(1, top = 2).U)
      operation.selectedFrontierEntry.poke(
        (frontier(BigInt("81", 16)) | (BigInt(1) << 39)).U)
      operation.accessFault.poke(false.B)

      dut.io.frontierOperation.valid.poke(true.B)
      dut.clock.step()
      dut.io.frontierOperation.valid.poke(false.B)
      waitForOffer(dut)

      dut.io.offer.bits.header.producerKind.expect(RtProducerKind.Stack)
      dut.io.offer.bits.header.resultKind.expect(RtResultKind.FaultValue.U)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Fault)
      dut.io.offer.bits.boundaryProjection.kind.expect(RtBoundaryProjectionKind.Fault)
      dut.io.offer.bits.compactResult.expect(RtCompactResult(RtCompactResult.FaultReason))
    }
  }
}
