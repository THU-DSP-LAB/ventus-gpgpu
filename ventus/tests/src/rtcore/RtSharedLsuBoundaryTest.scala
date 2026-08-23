/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtSharedLsuBoundaryTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtSharedLsuBoundaryParams(
    RtCoreParams(requestEntryCount = 8, warpCount = 2, laneCount = 8,
      issueLanesPerBeat = 4, bankCount = 4, boundaryEntryCount = 2,
      forwardSlotCount = 2),
    outstandingEntryCount = 4,
    destinationIndexBits = 3
  )

  private def initialize(dut: RtSharedLsuOutstandingBoundary): Unit = {
    dut.io.logicalRequest.valid.poke(false.B)
    dut.io.logicalRequest.bits.blockAddress.poke(0.U)
    dut.io.logicalRequest.bits.isWrite.poke(false.B)
    dut.io.logicalRequest.bits.data.poke(0.U)
    dut.io.logicalRequest.bits.byteMask.poke(0.U)
    dut.io.logicalRequest.bits.fragmentValid.poke(0.U)
    dut.io.logicalRequest.bits.destinationKind.poke(0.U)
    dut.io.logicalRequest.bits.ownerRequestIndex.poke(0.U)
    dut.io.logicalRequest.bits.destinationIndex.poke(0.U)
    dut.io.sharedRequest.ready.poke(false.B)
    dut.io.sharedResponse.valid.poke(false.B)
    dut.io.sharedResponse.bits.localTransactionId.poke(0.U)
    dut.io.sharedResponse.bits.data.poke(0.U)
    dut.io.sharedResponse.bits.accessFault.poke(false.B)
    dut.io.sharedResponse.bits.isWriteAck.poke(false.B)
    dut.io.sharedResponse.bits.fragmentValid.poke(0.U)
    dut.io.logicalResponse.ready.poke(false.B)
    dut.io.protocolFault.ready.poke(false.B)
  }

  private def enqueue(
    dut: RtSharedLsuOutstandingBoundary,
    address: Int,
    owner: Int,
    destination: Int,
    fragments: Int
  ): BigInt = {
    dut.io.logicalRequest.bits.blockAddress.poke(address.U)
    dut.io.logicalRequest.bits.isWrite.poke(false.B)
    dut.io.logicalRequest.bits.data.poke(0.U)
    dut.io.logicalRequest.bits.byteMask.poke(0.U)
    dut.io.logicalRequest.bits.fragmentValid.poke(fragments.U)
    dut.io.logicalRequest.bits.destinationKind.poke(RtMemDestinationKind.Operand)
    dut.io.logicalRequest.bits.ownerRequestIndex.poke(owner.U)
    dut.io.logicalRequest.bits.destinationIndex.poke(destination.U)
    dut.io.logicalRequest.valid.poke(true.B)
    dut.io.logicalRequest.ready.expect(true.B)
    dut.clock.step()
    dut.io.logicalRequest.valid.poke(false.B)
    val transactionId = dut.io.sharedRequest.bits.localTransactionId.peek().litValue
    dut.io.sharedRequest.valid.expect(true.B)
    transactionId
  }

  private def acceptPhysical(dut: RtSharedLsuOutstandingBoundary): Unit = {
    dut.io.sharedRequest.ready.poke(true.B)
    dut.clock.step()
    dut.io.sharedRequest.ready.poke(false.B)
  }

  "owner and destination facts survive physical backpressure and out-of-order responses" in {
    test(new RtSharedLsuOutstandingBoundary(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      val firstId = enqueue(dut, address = 0x1000, owner = 3, destination = 5, fragments = 0x5)
      dut.clock.step(2)
      dut.io.sharedRequest.valid.expect(true.B)
      dut.io.sharedRequest.bits.localTransactionId.expect(firstId.U)
      dut.io.sharedRequest.bits.blockAddress.expect("h1000".U)
      acceptPhysical(dut)

      val secondId = enqueue(dut, address = 0x1080, owner = 6, destination = 2, fragments = 0xa)
      assert(firstId != secondId)
      acceptPhysical(dut)

      dut.io.sharedResponse.bits.localTransactionId.poke(secondId.U)
      dut.io.sharedResponse.bits.data.poke("h1234".U)
      dut.io.sharedResponse.bits.accessFault.poke(false.B)
      dut.io.sharedResponse.bits.isWriteAck.poke(false.B)
      dut.io.sharedResponse.bits.fragmentValid.poke("ha".U)
      dut.io.sharedResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.sharedResponse.valid.poke(false.B)

      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(6.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(2.U)
      dut.io.logicalResponse.bits.fragmentValid.expect("ha".U)
      dut.clock.step(2)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(6.U)
      dut.io.logicalResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.logicalResponse.ready.poke(false.B)

      dut.io.sharedResponse.bits.localTransactionId.poke(firstId.U)
      dut.io.sharedResponse.bits.data.poke("h5678".U)
      dut.io.sharedResponse.bits.fragmentValid.poke("h5".U)
      dut.io.sharedResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.sharedResponse.valid.poke(false.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(3.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(5.U)
    }
  }

  "unknown or duplicate physical responses fail closed" in {
    test(new RtSharedLsuOutstandingBoundary(params)) { dut =>
      initialize(dut)
      dut.clock.step()
      dut.io.sharedResponse.bits.localTransactionId.poke(2.U)
      dut.io.sharedResponse.bits.fragmentValid.poke(1.U)
      dut.io.sharedResponse.valid.poke(true.B)
      dut.io.sharedResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.sharedResponse.valid.poke(false.B)

      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.localTransactionId.expect(2.U)
      dut.io.protocolFault.bits.cause.expect("h07".U)
      dut.io.logicalResponse.valid.expect(false.B)
      dut.io.outstandingMask.expect(0.U)
    }
  }
}
