/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtPublicationEngineTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2,
    publicationQueueDepth = 2)

  private def initialize(dut: RtPublicationEngine): Unit = {
    dut.io.privatePublication.valid.poke(false.B)
    dut.io.boundaryPublication.valid.poke(false.B)
    dut.io.privateRequest.ready.poke(true.B)
    dut.io.globalRequest.ready.poke(false.B)
    dut.io.privateResponse.valid.poke(false.B)
    dut.io.globalResponse.valid.poke(false.B)
    dut.io.privateAck.ready.poke(true.B)
    dut.io.boundaryAck.ready.poke(false.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  "a boundary wide entry transfers to the queue before its three sector ACKs" in {
    test(new RtPublicationEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      val sectors = Seq("11", "22", "33").map { byte =>
        BigInt(List.fill(32)(byte).mkString, 16)
      }
      val record = sectors.zipWithIndex.map { case (sector, index) =>
        sector << (index * 256)
      }.reduce(_ | _)

      dut.io.boundaryPublication.bits.ownerRequestIndex.poke(5.U)
      dut.io.boundaryPublication.bits.boundaryFacts.pdsAddress.poke("h60".U)
      dut.io.boundaryPublication.bits.boundaryFacts.pdsSectorValid.poke("b000111".U)
      dut.io.boundaryPublication.bits.boundaryFacts.byteMask.poke(
        ((BigInt(1) << 96) - 1).U)
      dut.io.boundaryPublication.bits.boundaryFacts.data.poke(record.U)
      dut.io.boundaryPublication.valid.poke(true.B)
      dut.io.boundaryPublication.ready.expect(true.B)
      dut.clock.step()
      dut.io.boundaryPublication.valid.poke(false.B)

      val blocks = Seq(BigInt(0), BigInt("80", 16), BigInt("80", 16))
      val fragments = Seq(8, 1, 2)
      for (sector <- 0 until 3) {
        var cycles = 0
        while (!dut.io.globalRequest.valid.peek().litToBoolean && cycles < 10) {
          dut.clock.step()
          cycles += 1
        }
        dut.io.globalRequest.valid.expect(true.B)
        dut.io.globalRequest.bits.blockAddress.expect(blocks(sector).U)
        dut.io.globalRequest.bits.fragmentValid.expect(fragments(sector).U)
        dut.io.globalRequest.bits.destinationIndex.expect(sector.U)
        dut.io.globalRequest.bits.ownerRequestIndex.expect(5.U)
        dut.io.globalRequest.ready.poke(true.B)
        dut.clock.step()
        dut.io.globalRequest.ready.poke(false.B)

        dut.io.globalResponse.bits.accessFault.poke(false.B)
        dut.io.globalResponse.bits.isWriteAck.poke(true.B)
        dut.io.globalResponse.bits.fragmentValid.poke(fragments(sector).U)
        dut.io.globalResponse.bits.destinationKind.poke(RtMemDestinationKind.Boundary)
        dut.io.globalResponse.bits.ownerRequestIndex.poke(5.U)
        dut.io.globalResponse.bits.destinationIndex.poke(sector.U)
        dut.io.globalResponse.valid.poke(true.B)
        dut.io.globalResponse.ready.expect(true.B)
        dut.clock.step()
        dut.io.globalResponse.valid.poke(false.B)
        dut.io.boundaryAck.valid.expect(true.B)
        dut.io.boundaryAck.bits.ownerRequestIndex.expect(5.U)
        dut.io.boundaryAck.bits.sectorMask.expect((1 << sector).U)
        dut.io.boundaryAck.ready.poke(true.B)
        dut.clock.step()
        dut.io.boundaryAck.ready.poke(false.B)
      }
      dut.io.protocolFault.valid.expect(false.B)
    }
  }

  "private and boundary queues are independent" in {
    test(new RtPublicationEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.io.privateRequest.ready.poke(false.B)
      dut.io.globalRequest.ready.poke(true.B)
      dut.io.privatePublication.bits.ownerRequestIndex.poke(1.U)
      dut.io.privatePublication.bits.privateSlotAddress.poke("h1000".U)
      dut.io.privatePublication.bits.privateDelta.fragmentValid.poke(1.U)
      dut.io.privatePublication.valid.poke(true.B)
      dut.io.boundaryPublication.bits.ownerRequestIndex.poke(2.U)
      dut.io.boundaryPublication.bits.boundaryFacts.pdsAddress.poke("h2000".U)
      dut.io.boundaryPublication.bits.boundaryFacts.pdsSectorValid.poke(1.U)
      dut.io.boundaryPublication.valid.poke(true.B)
      dut.io.privatePublication.ready.expect(true.B)
      dut.io.boundaryPublication.ready.expect(true.B)
      dut.clock.step()
      dut.io.privatePublication.valid.poke(false.B)
      dut.io.boundaryPublication.valid.poke(false.B)
      dut.clock.step()
      dut.io.privateRequest.valid.expect(true.B)
      dut.io.globalRequest.valid.expect(true.B)
    }
  }

  "private publication preserves the owner and exact fragment mask through ACK" in {
    test(new RtPublicationEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.io.privatePublication.bits.ownerRequestIndex.poke(3.U)
      dut.io.privatePublication.bits.privateSlotAddress.poke("h1180".U)
      dut.io.privatePublication.bits.privateDelta.fragmentValid.poke("b0101".U)
      dut.io.privatePublication.bits.privateDelta.byteMask.poke(
        ((BigInt(1) << 32) - 1).U)
      dut.io.privatePublication.bits.privateDelta.data.poke(
        BigInt("0123456789abcdef", 16).U)
      dut.io.privatePublication.valid.poke(true.B)
      dut.io.privatePublication.ready.expect(true.B)
      dut.clock.step()
      dut.io.privatePublication.valid.poke(false.B)

      var cycles = 0
      while (!dut.io.privateRequest.valid.peek().litToBoolean && cycles < 8) {
        dut.clock.step()
        cycles += 1
      }
      dut.io.privateRequest.valid.expect(true.B)
      dut.io.privateRequest.bits.blockAddress.expect("h1180".U)
      dut.io.privateRequest.bits.isWrite.expect(true.B)
      dut.io.privateRequest.bits.fragmentValid.expect("b0101".U)
      dut.io.privateRequest.bits.destinationKind.expect(RtMemDestinationKind.PrivateCommit)
      dut.io.privateRequest.bits.ownerRequestIndex.expect(3.U)
      dut.clock.step()

      dut.io.privateResponse.bits.accessFault.poke(false.B)
      dut.io.privateResponse.bits.isWriteAck.poke(true.B)
      dut.io.privateResponse.bits.fragmentValid.poke("b0101".U)
      dut.io.privateResponse.bits.destinationKind.poke(RtMemDestinationKind.PrivateCommit)
      dut.io.privateResponse.bits.ownerRequestIndex.poke(3.U)
      dut.io.privateResponse.bits.destinationIndex.poke(0.U)
      dut.io.privateResponse.valid.poke(true.B)
      dut.io.privateResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.privateResponse.valid.poke(false.B)

      dut.io.privateAck.valid.expect(true.B)
      dut.io.privateAck.bits.ownerRequestIndex.expect(3.U)
      dut.io.privateAck.bits.fragmentMask.expect("b0101".U)
      dut.io.protocolFault.valid.expect(false.B)
    }
  }

  "a mismatched memory ACK raises protocol fault and never acknowledges the owner" in {
    test(new RtPublicationEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.io.protocolFault.ready.poke(false.B)
      dut.io.privatePublication.bits.ownerRequestIndex.poke(4.U)
      dut.io.privatePublication.bits.privateSlotAddress.poke("h1200".U)
      dut.io.privatePublication.bits.privateDelta.fragmentValid.poke("b0010".U)
      dut.io.privatePublication.bits.privateDelta.byteMask.poke(0.U)
      dut.io.privatePublication.bits.privateDelta.data.poke(0.U)
      dut.io.privatePublication.valid.poke(true.B)
      dut.clock.step()
      dut.io.privatePublication.valid.poke(false.B)

      var cycles = 0
      while (!dut.io.privateRequest.valid.peek().litToBoolean && cycles < 8) {
        dut.clock.step()
        cycles += 1
      }
      dut.io.privateRequest.valid.expect(true.B)
      dut.clock.step()

      dut.io.privateResponse.bits.accessFault.poke(false.B)
      dut.io.privateResponse.bits.isWriteAck.poke(true.B)
      dut.io.privateResponse.bits.fragmentValid.poke("b0010".U)
      dut.io.privateResponse.bits.destinationKind.poke(RtMemDestinationKind.PrivateCommit)
      dut.io.privateResponse.bits.ownerRequestIndex.poke(5.U) // wrong owner
      dut.io.privateResponse.bits.destinationIndex.poke(0.U)
      dut.io.privateResponse.valid.poke(true.B)
      dut.io.privateResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.privateResponse.valid.poke(false.B)

      dut.io.privateAck.valid.expect(false.B)
      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.cause.expect("h08".U)
      dut.clock.step(2)
      dut.io.protocolFault.valid.expect(true.B)
    }
  }
}
