package play.cache

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import top.parameters._
import L1Cache.DCache._
import L1Cache.AtomicUnit.AtomicUnit
import L1Cache.{ MyConfig,  RVGParameters }
import L2cache._
import chiseltest.ChiselScalatestTester
import config.config.Parameters

class AtomicUnitBoundaryHarness(params: InclusiveCacheParameters_lite)(implicit p: Parameters) extends Module {
  val io = IO(new Bundle {
    val request = Flipped(Decoupled(new TLBundleA_lite(params)))
    val lowerRequest = Decoupled(new TLBundleA_lite_custom(params))
    val lowerResponse = Flipped(Decoupled(new TLBundleD_lite_plus_custom(params)))
    val response = Decoupled(new TLBundleD_lite_plus(params))
  })

  private val atomicUnit = Module(new AtomicUnit(params))
  atomicUnit.io.L12ATUmemReq <> io.request
  io.lowerRequest <> atomicUnit.io.ATU2L2memReq
  atomicUnit.io.L22ATUmemRsp <> io.lowerResponse
  io.response <> atomicUnit.io.ATU2L1memRsp
}

class AtomicUnitTest extends AnyFreeSpec with ChiselScalatestTester {
  implicit val p = Parameters.empty
  val params = InclusiveCacheParameters_lite(CacheParameters(2,l2cache_NSets,l2cache_NWays,num_l2cache,blockBytes=(l2cache_BlockWords<<2),beatBytes=(l2cache_BlockWords<<2)),InclusiveCacheMicroParameters(l2cache_writeBytes,l2cache_memCycles,l2cache_portFactor,num_warp,num_sm,num_sm_in_cluster,num_cluster,dcache_MshrEntry,dcache_NSets,atuns_NInfWriteEntry),false, MMU_ENABLED)
  val param = (new MyConfig).toInstance

  private def initializeRequest(port: DecoupledIO[TLBundleA_lite]): Unit = {
    port.valid.poke(false.B)
    port.bits.opcode.poke(0.U)
    port.bits.param.poke(0.U)
    port.bits.size.poke(0.U)
    port.bits.address.poke(0.U)
    port.bits.data.poke(0.U)
    port.bits.mask.poke(0.U)
    port.bits.source.poke(0.U)
    port.bits.spike_info.foreach { info =>
      info.pc.poke(0.U)
      info.vaddr.poke(0.U)
    }
  }
  
