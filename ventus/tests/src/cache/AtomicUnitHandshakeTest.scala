package play.cache

import L1Cache.AtomicUnit.AtomicUnit
import L1Cache.MyConfig
import L2cache._
import chisel3._
import chiseltest._
import config.config.Parameters
import org.scalatest.freespec.AnyFreeSpec
import top.parameters._

class AtomicUnitHandshakeTest extends AnyFreeSpec with ChiselScalatestTester {
  implicit val p: Parameters = (new MyConfig).toInstance
  private val params = InclusiveCacheParameters_lite(
    CacheParameters(2, l2cache_NSets, l2cache_NWays, num_l2cache, blockBytes = l2cache_BlockWords << 2, beatBytes = l2cache_BlockWords << 2),
    InclusiveCacheMicroParameters(l2cache_writeBytes, l2cache_memCycles, l2cache_portFactor, num_warp, num_sm, num_sm_in_cluster, num_cluster, dcache_MshrEntry, dcache_NSets, atuns_NInfWriteEntry),
    false,
    MMU_ENABLED
  )

  private def initDut(dut: AtomicUnit): Unit = {
    dut.io.L12ATUmemReq.valid.poke(false.B)
    dut.io.L12ATUmemReq.bits.opcode.poke(0.U)
    dut.io.L12ATUmemReq.bits.param.poke(0.U)
    dut.io.L12ATUmemReq.bits.size.poke(0.U)
    dut.io.L12ATUmemReq.bits.source.poke(0.U)
    dut.io.L12ATUmemReq.bits.address.poke(0.U)
    dut.io.L12ATUmemReq.bits.mask.poke(0.U)
    dut.io.L12ATUmemReq.bits.data.poke(0.U)
    dut.io.L22ATUmemRsp.valid.poke(false.B)
    dut.io.L22ATUmemRsp.bits.opcode.poke(0.U)
    dut.io.L22ATUmemRsp.bits.param.poke(0.U)
    dut.io.L22ATUmemRsp.bits.size.poke(0.U)
    dut.io.L22ATUmemRsp.bits.source.poke(0.U)
    dut.io.L22ATUmemRsp.bits.data.poke(0.U)
    dut.io.L22ATUmemRsp.bits.address.poke(0.U)
    dut.io.ATU2L2memReq.ready.poke(false.B)
    dut.io.ATU2L1memRsp.ready.poke(false.B)
  }

  private def issueAmoAdd(dut: AtomicUnit): Unit = {
    dut.io.ATU2L2memReq.ready.poke(true.B)
    dut.io.L12ATUmemReq.valid.poke(true.B)
    dut.io.L12ATUmemReq.bits.opcode.poke(2.U) // TLAOp_Arith
    dut.io.L12ATUmemReq.bits.param.poke(4.U)  // TLAParam_ArithAdd
    dut.io.L12ATUmemReq.bits.address.poke(0x40.U)
    dut.io.L12ATUmemReq.bits.mask.poke(0xf.U)
    dut.io.L12ATUmemReq.bits.data.poke(1.U)
    dut.io.L12ATUmemReq.bits.source.poke(1.U)
    dut.io.ATU2L2memReq.valid.expect(true.B)
    dut.clock.step()
    dut.io.L12ATUmemReq.valid.poke(false.B)
  }

  "AtomicUnit issueGet" - {
    "does not fire duplicate PutPart to L2 when ATU2L1memRsp is backpressured" in {
      test(new AtomicUnit(params)) { dut =>
        initDut(dut)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        issueAmoAdd(dut)

        // Present atomic Get response from L2 while L1 response is backpressured
        val atomicSource = BigInt(3) << (params.source_bits_custom - 2) | 1
        dut.io.L22ATUmemRsp.valid.poke(true.B)
        dut.io.L22ATUmemRsp.bits.opcode.poke(1.U)
        dut.io.L22ATUmemRsp.bits.source.poke(atomicSource.U)
        dut.io.L22ATUmemRsp.bits.data.poke(10.U)
        dut.io.ATU2L2memReq.ready.poke(true.B)
        dut.io.ATU2L1memRsp.ready.poke(false.B)

        // Must NOT fire PutPart to L2 or consume L22ATUmemRsp while L1 is not ready
        dut.io.ATU2L2memReq.valid.expect(false.B)
        dut.io.L22ATUmemRsp.ready.expect(false.B)
        dut.clock.step(2)
        dut.io.ATU2L2memReq.valid.expect(false.B)
        dut.io.L22ATUmemRsp.ready.expect(false.B)

        // Unblock L1 response -> all three handshakes commit together
        dut.io.ATU2L1memRsp.ready.poke(true.B)
        dut.io.ATU2L2memReq.valid.expect(true.B)
        dut.io.ATU2L1memRsp.valid.expect(true.B)
        dut.io.L22ATUmemRsp.ready.expect(true.B)
      }
    }

    "does not drop L2 Get response when ATU2L2memReq is backpressured" in {
      test(new AtomicUnit(params)) { dut =>
        initDut(dut)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        issueAmoAdd(dut)

        // Present atomic Get response while L2 req is backpressured and L1 rsp is ready
        val atomicSource = BigInt(3) << (params.source_bits_custom - 2) | 1
        dut.io.L22ATUmemRsp.valid.poke(true.B)
        dut.io.L22ATUmemRsp.bits.opcode.poke(1.U)
        dut.io.L22ATUmemRsp.bits.source.poke(atomicSource.U)
        dut.io.L22ATUmemRsp.bits.data.poke(10.U)
        dut.io.ATU2L2memReq.ready.poke(false.B)
        dut.io.ATU2L1memRsp.ready.poke(true.B)

        // Must NOT consume L22ATUmemRsp or emit L1 rsp while L2 req is backpressured
        dut.io.L22ATUmemRsp.ready.expect(false.B)
        dut.io.ATU2L1memRsp.valid.expect(false.B)
        dut.clock.step(2)
        dut.io.L22ATUmemRsp.ready.expect(false.B)
        dut.io.ATU2L1memRsp.valid.expect(false.B)

        // Unblock L2 req -> all three handshakes commit together
        dut.io.ATU2L2memReq.ready.poke(true.B)
        dut.io.L22ATUmemRsp.ready.expect(true.B)
        dut.io.ATU2L2memReq.valid.expect(true.B)
        dut.io.ATU2L1memRsp.valid.expect(true.B)
      }
    }
  }
}
