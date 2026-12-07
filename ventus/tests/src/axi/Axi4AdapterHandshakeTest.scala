package axi

import chisel3._
import chiseltest._
import freechips.rocketchip.amba.axi4.AXI4BundleParameters
import freechips.rocketchip.tilelink.TLMessages._
import L2cache.{CacheParameters, InclusiveCacheMicroParameters, InclusiveCacheParameters_lite}
import org.scalatest.freespec.AnyFreeSpec

class Axi4AdapterHandshakeTest extends AnyFreeSpec with ChiselScalatestTester {
  private val cacheParams = InclusiveCacheParameters_lite(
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
      NSets = 2
    ),
    control = false,
    mmu = false
  )

  private val axiParams = AXI4BundleParameters(
    addrBits = 32,
    dataBits = 64,
    idBits = 4
  )

  private val params = InclusiveCacheParameters_lite_withAXI(cacheParams, axiParams)

  private def initDut(dut: AXI4Adapter): Unit = {
    dut.io.l2cache_outa.valid.poke(false.B)
    dut.io.l2cache_outa.bits.opcode.poke(0.U)
    dut.io.l2cache_outa.bits.size.poke(0.U)
    dut.io.l2cache_outa.bits.source.poke(0.U)
    dut.io.l2cache_outa.bits.address.poke(0.U)
    dut.io.l2cache_outa.bits.mask.poke(0.U)
    dut.io.l2cache_outa.bits.data.poke(0.U)
    dut.io.l2cache_outa.bits.param.poke(0.U)
    dut.io.l2cache_outd.ready.poke(true.B)

    dut.io.AXI_master_bundle.aw.ready.poke(true.B)
    dut.io.AXI_master_bundle.w.ready.poke(true.B)
    dut.io.AXI_master_bundle.ar.ready.poke(true.B)
    dut.io.AXI_master_bundle.b.valid.poke(false.B)
    dut.io.AXI_master_bundle.b.bits.id.poke(0.U)
    dut.io.AXI_master_bundle.b.bits.resp.poke(0.U)
    dut.io.AXI_master_bundle.r.valid.poke(false.B)
    dut.io.AXI_master_bundle.r.bits.id.poke(0.U)
    dut.io.AXI_master_bundle.r.bits.data.poke(0.U)
    dut.io.AXI_master_bundle.r.bits.resp.poke(0.U)
    dut.io.AXI_master_bundle.r.bits.last.poke(false.B)
  }

  "read response is not dropped on B/R collision and write burst stays locked until final beat" in {
    test(new AXI4Adapter(params)) { dut =>
      initDut(dut)
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)

      // 1. Send 2-beat AXI read burst (64b x 2 = 128b) with id = 3
      dut.io.AXI_master_bundle.r.valid.poke(true.B)
      dut.io.AXI_master_bundle.r.bits.id.poke(3.U)
      dut.io.AXI_master_bundle.r.bits.data.poke(BigInt("1111222233334444", 16).U)
      dut.io.AXI_master_bundle.r.bits.last.poke(false.B)
      dut.clock.step()

      dut.io.AXI_master_bundle.r.bits.data.poke(BigInt("5555666677778888", 16).U)
      dut.io.AXI_master_bundle.r.bits.last.poke(true.B)
      dut.clock.step()
      dut.io.AXI_master_bundle.r.valid.poke(false.B)
      dut.io.AXI_master_bundle.r.bits.last.poke(false.B)

      // On this cycle, buffer_read_valid is true. Simultaneously assert b.valid (id = 5).
      dut.io.AXI_master_bundle.b.valid.poke(true.B)
      dut.io.AXI_master_bundle.b.bits.id.poke(5.U)
      dut.io.l2cache_outd.ready.poke(false.B)
      assert(!dut.io.AXI_master_bundle.b.ready.peek().litToBoolean, "b.ready must be false when outd.ready is false")
      dut.clock.step()

      // Release outd.ready so B fires first
      dut.io.l2cache_outd.ready.poke(true.B)
      assert(dut.io.l2cache_outd.valid.peek().litToBoolean)
      assert(dut.io.l2cache_outd.bits.opcode.peek().litValue == AccessAck.litValue)
      assert(dut.io.l2cache_outd.bits.source.peek().litValue == 5)
      dut.clock.step()
      dut.io.AXI_master_bundle.b.valid.poke(false.B)

      // Next cycle: buffered read response MUST still be valid and emit AccessAckData (id = 3)
      assert(dut.io.l2cache_outd.valid.peek().litToBoolean, "Read response was dropped on B/R collision!")
      assert(dut.io.l2cache_outd.bits.opcode.peek().litValue == AccessAckData.litValue)
      assert(dut.io.l2cache_outd.bits.source.peek().litValue == 3)
      dut.clock.step()
      assert(!dut.io.l2cache_outd.valid.peek().litToBoolean)

      // 2. Write burst lock test: issue 2-beat PutFullData
      dut.io.l2cache_outa.valid.poke(true.B)
      dut.io.l2cache_outa.bits.opcode.poke(PutFullData)
      dut.io.l2cache_outa.bits.source.poke(1.U)
      dut.io.l2cache_outa.bits.address.poke(0x40.U)
      dut.io.l2cache_outa.bits.mask.poke(0xffff.U)
      dut.io.l2cache_outa.bits.data.poke(BigInt("aaaabbbbccccddddeeeeffff00001111", 16).U)
      assert(dut.io.AXI_master_bundle.aw.valid.peek().litToBoolean)
      dut.clock.step()

      // Beat 0 fires on w while a second PutFullData waits on l2cache_outa
      dut.io.l2cache_outa.bits.source.poke(2.U)
      dut.io.l2cache_outa.bits.address.poke(0x80.U)
      dut.io.l2cache_outa.bits.data.poke(BigInt("99999999999999999999999999999999", 16).U)
      assert(dut.io.AXI_master_bundle.w.valid.peek().litToBoolean)
      assert(!dut.io.AXI_master_bundle.w.bits.last.peek().litToBoolean)
      assert(!dut.io.l2cache_outa.ready.peek().litToBoolean, "outa must stay blocked during write beat 0")
      assert(!dut.io.AXI_master_bundle.aw.valid.peek().litToBoolean, "aw.valid must stay false while write burst is busy")
      dut.clock.step()

      // Beat 1 (final beat): stall w.ready = false and verify outa/aw remain blocked and data intact
      dut.io.AXI_master_bundle.w.ready.poke(false.B)
      assert(dut.io.AXI_master_bundle.w.valid.peek().litToBoolean)
      assert(dut.io.AXI_master_bundle.w.bits.last.peek().litToBoolean)
      assert(!dut.io.l2cache_outa.ready.peek().litToBoolean, "outa must stay blocked on final w beat before w.fire")
      assert(!dut.io.AXI_master_bundle.aw.valid.peek().litToBoolean, "aw.valid must stay false on final w beat before w.fire")
      assert(
        dut.io.AXI_master_bundle.w.bits.data.peek().litValue == BigInt("aaaabbbbccccddddeeeeffff00001111", 16) >> 64,
        "Final w beat data was overwritten!"
      )
      dut.clock.step()

      // Let final w beat fire
      dut.io.AXI_master_bundle.w.ready.poke(true.B)
      dut.clock.step()
      dut.io.l2cache_outa.valid.poke(false.B)
    }
  }
}
