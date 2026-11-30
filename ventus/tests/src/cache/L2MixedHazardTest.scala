package play.cache

import L2cache._
import chisel3._
import chiseltest._
import freechips.rocketchip.tilelink.TLMessages._
import org.scalatest.freespec.AnyFreeSpec

class L2MixedHazardTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = InclusiveCacheParameters_lite(
    cache = CacheParameters(
      level = 2,
      ways = 2,
      sets = 2,
      l2cs = 1,
      blockBytes = 16,
      beatBytes = 16
    ),
    micro = InclusiveCacheMicroParameters(
      writeBytes = 1,
      memCycles = 2,
      portFactor = 2,
      num_warp = 2,
      num_sm = 1,
      num_sm_in_cluster = 1,
      num_cluster = 1,
      NMshrEntry = 2,
      NSets = 2,
      NInfWriteEntry = 2
    ),
    control = false,
    mmu = false
  )

  private def initInputs(dut: Scheduler): Unit = {
    dut.io.in_a.valid.poke(false.B)
    dut.io.in_a.bits.opcode.poke(0.U)
    dut.io.in_a.bits.param.poke(0.U)
    dut.io.in_a.bits.size.poke(0.U)
    dut.io.in_a.bits.source.poke(0.U)
    dut.io.in_a.bits.address.poke(0.U)
    dut.io.in_a.bits.mask.poke(0.U)
    dut.io.in_a.bits.data.poke(0.U)
    dut.io.in_d.ready.poke(true.B)
    dut.io.out_a.ready.poke(true.B)
    dut.io.out_d.valid.poke(false.B)
    dut.io.out_d.bits.opcode.poke(0.U)
    dut.io.out_d.bits.param.poke(0.U)
    dut.io.out_d.bits.size.poke(0.U)
    dut.io.out_d.bits.source.poke(0.U)
    dut.io.out_d.bits.data.poke(0.U)
  }

  "unmatched Put miss on different tag/set does not drop MSHR 0 Get directory fill" in {
    test(new Scheduler(params)) { dut =>
      initInputs(dut)
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)

      var cycles = 0
      while (!dut.io.in_a.ready.peek().litToBoolean && cycles < 32) {
        dut.clock.step()
        cycles += 1
      }
      assert(dut.io.in_a.ready.peek().litToBoolean, "Scheduler must be ready after wipe")

      // 1. Issue a Get miss at set 0, tag 1 (address = 0x20) -> allocates MSHR 0
      dut.io.in_a.valid.poke(true.B)
      dut.io.in_a.bits.opcode.poke(Get)
      dut.io.in_a.bits.source.poke(1.U)
      dut.io.in_a.bits.address.poke(0x20.U)
      dut.io.in_a.bits.mask.poke(0xffff.U)
      dut.clock.step()
      dut.io.in_a.valid.poke(false.B)

      // Wait for Get to appear on out_a
      var getSource = BigInt(0)
      var seenOutA = false
      cycles = 0
      while (!seenOutA && cycles < 20) {
        if (dut.io.out_a.valid.peek().litToBoolean && dut.io.out_a.bits.opcode.peek().litValue == Get.litValue) {
          seenOutA = true
          getSource = dut.io.out_a.bits.source.peek().litValue
        }
        dut.clock.step()
        cycles += 1
      }
      assert(seenOutA, "Primary Get miss must be issued on out_a")

      // 2. While MSHR 0 is pending, issue an unrelated PutFullData miss at set 1, tag 2 (address = 0x50)
      // Previously, OHToUInt(0) == 0 falsely marked MSHR 0 as mixed and cleared its directory fill.
      dut.io.in_a.valid.poke(true.B)
      dut.io.in_a.bits.opcode.poke(PutFullData)
      dut.io.in_a.bits.source.poke(2.U)
      dut.io.in_a.bits.address.poke(0x50.U)
      dut.io.in_a.bits.mask.poke(0xffff.U)
      dut.io.in_a.bits.data.poke("hdeadbeef".U)
      dut.clock.step()
      dut.io.in_a.valid.poke(false.B)
      dut.clock.step(4)

      // 3. Deliver AccessAckData refill for MSHR 0
      dut.io.out_d.valid.poke(true.B)
      dut.io.out_d.bits.opcode.poke(AccessAckData)
      dut.io.out_d.bits.source.poke(getSource.U)
      dut.io.out_d.bits.data.poke("hcafebabe".U)
      dut.clock.step()
      dut.io.out_d.valid.poke(false.B)

      // Wait for AccessAckData to return to L1
      var seenInD = false
      cycles = 0
      while (!seenInD && cycles < 20) {
        if (dut.io.in_d.valid.peek().litToBoolean && dut.io.in_d.bits.source.peek().litValue == 1) {
          seenInD = true
        }
        dut.clock.step()
        cycles += 1
      }
      assert(seenInD, "MSHR 0 Get response must return")
      dut.clock.step(4)

      // 4. Subsequent Get to 0x20 must HIT in L2 (no out_a Get issued) because MSHR 0's fill installed
      dut.io.in_a.valid.poke(true.B)
      dut.io.in_a.bits.opcode.poke(Get)
      dut.io.in_a.bits.source.poke(3.U)
      dut.io.in_a.bits.address.poke(0x20.U)
      dut.io.in_a.bits.mask.poke(0xffff.U)
      dut.clock.step()
      dut.io.in_a.valid.poke(false.B)

      var hitSeen = false
      var unexpectedMiss = false
      for (_ <- 0 until 20) {
        if (dut.io.out_a.valid.peek().litToBoolean && dut.io.out_a.bits.opcode.peek().litValue == Get.litValue) {
          unexpectedMiss = true
        }
        if (dut.io.in_d.valid.peek().litToBoolean && dut.io.in_d.bits.source.peek().litValue == 3) {
          hitSeen = true
          dut.io.in_d.bits.data.expect("hcafebabe".U)
        }
        dut.clock.step()
      }
      assert(!unexpectedMiss, "0x20 must hit in L2 after MSHR 0 fill; false mixed cleared its directory install")
      assert(hitSeen, "Second Get to 0x20 must return installed refill data")
    }
  }
}
