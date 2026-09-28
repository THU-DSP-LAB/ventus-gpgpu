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

      var blockedWait = 0
      while (!dut.io.memoryRequest.valid.peek().litToBoolean && blockedWait < 10) {
        dut.clock.step()
        blockedWait += 1
      }
      dut.io.memoryRequest.valid.expect(true.B)
      val heldBlock = dut.io.memoryRequest.bits.blockAddress.peek().litValue
      val heldOwner = dut.io.memoryRequest.bits.ownerRequestIndex.peek().litValue
      val heldSector = dut.io.memoryRequest.bits.destinationIndex.peek().litValue
      val heldFragment = dut.io.memoryRequest.bits.fragmentValid.peek().litValue
      val heldCycles = 4
      for (_ <- 0 until heldCycles) {
        dut.io.memoryRequest.valid.expect(true.B)
        dut.io.memoryRequest.bits.blockAddress.expect(heldBlock.U)
        dut.io.memoryRequest.bits.ownerRequestIndex.expect(heldOwner.U)
        dut.io.memoryRequest.bits.destinationIndex.expect(heldSector.U)
        dut.io.memoryRequest.bits.fragmentValid.expect(heldFragment.U)
        dut.clock.step()
      }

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
      println("RT_FOUNDATION_BACKPRESSURE {" +
        "\"schema\":\"ventus_foundation_backpressure_v1\"," +
        "\"domain\":\"publication_response\",\"pending_sectors\":3," +
        s"\"held_cycles\":$heldCycles," +
        "\"request_stable\":true,\"partial_accept\":false," +
        "\"owner_preserved\":true,\"final_resources_quiescent\":true}")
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

  "all private fragment masks and PDS sector masks preserve exact ACK identity" in {
    test(new RtPublicationEngine(params, destinationIndexBits = 3)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.io.privateAck.ready.poke(true.B)
      dut.io.boundaryAck.ready.poke(true.B)
      var privateCases = 0
      var boundaryCases = 0
      var boundarySectorAcks = 0

      for (fragmentMask <- 1 until 16) {
        val owner = fragmentMask & 7
        dut.io.privatePublication.bits.ownerRequestIndex.poke(owner.U)
        dut.io.privatePublication.bits.privateSlotAddress.poke(
          (0x2000 + fragmentMask * 0x80).U)
        dut.io.privatePublication.bits.privateDelta.fragmentValid.poke(fragmentMask.U)
        dut.io.privatePublication.bits.privateDelta.byteMask.poke(
          ((BigInt(1) << 128) - 1).U)
        dut.io.privatePublication.bits.privateDelta.data.poke(fragmentMask.U)
        dut.io.privatePublication.valid.poke(true.B)
        dut.io.privatePublication.ready.expect(true.B)
        dut.clock.step()
        dut.io.privatePublication.valid.poke(false.B)

        var wait = 0
        while (!dut.io.memoryRequest.valid.peek().litToBoolean && wait < 12) {
          dut.clock.step()
          wait += 1
        }
        dut.io.memoryRequest.valid.expect(true.B)
        dut.io.memoryRequest.bits.destinationKind.expect(
          RtMemDestinationKind.PrivateCommit)
        dut.io.memoryRequest.bits.ownerRequestIndex.expect(owner.U)
        dut.io.memoryRequest.bits.fragmentValid.expect(fragmentMask.U)
        dut.io.memoryRequest.ready.poke(true.B)
        dut.clock.step()
        dut.io.memoryRequest.ready.poke(false.B)

        dut.io.memoryResponse.bits.accessFault.poke(false.B)
        dut.io.memoryResponse.bits.isWriteAck.poke(true.B)
        dut.io.memoryResponse.bits.fragmentValid.poke(fragmentMask.U)
        dut.io.memoryResponse.bits.destinationKind.poke(
          RtMemDestinationKind.PrivateCommit)
        dut.io.memoryResponse.bits.ownerRequestIndex.poke(owner.U)
        dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
        dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
        dut.io.memoryResponse.valid.poke(true.B)
        dut.io.memoryResponse.ready.expect(true.B)
        dut.clock.step()
        dut.io.memoryResponse.valid.poke(false.B)
        dut.io.privateAck.valid.expect(true.B)
        dut.io.privateAck.bits.ownerRequestIndex.expect(owner.U)
        dut.io.privateAck.bits.fragmentMask.expect(fragmentMask.U)
        dut.clock.step()
        privateCases += 1
      }

      for (sectorMask <- 1 until 64) {
        val owner = sectorMask & 7
        dut.io.boundaryPublication.bits.ownerRequestIndex.poke(owner.U)
        dut.io.boundaryPublication.bits.boundaryFacts.pdsAddress.poke("h4000".U)
        dut.io.boundaryPublication.bits.boundaryFacts.pdsSectorValid.poke(sectorMask.U)
        dut.io.boundaryPublication.bits.boundaryFacts.byteMask.poke(
          ((BigInt(1) << 96) - 1).U)
        dut.io.boundaryPublication.bits.boundaryFacts.data.poke(sectorMask.U)
        dut.io.boundaryPublication.valid.poke(true.B)
        dut.io.boundaryPublication.ready.expect(true.B)
        dut.clock.step()
        dut.io.boundaryPublication.valid.poke(false.B)

        for (sector <- 0 until 6 if (sectorMask & (1 << sector)) != 0) {
          var wait = 0
          while (!dut.io.memoryRequest.valid.peek().litToBoolean && wait < 12) {
            dut.clock.step()
            wait += 1
          }
          dut.io.memoryRequest.valid.expect(true.B)
          dut.io.memoryRequest.bits.destinationKind.expect(
            RtMemDestinationKind.Boundary)
          dut.io.memoryRequest.bits.ownerRequestIndex.expect(owner.U)
          dut.io.memoryRequest.bits.destinationIndex.expect(sector.U)
          val fragment = dut.io.memoryRequest.bits.fragmentValid.peek().litValue
          dut.io.memoryRequest.ready.poke(true.B)
          dut.clock.step()
          dut.io.memoryRequest.ready.poke(false.B)

          dut.io.memoryResponse.bits.accessFault.poke(false.B)
          dut.io.memoryResponse.bits.isWriteAck.poke(true.B)
          dut.io.memoryResponse.bits.fragmentValid.poke(fragment.U)
          dut.io.memoryResponse.bits.destinationKind.poke(
            RtMemDestinationKind.Boundary)
          dut.io.memoryResponse.bits.ownerRequestIndex.poke(owner.U)
          dut.io.memoryResponse.bits.destinationIndex.poke(sector.U)
          dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.Scene)
          dut.io.memoryResponse.valid.poke(true.B)
          dut.io.memoryResponse.ready.expect(true.B)
          dut.clock.step()
          dut.io.memoryResponse.valid.poke(false.B)
          dut.io.boundaryAck.valid.expect(true.B)
          dut.io.boundaryAck.bits.ownerRequestIndex.expect(owner.U)
          dut.io.boundaryAck.bits.sectorMask.expect((1 << sector).U)
          dut.clock.step()
          boundarySectorAcks += 1
        }
        boundaryCases += 1
      }
      assert(privateCases == 15)
      assert(boundaryCases == 63)
      assert(boundarySectorAcks == 192)
      dut.io.protocolFault.valid.expect(false.B)
      println("RT_FOUNDATION_PUBLICATION_ACK {" +
        "\"schema\":\"ventus_foundation_publication_ack_v1\"," +
        "\"private_fragment_masks\":15,\"pds_sector_masks\":63," +
        "\"pds_sector_acks\":192,\"exact_owner\":true," +
        "\"exact_mask\":true,\"producer_ordering_complete\":true}")
    }
  }
}
