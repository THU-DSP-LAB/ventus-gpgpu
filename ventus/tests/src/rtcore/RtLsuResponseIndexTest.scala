package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import pipeline.MSHRv2

class RtLsuResponseIndexTest extends AnyFreeSpec with ChiselScalatestTester {
  "ordinary LSU response IDs remain narrow and preserve out-of-order lane masks" in {
    test(new MSHRv2) { dut =>
      import RtMemoryTestInputs.zero
      zero(dut.io.from_addr.bits)
      zero(dut.io.from_dcache.bits)
      dut.io.from_addr.valid.poke(false.B)
      dut.io.from_dcache.valid.poke(false.B)
      dut.io.to_pipe.ready.poke(false.B)
      dut.clock.step()
      for (id <- 0 until 2) {
        dut.io.from_addr.bits.tag.warp_id.poke(id.U)
        dut.io.from_addr.bits.tag.mask(0).poke(true.B)
        dut.io.from_addr.bits.tag.unsigned.poke(true.B)
        dut.io.from_addr.bits.tag.wordOffset1H(0).poke(15.U)
        dut.io.from_addr.valid.poke(true.B)
        dut.io.from_addr.ready.expect(true.B)
        dut.io.idx_entry.expect(id.U)
        dut.clock.step()
        dut.io.from_addr.valid.poke(false.B)
      }
      for (id <- Seq(1, 0)) {
        dut.io.from_dcache.bits.instrId.poke(id.U)
        dut.io.from_dcache.bits.activeMask(0).poke(true.B)
        dut.io.from_dcache.bits.data(0).poke((0x100 + id).U)
        dut.io.from_dcache.valid.poke(true.B)
        dut.io.from_dcache.ready.expect(true.B)
        dut.clock.step()
        dut.io.from_dcache.valid.poke(false.B)
      }
      dut.io.to_pipe.ready.poke(true.B)
      val owners = scala.collection.mutable.Set.empty[Int]
      for (_ <- 0 until 8) {
        if (dut.io.to_pipe.valid.peek().litToBoolean) {
          val id = dut.io.to_pipe.bits.tag.warp_id.peek().litValue.toInt
          assert(!owners(id))
          owners += id
          dut.io.to_pipe.bits.data(0).expect((0x100 + id).U)
        }
        dut.clock.step()
      }
      assert(owners == Set(0, 1))
    }
  }
}
