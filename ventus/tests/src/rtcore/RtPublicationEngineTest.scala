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
    dut.io.memoryRequest.ready.poke(true.B)
    dut.io.memoryResponse.valid.poke(false.B)
    dut.io.privateAck.ready.poke(true.B)
    dut.io.boundaryAck.ready.poke(false.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  "a boundary wide entry transfers to the queue before its three sector ACKs" in {
    test(new RtPublicationEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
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
        while (!dut.io.memoryRequest.valid.peek().litToBoolean && cycles < 10) {
          dut.clock.step()
          cycles += 1
        }
        dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(1.U)
        dut.io.memoryRequest.bits.blockAddress.expect(blocks(sector).U)
        dut.io.memoryRequest.bits.fragmentValid.expect(fragments(sector).U)
        dut.io.memoryRequest.bits.destinationIndex.expect(sector.U)
        dut.io.memoryRequest.bits.ownerRequestIndex.expect(5.U)
        dut.io.memoryRequest.ready.poke(true.B)
        dut.clock.step()
        dut.io.memoryRequest.ready.poke(false.B)

        dut.io.memoryResponse.bits.accessFault.poke(false.B)
        dut.io.memoryResponse.bits.isWriteAck.poke(true.B)
        dut.io.memoryResponse.bits.fragmentValid.poke(fragments(sector).U)
        dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Boundary)
        dut.io.memoryResponse.bits.ownerRequestIndex.poke(5.U)
        dut.io.memoryResponse.bits.destinationIndex.poke(sector.U)
        dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.Scene)
      dut.io.memoryResponse.valid.poke(true.B)
        dut.io.memoryResponse.ready.expect(true.B)
        dut.clock.step()
        dut.io.memoryResponse.valid.poke(false.B)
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

  "private and boundary inputs enqueue independently and share one fair request stream" in {
    test(new RtPublicationEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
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
      val seen = scala.collection.mutable.Set.empty[BigInt]
      dut.io.memoryRequest.ready.poke(true.B)
      for (_ <- 0 until 4) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          seen += dut.io.memoryRequest.bits.ownerRequestIndex.peek().litValue
        }
        dut.clock.step()
      }
      assert(seen == Set(BigInt(1), BigInt(2)))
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
      while (!dut.io.memoryRequest.valid.peek().litToBoolean && cycles < 8) {
        dut.clock.step()
        cycles += 1
      }
      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(0.U)
      dut.io.memoryRequest.bits.blockAddress.expect("h1180".U)
      dut.io.memoryRequest.bits.isWrite.expect(true.B)
      dut.io.memoryRequest.bits.fragmentValid.expect("b0101".U)
      dut.io.memoryRequest.bits.destinationKind.expect(RtMemDestinationKind.PrivateCommit)
      dut.io.memoryRequest.bits.ownerRequestIndex.expect(3.U)
      dut.clock.step()

      dut.io.memoryResponse.bits.accessFault.poke(false.B)
      dut.io.memoryResponse.bits.isWriteAck.poke(true.B)
      dut.io.memoryResponse.bits.fragmentValid.poke("b0101".U)
      dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.PrivateCommit)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(3.U)
      dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.memoryResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)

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
      while (!dut.io.memoryRequest.valid.peek().litToBoolean && cycles < 8) {
        dut.clock.step()
        cycles += 1
      }
      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(0.U)
      dut.clock.step()

      dut.io.memoryResponse.bits.accessFault.poke(false.B)
      dut.io.memoryResponse.bits.isWriteAck.poke(true.B)
      dut.io.memoryResponse.bits.fragmentValid.poke("b0010".U)
      dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.PrivateCommit)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(5.U) // wrong owner
      dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.memoryResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)

      dut.io.privateAck.valid.expect(false.B)
      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.cause.expect("h08".U)
      dut.clock.step(2)
      dut.io.protocolFault.valid.expect(true.B)
    }
  }
}
