/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtResumeEngineTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)

  private def word(line: BigInt, offset: Int, value: BigInt): BigInt = {
    val mask = BigInt("ffffffff", 16) << (offset * 8)
    (line & ~mask) | ((value & BigInt("ffffffff", 16)) << (offset * 8))
  }

  private def initialize(dut: RtResumeEngine): Unit = {
    dut.io.request.valid.poke(false.B)
    dut.io.privateRequest.ready.poke(true.B)
    dut.io.privateResponse.valid.poke(false.B)
    dut.io.privateResponse.bits.data.poke(0.U)
    dut.io.privateResponse.bits.accessFault.poke(false.B)
    dut.io.privateResponse.bits.isWriteAck.poke(false.B)
    dut.io.privateResponse.bits.fragmentValid.poke(0.U)
    dut.io.privateResponse.bits.destinationKind.poke(0.U)
    dut.io.privateResponse.bits.ownerRequestIndex.poke(0.U)
    dut.io.privateResponse.bits.destinationIndex.poke(0.U)
    dut.io.globalRequest.ready.poke(true.B)
    dut.io.globalResponse.valid.poke(false.B)
    dut.io.globalResponse.bits.data.poke(0.U)
    dut.io.globalResponse.bits.accessFault.poke(false.B)
    dut.io.globalResponse.bits.isWriteAck.poke(false.B)
    dut.io.globalResponse.bits.fragmentValid.poke(0.U)
    dut.io.globalResponse.bits.destinationKind.poke(0.U)
    dut.io.globalResponse.bits.ownerRequestIndex.poke(0.U)
    dut.io.globalResponse.bits.destinationIndex.poke(0.U)
    dut.io.offer.ready.poke(false.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  private def issue(dut: RtResumeEngine, stackControl: BigInt): Unit = {
    dut.io.request.bits.requestControlIndex.poke(5.U)
    dut.io.request.bits.pdsAddress.poke("h2000".U)
    dut.io.request.bits.control.hardwareWarpId.poke(1.U)
    dut.io.request.bits.control.laneId.poke(3.U)
    dut.io.request.bits.control.privateSlotAddress.poke("h1180".U)
    dut.io.request.bits.control.phase.poke(RtRequestPhase.PausedForSoftware)
    dut.io.request.bits.control.target.poke(RtTarget.Primitive)
    dut.io.request.bits.control.stackControl.poke(stackControl.U)
    dut.io.request.bits.control.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    dut.io.request.bits.control.frontierSlotClass(2).poke(RtTarget.Instance)
    dut.io.request.valid.poke(true.B)
    dut.io.request.ready.expect(true.B)
    dut.clock.step()
    dut.io.request.valid.poke(false.B)
  }

  private def respondPrivate(dut: RtResumeEngine, data: BigInt,
                             accessFault: Boolean = false): Unit = {
    dut.io.privateRequest.valid.expect(true.B)
    dut.io.privateRequest.bits.blockAddress.expect("h1180".U)
    dut.io.privateRequest.bits.fragmentValid.expect("b0010".U)
    dut.io.privateRequest.bits.destinationKind.expect(RtMemDestinationKind.Resume)
    dut.clock.step()
    dut.io.privateResponse.bits.data.poke(data.U)
    dut.io.privateResponse.bits.accessFault.poke(accessFault.B)
    dut.io.privateResponse.bits.isWriteAck.poke(false.B)
    dut.io.privateResponse.bits.fragmentValid.poke("b0010".U)
    dut.io.privateResponse.bits.destinationKind.poke(RtMemDestinationKind.Resume)
    dut.io.privateResponse.bits.ownerRequestIndex.poke(5.U)
    dut.io.privateResponse.bits.destinationIndex.poke(0.U)
    dut.io.privateResponse.valid.poke(true.B)
    dut.io.privateResponse.ready.expect(true.B)
    dut.clock.step()
    dut.io.privateResponse.valid.poke(false.B)
  }

  private def respondGlobal(dut: RtResumeEngine, index: Int, data: BigInt): Unit = {
    dut.io.globalRequest.valid.expect(true.B)
    val fragment = if (index == 0) 8 else 4
    dut.io.globalRequest.bits.blockAddress.expect(
      (if (index == 0) "h2000".U else "h2080".U))
    dut.io.globalRequest.bits.fragmentValid.expect(fragment.U)
    dut.io.globalRequest.bits.destinationIndex.expect(index.U)
    dut.clock.step()
    dut.io.globalResponse.bits.data.poke(data.U)
    dut.io.globalResponse.bits.accessFault.poke(false.B)
    dut.io.globalResponse.bits.isWriteAck.poke(false.B)
    dut.io.globalResponse.bits.fragmentValid.poke(fragment.U)
    dut.io.globalResponse.bits.destinationKind.poke(RtMemDestinationKind.Resume)
    dut.io.globalResponse.bits.ownerRequestIndex.poke(5.U)
    dut.io.globalResponse.bits.destinationIndex.poke(index.U)
    dut.io.globalResponse.valid.poke(true.B)
    dut.io.globalResponse.ready.expect(true.B)
    dut.clock.step()
    dut.io.globalResponse.valid.poke(false.B)
  }

  private def acquire(dut: RtResumeEngine, effect: Int, returnedT: BigInt,
                      formalCommitted: Boolean, hot: BigInt): Unit = {
    respondPrivate(dut, word(0, 0x3c, hot))
    var s3 = word(0, 0x60, effect)
    s3 = word(s3, 0x64, returnedT)
    respondGlobal(dut, 0, s3)
    var s6 = word(0, 0x40, returnedT)
    s6 = word(s6, 0x58, if (formalCommitted) BigInt(1) << 25 else 0)
    respondGlobal(dut, 1, s6)
  }

  "accepted callback updates hot tmax and continues at the remaining frontier" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      // count=1, top=2, current-entry-valid, current slot=3
      issue(dut, 1 | (2 << 3) | (1 << 9) | (3 << 10))
      acquire(dut, effect = 1, returnedT = BigInt("40a00000", 16),
        formalCommitted = true, hot = BigInt("0000c055", 16))

      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.NextTarget)
      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.FrontierNextValue.U)
      dut.io.offer.bits.header.readyTargetNext.expect(RtTarget.Instance)
      dut.io.offer.bits.header.privateUpdateKind.expect(
        RtPrivateUpdateKind.PrimitiveCommitState)
      dut.io.offer.bits.privateDelta.fragmentValid.expect("b0010".U)
      val stack = dut.io.offer.bits.header.stackControlNext.peek().litValue
      assert((stack & (BigInt(1) << 9)) == 0)
      assert(((stack >> 0) & 7) == 1)
      assert(((dut.io.offer.bits.privateDelta.data.peek().litValue >> (0x34 * 8)) &
        BigInt("ffffffff", 16)) == BigInt("40a00000", 16))
      assert(((dut.io.offer.bits.privateDelta.data.peek().litValue >> (0x3c * 8)) &
        BigInt("ffffffff", 16)) == BigInt("0000c155", 16))
    }
  }

  "ignored callback consumes the current entry and preserves an older miss" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      issue(dut, (1 << 9) | (3 << 10))
      acquire(dut, effect = 0, returnedT = 0, formalCommitted = false, hot = 0)
      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.TerminalMissValue.U)
      dut.io.offer.bits.compactResult.expect(RtCompactResult(RtCompactResult.MissReason))
      dut.io.offer.bits.privateDelta.fragmentValid.expect(0.U)
    }
  }

  "terminate-after-commit normalizes frontier and returns closest hit" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      issue(dut, 1 | (2 << 3) | (1 << 9) | (3 << 10))
      acquire(dut, effect = 3, returnedT = BigInt("40a00000", 16),
        formalCommitted = true, hot = 0)
      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Terminal)
      dut.io.offer.bits.header.resultKind.expect(RtStackResultKind.TerminalHitValue.U)
      dut.io.offer.bits.header.stackControlNext.expect(0.U)
      dut.io.offer.bits.compactResult.expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
    }
  }

  "terminate without commit fails closed through the typed fault boundary" in {
    test(new RtResumeEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.clock.step()
      issue(dut, (1 << 9) | (3 << 10))
      acquire(dut, effect = 2, returnedT = 0, formalCommitted = false, hot = 0)
      dut.io.offer.valid.expect(true.B)
      dut.io.offer.bits.header.transitionKind.expect(RtTransitionKind.Fault)
      dut.io.offer.bits.header.resultKind.expect(RtResultKind.FaultValue.U)
      dut.io.offer.bits.header.boundaryFactsValid.expect(true.B)
      dut.io.offer.bits.boundaryProjection.kind.expect(RtBoundaryProjectionKind.Fault)
      dut.io.offer.bits.boundaryProjection.faultClass.expect(7.U)
      dut.io.offer.bits.boundaryProjection.faultDetail.expect(2.U)
    }
  }
}
