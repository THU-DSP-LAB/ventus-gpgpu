/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtV5BundlesTest extends AnyFreeSpec with ChiselScalatestTester {
  private val widths = RtV5BundleWidths.fromCounts(
    requestEntryCount = 256,
    warpCount = 8,
    boundaryEntryCount = 8,
    forwardSlotCount = 8
  )

  "V5 build-local index widths remain parameterized" in {
    assert(widths == RtV5BundleWidths(8, 3, 3, 3))
    assert(RtV5BundleWidths.fromCounts(1, 1, 1, 1) == RtV5BundleWidths(1, 1, 1, 1))
    assert(RtV5BundleWidths.fromCounts(17, 9, 3, 5) == RtV5BundleWidths(5, 4, 2, 3))
  }

  "direct RTL profile reduces only RTcore capacities and preserves topology" in {
    val production = RtCoreElaborationProfile.production(8, 32, 8)
    val direct = RtCoreElaborationProfile.sim1x1(8, 32, 8)

    assert(production.core.requestEntryCount == 256)
    assert(direct.core.requestEntryCount == 32)
    assert(direct.core.requestEntryCount >= direct.core.laneCount)
    assert(direct.core.warpCount == production.core.warpCount)
    assert(direct.core.laneCount == production.core.laneCount)
    assert(direct.core.bankCount == 4)
    assert(production.core.nodeUnitCount == 2)
    assert(production.core.primitiveUnitCount == 2)
    assert(production.core.instanceUnitCount == 1)
    assert(direct.core.nodeUnitCount == 1)
    assert(direct.core.primitiveUnitCount == 1)
    assert(direct.core.instanceUnitCount == 1)
    assert(Seq(
      direct.schedulers.nodeSlots,
      direct.schedulers.primitiveSlots,
      direct.schedulers.instanceSlots,
      direct.schedulers.frontierSlots
    ).forall(_ > 0))
  }

  "V5 fixed encodings remain stable" in {
    assert(Seq(
      RtRequestPhase.FreeValue,
      RtRequestPhase.InitializingValue,
      RtRequestPhase.ReadyValue,
      RtRequestPhase.OperandWaitValue,
      RtRequestPhase.QueuedValue,
      RtRequestPhase.ExecutingValue,
      RtRequestPhase.CommitWaitValue,
      RtRequestPhase.BoundaryWaitValue,
      RtRequestPhase.PausedForSoftwareValue
    ) == 0.to(8))
    assert(Seq(
      RtTarget.NodeValue,
      RtTarget.PrimitiveValue,
      RtTarget.InstanceValue,
      RtTarget.FrontierControlValue
    ) == 0.to(3))
    assert(Seq(
      RtTransitionKind.NextTargetValue,
      RtTransitionKind.BoundaryValue,
      RtTransitionKind.TerminalValue,
      RtTransitionKind.FaultValue
    ) == 0.to(3))
    assert(RtResultKind.FaultValue == 0xf)
  }

  "V5 bundle widths match fixed fields and selected build widths" in {
    val coreParams = RtCoreParams()
    assert((new RtStackControlFields).getWidth == 16)
    assert((new RtRequestControlEntry(widths)).getWidth == 74)
    assert((new RtRequestCommitState(widths)).getWidth == 60)
    assert((new RtUnitResultHeader(widths)).getWidth == 14)
    assert((new RtTransitionOfferHeader(widths)).getWidth == 56)
    assert((new RtProtocolFault(widths)).getWidth == 75)
    assert((new RtHardOpIssueHeader(coreParams)).getWidth == 76)
    assert((new RtHardOpIssueLaneBeat(coreParams)).getWidth == 267)
    assert((new RtResidentWarpRecord(coreParams)).getWidth ==
      2507 + coreParams.laneCount) // one disposition bit per shrink-closed lane
    assert((new RtTraverseWriteback(coreParams)).getWidth == 1099)
    assert((new RtReleaseCompletion(coreParams)).getWidth == 35)
    assert((new RtRequestCommitState(coreParams.widths)).getWidth == 63)
    assert((new RtResultRouteContext).getWidth == 28)
    assert((new RtNodeRouteContext).getWidth == 93)
    assert((new RtPrimitiveRouteContext).getWidth == 60)
    assert((new RtInstanceRouteContext).getWidth == 69)
    assert((new RtOperationContext).getWidth == 60)
    assert((new RtNodeOperand(coreParams)).getWidth == 2194)
    assert((new RtPrimitiveOperand(coreParams)).getWidth == 2082)
    assert((new RtInstanceOperand(coreParams)).getWidth == 3770)
    assert((new RtFrontierOperand(coreParams)).getWidth == 98)
    assert((new RtNodeUnitResult(coreParams)).getWidth == 919)
    assert((new RtPrimitiveUnitResult(coreParams)).getWidth == 610)
    assert((new RtInstanceUnitResult(coreParams)).getWidth == 771)
    assert((new RtOperandFaultResult(coreParams)).getWidth == 146)
    assert((new RtBoundaryProjection).getWidth == 545)
    assert((new RtTransitionOffer(coreParams)).getWidth == 1797)
    assert((new RtCommitDataEntry(coreParams)).getWidth == 1196)
    assert((new RtBoundaryDataEntry(coreParams)).getWidth == 910)
  }

  "stack control packs fields into the frozen bit positions" in {
    test(new RtStackControlPacker) { dut =>
      dut.io.fields.stackCount.poke(5.U)
      dut.io.fields.stackTopPtr.poke(3.U)
      dut.io.fields.crossAs.poke(true.B)
      dut.io.fields.tlasLost.poke(false.B)
      dut.io.fields.blasLost.poke(true.B)
      dut.io.fields.currentEntryValid.poke(true.B)
      dut.io.fields.currentEntrySlot.poke(4.U)
      dut.io.fields.reservedZero.poke(0.U)

      val expected = 5 | (3 << 3) | (1 << 6) | (1 << 8) | (1 << 9) | (4 << 10)
      dut.io.packed.expect(expected.U)
    }
  }

  "result and transition encodings reject reserved or misrouted combinations" in {
    test(new RtResultKindValidator) { dut =>
      def resultLegal(producer: Int, result: Int): Boolean = producer match {
        case RtProducerKind.NodeValue => Set(0, 1, 2, 15).contains(result)
        case RtProducerKind.PrimitiveValue => Set(0, 1, 2, 3, 4, 15).contains(result)
        case RtProducerKind.InstanceValue => Set(0, 1, 2, 15).contains(result)
        case RtProducerKind.StackValue => Set(0, 1, 2, 3, 4, 15).contains(result)
      }

      def offerLegal(producer: Int, result: Int, transition: Int): Boolean =
        (producer, result, transition) match {
          case (0, 0, 0 | 2) => true
          case (0, 1, 0) => true
          case (0, 15, 3) => true
          case (1, 0 | 1, 0 | 2) => true
          case (1, 2, 2) => true
          case (1, 3 | 4, 1) => true
          case (1, 15, 3) => true
          case (2, 0, 0 | 2) => true
          case (2, 15, 3) => true
          case (3, 0 | 1 | 2, 0) => true
          case (3, 3 | 4, 2) => true
          case (3, 15, 3) => true
          case _ => false
        }

      for {
        producer <- 0 until 4
        result <- 0 until 16
        transition <- 0 until 4
      } {
        dut.io.producerKind.poke(producer.U)
        dut.io.resultKind.poke(result.U)
        dut.io.transitionKind.poke(transition.U)
        dut.io.resultKindLegal.expect(resultLegal(producer, result).B)
        dut.io.offerLegal.expect(offerLegal(producer, result, transition).B)
      }
    }
  }
}
