package play.cache

import L1Cache.AtomicUnit.ResTable
import L1Cache.MyConfig
import chisel3._
import chiseltest._
import config.config.Parameters
import org.scalatest.freespec.AnyFreeSpec

class ResTableTest extends AnyFreeSpec with ChiselScalatestTester {
  implicit val p: Parameters = (new MyConfig).toInstance

  private def pokeMask(dut: ResTable, wordIdx: Int): Unit = {
    for (w <- dut.io.checkAddr.bits.a_mask.indices) {
      dut.io.checkAddr.bits.a_mask(w).poke(if (w == wordIdx) 0xf.U else 0.U)
    }
  }

  "ResTable" - {
    "SC to an unreserved address must fail even when entry 0 has a reservation at the same word offset" in {
      test(new ResTable) { dut =>
        dut.io.checkAddr.valid.poke(false.B)
        dut.io.resOpcode.poke(0.U)
        dut.io.checkAddr.bits.a_addr.poke(0.U)
        pokeMask(dut, 0)
        dut.clock.step()

        // LR to 0x1000 word 0 populates entry 0
        dut.io.checkAddr.valid.poke(true.B)
        dut.io.resOpcode.poke(3.U) // LR
        dut.io.checkAddr.bits.a_addr.poke(0x1000.U)
        pokeMask(dut, 0)
        dut.clock.step()

        // SC to unreserved address 0x2000 word 0 must fail
        dut.io.resOpcode.poke(1.U) // SC
        dut.io.checkAddr.bits.a_addr.poke(0x2000.U)
        pokeMask(dut, 0)
        dut.io.SCSuccess.expect(false.B)
      }
    }

    "back-to-back SC to the same address after a successful SC must fail" in {
      test(new ResTable) { dut =>
        dut.io.checkAddr.valid.poke(false.B)
        dut.io.resOpcode.poke(0.U)
        dut.io.checkAddr.bits.a_addr.poke(0.U)
        pokeMask(dut, 1)
        dut.clock.step()

        // LR to 0x3000 word 1
        dut.io.checkAddr.valid.poke(true.B)
        dut.io.resOpcode.poke(3.U) // LR
        dut.io.checkAddr.bits.a_addr.poke(0x3000.U)
        pokeMask(dut, 1)
        dut.clock.step()

        // First SC to 0x3000 word 1 succeeds and clears reservation
        dut.io.resOpcode.poke(1.U) // SC
        dut.io.checkAddr.bits.a_addr.poke(0x3000.U)
        pokeMask(dut, 1)
        dut.io.SCSuccess.expect(true.B)
        dut.clock.step()

        // Second consecutive SC to 0x3000 word 1 must fail (no stale RegNext leak)
        dut.io.resOpcode.poke(1.U) // SC
        dut.io.checkAddr.bits.a_addr.poke(0x3000.U)
        pokeMask(dut, 1)
        dut.io.SCSuccess.expect(false.B)
      }
    }

    "write invalidation clears LR reservation so subsequent SC fails" in {
      test(new ResTable) { dut =>
        dut.io.checkAddr.valid.poke(false.B)
        dut.io.resOpcode.poke(0.U)
        dut.io.checkAddr.bits.a_addr.poke(0.U)
        pokeMask(dut, 2)
        dut.clock.step()

        // LR to 0x4000 word 2
        dut.io.checkAddr.valid.poke(true.B)
        dut.io.resOpcode.poke(3.U) // LR
        dut.io.checkAddr.bits.a_addr.poke(0x4000.U)
        pokeMask(dut, 2)
        dut.clock.step()

        // Normal write to 0x4000 word 2 clears reservation
        dut.io.resOpcode.poke(2.U) // Write
        dut.io.checkAddr.bits.a_addr.poke(0x4000.U)
        pokeMask(dut, 2)
        dut.clock.step()

        // SC to 0x4000 word 2 must fail
        dut.io.resOpcode.poke(1.U) // SC
        dut.io.checkAddr.bits.a_addr.poke(0x4000.U)
        pokeMask(dut, 2)
        dut.io.SCSuccess.expect(false.B)
      }
    }
  }
}
