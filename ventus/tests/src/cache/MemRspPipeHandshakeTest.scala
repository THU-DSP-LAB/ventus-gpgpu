package play.cache

import L1Cache.DCache.DCacheParameters._
import L1Cache.{MSHR, MemRspPipe, MyConfig}
import chisel3._
import chiseltest._
import config.config.Parameters
import mmu.SV32.asidLen
import org.scalatest.freespec.AnyFreeSpec
import top.parameters._

class MemRspPipeHandshakeTest extends AnyFreeSpec with ChiselScalatestTester {
  implicit val p: Parameters = (new MyConfig).toInstance

  private def initMemRspPipe(dut: MemRspPipe): Unit = {
    dut.io.memRsp.valid.poke(false.B)
    dut.io.memRsp.bits.d_opcode.poke(0.U)
    dut.io.memRsp.bits.d_param.poke(0.U)
    dut.io.memRsp.bits.d_source.poke(0.U)
    dut.io.memRsp.bits.d_addr.poke(0.U)
    dut.io.memRsp.bits.d_data.foreach(_.poke(0.U))
    dut.io.MSHRMissRsp.ready.poke(true.B)
    dut.io.SMSHRMissRsp.ready.poke(true.B)
    dut.io.MSHRMissRspOutUCached.poke(false.B)
    dut.io.memRsp_coreRsp.ready.poke(false.B)
    dut.io.MSHRMissRspOut.valid.poke(false.B)
    dut.io.SMSHRMissRspOut.valid.poke(false.B)
    dut.io.tAWayMask.poke(1.U)
    dut.io.needReplace.poke(false.B)
    dut.io.memReq_ready.poke(true.B)
  }

  "MemRspPipe" - {
    "does not assert MSHRMissRsp.valid while stage-1 pipeline register is full and stalled" in {
      test(new MemRspPipe) { dut =>
        initMemRspPipe(dut)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        // 1. Push a read response into st1 while memRsp_coreRsp.ready is false (stalling st1)
        dut.io.memRsp.valid.poke(true.B)
        dut.io.memRsp.bits.d_opcode.poke(1.U) // Read
        dut.io.memRsp.bits.d_param.poke(0.U)
        dut.io.memRsp.bits.d_source.poke(0.U)
        dut.io.MSHRMissRsp.valid.expect(true.B)
        dut.io.memRsp.ready.expect(true.B)
        dut.clock.step()

        // 2. Now st1 is occupied and stalled (memRsp_coreRsp.ready == false).
        // A second read response at st0 must NOT pulse MSHRMissRsp.valid!
        dut.io.memRsp.bits.d_source.poke(1.U)
        dut.io.memRsp.ready.expect(false.B)
        dut.io.MSHRMissRsp.valid.expect(false.B)
        dut.clock.step(2)
        dut.io.MSHRMissRsp.valid.expect(false.B)

        // 3. Unblock st1 by providing MSHRMissRspOut and memRsp_coreRsp.ready
        dut.io.MSHRMissRspOut.valid.poke(true.B)
        dut.io.MSHRMissRspOut.bits.UncacheRsp.poke(false.B)
        dut.io.memRsp_coreRsp.ready.poke(true.B)
        dut.clock.step()

        // Now st1 has drained and MSHRMissRsp.valid can safely assert for the next response
        dut.io.MSHRMissRspOut.valid.poke(false.B)
        dut.io.MSHRMissRsp.valid.expect(true.B)
        dut.io.memRsp.ready.expect(true.B)
      }
    }
  }

  "L1 MSHR" - {
    "gates missRspIn.ready when missRspOut_st1 is backpressured" in {
      test(new MSHR(8, 8, 4, 2, 2, 8)) { dut =>
        dut.io.probe.valid.poke(false.B)
        dut.io.missReq.valid.poke(false.B)
        dut.io.missRspIn.valid.poke(false.B)
        dut.io.missRspIn.bits.instrId.poke(0.U)
        dut.io.missRspOut.ready.poke(false.B)
        dut.io.stage1_ready.poke(true.B)
        dut.io.stage2_ready.poke(true.B)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        // 1. Allocate a primary miss in entry 0
        dut.io.probe.valid.poke(true.B)
        dut.io.probe.bits.blockAddr.poke(0x10.U)
        dut.clock.step()
        dut.io.probe.valid.poke(false.B)

        dut.io.missReq.valid.poke(true.B)
        dut.io.missReq.bits.blockAddr.poke(0x10.U)
        dut.clock.step()
        dut.io.missReq.valid.poke(false.B)
        dut.clock.step()

        // 2. First missRspIn fires into missRspOut_st1 while missRspOut.ready == false
        dut.io.missRspIn.valid.poke(true.B)
        dut.io.missRspIn.bits.instrId.poke(0.U)
        dut.io.missRspIn.ready.expect(true.B)
        dut.clock.step()
        dut.io.missRspIn.valid.poke(false.B)

        // 3. Now missRspOut_st1 is full and stalled -> missRspIn.ready must be false!
        dut.io.missRspOut.valid.expect(true.B)
        dut.io.missRspIn.ready.expect(false.B)

        // 4. Unblock missRspOut -> missRspIn.ready becomes true again
        dut.io.missRspOut.ready.poke(true.B)
        dut.io.missRspIn.ready.expect(true.B)
      }
    }
  }
}
