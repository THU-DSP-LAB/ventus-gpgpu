/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtMemoryUnitTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtMemoryUnitParams(
    RtCoreParams(requestEntryCount = 8, warpCount = 2, laneCount = 8,
      issueLanesPerBeat = 4, bankCount = 4, boundaryEntryCount = 2,
      forwardSlotCount = 2),
    outstandingEntryCount = 4,
    destinationIndexBits = 3
  )

  private def initialize(dut: RtMemoryUnit): Unit = {
    dut.io.logicalRequest.valid.poke(false.B)
    dut.io.logicalRequest.bits.accessKind.poke(RtMemAccessKind.Shared)
    dut.io.logicalRequest.bits.operandRole.poke(RtMemOperandRole.RayState)
    dut.io.logicalRequest.bits.blockAddress.poke(0.U)
    dut.io.logicalRequest.bits.isWrite.poke(false.B)
    dut.io.logicalRequest.bits.data.poke(0.U)
    dut.io.logicalRequest.bits.byteMask.poke(0.U)
    dut.io.logicalRequest.bits.fragmentValid.poke(0.U)
    dut.io.logicalRequest.bits.destinationKind.poke(0.U)
    dut.io.logicalRequest.bits.ownerRequestIndex.poke(0.U)
    dut.io.logicalRequest.bits.destinationIndex.poke(0.U)
    dut.io.backendRequest.ready.poke(false.B)
    dut.io.backendResponse.valid.poke(false.B)
    dut.io.backendResponse.bits.localTransactionId.poke(0.U)
    dut.io.backendResponse.bits.data.poke(0.U)
    dut.io.backendResponse.bits.accessFault.poke(false.B)
    dut.io.logicalResponse.ready.poke(false.B)
    dut.io.protocolFault.ready.poke(false.B)
  }

  private def enqueue(
    dut: RtMemoryUnit,
    address: Int,
    owner: Int,
    destination: Int,
    fragments: Int
  ): BigInt = {
    dut.io.logicalRequest.bits.accessKind.poke(RtMemAccessKind.Shared)
    dut.io.logicalRequest.bits.operandRole.poke(RtMemOperandRole.RayState)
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
    val transactionId = dut.io.backendRequest.bits.localTransactionId.peek().litValue
    dut.io.backendRequest.valid.expect(true.B)
    transactionId
  }

  private def acceptPhysical(dut: RtMemoryUnit): Unit = {
    dut.io.backendRequest.ready.poke(true.B)
    dut.clock.step()
    dut.io.backendRequest.ready.poke(false.B)
  }

  "owner and destination facts survive physical backpressure and out-of-order responses" in {
    test(new RtMemoryUnit(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      val firstId = enqueue(dut, address = 0x1000, owner = 3, destination = 5, fragments = 0x5)
      dut.clock.step(2)
      dut.io.backendRequest.valid.expect(true.B)
      dut.io.backendRequest.bits.localTransactionId.expect(firstId.U)
      dut.io.backendRequest.bits.blockAddress.expect("h1000".U)
      acceptPhysical(dut)

      val secondId = enqueue(dut, address = 0x1080, owner = 6, destination = 2, fragments = 0xa)
      assert(firstId != secondId)
      acceptPhysical(dut)

      dut.io.backendResponse.bits.localTransactionId.poke(secondId.U)
      dut.io.backendResponse.bits.data.poke("h1234".U)
      dut.io.backendResponse.bits.accessFault.poke(false.B)
      dut.io.backendResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)

      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(6.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(2.U)
      dut.io.logicalResponse.bits.fragmentValid.expect("ha".U)
      dut.clock.step(2)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(6.U)
      dut.io.logicalResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.logicalResponse.ready.poke(false.B)

      dut.io.backendResponse.bits.localTransactionId.poke(firstId.U)
      dut.io.backendResponse.bits.data.poke("h5678".U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(3.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(5.U)
    }
  }

  "unknown and duplicate completed physical responses fail closed" in {
    test(new RtMemoryUnit(params)) { dut =>
      initialize(dut)
      dut.clock.step()
      dut.io.backendResponse.bits.localTransactionId.poke(2.U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.io.backendResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)

      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.localTransactionId.expect(2.U)
      dut.io.protocolFault.bits.cause.expect("h07".U)
      dut.io.logicalResponse.valid.expect(false.B)
      dut.io.outstandingMask.expect(0.U)

      dut.io.protocolFault.ready.poke(true.B)
      dut.clock.step()
      dut.io.protocolFault.ready.poke(false.B)
      val completedId = enqueue(dut, 0x1000, 3, 1, 1)
      acceptPhysical(dut)
      dut.io.backendResponse.bits.localTransactionId.poke(completedId.U)
      dut.io.backendResponse.bits.data.poke("h55aa".U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.logicalResponse.ready.poke(false.B)
      dut.io.outstandingMask.expect(0.U)

      // The table entry was retired. Replaying the same physical completion
      // must not recreate a logical owner response.
      dut.io.backendResponse.bits.localTransactionId.poke(completedId.U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)
      dut.io.protocolFault.valid.expect(true.B)
      dut.io.protocolFault.bits.localTransactionId.expect(completedId.U)
      dut.io.logicalResponse.valid.expect(false.B)
      dut.io.outstandingMask.expect(0.U)
    }
  }

  "a retired transaction locator is rebound to the new logical owner" in {
    test(new RtMemoryUnit(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      val firstId = enqueue(dut, 0x1000, owner = 3, destination = 1, fragments = 1)
      acceptPhysical(dut)
      dut.io.backendResponse.bits.localTransactionId.poke(firstId.U)
      dut.io.backendResponse.bits.data.poke("h1111".U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(3.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(1.U)
      dut.io.logicalResponse.bits.data.expect("h1111".U)
      dut.io.logicalResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.logicalResponse.ready.poke(false.B)
      dut.io.outstandingMask.expect(0.U)

      val secondId = enqueue(dut, 0x1080, owner = 6, destination = 2, fragments = 2)
      assert(secondId == firstId)
      acceptPhysical(dut)
      dut.io.backendResponse.bits.localTransactionId.poke(secondId.U)
      dut.io.backendResponse.bits.data.poke("h2222".U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(6.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(2.U)
      dut.io.logicalResponse.bits.data.expect("h2222".U)
      dut.io.logicalResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.logicalResponse.ready.poke(false.B)
      dut.io.outstandingMask.expect(0.U)

      println("RT_SEMANTIC_REUSE {\"schema\":\"ventus_native_reuse_v1\"," +
        "\"case\":\"memory_transaction_quiescent_reuse\"," +
        "\"transaction_locator_reused\":true,\"old_owner\":3," +
        "\"new_owner\":6,\"new_response_routed_to_new_owner\":true," +
        "\"outstanding_final\":0}")
    }
  }

  "a quiescent locator may be rebound while the retired logical response is held" in {
    test(new RtMemoryUnit(params)) { dut =>
      initialize(dut)
      dut.clock.step()

      val firstId = enqueue(dut, 0x1000, owner = 3, destination = 1, fragments = 1)
      acceptPhysical(dut)

      // The backend handshake ends the physical transaction lifetime.  The
      // logical response keeps an owned copy of all routing metadata while its
      // consumer applies backpressure, so the locator is already quiescent.
      dut.io.backendResponse.bits.localTransactionId.poke(firstId.U)
      dut.io.backendResponse.bits.data.poke("h1111".U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.io.backendResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)
      dut.io.outstandingMask.expect(0.U)
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(3.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(1.U)
      dut.io.logicalResponse.bits.data.expect("h1111".U)

      // Reassign the now-free physical locator before the old logical response
      // is consumed.  The held response must remain attributed to the old
      // owner, independently of the new table contents.
      val secondId = enqueue(dut, 0x1080, owner = 6, destination = 2, fragments = 2)
      assert(secondId == firstId)
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(3.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(1.U)
      dut.io.logicalResponse.bits.data.expect("h1111".U)
      acceptPhysical(dut)
      dut.io.outstandingMask.expect(1.U)

      // A response for the new lifetime cannot overwrite the old response.
      // When the old response is finally accepted, the two Decoupled channels
      // may transfer in the same cycle and the holding atomically changes owner.
      dut.io.backendResponse.bits.localTransactionId.poke(secondId.U)
      dut.io.backendResponse.bits.data.poke("h2222".U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.io.backendResponse.ready.expect(false.B)
      dut.clock.step(2)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(3.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(1.U)
      dut.io.logicalResponse.bits.data.expect("h1111".U)
      dut.io.outstandingMask.expect(1.U)

      dut.io.logicalResponse.ready.poke(true.B)
      dut.io.backendResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)
      dut.io.logicalResponse.ready.poke(false.B)
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(6.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(2.U)
      dut.io.logicalResponse.bits.data.expect("h2222".U)
      dut.io.outstandingMask.expect(0.U)

      dut.io.logicalResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.logicalResponse.ready.poke(false.B)
      dut.io.logicalResponse.valid.expect(false.B)

      println("RT_QUIESCENT_REUSE_PROOF {\"schema\":\"ventus_quiescent_reuse_v1\"," +
        "\"case\":\"memory_transaction_same_id_rebind_under_response_backpressure\"," +
        "\"backend_handshake_retired_old_lifetime\":true," +
        "\"same_id_rebound_after_retire\":true," +
        "\"old_response_holding_stable\":true," +
        "\"new_response_blocked_until_old_consume\":true," +
        "\"new_response_routed_to_new_owner\":true," +
        "\"outstanding_final\":0,\"protocol_closed\":true}")
    }
  }

  "one holding accepts consecutive packets and retains only metadata until reordered returns" in {
    test(new RtMemoryUnit(params)) { dut =>
      initialize(dut)
      dut.io.backendRequest.ready.poke(true.B)
      dut.io.logicalRequest.valid.poke(true.B)
      val ids = scala.collection.mutable.ArrayBuffer.empty[BigInt]
      for (i <- 0 until 4) {
        dut.io.logicalRequest.bits.accessKind.poke((i % 2).U)
        // A RayState may be placed in Global without changing its return role.
        dut.io.logicalRequest.bits.operandRole.poke(RtMemOperandRole.RayState)
        dut.io.logicalRequest.bits.blockAddress.poke((0x1000 + i * 128).U)
        dut.io.logicalRequest.bits.ownerRequestIndex.poke(i.U)
        dut.io.logicalRequest.bits.destinationIndex.poke(i.U)
        dut.io.logicalRequest.bits.fragmentValid.poke((1 << i).U)
        dut.io.logicalRequest.bits.isWrite.poke((i % 2 == 1).B)
        dut.io.logicalRequest.bits.data.poke((BigInt(i + 1) << 900).U)
        dut.io.logicalRequest.ready.expect(true.B)
        if (i > 0) {
          dut.io.backendRequest.valid.expect(true.B)
          dut.io.backendRequest.bits.blockAddress.expect((0x1000 + (i - 1) * 128).U)
          dut.io.backendRequest.bits.data.expect((BigInt(i) << 900).U)
          dut.io.backendRequest.bits.accessKind.expect(((i - 1) % 2).U)
          ids += dut.io.backendRequest.bits.localTransactionId.peek().litValue
        }
        dut.clock.step()
      }
      dut.io.logicalRequest.ready.expect(false.B) // metadata table full, not payload holding
      ids += dut.io.backendRequest.bits.localTransactionId.peek().litValue
      assert(ids.distinct.size == 4)
      dut.io.logicalRequest.valid.poke(false.B)
      dut.clock.step()
      dut.io.backendRequest.valid.expect(false.B)
      dut.io.outstandingMask.expect(15.U)
      for (i <- Seq(3, 1, 2, 0)) {
        dut.io.backendResponse.bits.localTransactionId.poke(ids(i).U)
        dut.io.backendResponse.bits.data.poke((0x8000 + i).U)
        dut.io.backendResponse.valid.poke(true.B)
        dut.io.backendResponse.ready.expect(true.B)
        dut.clock.step()
        dut.io.backendResponse.valid.poke(false.B)
        dut.io.logicalResponse.valid.expect(true.B)
        dut.io.logicalResponse.bits.ownerRequestIndex.expect(i.U)
        dut.io.logicalResponse.bits.operandRole.expect(RtMemOperandRole.RayState)
        dut.io.logicalResponse.bits.fragmentValid.expect((1 << i).U)
        dut.io.logicalResponse.bits.isWriteAck.expect((i % 2 == 1).B)
        dut.clock.step(2)
        dut.io.logicalResponse.bits.data.expect((0x8000 + i).U)
        dut.io.logicalResponse.ready.poke(true.B)
        dut.clock.step()
        dut.io.logicalResponse.ready.poke(false.B)
      }
      dut.io.outstandingMask.expect(0.U)
    }
  }

  "a response cannot retire an allocated packet before backend acceptance" in {
    test(new RtMemoryUnit(params)) { dut =>
      initialize(dut)
      val id = enqueue(dut, 0x1000, 2, 1, 1)
      dut.io.backendResponse.bits.localTransactionId.poke(id.U)
      dut.io.backendResponse.valid.poke(true.B)
      dut.clock.step()
      dut.io.backendResponse.valid.poke(false.B)
      dut.io.logicalResponse.valid.expect(false.B)
      dut.io.protocolFault.valid.expect(true.B)
      dut.io.outstandingMask.expect(1.U)
    }
  }

  "all four-way response orders preserve destination identity and ACK role" in {
    test(new RtMemoryUnit(params)) { dut =>
      initialize(dut)
      dut.clock.step()
      val destinationKinds = Seq(
        RtMemDestinationKind.Operand,
        RtMemDestinationKind.PrivateCommit,
        RtMemDestinationKind.Boundary,
        RtMemDestinationKind.Resume)
      val operandRoles = Seq(
        RtMemOperandRole.Scene,
        RtMemOperandRole.RayState,
        RtMemOperandRole.Auxiliary,
        RtMemOperandRole.ResumeS3)
      val writeKinds = Set(1, 2)
      var permutations = 0

      for (order <- (0 until 4).permutations) {
        val transactionIds = collection.mutable.ArrayBuffer.empty[BigInt]
        dut.io.backendRequest.ready.poke(true.B)
        dut.io.logicalRequest.valid.poke(true.B)
        for (index <- 0 until 4) {
          dut.io.logicalRequest.bits.accessKind.poke((index & 1).U)
          dut.io.logicalRequest.bits.operandRole.poke(operandRoles(index))
          dut.io.logicalRequest.bits.blockAddress.poke((0x2000 + index * 128).U)
          dut.io.logicalRequest.bits.isWrite.poke(writeKinds(index).B)
          dut.io.logicalRequest.bits.data.poke((0x100 + index).U)
          dut.io.logicalRequest.bits.byteMask.poke((BigInt(1) << index).U)
          dut.io.logicalRequest.bits.fragmentValid.poke((1 << index).U)
          dut.io.logicalRequest.bits.destinationKind.poke(destinationKinds(index))
          dut.io.logicalRequest.bits.ownerRequestIndex.poke((index + 1).U)
          dut.io.logicalRequest.bits.destinationIndex.poke(index.U)
          dut.io.logicalRequest.ready.expect(true.B)
          if (index > 0) {
            dut.io.backendRequest.valid.expect(true.B)
            transactionIds +=
              dut.io.backendRequest.bits.localTransactionId.peek().litValue
          }
          dut.clock.step()
        }
        transactionIds +=
          dut.io.backendRequest.bits.localTransactionId.peek().litValue
        dut.io.logicalRequest.valid.poke(false.B)
        dut.clock.step()
        dut.io.backendRequest.ready.poke(false.B)
        assert(transactionIds.distinct.size == 4)
        dut.io.outstandingMask.expect(15.U)

        for (index <- order) {
          dut.io.backendResponse.bits.localTransactionId.poke(transactionIds(index).U)
          dut.io.backendResponse.bits.data.poke((0x8000 + permutations * 4 + index).U)
          dut.io.backendResponse.bits.accessFault.poke(false.B)
          dut.io.backendResponse.valid.poke(true.B)
          dut.io.backendResponse.ready.expect(true.B)
          dut.clock.step()
          dut.io.backendResponse.valid.poke(false.B)
          dut.io.logicalResponse.valid.expect(true.B)
          dut.io.logicalResponse.bits.ownerRequestIndex.expect((index + 1).U)
          dut.io.logicalResponse.bits.destinationIndex.expect(index.U)
          dut.io.logicalResponse.bits.destinationKind.expect(destinationKinds(index))
          dut.io.logicalResponse.bits.operandRole.expect(operandRoles(index))
          dut.io.logicalResponse.bits.fragmentValid.expect((1 << index).U)
          dut.io.logicalResponse.bits.isWriteAck.expect(writeKinds(index).B)
          dut.io.logicalResponse.bits.data.expect(
            (0x8000 + permutations * 4 + index).U)
          dut.io.logicalResponse.ready.poke(true.B)
          dut.clock.step()
          dut.io.logicalResponse.ready.poke(false.B)
        }
        dut.io.outstandingMask.expect(0.U)
        dut.io.protocolFault.valid.expect(false.B)
        permutations += 1
      }
      assert(permutations == 24)
      println("RT_FOUNDATION_ACK_ORDER {\"schema\":\"ventus_foundation_ack_order_v1\"," +
        "\"outstanding_domain\":4,\"response_permutations\":24," +
        "\"destination_kinds\":4,\"private_ack_identity\":true," +
        "\"boundary_ack_identity\":true,\"resume_identity\":true," +
        "\"operand_identity\":true,\"final_outstanding\":0}")
    }
  }
}
