package play.cache

import L1Cache.DCache.DCacheWSHR
import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec

class DCacheWSHRRegressionTest extends AnyFreeSpec with ChiselScalatestTester {
  private def initialize(dut: DCacheWSHR): Unit = {
    dut.io.pushReq.valid.poke(false.B)
    dut.io.pushReq.bits.blockAddr.poke(0.U)
    dut.io.popReq.valid.poke(false.B)
    dut.io.popReq.bits.poke(0.U)
    dut.io.checkReq.blockAddr.poke(0.U)
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
  }

  private def push(dut: DCacheWSHR, blockAddr: Int): Unit = {
    dut.io.pushReq.bits.blockAddr.poke(blockAddr.U)
    dut.io.pushReq.valid.poke(true.B)
    dut.io.pushReq.ready.expect(true.B)
    dut.clock.step()
    dut.io.pushReq.valid.poke(false.B)
  }

  "a full WSHR hands a retiring slot directly to a new write" in {
    test(new DCacheWSHR(4)) { dut =>
      initialize(dut)
      (1 to 4).foreach(push(dut, _))

      dut.io.usedEntries.expect(4.U)
      dut.io.pushReq.bits.blockAddr.poke(9.U)
      dut.io.pushReq.valid.poke(true.B)
      dut.io.pushReq.ready.expect(false.B)

      dut.io.popReq.bits.poke(2.U)
      dut.io.popReq.valid.poke(true.B)
      dut.io.pushReq.ready.expect(true.B)
      dut.io.pushedIdx.expect(2.U)
      dut.clock.step()

      dut.io.pushReq.valid.poke(false.B)
      dut.io.popReq.valid.poke(false.B)
      dut.io.usedEntries.expect(4.U)
      dut.io.checkReq.blockAddr.poke(3.U)
      dut.io.checkresult.Hit.expect(false.B)
      dut.io.checkReq.blockAddr.poke(9.U)
      dut.io.checkresult.Hit.expect(true.B)
      dut.io.checkresult.HitIdx.expect(2.U)
    }
  }
}
