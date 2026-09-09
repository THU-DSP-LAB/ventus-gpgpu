package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline._
import rtcore._
import top.parameters._

object RtMemoryTestInputs {
  def zero(value: Data): Unit = value match {
    case b: Bool => b.poke(false.B)
    case u: UInt => u.poke(0.U)
    case v: Vec[_] => v.foreach(zero)
    case r: Record => r.elements.values.foreach(zero)
    case other => throw new IllegalArgumentException(other.toString)
  }
}

class RtUnifiedMemoryPortTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtMemoryUnitParams(
    RtCoreParams(requestEntryCount = 8, warpCount = 2),
    outstandingEntryCount = 4, destinationIndexBits = 3)

  "simultaneous Shared and Global returns retain unified IDs and roles under backpressure" in {
    test(new RtCurrentVentusMemoryPort(params)) { dut =>
      import RtMemoryTestInputs.zero
      dut.io.logicalRequest.valid.poke(false.B)
      zero(dut.io.logicalRequest.bits)
      dut.io.logicalResponse.ready.poke(false.B)
      dut.io.protocolFault.ready.poke(false.B)
      dut.io.sharedNormalRequest.valid.poke(false.B)
      dut.io.globalNormalRequest.valid.poke(false.B)
      zero(dut.io.sharedNormalRequest.bits)
      zero(dut.io.globalNormalRequest.bits)
      dut.io.sharedNormalResponse.ready.poke(true.B)
      dut.io.globalNormalResponse.ready.poke(true.B)
      dut.io.sharedRequest.ready.poke(false.B)
      dut.io.globalRequest.ready.poke(false.B)
      dut.io.sharedResponse.valid.poke(false.B)
      dut.io.globalResponse.valid.poke(false.B)
      zero(dut.io.sharedResponse.bits)
      zero(dut.io.globalResponse.bits)
      dut.clock.step()
      val tags = scala.collection.mutable.ArrayBuffer.empty[BigInt]
      for (i <- 0 until 4) {
        dut.io.logicalRequest.bits.accessKind.poke((i % 2).U)
        dut.io.logicalRequest.bits.operandRole.poke((if (i < 2) RtMemOperandRole.RayState else RtMemOperandRole.Scene))
        dut.io.logicalRequest.bits.ownerRequestIndex.poke(i.U)
        dut.io.logicalRequest.bits.destinationKind.poke(RtMemDestinationKind.Operand)
        dut.io.logicalRequest.bits.destinationIndex.poke(i.U)
        dut.io.logicalRequest.bits.blockAddress.poke((0x1000 + i * 128).U)
        dut.io.logicalRequest.bits.fragmentValid.poke((1 << i).U)
        dut.io.logicalRequest.valid.poke(true.B)
        dut.io.logicalRequest.ready.expect(true.B)
        dut.clock.step()
        dut.io.logicalRequest.valid.poke(false.B)
        if (i % 2 == 0) {
          dut.io.sharedRequest.valid.expect(true.B)
          dut.io.globalRequest.valid.expect(false.B)
          tags += dut.io.sharedRequest.bits.instrId.peek().litValue
          dut.io.sharedRequest.ready.poke(true.B)
        } else {
          dut.io.globalRequest.valid.expect(true.B)
          dut.io.sharedRequest.valid.expect(false.B)
          tags += dut.io.globalRequest.bits.instrId.peek().litValue
          dut.io.globalRequest.ready.poke(true.B)
        }
        dut.clock.step()
        dut.io.sharedRequest.ready.poke(false.B)
        dut.io.globalRequest.ready.poke(false.B)
      }
      assert(tags.distinct.size == 4)
      assert(tags.forall(_ >= (BigInt(1) << memory_requester_local_id_bits)))
      dut.io.outstandingMask.expect(15.U)

      def drivePair(a: Int, b: Int): Unit = {
        dut.io.sharedResponse.bits.instrId.poke(tags(a).U)
        dut.io.globalResponse.bits.instrId.poke(tags(b).U)
        dut.io.sharedResponse.bits.activeMask(0).poke(true.B)
        dut.io.globalResponse.bits.activeMask(0).poke(true.B)
        dut.io.sharedResponse.bits.data(0).poke((0x100 + a).U)
        dut.io.globalResponse.bits.data(0).poke((0x100 + b).U)
        dut.io.sharedResponse.valid.poke(true.B)
        dut.io.globalResponse.valid.poke(true.B)
        dut.io.sharedResponse.ready.expect(true.B)
        dut.io.globalResponse.ready.expect(true.B)
        dut.clock.step()
        dut.io.sharedResponse.valid.poke(false.B)
        dut.io.globalResponse.valid.poke(false.B)
      }
      // Out-of-order across the unified namespace, both physical ports return.
      drivePair(2, 3)
      dut.clock.step(2)
      dut.io.logicalResponse.valid.expect(true.B)
      val heldOwner = dut.io.logicalResponse.bits.ownerRequestIndex.peek().litValue
      dut.clock.step(4)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(heldOwner.U)
      val seen = scala.collection.mutable.Set.empty[Int]
      def drain(count: Int): Unit = {
        dut.io.logicalResponse.ready.poke(true.B)
        var cycles = 0
        while (seen.size < count && cycles < 20) {
          if (dut.io.logicalResponse.valid.peek().litToBoolean) {
            val owner = dut.io.logicalResponse.bits.ownerRequestIndex.peek().litValue.toInt
            assert(!seen(owner))
            seen += owner
            dut.io.logicalResponse.bits.destinationIndex.expect(owner.U)
            dut.io.logicalResponse.bits.operandRole.expect(
              if (owner < 2) RtMemOperandRole.RayState else RtMemOperandRole.Scene)
            dut.io.logicalResponse.bits.data.expect((0x100 + owner).U)
            dut.io.logicalResponse.bits.fragmentValid.expect((1 << owner).U)
          }
          dut.io.protocolFault.valid.expect(false.B)
          dut.io.sharedNormalResponse.valid.expect(false.B)
          dut.io.globalNormalResponse.valid.expect(false.B)
          dut.clock.step()
          cycles += 1
        }
        assert(seen.size == count)
        dut.io.logicalResponse.ready.poke(false.B)
      }
      drain(2)
      drivePair(0, 1)
      drain(4)
      dut.io.outstandingMask.expect(0.U)
    }
  }
}
