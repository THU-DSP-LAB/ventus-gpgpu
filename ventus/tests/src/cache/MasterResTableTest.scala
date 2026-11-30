package cache

import L1Cache.AtomicUnit.ResTable
import L1Cache.MyConfig
import chisel3._
import chiseltest._
import config.config.Parameters
import org.scalatest.freespec.AnyFreeSpec

class MasterResTableTest extends AnyFreeSpec with ChiselScalatestTester {
  implicit val p: Parameters = (new MyConfig).toInstance

  "ResTable" - {
    "unmatched write or failed SC must not clobber entry 0 reservation" in {
      test(new ResTable) { dut =>
        dut.io.resOpcode.poke(0.U)
        dut.io.checkAddr.poke(0.U)
        dut.clock.step()

        // LR to 0x1000 populates entry 0
        dut.io.resOpcode.poke(3.U)
        dut.io.checkAddr.poke(0x1000.U)
        dut.clock.step()

        // Unmatched write to 0x2000 must not clear entry 0
        dut.io.resOpcode.poke(2.U)
        dut.io.checkAddr.poke(0x2000.U)
        dut.clock.step()

        // Unmatched SC to 0x3000 must fail and must not clear entry 0
        dut.io.resOpcode.poke(1.U)
        dut.io.checkAddr.poke(0x3000.U)
        dut.io.SCSuccess.expect(false.B)
        dut.clock.step()

        // SC to reserved 0x1000 must still succeed
        dut.io.resOpcode.poke(1.U)
        dut.io.checkAddr.poke(0x1000.U)
        dut.io.SCSuccess.expect(true.B)
        dut.clock.step()

        // Subsequent SC to 0x1000 must fail after being consumed
        dut.io.resOpcode.poke(1.U)
        dut.io.checkAddr.poke(0x1000.U)
        dut.io.SCSuccess.expect(false.B)
      }
    }
  }
}