  "AtomicUnit atomic Operations" in {
    test(new AtomicWrapper(params)(param)) { dut =>
      initializeRequest(dut.io.L12ATUmemReq)
      dut.io.ATU2L1memRsp.ready.poke(true.B)
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)

      def issue(opcode: Int, requestParam: Int, data: Int, source: Int): Unit = {
        dut.io.L12ATUmemReq.bits.opcode.poke(opcode.U)
        dut.io.L12ATUmemReq.bits.param.poke(requestParam.U)
        dut.io.L12ATUmemReq.bits.address.poke(0x10.U)
        dut.io.L12ATUmemReq.bits.data.poke(data.U)
        dut.io.L12ATUmemReq.bits.mask.poke(0xf.U)
        dut.io.L12ATUmemReq.bits.source.poke(source.U)
        dut.io.L12ATUmemReq.valid.poke(true.B)
        dut.io.L12ATUmemReq.ready.expect(true.B)
        dut.clock.step()
        dut.io.L12ATUmemReq.valid.poke(false.B)
      }

      issue(opcode = 2, requestParam = 4, data = 4, source = 1)
      dut.clock.step(5)
      issue(opcode = 1, requestParam = 0, data = 8, source = 6)
      dut.clock.step(6)
    }
  }

  "an internal dirty writeback bypasses a full core-write tracking table" in {
    test(new AtomicUnitBoundaryHarness(params)(param)) { dut =>
      dut.io.request.valid.poke(false.B)
      dut.io.request.bits.opcode.poke(0.U)
      dut.io.request.bits.param.poke(0.U)
      dut.io.request.bits.size.poke(0.U)
      dut.io.request.bits.address.poke(0.U)
      dut.io.request.bits.data.poke(0.U)
      dut.io.request.bits.mask.poke(0.U)
      dut.io.request.bits.source.poke(0.U)
      dut.io.request.bits.spike_info.foreach { info =>
        info.pc.poke(0.U)
        info.vaddr.poke(0.U)
      }
      dut.io.lowerRequest.ready.poke(true.B)
      dut.io.lowerResponse.valid.poke(false.B)
      dut.io.lowerResponse.bits.opcode.poke(0.U)
      dut.io.lowerResponse.bits.param.poke(0.U)
      dut.io.lowerResponse.bits.size.poke(0.U)
      dut.io.lowerResponse.bits.source.poke(0.U)
      dut.io.lowerResponse.bits.address.poke(0.U)
      dut.io.lowerResponse.bits.data.poke(0.U)
      dut.io.response.ready.poke(true.B)
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)

      def presentWrite(address: Int, source: Int, internal: Boolean): Unit = {
        dut.io.request.bits.opcode.poke(1.U)
        dut.io.request.bits.param.poke((if (internal) 2 else 0).U)
        dut.io.request.bits.size.poke(0.U)
        dut.io.request.bits.address.poke(address.U)
        dut.io.request.bits.source.poke(source.U)
        dut.io.request.bits.mask.poke(1.U)
        dut.io.request.bits.data.poke(address.U)
        dut.io.request.valid.poke(true.B)
      }

      val trackingDepth = math.max(atuns_NInfWriteEntry,
        params.micro.num_sm * math.max(dcache_wshr_entry - 1, 1))
      val trackedSources = (0 until trackingDepth).map { index =>
        presentWrite(address = 0x1000 + index * 0x80, source = index, internal = false)
        dut.io.request.ready.expect(true.B)
        dut.io.lowerRequest.valid.expect(true.B)
        dut.io.lowerRequest.bits.param.expect(0.U)
        val source = dut.io.lowerRequest.bits.source.peek().litValue
        assert(source == index,
          s"ordinary write $index did not preserve its architectural source")
        dut.clock.step()
        source
      }

      presentWrite(address = 0x3000, source = 31, internal = false)
      dut.io.request.ready.expect(false.B)
      dut.io.lowerRequest.valid.expect(false.B)

      presentWrite(address = 0x3080, source = 30, internal = true)
      dut.io.request.ready.expect(true.B)
      dut.io.lowerRequest.valid.expect(true.B)
      dut.io.lowerRequest.bits.param.expect(0.U)
      val internalSource = dut.io.lowerRequest.bits.source.peek().litValue
      assert(internalSource == 30,
        "internal writeback must preserve its architectural source")
      dut.clock.step()
      dut.io.request.valid.poke(false.B)

      // The internal writeback acknowledgement has an architectural source
      // which is absent from the core-write table.  It must not silently
      // create capacity for another core write.
      dut.io.lowerResponse.bits.opcode.poke(0.U)
      dut.io.lowerResponse.bits.param.poke(0.U)
      dut.io.lowerResponse.bits.size.poke(0.U)
      dut.io.lowerResponse.bits.source.poke(internalSource.U)
      dut.io.lowerResponse.bits.address.poke(0x3080.U)
      dut.io.lowerResponse.bits.data.poke(0.U)
      dut.io.lowerResponse.valid.poke(true.B)
      dut.io.lowerResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.lowerResponse.valid.poke(false.B)

      presentWrite(address = 0x3100, source = 29, internal = false)
      dut.io.request.ready.expect(false.B)
      dut.io.request.valid.poke(false.B)

      // A matching core-write acknowledgement releases the entry by the
      // architectural source bits which survive the Scheduler boundary.
      dut.io.lowerResponse.bits.opcode.poke(0.U)
      dut.io.lowerResponse.bits.param.poke(0.U)
      dut.io.lowerResponse.bits.size.poke(0.U)
      dut.io.lowerResponse.bits.source.poke(trackedSources.head.U)
      dut.io.lowerResponse.bits.address.poke(0x1000.U)
      dut.io.lowerResponse.bits.data.poke(0.U)
      dut.io.lowerResponse.valid.poke(true.B)
      dut.io.lowerResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.lowerResponse.valid.poke(false.B)

      presentWrite(address = 0x3180, source = 30, internal = false)
      dut.io.request.ready.expect(true.B)
      dut.io.lowerRequest.valid.expect(true.B)
      dut.clock.step()
      dut.io.request.valid.poke(false.B)
    }
  }
}
