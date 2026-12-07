package play.cache

import L1Cache.ICache.ICacheTlbHandshakeBridge
import L1Cache.MyConfig
import chisel3._
import chiseltest._
import config.config.Parameters
import org.scalatest.freespec.AnyFreeSpec

class ICacheTlbHandshakeTest extends AnyFreeSpec with ChiselScalatestTester {
  implicit val p: Parameters = (new MyConfig).toInstance

  "ICacheTlbHandshakeBridge gates TLBReq/miss2mem on a_source_reg.enq.ready and TLBRsp.ready on deq.valid" in {
    test(new ICacheTlbHandshakeBridge(Some(mmu.SV32))) { dut =>
      dut.io.miss2mem.valid.poke(false.B)
      dut.io.miss2mem.bits.blockAddr.poke(0.U)
      dut.io.miss2mem.bits.instrId.poke(0.U)
      dut.io.miss2mem.bits.asid.poke(0.U)
      dut.io.TLBReq.ready.poke(true.B)
      dut.io.TLBRsp.valid.poke(false.B)
      dut.io.TLBRsp.bits.paddr.poke(0.U)
      dut.io.memReq.ready.poke(true.B)
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)

      // 1. Spurious TLBRsp when a_source_reg is empty must NOT be consumed
      dut.io.TLBRsp.valid.poke(true.B)
      dut.io.TLBRsp.bits.paddr.poke(0xdead0000L.U)
      assert(!dut.io.TLBRsp.ready.peek().litToBoolean, "TLBRsp.ready must be false when a_source_reg is empty")
      assert(!dut.io.memReq.valid.peek().litToBoolean, "memReq.valid must be false when a_source_reg is empty")
      dut.io.TLBRsp.valid.poke(false.B)
      dut.clock.step()

      // 2. Issue first miss2mem (instrId = 1, blockAddr = 0x11)
      dut.io.miss2mem.valid.poke(true.B)
      dut.io.miss2mem.bits.blockAddr.poke(0x11.U)
      dut.io.miss2mem.bits.instrId.poke(1.U)
      dut.io.miss2mem.bits.asid.poke(0.U)
      assert(dut.io.TLBReq.valid.peek().litToBoolean)
      assert(dut.io.miss2mem.ready.peek().litToBoolean)
      dut.clock.step()

      // 3. While memReq.ready is false (a_source_reg full), second miss2mem (instrId = 2) must be blocked!
      dut.io.memReq.ready.poke(false.B)
      dut.io.miss2mem.bits.blockAddr.poke(0x22.U)
      dut.io.miss2mem.bits.instrId.poke(2.U)
      assert(!dut.io.TLBReq.valid.peek().litToBoolean, "TLBReq.valid must be false when a_source_reg is full")
      assert(!dut.io.miss2mem.ready.peek().litToBoolean, "miss2mem.ready must be false when a_source_reg is full")
      dut.clock.step()

      // 4. TLBRsp arrives for request 1 while memReq.ready is still false -> must wait
      dut.io.TLBRsp.valid.poke(true.B)
      dut.io.TLBRsp.bits.paddr.poke(0x1000.U)
      assert(!dut.io.TLBRsp.ready.peek().litToBoolean)
      assert(dut.io.memReq.valid.peek().litToBoolean)
      assert(dut.io.memReq.bits.a_source.peek().litValue == 1)
      dut.clock.step()

      // 5. Release memReq.ready (pause miss2mem for 1 cycle so request 2 is issued cleanly after drain)
      dut.io.miss2mem.valid.poke(false.B)
      dut.io.memReq.ready.poke(true.B)
      assert(dut.io.TLBRsp.ready.peek().litToBoolean)
      assert(dut.io.memReq.valid.peek().litToBoolean)
      assert(dut.io.memReq.bits.a_source.peek().litValue == 1)
      assert(dut.io.memReq.bits.a_addr.peek().litValue == 0x1000)
      dut.clock.step()
      dut.io.TLBRsp.valid.poke(false.B)

      // 6. Request 2 (instrId = 2) can now proceed without dropping its instrId!
      dut.io.miss2mem.valid.poke(true.B)
      dut.io.miss2mem.bits.blockAddr.poke(0x22.U)
      dut.io.miss2mem.bits.instrId.poke(2.U)
      assert(dut.io.TLBReq.valid.peek().litToBoolean)
      assert(dut.io.miss2mem.ready.peek().litToBoolean)
      dut.clock.step()
      dut.io.miss2mem.valid.poke(false.B)

      dut.io.TLBRsp.valid.poke(true.B)
      dut.io.TLBRsp.bits.paddr.poke(0x2000.U)
      assert(dut.io.memReq.valid.peek().litToBoolean)
      assert(dut.io.memReq.bits.a_source.peek().litValue == 2)
      assert(dut.io.memReq.bits.a_addr.peek().litValue == 0x2000)
      dut.clock.step()
    }
  }
}
