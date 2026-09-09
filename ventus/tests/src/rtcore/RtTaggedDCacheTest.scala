package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import L1Cache.{DCacheMemRsp, MyConfig}
import L1Cache.DCache.DataCachev2
import pipeline._
import rtcore._
import top.parameters._

class RtTaggedDCacheHarness(params: RtMemoryUnitParams) extends Module {
  private val config = (new MyConfig).toInstance
  val io = IO(new Bundle {
    val normalRequest = Flipped(chisel3.util.Decoupled(new DCacheCoreReq_np))
    val normalResponse = chisel3.util.Decoupled(new DCacheCoreRsp_np)
    val allowLowerResponse = Input(Bool())
    val lowerTransactions = Output(UInt(32.W))
    val replays = Output(UInt(32.W))
    val rtRequest = Flipped(chisel3.util.Decoupled(new RtMemoryBackendRequest(params)))
    val rtResponse = chisel3.util.Decoupled(new RtMemoryBackendResponse(params))
  })

  private val adapter = Module(new RtCurrentVentusDCacheAdapter(params))
  private val cache = Module(new DataCachev2(None)(config))
  private val lowerResponse = Module(new chisel3.util.Queue(new DCacheMemRsp()(config), 2))

  adapter.io.normalRequest <> io.normalRequest
  io.normalResponse <> adapter.io.normalResponse
  adapter.io.rtRequest <> io.rtRequest
  io.rtResponse <> adapter.io.rtResponse

  cache.io.coreReq <> adapter.io.memoryRequest
  adapter.io.memoryResponse.valid := cache.io.coreRsp.valid
  adapter.io.memoryResponse.bits.instrId := cache.io.coreRsp.bits.instrId
  adapter.io.memoryResponse.bits.data := cache.io.coreRsp.bits.data
  adapter.io.memoryResponse.bits.activeMask := cache.io.coreRsp.bits.activeMask
  cache.io.coreRsp.ready := adapter.io.memoryResponse.ready
  cache.io.perfEnable := true.B
  cache.io.perfReset := false.B

  lowerResponse.io.enq.valid := cache.io.memReq.get.valid
  lowerResponse.io.enq.bits.d_opcode :=
    Mux(cache.io.memReq.get.bits.a_opcode === 4.U, 1.U, 0.U)
  lowerResponse.io.enq.bits.d_param := 0.U
  lowerResponse.io.enq.bits.d_source := cache.io.memReq.get.bits.a_source
  lowerResponse.io.enq.bits.d_addr := cache.io.memReq.get.bits.a_addr.get
  for (word <- 0 until dcache_BlockWords) {
    lowerResponse.io.enq.bits.d_data(word) := (BigInt("66000000", 16) + word).U
  }
  cache.io.memReq.get.ready := lowerResponse.io.enq.ready
  cache.io.memRsp.valid := lowerResponse.io.deq.valid && io.allowLowerResponse
  cache.io.memRsp.bits := lowerResponse.io.deq.bits
  lowerResponse.io.deq.ready := cache.io.memRsp.ready && io.allowLowerResponse
  val count = RegInit(0.U(32.W))
  when(cache.io.memReq.get.fire) { count := count + 1.U }
  io.lowerTransactions := count
  io.replays := cache.io.perf.rtabReplays
}


class RtTaggedDCacheTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtMemoryUnitParams(
    RtCoreParams(requestEntryCount = 8, warpCount = 2), 32, 3)
  "full-width tags survive real miss, secondary miss, RTAB replay, hit and write ACK" in {
    test(new RtTaggedDCacheHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      import RtMemoryTestInputs.zero
      dut.io.rtRequest.valid.poke(false.B)
      zero(dut.io.rtRequest.bits)
      dut.io.normalRequest.valid.poke(false.B)
      zero(dut.io.normalRequest.bits)
      dut.io.rtResponse.ready.poke(false.B)
      dut.io.normalResponse.ready.poke(false.B)
      dut.io.allowLowerResponse.poke(false.B)
      def waitFor(signal: Bool): Unit = {
        var n = 0
        while (!signal.peek().litToBoolean && n < 300) { dut.clock.step(); n += 1 }
        assert(n < 300)
      }
      val address = BigInt("24000180", 16)
      def issueRt(id: Int, addr: BigInt = address, write: Boolean = false): Unit = {
        dut.io.rtRequest.bits.accessKind.poke(RtMemAccessKind.Global)
        dut.io.rtRequest.bits.localTransactionId.poke(id.U)
        dut.io.rtRequest.bits.blockAddress.poke(addr.U)
        dut.io.rtRequest.bits.fragmentValid.poke(1.U)
        dut.io.rtRequest.bits.isWrite.poke(write.B)
        dut.io.rtRequest.bits.byteMask.poke((if (write) 2 else 0).U)
        dut.io.rtRequest.bits.data.poke((if (write) BigInt(0xab00) else BigInt(0)).U)
        dut.io.rtRequest.valid.poke(true.B)
        waitFor(dut.io.rtRequest.ready)
        dut.clock.step()
        dut.io.rtRequest.valid.poke(false.B)
      }
      dut.clock.step()
      issueRt(31)
      dut.io.normalRequest.bits.instrId.poke(7.U)
      dut.io.normalRequest.bits.tag.poke((address >> 12).U)
      dut.io.normalRequest.bits.setIdx.poke(((address >> 7) & 31).U)
      dut.io.normalRequest.bits.perLaneAddr(0).activeMask.poke(true.B)
      dut.io.normalRequest.bits.perLaneAddr(0).blockOffset.poke(0.U)
      dut.io.normalRequest.bits.perLaneAddr(0).wordOffset1H.poke(15.U)
      dut.io.normalRequest.valid.poke(true.B)
      waitFor(dut.io.normalRequest.ready)
      dut.clock.step()
      dut.io.normalRequest.valid.poke(false.B)
      // Third same-line reader exhausts the two subentries and exercises replay.
      issueRt(7)
      dut.clock.step(12)
      dut.io.allowLowerResponse.poke(true.B)
      waitFor(dut.io.rtResponse.valid)
      dut.io.rtResponse.bits.localTransactionId.expect(31.U)
      dut.clock.step(5)
      dut.io.rtResponse.bits.localTransactionId.expect(31.U)
      dut.io.rtResponse.ready.poke(true.B)
      dut.io.normalResponse.ready.poke(true.B)
      val rtIds = scala.collection.mutable.Set.empty[Int]
      var ordinary = 0
      var cycles = 0
      while ((rtIds.size < 2 || ordinary < 1) && cycles < 300) {
        if (dut.io.rtResponse.valid.peek().litToBoolean) {
          val id = dut.io.rtResponse.bits.localTransactionId.peek().litValue.toInt
          assert(!rtIds(id))
          rtIds += id
          assert((dut.io.rtResponse.bits.data.peek().litValue & BigInt("ffffffff", 16)) ==
            BigInt("66000000", 16))
        }
        if (dut.io.normalResponse.valid.peek().litToBoolean) {
          dut.io.normalResponse.bits.instrId.expect(7.U)
          dut.io.normalResponse.bits.data(0).expect("h66000000".U)
          ordinary += 1
        }
        dut.clock.step()
        cycles += 1
      }
      assert(rtIds == Set(31, 7) && ordinary == 1)
      dut.io.lowerTransactions.expect(1.U)
      assert(dut.io.replays.peek().litValue > 0, "test did not exercise RTAB replay")
      dut.io.rtResponse.ready.poke(false.B)
      def receive(id: Int): BigInt = {
        waitFor(dut.io.rtResponse.valid)
        dut.io.rtResponse.bits.localTransactionId.expect(id.U)
        val data = dut.io.rtResponse.bits.data.peek().litValue
        dut.io.rtResponse.ready.poke(true.B)
        dut.clock.step()
        dut.io.rtResponse.ready.poke(false.B)
        data
      }
      issueRt(30, write = true)
      receive(30)
      issueRt(29)
      val updated = receive(29) & BigInt("ffffffff", 16)
      assert(updated == BigInt("6600ab00", 16))
      dut.io.lowerTransactions.expect(1.U) // both were cache hits
      issueRt(28, address + 0x1000, write = true)
      receive(28) // real write-miss ACK path, not a fabricated core response
      dut.io.lowerTransactions.expect(2.U)
    }
  }
}
